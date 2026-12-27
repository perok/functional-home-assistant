package fh.view.build

import io.circe.Json

/** Capability GROUPS: a co-occurring set of values becomes one nullable object,
  * so the group's presence is the predicate and one guard covers every value in
  * it. The generator's job is to emit a group only when it is COMPLETE — Pkl
  * would not catch a half-filled one until someone read the missing field.
  */
class PklDumpCapabilitySuite extends munit.FunSuite {

  private def light(attrs: (String, Json)*): Json =
    Json.obj(
      "entity_id" -> Json.fromString("light.a"),
      "domain" -> Json.fromString("light"),
      "members" -> Json.arr(),
      "attributes" -> Json.obj(attrs*)
    )

  private def dump(entities: Json*): Json =
    RegistryDump.transform(
      Json.obj(
        "areas" -> Json.arr(),
        "floors" -> Json.arr(),
        "entities" -> Json.fromValues(entities)
      )
    )

  private val kelvinRange = List(
    "min_color_temp_kelvin" -> Json.fromInt(2000),
    "max_color_temp_kelvin" -> Json.fromInt(6535)
  )

  test("a complete range is one group, NARROWED to non-null on the class") {
    // The domain class types it `ColourTemp?`; the entity that has one
    // re-declares it non-null, so a dashboard naming this entity reaches
    // through the group without proving anything, while generic code over
    // `List<LightEntity>` still meets the nullable type.
    val src = PklDump.render(dump(light(kelvinRange*)))
    assert(
      src.contains(
        "hidden colourTemp: hass.ColourTemp = new { owner = e_light_a; min_kelvin = 2000; max_kelvin = 6535 }"
      ),
      clue = src
    )
  }

  test("a HALF-reported range emits no group, and warns") {
    val half = dump(light("min_color_temp_kelvin" -> Json.fromInt(2000)))
    val src = PklDump.render(half)
    assert(!src.contains("colourTemp"), clue = src)
    val warns = PklDump.warnings(half)
    assert(warns.exists(_.contains("half-reported")), clue = warns)
  }

  test("claiming color_temp with no range warns") {
    val claimed = dump(
      light(
        "supported_color_modes" -> Json.arr(Json.fromString("color_temp"))
      )
    )
    assert(
      PklDump.warnings(claimed).exists(_.contains("no kelvin range")),
      clue = PklDump.warnings(claimed)
    )
  }

  test("a consistent light produces no warnings") {
    val fine = dump(
      light(
        (("supported_color_modes" -> Json.arr(Json.fromString("color_temp"))) ::
          kelvinRange)*
      )
    )
    assertEquals(PklDump.warnings(fine), Nil)
  }

  test("effect_list becomes the Effects group") {
    val src = PklDump.render(
      dump(light("effect_list" -> Json.arr(Json.fromString("colorloop"))))
    )
    assert(
      src.contains(
        "hidden effects: hass.Effects = new { owner = e_light_a; list = new Listing { \"colorloop\" } }"
      ),
      clue = src
    )
  }

  test("schema-modelled attributes are not ALSO declared on the entity class") {
    val src = PklDump.render(
      dump(
        light(
          (("supported_color_modes" -> Json.arr(Json.fromString("xy"))) ::
            ("icon" -> Json.fromString("mdi:bulb")) :: kelvinRange)*
        )
      )
    )
    // the light schema owns these — they must appear once, as assignments
    assert(!src.contains("min_color_temp_kelvin:"), clue = src)
    assert(!src.contains("supported_color_modes:"), clue = src)
    assert(src.contains("colourModes = new Listing { \"xy\" }"), clue = src)
    // ...while an UNMODELLED attribute still falls through to the class
    assert(src.contains("icon: String = \"mdi:bulb\""), clue = src)
  }

