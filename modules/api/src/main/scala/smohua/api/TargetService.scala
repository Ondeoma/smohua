package smohua.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import org.http4s.client.Client
import sbirds.auth.Crypto
import sbirds.db.{OutboxResult, Periodic}
import sbirds.links.{StuiClient, Webhook}
import sbirds.mail.{Mail, Mailer}
import sbirds.net.NetGuard
import sbirds.observe.{Metrics, Telemetry}
import sbirds.shared.AppError
import smohua.auth.SecretBox
import sbirds.http.RateCounter
import smohua.core.{ErrorCode, Forms, User}
import smohua.db.*
import smohua.shared.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/**
 * フォームの通知先（持ち主と管理者が決める. 回答の中身がフォームの外へ出るため）.
 *  - chat_hook: stui・Slack・Mattermost の受信 Webhook に {"text", "username"} を投稿する（URL が鍵）.
 *  - webhook: イベントの JSON（FormPayload）を、HMAC-SHA256 の署名（X-Smohua-Signature）付きで送る.
 *  - mail: 決まったメールアドレスへ送る（SMTP）.
 * 送信は送信待ちの表（form_delivery）に積み、裏のワーカーが送る（複数ノードは SKIP LOCKED で取り合う. 失敗したら間を空けて送り直す）.
 * 利用者が決めた URL へは hookHttp（NetGuard.client）で送り、内部のアドレスは policy（NOTIFY_ALLOW_INTERNAL）で許したものだけにする.
 */
