package fh.view.smoke

import cats.effect.IO
import cats.syntax.all.*
import com.microsoft.playwright.{Locator, Page}
import com.microsoft.playwright.options.ColorScheme
import fh.view.testkit.{HouseFixture, PklFixture, Scene}

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/** A picture on a card ([[GallerySuite]] shows how it looks): that it loads,
  * and that no picture makes the text on it unreadable.
  */
class ImageSmokeSuite extends SmokeSuite {

  private def flat(colour: String) =
    s"data:image/svg+xml,%3Csvg%20xmlns=%22http://www.w3.org/2000/svg%22%20width=%2240%22%20height=%2220%22%3E%3Crect%20width=%2240%22%20height=%2220%22%20fill=%22$colour%22/%3E%3C/svg%3E"

  private val scene = Scene.of(
    PklFixture.buildDashboard(
      "pictures-smoke",
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |local temp = dump.entities.sensor_outside_temp
         |card = (c.column) {
         |  children {
         |    c.entityCard(temp).background("${flat("black")}")
         |    c.entityCard(temp).background("${flat("white")}")
         |    c.image("${flat("black")}").label("Night")
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith()
    )
  )

  /** WCAG's, of `text` on the pixel beside the card's rounded corner. */
  private def contrast(card: Locator, text: String): Double = {
    val shot =
      ImageIO.read(new ByteArrayInputStream(card.screenshot())).nn
    val on = shot.getRGB(shot.getWidth / 2, 6)
    val under = List(on >> 16, on >> 8, on).map(_ & 0xff)
    val of = card
      .evaluate(
        s"""e => { const p = document.createElement('i'); e.append(p);
           |  p.style.color = 'color-mix(in srgb, var($text) 100%, black 0%)';
           |  const v = getComputedStyle(p).color; p.remove(); return v }""".stripMargin
      )
      .toString
    val written = "[\\d.]+".r
      .findAllIn(of.dropWhile(_ != ' '))
      .take(3)
      .map(_.toDouble * 255)
      .toList
    def light(rgb: List[Double]): Double =
      rgb
        .map(_ / 255)
        .map(v =>
          if (v <= 0.04045) v / 12.92 else math.pow((v + 0.055) / 1.055, 2.4)
        )
        .zip(List(0.2126, 0.7152, 0.0722))
        .map(_ * _)
        .sum
    val List(a, b) =
      List(light(under.map(_.toDouble)), light(written)).sorted: @unchecked
    (b + 0.05) / (a + 0.05)
  }

  test("text reads over any picture, light or dark") {
    withPage(scene, Some(420 -> 500)) { (page, _) =>
      List(ColorScheme.LIGHT, ColorScheme.DARK).traverse_ { scheme =>
        IO.blocking {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(scheme)
          )
          settle(page)
          val found = for {
            i <- List(0, 1)
            text <- List("--fh-text", "--fh-text-dim")
          } yield (i, text) -> contrast(
            page.locator("article.fh-pictured").nth(i),
            text
          )
          assert(found.forall(_._2 >= 4.5), clue = (scheme, found))
          // The picture is there: a black and a white one differ.
          assertNotEquals(found(0)._2, found(2)._2, clue = (scheme, found))
        }
      }
    }
  }

  test("a picture part loads, and says what it shows") {
    withPage(scene, Some(420 -> 500)) { (page, _) =>
      IO.blocking {
        val img = page.getByAltText("Night")
        img.scrollIntoViewIfNeeded()
        page.waitForFunction(
          "() => document.querySelector('.fh-image>img').naturalWidth === 40"
        )
        ()
      }
    }
  }
}
