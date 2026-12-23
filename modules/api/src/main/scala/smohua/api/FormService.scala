package smohua.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import smohua.core.*
import sbirds.shared.{AppError, Csv}
import smohua.db.*
import sbirds.observe.{Metrics, Telemetry}
import smohua.shared.*

import java.util.UUID

/** フォームの操作（REST・MCP・連携サービスで共通）。権限の確認・保存・監査ログ・通知まで行う。 */
final class FormService(forms: FormStore, notifier: NotifyService, activity: ActivityStore, cfg: ApiConfig) {

  private val NotFound = AppError(ErrorCode.FormNotFound)
  private val SummaryLimit = 5000

  /** フォームごとの回答の送信の回数（IP を変えても数える. 各ノードのメモリで数え、1台あたりはノードの数で割る）. */
  private val perForm = sbirds.http.RateLimit.counter(cfg.rateLimit.perNode(cfg.formSubmitPerMinute))

  /** 持ち主か（システム管理者も、共有されていないフォームは見えない. 管理画面では持ち主・共有だけを変えられる）. */
  private def isOwner(s: AuthSession, f: FormRow): Boolean = f.ownerId == s.user.id

  /** 自分の役割（持ち主は owner。共有されていなければ None）. */
  def role(s: AuthSession, f: FormRow): IO[Option[String]] =
    if isOwner(s, f) then IO.pure(Some(FormRole.Owner)) else forms.sharedRole(f.id, s.user.id)

  /**
   * フォームを読み、操作 a をしてよいかを確かめる（判定は FormAction.check）. 役割も返す.
   * 共有されていない人には存在を見せない（404）.
   */
  def authorize(s: AuthSession, id: UUID, a: FormAction): Res[(FormRow, String)] =
    forms.find(id).flatMap {
      case None => IO.pure(Left(NotFound))
      case Some(f) =>
        role(s, f).map(r =>
          FormAction.check(r, s.canWrite, a).left.map(AppError(_)).map(_ => (f, r.getOrElse(FormRole.Viewer)))
        )
    }

  /** フォームを読み、操作 a をしてよいかを確かめる（既定は見るだけ）. */
  def access(s: AuthSession, id: UUID, a: FormAction = FormAction.View): Res[FormRow] =
    authorize(s, id, a).map(_.map(_._1))

  /** 役割 r で操作 a ができなければ、そのエラー（項目ごとの確かめ）. */
  private def need(r: String, a: FormAction): Either[AppError, Unit] =
    Either.cond(a.allows(r), (), AppError(a.denied))

  def dto(s: AuthSession, f: FormRow): IO[FormDto] =
    (forms.editors(f.id), forms.viewers(f.id), forms.stats(f.id), forms.briefs(List(f.ownerId)), role(s, f)).mapN {
      (es, vs, st, owner, r) =>
        val mine = r.getOrElse(FormRole.Viewer)
        FormDto(
          f.id,
          f.title,
          f.description,
          f.status,
          f.access,
          f.oneResponse,
          f.confirmation,
          f.questions,
          f.notice,
          f.schedule,
          f.appearance,
          owner.headOption.getOrElse(UserBrief(f.ownerId, "", None)),
          es,
          st._1,
          st._2,
          f.createdAt,
          f.updatedAt,
          canEdit = s.canWrite && FormAction.Edit.allows(mine),
          viewers = vs,
          role = mine
        )
    }

  def create(s: AuthSession, r: CreateFormReq): Res[FormDto] =
    (Forms.title(r.title), Forms.normalize(r.questions.getOrElse(Nil))).tupled match {
      case Left(m) => IO.pure(Left(AppError(ErrorCode.FormInvalid, m)))
      case Right((title, qs)) =>
        Telemetry.span("form.create")(forms.create(
          s.user.id,
          title,
          r.description.getOrElse("").trim.take(5000),
          qs
        )).flatMap { f =>
          Metrics.count("smohua.forms.created", "via" -> s.viaString) *>
            activity.audit(
              Some(s.user.id),
              s.viaString,
              "form.create",
              Some(f.id.toString),
              Json.obj("title" -> title.asJson)
            ) *>
            dto(s, f).map(Right(_))
        }
    }

