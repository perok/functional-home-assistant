package fh.view.runtime

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.kernel.Ref
import fs2.Stream
import cats.syntax.all.*
import cats.effect.std.{Queue, Supervisor}
import fh.view.FHError
import fh.view.model.Ix
import fs2.concurrent.SignallingRef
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

/** What one client's session knows. '''The one rule for a per-client record''':
  * written only where bytes are sent to this client, never from what another
  * client or a shared structure believes.
  *
  *   - `vars`: the viewer's node-variable choices, here because a pull has no
  *     request to read them off (issue #209). Every case the viewer is shown
  *     follows from them and the state ([[PickGraph.chosen]]), so only
  *     `VarKey`s cross a renderer swap, which [[Renderer.recheck]] checks.
  *   - `initialValues`: where the document opened a variable that has an
  *     initial transform, decided once from the state it was rendered on. Not a
  *     choice: no `v.` param, and a reconnect does not carry it.
  *   - `holds`: per node's `Ix`, what this DOM was last sent; a member's
  *     clauses share DOM ids, not an entry.
  *   - `position`: how far this session has been served; its pull resumes from
  *     here.
  *   - `told`: the newest cursor put on its wire, the most it could echo back
  *     ([[Told]]). A site that emits one without recording it leaves this low,
  *     which loses the check rather than breaking anything.
  *   - `checkedBy`: the [[Renderer.generation]] `vars` and `initialValues` were
  *     last checked against ([[Renderer.recheck]]).
  *   - `painter`: what `holds` was painted under ([[Painter]]).
  *   - `kept`: what `holds` was after each recent batch ([[Kept]]), so a batch
  *     lost in flight resumes from the last one the client applied.
  *
  * '''`position` may run ahead of the client's cursor''' (the signal can ride
  * the keepalive). Safe because the client's cursor is the authority at
  * reconnect (ADR 0011), and the log keeps every place's latest version: a
  * cursor behind the position still finds what moved, and `skipped` needs zero
  * sessions.
  */
final case class SessionState(
    vars: Map[VarKey, String],
    holds: Map[Ix, Held],
    position: Long,
    told: Told,
    initialValues: Map[VarKey, String] = Map.empty,
    checkedBy: Option[AnyRef] = None,
    painter: Painter = Painter.Unpainted,
    kept: Kept = Kept.empty
) {

  /** What this viewer is shown: a choice, else the start; [[VarGraph]] fills
    * the declared value under both.
    */
  def values: Map[VarKey, String] = initialValues ++ vars
}

/** What a session's `holds` was painted under. A step under any other installed
  * renderer answers as a swap does, a repaint or a reload, and never diffs: an
  * `Ix` is one renderer's ([[Server.swapAnswer]]).
  */
enum Painter {

  /** Nothing yet: `holds` is empty. */
  case Unpainted
  case By(stamp: Renderer.Stamp)

  /** Told to reload while `installed` was (a renderer's stamp or a failure);
    * `holds` is empty, and nothing more is sent until that changes.
    */
  case Reloading(installed: AnyRef)
}

object SessionState {
  val initial: SessionState =
    SessionState(Map.empty, Map.empty, 0L, Told.nothing)
}

/** The cursor last put on a session's wire. `batch` numbers each batch that
  * moved what `holds` says the DOM has (the document, an opening or a pull that
  * sent patches, a repaint, a choice that sent patches) and rides last in it,
  * so an echo below it means claimed bytes were lost ([[Opening.of]]). The
  * keepalive moves `version` alone: losing it loses nothing held.
  */
final case class Told(version: Long, batch: Long)

object Told {
  // -1: 0 is a real version a client could hold.
  val nothing: Told = Told(-1L, -1L)

  /** For the process, not per session: a session minted under the same `conn`
    * after a reap would restart a per-session count, and an old cursor would
    * read as ahead of a lost opening.
    */
  private val batches = new java.util.concurrent.atomic.AtomicLong

  def nextBatch: IO[Long] = IO(batches.incrementAndGet())
}

