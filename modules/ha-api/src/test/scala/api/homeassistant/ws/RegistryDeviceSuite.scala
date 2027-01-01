package api.homeassistant.ws

import api.homeassistant.ws.domain.Device
import io.circe.Json
import io.circe.parser.decode

/** `config/device_registry/list` entries. HA 2026.12 sends a child device (one
  * with `parent_device_id`, e.g. a switch port) with exactly these keys — no
  * `config_entries`, `connections`, `primary_config_entry` or model fields —
  * and a decoder requiring them failed the whole startup.
  */
class RegistryDeviceSuite extends munit.FunSuite {

  private val child2026_12 = Json.obj(
    "area_id" -> Json.Null,
    "config_entry_id" -> Json.fromString("01JAAAAAAAAAAAAAAAAAAAAAAA"),
    "config_subentry_id" -> Json.Null,
    "created_at" -> Json.fromDoubleOrNull(1.7e9),
    "disabled_by" -> Json.Null,
    "id" -> Json.fromString("port1"),
    "identifiers" -> Json.arr(
      Json.arr(Json.fromString("unifi"), Json.fromString("p1"))
    ),
    "labels" -> Json.arr(),
    "modified_at" -> Json.fromDoubleOrNull(1.7e9),
    "name" -> Json.fromString("Port 1"),
    "name_by_user" -> Json.Null,
    "next_name_part" -> Json.Null,
    "parent_device_id" -> Json.fromString("switch1")
  )

  test("a child device from HA 2026.12, without config_entries, decodes") {
    val d = decode[Device](child2026_12.noSpaces)
      .fold(err => fail(err.toString), identity)
    assertEquals(d.connections, Nil)
    assertEquals(
      d.config_entry_id.map(_.toString),
      Some("01JAAAAAAAAAAAAAAAAAAAAAAA")
    )
  }

  test("a device's connections are kept, its deprecated keys passed over") {
    val full = child2026_12.deepMerge(
      Json.obj(
        "config_entries" -> Json.arr(
          Json.fromString("01JAAAAAAAAAAAAAAAAAAAAAAA")
        ),
        "config_entries_subentries" -> Json.obj(),
        "primary_config_entry" -> Json.fromString("01JAAAAAAAAAAAAAAAAAAAAAAA"),
        "connections" -> Json.arr(
          Json.arr(Json.fromString("mac"), Json.fromString("aa:bb"))
        )
      )
    )
    val said = java.io.ByteArrayOutputStream()
    val d = Console.withOut(said)(
      decode[Device](full.noSpaces).fold(err => fail(err.toString), identity)
    )
    assertEquals(d.connections, List(List("mac", "aa:bb")))
    assertEquals(said.toString, "")
  }

  test("a key nobody has looked at is named") {
    val said = java.io.ByteArrayOutputStream()
    val _ = Console.withOut(said)(
      decode[Device](
        child2026_12.deepMerge(Json.obj("brand_new" -> Json.True)).noSpaces
      )
    )
    assert(said.toString.contains("(brand_new)"), clue = said)
  }
}
