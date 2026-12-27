package fh.view.runtime

import fh.view.runtime.decide.{
  SessionDecisions,
  Shared,
  SourceKey,
  SourceLog,
  Viewer,
  Viewing
}
import fh.view.runtime.homeassistant.{
  EntityState,
  HeldAnswer,
  StateChange,
  StoreState
}
import fh.view.runtime.render.{Patches, RenderCache, Renderer}
import fh.view.runtime.session.Reached
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.DashboardBuilders

import fh.view.testkit.TestCard
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.FHError
import fh.view.fetch.{FetchSnapshot, Staged}
import fh.view.history.Windows
import fh.view.model.*

import scala.collection.immutable.ListMap
import scala.collection.mutable.ListBuffer

/** A decision made outside a render reads a fetch: a set's clause and order, a
  * state pick, a `valueWhile` and a press decide by its answer, which the
  * server prepares before any of them is made.
  */
class DecisionFetchSuite extends munit.FunSuite {

  private val history = FetchTemplate("sensor.left", Choice.Fixed(Windows.day))
  private def past(f: FetchTemplate = history) =
    Map("past" -> ValueExpr(Value.Fetch(f)))

  // Holds while the sensor has any history.
  private val hasPast = ValueExpr(Value.Cel("size(past) > 0", past()))

  private val some = """{"points":[[0,1.0],[60000,2.0]]}"""
  private val empty = """{"points":[]}"""

  /** Every read a run asks, answered with `json`; each batch noted. */
  private def answering(
      json: String,
      asked: ListBuffer[Set[SlotRead]] = ListBuffer.empty
  ): Set[SlotRead] => IO[FetchSnapshot] = answeringBy(_ => json, asked)

  private def answeringBy(
      json: SlotRead => String,
      asked: ListBuffer[Set[SlotRead]]
  ): Set[SlotRead] => IO[FetchSnapshot] = reads =>
    IO {
      asked += reads
      FetchSnapshot.of(reads.map(r => r -> Staged(1L, json(r))).toMap)
    }

  private def pastOf(entity: String) =
    FetchTemplate(entity, Choice.Fixed(Windows.day))
  private def readOf(entity: String) =
    SlotAsk(pastOf(entity), Step.Json).fixed
  private def hasPastOf(entity: String) =
    ValueExpr(Value.Cel("size(past) > 0", past(pastOf(entity))))
      .copy(dependsOn = List(entity))

  private def col(kids: LayoutNode*) = LayoutNode.Component(
    "col",
    slots = Slots.nodes(Map(LayoutNode.DefaultRegion -> kids.toList))
  )

  /** `inside`, shown while `when` holds. */
  private def guarded(when: ValueExpr, inside: LayoutNode) =
    Sets.node(
      candidates = List("sensor.a"),
      members = Map(
        "sensor.a" -> Sets.Member(
          List(Sets.Clause(Some(when), inside))
        )
      )
    )

  private val unasked: Set[SlotRead] => IO[FetchSnapshot] =
    reads => IO(fail(s"asked for $reads"))

  private def item(label: String) = LayoutNode.Component(
    "item",
    slots = Slots.values(Map("label" -> TemplateSlot(ValueExpr.literal(label))))
  )

  private def dashboard(kids: LayoutNode*) = Dashboard(
    cards = Sets.cards ++ Map(
      "item" -> TestCard("<i>{{label}}</i>"),
      "call" -> TestCard("""<button data-call="{{{tap.callId}}}"></button>"""),
      "col" -> TestCard(
        "<div>{{{children}}}</div>",
        regions = Set(LayoutNode.DefaultRegion)
      )
    ),
    card = LayoutNode.Component(
      "col",
      slots = Slots.nodes(Map(LayoutNode.DefaultRegion -> kids.toList))
    )
  )

  private def set(
      when: Option[ValueExpr],
      orderBy: List[SortTerm] = Nil
  ) = Sets.node(
    candidates = List("sensor.a", "sensor.b"),
    members = Map(
      "sensor.a" -> Sets.Member(
        List(Sets.Clause(when, item("member-a")))
      ),
      "sensor.b" -> Sets.Member(
        List(Sets.Clause(when, item("member-b")))
      )
    ),
    orderBy = orderBy
  )

