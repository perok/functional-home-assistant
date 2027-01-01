package fh.view.runtime.http

import api.homeassistant.ws.domain.HaUser
import cats.effect.IO
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.render.{Datastar, Send, SseFrame}
import fh.view.runtime.session.{
  LivePage,
  LiveSite,
  LiveSlug,
  Navigation,
  Outlet,
  PageStream,
  PageWire,
  RendererState,
  Serving,
  Session,
  SessionState,
  SessionSteps,
  Sessions,
  Tenure
}
import fh.view.auth.AuthGate
import fh.view.fetch.Providers
import fh.view.model.{Access, PagePath, Shown, SignalId}
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.{Decoder, Json}
import org.http4s.*
import org.http4s.dsl.io.*
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

/** The streams open pages hold: one each, for as long as the page is there, and
  * carried to another path by [[swap]] (ADR 0002). What goes down it is a step
  * of the page's session ([[SessionSteps]]).
  *
  * @param fetchesFor
  *   what answers the session of a `conn` ([[SessionFetches]])
  */
private[runtime] final class PageStreams(
    site: LiveSite,
    sessions: Sessions,
    steps: SessionSteps,
    gate: AuthGate,
    supervisor: Supervisor[IO],
    healthy: Signal[IO, Boolean],
    windows: Server.SessionWindows,
    fetchesFor: String => IO[Option[Providers]],
    tracer: Tracer[IO],
    logger: Logger[IO]
) {

  /** The path the page of a stream says it is at. Not its session's, which is
    * another when a navigation was sent and its first frame never arrived
    * ([[Navigation.pathSignal]]).
    */
  def pathOf(req: Request[IO]): Option[PagePath] =
    PageWire
      .signalsOf(req)
      .flatMap(_.get[String](PageWire.PathSignal).toOption)
      .flatMap(PagePath.of)

  /** A navigate intent's POST, `{conn, path, query, back}`: NoContent once its
    * stream carries the target, which the stream then paints; anything else
    * tells the page to load the target instead.
    */
  def navigate(req: Request[IO]): IO[Response[IO]] =
    req.bodyText.compile.string.flatMap { body =>
      val c = io.circe.parser.parse(body).toOption.map(_.hcursor)
      def field[A: io.circe.Decoder](k: String) =
        c.flatMap(_.get[A](k).toOption)
      (
        field[String](PageWire.ConnSignal.toString),
        field[String]("path").flatMap(PagePath.of)
      ) match
        case (Some(conn), Some(path)) =>
          swap(
            conn,
            Navigation(
              path,
              field[String]("query").getOrElse(""),
              push = !field[Boolean]("back").getOrElse(false)
            )
          ).ifM(NoContent(), Conflict())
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
    * HA health and a keepalive comment. All but the comment are session steps,
    * delivered through one [[Outlet]] in the order they ran: frames returned to
    * separate branches of a merge reach the client in whichever order the merge
    * takes them. What it shows is read from the [[PageStream]], since [[swap]]
    * moves it.
    */
  def sseStream(
      path: PagePath,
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
      pageOpt <- site.pageOf(path)
      // Only for a stream that will run: nothing else gives a session back.
      adopted <- pageOpt.traverse(page =>
        adoptOrMint(page, conn, gate.of(req)).tupleLeft(page)
      )
      _ <- PageWire
        .cursorAnomaly(req)
        .traverse_(w => logger.warn(w))
      outlet <- Outlet.create
      // The body is pulled after this `for` returns (#75).
      parentSpan <- tracer.currentSpanContext
      // The 404 is decided on this stream's own lookup: a second, route-side
      // read could disagree (island removed in between) and answer a 200 empty
      // SSE. Nothing is registered yet — that is bracketed to `stream`.
      resp <- adopted match
        case None => NotFound().map(refusedStream(req))
        case Some((page, (session, epoch))) =>
          SignallingRef[IO]
            .of(Serving(page, allowed))
            .map(PageStream(req, outlet, epoch, _))
            .flatMap { pageStream =>
              val opened = (Stream.exec(
                session.attach(outlet) *> tracer.childOrContinue(parentSpan)(
                  tracer
                    .span(
                      "dashboard.stream.open",
                      Attribute("fh.path", page.path.text)
                    )
                    .use(span =>
                      session
                        .run(steps.opening(page, req))
                        .flatMap(opened =>
                          span.addAttributes(opened.attributes)
                        )
                    )
                )
              ) ++
                outlet.frames
                  .concurrently(
                    pageStream.serving.discrete.switchMap(c =>
                      PageStreams.paced(
                        c.page.parts
                          .map(_.doorbell.discrete.changes)
                          .reduceLeft(_ merge _),
                        windows.gap
                      )(steps.pull(c.page, session), outlet.drained)
                    )
                  )
                  // Whatever it was at the opening is told already.
                  .concurrently(
                    healthy.discrete.changes
                      .evalMap(h => session.run(steps.tellHaDown(!h)))
                  )
                  // It may have changed while no stream was here. Not knowing it
                  // leaves the page as it is.
                  .concurrently(
                    gate
                      .viewers(req)
                      .handleErrorWith(_ => Stream.empty)
                      .evalMap(v => session.run(steps.seenBy(v)))
                  )
                  .merge(heldOf(req))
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
              // Release hands the session to the linger ([[Session.release]]), and
              // only while this stream still owns it: a displaced stream releases
              // after its successor took over.
              val stream = Stream.bracket(
                sessions.register(conn, session) *> sessions
                  .bindStream(conn, pageStream)
              )(_ =>
                sessions.unbindStream(conn, pageStream) *>
                  session.detach(outlet) *>
                  session
                    .release(epoch)
                    .flatMap(
                      _.traverse_(
                        sessions
                          .reapAfter(
                            supervisor,
                            conn,
                            session,
                            _,
                            windows.linger
                          )
                      )
                    )
                // Only when this stream minted it; a document already knows its own.
              ) >> (Stream.emits(
                Option
                  .when(named.isEmpty)(connPatch(conn))
                  .toList
              ) ++ opened)

              Ok(
                PageStreams
                  .untilRevoked(
                    pageStream.serving.discrete
                      .switchMap(c =>
                        c.allowed.merge(site.moved(c.page).as(false))
                      )
                  )(stream)
                  // A second stream for one session displaces the first: two
                  // sharing one position would each skip what the other was sent.
                  //
                  // OUTSIDE `untilRevoked`: fs2 interruption is scoped, so
                  // interrupting a branch of that merge ends the branch without
                  // the merge completing (the revocation branch is
                  // `Stream.never`), and the body never ends.
                  .interruptWhen(
                    session.tenure.discrete.map(_ != Tenure.Held(epoch))
                  )
              )
            }
    } yield resp

  /** An admin's page is told of an edit that does not compile, and again by
    * each stream it opens until one does: what it shows looks right, and is not
    * the site on disk. Nobody else is, since the message quotes the source.
    */
  private def heldOf(req: Request[IO]): Stream[IO, SseFrame] =
    Stream
      // The page was admitted already: not knowing who it is costs the notice,
      // never the stream.
      .eval(gate.of(req).handleError(_ => None))
      .filter(Access.Admin.permits)
      .flatMap(_ => site.held.discrete.unNone)
      .map(why =>
        Datastar.patchSignals(
          Map(
            SignalId.derived(PageWire.ToastSignal) ->
              Json.fromString(PageActions.heldNotice(why))
          )
        )
      )

  private def connPatch(conn: String): SseFrame =
    Datastar.patchSignals(Map(PageWire.ConnSignal -> Json.fromString(conn)))

  /** The page under `conn` goes to `to`, as one step of its session on the
    * stream it has ([[SessionSteps.navigate]]). `false`, and the page loads it
    * instead, when no stream holds the session, the path names nothing served,
    * the page may not open it, or its head's unpatchable part is not the
    * page's.
    */
  def swap(conn: String, to: Navigation): IO[Boolean] =
    (sessions.get(conn), sessions.streamOf(conn), site.pageOf(to.path))
      .flatMapN {
        case (Some(session), Some(stream), Some(page)) =>
          gate.streamAccess(stream.request, Shown.Page(to.path)).flatMap {
            case Right(allowed) =>
              session
                .run(swapped(session, stream, to, page, allowed))
                .recover { case e if Session.isEnded(e) => false }
            case Left(_) => IO.pure(false)
          }
        case _ => IO.pure(false)
      }

  /** Decided inside the step: `stream` can have ended, or a reconnect taken the
    * session from it, while this waited its turn, and then nobody would get the
    * landing. One that ends later leaves the session at a path its page never
    * saw, which the page's next opening puts right ([[pathOf]]).
    */
  private def swapped(
      session: Session,
      stream: PageStream,
      to: Navigation,
      page: LivePage,
      allowed: Stream[IO, Boolean]
  )(s: SessionState): IO[Session.Step[Boolean]] =
    (
      session.tenure.get,
      stream.serving.get.flatMap(_.page.served),
      page.served
    ).flatMapN { (tenure, from, target) =>
      (from, target) match
        // The one root replaces the other by its id, which a page opened
        // before the site had evaluated does not share.
        case (Some(f), Some(t))
            if tenure == Tenure.Held(stream.epoch) &&
              f.last.renderer.reloadHash == t.last.renderer.reloadHash &&
              f.head.renderer.rootId == t.head.renderer.rootId =>
          steps
            .navigate(to, page, t)(s)
            .flatTap(_ => stream.serving.set(Serving(page, allowed)))
            .map(_.copy(answer = true))
        case _ => IO.pure(Session.Step(s, Send.empty, false))
    }

  /** The error page's stream ([[PageShell.errorPage]]): renderer transitions as
    * reloads, and nothing else — no session, cursor or holds. The one slug
    * lookup is here for the same reason as in [[sseStream]]. The slug leaving
    * the site reloads too: a boot whose site would not evaluate serves only the
    * placeholder, which the repair removes rather than recovers.
    */
  def recoverStream(
      slug: String,
      allowed: Stream[IO, Boolean]
  ): IO[Response[IO]] =
    site.liveFor(slug).flatMap {
      case None       => NotFound()
      case Some(live) =>
        val left = gone(live).as(PageWire.reloadPatch)
        Ok(
          PageStreams.untilRevoked(allowed)(
            recoverTransitions(live).merge(left).merge(keepAliveComments)
          )
        )
    }

  private def gone(live: LiveSlug): Stream[IO, Unit] =
    site.changes.find(!_.values.exists(_ eq live)).void

  /** A page (it names its `conn`) whose stream is refused is told to reload,
    * since the bundle would retry the refusal for days ([[PageWire.SseRetry]]).
    * The page's own GET meets the same gate and holds no stream when refused,
    * so this cannot loop.
    */
  def refusedStream(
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
          else PageStreams.recoverOpenMarker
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
    Stream
      .awakeEvery[IO](PageStreams.KeepAliveInterval)
      .as(PageStreams.keepAliveComment)

  /** Adopt `conn`'s session, or mint one under the same id: it painted nothing,
    * so its opening repaints (bytes, never staleness). The reaper may win the
    * race with the adopt for the same reason.
    */
  private def adoptOrMint(
      page: LivePage,
      conn: String,
      viewer: IO[Option[HaUser]]
  ): IO[(Session, Int)] =
    sessions
      .get(conn)
      .flatMap(_.flatTraverse(s => s.adopt.map(_.map(s -> _))))
      .flatMap {
        case Some(adopted) => IO.pure(adopted)
        // A session minted by its own stream is Held(1) from birth.
        case None =>
          (viewer, fetchesFor(conn))
            .flatMapN((v, own) =>
              Session.create(SessionState.on(page, v, own), supervisor, logger)
            )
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
}

private[runtime] object PageStreams {

  /** A comment, so Datastar never sees it; the first element a test can await
    * to know the stream subscribed.
    */
  val recoverOpenMarker: SseFrame =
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
  def untilRevoked(allowed: Stream[IO, Boolean])(
      events: Stream[IO, SseFrame]
  ): Stream[IO, SseFrame] =
    events.mergeHaltBoth(allowed.find(!_).as(PageWire.reloadPatch))

  /** Ingress (nginx) and remote hops close a connection quiet for a minute, and
    * a reconnect costs 30-60x the ~15-byte comment. A comment never reaches
    * Datastar. Sent to LAN connections too (TODO2.md).
    */
  val KeepAliveInterval: FiniteDuration = 25.seconds

  /** A session's doorbell pulls: one per ring, waiting for the client to take
    * what the last one sent (`drained`), then `gap` after one that sent
    * something, so whatever rings in between folds into the next pull. A
    * variable change runs outside it, unpaced, and takes what waits with it.
    */
  def paced(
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

  val keepAliveComment: SseFrame =
    SseFrame.comment("keepalive")
}
