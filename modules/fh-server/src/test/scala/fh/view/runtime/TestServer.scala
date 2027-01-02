// In `fh.view.runtime` so it can reach the `private[runtime]` readiness seams
// (`StateStore.changeSubscribers`, `Server.connectedSessions`, `Sessions`).
package fh.view.runtime

import org.typelevel.otel4s.trace.Tracer
import api.homeassistant.HomeAssistantApi
import cats.effect.std.{Queue, Supervisor}
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.{Port, host, port}
import fh.view.runtime.TestDashboard.{
  NoCdn,
  everyCardShown,
  rootFor,
  stageWorkspace,
  tempDir
}
import fh.view.runtime.homeassistant.HaFeed
import fh.view.runtime.editor.LanguageServer
import fh.view.runtime.http.Server
import fh.view.auth.HaOAuth
import fh.view.build.{Minifier, Site}
import fh.view.model.{Access, Dashboard, SitePaths}
import fh.view.telemetry.{Logging, Meters, Telemetry}
import fh.view.testkit.{
  FakeConfig,
  FakeHomeAssistant,
  FixtureEntity,
  PklFixture,
  TestAuth,
  TestLog
}
import fs2.concurrent.SignallingRef
import fs2.io.file.{Path, Watcher}
import org.http4s.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{Connection, Upgrade}
import org.http4s.implicits.*
import org.http4s.jdkhttpclient.JdkHttpClient
import org.http4s.server.websocket.WebSocketBuilder2

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*

/** A [[TestDashboard]] inside [[ServerApp.assemble]], for what the application
  * wires: its feed and reload, login, the editor, the order of its routes. Only
  * its edges are stubbed: the HA socket is a [[FakeHomeAssistant]] handed over
  * as a connection only [[haDown]] closes, HA's token endpoint and the asset
  * CDN are in-process stubs, and the source watcher is a
  * [[TestServer.FakeWatcher]] fed by [[edit]]. Requests go through the app
  * production binds.
  */
final class TestServer(
    fake: FakeHomeAssistant,
    slug: String,
    auth: TestAuth,
    assembled: ServerApp.Assembled,
    app: HttpApp[IO],
    haDown: IO[Unit],
    supervisor: Supervisor[IO],
    clients: Ref[IO, List[TestDashboard.LiveClient]],
    watcher: TestServer.FakeWatcher,
    private[runtime] val link: Ref[IO, TestServer.Link]
) extends TestDashboard(
      fake,
      assembled.feed.store,
      assembled.server,
      slug,
      auth,
      assembled.sessions,
      assembled.site,
      app,
      haDown,
      supervisor,
      clients
    ) {

  /** The next page-stream event holding `marker`, and every event after it,
    * reach the browser `d` late, in order: a link stalling mid-opening. Only on
    * the port [[TestServer.servedWorkspace]] binds, as is
    * [[holdNavigateAnswers]].
    */
  def stallStreamAt(marker: String, d: FiniteDuration): IO[Unit] =
    link.update(_.copy(stallAt = Some(marker -> d)))

  /** Each navigate post is served, its opening sent, and its answer held `d`.
    * Held here, not in a Playwright route: a route's handler runs on the test's
    * own thread, so its wait stopped the test acting during it.
    */
  def holdNavigateAnswers(d: FiniteDuration): IO[Unit] =
    link.update(_.copy(navigateAnswer = d))

  /** Whether the link passes an upgrade on, which nginx does only when told to.
    */
  def passSockets(pass: Boolean): IO[Unit] =
    link.update(_.copy(sockets = pass))

  /** An author saving `file`: written, then announced as the OS watcher would,
    * once the server watches it or its directory. Returns before the debounced
    * reload runs.
    */
  def edit(file: os.Path, content: String): IO[Unit] =
    watcher.edit(file, content)
}

object TestServer {

