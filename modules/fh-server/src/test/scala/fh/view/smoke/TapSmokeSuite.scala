package fh.view.smoke

import api.homeassistant.Unanswered
import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.AriaRole
import fh.view.testkit.{FakeConfig, FixtureEntries, Scene, ServiceCall}

/** `c.view.confirmPopup`, `c.tap.run` and `c.view.link` in a real page. */
class TapSmokeSuite extends SmokeSuite {

  private val entry = FixtureEntries.outward
  private val dashboard = entry.dashboard
  private val scene = Scene.of(dashboard).entities(entry.extras*)

  private def button(page: Page, name: String) =
    page.getByRole(
      AriaRole.BUTTON,
      Page.GetByRoleOptions().setName(name).setExact(true)
    )

  private def restarts(calls: Vector[ServiceCall]) =
    calls.filter(_.service == "restart")

  test("a confirmed tap is sent once it is confirmed, and the popup closes") {
    withPage(scene) { (page, ts) =>
      for {
        _ <- IO.blocking {
          button(page, "Restart").click()
          assertThat(page.locator("dialog.fh-popup"))
            .containsText("Restart Home Assistant?")
        }
        before <- ts.fake.recordedCalls
        _ <- IO.blocking(button(page, "Yes").click())
        _ <- eventually(ts.fake.recordedCalls)(restarts(_).nonEmpty)
        _ <- IO.blocking(
          assertThat(page.locator("dialog.fh-popup")).hasCount(0)
        )
        after <- ts.fake.recordedCalls
      } yield {
        assertEquals(restarts(before), Vector.empty)
        assertEquals(restarts(after).map(_.domain), Vector("homeassistant"))
      }
    }
  }

  test("a cancelled one is not") {
    withPage(scene) { (page, ts) =>
      IO.blocking {
        button(page, "Restart").click()
        button(page, "Cancel").click()
        assertThat(page.locator("dialog.fh-popup")).hasCount(0)
      } >> ts.fake.recordedCalls.map(cs =>
        assertEquals(restarts(cs), Vector.empty)
      )
    }
  }

  test("a refused one leaves the popup open, and says why over it") {
    withPage(scene, fakeConfig = FakeConfig(failCalls = true)) { (page, _) =>
      IO.blocking {
        button(page, "Restart").click()
        button(page, "Yes").click()
        val toast = page.locator(".fh-toast")
        assertThat(toast).isVisible()
        assertThat(button(page, "Yes")).hasClass(
          java.util.regex.Pattern.compile("fh-error")
        )
        assertThat(page.locator("dialog.fh-popup")).hasCount(1)
        // A click reaches it: Playwright refuses one something else covers.
        toast.click()
        assertThat(toast).hasCount(0)
      }
    }
  }

  test("one whose connection ends before its answer closes the popup") {
    withPage(
      scene,
      fakeConfig = FakeConfig(failCalls = true, failure = new Unanswered)
    ) { (page, _) =>
      IO.blocking {
        button(page, "Restart").click()
        button(page, "Yes").click()
        assertThat(page.locator("dialog.fh-popup")).hasCount(0)
        assertThat(page.locator(".fh-toast")).isVisible()
      }
    }
  }

  test("a link out opens a tab and leaves the dashboard, from a card too") {
    withPage(scene) { (page, _) =>
      IO.blocking {
        val link = page.locator("a[target=_blank]")
        assertThat(link).hasAttribute(
          "href",
          "https://www.home-assistant.io/docs?a=1&b=2"
        )
        val here = page.url
        page.evaluate("window.open = (...a) => { window.__opened = a }")
        page.locator("[data-on\\:click*='example.org']").click()
        assertEquals(
          page.evaluate("window.__opened[0]").toString,
          "https://example.org/kitchen"
        )
        assertEquals(page.url, here)
      }
    }
  }
}
