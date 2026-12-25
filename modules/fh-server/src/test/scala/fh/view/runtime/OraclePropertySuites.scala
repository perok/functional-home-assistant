package fh.view.runtime

import cats.syntax.all.*
import fh.view.model.Dashboard
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount

/** The oracle over steps it makes up, on one dashboard. A suite each, because
  * suites run side by side and tests in one do not: these are most of the test
  * run's length.
  */
abstract class OracleProperties(e: FixtureEntries.Entry) extends OracleHarness {

  /** The site's frame around it, and what a reload makes of that. */
  protected def frames: Option[(Dashboard, Dashboard)] = None

  private lazy val both = variants(e)
  private lazy val watched =
    (both._1 :: frames.map(_._1).toList)
      .flatMap(TestRenderer(_).watchedEntities)
      .toSet
      .intersect(e.entities.map(_.entityId).toSet)
  property(
    s"${e.slug}: what a viewer was sent leaves its page equal to a fresh one",
    _.copy(testLimit = SuccessCount(20))
  ) {
    for steps <- genStep(watched.size.max(1)).list(Range.linear(1, 15)).forAll
    yield run(both, e, steps, frames)
  }
}

/** A filtered, ordered and cut candidate set, and its leader as a condition. */
class OracleSetsSuite extends OracleProperties(FixtureEntries.sets)

/** Tabs, a state If, and a branch a node variable picks. */
class OracleBranchesSuite extends OracleProperties(FixtureEntries.branches)

/** An If, a set's guard and a set's order, each reading a variable and a
  * light's state.
  */
class OracleViewerDecisionsSuite
    extends OracleProperties(FixtureEntries.viewerDecisions)

/** A popup, an inline popup and calls beside them. */
class OracleTapsSuite extends OracleProperties(FixtureEntries.taps)

/** A slider's main controls, a match over its `control` variable, per member in
  * a group.
  */
class OracleSliderGroupsSuite
    extends OracleProperties(FixtureEntries.sliderGroups)

class OracleLightControlsSuite
    extends OracleProperties(FixtureEntries.lightControls)

/** A window chooser's variable picking a fetch. */
class OracleChartsSuite extends OracleProperties(FixtureEntries.charts)

class OracleNestedSuite extends OracleProperties(OracleHarness.nested)

class OracleLeaningSuite extends OracleProperties(OracleHarness.leaning)

/** A page of two parts: the site's frame with a choice, a popup and live cards
  * of its own around a dashboard's, each swapped by the reloads.
  */
class OracleSiteFrameSuite extends OracleProperties(FixtureEntries.taps) {

  override protected lazy val frames: Option[(Dashboard, Dashboard)] = {
    def frame(nav: String) =
      PklFixture
        .buildSite(
          "home",
          s"""amends "@fh-dashboard/site.pkl"
             |
             |import "@fh-dashboard/components.pkl" as c
             |import "@fh-dashboard/query.pkl" as q
             |import "@fh-home/dump.pkl" as dump
             |
             |local shown = c.variable("shown")
             |local more = (c.column) {
             |  children {
             |    c.entityCard(dump.entities.light_living_room)
             |    c.button("Close", c.view.closePopup())
             |  }
             |}
             |
             |frame {
             |  header = (c.row) {
             |    vars { shown.defaultingTo("temp") }
             |    children {
             |      c.select(shown).options(List("temp", "light"))
             |      c.iff(shown.valueIs("temp"))
             |        .then(c.entityCard(dump.entities.sensor_outside_temp))
             |        .`else`(c.entityCard(dump.entities.light_kitchen))
             |    }
             |  }
             |  nav = $nav
             |}
             |
             |dashboards { ["home"] { card = c.title("Home") } }
             |""".stripMargin
        )
        ._2
    Some(
      (
        frame("""c.button("More", c.view.popup("more", more))"""),
        frame(
          """(c.row) { children { c.entityCard(dump.entities.light_kitchen); c.button("More", c.view.popup("more", more)) } }"""
        )
      )
    )
  }
}
