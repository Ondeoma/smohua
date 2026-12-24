package smohua.api

import cats.effect.*
import org.http4s.*
import smohua.core.*
import sbirds.http.RouteHelpers

/**
 * *Routes に共通の補助（エラー応答・認証）。本文・クエリ・パスの UUID・302 は sbirds.http.RouteHelpers。
 */
trait RouteSupport extends RouteHelpers {
  protected def sessions: SessionAuth

  protected def bodyInvalid: sbirds.shared.ErrorCode = ErrorCode.RequestBodyInvalid

  /** POST だが読み取りだけの API（本文で条件を送るもの）。 */
  private val readOnlyPosts = Set("/api/forms/lookup")
  private def readOnlyPost(req: Request[IO]): Boolean = req.method == Method.POST &&
    readOnlyPosts.contains(req.pathInfo.renderString)

  /** ログインしていなければ 401。更新系の要求を read スコープのキーで送ったら 403。 */
  protected def authed(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessions.fromRequest(req).flatMap {
      case None => err(ErrorCode.NotLoggedIn)
      case Some(s) =>
        // 操作したユーザーを、トレース（スパンの属性）とこの中のログに載せる
        withUser(s.user.id, s.user.name) {
          if !s.canWrite && !Guards.SafeMethods.contains(req.method) && !readOnlyPost(req) then
            err(ErrorCode.ApiKeyNeedsWrite)
          else f(s)
        }
    }

  /** システム管理者のみ（APIキーは admin スコープが必要）。 */
  protected def admin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  /** Cookie のセッションのみ（APIキーの発行など）。 */
  protected def sessionOnly(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.isSession then f(s) else err(ErrorCode.SessionOnly))

  /** 画面のセッションのシステム管理者だけ（見えないものの持ち主・共有を変える. キーが漏れても、自分を加えて中身を読めないようにする）. */
  protected def sessionAdmin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessionOnly(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  protected def urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

  /** 同じサイトの中のパスか（ログイン・連携の後に戻る先）。 */
  protected def localPath(p: String): Boolean = sbirds.shared.SafePath.isLocal(p)

}
