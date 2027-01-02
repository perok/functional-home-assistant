package fh.view.runtime.http

import api.homeassistant.HomeAssistantApi
import cats.effect.{IO, Resource}
import cats.effect.kernel.Ref
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.homeassistant.{HaFeed, ServiceCalls, StateStore}
import fh.view.runtime.render.SseFrame
import fh.view.runtime.session.{
  LivePage,
  LiveSite,
  LiveSlug,
  Navigation,
  PageWire,
  RendererState,
  Session,
  SessionSteps,
  Sessions,
  Snapshots,
  Tenure
}
import fh.view.telemetry.Meters
import fh.view.build.{DumpRefresh, Minifier, SystemPkl}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.fetch.{Provider, Providers}
import fh.view.model.{Access, CallId, ChromeColors, PagePath, Shown}
import fs2.Stream
import fs2.concurrent.Signal
import org.http4s.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

/** HTTP surface for the dashboards. Nothing is pushed: a state change is logged
  * once, in the store, each dashboard's step rings the sessions it may owe
  * ([[Snapshots]]), and each connection pulls what it is owed
  * ([[SessionSteps]]), rendered against its own holds and selections (ADR
  * 0012). Going to another page is a step of this one's session
  * ([[PageStreams.swap]]), or a load of its path under `/d/` where it cannot be
  * (ADR 0002).
  *
  * This class puts them together: the document ([[Pages]]), the stream it holds
  * ([[PageStreams]]), what it posts ([[PageActions]]), and the admin and
  * package routes.
  */
