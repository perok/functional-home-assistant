package fh.view.runtime

import fh.view.testkit.{FixtureEntity, HouseFixture, PklFixture}
import fh.view.runtime.RendererTestOps.renderBody
import io.circe.Json

/** What an entity shows when a card is told nothing, `hass/readings.pkl`,
  * against Home Assistant's tile card for the same state.
  */
class EntityReadingSuite extends munit.FunSuite {

  private def text(s: String) = Json.fromString(s)
  private def number(n: Double) = Json.fromDoubleOrNull(n)

  private val dimmable =
    "supported_color_modes" -> Json.arr(text("brightness"))
  private val versions = "latest_version" -> text("2.0")

  private val cases: List[(String, String, Map[String, Json], String)] = List(
    (
      "climate",
      "heat",
      Map(
        "current_temperature" -> number(21.6),
        "temperature_unit" -> text("°C")
      ),
      "heat · 21.6 °C"
    ),
    ("climate", "heat", Map("current_temperature" -> number(21)), "heat · 21°"),
    ("climate", "off", Map("current_temperature" -> Json.Null), "off"),
    ("climate", "unavailable", Map.empty, "unavailable"),
    (
      "humidifier",
      "on",
      Map("current_humidity" -> number(43)),
      "on · 43 %"
    ),
    ("cover", "open", Map("current_position" -> number(70)), "open · 70 %"),
    ("cover", "closed", Map("current_position" -> number(0)), "closed"),
    ("cover", "open", Map.empty, "open"),
    ("valve", "open", Map("current_position" -> number(30)), "open · 30 %"),
    ("light", "on", Map(dimmable, "brightness" -> number(128)), "50 %"),
    ("light", "off", Map(dimmable, "brightness" -> Json.Null), "off"),
    ("light", "unavailable", Map(dimmable), "unavailable"),
    ("light", "on", Map.empty, "on"),
    ("fan", "on", Map("percentage" -> number(33)), "33 %"),
    ("fan", "off", Map("percentage" -> number(0)), "off"),
    ("update", "on", Map(versions), "update available"),
    ("update", "off", Map(versions), "up-to-date"),
    (
      "update",
      "off",
      Map(versions, "skipped_version" -> text("2.0")),
      "2.0"
    ),
    (
      "update",
      "on",
      Map("in_progress" -> Json.True, "update_percentage" -> number(45)),
      "installing 45 %"
    ),
    ("update", "on", Map("in_progress" -> Json.True), "installing"),
    ("update", "unavailable", Map.empty, "unavailable"),
    ("binary_sensor", "on", Map("device_class" -> text("door")), "open"),
    ("timer", "active", Map.empty, "active"),
    (
      "sensor",
      "12.4",
      Map("unit_of_measurement" -> text("°C")),
      "12.4 °C"
    )
  )

  test("an entity shows what Home Assistant's own card does") {
    val entities = cases.zipWithIndex.map {
      case ((domain, state, attrs, _), i) =>
        FixtureEntity(s"$domain.case_$i", state, attrs)
    }
    val dashboard = PklFixture.buildDashboard(
      "readings",
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |card = c.column(new {
         |${entities
          .map(e => s"  c.label(dump.entities.${e.dumpKey}.reading)")
          .mkString("\n")}
         |})
         |""".stripMargin,
      HouseFixture.dumpWith(entities*)
    )
    val html = TestRenderer(dashboard).renderBody(
      entities.map(e => e.entityId -> e.toEntityState).toMap
    )
    val shown = """data-text="[^"]*">([^<]*)<""".r
      .findAllMatchIn(html)
      .map(_.group(1))
      .toList
    assertEquals(
      shown.zip(entities.map(e => (e.domain, e.state))),
      cases.map((domain, state, _, expected) => expected -> (domain, state))
    )
  }
}
