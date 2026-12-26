package fh.view.runtime

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.runtime.decide.{
  SessionDecisions,
  Shared,
  SourceKey,
  SourceLog,
  Viewer
}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateStore,
  StoreState
}
import fh.view.runtime.render.{Patches, RenderCache, Renderer, Send}
import fh.view.runtime.session.Reached
import fh.view.fetch.FetchSnapshot
import fh.view.model.*
import fh.view.testkit.{Conds, Sets, Slots}
import fh.view.testkit.DashboardBuilders.declared
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** One frame moving `touched` of [[Lights]] lights in a set ordered by
  * brightness, then one session's pull of it: the touched fold
  * (`MemberGraph.folded`) at the size of a bulk change. `owner`: the step folds
  * the set, or the session does, its guard reading a variable. Each op moves
  * them and the next moves them back.
  *
  *   - `scatter` — spread over the set, each to its mirror place.
  *   - `cross` — the brightest `touched` drop together below the one after
  *     them, which stands still: the fewest moves are that one alone.
  *
  * Setup prints the patches a pull sends, so `cross` shows what the fold costs
  * on the wire as well as in time.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 1 -wi 5 -i 5 -prof gc .*BulkFoldBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
class BulkFoldBench {
  import BulkFoldBench.*

  @Param(Array("1", "16", "64"))
  var touched: Int = 0

  @Param(Array("scatter", "cross"))
  var shape: String = ""

  @Param(Array("step", "session"))
  var owner: String = ""

  private var renderer: Renderer = null
  private val cache = RenderCache.create.unsafeRunSync()
  private var states: Map[String, EntityState] = Map.empty
  private var log = SourceLog.empty
  private var snap: Shared = null
  private var decisions = SessionDecisions.none
  private var version = 0L
  private var away: List[EntityState] = Nil
  private var home: List[EntityState] = Nil
  private var out = false

  @Setup(Level.Trial)
  def setup(): Unit = {
    renderer = TestRenderer(dashboard(owner == "session"))
    states = ids.indices.map(i => ids(i) -> light(i, level(i))).toMap
    snap = renderer.shared(StoreState(states, 0L, log))
    val moved =
      if (shape == "cross")
        List.tabulate(touched)(i => i -> (Gap * (Lights - touched) - 1 - i))
      else
        List.tabulate(touched) { j =>
          val i = j * (Lights / touched)
          i -> (level(Lights - 1 - i) - 1)
        }
    away = moved.map((i, b) => light(i, b))
    home = moved.map((i, _) => light(i, level(i)))
    // A session decides its set at its first read, so its first op fills.
    val _ = (op(), op())
    val there = op()
    val back = op()
    def kinds(sent: Send) =
      sent.html.groupMapReduce(_.productPrefix)(_ => 1)(_ + _) +
        ("values" -> sent.signals.size)
    println(
      s"BulkFoldBench $owner $shape $touched: away ${kinds(there)}, back ${kinds(back)}"
    )
    if (there.isEmpty || back.isEmpty) sys.error("an op moved nothing")
  }

  private def op(): Send = {
    out = !out
    val now = if (out) away else home
    val keys = now.flatMap(s =>
      StateStore.moved(renderer.watched, states.get(s.entityId), s, None)
    )
    states = states ++ now.map(s => s.entityId -> s)
    version += 1
    log = log.written(keys, version)
    snap = renderer
      .step(snap, Frame(Nil, StoreState(states, version, log), keys))
      .next
    pull(keys ++ snap.derived.since(version))
  }

  private def pull(keys: List[SourceKey]): Send = {
    val viewer = new Viewer(
      Map.empty,
      renderer.held(decisions, SourceLog.empty, snap),
      version
    )
    val owed = Patches
      .resume(
        renderer,
        cache,
        keys,
        snap,
        _ => IO.pure(FetchSnapshot.empty),
        _ => IO.pure(FetchSnapshot.of(Map.empty, Map.empty)),
        viewer,
        Reached(version - 1L, version - 1L)
      )
      .unsafeRunSync()
    decisions = viewer.result
    owed
  }

  @Benchmark
  def fold(bh: Blackhole): Unit = bh.consume(op())
}

object BulkFoldBench {
  final val Lights = 200

  // Brightness steps between neighbours, room for a run to drop between two.
  private final val Gap = 1000

  private val ids = Vector.tabulate(Lights)(RenderBench.entityId)

  // Brightest first: light `i` is `i`th.
  private def level(i: Int) = Gap * (Lights - i)

  private def light(i: Int, brightness: Int) =
    EntityState(ids(i), "on", Map("brightness" -> Json.fromInt(brightness)))

  private val byBrightness =
    List(SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc))

  // `mode == "a"` or on: every light passes, but the set reads a variable.
  private val viewerGuard = ValueExpr(
    Value.List(
      ValueType.Bool,
      List(
        ValueExpr(
          Value.Var("mode"),
          List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("a"))))
        ),
        Conds.cmp("state", Op.Eq, Json.fromString("on"))
      )
    ),
    List(Step.AnyOf)
  )

  private def dashboard(session: Boolean) = Dashboard(
    RenderBench.cards,
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = ids.toList,
          orderBy = byBrightness,
          members = ids.indices
            .map(i =>
              ids(i) -> Sets.Member(
                List(
                  Sets.Clause(
                    Option.when(session)(viewerGuard),
                    RenderBench.leaf(signals = false)(i)
                  )
                )
              )
            )
            .toMap
        )
      ),
      id = Some("root"),
      vars = declared("mode" -> "a")
    )
  )
}
