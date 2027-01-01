package fh.view.runtime.session

import api.homeassistant.ws.domain.HaUser
import cats.Traverse
import cats.data.{NonEmptyList, StateT}
import cats.effect.{Deferred, IO, Outcome}
import cats.effect.kernel.Ref
import fs2.Stream
import cats.syntax.all.*
import cats.effect.std.{Queue, Supervisor}
import fh.view.model.{Access, Dashboard, PagePath}
import io.circe.Json
import fh.view.runtime.decide.{
  SessionDecisions,
  SourceKey,
  SourceLog,
  VarKey,
  Viewer
}
import fh.view.runtime.http.Server
import fh.view.runtime.render.{PageHead, Renderer, Send, SseFrame}
import fh.view.FHError
import fh.view.fetch.Providers
import fs2.concurrent.SignallingRef
import org.http4s.Request
import org.typelevel.log4cats.Logger

import scala.concurrent.duration.FiniteDuration

/** `Fresh -> Held(1) -> Lingering(1) -> Held(2) -> ... -> Reaped`, one value so
  * "reaped but held" is unrepresentable. Every transition is guarded by the
  * tenure it replaces, so the reaper cannot race a stream.
  *
  *   - `Fresh`: a document made it; an abandoned page never leaves it.
  *   - `Held(epoch)`: a stream owns it; the epoch detects displacement.
  *   - `Lingering(epoch)`: its stream ended; a reconnect now costs only what
  *     moved.
  *   - `Reaped`: terminal, and refused by [[Session.adopt]].
  */
enum Tenure derives CanEqual {
  case Fresh
  case Held(epoch: Int)
  case Lingering(epoch: Int)
  case Reaped
}

/** What one client's session knows of one dashboard its page shows. '''The one
  * rule for a per-client record''': written only where bytes are sent to this
  * client, never from what another client or a shared structure believes.
  *
  *   - `slug`: that island. A navigation starts new parts, but for the ones
  *     both pages are in ([[SessionState.goingTo]]).
  *   - `place`: where it is in [[SessionState.parts]], which names its numbers
  *     in the cursor. A part keeps its place for its life.
  *   - `vars`: the viewer's node-variable choices, here because a pull has no
  *     request to read them off (issue #209). Every case the viewer is shown
  *     follows from them and the state ([[PickGraph.chosen]]), so only
  *     `VarKey`s cross a renderer swap, which [[Renderer.recheck]] checks.
  *   - `initialValues`: where the document opened a variable that has an
  *     initial transform, decided once from the state it was rendered on. Not a
  *     choice: no `v.` param, and a reconnect does not carry it.
  *   - `around`: what the parts around it hold ([[PagePart.within]]), whose
  *     variables its cards read as they do its own.
  *   - `position`, `sent`: the last store number this session processed, and
  *     the last [[Reached]] it put on its wire, the most its client can echo.
  *     They differ when a processed change sent nothing.
  *   - `own`, `log`: its own events' counter (a choice, a repaint, HA going
  *     away, the opening of a session the server forgot), and its sources'
  *     changes, its variables', at those numbers. Its own events are processed
  *     as they happen, so `own` is also how far it has processed its own log.
  *   - `checkedBy`: the [[Renderer.generation]] `vars` and `initialValues` were
  *     last checked against ([[Renderer.recheck]]).
  *   - `painter`: what this DOM was painted under, and at which number
  *     ([[Painter]]).
  *   - `path`: the page's, the same on each of its parts: what their cards read
  *     as `page_path` ([[Dashboard.PathKey]]).
  *   - `viewer`: who looks, on each part as well ([[Dashboard.ViewerKey]],
  *     [[SessionSteps.seenBy]]).
  *   - `fetches`: what answers it, on each part as well, where that is more
  *     than what is shared ([[Snapshots.answerFor]]).
  *   - `decisions`: the decisions of the session's scope, those reading its
  *     variables, as its last step left them ([[Renderer.viewer]]).
  */
