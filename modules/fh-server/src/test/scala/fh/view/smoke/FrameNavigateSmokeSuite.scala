package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsBoolean
import fh.view.testkit.HouseFixture

import scala.concurrent.duration.*

/** Going between dashboards leaves the site's frame alone: its bars are the
  * same elements, live and lit for the dashboard shown, and a popup of theirs
  * stays open.
  */
class FrameNavigateSmokeSuite extends SmokeSuite {

  private def entry(title: String, more: String = "") =
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |access = c.access.public
       |card = (c.column) { children { c.title("$title"); $more } }
       |""".stripMargin

  private val light = s"dump.entities.${HouseFixture.kitchenLight.dumpKey}"

  private val served = TestServer.servedWorkspace(
    "home",
    entry("Home page"),
    List(HouseFixture.kitchenLight),
    others = List(
      "away" -> entry(
        "Away page",
        """c.button("Open info", c.view.popup("info", c.title("Info popup")))"""
      )
    ),
    settings = s"""frame {
         |  header = (c.button("Lamp", c.tap.toggle($light))) {
         |    secondary = c.exprOf($light, "'light ' + value.state")
         |  }
         |  nav = (c.row) {
         |    children {
         |      c.button("Home", c.view.navigate("home"))
         |      c.button("Away", c.view.navigate("away"))
         |      c.button("Menu", c.view.popup("menu", new c.Column {
         |        children { c.title("Of the bar"); c.button("Go away", c.view.navigate("away")) }
         |      }))
         |    }
         |  }
         |}""".stripMargin
  )

  private def onHome[A](f: (Page, TestServer) => IO[A]): IO[A] =
    withPageOn(served) { (page, ts) =>
      IO.blocking(
        page.evaluate("() => sessionStorage.getItem('fh.conn')").toString
      ).flatMap(ts.awaitPageStream) *> f(page, ts)
    }

  private val exactText = new Page.GetByTextOptions().setExact(true)

  private def shows(page: Page, text: String): IO[Unit] =
    IO.blocking(assertThat(page.getByText(text, exactText)).isVisible())

  private def click(page: Page, text: String): IO[Unit] =
    IO.blocking(page.getByText(text, exactText).click())

  private def query(page: Page): IO[String] =
    IO.blocking(page.evaluate("() => location.search").toString)

  /** Which links are lit, by class and to a screen reader. */
  private def lit(page: Page): IO[String] =
    IO.blocking(
      page
        .evaluate(
          """() => [...document.querySelectorAll('nav a')].filter(a => {
            |  const on = a.classList.contains('fh-current-dashboard')
            |  if (on !== (a.getAttribute('aria-current') === 'page')) return true
            |  return on
            |}).map(a => a.textContent.trim()).join()""".stripMargin
        )
        .toString
    )

  /** On the bar's own element, which a replaced one would not have. */
  private def mark(page: Page): IO[Unit] =
    IO.blocking(
      page.evaluate(
        "() => { for (const e of document.querySelectorAll('nav, nav a, header')) e.__fhMark = true }"
      )
    ).void

  private def sameBars(page: Page): IO[Boolean] =
    IO.blocking(
      page
        .evaluate(
          "() => [...document.querySelectorAll('nav, nav a, header')].every(e => e.__fhMark)"
        )
        .asJsBoolean
    )

  test("the bars are the same elements, lit for the dashboard shown") {
    onHome { (page, _) =>
      for {
        first <- lit(page)
        _ <- mark(page)
        _ <- click(page, "Away")
        _ <- shows(page, "Away page")
        _ <- shows(page, "light on")
        _ <- eventually(lit(page))(_ == "Away")
        there <- sameBars(page)
        _ <- IO.blocking(page.goBack())
        _ <- shows(page, "Home page")
        _ <- shows(page, "light on")
        _ <- eventually(lit(page))(_ == "Home")
        back <- sameBars(page)
      } yield {
        assertEquals(first, "Home", "in the first HTML")
        assert(there, "the navigation replaced a bar")
        assert(back, "Back replaced a bar")
      }
    }
  }

  test("a bar's popup stays open over the next dashboard, a reload and Back") {
    onHome { (page, _) =>
      for {
        _ <- click(page, "Menu")
        _ <- shows(page, "Of the bar")
        _ <- click(page, "Go away")
        _ <- shows(page, "Away page")
        _ <- shows(page, "Of the bar")
        _ <- eventually(query(page))(_.contains("v.site_root.popups=menu"))
        _ <- IO.blocking(page.reload())
        _ <- shows(page, "Of the bar")
        _ <- shows(page, "Away page")
        // The popup is an entry of its own on each dashboard.
        _ <- IO.blocking(page.goBack())
        _ <- IO.blocking(
          assertThat(page.getByText("Of the bar", exactText)).hasCount(0)
        )
        _ <- shows(page, "Away page")
      } yield ()
    }
  }

  test("a dashboard's popup is not carried to the next dashboard's URL") {
    onHome { (page, _) =>
      for {
        _ <- click(page, "Away")
        _ <- shows(page, "Away page")
        _ <- click(page, "Open info")
        _ <- shows(page, "Info popup")
        _ <- eventually(query(page))(_.contains("v.popups=info"))
        _ <- IO.blocking(page.goBack())
        _ <- eventually(query(page))(_.isEmpty)
        _ <- IO.blocking(page.goBack())
        _ <- shows(page, "Home page")
        at <- query(page)
      } yield assertEquals(at, "")
    }
  }

  test("a change to a bar behind the landing is not lost") {
    onHome { (page, ts) =>
      for {
        _ <- ts.stallStreamAt("useViewTransition", 1500.millis)
        _ <- click(page, "Away")
        _ <- IO.sleep(500.millis)
        _ <- ts.record(HouseFixture.kitchenLight.copy(state = "off"))
        _ <- shows(page, "Away page")
        _ <- shows(page, "light off")
      } yield ()
    }
  }
}
