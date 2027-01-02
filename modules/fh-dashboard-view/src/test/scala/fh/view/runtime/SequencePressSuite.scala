package fh.view.runtime

import fh.view.runtime.session.PageWire
import api.homeassistant.Unanswered
import cats.effect.IO
import cats.effect.kernel.Resource
import cats.syntax.all.*
import fh.view.model.NodeId
import fh.view.runtime.decide.VarKey
import fh.view.runtime.http.{PageActions, Server}
import fh.view.testkit.{DumpOnTimeout, FakeConfig, HouseFixture}
import io.circe.Json
import org.http4s.Status

import scala.concurrent.duration.*

/** One press, two steps (`.then`): the second runs once the first is done, and
  * not at all where the first was refused.
  */
class SequencePressSuite extends DumpOnTimeout {

  private val kitchen = HouseFixture.kitchenLight
  private val lock = HouseFixture.frontLock

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |const local mode = c.variable("mode")
       |local light = dump.entities.${kitchen.dumpKey}
       |
       |card = (c.column) {
       |  id = "c"
       |  vars { mode.defaultingTo("none") }
       |  children {
       |    c.button("Call first", c.tap.toggle(light).then(mode.choose("film")))
       |    c.button("Choose first", mode.choose("film").then(c.tap.toggle(light)))
       |    c.button("Then the lock", mode.choose("film").then(c.tap.toggle(dump.entities.${lock.dumpKey})))
       |    c.iff(mode.valueIs("film")).then(c.title("Lights down"))
       |  }
       |}
       |""".stripMargin

  private val mode = VarKey(NodeId.derived("steps_c"), "mode")

  private def served(
      config: FakeConfig = FakeConfig()
  ): Resource[IO, TestDashboard] =
    TestDashboard.fromWorkspace(
      "steps",
      entry,
      List(kitchen, lock),
      config = config,
      windows = Server.SessionWindows.default.copy(answer = 300.millis)
    )

  /** The press of `node`: its answer, the services HA heard, and the mode the
    * viewer has then.
    */
  private def press(
      ts: TestDashboard,
      node: String,
      seen: String = "{}"
  ): IO[
    (answer: (Status, String), calls: Vector[String], mode: Option[String])
  ] =
    for {
      v <- ts.viewer()
      at <- ts.pressOf(node)
      answer <- ts.postResult(
        at,
        body =
          s"""{"${PageWire.ConnSignal}":"${v.document.conn}","seen":$seen}"""
      )
      calls <- ts.fake.recordedCalls
      held <- v.session.state.map(_.innermost.vars.get(mode))
    } yield (answer, calls.map(_.service), held)

  private def toast(body: String): Option[String] =
    io.circe.parser
      .parse(body)
      .getOrElse(Json.Null)
      .hcursor
      .get[String](PageWire.ToastSignal)
      .toOption

  test("both are done by the time the press is answered, in either order") {
    List("steps_c_0", "steps_c_1").traverse_(node =>
      served().use(press(_, node)).map { done =>
        assertEquals(done.answer._1, Status.NoContent, clue = done)
        assertEquals(done.calls, Vector("toggle"), clue = node)
        assertEquals(done.mode, Some("film"), clue = node)
      }
    )
  }

  test("a refused call ends the press, and says why") {
    served(FakeConfig(failCalls = true)).use(press(_, "steps_c_0")).map {
      refused =>
        assertEquals(refused.calls, Vector("toggle"))
        assertEquals(refused.mode, None)
        assertEquals(
          toast(refused.answer._2),
          Some("call_service rejected by the fake")
        )
        assert(refused.answer._2.contains("_steps_c_0__error"), clue = refused)
    }
  }

  test("a call still running lets the next step go, and the page is told") {
    served(FakeConfig(callDelay = 2.seconds)).use(press(_, "steps_c_0")).map {
      slow =>
        assertEquals(slow.mode, Some("film"))
        assertEquals(
          toast(slow.answer._2),
          Some(PageActions.StillWorkingMessage)
        )
    }
  }

  test("so does one whose connection ended before its answer, as a restart's") {
    val dropped = new Unanswered
    served(FakeConfig(failCalls = true, failure = dropped))
      .use(press(_, "steps_c_0"))
      .map { cut =>
        assertEquals(cut.mode, Some("film"))
        assertEquals(toast(cut.answer._2), Option(dropped.getMessage))
      }
  }

  test("what a later step does is held to what the page showed of it") {
    served().use { ts =>
      for {
        page <- ts.page()
        stale <- press(ts, "steps_c_2", """{"2.service":"lock/lock"}""")
        shown <- press(ts, "steps_c_2", """{"2.service":"lock/unlock"}""")
      } yield {
        assert(page.contains("seen: {'2.service': $_e.lock."), clue = page)
        assert(
          toast(stale.answer._2).exists(_.startsWith("2.service: ")),
          clue = stale
        )
        // Refused before the first step, which would have run on its own.
        assertEquals((stale.calls, stale.mode), (Vector.empty, None))
        assertEquals(
          (shown.calls, shown.mode),
          (Vector("unlock"), Some("film"))
        )
      }
    }
  }

  test("a choice among steps shows once it is made, so it writes no ask") {
    served()
      .use(_.page())
      .map(html =>
        assert(!html.contains(s"${mode.pendingSignal} = 'film'"), clue = html)
      )
  }
}
