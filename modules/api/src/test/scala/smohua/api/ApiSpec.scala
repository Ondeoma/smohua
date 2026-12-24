package smohua.api

import sbirds.db.*
import sbirds.links.IntegrationTokenStore
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import sbirds.auth.Crypto
import smohua.auth.{ApiKeys, SecretBox}
import smohua.core.User
import smohua.db.*
import sbirds.mail.{Mail, Mailer}
import smohua.shared.*

import java.util.UUID

/** REST API・MCP・通知を、ルートを通して確かめる（DB が要る）。stui とメールは偽物に差し替える。 */
class ApiSpec extends DbSuite {

  private val cfg = ApiConfig(
    Set.empty,
    cookieSecure = false,
    "https://smohua.example.com",
    mail = true,
    stui = Some(sbirds.links.LinkConfig(
      "stui",
      "https://stui.example.com",
      "https://stui.example.com",
      "smohua",
      "secret-secret-secret",
      "read write"
    ))
  )

  /** 通知先へ送ってよい宛先（テストでは名前を引かずに済むよう、ホスト名で許す）。 */
  private val hookPolicy = sbirds.net.NetGuard.Policy.allowList(List("hooks.example.com")).toOption.get

  /** 通知先（受信 Webhook・Webhook）に届いた要求（パス・ヘッダー・本文）。 */
  private final case class Hooked(path: String, headers: Map[String, String], body: String)

  private final case class Env(app: HttpApp[IO],
                               users: UserStore,
                               forms: FormStore,
                               tokens: IntegrationTokenStore,
                               box: SecretBox,
                               notifier: NotifyService,
                               stuiCalls: Ref[IO, List[(String, Json)]],
                               mails: Ref[IO, List[Mail]],
                               targets: TargetService,
                               targetStore: TargetStore,
                               hooks: Ref[IO, List[Hooked]])

  private def env(xa: doobie.Transactor[IO]): IO[Env] =
    (
      Ref.of[IO, List[(String, Json)]](Nil),
      Ref.of[IO, List[Mail]](Nil),
      EventFeed(new FormStore(xa)),
      Ref.of[IO, List[Hooked]](Nil)
    ).mapN {
      (calls, mails, feed, hooks) =>
        val users = new UserStore(xa); val forms = new FormStore(xa); val activity = new ActivityStore(xa);
        val tokens = new IntegrationTokenStore(xa)
        val box = SecretBox("test-secret-0123456789-abcdefghijkl")
        // 偽の stui: トークンが "revoked" なら 401
        val stui = Client.fromHttpApp(HttpRoutes.of[IO] {
          case req @ POST -> Root / "api" / "apps" / "notify" =>
            val token = req.headers.get[Authorization].collect { case Authorization(Credentials.Token(_, t)) =>
              t
            }.getOrElse("")
            if token == "revoked" then IO.pure(Response[IO](Status.Unauthorized))
            else req.as[Json].flatMap(j => calls.update(_ :+ (token -> j))) *> Created(Json.obj())
        }.orNotFound)
        val mailer = new Mailer {
          def send(m: Mail): IO[Unit] = mails.update(_ :+ m)
        }
        // 偽の通知先: 届いた要求を覚えて 200 を返す
        val hookHttp = Client.fromHttpApp(HttpApp[IO](req =>
          req.bodyText.compile.string.flatMap(b =>
            hooks.update(_ :+
              Hooked(req.uri.path.renderString, req.headers.headers.map(h => h.name.toString -> h.value).toMap, b))
          ).as(Response[IO](Status.Ok))
        ))
        val sess = new SessionAuth(users, cfg)
        val stuiClient =
          cfg.stui.map(c => new sbirds.links.StuiClient(new sbirds.links.LinkClient(c, stui, tokens, box)))
        val targetStore = new TargetStore(xa)
        val targets = new TargetService(targetStore, forms, hookHttp, hookPolicy, Some(mailer), box, cfg)
        val notifier = new NotifyService(forms, users, targets, stuiClient, Some(mailer), None, cfg)
        val svc = new FormService(forms, notifier, activity, cfg)
        val rest = new UserRoutes(users, activity, sbirds.auth.IdpDirectory.none, sess).routes <+>
          new FormRoutes(forms, svc, sess).routes <+>
          new StreamRoutes(feed, sess).routes <+> new FormTargetRoutes(svc, targets, activity, sess).routes
        Env(
          (rest <+> new McpRoutes(rest, sess, cfg.publicUrl).routes).orNotFound,
          users,
          forms,
          tokens,
          box,
          notifier,
          calls,
          mails,
          targets,
          targetStore,
          hooks
        )
    }

  private def key(e: Env, u: User, scopes: List[String] = List("read", "write")): IO[String] = {
    val (k, prefix) = ApiKeys.generate()
    e.users.createKey(u.id, "test", prefix, Crypto.sha256(k), scopes, None).as(k)
  }