  test("an UNMODELLED domain's attributes fall through untyped") {
    // An unmodelled domain's attributes become plain per-entity properties,
    // typed by what they look like. `media_player` is unmodelled; `sensor` has
    // a schema claiming `device_class`, so it would not show the fallback.
    val player = Json.obj(
      "entity_id" -> Json.fromString("media_player.a"),
      "domain" -> Json.fromString("media_player"),
      "members" -> Json.arr(),
      "attributes" -> Json.obj("device_class" -> Json.fromString("tv"))
    )
    val src = PklDump.render(dump(player))
    assert(src.contains("device_class: String = \"tv\""), clue = src)
    assert(!src.contains("colourModes"), clue = src)
  }

  private def entity(id: String, attrs: (String, Json)*): Json =
    Json.obj(
      "entity_id" -> Json.fromString(id),
      "domain" -> Json.fromString(id.takeWhile(_ != '.')),
      "members" -> Json.arr(),
      "attributes" -> Json.obj(attrs*)
    )

  private def strings(xs: String*): Json =
    Json.fromValues(xs.map(Json.fromString))

  test("every list a choice reads becomes its Options group, and only that") {
    // (entity, attribute, the group's property and type)
    val groups = List(
      ("climate.a", "hvac_modes", "hvacModes", "hass.HvacModes"),
      ("climate.a", "preset_modes", "presets", "hass.ClimatePresets"),
      ("fan.a", "preset_modes", "presets", "hass.FanPresets")
    )
    groups.foreach { case (id, attr, property, groupType) =>
      val key = id.replace('.', '_')
      val src = PklDump.render(dump(entity(id, attr -> strings("x", "y"))))
      assert(
        src.contains(
          s"hidden $property: $groupType = new { owner = e_$key; list = new Listing { \"x\"; \"y\" } }"
        ),
        clue = src
      )
      assert(!src.contains(s"$attr:"), clue = src)
    }
  }

  test("an EMPTY list is no choice, so no group") {
    val src = PklDump.render(dump(entity("fan.a", "preset_modes" -> strings())))
    assert(!src.contains("hass.FanPresets"), clue = src)
  }

  test("a list no group reads still lands on the entity") {
    val src = PklDump.render(
      dump(entity("climate.a", "fan_modes" -> strings("low", "high")))
    )
    assert(src.contains("fan_modes"), clue = src)
    assert(!src.contains("hvacModes"), clue = src)
  }

  test("a number carries its range, step and unit, of the domain's own type") {
    List("number" -> "NumberEntity", "input_number" -> "InputNumberEntity")
      .foreach { case (domain, tpe) =>
        val src = PklDump.render(
          dump(
            entity(
              s"$domain.a",
              "min" -> Json.fromInt(-5),
              "max" -> Json.fromDoubleOrNull(7.5),
              "step" -> Json.fromDoubleOrNull(0.5),
              "unit_of_measurement" -> Json.fromString("min")
            )
          )
        )
        assert(src.contains(s"extends hass.$tpe"), clue = src)
        List(
          "min = -5",
          "max = 7.5",
          "step = 0.5",
          """unit_of_measurement = "min""""
        )
          .foreach(f => assert(src.contains(f), clue = (f, src)))
        assert(!src.contains("min: "), clue = src)
      }
  }

  test("a thermostat has a target only where HA takes one") {
    def src(features: Int) = PklDump.render(
      dump(
        entity(
          "climate.a",
          "supported_features" -> Json.fromInt(features),
          "min_temp" -> Json.fromInt(5),
          "max_temp" -> Json.fromInt(30)
        )
      )
    )
    assert(
      src(1 | 16).contains(
        "hidden target: hass.ClimateTarget = new { owner = e_climate_a; min = 5; max = 30 }"
      ),
      clue = src(17)
    )
    // Only a range to keep within.
    assert(!src(2 | 16).contains("ClimateTarget"), clue = src(18))
  }

  test("a player's sources and a helper's options are choices") {
    val player = PklDump.render(
      dump(entity("media_player.a", "source_list" -> strings("TV", "Radio")))
    )
    assert(
      player.contains("hidden sources: hass.Sources = new {"),
      clue = player
    )
    val helper = PklDump.render(
      dump(entity("input_select.a", "options" -> strings("x", "y")))
    )
    assert(helper.contains("extends hass.InputSelectEntity"), clue = helper)
    assert(helper.contains("options = "), clue = helper)
  }
}
