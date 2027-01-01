package fh.view.runtime

import fh.view.history.{HistoryFetch, HistoryRequest}
import cats.effect.IO
import fh.view.fetch.{FetchSnapshot, Staged}
import fh.view.history.{Window, Windows}
import fh.view.model.*
import fh.view.runtime.decide.{Shared, VarKey}
import fh.view.runtime.homeassistant.EntityState
import fh.view.runtime.render.SseFrame
import fh.view.testkit.DashboardBuilders.{choices, chosenBy, declared}
import fh.view.testkit.{DashboardBuilders, FixtureEntity, Slots, TestCard}

import scala.concurrent.duration.*

/** A signal's value is one viewer's where anything it reads is, at any depth,
  * and worked out once for all where nothing is (architecture §0a, 5).
  */
class SignalScopeSuite extends ServerHarness {

  private val lamp = "light.lamp"
  private val window = ValueExpr(Value.Var("window"))
  private val state = ValueExpr(Value.Entity(Some(lamp), Part.State))
  private def past(over: Choice[Window]) =
    ValueExpr(
      Value.Cel(
        "string(size(past))",
        Map("past" -> ValueExpr(Value.Fetch(HistoryFetch(lamp, over))))
      )
    )
  private val isWeek = ValueExpr(
    Value.Var("window"),
    List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("7d"))))
  )

  private val perViewer = Map(
    "a variable" -> TemplateSlot(window),
    "a variable in an input" -> TemplateSlot(
      ValueExpr(Value.Cel("w + '!'", Map("w" -> window)))
    ),
    "a valueWhile" -> TemplateSlot(state, valueWhile = Some(isWeek)),
    "a chosen window" -> TemplateSlot(
      past(chosenBy("window", Windows.presets))
    )
  )

  private def panel(name: String, kids: LayoutNode*) =
    LayoutNode.Component(
      "box",
      slots = Slots.kids(kids*),
      vars = declared("window" -> "24h"),
      id = Some(name)
    )

  private def leaf(slot: TemplateSlot, id: String = "leaf") =
    LayoutNode.Component(
      "live",
      slots =
        Slots.values(Map("name" -> slot.copy(signal = Some(SignalBind.Text)))),
      id = Some(id)
    )

  private def dash(root: LayoutNode) = Dashboard(
    cards = Map(
      "live" -> TestCard("<span {{{name.bind}}}>{{name}}</span>"),
      "box" -> TestCard("<div>{{{children}}}</div>", regions = Set("children")),
      "choice" -> DashboardBuilders.choiceCard
    ),
    card = root
  )

  private def key(panel: String) = VarKey(NodeId.derived(panel), "window")

  private val answers = Map("24h" -> 1, "7d" -> 2).map((w, points) =>
    SlotRead(HistoryRequest(lamp, Windows.presets(w)), Step.Json) ->
      Staged(
        1L,
        s"""{"points":[${List.fill(points)("[0,1.0]").mkString(",")}]}"""
      )
  )

  /** What each of two viewers is sent at one version, and alone at it. */
  private def sent(slot: TemplateSlot) = {
    val d = dash(panel("panel", leaf(slot)))
    assertEquals(d.validate(), Nil)
    val r = TestRenderer(d)
    def version = Shared.of(Map(lamp -> EntityState(lamp, "on", Map.empty)))
    def on(at: Shared, w: String) = {
      val env = r.vars.env(Map(key("panel") -> w))
      r.signalsFor(
        NodeId.derived("leaf"),
        at.viewing(env),
        FetchSnapshot.of(answers, env)
      )
    }
    val one = version
    List("24h", "7d", "24h").map(w => on(one, w) -> on(version, w))
  }

  perViewer.foreach((what, slot) =>
    test(s"$what: each viewer's own") {
      val got = sent(slot)
      got.foreach((beside, alone) => assertEquals(beside, alone))
      assertNotEquals(got(0)._1, got(1)._1)
    }
  )

  test("an entity: worked out once for every viewer") {
    val got = sent(TemplateSlot(state)).map(_._1)
    assert(got.forall(_ eq got.head), clue = got)
  }

  test("two choosers on one page: a signal each, though they read alike") {
    val r = TestRenderer(
      dash(
        LayoutNode.Component(
          "box",
          slots = Slots.kids(
            panel("left", leaf(TemplateSlot(window), "l")),
            panel("right", leaf(TemplateSlot(window), "r"))
          )
        )
      )
    )
    val env = r.vars.env(Map(key("left") -> "7d"))
    val at = Shared.of(Map.empty).viewing(env)
    def of(id: String) =
      r.signalsFor(NodeId.derived(id), at, FetchSnapshot.of(Map.empty, env))
    assertEquals(of("l").values.toList.map(_.toString), List("7d"))
    assertEquals(of("r").values.toList.map(_.toString), List("24h"))
    assertEquals(of("l").keySet.intersect(of("r").keySet), Set.empty)
  }

  test("a press sends the signal to its writer alone") {
    val live = dash(
      panel(
        "panel",
        choices("window", "24h", "7d") :+ leaf(TemplateSlot(window))*
      )
    )
    TestDashboard
      .resource(live, List(FixtureEntity(lamp, "on")))
      .use { ts =>
        def drain(page: TestDashboard.Document) =
          ts.sessions
            .get(page.conn)
            .flatMap(_.fold(IO.pure(List.empty[SseFrame]))(_.takeSent))
            .map(_.flatMap(_.data).mkString("\n"))
        for {
          a <- ts.load()
          b <- ts.load()
          _ <- drain(a)
          _ <- drain(b)
          _ <- ts.choose(a.conn, key("panel"), Some("7d"))
          sentA <- drain(a)
          sentB <- drain(b)
        } yield {
          assert(sentA.contains("\"_e\":{\"_x\":{"), clue = sentA)
          assertEquals(sentB, "")
        }
      }
      .timeout(60.seconds)
  }
}