  def update(s: AuthSession, id: UUID, r: UpdateFormReq): Res[FormDto] =
    authorize(s, id, FormAction.Edit).flatMap {
      case Left(f) => IO.pure(Left(f))
      case Right((f, role)) =>
        val status = r.status.getOrElse(f.status)
        val acc = r.access.getOrElse(f.access)
        def invalid(m: String) = AppError(ErrorCode.FormInvalid, m)
        val checked: Either[
          AppError,
          (Option[String], Option[List[QuestionDto]], Option[FormScheduleDto], Option[FormAppearanceDto])
        ] =
          for {
            title <- r.title.traverse(Forms.title).left.map(invalid)
            qs <- r.questions.traverse(Forms.normalize).left.map(invalid)
            sch <- r.schedule.traverse(Forms.schedule).left.map(invalid)
            look <- r.appearance.traverse(Forms.appearance).left.map(invalid)
            _ <- Either.cond(
              FormStatus.all.contains(status),
              (),
              AppError(ErrorCode.FormStatusInvalid, s"status は ${FormStatus.all.mkString("・")} のどれかです")
            )
            _ <- Either.cond(
              FormAccess.all.contains(acc),
              (),
              AppError(ErrorCode.FormAccessInvalid, s"access は ${FormAccess.all.mkString("・")} のどれかです")
            )
            _ <-
              Either.cond(
                !(status == FormStatus.Open && qs.getOrElse(f.questions).isEmpty),
                (),
                AppError(ErrorCode.FormNoQuestions)
              )
            _ <- Either.cond(
              !(r.oneResponse.getOrElse(f.oneResponse) && acc == FormAccess.Anyone),
              (),
              AppError(ErrorCode.FormOneResponseNeedsLogin)
            )
            _ <- Either.cond(r.editorIds.forall(_.size <= 50), (), AppError(ErrorCode.FormTooManyEditors))
            _ <- Either.cond(r.viewerIds.forall(_.size <= 50), (), AppError(ErrorCode.FormTooManyViewers))
            _ <- if r.editorIds.isEmpty && r.viewerIds.isEmpty then Right(()) else need(role, FormAction.Share)
            // チャンネルへの知らせは持ち主の stui の連携で送るので、送り先は持ち主だけが決める
            _ <-
              if r.notice.forall(n => channel(n) == channel(f.notice)) then Right(())
              else need(role, FormAction.ChangeChannel)
          } yield (title, qs, sch, look)
        checked match {
          case Left(e) => IO.pure(Left(e))
          case Right((title, qs, sch, look)) =>
            forms.update(
              id,
              title,
              r.description.map(_.trim.take(5000)),
              r.status,
              r.access,
              r.oneResponse,
              r.confirmation.map(_.trim.take(2000)),
              qs,
              r.notice.map(n => n.copy(stuiChannel = channel(n))),
              r.editorIds,
              sch,
              look,
              r.viewerIds
            ).flatMap {
              case None => IO.pure(Left(NotFound))
              case Some(g) =>
                // 受付を始めた・締め切ったなら知らせる（受付期間を変えたときも）
                notifier.syncAccepting(Some(id)).start *>
                  IO.whenA(r.status.exists(_ != f.status))(Metrics.count(
                    "smohua.forms.status_changed",
                    "status" -> status
                  ) *>
                    activity.audit(
                      Some(s.user.id),
                      s.viaString,
                      "form.status",
                      Some(id.toString),
                      Json.obj("status" -> status.asJson)
                    )) *>
                  dto(s, g).map(Right(_))
            }
        }
    }

  private def channel(n: FormNotifyDto): String = n.stuiChannel.trim.take(100)

  def delete(s: AuthSession, id: UUID): Res[Unit] =
    access(s, id, FormAction.Delete).flatMap {
      case Left(f) => IO.pure(Left(f))
      case Right(f) => remove(s, f)
    }

  private def remove(s: AuthSession, f: FormRow): Res[Unit] =
    forms.delete(f.id) *> activity.audit(
      Some(s.user.id),
      s.viaString,
      "form.delete",
      Some(f.id.toString),
      Json.obj("title" -> f.title.asJson)
    ).as(Right(()))

  // ---------------------------------------------------------------- 管理画面（システム管理者）

  /** フォームの持ち主と共有（中身は返さない）. */
  def adminSharing(id: UUID): Res[FormSharingDto] =
    forms.find(id).flatMap {
      case None => IO.pure(Left(NotFound))
      case Some(f) => (forms.briefs(List(f.ownerId)), forms.editors(id), forms.viewers(id)).mapN((o, es, vs) =>
          Right(FormSharingDto(o.headOption.getOrElse(UserBrief(f.ownerId, "", None)), es, vs))
        )
    }

