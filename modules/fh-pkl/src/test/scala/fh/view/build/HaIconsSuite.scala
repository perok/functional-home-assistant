package fh.view.build

import io.circe.Json

/** Which of Home Assistant's icons an entity gets, by the rule of its own
  * frontend.
  */
class HaIconsSuite extends munit.FunSuite {

  private def json(s: String): Json =
    io.circe.parser.parse(s).fold(throw _, identity)

  private val icons = HaIcons(
    json("""{
      "light": {"_": {"default": "mdi:lightbulb", "state": {"off": "mdi:lightbulb-off"}}},
      "binary_sensor": {
        "_": {"default": "mdi:radiobox-blank"},
        "door": {"default": "mdi:door-closed", "state": {"on": "mdi:door-open"}}
      }
    }"""),
    json("""{
      "hub": {
        "binary_sensor": {"cleaning": {"default": "mdi:vacuum"}},
        "light": {
          "effects": {"state_attributes": {"effect": {"default": "mdi:looks"}}},
          "party": {"state": {"party": "mdi:party-popper"}}
        }
      }
    }""")
  )

  private def of(
      domain: String,
      deviceClass: String = "",
      key: String = ""
  ): Option[(String, Json)] =
    icons
      .of(
        domain,
        Option(deviceClass).filter(_.nonEmpty),
        Some("hub"),
        Option(key).filter(_.nonEmpty)
      )
      .map(e => e.name -> e.value)

  private val light =
    """{"default": "mdi:lightbulb", "state": {"off": "mdi:lightbulb-off"}}"""

  test("the integration's own, else the device class's, else the domain's") {
    assertEquals(
      of("binary_sensor", "door", "cleaning"),
      Some(
        "hub__binary_sensor__cleaning" -> json("""{"default": "mdi:vacuum"}""")
      )
    )
    assertEquals(
      of("binary_sensor", "door", "unheard_of").map(_._1),
      Some("binary_sensor__door")
    )
    assertEquals(
      of("binary_sensor", "unheard_of").map(_._1),
      Some("binary_sensor")
    )
    assertEquals(of("wibble"), None)
  }

  test("what an integration says without a default is over its kind's") {
    assertEquals(
      of("light", key = "party"),
      Some(
        "hub__light__party__light" -> json(
          """{"default": "mdi:lightbulb", "state": {"off": "mdi:lightbulb-off", "party": "mdi:party-popper"}}"""
        )
      )
    )
    // One about attributes alone says nothing of the entity.
    assertEquals(of("light", key = "effects"), Some("light" -> json(light)))
  }

  test("the dump holds an entry once, however many entities show it") {
    val entity = (id: String) =>
      s"light_$id" -> Json.fromFields(
        List(
          "entity_id" -> Json.fromString(s"light.$id"),
          "domain" -> Json.fromString("light")
        ) ++ RegistryDump.iconField(icons.of("light", None, None, None))
      )
    val dump = PklDump.render(
      Json.obj("entities" -> Json.fromFields(List(entity("a"), entity("b"))))
    )
    assertEquals(
      dump.linesIterator.filter(_.contains("mdi:lightbulb")).toList,
      List(
        """const hidden i_light: hassIcons.EntityIcon = new { default = "mdi:lightbulb"; state { ["off"] = "mdi:lightbulb-off" } }"""
      )
    )
    assertEquals(dump.linesIterator.count(_ == "  haIcon = i_light"), 2)
  }
}
