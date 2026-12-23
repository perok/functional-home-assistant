package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.testkit.{Scene, SmokeDashboard}
import io.circe.Json

/** A moved member is left and placed again in the patch form, which carries no
  * seed: what it shows comes from the batch's signal frame alone.
  */
class MoveSmokeSuite extends SmokeSuite {

  import SmokeDashboard.{alpha, beta}

  private def brightness(e: fh.view.testkit.FixtureEntity, b: Int) =
    e.attributes.updated("brightness", Json.fromInt(b))

  test("a move keeps a signal that changed after the first paint") {
    withPage(
      Scene.of(SmokeDashboard.brightestFirst).entities(alpha, beta)
    ) { (page, ts) =>
      val cards = page.locator(".fh-group > *")
      for {
        _ <- ts.awaitLive()
        _ <- IO.blocking(assertThat(cards.first()).containsText("Alpha"))
        // Alpha's value moves while Alpha stays first: a signal, no move.
        _ <- ts.fake.emit(alpha.entityId, "on", brightness(alpha, 150))
        _ <- IO.blocking(assertThat(cards.first()).containsText("150"))
        // Beta overtakes it: Alpha is the member that moves.
        _ <- ts.fake.emit(beta.entityId, "on", brightness(beta, 250))
        _ <- IO.blocking(assertThat(cards.first()).containsText("Beta"))
        _ <- IO.blocking {
          assertThat(cards.nth(1)).containsText("Alpha")
          assertThat(cards.nth(1)).containsText("150")
        }
      } yield ()
    }
  }
}