  /** 持ち主と共有を変える（管理画面から. 共有されていないフォームも）. */
  def adminShare(s: AuthSession, id: UUID, r: FormSharingReq): Res[FormSharingDto] =
    if r.editorIds.size > 50 then IO.pure(Left(AppError(ErrorCode.FormTooManyEditors)))
    else if r.viewerIds.size > 50 then IO.pure(Left(AppError(ErrorCode.FormTooManyViewers)))
    else
      forms.setSharing(id, r.ownerId, r.editorIds, r.viewerIds).flatMap {
        case None => IO.pure(Left(NotFound))
        case Some(false) => IO.pure(Left(AppError(ErrorCode.UserNotFound)))
        case Some(true) => activity.audit(
            Some(s.user.id),
            s.viaString,
            "admin.form.sharing",
            Some(id.toString),
            r.asJson
          ) *> adminSharing(id)
      }

  def adminDelete(s: AuthSession, id: UUID): Res[Unit] =
    forms.find(id).flatMap(_.fold(IO.pure(Left(NotFound)))(remove(s, _)))

  /** 質問と設定を写した新しいフォーム（下書き。回答は写さない）。 */
  def duplicate(s: AuthSession, id: UUID): Res[FormDto] =
    access(s, id, FormAction.Edit).flatMap {
      case Left(f) => IO.pure(Left(f))
      case Right(f) =>
        forms.create(s.user.id, (f.title + " のコピー").take(200), f.description, f.questions).flatMap(n =>
          forms.update(
            n.id,
            None,
            None,
            None,
            Some(f.access),
            Some(f.oneResponse),
            Some(f.confirmation),
            None,
            Some(f.notice),
            None,
            appearance = Some(f.appearance)
          )
            .flatMap(g => dto(s, g.getOrElse(n)).map(Right(_)))
        )
    }

  // ---------------------------------------------------------------- 回答する側

  /** 回答する人に見せるフォーム。下書きは、共有された人（見るだけの人も）が見られる（プレビュー）。 */
  def public(s: Option[AuthSession], id: UUID): Res[PublicFormDto] =
    forms.find(id).flatMap {
      case None => IO.pure(Left(NotFound))
      case Some(f) =>
        val editor = s.fold(IO.pure(false))(x => role(x, f).map(_.isDefined))
        val done = s.filter(_ => f.oneResponse).fold(IO.pure(false))(x => forms.answered(id, x.user.id))
        (editor, done).mapN {
          (ed, answered) =>
            if f.status == FormStatus.Draft && !ed then Left(NotFound)
            else {
              val needLogin = f.access == FormAccess.Login && s.isEmpty
              // ログインが要るフォームは、ログインするまで質問を見せない
              Right(PublicFormDto(
                f.id,
                f.title,
                if needLogin then "" else f.description,
                f.status,
                f.access,
                f.oneResponse,
                if needLogin then Nil else f.questions,
                answered,
                needLogin,
                f.phase(java.time.Instant.now()),
                f.schedule,
                f.appearance
              ))
            }
        }
    }

  def submit(s: Option[AuthSession], id: UUID, r: SubmitReq): Res[SubmittedDto] =
    Telemetry.span("form.submit", "form.id" -> id.toString)(forms.find(id).flatMap {
      case None => IO.pure(Left(NotFound))
      case Some(f) if !f.isOpen =>
        IO.pure(Left(f.phase(java.time.Instant.now()) match {
          case FormPhase.Draft => NotFound
          case FormPhase.Before => AppError(ErrorCode.FormNotYetOpen)
          case _ => AppError(ErrorCode.FormClosed)
        }))
      case Some(f) if f.access == FormAccess.Login && s.isEmpty =>
        IO.pure(Left(AppError(ErrorCode.ResponseLoginRequired)))
      case Some(_) if s.exists(!_.canWrite) => IO.pure(Left(AppError(ErrorCode.ApiKeyReadOnly)))
      case Some(f) =>
        Forms.validate(f.questions, r.answers) match {
          case Left(errs) => IO.pure(Left(AppError(ErrorCode.AnswerInvalid, errs.mkString("\n"))))
          // 画面には見えない入力欄（website）に値があるのは、機械的な投稿. 受け付けたように見せて保存しない
          case Right(_) if r.website.exists(_.trim.nonEmpty) =>
            Metrics.count("smohua.responses.rejected", "reason" -> "honeypot")
              .as(Right(SubmittedDto(UUID.randomUUID(), f.confirmation)))
          case Right(answers) =>
            // URL を知っている人が答えるフォームは匿名（ログインしていても、だれが答えたかは記録しない）
            val who = s.filter(_ => f.access == FormAccess.Login)
            perForm.traverse(_.hit(id.toString)).map(_.flatten).flatMap {
              case Some(_) =>
                Metrics.count(
                  "smohua.responses.rejected",
                  "reason" -> "form_rate"
                ).as(Left(AppError(ErrorCode.FormBusy)))
              case None => forms.submit(id, who.map(_.user.id), answers, cfg.maxResponses)
            }.flatMap {
              case Left(e) => IO.pure(Left(e))
              case Right(row) =>
                Metrics.count(
                  "smohua.responses.submitted",
                  "access" -> f.access,
                  "via" -> s.fold("anonymous")(_.viaString)
                ) *>
                  notifier.responseArrived(
                    f,
                    row,
                    who.map(_.user)
                  ).start.as(Right(SubmittedDto(row.id, f.confirmation)))
            }
        }
    })

