package fh.view.runtime

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.history.Windows
import fh.view.fetch.{FetchRequest, FetchSnapshot, Staged}
import fh.view.model.*
import io.circe.Json
import io.circe.parser.decode

/** A slot's `valueWhile`: while it does not hold, the slot is `""`, its
  * transform does not run and its fetches are not read (#541).
  */
class ValueWhileSuite extends munit.FunSuite {

  private val history = FetchTemplate("sensor.left", Choice.Fixed(Windows.day))
  private val read = SlotRead(
    FetchRequest.History("sensor.left", Windows.day),
    Step.Json
  )
  private val answered = FetchSnapshot.of(
    Map(read -> Staged(7L, """{"points":[[0,0.0],[60000,101.0]]}"""))
  )

  // A comparison that names no entity reads the card's subject.
  private def above0(entity: Option[String]) =
    Conds.cmp("state", Op.Gt, Json.fromInt(0), entity)

  // The peak of the history: what the bar's whole reads.
  private def peak(valueWhile: Option[ValueExpr]) = TemplateSlot(
    ValueExpr(
      Value.Entity(Some("sensor.left"), Part.Whole),
      List(
        Step.Cel(
          "math.greatest(past.transformList(i, p, p[1]))",
          Map("past" -> ValueExpr(Value.Fetch(history)))
        )
      )
    ),
    valueWhile = valueWhile,
    signal = Some(SignalBind.Text)
  )

  private val bar = TestCard(
    """<b {{{of.bind}}}>{{of}}</b>"""
  )

