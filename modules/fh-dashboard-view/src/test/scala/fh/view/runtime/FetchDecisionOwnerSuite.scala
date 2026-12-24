package fh.view.runtime

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, Viewing}
import fh.view.runtime.homeassistant.{EntityState, HeldAnswer, StoreState}
import fh.view.runtime.render.{Patches, RenderCache, Renderer}
import fh.view.runtime.session.{Reached, SessionState}
import fh.view.fetch.{FetchKey, FetchSnapshot, Staged}
import fh.view.history.Windows
import fh.view.model.*
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Conds, Sets, Slots, TestCard}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite
import io.circe.Json

/** A `valueWhile` and a set over a fetch are the step's, worked out from the
  * answer the store holds (ADR 0034), and that answer is kept moving only while
  * a page shows a reader of it (ADR 0031).
  */
class FetchDecisionOwnerSuite extends HedgehogSuite {

  private def ask(sensor: String) =
    SlotAsk(FetchTemplate(sensor, Choice.Fixed(Windows.day)), Step.Json)

  // Holds while the sensor has any history.
  private def hasPast(sensor: String) = ValueExpr(
    Value.Cel(
      "size(past) > 0",
      Map("past" -> ValueExpr(Value.Fetch(ask(sensor).fetch)))
    )
  )

  private val some = """{"points":[[0,1.0],[60000,2.0]]}"""
  private val more = """{"points":[[0,1.0],[60000,2.0],[120000,3.0]]}"""
  private val none = """{"points":[]}"""

