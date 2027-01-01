package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.BoundingBox
import fh.view.testkit.{PklFixture, Scene, SmokeDashboard}

/** The site's header and nav at the screen's edges around a card that grows,
  * measured in a browser: what the classes mean is CSS, which the Pkl facts
  * cannot see. The nav once sat 8 px higher on a page that did not scroll than
  * on one that did (#794), so each edge is measured on both.
  */
class LayoutFillSmokeSuite extends SmokeSuite {

  private val height = 600

  private def scene(rows: Int): Scene = {
    val (dashboard, frame) = SmokeDashboard.layoutFill(rows)
    Scene.of(dashboard, frame)
  }

  private def box(page: Page, selector: String): BoundingBox =
    page.locator(selector).first().boundingBox()

  private def bottom(b: BoundingBox): Double = b.y + b.height

  test(
    "a short page puts the nav at the screen's bottom, the card filling the rest"
  ) {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val nav = box(page, ".fh-frame-bottom")
        assertEqualsDouble(bottom(nav), height.toDouble, 0.5)
        assertEqualsDouble(box(page, ".fh-frame-top").y, 0.0, 0.5)
        assertEqualsDouble(bottom(box(page, ".fh-main")), nav.y, 0.5)
        val scrolls = page
          .evaluate("() => document.documentElement.scrollHeight")
          .toString
          .toDouble
        assertEqualsDouble(scrolls, height.toDouble, 0.5)
      }
    }
  }

  test(
    "on a long page the header and nav stay at the screen's edges while it scrolls"
  ) {
    withPage(scene(60), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val scrolls = page
          .evaluate("() => document.documentElement.scrollHeight")
          .toString
          .toDouble
        assert(scrolls > height * 1.5, clue = scrolls)
        assertEqualsDouble(
          bottom(box(page, ".fh-frame-bottom")),
          height.toDouble,
          0.5
        )
        page.evaluate(
          "() => window.scrollTo(0, document.documentElement.scrollHeight)"
        )
        assertEqualsDouble(box(page, ".fh-frame-top").y, 0.0, 0.5)
        assertEqualsDouble(
          bottom(box(page, ".fh-frame-bottom")),
          height.toDouble,
          0.5
        )
      }
    }
  }

  test("a spacer pushes what follows it to the row's end") {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val row = box(page, ".fh-frame-top > .fh-row")
        val end = box(page, ".fh-frame-top > .fh-row > :last-child")
        assertEqualsDouble(end.x + end.width, row.x + row.width, 1.0)
      }
    }
  }

  private def centre(b: BoundingBox): Double = b.x + b.width / 2
  private def middle(b: BoundingBox): Double = b.y + b.height / 2

  test(
    "capped buttons in a centred nav are equal, at the cap, and centred, whatever the theme does to <nav>"
  ) {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val nav = box(page, ".fh-frame-bottom")
        val buttons = page.locator(".fh-frame-bottom .fh-press").all()
        val boxes = (0 until buttons.size).map(buttons.get(_).boundingBox())
        assertEquals(boxes.size, 3)
        boxes.foreach(b => assertEqualsDouble(b.width, 96.0, 0.5))
        val group =
          boxes.head.x + (boxes.last.x + boxes.last.width - boxes.head.x) / 2
        assertEqualsDouble(group, centre(nav), 1.0)
      }
    }
  }

  test(
    "a centred divider title draws a line across each side's free space, the text still centred"
  ) {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val head = box(page, ".fh-head-ruled")
        val text = box(page, ".fh-head-ruled .fh-head-title .fh-text-run")
        assertEqualsDouble(centre(text), centre(head), 1.0)
        assertEqualsDouble(middle(text), middle(head), 1.0)
        def line(side: String, pseudo: String): Double =
          page
            .evaluate(
              s"getComputedStyle(document.querySelector('.fh-head-ruled>.fh-head-$side'), '$pseudo').width"
            )
            .toString
            .stripSuffix("px")
            .toDouble
        val start = line("start", "::after")
        val end = line("end", "::before")
        assert(start > 100 && end > 100, s"lines $start, $end")
      }
    }
  }

  test(
    "a title is at the left by default, one line up to its buttons; a right one ends at them"
  ) {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val left = box(page, ".left")
        assertEqualsDouble(
          box(page, ".left .fh-head-title .fh-text-run").x,
          left.x,
          0.5
        )
        val title = box(page, ".left .fh-head-title")
        val end = box(page, ".left .fh-head-end")
        assertEqualsDouble(end.x, title.x + title.width + 8, 0.5)
        assertEqualsDouble(end.x + end.width, left.x + left.width, 0.5)
        assertEquals(page.locator(".left .fh-head-start").isVisible, false)

        val text = box(page, ".right .fh-head-title .fh-text-run")
        val button = box(page, ".right .fh-head-end")
        assertEqualsDouble(text.x + text.width + 8, button.x, 1.0)
      }
    }
  }

  test("a wrapped row's buttons keep their labels' widths, on one line") {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val short = box(page, ".wrapped >> nth=0")
        val long = box(page, ".wrapped >> nth=1")
        assertEqualsDouble(short.y, long.y, 0.5)
        assert(short.width < long.width, s"$short vs $long")
        assert(short.width + long.width < 400 / 2, s"$short + $long")
      }
    }
  }

  test(
    "a centred title's text is centred in its head, a button on one side only, level with it"
  ) {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val head = box(page, ".fh-main .fh-head")
        val text = box(page, ".fh-main .fh-head-title .fh-text-run")
        val button = box(page, ".fh-main .fh-head-end .fh-text-run")
        assertEqualsDouble(centre(text), centre(head), 1.0)
        assertEqualsDouble(middle(text), middle(head), 1.0)
        assertEqualsDouble(middle(text), middle(button), 1.0)
      }
    }
  }

  test("a title in a grid takes the width it is given, else its text's") {
    val titles = PklFixture.snippet(
      """card = (c.grid) {
        |  children {
        |    c.title("Full").fullWidth().cellClass("full-title")
        |    c.title("Half").columns(6).cellClass("half-title")
        |    c.title("Own").cellClass("own-title")
        |  }
        |}.cellClass("sized")""".stripMargin
    )
    withPage(Scene.of(titles), Some(1000 -> height)) { (page, _) =>
      IO.blocking {
        val grid = box(page, ".sized")
        assertEqualsDouble(box(page, ".full-title").width, grid.width, 1.0)
        val half = box(page, ".half-title").width
        assert(half > grid.width * 0.45 && half < grid.width * 0.5, s"$half")
        val own = box(page, ".own-title").width
        assert(own < grid.width * 0.2, s"$own")
      }
    }
  }

  test("a stretched card is as tall as its row") {
    withPage(scene(2), Some(400 -> height)) { (page, _) =>
      IO.blocking {
        val row = box(page, ".fh-main .fh-row")
        val stretched = box(page, ".fh-main .fh-row > .fh-stretch")
        assertEqualsDouble(stretched.height, row.height, 0.5)
      }
    }
  }
}
