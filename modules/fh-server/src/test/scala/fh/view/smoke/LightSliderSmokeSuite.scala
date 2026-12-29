package fh.view.smoke

import cats.effect.IO
import cats.syntax.all.*
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.ColorScheme
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsStrings
import fh.view.testkit.{
  FixtureEntity,
  HouseFixture,
  PklFixture,
  Scene,
  SmokeDashboard
}
import io.circe.Json

/** `c.entitySlider(l)` on a colour light in a browser (#547): the pill at the
  * track's end, and a tap on its control button stepping to the next head.
  */
class LightSliderSmokeSuite extends SmokeSuite {

  private val scene =
    Scene.of(SmokeDashboard.lightSlider).entity(SmokeDashboard.colourLamp)

  /** Only the shown control's button is visible. */
  private def controlButton(page: Page) =
    page.locator(".fh-slider-pill .fh-select-cycles button:visible")

  test("the pill sits over the track's end, with one control button showing") {
    withPage(scene, Some(900 -> 700)) { (page, _) =>
      IO.blocking {
        assertThat(controlButton(page)).hasCount(1)
        assertThat(controlButton(page)).hasAttribute("aria-label", "Brightness")
        val track =
          page.locator(".fh-slider-controls-panel .fh-slider").boundingBox()
        val pill = page.locator(".fh-slider-pill").boundingBox()
        // Over the track's right end, as any slider's buttons are.
        assert(
          pill.x > track.x &&
            pill.x + pill.width <= track.x + track.width + 1,
          clue = (track.x, track.width, pill.x, pill.width)
        )
      }
    }
  }

