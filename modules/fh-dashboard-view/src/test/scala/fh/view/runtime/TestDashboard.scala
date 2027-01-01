// In `fh.view.runtime` so it can reach the `private[runtime]` readiness seams
// (`StateStore.changeSubscribers`, `Server.connectedSessions`, `Sessions`).
package fh.view.runtime

import fh.view.history.{Histories, HistoryProvider, SeriesSource}
import api.homeassistant.HomeAssistantApi
import api.homeassistant.ws.protocol.client.CommandPhase.subscribe_entities
import cats.effect.std.Supervisor
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.fetch.Provider
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import fh.view.build.{DashboardBuild, Minifier, Site, SystemPkl}
import fh.view.model.{Access, CallDecl, Dashboard, SitePaths, VarValue}
import fh.view.runtime.decide.{Reached, VarKey}
import fh.view.runtime.homeassistant.{ServiceCalls, StateChange, StateStore}
import fh.view.runtime.http.{AssetCache, Server, SessionFetches}
import fh.view.runtime.render.{Renderer, SseFrame}
import fh.view.runtime.session.{
  LiveSite,
  PageWire,
  RendererState,
  Session,
  Sessions,
  Tenure
}
import fh.view.telemetry.{Logging, Meters}
import fh.view.testkit.{
  FakeConfig,
  FakeHomeAssistant,
  FixtureEntity,
  PklWorkspace,
  TestAuth
}
import fs2.concurrent.SignallingRef
import io.github.iltotore.iron.refineUnsafe
import org.http4s.*
import org.http4s.client.Client
import org.http4s.implicits.*
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

extension (store: StateStore) {

  /** Each change list after the seed, as a subscriber sees the store move. */
  def changes: fs2.Stream[IO, List[StateChange]] =
    store.frames.drop(1).map(_.changes)
}

/** The dashboards' [[Server]] over a [[StateStore]] and a [[LiveSite]], for
  * what a page is, what a session is sent and what a route answers. A
  * [[FakeHomeAssistant]] fills the store and takes the calls. There is no
  * reconnecting feed, login, file watcher or editor: those are `TestServer`'s,
  * which is this inside `ServerApp` (ADR 0009).
  */
