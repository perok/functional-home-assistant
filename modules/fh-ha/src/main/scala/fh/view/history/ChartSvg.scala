package fh.view.history

import cats.syntax.all.*

import java.text.NumberFormat
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId, ZonedDateTime}
import java.util.Locale

/** One step line over time as SVG: the only chart the server draws (ADR 0032).
  */
object ChartSvg {

  // The process's zone, as CEL's `time_zone` reads it.
  def draw(
      series: Series,
      style: ChartStyle,
      zone: ZoneId = ZoneId.systemDefault
  ): String = {
    val runs = finiteRuns(series.points)
    val drawn = runs.flatten
    val scale = valueScale(drawn.map(_.value))
    val labels = scale.ticks.map(t => t -> scale.label(t))
    val box = plotBox(style, labels.map(_._2.length).maxOption.getOrElse(0))
    val span = TimeSpan.of(drawn)
    def x(at: Instant) = box.left + box.width * span.fraction(at)
    def y(v: Double) = box.bottom - box.height * scale.fraction(v)

    val out = new StringBuilder(4096)
    out ++= s"""<svg width="${style.width}" height="${style.height}" viewBox="0 0 ${style.width} ${style.height}" xmlns="http://www.w3.org/2000/svg" font-size="$FontSize">"""
    out ++= s"""<path fill="none" stroke="$GridColour" d="${labels
        .map((t, _) => s"M${px(box.left)} ${px(y(t))}H${px(box.right)}")
        .mkString}"/>"""
    out ++= s"""<g fill="$LabelColour" text-anchor="end">"""
    style.unit.foreach(u =>
      out ++= s"""<text x="0" y="$FontSize" text-anchor="start">${escape(
          u
        )}</text>"""
    )
    labels.foreach((t, l) =>
      out ++= text(box.left - LabelGap, y(t) + Baseline, l)
    )
    out ++= s"""</g><g fill="$LabelColour" text-anchor="middle">"""
    timeTicks(span, box.width, zone)
      .map((at, label) => x(at) -> label)
      // A centred label past here would be cut by the picture's edge.
      .filter((at, _) => at <= style.width - HalfTimeLabel)
      .foreach((at, label) => out ++= text(at, style.height - BottomGap, label))
    out ++= "</g>"
    val steps = runs.map(run => run -> stepPath(run, x, y))
    style.fill.foreach { colour =>
      val area = steps
        .map((run, path) => s"${path}V${px(box.bottom)}H${px(x(run.head.at))}Z")
        .mkString
      out ++= s"""<path fill="${escape(colour)}" d="$area"/>"""
    }
    out ++= s"""<path fill="none" stroke="${escape(
        style.line
      )}" stroke-width="2" stroke-linejoin="round" d="${steps
        .map(_._2)
        .mkString}"/></svg>"""
    out.result()
  }

  private val GridColour = "var(--fh-chart-grid, var(--fh-border))"
  private val LabelColour = "var(--fh-chart-label, var(--fh-text-dim))"
  private val FontSize = 12
  // Text sits on its baseline; this far down centres 12px digits on a line.
  private val Baseline = 4
  private val LabelGap = 8
  private val BottomGap = 6
  private val HalfTimeLabel = 17
  // No text engine here: a digit's advance at 12px, rounded up for wide fonts.
  private val DigitWidth = 7

  private final case class Box(
      left: Double,
      top: Double,
      right: Double,
      bottom: Double
  ) {
    def width: Double = right - left
    def height: Double = bottom - top
  }

  /** The picture less its gutters: the left holds the longest value label and
    * no more, the top the unit, which starts at the picture's edge and may run
    * past the labels. A picture too small for them keeps a pixel to draw in.
    */
  private def plotBox(style: ChartStyle, longestLabel: Int): Box = {
    // Never less than half the first time label, which is centred on the edge.
    val left = math
      .max(HalfTimeLabel, longestLabel * DigitWidth + LabelGap)
      .toDouble
    val top = if (style.unit.isDefined) 26.0 else 12.0
    Box(
      left,
      top,
      math.max(left + 1, style.width - 12.0),
      math.max(top + 1, style.height - 24.0)
    )
  }

  /** The points between breaks; a value that is not finite is a break. */
  private def finiteRuns(
      points: Vector[Series.Point]
  ): List[Vector[Series.Point]] = {
    val (finite, rest) =
      points.dropWhile(!_.value.isFinite).span(_.value.isFinite)
    if (finite.isEmpty) Nil else finite :: finiteRuns(rest)
  }

  /** A state holds until it changes: across, then up or down. A slope would
    * claim values nobody measured.
    */
  private def stepPath(
      run: Vector[Series.Point],
      x: Instant => Double,
      y: Double => Double
  ): String = {
    val path = new StringBuilder(run.length * 12)
    path ++= s"M${px(x(run.head.at))} ${px(y(run.head.value))}"
    run.tail.foreach(p => path ++= s"H${px(x(p.at))}V${px(y(p.value))}")
    path.result()
  }