class Server(
    // Writing is all the server does to HA directly; it reads through the
    // store.
    actions: ServiceCalls,
    stateStore: StateStore,
    site: LiveSite,
    sessions: Sessions,
    gate: AuthGate,
    supervisor: Supervisor[IO],
    assets: AssetCache,
    // The heartbeat beats only while this is true, so the disconnect banner
    // also shows an upstream freeze, not only a browser-side drop.
    healthy: Signal[IO, Boolean],
    systemPkl: SystemPkl,
    dumpRefresh: Option[IO[DumpRefresh.Result]],
    windows: Server.SessionWindows,
    tracer: Tracer[IO],
    loggerFactory: LoggerFactory[IO],
    meters: Meters,
    fetches: Option[Providers],
    minifier: Minifier,
    // What its site goes by, where that is not the workspace's ([[beside]]).
    besideAs: Option[String] = None,
    // What each session has an instance of; one of a site beside has none.
    providers: List[Provider.Placed] = Nil
) {

  private val logger = loggerFactory.getLoggerFromClass(classOf[Server])

  private val snapshots =
    Snapshots(
      stateStore,
      site,
      sessions,
      fetches,
      besideAs.fold("")(_ + "/"),
      logger
    )
  private val steps =
    SessionSteps(
      stateStore,
      site,
      snapshots,
      assets.rewrite,
      healthy,
      logger
    )
  private val taps =
    PageActions(
      actions,
      gate,
      site,
      sessions,
      snapshots,
      steps,
      supervisor,
      windows,
      logger
    )
  private val own =
    SessionFetches(
      fetches,
      providers,
      sessions,
      snapshots,
      taps.rolled,
      windows.linger,
      supervisor
    )
  private val streams =
    PageStreams(
      site,
      sessions,
      steps,
      gate,
      supervisor,
      healthy,
      windows,
      own.of,
      tracer,
      logger
    )
  private val pages = Pages(
    site,
    sessions,
    snapshots,
    steps,
    supervisor,
    assets,
    healthy,
    windows,
    own.of,
    tracer,
    meters,
    logger
  )
  private val admin =
    AdminRoutes(
      gate,
      site,
      snapshots,
      dumpRefresh,
      minifier,
      providers.map(_.provider),
      supervisor,
      windows.answer,
      logger
    )

  val routes: HttpRoutes[IO] =
    pageRoutes <+> SystemPklRoutes(gate, systemPkl).routes <+> admin.routes

  private def pageRoutes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    // Resolved per request: the entrypoint can rename or drop the default.
    case req @ GET -> Root                       => page(PagePath.default, req)
    case req @ GET -> "d" /: Server.PathIn(path) => page(path, req)

    // Ungated, like everything the shell needs: it paints before anyone can
    // be logged in.
    case GET -> Root / "assets" / name =>
      site
        .file(name)
        .flatMap(_.fold(assets.serve(name))(AssetCache.immutable(name, _)))

    case GET -> Root / "manifest.webmanifest" =>
      chromeColors.flatMap(PwaAssets.manifest)
    case GET -> Root / "sw.js" =>
      PwaAssets.serve("sw.js")
    case GET -> Root / "icon-192.png" =>
      PwaAssets.serve("icon-192.png")
    case GET -> Root / "icon-512.png" =>
      PwaAssets.serve("icon-512.png")

    // Only content-hashed names the manifest lists, so no path sanitising is
    // needed and `immutable` is safe.
    case req @ GET -> Root / "web" / file if FrontendAssets.serves(file) =>
      StaticFile
        .fromResource(s"/web/$file", Some(req))
        .map(
          _.putHeaders(
            Header.Raw(
              CIString("Cache-Control"),
              "public, max-age=31536000, immutable"
            )
          )
        )
        .getOrElseF(NotFound())

    case req @ GET -> Root / "sse" / "dashboard" / slug / "recover" =>
      gate.handleStream(req, Shown.Island(slug))(streams.recoverStream(slug, _))

    // The 404 of a path naming nothing is decided inside the stream
    // ([[PageStreams.sseStream]]). The page says which it is at: one that navigated retries
    // at the URL its stream was opened with.
    case req @ GET -> "sse" /: "dashboard" /: Server.PatchOf(opened) =>
      val path = streams.pathOf(req).getOrElse(opened)
      gate.handleStream(
        req,
        Shown.Page(path),
        (status, message) =>
          streams.refusedStream(req)(AuthGate.saySo(status, message))
      )(streams.sseStream(path, req, _))

    // `domain` is the service's, not always the target's
    // (`homeassistant.toggle` on a `light`). `kind` is `entity`, `area` or
    // `floor`; HA expands the last two (issue #389).
    case req @ POST -> Root / "sse" / "call" / slug / id =>
      req.bodyText.compile.string.flatMap(body =>
        PageActions.callBody(body) match {
          case Right(b)  => taps.tapCall(req, slug, CallId.parse(id), b)
          case Left(why) => taps.actionRefused(req, why)
        }
      )

    // The query string is the page's, which Back or Forward just moved.
    case req @ POST -> Root / "sse" / "navigate" => streams.navigate(req)
    case req @ POST -> Root / "sse" / "history"  =>
      taps.withSession(req, PageWire.pathOfPost(req).flatMap(PagePath.of))(
        (_, renderer, part, outer) =>
          steps.fromHistory(
            renderer,
            PageWire.varChoicesOf(req),
            PageWire.backOf(req)
          )(part, outer)
      )
  }

  private def page(path: PagePath, req: Request[IO]): IO[Response[IO]] =
    gate.handleRequirement(
      req,
      Requirement.FromSite(Shown.Page(path)),
      AuthGate.orLogIn(req)
    )(gate.of(req).flatMap(pages.pageResponse(path, _, req)))

  /** Test seam: a page taken to another path ([[PageStreams.swap]]). */
  private[runtime] def swap(conn: String, to: Navigation): IO[Boolean] =
    streams.swap(conn, to)

  /** Whether a page of this server's goes by `conn`. */
  private[runtime] def has(conn: String): IO[Boolean] =
    sessions.get(conn).map(_.isDefined)

  /** The pages open now: one whose stream has ended is not. */
  private[runtime] def openPages: IO[Set[PagePath]] =
    sessions.all.flatMap(
      _.values.toList
        .traverseFilter(s =>
          (s.tenure.get, s.state).mapN {
            case (Tenure.Fresh | Tenure.Held(_), state) => Some(state.path)
            case _                                      => None
          }
        )
        .map(_.toSet)
    )

  /** A server of another site, for admins alone: pages and sessions of its own,
    * over the same home.
    */
  def beside(
      name: String,
      other: LiveSite,
      providers: List[Provider.Placed] = Nil
  ): Resource[IO, Server] =
    Sessions.create.toResource.flatMap(own =>
      Server.withSite(
        actions,
        stateStore,
        other,
        own,
        gate.only(Access.Admin),
        assets,
        healthy,
        SystemPkl.empty,
        None,
        windows,
        tracer,
        loggerFactory,
        Meters.noop,
        fetches,
        minifier,
        besideAs = Some(name),
        providers = providers
      )
    )

  /** Test seam: a doorbell pull with no stream waiting on one. */
  private[runtime] def pull(session: Session): IO[List[SseFrame]] =
    session.state.flatMap(s =>
      s.slugs
        .traverse(liveSlug)
        .flatMap(parts => steps.pull(LivePage(s.path, parts), session))
    )

  /** Test seam: a slug's renderer and doorbell. */
  private[runtime] def liveSlug(slug: String): IO[LiveSlug] =
    site.liveFor(slug).map(_.getOrElse(sys.error(s"no live slug '$slug'")))

  /** Test seam: reap every connection, so a smoke test reaches a real reconnect
    * without waiting out [[Server.LingerWindow]]. Answers how many.
    */
  private[runtime] def forgetSessions: IO[Int] =
    sessions.all.flatMap { live =>
      live.toList
        .traverse { case (conn, session) =>
          session.tenure.set(Tenure.Reaped) *>
            sessions.deregisterIf(conn, session)
        }
        .as(live.size)
    }

  /** The one place a dashboard's step starts or stops: one per registered slug,
    * reconciled against the live registry.
    */
  def dashboardSteps: Stream[IO, Nothing] =
    Stream
      .eval(Ref[IO].of(Map.empty[String, IO[Unit]]))
      .flatMap { active =>
        site.changes.evalMap { registered =>
          active.get.flatMap { current =>
            val toAdd =
              registered.toList.filterNot { case (slug, _) =>
                current.contains(slug)
              }
            val toCancel = current.keySet -- registered.keySet
            for {
              added <- toAdd.traverse { case (slug, live) =>
                supervisor
                  .supervise(snapshots.stepFor(slug, live).compile.drain)
                  .map(slug -> _.cancel)
              }
              _ <- toCancel.toList.traverse_(current.getOrElse(_, IO.unit))
              _ <- active.set((current ++ added) -- toCancel)
            } yield ()
          }
        }
      }
      .drain

  /** Test seam: await a session before moving an entity. */
  private[runtime] def connectedSessions: Stream[IO, Int] = sessions.liveStreams

  /** The theme of whatever `/` serves now; `None` falls back to the committed
    * colours ([[PwaAssets.manifest]]).
    */
  private def chromeColors: IO[Option[ChromeColors]] =
    site
      .pageOf(PagePath.default)
      .flatMap(_.flatTraverse(_.inner.renderer.get.map {
        case RendererState.Ready(r)  => r.chromeColors
        case RendererState.Failed(_) => None
      }))
}

