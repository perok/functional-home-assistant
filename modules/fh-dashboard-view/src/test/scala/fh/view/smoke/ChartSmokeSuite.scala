package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{Locator, Page}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.{FakeConfig, HouseFixture}

import java.util.regex.Pattern

/** `<fh-chart>` (ADR 0032): ApexCharts takes over the server's drawing, hears
  * new readings through the card's patches, and goes when the card does.
  */
class ChartSmokeSuite extends SmokeSuite {

  private val sensor = HouseFixture.outsideTemp

  private def entry(body: String) =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |access = c.access.public
       |
       |local chart = c.history.chart(dump.entities.${sensor.dumpKey})
       |
       |card = (c.column) {
       |  children {
       |$body
       |  }
       |}
       |""".stripMargin

  private val chosen =
    "    (c.history.chooser) { children { chart.zoomable().fromChooser() } }"

  private def served(
      body: String,
      config: FakeConfig = FakeConfig()
  ) = TestServer.servedWorkspace(
    "home",
    entry(body),
    List(sensor),
    config,
    others = List(
      "away" -> entry("""    c.button("Home", c.view.navigate("home"))""")
    )
  )

  private val drawn = "fh-chart .apexcharts-svg"

  private def js(page: Page, script: String): IO[String] =
    IO.blocking(String.valueOf(page.evaluate(script)))

  private def line(page: Page): IO[String] =
    js(
      page,
      "() => document.querySelector('fh-chart').shadowRoot.querySelector('.apexcharts-area-series path[stroke-width=\"2\"]').getAttribute('d')"
    )

  private def labels(page: Page): IO[String] =
    js(
      page,
      "() => [...document.querySelector('fh-chart').shadowRoot.querySelectorAll('.apexcharts-xaxis-texts-g text')].map(t => t.textContent).join('|')"
    )

  private def requested(page: Page): IO[List[String]] =
    js(
      page,
      "() => performance.getEntriesByType('resource').map(e => e.name.split('/').pop()).join(' ')"
    ).map(_.split(' ').toList)

  private def exact(page: Page, text: String): Locator =
    page.getByText(text, new Page.GetByTextOptions().setExact(true))

  private def press(page: Page, window: String): IO[Unit] = IO.blocking {
    val _ = page.waitForResponse(
      "**/sse/call/**",
      () =>
        page
          .locator(
            ".fh-tabs a",
            new Page.LocatorOptions()
              .setHasText(Pattern.compile(s"^$window$$"))
          )
          .click()
    )
  }

  /** From a quarter to half of the plot, as a drag of the mouse. */
  private def dragAcross(page: Page): IO[Unit] = IO.blocking {
    val box = page.locator("fh-chart .apexcharts-grid").boundingBox()
    val y = box.y + box.height / 2
    page.mouse().move(box.x + box.width / 4, y)
    page.mouse().down()
    page
      .mouse()
      .move(
        box.x + box.width / 2,
        y,
        new com.microsoft.playwright.Mouse.MoveOptions().setSteps(8)
      )
    page.mouse().up()
  }

  test("the chart takes over in place, and a hover names a reading") {
    withPageOn(served("    chart.size(400, 100)")) { (page, _) =>
      val height =
        "() => { const c = document.querySelector('fh-chart'); const b = c.querySelector('svg').viewBox.baseVal; return Math.abs(Math.round(c.clientHeight - c.clientWidth * b.height / b.width)) }"
      for {
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        _ <- IO.blocking(assertThat(page.locator("fh-chart > svg")).isHidden())
        off <- js(page, height)
        _ = assertEquals(off, "0")
        _ <- IO.blocking(page.locator("fh-chart").hover())
        _ <- IO.blocking(
          assertThat(page.locator("fh-chart .apexcharts-tooltip"))
            .containsText("°C")
        )
        // The card around it replaced, not patched.
        _ <- js(
          page,
          "() => { const c = document.querySelector('.fh-chart'); c.replaceWith(c.cloneNode(true)) }"
        )
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        files <- requested(page)
      } yield {
        assert(files.exists(_.startsWith("apex-")), clue = files)
        // Not asked for, so not fetched.
        assert(!files.exists(_.startsWith("zoom-")), clue = files)
      }
    }
  }

  test("a page without a chart fetches no chart library") {
    withPageOn(served("""    c.title("nothing here")""")) { (page, _) =>
      for {
        _ <- IO.blocking(assertThat(exact(page, "nothing here")).isVisible())
        _ <- IO.blocking(page.waitForLoadState())
        files <- requested(page)
      } yield {
        assert(files.exists(_.startsWith("datastar-")), clue = files)
        assert(!files.exists(_.startsWith("apex-")), clue = files)
      }
    }
  }

  test("a static chart is the server's drawing, still following its chooser") {
    val body =
      "    (c.history.chooser) { children { chart.static().fromChooser() } }"
    withPageOn(served(body)) { (page, _) =>
      val svg = js(
        page,
        "() => document.querySelector('fh-chart > svg').outerHTML"
      )
      for {
        _ <- IO.blocking(assertThat(page.locator("fh-chart > svg")).isVisible())
        readings <- js(
          page,
          "() => document.querySelector('fh-chart').getAttribute('readings')"
        )
        _ = assertEquals(readings, "")
        day <- svg
        _ <- press(page, "7d")
        _ <- eventually(svg)(_ != day)
        _ <- IO.blocking(assertThat(page.locator("fh-chart > svg")).isVisible())
        files <- requested(page)
      } yield assert(!files.exists(_.startsWith("apex-")), clue = files)
    }
  }

  test("without the library the server's drawing stays") {
    withPageOn(served("    chart")) { (page, _) =>
      for {
        _ <- IO.blocking(page.route("**/web/apex-*", r => r.abort()))
        _ <- IO.blocking(page.reload())
        _ <- IO.blocking(assertThat(page.locator("fh-chart > svg")).isVisible())
        warned <- IO.blocking {
          val _ = page.waitForConsoleMessage(
            new Page.WaitForConsoleMessageOptions()
              .setPredicate(_.text().startsWith("fh-chart:")),
            () => { val _ = page.reload() }
          )
        }
        _ <- IO.blocking(assertThat(page.locator("fh-chart > svg")).isVisible())
      } yield warned
    }
  }

  test("a fetch that failed shows its label, not an empty chart") {
    val failing = FakeConfig(recorder =
      Some((_, _, _) => IO.raiseError(RuntimeException("no recorder")))
    )
    withPageOn(served("    chart", failing)) { (page, _) =>
      IO.blocking {
        assertThat(page.locator("fh-chart")).isVisible()
        assertThat(page.locator("fh-chart .plot")).hasCount(0)
        assertThat(page.locator("fh-chart")).not().hasText("")
      }
    }
  }

  test("another window redraws the same chart; zooming in and back") {
    withPageOn(served(chosen)) { (page, _) =>
      for {
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        _ <- js(
          page,
          "() => { window.__chart = document.querySelector('fh-chart') }"
        )
        day <- line(page)
        _ <- press(page, "7d")
        week <- eventually(line(page))(_ != day)
        same <- js(
          page,
          "() => String(window.__chart === document.querySelector('fh-chart'))"
        )
        _ = assertEquals(same, "true")
        _ <- dragAcross(page)
        zoomed <- eventually(line(page))(_ != week)
        // The window moving on by a minute, as a bucket rolling sends it.
        near <- labels(page)
        _ <- js(
          page,
          "() => { const c = document.querySelector('fh-chart'); const r = JSON.parse(c.getAttribute('readings')); r.points = r.points.map(([t, v]) => [t + 60000, v]); c.setAttribute('readings', JSON.stringify(r)) }"
        )
        _ <- eventually(line(page))(_ != zoomed)
        moved <- eventually(labels(page))(_ == near)
        // A zoom is over one window; the next is shown whole.
        _ <- press(page, "24h")
        _ <- eventually(line(page))(_ == day)
        _ <- dragAcross(page)
        _ <- eventually(line(page))(_ != day)
        _ <- IO.blocking(
          page.locator("fh-chart .apexcharts-reset-icon").click()
        )
        _ <- eventually(line(page))(_ == day)
      } yield assertEquals(moved, near)
    }
  }

  test("a chart that leaves the page is gone, and comes back drawn") {
    withPageOn(
      served(s"""    c.button("Away", c.view.navigate("away"))
                |    chart""".stripMargin)
    ) { (page, ts) =>
      def nodes = IO.blocking {
        val cdp = page.context().newCDPSession(page)
        val _ = cdp.send("HeapProfiler.collectGarbage")
        val n = cdp.send("Memory.getDOMCounters")
        cdp.detach()
        (n.get("nodes").getAsInt, n.get("jsEventListeners").getAsInt)
      }
      def go(to: String, charts: Int) =
        IO.blocking(exact(page, to).click()) *>
          IO.blocking(assertThat(page.locator(drawn)).hasCount(charts)) *>
          IO.blocking(
            assertThat(
              exact(page, if (to == "Away") "Home" else "Away")
            ).isVisible()
          )
      def visits(n: Int) =
        fs2.Stream
          .range(0, n)
          .evalMap(_ => go("Home", 1) *> go("Away", 0))
          .compile
          .drain
      for {
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        _ <- js(page, "() => sessionStorage.getItem('fh.conn')")
          .flatMap(ts.awaitPageStream)
        _ <- js(page, "() => { window.__same = true }")
        _ <- go("Away", 0) *> visits(1)
        _ <- IO.sleep(scala.concurrent.duration.DurationInt(500).millis)
        before <- nodes
        _ <- visits(4)
        _ <- IO.sleep(scala.concurrent.duration.DurationInt(500).millis)
        after <- nodes
        same <- js(page, "() => String(window.__same === true)")
      } yield {
        assertEquals(same, "true")
        // One chart is hundreds of nodes, so a kept one would show.
        assert(after._1 - before._1 < 100, clue = (before, after))
        assert(after._2 - before._2 < 10, clue = (before, after))
      }
    }
  }
}