  private def gated(sensor: String, id: Option[String]) = LayoutNode.Component(
    "item",
    slots = Slots.values(
      Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal(sensor)),
        "label" -> TemplateSlot(
          ValueExpr(Value.Entity(Some(sensor), Part.State)),
          valueWhile = Some(hasPast(sensor))
        )
      )
    ),
    id = id
  )

  private def box(id: String, kids: LayoutNode*) =
    LayoutNode.Component("col", Slots.kids(kids*), id = Some(id))

  private def choosing(id: String, slot: Slot) = LayoutNode.Component(
    "col",
    Map(LayoutNode.DefaultRegion -> slot),
    id = Some(id)
  )

  private def isOn(entity: String) =
    Conds.cmp("state", Op.Eq, Json.fromString("on"), Some(entity))

  private def setWhile(guard: ValueExpr, inside: LayoutNode) = Sets.node(
    candidates = List("light.m"),
    members =
      Map("light.m" -> Sets.Member(List(Sets.Clause(Some(guard), inside))))
  )

  private def page(card: LayoutNode): Renderer = TestRenderer(
    Dashboard(
      cards = Sets.cards ++ Map(
        "item" -> TestCard("<i>{{label}}</i>"),
        "col" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set(LayoutNode.DefaultRegion)
        )
      ),
      card = card
    )
  )

  private def same[A](got: A, want: A): Unit =
    _root_.munit.Assertions.assert(got == want, s"$got is not $want")

  private val one = page(box("root", gated("sensor.a", Some("only"))))
  private val states =
    Map("sensor.a" -> EntityState("sensor.a", "1", Map.empty))
  private val card = NodeId.derived("only")

  private def first(r: Renderer = one): Shared =
    r.shared(StoreState(states, 1L, SourceLog.empty))

  private def roll(prev: Shared, json: Option[String]): Shared = {
    val read = ask("sensor.a").fixed
    one
      .step(
        prev,
        loggedFrame(
          Nil,
          StoreState(
            states,
            prev.version + 1,
            prev.log,
            answers = json.map(j => read.fetch -> HeldAnswer(j)).toMap
          ),
          List(SourceKey.Fetch(read.key))
        )
      )
      .next
  }

  private val number: Int =
    one.componentAt(card, first()).flatMap(_.slots("label").gate).get.number

  private def held(at: Shared): Option[Boolean] =
    Option(at.here.decided.gates.get(number, at.here)).map(_.nn.holds)

  private def logged(at: Shared): List[SourceKey] =
    at.derived.since(at.version).toList

  test("the step keeps it from the first answer, and logs only a change") {
    val start = first()
    same(held(start), None)
    val opened = roll(start, Some(some))
    same(held(opened) -> logged(opened), Some(true) -> List(gateKey))
    val equal = roll(opened, Some(more))
    same(held(equal) -> logged(equal), Some(true) -> Nil)
    val moved = roll(equal, Some(none))
    same(held(moved) -> logged(moved), Some(false) -> List(gateKey))
  }

  test("a dropped answer leaves it undecided, and is logged") {
    val opened = roll(first(), Some(some))
    val dropped = roll(opened, None)
    same(held(dropped) -> logged(dropped), None -> List(gateKey))
  }

  private def gateKey: SourceKey = SourceKey.Gate(number)

  test("a page showing what was dropped asks for it at its next pull") {
    val dropped = roll(roll(first(), Some(some)), None)
    var asked = 0
    val v = one.viewer(SessionState.on("d"), dropped)
    val sent = RenderCache.create
      .flatMap(
        Patches.resume(
          one,
          _,
          logged(dropped),
          dropped,
          reads =>
            IO {
              asked += 1
              FetchSnapshot.of(reads.map(_ -> Staged(1L, some)).toMap)
            },
          _ => IO.pure(FetchSnapshot.empty),
          v,
          Reached(dropped.version - 1, 0L)
        )
      )
      .unsafeRunSync()
    same(asked, 1)
    same(sent.exists(_.patch.toSse.render.contains(card)), true)
  }

  test("a page reads a fetch only its slot's valueWhile reads") {
    val at = first()
    val v = one.viewer(SessionState.on("d"), at)
    val html = one
      .decide(reads =>
        IO.pure(FetchSnapshot.of(reads.map(_ -> Staged(1L, some)).toMap))
      ) { run =>
        val view = at.asking(run).viewing(v)
        val _ = one.fetchesForPage(view, v.env)
        view
      }
      .map(one.renderBodyTraced(_, Viewing(FetchSnapshot.empty)).html)
      .unsafeRunSync()
    same(html.contains("<i>1</i>"), true)
  }

  // One reader in each kind of place a page can hide, each over its own fetch.
  private val places: List[(String, String)] = List(
    "plain" -> "sensor.a",
    "in_if" -> "sensor.b",
    "in_tab" -> "sensor.c",
    "in_set" -> "sensor.d",
    "in_tab_in_if" -> "sensor.e",
    "in_set_by_past" -> "sensor.f"
  )

  private def reader(id: String) = gated(places.toMap.apply(id), None)

  private val everywhere = page(
    LayoutNode.Component(
      "col",
      Slots.kids(
        reader("plain"),
        choosing("iff", Slots.iff(isOn("light.if"), reader("in_if"))),
        choosing(
          "tabs",
          Slots.tabs("tab", box("first"), reader("in_tab"))
        ),
        setWhile(isOn("light.m"), reader("in_set")),
        choosing(
          "outer",
          Slots.iff(
            isOn("light.if"),
            choosing(
              "inner",
              Slots.tabs("tab", box("other"), reader("in_tab_in_if"))
            )
          )
        ),
        // The set's own guard reads this one, so its host is a reader.
        box(
          "by_past",
          setWhile(hasPast("sensor.f"), reader("in_set_by_past"))
        )
      ),
      id = Some("root"),
      vars = declared("tab" -> "0")
    )
  )

  private val genScreen: Gen[(Boolean, Boolean, Boolean, Boolean)] =
    for {
      iff <- Gen.boolean
      tab <- Gen.boolean
      member <- Gen.boolean
      past <- Gen.boolean
    } yield (iff, tab, member, past)

  property(
    "a fetch is wanted exactly when the page drawn has a reader of it",
    _.copy(testLimit = SuccessCount(100))
  ) {
    for screen <- genScreen.forAll yield {
      val (iff, tab, member, past) = screen
      def light(id: String, on: Boolean) =
        id -> EntityState(id, if (on) "on" else "off", Map.empty)
      val states = places
        .map((id, s) => s -> EntityState(s, s"<$id>", Map.empty))
        .toMap + light("light.if", iff) + light("light.m", member)
      val at = everywhere.shared(
        StoreState(
          states,
          1L,
          SourceLog.empty,
          answers = places
            .map((id, s) =>
              ask(s).fixed.fetch -> HeldAnswer(
                if (id == "in_set_by_past" && !past) none else some
              )
            )
            .toMap
        )
      )
      val key = everywhere.vars.defaults.keys.head
      val s = SessionState
        .on("d")
        .copy(vars = Map(key -> (if (tab) "1" else "0")))
      val drawn = everywhere
        .renderBodyTraced(
          at.viewing(everywhere.viewer(s, at)),
          Viewing(FetchSnapshot.empty)
        )
        .html
      Result.all(places.map { (id, sensor) =>
        val fetch: FetchKey = ask(sensor).fixed.key
        // Its set's host stays though the member it guards is hidden.
        val shown = id == "in_set_by_past" || drawn.contains(s"&lt;$id&gt;")
        (everywhere.showsReader(SourceKey.Fetch(fetch), s, at) ==== shown)
          .log(s"$id in $screen")
      })
    }
  }
}
