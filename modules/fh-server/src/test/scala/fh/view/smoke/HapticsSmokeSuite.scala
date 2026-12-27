package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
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
         |import "@fh-home/dump.pkl" as dump
         |
         |access = c.access.public
         |card = (c.column) {
         |  children {
         |    c.title("Page")
         |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
         |    c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})
         |  }
         |}
         |""".stripMargin,
      List(HouseFixture.kitchenLight)
    )

  private def vibrated(page: Page): String =
    page.evaluate("() => JSON.stringify(window.__vibrated)").toString

  private def recordVibrate(page: Page): Unit = {
    val _ = page.evaluate(
      """() => {
        |  window.__vibrated = [];
        |  Object.defineProperty(navigator, 'vibrate', {
        |    configurable: true,
        |    value: (p) => { window.__vibrated.push(p); return true; }
        |  });
        |}""".stripMargin
    )
  }

  test(
    "an action vibrates; a click that does nothing does not"
  ) {
    withPageOn(served) { (page, _) =>
      IO.blocking {
        recordVibrate(page)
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

  test("Back does not vibrate, even right after a tap") {
    // A tap's user activation lasts seconds, so it covers a Back's post.
    withPageOn(served) { (page, _) =>
      IO.blocking {
        recordVibrate(page)
        val popup = page.locator("dialog.fh-popup")
        page.getByText("Open info").click()
        assertThat(popup).containsText("Info popup")
        page.waitForURL("**v.home_root.popups=info**")
        page.waitForResponse(
          "**/sse/history**",
          () => { val _ = page.goBack() }
        )
        assertThat(popup).hasCount(0)
        vibrated(page)
      }
    }.map(assertEquals(_, "[50]"))
  }

  test("a popup's close vibrates") {
    withPageOn(served) { (page, _) =>
      IO.blocking {
        val popup = page.locator("dialog.fh-popup")
        page.getByText("Open info").click()
        assertThat(popup).containsText("Info popup")
        page.waitForURL("**v.home_root.popups=info**")
        recordVibrate(page)
        popup.getByLabel("Close").click()
        assertThat(popup).hasCount(0)
        vibrated(page)
      }
    }.map(assertEquals(_, "[50]"))
  }

  test("Escape closes a popup and vibrates") {
    withPageOn(served) { (page, _) =>
      IO.blocking {
        val popup = page.locator("dialog.fh-popup")
        page.getByText("Open info").click()
        assertThat(popup).containsText("Info popup")
        page.waitForURL("**v.home_root.popups=info**")
        recordVibrate(page)
        page.keyboard().press("Escape")
        assertThat(popup).hasCount(0)
        vibrated(page)
      }
    }.map(assertEquals(_, "[50]"))
  }

  test(
    "a slider's drag vibrates as it starts; a finger down or a scroll does not"
  ) {
    // A drag has no user activation before the finger lifts, so the action
    // path's check would drop it. Playwright's touchscreen only taps, so the
    // pointer events are dispatched; the slider's script reads them the same.
    withPageOn(served, touch = true) { (page, ts) =>
      def finger(kind: String, dx: Int, dy: Int) = page.evaluate(
        """([kind, dx, dy]) => {
          |  const s = document.querySelector('.fh-slider');
          |  const b = s.getBoundingClientRect();
          |  s.dispatchEvent(new PointerEvent(kind, {bubbles: true,
          |    pointerType: 'touch', pointerId: 7,
          |    clientX: b.x + b.width / 2 + dx, clientY: b.y + b.height / 2 + dy}));
          |}""".stripMargin,
        java.util.List.of(kind, dx, dy)
      )
      for {
        felt <- IO.blocking {
          recordVibrate(page)
          val _ = finger("pointerdown", 0, 0)
          val down = vibrated(page)
          val _ = finger("pointermove", 2, 20)
          val _ = finger("pointermove", 20, 40)
          val scrolled = vibrated(page)
          val _ = finger("pointerdown", 0, 0)
          val _ = finger("pointermove", 10, 0)
          val _ = finger("pointermove", 20, 0)
          (down, scrolled, vibrated(page))
        }
        calls <- ts.fake.recordedCalls
      } yield assertEquals((felt, calls), (("[]", "[]", "[50]"), Vector.empty))
    }
  }
}
