package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.decide.PagePart
import fh.view.runtime.decide.{
  Field,
  Reached,
  Shared,
  SourceKey,
  SourceLog,
  VarKey,
  Viewing
}
import fh.view.runtime.homeassistant.{EntityState, StateChange, StoreState}
import fh.view.runtime.render.{Patch, Patches, Renderer, Send}
import fh.view.fetch.FetchSnapshot

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.traverse.*
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** One session's pull of one frame ([[Patches.resume]]): what moved read off
  * the log, what this client has narrowed to, and what it is owed rendered. It
  * is paid per open tab.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*PullBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class PullBench {
  import Tiles.*

  private val st = states(Leaves)
  private val signalled = dash(tree(Leaves, 4))
  private val pure = dash(tree(Leaves, 4, signalOnly = true))
  private val set = dash(setTree(Leaves))
  private val flipped = TestRenderer(flipDash)
  private val flipShared = Shared.of(
    st + (FlipEntity -> EntityState(FlipEntity, "disarmed", Map.empty))
  )
  private val popups = TestRenderer(popupsDash(Leaves))
  private val popupShared = stepped(popups, st)
  // Every member's name gated on one entity ([[resumeEveryMember]]).
  private val setShared =
    dash(setTree(Leaves, nameWhile = Some(availableOf(SharedEntity))))
  private val logs = Logs()
  private var sunStates =
    st + (SharedEntity -> EntityState(SharedEntity, "above_horizon", Map.empty))
  private var sunShared =
    setShared.shared(StoreState(sunStates, 0L, SourceLog.empty))
  private val tickNodeIds =
    tickEntities.flatMap(signalled.componentsFor(_).toList)
  private var wireRot = 0
  private var popupRot = 0
  private var flipRot = 0

  @Setup(Level.Trial)
  def setup(): Unit = {
    checkTickShapes()
    checkFillShape()
    val opens = popupWrite(Some(popupId(0))).html
    if (
      !opens.exists { case f: Patch.Fill => f.html.nonEmpty; case _ => false }
    )
      sys.error(s"popupOpen fills nothing: $opens")
    val closes = popupWrite(None).html
    if (
      !closes.exists { case f: Patch.Fill => f.html.isEmpty; case _ => false }
    )
      sys.error(s"popupClose empties nothing: $closes")
  }

  /** The frequent one: what moved is in signal slots alone, so no HTML is sent
    * and the work is all decision (ADR 0017).
    */
  @Benchmark
  def resumeSignals(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(signalled, signalTick(wireRot), 1, keyed = signalKeys)
    )
  }

  /** [[resumeSignals]] on a card none of whose bytes read the entity. The two
    * cost the same while a card's unchanged bytes are not rendered again (ADR
    * 0012), and nothing else here would show it if they were.
    */
  @Benchmark
  def resumeSignalsPure(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(pure, signalTick(wireRot), 1, keyed = signalKeys)
    )
  }

  /** [[resumeSignals]] for [[WireClients]] sessions. */
  @Benchmark
  def resumeSignalsFanout(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        signalTick(wireRot),
        WireClients,
        keyed = signalKeys
      )
    )
  }

  /** [[resumeSignals]] where the cards are members of a set. */
  @Benchmark
  def resumeMembers(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(set, signalTick(wireRot), 1, keyed = signalKeys)
    )
  }

  /** A name moving, which is in the bytes: every card is rendered and sent. */
  @Benchmark
  def resumeMorphs(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(signalled, byteTick(wireRot), 1)
    )
  }

  /** [[resumeMorphs]] for [[WireClients]] sessions. */
  @Benchmark
  def resumeMorphsFanout(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        byteTick(wireRot),
        WireClients
      )
    )
  }

  /** A frame that logged nothing this page reads. */
  @Benchmark
  def resumeIdle(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(pull(signalled, st, 1, changed = Vector.empty))
  }

  /** One entity that every member of a set reads, moving and changing nothing
    * they show: the dashboard's step and a pull.
    */
  @Benchmark
  def resumeEveryMember(bh: Blackhole): Unit = {
    wireRot += 1
    val was = sunStates(SharedEntity)
    val sun = was.copy(state =
      if (wireRot % 2 == 0) "above_horizon" else "below_horizon"
    )
    val keys = List(SourceKey.Field(SharedEntity, Field.State))
    val states = sunStates.updated(SharedEntity, sun)
    val version = sunShared.version + 1
    val next = setShared
      .step(
        sunShared,
        fh.view.runtime.homeassistant.Frame(
          List(StateChange.Moved(SharedEntity, Some(was), sun)),
          StoreState(states, version, logs.written(setShared, keys, version)),
          keys
        )
      )
      .next
    sunStates = states
    sunShared = next
    bh.consume(
      Patches
        .resume(
          setShared,
          keys ++ next.derived.since(version),
          next,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(version - 1L, 0L)
        )
        .unsafeRunSync()
    )
  }

  /** A branch picked by a state, flipped: each of [[WireClients]] sessions has
    * the host filled again.
    */
  @Benchmark
  def resumeFlip(bh: Blackhole): Unit = {
    flipRot += 1
    encodeFlip(bh, pullFlip(WireClients))
  }

  /** A more-info opened, on a page that holds one per card. */
  @Benchmark
  def popupOpen(bh: Blackhole): Unit = {
    popupRot += 1
    bh.consume(popupWrite(Some(popupId(popupRot % Leaves))))
  }

  /** Closing it. */
  @Benchmark
  def popupClose(bh: Blackhole): Unit =
    bh.consume(popupWrite(None))

  /** As `SessionSteps.commitVars` does for a write of the page's `popups`. */
  private def popupWrite(value: Option[String]): Send = {
    val env = popups.vars.env(value.fold(Map.empty)(v => Map(PopupsKey -> v)))
    Patches
      .resume(
        popups,
        List(SourceKey.Var(PopupsKey)),
        popupShared,
        _ => IO.pure(FetchSnapshot.empty),
        _ => IO.pure(FetchSnapshot.of(Map.empty, env)),
        viewerOf(env),
        Reached(0L, 0L)
      )
      .unsafeRunSync()
  }

  /** The cards of one tick rendered, before the pull and the frame. */
  @Benchmark
  def tickRender(bh: Blackhole): Unit = {
    // One version for every node, as a pull reads it.
    val shared = Shared.of(signalTick(wireRot))
    val viewing = Viewing(FetchSnapshot.empty)
    tickNodeIds.foreach(id =>
      bh.consume(signalled.renderIndependently(id, shared, viewing))
    )
  }

  /** As `SessionSteps.pull` sends a non-empty pull: the cursor last. */
  private def encodeFlip(bh: Blackhole, pulls: List[Send]): Unit =
    pulls.foreach(patches =>
      (patches ++ Send(receipt =
        PageWire.sentNumbers(
          List(
            PagePart
              .on("d")
              .copy(sent = Reached(flipRot.toLong, flipRot.toLong))
          )
        )
      )).frames
        .foreach(f => bh.consume(f.bytes))
    )

  /** One flip, replayed from a cursor before it, for `clients` connections.
    *
    * The logs name the flip's entity and the pick the step logged moving, which
    * is the whole of what a resuming client is owed for it.
    */
  private def pullFlip(clients: Int): List[Send] = {
    val keys = SourceKey.Entity(FlipEntity) :: flipped.picks.statePicks.toList
      .map(g => SourceKey.Pick(flipped.picks.numberOf(g)))
    (1 to clients).toList
      .traverse(_ =>
        Patches.resume(
          flipped,
          keys,
          flipShared,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(0L, 0L)
        )
      )
      .unsafeRunSync()
  }

  /** One doorbell ring, `clients` sessions — the real shape of a tick. Each
    * client reads the tick's [[TickEntities]] off the source log.
    */
  private def pull(
      renderer: Renderer,
      moved: Map[String, EntityState],
      clients: Int,
      changed: Vector[String] = tickEntities,
      keyed: String => List[SourceKey] = id => List(SourceKey.Entity(id)),
      snapshot: (Renderer, Map[String, EntityState]) => Shared = stepped(_, _)
  ): List[Send] = {
    val keys = changed.toList.flatMap(keyed)
    // One per version, as the step publishes it to every session.
    val shared = snapshot(renderer, moved)
    (1 to clients).toList
      .traverse { _ =>
        Patches.resume(
          renderer,
          keys,
          shared,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(0L, 0L)
        )
      }
      .unsafeRunSync()
  }

  /** What the store logs for a [[signalTick]]: the fields that moved. */
  private def signalKeys(id: String): List[SourceKey] =
    List(
      SourceKey.Field(id, Field.State),
      SourceKey.Field(id, Field.Attr("brightness"))
    )

  /** A tick that moves ONLY what signal slots read (`brightness`, and the state
    * word), so the patch form is byte-identical and the morph is suppressed.
    */
  private def signalTick(rot: Int): Map[String, EntityState] =
    tickEntities.zipWithIndex.foldLeft(st) { case (acc, (e, i)) =>
      acc.updated(
        e,
        EntityState(
          e,
          if ((rot + i) % 2 == 0) "on" else "off",
          Map(
            // UNCHANGED: this is the only attribute the bytes carry.
            "friendly_name" -> Json.fromString(s"Tile number $i"),
            "brightness" -> Json.fromInt(1 + (rot * 7 + i * 13) % 254),
            "unit_of_measurement" -> Json.fromString("lx")
          )
        )
      )
    }

  /** A tick that moves the NAME, which no slot carries as a signal — so every
    * candidate's bytes really move and every morph is sent.
    */
  private def byteTick(rot: Int): Map[String, EntityState] =
    tickEntities.zipWithIndex.foldLeft(st) { case (acc, (e, i)) =>
      acc.updated(
        e,
        EntityState(
          e,
          "on",
          Map(
            "friendly_name" -> Json.fromString(s"Tile $rot number $i"),
            "brightness" -> Json.fromInt(128),
            "unit_of_measurement" -> Json.fromString("lx")
          )
        )
      )
    }

  /** A tick is what its bench says by what the CARD does with it: a slot that
    * stopped being a signal would make [[resumeSignals]] a second
    * [[resumeMorphs]], and still report a number.
    */
  private def checkTickShapes(): Unit = {
    def kinds(
        r: Renderer,
        tick: Int => Map[String, EntityState],
        keyed: String => List[SourceKey]
    ): Send = {
      wireRot += 1
      pull(r, tick(wireRot), 1, keyed = keyed).head
    }
    val sig = kinds(signalled, signalTick, signalKeys)
    if (sig.html.nonEmpty)
      sys.error(
        s"signalTick must suppress every morph; got ${sig.html}"
      )
    if (sig.signals.isEmpty)
      sys.error("signalTick produced no signals frame — nothing is measured")
    val bytes = kinds(signalled, byteTick, id => List(SourceKey.Entity(id)))
    if (!bytes.html.exists(_.isInstanceOf[Patch.Morph]))
      sys.error(
        "byteTick must produce morphs; the name slot is not in the bytes"
      )
    // The signal-only card must reach the SAME conclusion as the shipped one:
    // the point of it is that it gets there without re-rendering, not that it
    // sends something different. A divergence here would mean the literal name
    // changed what the tick MEANS, and the comparison would be meaningless.
    val purest = kinds(pure, signalTick, signalKeys)
    if (purest.html.nonEmpty)
      sys.error("resumeSignalsPure must suppress every morph too")
    if (purest.signals.isEmpty)
      sys.error("resumeSignalsPure produced no signals frame")
    val members = kinds(set, signalTick, signalKeys)
    if (members.signals.isEmpty)
      sys.error("resumeMembers produced no signals frame")
  }

  /** [[resumeFlip]] is only a fill bench if the pull actually fills. A branch
    * whose condition does not match, or a cursor the mutation is behind, gives
    * an empty batch that still runs and still reports a number.
    */
  private def checkFillShape(): Unit = {
    val one = pullFlip(1).head
    val filled = one.html.collect { case Patch.Fill(_, html) =>
      html
    }
    if (filled.sizeIs != 1)
      sys.error(s"resumeFlip must emit exactly one host fill; got $one")
    if (!filled.head.contains("fh-entity"))
      sys.error("resumeFlip's fill carries no cards — the branch is empty")
  }
}
