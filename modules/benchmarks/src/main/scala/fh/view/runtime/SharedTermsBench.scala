package fh.view.runtime

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fh.view.fetch.FetchSnapshot
import fh.view.model.*
import fh.view.testkit.{Conds, Sets, Slots, TestCard}
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** A list both shown and counted (#787): over [[Lights]] lights, a set with two
  * clauses (bright, else dim) under `where on && brightness > 0`, ordered
  * brightest first, beside a count, an any and a `first()` over the same
  * `where` and ordering, read by [[Sessions]] sessions. Today each runs its own
  * guard and order terms per candidate; sharing them is what #787 would save.
  *
  *   - `toggled` — a light goes on or off: it enters or leaves the set, and the
  *     count moves.
  *   - `dimmed` — a light's brightness moves across the clauses' line and in
  *     the order.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
class SharedTermsBench {
  import SharedTermsBench.*

  private val renderer = Renderer.create(dashboard)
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

  // Across the bright line and back, a place in the order each way.
  private def dim(): EntityState = {
    turn += 1
    light(ids(2), on = true, if (turn % 2 == 0) 10 else 90)
  }

  @Setup(Level.Trial)
  def check(): Unit = {
    val moved = pull(step(toggle()))
    if (moved.exists(_.isEmpty))
      sys.error(s"a toggle reaches the set and the count; got $moved")
    val _ = step(toggle())
  }

  @Benchmark
  def toggled(bh: Blackhole): Unit = bh.consume(pull(step(toggle())))

  @Benchmark
  def dimmed(bh: Blackhole): Unit = bh.consume(pull(step(dim())))
}

object SharedTermsBench {
  final val Lights = 100
  final val Sessions = 10

  private val ids = Vector.tabulate(Lights)(i => s"light.l_$i")

  private def light(id: String, on: Boolean, level: Int) =
    EntityState(
      id,
      if (on) "on" else "off",
      Map("brightness" -> Json.fromInt(level))
    )

  private val isOn = Conds.cmp("state", Op.Eq, Json.fromString("on"))
  private val lit = Conds.cmp("attr:brightness", Op.Gt, Json.fromInt(0))
  private val bright = Conds.cmp("attr:brightness", Op.Gt, Json.fromInt(50))

  // As `query.pkl` writes them: the count's guard `foldAll(where)`, a
  // clause's `foldAll(where :+ clause)`, flattened.
  private val where = Conds.and(List(isOn, lit))
  private val when = ids.map(_ -> where).toMap

  private val order =
    List(SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc))

  private def leaf(v: ValueExpr) = LayoutNode.Component(
    "leaf",
    slots = Slots.values(Map("state" -> TemplateSlot(v)))
  )

  private def member(id: String, look: String) = LayoutNode.Component(
    look,
    slots = Slots.values(
      Map("state" -> TemplateSlot(ValueExpr(Value.Entity(Some(id)))))
    )
  )

  private val set = Sets.node(
    candidates = ids.toList,
    orderBy = order,
    members = ids
      .map(id =>
        id -> Sets.Member(
          List(
            Sets.Clause(
              Some(Conds.and(List(isOn, lit, bright))),
              member(id, "bright")
            ),
            Sets.Clause(Some(where), member(id, "leaf"))
          )
        )
      )
      .toMap
  )

  private val dashboard = Dashboard(
    Sets.withCard(
      Map(
        "leaf" -> TestCard("<b>{{state}}</b>"),
        "bright" -> TestCard("<i>{{state}}</i>"),
        "box" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set("children")
        )
      )
    ),
    LayoutNode.Component(
      "box",
      slots = Slots.kids(
        set,
        leaf(ValueExpr(Value.Present(ids.toList, when), List(Step.Count))),
        leaf(Conds.count(ids.toList, when, Op.Gt, Json.fromInt(0))),
        leaf(
          ValueExpr(Value.Present(ids.toList, when), List(Step.First(order)))
        )
      ),
      id = Some("root")
    )
  )
}