object Server {

  /** What a route's rest names, `bedroom` below `upstairs`; nothing where a
    * part of it is empty.
    */
  private object PathIn {
    def unapply(rest: Uri.Path): Option[PagePath] =
      Option(rest.segments.toList.map(_.decoded()))
        .filter(keys => keys.nonEmpty && !keys.contains(""))
        .map(PagePath(_))
  }

  /** The path in a page's stream, before its last segment. */
  private object PatchOf {
    def unapply(rest: Uri.Path): Option[PagePath] =
      Option
        .when(rest.segments.lastOption.exists(_.encoded == "patch"))(
          Uri.Path(rest.segments.dropRight(1))
        )
        .flatMap(PathIn.unapply)
  }

  /** The server with its dashboard steps running: with none, no session is rung
    * and the dashboard silently stops moving. `site` is the caller's, since the
    * reload path writes it.
    */
  private[runtime] def withSite(
      actions: ServiceCalls,
      stateStore: StateStore,
      site: LiveSite,
      sessions: Sessions,
      gate: AuthGate,
      assets: AssetCache,
      healthy: Signal[IO, Boolean],
      systemPkl: SystemPkl,
      dumpRefresh: Option[IO[DumpRefresh.Result]],
      windows: SessionWindows,
      tracer: Tracer[IO],
      loggerFactory: LoggerFactory[IO],
      meters: Meters,
      fetches: Option[Providers],
      minifier: Minifier,
      besideAs: Option[String] = None,
      providers: List[Provider.Placed] = Nil
  ): Resource[IO, Server] =
    for {
      supervisor <- Supervisor[IO]
      server = new Server(
        actions,
        stateStore,
        site,
        sessions,
        gate,
        supervisor,
        assets,
        healthy,
        systemPkl,
        dumpRefresh,
        windows,
        tracer,
        loggerFactory,
        meters,
        fetches,
        minifier,
        besideAs,
        providers
      )
      _ <- server.dashboardSteps.compile.drain.background
      // Beside the ticks, so one slow answer holds up no other key's. A tick is
      // told once, and the store hands it on to the other sites' steps.
      _ <- fetches
        .filter(_ => besideAs.isEmpty)
        .traverse_(
          _.ticks(keys =>
            supervisor.supervise(server.snapshots.rolled(keys)).void
          )
        )
        .background
    } yield server

