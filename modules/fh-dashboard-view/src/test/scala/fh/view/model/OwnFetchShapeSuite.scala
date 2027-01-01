package fh.view.model

import cats.effect.{IO, Resource}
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

  private class Notes(
      val access: Access,
      val lives: Lives,
      override val fetches: List[Provider.Fetch[Unit]],
      override val commands: List[Provider.Command[Unit]] = Nil
  ) extends Provider[Unit, Unit] {
    val name = "notes"
    def start(needs: Unit, address: String): Resource[IO, Unit] = Resource.unit
  }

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
    val notes = Notes(
      Access.Admin,
      Lives.WithSession,
      List(
        Provider.Fetch("read", Gives.Json)((_: Unit, _: Unit) => IO.never)
      ),
      List(Provider.Command("move")((_: Unit, _: Json) => IO.never[Json]))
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

  /** One provider and its fetch, asked for by `Int`s under ten. */
  private def small(lives: Lives, access: Access) =
    Notes(
      access,
      lives,
      List(
        Provider.Fetch(
          "read",
          Gives.Series,
          (n: Int) => Option.when(n >= 10)(s"asks for $n, over nine")
        )((_: Unit, _: Int) => IO.never)
      )
    )

  private val everyone = small(Lives.WithServer, Access.Public)

  private def reading(
      input: Choice[Json],
      gives: Gives = Gives.Series,
      ofSession: Boolean = false
  ) = Value.Fetch(FetchTemplate("notes", "read", input, gives, ofSession))

  private val three: Choice[Json] = Choice.Fixed(Json.fromInt(3))

  test("it is refused where it is written otherwise than declared") {
    def errs(asked: Value) =
      shown(ValueExpr(asked, List(Step.Json, Step.JsonText)))
        .undeclared(List(everyone))
    assertEquals(errs(reading(three)), Nil)
    assert(
      errs(reading(three, gives = Gives.Json))
        .exists(_.contains("takes 'notes.read' for json, which it gives as"))
    )
    assert(
      errs(reading(three, ofSession = true))
        .exists(_.contains("for one page's own, which it is not"))
    )
  }

  test("every input it could ask is the provider's to refuse, by its slot") {
    def errs(input: Choice[Json]) =
      shown(ValueExpr(reading(input), List(Step.Json, Step.JsonText)))
        .undeclared(List(everyone))
    val chosen = Choice.Chosen(
      ValueExpr(Value.Var("x")),
      List(
        Case(Lit.Text("a"), Json.fromInt(3)),
        Case(Lit.Text("b"), Json.fromInt(10))
      )
    )
    errs(chosen) match
      case List(one) =>
        assert(one.endsWith("slot 'answer' asks for 10, over nine"), one)
      case other => fail(other.toString)
    assert(
      errs(Choice.Fixed(Json.fromString("x")))
        .exists(_.contains("asks read what it does not take"))
    )
  }

  test("a decision does not read one that is not for everybody") {
    val guard = ValueExpr(
      Value.Cel("size(past) > 0", Map("past" -> ValueExpr(reading(three))))
    )
    val decides = Dashboard(
      cards = shown(json).cards,
      card = Sets.node(
        candidates = List("light.a"),
        members = Map(
          "light.a" -> Sets.Member(
            List(Sets.Clause(Some(guard), LayoutNode.Component("peek")))
          )
        )
      )
    )
    assertEquals(decides.undeclared(List(everyone)), Nil)
    assert(
      decides
        .undeclared(List(small(Lives.WithServer, Access.Admin)))
        .exists(_.contains("which does not answer everyone"))
    )
  }
}