final case class PagePart(
    slug: String,
    path: PagePath,
    viewer: Option[HaUser],
    place: Int,
    vars: Map[VarKey, String],
    position: Long,
    sent: Reached,
    own: Long = 0L,
    initialValues: Map[VarKey, String] = Map.empty,
    checkedBy: Option[AnyRef] = None,
    painter: Painter = Painter.Unpainted,
    log: SourceLog = SourceLog.empty,
    decisions: SessionDecisions = SessionDecisions.none,
    around: Map[VarKey, String] = Map.empty,
    private[runtime] val fetches: Option[Providers] = None
) {

  /** A repaint of everything from the store's snapshot `store`, an own event:
    * at a number the page already has, a lost repaint would look applied.
    */
  private[runtime] def painted(
      by: Renderer.Stamp,
      store: Long
  ): PagePart = {
    val next = ownEvent(Nil)
    val at = Reached(store, next.own)
    next.copy(
      position = store,
      sent = at,
      painter = Painter.By(by, at)
    )
  }

  /** What `v`, a step of this session's owner, leaves: its decisions, and what
    * it found changed logged at the next own number.
    */
  private[runtime] def decided(v: Viewer): PagePart = {
    val next = if (v.logged.isEmpty) this else ownEvent(v.logged)
    next.copy(decisions = v.result)
  }

  /** All it has processed is on its wire: what it sends now carries the number.
    */
  private[runtime] def told: PagePart = copy(sent = processed)

  /** The variables that moved after `own`, a number its page echoes. */
  private[runtime] def movedSince(own: Long): Set[VarKey] =
    log.since(own + 1).collect { case SourceKey.Var(key) => key }.toSet

  /** The next own number, `keys` logged at it. */
  private[runtime] def ownEvent(keys: List[SourceKey]): PagePart = {
    val k = own + 1
    copy(own = k, log = log.written(keys, k))
  }

  private[runtime] def paintedBy(renderer: Renderer.Stamp): Boolean =
    painter match
      case Painter.By(p, _) => p eq renderer
      case _                => false

  /** How far this session has processed both logs. */
  private[runtime] def processed: Reached = Reached(position, own)

  /** What this viewer is shown: a choice, else the start; [[VarGraph]] fills
    * the declared value under both. Over all of it, what the parts around it
    * hold and what no viewer chooses.
    */
  def values: Map[VarKey, String] =
    (initialValues ++ vars ++ around)
      .updated(Dashboard.PathKey, path.text)
      .updated(Dashboard.ViewerKey, Access.viewer(viewer))

  /** As it is with `outer` around it, none for the outermost or where that has
    * not changed: a value is held by the part declaring it alone, so no two can
    * disagree.
    */
  private[runtime] def within(outer: Option[PagePart]): PagePart =
    outer.fold(this)(o => copy(around = o.values))
}

object PagePart {

  /** `f` on each of `parts`, outermost first, given what it left of the one
    * before ([[PagePart.within]]).
    */
  private[runtime] def inward[G[_]: Traverse, A, B](parts: G[(A, PagePart)])(
      f: (A, PagePart, Option[PagePart]) => IO[(PagePart, B)]
  ): IO[G[(PagePart, B)]] =
    parts
      .traverse((on, part) =>
        StateT((outer: Option[PagePart]) =>
          f(on, part, outer).map(done => Some(done._1) -> done)
        )
      )
      .runA(None)

  /** `slug` alone on a page of its own name, for anyone. */
  def on(slug: String): PagePart =
    at(slug, PagePath(List(slug)), None, 0)

  def at(
      slug: String,
      path: PagePath,
      viewer: Option[HaUser],
      place: Int
  ): PagePart =
    PagePart(slug, path, viewer, place, Map.empty, 0L, Reached(0L, 0L))
}

/** What one client's session knows of its page.
  *
  *   - `parts`: what it shows, outermost first ([[LivePage]]).
  *   - `back`: the token of the last Back committed, which the next opening
  *     answers again: its commit may have had no stream to ride.
  *   - `head`: the document head it was last sent.
  *   - `nav`: where it was last told it can go ([[PageWire.NavSignal]]).
  *   - `haDown`: what it was last told of HA, `None` for nothing.
  */
