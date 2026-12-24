package fh.view.history

import io.github.iltotore.iron.*

import java.time.{Instant, ZoneId, ZoneOffset}
import scala.jdk.CollectionConverters.*

/** The server's chart, read back as the page's parser reads it. */
class ChartSuite extends munit.FunSuite {
  import DrawnChart.*

  private def series(values: Double*): Series =
    Series(
      values.zipWithIndex.map { case (v, i) =>
        Series.Point(at(i.toLong * 60), v)
      }.toVector
    )

  private def over(seconds: Long, from: Instant = t0): Series =
    Series(
      Vector(
        Series.Point(from, 1.0),
        Series.Point(from.plusSeconds(seconds), 2.0)
      )
    )

  private def draw(
      s: Series,
      style: ChartStyle = ChartStyle(),
      zone: ZoneId = ZoneOffset.UTC
  ) = ChartSvg.draw(s, style, zone)

  private def timeLabels(svg: String) = texts(svg, "middle").map(_.content)

  test("a state holds until it changes: across, then up or down") {
    line(draw(series(1, 3, 2))) match
      case List(List(a, b, c, d, e)) =>
        assertEquals(b, (c._1, a._2))
        assertEquals(d, (e._1, c._2))
        // Up is a smaller y.
        assert(c._2 < e._2 && e._2 < a._2, clue = (a, c, e))
      case other => fail(s"not one line of five corners: $other")
  }

  test("points sit at their own times, not evenly") {
    // Recorder rows are written when a value moves, so the gaps mean something.
    val s = Series(
      Vector(at(0) -> 1.0, at(60) -> 2.0, at(600) -> 1.0)
        .map(Series.Point(_, _))
    )
    val xs = line(draw(s)).flatten.map(_._1).distinct
    assertEqualsDouble((xs(1) - xs(0)) * 10, xs(2) - xs(0), 1.0)
  }

  test("the value axis scales rather than anchoring at zero") {
    // Against zero an indoor temperature is a flat line at the top.
    val labels =
      texts(draw(series(21.4, 21.6)), "end").map(_.content.toDouble)
    assert(labels.min > 21, clue = labels)
  }

  test("value labels are round, and big ones have separators") {
    assertEquals(
      texts(draw(series(0, 3000)), "end").map(_.content),
      List("0", "1,000", "2,000", "3,000")
    )
    assertEquals(
      texts(draw(series(0.1, 0.4)), "end").map(_.content),
      List("0.1", "0.2", "0.3", "0.4")
    )
  }

  test("a unit is drawn") {
    val svg = draw(series(1, 2), ChartStyle(unit = Some("°C")))
    assert(texts(svg, "end").exists(_.content == "°C"), clue = svg)
  }

  test("the plot starts right of its longest label, whatever the unit") {
    def left(unit: Option[String], values: Double*) =
      line(draw(series(values*), ChartStyle(unit = unit))).head.head._1
    assertEquals(left(None, 11, 14), 22.0)
    assertEquals(left(Some("°C"), 11, 14), 22.0)
    assertEquals(left(Some("µg/m³"), 11, 14), 22.0)
    assert(left(None, 0, 3000) > 40)
  }

  test("a value that is not finite breaks the line") {
    val runs = line(draw(series(1, 2, Double.NaN, 3, 4)))
    assertEquals(runs.length, 2, clue = runs)
    assert(runs(0).last._1 < runs(1).head._1, clue = runs)
  }

  test("nothing to draw is an empty chart, not an error") {
    List(Series.empty, series(Double.NaN), series(5)).foreach { s =>
      val svg = draw(s)
      assert(svg.startsWith("<svg") && svg.endsWith("</svg>"), clue = svg)
      assert(!svg.contains("NaN"), clue = svg)
    }
  }

  test("each window labels round times, a midnight as its date") {
    assertEquals(
      timeLabels(draw(over(3600))),
      List("12:00", "12:10", "12:20", "12:30", "12:40", "12:50")
    )
    assertEquals(
      timeLabels(draw(over(86400))),
      List("12:00", "16:00", "20:00", "20 Sep", "04:00", "08:00")
    )
    assertEquals(
      timeLabels(draw(over(7 * 86400L))),
      List("20 Sep", "21 Sep", "22 Sep", "23 Sep", "24 Sep", "25 Sep", "26 Sep")
    )
    assertEquals(timeLabels(draw(over(30 * 86400L))).length, 6)
  }

  test("labels keep to the wall clock across a clock change") {
    // Oslo, 25 October 2026: 03:00 becomes 02:00, so the day has 25 hours.
    val oslo = ZoneId.of("Europe/Oslo")
    val midnight = Instant.parse("2026-10-24T22:00:00Z")
    assertEquals(
      timeLabels(draw(over(86400, midnight), zone = oslo)),
      List("25 Oct", "04:00", "08:00", "12:00", "16:00", "20:00")
    )
  }

  test("no colour is a literal, so a theme reaches all of it") {
    // The bytes are shared by every viewer across a light/dark switch.
    val svg = parsed(draw(series(1, 5, 2), ChartStyle(unit = Some("°C"))))
    val colours = List("fill", "stroke").flatMap(a =>
      svg.select(s"[$a]").eachAttr(a).asScala
    )
    assert(colours.exists(_.contains("--fh-chart-line")), clue = colours)
    assertEquals(
      colours.filterNot(c => c == "none" || c.startsWith("var(--fh-")),
      Nil
    )
  }

  test("what the dashboard or Home Assistant wrote is escaped") {
    val nasty = """"><script>x</script>&"""
    val svg = draw(
      series(1, 2),
      ChartStyle(line = nasty, fill = Some(nasty), unit = Some(nasty))
    )
    val doc = parsed(svg)
    assert(doc.select("script").isEmpty, clue = svg)
    assertEquals(doc.select("path[stroke-width=2]").attr("stroke"), nasty)
    assertEquals(texts(svg, "end").head.content, nasty)
  }

  test("size is honoured, because the card decides it") {
    val root = parsed(
      draw(series(1, 2), ChartStyle(width = 320, height = 90))
    ).selectFirst("svg")
    assertEquals(root.attr("width"), "320")
    assertEquals(root.attr("viewBox"), "0 0 320 90")
  }

}
