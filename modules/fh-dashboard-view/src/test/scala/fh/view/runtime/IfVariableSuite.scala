package fh.view.runtime

import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.SseFrame
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.syntax.all.*
import org.http4s.Status

import scala.concurrent.duration.*

/** `c.iff(v.valueIs(x))`: an If chosen by a node variable, per viewer. */
class IfVariableSuite extends DumpOnTimeout {

  private val entry =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |
      |local window = c.variable("window")
      |
      |card = (c.column) {
      |  vars { window.defaultingTo("24h") }
      |  children {
      |    c.iff(window.valueIs("30d")).then(c.title("Month")).`else`(c.title("Other"))
      |    // No else: still takes every value, showing nothing at the others.
      |    c.iff(window.valueIs("7d")).then(c.title("Week"))
      |    for (w in List("30d", "7d", "1h")) { c.button(w, window.choose(w)) }
      |  }
      |}
      |""".stripMargin

  test("the branch at the declared value, at a write, and at any other value") {
    TestDashboard
      .fromWorkspace("if-variable", entry, Nil)
      .use { ts =>
        def write(value: String, conn: String) =
          ts.choose(
            conn,
            VarKey(fh.view.model.NodeId.derived("if_variable_c"), "window"),
            Some(value)
          )
        for {
          page <- ts.page()
          conn <- ts.load().map(_.conn)
          session <- ts.sessions.get(conn)
          month <- write("30d", conn)
          afterMonth <- session.fold(IO.pure(List.empty[SseFrame]))(
            _.takeSent
          )
          week <- write("7d", conn)
          afterWeek <- session.fold(IO.pure(List.empty[SseFrame]))(
            _.takeSent
          )
          other <- write("1h", conn)
          afterOther <- session.fold(IO.pure(List.empty[SseFrame]))(
            _.takeSent
          )
        } yield {
          def text(frames: List[SseFrame]) =
            frames.flatMap(_.data).mkString("\n")
          assert(page.contains("Other") && !page.contains("Month"), page)
          assert(!page.contains("Week"), page)
          // None of the three is refused: each If has a member for every value.
          assertEquals(
            List(month, week, other).map(_._1),
            List.fill(3)(Status.NoContent),
            clue = List(month, week, other)
          )
          assert(text(afterMonth).contains("Month"), text(afterMonth))
          assert(text(afterWeek).contains("Week"), text(afterWeek))
          assert(text(afterWeek).contains("Other"), text(afterWeek))
          assert(!text(afterOther).contains("Week"), text(afterOther))
        }
      }
      .timeout(60.seconds)
  }

  test("a tab bar's raw HTML lights the open tab, a linked one included") {
    val tabs =
      """amends "@fh-dashboard/entry.pkl"
        |
        |import "@fh-dashboard/components.pkl" as c
        |
        |card = (c.tabs) {
        |  tabs {
        |    ["One"] { c.title("first") }
        |    ["Two"] { c.title("second") }
        |  }
        |}
        |""".stripMargin
    TestDashboard
      .fromWorkspace("tab-lit", tabs, Nil)
      .use { ts =>
        (ts.page(), ts.page("?v.tab_lit_c.tab=1")).tupled.map {
          (opened, linked) =>
            def lit(page: String) =
              """<a class="([^"]*)" id="tab_lit_c_(\d)"""".r
                .findAllMatchIn(page)
                .collect {
                  case m if m.group(1).contains("fh-chosen") => m.group(2)
                }
                .toList
            assertEquals(lit(opened), List("0"), opened)
            assertEquals(lit(linked), List("1"), linked)
        }
      }
      .timeout(60.seconds)
  }
}
