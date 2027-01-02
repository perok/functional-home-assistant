package fh.view.runtime

import fh.view.history.HistoryProvider
import fh.view.runtime.decide.{Cel, Evaluator, Steps}
import fh.view.runtime.homeassistant.EntityState
import fh.view.testkit.DumpOnTimeout

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.build.{DashboardBuild, Minifier, Site}
import fh.view.model.{
  Access,
  CardDef,
  Dashboard,
  LayoutNode,
  Lit,
  Part,
  Ready,
  Step,
  Theme,
  Value,
  ValueExpr,
  TemplateSlot,
  ValueType
}
import io.circe.Json

/** What a compiled transform reads, and when a dashboard's slug is settled (ADR
  * 0023): before validation, so a `Validated` is final.
  */
class TransformsSuite extends DumpOnTimeout {

  test("the opted-in state tier renders exactly what CEL would") {
    // The simple tier is entered by a structured transform, never by
    // recognising spelling (ADR 0028), and is safe only while it renders every
    // state shape like the engine, so CEL itself is the oracle.
    val states = List(
      "on",
      "off",
      "21.44",
      "",
      "unavailable",
      "ø 😀",
      "locks path with \"quotes\""
    )
    val cel = programOf(
      dashboard("kitchen").copy(
        card = LayoutNode.Component(
          card = "c",
          slots = Slots.values(
            Map(
              "onclick" -> TemplateSlot(
                ValueExpr(
                  Value.Entity(Some("sensor.a"), Part.Whole),
                  List(Step.Cel("value.state"))
                )
              )
            )
          )
        )
      ),
      "value.state"
    )
    states.foreach { state =>
      val entity = EntityState("sensor.a", state, Map.empty[String, Json])
      assertEquals(
        Steps.text(Steps.read(Part.State, entity)),
        Cel.run(cel, entity),
        clue = state
      )
    }
  }

  test("CEL reads attr through its own map type as it reads a plain map") {
    // `javaAttributes` is our own `CelValue` map, so an upgrade that changes
    // how CEL reads one shows here.
    val attrs = Map(
      "brightness" -> Json.fromInt(180),
      "rgb_color" -> Json.arr(Json.fromInt(255), Json.fromInt(170)),
      "xy_color" -> Json.arr(Json.fromDoubleOrNull(0.55)),
      "effect_list" -> Json
        .arr(Json.fromString("None"), Json.fromString("fire")),
      "dynamics" -> Json.obj("speed" -> Json.fromInt(3)),
      "on" -> Json.True,
      "friendly_name" -> Json.fromString("Kjøkken"),
      "gone" -> Json.Null
    )
    val entity = EntityState("light.k", "on", attrs)
    val plain = EntityState.toJavaObject(attrs)
    def read(program: Cel.Program, attr: Object): Either[String, Any] =
      scala.util
        .Try(program.eval(new dev.cel.runtime.CelVariableResolver {
          def find(name: String): java.util.Optional[Object] =
            if (name == "value") java.util.Optional.of(attr)
            else java.util.Optional.empty()
        }))
        .toEither
        .left
        .map(_.getClass.getName)
    List(
      "'brightness' in value",
      "'gone' in value",
      "value['brightness']",
      "value.brightness",
      "value[?'nope'].orValue('none')",
      "value['rgb_color'][1]",
      "size(value['effect_list'])",
      "value['dynamics']['speed']",
      "value['on'] ? 'y' : 'n'",
      "size(value)",
      "value.transformList(k, v, k).sort().join(',')",
      "value['nope']"
    ).foreach { src =>
      val p = Cel
        .parse(Cel.Key(src, Nil, Some(ValueType.Dyn)))
        .fold(e => fail(e), identity)
      assertEquals(
        read(p, entity.javaAttributes),
        read(p, plain),
        clue = src
      )
    }
  }

