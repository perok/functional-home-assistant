package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.decide.VarKey
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fh.view.model.NodeId
import fh.view.testkit.HouseFixture
import org.http4s.Status

/** A popup is the page's `popups` variable choosing a case of its match
  * (`components/popup.pkl`): opened by a choice, closed by Back, restored by a
  * link, and patched as any pick is.
  */
class PopupVariableSuite extends DumpOnTimeout {

  private val kitchen = HouseFixture.kitchenLight

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.button("Help", c.view.popup("help", new c.Column {
       |      children {
       |        c.title("Helpful")
       |        c.entityCard(dump.entities.${kitchen.dumpKey})
       |      }
       |    }))
       |  }
       |}
       |""".stripMargin

  private val popups = VarKey(NodeId.derived("popups_root"), "popups")

  private def served[A](f: TestDashboard => IO[A]): IO[A] =
    TestDashboard.fromWorkspace("popups", entry, List(kitchen)).use(f)

  private def back(ts: TestDashboard, conn: String, query: String = "") =
    ts.postResult(
      s"sse/history$query",
      body = s"""{"${PageWire.ConnSignal}":"$conn"}"""
    )

  test(
    "a closed popup is not in the page, and a link opens it in the first HTML"
  ) {
    served(ts =>
      for {
        closed <- ts.page()
        linked <- ts.page("?v.popups_root.popups=help")
      } yield {
        assert(!closed.contains("Helpful"), clue = closed)
        assert(closed.contains("""id="popups_popups"></div>"""), clue = closed)
        assert(linked.contains("Helpful"), clue = linked)
        assert(linked.contains("""<dialog open class="fh-popup""""), linked)
        // The variable's mirror pushes a history entry per choice.
        assert(linked.contains("data-fh-url:popups__history="), clue = linked)
      }
    )
  }

  test(
    "an open fills #popups_popups and commits the variable; Back clears both"
  ) {
    served(ts =>
      for {
        v <- ts.viewer()
        opened <- ts.choose(v.document.conn, popups, Some("help"))
        afterOpen <- v.session.takeSent.map(_.map(_.render).mkString("\n"))
        held <- v.session.state.map(_.innermost.vars.get(popups))
        closed <- back(ts, v.document.conn)
        afterClose <- v.session.takeSent.map(_.map(_.render).mkString("\n"))
        gone <- v.session.state.map(_.innermost.vars.get(popups))
      } yield {
        assertEquals(opened._1, Status.NoContent, clue = opened)
        assert(afterOpen.contains("selector #popups_popups"), clue = afterOpen)
        assert(afterOpen.contains("Helpful"), clue = afterOpen)
        assert(
          afterOpen.contains(s""""${popups.committedSignal}":"help""""),
          clue = afterOpen
        )
        assertEquals(held, Some("help"))
        assertEquals(closed._1, Status.NoContent, clue = closed)
        // The pick's fill with nothing: what the host holds goes, the host
        // stays.
        assert(
          afterClose.contains(
            "mode remove\ndata: selector #popups_popups > *\n"
          ),
          clue = afterClose
        )
        assert(!afterClose.contains("Helpful"), clue = afterClose)
        assertEquals(gone, None)
      }
    )
  }

  test("Forward opens it again, and a value no popup has is refused") {
    served(ts =>
      for {
        v <- ts.viewer()
        forward <- back(ts, v.document.conn, "?v.popups_root.popups=help")
        state <- v.session.state.map(_.innermost.vars.get(popups))
        refused <- ts
          .choose(v.document.conn, popups, Some("help"))
          .flatMap(_ =>
            ts.postResult(
              "sse/history?v.popups_root.popups=nope",
              body = s"""{"${PageWire.ConnSignal}":"${v.document.conn}"}"""
            )
          )
        after <- v.session.state.map(_.innermost.vars.get(popups))
      } yield {
        assertEquals(forward._1, Status.NoContent, clue = forward)
        assertEquals(state, Some("help"))
        // Read as a load reads it: the stale value is dropped, so no popup.
        assertEquals(refused._1, Status.NoContent, clue = refused)
        assertEquals(after, None)
      }
    )
  }

  test("an open popup's entity is live, and a closed one costs nothing") {
    served(ts =>
      for {
        open <- ts.viewer("?v.popups_root.popups=help")
        shut <- ts.viewer()
        _ <- ts.record(kitchen.copy(state = "off"))
        seen <- open.pull.map(_.map(_.render).mkString("\n"))
        unseen <- shut.pull.map(_.map(_.render).mkString("\n"))
      } yield {
        assert(seen.contains("kitchen"), clue = seen)
        assert(!unseen.contains("kitchen"), clue = unseen)
      }
    )
  }

  test(
    "a popup nobody has open costs nothing: its entity's churn renders nothing"
  ) {
    served(ts =>
      for {
        shut <- ts.viewer()
        _ <- ts.record(kitchen.copy(state = "off"))
        quiet <- shut.pull
        // The control: once someone has it open, the same churn is sent.
        open <- ts.viewer("?v.popups_root.popups=help")
        _ <- ts.record(kitchen.copy(state = "on"))
        seen <- open.pull.map(_.map(_.render).mkString("\n"))
      } yield {
        assert(!shut.document.html.contains("Helpful"), shut.document.html)
        assertEquals(quiet.map(_.render), Nil)
        assert(seen.contains("kitchen"), clue = seen)
      }
    )
  }
}