final case class SessionState(
    parts: NonEmptyList[PagePart],
    back: Option[String] = None,
    private[runtime] val head: Option[PageHead] = None,
    private[runtime] val nav: Option[Json] = None,
    private[runtime] val haDown: Option[HaDownTold] = None
) {

  def slugs: NonEmptyList[String] = parts.map(_.slug)

  /** Written out to the last island ([[LivePage.path]]). */
  def path: PagePath = parts.head.path

  def viewer: Option[HaUser] = parts.head.viewer

  /** Logged as any variable is, or what was decided by it would be kept. */
  private[runtime] def withViewer(viewer: Option[HaUser]): SessionState =
    copy(parts =
      parts.map(
        _.copy(viewer = viewer)
          .ownEvent(List(SourceKey.Var(Dashboard.ViewerKey)))
      )
    )

  /** The last island on the page's path. */
  def innermost: PagePart = parts.last

  def showing(slug: String): Option[PagePart] = parts.find(_.slug == slug)

  /** With `part` in its place. */
  private[runtime] def put(part: PagePart): SessionState =
    copy(parts = parts.map(p => if (p.place == part.place) part else p))

  /** The page told whether HA is down, an event of the outermost part. */
  private[runtime] def tellingHaDown(down: Boolean): SessionState = {
    val outer = parts.head.ownEvent(Nil).told
    put(outer).copy(haDown = Some(HaDownTold(down, outer.own)))
  }

  /** Whether a page that reached `echoed` lacks that HA is, or is not, `down`.
    */
  private[runtime] def owesHaDown(
      down: Boolean,
      echoed: Option[Reached]
  ): Boolean =
    haDown.forall(told => told.down != down || echoed.forall(_.own < told.own))

  /** Nothing yet painted of another page, which has answered no Back. `own`
    * goes on, so no number the page echoes from before can pass for one of the
    * painting to come ([[Opening.ofPage]]).
    */
  private[runtime] def startingOn(page: LivePage): SessionState =
    goingTo(page, kept = 0)

  /** [[startingOn]] `page`, the outermost `kept` parts as they are but for the
    * path.
    */
  private[runtime] def goingTo(page: LivePage, kept: Int): SessionState = {
    val own = parts.toList.map(_.own).max
    val on = SessionState.on(page, viewer, parts.head.fetches)
    on.copy(
      head = head,
      nav = nav,
      haDown = haDown,
      parts = on.parts.map { p =>
        parts.toList
          .lift(p.place)
          .filter(_ => p.place < kept)
          .fold(p.copy(own = own))(_.copy(path = p.path))
      }
    )
  }
}

/** What a page was told of HA, and at which own number of its outermost part.
  */
private[runtime] final case class HaDownTold(down: Boolean, own: Long)

/** What a session's DOM was painted under. A step under any other installed
  * renderer answers as a swap does, a repaint or a reload, and never diffs: an
  * `Ix` is one renderer's ([[SessionSteps.swapAnswer]]).
  */
enum Painter {

  /** Nothing yet. */
  case Unpainted

  /** `at`: the painting's numbers, the oldest a reconnect may echo; one behind
    * it describes a DOM the painting replaced.
    */
  case By(stamp: Renderer.Stamp, at: Reached)

  /** Told to reload while `installed` was (a renderer's stamp or a failure);
    * nothing more is sent until that changes.
    */
  case Reloading(installed: AnyRef)
}

object SessionState {
  def on(slug: String): SessionState =
    SessionState(NonEmptyList.one(PagePart.on(slug)))

  def on(
      page: LivePage,
      viewer: Option[HaUser],
      fetches: Option[Providers]
  ): SessionState =
    SessionState(
      page.slugs.zipWithIndex.map(
        PagePart.at(_, page.path, viewer, _).copy(fetches = fetches)
      )
    )
}

/** Where a page stands: every shared change up to `store`, numbered by the
  * store, and every one of its session's own up to `own`, numbered by the
  * session (ADR 0011). Each grows on its own, so two are compared field by
  * field.
  */
final case class Reached(store: Long, own: Long) derives CanEqual {

  /** Short of `o` in either numbering. */
  def behind(o: Reached): Boolean = store < o.store || own < o.own
}

/** A stream's mailbox: the owner appends a step's frames, the stream takes
  * whatever has collected in one go.
  */
final class Outlet private (pending: SignallingRef[IO, Vector[SseFrame]]) {

  def frames: Stream[IO, SseFrame] =
    pending.discrete
      .filter(_.nonEmpty)
      .evalMap(_ => pending.getAndSet(Vector.empty))
      .flatMap(Stream.emits)

  /** Until the stream has taken everything put here. A pull waits for it, so
    * versions landing while a slow client reads collapse into one pull.
    */
  def drained: IO[Unit] = pending.waitUntil(_.isEmpty)

