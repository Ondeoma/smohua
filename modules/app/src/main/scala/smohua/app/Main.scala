package smohua.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import smohua.api.*
import sbirds.auth.{IdpDirectory, OidcClient, OidcConfig}
import smohua.auth.SecretBox
import smohua.core.ErrorCode
import sbirds.http.{Errors, Health, Spa, UserEventRoutes, UserReconciler}
import smohua.db.*
import sbirds.links.IntegrationTokenStore
import sbirds.mail.{SmtpConfig, SmtpMailer}
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Metrics, RumRoutes, Telemetry}

import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           bindHost: com.comcast.ip4s.Host,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           smtp: Option[SmtpConfig],
                           appSecret: String,
                           appSecretPrevious: List[String] = Nil,
                           nodeId: String,
                           /** フォームの通知先（受信 Webhook・Webhook）へ送ってよい宛先（NOTIFY_ALLOW_INTERNAL） */
                           notifyPolicy: sbirds.net.NetGuard.Policy = sbirds.net.NetGuard.Policy.publicOnly)

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[smohua] database migrated ($n migration(s) applied); node ${cfg.nodeId}")
      _ <- (for {
        _ <- Telemetry.resource("smohua", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        // 外への呼び出しもトレースに出す（traceparent を付けて送る）
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        users = new UserStore(xa)
        forms = new FormStore(xa)
        activity = new ActivityStore(xa)
        tokens = new IntegrationTokenStore(xa)
        lock = new JobLock(xa, cfg.nodeId)
        // 秘密の値の暗号化（APP_SECRET の鍵. 前の鍵は APP_SECRET_PREVIOUS）
        box = SecretBox(cfg.appSecret, cfg.appSecretPrevious)
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        // MCP の OAuth（sruru が resource を指定されて出した JWT）. リソースの URL は sruru のアプリの「MCP のリソースの URL」と同じ値
        mcpResource = cfg.api.publicUrl.stripSuffix("/") + "/mcp"
        sess = new SessionAuth(users, cfg.api, oidc.map(new sbirds.auth.McpAccessTokens(_, mcpResource)))
        idpEvents = new IdpUserEvents(users, activity)
        pushStore = new sbirds.push.PushStore(xa, Some(box), maxPerUser = Some(PushRoutes.MaxPerUser))
        push <- Resource.eval(sbirds.push.PushService.create(pushStore, http, cfg.api.publicUrl, "smohua"))
        // 利用者が決めた URL（フォームの通知先）へは、確かめた IP にそのままつなぐクライアントで送る（リダイレクトは追わない）
        hookHttp <- sbirds.net.NetGuard.client(cfg.notifyPolicy, timeout = 30.seconds).map(HttpClientTelemetry(_))
        mailer = cfg.smtp.map(new SmtpMailer(_))
        stui = cfg.api.stui.map(c => new sbirds.links.StuiClient(new sbirds.links.LinkClient(c, http, tokens, box)))
        targetStore = new TargetStore(xa)
        targets =
          new TargetService(targetStore, forms, hookHttp, cfg.notifyPolicy, mailer, box, cfg.api)
        notifier = new NotifyService(forms, users, targets, stui, mailer, Some(push), cfg.api)
        svc = new FormService(forms, notifier, activity, cfg.api)
        feed <- Resource.eval(EventFeed(forms))
        _ <- Resource.eval(startupNotes(cfg))
        // 通知の送信（全ノード。SKIP LOCKED で取り合う）、画面への知らせ（各ノードが自分につないでいる画面へ）、掃除（リースを取った1ノードだけ）
        // 受付の開始・締め切りの見比べ（全ノード。変わったことを知るのは form.accepting を書き換えた1ノードだけ）
        loops = List[IO[Unit]](
          notifier.outboxLoop,
          targets.loop,
          notifier.acceptingLoop,
          feed.loop,
          purgeLoop(users, forms, targetStore, activity, lock),
          // 平文の通知先の URL を暗号化して移し、前の形式・前の鍵の暗号文を書き直す（起動のときに 1 回. 1 ノードだけ）
          SecretJobs.run(xa, lock, box),
          // 保存した連携のトークンが、連携を始めた利用者のものかを確かめる（別のアカウントで許可されたものを消す）
          sbirds.links.LinkAccountCheck.run(stui.map(_.link).toList, tokens.subOf(_), Some(lock))
        ) :+
          // IdP（sruru）との 1 日 1 回の照らし合わせ（知らせの取りこぼしの保険. OIDC を使うときだけ）
          UserReconciler.optional(oidc, http, lock, idpEvents)(users.oidcSubs)
        _ <- loops.traverse_(_.background)
        rest =
          // ロードバランサー用のヘルスチェック。DB（プライマリ）に書けない状態なら 503
          // （例外の文〈接続先のホストなど〉は外に出さず、ログにだけ残す）
          Health.routes(
            Database.isPrimary(xa),
            s"ok ${cfg.nodeId}",
            e => sbirds.observe.Log.report(ErrorCode.HealthCheckFailed, e.toString)
          ) <+>
            // IdP（sruru）からの利用者の変更の知らせ（署名付きの JWT で確かめる. Cookie を使わないので CSRF の対象外）
            UserEventRoutes.optional(oidc, idpEvents) <+>
            new AuthRoutes(oidc, users, activity, sess, cfg.api).routes <+>
            new UserRoutes(users, activity, new IdpDirectory(http, cfg.oidc), sess).routes <+>
            new FormRoutes(forms, svc, sess).routes <+>
            new StreamRoutes(feed, sess).routes <+>
            new OAuthRoutes(
              new sbirds.oauth.OAuthKeyStore(xa, revokeOnReuse = true),
              activity,
              sess,
              cfg.api
            ).routes <+>
            new StuiRoutes(stui, activity, sess, cfg.api).routes <+>
            new FormTargetRoutes(svc, targets, activity, sess).routes <+>
            RumRoutes.routes <+>
            new PushRoutes(pushStore, push, sess).routes
        mcpOAuth = cfg.oidc.map(o =>
          sbirds.mcp.McpServer.OAuthResource(mcpResource, o.issuer, List("smohua:read", "smohua:write"))
        )
        app = rest <+> new McpRoutes(rest, sess, cfg.api.publicUrl, mcpOAuth).routes
        all <-
          Resource.eval(cfg.staticDir.traverse(spa(_, cfg.oidc.map(_.issuer), sess.appNames))).map(_.fold(app)(app <+>
            _))
        httpApp <- HttpTelemetry(
          Guards.recovered(Guards(
            Guards.proxyWarning(
              RateLimits(all, cfg.api.rateLimit, cfg.api.rateLimitSubmit),
              cfg.api.rateLimit.trustedProxies.nonEmpty
            ),
            cfg.api
          ).orNotFound),
          List("/api", "/auth", "/mcp", "/oauth"),
          sbirds.http.RateLimit.clientIp(_, cfg.api.rateLimit.trustedProxies)
        )
        _ <- EmberServerBuilder.default[IO]
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          .withHttpApp(httpApp)
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(s"[smohua] listening on :${cfg.port} (${cfg.api.publicUrl})"))
      } yield ()).useForever
    } yield ()

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）。 */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge(
        "smohua.users.total",
        "有効なユーザーの数"
      )(q(sql"select count(*) from app_user where not disabled and idp_revoked_at is null")),
      Metrics.gauge(
        "smohua.users.active_24h",
        "24時間以内にログインしたユーザーの数"
      )(q(sql"select count(*) from app_user where last_login_at > now() - interval '24 hours'")),
      Metrics.gauge(
        "smohua.sessions.active",
        "有効なセッションの数"
      )(q(sql"select count(*) from session where expires_at > now()")),
      Metrics.gauge("smohua.forms.total", "フォームの数")(q(sql"select count(*) from form where deleted_at is null")),
      Metrics.gauge(
        "smohua.forms.open",
        "受付中のフォームの数"
      )(q(sql"select count(*) from form where deleted_at is null and status = 'open'")),
      // 全件の count(*) は回答が増えると重いので、統計の概数（ANALYZE・autovacuum で更新）を使う
      Metrics.gauge("smohua.responses.total", "回答の数（概数）")(
        q(sql"select greatest(reltuples, 0)::bigint from pg_class where oid = 'form_response'::regclass")
      ),
      Metrics.gauge(
        "smohua.responses.last_24h",
        "24時間以内に届いた回答の数"
      )(q(sql"select count(*) from form_response where created_at > now() - interval '24 hours'")),
      Metrics.gauge(
        "smohua.notify.outbox",
        "送信待ちの通知（メール・stui）の数"
      )(q(sql"select count(*) from notify_outbox where sent_at is null and not skipped")),
      Metrics.gauge(
        "smohua.notify.deliveries",
        "送信待ちの、フォームの通知先（受信 Webhook・Webhook・メールアドレス）への通知の数"
      )(q(sql"select count(*) from form_delivery where done_at is null and not failed"))
    ).sequence_
  }

  private def startupNotes(cfg: AppConfig): IO[Unit] =
    IO.whenA(cfg.smtp.isEmpty)(sbirds.observe.Log.println("[smohua] SMTP_HOST が未設定のため、メールの通知は送りません")) *>
      IO.whenA(cfg.api.stui.isEmpty)(sbirds.observe.Log.println("[smohua] STUI_URL が未設定のため、stui への通知は送りません")) *>
      IO.whenA(
        cfg.oidc.isEmpty
      )(sbirds.observe.Log.println("[smohua] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください"))

  /** 期限切れのセッション・古い通知・変更履歴・送信済みの通知・監査ログ・削除したフォームを消す（1ノードだけ）。 */
  private def purgeLoop(users: UserStore,
                        forms: FormStore,
                        targetStore: TargetStore,
                        activity: ActivityStore,
                        lock: JobLock): IO[Unit] =
    Periodic.run(10.minutes, 1.hour, ErrorCode.PurgeFailed)(lock.exclusive("purge", 50.minutes)(
      IO.realTimeInstant.flatMap(users.purgeExpired) *> forms.purgeNotifications(180).void *>
        forms.purgeEvents(14).void *>
        forms.purgeOutbox(30).void *> targetStore.purge(30).void *> forms.purgeDeleted(30).void *>
        activity.purgeAudit(730).void
    ))

  /** ビルド済みの画面の配信。存在しないパスは index.html（SPA）。CSP は index.html の中身（インラインのスクリプトのハッシュ）から起動時に作る。 */
  private def spa(dir: String, idp: Option[String], names: Request[IO] => IO[Map[String, String]]): IO[HttpRoutes[IO]] =
    Spa.indexHtml(dir).map { html =>
      val csp = Guards.pageCsp(html, embed = false, RumRoutes.origin, idp)
      val fill = Guards.pageCsp(html, embed = false, RumRoutes.origin, idp, fill = true)
      val embed = Guards.pageCsp(html, embed = true, RumRoutes.origin, idp, fill = true)
      Spa.routes(
        dir,
        Spa.startsWith("api", "auth", "mcp", "oauth"),
        notFound = Errors.respond(ErrorCode.PageNotFound),
        finish = (req, r) =>
          r.putHeaders("Content-Security-Policy" -> (
            if Guards.embeddable(req) then embed else if Guards.fillPage(req) then fill else csp
          )),
        appNames = names
      )
    }
}
