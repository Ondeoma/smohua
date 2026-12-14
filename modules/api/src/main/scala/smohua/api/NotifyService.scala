package smohua.api

import sbirds.db.*
import sbirds.links.{StuiClient, StuiMessage}
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import smohua.core.*
import smohua.db.*
import sbirds.mail.{Mail, Mailer}
import sbirds.observe.{Log, Metrics, Telemetry}
import smohua.shared.*

import java.time.Instant
import scala.concurrent.duration.*

/**
 * 通知. 回答が届いた・受付を始めた・締め切ったときに知らせる.
 *  - フォームの持ち主と共有した人（編集できる人・回答を見るだけの人）へ（form.notify で選ぶ）: 画面内の通知とプッシュ通知（PWA）はその場で出す.
 *    メール（SMTP. 送り先を skereru にすれば skereru に届く）と stui（POST /api/apps/notify）は、送信待ちの表（notify_outbox）に積み、裏のワーカーが送る.
 *    受付の開始・締め切りは statusEvents を選んだときだけ.
 *  - 回答した人へ（receipt）: 回答の控えをメールで送る（ログインして回答した人は IdP のアドレスへ答えを載せて、
 *    匿名なら「メールアドレス」の質問の答えへ、答えを載せずに）.
 *  - フォームの通知先へ（受信 Webhook・Webhook・メールアドレス）: TargetService が送る.
 * 複数ノードは SKIP LOCKED で送信待ちを取り合う. 失敗したら間を空けて送り直す.
 */
