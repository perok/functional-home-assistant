package fh.view.smoke

import fh.view.runtime.validated
import fh.view.model.LayoutNode
import fh.view.testkit.{HouseFixture, SmokeDashboard}

/** The smoke fixtures without a browser. Every suite evaluating
  * [[SmokeDashboard]] is `Slow`, so a broken entry would otherwise reach CI as
  * six red suites rather than one named failure, invisible on a machine without
  * Playwright.
  */
class SmokeFixtureSuite extends munit.FunSuite {

  private def walk(node: LayoutNode): List[LayoutNode.Component] =
    node match {
      case c: LayoutNode.Component => c :: c.allChildren.flatMap(walk)

    }

  private lazy val nodes: List[LayoutNode.Component] =
    walk(SmokeDashboard.dashboard.card)

  test("the smoke dashboard builds") {
    assert(nodes.sizeIs > 1, clue = nodes.map(_.card))
  }

  test("the lock composition places both of its controls") {
    // Lock and Unlock, and for a lock reporting OPEN the latch, as its tile's
    // features, outside the tile's tappable row: inside it, a press would also
    // fire the tile's tap.
    // On the page, and again in the lock's more-info.
    val withFeatures = nodes.filter(_.regions.contains("features"))
    assertEquals(withFeatures.map(_.card), List("tile", "tile"))
    assert(
      withFeatures.forall(
        _.subjectEntity.contains(HouseFixture.frontLock.entityId)
      ),
      clue = withFeatures.map(n => n.card -> n.subjectEntity)
    )
    val features = withFeatures.head.regions("features").flatMap(walk)
    assertEquals(
      features.map(_.card),
      List("fhrow", "button", "button", "button")
    )
  }

  test("the layout-fill fixture builds, its bars in the site's frame") {
    List(2, 60).foreach { rows =>
      val (d, site) = SmokeDashboard.layoutFill(rows)
      List(d, site).foreach(
        _.validated.left
          .foreach(e => fail(s"${d.slug}: ${e.mkString("; ")}"))
      )
      val frame = walk(site.card).find(_.card == "frame")
      assertEquals(
        List("header", "nav").map(r =>
          frame.toList.flatMap(_.regions(r).flatMap(walk).take(1).flatMap(_.id))
        ),
        List(List("site_h"), List("site_n"))
      )
      val cells = List(d, site)
        .flatMap(p => walk(p.card))
        .flatMap(
          _.cell.toList.flatMap(c => c.layout ++ c.classes.keys)
        )
      assertEquals(
        cells.filter(Set("fh-grow", "fh-stretch")).sorted,
        List("fh-grow", "fh-grow", "fh-stretch"),
        clue = cells
      )
    }
  }

  test("the brightest-first fixture builds and validates") {
    val _ = fh.view.runtime.TestRenderer(SmokeDashboard.brightestFirst)
  }
}
