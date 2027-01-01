package fh.view.runtime

import api.homeassistant.HomeAssistantApi
import cats.effect.{Deferred, ExitCode, IO, IOApp, Resource}
import cats.effect.std.{Env, Mutex}
import cats.syntax.all.*
import scala.concurrent.duration.*
import com.comcast.ip4s.{Host, Port, host, port}
import fh.api.FHApi
import fh.view.fetch.Provider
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
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.{LiveSite, RendererState, Sessions}
import fh.view.FHError
import fh.view.telemetry.{Logging, Meters, Telemetry}
import fh.view.build.{
  AddonBootstrap,
  AdminSite,
  BundledLib,
  CardPlaces,
  DashboardBuild,
  DumpRefresh,
  LibPackage,
  Minifier,
  PklCache,
  PklDraft,
  PklDump,
  RegistryDump,
  Site,
  SystemPkl
}
import com.comcast.ip4s.Ipv4Address
import fh.view.auth.{
  AuthGate,
  BearerUsers,
  Ingress,
  IngressUsers,
  AuthRoutes,
  AuthSessions,
  HaAccess,
  HaOAuth,
  UserCalls,
  RefreshOutcome,
  SessionStore
}
import api.homeassistant.ws.domain.HaUser
import fh.view.model.{Dashboard, SitePaths}
import io.circe.Json
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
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
import org.typelevel.otel4s.trace.Tracer
import fs2.io.file.{Watcher, Path}
import fs2.io.net.SocketOption

import java.time.Instant

/** The runtime phase: evaluates the workspace's `site.pkl` in memory into a
  * slug -> dashboard map (ADR 0021) and serves them live.
  */
object ServerApp extends IOApp {

  private val LoggerName = "fh.view.runtime.ServerApp"