  private[runtime] def put(frames: Vector[SseFrame]): IO[Unit] =
    IO.whenA(frames.nonEmpty)(pending.update(_ ++ frames))

  private[runtime] def takeAll: IO[Vector[SseFrame]] =
    pending.getAndSet(Vector.empty)
}

object Outlet {
  def create: IO[Outlet] =
    SignallingRef[IO].of(Vector.empty[SseFrame]).map(new Outlet(_))
}

/** One page, normally created by the document it loaded: the page render is the
  * only place that knows what it put in the DOM. A stream naming an unknown
  * `conn` mints one ([[Server.adoptOrMint]]); a tap never does.
  *
  * '''One owner.''' Its [[SessionState]] is a value only the owner fiber moves,
  * one [[Session.run]] at a time, and a step's frames reach the client in the
  * order the steps ran: a pull, a variable change, HA's health, the opening and
  * a repaint all go through it. A step that raises leaves the state as it was
  * and sends nothing. A step with no stream attached (a write landing while it
  * reconnects) sends nothing: its number never reaches the client, so the next
  * opening owes what it changed ([[Opening.Resume]]). The owner ends when the
  * session is reaped, or the server shuts down; a step asked of it after that
  * is refused with [[Session.ended]].
  *
  * '''Which dashboard''' is part of that state, so a navigation is a step like
  * any other ([[Server.swap]]) and the page keeps its session, `conn` and
  * stream. A step written for one dashboard checks it is still the one shown.
  *
  * '''What others read''' ([[state]]) is the last state a step left.
  */
final class Session private (
    val tenure: SignallingRef[IO, Tenure],
    inbox: Queue[IO, Session.Command],
    published: Ref[IO, SessionState],
    stopped: Deferred[IO, Unit]
) {
  import Session.{Command, Step}

  /** Run `step` against the current state once the steps before it are done.
    * Its answer is returned once its frames are queued; its error is raised
    * here, and nothing it built is kept. Once the owner has stopped it raises
    * [[Session.ended]]. A step must not `run` on its own session: the owner is
    * busy running it, so that waits forever.
    */
  def run[A](step: SessionState => IO[Step[A]]): IO[A] =
    Deferred[IO, Either[Throwable, A]].flatMap { reply =>
      submit(Command.Run(step, reply)) *> reply.get.rethrow
    }

  /** The owner's end is marked before what is queued is refused, and this looks
    * after queueing, so one of the two refuses `command`.
    */
  private def submit(command: Command): IO[Unit] =
    inbox.offer(command) *>
      stopped.tryGet.flatMap(s => IO.whenA(s.isDefined)(refuseQueued))

  private def refuseQueued: IO[Unit] =
    inbox.tryTakeN(None).flatMap(_.traverse_(_.refuse))

  def update(f: SessionState => SessionState): IO[Unit] =
    run(s => IO.pure(Step(f(s), Send.empty, ())))

  /** The last state a step left. For readers that must not wait on the owner;
    * never the base of a change, which is [[run]]'s.
    */
  def state: IO[SessionState] = published.get

  /** Deliver to `outlet` from now on. */
  def attach(outlet: Outlet): IO[Unit] =
    Deferred[IO, Unit].flatMap(reply =>
      submit(Command.Attach(outlet, reply)) *> reply.get
    )

  /** A no-op unless `outlet` is still the one attached, so a displaced stream's
    * end does not detach its successor. What it never took is lost with it.
    */
  def detach(outlet: Outlet): IO[Unit] = submit(Command.Detach(outlet))

  /** The new epoch, or `None` if reaped. Every earlier epoch must stop: two
    * streams on one position each skip what the other was sent.
    */
  def adopt: IO[Option[Int]] =
    tenure.modify {
      case Tenure.Reaped       => (Tenure.Reaped, None)
      case Tenure.Fresh        => (Tenure.Held(1), Some(1))
      case Tenure.Held(e)      => (Tenure.Held(e + 1), Some(e + 1))
      case Tenure.Lingering(e) => (Tenure.Held(e + 1), Some(e + 1))
    }

  /** A no-op unless `epoch` still holds it (a displaced stream releases after
    * its successor took over). Returns the tenure the reaper should expect.
    */
  def release(epoch: Int): IO[Option[Tenure]] =
    tenure.modify {
      case Tenure.Held(e) if e == epoch =>
        (Tenure.Lingering(e), Some(Tenure.Lingering(e)))
      case t => (t, None)
    }

  /** Not while held: `sessionStorage` is copied into a duplicated tab, so the
    * named predecessor may be a live tab.
    */
  def supersede: IO[Boolean] =
    tenure.modify {
      case held: Tenure.Held => (held, false)
      case Tenure.Reaped     => (Tenure.Reaped, false)
      case _                 => (Tenure.Reaped, true)
    }

  /** `false`: someone took it while the reaper slept; leave the registry alone.
    */
  def relinquish(expected: Tenure): IO[Boolean] =
    tenure.modify {
      case t if t == expected => (Tenure.Reaped, true)
      case t                  => (t, false)
    }

  private def own(current: SessionState, outlet: Option[Outlet]): IO[Unit] =
    // Cancellable only while waiting and while handling, and a command taken
    // is refused if the handling is cancelled. A cancel landing between the
    // take and the handler lost the command, and its caller waited forever.
    IO.uncancelable(poll =>
      poll(inbox.take).flatMap(command =>
        poll(handle(current, outlet, command)).onCancel(command.refuse)
      )
    ).flatMap(own(_, _))

  private def handle(
      current: SessionState,
      outlet: Option[Outlet],
      command: Command
  ): IO[(SessionState, Option[Outlet])] =
    command match {
      case run: Command.Run[?] =>
        step(current, outlet, run).tupleRight(outlet)
      case Command.Attach(next, reply) =>
        reply.complete(()).as((current, Some(next)))
      case Command.Detach(gone) if outlet.exists(_ eq gone) =>
        IO.pure((current, None))
      case Command.Detach(_) => IO.pure((current, outlet))
    }

  private def step[A](
      current: SessionState,
      outlet: Option[Outlet],
      run: Command.Run[A]
  ): IO[SessionState] =
    run.step(current).attempt.flatMap {
      case Right(done) =>
        outlet.traverse_(_.put(done.send.frames.toVector)) *>
          published.set(done.next) *>
          run.reply.complete(Right(done.answer)).as(done.next)
      case Left(e) =>
        (published.set(current) *>
          run.reply.complete(Left(e))).as(current)
    }
}

