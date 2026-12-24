package fh.view.runtime

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fh.view.runtime.decide.{SessionDecisions, SourceKey, SourceLog, Viewer}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateStore,
  StoreState
}
import fh.view.runtime.render.{Addressed, Patches, RenderCache}
import fh.view.runtime.session.Reached
import fh.view.fetch.FetchSnapshot
import fh.view.model.*
import fh.view.testkit.{Conds, Slots, TestCard}
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** What values over a whole set cost: four cards over [[Lights]] lights (how
  * many are on, whether any is, whether all are, and which is brightest), read
  * by ten sessions. One op is the dashboard's step on a light's change and
  * every session's pull of it.
  *
  *   - `toggled` — a light goes on or off: the count moves, and the cards
  *     reading it are sent.
  *   - `dimmed` — a light's brightness moves and the brightest stays, so no
  *     card changes: the common case, a house ticking under a header.
  *   - `steps` — `dimmed`'s step alone.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
class AggregateBench {
  import AggregateBench.*

  private val renderer = TestRenderer(dashboard)
  private val cache = RenderCache.create.unsafeRunSync()
  private var states: Map[String, EntityState] =
    ids.zipWithIndex.map((id, i) => id -> light(id, i % 2 == 0, i)).toMap
  private var log = SourceLog.empty
  private var snap = renderer.shared(StoreState(states, 0L, log))
  private var turn = 0

  private def step(now: EntityState): List[SourceKey] = {
    val keys =
      StateStore.moved(renderer.watched, states.get(now.entityId), now, None)
    states = states.updated(now.entityId, now)
    val version = snap.version + 1
    log = log.written(keys, version)
    snap = renderer
      .step(snap, Frame(Nil, StoreState(states, version, log), keys))
      .next
    keys ++ snap.derived.since(version)
  }

  private def pull(keys: List[SourceKey]): List[List[Addressed]] = {
    val from = Reached(snap.version - 1, 0L)
    List
      .fill(Sessions)(())
      .traverse(_ =>
        Patches.resume(
          renderer,
          cache,
          keys,
          snap,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.of(Map.empty, Map.empty)),
          new Viewer(Map.empty, SessionDecisions.none, 1L),
          from
        )
      )
      .unsafeRunSync()
  }

  private def toggle(): EntityState = {
    turn += 1
    val was = states(ids(1))
    was.copy(state = if (was.state == "on") "off" else "on")
  }

  private def dim(): EntityState = {
    turn += 1
    light(ids(2), on = true, 1 + turn % 2)
  }

  @Setup(Level.Trial)
  def check(): Unit = {
    val moved = pull(step(toggle()))
    // The two comparisons read the count, so theirs are sent as they were.
    if (!moved.forall(_.sizeIs == 3))
      sys.error(s"a toggle reaches the count's three cards; got $moved")
    val _ = step(dim())
    val kept = pull(step(dim()))
    // Its op's first toggle is undone, so the page's bytes hold again.
    val _ = step(toggle())
    if (kept.exists(_.sizeIs > 1))
      sys.error(s"a dimmed light moves no card of its own; got $kept")
  }

  @Benchmark
  def toggled(bh: Blackhole): Unit = bh.consume(pull(step(toggle())))

  @Benchmark
  def dimmed(bh: Blackhole): Unit = bh.consume(pull(step(dim())))

  @Benchmark
  def steps(bh: Blackhole): Unit = bh.consume(step(dim()))
}

object AggregateBench {
  final val Lights = 100
  final val Sessions = 10

  private val ids = Vector.tabulate(Lights)(i => s"light.l_$i")

  private def light(id: String, on: Boolean, level: Int) =
    EntityState(
      id,
      if (on) "on" else "off",
      Map("brightness" -> Json.fromInt(level))
    )

  private val on = ids
    .map(_ -> Conds.cmp("state", Op.Eq, Json.fromString("on")))
    .toMap

  private val all = Value.Present(ids.toList, on)

  private def leaf(v: ValueExpr) = LayoutNode.Component(
    "leaf",
    slots = Slots.values(Map("state" -> TemplateSlot(v)))
  )

  private def compared(op: Op, n: Int) =
    Conds.count(ids.toList, on, op, Json.fromInt(n))

  private val dashboard = Dashboard(
    Map(
      "leaf" -> TestCard("<b>{{state}}</b>"),
      "box" -> TestCard("<div>{{{children}}}</div>", regions = Set("children"))
    ),
    LayoutNode.Component(
      "box",
      slots = Slots.kids(
        leaf(ValueExpr(all, List(Step.Count))),
        leaf(compared(Op.Gt, 0)),
        leaf(compared(Op.Eq, Lights)),
        leaf(
          ValueExpr(
            all,
            List(
              Step.First(
                List(
                  SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc)
                )
              )
            )
          )
        )
      ),
      id = Some("root")
    )
  )
}
