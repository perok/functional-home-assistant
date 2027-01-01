package fh.view.runtime

import api.homeassistant.HomeAssistantApi
import cats.effect.{Deferred, ExitCode, IO, IOApp, Resource}
import cats.effect.std.Env
import cats.syntax.all.*
import scala.concurrent.duration.*
import com.comcast.ip4s.{Host, Port, host, port}
import fh.api.FHApi
import fh.view.history.{HistoryProvider, SeriesSource}
import fh.view.runtime.homeassistant.{HaFeed, ServiceCalls}
import fh.view.runtime.http.{AssetCache, Server}
import fh.view.runtime.editor.{
  Draft,
  EditorProvider,
  EditorRoutes,
  LanguageServer,
  Preview
}
import fh.view.runtime.session.{LiveSite, Sessions}
import fh.view.FHError
import fh.view.telemetry.{Logging, Meters, Telemetry}
import fh.view.build.{
  AddonBootstrap,
  AdminSite,
  BundledLib,
  LibPackage,
  Minifier,
  PklCache,
  SystemPkl
}
import com.comcast.ip4s.Ipv4Address
import fh.view.auth.{
  AuthGate,
  AuthRoutes,
  AuthSessions,
  BearerUsers,
  HaOAuth,
  Ingress,
  IngressUsers,
  Revalidation,
  SessionStore,
  UserCalls
}
import api.homeassistant.ws.domain.HaUser
import fh.view.model.SitePaths
import io.circe.Json
import fs2.concurrent.SignallingRef
import cats.effect.MonadCancelThrow
import org.http4s.client.Client
import org.http4s.client.middleware.Metrics as ClientMetrics
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.otel4s.middleware.metrics.OtelMetrics
import org.http4s.otel4s.middleware.trace.client.{
  ClientMiddleware,
  ClientSpanDataProvider,
  UriRedactor
}
import org.http4s.{Header, HttpApp, Query, Status}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.otel4s.middleware.trace.redact.{PathRedactor, QueryRedactor}
import org.http4s.otel4s.middleware.trace.server.{
  ServerMiddleware,
  ServerSpanDataProvider
}
import org.http4s.server.middleware.Metrics as ServerMetrics
import org.typelevel.log4cats.{LoggerFactory, SelfAwareStructuredLogger}
import fs2.io.net.SocketOption

import java.time.Instant

/** The runtime phase: evaluates the workspace's `site.pkl` in memory into a
  * slug -> dashboard map (ADR 0021) and serves them live.
  */
object ServerApp extends IOApp {

  private[view] val LoggerName = "fh.view.runtime.ServerApp"

  private case class Config(
      dashboardsDir: os.Path,
      cacheDir: os.Path,
      assetsDir: os.Path,
      // Loopback by default, so LAN exposure is opt-in.
      bindHost: Host,
      bindPort: Port,
      watchRegistry: Boolean,
      languageServers: List[LanguageServer]
  )

  private object Config {
    def load(args: List[String]): IO[Config] =
      for {
        dirEnv <- Env[IO].get("DASHBOARDS_DIR")
        dir <- IO.fromEither(
          workspaceDir(args, dirEnv).leftMap(Exception(_))
        )
        dashboardsDir = os.Path(dir, os.pwd)
        // A dev run shares pkl's own cache with the `pkl` CLI and pkl-lsp.
        cacheDir <- pathFromEnv(
          "FH_PKL_CACHE_DIR",
          PklCache.default
        )
        assetsDir <- pathFromEnv("FH_ASSETS_DIR", "assets-cache")
        bindHost <- Env[IO]
          .get("HOST")
          .flatMap(
            _.fold(IO.pure(host"127.0.0.1"))(raw =>
              Host
                .fromString(raw)
                .liftTo[IO](Exception(s"HOST='$raw' is not a host"))
            )
          )
        portString <- envOr("PORT", "8080")
        bindPort = portString.toIntOption
          .flatMap(Port.fromInt)
          .getOrElse(port"8080")
        watchRegistry <- Env[IO]
          .get("FH_WATCH_REGISTRY")
          .map(v => !v.map(_.trim.toLowerCase).exists(RegistryWatchOff))
        pkls <- Env[IO].get("PKLS_BIN")
        pklLsp <- Env[IO].get("PKL_LSP_JAR")
        preferred <- Env[IO].get("FH_LANGUAGE_SERVER")
      } yield Config(
        dashboardsDir,
        cacheDir,
        assetsDir,
        bindHost,
        bindPort,
        watchRegistry,
        languageServers(pkls, pklLsp, preferred)
      )
  }

