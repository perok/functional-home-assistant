package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{Browser, Locator, Page}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.{
  AriaRole,
  ColorScheme,
  ScreenshotAnimations
}
import fh.view.build.PklBuild
import fh.view.model.Dashboard
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsStrings
import fh.view.testkit.SmokeDashboard.InterFont
import fh.view.testkit.{
  FixtureEntries,
  HouseFixture,
  PklFixture,
  Scene,
  VisualSnapshot
}
import io.circe.parser
import org.pkl.core.{EvaluatorBuilder, ModuleSource, OutputFormat}

/** A picture of every card on the test dashboards ([[FixtureEntries]]), so a
  * new example is pictured by being written, and the last test holds the
  * library to it: a card no picture shows fails by name. Each looks the same
  * with JavaScript off.
  *
  * `ComponentVisualSuite` keeps what only a press reaches (an open popup, an
  * open list, another main control).
  */
class GallerySuite extends SmokeSuite {
  import GallerySuite.*

  // Narrow, as on a phone: the cards are at their tightest.
  private val viewport = Some(480 -> 900)

  private val seen = scala.collection.mutable.Set.empty[String]
  private var shot = 0

  Pictured.foreach { entry =>
    test(s"the cards of '${entry.slug}' look right") {
      withPage(scene(entry), viewport) { (page, _) =>
        IO.blocking {
          ready(page)
          val shots = topCards(page)
          val names = shots.map(_._1)
          assert(names.nonEmpty, clue = page.content())
          val wrong = shots.flatMap { (name, box, png) =>
            seen ++= visibleCards(box)
            failure(VisualSnapshot.check(s"${entry.slug}/$name", png))
          }
          shot += 1
          // The first HTML is the page (ADR 0024), but for what `Scripted` draws.
          val unlike = unscripted(page.url()) { plain =>
            val bare = topCards(plain)
            assertEquals(bare.map(_._1), names)
            shots.zip(bare).flatMap {
              case ((name, box, png), (_, _, plainPng)) =>
                if (visibleCards(box).exists(Scripted)) None
                else
                  failure(
                    VisualSnapshot
                      .compare(s"unscripted/${entry.slug}/$name", png, plainPng)
                  )
            }
          }
          val stale = VisualSnapshot.names(entry.slug).diff(names)
          assert(wrong.isEmpty, clue = wrong.mkString("\n"))
          assert(unlike.isEmpty, clue = unlike.mkString("\n"))
          assertEquals(stale, Nil, "pictures of no card: delete them")
        }
      }
    }
  }

