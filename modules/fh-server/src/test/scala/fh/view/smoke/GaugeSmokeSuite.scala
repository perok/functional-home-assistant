package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.testkit.{FixtureEntries, Scene}
import io.circe.Json

/** The ring's arithmetic is CSS, so only a browser can say what it draws. */
class GaugeSmokeSuite extends SmokeSuite {

  private val entry = FixtureEntries.gauges
  private val scene = Scene.of(entry.dashboard).entities(entry.extras*)
  private val heater =
    entry.extras.find(_.entityId == "climate.heater").get

  private def part(page: Page, name: String) =
    page.locator(s".fh-gauge-$name").first()

  /** How far round `name` reaches, of the 270 degrees of the ring. */
  private def filled(page: Page, name: String): Double =
    part(page, name)
      .evaluate("e => parseFloat(getComputedStyle(e).strokeDasharray)")
      .toString
      .toDouble

  private def isDrawn(page: Page, name: String, drawn: Boolean): Unit =
    assertThat(part(page, name)).hasCSS(
      "stroke-width",
      if (!drawn) "0px"
      else if (name == "at") "16px"
      else "24px"
    )

  private def near(page: Page, name: String, degrees: Double): IO[Unit] =
    eventually(IO.blocking(filled(page, name)))(d =>
      (d - degrees).abs < 0.5
    ).void

  private def temperature(t: Option[Double]) =
    t.fold(heater.attributes - "temperature")(v =>
      heater.attributes.updated("temperature", Json.fromDoubleOrNull(v))
    )

  test("the ring is filled to the reading, follows it, and stops at its end") {
    val min = 5.0
    val max = 30.0
    def at(t: Double) = 270 * (t - min) / (max - min)
    withPage(scene) { (page, ts) =>
      for {
        _ <- near(page, "fill", at(20.5))
        _ <- near(page, "between", at(20.5) - at(19.8))
        _ <- ts.fake.emit(heater.entityId, "heat", temperature(Some(25)))
        _ <- near(page, "fill", at(25))
        _ <- ts.fake.emit(heater.entityId, "heat", temperature(Some(99)))
        _ <- near(page, "fill", 270)
      } yield ()
    }
  }

  test("a reading that is gone takes its part of the ring with it") {
    withPage(scene) { (page, ts) =>
      for {
        _ <- IO.blocking(
          List("fill", "between", "at").foreach(isDrawn(page, _, true))
        )
        _ <- ts.fake.emit(heater.entityId, "off", temperature(None))
        _ <- IO.blocking {
          List("fill", "between", "at").foreach(isDrawn(page, _, false))
          isDrawn(page, "track", true)
        }
        _ <- ts.fake.emit(heater.entityId, "heat", temperature(Some(21)))
        _ <- IO.blocking(isDrawn(page, "fill", true))
      } yield ()
    }
  }

  test("a long number and its unit stay inside the ring") {
    val co2 = entry.extras.find(_.entityId == "input_number.guests").get
    withPage(scene) { (page, ts) =>
      val gauge = page.locator(".fh-gauge").nth(1)
      val value = gauge.locator(".fh-gauge-large")
      ts.fake.emit(
        co2.entityId,
        "1695.5",
        co2.attributes.updated("unit_of_measurement", Json.fromString("ppm"))
      ) >> IO.blocking {
        assertThat(value).hasText("1695.5 ppm")
        // What the ring's inner edge leaves: 236 of the 288 it is drawn in.
        val inside =
          gauge.locator(".fh-gauge-face").boundingBox().width * 236 / 288
        val width = value.boundingBox().width
        assert(width < inside * 0.9, clue = (width, inside))
      }
    }
  }

  test("a press moves the number at once and is sent") {
    withPage(scene) { (page, ts) =>
      IO.blocking {
        page.locator(".fh-gauge button[aria-label=More]").click()
        assertThat(page.locator(".fh-gauge .fh-stepper .fh-reading"))
          .hasText("21°")
      } >> eventually(ts.fake.recordedCalls)(
        _.exists(_.service == "set_temperature")
      ).void
    }
  }
}
