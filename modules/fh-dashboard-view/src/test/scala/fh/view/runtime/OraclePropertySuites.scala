package fh.view.runtime

import cats.syntax.all.*
import fh.view.model.Dashboard
import fh.view.runtime.render.Renderer
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount

/** The oracle over steps it makes up, on one dashboard. A suite each, because
  * suites run side by side and tests in one do not: these are most of the test
  * run's length.
  */
abstract class OracleProperties(e: FixtureEntries.Entry) extends OracleHarness {

  protected def around: Option[Around] = None

  /** What every run starts with. */
  protected def before: List[Step] = Nil

  private lazy val both = variants(e)
  private lazy val watched =
    (both._1 :: around.toList.flatMap(a =>
      a.frame._1 :: a.holder.map(_._1).toList
    ))
      .flatMap(_.watchedEntities)
      .toSet
      .intersect(e.entities.map(_.entityId).toSet)
  property(
    s"${e.slug}: what a viewer was sent leaves its page equal to a fresh one",
    _.copy(testLimit = SuccessCount(20))
  ) {
    for steps <- genStep(watched.size.max(1)).list(Range.linear(1, 15)).forAll
    yield run(both, e, before ::: steps, around)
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

/** A signal of the viewer's own beside ones every viewer shares. */
class OracleViewerSignalsSuite
    extends OracleProperties(OracleHarness.viewerSignals)

class OracleNestedSuite extends OracleProperties(OracleHarness.nested)

/** Every card that reads an unavailable entity raises. The first reload is what
  * serves it.
  */
abstract class OracleRaising(e: FixtureEntries.Entry)
    extends OracleProperties(e) {
  override protected def before: List[Step] = List(Step.Reload)
  override protected def renderer(d: Dashboard): Renderer =
    d.validated.fold(
      errs => sys.error(errs.mkString("\n")),
      RaisingRenderer(_, "unavailable")
    )
}

class OracleRaisingCardsSuite extends OracleRaising(OracleHarness.raising) {

  /** The run that found it: a card, the row around it and the switch in it fail
    * in the send after a lost one, which may arrive twice. The row's error took
    * the place the others were sent to. With no other viewer, or the renderer
    * knows them as failed before.
    */
  test("cards that fail inside one that does are not sent beside it") {
    val e = OracleHarness.raising
    run(
      variants(e),
      e,
      List(
        Step.Reload,
        Step.Change(1, 0),
        Step.Leave(0),
        Step.Lose(0, 0),
        Step.Drop(1),
        Step.Change(0, 0),
        Step.Change(0, 2)
      )
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }
}

class OracleRaisingSlidersSuite
    extends OracleRaising(FixtureEntries.sliderGroups)

class OracleLeaningSuite extends OracleProperties(OracleHarness.leaning)

/** A page of two parts: the site's root with a choice, a popup and live cards
  * of its own around a dashboard's, each swapped by the reloads.
  */
class OracleSiteFrameSuite extends OracleProperties(FixtureEntries.taps) {

  override protected lazy val around: Option[Around] = {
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
             |card = (c.frame) {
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
             |  main = (c.islands) { islands { ["home"] { card = c.title("Home") } } }
             |}
             |""".stripMargin
        )
        ._2
    Some(
      Around(
        (
          frame("""c.button("More", c.view.popup("more", more))"""),
          frame(
            """(c.row) { children { c.entityCard(dump.entities.light_kitchen); c.button("More", c.view.popup("more", more)) } }"""
          )
        )
      )
    )
  }
}

/** A page of three parts: an island with tabs, a popup, a variable's branch and
  * live cards of its own between the frame and the dashboard. What an edit
  * takes from it is a tab a viewer may be on, and moves the ids after it.
  */
class OracleIslandsSuite extends OracleProperties(FixtureEntries.branches) {

  override protected lazy val around: Option[Around] = {
    def holder(tab: String, before: String) =
      Dashboard
        .withOwnIds(
          PklFixture.buildDashboard(
            "floor",
            s"""amends "@fh-dashboard/entry.pkl"
               |
               |import "@fh-dashboard/components.pkl" as c
               |import "@fh-home/dump.pkl" as dump
               |
               |local lamp = c.entityCard(dump.entities.light_kitchen)
               |local shown = c.variable("shown")
               |local more = (c.column) {
               |  children { lamp; c.button("Close", c.view.closePopup()) }
               |}
               |
               |card = (c.column) {
               |  vars { shown.defaultingTo("lamp") }
               |  children {
               |    (c.tabs) { tabs { ["one"] { lamp }; $tab } }
               |    $before
               |    c.select(shown).options(List("lamp", "none"))
               |    (c.islands) {}
               |    c.iff(shown.valueIs("lamp")).then(lamp)
               |    c.button("More", c.view.popup("more", more))
               |  }
               |}
               |""".stripMargin,
            FixtureEntries.branches.dump
          )
        )
    val frame = PklFixture.defaultSiteRoot
    Some(
      Around(
        (frame, frame),
        Some(
          (
            holder("""["two"] { c.title("Two") }""", ""),
            holder("", """c.title("Before")""")
          )
        )
      )
    )
  }
}

/** Three parts reading one variable, which the site's card declares: a choice
  * is made from each, and its reloads move the default, and a case the site
  * takes that the others may not have. `level`, the one between's, is read by
  * the dashboard alone, together with the site's.
  */
class OracleSharedVariableSuite
    extends OracleProperties(OracleHarness.reading) {

  override protected lazy val around: Option[Around] = {
    def frame(default: String, more: String) =
      PklFixture
        .buildSite(
          "home",
          s"""amends "@fh-dashboard/site.pkl"
             |
             |import "@fh-dashboard/components.pkl" as c
             |import "@fh-dashboard/core/node.pkl" as nodeMod
             |import "@fh-dashboard/core/group.pkl" as groupMod
             |import "@fh-home/dump.pkl" as dump
             |
             |local mode = c.variable("mode")
             |
             |card = (c.frame) {
             |  vars { mode.defaultingTo("$default").inHistory() }
             |  header = c.select(mode).options(List("a", "b"))
             |  nav = groupMod.inner("div", "shown", nodeMod.match(mode.value, new Mapping {
             |    ["a"] = c.toggle(dump.entities.light_kitchen)
             |    ["b"] = c.title("B")
             |    $more
             |  }))
             |  main = (c.islands) { islands { ["home"] { card = c.title("Home") } } }
             |}
             |""".stripMargin
        )
        ._2
    def holder(before: String) =
      Dashboard.withOwnIds(
        PklFixture.buildDashboard(
          "floor",
          s"""amends "@fh-dashboard/entry.pkl"
             |
             |import "@fh-dashboard/components.pkl" as c
             |
             |local mode = c.variable("mode")
             |local level = c.variable("level")
             |
             |card = (c.column) {
             |  vars { level.defaultingTo("1") }
             |  children {
             |    $before
             |    c.select(level).options(List("1", "2"))
             |    c.iff(mode.valueIs("a")).then(c.title("Floor a"))
             |    (c.islands) {}
             |  }
             |}
             |""".stripMargin,
          OracleHarness.reading.dump
        )
      )
    Some(
      Around(
        (frame("a", """["c"] = c.title("C")"""), frame("b", "")),
        Some((holder(""), holder("""c.title("Before")""")))
      )
    )
  }
}