  List(FixtureEntries.parts, FixtureEntries.sliders).foreach { entry =>
    test(s"the page '${entry.slug}' looks right in the dark") {
      withPage(scene(entry), viewport) { (page, _) =>
        IO.blocking {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK)
          )
          ready(page)
          // The page's own cards, round every picture above.
          seen ++= visibleCards(page.locator("body"))
          VisualSnapshot.check(s"page/${entry.slug}-dark", whole(page))
        }
      }
    }
  }

  List(ColorScheme.LIGHT, ColorScheme.DARK).foreach { scheme =>
    val name = s"sliders-solid-${scheme.name.toLowerCase}"
    test(s"sliders filled with the whole colour look right, $name") {
      val e = FixtureEntries.sliders
      val served = TestServer.servedWorkspace(
        e.slug,
        e.source,
        e.entities,
        settings = """theme { sliderFill = "solid" }
                     |access = c.access.public
                     |""".stripMargin
      )
      withPageOn(served, viewport) { (page, _) =>
        IO.blocking {
          page.emulateMedia(
            new Page.EmulateMediaOptions().setColorScheme(scheme)
          )
          ready(page)
          VisualSnapshot.check(s"page/$name", whole(page))
        }
      }
    }
  }

  test("a page of parts looks right in no theme") {
    val e = FixtureEntries.parts
    val served = TestServer.servedWorkspace(
      e.slug,
      e.source,
      e.entities,
      settings = BareThemeSmokeSuite.Settings
        .replace("Theme {}", s"Theme { stylesheets { \"$InterFont\" } }")
    )
    withPageOn(served, viewport) { (page, _) =>
      IO.blocking {
        // The system's own font is another machine's.
        page.addStyleTag(
          new Page.AddStyleTagOptions().setContent("body{font-family:Inter}")
        )
        ready(page)
        VisualSnapshot.check("page/parts-bare", whole(page))
      }
    }
  }

  test("the bars round a page look right, over what scrolls under them") {
    def entry(cards: String) =
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |access = c.access.public
         |card = c.column(new { $cards })
         |""".stripMargin
    val served = TestServer.servedWorkspace(
      "upstairs",
      entry(
        "for (_ in IntSeq(1, 6)) { c.entityCard(dump.entities.light_kitchen) }"
      ),
      List(HouseFixture.kitchenLight),
      others = List("home" -> entry("c.title(\"Home\")")),
      bars = """header = c.title("Upstairs")
               |  .start(c.pill(c.tap.navigate("home")).icon("mdi:home"))
               |  .end(c.menu(new {
               |    c.button("Home", c.tap.navigate("home")).icon("mdi:home")
               |    c.iff(c.access.public).then(c.button("Upstairs", c.tap.navigate("upstairs")).icon("mdi:stairs"))
               |  }))
               |nav = c.row(new {
               |  c.button("Home", c.tap.navigate("home")).icon("mdi:home").vertical().maxWidth("7rem")
               |  c.button("Upstairs", c.tap.navigate("upstairs")).icon("mdi:home-floor-1").vertical().maxWidth("7rem")
               |}).justify("center")""".stripMargin
    )
    withPageOn(served, Some(480 -> 480)) { (page, _) =>
      IO.blocking {
        ready(page)
        page.evaluate("() => window.scrollTo(0, 60)")
        // A served workspace does not say which card is which.
        seen += "menu"
        val closed =
          failure(VisualSnapshot.check("page/bars", page.screenshot()))
        page.locator(".fh-menu>summary").click()
        assertThat(page.locator(".fh-menu-list")).isVisible()
        page.mouse().move(0, 0)
        val open = failure(
          VisualSnapshot.check(
            "page/bars-menu",
            page.screenshot(
              new Page.ScreenshotOptions()
                .setAnimations(ScreenshotAnimations.DISABLED)
            )
          )
        )
        val wrong = List(closed, open).flatten
        assert(wrong.isEmpty, clue = wrong.mkString("\n"))
      }
    }
  }

  List[(String, FixtureEntries.Entry, Page => Locator)](
    (
      "more-info",
      FixtureEntries.taps,
      _.locator("article.fh-entity").nth(2)
    ),
    (
      "colour-wheel",
      FixtureEntries.lightControls,
      _.getByRole(
        AriaRole.BUTTON,
        new Page.GetByRoleOptions().setName("Colour").setExact(true)
      )
    )
  ).foreach { (name, entry, pressed) =>
    test(s"an open $name looks right") {
      withPage(scene(entry), viewport) { (page, _) =>
        IO.blocking {
          ready(page)
          pressed(page).click()
          val panel = page.locator(".fh-popup:visible")
          panel.waitFor()
          page.mouse().move(0, 0)
          seen ++= visibleCards(page.locator("[data-card=popup]:visible"))
          VisualSnapshot.check(
            s"page/$name",
            panel.screenshot(
              steady.setStyle(
                s"$HideClock .fh-entity-info-id{font-family:Inter!important}"
              )
            )
          )
        }
      }
    }
  }

  /** The editor on a page of the theme's, none of which reaches it, with `card`
    * on the one it previews.
    */
  private def withEditor(card: String)(f: Page => Unit): IO[Unit] = {
    def entry(rest: String) =
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |$rest
         |""".stripMargin
    val served = TestServer.servedWorkspace(
      "home",
      entry(
        s"import \"@fh-home/dump.pkl\" as dump\naccess = c.access.public\ncard = $card"
      ),
      List(HouseFixture.kitchenLight),
      others = List(
        "manage" -> entry("access = c.access.admin\ncard = c.admin.editor")
      ),
      bars = """nav = c.button("Home", c.tap.navigate("home"))"""
    )
    withPageOn(served, Some(1200 -> 700)) { (page, ts) =>
      IO.blocking {
        page.navigate(s"${signedIn(page, ts)}/d/manage")
        assertThat(
          page
            .frameLocator("#fh-preview-frame")
            .locator("h1, h2, .fh-title")
            .first
        ).isVisible()
        assertThat(page.locator(".cm-line .hl-keyword").first).isVisible()
        assertThat(page.getByText("not used")).isVisible()
        settle(page)
        f(page)
      }
    }
  }

  private def editorLooks(page: Page, name: String): Option[String] =
    failure(
      VisualSnapshot.check(
        s"page/$name",
        page.screenshot(
          new Page.ScreenshotOptions()
            .setAnimations(ScreenshotAnimations.DISABLED)
            // What says that the cards are looked up comes and goes, and the
            // system's fonts, which the editor uses, are another machine's.
            .setStyle(
              "#fh-status-cards { visibility: hidden } #fh-tree :not(i) { font-family: Inter !important }"
            )
        )
      )
    )

  test("the editor looks right") {
    withEditor("c.title(\"Home\")") { page =>
      // A served workspace does not say which card is which.
      seen += "editor"
      assertEquals(editorLooks(page, "editor"), None)
    }
  }

  test("the editor's forms look right") {
    val card =
      """c.column(new {
        |  c.title("Home")
        |  c.button("Kitchen", c.tap.toggle(dump.entities.light_kitchen)).icon("mdi:fan").columns(6)
        |  c.entityCard(dump.entities.light_kitchen)
        |})""".stripMargin
    withEditor(card) { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      page.locator("#fh-pick").click()
      // Before the preview has heard of it a tap is a press.
      assertThat(preview.locator(".fh-picking")).isAttached()
      preview
        .getByText("Kitchen")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      assertThat(page.locator("#fh-set .option")).hasCount(2)
      val form = editorLooks(page, "editor-form")

      page.setViewportSize(480, 900)
      val narrow = editorLooks(page, "editor-form-narrow")
      page.setViewportSize(1200, 700)

      page.locator("#fh-card-add").click()
      page.locator("#fh-add-cards button[data-name=entityCard]").click()
      val add = editorLooks(page, "editor-add")
      page.locator("#fh-add-close").click()

      // It is never sent, so the page is building for as long as it is looked at.
      page.route(command(page, "write"), _ => ())
      val field = page.locator("#fh-set input[type=text]").first
      field.fill("Cellar")
      field.press("Tab")
      assertThat(page.locator("#fh-building")).isVisible()
      assertThat(page.locator("#fh-card-text")).containsText("Cellar")
      val building = editorLooks(page, "editor-building")

      val wrong = List(form, narrow, add, building).flatten
      assert(wrong.isEmpty, clue = wrong.mkString("\n"))
    }
  }

  test("every card the library ships is in a picture") {
    assume(shot == Pictured.size, "needs the pictures above")
    assertEquals(shipped.diff(seen.toSet), Set.empty[String])
  }

  private def ready(page: Page): Unit = {
    settle(page)
    page.waitForFunction(
      "() => [...document.querySelectorAll('fh-chart')].every(c => c.shadowRoot?.querySelector('.apexcharts-svg'))"
    )
    ()
  }

  private def whole(page: Page): Array[Byte] =
    page.screenshot(
      new Page.ScreenshotOptions().setFullPage(true).setStyle(HideClock)
    )

  /** The page at `url` with JavaScript off. */
  private def unscripted[A](url: String)(f: Page => A): A = {
    val options = new Browser.NewContextOptions().setJavaScriptEnabled(false)
    viewport.foreach((w, h) => options.setViewportSize(w, h))
    val context = browser.newContext(options)
    try {
      val page = context.newPage()
      page.navigate(url)
      fontsLoaded(page)
      f(page)
    } finally context.close()
  }

  /** The page's own cards by name, each with its picture. */
  private def topCards(page: Page): List[(String, Locator, Array[Byte])] =
    page.evaluate(MarkTopCards).asJsStrings.map { name =>
      val box = page.locator(s"[data-shot='$name']")
      (name, box, box.screenshot(steady))
    }

  private def failure(check: => Unit): Option[String] =
    try { check; None }
    catch { case e: AssertionError => Some(e.getMessage) }

  private def visibleCards(box: Locator): List[String] =
    box
      .evaluate(
        "b => [b, ...b.querySelectorAll('[data-card]')].filter(e => e.dataset.card && [e, ...e.querySelectorAll('*')].some(x => x.checkVisibility({visibilityProperty: true}))).map(e => e.dataset.card)"
      )
      .asJsStrings
      .map(unnumbered)
}

