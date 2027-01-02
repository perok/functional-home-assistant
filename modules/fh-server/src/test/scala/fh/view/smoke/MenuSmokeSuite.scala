package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{Locator, Page}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture

/** `c.menu` in each place a bar has for it. */
class MenuSmokeSuite extends SmokeSuite {

  private def entry(title: String): String =
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |access = c.access.public
       |card = c.column(new { c.title("$title") })
       |""".stripMargin

  private val served = TestServer.servedWorkspace(
    "home",
    entry("Home page"),
    List(HouseFixture.kitchenLight),
    others = List("away" -> entry("Away page")),
    settings =
      """local links = c.menu(new { c.button("Go away", c.view.navigate("away")) })""",
    bars = """header = c.title("House").start(links).end(links)
             |nav = c.row(new { c.button("Home", c.view.navigate("home")); links })""".stripMargin
  )

  private def menus(page: Page): List[Locator] = {
    assertThat(page.locator(".fh-menu")).hasCount(3)
    List.tabulate(3)(page.locator(".fh-menu").nth)
  }

  private def list(menu: Locator): Locator = menu.locator(".fh-menu-list")

  test("a menu opens into the screen, and closes on Escape or a press beside") {
    withPageOn(served, Some(390 -> 700)) { (page, _) =>
      IO.blocking {
        menus(page).foreach { menu =>
          assertThat(list(menu)).not().isVisible()
          menu.locator("summary").click()
          assertThat(list(menu)).isVisible()
          val box = list(menu).boundingBox()
          assert(
            box.x >= 0 && box.y >= 0 && box.x + box.width <= 390 && box.y + box.height <= 700,
            clue = s"${box.x} ${box.y} ${box.width} ${box.height}"
          )
          page.keyboard().press("Escape")
          assertThat(list(menu)).not().isVisible()

          menu.locator("summary").click()
          assertThat(list(menu)).isVisible()
          page.mouse().click(195, 350)
          assertThat(list(menu)).not().isVisible()
        }
      }
    }
  }

  test("a link in a menu is followed, and the menu is closed behind it") {
    withPageOn(served) { (page, _) =>
      IO.blocking {
        val menu = menus(page).head
        menu.locator("summary").click()
        list(menu).getByText("Go away").click()
        assertThat(page.getByText("Away page")).isVisible()
        assertThat(list(menu)).not().isVisible()
      }
    }
  }
}