  /** What the store holds, as a page's first ask or a roll left it. */
  private def holding(answers: (SlotRead, String)*) =
    answers.map((r, json) => r.fetch -> HeldAnswer(json)).toMap

  // A fresh map each call: decisions are kept by the snapshot's identity.
  private def states() = Map(
    "sensor.a" -> EntityState("sensor.a", "a", Map.empty),
    "sensor.b" -> EntityState("sensor.b", "b", Map.empty)
  )

  /** A session's step at `at`, holding what `was`, its step before, made. */
  private def session(
      r: Renderer,
      at: Shared,
      was: Option[Viewer] = None
  ): Viewer =
    new Viewer(
      r.vars.env(Map.empty),
      r.held(
        was.fold(SessionDecisions.none)(_.result),
        SourceLog.empty,
        at
      )
    )

  /** The page's run, then its body: what `viewer`, a new session unless given,
    * is sent.
    */
  private def body(
      r: Renderer,
      answer: Set[SlotRead] => IO[FetchSnapshot] = unasked,
      shared: Shared = Shared.of(states()),
      viewer: Option[Viewer] = None
  ): String = {
    val by = viewer.getOrElse(session(r, shared))
    r.decide(answer) { run =>
      val at = shared.asking(run).viewing(by)
      val _ = r.fetchesForPage(at, r.vars.env(Map.empty))
      at
    }.map(
      r.renderBodyTraced(
        _,
        Viewing(FetchSnapshot.empty)
      ).html
    ).unsafeRunSync()
  }

  test("a set's clause reads a fetch, answered before it decides") {
    val d = dashboard(set(Some(hasPast)))
    assertEquals(d.validate(), Nil)
    val r = TestRenderer(d)
    val outside = intercept[FHError](
      r.renderBodyTraced(
        Shared.of(states()).viewing(r.vars.env(Map.empty)),
        Viewing(FetchSnapshot.empty)
      )
    )
    assert(outside.getMessage.contains("outside a run"))
    val asked = ListBuffer.empty[Set[SlotRead]]
    assert(body(r, answering(some, asked)).contains("member-b"))
    assertEquals(
      asked.toList,
      List(Set(SlotAsk(history, Step.Json).fixed))
    )
    assert(!body(r, answering(empty)).contains("member-b"))
  }

  test(
    "a decision over a fetch is made again only when what it depends on moves"
  ) {
    // The chain: decided over `some`, then `sensor.left` moves
    // after the answer has gone `empty`.
    def afterMove(when: ValueExpr): String = {
      val r = TestRenderer(dashboard(set(Some(when))))
      def answer(json: String) =
        holding(SlotAsk(history, Step.Json).fixed -> json)
      val before = r.shared(
        StoreState(states(), 1L, SourceLog.empty, answers = answer(some))
      )
      val first = session(r, before)
      assert(body(r, unasked, before, Some(first)).contains("member-b"))
      val left = EntityState("sensor.left", "3", Map.empty)
      val moved =
        StoreState(
          states() + ("sensor.left" -> left),
          2L,
          SourceLog.empty,
          answers = answer(empty)
        )
      val after = r.advance(
        before,
        loggedFrame(
          List(StateChange.Moved("sensor.left", None, left)),
          moved,
          List(SourceKey.Entity("sensor.left"))
        )
      )
      body(r, unasked, after, Some(session(r, after, Some(first))))
    }
    assert(
      !afterMove(hasPast.copy(dependsOn = List("sensor.left")))
        .contains("member-b")
    )
    // Accepted: nothing the decision reads moved, so it is reused.
    assert(afterMove(hasPast).contains("member-b"))
  }

  test("a set's order reads a fetch") {
    // `b` sorts by how many points the history has, `a` by one.
    val byPast = SortTerm(
      ValueExpr(
        Value.Entity(None, Part.Whole),
        List(Step.Cel("value.state == 'b' ? size(past) : 1", past()))
      ),
      SortTerm.Dir.Desc
    )
    val d = dashboard(set(None, List(byPast)))
    assertEquals(d.validate(), Nil)
    val r = TestRenderer(d)
    def order(json: String) = {
      val html = body(r, answering(json))
      html.indexOf("member-b") < html.indexOf("member-a")
    }
    assert(order(some))
    assert(!order(empty))
  }