object GallerySuite {

  /** Not those about which nodes show when: their cards are the others'. */
  private val Pictured: List[FixtureEntries.Entry] =
    FixtureEntries.all.filterNot(
      Set(
        FixtureEntries.viewerDecisions,
        FixtureEntries.theme
      )
    )

  /** Drawn by the script: a chart, and the example of the browser working a
    * card's numbers out.
    */
  private val Scripted = Set("historyChart", "historyReadings")

  /** What a clock moves: a chart's hours, and the lines beside them. */
  private val HideClock =
    ".apexcharts-xaxis,.apexcharts-gridlines-vertical,.apexcharts-xaxis-tick,.fh-chart g[text-anchor=middle]{visibility:hidden!important}"

  private def steady: Locator.ScreenshotOptions =
    new Locator.ScreenshotOptions()
      .setStyle(HideClock)
      .setAnimations(ScreenshotAnimations.DISABLED)

  /** The dashboard as its site serves it, each card's root saying which card it
    * is.
    */
  private def scene(e: FixtureEntries.Entry) =
    Scene
      .of(
        named(
          PklFixture.buildDashboard(
            e.slug,
            e.source,
            e.dump,
            PklFixture.defaultSiteTheme
          )
        ),
        named(PklFixture.defaultSiteRoot)
      )
      .entities(e.entities*)

