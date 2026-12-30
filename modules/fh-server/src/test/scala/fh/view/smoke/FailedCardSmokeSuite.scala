package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.runtime.{RaisingRenderer, TestServer}
import fh.view.testkit.{FixtureEntries, HouseFixture}
import io.circe.Json

/** What a viewer can do with a card that could not be shown. */
class FailedCardSmokeSuite extends SmokeSuite {

  private val kitchen = HouseFixture.kitchenLight

  private val entry = FixtureEntries.Entry(
    "failed-card",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.entityCard(dump.entities.${kitchen.dumpKey})
       |    c.entityCard(dump.entities.${HouseFixture.frontDoor.dumpKey})
       |  }
       |}
       |""".stripMargin
  )

  test("its error opens, stays open, and goes as the card comes back") {
    withPageOn(
      TestServer
        .served(entry.dashboard, entry.entities)
        .evalTap((ts, _) => ts.raiseAt("unavailable"))
    ) { (page, ts) =>
      val error = page.getByText(RaisingRenderer.Message)
      val card = page.locator("article.fh-entity")
      val failing = kitchen.copy(state = "unavailable")
      for {
        _ <- IO.blocking(assertThat(card).hasCount(2))
        _ <- ts.record(failing)
        _ <- IO.blocking {
          assertThat(card).hasCount(1)
          assertThat(error).isHidden()
          page.getByText("Could not show this card").click()
          assertThat(error).isVisible()
        }
        _ <- ts.change(HouseFixture.frontDoor.entityId, "on")
        _ <- ts.record(
          failing.copy(attributes =
            failing.attributes + ("friendly_name" -> Json.fromString("Again"))
          )
        )
        _ <- IO.blocking(assertThat(error).isVisible())
        _ <- ts.record(kitchen)
        _ <- IO.blocking {
          assertThat(card).hasCount(2)
          assertThat(error).hasCount(0)
        }
      } yield ()
    }
  }
}
