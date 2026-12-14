package smohua.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import smohua.core.*
import smohua.shared.*

import java.time.Instant
import java.util.UUID

/** ユーザー・グループ・セッション・ログイン途中の状態・APIキー。 */
final class UserStore(xa: Transactor[IO]) extends TxStore(xa) {

  private val userCols =
    fr"u.id, u.sub, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.timezone, u.idp_revoked_at is not null"

  // ---------------------------------------------------------------- ユーザー

  /**
   * ログイン時に作成・更新する。アイコン（avatar）は IdP（sruru）で登録したもの（picture）をそのまま写す。IdP で外されていたら（None）こちらも外す。
   * timezone は新しく作るときだけ使う。IdP で止めた印は外す（ログインできた＝IdP が使ってよいと判断した）。管理者が付けた disabled は変えない。
   */
  def upsert(sub: String,
             name: String,
             email: Option[String],
             avatar: Option[String],
             timezone: String = "Asia/Tokyo"): IO[User] = tx(
    sql"""insert into app_user (id, sub, name, email, avatar_url, timezone, last_login_at)
          values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, $timezone, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email, avatar_url = excluded.avatar_url,
            last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          returning id, sub, name, email, avatar_url, is_admin, disabled, timezone, idp_revoked_at is not null""".query[
      User
    ].unique
  )

  /**
   * まだログインしたことのない IdP の利用者を、編集できる人の候補に出せるよう先に登録する（すでにあれば何もしない）。
   * ログインしたときに upsert が名前・アイコン・最後のログインを入れる。
   */
  def preRegister(sub: String, name: String, email: Option[String]): IO[Unit] = tx(
    sql"""insert into app_user (id, sub, name, email) values (${UUID.randomUUID()}, $sub, $name, $email)
          on conflict (sub) do nothing""".update.run
  ).void

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  def findC(id: UUID): ConnectionIO[Option[User]] =
    (fr"select" ++ userCols ++ fr"from app_user u where u.id = $id").query[User].option

  /** ログイン時に IdP の groups クレームで所属を置き換える。 */
  def syncGroups(userId: UUID, names: List[String]): IO[Unit] = tx {
    val ns = names.map(_.trim).filter(_.nonEmpty).distinct
    for {
      ids <- ns.traverse(n =>
        sql"""insert into user_group (id, name) values (${UUID.randomUUID()}, $n)
              on conflict (name) do update set name = excluded.name returning id""".query[UUID].unique
      )
      _ <- sql"delete from group_member where user_id = $userId".update.run
      _ <- ids.traverse_(g =>
        sql"insert into group_member (group_id, user_id) values ($g, $userId) on conflict do nothing".update.run
      )
    } yield ()
  }

  /** 一覧（管理画面・編集できる人の候補）。q で名前・メールアドレスを絞る。 */
  def list(q: Option[String], includeDisabled: Boolean, limit: Int = 500): IO[List[UserDto]] = tx {
    val where = List(
      q.map(_.trim).filter(_.nonEmpty).map(s =>
        fr"(u.name ilike ${Sql.containing(s)} or u.email ilike ${Sql.containing(s)})"
      ),
      Option.when(!includeDisabled)(fr"not u.disabled and u.idp_revoked_at is null")
    ).flatten
    (fr"""select u.id, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.last_login_at,
                 coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
                 u.idp_revoked_at is not null
          from app_user u""" ++ Sql.whereAnd(where) ++ fr"order by u.name limit $limit")
      .query[(UUID, String, Option[String], Option[String], Boolean, Boolean, Option[Instant], List[String], Boolean)]
      .map((id, n, e, a, ad, d, l, g, r) => UserDto(id, n, e, a, ad, d, l, g, r)).to[List]
  }

