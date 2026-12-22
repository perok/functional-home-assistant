package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture

/** Every action a person starts vibrates the phone, best effort and with
  * nothing in the page: outside Home Assistant through `navigator.vibrate`.
  * Inside HA's frame it is HA's own `haptic` event, which needs HA's frontend
  * and is not covered here.
  */
class HapticsSmokeSuite extends SmokeSuite {

  private val served =
    TestServer.servedWorkspace(
      "home",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |
         |access = c.access.public
         |card = (c.column) {
         |  children {
         |    c.title("Page")
         |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
         |  }
         |}
         |""".stripMargin,
      List(HouseFixture.kitchenLight)
    )

  private def vibrated(page: Page): String =
    page.evaluate("() => JSON.stringify(window.__vibrated)").toString

  test(
    "an action vibrates; a click that does nothing does not"
  ) {
    withPageOn(served) { (page, _) =>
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
        val idle = vibrated(page)
        page.waitForResponse(
          "**/sse/**",
          () => page.getByText("Open info").click()
        )
        (idle, vibrated(page))
      }
    }.map((idle, pressed) => assertEquals((idle, pressed), ("[]", "[50]")))
  }
}
