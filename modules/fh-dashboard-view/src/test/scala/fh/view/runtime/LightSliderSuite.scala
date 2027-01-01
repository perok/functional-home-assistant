package fh.view.runtime

import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.SseFrame
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fh.view.model.NodeId
import fh.view.testkit.FixtureEntity
import io.circe.Json
import org.http4s.Status

import scala.concurrent.duration.*

/** `c.entitySlider(l)` on a colour light end to end (#547): one head at a time,
  * a main control per capability, a press that is a node-variable write
  * swapping the panel, and a hue drag that reaches HA as `hs_color = [h, 100]`.
  */
class LightSliderSuite extends DumpOnTimeout {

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

  private val dimmer = FixtureEntity(
    "light.dimmer",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Dimmer"),
      "supported_color_modes" -> Json.arr(Json.fromString("brightness")),
      "brightness" -> n(90)
    )
  )

  private def entry(light: FixtureEntity) =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) { children { c.entitySlider(dump.entities.${light.dumpKey}) } }
       |""".stripMargin

  private def served[A](
      light: FixtureEntity
  )(f: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .fromWorkspace("lamp", entry(light), List(light))
      .use(f)
      .timeout(60.seconds)

  /** The ids of the calls setting HA's `field`, which a page carrying that head
    * carries.
    */
  private def callsSetting(ts: TestDashboard, field: String): IO[List[String]] =
    ts.presses.map(_.collect {
      case (d, url) if d.data.contains(field) =>
        url.split('/').last.takeWhile(_ != '?')
    })

  /** A control button's press: the declarer whose ask it writes, and the
    * control.
    */
  private val controlRoute =
    """\$_var_([A-Za-z0-9_]+)__control__pending = '([A-Za-z]+)'""".r

  test(
    "first paint is the brightness slider, its button stepping to the next"
  ) {
    served(lamp) { ts =>
      for {
        html <- ts.page()
        brightness <- callsSetting(ts, "brightness")
        hue <- callsSetting(ts, "hs_color")
        kelvin <- callsSetting(ts, "color_temp_kelvin")
      } yield {
        // Only the shown control's button is in the page: no script picks it.
        assert(html.contains("""aria-label="Brightness""""), clue = html)
        List("Colour temperature", "Colour").foreach { l =>
          assert(!html.contains(s"""aria-label="$l""""), clue = l)
        }
        assertEquals(
          controlRoute.findAllMatchIn(html).map(_.group(2)).toList,
          List("colourTemp")
        )
        assert(brightness.exists(html.contains), clue = html)
        assert(html.contains("{'slide': $_"), clue = html)
        // A panel not shown is not rendered.
        assert(hue.nonEmpty && kelvin.nonEmpty, clue = (hue, kelvin))
        assert(!(hue ++ kelvin).exists(html.contains), clue = html)
      }
    }
  }

  test(
    "pressing the colour control swaps in the hue slider at the light's hue"
  ) {
    served(lamp) { ts =>
      for {
        doc <- ts.load()
        declarer = controlRoute
          .findFirstMatchIn(doc.html)
          .fold(fail(s"no control button on the page: ${doc.html}"))(_.group(1))
        session <- ts.sessions.get(doc.conn)
        result <- ts.choose(
          doc.conn,
          VarKey(NodeId.derived(declarer), "control"),
          Some("colour")
        )
        sent <- session
          .fold(IO.pure(List.empty[SseFrame]))(_.takeSent)
          .map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assertEquals(result._1, Status.NoContent, clue = result._2)
        assert(sent.contains("{'slide': [$_"), clue = sent)
        assert(sent.contains(", 100]}, seen: "), clue = sent)
        // `hs_color[0]`, rounded: the handle starts where the light is.
        assert(sent.contains(":31.0,"), clue = sent)
        assert(
          sent.contains(s"\"_var_${declarer}__control\":\"colour\""),
          clue = sent
        )
      }
    }
  }

  test("a hue commit reaches HA as an hs_color list, from any control") {
    // Declared by the dashboard although its panel is not open: a panel's taps
    // are the dashboard's whether or not this viewer has it showing.
    served(lamp) { ts =>
      for {
        at <- ts.pressWhere(_.data.contains("hs_color"))
        status <- ts.post(at, body = """{"posted":{"slide":[120,100]}}""")
        calls <- ts.fake.recordedCalls
      } yield {
        assertEquals(status, Status.NoContent)
        assertEquals(
          calls.map(_.serviceData.hcursor.downField("hs_color").focus),
          Vector(Some(Json.arr(n(120), n(100))))
        )
      }
    }
  }

  test("a drag outside the track's range is refused, and HA never hears it") {
    served(dimmer) { ts =>
      for {
        at <- ts.pressWhere(_.data.contains("brightness"))
        within <- ts.post(at, body = """{"posted":{"slide":60}}""")
        past <- ts.postResult(at, body = """{"posted":{"slide":256}}""")
        below <- ts.postResult(at, body = """{"posted":{"slide":0}}""")
        calls <- ts.fake.recordedCalls
      } yield {
        assertEquals(within, Status.NoContent)
        List(past, below).foreach { (status, body) =>
          assertEquals(status, Status.Ok)
          assert(body.contains("gives no value"), clue = body)
        }
        assertEquals(calls.size, 1)
      }
    }
  }

  // A light that is on without its level (just turned on, back from
  // unavailable): the drag signal adopts what the page seeds, so a seed the
  // range check refuses makes every press without a drag fail.
  test("a slider without its level seeds a value its own range check takes") {
    val levels = Set("brightness", "color_temp_kelvin", "hs_color")
    def levelless(e: FixtureEntity) =
      e.copy(attributes = e.attributes.removedAll(levels))
    val range = """<input[^>]*type="range"[^>]*>""".r
    def attr(tag: String, name: String) =
      s"""\\s$name="([^"]*)"""".r.findFirstMatchIn(tag).map(_.group(1).toDouble)
    def seeds(html: String) =
      range
        .findAllIn(html)
        .toList
        .map(t => (attr(t, "min"), attr(t, "value"), attr(t, "max")))
    for {
      lampSeeds <- served(levelless(lamp))(_.load().map(d => seeds(d.html)))
      dimmed <- served(levelless(dimmer)) { ts =>
        for {
          doc <- ts.load()
          at <- ts.pressWhere(_.data.contains("brightness"))
          seeded = seeds(doc.html).collectFirst { case (_, Some(v), _) =>
            v.toInt
          }
          status <- ts.post(
            at,
            body = s"""{"posted":{"slide":${seeded.getOrElse(-1)}}}"""
          )
          calls <- ts.fake.recordedCalls
        } yield (seeds(doc.html), status, calls.size)
      }
    } yield {
      val (dimmerSeeds, status, calls) = dimmed
      val all = lampSeeds ++ dimmerSeeds
      assert(all.nonEmpty, clue = "no range input on either page")
      all.foreach {
        case (Some(lo), Some(v), Some(hi)) =>
          assert(lo <= v && v <= hi, clue = (lo, v, hi))
        case other => fail(s"a range input without min, value and max: $other")
      }
      assertEquals((status, calls), (Status.NoContent, 1))
    }
  }

  test("a hue list whose first element leaves the range is refused") {
    served(lamp) { ts =>
      for {
        at <- ts.pressWhere(_.data.contains("hs_color"))
        refused <- ts.postResult(
          at,
          body = """{"posted":{"slide":[361,100]}}"""
        )
        empty <- ts.postResult(at, body = """{"posted":{"slide":[]}}""")
        calls <- ts.fake.recordedCalls
      } yield {
        List(refused, empty).foreach { (status, body) =>
          assertEquals(status, Status.Ok)
          assert(body.contains("gives no value"), clue = body)
        }
        assertEquals(calls, Vector.empty)
      }
    }
  }

  test(
    "rows from the chooser switch with their head, greyed where they lack it"
  ) {
    val lamp2 = lamp.copy(entityId = "light.lamp2")
    val card =
      s"(c.entitySlider(dump.entities.${lamp.dumpKey})) { members { " +
        s"c.entitySlider(dump.entities.${lamp2.dumpKey}).fromChooser(); " +
        s"c.entitySlider(dump.entities.${dimmer.dumpKey}).fromChooser() } }"
    val groupEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) { children { $card } }
         |""".stripMargin
    TestDashboard
      .fromWorkspace("lamps", groupEntry, List(lamp, lamp2, dimmer))
      .use { ts =>
        for {
          doc <- ts.load()
          declarers = controlRoute
            .findAllMatchIn(doc.html)
            .map(_.group(1))
            .toSet
          session <- ts.sessions.get(doc.conn)
          result <- ts.choose(
            doc.conn,
            VarKey(NodeId.derived(declarers.head), "control"),
            Some("colour")
          )
          sent <- session
            .fold(IO.pure(List.empty[SseFrame]))(_.takeSent)
            .map(_.flatMap(_.data).mkString("\n"))
        } yield {
          // One declarer: only the head has a pill.
          assertEquals(declarers.size, 1, clue = declarers)
          assert(!doc.html.contains(" fh-slider-greyed\""), clue = doc.html)
          assertEquals(result._1, Status.NoContent, clue = result._2)
          // The head and the colour row both slide the hue now.
          assertEquals(
            "\\{'slide': \\[\\$_".r.findAllMatchIn(sent).size,
            2,
            clue = sent
          )
          // The dimmer stands in with its brightness, dimmed and disabled.
          assert(sent.contains(" fh-slider-greyed\""), clue = sent)
        }
      }
      .timeout(60.seconds)
  }

  test("a light that only dims is one slider and no buttons") {
    served(dimmer) { ts =>
      for {
        html <- ts.page()
        brightness <- callsSetting(ts, "brightness")
      } yield {
        assert(brightness.exists(html.contains), clue = html)
        assert(html.contains("{'slide': $_"), clue = html)
        assertEquals(controlRoute.findAllMatchIn(html).size, 0, clue = html)
      }
    }
  }
}