  /**
   * 管理者の権限・無効を変える。無効にしたら、セッションを消し、その人が持ち主の受付中のフォームを締め切る
   * （持ち主のいないフォームに回答が集まり続け、通知先へも送られ続けないように。管理者は開き直せる）。
   */
  def update(id: UUID, isAdmin: Option[Boolean], disabled: Option[Boolean]): IO[Boolean] = tx {
    val sets = List(isAdmin.map(v => fr"is_admin = $v"), disabled.map(v => fr"disabled = $v")).flatten
    if sets.isEmpty then findC(id).map(_.isDefined)
    else
      for {
        n <- (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run
        _ <- if disabled.contains(true) then
          sql"delete from session where user_id = $id".update.run *>
            sql"""with closed as (
                    update form set status = 'closed', updated_at = now()
                    where owner_id = $id and status = 'open' and deleted_at is null returning id)
                  insert into form_event (form_id, kind) select id, 'form.updated' from closed""".update.run
        else 0.pure[ConnectionIO]
      } yield n > 0
  }

  /** 使える人（無効・IdP で停止中でない）だけに絞る（通知の宛先）。 */
  def activeOf(ids: List[UUID]): IO[Set[UUID]] =
    if ids.isEmpty then IO.pure(Set.empty)
    else
      tx(sql"""select id from app_user where id = any(${ids.distinct.toArray}) and not disabled and idp_revoked_at is null"""
        .query[UUID].to[List]).map(_.toSet)

  // ---------------------------------------------------------------- IdP（sruru）で使えなくなった利用者

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql()

  /**
   * IdP で止める: 印を付け（付いていれば時刻はそのまま）、画面のセッションを消す（開いたままの SSE は次の確認で切れる）。
   * API キーは消さず、使うたびに印を見て断る。フォームは締め切らない（IdP で戻したときに元のまま使えるように）。
   * 知らない sub は None。止めた人の id と、今回はじめて止めたか（監査ログを重ねないため）を返す。
   */
  def idpRevoke(sub: String, reason: String): IO[Option[(UUID, Boolean)]] =
    tx(idp.revoke(sub, reason)).map(_.map(r => (r.id, r.newly)))

  /** IdP で止めた印だけを外す（管理者が手で付けた disabled は変えない）。外した人の id を返す。 */
  def idpRestore(sub: String): IO[Option[UUID]] = tx(idp.restore(sub))

  /** IdP との照らし合わせに使う sub の一覧（止めた人・先に登録しただけの人も含める。開発用のログインの人は除く）。 */
  def oidcSubs: IO[List[String]] = tx(idp.subs())

  // ---------------------------------------------------------------- セッション

  /** claims: ID トークンのうち要る項目だけの JSON（LoginResult.sessionClaims. OIDC でログインしたとき）. */
  def createSession(hash: Array[Byte], userId: UUID, expires: Instant, claims: Option[String] = None): IO[Unit] = tx(
    sql"insert into session (token_hash, user_id, expires_at, sso_claims) values ($hash, $userId, $expires, $claims)".update.run.void
  )

  /** ユーザーと所属するグループを1回で読む列（u は app_user。グループは名前の順）。 */
  private val userWithGroups = userCols ++
    fr""",
    coalesce((select array_agg(g.id order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
    coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')"""

  private def withGroups(u: User, ids: List[UUID], names: List[String]): (User, List[Group]) =
    (u, ids.zip(names).map(Group(_, _)))

  def findSession(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group])]] = tx(
    (fr"select" ++ userWithGroups ++ fr"""from session s join app_user u on u.id = s.user_id
      where s.token_hash = $hash and s.expires_at > $now and not u.disabled and u.idp_revoked_at is null""")
      .query[(User, List[UUID], List[String])].option.map(_.map(withGroups))
  )

  /** セッションがまだ有効か（ユーザーが無効にされていないか）だけを確かめる（開いたままの SSE の確認用。グループは読まない）。 */
  def sessionAlive(hash: Array[Byte], now: Instant): IO[Boolean] = tx(
    sql"""select exists(select 1 from session s join app_user u on u.id = s.user_id
          where s.token_hash = $hash and s.expires_at > $now and not u.disabled and u.idp_revoked_at is null)""".query[
      Boolean
    ].unique
  )

  /** セッションに持った IdP の項目（sso_claims. OIDC でログインしたとき. 前の版では ID トークンそのもの）. */
  def sessionClaims(hash: Array[Byte]): IO[Option[String]] =
    tx(sql"select coalesce(sso_claims, id_token) from session where token_hash = $hash".query[Option[
      String
    ]].option.map(_.flatten))

  def deleteSession(hash: Array[Byte]): IO[Unit] =
    tx(sql"delete from session where token_hash = $hash".update.run.void)

  def purgeExpired(now: Instant): IO[Unit] = tx(sql"delete from session where expires_at < $now".update.run *>
    sql"delete from login_state where created_at < now() - interval '1 hour'".update.run.void)

  // ---------------------------------------------------------------- ログイン途中の状態（OIDC）

  def saveLoginState(state: String, verifier: String, nonce: String, returnTo: String): IO[Unit] = tx(
    sql"insert into login_state (state, verifier, nonce, return_to) values ($state, $verifier, $nonce, $returnTo)".update.run.void
  )

  /** 取り出して消す（1回だけ使える）。 */
  def takeLoginState(state: String): IO[Option[(String, String, String)]] = tx(
    sql"""delete from login_state where state = $state and created_at > now() - interval '15 minutes'
          returning verifier, nonce, return_to""".query[(String, String, String)].option
  )

  // ---------------------------------------------------------------- APIキー

  def createKey(userId: UUID,
                name: String,
                prefix: String,
                hash: Array[Byte],
                scopes: List[String],
                expires: Option[Instant]): IO[ApiKeyDto] = tx(
    sql"""insert into api_key (id, user_id, name, prefix, key_hash, scopes, expires_at)
          values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, ${scopes.toArray}, $expires)
          returning id, name, prefix, scopes, created_at, expires_at, last_used_at, oauth_client""".query[ApiKeyDto].unique
  )

  def keys(userId: UUID): IO[List[ApiKeyDto]] = tx(
    sql"""select id, name, prefix, scopes, created_at, expires_at, last_used_at, oauth_client from api_key
          where user_id = $userId and revoked_at is null order by created_at desc""".query[ApiKeyDto].to[List]
  )

  def revokeKey(userId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update api_key set revoked_at = now() where id = $id and user_id = $userId and revoked_at is null".update.run.map(
      _ > 0
    )
  )

  /** 有効なキー（ユーザー・グループ・キーの ID・スコープ・クライアント）。最終使用日時は1分単位で記録する。 */
  def findKey(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group], UUID, List[String], Option[String])]] =
    tx(
      (fr"select k.id, k.scopes, k.oauth_client," ++ userWithGroups ++
        fr"""from api_key k join app_user u on u.id = k.user_id
      where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and not u.disabled and u.idp_revoked_at is null""")
        .query[(UUID, List[String], Option[String], User, List[UUID], List[String])].option.flatMap {
          case None => none.pure[ConnectionIO]
          case Some((kid, scopes, client, u, gids, gnames)) =>
            val (user, gs) = withGroups(u, gids, gnames)
            sql"update api_key set last_used_at = $now where id = $kid and (last_used_at is null or last_used_at < $now - interval '1 minute')"
              .update.run.as(Some((user, gs, kid, scopes, client)))
        }
    )

  /** キーがまだ有効か（失効・期限切れ・ユーザーの無効化）だけを確かめる（開いたままの SSE の確認用）。 */
  def keyAlive(hash: Array[Byte], now: Instant): IO[Boolean] = tx(
    sql"""select exists(select 1 from api_key k join app_user u on u.id = k.user_id
          where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and not u.disabled and u.idp_revoked_at is null)"""
      .query[Boolean].unique
  )
}
