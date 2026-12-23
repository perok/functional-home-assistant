package fh.view.history

import io.circe.Decoder
import io.circe.derivation.{Configuration, ConfiguredDecoder}
import io.github.iltotore.iron.*
import io.github.iltotore.iron.circe.given
import io.github.iltotore.iron.constraint.numeric.Positive

/** Everything about a chart that is not its data.
  *
  * Every colour is a CSS custom property, never a literal: the SVG is drawn
  * once and shared by every viewer, so a light/dark switch or a theme's palette
  * has to reach it through the page's CSS rather than through the bytes. A
  * theme sets `--fh-chart-*`; left unset, each falls back to the base tokens.
  */
final case class ChartStyle(
    width: ChartStyle.Size = 400,
    height: ChartStyle.Size = 160,
    line: String = "var(--fh-chart-line, var(--fh-accent))",
    fill: Option[String] = Some("var(--fh-chart-fill, transparent)"),
    /** The entity's own `unit_of_measurement`, so it agrees with the card. */
    unit: Option[String] = None
)

object ChartStyle {

  /** Pkl already refuses a size that is not positive; this is the type that
    * says so, for a hand-written wire.
    */
  type Size = Int :| DescribedAs[Positive, "chart size must be positive"]

  private given Configuration = Configuration.default.withDefaults

  /** `components/history.pkl`'s `ChartParams`; an absent field is the default
    * here.
    */
  given Decoder[ChartStyle] = ConfiguredDecoder.derived[ChartStyle]
}
