package fh.view.history

import hedgehog.*
import hedgehog.munit.HedgehogSuite
import io.github.iltotore.iron.*

import java.time.ZoneOffset

/** The chart over series and sizes nobody wrote down. */
class ChartPropertySuite extends HedgehogSuite {
  import DrawnChart.*

  private val genValue: Gen[Double] =
    Gen.frequency1(
      8 -> Gen.double(Range.linearFrac(-1e3, 1e3)),
      2 -> Gen.double(Range.linearFrac(-1e12, 1e12)),
      2 -> Gen.double(Range.linearFrac(-1e-6, 1e-6)),
      1 -> Gen.constant(Double.NaN)
    )

  private val genSeries: Gen[Series] =
    for {
      gaps <- Gen
        .long(Range.linear(1L, 40L * 86400))
        .list(Range.linear(0, 40))
      values <- Gen.list(genValue, Range.singleton(gaps.length))
    } yield Series(
      gaps
        .scanLeft(0L)(_ + _)
        .drop(1)
        .zip(values)
        .map((s, v) => Series.Point(at(s), v))
        .toVector
    )

  property("whatever the series and size, the drawing stays in its picture") {
    for {
      s <- genSeries.forAll
      width <- Gen.int(Range.linear(1, 1200)).forAll
      height <- Gen.int(Range.linear(1, 600)).forAll
      unit <- Gen.element1(None, Some("kWh")).forAll
      style = ChartStyle(
        width = width.refineUnsafe,
        height = height.refineUnsafe,
        unit = unit
      )
      svg = ChartSvg.draw(s, style, ZoneOffset.UTC)
      corners = line(svg).flatten
      values = texts(svg, "end").map(_.y).drop(unit.size)
      gaps = values.zip(values.drop(1)).map(_ - _)
      times = texts(svg, "middle").map(_.x)
    } yield Result
      .all(
        List(
          Result.diffNamed(
            "points",
            corners.isEmpty,
            s.points.forall(_.value.isNaN)
          )(_ == _),
          // One too small for its gutters is only drawn, not laid out.
          Result
            .assert(
              width < 150 || height < 60 || corners
                .forall((x, y) => x >= 0 && x <= width && y >= 0 && y <= height)
            )
            .log(s"outside: $corners"),
          Result
            .assert(gaps.isEmpty || gaps.max - gaps.min < 0.25)
            .log(s"value ticks uneven: $values"),
          Result
            .assert(values.length <= 8)
            .log(s"too many value ticks: $values"),
          Result
            .assert(
              times.zip(times.drop(1)).forall((a, b) => b - a > 40)
            )
            .log(s"time labels touch: $times")
        )
      )
      .log(svg)
  }
}