  test("the simple tier decodes from the wire's explicit opt-in") {
    // `kind` picks the wire shape and `op` the operator, and the decoded slot
    // dispatches without the engine.
    val simpleWire = Json.obj(
      "slug" -> Json.fromString("k"),
      "theme" -> Json.obj(),
      "cards" -> Json.obj(
        "c" -> Json.obj(
          "template" -> Json.fromString(TestCard.root("<b>{{v}}</b>")),
          "slots" -> Json.arr(Json.fromString("v"))
        )
      ),
      "root" -> Json.obj(
        "kind" -> Json.fromString("Component"),
        "card" -> Json.fromString("c"),
        "wireSlots" -> Json.obj(
          "v" -> Json.obj(
            "kind" -> Json.fromString("Value"),
            "source" -> Json.obj(
              "kind" -> Json.fromString("Entity"),
              "of" -> Json.fromString("sensor.a")
            ),
            "steps" -> Json.arr(
              Json.obj(
                "kind" -> Json.fromString("Suffix"),
                "text" -> Json.fromString(" W")
              )
            )
          )
        )
      )
    )
    DashboardBuild
      .decode(
        simpleWire,
        site,
        providers = List(HistoryProvider),
        minifier = Minifier.none
      )
      .map { validated =>
        validated.dashboard.card match {
          case c: LayoutNode.Component =>
            assertEquals(
              c.valueSlots("v").expr.steps,
              List(Step.Suffix(Value.Literal(Lit.Text(" W"))))
            )
        }
        assertEquals(
          Conds.run(
            ValueExpr(
              Value.Entity(),
              List(Step.Suffix(Value.Literal(Lit.Text(" W"))))
            )
          )(state, Map(state.entityId -> state), Evaluator.unanswered),
          "on W"
        )
      }
  }

  test("a degenerate percent range is rejected at validate") {
    val bad = dashboard("kitchen").copy(
      card = LayoutNode.Component(
        card = "c",
        slots = Slots.values(
          Map(
            "onclick" -> TemplateSlot(
              ValueExpr(
                Value
                  .Entity(
                    Some("light.kitchen"),
                    part = Part.Attr("brightness")
                  ),
                List(
                  Step.Percent(
                    Value.Literal(Lit.Real(1.0)),
                    Value.Literal(Lit.Real(1.0))
                  )
                )
              )
            )
          )
        )
      )
    )
    val errs = bad.validated.fold(identity, _ => Nil)
    assert(errs.exists(_.contains("degenerate")), clue = errs)
  }

  test("a non-positive duration scale is rejected at validate") {
    // It does not error, it renders `0s` for every reading: a card that looks
    // finished forever.
    def scaled(s: Double) =
      dashboard("kitchen")
        .copy(card =
          LayoutNode.Component(
            card = "c",
            slots = Slots.values(
              Map(
                "onclick" -> TemplateSlot(
                  ValueExpr(
                    Value.Entity(Some("light.kitchen")),
                    List(Step.Duration(s))
                  )
                )
              )
            )
          )
        )
        .validated
        .fold(identity, _ => Nil)

    assert(scaled(0.0).exists(_.contains("duration scale")), clue = scaled(0.0))
    assert(scaled(-60.0).exists(_.contains("duration scale")))
    assertEquals(scaled(60.0), Nil)
  }

  test("a match with both string and boolean arms is rejected at validate") {
    // CEL needs one type across a map's values and both ternary arms, so a
    // mixed lookup has no CEL equivalent (ADR 0028), and it would set an
    // attribute by value in one state and by presence in another.
    def withMatch(m: Step.Match) =
      dashboard("kitchen")
        .copy(card =
          LayoutNode.Component(
            card = "c",
            slots = Slots.values(
              Map(
                "onclick" -> TemplateSlot(
                  ValueExpr(Value.Entity(Some("light.kitchen")), List(m))
                )
              )
            )
          )
        )
        .validated
        .fold(identity, _ => Nil)

    val mixed = withMatch(
      Step.Match(
        Map("on" -> Lit.Text("yes"), "off" -> Lit.Bool(false)),
        Value.Literal(Lit.Text("no"))
      )
    )
    assert(mixed.exists(_.contains("string and boolean arms")), clue = mixed)

    // `otherwise` is the value an unmatched state gets, so it counts as an arm.
    val mixedElse = withMatch(
      Step.Match(Map("on" -> Lit.Bool(true)), Value.Literal(Lit.Text("")))
    )
    assert(
      mixedElse.exists(_.contains("string and boolean arms")),
      clue = mixedElse
    )

    assertEquals(
      withMatch(
        Step.Match(Map("on" -> Lit.Bool(true)), Value.Literal(Lit.Bool(false)))
      ),
      Nil
    )
    assertEquals(
      withMatch(
        Step.Match(Map("on" -> Lit.Text("yes")), Value.Literal(Lit.Text("no")))
      ),
      Nil
    )
  }