  test("a choice over state reading a fetch is refused") {
    val d = dashboard()
      .copy(card =
        LayoutNode.Component(
          "col",
          Map(LayoutNode.DefaultRegion -> Slots.iff(hasPast, item("shown")))
        )
      )
    assertEquals(d.decisionFetches, List("the choice at 'c'" -> history))
    assert(
      d.validate()
        .exists(_.contains("by a fetch, whose answer could only be")),
      clue = d.validate()
    )
  }

  test("a press on a set decides its members by a fetch") {
    // As `tapMod.Call.decl` writes it: the set's tally as a target entry.
    val tally =
      """{"source":{"kind":"Present","candidates":["sensor.a","sensor.b"],
        |"when":{"sensor.b":{"source":{"kind":"Cel","src":"size(past) > 0",
        |"wireInputs":{"past":{"source":{"kind":"Fetch","fetch":{
        |"provider":"history","entity":"sensor.left","window":{
        |"kind":"Statistics","period":"5minute","span":86400,
        |"fallback":true}}}}}}}}}}""".stripMargin
    val d = dashboard(
      LayoutNode.Component(
        "call",
        calls = Map(
          "tap" -> CallDecl.Service(
            ValueExpr.literal("light/turn_off"),
            ListMap(
              IdKind.Entity -> List(
                io.circe.parser
                  .decode[ValueExpr](tally)
                  .fold(e => fail(e.toString), identity)
              )
            )
          )
        )
      )
    )
    assertEquals(d.validate(), Nil)
    assertEquals(
      d.decisionFetches.map((where, f) => where -> f.entity),
      List("the call light/turn_off" -> "sensor.left")
    )
    val ready = d.validated.toOption.get.ready
    val call = ready.calls.values.head match
      case s: Ready.ServiceCall => s
      case other                => fail(s"a service call, not $other")
    val node = ready.card match
      case col: Ready.Component =>
        col.regions(LayoutNode.DefaultRegion) match
          case List(c: Ready.Component) => c
          case _                        => fail("one call node")
    val r = TestRenderer(d)
    def pressed(json: String) =
      r.decide(answering(json))(run =>
        r.press(call, Nil, node, Shared.of(states()).asking(run), Map.empty)
          .toOption
          .map(_.target.fold(Nil)(_.entityIds))
      ).unsafeRunSync()
    assertEquals(pressed(some), Some(List("sensor.a", "sensor.b")))
    assertEquals(pressed(empty), Some(List("sensor.a")))
  }

  test("a decision's fetch cannot read a viewer's variable") {
    val chosen = FetchTemplate(
      "sensor.left",
      DashboardBuilders.chosenBy("window", Map("day" -> Windows.day))
    )
    val guard = ValueExpr(Value.Cel("size(past) > 0", past(chosen)))
    val errs = dashboard(set(Some(guard))).validate()
    assert(
      errs.exists(
        _.contains(
          "a set's clause reads the fetch '" + chosen.key + "': a decision " +
            "asks for its fetches every version, so its window cannot read " +
            "the variable 'window'"
        )
      ),
      clue = errs
    )
  }

  private val siblings = dashboard(
    guarded(hasPastOf("sensor.left"), item("left")),
    guarded(hasPastOf("sensor.right"), item("right"))
  )
  private val nested = dashboard(
    guarded(
      hasPastOf("sensor.left"),
      col(item("outer"), guarded(hasPastOf("sensor.right"), item("inner")))
    )
  )
  private val (left, right) = (readOf("sensor.left"), readOf("sensor.right"))

  test("siblings are asked in one round, a decision inside another in two") {
    for (d <- List(siblings, nested)) assertEquals(d.validate(), Nil)
    val once = ListBuffer.empty[Set[SlotRead]]
    val _ = body(TestRenderer(siblings), answering(some, once))
    assertEquals(once.toList, List(Set(left, right)))
    val twice = ListBuffer.empty[Set[SlotRead]]
    assert(
      body(TestRenderer(nested), answering(some, twice)).contains("inner")
    )
    assertEquals(twice.toList, List(Set(left), Set(right)))
  }

