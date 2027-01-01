package fh.view.model

import fh.view.history.ChartStyle
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Sets, Slots, TestCard}
import io.github.iltotore.iron.autoRefine

/** Where a card may show what its page is told by the editor: in a slot of its
  * own, as JSON, asked by a variable that is declared. Everywhere else one
  * answer would be shared by every viewer.
  */
class EditorFetchShapeSuite extends munit.FunSuite {

  private val asked = Value.Fetch(FetchTemplate.Card("picked"))

  private val json = ValueExpr(asked, List(Step.Json, Step.JsonText))

  private def shown(
      expr: ValueExpr,
      vars: List[Dashboard.Declaration] = declared(
        "picked" -> """{"file":"site.pkl","line":1,"column":1}"""
      )
  ): Dashboard =
    Dashboard(
      cards = Sets.cards + ("peek" -> TestCard("<code>{{answer}}</code>")),
      card = LayoutNode.Component(
        "peek",
        slots = Slots.values(Map("answer" -> TemplateSlot(expr))),
        vars = vars
      )
    )

  private def refused(d: Dashboard, why: String): Unit = {
    val errs = d.validate()
    assert(errs.exists(_.contains(why)), clue = errs)
  }

  test("as json in a slot of its own it is taken, declared empty or not") {
    assertEquals(shown(json).validate(), Nil)
    assertEquals(
      shown(json, List(Dashboard.Declaration("picked", None))).validate(),
      Nil
    )
  }

  test("its variable is one a node declares, at a value that names a card") {
    refused(shown(json, Nil), "which no ancestor declares")
    refused(
      shown(json, declared("picked" -> "nowhere")),
      "'nowhere' is not {"
    )
  }

  test("it is no series, for a chart or for an expression") {
    refused(
      shown(ValueExpr(asked, List(Step.Chart(ChartStyle(width = 600))))),
      "draws 'editor.card(picked)' as a chart"
    )
    refused(
      shown(
        ValueExpr(Value.Cel("size(past)", Map("past" -> ValueExpr(asked))))
      ),
      "reads 'editor.card(picked)' in an input"
    )
  }

  test("a decision, which every viewer shares, does not read it") {
    val guard = ValueExpr(
      Value.Cel("size(past) > 0", Map("past" -> ValueExpr(asked)))
    )
    refused(
      Dashboard(
        cards = shown(json).cards,
        card = Sets.node(
          candidates = List("light.a"),
          members = Map(
            "light.a" -> Sets.Member(
              List(Sets.Clause(Some(guard), shown(json).card))
            )
          )
        )
      ),
      "reads the editor, whose answer is one page's own"
    )
  }
}
