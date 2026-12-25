package smohua.api

import cats.effect.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import sbirds.auth.{Crypto, UserEvent}
import sbirds.devidp.FakeIdp
import sbirds.http.UserEventRoutes
import sbirds.db.OutboxResult
import sbirds.mail.{Mail, Mailer}
import smohua.auth.{ApiKeys, SecretBox}
import smohua.db.*
import smohua.shared.*

import java.time.Instant
import java.util.UUID

/** IdP（sruru）で使えなくなった利用者を止める・戻す（DB が要る）。 */
class IdpRevokeSpec extends DbSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "https://smohua.example.com", mail = true)

  private final case class Env(users: UserStore, activity: ActivityStore, sess: SessionAuth, h: IdpUserEvents)

  private def env(xa: doobie.Transactor[IO]): Env = {
    val users = new UserStore(xa)
    val activity = new ActivityStore(xa)
    Env(users, activity, new SessionAuth(users, cfg), new IdpUserEvents(users, activity))
  }

  private def newSub = s"idp-test:${UUID.randomUUID()}"

  /** 画面のセッション（Cookie の値のハッシュ）、API キー、兄弟のサービスに出した OAuth のキーを作る。 */
  private def credentials(xa: doobie.Transactor[IO], e: Env, userId: UUID): IO[(Array[Byte], String, String)] = {
    val hash = Crypto.sha256(UUID.randomUUID().toString)
    val (key, p1) = ApiKeys.generate()
    val (linked, p2) = ApiKeys.generate()
    e.users.createSession(hash, userId, Instant.now().plusSeconds(3600)) *>
      e.users.createKey(userId, "test", p1, Crypto.sha256(key), List("read", "write"), None) *>
      new sbirds.oauth.OAuthKeyStore(xa, revokeOnReuse = true)
        .replaceKey(userId, "skea", "skea 連携", p2, Crypto.sha256(linked), List("read"))
        .as((hash, key, linked))
  }

  private def bearer(k: String, path: String = "/api/forms") =
    Request[IO](Method.GET, Uri.unsafeFromString(path)).putHeaders(
      org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, k))
    )

  /** セッション・キー・OAuth のキー・MCP・SSE の確認（セッション・キー）が通るか。 */
  private def usable(e: Env, hash: Array[Byte], key: String, linked: String) =
    for {
      s <- e.users.findSession(hash, Instant.now())
      k <- e.sess.fromRequest(bearer(key))
      l <- e.sess.fromRequest(bearer(linked))
      m <- e.sess.fromRequest(bearer(key, "/mcp"))
      sa <- e.users.sessionAlive(hash, Instant.now())
      ka <- e.sess.alive(bearer(key))
    } yield List(s.isDefined, k.isDefined, l.isDefined, m.isDefined, sa, ka)

  private def audits(e: Env, userId: UUID, action: String): IO[Int] =
    e.activity.auditLog(None, Some(action), 1000).map(_.count(_.actor.exists(_.id == userId)))

  withDb("止めると、セッションが消え、セッション・API キー・OAuth の連携のキー・MCP・SSE が断られる。戻すとキーはそのまま使える") { xa =>
    val e = env(xa)
    val sub = newSub
    for {
      u <- e.users.upsert(sub, "止める人", Some("stop@example.com"), None)
      (hash, key, linked) <- credentials(xa, e, u.id)
      before <- usable(e, hash, key, linked)
      _ <- e.h.revoked(sub, "disabled")
      _ <- e.h.revoked(sub, "access_removed") // 送り直し・照らし合わせで何度呼ばれても同じ
      after <- usable(e, hash, key, linked)
      picker <- e.users.list(Some("止める人"), includeDisabled = false).map(_.exists(_.id == u.id))
      admin <- e.users.list(Some("止める人"), includeDisabled = true).map(_.find(_.id == u.id).map(_.idpRevoked))
      revokedLogs <- audits(e, u.id, "user.idp_revoked")
      _ <- e.h.restored(sub)
      _ <- e.h.restored(sub)
      back <- usable(e, hash, key, linked)
      restoredLogs <- audits(e, u.id, "user.idp_restored")
    } yield {
      assertEquals(before, List.fill(6)(true))
      assertEquals(after, List.fill(6)(false))
      assertEquals((picker, admin), (false, Some(true)))
      assertEquals(revokedLogs, 1)
      // セッションは消したので戻らない（ログインし直す）。キーは消していないので、そのまま使える
      assertEquals(back, List(false, true, true, true, false, true))
      assertEquals(restoredLogs, 1)
    }
  }

  withDb("管理者が手で付けた disabled は、IdP で戻しても外れない") { xa =>
    val e = env(xa)
    val sub = newSub
    for {
      u <- e.users.upsert(sub, "無効の人", None, None)
      (_, key, _) <- credentials(xa, e, u.id)
      _ <- e.users.update(u.id, None, Some(true))
      _ <- e.h.revoked(sub, "disabled")
      _ <- e.h.restored(sub)
      user <- e.users.find(u.id)
      k <- e.sess.fromRequest(bearer(key))
    } yield {
      assertEquals(user.map(x => (x.disabled, x.idpRevoked)), Some((true, false)))
      assertEquals(k, None)
    }
  }

  withDb("OIDC のログインに成功すると、IdP で止めた印が外れる（管理者の disabled は残す）") { xa =>
    val e = env(xa)
    val sub = newSub
    for {
      u <- e.users.upsert(sub, "戻る人", None, None)
      _ <- e.h.revoked(sub, "consent_revoked")
      stopped <- e.users.find(u.id).map(_.map(_.active))
      again <- e.users.upsert(sub, "戻る人", None, None)
      _ <- e.users.update(u.id, None, Some(true))
      _ <- e.h.revoked(sub, "disabled")
      still <- e.users.upsert(sub, "戻る人", None, None)
    } yield {
      assertEquals(stopped, Some(false))
      assertEquals((again.active, again.idpRevoked), (true, false))
      assertEquals((still.disabled, still.idpRevoked), (true, false))
    }
  }

  withDb("知らない sub は何もしない。照らし合わせの sub の一覧は、止めた人・先に登録した人を含み、開発用のログインの人を除く") { xa =>
    val e = env(xa)
    val sub = newSub
    val pre = newSub
    for {
      _ <- e.h.revoked(newSub, "deleted")
      _ <- e.h.restored(newSub)
      _ <- e.users.upsert(sub, "一覧の人", None, None)
      _ <- e.h.revoked(sub, "deleted")
      _ <- e.users.preRegister(pre, "まだの人", None)
      dev <- e.users.upsert(s"dev:${UUID.randomUUID()}", "開発", None, None)
      subs <- e.users.oidcSubs
    } yield {
      assert(subs.contains(sub) && subs.contains(pre))
      assert(!subs.contains(dev.sub))
    }
  }

  withDb("止めた人には、画面の外（メール・stui）へ知らせない（画面内の通知は残す）。フォームは締め切らない") { xa =>
    val e = env(xa)
    val forms = new FormStore(xa)
    val targetStore = new TargetStore(xa)
    val noHttp = Client.fromHttpApp(HttpApp[IO](_ => Ok()))
    val mailer = new Mailer { def send(m: Mail): IO[Unit] = IO.unit }
    val targets = new TargetService(
      targetStore,
      forms,
      noHttp,
      sbirds.net.NetGuard.Policy.publicOnly,
      Some(mailer),
      SecretBox("test-secret-0123456789-abcdefghijkl"),
      cfg
    )
    val notifier = new NotifyService(forms, e.users, targets, None, Some(mailer), None, cfg)
    val sub = newSub
    for {
      _ <- forms.processOutbox(1000)(_ => IO.pure(OutboxResult.Skip("前のテストの残り")))
      owner <- e.users.upsert(newSub, "持ち主", Some("owner@example.com"), None)
      editor <- e.users.upsert(sub, "編集者", Some("editor@example.com"), None)
      f0 <- forms.create(owner.id, "問い合わせ", "", List(QuestionDto("name", QuestionKind.Short, "お名前")))
      f <- forms.update(
        f0.id,
        None,
        None,
        Some(FormStatus.Open),
        Some(FormAccess.Anyone),
        None,
        None,
        None,
        Some(FormNotifyDto(inApp = true, mail = true)),
        Some(List(editor.id))
      ).map(_.get)
      _ <- e.h.revoked(sub, "access_removed")
      r <- forms.submit(f.id, None, Map("name" -> "田中".asJson)).map(_.toOption.get)
      _ <- notifier.responseArrived(f, r, None)
      queued <- Ref.of[IO, List[Option[UUID]]](Nil)
      _ <- forms.processOutbox(1000)(row => queued.update(row.userId :: _).as(OutboxResult.Sent))
      to <- queued.get
      inApp <- forms.notifications(editor.id, unreadOnly = true, 10).map(_.items.size)
      status <- forms.find(f.id).map(_.map(_.status))
    } yield {
      assertEquals(to, List(Some(owner.id)))
      assertEquals(inApp, 1)
      assertEquals(status, Some(FormStatus.Open))
    }
  }

  withDb("IdP で止めた人は、新しく共同編集者に加えられない（すでにいる人は残す. 戻すと加えられる）") { xa =>
    val e = env(xa)
    val forms = new FormStore(xa)
    val sub = newSub
    def setEditors(f: FormRow, ids: List[UUID]) =
      forms.update(f.id, None, None, None, None, None, None, None, None, Some(ids)) *>
        forms.editors(f.id).map(_.map(_.id))
    for {
      owner <- e.users.upsert(newSub, "持ち主", None, None)
      kept <- e.users.upsert(newSub, "いる人", None, None)
      added <- e.users.upsert(sub, "加える人", None, None)
      f <- forms.create(owner.id, "共同編集", "", Nil)
      _ <- setEditors(f, List(kept.id)).map(assertEquals(_, List(kept.id)))
      _ <- e.h.revoked(sub, "disabled")
      _ <- e.h.revoked(kept.sub, "disabled")
      _ <- setEditors(f, List(kept.id, added.id)).map(assertEquals(_, List(kept.id), "止めた人は加えない. いる人は残す"))
      _ <- e.h.restored(sub)
      _ <- setEditors(f, List(kept.id, added.id)).map(ids => assertEquals(ids.toSet, Set(kept.id, added.id)))
    } yield ()
  }

  // ---------------------------------------------------------------- 受け口

  private def post(token: String) =
    Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm("user_update_token" -> token))

  withDb("/auth/user-events がつながっていて、偽の JWT は 401 で、止めない（OIDC が無ければ受け口も無い）") { xa =>
    val e = env(xa)
    val sub = newSub
    for {
      oidc <- FakeIdp.oidc
      u <- e.users.upsert(sub, "偽の知らせ", None, None)
      res <- UserEventRoutes.optional(Some(oidc), e.h).orNotFound.run(post(FakeIdp.revoked(sub, forged = true)))
      none <- UserEventRoutes.optional(None, e.h).orNotFound.run(post(FakeIdp.revoked(sub, forged = true)))
      user <- e.users.find(u.id)
    } yield {
      assertEquals(res.status, Status.Unauthorized)
      assertEquals(none.status, Status.NotFound)
      assertEquals(user.map(_.active), Some(true))
    }
  }

  withDb("/auth/user-events: 確かめた知らせで、止める・戻すが呼ばれる") { xa =>
    val e = env(xa)
    val sub = newSub
    def send(ev: UserEvent) = sbirds.http.UserEventRoutes.of(_ => IO.pure(Right(ev)), e.h).orNotFound.run(post("x"))
    for {
      u <- e.users.upsert(sub, "知らせの人", None, None)
      r1 <- send(UserEvent.Revoked(sub, "access_removed"))
      stopped <- e.users.find(u.id).map(_.map(_.idpRevoked))
      reason <-
        sql"select idp_revoked_reason from app_user where id = ${u.id}".query[Option[String]].unique.transact(xa)
      r2 <- send(UserEvent.Updated(sub, Json.obj()))
      back <- e.users.find(u.id).map(_.map(_.idpRevoked))
    } yield {
      assertEquals((r1.status, r2.status), (Status.NoContent, Status.NoContent))
      assertEquals(stopped, Some(true))
      assertEquals(reason, Some("access_removed"))
      assertEquals(back, Some(false))
    }
  }

  withDb("値の変更の知らせで、名前・メールアドレス・画像をログインを待たずに合わせる") { xa =>
    val e = env(xa)
    e.users.upsert(newSub, "名前を変える人", None, None).flatMap(u => sbirds.testkit.IdpUpdatedCheck(xa, e.h, u.sub))
  }
}
