package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture

/** A press vibrates the phone where the dashboard asks (`haptics`), outside
  * Home Assistant through `navigator.vibrate`. Inside HA's frame it is HA's own
  * `haptic` event, which needs HA's frontend and is not covered here.
  */
class HapticsSmokeSuite extends SmokeSuite {

  private def entry(haptics: String) =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |
       |access = c.access.public
       |$haptics
       |card = (c.column) {
       |  children {
       |    c.title("Page")
       |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
       |  }
       |}
       |""".stripMargin

  private def served(haptics: String) =
    TestServer.servedWorkspace(
      "home",
      entry(haptics),
      List(HouseFixture.kitchenLight)
    )

  /** Presses the button and a plain title, and returns what vibrated. */
  private def pressed(page: Page): IO[String] =
    IO.blocking {
      val _ = page.evaluate(
        """() => {
          |  window.__vibrated = [];
          |  Object.defineProperty(navigator, 'vibrate', {
          |    configurable: true,
          |    value: (p) => { window.__vibrated.push(p); return true; }
          |  });
          |}""".stripMargin
      )
      page.getByText("Page").click()
      page.waitForResponse(
        "**/sse/**",
        () => page.getByText("Open info").click()
      )
      page.evaluate("() => JSON.stringify(window.__vibrated)").toString
    }

  test("a press vibrates where the dashboard asks, and nothing else does") {
    withPageOn(served("haptics = true"))((page, _) => pressed(page))
      .map(assertEquals(_, "[50]"))
  }

  test("a dashboard that does not ask wears the site's, off by default") {
    withPageOn(served(""))((page, _) => pressed(page))
      .map(assertEquals(_, "[]"))
  }
}
