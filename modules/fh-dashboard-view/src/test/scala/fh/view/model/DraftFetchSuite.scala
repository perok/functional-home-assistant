package fh.view.model

import fh.view.history.ChartStyle
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Sets, Slots, TestCard}
import io.github.iltotore.iron.autoRefine

/** Where a card may show what its page is told of the draft: in a slot of its
  * own, as JSON, asked by a variable that is declared. Everywhere else one
  * answer would be shared by every viewer.
  */
class DraftFetchSuite extends munit.FunSuite {

  private val asked = Value.Fetch(FetchTemplate.Card("picked"))

  private val json = ValueExpr(asked, List(Step.Json, Step.JsonText))

  private def shown(
      expr: ValueExpr,
      vars: List[Dashboard.Declaration] = declared("picked" -> "site.pkl:1:1"),
      signal: Option[SignalBind] = None
  ): Dashboard =
    Dashboard(
      cards = Sets.cards + ("peek" -> TestCard(
        signal.fold("<code>{{answer}}</code>")(_ =>
          "<code {{{answer.bind}}}></code>"
        )
      )),
      card = LayoutNode.Component(
        "peek",
        slots =
          Slots.values(Map("answer" -> TemplateSlot(expr, signal = signal))),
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
      "'nowhere' is not <file>:<line>:<column>"
    )
  }

  test("it is no series, for a chart or for an expression") {
    refused(
      shown(ValueExpr(asked, List(Step.Chart(ChartStyle(width = 600))))),
      "draws the draft as a chart"
    )
    refused(
      shown(
        ValueExpr(Value.Cel("size(past)", Map("past" -> ValueExpr(asked))))
      ),
      "reads the draft in an input"
    )
  }

  test("nothing every viewer shares reads it: a decision, or a signal") {
    val guard = ValueExpr(
      Value.Cel("size(past) > 0", Map("past" -> ValueExpr(asked)))
    )
    refused(
      shown(json, signal = Some(SignalBind.Text)),
      "which every viewer shares"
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
      "reads the draft, whose answer is one page's own"
    )
  }
}
