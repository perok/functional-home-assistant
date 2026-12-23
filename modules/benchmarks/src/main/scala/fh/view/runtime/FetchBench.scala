package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, Viewing}
import fh.view.runtime.render.{
  Addressed,
  Patch,
  Patches,
  RenderCache,
  Renderer,
  Sink,
  VarEnv
}
import fh.view.runtime.session.{Reached, SessionState}
import fh.view.testkit.TestCard
import api.homeassistant.ws.domain.{HistoryPoint, StatisticsPeriod}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.history.{History, SeriesSource}
import fh.view.model.{
  SlotType,
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  FetchTemplate,
  Choice,
  SlotAsk,
  SlotRead,
  Step,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.fetch.{FetchIdentity, FetchResolver, FetchSnapshot}
import fh.view.testkit.DashboardBuilders.declared
import fh.view.history.Windows
import fh.view.testkit.Slots
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.time.Instant
import java.util.concurrent.TimeUnit

/** What charts cost the render paths, WARM — every fetch and drawing already
  * cached, which is the steady state a live page sits in. [[RenderBench]]'s
  * dashboard plus four charts in the body and four in a selected tab.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 1 -wi 5 -i 5 .*FetchBench.*'
  * }}}
  *
  *   - `pullPlain` — a live pull that moves one card, nothing open: asks
  *     nothing.
  *   - `pullChart` — a pull that renders one body chart.
  *   - `pagePrepass` — resolving a page's eight reads.
  *   - `pageWithCharts` — that, plus the page walk.
  *   - `shown` — whether a page shows a reader of a fetch, as a roll asks per
  *     open page: one in the selected tab.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
class FetchBench {
  import FetchBench.*

  private var renderer: Renderer = null
  private var resolver: FetchResolver = null
  private var st: Shared = null
  // `st` as a viewer on the declared tab sees it: its panel is open.
  private var tabOpen: (Shared, VarEnv) = null
  private var cache: RenderCache = null
  private val asOf = Instant.parse("2026-09-24T12:00:00Z")

  @Setup(Level.Trial)
  def setup(): Unit = {
    st = Shared.of(RenderBench.states(RenderBench.Leaves + 1))
    renderer = TestRenderer(dashboard)
    val tabEnv = renderer.vars.env(Map.empty)
    tabOpen = (st.viewing(tabEnv), tabEnv)
    resolver = (for {
      history <- History.create(
        new SeriesSource {
          def raw(start: Instant, end: Instant, entityId: String) =
            IO.pure(
              List.tabulate(200)(i =>
                HistoryPoint("1.0", start.plusSeconds(i * 60L))
              )
            )
          def statistics(
              start: Instant,
              end: Instant,
              entityId: String,
              period: StatisticsPeriod
          ) = IO.pure(Nil)
        },
        // Fixed, so a bucket never rolls mid-run and the warm stays warm.
        now = IO.pure(asOf)
      )
      r <- FetchResolver.create(history, IO.pure((_, _) => IO.pure(Svg)))
    } yield r).unsafeRunSync()
    cache = RenderCache.create.unsafeRunSync()
    // Warm: every read drawn once.
    val _ = answer(renderer.fetchesForPage(tabOpen._1, tabOpen._2))
      .unsafeRunSync()
    checkPremises()
  }

  private def checkPremises(): Unit = {
    def pulled(keys: List[SourceKey]) = {
      val asked = List.newBuilder[SlotRead]
      val sent = pull(keys, asked ++= _)
      (sent.map(_.patch), asked.result())
    }
    val (plain, plainAsked) = pulled(plainKeys)
    if (morphs(plain) != 1 || plainAsked.nonEmpty)
      sys.error(s"pullPlain is not one card and no read: $plain, $plainAsked")
    val (chart, chartAsked) = pulled(chartKeys)
    if (morphs(chart) != 1 || chartAsked.distinct.sizeIs != 1)
      sys.error(s"pullChart is not one card and one read: $chart, $chartAsked")
    val page = renderer.fetchesForPage(tabOpen._1, tabOpen._2)
    if (page.distinct.sizeIs != 8)
      sys.error(s"a page asks ${page.distinct.size} reads, not 8")
    if (!renderer.showsReader(inTab, session, st))
      sys.error("shown: the selected tab shows no reader of its fetch")
  }

  // Snapshots.answer's shape: an empty set asks nothing.
  private def answer(reads: List[SlotRead]): IO[FetchSnapshot] =
    if (reads.isEmpty) IO.pure(FetchSnapshot.of(Map.empty))
    else
      FetchSnapshot.resolve(
        resolver,
        reads,
        Map.empty,
        FetchIdentity.Instance
      )

  private def plainKeys: List[SourceKey] =
    renderer.entitiesForNode(PlainId, st).map(SourceKey.Entity(_))

  private def pull(
      keys: List[SourceKey],
      asked: List[SlotRead] => Unit = _ => ()
  ): List[Addressed] =
    Patches
      .resume(
        renderer,
        cache,
        keys,
        st,
        reads => { asked(reads.toList); answer(reads.toList) },
        reads => { asked(reads); answer(reads) },
        viewerOf(Map.empty),
        Reached(0L, 0L)
      )
      .unsafeRunSync()

  @Benchmark
  def pullPlain(bh: Blackhole): Unit = bh.consume(pull(plainKeys))

  @Benchmark
  def pullChart(bh: Blackhole): Unit = bh.consume(pull(chartKeys))

  @Benchmark
  def pagePrepass(bh: Blackhole): Unit =
    bh.consume(
      answer(renderer.fetchesForPage(tabOpen._1, tabOpen._2))
        .unsafeRunSync()
    )

  private val session = SessionState.initial
  private val inTab = fetchOf("sensor.tab_0")

  @Benchmark
  def shown(bh: Blackhole): Unit =
    bh.consume(renderer.showsReader(inTab, session, st))

  @Benchmark
  def pageWithCharts(bh: Blackhole): Unit = {
    val f =
      answer(renderer.fetchesForPage(tabOpen._1, tabOpen._2))
        .unsafeRunSync()
    bh.consume(
      renderer.renderPageInto(
        Sink.buffer(renderer.pageBytesHint),
        tabOpen._1,
        Viewing(f)
      )
    )
  }
}

object FetchBench {

  // About the size of a real ECharts drawing.
  val Svg: String = "<svg>" + ("<path d=\"M0 0L1 1\"/>" * 250) + "</svg>"

  val PlainId: NodeId = NodeId.derived("plain")

  private def fetchOf(entity: String): SourceKey =
    SourceKey.Fetch(
      SlotAsk(
        FetchTemplate(entity, Choice.Fixed(Windows.day)),
        Step.Json
      ).fixed.key
    )

  // A chart's change arrives as its fetch, never as an entity.
  private val chartKeys: List[SourceKey] = List(fetchOf("sensor.main_0"))

  def morphs(sent: List[Patch]): Int =
    sent.count { case _: Patch.Morph => true; case _ => false }

  // An entity no leaf of the tree reads, so its pull moves this card alone.
  def plain: LayoutNode =
    RenderBench
      .leaf(signals = true)(RenderBench.Leaves)
      .copy(id = Some("plain"))

  private def chart(entity: String) =
    LayoutNode.Component(
      "chart",
      Slots.values(
        Map(
          "chart" -> TemplateSlot(
            ValueExpr(
              Value.Fetch(FetchTemplate(entity, Choice.Fixed(Windows.day))),
              List(Step.Chart())
            ),
            `type` = SlotType.TextRaw
          )
        )
      )
    )

  def dashboard: Dashboard = Dashboard(
    cards = RenderBench.cards ++ Map(
      "chart" -> TestCard("<div>{{{chart}}}</div>"),
      "host" -> TestCard(
        """{{{panel}}}""",
        regions = Set("panel")
      )
    ),
    card = LayoutNode.Component(
      "col",
      slots = Slots.kids(
        (plain ::
          RenderBench.tree(RenderBench.Leaves, 4) ::
          List.tabulate(4)(i => chart(s"sensor.main_$i")) ++
          List(
            LayoutNode.Component(
              "host",
              Map(
                "panel" -> Slots.tabs(
                  "tab",
                  LayoutNode.Component(
                    "col",
                    slots = Slots.kids(
                      List.tabulate(4)(i => chart(s"sensor.tab_$i"))*
                    )
                  )
                )
              ),
              id = Some("tabs"),
              vars = declared("tab" -> "0")
            )
          ))*
      )
    )
  )
}