  def run(args: List[String]): IO[ExitCode] =
    (for {
      // First, so the boot path — where a first start goes wrong — has a
      // logger that reaches the collector.
      otel <- Telemetry.resource
      loggerFactory <- Logging.factory(otel).toResource
      log = loggerFactory.getLoggerFromName(LoggerName)
      config <- Config.load(args).toResource
      // Pins the first dump's lib dependency before any `pins.json` exists.
      bundledLib <- bootstrap(config, log).toResource
      meters <- Meters.create(otel.meterProvider).toResource
      // Every outbound client is wrapped: an unwrapped one is a hole in the
      // trace of a slow page open.
      traceClient <- ClientMiddleware
        .builder[IO](
          // Paths and queries kept: which call was slow is the question, and
          // credentials ride in headers.
          ClientSpanDataProvider.openTelemetry(
            new UriRedactor.OnlyRedactUserInfo {}
          )
        )(using MonadCancelThrow[IO], otel.tracerProvider)
        .build
        .toResource
      metricsClient <- OtelMetrics
        .clientMetricsOps[IO]()(using cats.Monad[IO], otel.meterProvider)
        .toResource
      instrument = (client: Client[IO]) =>
        traceClient.wrapClient(ClientMetrics[IO](metricsClient)(client))
      // Eagerly, so a missing credential fails boot instead of looking like
      // an unreachable HA inside the reconnect loop.
      haEnv <- FHApi.resolveEnv.toResource
      buildTracer <- otel.tracerProvider.get("fh.view.build").toResource
      httpClient <- IO(java.net.http.HttpClient.newHttpClient()).toResource
      outbound = instrument(
        org.http4s.jdkhttpclient.JdkHttpClient[IO](httpClient)
      )
      // Ingress headers are trusted by source address ([[Ingress]]). An empty
      // `FH_TRUSTED_PROXY` turns that trust off.
      trustedProxy <- Env[IO]
        .get("FH_TRUSTED_PROXY")
        .map {
          case None      => Some(Ingress.SupervisorIp)
          case Some(raw) => Ipv4Address.fromString(raw.trim)
        }
        .toResource
      languageServer <- installed(config.languageServers, log).toResource
      minifier <- Minifier
        .stored(
          config.cacheDir / "fh-minified",
          loggerFactory.getLoggerFromName("fh.view.build.Minifier")
        )
        .toResource
      assembled <- assemble(
        Edges(
          workspace = config.dashboardsDir,
          haConnect = FHApi.lowLevelConnectWithClose(haEnv),
          login = haLogin(haEnv, outbound, log),
          assetsClient = outbound,
          assetsDir = config.assetsDir,
          prepare = Prepared.boot(
            _,
            config.dashboardsDir,
            Some(bundledLib),
            buildTracer,
            loggerFactory,
            minifier
          ),
          trustedProxy = trustedProxy,
          languageServer = languageServer,
          watchRegistry = config.watchRegistry,
          otel = otel,
          loggerFactory = loggerFactory,
          meters = meters,
          sourceWatcher = SiteUpkeep.SourceWatcher.default,
          sessionWindows = Server.SessionWindows.default,
          minifier = minifier
        )
      )
      _ <- listening(config.bindHost, config.bindPort)
        .withLogger(
          loggerFactory.getLoggerFromName("org.http4s.ember.server")
        )
        .withHttpWebSocketApp(assembled.app)
        .build
      home <- assembled.site.defaultPath.toResource
      _ <- log
        .info(
          s"Dashboards serving on http://${config.bindHost}:${config.bindPort} " +
            s"(default '/${home.text}', all: ${assembled.prepared.slugs.sorted.mkString(", ")})"
        )
        .toResource
    } yield ()).useForever.as(ExitCode.Success)

