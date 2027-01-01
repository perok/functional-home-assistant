package fh.view.smoke

import cats.effect.IO
import cats.syntax.all.*
import com.microsoft.playwright.{Locator, Page}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.TestServer
import fh.view.testkit.{FakeConfig, HouseFixture}

import java.util.regex.Pattern

/** `<fh-chart>` (ADR 0032): ApexCharts draws the card's readings, hears new
  * ones through its patches, and goes when the card does.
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
  private val unavailable = "Chart unavailable"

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

  test("the readings are drawn in the box sent, and a hover names one") {
    withPageOn(served("    chart.size(400, 100)")) { (page, _) =>
      val height =
        "() => { const c = document.querySelector('fh-chart'); const b = c.querySelector('svg').viewBox.baseVal; return Math.abs(Math.round(c.clientHeight - c.clientWidth * b.height / b.width)) }"
      for {
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        // The box only: nothing drawn by the server beside the readings.
        _ <- IO.blocking(
          assertThat(page.locator("fh-chart > svg > *")).hasCount(0)
        )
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
      } yield assert(files.exists(_.startsWith("apex-")), clue = files)
    }
  }

  /** What each frame shows of a chart from now until the library's drawing has
    * been up for a few, neighbours alike joined.
    */
  private val watchFrames =
    """() => {
      |  window.__frames = []
      |  let after = 0
      |  const look = () => {
      |    const c = document.querySelector('fh-chart')
      |    const seen = !c || c.clientHeight === 0 ? 'none'
      |      : c.shadowRoot?.querySelector('.apexcharts-area-series path')
      |        && getComputedStyle(c.shadowRoot.querySelector('.plot')).visibility !== 'hidden' ? 'chart'
      |      : 'blank'
      |    const shown = seen + (c ? ' ' + c.clientHeight : '')
      |    if (window.__frames.at(-1) !== shown) window.__frames.push(shown)
      |    if (seen === 'chart') after++
      |    if (after < 10) requestAnimationFrame(look)
      |    else window.__watched = true
      |  }
      |  look()
      |}""".stripMargin

  test(
    "a popup keeps its size as its chart is drawn, at once with the library"
  ) {
    val body =
      """    c.button("Open", c.view.popup("graph", (c.column) { children { chart } }))"""
    withPageOn(served(body)) { (page, _) =>
      def opened: IO[List[String]] = for {
        _ <- js(page, watchFrames)
        _ <- IO.blocking(exact(page, "Open").click())
        _ <- eventually(js(page, "() => String(window.__watched)"))(_ == "true")
        frames <- js(page, "() => window.__frames.join('|')")
        _ <- js(page, "() => { window.__watched = false }")
      } yield frames.split('|').toList.filterNot(_.startsWith("none"))
      for {
        first <- opened
        _ <- IO.blocking(page.goBack())
        _ <- IO.blocking(assertThat(page.locator("fh-chart")).hasCount(0))
        // The library is there already this time.
        second <- opened
      } yield {
        for (frames <- List(first, second))
          assertEquals(frames.map(_.split(' ').last).distinct.size, 1, frames)
        assert(!second.exists(_.startsWith("blank")), clue = second)
      }
    }
  }

  // Reloads, since the first visit has the library to download. Several, since
  // a frame between two scripts is a matter of timing.
  private def paintedAtOnce(page: Page): IO[Unit] = for {
    _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
    _ <- IO.blocking(
      page.addInitScript(s"requestAnimationFrame(() => { ($watchFrames)() })")
    )
    cdp <- IO.blocking(page.context().newCDPSession(page))
    seen <- List(1, 1, 1, 1, 4, 4, 4, 4).traverse { slower =>
      val rate = new com.google.gson.JsonObject()
      rate.addProperty("rate", slower)
      IO.blocking(cdp.send("Emulation.setCPUThrottlingRate", rate)) *>
        IO.blocking(page.reload()) *>
        eventually(js(page, "() => String(window.__watched)"))(_ == "true") *>
        js(page, "() => window.__frames.join('|')")
    }
  } yield assert(!seen.exists(_.contains("blank")), clue = seen)

  test("a page reloaded on a chart paints it in the first frame that has it") {
    withPageOn(served("    chart.zoomable()"))((page, _) => paintedAtOnce(page))
  }

  test("so does one reloaded with the chart's popup open") {
    val body =
      """    c.button("Open", c.view.popup("graph", (c.column) { children { chart } }))"""
    withPageOn(served(body)) { (page, _) =>
      IO.blocking(exact(page, "Open").click()) *> paintedAtOnce(page)
    }
  }

  test("a chart in a closed popup is no reason to wait for the library") {
    val body =
      """    c.button("Open", c.view.popup("graph", (c.column) { children { chart } }))"""
    withPageOn(served(body)) { (page, _) =>
      for {
        _ <- eventually(requested(page))(_.exists(_.startsWith("apex-")))
        tags <- js(
          page,
          "() => [...document.querySelectorAll('script[src]')].map(s => s.src.split('/').pop()).join(' ')"
        )
        // The page's own load is over by the time it is fetched.
        late <- js(
          page,
          "() => { const at = performance.getEntriesByType('resource').find(e => e.name.includes('/apex-')).startTime; return String(at >= performance.getEntriesByType('navigation')[0].loadEventStart) }"
        )
      } yield {
        assert(!tags.contains("apex-"), clue = tags)
        assertEquals(late, "true")
      }
    }
  }

  /** Of the value labels: how far in from the chart's edge the widest starts,
    * and how far short of the plot they end.
    */
  private val gutter =
    """() => {
      |  const c = document.querySelector('fh-chart')
      |  const all = [...c.shadowRoot.querySelectorAll('.apexcharts-yaxis-label')]
      |    .map(l => l.getBoundingClientRect()).filter(r => r.width > 0)
      |  const plot = c.shadowRoot.querySelector('.apexcharts-gridline').getBoundingClientRect()
      |  const start = Math.min(...all.map(r => r.left)) - c.getBoundingClientRect().left
      |  const gap = plot.left - Math.max(...all.map(r => r.right))
      |  return start + ' ' + gap
      |}""".stripMargin

  test("the value labels start at the chart's edge, however wide they are") {
    withPageOn(served("    chart")) { (page, _) =>
      def edges = js(page, gutter).map(_.split(' ').map(_.toDouble).toList)
      def tight(at: List[Double]) =
        at.head >= -1 && at.head <= 5 && at(1) >= 3 && at(1) <= 12
      for {
        _ <- IO.blocking(assertThat(page.locator(drawn)).isVisible())
        narrow <- edges
        _ = assert(tight(narrow), clue = narrow)
        _ <- js(
          page,
          "() => { const c = document.querySelector('fh-chart'); const r = JSON.parse(c.getAttribute('readings')); r.points = r.points.map(([t, v]) => [t, v * 1000]); c.setAttribute('readings', JSON.stringify(r)) }"
        )
        _ <- IO.blocking(
          assertThat(page.locator("fh-chart .apexcharts-yaxis-label").first())
            .containsText(",")
        )
        wide <- edges
      } yield assert(tight(wide), clue = wide)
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
        "() => document.querySelector('.fh-chart > svg').outerHTML"
      )
      for {
        _ <- IO.blocking(
          assertThat(page.locator(".fh-chart > svg > path").last()).isVisible()
        )
        _ <- IO.blocking(assertThat(page.locator("fh-chart")).hasCount(0))
        day <- svg
        _ <- press(page, "7d")
        _ <- eventually(svg)(_ != day)
        files <- requested(page)
      } yield assert(!files.exists(_.startsWith("apex-")), clue = files)
    }
  }

  test("without the library the chart says it is unavailable") {
    withPageOn(served("    chart")) { (page, _) =>
      for {
        _ <- IO.blocking(page.route("**/web/apex-*", r => r.abort()))
        warned <- IO.blocking {
          val _ = page.waitForConsoleMessage(
            new Page.WaitForConsoleMessageOptions()
              .setPredicate(_.text().startsWith("fh-chart:")),
            () => { val _ = page.reload() }
          )
        }
        _ <- IO.blocking(
          assertThat(page.locator("fh-chart .said")).hasText(unavailable)
        )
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
        assertThat(page.locator("fh-chart .said")).hasText(unavailable)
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