  test("a group's title is centred on its badge unless a line follows it") {
    val lamp = s"dump.entities.${HouseFixture.kitchenLight.dumpKey}"
    val served = TestServer.servedWorkspace(
      "home",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |access = c.access.public
         |local group = (c.entitySlider($lamp)) { members { c.entitySlider($lamp) } }
         |card = (c.column) {
         |  children {
         |    group
         |    (group) { secondary = "in the kitchen" }
         |  }
         |}
         |""".stripMargin,
      List(HouseFixture.kitchenLight)
    )
    withPageOn(served) { (page, _) =>
      IO.blocking {
        // How far the title's middle is above the badge's, in whole pixels.
        def above(i: Int): Long = {
          val head = page.locator(".fh-slider-master>.fh-slider-head").nth(i)
          def middle(css: String) = {
            val b = head.locator(css).boundingBox()
            b.y + b.height / 2
          }
          math.round(middle(".fh-slider-icon") - middle("strong"))
        }
        assertEquals(above(0), 0L)
        assert(above(1) > 5, clue = above(1))
      }
    }
  }

  test("each tap on the control button steps to the next head, and round") {
    withPage(scene) { (page, _) =>
      IO.blocking {
        assertThat(page.locator("input[type=range][max='255']")).hasCount(1)
        controlButton(page).click()
        assertThat(page.locator("input[type=range][max='6500']")).hasCount(1)
        assertThat(page.locator("input[type=range][max='255']")).hasCount(0)
        assertThat(controlButton(page))
          .hasAttribute("aria-label", "Colour temperature")
        controlButton(page).click()
        assertThat(page.locator("input[type=range][max='360']")).hasCount(1)
        controlButton(page).click()
        assertThat(page.locator("input[type=range][max='255']")).hasCount(1)
      }
    }
  }

  test("a mode dropdown on the pill switches the head, and closes") {
    withPage(
      Scene
        .of(SmokeDashboard.lightSliderDropdown)
        .entity(SmokeDashboard.colourLamp)
    ) { (page, _) =>
      IO.blocking {
        val summary = page.locator(".fh-select-summary")
        val face = summary.locator("i[title]")
        assertThat(face).hasAttribute("title", "Brightness")
        summary.click()
        page
          .locator(
            ".fh-select-list a",
            new Page.LocatorOptions().setHasText("Colour temperature")
          )
          .click()
        assertThat(page.locator("input[type=range][max='6500']")).hasCount(1)
        assertThat(face).hasAttribute("title", "Colour temperature")
        assertThat(page.locator(".fh-select-list")).isHidden()
      }
    }
  }

  test(
    "the first mode puts no param on the URL; another does, until it steps round"
  ) {
    val param = """.*[?&]v\.[^=&]+\.control=.*"""
    def href(page: Page) =
      IO.blocking(page.evaluate("() => location.href").toString)
    // A button carries the value after its own, so a tap before the swap
    // lands sends that value again and the cycle stalls a step short.
    def step(page: Page, toMax: Int) = IO.blocking {
      controlButton(page).click()
      assertThat(page.locator(s"input[type=range][max='$toMax']")).hasCount(1)
    }
    withPage(scene) { (page, _) =>
      for {
        _ <- IO.blocking(assertThat(controlButton(page)).hasCount(1))
        loaded <- href(page)
        _ = assert(!loaded.matches(param), clue = loaded)
        _ <- step(page, 6500)
        _ <- eventually(href(page))(_.matches(param))
        _ <- step(page, 360)
        _ <- step(page, 255)
        back <- eventually(href(page))(!_.matches(param))
      } yield assert(!back.matches(param), clue = back)
    }
  }

  test("a colour temperature marker hides while the light reports no kelvin") {
    // A light in a colour mode: HA sends `color_temp_kelvin: null`.
    val inColour = SmokeDashboard.colourLamp.copy(attributes =
      SmokeDashboard.colourLamp.attributes - "color_temp_kelvin"
    )
    val marker =
      (page: Page) => page.locator(".fh-track-kelvin > .fh-slider-fill")
    def toKelvin(page: Page) = {
      controlButton(page).click()
      assertThat(page.locator("input[type=range][max='6500']")).hasCount(1)
    }
    withPage(scene) { (page, _) =>
      IO.blocking {
        toKelvin(page)
        assertThat(marker(page)).hasCSS("opacity", "1")
      }
    } *> withPage(Scene.of(SmokeDashboard.lightSlider).entity(inColour)) {
      (page, _) =>
        IO.blocking {
          toKelvin(page)
          assertThat(marker(page)).hasCSS("opacity", "0")
          // A drag shows it again, in the ramp's colour.
          val k = page.locator("input[type=range][max='6500']")
          k.focus()
          k.press("End")
          assertThat(marker(page)).hasCSS("opacity", "1")
          assertThat(marker(page))
            .hasCSS("background-color", "rgb(201, 226, 255)")
        }
    }
  }

  test(
    "a lamp on a colour opens on the hue; a choice survives a refresh, the start does not need one"
  ) {
    val onColour = SmokeDashboard.colourLamp.copy(attributes =
      SmokeDashboard.colourLamp.attributes + ("color_mode" -> Json.fromString(
        "hs"
      ))
    )
    val param = """.*[?&]v\.[^=&]+\.control=.*"""
    def href(page: Page) =
      IO.blocking(page.evaluate("() => location.href").toString)
    def showing(page: Page, max: Int) = IO.blocking(
      assertThat(page.locator(s"input[type=range][max='$max']")).hasCount(1)
    )
    withPage(Scene.of(SmokeDashboard.lightSliderByMode).entity(onColour)) {
      (page, _) =>
        for {
          _ <- showing(page, 360)
          // A start is not a choice: nothing on the URL.
          opened <- href(page)
          _ = assert(!opened.matches(param), clue = opened)
          // After the hue comes brightness, round the cycle.
          _ <- IO.blocking(controlButton(page).click())
          _ <- showing(page, 255)
          chosen <- eventually(href(page))(_.matches(param))
          _ <- IO.blocking(page.reload())
          _ <- showing(page, 255)
          _ <- IO.blocking(page.navigate(chosen.takeWhile(_ != '?')))
          _ <- showing(page, 360)
        } yield ()
    }
  }

  /** Fills from light to dark: a dimmer's warm white, a yellow, a deep blue, a
    * cover on the accent, a group master's half-strength red over the card, a
    * dimmer whose label scrolls, and a disabled one, which BeerCSS dims.
    */
  private val fills = {
    def lamp(id: String, rgb: (Int, Int, Int)) =
      SmokeDashboard.colourLamp.copy(
        entityId = s"light.$id",
        attributes = SmokeDashboard.colourLamp.attributes ++ Map(
          "friendly_name" -> Json.fromString(id),
          "supported_color_modes" -> Json.arr(Json.fromString("hs")),
          "color_mode" -> Json.fromString("hs"),
          "brightness" -> Json.fromInt(200),
          "rgb_color" -> Json.arr(
            Json.fromInt(rgb._1),
            Json.fromInt(rgb._2),
            Json.fromInt(rgb._3)
          )
        )
      )
    val dimmer = SmokeDashboard.groupDimmer
    val blue = lamp("blue", (40, 70, 220))
    val yellow = lamp("yellow", (255, 225, 90))
    val red = lamp("red", (230, 40, 40))
    val blind = FixtureEntity(
      "cover.blind",
      "open",
      Map(
        "friendly_name" -> Json.fromString("Blind"),
        "current_position" -> Json.fromInt(60),
        "supported_features" -> Json.fromInt(15)
      )
    )
    val all = List(dimmer, blue, yellow, red, blind)
    def e(f: FixtureEntity) = s"dump.entities.${f.dumpKey}"
    val dash = PklFixture.buildDashboard(
      "smoke-slider-fills",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    c.entitySlider(${e(dimmer)})
         |    c.entitySlider(${e(yellow)})
         |    c.entitySlider(${e(blue)})
         |    c.entitySlider(${e(blind)})
         |    (c.entitySlider(${e(red)})) { members { c.entitySlider(${e(
          blue
        )}) } }
         |    c.entitySlider(${e(dimmer)}).textOverflow("scroll")
         |    c.entitySlider(${e(dimmer)}).disabled(true)
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(all*)
    )
    all.foldLeft(Scene.of(dash))(_.entity(_))
  }

  /** Each head over a fill: the contrast of its label, its second line and its
    * readout with the fill as painted (the tint over the card), and the colour
    * the fill ends in.
    */
  private val overFill =
    """async () => {
      |  const srgb = (el, css) => {
      |    const p = document.createElement('i');
      |    p.style.color = 'color-mix(in srgb, ' + css + ' 100%, black 0%)';
      |    el.append(p); const v = getComputedStyle(p).color; p.remove();
      |    return v.match(/-?[\d.]+/g).slice(0, 3).map(Number).map(x => Math.min(1, Math.max(0, x)));
      |  };
      |  const lum = c => c.map(v => v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)
      |    .reduce((s, v, i) => s + v * [0.2126, 0.7152, 0.0722][i], 0);
      |  // A scheme switch starts the fill's colour transition; measured mid-way, it is neither colour.
      |  await Promise.all(document.getAnimations().filter(a => a instanceof CSSTransition).map(a => a.finished));
      |  return JSON.stringify([...document.querySelectorAll('.fh-slider-head')].map(h => {
      |    const span = h.parentElement.querySelector(':scope > .fh-slider > .fh-slider-fill');
      |    const tint = getComputedStyle(span, '::before'), end = getComputedStyle(span, '::after');
      |    const k = [tint, getComputedStyle(span), getComputedStyle(span.parentElement)].reduce((o, s) => o * s.opacity, 1);
      |    const fill = srgb(h, tint.backgroundColor), card = srgb(h, getComputedStyle(h.closest('.fh-card')).backgroundColor);
      |    const under = lum(fill.map((v, i) => v * k + card[i] * (1 - k)));
      |    const texts = [...h.querySelectorAll('.fh-text-run,.fh-reading')].map(e => {
      |      const over = lum(srgb(h, getComputedStyle(e).color));
      |      return (Math.max(over, under) + 0.05) / (Math.min(over, under) + 0.05);
      |    });
      |    return { label: h.querySelector('.fh-text-run').textContent, contrast: Math.min(...texts),
      |      end: end.content === 'none' ? '' : end.backgroundColor };
      |  }));
      |}""".stripMargin

  test(
    "text over a slider's fill reads on it, light or dark, and the fill ends in the light's colour"
  ) {
    withPage(fills) { (page, _) =>
      List(ColorScheme.LIGHT, ColorScheme.DARK).traverse { scheme =>
        IO.blocking {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(scheme)
          )
          io.circe.parser
            .parse(page.evaluate(overFill).toString)
            .flatMap(_.as[List[Json]])
            .toOption
            .get
        }.map { heads =>
          def field[A: io.circe.Decoder](h: Json, k: String) =
            h.hcursor.get[A](k).toOption.get
          assertEquals(heads.size, 8, clue = (scheme, heads))
          heads.foreach(h =>
            assert(field[Double](h, "contrast") >= 4.5, clue = (scheme, h))
          )
          val ends = heads
            .map(h => field[String](h, "label") -> field[String](h, "end"))
            .distinct
          assert(ends.contains("yellow" -> "rgb(255, 225, 90)"), clue = ends)
          // A group's too, behind its rows.
          assert(ends.contains("red" -> "rgb(230, 40, 40)"), clue = ends)
        }
      }.void
    }
  }

  test(
    "every row under a slider has its icon at one inset, whatever the card"
  ) {
    val lamp = SmokeDashboard.groupDimmer
    val e = s"dump.entities.${lamp.dumpKey}"
    val dash = PklFixture.buildDashboard(
      "smoke-slider-rows",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.entitySlider($e)) {
         |  members { c.entitySlider($e); c.entityCard($e); c.toggle($e) }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(lamp)
    )
    withPage(Scene.of(dash).entity(lamp)) { (page, _) =>
      IO.blocking {
        val insets = page
          .evaluate(
            """() => [...document.querySelectorAll('.fh-slider-members .fh-card')].map(r =>
              |  String(Math.round(r.querySelector('.fh-badge').getBoundingClientRect().left - r.getBoundingClientRect().left)))""".stripMargin
          )
          .asJsStrings
        assertEquals(insets, List("12", "12", "12"))
      }
    }
  }

  test("a hue release posts hs_color at full saturation") {
    withPage(scene) { (page, ts) =>
      val hue = page.locator("input[type=range][max='360']")
      for {
        _ <- IO.blocking(controlButton(page).click())
        _ <- IO.blocking(
          assertThat(page.locator("input[type=range][max='6500']")).hasCount(1)
        )
        _ <- IO.blocking(controlButton(page).click())
        _ <- IO.blocking(assertThat(hue).hasCount(1))
        // End jumps the thumb to `max` and releases.
        _ <- IO.blocking(hue.focus())
        _ <- IO.blocking(hue.press("End"))
        calls <- eventually(ts.fake.recordedCalls)(_.nonEmpty)
      } yield assertEquals(
        calls.map(_.serviceData.hcursor.downField("hs_color").focus),
        Vector(Some(Json.arr(Json.fromInt(360), Json.fromInt(100))))
      )
    }
  }
}
