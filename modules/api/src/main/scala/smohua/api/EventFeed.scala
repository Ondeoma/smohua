package smohua.api

import cats.effect.*
import cats.syntax.all.*
import fs2.Stream
import cats.effect.std.Queue
import smohua.core.ErrorCode
import smohua.db.*
import sbirds.db.{GapCursor, SeenWindow}

import java.util.UUID
import scala.concurrent.duration.*

/**
 * 変更の配信（SSE）。各ノードが0.5秒ごとに新しい変更履歴（form_event）と通知を DB で確かめ、そのノードにつないでいる画面へ知らせる
 * （ノードどうしの連絡は不要。DB がどのノードの変更も持っているため）。
 * 別のノードの書き込みが番号の順にコミットされるとは限らないので、変更履歴は読み位置（GapCursor）のすき間も読み直し、
 * 通知は直近の NotifyWindow の間のものを読み直して、初めてのものだけを配る（取りこぼさない）。
 * 接続ごとに上限付きのキューを持ち、あふれたら捨てる（受け取らない接続があっても、ほかの人への配信を止めない。
 * 画面はつなぎ直したとき・定期的に読み直して追いつく）。ユーザーごとの接続数にも上限がある。
 */
final class EventFeed private (forms: FormStore,
                               subs: Ref[IO, Map[Long, Queue[IO, FeedItem]]],
                               perUser: Ref[IO, Map[UUID, Int]],
                               ids: Ref[IO, Long]) {

  private val MaxPerUser = 20

  /** 通知を読み直す窓（これより長くかかったトランザクションの通知は、画面の定期の読み直しで追いつく）。 */
  private val NotifyWindow = 60.seconds

  private def publish(item: FeedItem): IO[Unit] = subs.get.flatMap(_.values.toList.traverse_(_.tryOffer(item)))

  def loop: IO[Nothing] =
    forms.latestEvent.flatMap { start =>
      def step(cursor: GapCursor, notified: SeenWindow[UUID]): IO[(GapCursor, SeenWindow[UUID])] =
        for {
          evs <- forms.eventsAfter(cursor.last, cursor.pending)
          now <- IO.realTime.map(_.toMillis)
          (nextCursor, fresh) = cursor.advance(evs.map(_._1), now)
          newEvs = evs.filter(e => fresh.contains(e._1))
          // つないでいる画面がなければ、だれに配るかは調べない
          any <- subs.get.map(_.nonEmpty)
          // 同じフォームの変更が続いても、受け取る人はまとめて1回で読む
          ws <- if any then forms.watchersOf(newEvs.map(_._2).distinct) else IO.pure(Map.empty[UUID, Set[UUID]])
          _ <- IO.whenA(any)(newEvs.traverse_((id, f, kind) =>
            publish(FeedItem.Changed(f, id, kind, ws.getOrElse(f, Set.empty)))
          ))
          ns <- forms.notifiedWithin(NotifyWindow)
          (nextNotified, freshNs) = notified.advance(ns.map(_._1), now)
          users = ns.filter(n => freshNs.contains(n._1)).map(_._2).distinct
          _ <- users.traverse_(u => publish(FeedItem.Notified(u)))
        } yield (nextCursor, nextNotified)
      def go(cursor: GapCursor, notified: SeenWindow[UUID]): IO[Nothing] =
        IO.sleep(500.millis) *> step(cursor, notified).handleErrorWith(e =>
          sbirds.observe.Log.report(ErrorCode.EventFeedFailed, e.toString, e).as((cursor, notified))
        )
          .flatMap((c, n) => go(c, n))
      // 起動前の通知は配らない（窓の中にあるものを配り済みにしておく）
      (forms.notifiedWithin(NotifyWindow), IO.realTime.map(_.toMillis)).flatMapN((ns, now) =>
        go(GapCursor(start), SeenWindow[UUID](NotifyWindow.toMillis).advance(ns.map(_._1), now)._1)
      )
    }

  /** 購読する。接続が多すぎれば None。 */
  def subscribe(user: UUID): IO[Option[Stream[IO, FeedItem]]] =
    perUser.modify { m =>
      val n = m.getOrElse(user, 0)
      if n >= MaxPerUser then (m, false) else (m.updated(user, n + 1), true)
    }.flatMap {
      case false => IO.pure(None)
      case true =>
        val release = perUser.update(m => m.get(user).fold(m)(n => if n <= 1 then m - user else m.updated(user, n - 1)))
        Some(Stream.bracket(
          (Queue.dropping[IO, FeedItem](1024), ids.getAndUpdate(_ + 1)).tupled.flatTap((q, id) =>
            subs.update(_ + (id -> q))
          )
        )((_, id) => subs.update(_ - id) *> release).flatMap((q, _) => Stream.fromQueueUnterminated(q))).pure[IO]
    }
}

object EventFeed {
  def apply(forms: FormStore): IO[EventFeed] =
    (Ref.of[IO, Map[Long, Queue[IO, FeedItem]]](Map.empty), Ref.of[IO, Map[UUID, Int]](Map.empty), Ref.of[IO, Long](0L))
      .mapN(new EventFeed(forms, _, _, _))
}
