package fh.view.model

import cats.effect.IO
import fh.view.fetch.{Lives, Provider, ProviderCommand}
import fh.view.history.ChartStyle
import fh.view.testkit.{Sets, Slots, TestCard}
import io.circe.Json
import io.github.iltotore.iron.autoRefine

/** Where a card may show what its page is told by a provider of its session's
  * own: in a slot of its own, as JSON. Everywhere else one answer would be
  * shared by every viewer.
  */
class OwnFetchShapeSuite extends munit.FunSuite {

  private val asked = Value.Fetch(
    FetchTemplate(
      "notes",
      "read",
      Choice.Fixed(Json.Null),
      Gives.Json,
      ofSession = true
    )
  )

  private val json = ValueExpr(asked, List(Step.Json, Step.JsonText))

  private def shown(expr: ValueExpr): Dashboard =
    Dashboard(
      cards = Sets.cards + ("peek" -> TestCard("<code>{{answer}}</code>")),
      card = LayoutNode.Component(
        "peek",
        slots = Slots.values(Map("answer" -> TemplateSlot(expr)))
      )
    )

  private def refused(d: Dashboard, why: String): Unit = {
    val errs = d.validate()
    assert(errs.exists(_.contains(why)), clue = errs)
  }

  test("as json in a slot of its own it is taken") {
    assertEquals(shown(json).validate(), Nil)
  }

  test("it is no series, for a chart or for an expression") {
    refused(
      shown(ValueExpr(asked, List(Step.Chart(ChartStyle(width = 600))))),
      "draws 'notes.read' as a chart"
    )
    refused(
      shown(
        ValueExpr(Value.Cel("size(past)", Map("past" -> ValueExpr(asked))))
      ),
      "reads 'notes.read' in an input"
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
      "reads the notes, whose answer is one page's own"
    )
  }

  test("it asks only what the providers there are have") {
    val asks = shown(json)
    val presses = asks.copy(card =
      LayoutNode.Component(
        "peek",
        calls = Map(
          "press" -> CallDecl.Command(
            ProviderCommand("notes", "erase"),
            PostedJson("input")
          )
        )
      )
    )
    val notes = Provider.Declared(
      "notes",
      Access.Admin,
      Lives.WithSession,
      fetches = List(
        Provider
          .Fetch("read", Gives.Json)((_: Unit, _: Unit) => IO.never)
          .declared
      ),
      commands = List("move")
    )
    assertEquals(asks.undeclared(List(notes)), Nil)
    assertEquals(
      asks.undeclared(Nil),
      List("unknown provider 'notes', asked for its fetch 'read' — one of ")
    )
    assertEquals(
      presses.undeclared(List(notes)),
      List("the provider 'notes' has no command 'erase' — one of move")
    )
  }
}
