package fh.view.runtime

import cats.effect.IO
import fh.view.testkit.{DumpOnTimeout, FixtureEntity, HouseFixture}
import io.circe.Json

/** A sensor that reports `nan`, as some integrations do while they have no
  * reading: its own card shows that word, as Home Assistant does, and the page
  * goes on.
  */
class NotANumberSuite extends DumpOnTimeout {

  private val battery = FixtureEntity(
    "sensor.phone_battery",
    "80",
    Map(
      "friendly_name" -> Json.fromString("Phone"),
      "device_class" -> Json.fromString("battery"),
      "unit_of_measurement" -> Json.fromString("%")
    )
  )
  private val door = HouseFixture.frontDoor

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/core/simple.pkl" as simpleMod
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.entityCard(dump.entities.${battery.dumpKey}).value(simpleMod.duration(60))
       |    c.entityCard(dump.entities.${door.dumpKey})
       |  }
       |}
       |""".stripMargin

  private def served[A](f: TestDashboard => IO[A]): IO[A] =
    TestDashboard.fromWorkspace("nan", entry, List(battery, door)).use(f)

  test("a page opened while a sensor is not a number shows the word") {
    served(ts =>
      ts.record(battery.copy(state = "nan")) *> ts
        .page()
        .map { html =>
          assert(html.contains(">nan<"), clue = html)
          assert(html.contains("Front Door"), clue = html)
        }
    )
  }

  test("a sensor that stops being a number leaves the rest of the page live") {
    served(ts =>
      ts.sentAfter(
        ts.change(battery.entityId, "NaN") *> ts.change(door.entityId, "on")
      ).map(sent => {
        assert(sent.contains("\"NaN\""), clue = sent)
        assert(sent.contains("open"), clue = sent)
      })
    )
  }
}
