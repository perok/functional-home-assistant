package fh.view.runtime

import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.SseFrame
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.FixtureEntity
import io.circe.Json
import org.http4s.Status

import scala.concurrent.duration.*

/** `c.view.colourWheel(l.colour)` on a slider end to end: the pill's wheel
  * button opens a popup with the wheel, which starts at the light's `hs_color`
  * and sets one the hue track never could, a pastel.
  */
class ColourWheelSuite extends DumpOnTimeout {

  private def n(i: Int) = Json.fromInt(i)

  private val lamp = FixtureEntity(
    "light.lamp",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Lamp"),
      "supported_color_modes" -> Json.arr(
        Json.fromString("color_temp"),
        Json.fromString("hs")
      ),
      "min_color_temp_kelvin" -> n(2000),
      "max_color_temp_kelvin" -> n(6500),
      "brightness" -> n(180),
      "hs_color" -> Json.arr(Json.fromDoubleOrNull(30.5), n(80))
    )
  )

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  local l = dump.entities.${lamp.dumpKey}
       |  children {
       |    (c.entitySlider(l)) { end = new Listing { c.its.mainControl.options(List("brightness", "colourTemp")); c.view.colourWheel(l.colour) } }
       |  }
       |}
       |""".stripMargin

  private def served[A](f: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .fromWorkspace("wheel", entry, List(lamp))
      .use(f)
      .timeout(60.seconds)

  test("the wheel button opens the wheel, at the light's colour") {
    served { ts =>
      for {
        doc <- ts.load()
        session <- ts.sessions.get(doc.conn)
        result <- ts.choose(
          doc.conn,
          VarKey(fh.view.model.NodeId.derived("wheel_root"), "popups"),
          Some(s"wheel_${lamp.entityId.replace('.', '_')}")
        )
        status = result._1
        queued <- session.fold(IO.pure(List.empty[SseFrame]))(_.takeSent)
      } yield {
        assertEquals(status, Status.NoContent)
        val patch = queued.flatMap(_.data).mkString
        assert(patch.contains("""class="fh-cell fh-wheel""""), clue = patch)
        List("30.5deg", "0.8", "hsl(31,80%,50%)").foreach(v =>
          assert(patch.contains(s":\"$v\""), clue = (v, patch))
        )
      }
    }
  }

  test("a colour outside the wheel is refused, and HA never hears it") {
    served { ts =>
      for {
        at <- ts.pressWhere(_.data.contains("hs_color"))
        refusals <- List(
          "[400,35]",
          "[-1,35]",
          "[200,101]",
          "[200,-1]",
          "[200]",
          "[200,35,1]"
        ).traverse(hs => ts.postResult(at, body = s"""{"posted":{"hs":$hs}}"""))
        calls <- ts.fake.recordedCalls
      } yield {
        refusals.foreach { (status, body) =>
          assertEquals(status, Status.Ok)
          assert(body.contains("gives no value"), clue = body)
        }
        assertEquals(calls, Vector.empty)
      }
    }
  }

  test("a pastel from the wheel reaches HA as hs_color") {
    served { ts =>
      for {
        at <- ts.pressWhere(_.data.contains("hs_color"))
        status <- ts.post(at, body = """{"posted":{"hs":[200,35]}}""")
        calls <- ts.fake.recordedCalls
      } yield {
        assertEquals(status, Status.NoContent)
        assertEquals(
          calls.map(_.serviceData.hcursor.downField("hs_color").focus),
          Vector(Some(Json.arr(n(200), n(35))))
        )
      }
    }
  }
}
