package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture

/** A pill is as large as what points at it needs: 32px under a mouse, 44px
  * under a finger, and no card grows for it.
  */
class PillSizeSmokeSuite extends SmokeSuite {

  private val light = s"dump.entities.${HouseFixture.kitchenLight.dumpKey}"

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
         |    (c.title("Lights")) { end { c.tap.toggle($light) } }
         |    c.pill(c.tap.toggle($light)).label("A longer label")
         |    c.button("", c.tap.toggle($light)).icon("mdi:power")
         |    c.button("Open info", c.view.popup("info", c.title("Info popup")))
         |    c.entitySlider($light)
         |    (c.entitySlider($light)) { end = new Listing { c.tap.toggle($light) } }
         |  }
         |}
         |""".stripMargin,
      List(HouseFixture.kitchenLight)
    )

  /** Every pill and round button, the popup's close with them, as "WxH", a
    * labelled one's width left out; then the height of each slider card.
    */
  private def sizes(page: Page): (String, String) = {
    page.getByText("Open info").click()
    val popup = page.locator("dialog.fh-popup")
    assertThat(popup).containsText("Info popup")
    val pills = page
      .evaluate(
        """() => [...new Set([...document.querySelectorAll('.fh-chip,.fh-circle')].map(e => {
        |  const b = e.getBoundingClientRect();
        |  return (e.classList.contains('fh-circle') ? Math.round(b.width) + 'x' : 'x') + Math.round(b.height);
        |}))].sort().join(' ')""".stripMargin
      )
      .toString
    // Untitled, so nothing pushes the close to the header's end but its rule.
    val (box, x) =
      (popup.boundingBox(), popup.getByLabel("Close").boundingBox())
    assert(x.x > box.x + box.width / 2, s"${x.x} in ${box.x}+${box.width}")
    popup.getByLabel("Close").click()
    assertThat(popup).hasCount(0)
    val cards = page
      .evaluate(
        """() => [...document.querySelectorAll('.fh-slider-card')]
        |  .map(e => Math.round(e.getBoundingClientRect().height)).join(' ')""".stripMargin
      )
      .toString
    (pills, cards)
  }

  test("pills grow for a finger, and the cards holding them do not") {
    val phone = Some(390 -> 800)
    for {
      mouse <- withPageOn(served, phone)((p, _) => IO.blocking(sizes(p)))
      touch <- withPageOn(served, phone, touch = true)((p, _) =>
        IO.blocking(sizes(p))
      )
    } yield {
      assertEquals(mouse._1, "32x32 x32")
      assertEquals(touch._1, "44x44 x44")
      assertEquals(touch._2, mouse._2)
    }
  }
}