final class NotifyService(forms: FormStore,
                          users: UserStore,
                          targets: TargetService,
                          stui: Option[StuiClient],
                          mailer: Option[Mailer],
                          push: Option[sbirds.push.PushService],
                          cfg: ApiConfig) {

  private val MailProvider = "mail"
  private val StuiProvider = "stui"
  private val AppName = "smohua"

  /** 同じアドレスへの回答の控えは、1時間にこの数まで（匿名のフォームから知らない人へ送り付けられないように）. */
  private val ReceiptsPerHour = 5

  /** 1つのフォームから送る回答の控えは、1時間にこの数まで（宛先を変えながら送り付けられないように）. */
  private val ReceiptsPerFormHour = 100

  /** 回答が続けて届いたときは、この間はプッシュ・メール・stui で知らせない（画面内の通知は出す）. */
  private val Quiet = 5.minutes

  /** 回答が届いた. who は回答した人（ログインして回答したときだけ）. */
  def responseArrived(f: FormRow, r: ResponseRow, who: Option[User]): IO[Unit] = {
    val payload = FormPayload.response(f, r, who.map(u => (u.name, u.email)), cfg.publicUrl)
    val body = (who.map(w => s"回答者: ${w.name}").toList ++ List(FormPayload.digest(f, r))).filter(
      _.nonEmpty
    ).mkString("\n")
    Telemetry.span("notify.fanout", "form.id" -> f.id.toString)(
      toWatchers(f, "response", s"「${f.title}」に回答が届きました", body, Paths.responses(f.id), r.userId, Some(r.id)) *>
        receipt(f, r, who) *> targets.enqueue(f, payload, Some(r.id))
    ).handleErrorWith(e => Log.report(ErrorCode.NotifyEnqueueFailed, e.toString, e))
  }

  /** 受付を始めた（accepting = true）・締め切った. */
  def statusChanged(f: FormRow, accepting: Boolean): IO[Unit] =
    forms.stats(f.id).flatMap { (count, _) =>
      val now = Instant.now()
      val payload = FormPayload.status(f, accepting, count, now, cfg.publicUrl)
      val t = FormPayload.text(payload, cfg.zone)
      IO.whenA(f.notice.statusEvents)(toWatchers(
        f,
        "status",
        t.title,
        t.lines.mkString("\n"),
        if accepting then Paths.fill(f.id) else Paths.responses(f.id),
        None,
        None
      )) *> targets.enqueue(f, payload, None)
    }.handleErrorWith(e => Log.report(ErrorCode.NotifyEnqueueFailed, e.toString, e))

  /**
   * いま回答を受け付けているかを見比べ、変わったフォームについて知らせる. id を渡せばそのフォームだけ（状態を変えた直後）、
   * なければすべて（受付期間の始まり・終わりは時刻で変わるので、裏で定期的に見る）.
   */
  def syncAccepting(id: Option[java.util.UUID]): IO[Unit] =
    forms.syncAccepting(id).flatMap(_.traverse_((f, accepting) => statusChanged(f, accepting)))

  def acceptingLoop: IO[Nothing] =
    Periodic.run(30.seconds, 10.seconds, ErrorCode.AcceptingWatchFailed)(syncAccepting(None))

  /**
   * 持ち主と共有した人へ（except は知らせない人. 自分で回答した人）. 通知の行・送信待ちは、宛先の人数によらず1回の insert で入れる.
   * 回答（responseId あり）が続けて届いたときは、Quiet の間に知らせた人には、画面内の通知だけを出す.
   */
  private def toWatchers(f: FormRow,
                         kind: String,
                         title: String,
                         body: String,
                         link: String,
                         except: Option[java.util.UUID],
                         responseId: Option[java.util.UUID]): IO[Unit] = {
    val n = f.notice
    val url = s"${cfg.publicUrl}$link"
    for {
      ws <- forms.watchers(f.id).map(_.toList.filterNot(except.contains))
      quiet <- if responseId.isDefined then forms.notifiedRecently(f.id, kind, ws, Quiet) else IO.pure(Set.empty)
      // 画面の外（プッシュ・メール・stui）へは、使える人（無効・IdP で停止中でない）にだけ知らせる. 画面内の通知は残す（戻ったときに見られる）
      active <- users.activeOf(ws)
      loud = ws.filter(u => !quiet(u) && active(u))
      _ <- IO.whenA(n.inApp)(
        forms.notifyMany(ws, kind, Some(f.id), responseId, title, body.take(500), link) *>
          push.traverse_(p =>
            loud.traverse_(uid =>
              p.send(uid, sbirds.push.PushMessage(title, body.take(300), link, Some(s"form:${f.id}"))).start.void
            )
          )
      )
      _ <- IO.whenA(n.mail && cfg.mail) {
        val note = responseId.map(_ => s"続けて届いた回答は、${Quiet.toMinutes}分の間はメールで知らせません（回答の一覧で確かめられます）")
        val (subject, text) = FormPayload.mail(title, List(body.take(2000)), url, AppName, note)
        forms.enqueueMany(
          loud,
          MailProvider,
          Some(f.id),
          responseId,
          Json.obj("subject" -> subject.asJson, "body" -> text.asJson)
        ).void
      }
      // stui: チャンネルに出すなら持ち主の連携で1回だけ、DM なら連携している人それぞれに.
      // title は stui がエスケープするのでそのまま、本文（回答者の書いた文を含む）は記号を無害にして送る
      _ <- IO.whenA(n.stui && stui.isDefined)(forms.enqueueMany(
        loud.filter(uid => n.stuiChannel.trim.isEmpty || uid == f.ownerId),
        StuiProvider,
        Some(f.id),
        responseId,
        Json.obj(
          "title" -> title.asJson,
          "text" -> body.take(2000).linesIterator.map(FormPayload.plain).mkString("\n").asJson,
          "url" -> url.asJson,
          "channel" -> Option(n.stuiChannel.trim).filter(_.nonEmpty).asJson
        ).dropNullValues
      ).void)
    } yield ()
  }

  /**
   * 回答の控え. ログインして回答した人は IdP のアドレス（確かめられた宛先なので、答えも載せる）へ.
   * それ以外（匿名の回答・IdP にアドレスがない人）は「メールアドレス」の質問の答えへ送るが、他人のアドレスを書かれても
   * 好きな文を送らせないよう、答えは載せない. 宛先ごと・フォームごとの1時間あたりの数も抑える.
   */
  private def receipt(f: FormRow, r: ResponseRow, who: Option[User]): IO[Unit] = {
    val answers = r.answers.as[Map[String, Json]].getOrElse(Map.empty)
    val verified = who.flatMap(_.email).filter(Forms.isEmail)
    val to = verified.map(_ -> true).orElse(Forms.receiptAddress(f.questions, answers).map(_ -> false))
    (f.notice.receipt && cfg.mail, to) match {
      case (true, Some((a, withAnswers))) =>
        val (subject, body) = FormPayload.receipt(f, answers, AppName, withAnswers)
        forms.enqueueMail(
          a,
          Some(f.id),
          Some(r.id),
          Json.obj("subject" -> subject.asJson, "body" -> body.asJson),
          ReceiptsPerHour,
          ReceiptsPerFormHour
        ).flatMap(ok =>
          Metrics.count(
            "smohua.receipts",
            "result" -> (if ok then "queued" else "limited"),
            "verified" -> withAnswers.toString
          )
        )
      case _ => IO.unit
    }
  }

  private def sendMail(row: OutboxRow, m: Mailer): IO[OutboxResult] = {
    val c = row.payload.hcursor
    def send(to: String, name: String) =
      Telemetry.span("mail.send")(m.send(Mail(
        to,
        name,
        c.get[String]("subject").getOrElse(s"[$AppName]"),
        c.get[String]("body").getOrElse("")
      ))).as(OutboxResult.Sent)
    (row.userId, row.address) match {
      case (_, Some(a)) => send(a, "")
      case (Some(uid), None) =>
        users.find(uid).flatMap {
          case Some(u) if u.active && u.email.exists(_.contains("@")) => send(u.email.get, u.name)
          case _ => IO.pure(OutboxResult.Skip("宛先のユーザーが無効（IdP で停止中を含む）か、メールアドレスがありません"))
        }
      case _ => IO.pure(OutboxResult.Skip("宛先がありません"))
    }
  }

  /**
   * stui へ通知する（本人の連携のトークンで）. 401 なら連携が切れているので外す（StuiClient）.
   * 本人が無効・IdP で停止中なら送らない（連携は消さないので、戻ればまた送れる）.
   */
  private def sendStui(row: OutboxRow, c: StuiClient): IO[OutboxResult] =
    row.userId match {
      case None => IO.pure(OutboxResult.Skip("宛先がありません"))
      case Some(uid) =>
        users.find(uid).flatMap {
          case Some(u) if u.active => notifyStui(row, c, uid)
          case _ => IO.pure(OutboxResult.Skip("宛先のユーザーが無効（IdP で停止中を含む）です"))
        }
    }

  private def notifyStui(row: OutboxRow, c: StuiClient, uid: java.util.UUID): IO[OutboxResult] = {
    val h = row.payload.hcursor
    val m = StuiMessage(
      h.get[String]("title").getOrElse(""),
      h.get[String]("text").getOrElse(""),
      h.get[String]("url").getOrElse("")
    )
    Telemetry.span("stui.notify")(c.notify(uid, m, h.get[String]("channel").toOption)).map(_._1)
  }

  /** 送信待ちの通知を送るワーカー（全ノードで動かし、SKIP LOCKED で取り合う）. */
  def outboxLoop: IO[Nothing] = Periodic.run(10.seconds, 5.seconds, ErrorCode.NotifyWorkerFailed)(sendDue.void)

  /** 送る時刻が来た送信待ちを1回分送る（送った数）. */
  def sendDue: IO[Int] =
    forms.processOutbox(20) { row =>
      val sent: IO[OutboxResult] = (row.provider, mailer, stui) match {
        case (MailProvider, Some(m), _) => sendMail(row, m)
        case (MailProvider, None, _) => IO.pure(OutboxResult.Skip("SMTP が設定されていません"))
        case (StuiProvider, _, Some(c)) => sendStui(row, c)
        case _ => IO.pure(OutboxResult.Skip("連携が設定されていません"))
      }
      sent.handleError(e => OutboxResult.Retry(String.valueOf(e.getMessage).take(300))).flatTap(res =>
        Metrics.count("smohua.notifications.sent", "provider" -> row.provider, "result" -> resultLabel(res))
      )
    }
}