  private def named(d: Dashboard): Dashboard =
    d.copy(cards = d.cards.map { (name, card) =>
      name -> card.copy(template =
        card.template.replace("{{{cell}}}", s"{{{cell}}} data-card=\"$name\"")
      )
    })

  /** Marks the cards the dashboard's own container holds, one drawn by no box
    * standing for those in it, and answers their names: the card's and its
    * number among those of its name, so a new example renames no other.
    */
  private val MarkTopCards =
    """() => {
      |  const boxes = e => getComputedStyle(e).display === 'contents' ? [...e.children].flatMap(boxes) : e.offsetHeight ? [e] : [];
      |  const count = {};
      |  return [...document.getElementById('c').children].flatMap(boxes).map(e => {
      |    const card = (e.dataset.card || 'part').replace(/^group_.*/, 'group');
      |    count[card] = (count[card] || 0) + 1;
      |    return e.dataset.shot = card + '-' + count[card];
      |  });
      |}""".stripMargin

  private lazy val shipped: Set[String] = {
    val index =
      os.pwd / "modules" / "fh-dashboard-view" / "src" / "test" / "pkl" / "library-cards.pkl"
    val json = PklBuild.serialized {
      val ev = EvaluatorBuilder
        .preconfigured()
        .setOutputFormat(OutputFormat.JSON)
        .build()
      try ev.evaluateOutputText(ModuleSource.path(index.toNIO))
      finally ev.close()
    }
    parser
      .parse(json)
      .toOption
      .flatMap(_.hcursor.downField("cards").keys)
      .toList
      .flatten
      .map(unnumbered)
      .toSet
  }

  /** A group is a card per shape, `group_div_…`; any one stands for them. */
  private def unnumbered(card: String): String =
    if (card.startsWith("group_")) "group" else card
}