/** The `holds` each batch before `told`'s left, by its number: a cursor echoing
  * one resumes over what that batch left instead of repainting
  * ([[Opening.of]]). Exact because a batch's number rides last in it.
  *
  * Written by [[Session]]'s owner after every step, never by a step: the
  * document commits its `holds` in a later step under the same number, so the
  * entry is taken when the NEXT number replaces it. Kept for `window` after it
  * was replaced (the linger: a wifi drop can leave the server writing into the
  * socket buffer for minutes), at most [[Kept.Cap]]; a cursor past either
  * repaints. Under another painter they are dropped: an `Ix` is one renderer's.
  * The maps share structure, so an entry costs what its batch changed.
  *
  * '''A backlog voids them''' ([[Kept.voidedThrough]]): it reaches the page
  * ahead of the opening, on top of whatever the dead stream lost, so neither an
  * earlier batch nor one it carried describes that DOM. OracleSuite's taps
  * found it (Press, Drop, Back: Back's batch waited in the backlog).
  */
final case class Kept private (entries: Vector[Kept.Entry], floor: Long) {
  def holdsOf(batch: Long): Option[Map[Ix, Held]] =
    entries.find(_.batch == batch).map(_.holds)
}

object Kept {

  // -1: nothing was told, so no cursor can echo it.
  val empty: Kept = Kept(Vector.empty, -1L)

  /** Nothing up to `batch` is kept, now or when a later number replaces it. */
  def voidedThrough(batch: Long): Kept = Kept(Vector.empty, batch)

  /** A fast-ticking house within the linger. */
  val Cap = 256

  final case class Entry(
      batch: Long,
      holds: Map[Ix, Held],
      replacedAt: FiniteDuration
  )

