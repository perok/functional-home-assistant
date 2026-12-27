package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.ColorScheme
import fh.view.runtime.TestServer
import fh.view.testkit.FixtureEntries

/** Cards as parts of a card (ADR 0015): one surface, whatever stands on it, and
  * what is in a place stands where the place says.
  */
class PartsSmokeSuite extends SmokeSuite {

  private val served = TestServer.servedWorkspace(
    "home",
    FixtureEntries.parts.source.replace(
      "\ncard = ",
      "\naccess = c.access.public\ncard = "
    ),
    FixtureEntries.parts.entities
  )

  private def eval(page: Page, js: String): String =
    page.evaluate(js).toString

  test("a card on a card draws no surface, light or dark") {
    withPageOn(served, Some(420 -> 1400)) { (page, _) =>
      IO.blocking {
        for (scheme <- List(ColorScheme.LIGHT, ColorScheme.DARK)) {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(scheme)
          )
          settle(page)
          // Whether each paints one, and how many cards were asked.
          val painted = (sel: String) =>
            eval(
              page,
              s"""() => { const xs = [...document.querySelectorAll('$sel')].map(e => {
                 |  const s = getComputedStyle(e);
                 |  return s.backgroundColor !== 'rgba(0, 0, 0, 0)' || s.boxShadow !== 'none' });
                 |  return xs.length > 0 && (xs.every(x => x) ? 'all' : xs.some(x => x) ? 'some' : 'none') }""".stripMargin
            )
          assertEquals(
            painted("article.fh-card article.fh-card:not(.fh-slider-card)"),
            "none",
            scheme
          )
          assertEquals(
            painted("article.fh-card:not(.fh-card *)"),
            "all",
            scheme
          )
        }
      }
    }
  }

  test("end is beside a card's text, bottom under it at its width") {
    withPageOn(served, Some(420 -> 1400)) { (page, _) =>
      IO.blocking {
        settle(page)
        assertEquals(
          eval(
            page,
            """() => { const r = e => e.getBoundingClientRect();
              |  const card = [...document.querySelectorAll('.fh-tile-card')]
              |    .find(e => e.querySelector(':scope>.fh-tile-end>*'));
              |  const [row, end, first] =
              |    ['.fh-tile', '.fh-tile-end', '.fh-tile-end+.fh-cell'].map(s => r(card.querySelector(':scope>' + s)));
              |  const side = first.left - r(card).left, other = r(card).right - first.right;
              |  return [end.left >= row.right - 1, end.top < row.bottom, first.top >= end.bottom - 1,
              |    Math.abs(side - other) < 1, first.width > r(card).width * .8].join() }""".stripMargin
          ),
          "true,true,true,true,true"
        )
      }
    }
  }
}
