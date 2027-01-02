package fh.view.runtime

import fh.view.history.{HistoryFetch}
import fh.view.runtime.decide.{
  Decisions,
  Field,
  Shared,
  SourceKey,
  SourceLog,
  VarKey
}
import fh.view.runtime.homeassistant.StoreState
import fh.view.runtime.render.Renderer
import fh.view.history.Windows
import fh.view.model.*
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Conds, Sets, Slots, TestCard}
import io.circe.Json

import scala.collection.immutable.BitSet

/** The source index holds slots: a key reaches each slot that reads it, by what
  * the slot moves. One test per behaviour that moved with it.
  */
class SlotEntriesSuite extends munit.FunSuite {

  private val cards = Sets.cards ++ Map(
    "leaf" -> TestCard("<b>{{state}}</b>"),
    "both" -> TestCard(
      "<span>{{name}}</span><b {{{level.bind}}}>{{level}}</b>"
    ),
    "box" -> TestCard("<div>{{{children}}}</div>", regions = Set("children"))
  )

  private def box(id: String, kids: LayoutNode*) =
    LayoutNode.Component("box", slots = Slots.kids(kids*), id = Some(id))

  private def firstChild(parent: String, child: LayoutNode): NodeId =
    LayoutNode.childId(
      NodeId.derived(parent),
      LayoutNode.Step(LayoutNode.DefaultRegion, 0),
      child
    )

  private def owe(r: Renderer, key: SourceKey): Decisions.Owed =
    r.owedBy(List(key), BitSet.empty, Shared.of(Map.empty))

  private def state(id: String) = SourceKey.Field(id, Field.State)

  test("a fetch slot's own valueWhile wakes its card") {
    val history = HistoryFetch("sensor.t", Choice.Fixed(Windows.day))
    val chart = LayoutNode.Component(
      "leaf",
      slots = Slots.values(
        Map(
          "state" -> TemplateSlot(
            ValueExpr(Value.Fetch(history), List(Step.Json, Step.JsonText)),
            valueWhile = Some(
              Conds.cmp("state", Op.Eq, Json.fromString("on"), Some("switch.g"))
            )
          )
        )
      )
    )
    val root = box("root", chart)
    val r = TestRenderer(Dashboard(cards, root))
    // The key is the gate's alone; the card reads the gate's key, which its
    // owner logs when the gate moves.
    val card = firstChild("root", chart)
    val gate = r
      .componentAt(card, Shared.of(Map.empty))
      .flatMap(_.slots("state").gate)
      .get
    assert(r.reads(List(state("switch.g"))))
    assert(owe(r, state("switch.g")).cards.isEmpty)
    val owed = owe(r, SourceKey.Gate(gate.number))
    assert(owed.cards.get(card).nn.html, clue = owed.cards)
  }

  test(
    "an attribute no guard reads dirties no set, whose own key reaches its host"
  ) {
    val member = LayoutNode.Component(
      "leaf",
      slots = Slots.values(
        Map("state" -> TemplateSlot(ValueExpr(Value.Entity(Some("light.a")))))
      )
    )
    val set = Sets.node(
      candidates = List("light.a"),
      members = Map(
        "light.a" -> Sets.Member(
          List(
            Sets.Clause(
              Some(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
              member
            )
          )
        )
      )
    )
    val r = TestRenderer(Dashboard(cards, box("root", set)))
    val decided = r
      .shared(StoreState(Map.empty, 1L, SourceLog.empty))
      .here
      .decided
    def dirties(key: SourceKey) = decided.dirtiedBy(List(key)).sets.nonEmpty
    assert(!dirties(SourceKey.Field("light.a", Field.Attr("linkquality"))))
    assert(dirties(state("light.a")))
    assert(dirties(SourceKey.Entity("light.a")))
    // Its owner logs it when it moves.
    assert(owe(r, state("light.a")).hosts.isEmpty)
    assert(owe(r, SourceKey.Set(0)).hosts.nonEmpty)
  }

  test("a card whose HTML reads a variable is matched by key") {
    val both = LayoutNode.Component(
      "both",
      slots = Slots.values(
        Map(
          "name" -> TemplateSlot(ValueExpr(Value.Var("window"))),
          "level" -> TemplateSlot(
            ValueExpr(Value.Entity(Some("sensor.x"))),
            signal = Some(SignalBind.Text)
          )
        )
      )
    )
    val panel = LayoutNode.Component(
      "box",
      slots = Slots.kids(both),
      vars = declared("window" -> "24h"),
      id = Some("panel")
    )
    val r = TestRenderer(Dashboard(cards, panel))
    val id = firstChild("panel", both)
    val byEntity = owe(r, state("sensor.x")).cards.get(id)
    assert(byEntity != null, "the signal slot reads it")
    assert(!byEntity.nn.html, "no slot in its HTML reads sensor.x")
    assertEquals(byEntity.nn.signals, List("level"))
    val byVar =
      owe(r, SourceKey.Var(VarKey(NodeId.derived("panel"), "window"))).cards
        .get(id)
    assert(byVar != null && byVar.nn.html)
  }
}