  /** Everything [[assemble]] reaches outside the process through, so a test
    * stubs these and runs the rest as production does.
    */
  private[runtime] final case class Edges(
      workspace: os.Path,
      haConnect: HaFeed.Connect,
      // Asked once the feed is up: under the add-on only HA knows where it
      // lives.
      login: HomeAssistantApi[IO] => IO[HaLogin],
      assetsClient: Client[IO],
      assetsDir: os.Path,
      // What the site starts with; production evaluates the workspace.
      prepare: HaFeed => IO[Prepared],
      trustedProxy: Option[Ipv4Address],
      languageServer: Option[LanguageServer],
      watchRegistry: Boolean,
      otel: Telemetry.Otel,
      loggerFactory: LoggerFactory[IO],
      meters: Meters,
      sourceWatcher: Resource[IO, SiteUpkeep.SourceWatcher],
      // Not an edge: time, which a test shortens to watch a reap.
      sessionWindows: Server.SessionWindows,
      // Not an edge: off where a test does not ask for it.
      minifier: Minifier,
      // The wall clock a chart's window ends at; a test that compares two
      // renders of one chart stops it, or a bucket boundary between them moves
      // the axis.
      historyClock: IO[Instant] = IO.realTimeInstant
  )

  /** Both act as a user, never as the machine-token feed nor at its address
    * ([[HaOAuth.coreWs]]). `connectAs` is a short-lived connection, left only
    * to ask who a token is: `auth/current_user` has no REST equivalent.
    */
  private[runtime] final case class HaLogin(
      oauth: HaOAuth,
      connectAs: String => Resource[IO, HomeAssistantApi[IO]],
      callAs: ServiceCalls.CallAs
  )

  /** On every answer. No referrer leaves this server because a login callback's
    * URL carries its code. Framing is not restricted: HA's sidebar and a
    * webpage card both show a dashboard in a frame.
    */
  private val SecurityHeaders: List[Header.ToRaw] = List(
    "X-Content-Type-Options" -> "nosniff",
    "Referrer-Policy" -> "same-origin"
  )

  private[runtime] final case class Assembled(
      app: WebSocketBuilder2[IO] => HttpApp[IO],
      feed: HaFeed,
      site: LiveSite,
      server: Server,
      sessions: Sessions,
      authSessions: AuthSessions,
      prepared: Prepared
  )

  /** What serves the dashboards, but for what it serves. `noDelay` since a page
    * and a stream's event are several small writes: with Nagle's algorithm the
    * last one waits for the client's delayed ACK, 40 ms (ADR 0011).
    */
  private[runtime] def listening(
      host: Host,
      port: Port
  ): EmberServerBuilder[IO] =
    EmberServerBuilder
      .default[IO]
      .withHost(host)
      .withPort(port)
      .withAdditionalSocketOptions(List(SocketOption.noDelay(true)))
      .withShutdownTimeout(0.seconds)

