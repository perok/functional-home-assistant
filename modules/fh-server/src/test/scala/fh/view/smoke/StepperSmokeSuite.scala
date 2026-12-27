package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.{Locator, Page}
import fh.view.testkit.{FakeConfig, FixtureEntries, Scene}
import io.circe.Json

/** `c.stepper` and `c.thinSlider` in a real page. */
class StepperSmokeSuite extends SmokeSuite {

  private val entry = FixtureEntries.steppers
  private val dashboard = entry.dashboard

  private def scene(target: Option[Double] = Some(20.5)) =
    Scene
      .of(dashboard)
      .entities(entry.extras.map { e =>
        if (e.entityId == "climate.heater")
          e.copy(attributes =
            target.fold(e.attributes - "temperature")(t =>
              e.attributes.updated("temperature", Json.fromDoubleOrNull(t))
            )
          )
        else e
      }*)

  private def heater(page: Page): Locator = page.locator(".fh-stepper").first()
  private def button(page: Page, name: String): Locator =
    heater(page).locator(s"button[aria-label=$name]")

  test("quick presses add up on the page and are sent as one call") {
    withPage(scene()) { (page, ts) =>
      for {
        _ <- IO.blocking {
          (1 to 4).foreach(_ => button(page, "More").click())
          button(page, "Less").click()
          assertThat(heater(page).locator(".fh-reading")).hasText("22°")
        }
        _ <- eventually(ts.fake.recordedCalls)(_.nonEmpty)
        // Longer than the pause, for a second call that should not come.
        _ <- IO.blocking(page.waitForTimeout(900))
        calls <- ts.fake.recordedCalls
      } yield {
        assertEquals(
          calls.map(c => c.domain -> c.service),
          Vector("climate" -> "set_temperature")
        )
        assertEquals(
          calls.head.serviceData.hcursor.downField("temperature").as[Double],
          Right(22.0)
        )
      }
    }
  }

  test("it stops at the end of the range") {
    withPage(scene(Some(29.5))) { (page, _) =>
      IO.blocking {
        assertThat(button(page, "More")).isEnabled()
        button(page, "More").click()
        assertThat(button(page, "More")).isDisabled()
        assertThat(button(page, "Less")).isEnabled()
        assertThat(heater(page).locator(".fh-reading")).hasText("30°")
      }
    }
  }

  test("with nothing to add to, neither can be pressed") {
    withPage(scene(None)) { (page, _) =>
      IO.blocking {
        assertThat(heater(page).locator(".fh-reading")).hasText("–")
        assertThat(button(page, "More")).isDisabled()
        assertThat(button(page, "Less")).isDisabled()
      }
    }
  }

  test("a refused press goes back to what the device has") {
    withPage(scene(), fakeConfig = FakeConfig(failCalls = true)) { (page, _) =>
      IO.blocking {
        button(page, "More").click()
        assertThat(heater(page).locator(".fh-reading")).hasText("21°")
        assertThat(heater(page).locator(".fh-reading")).hasText("20.5°")
      }
    }
  }

  test("a thin slider sets by keyboard, and says what it sets") {
    withPage(scene()) { (page, ts) =>
      val slider = page.locator(".fh-slider-thin input[type=range]").first()
      for {
        _ <- IO.blocking {
          assertThat(slider).hasAttribute("aria-label", "media_player.speaker")
          slider.focus()
          slider.press("End")
        }
        calls <- eventually(ts.fake.recordedCalls)(_.nonEmpty)
      } yield assertEquals(calls.map(_.service), Vector("volume_set"))
    }
  }
}
