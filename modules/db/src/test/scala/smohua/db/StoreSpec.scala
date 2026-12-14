package smohua.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import smohua.core.*
import smohua.shared.*

import java.util.UUID
import scala.concurrent.duration.*

/** DB を使うテストの共通部分（TEST_DATABASE_URL の読み取り・マイグレーションは sbirds-lib の testkit）。 */
abstract class DbSuite extends sbirds.testkit.DbSuite("smohua") {

  protected def newUser(users: UserStore, name: String, avatar: Option[String] = None): IO[User] =
    users.upsert(s"test:${UUID.randomUUID()}", name, Some(s"${UUID.randomUUID()}@example.com"), avatar)
}

class StoreSpec extends DbSuite {

  private val qs = List(
    QuestionDto("name", QuestionKind.Short, "お名前", required = true),
    QuestionDto("food", QuestionKind.Single, "好きな食べ物", options = List("寿司", "カレー"))
  )

  withDb("ユーザー: IdP のアイコンを写し、外されたら外す") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    for {
      a <- users.upsert(sub, "山田", None, Some("https://idp.example/avatars/1.png"))
      _ = assertEquals(a.avatarUrl, Some("https://idp.example/avatars/1.png"))
      b <- users.upsert(sub, "山田 太郎", None, Some("https://idp.example/avatars/2.png"))
      _ = assertEquals((b.id, b.name, b.avatarUrl), (a.id, "山田 太郎", Some("https://idp.example/avatars/2.png")))
      c <- users.upsert(sub, "山田 太郎", None, None)
      _ = assertEquals(c.avatarUrl, None)
    } yield ()
  }

  withDb("ユーザー: IdP の利用者を先に登録すると候補に出て、ログインしたときに同じ利用者になる") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    val name = s"先に登録${UUID.randomUUID().toString.take(8)}"
    for {
      _ <- users.preRegister(sub, name, Some("pre@example.com"))
      _ <- users.preRegister(sub, "別の名前", None) // すでにあれば何もしない
      found <- users.list(Some(name), includeDisabled = false)
      _ = assertEquals(found.map(u => (u.name, u.lastLoginAt)), List((name, None)))
      u <- users.upsert(sub, name, Some("pre@example.com"), None)
      _ = assertEquals(u.id, found.head.id)
    } yield ()
  }

  withDb("フォーム: 作成・変更・一覧・編集できる人・削除") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa)
    for {
      a <- newUser(users, "持ち主")
      b <- newUser(users, "編集者")
      f <- forms.create(a.id, "アンケート", "説明", qs)
      _ = assertEquals(
        (f.status, f.access, f.questions, f.notice),
        (FormStatus.Draft, FormAccess.Login, qs, FormNotifyDto())
      )
      g <- forms.update(
        f.id,
        Some("新しい題名"),
        None,
        Some(FormStatus.Open),
        None,
        None,
        None,
        None,
        Some(FormNotifyDto(inApp = false, mail = true, stui = true, stuiChannel = "開発")),
        Some(List(b.id, a.id))
      ).map(_.get)
      _ = assertEquals((g.title, g.status, g.notice.mail, g.notice.stuiChannel), ("新しい題名", FormStatus.Open, true, "開発"))
      es <- forms.editors(f.id)
      _ = assertEquals(es.map(_.id), List(b.id)) // 持ち主は入れない
      _ <- forms.watchers(f.id).map(ws => assertEquals(ws, Set(a.id, b.id)))
      lb <- forms.list(b.id, all = false, None, 50)
      _ = assert(lb.exists(x => x.id == f.id && x.questionCount == 2 && x.owner.id == a.id))
      _ = assert(lb.exists(x => x.id == f.id && x.role == FormRole.Editor))
      c <- newUser(users, "ほかの人")
      _ <- forms.list(c.id, all = false, None, 50).map(l => assert(!l.exists(_.id == f.id)))
      // 回答を見るだけの人: 一覧・知らせには入る。編集できる人と両方に入れた人は、編集できる人だけに入る
      d <- newUser(users, "見るだけの人")
      _ <- forms.update(
        f.id,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        viewerIds = Some(List(c.id, b.id, a.id))
      )
      _ <- forms.viewers(f.id).map(vs => assertEquals(vs.map(_.id), List(c.id)))
      _ <- forms.sharedRole(f.id, c.id).map(assertEquals(_, Some(FormRole.Viewer)))
      _ <- forms.sharedRole(f.id, b.id).map(assertEquals(_, Some(FormRole.Editor)))
      _ <- forms.sharedRole(f.id, d.id).map(assertEquals(_, None))
      _ <- forms.watchers(f.id).map(ws => assertEquals(ws, Set(a.id, b.id, c.id)))
      _ <- forms.list(c.id, all = false, None, 50).map(l =>
        assert(l.exists(x => x.id == f.id && x.role == FormRole.Viewer))
      )
      // 見るだけの人を編集できる人にすると、見るだけの人からは外れる
      _ <- forms.update(f.id, None, None, None, None, None, None, None, None, Some(List(b.id, c.id)))
      _ <- forms.viewers(f.id).map(vs => assertEquals(vs, Nil))
      _ <- forms.sharedRole(f.id, c.id).map(assertEquals(_, Some(FormRole.Editor)))
      _ <- forms.list(c.id, all = true, Some("新しい題"), 500).map(l => assert(l.exists(_.id == f.id)))
      _ <- forms.delete(f.id).map(assert(_))
      _ <- forms.find(f.id).map(x => assert(x.isEmpty))
    } yield ()
  }

  withDb("受付期間: 期間の外では回答できず、見た目の設定は保存して読める") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa)
    val now = java.time.Instant.now()
    val ans = Map("name" -> "x".asJson)
    for {
      a <- newUser(users, "持ち主")
      f <- forms.create(a.id, "期間つき", "", qs)
      _ <- forms.update(
        f.id,
        None,
        None,
        Some(FormStatus.Open),
        None,
        None,
        None,
        None,
        None,
        None,
        schedule = Some(FormScheduleDto(Some(now.plusSeconds(3600)), None)),
        appearance = Some(FormAppearanceDto(background = "#ffffff", submitLabel = "申し込む", showBranding = false))
      )
      g <- forms.find(f.id).map(_.get)
      _ = assertEquals(
        (g.phase(now), g.appearance.submitLabel, g.appearance.showBranding),
        (FormPhase.Before, "申し込む", false)
      )
      _ <- forms.submit(f.id, None, ans).map(r => assert(r.isLeft)) // 受付前
      _ <- forms.update(
        f.id,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        schedule = Some(FormScheduleDto(Some(now.minusSeconds(3600)), Some(now.plusSeconds(3600))))
      )
      _ <- forms.submit(f.id, None, ans).map(r => assert(r.isRight)) // 期間の中
      _ <- forms.update(
        f.id,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        schedule = Some(FormScheduleDto(None, Some(now.minusSeconds(1))))
      )
      h <- forms.find(f.id).map(_.get)
      _ = assertEquals(h.phase(java.time.Instant.now()), FormPhase.After)
      _ <- forms.submit(f.id, None, ans).map(r => assert(r.isLeft)) // 期間が終わった
    } yield ()
  }

  withDb("回答: 受付中だけ・1人1回・一覧・集計用の読み出し・削除") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa)
    def ans(n: String) = Map("name" -> n.asJson, "food" -> "寿司".asJson)
    for {
      a <- newUser(users, "持ち主")
      u <- newUser(users, "回答者", Some("https://idp.example/a.png"))
      f <- forms.create(a.id, "出欠", "", qs)
      closed <- forms.submit(f.id, Some(u.id), ans("x"))
      _ = assert(closed.isLeft) // 下書きには回答できない
      _ <- forms.update(f.id, None, None, Some(FormStatus.Open), None, Some(true), None, None, None, None)
      r1 <- forms.submit(f.id, Some(u.id), ans("一回目")).map(_.toOption.get)
      // 同時に届いても1つだけ
      dups <- List.fill(5)(forms.submit(f.id, Some(u.id), ans("二回目"))).parSequence
      _ = assert(dups.forall(_.isLeft))
      _ <- forms.answered(f.id, u.id).map(assert(_))
      _ <- forms.submit(f.id, None, ans("匿名")).map(r => assert(r.isRight))
      _ <- forms.submit(f.id, None, ans("匿名2")).map(r => assert(r.isRight))
      p <- forms.responses(f.id, None, 2)
      _ = assertEquals((p.total, p.responses.map(r => Answers.text(r.answers("name")))), (3, List("匿名2", "匿名")))
      p2 <- forms.responses(f.id, p.responses.lastOption.map(_.seq), 2)
      _ = assertEquals(
        p2.responses.map(_.respondent.map(x => (x.name, x.avatarUrl))),
        List(Some(("回答者", Some("https://idp.example/a.png"))))
      )
      as <- forms.answers(f.id, 100)
      _ = assertEquals(Forms.summarize(qs, as).find(_.id == "food").get.counts.head, CountDto("寿司", 3))
      st <- forms.stats(f.id)
      _ = assertEquals(st._1, 3)
      _ <- forms.deleteResponse(f.id, r1.id).map(assert(_))
      _ <- forms.deleteResponse(UUID.randomUUID(), r1.id).map(x => assert(!x))
      // 削除した回答の人は、もう一度回答できる
      _ <- forms.submit(f.id, Some(u.id), ans("やり直し")).map(r => assert(r.isRight))
    } yield ()
  }

  withDb("知らせ: 変更履歴・画面内の通知・送信待ち（取り合い・再試行・あきらめ）") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa)
    for {
      a <- newUser(users, "持ち主")
      last <- forms.latestEvent
      f <- forms.create(a.id, "知らせ", "", qs)
      _ <- forms.update(f.id, None, None, Some(FormStatus.Open), None, None, None, None, None, None)
      _ <- forms.submit(f.id, None, Map("name" -> "x".asJson))
      evs <- forms.eventsAfter(last).map(_.filter(_._2 == f.id).map(_._3))
      _ = assertEquals(evs, List("form.created", "form.updated", "response.created"))
      n <- forms.notify(a.id, "response", Some(f.id), "回答が届きました", "本文", Paths.responses(f.id))
      _ <- forms.unread(a.id).map(assertEquals(_, 1))
      _ <- forms.notifiedWithin(1.minute).map(ns => assert(ns.contains((n, a.id))))
      l <- forms.notifications(a.id, unreadOnly = true, 10)
      _ = assertEquals(l.items.map(x => (x.id, x.link, x.read)), List((n, s"/forms/${f.id}/responses", false)))
      _ <- forms.markFormRead(a.id, f.id) *> forms.unread(a.id).map(assertEquals(_, 0))
      // 送信待ち: 自分の分だけを数える（ほかのテストの行が混ざっても壊れないように）
      _ <- forms.enqueue(a.id, "stui", Json.obj("title" -> "t".asJson))
      seen <- Ref.of[IO, Int](0)
      mine = (r: OutboxRow) => r.userId.contains(a.id)
      _ <- forms.processOutbox(100)(r =>
        if mine(r) then seen.update(_ + 1).as(OutboxResult.Retry("一時的な失敗")) else IO.pure(OutboxResult.Skip("test"))
      )
      _ <- forms.processOutbox(100)(r =>
        if mine(r) then seen.update(_ + 1).as(OutboxResult.Sent) else IO.pure(OutboxResult.Skip("test"))
      )
      _ <- seen.get.map(assertEquals(_, 1)) // 失敗した直後は、間を空けるまで取り出さない
    } yield ()
  }

  withDb("回答の削除: 通知・送信待ちの写しも消える。回答の数の上限。無効にした人のフォームは締め切る") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa); val targets = new TargetStore(xa)
    def count(table: String, rid: UUID): IO[Int] = {
      import doobie.implicits.*
      import doobie.postgres.implicits.*
      (fr"select count(*)::int from" ++ doobie.Fragment.const(table) ++ fr"where response_id = $rid").query[Int].unique
        .transact(xa)
    }
    for {
      a <- newUser(users, "持ち主")
      f <- forms.create(a.id, "写し", "", qs)
      _ <- forms.update(f.id, None, None, Some(FormStatus.Open), None, None, None, None, None, None)
      r <- forms.submit(f.id, None, Map("name" -> "山田".asJson)).map(_.toOption.get)
      _ <- forms.notifyMany(List(a.id), "response", Some(f.id), Some(r.id), "回答", "山田", "/")
      _ <- forms.enqueueMany(List(a.id), "mail", Some(f.id), Some(r.id), Json.obj("body" -> "山田".asJson))
      _ <- forms.enqueueMail("x@example.com", Some(f.id), Some(r.id), Json.obj(), 5)
      _ <- targets.insert(FormTargetRow(
        UUID.randomUUID(),
        f.id,
        "t",
        TargetKind.Webhook,
        Some("https://x.example"),
        None,
        None,
        None,
        List(FormEvent.ResponseCreated),
        true,
        None,
        java.time.Instant.now()
      ))
      _ <- targets.enqueueEvent(f.id, FormEvent.ResponseCreated, Json.obj(), Some(r.id)).map(assertEquals(_, 1))
      before <- List("notification", "notify_outbox", "form_delivery").traverse(count(_, r.id))
      _ = assertEquals(before, List(1, 2, 1))
      // 続けて届いたときにまとめるための確かめ
      _ <- forms.notifiedRecently(f.id, "response", List(a.id), 5.minutes).map(assertEquals(_, Set(a.id)))
      _ <- forms.deleteResponse(f.id, r.id).map(assert(_))
      after <- List("notification", "notify_outbox", "form_delivery").traverse(count(_, r.id))
      _ = assertEquals(after, List(0, 0, 0))
      // 回答の数の上限
      _ <- forms.submit(f.id, None, Map("name" -> "1".asJson), maxResponses = 1).map(r => assert(r.isRight))
      full <- forms.submit(f.id, None, Map("name" -> "2".asJson), maxResponses = 1)
      _ = assertEquals(full.left.toOption.map(_.code), Some(ErrorCode.FormResponsesFull))
      // 無効にすると、その人の受付中のフォームを締め切る
      _ <- users.update(a.id, None, Some(true)).map(assert(_))
      _ <- forms.find(f.id).map(g => assertEquals(g.map(_.status), Some(FormStatus.Closed)))
    } yield ()
  }

  withDb("排他: 同じ名前のリースは1ノードだけが取れる") { xa =>
    import scala.concurrent.duration.*
    val name = s"test-${UUID.randomUUID()}"
    for {
      a <- new JobLock(xa, "node-a").acquire(name, 1.minute)
      b <- new JobLock(xa, "node-b").acquire(name, 1.minute)
      a2 <- new JobLock(xa, "node-a").acquire(name, 1.minute)
    } yield assertEquals((a, b, a2), (true, false, true))
  }

  withDb("知らせ: 小さい番号の変更が後からコミットされても、読み位置のすき間から読み直して一度だけ配る") { xa =>
    val users = new UserStore(xa); val forms = new FormStore(xa)
    val db = dbCfg.get
    val open = IO.blocking {
      val c = java.sql.DriverManager.getConnection(db.url, db.user, db.password)
      c.setAutoCommit(false)
      c
    }
    Resource.make(open)(c => IO.blocking(c.close())).use { late =>
      for {
        a <- newUser(users, "持ち主")
        last <- forms.latestEvent
        // 別のノードのトランザクション: 番号は先に取るが、コミットは後
        lateId <- IO.blocking {
          val st =
            late.prepareStatement("insert into form_event (form_id, kind) values (?, 'form.updated') returning id")
          st.setObject(1, UUID.randomUUID())
          val rs = st.executeQuery()
          rs.next()
          rs.getLong(1)
        }
        f <- forms.create(a.id, "後からのコミット", "", qs)
        evs1 <- forms.eventsAfter(last)
        (c1, fresh1) = GapCursor(last).advance(evs1.map(_._1), 0L)
        _ = assert(!fresh1.contains(lateId))
        _ = assert(evs1.exists(_._2 == f.id))
        _ = assert(c1.pending.contains(lateId), c1.pending)
        _ <- IO.blocking(late.commit())
        evs2 <- forms.eventsAfter(c1.last, c1.pending)
        (c2, fresh2) = c1.advance(evs2.map(_._1), 1L)
        _ = assert(fresh2.contains(lateId))
        _ = assert(!fresh2.exists(id => evs1.exists(_._1 == id)))
        _ = assert(!c2.pending.contains(lateId))
      } yield ()
    }
  }
}
