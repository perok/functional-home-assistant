package fh.view.runtime

import fh.view.runtime.decide.{Cel, Field, SourceKey}
import fh.view.runtime.homeassistant.Watched
import fh.view.runtime.render.Renderer
import fh.view.model.{
  Dashboard,
  LayoutNode,
  Lit,
  Part,
  Step,
  TemplateSlot,
  Value,
  ValueExpr
}
import fh.view.testkit.{Slots, TestCard}

/** A whole entity handed to CEL keys only the fields the CEL names as `value`
  * (plan: live sources, step 4). Narrowing is opt-in by construction: any use
  * of `value` the analysis does not know reads the whole entity, which is the
  * answer that cannot drop a reader.
  */
class NarrowedCelReadsSuite extends munit.FunSuite {

  private val State = Field.State
  private def attr(n: String) = Field.Attr(n)

  test("each narrowable form names its field") {
    assertEquals(Cel.valueFields("value.state"), Some(Set(State)))
    assertEquals(Cel.valueFields("value.attr.k"), Some(Set(attr("k"))))
    assertEquals(Cel.valueFields("has(value.attr.k)"), Some(Set(attr("k"))))
    assertEquals(
      Cel.valueFields("value.attr[?'k'].orValue(0)"),
      Some(Set(attr("k")))
    )
    assertEquals(Cel.valueFields("value.attr['k']"), Some(Set(attr("k"))))
    assertEquals(Cel.valueFields("'k' in value.attr"), Some(Set(attr("k"))))
    assertEquals(
      Cel.valueFields("'k' in value.attr ? value.attr['k'] : 0"),
      Some(Set(attr("k")))
    )
    assertEquals(
      Cel.valueFields("value.attr.a > 1 && value.state == 'on'"),
      Some(Set(attr("a"), State))
    )
    assertEquals(
      Cel.valueFields("[1, 2].map(x, x + value.attr.k)"),
      Some(Set(attr("k")))
    )
  }

  test("the entity id and the domain name nothing, beside a field") {
    assertEquals(
      Cel.valueFields("value.entity_id + value.state"),
      Some(Set(State))
    )
    assertEquals(
      Cel.valueFields("value.domain + value.attr.k"),
      Some(Set(attr("k")))
    )
  }

  test("a read that names no field stays whole, so the entity is still heard") {
    assertEquals(Cel.valueFields("value.entity_id"), None)
    assertEquals(Cel.valueFields("'x'"), None)
  }

  test("any other use of value reads the whole entity") {
    List(
      "string(value)",
      "value",
      "str(value.attr)",
      "value.attr.size()",
      "value.attr[value.state]",
      "value.attr[value.attr.k]",
      "value.state in value.attr",
      "value.last_changed",
      "value.state + str(value.attr)",
      "has(value.attr)",
      "[1].map(value, value + 1)",
      "value.?attr",
      "bad syntax ("
    ).foreach(src => assertEquals(Cel.valueFields(src), None, clue = src))
  }

  private val light = Some("light.a")
  private def whole(steps: Step*) =
    ValueExpr(Value.Entity(light, Part.Whole), steps.toList)

  test("a slot's source reads the narrowed fields of its entity") {
    assertEquals(
      whole(Step.Cel("value.attr.k")).fields,
      List("light.a" -> Part.Attr("k"))
    )
    assertEquals(
      whole(Step.Cel("value.attr.k + value.state")).fields.toSet,
      Set("light.a" -> Part.Attr("k"), "light.a" -> Part.State)
    )
  }

  test("the bypass of an unavailable entity still reads its state") {
    val e = ValueExpr(
      Value.Entity(light, Part.Whole, bypassUnavailable = true),
      List(Step.Cel("value.attr.k"))
    )
    assertEquals(
      e.fields.toSet,
      Set("light.a" -> Part.Attr("k"), "light.a" -> Part.State)
    )
  }

  test("only the step handed the entity is read, a check passes it on") {
    val onCheck = Step.Check(List(Step.Cel("value.state == 'on'")))
    assertEquals(
      whole(Step.Cel("value.attr.k"), Step.Cel("value")).fields,
      List("light.a" -> Part.Attr("k"))
    )
    assertEquals(
      whole(onCheck, Step.Cel("str(value.attr)")).fields,
      List("light.a" -> Part.Whole)
    )
    assertEquals(
      whole(onCheck, Step.Cel("value.attr.k")).fields.toSet,
      Set("light.a" -> Part.State, "light.a" -> Part.Attr("k"))
    )
  }

  test(
    "a whole entity with no CEL step, or a step that is not CEL, stays whole"
  ) {
    assertEquals(whole().fields, List("light.a" -> Part.Whole))
    assertEquals(whole(Step.Json).fields, List("light.a" -> Part.Whole))
  }

  test("a named input stays whole") {
    val e = ValueExpr(
      Value.Literal(Lit.Text("")),
      List(
        Step.Cel(
          "string(kitchen.attr.brightness)",
          Map(
            "kitchen" -> ValueExpr(Value.Entity(Some("light.k"), Part.Whole))
          )
        )
      )
    )
    assertEquals(e.fields, List("light.k" -> Part.Whole))
  }

  private def rendererOf(read: ValueExpr): Renderer =
    TestRenderer(
      Dashboard(
        Map(
          "leaf" -> TestCard("<b>{{state}}</b>"),
          "col" -> TestCard(
            "{{{children}}}",
            regions = Set(LayoutNode.DefaultRegion)
          )
        ),
        LayoutNode.Component(
          "col",
          slots = Slots.kids(
            LayoutNode.Component(
              "leaf",
              slots = Slots.values(Map("state" -> TemplateSlot(read)))
            )
          )
        )
      )
    )

  test("the index keys a narrowed read by its field, a whole one by entity") {
    val narrow = rendererOf(whole(Step.Cel("value.attr.brightness")))
    assert(narrow.reads(List(SourceKey.Field("light.a", attr("brightness")))))
    assert(!narrow.reads(List(SourceKey.Field("light.a", attr("last_seen")))))
    assert(!narrow.reads(List(SourceKey.Field("light.a", State))))
    assertEquals(
      narrow.watched.byEntity,
      Map("light.a" -> Watched.Of.Fields(Set(attr("brightness"))))
    )
    val wide = rendererOf(whole(Step.Cel("str(value.attr)")))
    assert(wide.reads(List(SourceKey.Field("light.a", attr("last_seen")))))
  }
}
