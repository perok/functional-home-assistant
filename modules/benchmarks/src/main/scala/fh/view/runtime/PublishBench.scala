package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog}
import fh.view.runtime.homeassistant.{EntityState, StateChange, StoreState}
import fh.view.runtime.render.Renderer

import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** A dashboard's step of one frame, which each dashboard takes once however
  * many browsers are open: the cost that follows Home Assistant's events, and
  * that a Pi pays with nobody looking. Nothing renders.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*PublishBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class PublishBench {
  import Tiles.*

  private val st = states(Leaves)
  private val signalled = dash(tree(Leaves, 4))
  private val set = dash(setTree(Leaves))
  private val setOrdered = dash(setTree(Leaves, orderBy = LitBrightest))
  private val setGuarded = dash(setTree(Leaves, guard = Some(available)))
  private val clauseSet = dash(clauseSetTree(Leaves))
  private val popups = TestRenderer(popupsDash(Leaves))
  private val flipped = TestRenderer(flipDash)
  private val flipStates =
    st + (FlipEntity -> EntityState(FlipEntity, "disarmed", Map.empty))
  private val setIfs = TestRenderer(ifSetDash(Leaves))
  private val ifStates = st ++ List.tabulate(Leaves)(i =>
    windowId(i) -> EntityState(
      windowId(i),
      "off",
      Map.empty,
      lastUpdated = Some(BaseInstant)
    )
  )

  // Built once: a frame per pass was 37 % of what `publish` reported. Two in
  // turn, so that each moves every entity.
  private val frames = Vector.tabulate(2)(publishFrame(st, _))
  private val flipFrames = Vector.tabulate(2)(publishFrame(flipStates, _))
  private val setIfsFrames = Vector.tabulate(2)(publishFrame(ifStates, _))
  private val houseFrames = Vector.tabulate(2) { i =>
    val read = publishFrame(st, i, tickEntities.take(1).toList)
    val idle = idleFrame(read.states, i)
    Frame(read.changes ++ idle.changes, idle.states)
  }

  private var pubRot = 0
  // What the step holds between frames, per dashboard.
  private val heldBy = scala.collection.mutable.Map.empty[Renderer, Shared]
  private val logs = Logs()

  @Setup(Level.Trial)
  def setup(): Unit = {
    // A frame that reaches nothing still reports a number.
    if (publishPass(signalled, frames(1)) == 0)
      sys.error("publish rang nobody: the source index found nothing")
    val _ = publishPass(set, frames(1))
    if (heldBy(set).here.decided.dirtiedBy(frames(1).logged).sets.isEmpty)
      sys.error("publishSet decided no set")
    val (before, after) =
      (Shared.of(ifStates), Shared.of(windowFlip(1)._2))
    if (
      setIfs.picks.statePicks
        .count(g =>
          setIfs.picks.decide(g, before) != setIfs.picks.decide(g, after)
        ) != 1
    )
      sys.error("publishSetIfsFlip flips no member's If")
  }

  /** [[TickEntities]] lights moving on a page of cards. */
  @Benchmark
  def publish(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, frames(pubRot % 2)))
  }

  /** The same frame where the page is one candidate set. */
  @Benchmark
  def publishSet(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(set, frames(pubRot % 2)))
  }

  /** [[publishSet]] ordered by [[LitBrightest]], so the set sorts again. */
  @Benchmark
  def publishSetOrdered(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setOrdered, frames(pubRot % 2)))
  }

  /** [[publishSet]] with a guard on every candidate. */
  @Benchmark
  def publishSetGuarded(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setGuarded, frames(pubRot % 2)))
  }

  /** Every moved light switching its member's clause, as a scene does to a set
    * that lists the lit ones first.
    */
  @Benchmark
  def publishClauseSwitches(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(clauseSet, frames(pubRot % 2)))
  }

  /** What a house sends most: one entity the page reads among [[TickEntities]]
    * it does not.
    */
  @Benchmark
  def publishHouse(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, houseFrames(pubRot % 2)))
  }

  /** [[publish]] on a page with a more-info per card, none open, which should
    * cost nothing more.
    */
  @Benchmark
  def publishManyPopups(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(popups, frames(pubRot % 2)))
  }

  /** [[publish]] with the entity that picks a branch, flipping every time. */
  @Benchmark
  def publishFlip(bh: Blackhole): Unit = {
    pubRot += 1
    val frame = flipFrames(pubRot % 2)
    val was = frame.states(FlipEntity)
    val now = was.copy(state = if (pubRot % 2 == 0) "armed" else "disarmed")
    bh.consume(
      publishPass(
        flipped,
        Frame(
          StateChange.Moved(FlipEntity, Some(was), now) :: frame.changes,
          frame.states.updated(FlipEntity, now),
          Some(SourceKey.Entity(FlipEntity) :: frame.logged)
        )
      )
    )
  }

  /** [[publishSet]] with an If on a window in every member; the frame moves no
    * window.
    */
  @Benchmark
  def publishSetIfs(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setIfs, setIfsFrames(pubRot % 2)))
  }

  /** One member's window opening. */
  @Benchmark
  def publishSetIfsFlip(bh: Blackhole): Unit = {
    pubRot += 1
    val (change, states) = windowFlip(pubRot % Leaves)
    bh.consume(publishPass(setIfs, Frame(List(change), states)))
  }

  private def windowFlip(i: Int): (StateChange, Map[String, EntityState]) = {
    val was = ifStates(windowId(i))
    val now = was.copy(state = "on")
    (
      StateChange.Moved(windowId(i), Some(was), now),
      ifStates.updated(windowId(i), now)
    )
  }

  private def rewound(
      states: Map[String, EntityState],
      changes: List[StateChange]
  ): Map[String, EntityState] =
    changes.foldLeft(states) { (m, c) =>
      c match {
        case StateChange.Moved(id, previous, _) =>
          previous.fold(m - id)(m.updated(id, _))
        case StateChange.Removed(id, previous) => m.updated(id, previous)
      }
    }

  /** One step, its previous snapshot held as the dashboard's step holds it:
    * what it logged, and one if anything read the frame.
    */
  private def publishPass(renderer: Renderer, frame: Frame): Int = {
    val Frame(changes, states, _) = frame
    val prev = heldBy.getOrElse(
      renderer,
      renderer.shared(
        StoreState(
          rewound(states, changes),
          pubRot.toLong - 1L,
          SourceLog.empty
        )
      )
    )
    val log = logs.written(renderer, frame.logged, pubRot.toLong)
    val stepped = renderer.step(
      prev,
      fh.view.runtime.homeassistant.Frame(
        changes,
        StoreState(states, pubRot.toLong, log),
        frame.logged
      )
    )
    val next = stepped.next
    heldBy(renderer) = next
    next.derived
      .since(next.version)
      .size + (if (stepped.read) 1 else 0)
  }
}
