package fh.view.runtime.http

import api.homeassistant.HomeAssistantApi
import cats.effect.{IO, Resource}
import cats.effect.kernel.Ref
import cats.effect.std.{Mutex, Supervisor}
import cats.syntax.all.*
import fh.view.runtime.homeassistant.{HaFeed, ServiceCalls, StateStore}
import fh.view.runtime.render.{Datastar, Renderer, SseFrame}
import fh.view.runtime.session.{
  LiveSite,
  LiveSlug,
  Navigated,
  Navigation,
  Outlet,
  PageStream,
  Painter,
  RendererState,
  Session,
  SessionSteps,
  Sessions,
  Snapshots,
  Tenure
}
import fh.view.telemetry.{Logging, Meters}
import fh.view.build.{DumpRefresh, Minifier, SystemPkl}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.history.{ChartRenderer, History, SeriesSource}
import fh.view.fetch.FetchResolver
import fh.view.model.{CallId, ChromeColors, SignalId, Step}
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.{Decoder, Json}
import org.http4s.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

/** HTTP surface for the dashboards. Nothing is pushed: a state change is logged
  * once, in the store, each dashboard's step rings the sessions it may owe
  * ([[Snapshots]]), and each connection pulls what it is owed
  * ([[SessionSteps]]), rendered against its own holds and selections (ADR
  * 0012). Going to another dashboard swaps the session the page's stream serves
  * ([[swap]]), or is a page load of `/d/:slug` where it cannot (ADR 0002).
  *
  * This class holds the streams and puts the rest together: the document
  * ([[Pages]]), what a page posts ([[PageActions]]), and the admin and package
  * routes.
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
    assets: AssetCache = AssetCache.empty,
    // The heartbeat beats only while this is true, so the disconnect banner
    // also shows an upstream freeze, not only a browser-side drop.
    healthy: Signal[IO, Boolean] = Signal.constant(true),
    systemPkl: SystemPkl = SystemPkl.empty,
    dumpRefresh: Option[IO[DumpRefresh.Result]] = None,
    windows: Server.SessionWindows = Server.SessionWindows.default,
    tracer: Tracer[IO] = Tracer.noop,
    loggerFactory: LoggerFactory[IO] = Logging.console,
    meters: Meters = Meters.noop,
    fetches: Option[FetchResolver] = None,
    minifier: Minifier = Minifier.none
) {

  private val logger = loggerFactory.getLoggerFromClass(classOf[Server])

  private val snapshots =
    Snapshots(stateStore, site, sessions, fetches, logger)
  private val steps =
    SessionSteps(stateStore, site, snapshots, assets, healthy, logger)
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
  private val pages = Pages(
    site,
    sessions,
    snapshots,
    steps,
    supervisor,
    assets,
    healthy,
    windows,
    tracer,
    meters,
    logger
  )
  private val admin =
    AdminRoutes(gate, site, snapshots, dumpRefresh, minifier)

  val routes: HttpRoutes[IO] =
    pageRoutes <+> SystemPklRoutes(gate, systemPkl).routes <+> admin.routes

  private def pageRoutes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    // Resolved per request: the entrypoint can rename or drop the default.
    case req @ GET -> Root =>
      gate.handleRequirement(
        req,
        Requirement.FromDashboard(None),
        AuthGate.orLogIn(req)
      )(
        site.defaultSlug.flatMap(pages.pageResponse(_, req))
      )
    case req @ GET -> Root / "d" / slug =>
      gate.handleRequirement(
        req,
        Requirement.FromDashboard(Some(slug)),
        AuthGate.orLogIn(req)
      )(
        pages.pageResponse(slug, req)
      )

    // Ungated, like everything the shell needs: it paints before anyone can
    // be logged in.
    case GET -> Root / "assets" / name =>
      assets.serve(name)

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

    // The unknown-slug 404 is decided inside the stream ([[sseStream]]). The
    // session `conn` names decides the dashboard: a stream that swapped sessions retries
    // at the URL it was opened with.
    case req @ GET -> Root / "sse" / "dashboard" / path / "patch" =>
      slugOf(req, path).flatMap(slug =>
        gate.handleStream(
          req,
          Some(slug),
          (status, message) =>
            refusedStream(req)(AuthGate.saySo(status, message))
        )(sseStream(slug, req, _))
      )

    case req @ GET -> Root / "sse" / "dashboard" / slug / "recover" =>
      gate.handleStream(req, Some(slug))(recoverStream(slug, _))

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

    // The query string is the page's, which Back or Forward just moved. The
    // dashboard is the session's; the form naming one is what pages rendered
    // before it was dropped still post.
    case req @ POST -> Root / "sse" / "navigate" => navigate(req)
    case req @ POST -> Root / "sse" / "history"  =>
      taps.withSession(req)((session, renderer) =>
        steps.fromHistory(
          session,
          renderer,
          PageWire.varChoicesOf(req),
          PageWire.backOf(req)
        )
      )

    case req @ POST -> Root / "sse" / "history" / path =>
      taps.withSession(req, Some(path))((session, renderer) =>
        steps.fromHistory(
          session,
          renderer,
          PageWire.varChoicesOf(req),
          PageWire.backOf(req)
        )
      )
  }

  /** Test seam: a doorbell pull with no stream waiting on one. */
  private[runtime] def pull(
      live: LiveSlug,
      session: Session
  ): IO[List[SseFrame]] = steps.pull(live, session)

  /** Test seam: a slug's renderer, cache and doorbell. */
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

  /** The stream's dashboard: its session's, else the one at the page's path (a
    * session this process forgot, on a page that navigated), else its URL's.
    */
  private def slugOf(req: Request[IO], path: String): IO[String] =
    PageWire
      .connOf(req)
      .flatTraverse(sessions.get)
      .flatMap {
        case Some(session) => IO.pure(session.slug)
        case None          =>
          PageWire
            .signalsOf(req)
            .flatMap(_.get[String](PageWire.PathSignal).toOption)
            .flatTraverse(slugAt)
            .map(_.getOrElse(path))
      }

  /** The dashboard a page path names: `d/<slug>`, or `` for the default. */
  private def slugAt(path: String): IO[Option[String]] =
    if (path.isEmpty) site.defaultSlug.map(Some(_))
    else
      IO.pure(
        Option(path.stripPrefix("d/"))
          .filter(s => path.startsWith("d/") && s.nonEmpty && !s.contains('/'))
      )

  /** A navigate intent's POST, `{conn, path, query, back}`: NoContent once its
    * stream carries the target, which the stream then paints; anything else
    * tells the page to load the target instead.
    */
  private def navigate(req: Request[IO]): IO[Response[IO]] =
    req.bodyText.compile.string.flatMap { body =>
      val c = io.circe.parser.parse(body).toOption.map(_.hcursor)
      def field[A: io.circe.Decoder](k: String) =
        c.flatMap(_.get[A](k).toOption)
      (field[String](PageWire.ConnSignal.toString), field[String]("path")) match
        case (Some(conn), Some(path)) =>
          slugAt(path).flatMap {
            case None       => Conflict()
            case Some(slug) =>
              swap(
                conn,
                Navigation(
                  slug,
                  path,
                  field[String]("query").getOrElse(""),
                  push = !field[Boolean]("back").getOrElse(false)
                )
              ).flatMap(_.fold(Conflict())(_ => NoContent()))
          }
        case _ => Conflict()
    }

  /** Drop a session a later document in the same tab superseded, unless a
    * stream still holds it. Deregistered by reference, so a `conn` a later
    * document reuses is never unrouted.
    */
  private def retire(conn: String): IO[Unit] =
    sessions.get(conn).flatMap {
      case None    => IO.unit
      case Some(s) =>
        s.supersede.flatMap(IO.whenA(_)(sessions.deregisterIf(conn, s)))
    }

  /** The page's stream: [[SessionSteps.opening]], then what the session it
    * carries pulls off the doorbell ([[SessionSteps.pull]]), reload repaints,
    * HA health and a keepalive comment. All but health and the comment are
    * session steps, delivered through one [[Outlet]] in the order they ran:
    * frames returned to separate branches of a merge reach the client in
    * whichever order the merge takes them. What is the session's is read from
    * the [[PageStream]], so [[swap]] can hand the stream to another session.
    */
  private def sseStream(
      slug: String,
      req: Request[IO],
      allowed: Stream[IO, Boolean]
  ): IO[Response[IO]] =
    for {
      // `None`: a bookmarked SSE URL; every document names its own.
      named = PageWire.connOf(req)
      conn <- named.fold(IO.randomUUID.map(_.toString))(IO.pure)
      // A reload mints a fresh `conn`, so without this the replaced session
      // lingers a whole window, its values kept in every decision cache.
      _ <- PageWire.prevConnOf(req).filterNot(_ == conn).traverse_(retire)
      adopted <- adoptOrMint(slug, conn)
      (session, epoch) = adopted
      liveOpt <- site.liveFor(slug)
      rendererOpt <- liveOpt
        .traverse(_.renderer.get)
        .map(_.flatMap(_.rendererOf))
      _ <- PageWire
        .cursorAnomaly(req)
        .traverse_(w => logger.warn(w))
      outlet <- Outlet.create
      // The body is pulled after this `for` returns (#75).
      parentSpan <- tracer.currentSpanContext
      // The 404 is decided on this stream's own lookup: a second, route-side
      // read could disagree (slug removed in between) and answer a 200 empty
      // SSE. Nothing is registered yet — that is bracketed to `stream`.
      resp <- liveOpt match
        case None    => NotFound().map(refusedStream(req))
        case Some(l) =>
          (
            SignallingRef[IO].of(
              Server.Serving(conn, session, epoch, l, allowed)
            ),
            Mutex[IO]
          ).mapN(PageStream(req, outlet, _, _)).flatMap { pageStream =>
            val opened = (Stream.exec(
              session.attach(outlet) *> tracer.childOrContinue(parentSpan)(
                tracer
                  .span("dashboard.stream.open", Attribute("fh.slug", slug))
                  .use(span =>
                    session
                      .run(steps.opening(slug, l, session, req, rendererOpt))
                      .flatMap(opened => span.addAttributes(opened.attributes))
                  )
              )
            ) ++
              outlet.frames
                .concurrently(
                  pageStream.serving.discrete.switchMap(c =>
                    Server.paced(c.live.doorbell.discrete.changes, windows.gap)(
                      steps.pull(c.live, c.session),
                      outlet.drained
                    )
                  )
                )
                .merge(
                  pageStream.serving.discrete
                    .switchMap(c => haDownOf(c.session))
                )
                .merge(keepAliveComments))
              // Reaped under it (a shutdown, a test's reap): the tenure ends
              // the stream as well, whichever is seen first.
              .handleErrorWith(e =>
                if (Session.isEnded(e)) Stream.empty
                else Stream.raiseError[IO](e)
              )

            // Bracketed to the stream, not done in the handler: a handler that
            // registers and never reaches a body (it raised, or ember dropped
            // the response) would leak the session into the registry.
            //
            // Release hands what the stream carries at its end to the linger
            // ([[Session.release]]), and only while this stream still owns it:
            // a displaced stream releases after its successor took over.
            //
            // Under the swap lock: read mid-swap, `serving` still named the
            // session left, and the one swapped to stayed held with no stream.
            val stream = Stream.bracket(
              sessions.register(conn, session) *> sessions
                .bindStream(conn, pageStream)
            )(_ =>
              pageStream.swapping.lock.surround(pageStream.serving.get.flatMap {
                c =>
                  sessions.unbindStream(c.conn, pageStream) *>
                    c.session.detach(outlet) *>
                    c.session
                      .release(c.epoch)
                      .flatMap(
                        _.traverse_(
                          sessions
                            .reapAfter(
                              supervisor,
                              c.conn,
                              c.session,
                              _,
                              windows.linger
                            )
                        )
                      )
              })
              // Only when this stream minted it; a document already knows its own.
            ) >> (Stream.emits(
              Option
                .when(named.isEmpty)(connPatch(conn))
                .toList
            ) ++ opened)

            Ok(
              Server
                .untilRevoked(
                  pageStream.serving.discrete
                    .switchMap(c => c.allowed.merge(ruleMoved(c.live)))
                )(stream)
                // A second stream for one session displaces the first: two
                // sharing one position would each skip what the other was sent.
                // Asked of the session served NOW: a swap retires the one it
                // leaves after it is no longer served.
                //
                // OUTSIDE `untilRevoked`: fs2 interruption is scoped, so
                // interrupting a branch of that merge ends the branch without
                // the merge completing (the revocation branch is
                // `Stream.never`), and the body never ends.
                .interruptWhen(
                  pageStream.serving.discrete.switchMap(c =>
                    c.session.tenure.discrete.evalMap(t =>
                      pageStream.serving.get.map(now =>
                        (now.session eq c.session) && t != Tenure.Held(c.epoch)
                      )
                    )
                  )
                )
            )
          }
    } yield resp

  /** Health, only when it differs from what this session's page was told:
    * health can move between the render and the connect, and the next
    * transition may be hours away.
    */
  private def haDownOf(session: Session): Stream[IO, SseFrame] =
    healthy.discrete.changes.evalMapFilter { h =>
      val down = !h
      session.haDown.modify {
        case Some(`down`) => (Some(down), None)
        case _            =>
          (
            Some(down),
            Some(
              Datastar.patchSignals(
                Map(PageWire.HaDownSignal -> Json.fromBoolean(down))
              )
            )
          )
      }
    }

  private def connPatch(conn: String): SseFrame =
    Datastar.patchSignals(Map(PageWire.ConnSignal -> Json.fromString(conn)))

  /** The page stream serving `conn` swaps its session for a new one on
    * `to.slug`, whose opening is sent on that same stream; the session it
    * leaves sends nothing more and is dropped. The new `conn` is sent first, so
    * a retry from here on adopts the new session. `None` when no stream serves
    * `conn`, the dashboard is not served, the page may not open it, or its
    * head's unpatchable part is not the page's: the page loads it instead.
    */
  private[runtime] def swap(
      conn: String,
      to: Navigation
  ): IO[Option[String]] =
    sessions.streamOf(conn).flatMap {
      case None             => IO.none
      case Some(pageStream) =>
        pageStream.swapping.lock.surround(
          // Asked again under the lock: a stream that ended, or swapped away
          // from `conn`, while this waited is not one to swap.
          sessions.streamOf(conn).flatMap {
            case Some(s) if s eq pageStream =>
              (
                pageStream.serving.get.flatMap(_.live.renderer.get),
                site.liveFor(to.slug),
                gate.streamAccess(pageStream.request, Some(to.slug))
              ).flatMapN {
                case (from, Some(l), Right(allowed)) =>
                  l.renderer.get.flatMap(target =>
                    (from.rendererOf, target.rendererOf) match
                      case (Some(f), Some(t)) if f.reloadHash == t.reloadHash =>
                        swappedTo(pageStream, to, l, allowed, f, t).map(Some(_))
                      case _ => IO.none
                  )
                case _ => IO.none
              }
            case _ => IO.none
          }
        )
    }

  private def swappedTo(
      pageStream: PageStream,
      to: Navigation,
      l: LiveSlug,
      allowed: Stream[IO, Boolean],
      from: Renderer,
      target: Renderer
  ): IO[String] =
    for {
      was <- pageStream.serving.get
      next <- IO.randomUUID.map(_.toString)
      session <- Session.create(to.slug, supervisor, logger)
      _ <- session.adopt
      _ <- sessions.register(next, session)
      // Detached, then a step queued behind it: once that returns, nothing the
      // old session ran before reaches the outlet after the new one's opening.
      _ <- was.session.detach(pageStream.outlet)
      _ <- was.session.update(identity).recover {
        case e if Session.isEnded(e) => ()
      }
      // The head the page has, if it is `from`'s: an edit's repaint still
      // queued behind the detach never reached it.
      painted <- was.session.state.map(_.painter)
      leaving = painted match
        case Painter.By(stamp, _) if stamp.patchHash == from.patchHash =>
          Some(from)
        case _ => None
      _ <- pageStream.outlet.put(
        Vector(connPatch(next), Datastar.script(to.leaveCall))
      )
      _ <- session.attach(pageStream.outlet)
      // Where a page load would open its variables, before the URL's choices.
      snap <- snapshots.snapshot(l, target)
      _ <- session.update(
        _.copy(initialValues = target.initialValuesFor(snap.states))
      )
      nav <- site.navOf(target)
      // The page's cursor and choices are the dashboard it leaves, so the
      // request carries only the query it opens at, and the opening repaints.
      _ <- session.run(
        steps.opening(
          to.slug,
          l,
          session,
          to.openingRequest,
          Some(target),
          Some(Navigated(leaving, to, next, nav))
        )
      )
      _ <- pageStream.serving.set(Server.Serving(next, session, 1, l, allowed))
      _ <- sessions.bindStream(next, pageStream) *> sessions.unbindStream(
        was.conn,
        pageStream
      )
      _ <- was.session
        .release(was.epoch)
        .flatMap(_.traverse(was.session.relinquish))
        .flatMap(gone =>
          IO.whenA(gone.contains(true))(
            sessions.deregisterIf(was.conn, was.session)
          )
        )
    } yield next

  /** The error page's stream ([[PageShell.errorPage]]): renderer transitions as
    * reloads, and nothing else — no session, cursor or holds. The one slug
    * lookup is here for the same reason as in [[sseStream]]. The slug leaving
    * the site reloads too: a boot whose site would not evaluate serves only the
    * placeholder, which the repair removes rather than recovers.
    */
  private def recoverStream(
      slug: String,
      allowed: Stream[IO, Boolean]
  ): IO[Response[IO]] =
    site.liveFor(slug).flatMap {
      case None       => NotFound()
      case Some(live) =>
        val left = gone(live).as(PageWire.reloadPatch)
        Ok(
          Server.untilRevoked(allowed)(
            recoverTransitions(live).merge(left).merge(keepAliveComments)
          )
        )
    }

  private def gone(live: LiveSlug): Stream[IO, Unit] =
    site.changes.find(!_.values.exists(_ eq live)).void

  /** False once an open page has to pass the gate again: its dashboard is gone,
    * or admits others than when it opened.
    */
  private def ruleMoved(live: LiveSlug): Stream[IO, Boolean] =
    gone(live)
      .merge(
        live.renderer.discrete
          .map(_.rendererOf.map(_.access))
          .unNone
          .filterWithPrevious(_ != _)
          .drop(1)
          .void
      )
      .as(false)

  /** A page (it names its `conn`) whose stream is refused is told to reload,
    * since the bundle would retry the refusal for days ([[PageWire.SseRetry]]).
    * The page's own GET meets the same gate and holds no stream when refused,
    * so this cannot loop.
    */
  private def refusedStream(
      req: Request[IO]
  )(refusal: Response[IO]): Response[IO] =
    if (PageWire.connOf(req).isEmpty) refusal
    else
      Response[IO](Status.Ok).withEntity(
        Stream.emit(PageWire.reloadPatch).covary[IO]
      )

  /** Reload on every change except an unchanged `Failed`, which the page
    * already shows (a reload would loop). The first element is the connection
    * marker: a comment under `Failed`, or a reload if the fix landed between
    * the page's render and this connect.
    */
  private def recoverTransitions(
      live: LiveSlug
  ): Stream[IO, SseFrame] =
    live.renderer.discrete.zipWithPrevious.map {
      case (None, st) =>
        Some(
          if (st.rendererOf.isDefined) PageWire.reloadPatch
          else Server.recoverOpenMarker
        )
      case (prev, st) =>
        Option.unless(unchangedFailed(prev, st))(PageWire.reloadPatch)
    }.unNone

  private def unchangedFailed(
      prev: Option[RendererState],
      current: RendererState
  ): Boolean =
    (prev, current) match
      case (
            Some(RendererState.Failed(m1)),
            RendererState.Failed(m2)
          ) =>
        m1 == m2
      case _ => false

  private val keepAliveComments: Stream[IO, SseFrame] =
    Stream.awakeEvery[IO](Server.KeepAliveInterval).as(Server.keepAliveComment)

  /** Adopt `conn`'s session, or mint one under the same id: it painted nothing,
    * so its opening repaints (bytes, never staleness). The reaper may win the
    * race with the adopt for the same reason.
    */
  private def adoptOrMint(slug: String, conn: String): IO[(Session, Int)] =
    sessions
      .get(conn)
      .map(_.filter(_.slug == slug))
      .flatMap(_.flatTraverse(s => s.adopt.map(_.map(s -> _))))
      .flatMap {
        case Some(adopted) => IO.pure(adopted)
        // A session minted by its own stream is Held(1) from birth.
        case None =>
          Session
            .create(slug, supervisor, logger)
            .flatTap(_.adopt)
            .flatTap(reapUnregistered(conn, _))
            .map(_ -> 1)
      }

  /** A stream registers the session it minted only once its body runs. One that
    * never does (the slug is not served, or the response was dropped first)
    * would stay `Held(1)` with nothing to reap it, its owner kept on the
    * supervisor until shutdown.
    */
  private def reapUnregistered(conn: String, session: Session): IO[Unit] =
    supervisor
      .supervise(
        IO.sleep(windows.adoption) *>
          sessions
            .get(conn)
            .flatMap(current =>
              IO.unlessA(current.exists(_ eq session))(
                session.tenure.update {
                  case Tenure.Held(1) => Tenure.Reaped
                  case t              => t
                }
              )
            )
      )
      .void

  /** The theme of whatever `/` serves now; `None` falls back to the committed
    * colours ([[PwaAssets.manifest]]).
    */
  private def chromeColors: IO[Option[ChromeColors]] =
    site.defaultSlug
      .flatMap(site.liveFor)
      .flatMap(_.flatTraverse(_.renderer.get.map {
        case RendererState.Ready(r)  => r.chromeColors
        case RendererState.Failed(_) => None
      }))
}