object Session {

  /** One step: the state it leaves, what tells its client, and the caller's
    * answer.
    */
  final case class StepOf[S, A](
      next: S,
      send: Send,
      answer: A
  )

  /** A step of a session, which its owner runs. */
  type Step[A] = StepOf[SessionState, A]
  val Step: StepOf.type = StepOf

  /** What a step does to one part of the page. */
  type PartStep[A] = StepOf[PagePart, A]

  extension [A](step: PartStep[A])
    def in(page: SessionState): Step[A] =
      StepOf(page.put(step.next), step.send, step.answer)

  private[runtime] enum Command {
    case Run[A](
        step: SessionState => IO[Step[A]],
        reply: Deferred[IO, Either[Throwable, A]]
    )
    case Attach(outlet: Outlet, reply: Deferred[IO, Unit])
    case Detach(outlet: Outlet)

    /** Answer it as an owner that has stopped would; a no-op once answered. */
    def refuse: IO[Unit] = this match {
      case run: Run[?]      => run.reply.complete(Left(ended)).void
      case Attach(_, reply) => reply.complete(()).void
      case Detach(_)        => IO.unit
    }
  }

  /** What a step asked of an owner that has stopped is refused with: its
    * session was reaped, or the server is shutting down.
    */
  def ended: FHError = FHError.notFound(EndedMessage)

  def isEnded(e: Throwable): Boolean = e match {
    case FHError(404, EndedMessage) => true
    case _                          => false
  }

  private val EndedMessage = "this page's session has ended — reload"

