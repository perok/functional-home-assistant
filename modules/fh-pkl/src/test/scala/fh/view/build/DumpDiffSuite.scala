package fh.view.build

class DumpDiffSuite extends munit.FunSuite {

  private def entity(name: String, icon: String, area: String) =
    s"""class E_$name extends hass.SensorEntity {
       |  icon: String = "$icon"
       |}
       |
       |const hidden e_$name: E_$name = new {
       |  area_id = "$area"
       |}
       |""".stripMargin

  private val phone = entity("sensor_phone", "mdi:battery", "hall")

  test("a changed property is named with its entity, from either block") {
    assertEquals(
      DumpDiff.moved(phone, entity("sensor_phone", "mdi:power-plug", "attic")),
      List("sensor_phone area_id", "sensor_phone icon")
    )
  }

  test("a property that appears or goes is a change too") {
    val bare = phone.linesIterator.filterNot(_.contains("icon")).mkString("\n")
    assertEquals(DumpDiff.moved(bare, phone), List("sensor_phone icon"))
    assertEquals(DumpDiff.moved(phone, bare), List("sensor_phone icon"))
  }

  test("an entity that came or went is named alone; an equal dump is nothing") {
    val both = phone + entity("sensor_tv", "mdi:tv", "hall")
    assertEquals(DumpDiff.moved(phone, both), List("sensor_tv"))
    assertEquals(DumpDiff.moved(both, phone), List("sensor_tv"))
    assertEquals(DumpDiff.moved(both, both), Nil)
  }
}
