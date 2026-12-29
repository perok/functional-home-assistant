package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{Locator, Page}
import com.microsoft.playwright.options.{AriaRole, ColorScheme}
import fh.view.build.PklBuild
import fh.view.model.Dashboard
import fh.view.runtime.TestServer
import fh.view.smoke.BrowserSuite.asJsStrings
import fh.view.testkit.{FixtureEntries, PklFixture, Scene, VisualSnapshot}
import io.circe.parser
import org.pkl.core.{EvaluatorBuilder, ModuleSource, OutputFormat}

/** A picture of every card on the test dashboards ([[FixtureEntries]]), so a
  * new example is pictured by being written, and the last test holds the
  * library to it: a card no picture shows fails by name.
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
          val names = page
            .evaluate(MarkTopCards)
            .asJsStrings
          assert(names.nonEmpty, clue = page.content())
          val wrong = names.flatMap { name =>
            val box = page.locator(s"[data-shot='$name']")
            seen ++= visibleCards(box)
            differs(s"${entry.slug}/$name", box.screenshot(steady))
          }
          shot += 1
          val stale = VisualSnapshot.names(entry.slug).diff(names)
          assert(wrong.isEmpty, clue = wrong.mkString("\n"))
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
    )
    withPageOn(served, viewport) { (page, _) =>
      IO.blocking {
        ready(page)
        VisualSnapshot.check("page/parts-bare", whole(page))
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
          VisualSnapshot.check(s"page/$name", panel.screenshot(steady))
        }
      }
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

  private def differs(name: String, png: Array[Byte]): Option[String] =
    try { VisualSnapshot.check(name, png); None }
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

  /** What a clock moves: a chart's hours, and the lines beside them. */
  private val HideClock =
    ".apexcharts-xaxis,.apexcharts-gridlines-vertical,.apexcharts-xaxis-tick,.fh-chart g[text-anchor=middle]{visibility:hidden!important}"

  private def steady: Locator.ScreenshotOptions =
    new Locator.ScreenshotOptions().setStyle(HideClock)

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