  /** The owner lives on `supervisor`, which cancels it at shutdown, and ends
    * when the session is reaped: a supervisor holds every fiber until it
    * completes, and an owner left waiting on its inbox never does.
    */
  def create(
      initial: SessionState,
      supervisor: Supervisor[IO],
      logger: Logger[IO]
  ): IO[Session] =
    for {
      published <- Ref[IO].of(initial)
      inbox <- Queue.unbounded[IO, Command]
      tenure <- SignallingRef[IO].of(Tenure.Fresh: Tenure)
      stopped <- Deferred[IO, Unit]
      session = new Session(
        tenure,
        inbox,
        published,
        stopped
      )
      owner <- supervisor.supervise(
        IO.race(
          tenure.waitUntil(_ == Tenure.Reaped),
          session.own(initial, None)
        ).void
      )
      // Watched from outside, not a `guarantee` inside: a supervisor shutting
      // down before the owner starts cancels it with none of it run, and every
      // caller waited forever. Ends with the owner, so it is no longer-lived.
      _ <- (owner.join.flatMap {
        // Only a bug: a step's own error is its caller's.
        case Outcome.Errored(e) =>
          session.state.flatMap(s =>
            logger.error(e)(s"a session owner on '${s.innermost.slug}' stopped")
          )
        case _ => IO.unit
      } *> stopped.complete(()) *> session.refuseQueued).start
    } yield session
}

/** A page's stream: the request that opened it (its cookies decide access to
  * each page it serves), the epoch it holds the page's session at, and the page
  * it serves now, which only a step of that session moves.
  */
final class PageStream private[runtime] (
    val request: Request[IO],
    val outlet: Outlet,
    val epoch: Int,
    val serving: SignallingRef[IO, Server.Serving]
)

/** Live connections by `conn`, so an action POST finds its session, and the
  * page stream serving it.
  */
final class Sessions(
    ref: SignallingRef[IO, Map[String, Session]],
    pageStreams: SignallingRef[IO, Map[String, PageStream]]
) {

  def bindStream(conn: String, pageStream: PageStream): IO[Unit] =
    pageStreams.update(_.updated(conn, pageStream))

  /** By identity, as [[deregisterIf]]. */
  def unbindStream(conn: String, pageStream: PageStream): IO[Unit] =
    pageStreams.update(_.filterNot { case (k, v) =>
      k == conn && (v eq pageStream)
    })

  def streamOf(conn: String): IO[Option[PageStream]] =
    pageStreams.get.map(_.get(conn))

  /** [[streamOf]], waiting for the page to reconnect. */
  def awaitStream(conn: String): IO[PageStream] =
    pageStreams.discrete.map(_.get(conn)).unNone.head.compile.lastOrError

  /** Test seam: `Held` sessions only, since a document registers before its
    * stream connects and a lingering one has nobody to send to. The
    * `SignallingRef` is for this alone.
    */
  def liveStreams: Stream[IO, Int] =
    ref.discrete.evalMap(
      _.values.toList
        .traverse(_.tenure.get)
        .map(_.count {
          case Tenure.Held(_) => true
          case _              => false
        })
    )

  def register(conn: String, session: Session): IO[Unit] =
    ref.update(_.updated(conn, session))

  /** By identity: a later document may have reused `conn`. */
  def deregisterIf(conn: String, session: Session): IO[Unit] =
    ref.update(_.filterNot { case (k, v) => k == conn && (v eq session) })

  /** Drop `conn`'s session after `after`, unless its tenure moved off
    * `expected` — for a document that never opened a stream ([[Tenure.Fresh]])
    * and a stream that ended ([[Tenure.Lingering]]). [[Session.relinquish]] and
    * [[Session.adopt]] decide on one ref, so a reconnect during the sleep makes
    * this fail rather than race.
    */
  def reapAfter(
      supervisor: Supervisor[IO],
      conn: String,
      session: Session,
      expected: Tenure,
      after: FiniteDuration
  ): IO[Unit] =
    supervisor
      .supervise(
        IO.sleep(after) *>
          session
            .relinquish(expected)
            .flatMap(IO.whenA(_)(deregisterIf(conn, session)))
      )
      .void

  def get(conn: String): IO[Option[Session]] = ref.get.map(_.get(conn))

  def all: IO[Map[String, Session]] = ref.get

  def forSlug(slug: String): IO[List[Session]] =
    ref.get.flatMap(
      _.values.toList.filterA(_.state.map(_.showing(slug).isDefined))
    )
}

object Sessions {
  def create: IO[Sessions] =
    (
      SignallingRef[IO].of(Map.empty[String, Session]),
      SignallingRef[IO].of(Map.empty[String, PageStream])
    ).mapN(new Sessions(_, _))
}
