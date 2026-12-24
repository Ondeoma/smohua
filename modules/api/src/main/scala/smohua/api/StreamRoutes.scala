package smohua.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import sbirds.http.Sse
import smohua.core.ErrorCode

import java.util.UUID

/** 画面に知らせる出来事（フォームの変更・回答、ユーザーへの通知）。watchers はそのフォームの持ち主と共有した人（編集できる人・回答を見るだけの人）。 */
enum FeedItem {
  case Changed(
    formId: UUID,
    eventId: Long,
    kind: String,
    watchers: Set[UUID])
  case Notified(
    userId: UUID)
}

final class StreamRoutes(feed: EventFeed, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {

    /**
     * 画面への知らせ。自分のフォーム（持ち主・編集できるもの）に変更や回答があれば change（{form, kind}）、
     * 自分への通知があれば notify を送る。届いたら画面が読み直す。
     */
    case req @ GET -> Root / "api" / "stream" => getStream(req)
  }

  private def getStream(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      feed.subscribe(s.user.id).flatMap {
        case None => err(ErrorCode.TooManyStreams)
        case Some(items) =>
          IO.pure(Sse.response("smohua.sse.connections", sessions.alive(req))(items.collect {
            case FeedItem.Changed(f, id, kind, ws) if ws.contains(s.user.id) =>
              Sse.event("change", Json.obj("latest" -> id.asJson, "form" -> f.asJson, "kind" -> kind.asJson))
            case FeedItem.Notified(u) if u == s.user.id => Sse.event("notify")
          }))
      }
    )
}
