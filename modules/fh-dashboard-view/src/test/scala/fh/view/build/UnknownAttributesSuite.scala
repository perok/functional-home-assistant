package fh.view.build

import api.homeassistant.ws.domain.EntitiesEvent
import io.circe.Json

/** [[DashboardBuild.unknownAttributes]]: which names are told as misspelled. */
class UnknownAttributesSuite extends munit.FunSuite {

  private def entity(state: String, attributes: String*): EntitiesEvent.Full =
    EntitiesEvent.Full(state, attributes.map(_ -> Json.fromInt(1)).toMap)

  private val home = Map(
    "media_player.tv" -> entity("off", "source_list"),
    "sensor.mailbox" -> entity("1", "battery_voltage"),
    "sensor.garden" -> entity("unavailable"),
    "sensor.hall" -> entity("20"),
    "switch.pump" -> entity("on")
  )

  private def told(reads: (String, String)*): List[(String, List[String])] =
    DashboardBuild.unknownAttributes(
      home,
      reads.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap
    )

  test("a documented attribute is known while the entity lacks it") {
    assertEquals(
      told(
        "media_player.tv" -> "media_title",
        "media_player.tv" -> "source_list",
        "switch.pump" -> "friendly_name"
      ),
      Nil
    )
  }

  test("documented is by kind") {
    assertEquals(
      told("switch.pump" -> "media_title"),
      List("media_title" -> List("switch.pump"))
    )
  }

  test("an integration's own attribute is known while the entity has it") {
    assertEquals(told("sensor.mailbox" -> "battery_voltage"), Nil)
  }

  test("a name neither documented nor there is told, once for all it is of") {
    assertEquals(
      told(
        "switch.pump" -> "batery",
        "sensor.hall" -> "batery",
        "media_player.tv" -> "media_titel"
      ),
      List(
        "batery" -> List("sensor.hall", "switch.pump"),
        "media_titel" -> List("media_player.tv")
      )
    )
  }

  test("nothing is told of an entity that is unavailable or gone") {
    assertEquals(
      told("sensor.garden" -> "batery", "sensor.sold" -> "batery"),
      Nil
    )
  }

  test("one unavailable entity does not hide what the others say") {
    assertEquals(
      told("sensor.garden" -> "batery", "sensor.hall" -> "batery"),
      List("batery" -> List("sensor.hall"))
    )
  }

  test("a name one of several has is no misspelling") {
    assertEquals(
      told(
        "sensor.mailbox" -> "battery_voltage",
        "sensor.hall" -> "battery_voltage"
      ),
      Nil
    )
  }
}