  /** Whole multiples of `unit`, from `first` to `last`: integers, so no tick
    * drifts by a rounding error.
    */
  private final case class ValueScale(
      first: Long,
      last: Long,
      unit: BigDecimal
  ) {
    def ticks: List[Double] =
      (first to last).toList.map(k => (unit * k).toDouble)
    def fraction(v: Double): Double = {
      val low = (unit * first).toDouble
      (v - low) / ((unit * last).toDouble - low)
    }
    def label(tick: Double): String = {
      val format = NumberFormat.getNumberInstance(Locale.ROOT)
      format.setMaximumFractionDigits(math.max(0, unit.scale))
      format.format(tick)
    }
  }

  /** About three intervals. Not anchored at zero, or 21.4–21.6 °C is a flat
    * line at the top.
    */
  private def valueScale(values: Iterable[Double]): ValueScale = {
    val (low, high) =
      if (values.isEmpty) (0.0, 1.0)
      else {
        val (l, h) = (values.min, values.max)
        // Too close for a double to count steps between: a flat line, centred.
        val flat = h - l <= math.max(l.abs, h.abs) * 1e-9
        val pad = if (flat) math.max(1.0, l.abs * 1e-3) else 0.0
        (l - pad, h + pad)
      }
    val rough = (high - low) / 3
    val power = math.floor(math.log10(rough)).toInt
    val lead = rough / math.pow(10, power)
    val nice =
      if (lead < 1.5) 1 else if (lead < 3.5) 2 else if (lead < 7.5) 5 else 10
    val unit = BigDecimal(nice) * BigDecimal(10).pow(power)
    ValueScale(
      (BigDecimal(low) / unit)
        .setScale(0, BigDecimal.RoundingMode.FLOOR)
        .toLong,
      (BigDecimal(high) / unit)
        .setScale(0, BigDecimal.RoundingMode.CEILING)
        .toLong,
      unit
    )
  }

  private final case class TimeSpan(from: Instant, to: Instant) {
    private val millis = math.max(1L, to.toEpochMilli - from.toEpochMilli)
    def seconds: Double = millis / 1000.0
    def fraction(at: Instant): Double =
      (at.toEpochMilli - from.toEpochMilli).toDouble / millis
    def holds(at: Instant): Boolean = !at.isBefore(from) && !at.isAfter(to)
  }

  private object TimeSpan {
    def of(points: List[Series.Point]): TimeSpan =
      (points.headOption, points.lastOption).tupled
        .fold(TimeSpan(Instant.EPOCH, Instant.EPOCH))((a, b) =>
          TimeSpan(a.at, b.at)
        )
  }

  private val MinTickGap = 45
  private val MinutesOfDay =
    List(1, 2, 5, 10, 15, 30, 60, 120, 180, 240, 360, 720)
  private val Days = List(1, 2, 5, 7, 14, 30, 60, 90, 180, 365)
  private val DayMinutes = 24 * 60

  private val Clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
  private val DayAndMonth = DateTimeFormatter.ofPattern("d MMM", Locale.ROOT)

  /** Round times on the wall clock, so a day a clock change makes 23 or 25
    * hours keeps its labels. Midnight is its date.
    */
  private def timeTicks(
      span: TimeSpan,
      width: Double,
      zone: ZoneId
  ): List[(Instant, String)] = {
    val apart = span.seconds / 60 * MinTickGap / width
    val first = span.from.atZone(zone).toLocalDate
    val last = span.to.atZone(zone).toLocalDate
    val days = Iterator
      .iterate(first)(_.plusDays(1))
      .takeWhile(!_.isAfter(last))
    val at: Iterator[ZonedDateTime] = MinutesOfDay.find(_ >= apart) match
      case Some(step) =>
        for {
          day <- days
          minute <- Iterator.range(0, DayMinutes, step)
        } yield day.atStartOfDay.plusMinutes(minute.toLong).atZone(zone)
      case None =>
        val step = Days
          .find(_ * DayMinutes >= apart)
          .getOrElse(math.ceil(apart / DayMinutes).toInt)
        days.filter(_.toEpochDay % step == 0).map(_.atStartOfDay(zone))
    // `distinct`: the hour a clock change skips lands on the one after it.
    at.filter(t => span.holds(t.toInstant))
      .toList
      .distinct
      .map(t => t.toInstant -> label(t))
  }

  private def label(t: ZonedDateTime): String =
    if (t.toLocalTime == t.toLocalDate.atStartOfDay(t.getZone).toLocalTime)
      DayAndMonth.format(t)
    else Clock.format(t)

  private def text(x: Double, y: Double, content: String): String =
    s"""<text x="${px(x)}" y="${px(y)}">$content</text>"""

  /** A tenth of a pixel, as short as it spells. */
  private def px(v: Double): String = {
    val tenths = math.round(v * 10)
    if (tenths % 10 == 0) (tenths / 10).toString else (tenths / 10.0).toString
  }

  // The drawing goes into the page unescaped, and a unit is Home Assistant's.
  private def escape(s: String): String =
    s.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
}
