package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{Page, Route}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsStrings
import fh.view.testkit.HouseFixture

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/** Navigating by repaint (`c.view.navigate`): the page stays the same document
  * across dashboards that share a head, Back and Forward follow it, and
  * anything else is a page load.
  */
class NavigateSmokeSuite extends SmokeSuite {

  private def entry(body: String, theme: String = "") =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/theme.pkl" as themeMod
       |import "@fh-home/dump.pkl" as dump
       |
       |access = c.access.public
       |$theme
       |card = (c.column) {
       |  children {
       |$body
       |  }
       |}
       |""".stripMargin

  private val home = entry(
    """    c.title("Home page")
      |    c.button("Away", c.view.navigate("away"))
      |    c.button("Themed", c.view.navigate("themed"))
      |    c.button("Restyled", c.view.navigate("restyled"))
      |    c.button("Nowhere", c.view.navigate("nowhere"))""".stripMargin
  )

  private val away = entry(
    """    c.title("Away page")
      |    c.button("Home", c.view.navigate("home"))
      |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
      |    c.entitySlider(dump.lights.all.first)""".stripMargin
  )

  private val themed = entry(
    """    c.title("Themed page")""",
    theme = "theme = new themeMod.Theme {}"
  )

  // The same theme plus a sheet of its own: same scripts, so a repaint.
  private val restyled = entry(
    """    c.title("Restyled page")""",
    theme =
      """theme { stylesheets { "data:text/css,html%7B--fh-probe%3Arestyled%7D" } }"""
  )

  private def probe(page: Page): IO[String] =
    IO.blocking(
      page
        .evaluate(
          "() => getComputedStyle(document.documentElement).getPropertyValue('--fh-probe').trim()"
        )
        .toString
    )

  private def served =
    TestServer.servedWorkspace(
      "home",
      home,
      List(HouseFixture.kitchenLight),
      others = List("away" -> away, "themed" -> themed, "restyled" -> restyled)
    )

  private val exactText = new Page.GetByTextOptions().setExact(true)

  private def shows(page: Page, text: String): IO[Unit] =
    IO.blocking(assertThat(page.getByText(text, exactText)).isVisible())

  private def href(page: Page): IO[String] =
    IO.blocking(page.evaluate("() => location.href").toString)

  /** Set on the document: still there after a navigation means no load. */
  private def mark(page: Page): IO[Unit] =
    IO.blocking(page.evaluate("() => { window.__fhSameDocument = true }")).void

  private def sameDocument(page: Page): IO[Boolean] =
    IO.blocking(
      page.evaluate("() => window.__fhSameDocument === true").toString.toBoolean
    )

  /** Clicks a navigate, until its POST is answered. */
  private def navigate(page: Page, text: String): IO[Unit] =
    IO.blocking {
      val _ = page.waitForResponse(
        "**/sse/navigate",
        () => page.getByText(text, exactText).click()
      )
    }

  private def at(page: Page, path: String, title: String): IO[Unit] =
    shows(page, title) *> eventually(href(page))(_.endsWith(path)) *>
      transitioned(page)

  /** Until the view transition has run: while it does, the page is a snapshot
    * and a tap lands on `<html>`. Its animations start once the opening has
    * landed, a frame or two after the new root is in the DOM.
    */
  private def transitioned(page: Page): IO[Unit] =
    IO.blocking(
      page.evaluate(
        """async () => {
          |  await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))
          |  await Promise.all(document.getAnimations()
          |    .filter(a => String(a.effect?.pseudoElement ?? '').startsWith('::view-transition'))
          |    .map(a => a.finished.catch(() => {})))
          |}""".stripMargin
      )
    ).void

  /** Holds every navigate POST's answer, so the stream's opening, `fhLanded`
    * included, reaches the page first. Counts the posts.
    */
  private def holdNavigateAnswer(
      page: Page,
      hold: FiniteDuration
  ): IO[AtomicInteger] =
    IO(new AtomicInteger).flatTap(posts =>
      IO.blocking(
        page.route(
          "**/sse/navigate",
          route => {
            val _ = posts.incrementAndGet()
            val answer = route.fetch()
            Thread.sleep(hold.toMillis)
            route.fulfill(new Route.FulfillOptions().setResponse(answer))
          }
        )
      ).void
    )

  /** A click with no hit test: the view transition's snapshot covers the page
    * while a navigation is held, and a real click waits it out.
    */
  private def press(page: Page, text: String): IO[Unit] =
    IO.blocking(page.getByText(text, exactText).dispatchEvent("click"))

  /** From now on, the page's text as each view transition's update ends: what
    * the screen unfreezes on.
    */
  private def recordFreezeEnds(page: Page): IO[Unit] =
    IO.blocking(
      page.evaluate(
        """() => {
          |  window.__fhFreezeEnds = []
          |  const start = document.startViewTransition.bind(document)
          |  document.startViewTransition = (update) => {
          |    const t = start(update)
          |    t.updateCallbackDone.then(
          |      () => window.__fhFreezeEnds.push(document.body.innerText),
          |      () => {})
          |    return t
          |  }
          |}""".stripMargin
      )
    ).void

  private def freezeEnds(page: Page): IO[List[String]] =
    IO.blocking(page.evaluate("() => window.__fhFreezeEnds").asJsStrings)

  /** Back on the page opened first: the site's `/`, the home dashboard. */
  private def back(page: Page, start: String): IO[Unit] =
    shows(page, "Home page") *> eventually(href(page))(_ == start).void

  test("a link repaints the page in place, and Back and Forward follow it") {
    withPageOn(served) { (page, _) =>
      for {
        _ <- shows(page, "Home page")
        start <- href(page)
        _ <- mark(page)
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        _ <- IO.blocking(page.goBack())
        _ <- back(page, start)
        _ <- IO.blocking(page.goForward())
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield assert(same, "the page was loaded again")
    }
  }

  test("an opening that lands before the post is answered still repaints") {
    // A page that listened for `fhLanded` only once the answer came missed it,
    // then waited out its 3 s fallback: past Chrome's 4 s transition limit,
    // a page error.
    withPageOn(served) { (page, _) =>
      for {
        _ <- mark(page)
        _ <- holdNavigateAnswer(page, 1500.millis)
        _ <- IO.blocking(page.getByText("Away", exactText).click())
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield assert(same, "the page was loaded again")
    }
  }

  test("a navigation started during another is ignored") {
    // A second would post the conn the first is replacing, and the first's
    // `fhLanded` would end the second's transition.
    withPageOn(served) { (page, _) =>
      val hold = 2.seconds
      for {
        _ <- mark(page)
        posts <- holdNavigateAnswer(page, hold)
        _ <- press(page, "Away")
        _ <- shows(page, "Away page")
        _ <- press(page, "Home")
        _ <- IO.sleep(hold + 1.second)
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield {
        assertEquals(posts.get, 1)
        assert(same, "the page was loaded again")
      }
    }
  }

  test("a landing late past the freeze ends its own navigation, not the next") {
    // The stream stalls before the first opening's `fhLanded`, so the freeze
    // gives up waiting and a second navigation starts while it is still due.
    // A single landing slot let it end the second's freeze on the old page.
    withPageOn(served) { (page, ts) =>
      for {
        _ <- shows(page, "Home page")
        _ <- mark(page)
        _ <- recordFreezeEnds(page)
        _ <- ts.stallStreamAt("fhLanded(", 4.seconds)
        _ <- press(page, "Away")
        first <- eventually(freezeEnds(page))(_.nonEmpty)
        _ <- press(page, "Home")
        ends <- eventually(freezeEnds(page))(_.size == 2)
        _ <- at(page, "/d/home", "Home page")
        same <- sameDocument(page)
      } yield {
        assert(first.head.contains("Away page"), clue = first)
        assert(ends(1).contains("Home page"), clue = ends)
        assert(same, "the page was loaded again")
      }
    }
  }

  test("Back during a navigation is a page load") {
    // Back has already moved the URL, so it cannot wait for the navigation.
    withPageOn(served) { (page, _) =>
      for {
        start <- href(page)
        _ <- mark(page)
        _ <- holdNavigateAnswer(page, 2.seconds)
        _ <- press(page, "Away")
        // Landed, so `$_path` names away and Back reaches `fhNavigate`.
        _ <- shows(page, "Away page")
        _ <- eventually(href(page))(_.endsWith("/d/away"))
        _ <- IO.blocking(page.goBack())
        _ <- back(page, start)
        same <- sameDocument(page)
      } yield assert(!same, "Back during a navigation repainted")
    }
  }

  test("on the dashboard navigated to, Back closes its popup, then leaves it") {
    withPageOn(served) { (page, _) =>
      for {
        start <- href(page)
        _ <- mark(page)
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        _ <- IO.blocking(page.getByText("Open info", exactText).click())
        _ <- IO.blocking(
          assertThat(page.locator("dialog.fh-popup")).containsText("Info popup")
        )
        _ <- eventually(href(page))(_.contains("v.popups=info"))
        _ <- IO.blocking(page.goBack())
        _ <- IO.blocking(
          assertThat(page.locator("dialog.fh-popup")).hasCount(0)
        )
        _ <- eventually(href(page))(_.endsWith("/d/away"))
        _ <- IO.blocking(page.goBack())
        _ <- back(page, start)
        same <- sameDocument(page)
      } yield assert(same, "the page was loaded again")
    }
  }

  test("another theme is a page load") {
    withPageOn(served) { (page, _) =>
      for {
        _ <- mark(page)
        _ <- IO.blocking(page.getByText("Themed", exactText).click())
        _ <- at(page, "/d/themed", "Themed page")
        same <- sameDocument(page)
      } yield assert(!same, "another head was repainted in place")
    }
  }

  test(
    "a theme with its own stylesheet repaints, and the sheet comes and goes"
  ) {
    withPageOn(served) { (page, _) =>
      for {
        start <- href(page)
        _ <- mark(page)
        _ <- navigate(page, "Restyled")
        _ <- at(page, "/d/restyled", "Restyled page")
        there <- probe(page)
        _ <- IO.blocking(page.goBack())
        _ <- back(page, start)
        _ <- transitioned(page)
        gone <- probe(page)
        same <- sameDocument(page)
      } yield {
        assertEquals(there, "restyled")
        assertEquals(gone, "")
        assert(same, "the page was loaded again")
      }
    }
  }

  test("a dashboard the server does not serve is a page load") {
    // An unknown slug is gated as restrictive, so this logged-out page is sent
    // to log in at a Home Assistant the test has not got: the request is what
    // is asserted.
    withPageOn(served) { (page, _) =>
      IO.blocking(
        page.waitForRequest(
          "**/d/nowhere",
          () => page.getByText("Nowhere", exactText).click()
        )
      ).map(r => assert(r.isNavigationRequest, "not loaded as a page"))
    }
  }

  test("touch: a slider on a page navigated to, twice, sets its value once") {
    // The slider's gesture is its card script: one copy per page however often
    // the page moves between dashboards (`fhScripts`).
    withPageOn(served, touch = true) { (page, ts) =>
      for {
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        _ <- navigate(page, "Home")
        _ <- at(page, "/d/home", "Home page")
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        box <- IO.blocking(page.locator(".fh-slider").boundingBox())
        _ <- IO.blocking(
          page
            .touchscreen()
            .tap(box.x + box.width * 0.25, box.y + box.height / 2)
        )
        calls <- eventually(ts.fake.recordedCalls)(_.nonEmpty)
        _ <- IO.sleep(500.millis)
        all <- ts.fake.recordedCalls
      } yield assertEquals(all.size, 1, clue = calls)
    }
  }
}
