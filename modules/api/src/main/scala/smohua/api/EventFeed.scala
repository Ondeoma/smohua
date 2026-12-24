package smohua.api

import cats.effect.*
import cats.syntax.all.*
import fs2.Stream
import sbirds.db.FeedLoop
import sbirds.http.FeedHub
import sbirds.observe.Log
import smohua.core.ErrorCode
import smohua.db.*

import java.util.UUID
import scala.concurrent.duration.*

/** 変更の配信（SSE）。0.5秒ごとに新しい変更履歴（form_event）と通知を DB で確かめ（FeedLoop）、つないでいる画面へ知らせる（FeedHub）。 */
final class EventFeed private (forms: FormStore, hub: FeedHub[FeedItem]) {

  def loop: IO[Nothing] =
    FeedLoop.run(500.millis, forms.latestEvent, forms.eventsAfter, _._1, forms.notifiedWithin)(
      evs =>
        // つないでいる画面がなければ、だれに配るかは調べない. 同じフォームの変更が続いても、受け取る人はまとめて1回で読む
        hub.users.map(_.nonEmpty).ifM(
          forms.watchersOf(evs.map(_._2).distinct).flatMap(ws =>
            evs.traverse_((id, f, kind) => hub.publish(FeedItem.Changed(f, id, kind, ws.getOrElse(f, Set.empty))))
          ),
          IO.unit
        ),
      _.traverse_(u => hub.publishTo(u, FeedItem.Notified(u))),
      e => Log.report(ErrorCode.EventFeedFailed, e.toString, e)
    )

  /** 購読する。接続が多すぎれば None。 */
  def subscribe(user: UUID): IO[Option[Stream[IO, FeedItem]]] = hub.subscribe(user)
}

object EventFeed {
  def apply(forms: FormStore): IO[EventFeed] = FeedHub[FeedItem]().map(new EventFeed(forms, _))
}