  // For helpers nobody handed a logger, which is tests only.
  private val consoleLog: SelfAwareStructuredLogger[IO] =
    Logging.console.getLoggerFromName(LoggerName)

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
          prepare = prepareRenderers(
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
          sourceWatcher = SourceWatcher.default,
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

  /** What each of [[providers]] takes to start. */
  private final case class Needs(
      history: HistoryProvider.Needs,
      editor: EditorProvider.Needs
  )

  private final class Listed[N](
      provider: Provider[N, ?],
      needs: Needs => N
  ) {
    val declared: Provider.Declared = provider.declared
    def on(all: Needs): Provider.Ready = provider.on(needs(all))
  }

  /** Every provider there is: what a dashboard may ask of, and what
    * [[assemble]] starts.
    */
  private val providers = List(
    Listed(HistoryProvider, _.history),
    Listed(EditorProvider, _.editor)
  )

  private[view] val declared: List[Provider.Declared] =
    providers.map(_.declared)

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
      sourceWatcher: Resource[IO, SourceWatcher],
      // Not an edge: time, which a test shortens to watch a reap.
      sessionWindows: Server.SessionWindows,
      // Not an edge: off where a test does not ask for it.
      minifier: Minifier = Minifier.none,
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
      // `narrowFeed` narrows it.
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
      systemPkl = SystemPkl.fromDisk(workspace)

      // Collected at boot: a reload that introduces new URLs passes them
      // through until restart.
      assets <- AssetCache
        .build(
          edges.assetsDir,
          built.flatMap { case (_, renderer) =>
            renderer.stylesheets ++ renderer.deferredStylesheets ++
              renderer.scripts
          },
          edges.assetsClient
        )
        .toResource

      rendererRefs <- prepared.states.toList
        .traverse { case (slug, state) =>
          SignallingRef[IO].of(state).map(slug -> _)
        }
        .map(_.toMap)
        .toResource
      importsRef <- SignallingRef[IO]
        .of(watchedSet(workspace, prepared.imports))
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
      _ <- narrowFeed(site, drafted, wanted).background
      _ <- warnUnknown(
        site.renderers,
        feed.healthy,
        feed.api,
        log
      ).compile.drain.background
      reload = reloadSite(workspace, site, importsRef, log, edges.minifier)

      // Serialises the endpoint against the registry watcher.
      refreshMutex <- Mutex[IO].toResource
      refreshDump = refreshMutex.lock.surround(
        refreshOnce(
          feed.api,
          workspace,
          reload,
          log,
          edges.minifier
        )
      )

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
      needs = Needs(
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
          edges.languageServer
        )
      )
      running = providers.map(p => mounts.place(p.on(needs)))
      server <- Server.fromFeed(
        feed,
        site,
        sessions,
        gate,
        assets,
        systemPkl,
        dumpRefresh = Some(refreshDump),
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
      loaded <- AdminPages.load(adminSite, edges.minifier).memoize.toResource
      admin = new AdminPages(
        AdminSite.pages,
        loaded,
        adminServer.routes,
        adminSite.file(_).map(_.isDefined),
        adminServer.has
      )

      watcher <- edges.sourceWatcher
      _ <- watchSources(watcher, reload, importsRef).compile.drain.background

      _ <-
        if (edges.watchRegistry)
          watchRegistryEvents(
            feed.api,
            feed.healthy,
            refreshDump,
            log
          ).compile.drain.background.void
        else
          refreshOnceConnected(
            feed.healthy,
            refreshDump.void,
            log
          ).background.void
            .whenA(prepared.fromLastDump)
      // What makes a revocation in HA reach a dashboard nobody is touching.
      _ <- revalidateSessions(
        authSessions,
        login.oauth,
        identify,
        log = log
      ).compile.drain.background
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

  /** A dashboard that failed to build is registered as failed, not skipped, so
    * no slug the entrypoint names is silently absent.
    */
  private[runtime] case class Prepared(
      dashboards: Map[String, Either[String, Dashboard.Validated]],
      paths: SitePaths,
      imports: Set[os.Path],
      // `None` when the entrypoint did not evaluate.
      defaults: Option[Site.Defaults],
      // Built from the last dump, not the home as it is now.
      fromLastDump: Boolean = false,
      places: CardPlaces.Places = Map.empty,
      sources: PklDraft.Sources = Map.empty
  ) {

    lazy val states: Map[String, RendererState] =
      dashboards.map { case (slug, result) => slug -> LiveSite.stateOf(result) }

    /** What [[reloadSite]] compares ([[LiveSite.Origin]]). */
    def content: Map[String, Either[String, LiveSite.Content]] =
      dashboards.view.mapValues(_.map(LiveSite.Content.of)).toMap

    /** The islands', without the site's own. */
    def slugs: List[String] =
      states.keys.toList.filterNot(_ == Dashboard.RootSlug)

    def built: List[(String, Renderer)] = states.toList.collect {
      case (slug, RendererState.Ready(r)) => slug -> r
    }
    def failed: List[(String, String)] = states.toList.collect {
      case (slug, RendererState.Failed(m)) => slug -> m
    }
  }

  /** Settle the dump and evaluate `site.pkl`; shared with `TestServer`. Nothing
    * is fatal: an entrypoint that will not evaluate registers one failed
    * dashboard under [[SitePaths.DefaultKey]], so `/` still shows the error.
    */
  private[runtime] def prepareRenderers(
      feed: HaFeed,
      dashboardsDir: os.Path,
      bundledLib: Option[LibPackage.Artifacts],
      tracer: Tracer[IO] = Tracer.noop,
      loggerFactory: LoggerFactory[IO] = Logging.console,
      minifier: Minifier = Minifier.none
  ): IO[Prepared] = {
    val log = loggerFactory.getLoggerFromName(LoggerName)
    // No HTTP span covers this, and on a Pi it is seconds.
    tracer.span("dashboard.prepare").surround {
      tracer
        .span("dashboard.prepare.dump")
        .surround(
          DashboardBuild.bootDumps(
            feed.api,
            dashboardsDir,
            bundledLib,
            loggerFactory
          )
        )
        .flatMap(fromLastDump =>
          tracer
            .span("dashboard.prepare.eval")
            .surround(
              DashboardBuild
                .evalSite(dashboardsDir, log, minifier, providers = declared)
            )
            .attempt
            .flatMap {
              case Right((site, evaluated)) =>
                IO.pure(
                  Prepared(
                    site.islands.toMap,
                    site.paths,
                    evaluated.imports,
                    Some(site.defaults),
                    places = evaluated.places,
                    sources = evaluated.sources
                  )
                )
              case Left(err) =>
                IO.pure(
                  Prepared(
                    Map(SitePaths.DefaultKey -> Left(Site.messageOf(err))),
                    SitePaths.flat(None),
                    Set(dashboardsDir / Site.EntryFile),
                    None
                  )
                )
            }
            .flatTap { prepared =>
              prepared.failed.traverse_ { case (slug, message) =>
                log.error(s"Island '$slug' failed to build: $message")
              }
            }
            .map(_.copy(fromLastDump = fromLastDump))
        )
    }
  }

  /** HA's own access-token life, so a revocation shows within one generation.
    */
  private val RevalidateAfter: FiniteDuration = 30.minutes

  /** What makes HA authoritative, not merely the thing that once issued a
    * login. `Dead` evicts; a raised error does not, or every network hiccup
    * would log the household out.
    *
    * The first pass runs immediately: `awakeEvery` sleeps first, and a session
    * revoked during downtime would otherwise be served for five minutes.
    */
  private[runtime] def revalidateSessions(
      sessions: AuthSessions,
      oauth: HaOAuth,
      identify: String => IO[HaUser],
      every: FiniteDuration = 5.minutes,
      after: FiniteDuration = RevalidateAfter,
      log: SelfAwareStructuredLogger[IO] = consoleLog
  ): Stream[IO, Unit] = {
    val pass = revalidateOnce(sessions, oauth, identify, after, log)
    Stream.eval(pass) ++ Stream.awakeEvery[IO](every).evalMap(_ => pass)
  }

  private[runtime] def revalidateOnce(
      sessions: AuthSessions,
      oauth: HaOAuth,
      identify: String => IO[HaUser],
      after: FiniteDuration = RevalidateAfter,
      log: SelfAwareStructuredLogger[IO] = consoleLog
  ): IO[Unit] =
    IO.realTimeInstant
      .map(_.minusSeconds(after.toSeconds))
      .flatMap(sessions.stale)
      .flatMap(_.traverse_ { case (id, session) =>
        // HA accepts back only the client_id it stored at login.
        oauth
          .refresh(
            session.refresh,
            org.http4s.Uri.unsafeFromString(session.clientId)
          )
          .flatMap {
            case RefreshOutcome.Dead =>
              log.info(
                s"[auth] session for ${session.user.name} is no longer valid at HA; signing out"
              ) *> sessions.remove(id)
            case RefreshOutcome.Renewed(tokens) =>
              // Re-read the user too: a role change is what this is for.
              (identify(tokens.accessToken), IO.realTimeInstant).flatMapN {
                (user, at) =>
                  sessions.renew(
                    id,
                    user,
                    tokens.refreshToken.getOrElse(session.refresh),
                    // Kept, so a tap soon after does not mint a second.
                    Some(
                      HaAccess(
                        tokens.accessToken,
                        at.plusSeconds(tokens.expiresIn)
                      )
                    )
                  )
              }
          }
          .handleErrorWith(e =>
            log.warn(
              s"[auth] could not re-check a session (leaving it alone): ${e.getMessage}"
            )
          )
      })

  /** `file:` imports only: the lib and the dump are immutable packages (ADR
    * 0010), and a dump change goes through `DumpRefresh`.
    */
  private def watchedSet(
      dashboardsDir: os.Path,
      imports: Set[os.Path]
  ): Set[Path] =
    (imports +
      (dashboardsDir / Site.EntryFile) +
      // So a new package dependency re-resolves the lockfile
      // (`PklBuild.staleLockfile`).
      (dashboardsDir / EditorRoutes.Manifest) +
      // The directory, so a new file is noticed: a glob import exists so that
      // dropping one in adds a dashboard.
      dashboardsDir)
      .map(fs2Path)

  /** The directory watch also sees `PklProject.deps.json`, which the reload
    * itself rewrites, and `.fh/`. Overflow passes: events were lost.
    */
  private[runtime] def isSourceEvent(event: Watcher.Event): Boolean =
    event match {
      case Watcher.Event.Overflow(_)       => true
      case Watcher.Event.NonStandard(_, _) => false
      case _                               =>
        val name = eventPath(event).fold("")(_.fileName.toString)
        name.endsWith(".pkl") || name == EditorRoutes.Manifest
    }

  private def eventPath(event: Watcher.Event): Option[Path] = event match {
    case Watcher.Event.Created(p, _)  => Some(p)
    case Watcher.Event.Modified(p, _) => Some(p)
    case Watcher.Event.Deleted(p, _)  => Some(p)
    case _                            => None
  }

  private val watchedEvents = List(
    Watcher.EventType.Created,
    Watcher.EventType.Modified,
    Watcher.EventType.Deleted
  )

  /** What the source reload asks of a file watcher. Ours and not fs2's
    * `Watcher`, which is sealed, so a test could not stand in for it.
    */
  private[runtime] trait SourceWatcher {
    def watch(path: Path): IO[IO[Unit]]
    def events: Stream[IO, Watcher.Event]
  }

  private[runtime] object SourceWatcher {
    val default: Resource[IO, SourceWatcher] =
      Watcher.default[IO].map { watcher =>
        new SourceWatcher {
          def watch(path: Path): IO[IO[Unit]] =
            watcher.watch(path, watchedEvents)
          def events: Stream[IO, Watcher.Event] = watcher.events()
        }
      }
  }

  private def watchSources(
      watcher: SourceWatcher,
      reload: IO[Unit],
      importsRef: SignallingRef[IO, Set[Path]]
  ): Stream[IO, Unit] = {
    val reconcile =
      Stream
        .eval(cats.effect.kernel.Ref[IO].of(Map.empty[Path, IO[Unit]]))
        .flatMap { active =>
          importsRef.discrete.evalMap { imports =>
            active.get.flatMap { current =>
              val toAdd = imports -- current.keySet
              val toCancel = current.keySet -- imports
              for {
                added <- toAdd.toList
                  .traverse(p => watcher.watch(p).tupleLeft(p))
                _ <- toCancel.toList
                  .traverse_(p => current.getOrElse(p, IO.unit))
                _ <- active.set((current ++ added) -- toCancel)
              } yield ()
            }
          }
        }

    val reloadOnChange =
      watcher.events
        .filter(isSourceEvent)
        .debounce(200.millis)
        .evalMap(_ => reload)

    reloadOnChange.concurrently(reconcile)
  }

  /** `Some` from the first emission, even empty: the feed then declines to
    * subscribe, since an empty `entity_ids` means the whole house to HA. `None`
    * is only the boot value. `drafted` is each open draft's ([[Draft]]).
    */
  private[runtime] def narrowFeed(
      site: LiveSite,
      drafted: Signal[IO, Map[String, Set[String]]],
      wanted: SignallingRef[IO, Option[Set[String]]]
  ): IO[Unit] =
    site.watchedEntities
      .switchMap(ids => drafted.discrete.map(_.values.foldLeft(ids)(_ ++ _)))
      .changes
      .evalMap(ids => wanted.set(Some(ids)))
      .compile
      .drain

  /** Tells what the dashboards name that the home does not have, after each
    * change of what is served and each connection. The same findings again are
    * told once.
    */
  private[runtime] def warnUnknown(
      renderers: Stream[IO, List[Renderer]],
      healthy: Signal[IO, Boolean],
      api: HomeAssistantApi[IO],
      log: SelfAwareStructuredLogger[IO]
  ): Stream[IO, Unit] =
    healthy.discrete.changes
      .switchMap(if (_) renderers else Stream.never[IO])
      // An edit installs its dashboards one by one.
      .debounce(1.second)
      .switchMap(serving =>
        Stream
          .eval(
            DashboardBuild.unknownNames(
              api,
              serving.map(_.validated.dashboard),
              serving.foldMap(_.attributes)
            )
          )
          .handleErrorWith(e =>
            Stream.exec(log.debug(s"names not checked: ${e.getMessage}"))
          )
      )
      .changes
      .evalMap(_.traverse_(log.warn(_)))

  /** Re-evaluate the entrypoint and bring the live site in line, or keep it as
    * it is when the entrypoint does not compile whole (ADR 0018); behind both
    * the source watcher and a dump swap ([[refreshOnce]]). What changed is
    * decided by [[LiveSite.applySite]] against each slug's origin.
    */
  private[runtime] def reloadSite(
      dashboardsDir: os.Path,
      site: LiveSite,
      importsRef: SignallingRef[IO, Set[Path]],
      log: SelfAwareStructuredLogger[IO] = consoleLog,
      minifier: Minifier = Minifier.none
  ): IO[Unit] =
    site.serving
      .flatMap(
        DashboardBuild
          .evalSite(dashboardsDir, log, minifier, _, declared)
          .attempt
      )
      .flatMap {
        case Left(err) =>
          site.hold(Site.messageOf(err)) *> logHeld(site, log)
        case Right((decoded, evaluated)) =>
          for {
            // Held or not: the fix may be in a file only the edit imports.
            _ <- importsRef.set(watchedSet(dashboardsDir, evaluated.imports))
            applied <- site.applySite(
              decoded.islands,
              decoded.paths,
              evaluated.places,
              evaluated.sources
            )
            _ <- applied.fold(logHeld(site, log))(_ =>
              site.settle(decoded.defaults, minifier)
            )
            changes = applied.orEmpty
            _ <- report(changes, log)
            reloaded = changes.collect {
              case c @ (_: LiveSite.Change.Added | _: LiveSite.Change.Broke |
                  _: LiveSite.Change.Recovered | _: LiveSite.Change.Rebuilt) =>
                c.describe._1
            }
            _ <- IO.whenA(changes.nonEmpty)(
              log.info(s"Dashboards reloaded (${reloaded.mkString(", ")})")
            )
          } yield ()
      }

  private def logHeld(
      site: LiveSite,
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    site.held.get.flatMap(
      _.traverse_(why =>
        log.warn(
          s"the site does not compile, so what is served stays: $why"
        )
      )
    )

  private def report(
      changes: List[LiveSite.Change],
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    changes.traverse_(_.describe._2.traverse_(log.info(_)))

  /** A rejection only warns: the dashboards keep the current dump until fixed.
    */
  private def refreshOnce(
      api: HomeAssistantApi[IO],
      dashboardsDir: os.Path,
      reload: IO[Unit],
      log: SelfAwareStructuredLogger[IO],
      minifier: Minifier
  ): IO[DumpRefresh.Result] =
    RegistryDump
      .fetch(api, log.info(DashboardBuild.HaStarting))
      .flatTap(
        PklDump.warnings(_).traverse_(w => log.warn(s"dump warning: $w"))
      )
      .flatMap(dump => IO.blocking(PklDump.render(dump)))
      .flatMap(DumpRefresh.refresh(_, dashboardsDir, minifier, declared))
      .flatTap {
        case DumpRefresh.Unchanged =>
          // The answer to most registry events.
          log.debug("dump refresh: home unchanged")
        case DumpRefresh.Swapped(version, seedLog, moved) =>
          seedLog.traverse_(log.info(_)) *>
            log.info(
              s"dump refreshed -> $version; moved: ${RefreshPace.summary(moved)}"
            ) *> reload
        case DumpRefresh.Rejected(errors) =>
          log.warn(
            "dump refresh rejected — the new dump breaks dashboards " +
              "that build today; keeping the current dump:"
          ) *>
            errors.traverse_ { case (slug, err) =>
              log.warn(s"  '$slug': $err")
            }
      }

  /** Devices too, since a rename can fire only the device event; and
    * `component_loaded`, the only event for YAML entities with no registry
    * entry.
    */
  private val DumpEvents = List(
    "entity_registry_updated",
    "device_registry_updated",
    "area_registry_updated",
    "floor_registry_updated",
    "component_loaded"
  )

  private val RegistryWatchOff = Set("false", "0", "off", "no")

  /** Debounced: one integration fires dozens of events. Re-subscribes per
    * connection and refreshes on every reconnect, so an event lost in the gap
    * is re-derived rather than replayed. A change is a full re-evaluation, not
    * a patch, which [[RefreshPace]] spaces out.
    */
  private def watchRegistryEvents(
      api: HomeAssistantApi[IO],
      healthy: Signal[IO, Boolean],
      refresh: IO[DumpRefresh.Result],
      log: SelfAwareStructuredLogger[IO]
  ): Stream[IO, Unit] = {
    Stream.eval(RefreshPace(log)).flatMap { pace =>
      val runRefresh = pace(refresh).handleErrorWith(err =>
        log.error(err)("registry-driven dump refresh failed")
      )
      healthy.discrete
        .filter(identity)
        .switchMap { _ =>
          val events = Stream
            .emits(DumpEvents)
            .map(t => Stream.resource(api.rawEvents(t)).flatten)
            .parJoinUnbounded
            .debounce(RegistryQuiet)
            .evalMap(_ => runRefresh)
          Stream.exec(runRefresh) ++ events
        }
    }
  }

  private val RegistryQuiet = 5.seconds

  /** The refresh after a boot where no registry event brings another: tried
    * again on each connection until one succeeds, since Home Assistant drops
    * the connection when it restarts.
    */
  private[runtime] def refreshOnceConnected(
      healthy: Signal[IO, Boolean],
      refresh: IO[Unit],
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    healthy.discrete
      .filter(identity)
      .switchMap(_ =>
        Stream.eval(
          refresh
            .onError(log.error(_)("dump refresh after boot failed"))
            .attempt
        )
      )
      .find(_.isRight)
      .compile
      .drain

  private def fs2Path(p: os.Path): Path = Path.fromNioPath(p.toNIO)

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
