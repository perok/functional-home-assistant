package fh.view.runtime

import fh.view.history.{HistoryFetch, HistoryRequest}
import fh.view.runtime.decide.{Shared, SourceKey, VarKey}
import fh.view.fetch.FetchKey
import fh.view.history.{ChartStyle, Window, Windows}
import fh.view.model.*
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{DashboardBuilders, Sets, Slots, TestCard}
import io.github.iltotore.iron.autoRefine

/** A fetch's source key is its declaration (ADR 0031): worked out at compile,
  * each variable its window reads resolved to where it is declared, shared by
  * every reader declaring it alike.
  */
class FetchKeySuite extends munit.FunSuite {

  private val chosen: Choice[Window] =
    DashboardBuilders.chosenBy("window", Windows.presets)

  private def chart(window: Choice[Window] = chosen) =
    LayoutNode.Component(
      "chart",
      slots = Slots.values(
        Map(
          "chart" -> TemplateSlot(
            ValueExpr(
              Value.Fetch(HistoryFetch("sensor.t", window)),
              List(Step.Chart(ChartStyle(width = 600)))
            ),
            `type` = SlotType.TextRaw
          )
        )
      )
    )

  private def named(id: String, window: String, kids: LayoutNode*) =
    LayoutNode.Component(
      "box",
      slots = Slots.kids(kids*),
      vars = declared("window" -> window),
      id = Some(id)
    )

  private def dash(root: LayoutNode, slug: String = "a") =
    Dashboard(
      cards = Sets.cards ++ Map(
        "chart" -> TestCard("<div>{{{chart}}}</div>"),
        "box" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set("children")
        )
      ),
      card = root,
      slug = slug
    )

  private def keys(d: Dashboard, env: Map[VarKey, String] = Map.empty) = {
    val r = TestRenderer(d)
    r.fetchesForPage(Shared.of(Map.empty), r.vars.env(env)).map(_.key)
  }

  private def declaredAt(slug: String, node: String) =
    FetchKey.Declared(slug, NodeId.derived(node), "window")

  private val content = HistoryFetch("sensor.t", chosen).key

  test("a window written down is closed: its key is its request") {
    val d = dash(chart(Choice.Fixed(Windows.day)))
    val key =
      FetchKey.Closed(HistoryRequest("sensor.t", Windows.day))
    assertEquals(keys(d), List(key))
    assert(TestRenderer(d).sourceIndex.reads(SourceKey.Fetch(key)))
  }

  test("a chosen window is open: its variable named by its declaration") {
    val d = dash(named("panel", "24h", chart()))
    val key = FetchKey.Open(content, List(declaredAt("a", "panel")))
    val panel = VarKey(NodeId.derived("panel"), "window")
    // Whatever the viewer picks, the key is the declaration's.
    assertEquals(keys(d), List(key))
    assertEquals(keys(d, Map(panel -> "7d")), List(key))
    assert(TestRenderer(d).sourceIndex.reads(SourceKey.Fetch(key)))
  }

  test("a shadowing declaration is a key of its own") {
    val d = dash(named("panel", "24h", chart(), named("inner", "1h", chart())))
    assertEquals(
      keys(d).toSet,
      Set(
        FetchKey.Open(content, List(declaredAt("a", "panel"))),
        FetchKey.Open(content, List(declaredAt("a", "inner")))
      )
    )
  }

  test(
    "equal declarations are one key in every dashboard; a variable's is not"
  ) {
    val fixed = chart(Choice.Fixed(Windows.day))
    assertEquals(keys(dash(fixed, "a")), keys(dash(fixed, "b")))
    val picked = named("panel", "24h", chart())
    assertNotEquals(keys(dash(picked, "a")), keys(dash(picked, "b")))
  }
}
