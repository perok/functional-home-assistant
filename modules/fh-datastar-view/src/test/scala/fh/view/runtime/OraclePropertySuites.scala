package fh.view.runtime

import cats.syntax.all.*
import fh.view.testkit.FixtureEntries
import hedgehog.*
import hedgehog.core.SuccessCount


/** The oracle over steps it makes up, on one dashboard. A suite each, because
  * suites run side by side and tests in one do not: these are most of the test
  * run's length.
  */
abstract class OracleProperties(e: FixtureEntries.Entry) extends OracleHarness {

  private lazy val both = variants(e)
  private lazy val watched =
    TestRenderer(both._1).watchedEntities
      .intersect(e.entities.map(_.entityId).toSet)
  property(
    s"${e.slug}: what a viewer was sent leaves its page equal to a fresh one",
    _.copy(testLimit = SuccessCount(20))
  ) {
    genStep(watched.size.max(1))
      .list(Range.linear(1, 15))
      .forAll
      .map(run(both, e, _))
  }
  // The same generator and size with the caches off: a cache is performance
  // only (architecture §0a, 8), so the pages still equal a fresh render's. One
  // `HEDGEHOG_SEED` replays both properties over the same steps.
  property(
    s"${e.slug}: with the caches off the same steps end at the same pages",
    _.copy(testLimit = SuccessCount(20))
  ) {
    genStep(watched.size.max(1))
      .list(Range.linear(1, 15))
      .forAll
      .map(steps => run(both, e, steps, caches = false))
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
