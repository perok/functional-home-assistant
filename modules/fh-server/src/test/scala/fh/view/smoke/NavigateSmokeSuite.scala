package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture

import scala.concurrent.duration.*

/** Navigating by repaint (`c.view.navigate`): the page stays the same document
  * across the site, Back and Forward follow it, and anything else is a page
  * load.
  */
class NavigateSmokeSuite extends SmokeSuite {

  private def entry(body: String) =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |access = c.access.public
       |card = (c.column) {
       |  children {
       |$body
       |  }
       |}
       |""".stripMargin

  private val home = entry(
    """    c.title("Home page")
      |    c.button("Away", c.view.navigate("away")).icon("mdi:home")
      |    c.button("Nowhere", c.view.navigate("nowhere"))
      |    c.button("Tall", c.view.navigate("tall"))
      |    c.button("Watching", c.view.navigate("watching"))""".stripMargin
  )

  private val away = entry(
    """    c.title("Away page")
      |    c.button("Home", c.view.navigate("home")).icon("mdi:home")
      |    c.button("Here", c.view.navigate("away")).icon("mdi:home")
      |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
      |    c.entitySlider(dump.lights.all.first)""".stripMargin
  )

  private val tall = entry(
    """    c.title("Tall page")
      |    for (i in IntSeq(1, 80)) { c.title("Row \(i)") }
      |    c.button("Home", c.view.navigate("home"))""".stripMargin
  )

  // One state, as a signal and as an element.
  private val watching = entry(
    s"""    c.title("Watching page")
       |    c.button("Lit", c.view.navigate("watching"))
       |    c.button("Unlit", c.view.navigate("watching").unlit())
       |    (c.button("Home", c.view.navigate("home"))) {
       |      secondary = c.exprOf(dump.entities.${HouseFixture.kitchenLight.dumpKey}, "'is ' + value.state")
       |    }
       |    q.from(dump.lights.all).where(q.eq(q.stateProp, "off")).render((l) -> c.title("Element off")).build()""".stripMargin
  )

  private def served =
    TestServer.servedWorkspace(
      "home",
      home,
      List(HouseFixture.kitchenLight),
      others = List(
        "away" -> away,
        "tall" -> tall,
        "watching" -> watching,
        "nowhere" -> entry(
          """    c.button("On", c.view.navigate("no-page"))"""
        )
      )
    )

  /** The home page, once its stream is open: a click before that loads. */
  private def onHome[A](f: (Page, TestServer) => IO[A]): IO[A] =
    withPageOn(served) { (page, ts) =>
      IO.blocking(
        page.evaluate("() => sessionStorage.getItem('fh.conn')").toString
      ).flatMap(ts.awaitPageStream) *> f(page, ts)
    }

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

  /** A click with no hit test: a landing's view transition covers the page with
    * its snapshot while it runs, and a real click waits it out.
    */
  private def press(page: Page, text: String): IO[Unit] =
    IO.blocking(page.getByText(text, exactText).dispatchEvent("click"))

  /** The frames the page renders in the next `ms`. */
  private def framesIn(page: Page, ms: Int): IO[Int] =
    IO.blocking(
      page
        .evaluate(
          s"""() => new Promise(done => {
             |  let n = 0
             |  const end = performance.now() + $ms
             |  const tick = t => t < end ? (n++, requestAnimationFrame(tick)) : done(n)
             |  requestAnimationFrame(tick)
             |})""".stripMargin
        )
        .toString
        .toDouble
        .toInt
    )

  /** Back on the page opened first: the site's `/`, the home dashboard. */
  private def back(page: Page, start: String): IO[Unit] =
    shows(page, "Home page") *> eventually(href(page))(_ == start).void

  test("a link repaints the page in place, and Back and Forward follow it") {
    onHome { (page, _) =>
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

  // As a Back and a Forward in one go do.
  test("any link to a page of the site repaints, and no other link is taken") {
    onHome { (page, _) =>
      def add(href: String, text: String, attrs: String = ""): IO[Unit] =
        IO.blocking(
          page.evaluate(
            s"""() => document.querySelector('.fh-cell').insertAdjacentHTML('beforebegin', `<a href="$href" $attrs><b>$text</b></a>`)"""
          )
        ).void
      for {
        _ <- mark(page)
        _ <- add("d/away", "Written")
        _ <- navigate(page, "Written")
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
        _ <- add("d/home", "Another window", "target=_blank")
        tab <- IO.blocking(
          page.waitForPopup(() =>
            page.getByText("Another window", exactText).click()
          )
        )
        _ <- IO.blocking(
          assertThat(tab.getByText("Home page", exactText)).isVisible()
        )
        stays <- href(page)
        _ <- add("manifest.webmanifest", "A file")
        _ <- IO.blocking(page.getByText("A file", exactText).click())
        _ <- eventually(href(page))(_.endsWith("manifest.webmanifest"))
      } yield {
        assert(same, clue = "the page was loaded")
        assert(stays.endsWith("/d/away"), clue = stays)
      }
    }
  }

  test("an unlit link stays as it is on its own page") {
    onHome { (page, _) =>
      def lit(text: String): IO[Boolean] =
        IO.blocking(
          page
            .getByText(text, exactText)
            .evaluate("e => !!e.closest('.fh-current-dashboard')")
            .toString
            .toBoolean
        )
      for {
        _ <- navigate(page, "Watching")
        _ <- at(page, "/d/watching", "Watching page")
        here <- lit("Lit")
        unlit <- lit("Unlit")
      } yield {
        assert(here)
        assert(!unlit)
      }
    }
  }

  test("a landing cut short by the next one is no error") {
    onHome { (page, _) =>
      IO.blocking(page.evaluate("""() => {
        document.startViewTransition(() => {})
        return document.startViewTransition(() => {}).finished
      }"""))
        .void
    }
  }

  test("the fade of a navigation is short: the page takes no taps under it") {
    onHome { (page, _) =>
      for {
        _ <- IO.blocking(page.evaluate("""() => {
            const start = document.startViewTransition
            document.startViewTransition = function (update) {
              const t = start.call(document, update)
              t.ready.then(() => (window.__fades = document.getAnimations()
                .filter((a) => a.effect.pseudoElement?.startsWith("::view-transition"))
                .map((a) => a.effect.getTiming().duration)))
              return t
            }
          }"""))
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        fades <- eventually(
          IO.blocking(
            page.evaluate("() => JSON.stringify(window.__fades ?? [])").toString
          )
        )(_ != "[]")
      } yield assert(
        fades.stripPrefix("[").stripSuffix("]").split(",").forall(_ == "120"),
        fades
      )
    }
  }

  test("Back from a short dashboard to a tall one restores its scroll") {
    // Restored while the short page was still in, the offset was cut to that
    // page's height: Datastar does not wait for the landing's view transition
    // before it applies the next event.
    onHome { (page, _) =>
      val scrollY =
        IO.blocking(page.evaluate("() => scrollY").toString.toDouble)
      for {
        _ <- navigate(page, "Tall")
        _ <- at(page, "/d/tall", "Tall page")
        _ <- IO.blocking(page.evaluate("() => scrollTo(0, 1500)"))
        left <- eventually(scrollY)(_ == 1500)
        _ <- press(page, "Home")
        _ <- at(page, "/d/home", "Home page")
        _ <- IO.blocking(page.goBack())
        _ <- at(page, "/d/tall", "Tall page")
        back <- scrollY
      } yield assertEquals(back, left)
    }
  }

  test("a change right behind the landing is on the page it lands") {
    // Datastar applies it before the landing, whose older values then win:
    // `behind` in `shell.ts` holds it.
    val landed =
      """() => { let values = ''; window.__landing = '';
        |  document.addEventListener('datastar-fetch', (e) => {
        |    values = e.detail.argsRaw?.signals ?? values;
        |    if (e.detail.argsRaw?.useViewTransition)
        |      window.__landing = values + e.detail.argsRaw.elements }, true) }""".stripMargin
    onHome { (page, ts) =>
      for {
        _ <- IO.blocking(page.evaluate(landed))
        _ <- ts.stallStreamAt("useViewTransition", 1500.millis)
        _ <- navigate(page, "Watching")
        _ <- IO.sleep(500.millis)
        _ <- ts.record(HouseFixture.kitchenLight.copy(state = "off"))
        _ <- at(page, "/d/watching", "Watching page")
        landing <- IO.blocking(page.evaluate("() => window.__landing").toString)
        _ = assert(
          landing.contains("is on") && !landing.contains("Element off"),
          "the change was not behind the landing"
        )
        _ <- shows(page, "is off")
        _ <- shows(page, "Element off")
      } yield ()
    }
  }

  test("an opening that lands before the post is answered still repaints") {
    // A page that waited for its landing only once the answer came missed it,
    // then waited out its fallback.
    onHome { (page, ts) =>
      for {
        _ <- mark(page)
        _ <- ts.holdNavigateAnswers(1500.millis)
        _ <- IO.blocking(page.getByText("Away", exactText).click())
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield assert(same, "the page was loaded again")
    }
  }

  private def link(slug: String) = s"a[href$$='d/$slug']"

  private def lit(page: Page, slug: String): IO[Boolean] =
    IO.blocking(
      page
        .locator(link(slug))
        .getAttribute("class")
        .split(' ')
        .contains("fh-current-dashboard")
    )

  private def spinning(page: Page, slug: String): IO[Boolean] =
    IO.blocking(
      // Datastar writes a true attribute empty, `aria-busy=""`.
      page.locator(s"${link(slug)} .fh-badge").getAttribute("aria-busy") != null
    )

  test(
    "a press lights the dashboard asked for at once, spins while it is slow, and the landing ends both"
  ) {
    // As a tab lights the one pressed: the ask, before any answer (ADR 0025).
    // The stream is held before the navigation's first frame, so the old page
    // stays with the ask out.
    onHome { (page, ts) =>
      for {
        _ <- shows(page, "Home page")
        _ <- mark(page)
        _ <- ts.stallStreamAt("\"_path\"", 1500.millis)
        before <- spinning(page, "away")
        _ <- press(page, "Away")
        _ <- eventually(lit(page, "away"))(identity)
        _ <- eventually(spinning(page, "away"))(identity)
        _ <- at(page, "/d/away", "Away page")
        here <- lit(page, "away")
        home <- lit(page, "home")
        spun <- spinning(page, "away")
        same <- sameDocument(page)
      } yield {
        assert(!before, "spinning before any press")
        assert(here, "the dashboard landed on is not lit")
        assert(!home, "the dashboard left is still lit")
        assert(!spun, "still spinning after the landing")
        assert(same, "the page was loaded again")
      }
    }
  }

  test("a modifier click opens a tab and asks for nothing") {
    onHome { (page, _) =>
      for {
        _ <- shows(page, "Home page")
        _ <- IO.blocking(
          page
            .locator(link("away"))
            .dispatchEvent(
              "click",
              java.util.Map.of("ctrlKey", true, "bubbles", true)
            )
        )
        _ <- IO.sleep(500.millis)
        asked <- lit(page, "away")
      } yield assert(!asked, "a click left to the browser lit its target")
    }
  }

  test("a navigation started during another is ignored") {
    // A second would post the conn the first is replacing. Taken, it would end
    // on Home.
    onHome { (page, ts) =>
      val hold = 2.seconds
      for {
        _ <- mark(page)
        _ <- ts.holdNavigateAnswers(hold)
        _ <- press(page, "Away")
        _ <- shows(page, "Away page")
        _ <- press(page, "Home")
        _ <- IO.sleep(hold + 1.second)
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield assert(same, "the page was loaded again")
    }
  }

  test("the old page keeps rendering until the landing") {
    // The view transition starts as the landing arrives, not at the press: a
    // transition held open over the post froze the screen, so the pressed
    // link's spinner never turned.
    onHome { (page, ts) =>
      for {
        _ <- shows(page, "Home page")
        _ <- mark(page)
        _ <- ts.stallStreamAt("\"_path\"", 1500.millis)
        _ <- press(page, "Away")
        frames <- framesIn(page, 500)
        _ <- at(page, "/d/away", "Away page")
        same <- sameDocument(page)
      } yield {
        // A free page draws ~30 frames in 500 ms; a frozen one none.
        assert(frames > 10, clue = frames)
        assert(same, "the page was loaded again")
      }
    }
  }

  test("Back during a navigation is a page load") {
    // Back has already moved the URL, so it cannot wait for the navigation.
    onHome { (page, ts) =>
      for {
        start <- href(page)
        _ <- mark(page)
        _ <- ts.holdNavigateAnswers(2.seconds)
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
    onHome { (page, _) =>
      for {
        start <- href(page)
        _ <- mark(page)
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        _ <- IO.blocking(page.getByText("Open info", exactText).click())
        _ <- IO.blocking(
          assertThat(page.locator("dialog.fh-popup")).containsText("Info popup")
        )
        _ <- eventually(href(page))(_.contains("v.away_root.popups=info"))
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

  test("a link to an island that does not compile is a page load") {
    // A failed island is gated as restrictive, so this logged-out page is sent
    // to log in at a Home Assistant the test has not got: the request is what
    // is asserted.
    onHome { (page, _) =>
      IO.blocking(
        page.waitForRequest(
          "**/d/nowhere",
          () => page.getByText("Nowhere", exactText).click()
        )
      ).map(r => assert(r.isNavigationRequest, "not loaded as a page"))
    }
  }

  test("touch: an edited style and script are swapped in, and run once") {
    withPageOn(served, touch = true) { (page, ts) =>
      val Edited = "window.fhEdited=(window.fhEdited||0)+1;"
      val sheets = IO.blocking(
        page
          .evaluate(
            "() => document.querySelectorAll('link[href*=\"assets/site-\"]').length"
          )
          .toString
      )
      for {
        _ <- navigate(page, "Away")
        _ <- at(page, "/d/away", "Away page")
        _ <- IO.blocking {
          val _ = page.evaluate("() => { window.stayed = true }")
        }
        _ <- ts.restyle("away")(
          _ + "\nbody{outline:3px solid red}",
          js => Edited + js
        )
        _ <- IO.blocking(
          assertThat(page.locator("body")).hasCSS("outline-width", "3px")
        )
        _ <- eventually(sheets)(_ == "1")
        _ <- IO.blocking {
          val _ = page.waitForFunction("() => window.fhEdited > 0")
        }
        // Back to the first version, whose file ran before.
        _ <- ts.restyle("away")(
          _.replace("3px solid red", "0"),
          _.stripPrefix(Edited)
        )
        _ <- IO.blocking(
          assertThat(page.locator("body")).not().hasCSS("outline-width", "3px")
        )
        stayed <- IO.blocking(page.evaluate("() => window.stayed").toString)
        _ = assertEquals(stayed, "true")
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