  /** Api, store and health all from one feed, so no caller can forget to
    * forward [[HaFeed.healthy]] and pin the banner off. [[ServerApp]] and
    * [[TestServer]] both come through here.
    */
  def fromFeed(
      feed: HaFeed,
      site: LiveSite,
      sessions: Sessions,
      gate: AuthGate,
      assets: AssetCache,
      systemPkl: SystemPkl,
      dumpRefresh: Option[IO[DumpRefresh.Result]],
      actions: HomeAssistantApi[IO] => ServiceCalls,
      tracer: Tracer[IO],
      loggerFactory: LoggerFactory[IO],
      meters: Meters,
      windows: SessionWindows,
      minifier: Minifier,
      clock: IO[java.time.Instant],
      providers: List[Provider.Placed]
  ): Resource[IO, Server] =
    SessionFetches
      .shared(providers, loggerFactory, clock)
      .flatMap(fetches =>
        withSite(
          actions(feed.api),
          feed.store,
          site,
          sessions,
          gate,
          assets,
          feed.healthy,
          systemPkl,
          dumpRefresh,
          windows,
          tracer = tracer,
          loggerFactory = loggerFactory,
          meters = meters,
          fetches = Some(fetches),
          minifier = minifier,
          providers = providers
        )
      )

  /** `X-Ingress-Path` as the page's `<base href>`. Attacker-suppliable on the
    * direct port and written into HTML, so anything but a strict safe path is
    * ignored, never escaped-and-trusted.
    */
  def ingressPrefixOf(req: Request[IO]): Option[String] =
    req.headers
      .get(CIString("X-Ingress-Path"))
      .map(_.head.value)
      .filter(IngressPathPattern.matches)

  // No `.` in the class, so no `..`.
  private val IngressPathPattern: scala.util.matching.Regex =
    "^(/[A-Za-z0-9_-]+)+$".r

  /** This server's base URL as the browser reached it: the OAuth `client_id`
    * and `redirect_uri` (issue #89), which HA checks share a host.
    *
    * `Host` is attacker-suppliable, which is acceptable only because the value
    * goes into a redirect back to the origin the request claimed. Never use it
    * to decide identity.
    */
  def baseUriOf(req: Request[IO]): Uri = {
    val scheme =
      req.headers
        .get(CIString("X-Forwarded-Proto"))
        .map(_.head.value)
        .orElse(req.uri.scheme.map(_.value))
        .getOrElse("http")
    val authority = req.headers
      .get(CIString("Host"))
      .map(_.head.value)
      .orElse(req.uri.authority.map(_.renderString))
      .getOrElse("localhost")
    val prefix = ingressPrefixOf(req).getOrElse("")
    Uri.unsafeFromString(s"$scheme://$authority$prefix")
  }

  /** How long a never-adopted session waits for its stream: a parse and a round
    * trip, and shorter than [[LingerWindow]] because an abandoned load (a burst
    * of reloads) is the common case.
    */
  val AdoptionWindow: FiniteDuration = 10.seconds

  /** How long a returning client is told only what moved: a phone waking, a
    * lid, a wifi handover. Too short costs a fatter first patch, and a tap in
    * that window is refused until the stream is back (ADR 0024).
    */
  val LingerWindow: FiniteDuration = 2.minutes

  /** The least time between a pull that sent something and the session's next
    * doorbell pull ([[PageStreams.paced]]). Off until a value is chosen from
    * measurement.
    */
  val SendGap: FiniteDuration = Duration.Zero

  /** How long a press waits for HA. HA bounds no call: a script answers when it
    * has run to its end, so past this the control is released and the call goes
    * on ([[PageActions]]).
    */
  val AnswerWindow: FiniteDuration = 10.seconds

  /** How long a call is listened to for a failure to tell its page. */
  val ListenWindow: FiniteDuration = 5.minutes

  /** A parameter so a suite can watch a reap without waiting out the real
    * windows.
    */
  final case class SessionWindows(
      adoption: FiniteDuration,
      linger: FiniteDuration,
      gap: FiniteDuration,
      answer: FiniteDuration,
      listen: FiniteDuration
  )

  object SessionWindows {
    val default: SessionWindows =
      SessionWindows(
        AdoptionWindow,
        LingerWindow,
        SendGap,
        AnswerWindow,
        ListenWindow
      )
  }

}