class TestDashboard(
    val fake: FakeHomeAssistant,
    val store: StateStore,
    val server: Server,
    val slug: String,
    val auth: TestAuth,
    val sessions: Sessions,
    val site: LiveSite,
    app: HttpApp[IO],
    /** Home Assistant is gone, as the banner and the page read it. */
    val haDown: IO[Unit],
    supervisor: Supervisor[IO],
    clients: Ref[IO, List[TestDashboard.LiveClient]]
) {

  /** An edit of the inline CSS and scripts of the island `slug` alone. */
  def restyle(slug: String)(
      css: String => String,
      script: String => String = identity
  ): IO[Unit] =
    site
      .rendererFor(slug)
      .flatMap(_.liftTo[IO](RuntimeException(s"'$slug' is not served")))
      .flatMap(r =>
        site.installPushed(
          slug,
          RendererState.Ready(Renderer(r.validated.inline(css, script)))
        )
      )

  /** '''`n` counts the dashboard's step too.''' A test adding its own
    * subscriber must wait for two: waiting for one is answered by the step, and
    * an emit can land before the test's stream attaches, failing as a `take(1)`
    * timeout rather than a wrong value.
    */
  def awaitChangeSubscribers(n: Int): IO[Unit] =
    store.changeSubscribers.filter(_ >= n).head.compile.drain

  /** Await `n` adopted sessions (`Tenure.Held`). Nothing is pushed, so a test
    * waits for a connection that will pull.
    *
    * Necessary but not sufficient for a test expecting a change as a live
    * patch: a session is adopted before its opening block runs, so the change
    * can land in the opening repaint. Such a test uses [[connect]], which
    * returns after the opening block.
    */
  def awaitSharedSubscribers(n: Int = 1): IO[Unit] =
    server.connectedSessions.filter(_ >= n).head.compile.drain

  /** The smoke suites' one gate before `fake.emit`. `subscribers` defaults to
    * 1: the dashboard's step is the only consumer of `changes`, however many
    * connections are open.
    */
  def awaitLive(subscribers: Int = 1): IO[Unit] =
    awaitChangeSubscribers(subscribers) *> awaitSharedSubscribers(1)

  /** Await the stream of the page named `conn`: a navigate posted before it is
    * refused, and the page then loads its target instead.
    */
  def awaitPageStream(conn: String): IO[Unit] =
    TestDashboard.poll(sessions.streamOf(conn))(_.isDefined).void

  /** The state of an idle page once its stream has dropped and
    * [[Server.LingerWindow]] has passed. Reaping cuts the browser's stream, so
    * Datastar reconnects for real: the path ADR 0009's known gap hid three
    * times.
    */
  def forgetConnections: IO[Int] = server.forgetSessions

  /** How many fetches' answers the store holds for the steps. */
  def answersHeld: IO[Int] = store.current.map(_.answers.size)

  /** [[answersHeld]] at every version from here on. */
  def answersHeldEach: fs2.Stream[IO, Int] =
    store.frames.map(_.state.answers.size)

  /** After [[forgetConnections]]: the browser has noticed. */
  def awaitNoConnections: IO[Unit] =
    server.connectedSessions.filter(_ == 0).head.compile.drain

  /** `as` is the session id presented; `None` is an anonymous browser.
    * Defaulted to the harness admin.
    */
  def run(
      req: Request[IO],
      as: Option[String] = Some(auth.defaultSession)
  ): IO[Response[IO]] =
    app.run(as.fold(req)(id => req.addCookie(AuthSessions.CookieName, id)))

  /** With the harness admin's cookie on every request, for suites driving
    * routes directly; without it every gated route answers 303/401.
    */
  val gatedApp: HttpApp[IO] = HttpApp[IO](req => run(req))

  private def bodyOf(resp: Response[IO]): IO[String] =
    resp.body.through(fs2.text.utf8.decode).compile.string

  /** The bytes a browser gets before any script runs, where first-paint claims
    * have to be checked.
    */
  def page(
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[String] =
    pageResponse(query, as).flatMap(bodyOf)

  def pageResponse(
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[Response[IO]] =
    run(
      Request[IO](Method.GET, Uri.unsafeFromString(s"/d/$slug$query")),
      as
    )

  /** The call the page renders on `node`, as its browser posts it. */
  def pressOf(
      node: String,
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[String] =
    page(query, as).map(html =>
      TestDashboard
        .pressIn(html, node)
        .getOrElse(
          sys.error(s"no call on $node in the page: $html")
        )
    )

  /** The press of a call the page may not have opened (a popup's, a panel's):
    * the first whose declaration `p` holds for.
    */
  def pressWhere(p: CallDecl.Service => Boolean): IO[String] =
    presses.map(
      _.collectFirst { case (d, url) if p(d) => url }
        .getOrElse(sys.error("no such call on the dashboard"))
    )

  /** Every service call a node outside a set places, beside its press: the
    * first of one with steps.
    */
  def presses: IO[List[(CallDecl.Service, String)]] =
    server
      .liveSlug(slug)
      .flatMap(_.renderer.get)
      .map(
        _.rendererOf.toList
          .flatMap(_.presses(slug))
          .flatMap((d, url) =>
            d.each.collectFirst { case s: CallDecl.Service => s -> url }
          )
      )

  /** The press choosing `value` for `key` (`None` clears it), as a node placing
    * that choice posts it.
    */
  def choice(key: VarKey, value: Option[String]): IO[String] =
    (server.liveSlug(slug).flatMap(_.renderer.get), store.current).mapN {
      (state, now) =>
        state.rendererOf
          .flatMap(r =>
            r.choicePress(
              slug,
              key,
              value.map(_.refineUnsafe[VarValue.Token]),
              r.shared(now).viewing(r.vars.env(Map.empty))
            )
          )
          .getOrElse(sys.error(s"no node places the choice $value of $key"))
    }

  /** [[choice]] of `value`, posted under `conn`: the status and the body. */
  def choose(
      conn: String,
      key: VarKey,
      value: Option[String]
  ): IO[(Status, String)] =
    choice(key, value).flatMap(
      postResult(_, body = s"""{"${PageWire.ConnSignal}":"$conn"}""")
    )

  /** An action that works answers 204 and nothing else; the effect is the
    * recorded [[ServiceCall]].
    */
  def post(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = ""
  ): IO[Status] =
    postResult(path, as, body).map(_._1)

  /** A refused action answers 200 carrying the signals that report it (ADR
    * 0024), so a refusal is read from the body. `body` is the signals a
    * Datastar action sends.
    */
  def postResult(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = ""
  ): IO[(Status, String)] =
    postAnswer(path, as, body).map((status, _, text) => status -> text)

  /** [[postResult]] with the media type, which decides how Datastar reads the
    * body: a refusal's signals are JSON, not an event stream.
    */
  def postAnswer(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = "",
      headers: Headers = Headers.empty
  ): IO[(Status, String, String)] =
    run(
      Request[IO](
        Method.POST,
        Uri.unsafeFromString("/" + path.stripPrefix("/"))
      ).withEntity(body).putHeaders(headers),
      as
    ).flatMap(resp =>
      bodyOf(resp).map(
        (
          resp.status,
          resp.contentType.fold("")(t =>
            s"${t.mediaType.mainType}/${t.mediaType.subType}"
          ),
          _
        )
      )
    )

  /** A page load: the document and the stream URL its `data-init` would open,
    * with the `conn` it minted. Its session is [[Taps.attach]]ed, so what its
    * steps send can be read before any stream opens.
    */
  def load(query: String = ""): IO[TestDashboard.Document] =
    page(query).map(TestDashboard.Document.of).flatTap { doc =>
      sessions.get(doc.conn).flatMap(_.traverse_(Taps.attach))
    }

  def get(uri: Uri): IO[Response[IO]] = run(Request[IO](Method.GET, uri))

  private val patchUri: Uri =
    Uri.unsafeFromString(s"/sse/dashboard/$slug/patch")

  def sse(as: Option[String] = Some(auth.defaultSession)): IO[Response[IO]] =
    run(Request[IO](Method.GET, patchUri), as)

  /** A live connection collecting its events for [[TestDashboard.LiveClient]],
    * returned once its opening block is in. `query` carries what a document
    * would hand back, such as `?ui.<id>=<n>` (see [[PageWire.Restore]]).
    */
  def connect(query: String = ""): IO[TestDashboard.LiveClient] =
    for {
      seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
      resp <- run(
        Request[IO](
          Method.GET,
          Uri.unsafeFromString(s"/sse/dashboard/$slug/patch$query")
        )
      )
      // Supervised: the body carries the connection's `keepAlive` stream, and
      // with no socket to close it a bare fiber outlives the test.
      _ <- supervisor.supervise(
        resp.body
          .through(ServerSentEvent.decoder[IO])
          .evalMap(e => seen.update(_ :+ e))
          .compile
          .drain
      )
      client = new TestDashboard.LiveClient(seen)
      // With no document the session starts told nothing, so the opening says
      // whether HA is down.
      _ <- fs2.Stream
        .repeatEval(seen.get <* IO.sleep(10.millis))
        .find(es =>
          es.exists(carries(PageWire.SendSignal)) &&
            es.exists(carries(PageWire.HaDownSignal))
        )
        .compile
        .drain
        .timeout(60.seconds)
      _ <- clients.update(_ :+ client)
    } yield client

  private def carries(signal: String)(e: ServerSentEvent): Boolean =
    e.eventType.contains("datastar-patch-signals") &&
      e.data.exists(_.contains(signal))

  /** One HA frame through the fake, returned once every [[connect]]ed client
    * has what it is owed. Two gates: [[served]] proves every session pulled
    * this version, then [[TestDashboard.LiveClient.arrived]] that the bytes
    * landed. A client owed nothing receives nothing, so "the frame is done" has
    * to be asked of the server.
    */
  def change(entityId: String, state: String): IO[Unit] =
    frame(FixtureEntity(entityId, state))

  def frame(entities: FixtureEntity*): IO[Unit] =
    record(entities*) *> served *> clients.get.flatMap(_.traverse_(_.arrived))

  /** Not `Sessions.floor`, which includes `Lingering` and `Fresh` sessions: one
    * with no stream never pulls, so waiting on it times out, and the test that
    * left it fails elsewhere, intermittently.
    *
    * A session is served when it pulled up to the store, or when nothing the
    * dashboard reads changed after its position: such a frame rings no one.
    */
  private def served: IO[Unit] =
    fs2.Stream
      .repeatEval(
        (store.current, sessions.forSlug(slug), renderer).flatMapN {
          (now, all, r) =>
            all
              .traverse(s =>
                (s.tenure.get, s.state.map(_.innermost.position)).tupled
              )
              .map(_.collect { case (_: Tenure.Held, at) => at })
              .map(live =>
                live.nonEmpty &&
                  live.forall(at =>
                    at >= now.version ||
                      !r.reads(now.log.since(at + 1).toList)
                  )
              )
        } <* IO.sleep(5.millis)
      )
      .find(identity)
      .compile
      .drain
      .timeout(60.seconds)

  /** What one client connected at `query` is sent for `frames`, as the data
    * lines a browser parses. The opening block is left out: a first paint can
    * already carry what the frames are meant to deliver.
    */
  def sentAfter(frames: IO[Unit], query: String = ""): IO[String] =
    for {
      client <- connect(query)
      _ <- client.drain
      _ <- frames
      sent <- client.drain
    } yield sent.flatMap(_.data).mkString("\n")

  /** From here on every card that reads an entity in state `at` raises. */
  def raiseAt(at: String): IO[Unit] =
    for {
      live <- server.liveSlug(slug)
      serving <- live.renderer.get
      _ <- serving.rendererOf.traverse_(r =>
        live.install(RendererState.Ready(RaisingRenderer(r.validated, at)))
      )
    } yield ()

  /** One HA frame through the fake, returned once the store holds it. Nothing
    * is pulled: that is [[TestDashboard.Viewer]]'s or a connection's.
    */
  def record(entities: FixtureEntity*): IO[Unit] =
    recorded(fake.emitFrame(entities.toList))

  /** [[record]] of `entityId` leaving HA. */
  def recordRemoval(entityId: String): IO[Unit] =
    recorded(fake.remove(entityId))

  /** `emit` must move the store, or this times out. Returned once the slug's
    * step has published it too: a pull reads the step's snapshot, not the
    * store.
    */
  private def recorded(emit: IO[Unit]): IO[Unit] =
    for {
      live <- server.liveSlug(slug)
      // A swap logs its marker, which moves the store too: one landing after
      // `before` was read passed for the emit.
      _ <- TestDashboard.poll((live.renderer.get, live.marked.get).tupled) {
        (installed, marked) =>
          installed.rendererOf.forall(r => marked.exists(_._1 eq r.generation))
      }
      // A topic delivers only to current subscribers, and the dashboard step
      // starts asynchronously, so a frame that beats it rings nobody.
      // Connecting a client does not imply it.
      _ <- awaitChangeSubscribers(1).timeout(60.seconds)
      before <- store.version
      _ <- emit
      now <- TestDashboard.poll(store.version)(_ > before)
      _ <- TestDashboard.poll(
        (live.renderer.get, live.published.get).mapN((installed, at) =>
          installed.rendererOf.isEmpty || at.exists(_.version >= now)
        )
      )(identity)
    } yield ()

  private def renderer: IO[Renderer] =
    server
      .liveSlug(slug)
      .flatMap(_.renderer.get)
      .flatMap(st =>
        IO.fromOption(st.rendererOf)(IllegalStateException(s"'$slug' failed"))
      )

  /** A page load whose stream never opens, pulled by hand: what the connection
    * loop sends one client, with the test choosing when it pulls. Several
    * [[record]]s before one [[TestDashboard.Viewer.pull]] are a slow client
    * catching up.
    */
  def viewer(query: String = ""): IO[TestDashboard.Viewer] =
    for {
      doc <- load(query)
      session <- sessions
        .get(doc.conn)
        .flatMap(IO.fromOption(_)(IllegalStateException("no document session")))
      cursor <- IO.fromOption(
        PageWire.cursorOf(Request[IO](Method.GET, doc.stream))
      )(IllegalStateException(s"no cursor on ${doc.stream}"))
    } yield new TestDashboard.Viewer(this, doc, session, cursor)

  /** A stream carrying `cursor`, from the page whose session is `conn`'s; with
    * none, from a browser this server holds no session for, which repaints. See
    * [[TestDashboard.reconnect]].
    */
  def reconnect(
      cursor: Option[PageWire.Cursor],
      conn: Option[String] = None
  ): IO[String] =
    TestDashboard.reconnect(gatedApp, slug, cursor, conn)
}

object TestDashboard {

  /** `dashboard` as the site's content, so no Pkl is evaluated. */
  def resource(
      dashboard: Dashboard,
      entities: List[FixtureEntity],
      access: Access = Access.default,
      windows: Server.SessionWindows = Server.SessionWindows.default,
      config: FakeConfig = FakeConfig(),
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      // More dashboards on the same site, under their own slugs.
      others: List[Dashboard] = Nil,
      // The site's own island; without one a page is the dashboard alone, as it
      // is until a site has evaluated.
      root: Option[Dashboard] = None,
      // Where they stand; unsaid, all among the site's own.
      paths: Option[SitePaths] = None
  ): Resource[IO, TestDashboard] =
    for {
      all <- validated(dashboard :: others, access, root).toResource
      site <- siteOf(
        all.map(v => v.dashboard.slug -> Right(v)).toMap,
        paths.getOrElse(SitePaths.flat(Some(dashboard.slug))),
        all.headOption.map(v => Site.Defaults(v.worn, v.access))
      ).toResource
      td <- over(site, dashboard.slug, entities, config, windows, historyClock)
    } yield td

  /** [[resource]], but from a Pkl entry source, evaluated as a site is: where
    * authoring and runtime meet (ADR 0009).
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
      windows: Server.SessionWindows = Server.SessionWindows.default,
      providers: List[Provider.Placed] = Nil
  ): Resource[IO, TestDashboard] =
    for {
      dir <- stageWorkspace(slug, entrySource, entities, others, settings)
      (evaluated, _) <- DashboardBuild
        .evalSite(
          dir,
          Logging.console.getLoggerFromName("test"),
          providers = HistoryProvider :: providers.map(_.provider),
          minifier = Minifier.none
        )
        .toResource
      site <- siteOf(
        evaluated.islands.toMap,
        evaluated.paths,
        Some(evaluated.defaults)
      ).toResource
      td <- over(site, slug, entities, config, windows, historyClock, providers)
    } yield td

  private def siteOf(
      islands: Map[String, Either[String, Dashboard.Validated]],
      paths: SitePaths,
      defaults: Option[Site.Defaults]
  ): IO[LiveSite] =
    islands.toList
      .traverse((slug, built) =>
        SignallingRef[IO].of(LiveSite.stateOf(built)).map(slug -> _)
      )
      .flatMap(renderers =>
        LiveSite.of(
          renderers.toMap,
          islands.view.mapValues(_.map(LiveSite.Content.of)).toMap,
          paths,
          defaults
        )
      )

  private def over(
      site: LiveSite,
      slug: String,
      entities: List[FixtureEntity],
      config: FakeConfig,
      windows: Server.SessionWindows,
      historyClock: IO[java.time.Instant],
      providers: List[Provider.Placed] = Nil
  ): Resource[IO, TestDashboard] =
    for {
      fake <- FakeHomeAssistant.create(entities, config).toResource
      api = HomeAssistantApi.fromWs(fake)
      store <- StateStore.empty.toResource
      frames <- fake.subscribeStream(subscribe_entities(None))
      seeded <- IO.deferred[Unit].toResource
      _ <- frames
        .evalMap(e =>
          store.applyEntities(fs2.Chunk(e)) *> seeded.complete(()).void
        )
        .compile
        .drain
        .background
      _ <- seeded.get.toResource
      healthy <- SignallingRef[IO].of(true).toResource
      sessions <- Sessions.create.toResource
      logins <- AuthSessions.create(SessionStore.ephemeral).toResource
      assetsDir <- tempDir("fh-assets")
      built <- site.renderers.head.compile.lastOrError.toResource
      assets <- AssetCache
        .build(
          assetsDir,
          built
            .flatMap(r => r.stylesheets ++ r.deferredStylesheets ++ r.scripts),
          NoCdn,
          Logging.console
        )
        .toResource
      all = Histories.over(SeriesSource.fromApi(api), historyClock) :: providers
      fetches <- SessionFetches.shared(all, Logging.console, historyClock)
      server <- Server.withSite(
        ServiceCalls.asInstance(api),
        store,
        site,
        sessions,
        AuthGate(
          logins,
          _ => IO.raiseError(new Exception("no HA to ask who this is")),
          site.admits
        ),
        assets,
        healthy,
        SystemPkl.empty,
        None,
        windows,
        Tracer.noop,
        Logging.console,
        Meters.noop,
        Some(fetches),
        providers = all,
        minifier = Minifier.none
      )
      auth <- TestAuth.admitted(logins).toResource
      // Acquired after the server, so the connect fibers are gone before it
      // releases.
      supervisor <- Supervisor[IO]
      _ <- Resource.onFinalize(everyCardShown(site))
      clients <- Ref[IO].of(List.empty[LiveClient]).toResource
    } yield new TestDashboard(
      fake,
      store,
      server,
      slug,
      auth,
      sessions,
      site,
      FHError.handle(server.routes.orNotFound),
      healthy.set(false),
      supervisor,
      clients
    )

  private[runtime] def stageWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      others: List[(String, String)],
      settings: String,
      bars: String = ""
  ): Resource[IO, os.Path] =
    for {
      tmp <- IO.blocking(os.temp.dir(prefix = "fh-workspace")).toResource
      _ <- IO.blocking {
        val _ = PklWorkspace.bootstrap(tmp, PklWorkspace.dumpOf(entities))
        val all = (slug -> entrySource) :: others
        all.foreach((s, source) => os.write.over(tmp / s"$s-entry.pkl", source))
        os.write.over(
          tmp / Site.EntryFile,
          all
            .map((s, _) => s"""  ["$s"] = import("$s-entry.pkl")""")
            .mkString(
              // Named: unnamed, the default is the first slug by NAME.
              s"""amends "@fh-dashboard/site.pkl"
                 |import "@fh-dashboard/components.pkl" as c
                 |import "@fh-home/dump.pkl" as dump
                 |
                 |$settings
                 |card = (c.frame) {
                 |$bars
                 |main = (c.islands) {
                 |default = "$slug"
                 |islands {
                 |""".stripMargin,
              "\n",
              "\n}\n}\n}\n"
            )
        )
      }.toResource
    } yield tmp

  private[runtime] def validated(
      dashboards: List[Dashboard],
      access: Access,
      root: Option[Dashboard]
  ): IO[List[Dashboard.Validated]] =
    dashboards
      .traverse(d =>
        IO.fromEither(
          d.validated
            .leftMap(errs =>
              IllegalArgumentException(
                s"'${d.slug}' does not validate: ${errs.mkString("; ")}"
              )
            )
        ).map(_.withAccess(access))
      )
      .flatMap(ds => root.traverse(rootFor(_, dashboards.head)).map(ds ++ _))

  /** `root` as `Site` reads one: its rule is the site's default and not its
    * own, and it wears the theme `d` does.
    */
  private[runtime] def rootFor(
      root: Dashboard,
      d: Dashboard
  ): IO[Dashboard.Validated] =
    IO.fromEither(
      root
        .copy(theme = d.theme, access = None)
        .validated
        .leftMap(errs =>
          IllegalArgumentException(s"the site's root: ${errs.mkString("; ")}")
        )
    )

  /** A page goes on without a card that raised, so nothing else would say it. A
    * test that has one raise serves a subclass, which is left alone.
    */
  private[runtime] def everyCardShown(site: LiveSite): IO[Unit] =
    site.live
      .flatMap(_.values.toList.traverse(_.renderer.get))
      .flatMap(
        _.flatMap(_.rendererOf)
          .filter(_.getClass == classOf[Renderer])
          .flatMap(_.failed)
          .traverse_((id, e) =>
            IO.raiseError(new AssertionError(s"$id could not be shown", e))
          )
      )

  /** Every asset answers empty, so no in-process test reaches the network. */
  private[runtime] val NoCdn: Client[IO] =
    Client.fromHttpApp(HttpApp.pure(Response[IO](Status.Ok)))

  private[runtime] def tempDir(prefix: String): Resource[IO, os.Path] =
    IO.blocking(os.temp.dir(prefix = prefix)).toResource

  /** A frame's data without a choice's send number, which rides in the commit's
    * frame when the choice patched; `ReconnectSuite` is what checks it.
    */
  def unbatched(data: String): String = {
    val send =
      s""""${PageWire.CursorSignal}":\\{"p\\d":\\{"${PageWire.SendSignal}":\\d+,"${PageWire.OwnSignal}":\\d+\\}\\}"""
    data.replaceFirst(s",$send|$send,", "")
  }

  /** `tapMod.post`'s URL for `node` in `html`: what a press on it posts to. */
  def pressIn(html: String, node: String): Option[String] =
    s"""sse/call/[^/']+/[0-9a-f]{16}\\?node=${java.util.regex.Pattern.quote(
        node
      )}'""".r
      .findFirstIn(html)
      .map(_.stripSuffix("'"))

  final case class Document(html: String, stream: Uri, conn: String)

  object Document {
    def of(html: String): Document = {
      val stream = Uri.unsafeFromString(
        "/" + html
          .split(StreamUrlMarker)(1)
          .split("'")(0)
          // As a browser parses the attribute.
          .replace("&amp;", "&")
      )
      Document(html, stream, stream.query.params(PageWire.ConnSignal))
    }
  }

  /** See [[TestDashboard.viewer]]. */
  final class Viewer(
      ts: TestDashboard,
      val document: Document,
      val session: Session,
      documentCursor: PageWire.Cursor
  ) {

    /** Encoded as the stream sends it; `Nil` when owed nothing. */
    def pull: IO[List[SseFrame]] = ts.server.pull(session)

    def step(entities: FixtureEntity*): IO[List[SseFrame]] =
      ts.record(entities*) *> pull

    /** What this client would echo on a reconnect. */
    def cursor: IO[PageWire.Cursor] =
      session.state.map(s =>
        documentCursor.copy(sends = s.parts.map(_.sent).toList)
      )

    /** The send the document rendered into itself. */
    def documentSend: Reached = documentCursor.sends.head

    /** This page reconnecting, having applied send `n` and nothing after. */
    def reconnectAt(n: Reached): IO[String] =
      ts.reconnect(
        Some(documentCursor.copy(sends = List(n))),
        Some(document.conn)
      )

    /** The page is gone: what the slug records next, nobody is watching. */
    def leave: IO[Unit] = ts.sessions.deregisterIf(document.conn, session)
  }

  /** Carrying `cursor` as a reconnect's signals do, read up to its cursor or
    * its reload.
    */
  def reconnect(
      app: HttpApp[IO],
      slug: String,
      cursor: Option[PageWire.Cursor],
      conn: Option[String] = None
  ): IO[String] = {
    val signals = cursor.toList.map(c =>
      s""""${PageWire.CursorSignal}":{""" +
        s""""${PageWire.ReloadHashSignal}":"${c.reloadHash}",""" +
        s""""${PageWire.PatchHashSignal}":"${c.patchHash}",""" +
        c.sends.zipWithIndex
          .map((send, place) =>
            s""""p$place":{"${PageWire.SendSignal}":${send.store},""" +
              s""""${PageWire.OwnSignal}":${send.own}}"""
          )
          .mkString(",") + "}"
    ) ++ conn.map(c => s""""${PageWire.ConnSignal}":"$c"""")
    val stream = Uri.unsafeFromString(s"/sse/dashboard/$slug/patch")
    val uri =
      if (signals.isEmpty) stream
      else stream.withQueryParam("datastar", signals.mkString("{", ",", "}"))
    app
      .run(Request[IO](Method.GET, uri))
      .flatMap(
        _.body
          .through(fs2.text.utf8.decode)
          .scan("")(_ + _)
          .takeThrough(seen =>
            !seen.contains(PageWire.ReloadHashSignal) &&
              !seen.contains(PageWire.ReloadSignal)
          )
          .compile
          .lastOrError
      )
      .timeout(60.seconds)
  }

  private[runtime] def poll[A](read: IO[A])(done: A => Boolean): IO[A] = {
    def loop: IO[A] =
      read.flatMap(a => if (done(a)) IO.pure(a) else IO.sleep(1.millis) *> loop)
    loop.timeout(60.seconds)
  }

  /** Returns once `count` has stood still for a while. */
  private[runtime] def quiet(count: IO[Int]): IO[Unit] =
    fs2.Stream
      .repeatEval(count <* IO.sleep(25.millis))
      .drop(6)
      // Four equal readings, not two: a batch's events can arrive more than a
      // sample apart under load, and two samples returned mid-batch in CI.
      .sliding(4)
      .find(w => w.toList.distinct.sizeIs == 1)
      .compile
      .drain

  private val StreamUrlMarker: String = """data-init="@get\('"""

  final class LiveClient(seen: Ref[IO, Vector[ServerSentEvent]]) {

    def drain: IO[List[ServerSentEvent]] =
      seen.getAndSet(Vector.empty).map(_.toList)

    /** Quiet alone cannot tell "nothing was produced" from "nothing has arrived
      * yet", so it follows [[TestDashboard.change]]'s server-side proof that
      * every session pulled the frame. A pull that owes a client nothing sends
      * nothing, not even a cursor, so waiting for one would hang on exactly the
      * clients this checks are left alone.
      */
    def arrived: IO[Unit] = quiet(seen.get.map(_.size))
  }
}
