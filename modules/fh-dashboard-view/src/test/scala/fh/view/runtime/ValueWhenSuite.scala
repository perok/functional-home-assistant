package fh.view.runtime

import fh.view.runtime.RendererTestOps.renderBody
import fh.view.testkit.{FixtureEntity, HouseFixture, PklFixture}
import io.circe.Json

/** `c.value.valueWhen` and the conditions a reading makes, as they render. */
class ValueWhenSuite extends munit.FunSuite {

  private val door = FixtureEntity("binary_sensor.door", "off", Map.empty)

  private def battery(state: String) = FixtureEntity(
    "sensor.phone_battery",
    state,
    Map(
      "device_class" -> Json.fromString("battery"),
      "low_at" -> Json.fromInt(20)
    )
  )

  private lazy val dashboard = PklFixture.buildDashboard(
    "value-when",
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |local b = dump.entities.${battery("1").dumpKey}
       |card = c.entityCard(b).value(c.value.valueWhen(new {
       |  [q.entity(dump.entities.${door.dumpKey}).stateIs("on")] = "door"
       |  [b.state.isIn(List("charging", "full"))] = "charging"
       |  [c.state.gte(90)] = "full"
       |  [c.state.lt(20).and(b.live("low_at").eq(20))] = "low"
       |  [c.state.gt(0)] = "fine"
       |}, "none"))
       |""".stripMargin,
    HouseFixture.dumpWith(battery("1"), door)
  )

  private def shown(state: String, doorState: String): (String, String) = {
    val html = TestRenderer(dashboard).renderBody(
      List(battery(state), door.copy(state = doorState))
        .map(e => e.entityId -> e.toEntityState)
        .toMap
    )
    def first(r: String) =
      r.r.findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(html))
    (
      first("""class="mdi mdi-([a-z0-9-]+)""""),
      first("""data-text="[^"]*">([^<]*)<""")
    )
  }

  test("the first condition that holds gives the value, and a battery's icon") {
    val said = List(
      ("100", "off") -> ("battery", "full"),
      ("90", "off") -> ("battery-90", "full"),
      ("47.5", "off") -> ("battery-40", "fine"),
      ("9", "off") -> ("battery-alert", "low"),
      ("-3", "off") -> ("battery-unknown", "low"),
      ("charging", "off") -> ("battery-unknown", "charging"),
      ("unknown", "off") -> ("battery-unknown", "none"),
      ("unavailable", "off") -> ("battery-unknown", "none"),
      ("9", "on") -> ("battery-alert", "door")
    )
    assertEquals(
      said.map { case ((s, d), _) => (s, d) -> shown(s, d) },
      said
    )
  }
}