  test("a hidden decision's fetch is never asked") {
    val asked = ListBuffer.empty[Set[SlotRead]]
    val html = body(
      TestRenderer(nested),
      answeringBy(r => if (r == left) empty else some, asked)
    )
    assert(!html.contains("outer"))
    assertEquals(asked.toList, List(Set(left)))
  }

  test("a decision over a fetch is decided afresh after its key's tick") {
    // The same entities: a tick moves the version and nothing else.
    val s = states()
    val r = TestRenderer(dashboard(set(Some(hasPast))))
    val before = r.shared(StoreState(s, 1L, SourceLog.empty))
    val first = session(r, before)
    assert(body(r, answering(some), before, Some(first)).contains("member-b"))
    val after = r.advance(
      before,
      loggedFrame(
        Nil,
        StoreState(s, 2L, SourceLog.empty),
        List(SourceKey.Fetch(SlotAsk(history, Step.Json).fixed.key))
      )
    )
    val second = session(r, after, Some(first))
    assert(
      !body(r, answering(empty), after, Some(second)).contains("member-b")
    )
  }

  test("every session reads the step's decisions over a held answer") {
    val r = TestRenderer(nested)
    val shared = r.shared(
      StoreState(
        states(),
        1L,
        SourceLog.empty,
        answers = holding(left -> some, right -> some)
      )
    )
    for (_ <- 1 to 2) assert(body(r, unasked, shared).contains("inner"))
  }

  test("what no answer is held for, each session works out and nobody keeps") {
    val r = TestRenderer(nested)
    val shared = r.shared(StoreState(states(), 1L, SourceLog.empty))
    for (_ <- 1 to 2) {
      val asked = ListBuffer.empty[Set[SlotRead]]
      assert(body(r, answering(some, asked), shared).contains("inner"))
      assertEquals(asked.toList, List(Set(left), Set(right)))
    }
  }

  /** A pull, by the session whose step before was `was`, of a frame that moves
    * `moved`: the decisions it asks for over the advanced snapshot.
    */
  private def record(
      r: Renderer,
      before: Shared,
      was: Viewer,
      moved: String,
      answer: Set[SlotRead] => IO[FetchSnapshot],
      held: Map[fh.view.fetch.FetchRequest, HeldAnswer]
  ): Unit = {
    val st = EntityState(moved, "3", Map.empty)
    val frame = loggedFrame(
      List(StateChange.Moved(moved, None, st)),
      StoreState(
        states() + (moved -> st),
        before.version + 1,
        SourceLog.empty,
        answers = held
      ),
      List(SourceKey.Entity(moved))
    )
    val after = r.advance(before, frame)
    val _ = RenderCache.create
      .flatMap(
        Patches.resume(
          r,
          _,
          SourceKey.Entity(moved) ::
            after.derived.since(after.version).toList,
          after,
          answer,
          _ => IO.pure(FetchSnapshot.empty),
          session(r, after, Some(was)),
          Reached(before.version, 0L)
        )
      )
      .unsafeRunSync()
  }

  test("a pull asks only for the decisions shown that no answer is held for") {
    val r = TestRenderer(siblings)
    val held = holding(right -> some)
    val before =
      r.shared(StoreState(states(), 1L, SourceLog.empty, answers = held))
    val page = session(r, before)
    assert(body(r, answering(some), before, Some(page)).contains("right"))
    val asked = ListBuffer.empty[Set[SlotRead]]
    record(r, before, page, "sensor.left", answering(some, asked), held)
    assertEquals(asked.toList, List(Set(left)))
  }

  test("a hidden dirty decision asks nothing") {
    val r = TestRenderer(nested)
    val held = holding(left -> empty)
    val before =
      r.shared(StoreState(states(), 1L, SourceLog.empty, answers = held))
    val page = session(r, before)
    assert(!body(r, unasked, before, Some(page)).contains("outer"))
    record(r, before, page, "sensor.right", unasked, held)
  }

  test("a dashboard whose decisions read no fetch answers nothing") {
    val r = TestRenderer(dashboard(set(None), item("plain")))
    assert(body(r).contains("member-a"))
  }
}