  // ---------------------------------------------------------------- 回答を見る側

  def summary(f: FormRow): IO[FormSummaryStatsDto] =
    Telemetry.span(
      "form.summary",
      "form.id" -> f.id.toString
    )((forms.stats(f.id), forms.answers(f.id, SummaryLimit)).mapN((st, as) =>
      FormSummaryStatsDto(f.id, f.title, f.status, st._1, st._2, Forms.summarize(f.questions, as))
    ))

  private val CsvPage = 1000

  /**
   * 回答の CSV（ファイル名と本文）. 古い順に、1000件ずつ読みながら流す（Excel で開けるよう BOM を付ける）.
   * 日時は見る人のタイムゾーンで書く.
   */
  def csv(s: AuthSession, f: FormRow): (String, fs2.Stream[IO, Byte]) = {
    val zone = scala.util.Try(java.time.ZoneId.of(s.user.timezone)).getOrElse(cfg.zone)
    val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
    val qs = f.questions
    def page(after: Option[Long]): fs2.Stream[IO, String] =
      fs2.Stream.eval(forms.responsesAfter(f.id, after, CsvPage)).flatMap { rs =>
        val lines = rs.map(r =>
          Csv.line(List(r.seq.toString, fmt.format(r.createdAt), r.respondent.fold("")(_.name)) ++
            qs.map(Answers.of(r.answers, _)))
        )
        fs2.Stream.emits(lines) ++ (if rs.size < CsvPage then fs2.Stream.empty else page(rs.lastOption.map(_.seq)))
      }
    (
      f.title.take(60) + ".csv",
      (fs2.Stream.emit(Csv.Bom + Csv.line(Forms.csvHeader(qs))) ++ page(None)).through(fs2.text.utf8.encode)
    )
  }

  def deleteResponse(s: AuthSession, id: UUID, responseId: UUID): Res[Unit] =
    access(s, id, FormAction.DeleteResponse).flatMap {
      case Left(f) => IO.pure(Left(f))
      case Right(_) =>
        forms.deleteResponse(id, responseId).flatMap {
          case false => IO.pure(Left(AppError(ErrorCode.ResponseNotFound)))
          case true => activity.audit(
              Some(s.user.id),
              s.viaString,
              "response.delete",
              Some(responseId.toString),
              Json.obj("form" -> id.asJson)
            ).as(Right(()))
        }
    }

  /** 連携サービス（skiwi のブロックなど）向け: フォームの題名・状態・回答の数（見られるものだけ）。 */
  def lookup(s: AuthSession, ids: List[UUID]): IO[List[Json]] = {
    val wanted = ids.distinct
    for {
      found <- forms.findMany(wanted)
      shared <- forms.sharedRoles(found.map(_.id), s.user.id)
      seen = found.filter(f => isOwner(s, f) || shared.contains(f.id))
      stats <- forms.statsMany(seen.map(_.id))
      byId = seen.map(f => f.id -> f).toMap
    } yield wanted.flatMap(byId.get).map { f =>
      val (count, last) = stats.getOrElse(f.id, (0, None))
      Json.obj(
        "id" -> f.id.asJson,
        "title" -> f.title.asJson,
        "status" -> f.status.asJson,
        "questions" -> f.questions.size.asJson,
        "responses" -> count.asJson,
        "lastResponseAt" -> last.asJson,
        "url" -> s"${cfg.publicUrl}${Paths.responses(f.id)}".asJson
      )
    }
  }
}