  /** Login (issue #89): HA is the OAuth identity provider. Under the add-on
    * this server dials `http://supervisor/core`, which no browser can reach, so
    * ask HA where it lives ([[HaOAuth.browserBase]] ranks the sources). A
    * failed answer is just one absent source.
    */
  private def haLogin(
      haEnv: FHApi.Env,
      client: Client[IO],
      log: SelfAwareStructuredLogger[IO]
  )(api: HomeAssistantApi[IO]): IO[HaLogin] =
    for {
      haInternalUrl <- api.getConfigWS.attempt
        .map(_.toOption.flatMap(HaOAuth.internalUrlOf))
      haPublicUrl <- Env[IO]
        .get("FH_HA_PUBLIC_URL")
        .map(_.flatMap(org.http4s.Uri.fromString(_).toOption))
        .map(HaOAuth.browserBase(_, haInternalUrl, haEnv.server))
      // Not `SERVER` either: the supervisor proxy serves no `/auth/…` and
      // authenticates add-ons, not people ([[HaOAuth.coreBase]]).
      haCoreUrl <- Env[IO]
        .get("FH_HA_TOKEN_URL")
        .map(_.flatMap(org.http4s.Uri.fromString(_).toOption))
        .map(HaOAuth.coreBase(_, haInternalUrl, haEnv.server))
      _ <- log.info(
        s"Home Assistant login redirects go to $haPublicUrl; " +
          s"logins dial $haCoreUrl"
      )
    } yield HaLogin(
      new HaOAuth(haPublicUrl, haCoreUrl, client),
      token =>
        FHApi.from(
          haCoreUrl,
          token,
          HaOAuth.coreWs(haCoreUrl, haEnv.server, haEnv.serverWs)
        ),
      ServiceCalls.overRest(client, haCoreUrl)
    )

