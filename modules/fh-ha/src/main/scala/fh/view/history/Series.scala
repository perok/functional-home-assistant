package fh.view.history

import api.homeassistant.ws.domain.{
  HistoryPoint,
  StatisticPoint,
  StatisticsPeriod
}
import io.circe.{Codec, Decoder, Encoder}

import java.time.{Instant, ZoneId}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

/** A numeric series: ascending in time, every point the provider answered; the
  * chart stage thins it for drawing.
  *
  * No unit or name: those come from the entity's live state, and a copy here
  * could disagree with the card beside it.
  *
  * A row that is not a reading is dropped, and the line is drawn straight
  * across it. A real gap would be a null point, through the downsampler and the
  * chart, which is not done yet.
  *
  * The JSON is the history provider's answer, and the `json` stage's contract a
  * component's own chart library reads against; the chart stage decodes it
  * rather than taking a typed value so the two cannot drift.
  */
final case class Series(points: Vector[Series.Point]) derives Codec.AsObject {
  def isEmpty: Boolean = points.isEmpty

  /** The last reading carried to `at`. The recorder writes a row only when a
    * value moves, so a sensor that held one value for the whole window answers
    * ONE row — the state at its start — and a line through one point draws
    * nothing.
    */
  def heldUntil(at: Instant): Series =
    points.lastOption match {
      case Some(last) if last.at.isBefore(at) =>
        copy(points = points :+ Series.Point(at, last.value))
      case _ => this
    }

  /** One point per period up to `asOf`, at its end like a statistics bucket's:
    * the average over time, each reading counting for as long as it held. The
    * period `asOf` is in ends there.
    */
  def averagedBy(
      period: StatisticsPeriod,
      asOf: Instant,
      zone: ZoneId = ZoneId.systemDefault
  ): Series = {
    @tailrec def go(
        from: Instant,
        held: Double,
        rest: Vector[Series.Point],
        done: Vector[Series.Point]
    ): Vector[Series.Point] =
      if (!from.isBefore(asOf)) done
      else {
        val next = Window.periodAt(period, from, zone)._2
        val end = if (next.isAfter(asOf)) asOf else next
        val (inside, after) = rest.span(_.at.isBefore(end))
        val steps = Series.Point(from, held) +: inside
        val ends = inside.map(_.at) :+ end
        val weighted =
          steps.lazyZip(ends).map((p, to) => p.value * seconds(p.at, to))
        val mean = weighted.sum / seconds(from, end)
        go(end, steps.last.value, after, done :+ Series.Point(end, mean))
      }
    points.headOption.fold(this)(first =>
      Series(go(first.at, first.value, points.tail, Vector.empty))
    )
  }

  private def seconds(from: Instant, to: Instant): Double =
    java.time.Duration.between(from, to).toNanos / 1e9
}

object Series {

  final case class Point(at: Instant, value: Double)

  object Point {

    /** `[epochMillis, value]`: the `[x, y]` pair chart libraries take.
      */
    given Codec[Point] = Codec.from(
      Decoder[(Long, Double)].map((at, v) =>
        Point(Instant.ofEpochMilli(at), v)
      ),
      Encoder[(Long, Double)].contramap(p => (p.at.toEpochMilli, p.value))
    )
  }

  val empty: Series = Series(Vector.empty)

  /** An answer as CEL reads it (`ValueType.Series`): `[epochMillis, value]`
    * doubles. One that does not decode, a failed read's `""` included, has no
    * points.
    */
  def celPoints(
      json: String
  ): java.util.List[java.util.List[java.lang.Double]] =
    io.circe.parser
      .decode[Series](json)
      .fold(_ => Vector.empty, _.points)
      .map(p =>
        java.util.List.of[java.lang.Double](
          p.at.toEpochMilli.toDouble,
          p.value
        )
      )
      .asJava

  /** Sorted here: the WS contract does not promise row order. A `NaN` or
    * `Infinity` state parses as a double but is not a reading.
    */
  def fromHistory(rows: List[HistoryPoint]): Series =
    Series(
      rows
        .flatMap(r =>
          r.state.toDoubleOption.filter(_.isFinite).map(Point(r.at, _))
        )
        .sortBy(p => (p.at.getEpochSecond, p.at.getNano))
        .toVector
    )

  /** Plotted at the bucket's END, which is when its value was reached.
    *
    * `mean`, else a total sensor's `state` (the meter reading, not `sum` or
    * `change`): the same quantity [[fromHistory]] returns, so a window crossing
    * from one source to the other stays one line.
    */
  def fromStatistics(buckets: List[StatisticPoint]): Series =
    Series(
      buckets
        .flatMap(b => b.mean.orElse(b.state).map(Point(b.end, _)))
        .sortBy(p => (p.at.getEpochSecond, p.at.getNano))
        .toVector
    )
}