  /** 画面のセッション（Cookie）で呼ぶ. */
  private def web(e: Env, u: User, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] =
    new SessionAuth(e.users, cfg).issue(u).flatMap { ck =>
      val r = Request[IO](method, Uri.unsafeFromString(path)).addCookie(cfg.cookieName, ck.content)
        .putHeaders("Origin" -> cfg.publicUrl)
      e.app.run(body.fold(r)(r.withEntity(_))).flatMap(x =>
        x.bodyText.compile.string.map(s => x.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
      )
    }

  private def call(e: Env,
                   method: Method,
                   path: String,
                   key: Option[String],
                   body: Option[Json] = None): IO[(Status, Json)] = {
    val r0 = Request[IO](method, Uri.unsafeFromString(path))
    val r1 = key.fold(r0)(k => r0.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k))))
    e.app.run(body.fold(r1)(r1.withEntity(_))).flatMap(r =>
      r.bodyText.compile.string.map(s => r.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
    )
  }

  private val questions = Json.arr(
    Json.obj("id" -> "name".asJson, "kind" -> "short".asJson, "label" -> "お名前".asJson, "required" -> true.asJson),
    Json.obj(
      "id" -> "day".asJson,
      "kind" -> "multi".asJson,
      "label" -> "参加できる日".asJson,
      "options" -> List("月", "火").asJson
    )
  )

  private def id(j: Json): String = j.hcursor.get[String]("id").getOrElse(fail(s"id がありません: ${j.noSpaces}"))

  /** 送信待ちを処理する（自分のテストの分が送られるまで何度か）。 */
  private def drain(e: Env): IO[Unit] =
    e.forms.processOutbox(1000)(_ => IO.pure(OutboxResult.Skip("前のテストの残り"))).void *>
      e.targetStore.processDeliveries(1000)(_ => IO.pure((OutboxResult.Skip("前のテストの残り"), None))).void

  withDb("フォームを作る → 公開する → 回答する → 一覧・集計・CSV で見る") { xa =>
    for {
      e <- env(xa)
      owner <- newUser(e.users, "持ち主"); other <- newUser(e.users, "回答者")
      ko <- key(e, owner); ku <- key(e, other); kr <- key(e, owner, List("read"))
      none <- call(e, Method.GET, "/api/forms", None)
      _ = assertEquals(none._1, Status.Unauthorized)
      c <- call(
        e,
        Method.POST,
        "/api/forms",
        Some(ko),
        Some(Json.obj("title" -> "懇親会の出欠".asJson, "questions" -> questions))
      )
      _ = assertEquals(c._1, Status.Created)
      fid = id(c._2)
      // 下書きは、ほかの人には見えない・回答できない
      _ <- call(e, Method.GET, s"/api/public/forms/$fid", Some(ku)).map(r => assertEquals(r._1, Status.NotFound))
      _ <- call(e, Method.GET, s"/api/public/forms/$fid", Some(ko)).map(r => assertEquals(r._1, Status.Ok))
      // 参照専用のキーでは変えられない
      _ <- call(e, Method.PATCH, s"/api/forms/$fid", Some(kr), Some(Json.obj("status" -> "open".asJson))).map(r =>
        assertEquals(r._1, Status.Forbidden)
      )
      // 匿名のフォームに「1人1回」は付けられない
      bad <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj("access" -> "anyone".asJson, "oneResponse" -> true.asJson))
      )
      _ = assertEquals(bad._1, Status.BadRequest)
      o <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj("status" -> "open".asJson, "oneResponse" -> true.asJson, "confirmation" -> "ありがとうございました".asJson))
      )
      _ = assertEquals((o._1, o._2.hcursor.get[String]("status")), (Status.Ok, Right("open")))
      // ログインが要るフォーム: ログインしていなければ質問を見せず、回答も受けない
      p0 <- call(e, Method.GET, s"/api/public/forms/$fid", None)
      _ = assertEquals(
        (p0._2.hcursor.get[Boolean]("needLogin"), p0._2.hcursor.get[List[Json]]("questions").map(_.size)),
        (Right(true), Right(0))
      )
      _ <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        None,
        Some(Json.obj("answers" -> Json.obj("name" -> "x".asJson)))
      ).map(r => assertEquals(r._1, Status.Unauthorized))
      // 必須の質問が空・選択肢にない値
      inv <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        Some(ku),
        Some(Json.obj("answers" -> Json.obj("day" -> List("日").asJson)))
      )
      _ = assertEquals(inv._1, Status.BadRequest)
      ok <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        Some(ku),
        Some(Json.obj("answers" -> Json.obj("name" -> "佐藤".asJson, "day" -> List("火", "月").asJson)))
      )
      _ = assertEquals((ok._1, ok._2.hcursor.get[String]("confirmation")), (Status.Created, Right("ありがとうございました")))
      again <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        Some(ku),
        Some(Json.obj("answers" -> Json.obj("name" -> "佐藤".asJson)))
      )
      _ = assertEquals(again._1, Status.Conflict)
      _ <- call(e, Method.GET, s"/api/public/forms/$fid", Some(ku)).map(r =>
        assertEquals(r._2.hcursor.get[Boolean]("answered"), Right(true))
      )
      // 回答は、持ち主だけが見られる
      _ <- call(e, Method.GET, s"/api/forms/$fid/responses", Some(ku)).map(r => assertEquals(r._1, Status.NotFound))
      rs <- call(e, Method.GET, s"/api/forms/$fid/responses", Some(kr))
      _ = assertEquals(rs._2.hcursor.get[Int]("total"), Right(1))
      r0 = rs._2.hcursor.downField("responses").downArray
      _ = assertEquals(
        (r0.downField("respondent").get[String]("name"), r0.downField("answers").get[List[String]]("day")),
        (Right("回答者"), Right(List("月", "火")))
      )
      sm <- call(e, Method.GET, s"/api/forms/$fid/summary", Some(ko))
      _ = assertEquals(
        sm._2.as[FormSummaryStatsDto].map(s => (s.total, s.questions.find(_.id == "day").map(_.counts))),
        Right((1, Some(List(CountDto("月", 1), CountDto("火", 1)))))
      )
      // CSV は BOM 付きの UTF-8（Excel で開けるように）
      csv <- e.app.run(Request[IO](
        Method.GET,
        Uri.unsafeFromString(s"/api/forms/$fid/responses.csv")
      ).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, ko))))
        .flatMap(_.body.compile.to(Array)).map(new String(_, "UTF-8"))
      _ = assert(csv.startsWith("\uFEFF番号,回答日時,回答者,お名前,参加できる日\r\n") && csv.contains(",回答者,佐藤,月、火\r\n"), csv)
      // 連携サービス向け: 見られるものだけ
      lk <- call(
        e,
        Method.POST,
        "/api/forms/lookup",
        Some(kr),
        Some(Json.obj("ids" -> List(fid, UUID.randomUUID().toString).asJson))
      )
      _ = assertEquals(
        lk._2.hcursor.downField("forms").as[List[Json]].map(_.map(f =>
          (id(f), f.hcursor.get[Int]("responses").getOrElse(-1))
        )),
        Right(List((fid, 1)))
      )
      _ <- call(e, Method.POST, "/api/forms/lookup", Some(ku), Some(Json.obj("ids" -> List(fid).asJson))).map(r =>
        assertEquals(r._2.hcursor.downField("forms").as[List[Json]], Right(Nil))
      )
      // 締め切ったら回答できない
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj("status" -> "closed".asJson, "oneResponse" -> false.asJson))
      )
      _ <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        Some(ku),
        Some(Json.obj("answers" -> Json.obj("name" -> "佐藤".asJson)))
      ).map(r => assertEquals(r._1, Status.Conflict))
      _ <- call(e, Method.DELETE, s"/api/forms/$fid", Some(ko)).map(r => assertEquals(r._1, Status.NoContent))
    } yield ()
  }

  withDb("通知: 持ち主と編集できる人に、画面内の通知を出す") { xa =>
    for {
      e <- env(xa)
      _ <- drain(e)
      owner <- newUser(e.users, "持ち主"); editor <- newUser(e.users, "編集者")
      ko <- key(e, owner)
      _ <- e.tokens.saveToken(
        owner.id,
        "stui",
        e.box.encrypt("owner-token", sbirds.links.LinkClient.tokenContext(owner.id, "stui"))
      )
      _ <- e.tokens.saveToken(
        editor.id,
        "stui",
        e.box.encrypt("revoked", sbirds.links.LinkClient.tokenContext(editor.id, "stui"))
      )
      c <- call(
        e,
        Method.POST,
        "/api/forms",
        Some(ko),
        Some(Json.obj("title" -> "問い合わせ".asJson, "questions" -> questions))
      )
      fid = id(c._2)
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj(
          "status" -> "open".asJson,
          "access" -> "anyone".asJson,
          "editorIds" -> List(editor.id).asJson,
          "notice" -> FormNotifyDto(inApp = true, mail = true, stui = true).asJson
        ))
      ).map(r => assertEquals(r._1, Status.Ok))
      f <- e.forms.find(UUID.fromString(fid)).map(_.get)
      // 匿名の回答（だれが答えたかは記録しない）
      r <- e.forms.submit(f.id, None, Map("name" -> "田中".asJson)).map(_.toOption.get)
      _ <- e.notifier.responseArrived(f, r, None)
      _ <- List(owner, editor).traverse_(u =>
        e.forms.notifications(u.id, unreadOnly = true, 10).map(l =>
          assertEquals(
            l.items.map(n => (n.title, n.body, n.link)),
            List(("「問い合わせ」に回答が届きました", "お名前: 田中", s"/forms/$fid/responses"))
          )
        )
      )
      _ <- drain(e)
    } yield ()
  }

  withDb("通知のワーカー: メールと stui に送り、切れた連携は外す") { xa =>
    for {
      e <- env(xa)
      _ <- drain(e)
      owner <- newUser(e.users, "持ち主"); editor <- newUser(e.users, "編集者")
      _ <- e.tokens.saveToken(
        owner.id,
        "stui",
        e.box.encrypt("owner-token", sbirds.links.LinkClient.tokenContext(owner.id, "stui"))
      )
      _ <- e.tokens.saveToken(
        editor.id,
        "stui",
        e.box.encrypt("revoked", sbirds.links.LinkClient.tokenContext(editor.id, "stui"))
      )
      f0 <- e.forms.create(owner.id, "問い合わせ", "", List(QuestionDto("name", QuestionKind.Short, "お名前")))
      f <- e.forms.update(
        f0.id,
        None,
        None,
        Some(FormStatus.Open),
        Some(FormAccess.Anyone),
        None,
        None,
        None,
        Some(FormNotifyDto(inApp = false, mail = true, stui = true)),
        Some(List(editor.id))
      ).map(_.get)
      r <- e.forms.submit(f.id, None, Map("name" -> "田中".asJson)).map(_.toOption.get)
      _ <- e.notifier.responseArrived(f, r, None)
      _ <- e.forms.notifications(owner.id, unreadOnly = false, 10).map(l => assertEquals(l.items, Nil)) // inApp を切っている
      fiber <- e.notifier.outboxLoop.start
      _ <-
      (IO.sleep(scala.concurrent.duration.DurationInt(500).millis) *>
        (e.mails.get, e.stuiCalls.get, e.tokens.token(editor.id, "stui")).tupled)
        .iterateUntil((m, s, t) => m.size >= 2 && s.nonEmpty && t.isEmpty).timeout(
          scala.concurrent.duration.DurationInt(40).seconds
        )
      _ <- fiber.cancel
      mails <- e.mails.get
      _ = assertEquals(mails.map(_.to).toSet, Set(owner.email.get, editor.email.get))
      _ = assert(mails.head.subject == "[smohua] 「問い合わせ」に回答が届きました" &&
        mails.head.body.contains(s"https://smohua.example.com/forms/${f.id}/responses"))
      calls <- e.stuiCalls.get
      _ = assertEquals(calls.map(_._1), List("owner-token"))
      _ = assertEquals(
        calls.head._2.hcursor.get[String]("url"),
        Right(s"https://smohua.example.com/forms/${f.id}/responses")
      )
      // チャンネルに出す設定なら、持ち主の連携で1回だけ
      _ <- e.forms.update(
        f.id,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        Some(FormNotifyDto(inApp = false, stui = true, stuiChannel = "受付")),
        None
      )
      g <- e.forms.find(f.id).map(_.get)
      // 続けて届いた回答は、5分の間は stui・メールで知らせない
      r2 <- e.forms.submit(f.id, None, Map("name" -> "鈴木".asJson)).map(_.toOption.get)
      _ <- e.notifier.responseArrived(g, r2, None)
      quiet <- Ref.of[IO, Int](0)
      _ <- e.forms.processOutbox(100)(_ => quiet.update(_ + 1).as(OutboxResult.Sent))
      _ <- quiet.get.map(assertEquals(_, 0))
      // 前の回答を消すと、その写し（送信待ち）も消えるので、次の回答はまた知らせる
      _ <- List(r, r2).traverse_(x => e.forms.deleteResponse(f.id, x.id))
      r3 <- e.forms.submit(f.id, None, Map("name" -> "佐藤".asJson)).map(_.toOption.get)
      _ <- e.notifier.responseArrived(g, r3, None)
      n <- Ref.of[IO, List[Json]](Nil)
      _ <- e.forms.processOutbox(100)(row => n.update(_ :+ row.payload).as(OutboxResult.Sent))
      _ <- n.get.map(ps => assertEquals(ps.map(_.hcursor.get[String]("channel")), List(Right("受付"))))
    } yield ()
  }

  withDb("編集できる人: 回答・lookup は見られるが、編集できる人と stui のチャンネルは変えられない。CSV は古い順") { xa =>
    for {
      e <- env(xa)
      owner <- newUser(e.users, "持ち主"); editor <- newUser(e.users, "編集者"); other <- newUser(e.users, "他人")
      ko <- key(e, owner); ke <- key(e, editor); kx <- key(e, other)
      c <-
        call(e, Method.POST, "/api/forms", Some(ko), Some(Json.obj("title" -> "名簿".asJson, "questions" -> questions)))
      fid = id(c._2)
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj(
          "status" -> "open".asJson,
          "access" -> "anyone".asJson,
          "editorIds" -> List(editor.id).asJson,
          "notice" -> FormNotifyDto(stui = true, stuiChannel = "総務").asJson
        ))
      ).map(r => assertEquals(r._1, Status.Ok))
      // 編集できる人: 同じチャンネルのままなら、ほかの設定は変えられる
      same <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ke),
        Some(Json.obj("notice" -> FormNotifyDto(mail = true, stui = true, stuiChannel = " 総務 ").asJson))
      )
      _ = assertEquals(same._1, Status.Ok, same._2.noSpaces)
      ch <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ke),
        Some(Json.obj("notice" -> FormNotifyDto(stui = true, stuiChannel = "雑談").asJson))
      )
      _ = assertEquals(ch._1, Status.BadRequest)
      _ <-
        call(e, Method.PATCH, s"/api/forms/$fid", Some(ke), Some(Json.obj("editorIds" -> List(other.id).asJson))).map(
          r => assertEquals(r._1, Status.BadRequest)
        )
      _ <- e.forms.find(UUID.fromString(fid)).map(f => assertEquals(f.map(_.notice.stuiChannel), Some("総務")))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj("notice" -> FormNotifyDto(stui = true, stuiChannel = "雑談").asJson))
      ).map(r => assertEquals(r._1, Status.Ok))
      // lookup: 編集できる人には見え、他人には見えない（並びは頼んだ順）
      c2 <- call(e, Method.POST, "/api/forms", Some(ke), Some(Json.obj("title" -> "編集者のフォーム".asJson)))
      ids = List(id(c2._2), fid, UUID.randomUUID().toString)
      _ <- call(e, Method.POST, "/api/forms/lookup", Some(ke), Some(Json.obj("ids" -> ids.asJson)))
        .map(r => assertEquals(r._2.hcursor.downField("forms").as[List[Json]].map(_.map(id)), Right(ids.take(2))))
      _ <- call(e, Method.POST, "/api/forms/lookup", Some(kx), Some(Json.obj("ids" -> ids.asJson)))
        .map(r => assertEquals(r._2.hcursor.downField("forms").as[List[Json]], Right(Nil)))
      // CSV は古い順（式になる値は無害化する）
      _ <- List("一番目", "=二番目").traverse_(n =>
        call(
          e,
          Method.POST,
          s"/api/public/forms/$fid/responses",
          None,
          Some(Json.obj("answers" -> Json.obj("name" -> n.asJson)))
        )
      )
      csv <- e.app.run(Request[IO](
        Method.GET,
        Uri.unsafeFromString(s"/api/forms/$fid/responses.csv")
      ).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, ke))))
        .flatMap(_.body.compile.to(Array)).map(new String(_, "UTF-8"))
      _ = assert(csv.indexOf("一番目") > 0 && csv.indexOf("一番目") < csv.indexOf("'=二番目"), csv)
      _ <- drain(e)
    } yield ()
  }

  withDb("回答を見るだけの人: 回答・集計・CSV は見られるが、変えられない・消せない・共有を変えられない") { xa =>
    for {
      e <- env(xa)
      owner <- newUser(e.users, "持ち主"); editor <- newUser(e.users, "編集者"); viewer <- newUser(e.users, "見るだけ")
      other <- newUser(e.users, "他人")
      ko <- key(e, owner); ke <- key(e, editor); kv <- key(e, viewer)
      c <-
        call(e, Method.POST, "/api/forms", Some(ko), Some(Json.obj("title" -> "名簿".asJson, "questions" -> questions)))
      fid = id(c._2)
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj(
          "status" -> "open".asJson,
          "editorIds" -> List(editor.id).asJson,
          "viewerIds" -> List(viewer.id).asJson
        ))
      ).map(r => assertEquals(r._1, Status.Ok, r._2.noSpaces))
      _ <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        Some(ko),
        Some(Json.obj("answers" -> Json.obj("name" -> "一番目".asJson)))
      ).map(r => assertEquals(r._1, Status.Created))
      // 見られる: フォーム（役割は viewer・変えられない）・回答の一覧・集計・CSV・一覧・lookup
      g <- call(e, Method.GET, s"/api/forms/$fid", Some(kv))
      _ = assertEquals(
        (g._1, g._2.hcursor.get[String]("role"), g._2.hcursor.get[Boolean]("canEdit")),
        (Status.Ok, Right(FormRole.Viewer), Right(false))
      )
      _ <- call(e, Method.GET, s"/api/forms/$fid", Some(ko)).map(r =>
        assertEquals(
          r._2.as[FormDto].map(f => (f.role, f.canEdit, f.editors.map(_.id), f.viewers.map(_.id))),
          Right((FormRole.Owner, true, List(editor.id), List(viewer.id)))
        )
      )
      rs <- call(e, Method.GET, s"/api/forms/$fid/responses", Some(kv))
      _ = assertEquals((rs._1, rs._2.hcursor.get[Int]("total")), (Status.Ok, Right(1)))
      rid = rs._2.hcursor.downField("responses").downArray.get[String]("id").getOrElse(fail("回答がありません"))
      _ <- call(e, Method.GET, s"/api/forms/$fid/summary", Some(kv)).map(r => assertEquals(r._1, Status.Ok))
      csv <- e.app.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/forms/$fid/responses.csv"))
        .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, kv))))
      _ = assertEquals(csv.status, Status.Ok)
      _ <- csv.body.compile.to(Array).map(b => assert(new String(b, "UTF-8").contains("一番目")))
      _ <- call(e, Method.GET, "/api/forms", Some(kv)).map(r =>
        assertEquals(
          r._2.as[List[FormSummaryDto]].map(_.find(_.id.toString == fid).map(_.role)),
          Right(Some(FormRole.Viewer))
        )
      )
      _ <- call(e, Method.POST, "/api/forms/lookup", Some(kv), Some(Json.obj("ids" -> List(fid).asJson)))
        .map(r => assertEquals(r._2.hcursor.downField("forms").as[List[Json]].map(_.map(id)), Right(List(fid))))
      // 変えられない: 質問・公開の範囲・見た目・状態・共有。複製・通知先も不可
      _ <- List(
        Json.obj("title" -> "書き換え".asJson),
        Json.obj("questions" -> Json.arr()),
        Json.obj("access" -> "anyone".asJson),
        Json.obj("appearance" -> FormAppearanceDto(css = "body { display: none }").asJson),
        Json.obj("status" -> "closed".asJson),
        Json.obj("viewerIds" -> List(viewer.id, other.id).asJson),
        Json.obj("editorIds" -> List(viewer.id).asJson)
      ).traverse_(b =>
        call(e, Method.PATCH, s"/api/forms/$fid", Some(kv), Some(b)).map(r =>
          assertEquals((r._1, r._2.hcursor.get[String]("code")), (Status.Forbidden, Right("SMOHUA-2017")), b.noSpaces)
        )
      )
      _ <- call(e, Method.POST, s"/api/forms/$fid/duplicate", Some(kv)).map(r => assertEquals(r._1, Status.Forbidden))
      _ <- call(e, Method.GET, s"/api/forms/$fid/targets", Some(kv)).map(r => assertEquals(r._1, Status.Forbidden))
      // 消せない: 回答・フォーム
      _ <- call(e, Method.DELETE, s"/api/forms/$fid/responses/$rid", Some(kv)).map(r =>
        assertEquals(r._1, Status.Forbidden)
      )
      _ <- call(e, Method.DELETE, s"/api/forms/$fid", Some(kv)).map(r => assertEquals(r._1, Status.Forbidden))
      f <- e.forms.find(UUID.fromString(fid)).map(_.getOrElse(fail("フォームが消えた")))
      _ = assertEquals((f.title, f.access, f.status, f.questions.size), ("名簿", FormAccess.Login, FormStatus.Open, 2))
      _ <- call(e, Method.GET, s"/api/forms/$fid/responses", Some(ko)).map(r =>
        assertEquals(r._2.hcursor.get[Int]("total"), Right(1))
      )
      _ <- e.forms.viewers(UUID.fromString(fid)).map(vs => assertEquals(vs.map(_.id), List(viewer.id)))
      _ <- e.forms.editors(UUID.fromString(fid)).map(es => assertEquals(es.map(_.id), List(editor.id)))
      // 編集できる人も、見るだけの人は変えられない（共有は持ち主と管理者だけ）
      _ <- call(e, Method.PATCH, s"/api/forms/$fid", Some(ke), Some(Json.obj("viewerIds" -> List(other.id).asJson)))
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SMOHUA-2010")))
      // 持ち主が外すと、見られなくなる
      _ <- call(e, Method.PATCH, s"/api/forms/$fid", Some(ko), Some(Json.obj("viewerIds" -> List.empty[UUID].asJson)))
        .map(r => assertEquals(r._1, Status.Ok))
      _ <- call(e, Method.GET, s"/api/forms/$fid/responses", Some(kv)).map(r => assertEquals(r._1, Status.NotFound))
      _ <- drain(e)
    } yield ()
  }

  withDb("MCP: ツールの一覧・フォームの作成から回答の取得まで") { xa =>
    def rpc(e: Env, k: String, method: String, params: Json = Json.obj()): IO[Json] =
      call(
        e,
        Method.POST,
        "/mcp",
        Some(k),
        Some(Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 1.asJson, "method" -> method.asJson, "params" -> params))
      ).map(_._2)
    def tool(e: Env, k: String, name: String, args: Json): IO[(Boolean, String)] =
      rpc(e, k, "tools/call", Json.obj("name" -> name.asJson, "arguments" -> args)).map { j =>
        val c = j.hcursor.downField("result")
        (
          c.get[Boolean]("isError").getOrElse(true),
          c.downField("content").downArray.get[String]("text").getOrElse(j.noSpaces)
        )
      }
    for {
      e <- env(xa)
      u <- newUser(e.users, "山田"); k <- key(e, u); kr <- key(e, u, List("read"))
      _ <- call(e, Method.POST, "/mcp", None, Some(Json.obj())).map(r => assertEquals(r._1, Status.Unauthorized))
      init <- rpc(e, k, "initialize", Json.obj("protocolVersion" -> "2025-06-18".asJson))
      _ = assertEquals(init.hcursor.downField("result").downField("serverInfo").get[String]("name"), Right("smohua"))
      tl <- rpc(e, k, "tools/list")
      names = tl.hcursor.downField(
        "result"
      ).downField("tools").as[List[Json]].getOrElse(Nil).flatMap(_.hcursor.get[String]("name").toOption)
      _ = assert(
        List(
          "list_forms",
          "get_form",
          "list_responses",
          "get_summary",
          "create_form",
          "set_form_status",
          "submit_response",
          "call_api"
        ).forall(names.contains),
        names
      )
      title = s"MCP の試験 ${UUID.randomUUID().toString.take(8)}"
      ro <- tool(e, kr, "create_form", Json.obj("title" -> title.asJson))
      _ = assert(ro._1 && ro._2.contains("参照専用"))
      // id を省いた質問には q1, q2… が付く
      c <- tool(
        e,
        k,
        "create_form",
        Json.obj(
          "title" -> title.asJson,
          "questions" -> Json.arr(
            Json.obj("kind" -> "single".asJson, "label" -> "色".asJson, "options" -> List("赤", "青").asJson),
            Json.obj("kind" -> "long".asJson, "label" -> "理由".asJson)
          )
        )
      )
      _ = assert(!c._1, c._2)
      _ <- tool(e, k, "set_form_status", Json.obj("form" -> title.asJson, "status" -> "open".asJson)).map(r =>
        assert(!r._1 && r._2.contains("/f/"), r._2)
      )
      _ <- tool(
        e,
        k,
        "submit_response",
        Json.obj("form" -> title.asJson, "answers" -> Json.obj("q1" -> "青".asJson, "q2" -> "空の色".asJson))
      ).map(r => assert(!r._1, r._2))
      _ <-
        tool(e, k, "submit_response", Json.obj("form" -> title.asJson, "answers" -> Json.obj("q1" -> "緑".asJson))).map(
          r => assert(r._1 && r._2.contains("選択肢"), r._2)
        )
      l <- tool(e, kr, "list_forms", Json.obj("query" -> title.asJson))
      _ = assert(l._2.contains(s"- $title（受付中）回答 1 件・質問 2 個"), l._2)
      rs <- tool(e, kr, "list_responses", Json.obj("form" -> title.asJson))
      _ = assert(rs._2.contains("全 1 件") && rs._2.contains("  色: 青") && rs._2.contains("  理由: 空の色"), rs._2)
      sm <- tool(e, kr, "get_summary", Json.obj("form" -> title.asJson))
      _ = assert(sm._2.contains("- 色（1つ選ぶ・回答 1）: 赤: 0、青: 1"), sm._2)
      _ <- tool(e, kr, "get_form", Json.obj("form" -> "どこにもない題名のフォーム".asJson)).map(r => assert(r._1))
    } yield ()
  }

  withDb("APIキーの発行: 名前は100文字まで、有効期限は3650日まで（大きすぎる日数で落ちない）") { xa =>
    for {
      e <- env(xa)
      u <- newUser(e.users, "鍵の人")
      ck <- new SessionAuth(e.users, cfg).issue(u)
      post = (body: Json) =>
        e.app.run(Request[IO](
          Method.POST,
          uri"/api/me/api-keys"
        ).addCookie(cfg.cookieName, ck.content).withEntity(body)).map(_.status)
      long <- post(Json.obj("name" -> ("あ" * 101).asJson, "scopes" -> List("read").asJson))
      huge <- post(Json.obj(
        "name" -> "長すぎる期限".asJson,
        "scopes" -> List("read").asJson,
        "expiresInDays" -> Int.MaxValue.asJson
      ))
      good <- post(Json.obj("name" -> "ふつう".asJson, "scopes" -> List("read").asJson, "expiresInDays" -> 365.asJson))
    } yield assertEquals(List(long, huge, good), List(Status.BadRequest, Status.BadRequest, Status.Created))
  }

  withDb("プッシュの購読は1人あたり新しい20件まで") { xa =>
    val store = new sbirds.push.PushStore(xa, None, maxPerUser = Some(PushRoutes.MaxPerUser))
    for {
      e <- env(xa)
      u <- newUser(e.users, "端末の多い人")
      _ <- (1 to 23).toList.traverse_(i =>
        store.subscribe(
          u.id,
          sbirds.push.Subscription(s"https://fcm.googleapis.com/fcm/send/${UUID.randomUUID()}-$i", "p", "a"),
          None
        )
      )
      n <- store.count(u.id)
    } yield assertEquals(n, PushRoutes.MaxPerUser)
  }

  withDb("認証: キーとセッションでグループも読める・失効やログアウトの後は alive が false・call_api で SSE は呼べない") { xa =>
    for {
      e <- env(xa)
      u <- newUser(e.users, "グループの人")
      g = s"g-${UUID.randomUUID().toString.take(8)}"
      _ <- e.users.syncGroups(u.id, List(g, "a-" + g))
      sess = new SessionAuth(e.users, cfg)
      k <- key(e, u)
      kr = Request[IO](Method.GET, uri"/api/me").putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k)))
      byKey <- sess.fromRequest(kr)
      _ = assertEquals(byKey.map(_.groups.map(_.name)), Some(List("a-" + g, g)))
      ck <- sess.issue(u)
      cr = Request[IO](Method.GET, uri"/api/me").addCookie(cfg.cookieName, ck.content)
      bySession <- sess.fromRequest(cr)
      _ = assertEquals(bySession.map(s => (s.user.id, s.groups.size)), Some((u.id, 2)))
      _ <- (sess.alive(kr), sess.alive(cr)).tupled.map(r => assertEquals(r, (true, true)))
      // call_api から終わらない SSE は呼べない
      sse <- call(
        e,
        Method.POST,
        "/mcp",
        Some(k),
        Some(Json.obj(
          "jsonrpc" -> "2.0".asJson,
          "id" -> 1.asJson,
          "method" -> "tools/call".asJson,
          "params" -> Json.obj(
            "name" -> "call_api".asJson,
            "arguments" -> Json.obj("method" -> "GET".asJson, "path" -> "/api/stream".asJson)
          )
        ))
      )
      _ = assertEquals(sse._2.hcursor.downField("result").get[Boolean]("isError"), Right(true))
      kid <- e.users.keys(u.id).map(_.head.id)
      _ <- e.users.revokeKey(u.id, kid)
      _ <- sess.revoke(cr)
      _ <- (sess.alive(kr), sess.alive(cr)).tupled.map(r => assertEquals(r, (false, false)))
    } yield ()
  }

  withDb("セッションには ID トークンではなく要る項目だけを持つ・前の版が持った ID トークンでもアプリの一覧が読める") { xa =>
    import doobie.implicits.*
    val b64 = (s: String) => java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s.getBytes("UTF-8"))
    val payload = Json.obj(
      "iss" -> "https://idp.example".asJson,
      "aud" -> "smohua".asJson,
      "sub" -> "u1".asJson,
      "email" -> "u1@example.com".asJson,
      "name" -> "項目の人".asJson,
      "sbirds_apps" -> Json.obj("stui" -> "チャット".asJson)
    )
    val jwt = s"${b64("""{"alg":"RS256"}""")}.${b64(payload.noSpaces)}.sig"
    for {
      e <- env(xa)
      u <- newUser(e.users, "項目の人")
      sess = new SessionAuth(e.users, cfg)
      ck <-
        sess.issue(u, Some(sbirds.auth.LoginResult(sbirds.auth.Identity("u1", None, "項目の人", Nil), jwt).sessionClaims))
      hash = Crypto.sha256(ck.content)
      cr = Request[IO](Method.GET, uri"/api/me").addCookie(cfg.cookieName, ck.content)
      stored <- sql"select sso_claims from session where token_hash = $hash".query[Option[String]].unique.transact(xa)
      keys = stored.flatMap(io.circe.parser.parse(_).toOption).flatMap(_.asObject).map(_.keys.toSet)
      _ = assertEquals(keys, Some(Set("iss", "aud", "sub", "sbirds_apps")))
      _ = assert(!stored.exists(s => s.contains("email") || s.contains(".sig")), stored)
      names <- sess.appNames(cr)
      _ = assertEquals(names.get("stui"), Some("チャット"))
      _ = assertEquals(names.get("_sso:aud"), Some("smohua"))
      // 前の版のセッション（ID トークンそのもの）でも同じに読める
      _ <- sql"update session set sso_claims = $jwt where token_hash = $hash".update.run.transact(xa)
      old <- sess.appNames(cr)
      _ = assertEquals(old, names)
      // ログアウトでセッションが消える
      _ <- sess.revoke(cr)
      left <- sql"select count(*) from session where token_hash = $hash".query[Long].unique.transact(xa)
      _ = assertEquals(left, 0L)
    } yield ()
  }

  withDb("通知の既読: ids が読めないときは 400 で、すべて既読にはしない") { xa =>
    for {
      e <- env(xa)
      u <- newUser(e.users, "通知の人")
      k <- key(e, u)
      _ <- e.forms.notify(u.id, "response", None, "知らせ", "", "/")
      bad <-
        call(e, Method.POST, "/api/notifications/read", Some(k), Some(Json.obj("ids" -> List("not-a-uuid").asJson)))
      n <- e.forms.unread(u.id)
      _ <- call(e, Method.POST, "/api/notifications/read", Some(k), Some(Json.obj("ids" -> Json.arr())))
      m <- e.forms.unread(u.id)
    } yield assertEquals((bad._1, n, m), (Status.BadRequest, 1, 0))
  }

  /** 前の形（v1: AAD なし、鍵は SHA-256(salt + APP_SECRET)）の暗号文. */
  private def legacyV1(plain: String): String = {
    val key = java.security.MessageDigest.getInstance("SHA-256")
      .digest(("smohua-secret-box:" + "test-secret-0123456789-abcdefghijkl").getBytes("UTF-8"))
    val iv = Array.fill[Byte](12)(5)
    val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    c.init(
      javax.crypto.Cipher.ENCRYPT_MODE,
      new javax.crypto.spec.SecretKeySpec(key, "AES"),
      new javax.crypto.spec.GCMParameterSpec(128, iv)
    )
    "v1:" + java.util.Base64.getEncoder.encodeToString(iv ++ c.doFinal(plain.getBytes("UTF-8")))
  }

  withDb("通知先の秘密の値: DB には暗号文だけ. 署名の鍵は作ったとき・作り直したときだけ返す. 受信 Webhook の URL は伏せる. 前の形は起動のときに v2 に移す") {
    xa =>
      import doobie.implicits.*
      import doobie.postgres.implicits.*
      def ctx(col: String, id: UUID) = sbirds.auth.SecretBox.context("form_target", col, id)
      type Row = (Option[String], Option[String], Option[String])
      def row(id: UUID): IO[Row] =
        sql"select url, url_enc, secret_enc from form_target where id = $id".query[Row].unique.transact(xa)
      for {
        e <- env(xa)
        isV2 = (v: Option[String]) => v.exists(_.startsWith(e.box.currentPrefix))
        owner <- newUser(e.users, "鍵の持ち主")
        ko <- key(e, owner)
        c <-
          call(e, Method.POST, "/api/forms", Some(ko), Some(Json.obj("title" -> "鍵".asJson, "questions" -> Json.arr())))
        base = s"/api/forms/${id(c._2)}/targets"
        chatUrl = "https://hooks.example.com/hooks/secret-token-1"
        chat <- call(
          e,
          Method.POST,
          base,
          Some(ko),
          Some(FormTargetReq("チャット", TargetKind.ChatHook, url = Some(chatUrl)).asJson)
        )
        chatId = UUID.fromString(id(chat._2))
        // 受信 Webhook の URL は伏せて返す
        _ = assertEquals(chat._2.hcursor.get[String]("url").toOption, Some("https://hooks.example.com/…en-1"))
        wh <- call(
          e,
          Method.POST,
          base,
          Some(ko),
          Some(FormTargetReq("基幹", TargetKind.Webhook, url = Some("https://hooks.example.com/wh")).asJson)
        )
        whId = UUID.fromString(id(wh._2))
        secret = wh._2.hcursor.get[String]("secret").getOrElse(fail(wh._2.noSpaces))
        // 一覧では署名の鍵を返さない
        all <- call(e, Method.GET, base, Some(ko))
        _ = assert(all._2.asArray.get.forall(_.hcursor.get[String]("secret").isLeft), all._2.noSpaces)
        _ = assert(!all._2.noSpaces.contains("secret-token-1"), all._2.noSpaces)
        // DB には暗号文（v2）だけ
        r1 <- row(chatId)
        _ = assert(r1._1.isEmpty && isV2(r1._2), r1)
        _ = assertEquals(r1._2.flatMap(e.box.decrypt(_, ctx("url_enc", chatId))), Some(chatUrl))
        r2 <- row(whId)
        _ = assert(r2._1.isEmpty && isV2(r2._2) && isV2(r2._3), r2)
        _ = assertEquals(r2._3.flatMap(e.box.decrypt(_, ctx("secret_enc", whId))), Some(secret))
        // 伏せた URL のまま保存しても、今の URL のまま
        up <- call(
          e,
          Method.PUT,
          s"$base/$chatId",
          Some(ko),
          Some(FormTargetReq("チャット2", TargetKind.ChatHook, url = chat._2.hcursor.get[String]("url").toOption).asJson)
        )
        _ = assertEquals(up._1, Status.Ok, up._2.noSpaces)
        r3 <- row(chatId)
        _ = assertEquals(r3._2.flatMap(e.box.decrypt(_, ctx("url_enc", chatId))), Some(chatUrl))
        // 作り直すと、その応答でだけ新しい鍵を返す（受信 Webhook には鍵がない）
        re <- call(e, Method.POST, s"$base/$whId/secret", Some(ko))
        fresh = re._2.hcursor.get[String]("secret").getOrElse(fail(re._2.noSpaces))
        _ = assert(fresh != secret && fresh.length >= 24)
        _ <- call(e, Method.POST, s"$base/$chatId/secret", Some(ko)).map(r => assertEquals(r._1, Status.BadRequest))
        // 前の形: 平文の URL と v1 の署名の鍵・連携のトークン. 起動のときの処理で v2 に移す
        _ <-
          sql"update form_target set url = 'https://hooks.example.com/hooks/legacy', url_enc = null where id = $chatId"
            .update.run.transact(xa)
        _ <-
          sql"update form_target set secret_enc = ${legacyV1("legacy-secret")} where id = $whId".update.run.transact(xa)
        _ <- e.tokens.saveToken(owner.id, "stui", legacyV1("old-token"))
        _ <- SecretJobs.run(xa, new JobLock(xa, "test-node"), e.box)
        r4 <- row(chatId)
        _ = assert(r4._1.isEmpty && isV2(r4._2), r4)
        _ = assertEquals(
          r4._2.flatMap(e.box.decrypt(_, ctx("url_enc", chatId))),
          Some("https://hooks.example.com/hooks/legacy")
        )
        r5 <- row(whId)
        _ = assert(isV2(r5._3), r5)
        _ = assertEquals(r5._3.flatMap(e.box.decrypt(_, ctx("secret_enc", whId))), Some("legacy-secret"))
        tok <- e.tokens.token(owner.id, "stui")
        _ = assertEquals(
          (isV2(tok), tok.flatMap(e.box.decrypt(_, sbirds.links.LinkClient.tokenContext(owner.id, "stui")))),
          (true, Some("old-token"))
        )
        // 別の行の暗号文は開けない
        _ = assertEquals(r5._3.flatMap(e.box.decrypt(_, ctx("secret_enc", chatId))), None)
      } yield ()
  }

  withDb("通知先: 受信 Webhook・署名付きの Webhook・メールアドレス・回答の控え・受付の開始と締め切り") { xa =>
    import scala.concurrent.duration.*
    for {
      e <- env(xa)
      _ <- drain(e)
      owner <- newUser(e.users, "持ち主"); editor <- newUser(e.users, "編集者")
      ko <- key(e, owner); ke <- key(e, editor)
      c <- call(
        e,
        Method.POST,
        "/api/forms",
        Some(ko),
        Some(Json.obj(
          "title" -> "申し込み".asJson,
          "questions" -> Json.arr(
            Json.obj("id" -> "name".asJson, "kind" -> "short".asJson, "label" -> "お名前".asJson),
            Json.obj("id" -> "mail".asJson, "kind" -> "email".asJson, "label" -> "連絡先".asJson)
          )
        ))
      )
      fid = id(c._2)
      _ <- call(
        e,
        Method.PATCH,
        s"/api/forms/$fid",
        Some(ko),
        Some(Json.obj(
          "access" -> "anyone".asJson,
          "editorIds" -> List(editor.id).asJson,
          "notice" -> FormNotifyDto(inApp = false, receipt = true).asJson
        ))
      ).map(r => assertEquals(r._1, Status.Ok))
      base = s"/api/forms/$fid/targets"
      // 編集できる人は通知先を見られない（回答の送り先と鍵を扱うため）
      _ <- call(e, Method.GET, base, Some(ke)).map(r => assertEquals(r._1, Status.Forbidden))
      // 内部のアドレス・メールアドレスの形でないもの・きっかけのないものは断る
      _ <- call(
        e,
        Method.POST,
        base,
        Some(ko),
        Some(FormTargetReq("内部", TargetKind.Webhook, url = Some("http://127.0.0.1/x")).asJson)
      ).map(r => assertEquals(r._1, Status.BadRequest))
      _ <-
        call(e, Method.POST, base, Some(ko), Some(FormTargetReq("宛先", TargetKind.Mail, address = Some("a b@x")).asJson))
          .map(r => assertEquals(r._1, Status.BadRequest))
      _ <- call(
        e,
        Method.POST,
        base,
        Some(ko),
        Some(FormTargetReq(
          "空",
          TargetKind.ChatHook,
          url = Some("https://hooks.example.com/hooks/a"),
          events = Nil
        ).asJson)
      ).map(r => assertEquals(r._1, Status.BadRequest))
      chat <- call(
        e,
        Method.POST,
        base,
        Some(ko),
        Some(FormTargetReq(
          "総務チャンネル",
          TargetKind.ChatHook,
          url = Some("https://hooks.example.com/hooks/abc"),
          events = List(FormEvent.ResponseCreated, FormEvent.Closed)
        ).asJson)
      )
      _ = assertEquals(chat._1, Status.Created)
      wh <- call(
        e,
        Method.POST,
        base,
        Some(ko),
        Some(FormTargetReq(
          "基幹",
          TargetKind.Webhook,
          url = Some("https://hooks.example.com/wh"),
          events = FormEvent.all
        ).asJson)
      )
      secret = wh._2.hcursor.get[String]("secret").toOption.get
      _ <- call(
        e,
        Method.POST,
        base,
        Some(ko),
        Some(FormTargetReq("窓口", TargetKind.Mail, address = Some("desk@example.com")).asJson)
      )
        .map(r => assertEquals(r._1, Status.Created))
      _ <- call(e, Method.GET, base, Some(ko)).map(r => assertEquals(r._2.asArray.map(_.size), Some(3)))
      // 参照専用のキーには、署名の鍵と URL の全体を返さない
      kr <- key(e, owner, List("read"))
      ro <- call(e, Method.GET, base, Some(kr))
      _ = assertEquals(ro._1, Status.Ok)
      _ = assert(ro._2.asArray.get.forall(_.hcursor.get[String]("secret").isLeft), ro._2.toString)
      _ = assert(
        !ro._2.noSpaces.contains("/hooks/abc") && ro._2.noSpaces.contains("https://hooks.example.com/…"),
        ro._2.toString
      )
      // 試しの通知はその場で送る
      _ <- call(e, Method.POST, s"$base/${id(chat._2)}/test", Some(ko)).map(r => assertEquals(r._1, Status.NoContent))
      _ <- e.hooks.get.map(hs => assert(hs.exists(_.body.contains("試し")), hs.toString))
      _ <- e.hooks.set(Nil)
      // 公開すると「受付を始めた」が Webhook にだけ届く（受信 Webhook は選んでいない）
      _ <- call(e, Method.PATCH, s"/api/forms/$fid", Some(ko), Some(Json.obj("status" -> "open".asJson)))
      // 匿名の回答。Markdown の記号は無害にし、控えは「連絡先」の答えへ（宛先は実行ごとに変える。控えは1時間に5通までなので）
      tanaka = s"tanaka-${UUID.randomUUID().toString.take(8)}@example.com"
      sub <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        None,
        Some(Json.obj("answers" ->
          Json.obj("name" -> "[田中](https://evil.example)".asJson, "mail" -> tanaka.asJson)))
      )
      _ = assertEquals(sub._1, Status.Created)
      // 見えない入力欄（website）に値がある送信は、受け付けたように見せて保存しない
      bot <- call(
        e,
        Method.POST,
        s"/api/public/forms/$fid/responses",
        None,
        Some(Json.obj("answers" -> Json.obj("name" -> "bot".asJson), "website" -> "https://spam.example".asJson))
      )
      _ = assertEquals(bot._1, Status.Created)
      _ <- e.forms.responses(UUID.fromString(fid), None, 10).map(p =>
        assert(!p.responses.exists(_.answers.get("name").contains("bot".asJson)))
      )
      _ <- call(e, Method.PATCH, s"/api/forms/$fid", Some(ko), Some(Json.obj("status" -> "closed".asJson)))
      // 送信待ちを直接回す（裏のワーカーの間隔を待たない）。受付の開始・締め切りは状態を変えた後に裏で積むので、届くまで繰り返す
      _ <- (IO.sleep(200.millis) *> e.targets.deliverDue *> e.notifier.sendDue *> (e.hooks.get, e.mails.get).tupled)
        .iterateUntil((h, m) => h.size >= 5 && m.size >= 2).timeout(20.seconds)
      hooks <- e.hooks.get
      events = hooks.filter(_.path == "/wh").map(_.headers.getOrElse("X-Smohua-Event", ""))
      _ = assertEquals(events.toSet, Set(FormEvent.Opened, FormEvent.ResponseCreated, FormEvent.Closed))
      // 署名は本文そのものの HMAC-SHA256
      _ = hooks.filter(_.path == "/wh").foreach(h =>
        assertEquals(h.headers.get("X-Smohua-Signature"), Some(sbirds.links.Webhook.signature(secret, h.body)))
      )
      resp = hooks.find(h => h.path == "/wh" && h.headers.get("X-Smohua-Event").contains(FormEvent.ResponseCreated)).get
      answers = io.circe.parser.parse(resp.body).toOption.get.hcursor.downField("response").get[List[Json]]("answers")
      _ = assert(answers.toOption.get.exists(_.hcursor.get[String]("value").contains(tanaka)))
      chats = hooks.filter(_.path == "/hooks/abc").map(h => io.circe.parser.parse(h.body).toOption.get.hcursor)
      _ = assertEquals(chats.size, 2) // 回答と締め切り（受付の開始は選んでいない）
      _ = assert(
        chats.exists(_.get[String]("text").exists(_.contains("\\[田中\\]\\(https://evil.example\\)"))),
        chats.toString
      )
      _ = assert(chats.exists(_.get[String]("text").exists(_.contains("締め切りました"))))
      _ = assertEquals(chats.head.get[String]("username"), Right("smohua"))
      mails <- e.mails.get
      _ = assertEquals(mails.map(_.to).toSet, Set("desk@example.com", tanaka))
      // 匿名の回答の控えは宛先を確かめられないので、回答した人が書いた文を載せない
      _ = assert(
        mails.exists(m =>
          m.to == tanaka && m.subject.contains("回答の控え") && m.body.contains("載せていません") &&
            !m.body.contains("田中") && !m.body.contains("evil.example")
        ),
        mails.toString
      )
      // 同じアドレスへの控えは1時間に決まった数まで
      limited = s"limit-${UUID.randomUUID()}@example.com" // 前の実行の行が残っていても数が狂わないように
      ok <- (1 to 6).toList.traverse(_ => e.forms.enqueueMail(limited, None, None, Json.obj(), 5))
      _ = assertEquals(ok.count(identity), 5)
      _ <- drain(e)
    } yield ()
  }

  withDb("システム管理者にも、共有されていないフォームは見えない。管理画面の API では、持ち主と共有だけを変えられる") { xa =>
    env(xa).flatMap { e =>
      def ids(j: Json) = j.asArray.toList.flatten.flatMap(_.hcursor.get[UUID]("id").toOption)
      for {
        o <- newUser(e.users, "持ち主"); ko <- key(e, o)
        a <- newUser(e.users, "管理者"); _ <- e.users.update(a.id, Some(true), None)
        ka <- key(e, a, List("read", "write", "admin"))
        f <- e.forms.create(o.id, "退職の面談", "", Nil)
        api = s"/api/forms/${f.id}"
        path = s"/api/admin/forms/${f.id}/sharing"
        (_, list) <- call(e, Method.GET, "/api/forms?all=true", Some(ka))
        _ = assert(!ids(list).contains(f.id))
        st <- List(api, s"$api/responses", s"$api/responses.csv").traverse(call(e, Method.GET, _, Some(ka)).map(_._1))
        _ = assertEquals(st.distinct, List(Status.NotFound))
        look <- call(e, Method.POST, "/api/forms/lookup", Some(ka), Some(Json.obj("ids" -> List(f.id).asJson)))
        _ = assertEquals(look._2.hcursor.downField("forms").values.map(_.size), Some(0))
        // 管理画面の API は管理者だけ
        no <- List("/api/admin/forms", path).traverse(call(e, Method.GET, _, Some(ko)).map(_._1))
        _ = assertEquals(no.distinct, List(Status.Forbidden))
        (_, all) <- call(e, Method.GET, "/api/admin/forms", Some(ka))
        _ = assert(ids(all).contains(f.id))
        share = (owner: UUID, viewers: List[UUID]) =>
          Some(Json.obj(
            "ownerId" -> owner.asJson,
            "editorIds" -> List.empty[UUID].asJson,
            "viewerIds" -> viewers.asJson
          ))
        // 変えるのは画面だけ（admin スコープのキーで自分を加えて、回答を読めない）
        (k1, kj) <- call(e, Method.PUT, path, Some(ka), share(o.id, List(a.id)))
        (n1, _) <- web(e, o, Method.PUT, path, share(o.id, Nil))
        _ = assertEquals(
          (k1, kj.hcursor.get[String]("code"), n1),
          (Status.Forbidden, Right("SMOHUA-1017"), Status.Forbidden)
        )
        // 見るだけの人に加えると、回答は見え、設定は変えられない
        (p1, _) <- web(e, a, Method.PUT, path, share(o.id, List(a.id)))
        (g1, _) <- call(e, Method.GET, s"$api/responses", Some(ka))
        (g2, _) <- call(e, Method.PATCH, api, Some(ka), Some(Json.obj("title" -> "x".asJson)))
        _ = assertEquals((p1, g1, g2), (Status.Ok, Status.Ok, Status.Forbidden))
        // 持ち主を変えると、前の持ち主には見えない
        _ <- call(
          e,
          Method.PATCH,
          api,
          Some(ko),
          Some(Json.obj("notice" -> FormNotifyDto(mail = true, stui = true, stuiChannel = "総務").asJson))
        ).map((s, _) => assertEquals(s, Status.Ok))
        (p2, _) <- web(e, a, Method.PUT, path, share(a.id, Nil))
        // 前の持ち主が選んだ stui の送り先には、新しい持ち主の連携で送らない（ほかの知らせはそのまま）
        n <- e.forms.find(f.id).map(_.get.notice)
        _ = assertEquals((n.mail, n.stui, n.stuiChannel), (true, false, ""))
        (g3, _) <- call(e, Method.GET, api, Some(ko))
        (bad, _) <- web(e, a, Method.PUT, path, share(UUID.randomUUID(), Nil))
        _ = assertEquals((p2, g3, bad), (Status.Ok, Status.NotFound, Status.NotFound))
        (d, _) <- call(e, Method.DELETE, s"/api/admin/forms/${f.id}", Some(ka))
      } yield assertEquals(d, Status.NoContent)
    }
  }
}