  /** The whole server short of binding a port. */
  private[runtime] def assemble(edges: Edges): Resource[IO, Assembled] = {
    import edges.{loggerFactory, meters, otel, workspace}
    val log = loggerFactory.getLoggerFromName(LoggerName)
    for {
      // `None` (unfiltered) until dashboards exist; the unfiltered
      // subscription is also what fills the store the feed waits on.
      // `SiteUpkeep.narrowFeed` narrows it.
      wanted <- SignallingRef[IO]
        .of(Option.empty[Set[String]])
        .toResource
      feedTracer <- otel.tracerProvider
        .get("fh.view.runtime.homeassistant.HaFeed")
        .toResource
      // The one HA connection: everything uses `feed.api`, so no second,
      // unsupervised socket dies silently on a drop. Blocks until seeded.
      feed <- HaFeed.resource(
        edges.haConnect,
        wanted,
        feedTracer,
        loggerFactory,
        meters
      )
      prepared <- edges.prepare(feed).toResource
      built = prepared.built
      // Backs only the `/system/pkl/*` route; the server's own eval resolves
      // from the seeded cache (ADR 0010).
      systemPkl <- SystemPkl.fromDisk(workspace).toResource

      // Collected at boot: a reload that introduces new URLs passes them
      // through until restart.
      assets <- AssetCache
        .build(
          edges.assetsDir,
          built.flatMap { case (_, renderer) =>
            renderer.stylesheets ++ renderer.deferredStylesheets ++
              renderer.scripts
          },
          edges.assetsClient,
          loggerFactory
        )
        .toResource

      rendererRefs <- prepared.states.toList
        .traverse { case (slug, state) =>
          SignallingRef[IO].of(state).map(slug -> _)
        }
        .map(_.toMap)
        .toResource
      site <- LiveSite
        .of(
          rendererRefs,
          prepared.content,
          prepared.paths,
          prepared.defaults,
          prepared.places,
          prepared.sources
        )
        .toResource
      // Not part of the feed: the registry does not exist when it is
      // acquired.
      drafted <- SignallingRef[IO].of(Map.empty[String, Set[String]]).toResource
      _ <- SiteUpkeep.narrowFeed(site, drafted, wanted).background
      _ <- SiteUpkeep
        .warnUnknown(
          site.renderers,
          feed.healthy,
          feed.api,
          log
        )
        .compile
        .drain
        .background
      upkeep <- SiteUpkeep
        .create(
          workspace,
          feed,
          site,
          prepared.imports,
          edges.minifier,
          log
        )
        .toResource

      login <- edges.login(feed.api).toResource
      authSessions <- AuthSessions
        .create(SessionStore.inWorkspace(workspace, loggerFactory))
        .toResource
      identify = (token: String) =>
        login
          .connectAs(token)
          .use(_.currentUser)
          .handleErrorWith(e =>
            FHError
              .unavailable(
                s"could not ask Home Assistant who this login belongs to: ${e.getMessage}"
              )
              .raiseError[IO, HaUser]
          )
      ingressUsers <- IngressUsers.cached(feed.api.configAuthList).toResource
      // Only the gate's: a login callback resolves its fresh token once.
      bearerUsers <- BearerUsers.cached(identify).toResource
      gate = new AuthGate(
        authSessions,
        bearerUsers,
        site.admits,
        ingressUsers,
        edges.trustedProxy
      )
      authRoutes <- AuthRoutes
        .create(login.oauth, authSessions, identify, Server.baseUriOf)
        .toResource
      sessions <- Sessions.create.toResource
      _ <- Meters.observeSessions(
        otel.meterProvider,
        sessions.all.map(_.size.toLong)
      )
      serverTracer <- otel.tracerProvider
        .get("fh.view.runtime.http.Server")
        .toResource
      openDraft = Draft.open(
        workspace,
        site,
        drafted,
        edges.minifier,
        loggerFactory.getLoggerFromClass(classOf[Draft])
      )
      mounts <- Mounts.create(gate).toResource
      // A draft's pages are served by one beside the server that opens it.
      ownServer <- Deferred[IO, Server].toResource
      needs = ShippedProviders.Needs(
        HistoryProvider.Needs(
          SeriesSource.fromApi(feed.api),
          edges.historyClock,
          loggerFactory.getLoggerFromName("fh.view.history")
        ),
        EditorProvider.Needs(
          openDraft,
          draft =>
            ownServer.get.toResource
              .flatMap(_.beside(draft.id, draft.shown))
              .map(Preview.Pages.of),
          workspace,
          site,
          edges.languageServer,
          loggerFactory
        )
      )
      running = ShippedProviders.start(mounts, needs)
      server <- Server.fromFeed(
        feed,
        site,
        sessions,
        gate,
        assets,
        systemPkl,
        dumpRefresh = Some(upkeep.refreshDump),
        // A tap is the user's (issue #198); with no login session it falls
        // back to the feed's identity.
        actions = UserCalls.asUser(
          _,
          login.callAs,
          authSessions,
          login.oauth
        ),
        tracer = serverTracer,
        loggerFactory = loggerFactory,
        meters = meters,
        windows = edges.sessionWindows,
        minifier = edges.minifier,
        clock = edges.historyClock,
        providers = running
      )
      _ <- ownServer.complete(server).toResource
      editor = new EditorRoutes(workspace, gate)
      adminSite <- LiveSite
        .of(Map.empty, Map.empty, SitePaths.flat(None), None)
        .toResource
      adminServer <- server.beside("admin", adminSite, running)
      loaded <- AdminPages
        .load(adminSite, edges.minifier, log)
        .memoize
        .toResource
      admin = new AdminPages(
        AdminSite.pages,
        loaded,
        adminServer.routes,
        adminSite.file(_).map(_.isDefined),
        adminServer.has
      )

      _ <- upkeep.watch(
        edges.sourceWatcher,
        edges.watchRegistry,
        prepared.fromLastDump
      )
      // What makes a revocation in HA reach a dashboard nobody is touching.
      _ <- Revalidation
        .every(
          authSessions,
          login.oauth,
          identify,
          log = log
        )
        .compile
        .drain
        .background
      // The query is dropped: `/auth/callback?code=…` would put an
      // authorization code in a span that leaves the machine. The path (a
      // slug or file name) carries no secret.
      traceServer <- ServerMiddleware
        .builder[IO](
          ServerSpanDataProvider.openTelemetry(
            new PathRedactor.NeverRedact with QueryRedactor {
              def redactQuery(query: Query): Query = Query.empty
            }
          )
        )(using MonadCancelThrow[IO], otel.tracerProvider)
        .build
        .toResource
      metricsServer <- OtelMetrics
        .serverMetricsOps[IO]()(using cats.Monad[IO], otel.meterProvider)
        .toResource
      app = (wsb: WebSocketBuilder2[IO]) =>
        // Metrics sits inside the error boundary (it takes routes), so
        // `errorResponseHandler` maps a raised `FHError` to the status the
        // client actually got, not a 500.
        traceServer
          .wrapHttpApp(
            FHError.handle(
              ServerMetrics[IO](
                metricsServer,
                errorResponseHandler = {
                  case e: FHError =>
                    Status.fromInt(e.status).toOption
                  case _ => Some(Status.InternalServerError)
                }
              )(
                {
                  val own = server.routes <+> editor.routes
                  authRoutes.routes <+> mounts.routes(wsb) <+>
                    admin.routes(own)
                }
              ).orNotFound
            )
          )
          .map(_.putHeaders(SecurityHeaders*))
    } yield Assembled(
      app,
      feed,
      site,
      server,
      sessions,
      authSessions,
      prepared
    )
  }

