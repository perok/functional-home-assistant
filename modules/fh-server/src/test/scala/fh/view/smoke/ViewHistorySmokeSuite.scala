package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.{FakePage, HouseFixture}

/** An entry in the browser's history is a VIEW, the values of the history
  * variables shown (ADR 0005), in each kind of browser: Chromium as it is, and
  * with what the others lack taken away before the page runs.
  */
class ViewHistorySmokeSuite extends SmokeSuite {

  private val head =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/core/group.pkl" as groupMod
      |import "@fh-dashboard/core/node.pkl" as nodeMod
      |
      |access = c.access.public
      |""".stripMargin

  private val entry =
    s"""$head
       |local tab = c.variable("tab")
       |local size = c.variable("size")
       |local page = c.variable("page")
       |
       |local wizard = (c.column) {
       |  id = "steps"
       |  vars { page.defaultingTo("p1").inHistory() }
       |  children {
       |    c.title("Wizard")
       |    c.select(page).options(List("p1", "p2")).style("buttons")
       |    groupMod.group("div", "paged", nodeMod.match(page.value, new Mapping {
       |      ["p1"] = c.title("step one")
       |      ["p2"] = c.title("step two")
       |    }))
       |    c.button("Leave", c.view.navigate("other"))
       |  }
       |}
       |
       |card = (c.column) {
       |  vars { tab.defaultingTo("a").inHistory(); size.defaultingTo("small") }
       |  children {
       |    c.button("Open wizard", c.view.popup("wizard", wizard))
       |    c.select(tab).options(List("a", "b")).style("buttons")
       |    c.select(size).options(List("small", "large")).style("buttons")
       |    groupMod.group("div", "tabbed", nodeMod.match(tab.value, new Mapping {
       |      ["a"] = c.title("shown a")
       |      ["b"] = c.title("shown b")
       |    }))
       |    groupMod.group("div", "sized", nodeMod.match(size.value, new Mapping {
       |      ["small"] = c.title("is small")
       |      ["large"] = c.title("is large")
       |    }))
       |  }
       |}
       |""".stripMargin

  private val other =
    s"""$head
       |card = c.button("Return", c.view.navigate("views"))
       |""".stripMargin

  private def served =
    TestServer.servedWorkspace(
      "views",
      entry,
      List(HouseFixture.kitchenLight),
      others = List("other" -> other)
    )

  private val exactText = new Page.GetByTextOptions().setExact(true)

  private def shows(page: Page, text: String): IO[Unit] =
    IO.blocking(assertThat(page.getByText(text, exactText)).isVisible())

  private def closed(page: Page): IO[Unit] =
    IO.blocking(assertThat(page.locator("dialog.fh-popup")).hasCount(0))

  private def click(page: Page, text: String): IO[Unit] =
    IO.blocking(page.getByText(text, exactText).click())

  private def query(page: Page): IO[Set[String]] =
    IO.blocking(page.evaluate("() => location.search").toString)
      .map(_.stripPrefix("?").split('&').filter(_.startsWith("v.")).toSet)

  private def at(page: Page, params: String*): IO[Unit] =
    eventually(query(page))(_ == params.toSet).void.handleErrorWith(_ =>
      query(page).map(assertEquals(_, params.toSet))
    )

  private def back(page: Page) = IO.blocking(page.goBack()).void
  private def forward(page: Page) = IO.blocking(page.goForward()).void

  /** How many entries Back can still step through on this dashboard. */
  private def beneath(page: Page): IO[Int] =
    IO.blocking(
      page.evaluate("() => history.state.fhViews.length - 1").toString.toInt
    )

  private val lacking = Map(
    FakePage.Kind.Holds -> "",
    FakePage.Kind.Named -> "delete window.NavigationPrecommitController",
    FakePage.Kind.Plain -> "delete window.NavigationPrecommitController; delete window.navigation"
  )

  private val Wizard = "v.popups=wizard"
  private val Second = "v.steps.page=p2"

  for (kind <- FakePage.Kind.values) {
    def on(name: String)(f: Page => IO[Unit]) =
      test(s"${kind.name}: $name") {
        withPageOn(served) { (page, _) =>
          IO.blocking {
            page.addInitScript(lacking(kind))
            val _ = page.reload()
          } *> f(page)
        }
      }

    on("choosing a view again goes back to its entry, the later one ahead") {
      page =>
        for {
          _ <- click(page, "b") *> shows(page, "shown b")
          _ <- at(page, "v.c.tab=b")
          _ <- click(page, "a") *> shows(page, "shown a")
          _ <- at(page)
          left <- beneath(page)
          _ = assertEquals(left, 0)
          _ <- forward(page) *> shows(page, "shown b")
          _ <- at(page, "v.c.tab=b")
        } yield ()
    }

    on("Back keeps a choice that is no view, and the entry says so") { page =>
      for {
        _ <- click(page, "b") *> at(page, "v.c.tab=b")
        _ <- click(page, "large") *> shows(page, "is large")
        _ <- at(page, "v.c.tab=b", "v.c.size=large")
        _ <- back(page) *> shows(page, "shown a")
        _ <- at(page, "v.c.size=large")
        _ <- shows(page, "is large")
      } yield ()
    }

    on("a popup Back closed reopens as it was left, in one entry") { page =>
      for {
        _ <- click(page, "Open wizard") *> at(page, Wizard)
        _ <- click(page, "p2") *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        _ <- back(page) *> shows(page, "step one") *> at(page, Wizard)
        _ <- click(page, "p2") *> at(page, Wizard, Second)
        _ <- IO.blocking(page.evaluate("() => history.go(-2)"))
        _ <- closed(page) *> at(page)
        _ <- click(page, "Open wizard") *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        left <- beneath(page)
      } yield assertEquals(left, 1)
    }

<<<<<<< HEAD
    on("a close leaves at once from a popup's own steps, and it is kept") {
      page =>
        for {
          _ <- click(page, "Open wizard") *> at(page, Wizard)
          _ <- click(page, "p2") *> at(page, Wizard, Second)
          _ <- IO.blocking(page.getByLabel("Close").click())
          _ <- closed(page) *> at(page)
          left <- beneath(page)
          _ = assertEquals(left, 0)
          _ <- click(page, "Open wizard") *> shows(page, "step two")
          _ <- at(page, Wizard, Second)
        } yield ()
=======
    on(
      "Back and Forward cross to a dashboard's popup, and on through its own"
    ) { page =>
      for {
        _ <- click(page, "Open wizard") *> at(page, Wizard)
        _ <- click(page, "p2") *> at(page, Wizard, Second)
        _ <- click(page, "Leave") *> shows(page, "Return")
        _ <- at(page)
        _ <- back(page) *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        _ <- back(page) *> shows(page, "step one") *> at(page, Wizard)
        _ <- back(page) *> closed(page) *> at(page)
        _ <- forward(page) *> shows(page, "step one") *> at(page, Wizard)
        _ <- forward(page) *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        _ <- forward(page) *> shows(page, "Return") *> at(page)
      } yield ()
>>>>>>> popup-history
    }

    on(
      "Back and Forward cross to a dashboard's popup, and on through its own"
    ) { page =>
      for {
        _ <- click(page, "Open wizard") *> at(page, Wizard)
        _ <- click(page, "p2") *> at(page, Wizard, Second)
        _ <- click(page, "Leave") *> shows(page, "Return")
        _ <- at(page)
        _ <- back(page) *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        _ <- back(page) *> shows(page, "step one") *> at(page, Wizard)
        _ <- back(page) *> closed(page) *> at(page)
        _ <- forward(page) *> shows(page, "step one") *> at(page, Wizard)
        _ <- forward(page) *> shows(page, "step two")
        _ <- at(page, Wizard, Second)
        _ <- forward(page) *> shows(page, "Return") *> at(page)
      } yield ()
    }
  }
}
