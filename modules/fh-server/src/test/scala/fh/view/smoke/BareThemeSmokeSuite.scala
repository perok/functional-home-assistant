package fh.view.smoke

import cats.effect.IO
import cats.syntax.all.*
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.ColorScheme
import fh.view.runtime.TestServer
import fh.view.testkit.FixtureEntries

/** Every card is usable under `new Theme {}` (ADR 0020): what it needs no theme
  * for is its own, not something the default theme's framework happens to give.
  */
class BareThemeSmokeSuite extends SmokeSuite {

  private val width = 420

  private val pages = FixtureEntries.all.map(e =>
    // The one page the fixture links to, which this site has not.
    e.slug -> e.source.replace("navigate(\"home\")", "navigate(\"cards\")")
  )

  private val served = TestServer.servedWorkspace(
    pages.head._1,
    pages.head._2,
    FixtureEntries.all.flatMap(_.entities).distinctBy(_.entityId),
    others = pages.tail,
    settings = BareThemeSmokeSuite.Settings
  )

  private def open(page: Page, slug: String): Unit = {
    val at = java.net.URI(page.url())
    val to = s"${at.getScheme}://${at.getAuthority}/d/$slug"
    assertEquals(page.navigate(to).nn.status(), 200, to)
    settle(page)
  }

  test(
    "no page is wider than the screen, wears a browser's button, or has a slider without its fill"
  ) {
    withPageOn(served, Some(width -> 1000)) { (page, _) =>
      pages.traverse_ { (slug, _) =>
        IO.blocking {
          open(page, slug)
          val wrong = page
            .evaluate(
              """() => {
                |  const box = e => e.getBoundingClientRect(), bad = [];
                |  if (document.documentElement.scrollWidth > innerWidth) bad.push('wide');
                |  for (const b of document.querySelectorAll('.fh-press,.fh-chip,.fh-circle'))
                |    if (parseFloat(getComputedStyle(b).borderTopWidth) > 0) bad.push('border ' + b.className);
                |  for (const t of document.querySelectorAll('.fh-slider')) {
                |    const input = t.querySelector('input'), fill = t.querySelector('.fh-slider-fill');
                |    if (box(t).width < 50 || box(t).height < 30) bad.push('track');
                |    if (input && Math.abs(box(input).width - box(t).width) > 1) bad.push('input');
                |    const short = parseFloat(getComputedStyle(fill).getPropertyValue('--fh-fill')) / 100;
                |    if (!t.matches('.fh-track-hue,.fh-track-kelvin') &&
                |        Math.abs(box(fill).width - box(t).width * (1 - short)) > 1) bad.push('fill');
                |  }
                |  return bad.join();
                |}""".stripMargin
            )
            .toString
          assertEquals(wrong, "", slug)
        }
      }
    }
  }

  test("a slider's button answers a press, over the track it stands on") {
    withPageOn(served, Some(width -> 1000)) { (page, ts) =>
      IO.blocking {
        open(page, "sliders")
        page.locator(".fh-slider-actions button").first().click()
      } *> eventually(ts.fake.recordedCalls)(_.nonEmpty).map(calls =>
        assertEquals(calls.map(_.service), Vector("toggle"))
      )
    }
  }

  test("a button or a slider on a card can be told from it, light or dark") {
    withPageOn(served, Some(width -> 1000)) { (page, _) =>
      IO.blocking {
        open(page, "parts")
        for (scheme <- List(ColorScheme.LIGHT, ColorScheme.DARK)) {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(scheme)
          )
          val step = page
            .evaluate(
              """() => { const rgb = e => getComputedStyle(e).backgroundColor.match(/\d+/g).slice(0, 3).map(Number);
                |  const card = rgb(document.querySelector('article.fh-card'));
                |  return Math.min(...[...document.querySelectorAll('.fh-card .fh-press,.fh-card .fh-slider-card')]
                |    .map(e => Math.abs(rgb(e)[0] - card[0]))) }""".stripMargin
            )
            .toString
            .toDouble
          assert(step >= 16, clue = scheme -> step)
        }
      }
    }
  }

  test("a popup opens on the screen, on a surface of its own") {
    withPageOn(served, Some(width -> 1000)) { (page, _) =>
      IO.blocking {
        open(page, "taps")
        page.getByText("Inline…").click()
        val dialog = page.locator("dialog.fh-popup")
        dialog.waitFor()
        val box = dialog.boundingBox()
        assert(
          box.x >= 0 && box.x + box.width <= width,
          clue = box.x -> box.width
        )
        assert(
          box.y > 100 && box.y + box.height < 900,
          clue = box.y -> box.height
        )
        assertNotEquals(
          dialog.evaluate("e => getComputedStyle(e).backgroundColor").toString,
          "rgba(0, 0, 0, 0)"
        )
      }
    }
  }
}

object BareThemeSmokeSuite {

  /** A site in no theme. */
  val Settings: String =
    """import "@fh-dashboard/theme.pkl" as themeMod
      |theme = new themeMod.Theme {}
      |access = c.access.public
      |""".stripMargin
}
