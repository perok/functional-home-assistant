package api.homeassistant.ws

import api.homeassistant.HomeAssistantApi
import api.homeassistant.ws.domain.DeviceTrigger
import api.homeassistant.ws.protocol.client.{CommandPhase, TriggerData}
import api.homeassistant.ws.testkit.FakeHaSocket
import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** The commands no dashboard uses yet, against the shapes in HA's own source
  * (`websocket_api/commands.py`).
  */
class TriggerCommandSuite extends munit.CatsEffectSuite {

  private def withApi[A](f: (FakeHaSocket, HomeAssistantApi[IO]) => IO[A]) =
    FakeHaSocket
      .create()
      .flatMap(fake =>
        HAWSApiLowLevel(
          fake.client,
          uri"ws://ha.test/api/websocket",
          FakeHaSocket.Token
        ).use(ll => f(fake, HomeAssistantApi.fromWs(ll)))
      )
      .timeout(30.seconds)

  private def json(s: String): Json = parse(s).fold(throw _, identity)

  /** The id of the first `tpe` command, once it has been sent. */
  private def idOf(fake: FakeHaSocket, tpe: String): IO[Int] =
    (IO.sleep(5.millis) *> fake.sentCommands)
      .map(
        _.find(_.hcursor.get[String]("type").contains(tpe))
          .flatMap(_.hcursor.get[Int]("id").toOption)
      )
      .iterateUntil(_.isDefined)
      .map(_.get)

  test("a trigger is written as HA's platform, with nothing unset") {
    val device = DeviceTrigger(
      platform = "device",
      `type` = "turned_on",
      device_id = None,
      entity_id = None,
      domain = "light",
      subtype = None,
      metadata = Json.obj()
    )
    val command: CommandPhase = CommandPhase.subscribe_trigger(
      List(
        TriggerData.state("light.a", to = Some(List("on"))),
        TriggerData.sun("sunset"),
        TriggerData.device(device)
      )
    )
    assertEquals(
      command.asJson.hcursor.downField("trigger").focus,
      Some(json("""[
        {"platform":"state","entity_id":"light.a","to":["on"]},
        {"platform":"sun","event":"sunset"},
        {"platform":"device","type":"turned_on","domain":"light","metadata":{}}
      ]"""))
    )
  }

  test("a trigger's firing reaches its subscriber") {
    val fired = json("""{"variables":{"trigger":{"platform":"sun"}}}""")
    withApi { (fake, api) =>
      api.trigger(TriggerData.sun("sunset")).use { firings =>
        for {
          id <- idOf(fake, "subscribe_trigger")
          _ <- fake.emit(fake.event(id, fired))
          got <- firings.head.compile.lastOrError
        } yield assertEquals(got, fired)
      }
    }
  }

  test("a template's first result is decoded") {
    withApi { (fake, api) =>
      for {
        areas <- api.templateFunc[List[String]]("{{ areas() }}").start
        id <- idOf(fake, "render_template")
        _ <- fake.emit(fake.event(id, json("""{"result":["kitchen"]}""")))
        got <- areas.joinWithNever
      } yield assertEquals(got, List("kitchen"))
    }
  }
}