  /** Delivers an event only for what the server watches, as the OS does, so
    * [[TestServer.edit]] also proves the watch set covers the file.
    */
  final class FakeWatcher(
      queue: Queue[IO, Watcher.Event],
      watched: SignallingRef[IO, Set[Path]]
  ) extends SiteUpkeep.SourceWatcher {

    def watch(path: Path): IO[IO[Unit]] =
      watched.update(_ + path).as(watched.update(_ - path))

    def events: fs2.Stream[IO, Watcher.Event] =
      fs2.Stream.fromQueueUnterminated(queue)

    def edit(file: os.Path, content: String): IO[Unit] = {
      val path = Path.fromNioPath(file.toNIO)
      val covered = (w: Set[Path]) =>
        w.contains(path) || path.parent.exists(w.contains)
      for {
        _ <- watched
          .waitUntil(covered)
          .timeout(60.seconds)
          .adaptError(_ => IllegalStateException(s"$file is not watched"))
        existed <- IO.blocking(os.exists(file))
        _ <- IO.blocking(os.write.over(file, content))
        _ <- queue.offer(
          if existed then Watcher.Event.Modified(path, 1)
          else Watcher.Event.Created(path, 1)
        )
      } yield ()
    }
  }

  private object FakeWatcher {
    def create: IO[FakeWatcher] =
      (
        Queue.unbounded[IO, Watcher.Event],
        SignallingRef[IO].of(Set.empty[Path])
      ).mapN(new FakeWatcher(_, _))
  }

  /** A model dashboard as the site's starting content, so no Pkl is evaluated.
    */
  def resource(
      dashboard: Dashboard,
      entities: List[FixtureEntity],
      // What a CLI pull fetches over `/system/pkl/` (ADR 0010); an empty one
      // when not named.
      workspace: Option[os.Path] = None,
      // The site default the gate falls back to when the dashboard sets none.
      access: Access = Access.default,
      windows: Server.SessionWindows = Server.SessionWindows.default,
      config: FakeConfig = FakeConfig(),
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      otel: Telemetry.Otel = Telemetry.Otel.noop,
      // More dashboards on the same site, under their own slugs.
      others: List[Dashboard] = Nil,
      // The site's own island; without one a page is the dashboard alone, as it
      // is until a site has evaluated.
      root: Option[Dashboard] = None,
      // Where they stand; unsaid, all among the site's own.
      paths: Option[SitePaths] = None
  ): Resource[IO, TestServer] =
    for {
      validated <- TestDashboard
        .validated(dashboard :: others, access, root)
        .toResource
      fake <- FakeHomeAssistant.create(entities, config).toResource
      dir <- workspace.fold(tempDir("fh-workspace"))(Resource.pure)
      booted <- assemble(
        fake,
        dir,
        startingWith(validated, paths),
        windows = windows,
        historyClock = historyClock,
        otel = otel
      )
      ts <- inProcess(fake, dashboard.slug, booted)
    } yield ts

