package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, VarKey}
import fh.view.runtime.render.{Addressed, Patches, RenderCache, Renderer}
import fh.view.runtime.session.Reached
import fh.view.testkit.TestCard
import fh.view.testkit.DashboardBuilders.chosenBy
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.model.{
  Step,
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  SlotRead,
  FetchTemplate,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.fetch.FetchSnapshot
import fh.view.history.Windows
import fh.view.testkit.Slots
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** What a viewer's variables cost per request: `VarGraph.env` runs on each
  * pull, write, connect and page, and a write runs `Renderer.refusals`.
  * Measured against the pull it rides on, on [[RenderBench]]'s 200-leaf tree
  * under a root that declares `window`, the shape a top-level chooser gives:
  * every node is in scope. Building a map per node there cost 30 µs of a 46 µs
  * pull.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 1 -wi 5 -i 5 .*VarEnvBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
class VarEnvBench {
  import VarEnvBench.*

  private var renderer: Renderer = null
  private var st: Shared = null
  private var cache: RenderCache = null
  private val window = VarKey(NodeId.derived("root"), "window")

  @Setup(Level.Trial)
  def setup(): Unit = {
    st = Shared.of(RenderBench.states(RenderBench.Leaves + 1))
    renderer = TestRenderer(dashboard)
    cache = RenderCache.create.unsafeRunSync()
    println(s"\nnodes in scope: ${renderer.vars.env(Map.empty).size}")
    val asked = List.newBuilder[SlotRead]
    val sent = pull(asked ++= _).map(_.patch)
    if (FetchBench.morphs(sent) != 1 || asked.result().nonEmpty)
      sys.error(
        s"pullPlain is not one card and no read: $sent, ${asked.result()}"
      )
  }

  @Benchmark
  def env(bh: Blackhole): Unit =
    bh.consume(renderer.vars.env(Map(window -> "7d")))

  @Benchmark
  def refusals(bh: Blackhole): Unit =
    bh.consume(renderer.refusals(Map(window -> "7d")))

  /** A pull that moves one card and asks nothing: the cheapest thing `env`
    * rides on.
    */
  @Benchmark
  def pullPlain(bh: Blackhole): Unit = bh.consume(pull(_ => ()))

  private def pull(asked: List[SlotRead] => Unit): List[Addressed] =
    Patches
      .resume(
        renderer,
        cache,
        renderer
          .entitiesForNode(FetchBench.PlainId, st)
          .map(SourceKey.Entity(_)),
        st,
        reads => { asked(reads.toList); IO.pure(FetchSnapshot.empty) },
        reads => { asked(reads); IO.pure(FetchSnapshot.of(Map.empty)) },
        viewerOf(renderer.vars.env(Map(window -> "7d"))),
        Reached(0L, 0L)
      )
      .unsafeRunSync()
}

object VarEnvBench {

  private def chart(entity: String) =
    LayoutNode.Component(
      "chart",
      Slots.values(
        Map(
          "chart" -> TemplateSlot(
            ValueExpr(
              Value.Fetch(
                FetchTemplate(entity, chosenBy("window", Windows.presets))
              ),
              List(Step.Json, Step.JsonText)
            )
          )
        )
      )
    )

  def dashboard: Dashboard = Dashboard(
    cards = RenderBench.cards ++ Map(
      "chart" -> TestCard("<div>{{chart}}</div>")
    ),
    card = LayoutNode.Component(
      "col",
      slots = Slots.kids(
        (FetchBench.plain ::
          RenderBench.tree(RenderBench.Leaves, 4) ::
          List.tabulate(4)(i => chart(s"sensor.main_$i")))*
      ),
      id = Some("root"),
      vars = List(Dashboard.Declaration("window", Some("24h")))
    )
  )
}
