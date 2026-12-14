package fh.view.runtime

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.fetch.{FetchSnapshot, Staged}
import fh.view.history.Windows
import fh.view.model.*
import fh.view.testkit.{Sets, Slots, TestCard}

/** A `valueWhile` reading a fetch is each session's (plan step 4): its owner
  * makes it from the answers its view asks, so a published snapshot keeps none,
  * and a tick that leaves it equal keeps its number.
  */
class FetchDecisionOwnerSuite extends munit.FunSuite {

  private val history = FetchTemplate("sensor.a", Choice.Fixed(Windows.day))
  private val asked = SlotAsk(history, Step.Json).fixed

  // Holds while the sensor has any history.
  private val hasPast = ValueExpr(
    Value.Cel("size(past) > 0", Map("past" -> ValueExpr(Value.Fetch(history))))
  )

  private val some = """{"points":[[0,1.0],[60000,2.0]]}"""
  private val more = """{"points":[[0,1.0],[60000,2.0],[120000,3.0]]}"""
  private val none = """{"points":[]}"""

  private val gatedNode = LayoutNode.Component(
    "item",
    slots = Slots.values(
      Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
        "label" -> TemplateSlot(
          ValueExpr(Value.Entity(Some("sensor.a"), Part.State)),
          valueWhile = Some(hasPast)
        )
      )
    )
  )

  private val d = Dashboard(
    cards = Sets.cards ++ Map(
      "item" -> TestCard("<i>{{label}}</i>"),
      "col" -> TestCard(
        "<div>{{{children}}}</div>",
        regions = Set(LayoutNode.DefaultRegion)
      )
    ),
    card = LayoutNode.Component(
      "col",
      Slots.nodes(Map(LayoutNode.DefaultRegion -> List(gatedNode)))
    )
  )

  private val r = Renderer.create(d)

  private val card = LayoutNode.childId(
    LayoutNode.rootId(d.card),
    LayoutNode.Step(LayoutNode.DefaultRegion, 0),
    gatedNode
  )

  private val states =
    Map("sensor.a" -> EntityState("sensor.a", "1", Map.empty))

  private def gate(at: Shared): Fetching.Gate =
    r.componentAt(card, at).flatMap(_.slots("label").gate).get

  /** The session's owner reads the gate at `at`, its fetch answered `json`. */
  private def read(
      s: SessionState,
      at: Shared,
      json: String
  ): (Shared.Gated, SessionState) = {
    val v = r.viewer(s, at)
    val got = r
      .decide(reads =>
        IO.pure(FetchSnapshot.of(reads.map(_ -> Staged(1L, json)).toMap))
      )(run => r.gated(gate(at), card, at.asking(run).viewing(v)))
      .unsafeRunSync()
    (got, s.copy(decisions = v.result))
  }

  private def tick(prev: Shared): Shared = {
    val version = prev.version + 1
    val keys = List(SourceKey.Fetch(asked.key))
    r.step(
      prev,
      loggedFrame(Nil, StoreState(states, version, prev.log), keys)
    ).next
  }

  test("the session's owner keeps it; the published snapshot holds none") {
    val first = r.shared(StoreState(states, 1L, SourceLog.empty))
    val n = gate(first).number
    val (got, s) = read(SessionState.initial, first, some)
    assert(got.holds)
    assertEquals(first.here.decided.gates.get(n, first.here), null)
    assertEquals(s.decisions.gates.get((n, card)), Some(got))
  }

  test(
    "a tick that leaves it equal keeps its number; one that moves it does not"
  ) {
    val first = r.shared(StoreState(states, 1L, SourceLog.empty))
    val (made, s1) = read(SessionState.initial, first, some)
    val second = tick(first)
    val (equal, s2) = read(s1, second, more)
    assert(equal.holds)
    assertEquals(equal.since, made.since)
    val third = tick(second)
    val (moved, _) = read(s2, third, none)
    assert(!moved.holds)
    assertEquals(moved.since, Reached(third.version, 0L))
  }
}