  private val RegistryWatchOff = Set("false", "0", "off", "no")

  /** On every start, add-on or dev, so the two never diverge (ADR 0010). The
    * lib and starter come from the jar's own resources.
    */
  private def bootstrap(
      config: Config,
      log: SelfAwareStructuredLogger[IO]
  ): IO[LibPackage.Artifacts] =
    for {
      bundled <- IO.blocking(BundledLib.artifacts())
      _ <- IO
        .blocking(
          AddonBootstrap
            .run(
              config.dashboardsDir,
              bundled,
              config.cacheDir
            )
        )
        .flatMap(_.traverse_(log.info(_)))
    } yield bundled

  private def envOr(name: String, default: String): IO[String] =
    Env[IO].get(name).map(_.getOrElse(default))

  // Relative to the forked run's cwd, the repo root.
  private def pathFromEnv(name: String, default: String): IO[os.Path] =
    envOr(name, default).map(s => os.Path(s, os.pwd))

  /** No default, and a second argument is refused: either way a mistyped path
    * booted green on a fresh workspace nobody named, beside the real one.
    */
  private[runtime] def workspaceDir(
      args: List[String],
      dashboardsDirEnv: Option[String]
  ): Either[String, String] =
    args match {
      case dir :: Nil => Right(dir)
      case Nil        =>
        dashboardsDirEnv
          .filter(_.nonEmpty)
          .toRight(
            "no workspace to serve: name the directory — `sbt 'dashboardServe <dir>'` — or set DASHBOARDS_DIR"
          )
      case more =>
        Left(
          s"dashboardServe takes one workspace directory, got ${more.size}: " +
            more.mkString(", ") +
            " — quote a path that contains spaces, and set everything else through the environment"
        )
    }

  /** Those the environment names, the one to use first: pkls unless `preferred`
    * is another.
    */
  private[runtime] def languageServers(
      pkls: Option[String],
      pklLsp: Option[String],
      preferred: Option[String]
  ): List[LanguageServer] = {
    def at(raw: Option[String]) =
      raw.filter(_.nonEmpty).map(os.Path(_, os.pwd)).toList
    val all = at(pkls).map(LanguageServer.Pkls(_)) ++
      at(pklLsp).map(LanguageServer.PklLsp(_))
    val (first, rest) = all.partition(s => preferred.contains(s.name))
    first ++ rest
  }

  /** The first that is there. `None` degrades the editor (no completion or
    * diagnostics) rather than failing boot.
    */
  private def installed(
      servers: List[LanguageServer],
      log: SelfAwareStructuredLogger[IO]
  ): IO[Option[LanguageServer]] =
    servers
      .findM(s => IO.blocking(os.exists(s.path)))
      .flatTap {
        case Some(s) => log.info(s"the editor's language server is ${s.name}")
        case None    =>
          log.warn(
            "no language server at PKLS_BIN or PKL_LSP_JAR: the editor has no completion"
          )
      }
}