  private def program(src: String): Cel.Program =
    Cel.parse(Cel.Key(src)).fold(fail(_), identity)

  private def programOf(d: Dashboard, src: String): Cel.Program =
    d.validated
      .fold(e => fail(e.mkString("\n")), _ => program(src))

  private def dashboard(slug: String) =
    Dashboard(
      cards = Map(
        "c" -> TestCard(template = "<b>{{onclick}}</b>")
      ),
      card = LayoutNode.Component(
        card = "c",
        slots = Slots.values(
          Map(
            "onclick" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("light.kitchen"), Part.Whole),
                List(Step.Cel("value.entity_id"))
              )
            )
          )
        )
      ),
      slug = slug
    )

  private def state =
    EntityState("light.kitchen", "on", Map.empty[String, Json])

  /** `Dashboard` decodes but does not encode, and `DashboardBuild.decode` is
    * under test.
    */
  private def wire(slug: String): Json =
    Json.obj(
      "slug" -> Json.fromString(slug),
      "theme" -> Json.obj(),
      "cards" -> Json.obj(
        "c" -> Json.obj(
          "template" -> Json.fromString(TestCard.root("<b>{{onclick}}</b>")),
          "slots" -> Json.arr(Json.fromString("onclick"))
        )
      ),
      "root" -> Json.obj(
        "kind" -> Json.fromString("Component"),
        "card" -> Json.fromString("c"),
        "wireSlots" -> Json.obj(
          "onclick" -> Json.obj(
            "kind" -> Json.fromString("Value"),
            "source" -> Json.obj(
              "kind" -> Json.fromString("Entity"),
              "of" -> Json.fromString("light.kitchen"),
              "part" -> Json.obj("kind" -> Json.fromString("Whole"))
            ),
            "steps" -> Json.arr(
              Json.obj(
                "kind" -> Json.fromString("Cel"),
                "src" -> Json.fromString("value.entity_id")
              )
            )
          )
        )
      )
    )

  private val site = Some(Site.Defaults(Theme(), Access.default))

  /** Otherwise every tap posts to a name the dashboard no longer has, and is
    * refused with nothing in the URL to say why.
    */
  test("a pushed dashboard is validated under the slug it will be served as") {
    DashboardBuild
      .decode(
        wire("as-authored"),
        site,
        slug = Some("renamed"),
        providers = List(HistoryProvider),
        minifier = Minifier.none
      )
      .map(v => assertEquals(v.dashboard.slug, "renamed"))
  }

  test("decoding without a slug leaves the authored one alone") {
    DashboardBuild
      .decode(
        wire("as-authored"),
        site,
        providers = List(HistoryProvider),
        minifier = Minifier.none
      )
      .map(v => assertEquals(v.dashboard.slug, "as-authored"))
  }

  /** A slot's value as the compiled tree runs it. */
  private def slotRun(
      e: ValueExpr,
      nodeInputs: Map[String, ValueExpr] = Map.empty
  ): String =
    Dashboard(
      Map("c" -> TestCard("<b>{{v}}</b>")),
      LayoutNode.Component(
        "c",
        slots = Slots.values(Map("v" -> TemplateSlot(e))),
        inputs = nodeInputs
      )
    ).validated
      .fold(errs => fail(errs.mkString("\n")), _.ready.card) match
      case c: Ready.Component =>
        Steps.text(c.slots("v").run(null, Map.empty, Evaluator.unanswered))

  private def whole(n: Long) = ValueExpr(Value.Literal(Lit.Whole(n)))

  test("each CEL reads its own inputs, not another CEL's of the same name") {
    val e = ValueExpr(
      Value.Cel("x", Map("x" -> whole(1))),
      List(Step.Cel("value + x", Map("x" -> whole(10))))
    )
    assertEquals(slotRun(e), "11")
  }

  test("a CEL's input may be any expression that compiles, CEL included") {
    val e = ValueExpr(Value.Cel("y + 1", Map("y" -> ValueExpr(Value.Cel("2")))))
    assertEquals(slotRun(e), "3")
  }

  test("a CEL's own input wins over its node's value of that name") {
    // The step reads the node's: the source's own `x` is the source's alone.
    val e = ValueExpr(
      Value.Cel("x", Map("x" -> whole(5))),
      List(Step.Cel("value + x"))
    )
    assertEquals(slotRun(e, Map("x" -> whole(1))), "6")
  }
}