  /** [[resource]], but from a Pkl entry source through the real build path
    * (`Prepared.boot`): the Tier-A seam (ADR 0009) where authoring and runtime
    * meet with only the HA socket stubbed.
    *
    * The entry is its own module, named under `slug` by the one entrypoint (ADR
    * 0021). The dump and the fake are both made of `entities`, so the dashboard
    * is authored against, built from and rendered with one source of state;
    * they must cover every `dump.entities.<key>` it references.
    */
  def fromWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      settings: String = "",
      others: List[(String, String)] = Nil,
      windows: Server.SessionWindows = Server.SessionWindows.default
  ): Resource[IO, TestServer] =
    for {
      tmp <- stageWorkspace(slug, entrySource, entities, others, settings)
      fake <- FakeHomeAssistant.create(entities, config).toResource
      booted <- assemble(
        fake,
        tmp,
        Prepared.boot(
          _,
          tmp,
          None,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          minifier = Minifier.none
        ),
        historyClock = historyClock,
        windows = windows
      )
      ts <- inProcess(fake, slug, booted)
    } yield ts

  /** [[fromWorkspace]] on a real port with the theme's assets. The entry must
    * set `access = c.access.public`: a Playwright page cannot be handed a
    * cookie first.
    */
  def servedWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      // More dashboards on the same site, by slug; the first is the default.
      others: List[(String, String)] = Nil,
      // What `site.pkl` sets beside its card, `c` and `dump` imported.
      settings: String = "",
      // The frame's `header` and `nav`.
      bars: String = "",
      // The editor's language server ([[LspClient.pkls]]), a process per page.
      languageServer: Option[LanguageServer] = None,
      windows: Server.SessionWindows = Server.SessionWindows.default
  ): Resource[IO, (TestServer, Uri)] =
    for {
      tmp <- stageWorkspace(slug, entrySource, entities, others, settings, bars)
      fake <- FakeHomeAssistant.create(entities, config).toResource
      // What a browser is shown is what production serves: minified.
      minifier <- Minifier.stored(minifiedStore, TestLog.log).toResource
      booted <- assemble(
        fake,
        tmp,
        Prepared.boot(
          _,
          tmp,
          None,
          minifier = minifier,
          tracer = Tracer.noop,
          loggerFactory = Logging.console
        ),
        cdnClient,
        minifier = minifier,
        languageServer = languageServer,
        windows = windows
      )
      prepared = booted.assembled.prepared
      _ <- IO
        .fromOption(prepared.states.get(slug).flatMap(_.rendererOf))(
          RuntimeException(s"'$slug' did not build: ${prepared.states}")
        )
        .toResource
      bound <- bind(fake, slug, booted)
    } yield bound

  /** A workspace booted as it stands, whatever its `site.pkl` says, a broken
    * one included; the server's slug is the site's default.
    */
  def ofWorkspace(
      workspace: os.Path,
      entities: List[FixtureEntity] = Nil,
      config: FakeConfig = FakeConfig(),
      windows: Server.SessionWindows = Server.SessionWindows.default,
      refreshed: Boolean = false
  ): Resource[IO, (TestServer, Prepared)] =
    for {
      fake <- FakeHomeAssistant.create(entities, config).toResource
      booted <- assemble(
        fake,
        workspace,
        Prepared.boot(
          _,
          workspace,
          None,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          minifier = Minifier.none
        ),
        windows = windows,
        refreshed = refreshed
      )
      slug <- booted.assembled.site.defaultPath.map(_.text).toResource
      ts <- inProcess(fake, slug, booted)
    } yield (ts, booted.assembled.prepared)

  /** [[resource]] with the real CDN behind the asset cache and an ember bind on
    * a loopback port, for the Playwright suites. State is still driven through
    * `fake.emit`.
    */
  def served(
      dashboard: Dashboard,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      windows: Server.SessionWindows = Server.SessionWindows.default,
      root: Dashboard = PklFixture.defaultSiteRoot
  ): Resource[IO, (TestServer, Uri)] =
    for {
      validated <- IO
        .fromEither(
          dashboard.validated
            .leftMap(errs => IllegalArgumentException(errs.mkString("; ")))
        )
        .toResource
      around <- rootFor(root, dashboard).toResource
      fake <- FakeHomeAssistant.create(entities, config).toResource
      dir <- tempDir("fh-workspace")
      // Public: a Playwright session cannot be handed a cookie before its first
      // navigation, and driving OAuth against a fake HA would test the fake.
      // The gate still runs, the wall-tablet case.
      booted <- assemble(
        fake,
        dir,
        startingWith(List(validated, around).map(_.withAccess(Access.Public))),
        cdnClient,
        windows
      )
      bound <- bind(fake, dashboard.slug, booted)
    } yield bound

  private final case class Booted(
      assembled: ServerApp.Assembled,
      haUp: SignallingRef[IO, Boolean],
      watcher: FakeWatcher
  )

  // One per test JVM, so only the first served page pays for minifying.
  private lazy val minifiedStore: os.Path = os.temp.dir(prefix = "fh-minified")

  private def assemble(
      fake: FakeHomeAssistant,
      workspace: os.Path,
      prepare: HaFeed => IO[Prepared],
      assetsClient: Client[IO] = NoCdn,
      windows: Server.SessionWindows,
      minifier: Minifier = Minifier.none,
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      otel: Telemetry.Otel = Telemetry.Otel.noop,
      // Whether a boot from the last dump is followed by a refresh. A fixture's
      // change drops attributes the dump holds, so a refresh reading it swaps
      // the dashboard under the test.
      refreshed: Boolean = false,
      languageServer: Option[LanguageServer] = None
  ): Resource[IO, Booted] =
    for {
      assetsDir <- tempDir("fh-assets")
      haUp <- SignallingRef[IO].of(true).toResource
      watcher <- FakeWatcher.create.toResource
      assembled <- ServerApp.assemble(
        ServerApp.Edges(
          workspace = workspace,
          haConnect = fakeConnect(fake, haUp),
          login = _ => IO.pure(fakeLogin(fake)),
          assetsClient = assetsClient,
          assetsDir = assetsDir,
          prepare = prepare(_).map(p =>
            p.copy(fromLastDump = p.fromLastDump && refreshed)
          ),
          trustedProxy = None,
          languageServer = languageServer,
          watchRegistry = false,
          otel = otel,
          loggerFactory = Logging.console,
          meters = Meters.noop,
          sourceWatcher = Resource.pure(watcher),
          sessionWindows = windows,
          minifier = minifier,
          historyClock = historyClock
        )
      )
    } yield Booted(assembled, haUp, watcher)

  private def inProcess(
      fake: FakeHomeAssistant,
      slug: String,
      booted: Booted
  ): Resource[IO, TestServer] = {
    val assembled = booted.assembled
    for {
      wsb <- WebSocketBuilder2[IO].toResource
      auth <- TestAuth.admitted(assembled.authSessions).toResource
      // Acquired after `assemble`, so the connect fibers are gone before the
      // server releases.
      supervisor <- Supervisor[IO]
      _ <- Resource.onFinalize(everyCardShown(assembled.site))
      clients <- Ref[IO].of(List.empty[TestDashboard.LiveClient]).toResource
      link <- Ref[IO].of(Link()).toResource
    } yield new TestServer(
      fake,
      slug,
      auth,
      assembled,
      assembled.app(wsb),
      // Every reconnect waits, and the feed's own health falls.
      booted.haUp.set(false) *> assembled.feed.healthy.waitUntil(!_),
      supervisor,
      clients,
      booted.watcher,
      link
    )
  }

  private def bind(
      fake: FakeHomeAssistant,
      slug: String,
      booted: Booted
  ): Resource[IO, (TestServer, Uri)] =
    for {
      ts <- inProcess(fake, slug, booted)
      bound <- ServerApp
        .listening(host"127.0.0.1", port"0")
        .withHttpWebSocketApp(wsb =>
          through(booted.assembled.app(wsb), ts.link)
        )
        .build
    } yield (ts, bound.baseUri)

  /** `app` on a port of the caller's (`port"0"` takes a free one), for a suite
    * that stops the server and starts it again.
    */
  def listen(app: HttpApp[IO], at: Port): Resource[IO, Port] =
    ServerApp
      .listening(host"127.0.0.1", at)
      .withHttpApp(app)
      .build
      .map(s => Port.fromInt(s.address.getPort).getOrElse(at))

  /** The browser's link to the bound port, slowed or narrowed on demand. */
  final case class Link(
      stallAt: Option[(String, FiniteDuration)] = None,
      navigateAnswer: FiniteDuration = 0.seconds,
      sockets: Boolean = true
  )

  private def through(app: HttpApp[IO], link: Ref[IO, Link]): HttpApp[IO] =
    HttpApp[IO] { req =>
      val last = req.uri.path.segments.lastOption.map(_.encoded)
      link.get
        .map(l =>
          if l.sockets then req
          else req.removeHeader[Upgrade].removeHeader[Connection]
        )
        .flatMap(app.run)
        .flatTap { _ =>
          link.get
            .flatMap(l => IO.sleep(l.navigateAnswer))
            .whenA(req.method == Method.POST && last.contains("navigate"))
        }
        .map(resp =>
          if last.contains("patch") then
            resp.withBodyStream(stalled(resp.body, link))
          else resp
        )
    }

  /** Split into SSE events, since one write can carry several frames. */
  private def stalled(
      body: fs2.Stream[IO, Byte],
      link: Ref[IO, Link]
  ): fs2.Stream[IO, Byte] =
    fs2.Stream
      .eval(
        (
          Queue.unbounded[IO, Option[(FiniteDuration, String)]],
          Ref[IO].of(0.seconds)
        ).tupled
      )
      .flatMap { (due, heldUntil) =>
        val written = body
          .through(fs2.text.utf8.decode)
          .flatMap(s => fs2.Stream.emits(s.split("(?<=\n\n)")))
          .evalMap(event =>
            for {
              now <- IO.monotonic
              hit <- link.modify(l =>
                l.stallAt match
                  case Some((marker, d)) if event.contains(marker) =>
                    (l.copy(stallAt = None), Some(d))
                  case _ => (l, None)
              )
              _ <- hit.traverse_(d => heldUntil.set(now + d))
              at <- heldUntil.get.map(_ max now)
              _ <- due.offer(Some(at -> event))
            } yield ()
          )
          .onFinalize(due.offer(None))
        fs2.Stream
          .fromQueueNoneTerminated(due)
          .evalMap((at, event) =>
            IO.monotonic
              .flatMap(now => IO.sleep((at - now) max 0.seconds))
              .as(event)
          )
          .through(fs2.text.utf8.encode)
          .concurrently(written)
      }

  /** The first is the site's default. */
  private def startingWith(
      validated: List[Dashboard.Validated],
      paths: Option[SitePaths] = None
  ): HaFeed => IO[Prepared] =
    _ =>
      IO.pure(
        Prepared(
          validated.map(v => v.dashboard.slug -> Right(v)).toMap,
          paths.getOrElse(
            SitePaths.flat(validated.headOption.map(_.dashboard.slug))
          ),
          Set.empty,
          validated.headOption.map(v => Site.Defaults(v.worn, v.access))
        )
      )

  /** Up until [[TestServer.haDown]]; after it, a reconnect waits forever. */
  private def fakeConnect(
      fake: FakeHomeAssistant,
      up: SignallingRef[IO, Boolean]
  ): HaFeed.Connect =
    Resource
      .eval(up.waitUntil(identity))
      .as((fake, up.waitUntil(!_)))

  /** HA's token endpoint mints for any grant, and a user's connection is the
    * same fake, so a tap made as a user lands where one made as the instance
    * does.
    */
  private def fakeLogin(fake: FakeHomeAssistant): ServerApp.HaLogin =
    ServerApp.HaLogin(
      new HaOAuth(
        uri"http://ha.test",
        uri"http://ha.test",
        Client.fromHttpApp(HttpApp[IO] { req =>
          if req.uri.path.renderString.endsWith("/auth/token") then
            Ok(
              """{"access_token":"minted","refresh_token":"r2","expires_in":1800}"""
            )
          else NotFound()
        })
      ),
      _ => Resource.pure(HomeAssistantApi.fromWs(fake)),
      _ =>
        (domain, service, target, data) =>
          HomeAssistantApi
            .fromWs(fake)
            .callService(domain, service, target, data)
            .void
    )

  // The CDN, each file fetched once per test JVM: a theme is some twenty, one
  // after the other, and every browser test serves one.
  private lazy val cdnClient: Client[IO] = {
    val cdn = JdkHttpClient[IO](java.net.http.HttpClient.newHttpClient())
    val fetched = TrieMap.empty[Uri, Array[Byte]]
    Client.fromHttpApp(
      HttpApp(req =>
        IO(fetched.get(req.uri))
          .flatMap(
            _.fold(
              cdn
                .expect[Array[Byte]](req)
                .flatTap(file => IO(fetched.update(req.uri, file)))
            )(IO.pure)
          )
          .map(Response[IO]().withEntity(_))
      )
    )
  }
}