  /** `next.kept` once the step from `was` to `next` ran at `now`; the same
    * instance when nothing moved.
    */
  def after(
      was: SessionState,
      next: SessionState,
      now: FiniteDuration,
      window: FiniteDuration
  ): Kept =
    val floor = next.kept.floor
    val entries =
      if (next.painter != was.painter) Vector.empty
      else if (next.told.batch == was.told.batch || was.told.batch <= floor)
        next.kept.entries
      else next.kept.entries :+ Entry(was.told.batch, was.holds, now)
    val stale = entries.indexWhere(_.replacedAt >= now - window) match
      case -1    => entries.size
      case fresh => fresh
    val drop = math.max(stale, entries.size - Cap)
    if (drop == 0 && (entries eq next.kept.entries)) next.kept
    else Kept(entries.drop(drop), floor)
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

/** One dashboard client, normally created by the document it loaded: the page
  * render is the only place that knows what it put in the DOM. A stream naming
  * an unknown `conn` mints one ([[Server.adoptOrMint]]), with empty `holds`, so
  * its resume re-sends rather than under-sends; a tap never does.
  *
  * '''One owner.''' Its [[SessionState]] is a value only the owner fiber moves,
  * one [[Session.run]] at a time, and a step's frames reach the client in the
  * order the steps ran: a pull, a selection write, the opening, a repaint and
  * the keepalive all go through it. A step that raises leaves the state as it
  * was and sends nothing. Frames for a client with no stream (a write landing
  * while it reconnects) wait as a backlog and go out first when one attaches.
  * The owner ends when the session is reaped, or the server shuts down; a step
  * asked of it after that is refused with [[Session.ended]].
  *
  * '''What others read''' ([[state]]) is the last state a step left, with one
  * exception that runs ahead: [[reveal]].
  *
  *   - `haDown`: the liveness last told, `None` for nothing. Outside the owner:
  *     a signal frame no `holds` depends on.
  */
final class Session private (
    val slug: String,
    val haDown: Ref[IO, Option[Boolean]],
    val tenure: SignallingRef[IO, Tenure],
    inbox: Queue[IO, Session.Command],
    published: Ref[IO, Session.Published],
    stopped: Deferred[IO, Unit],
    keptFor: FiniteDuration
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
    run(s => IO.pure(Step(f(s), Nil, ())))

  /** The last state a step left. For readers that must not wait on the owner —
    * the recorder, pruning; never the base of a change, which is [[run]]'s.
    */
  def state: IO[SessionState] = published.get.map(_.state)

  /** What the recorder reads of this session: its values, and each revealed
    * since its last step.
    */
  def watching: IO[List[Map[VarKey, String]]] =
    published.get.map(p => (p.state.values :: p.revealed).distinct)

  /** Show the recorder `values` before the running step reads the store: a
    * frame recorded in between without them would never reach the panel being
    * filled. Wider than the state is safe (it records a little more), and the
    * step's end, or its failure, publishes the exact state.
    */
  def reveal(values: Map[VarKey, String]): IO[Unit] =
    published.update(p => p.copy(revealed = values :: p.revealed))

  /** Deliver to `outlet` from now on, the backlog first. */
  def attach(outlet: Outlet): IO[Unit] =
    Deferred[IO, Unit].flatMap(reply =>
      submit(Command.Attach(outlet, reply)) *> reply.get
    )

  /** A no-op unless `outlet` is still the one attached, so a displaced stream's
    * end does not detach its successor. What it never took goes back to the
    * backlog.
    */
  def detach(outlet: Outlet): IO[Unit] = submit(Command.Detach(outlet))

  /** Test seam: how many frames a stream attaching now gets ahead of its
    * opening.
    */
  private[runtime] def backlogSize: IO[Int] =
    Deferred[IO, Int].flatMap(reply =>
      submit(Command.BacklogSize(reply)) *> reply.get
    )

  /** Test seam: what a session with no stream has queued for one. */
  private[runtime] def takeBacklog: IO[List[SseFrame]] =
    Deferred[IO, List[SseFrame]].flatMap(reply =>
      submit(Command.TakeBacklog(reply)) *> reply.get
    )

  /** The new epoch, or `None` if reaped. Every earlier epoch must stop: two
    * streams on one `holds` suppress what the other was owed.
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

  private def own(
      current: SessionState,
      backlog: Vector[SseFrame],
      outlet: Option[Outlet]
  ): IO[Unit] =
    // Cancellable only while waiting and while handling, and a command taken
    // is refused if the handling is cancelled. A cancel landing between the
    // take and the handler lost the command, and its caller waited forever.
    IO.uncancelable(poll =>
      poll(inbox.take).flatMap(command =>
        poll(handle(current, backlog, outlet, command)).onCancel(command.refuse)
      )
    ).flatMap(own(_, _, _))

  private def handle(
      current: SessionState,
      backlog: Vector[SseFrame],
      outlet: Option[Outlet],
      command: Command
  ): IO[(SessionState, Vector[SseFrame], Option[Outlet])] =
    command match {
      case run: Command.Run[?] =>
        step(current, backlog, outlet, run).map((s, b) => (s, b, outlet))
      case Command.Attach(next, reply) =>
        outlet
          .foldMapM(_.takeAll)
          .map(_ ++ backlog)
          .flatMap { ahead =>
            val s =
              if (ahead.isEmpty) current
              else current.copy(kept = Kept.voidedThrough(current.told.batch))
            next.put(ahead) *>
              IO.whenA(ahead.nonEmpty)(
                published.update(_.copy(state = s))
              ) *> reply.complete(()).as((s, Vector.empty, Some(next)))
          }
      case Command.Detach(gone) if outlet.exists(_ eq gone) =>
        gone.takeAll.map(left => (current, left ++ backlog, None))
      case Command.Detach(_)          => IO.pure((current, backlog, outlet))
      case Command.TakeBacklog(reply) =>
        reply.complete(backlog.toList).as((current, Vector.empty, outlet))
      case Command.BacklogSize(reply) =>
        reply.complete(backlog.size).as((current, backlog, outlet))
    }

  private def step[A](
      current: SessionState,
      backlog: Vector[SseFrame],
      outlet: Option[Outlet],
      run: Command.Run[A]
  ): IO[(SessionState, Vector[SseFrame])] =
    run.step(current).attempt.flatMap {
      case Right(done) =>
        val frames = done.frames.toVector
        IO.monotonic.flatMap { now =>
          val kept = Kept.after(current, done.next, now, keptFor)
          val next =
            if (kept eq done.next.kept) done.next
            else done.next.copy(kept = kept)
          outlet
            .fold(IO.pure(backlog ++ frames))(_.put(frames).as(backlog))
            .flatTap(_ => published.set(Session.Published(next, Nil)))
            .flatTap(_ => run.reply.complete(Right(done.answer)))
            .tupleLeft(next)
        }
      case Left(e) =>
        (published.set(Session.Published(current, Nil)) *>
          run.reply.complete(Left(e)))
          .as(current -> backlog)
    }
}

object Session {

  /** The last state a step left, and the values revealed since. */
  final case class Published(
      state: SessionState,
      revealed: List[Map[VarKey, String]]
  )

  /** One step of a session: the state it leaves, the frames that tell its
    * client, in order, and the caller's answer.
    */
  final case class Step[A](
      next: SessionState,
      frames: List[SseFrame],
      answer: A
  )

  private[runtime] enum Command {
    case Run[A](
        step: SessionState => IO[Step[A]],
        reply: Deferred[IO, Either[Throwable, A]]
    )
    case Attach(outlet: Outlet, reply: Deferred[IO, Unit])
    case Detach(outlet: Outlet)
    case TakeBacklog(reply: Deferred[IO, List[SseFrame]])
    case BacklogSize(reply: Deferred[IO, Int])

    /** Answer it as an owner that has stopped would; a no-op once answered. */
    def refuse: IO[Unit] = this match {
      case run: Run[?]        => run.reply.complete(Left(ended)).void
      case TakeBacklog(reply) => reply.complete(Nil).void
      case BacklogSize(reply) => reply.complete(0).void
      case Attach(_, reply)   => reply.complete(()).void
      case Detach(_)          => IO.unit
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
      slug: String,
      supervisor: Supervisor[IO],
      logger: Logger[IO],
      initial: SessionState = SessionState.initial,
      keptFor: FiniteDuration = Server.LingerWindow
  ): IO[Session] =
    for {
      published <- Ref[IO].of(Session.Published(initial, Nil))
      inbox <- Queue.unbounded[IO, Command]
      // A stream-minted session told nothing; assume no banner state.
      haDown <- Ref[IO].of(Option.empty[Boolean])
      tenure <- SignallingRef[IO].of(Tenure.Fresh: Tenure)
      stopped <- Deferred[IO, Unit]
      session = new Session(
        slug,
        haDown,
        tenure,
        inbox,
        published,
        stopped,
        keptFor
      )
      owner <- supervisor.supervise(
        IO.race(
          tenure.waitUntil(_ == Tenure.Reaped),
          session.own(initial, Vector.empty, None)
        ).void
      )
      // Watched from outside, not a `guarantee` inside: a supervisor shutting
      // down before the owner starts cancels it with none of it run, and every
      // caller waited forever. Ends with the owner, so it is no longer-lived.
      _ <- (owner.join.flatMap {
        // Only a bug: a step's own error is its caller's.
        case Outcome.Errored(e) =>
          logger.error(e)(s"a session owner on '$slug' stopped")
        case _ => IO.unit
      } *> stopped.complete(()) *> session.refuseQueued).start
    } yield session
}

/** Live connections by `conn`, so an action POST finds its stream. */
final class Sessions(ref: SignallingRef[IO, Map[String, Session]]) {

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

  def get(conn: String): IO[Option[Session]] = ref.get.map(_.get(conn))

  def all: IO[Map[String, Session]] = ref.get

  def forSlug(slug: String): IO[List[Session]] =
    ref.get.map(_.values.filter(_.slug == slug).toList)

  /** Separately: visibility is one client's chain, and a union would mix one
    * client's tab with another's branch.
    */
  def watching(slug: String): IO[List[Map[VarKey, String]]] =
    forSlug(slug).flatMap(_.flatTraverse(_.watching))
}

object Sessions {
  def create: IO[Sessions] =
    SignallingRef[IO].of(Map.empty[String, Session]).map(new Sessions(_))
}