final class TargetService(store: TargetStore,
                          forms: FormStore,
                          hookHttp: Client[IO],
                          policy: NetGuard.Policy,
                          mailer: Option[Mailer],
                          box: SecretBox,
                          cfg: ApiConfig) {

  private val AppName = "smohua"

  /** 「試す」は、1人あたり1分にこの数まで（その場で外へ送るので、繰り返して送り付けられないように）. */
  private val TestsPerMinute = 5
  private val tests = new RateCounter(TestsPerMinute)

  // 送り先の URL・署名の鍵の暗号化（文脈は「form_target.<列>:id」. 起動のときの書き直し SecretJobs と同じ形）
  private def ctx(column: String, id: UUID): String = sbirds.auth.SecretBox.context("form_target", column, id)
  private def sealUrl(id: UUID, url: String): String = box.encrypt(url, ctx("url_enc", id))
  private def sealSecret(id: UUID, secret: String): String = box.encrypt(secret, ctx("secret_enc", id))

  /** 送り先の URL（暗号文を開く. 移す前は平文の列）. */
  private def urlOf(t: FormTargetRow): Option[String] = box.reveal(t.urlEnc, t.url, ctx("url_enc", t.id))

  /** 署名の鍵（開けなければ None）. */
  private def secretOf(t: FormTargetRow): Option[String] = t.secretEnc.flatMap(box.decrypt(_, ctx("secret_enc", t.id)))

  /**
   * 通知先の一覧. 署名の鍵は返さない（作ったとき・作り直したときだけ）. 受信 Webhook の URL は伏せる（鍵を兼ねるので）.
   * full でなければ（参照専用の API キー）、URL はホストまでにする（読み取りのキーが漏れても、偽の通知を送れないように）.
   */
  def list(f: FormRow, full: Boolean): IO[List[FormTargetDto]] =
    store.targets(f.id).map(_.map(t => if full then dto(t) else masked(dto(t))))

  def create(f: FormRow, r: FormTargetReq): Res[FormTargetDto] =
    store.count(f.id).flatMap { n =>
      if n >= store.MaxTargets then IO.pure(Left(AppError(ErrorCode.FormTargetTooMany)))
      else
        validate(r).flatMap(_.traverse { v =>
          val id = UUID.randomUUID()
          val secret = Option.when(v.kind == TargetKind.Webhook)(Crypto.randomToken(24))
          val row = FormTargetRow(
            id,
            f.id,
            v.name,
            v.kind,
            None,
            v.url.map(sealUrl(id, _)),
            v.address,
            secret.map(sealSecret(id, _)),
            v.events,
            v.enabled,
            None,
            Instant.now()
          )
          // 署名の鍵は、作ったときの応答でだけ返す
          store.insert(row).as(dto(row, secret))
        })
    }

  /** 種類は変えられない（変えるときは作り直す）. 伏せた URL のまま送られたら、今の URL のまま. */
  def update(f: FormRow, id: UUID, r: FormTargetReq): Res[FormTargetDto] =
    store.target(f.id, id).flatMap {
      case None => IO.pure(Left(AppError(ErrorCode.FormTargetNotFound)))
      case Some(t) =>
        val url = (r.url, urlOf(t)) match {
          case (Some(u), Some(cur)) => Some(sbirds.auth.SecretBox.unmaskUrl(u.trim, cur))
          case (u, _) => u
        }
        validate(r.copy(kind = t.kind, url = url)).flatMap(_.flatTraverse(v =>
          store.update(f.id, id, v, v.url.map(sealUrl(id, _))) *>
            store.target(f.id, id).map(_.map(dto(_)).toRight(AppError(ErrorCode.FormTargetNotFound)))
        ))
    }

  /** Webhook の署名の鍵を作り直す（前の鍵は使えなくなる. 新しい鍵は、この応答でだけ返す）. */
  def regenerate(f: FormRow, id: UUID): Res[FormTargetDto] =
    store.target(f.id, id).flatMap {
      case None => IO.pure(Left(AppError(ErrorCode.FormTargetNotFound)))
      case Some(t) if t.kind != TargetKind.Webhook =>
        IO.pure(Left(AppError(ErrorCode.FormTargetInvalid, Some("署名の鍵があるのは Webhook の通知先だけです"))))
      case Some(t) =>
        val secret = Crypto.randomToken(24)
        val enc = sealSecret(id, secret)
        store.setSecret(f.id, id, enc).as(Right(dto(t.copy(secretEnc = Some(enc)), Some(secret))))
    }

  def delete(f: FormRow, id: UUID): Res[Unit] =
    store.delete(f.id, id).map(ok => Either.cond(ok, (), AppError(ErrorCode.FormTargetNotFound)))

  /** 試しに送る（送信待ちを通さず、その場で送って結果を返す. 1人あたりの回数を数える）. */
  def test(f: FormRow, id: UUID, user: User): Res[Unit] =
    (store.target(f.id, id), tests.hit(user.id.toString)).tupled.flatMap {
      case (None, _) => IO.pure(Left(AppError(ErrorCode.FormTargetNotFound)))
      case (_, Some(_)) => IO.pure(Left(AppError(ErrorCode.TooManyRequests)))
      case (Some(t), None) =>
        send(t, UUID.randomUUID(), FormPayload.test(f, user.name, cfg.publicUrl)).map {
          case (OutboxResult.Sent, _) => Right(())
          case (OutboxResult.Skip(m), _) => Left(AppError(ErrorCode.NotifyTestFailed, Some(m)))
          case (OutboxResult.Retry(m), _) => Left(AppError(ErrorCode.NotifyTestFailed, Some(m)))
        }
    }

  /** イベントを、それを選んだ通知先の送信待ちに積む（responseId は元の回答）. */
  def enqueue(f: FormRow, payload: Json, responseId: Option[UUID]): IO[Unit] =
    store.enqueueEvent(f.id, FormPayload.event(payload), payload, responseId).void

  private def send(t: FormTargetRow, deliveryId: UUID, payload: Json): IO[(OutboxResult, Option[Int])] =
    t.kind match {
      case TargetKind.ChatHook =>
        urlOf(t) match {
          case None => IO.pure((OutboxResult.Skip("URL がありません（開けない場合は、URL を入れ直してください）"), None))
          case Some(u) =>
            NetGuard.check(u, policy).flatMap {
              case Left(r) => IO.pure((OutboxResult.Skip(r.message), None))
              case Right(_) => StuiClient.postHook(hookHttp, u, FormPayload.chat(payload, cfg.zone), AppName)
            }
        }
      case TargetKind.Webhook =>
        (urlOf(t), secretOf(t)) match {
          case (Some(u), Some(sec)) =>
            val body = payload.deepMerge(Json.obj("deliveryId" -> Json.fromString(deliveryId.toString))).noSpaces
            Webhook.post(
              hookHttp,
              policy,
              "Smohua",
              Webhook.Send(u, FormPayload.event(payload), deliveryId.toString, body, sec)
            )
          case _ => IO.pure((OutboxResult.Skip("URL か署名の鍵がありません（開けない場合は、作り直してください）"), None))
        }
      case TargetKind.Mail =>
        (t.address, mailer) match {
          case (_, None) => IO.pure((OutboxResult.Skip("SMTP が設定されていません"), None))
          case (None, _) => IO.pure((OutboxResult.Skip("宛先がありません"), None))
          case (Some(a), Some(m)) =>
            val (subject, body) = FormPayload.mail(payload, cfg.zone, AppName)
            Telemetry.span("mail.send")(m.send(Mail(a, t.name, subject, body))).as((OutboxResult.Sent, None))
        }
      case k => IO.pure((OutboxResult.Skip(s"知らない種類です: $k"), None))
    }

  /** 入力の確認（名前・送り先・きっかけ）. URL は送れる宛先か（内部のアドレスでないか）も確かめる. */
  private def validate(r: FormTargetReq): Res[FormTargetReq] = {
    val name = r.name.trim.take(100)
    val url = r.url.map(_.trim).filter(_.nonEmpty)
    val events = r.events.distinct.filter(FormEvent.all.contains)
    def bad(m: String) = IO.pure(Left(AppError(ErrorCode.FormTargetInvalid, Some(m))))
    if name.isEmpty then bad("名前を入力してください")
    else if events.isEmpty then bad("知らせるきっかけを1つ以上選んでください")
    else
      r.kind match {
        case TargetKind.Mail =>
          r.address.map(_.trim).filter(_.nonEmpty) match {
            case _ if mailer.isEmpty => IO.pure(Left(AppError(ErrorCode.MailNotConfigured)))
            case Some(a) if Forms.isEmail(a) =>
              IO.pure(Right(FormTargetReq(name, r.kind, None, Some(a), events, r.enabled)))
            case _ => bad("メールアドレスの形で入力してください")
          }
        case TargetKind.ChatHook | TargetKind.Webhook =>
          url match {
            case None => bad("送り先の URL を入力してください")
            case Some(u) if u.length > 2000 => bad("URL が長すぎます")
            case Some(u) if !(u.startsWith("https://") || u.startsWith("http://")) => bad("URL は https:// で始めてください")
            case Some(u) =>
              NetGuard.check(u, policy).map {
                case Left(e) => Left(AppError(ErrorCode.NotifyUrlRejected, Some(e.message)))
                case Right(_) => Right(FormTargetReq(name, r.kind, Some(u), None, events, r.enabled))
              }
          }
        case _ => bad("通知先の種類が正しくありません")
      }
  }

  /** secret は作った・作り直したときだけ渡す. 受信 Webhook の URL は伏せる. */
  private def dto(t: FormTargetRow, secret: Option[String] = None): FormTargetDto =
    FormTargetDto(
      t.id,
      t.name,
      t.kind,
      urlOf(t).map(u => if t.kind == TargetKind.ChatHook then sbirds.auth.SecretBox.maskUrl(u) else u),
      t.address,
      secret,
      t.events,
      t.enabled,
      t.lastError,
      t.createdAt
    )

  private def masked(d: FormTargetDto): FormTargetDto =
    d.copy(
      url = d.url.map(u =>
        scala.util.Try(java.net.URI.create(u)).toOption.filter(_.getHost != null).fold("…")(x =>
          s"${x.getScheme}://${x.getHost}/…"
        )
      ),
      secret = None
    )

  /** 送信待ちを送るワーカー（どのノードで動かしてもよい）. */
  def loop: IO[Nothing] = Periodic.run(10.seconds, 5.seconds, ErrorCode.DeliveryWorkerFailed)(deliverDue.void)

  /** 送る時刻が来た送信待ちを1回分送る（送った数）. */
  def deliverDue: IO[Int] =
    store.processDeliveries(50)(d =>
      Telemetry.span("notify.deliver", "notify.kind" -> d.target.kind)(send(d.target, d.id, d.payload)).flatTap(
        (r, _) =>
          Metrics.count("smohua.notifications.sent", "provider" -> d.target.kind, "result" -> resultLabel(r))
      )
    )
}
