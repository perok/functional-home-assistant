package fh.view.runtime

import api.homeassistant.HomeAssistantApi
import cats.effect.IO
import cats.effect.testkit.TestControl
import fh.view.runtime.render.Renderer
import fh.view.testkit.{
  DumpOnTimeout,
  FakeConfig,
  FakeHomeAssistant,
  HouseFixture,
  PklFixture
}
import fs2.concurrent.SignallingRef
import io.circe.Json
import org.typelevel.log4cats.testing.StructuredTestingLogger

import scala.concurrent.duration.*

/** What the log says of names Home Assistant does not have
  * ([[SiteUpkeep.warnUnknown]]), from the Pkl a dashboard writes them in.
  */
class WarnUnknownSuite extends DumpOnTimeout {

  private def card(body: String): Renderer =
    TestRenderer(PklFixture.snippet(s"card = $body"))

  private val right =
    card("""(c.column) {
      children {
        c.entityCard(dump.entities.media_player_tv).value(c.attr("media_title"))
        c.button("Go", c.tap.run(c.tap.service("my_thing/do")))
      }
    }""")

  private val misspelled =
    card("""(c.column) {
      children {
        c.entityCard(dump.entities.media_player_tv).value(c.attr("media_titel"))
        c.entityCard(dump.entities.sensor_outside_temp).value(c.expr("value.attr.batery"))
        q.from(dump.lights.all).where(q.eq(q.attr("brigtness"), 3)).render(c.entityCard).build()
        c.button("Go", c.tap.run(c.tap.service("my_thing/doo")))
      }
    }""")

  test("an edit that misspells a name is told in the log, once") {
    val said = StructuredTestingLogger.impl[IO]()
    val warnings = said.logged.map(_.toList.collect {
      case StructuredTestingLogger.WARN(msg, _, _) => msg
    })
    TestControl.executeEmbed(
      for {
        fake <- FakeHomeAssistant.create(
          HouseFixture.all,
          FakeConfig(services =
            Json.obj(
              "my_thing" -> Json.obj("do" -> Json.obj()),
              "media_player" -> Json.obj("toggle" -> Json.obj()),
              "light" -> Json.obj("toggle" -> Json.obj())
            )
          )
        )
        serving <- SignallingRef[IO].of(List(right))
        healthy <- SignallingRef[IO].of(true)
        settled = IO.sleep(5.seconds)
        _ <- SiteUpkeep
          .warnUnknown(
            serving.discrete,
            healthy,
            HomeAssistantApi.fromWs(fake),
            said
          )
          .compile
          .drain
          .background
          .surround(
            for {
              _ <- settled
              before <- warnings
              _ <- serving.set(List(right, misspelled)) *> settled
              told <- warnings
              _ <- healthy.set(false) *> settled
              _ <- healthy.set(true) *> settled
              again <- warnings
            } yield {
              assertEquals(before, Nil)
              assertEquals(told.size, 4, clue = told)
              List("my_thing/doo", "batery", "brigtness", "media_titel")
                .foreach(n =>
                  assertEquals(told.count(_.contains(s"'$n'")), 1, clue = told)
                )
              assertEquals(again, told)
            }
          )
      } yield ()
    )
  }
}
