package smohua.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.Crypto
import sbirds.http.{SessionAuthBase, SessionCookie}
import smohua.auth.ApiKeys
import smohua.core.*
import smohua.db.*

import java.time.Instant

/** 認証: Cookie のセッション、または `Authorization: Bearer <APIキー>`。 */
final class SessionAuth(users: UserStore, cfg: ApiConfig)
  extends SessionAuthBase[AuthSession](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike
  ) {

  private def isAdmin(u: User, gs: List[Group]) = u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name))

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[AuthSession]] =
    users.findKey(hash, now).map(_.map { (u, gs, kid, scopes, x) =>
      val mcp = SessionAuthBase.mcp(req, "X-Smohua-Mcp")
      AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet, x, mcp))
    })

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] =
    users.findSession(hash, now).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** 認証がまだ有効か（ログアウト・ユーザーの無効化・キーの失効の後は false）。開いたままの SSE の確認用で、ユーザー・グループは読まない。 */
  def alive(req: Request[IO]): IO[Boolean] =
    bearer(req) match {
      case Some(token) => users.keyAlive(Crypto.sha256(token), Instant.now())
      case None =>
        cookie.hash(req).fold(IO.pure(false))(hash => users.sessionAlive(hash, Instant.now()))
    }

  /** claims: LoginResult.sessionClaims（OIDC でログインしたとき. ID トークンそのものは持たない）. */
  def issue(user: User, claims: Option[String] = None): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, expires, claims))

  /** セッションを消す. 返すのは Cookie を消す指示. */
}