object Server {

  /** What a page's stream serves now, all of it swapped together: the session,
    * the epoch it holds it at, its dashboard, and the page's access to that
    * dashboard.
    */
  private[runtime] final case class Serving(
      conn: String,
      session: Session,
      epoch: Int,
      live: LiveSlug,
      allowed: Stream[IO, Boolean]
  )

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
      fetches: Option[FetchResolver],
      minifier: Minifier = Minifier.none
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
        minifier
      )
      _ <- server.dashboardSteps.compile.drain.background
      // Beside the ticks, so one slow answer holds up no other key's.
      _ <- fetches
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
      chart: Resource[IO, IO[ChartRenderer]],
      minifier: Minifier,
      historyClock: IO[java.time.Instant]
  ): Resource[IO, Server] =
    historyFetches(feed.api, chart, loggerFactory, historyClock)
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
          minifier = minifier
        )
      )

  private def historyFetches(
      api: HomeAssistantApi[IO],
      charts: Resource[IO, IO[ChartRenderer]],
      loggerFactory: LoggerFactory[IO],
      clock: IO[java.time.Instant]
  ): Resource[IO, FetchResolver] =
    for {
      chart <- charts
      log = loggerFactory.getLoggerFromName("fh.view.history")
      history <- History
        .create(
          SeriesSource.fromApi(api),
          onFailure = (k, e) =>
            log.warn(e)(
              s"history of ${k.entityId} over ${k.window.key} could not " +
                "be fetched; its charts show their error until a retry"
            ),
          now = clock
        )
        .toResource
      resolver <- FetchResolver
        .create(
          history,
          chart.map(_.render),
          onFailure = (k, e) =>
            log.warn(e)(
              s"${Step.key(k.stage)} of ${k.question._2} failed; " +
                "it shows its error until a retry"
            )
        )
        .toResource
    } yield resolver

  /** On every page and stream. An nginx in front that gzips (`DOCS.md`, "Behind
    * your own nginx") otherwise holds a page's head until the whole page is in,
    * and a stream's events until its buffer fills: 2.5 s for five small ones.
    */
  private[runtime] val Unbuffered: Header.Raw =
    Header.Raw(CIString("X-Accel-Buffering"), "no")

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

  /** A comment, so Datastar never sees it; the first element a test can await
    * to know the stream subscribed.
    */
  private[runtime] val recoverOpenMarker: SseFrame =
    SseFrame.comment("recover-open")

  /** End the stream when its dashboard's rule stops holding, with a reload last
    * (issue #89): a frozen page would go on showing the house to someone signed
    * out. A merge, not `interruptWhen`, so the reload is delivered before the
    * close.
    *
    * '''Interrupt what this returns, never `events`''': fs2 interruption is
    * scoped, the merge never learns the branch ended, and against
    * [[fh.view.auth.AuthGate]]'s `Stream.never` the body never ends.
    */
  private[runtime] def untilRevoked(allowed: Stream[IO, Boolean])(
      events: Stream[IO, SseFrame]
  ): Stream[IO, SseFrame] =
    events.mergeHaltBoth(allowed.find(!_).as(PageWire.reloadPatch))

  /** Ingress (nginx) and remote hops close a connection quiet for a minute, and
    * a reconnect costs 30-60x the ~15-byte comment. A comment never reaches
    * Datastar. Sent to LAN connections too (TODO2.md).
    */
  val KeepAliveInterval: FiniteDuration = 25.seconds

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
    * doorbell pull ([[paced]]). Off until a value is chosen from measurement.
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

  /** A session's doorbell pulls: one per ring, waiting for the client to take
    * what the last one sent (`drained`), then `gap` after one that sent
    * something, so whatever rings in between folds into the next pull. A
    * variable change runs outside it, unpaced, and takes what waits with it.
    */
  private[runtime] def paced(
      rings: Stream[IO, ?],
      gap: FiniteDuration
  )(pull: IO[List[SseFrame]], drained: IO[Unit]): Stream[IO, Nothing] =
    rings
      .evalMap(_ =>
        pull.flatMap(sent =>
          drained *> IO.whenA(sent.nonEmpty && gap > Duration.Zero)(
            IO.sleep(gap)
          )
        )
      )
      .drain

  private[runtime] val keepAliveComment: SseFrame =
    SseFrame.comment("keepalive")
}
