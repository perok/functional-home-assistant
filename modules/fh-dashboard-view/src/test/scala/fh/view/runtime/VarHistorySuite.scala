package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.decide.VarKey
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.NodeId
import fh.view.testkit.HouseFixture
import org.http4s.Status

/** `.inHistory()`: a variable whose choices are history entries, and Back or
  * Forward, which post the URL they moved to for the server to read again.
  */
class VarHistorySuite extends DumpOnTimeout {

  private val entry =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/core/group.pkl" as groupMod
      |import "@fh-dashboard/core/node.pkl" as nodeMod
      |
      |local tab = c.variable("tab")
      |local window = c.variable("window")
      |local pick = c.variable("pick")
      |
      |card = (c.column) {
      |  vars {
      |    tab.defaultingTo("a").inHistory()
      |    window.defaultingTo("24h")
      |    pick.defaultingTo("x").notInUrl()
      |  }
      |  children {
      |    c.select(tab).options(List("a", "b"))
      |    c.select(window).options(List("24h", "7d"))
      |    c.select(pick).options(List("x", "y"))
      |    groupMod.group("div", "tabbed", nodeMod.match(tab.value, new Mapping {
      |      ["a"] = c.title("shown a")
      |      ["b"] = c.title("shown b")
      |    }))
      |    groupMod.group("div", "windowed", nodeMod.match(window.value, new Mapping {
      |      ["24h"] = c.title("a day")
      |      ["7d"] = c.title("a week")
      |    }))
      |    groupMod.group("div", "picked", nodeMod.match(pick.value, new Mapping {
      |      ["x"] = c.title("picked x")
      |      ["y"] = c.title("picked y")
      |    }))
      |  }
      |}
      |""".stripMargin

  private def key(name: String) = VarKey(NodeId.derived("var_history_c"), name)
  private val tab = key("tab")
  private val window = key("window")
  private val pick = key("pick")

  private def served[A](f: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .fromWorkspace("var-history", entry, List(HouseFixture.kitchenLight))
      .use(f)

  private def back(ts: TestDashboard, conn: String, query: String) =
    ts.postResult(
      s"sse/history$query",
      body = s"""{"${PageWire.ConnSignal}":"$conn"}"""
    )

  test("only a variable in history pushes, and Back posts the URL") {
    served(_.page().map { page =>
      assert(page.contains("data-fh-url:tab__history="), page)
      assert(page.contains("data-fh-url:window="), page)
      assert(page.contains("@post('sse/history' + evt.detail"), page)
    })
  }

  test(
    "Back reads the history variables again, a parameter gone being the default, and leaves every other choice"
  ) {
    served(ts =>
      for {
        v <- ts.viewer()
        conn = v.document.conn
        pressed <- List(tab -> "b", window -> "7d", pick -> "y").traverse(
          (k, value) => ts.choose(conn, k, Some(value))
        )
        before <- v.session.state
        _ <- v.session.takeSent
        (status, _) <- back(
          ts,
          conn,
          s"?${pick.urlParam}=x&${window.urlParam}=24h"
        )
        frames <- v.session.takeSent.map(_.map(_.render).mkString("\n"))
        state <- v.session.state
      } yield {
        assertEquals(pressed.map(_._1), List.fill(3)(Status.NoContent))
        assertEquals(
          before.innermost.vars,
          Map(tab -> "b", window -> "7d", pick -> "y")
        )
        assertEquals(status, Status.NoContent)
        assertEquals(state.innermost.vars, Map(window -> "7d", pick -> "y"))
        assert(frames.contains("shown a"), frames)
        assert(frames.contains(s""""${tab.committedSignal}":"a""""), frames)
        assert(!frames.contains(window.committedSignal), frames)
        assert(!frames.contains(pick.committedSignal), frames)
      }
    )
  }

  test(
    "a value no reader takes is dropped, and an entry that moves nothing sends nothing"
  ) {
    served(ts =>
      for {
        v <- ts.viewer()
        conn = v.document.conn
        _ <- ts.choose(conn, tab, Some("b"))
        _ <- v.session.takeSent
        _ <- back(ts, conn, s"?${tab.urlParam}=b&${window.urlParam}=never")
        frames <- v.session.takeSent
        state <- v.session.state
      } yield {
        assertEquals(frames, Nil)
        assertEquals(state.innermost.vars, Map(tab -> "b"))
      }
    )
  }
}