  private def node(of: TemplateSlot) = LayoutNode.Component(
    card = "bar",
    slots = Slots.values(
      Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.left")),
        "of" -> of
      )
    )
  )

  private def dashboard(nodes: LayoutNode.Component*) = Dashboard(
    cards = Sets.cards ++ Map(
      "bar" -> bar,
      "col" -> TestCard(
        """<div>{{{children}}}</div>""",
        regions = Set(LayoutNode.DefaultRegion)
      )
    ),
    card = LayoutNode.Component(
      card = "col",
      slots = Slots.nodes(Map(LayoutNode.DefaultRegion -> nodes.toList))
    )
  )

  private def idOf(d: Dashboard, i: Int) = LayoutNode.childId(
    LayoutNode.rootId(d.card),
    LayoutNode.Step(LayoutNode.DefaultRegion, i),
    node(peak(None))
  )

  private def states(left: String, door: String = "off") = Map(
    "sensor.left" -> EntityState("sensor.left", left, Map.empty),
    "binary_sensor.door" -> EntityState("binary_sensor.door", door, Map.empty)
  )

  test("while it does not hold, no fetch is read and the slot is empty") {
    val d = dashboard(node(peak(Some(above0(None)))))
    assertEquals(d.validate(), Nil)
    val r = Renderer.create(d)
    assertEquals(
      r.fetchesForPage(Shared.of(states("0")), Map.empty),
      Nil
    )
    // Unanswered, and still renders: the transform never ran.
    assertEquals(
      r.signalsFor(idOf(d, 0), Shared.of(states("0")), FetchSnapshot.empty)
        .values
        .toList,
      List("")
    )
    assertEquals(
      r.fetchesForPage(Shared.of(states("46")), Map.empty),
      List(read)
    )
    assertEquals(
      r.signalsFor(idOf(d, 0), Shared.of(states("46")), answered).values.toList,
      List("101")
    )
  }

  test("one snapshot decides each thing once, for every reader of it") {
    // Marked, so a gate may hold past its version.
    val decided = new Decided(
      Shared.Marked(
        Shared.Numbers.of(0 until 64),
        Shared.Numbers.of(0 until 64)
      )
    )
    val snapshot = decided.at(StoreState(states("46"), 1L, SourceLog.empty))
    var runs = 0
    def ask(at: Shared) =
      at.gate(0, NodeId.derived("n"), Scope.Shared, Set.empty) { _ =>
        runs += 1; true
      }.holds
    // The step's, made once before the snapshot is published.
    val _ = decided.gates.once(0, snapshot.here)(
      Shared.Gated(true)
    )
    assert(ask(snapshot) && ask(snapshot))
    assertEquals(runs, 0)
    // The step's next, its frame dirtying nothing: carried, so it holds.
    val next = decided.advance(
      snapshot,
      Frame(Nil, StoreState(states("46"), 2L, SourceLog.empty), Nil),
      Shared.Dirty.none
    )
    assert(ask(next))
    assertEquals(runs, 0)
  }

  test("a set asks only for its present members, in the clause they are in") {
    def chart(e: String) = LayoutNode.Component(
      "chart",
      Slots.values(
        Map(
          "chart" -> TemplateSlot(
            ValueExpr(
              Value.Fetch(FetchTemplate(e, Choice.Fixed(Windows.day))),
              List(Step.Json, Step.JsonText)
            )
          )
        )
      )
    )
    val on = Some(Conds.cmp("state", Op.Eq, Json.fromString("on")))
    def clauses(cs: Sets.Clause*) = Sets.Member(cs.toList)
    val d = Dashboard(
      cards = Sets.cards ++ Map("chart" -> TestCard("<div>{{chart}}</div>")),
      card = Sets.node(
        candidates = List("light.a", "light.b"),
        members = Map(
          "light.a" -> clauses(
            Sets.Clause(on, chart("sensor.a_on")),
            Sets.Clause(None, chart("sensor.a_off"))
          ),
          // No clause matches while it is off: not a member.
          "light.b" -> clauses(Sets.Clause(on, chart("sensor.b_on")))
        )
      )
    )
    val r = Renderer.create(d)
    def asked(a: String, b: String) =
      r.fetchesForPage(
        Shared.of(
          Map(
            "light.a" -> EntityState("light.a", a, Map.empty),
            "light.b" -> EntityState("light.b", b, Map.empty)
          )
        ),
        Map.empty
      ).map { case SlotRead(FetchRequest.History(e, _), _, _) => e }
    assertEquals(asked("on", "off"), List("sensor.a_on"))
    assertEquals(asked("off", "on"), List("sensor.a_off", "sensor.b_on"))
  }

  test("CEL decides it as well, when an author writes CEL") {
    val cel =
      ValueExpr(
        Value.Entity(
          Some("sensor.left"),
          bypassUnavailable = false,
          part = Part.Whole
        ),
        List(Step.Cel("double(value.state) > 0.0"))
      )
    val d = dashboard(node(peak(Some(cel))))
    assertEquals(d.validate(), Nil)
    val r = Renderer.create(d)
    assertEquals(
      r.fetchesForPage(Shared.of(states("0")), Map.empty),
      Nil
    )
    assertEquals(
      r.fetchesForPage(Shared.of(states("46")), Map.empty),
      List(read)
    )
  }

  test("a condition on another entity wakes the slot") {
    // Through the gate: the entity dirties it, and its key, logged when it
    // moves, reaches the slot (plan step 6a). The dashboard's only gate is 0.
    val d = dashboard(node(peak(Some(above0(Some("binary_sensor.door"))))))
    val r = Renderer.create(d)
    assert(r.componentsFor("binary_sensor.door").isEmpty)
    assert(r.reads(List(SourceKey.Entity("binary_sensor.door"))))
    assert(r.sourceIndex.readersOrNull(SourceKey.Gate(0)) != null)
  }

  test("a slot without one keeps its own signal beside one that has it") {
    val d = dashboard(
      node(peak(None)),
      node(peak(Some(above0(None))))
    )
    val r = Renderer.create(d)
    val plain = r.signalsFor(idOf(d, 0), Shared.of(states("0")), answered)
    val gated = r.signalsFor(idOf(d, 1), Shared.of(states("0")), answered)
    assert(plain.keySet.intersect(gated.keySet).isEmpty, clue = (plain, gated))
    assertEquals(plain.values.toList, List("101"))
    assertEquals(gated.values.toList, List(""))
  }

  test("one that reads a fetch decides by the answer the server prepared") {
    val readsFetch = ValueExpr(
      Value.Cel(
        "size(past) > 1",
        Map("past" -> ValueExpr(Value.Fetch(history)))
      )
    )
    val d = dashboard(node(peak(Some(readsFetch))))
    assertEquals(d.validate(), Nil)
    val r = Renderer.create(d)
    def of(decided: String) =
      r.decide(reads =>
        cats.effect.IO.pure(
          FetchSnapshot.of(reads.map(_ -> Staged(1L, decided)).toMap)
        )
      )(run =>
        r.signalsFor(
          idOf(d, 0),
          // A session's, from the answers its view asks (plan step 4).
          Shared.of(states("46")).asking(run).viewing(Map.empty),
          answered
        ).values
          .toList
      ).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    assert(
      intercept[fh.view.FHError](
        r.signalsFor(
          idOf(d, 0),
          Shared.of(states("46")).viewing(Map.empty),
          answered
        )
      ).getMessage.contains("outside a run")
    )
    assertEquals(of("""{"points":[[0,0.0],[60000,101.0]]}"""), List("101"))
    assertEquals(of("""{"points":[[0,0.0]]}"""), List(""))
  }

  test("the build refuses one that is not a bool, or is once") {
    def errs(of: TemplateSlot) = dashboard(node(of)).validate().mkString("\n")
    assert(
      errs(
        peak(
          Some(
            ValueExpr(
              Value.Entity(Some("sensor.left"), Part.Whole),
              List(Step.Cel("value.state"))
            )
          )
        )
      )
        .contains("'of.valueWhile' is a boolean slot")
    )
    assert(
      errs(
        TemplateSlot(
          ValueExpr(
            Value.Entity(Some("sensor.left"), reads = Reads.Once)
          ),
          valueWhile = Some(above0(None))
        )
      ).contains("has a valueWhile — it would keep its first answer")
    )
  }

  test("its own CEL inputs are checked as a slot's are") {
    def gate(own: Map[String, ValueExpr]) = Some(
      ValueExpr(
        Value.Entity(Some("sensor.left"), Part.Whole),
        List(Step.Cel("double(value.state) > n", own))
      )
    )
    val one = ValueExpr(Value.Literal(Lit.Whole(1)))
    assertEquals(dashboard(node(peak(gate(Map("n" -> one))))).validate(), Nil)
    assert(
      dashboard(node(peak(gate(Map("n" -> one, "unread" -> one)))))
        .validate()
        .mkString("\n")
        .contains(
          "'of.valueWhile' has an input 'unread' its expression does not read"
        )
    )
  }

  test("the wire nests it as a value beside the slot's") {
    assertEquals(
      decode[TemplateSlot](
        """{"source": {"kind": "Entity"}, "valueWhile": {"source": {"kind": "Entity"}, "steps": [{"kind": "Cel", "src": "on"}]}}"""
      ).map(_.valueWhile.map(_.steps)),
      Right(Some(List(Step.Cel("on"))))
    )
  }
}
