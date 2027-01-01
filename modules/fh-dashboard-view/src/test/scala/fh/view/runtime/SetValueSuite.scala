package fh.view.runtime

import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.IdKind
import fh.view.testkit.{DumpOnTimeout, FixtureEntries}

import scala.concurrent.duration.*

/** Setting what is a number or a choice, over every domain that has one: what a
  * press sends HA, and what the page reads out.
  */
class SetValueSuite extends DumpOnTimeout {

  private val settings = FixtureEntries.settings

  private def serve[A](use: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .fromWorkspace(settings.slug, settings.source, settings.entities)
      .use(use)
      .timeout(60.seconds)

  // (entity, service, HA's key, a value in range as JSON, one outside it)
  private val numbers = List(
    ("number.pump_delay", "number/set_value", "value", "2.5", "10.5"),
    ("input_number.guests", "input_number/set_value", "value", "3", "-1"),
    ("climate.heater", "climate/set_temperature", "temperature", "21.5", "31"),
    (
      "media_player.speaker",
      "media_player/volume_set",
      "volume_level",
      "0.35",
      "1.1"
    )
  )

  private def readouts(html: String): List[String] =
    """<span class="fh-reading fh-text"><span class="fh-text-run"[^>]*>([^<]*)</span>""".r
      .findAllMatchIn(html)
      .map(_.group(1))
      .toList

  test("a drag sends each domain's own service, decimals and all") {
    serve { ts =>
      for {
        presses <- ts.presses
        results <- numbers.traverse { (id, service, key, in, out) =>
          val at = presses
            .collectFirst {
              case (d, url)
                  if d.service.literal.contains(service) &&
                    d.target
                      .get(IdKind.Entity)
                      .exists(_.flatMap(_.literal) == List(id)) =>
                url
            }
            .getOrElse(fail(s"no press of $service on $id", clues(presses)))
          for {
            _ <- ts.postResult(at, body = s"""{"posted":{"slide":$in}}""")
            refused <- ts.postResult(
              at,
              body = s"""{"posted":{"slide":$out}}"""
            )
            calls <- ts.fake.recordedCalls
          } yield (id, key, in, refused, calls)
        }
      } yield {
        val calls = results.last._5
        assertEquals(calls.size, numbers.size, clue = calls)
        results.zip(calls).foreach { case ((id, key, in, _, _), call) =>
          assertEquals(
            call.serviceData.hcursor.downField(key).as[Double].toOption,
            in.toDoubleOption,
            clue = (id, call)
          )
        }
      }
    }
  }

  test("the track has the entity's own range and step") {
    serve(_.page()).map { html =>
      def track(min: String, max: String, step: String) =
        assert(
          html.contains(
            s""" min="$min" max="$max"$step"""
          ),
          clue = html
        )
      track("0", "10", """ step="0.5"""")
      // A step of one is the browser's own.
      track("0", "12", " data-unit")
      // A tenth is finer than anyone sets a room to.
      track("5", "30", """ step="0.5"""")
      track("0", "1", """ step="0.01"""")
    }
  }

  test("a number reads out with its unit, a volume in percent") {
    serve(_.page()).map { html =>
      assertEquals(
        readouts(html).take(4),
        List("1.5 min", "4", "20.5°", "25 %")
      )
    }
  }

  test("what has no number to show says so, not as the range's bottom") {
    val silent = settings.entities.map(e =>
      if (e.entityId == "climate.heater")
        e.copy(state = "off", attributes = e.attributes - "temperature")
      else if (e.entityId == "input_number.guests")
        e.copy(state = "unavailable")
      else e
    )
    TestDashboard
      .fromWorkspace(settings.slug, settings.source, silent)
      .use(_.page())
      .timeout(60.seconds)
      .map(html =>
        assertEquals(readouts(html).slice(1, 3), List("unavailable", "–"))
      )
  }

  test("a helper's choice and a player's source are chosen as a select's is") {
    serve(ts => (ts.page(), ts.presses).tupled).map { (html, presses) =>
      def calls(service: String, entity: String) =
        SelectSuite.callsIn(html, presses, service, entity)
      assert(
        calls("input_select/select_option", "input_select.house_mode") >= 2,
        html
      )
      assertEquals(
        calls("media_player/select_source", "media_player.speaker"),
        2,
        html
      )
    }
  }
}
