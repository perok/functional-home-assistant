package fh.view.runtime

import cats.effect.IO
import fh.view.testkit.{DumpOnTimeout, FixtureEntity, HouseFixture}

/** A card that raises is its error alone, and the page goes on. That a page
  * kept live ends as a fresh one would is [[OracleRaising]]'s.
  */
class FailedCardSuite extends DumpOnTimeout {

  private val door = HouseFixture.frontDoor
  private val kitchen = HouseFixture.kitchenLight

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.entityCard(dump.entities.${kitchen.dumpKey})
       |    c.entityCard(dump.entities.${door.dumpKey})
       |  }
       |}
       |""".stripMargin

  private def served[A](f: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .fromWorkspace("house", entry, List(kitchen, door))
      .use(ts => ts.raiseAt("unavailable") *> f(ts))

  test("a page shows a card that raises as its error, and every other") {
    served(ts =>
      ts.record(FixtureEntity(kitchen.entityId, "unavailable")) *>
        ts.page().map { html =>
          assert(html.contains("Could not show this card"), clue = html)
          assert(html.contains("no &lt;value&gt; &amp; no card"), clue = html)
          assert(html.contains("Front Door"), clue = html)
        }
    )
  }
}
