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

  test("an If in a place leaves room for what is beside it") {
    val places = TestServer.servedWorkspace(
      "home",
      """amends "@fh-dashboard/entry.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-home/dump.pkl" as dump
        |local k = dump.entities.light_kitchen
        |local lit = c.iff(c.isOn(k)).then(c.label("lit"))
        |access = c.access.public
        |card = c.column(new {
        |  (c.title("Title")) { start { lit; c.icon("mdi:fan") }; end { lit; c.tap.toggle(k) } }
        |  (c.entityCard(k)) { end { lit; c.its.toggle } }
        |  (c.entitySlider(k)) { end { lit; c.its.toggle } }
        |})
        |""".stripMargin,
      FixtureEntries.parts.entities
    )
    withPageOn(places, Some(420 -> 1000)) { (page, _) =>
      IO.blocking {
        settle(page)
        assertEquals(
          eval(
            page,
            """() => { const ps = [...document.querySelectorAll('.fh-head-start,.fh-head-end,.fh-tile-end,.fh-slider-actions')]
              |    .filter(p => p.children.length > 1);
              |  return ps.length + ':' + ps.filter(p => p.lastElementChild.getBoundingClientRect().right >
              |    p.getBoundingClientRect().right + 1).map(p => p.className).join() }""".stripMargin
          ),
          "4:"
        )
      }
    }
  }

  test("a slider's track ends where its bottom starts") {
    withPageOn(served, Some(420 -> 1800)) { (page, _) =>
      IO.blocking {
        settle(page)
        assertEquals(
          eval(
            page,
            """() => { const r = e => e.getBoundingClientRect();
              |  return [...document.querySelectorAll('.fh-slider-top')].flatMap(top => {
              |    const track = top.querySelector('.fh-slider'), under = top.nextElementSibling;
              |    return [r(track).bottom <= r(top).bottom, r(under).top >= r(top).bottom + 7,
              |      r(under).width > r(top).width * .8];
              |  }).join() }""".stripMargin
          ),
          "true,true,true,true,true,true"
        )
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
              |    .find(e => e.querySelector(':scope>.fh-tile-end:not(:empty)+.fh-tile-bottom>.fh-cell'));
              |  const [row, end, first] =
              |    ['.fh-tile', '.fh-tile-end', '.fh-tile-bottom>.fh-cell'].map(s => r(card.querySelector(':scope>' + s)));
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
