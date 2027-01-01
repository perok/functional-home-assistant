package fh.view.smoke

import cats.effect.IO
import cats.syntax.all.*
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsBoolean
import fh.view.testkit.{HouseFixture, PklFixture}

/** Only an open popup can be reached (`src/js/modal.ts`, ADR 0002): the focus
  * goes in, stays in and comes back out, whatever patches the page behind it.
  */
class PopupFocusSmokeSuite extends SmokeSuite {

  private val served = TestServer.servedWorkspace(
    "popup-focus",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |access = c.access.public
       |
       |local second = c.title("Second popup")
       |local first = new c.Column {
       |  children {
       |    c.title("First popup")
       |    c.button("Open second", c.view.popup("second", second))
       |  }
       |}
       |
       |card = (c.column) {
       |  children {
       |    c.button("Before", c.view.popup("second", second))
       |    c.button("Open first", (c.view.popup("first", first)) { title = "Named" })
       |    c.button("Details", c.view.moreInfo(dump.entities.${HouseFixture.kitchenLight.dumpKey}))
       |    c.button("After", c.view.popup("second", second))
       |  }
       |}
       |""".stripMargin,
    List(HouseFixture.kitchenLight)
  )

  private val framed = TestServer.served(
    PklFixture.buildDashboard(
      "popup-framed",
      """amends "@fh-dashboard/entry.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |access = c.access.public
        |card = c.button("In the dashboard", c.view.popup("d", c.title("Of the dashboard")))
        |""".stripMargin
    ),
    Nil,
    root = PklFixture
      .buildSite(
        "home",
        """amends "@fh-dashboard/site.pkl"
          |import "@fh-dashboard/components.pkl" as c
          |card = (c.frame) {
          |  nav = c.button("In the bar", c.view.popup("b", c.title("Of the bar")))
          |  main = (c.islands) { islands { ["home"] { card = c.title("Home") } } }
          |}
          |""".stripMargin
      )
      ._2
  )

  private val nested = TestServer.servedWorkspace(
    "popup-nested",
    """amends "@fh-dashboard/entry.pkl"
      |import "@fh-dashboard/components.pkl" as c
      |access = c.access.public
      |card = (c.column) {
      |  children {
      |    (c.row) { children { c.button("In the floor", c.view.popup("f", c.title("Of the floor"))) } }
      |    (c.row) {
      |      children {
      |        c.button("Beside", c.view.popup("f", c.title("Of the floor")))
      |        (c.islands) {
      |          default = "room"
      |          islands {
      |            ["room"] { card = c.button("In the room", c.view.popup("r", c.title("Of the room"))) }
      |          }
      |        }
      |      }
      |    }
      |  }
      |}
      |""".stripMargin,
    Nil
  )

  private def dialog(page: Page) = page.locator("dialog.fh-popup")

  private def button(page: Page, text: String) =
    page.locator("button", new Page.LocatorOptions().setHasText(text)).first()

  private def press(page: Page, key: String): IO[Unit] =
    IO.blocking(page.keyboard().press(key))

  /** Opened from the keyboard, so the opener has the focus in any browser. */
  private def openWithKey(page: Page, text: String, shows: String): IO[Unit] =
    IO.blocking(button(page, text).focus()) *> press(page, "Enter") *>
      IO.blocking(assertThat(dialog(page)).containsText(shows)) *>
      eventually(focusIn(page))(_ == "popup").void

  /** Where the focus is: the popup, the dashboard behind it, or neither. */
  private def focusIn(page: Page): IO[String] =
    IO.blocking(
      page
        .evaluate(
          """() => {
            |  const a = document.activeElement
            |  return a.closest('dialog.fh-popup') ? 'popup'
            |    : a.closest('#site_root') ? 'dashboard: ' + a.textContent.trim() : 'neither'
            |}""".stripMargin
        )
        .toString
    )

  private def closed(page: Page): IO[Unit] =
    IO.blocking(assertThat(dialog(page)).hasCount(0))

  test("Tab stays off the dashboard behind a popup, and closing goes back") {
    withPageOn(served) { (page, _) =>
      for {
        _ <- openWithKey(page, "Open first", "First popup")
        seen <- (press(page, "Tab") *> focusIn(page)).replicateA(8)
        _ <- press(page, "Escape")
        _ <- closed(page)
        _ <- eventually(focusIn(page))(_ == "dashboard: Open first")
      } yield {
        assert(!seen.exists(_.startsWith("dashboard")), seen)
        assert(seen.contains("popup"), seen)
      }
    }
  }

  test(
    "a popup opened from a popup takes the focus, and the first opener gets it"
  ) {
    withPageOn(served) { (page, _) =>
      for {
        _ <- openWithKey(page, "Open first", "First popup")
        _ <- openWithKey(page, "Open second", "Second popup")
        inert <- behindIsInert(page)
        _ <- IO.blocking(page.goBack())
        _ <- IO.blocking(assertThat(dialog(page)).containsText("First popup"))
        _ <- eventually(focusIn(page))(_ == "popup")
        _ <- press(page, "Escape")
        _ <- closed(page)
        _ <- eventually(focusIn(page))(_ == "dashboard: Open first")
      } yield assert(inert)
    }
  }

  private def behindIsInert(page: Page): IO[Boolean] =
    IO.blocking(
      page
        .evaluate(
          "() => document.querySelector('#popup_focus_root > .fh-page').inert"
        )
        .asJsBoolean
    )

  test("a repaint leaves the dashboard blocked") {
    withPageOn(served) { (page, _) =>
      for {
        _ <- openWithKey(page, "Open first", "First popup")
        // The page as the server writes it, morphed over this one: a repaint.
        marked <- IO.blocking(
          page
            .evaluate(
              """async () => {
                |  const frame = document.querySelector('#popup_focus_root > .fh-page')
                |  frame.dataset.mark = 'old'
                |  const html = await (await fetch(location.href)).text()
                |  const root = new DOMParser().parseFromString(html, 'text/html')
                |    .getElementById('popup_focus_root').outerHTML
                |  document.dispatchEvent(new CustomEvent('datastar-fetch', { detail: {
                |    type: 'datastar-patch-elements',
                |    el: document.body,
                |    argsRaw: { selector: '#popup_focus_root', elements: root },
                |  }}))
                |  return 'mark' in document.querySelector('#popup_focus_root > .fh-page').dataset
                |}""".stripMargin
            )
            .asJsBoolean
        )
        _ = assert(!marked, "control: the repaint reached the frame")
        inert <- behindIsInert(page)
        _ <- press(page, "Escape")
        _ <- closed(page)
        after <- eventually(behindIsInert(page))(!_)
      } yield {
        assert(inert, "the repaint lifted `inert`")
        assert(!after)
      }
    }
  }

  test("a message is reachable while a popup is open") {
    withPageOn(served) { (page, _) =>
      for {
        _ <- openWithKey(page, "Open first", "First popup")
        _ <- IO.blocking(page.evaluate("() => fhToast('Did not work')"))
        _ <- IO.blocking(page.locator(".fh-toast").click())
        _ <- IO.blocking(assertThat(page.locator(".fh-toast")).hasCount(0))
        _ <- IO.blocking(assertThat(dialog(page)).hasCount(1))
      } yield ()
    }
  }

  test("a page opened on a popup blocks the dashboard, and closing frees it") {
    withPageOn(served) { (page, _) =>
      for {
        start <- IO.blocking(page.url())
        sep = if (start.contains("?")) "&" else "?"
        _ <- IO.blocking(
          page.navigate(s"$start${sep}v.popup_focus_root.popups=first")
        )
        _ <- eventually(focusIn(page))(_ == "popup")
        inert <- behindIsInert(page)
        _ <- press(page, "Escape")
        _ <- closed(page)
        _ <- eventually(behindIsInert(page))(!_)
      } yield assert(inert)
    }
  }

  test("a popup is named by its title, its entity, or its id") {
    def named(page: Page, opener: String, name: String): IO[Unit] =
      IO.blocking {
        button(page, opener).click()
        assertThat(dialog(page)).hasAttribute("aria-label", name)
        page.keyboard().press("Escape")
        assertThat(dialog(page)).hasCount(0)
      }
    withPageOn(served) { (page, _) =>
      List(
        "Open first" -> "Named",
        "Details" -> "Kitchen",
        "After" -> "second"
      ).traverse_((opener, name) => named(page, opener, name))
    }
  }

  test("a popup of an island inside another covers and blocks the one around") {
    withPageOn(nested) { (page, _) =>
      def blocked(text: String): IO[(Boolean, Boolean)] = IO.blocking {
        val b = button(page, text)
        val inert = b.evaluate("e => e.closest('[inert]') !== null").asJsBoolean
        val covered = b
          .evaluate(
            """e => {
              |  const r = e.getBoundingClientRect()
              |  const at = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2)
              |  return !e.contains(at)
              |}""".stripMargin
          )
          .asJsBoolean
        (inert, covered)
      }
      val both = List("In the floor", "Beside")
      for {
        before <- both.traverse(blocked)
        _ <- openWithKey(page, "In the room", "Of the room")
        ofRoom <- both.traverse(blocked)
        _ <- press(page, "Escape") *> closed(page)
        _ <- both.traverse_(b => eventually(blocked(b))(_ == (false, false)))
        _ <- openWithKey(page, "Beside", "Of the floor")
        ofFloor <- blocked("In the room")
        _ <- press(page, "Escape") *> closed(page)
        _ <- eventually(blocked("In the room"))(_ == (false, false))
      } yield {
        assertEquals(before, both.as((false, false)))
        assertEquals(ofRoom, both.as((true, true)))
        assertEquals(ofFloor, (true, true))
      }
    }
  }

  /** The dashboard's popup is inside the frame's `<main>`, so the bars are not
    * its siblings: each level up to the page has its own to block.
    */
  test(
    "a dashboard's popup blocks the site's bars, and a bar's the dashboard"
  ) {
    withPageOn(framed) { (page, _) =>
      def inert(text: String): IO[Boolean] = IO.blocking(
        button(page, text)
          .evaluate("e => e.closest('[inert]') !== null")
          .asJsBoolean
      )
      for {
        before <- (inert("In the bar"), inert("In the dashboard")).tupled
        _ <- openWithKey(page, "In the dashboard", "Of the dashboard")
        ofDashboard <- inert("In the bar")
        _ <- press(page, "Escape") *> closed(page)
        _ <- eventually(inert("In the bar"))(!_)
        _ <- openWithKey(page, "In the bar", "Of the bar")
        ofBar <- inert("In the dashboard")
        _ <- press(page, "Escape") *> closed(page)
        _ <- eventually(inert("In the dashboard"))(!_)
      } yield {
        assertEquals(before, (false, false))
        assert(
          ofDashboard,
          "the bar was reachable behind the dashboard's popup"
        )
        assert(ofBar, "the dashboard was reachable behind the bar's popup")
      }
    }
  }
}
