package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.{Page, Route}
import fh.view.testkit.{FixtureEntries, HouseFixture, Scene, SmokeDashboard}

import scala.concurrent.duration.*

/** A request that waits, as one does with no connection left for it: it neither
  * fails nor ends.
  */
class UnansweredSmokeSuite extends SmokeSuite {

  private val entry = FixtureEntries.outward
  private val scene = Scene.of(entry.dashboard).entities(entry.extras*)

  /** Holds what `path` matches; what lets it go. */
  private def held(page: Page, path: String): () => Unit = {
    val waiting = collection.mutable.Buffer.empty[Route]
    page.route(path, r => waiting += r)
    () => {
      page.unroute(path)
      waiting.foreach(_.resume())
    }
  }

  test("a stream nothing answers is told of in the banner, until it is") {
    // A theme's: the banner is its.
    withPage(Scene.of(SmokeDashboard.dashboard)) { (page, _) =>
      IO.blocking {
        val banner = page.locator(".fh-offline-sse")
        page.clock().install()
        val release = held(page, "**/sse/dashboard/**")
        val _ =
          page.waitForRequest(
            "**/sse/dashboard/**",
            () => { page.reload(); () }
          )
        assertThat(banner).isHidden()
        page.clock().fastForward(6000)
        assertThat(banner).containsText("Reconnecting to the dashboard")
        assertThat(banner).isVisible()
        release()
        assertThat(banner).isHidden()
      }
    }
  }

  test("the banner goes as the stream is back, in a house that never rests") {
    withPage(Scene.of(SmokeDashboard.dashboard)) { (page, ts) =>
      val banner = page.locator(".fh-offline-sse")
      val changes = fs2.Stream
        .iterate(0)(_ + 1)
        .covary[IO]
        .metered(150.millis)
        .evalMap(n =>
          ts.record(HouseFixture.outsideTemp.copy(state = n.toString))
        )
        .compile
        .drain
      for {
        release <- IO.blocking {
          page.clock().install()
          val release = held(page, "**/sse/dashboard/**")
          val _ =
            page.waitForRequest(
              "**/sse/dashboard/**",
              () => { page.reload(); () }
            )
          page.clock().fastForward(6000)
          assertThat(banner).isVisible()
          release
        }
        _ <- changes.background.surround(IO.blocking {
          release()
          assertThat(banner).isHidden()
        })
      } yield ()
    }
  }

  test("a press nothing answers says so, and one that is answered does not") {
    withPage(scene) { (page, _) =>
      IO.blocking {
        val toast = page.locator(".fh-toast")
        def press(): Unit = page.locator("text=Restart").first.click()
        def answered(): Unit = {
          val _ = page.waitForResponse("**/sse/call/**", () => press())
        }
        page.clock().install()
        page.reload()
        answered()
        page.clock().fastForward(20000)
        assertThat(toast).hasCount(0)
        page.keyboard().press("Escape")
        assertThat(page.locator("dialog.fh-popup")).hasCount(0)

        val release = held(page, "**/sse/call/**")
        val _ = page.waitForRequest("**/sse/call/**", () => press())
        page.clock().fastForward(16000)
        assertThat(toast).containsText("No answer yet")
        release()
        assertThat(page.locator("dialog.fh-popup")).hasCount(1)
      }
    }
  }
}
