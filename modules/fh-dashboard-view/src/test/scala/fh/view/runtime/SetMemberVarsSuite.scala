package fh.view.runtime

import fh.view.runtime.decide.VarKey
import fh.view.testkit.DumpOnTimeout

import fh.view.testkit.FixtureEntity
import io.circe.Json

import scala.concurrent.duration.*

/** A node variable declared inside a candidate set's clause: each member's own
  * (#556).
  */
class SetMemberVarsSuite extends DumpOnTimeout {

  private def light(id: String, state: String): FixtureEntity =
    FixtureEntity(
      id,
      state,
      Map(
        "supported_color_modes" -> Json.arr(
          Json.fromString("color_temp"),
          Json.fromString("hs")
        ),
        "color_mode" -> Json.fromString("color_temp"),
        "min_color_temp_kelvin" -> Json.fromInt(2000),
        "max_color_temp_kelvin" -> Json.fromInt(6500),
        "brightness" -> Json.fromInt(128)
      )
    )

  private val a = light("light.a", "on")
  private val b = light("light.b", "on")

  private val entry =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/query.pkl" as q
      |import "@fh-home/dump.pkl" as dump
      |
      |card = (c.column) {
      |  children {
      |    c.entitySlider(dump.lights.b)
      |    q.from(List(dump.lights.a, dump.lights.b))
      |      .where(q.eq(q.stateProp, "on"))
      |      .render((e) -> c.entitySlider(e).opensOn(List(e.colourTemp, e.colour)))
      |      .build()
      |  }
      |}
      |""".stripMargin

  // The default dashboard's lights: a slider while on, a card while off, so
  // turning one off moves it to another clause without leaving the set.
  private val byClause =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/query.pkl" as q
      |import "@fh-home/dump.pkl" as dump
      |
      |card = (c.column) {
      |  children {
      |    q.from(List(dump.lights.a, dump.lights.b))
      |      .caseOf(q.eq(q.stateProp, "on"), c.entitySlider)
      |      .`else`(c.entityCard)
      |      .build()
      |  }
      |}
      |""".stripMargin

  // Both clauses are sliders, so both own a group of heads at the same node.
  private val twoSliders =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/query.pkl" as q
      |import "@fh-home/dump.pkl" as dump
      |
      |card = (c.column) {
      |  children {
      |    q.from(List(dump.lights.a))
      |      .caseOf(q.eq(q.stateProp, "on"), (l) -> c.entitySlider(l).label("Lit"))
      |      .`else`((l) -> c.entitySlider(l).label("Dark"))
      |      .build()
      |  }
      |}
      |""".stripMargin

  private val ifInClause =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/query.pkl" as q
      |import "@fh-home/dump.pkl" as dump
      |
      |local view = c.variable("view")
      |
      |card = (c.column) {
      |  children {
      |    q.from(List(dump.lights.a, dump.lights.b))
      |      .render((e) -> (c.column) {
      |        vars { view.defaultingTo("plain") }
      |        children {
      |          c.iff(view.valueIs("detail")).then(c.title("Detail")).`else`(c.title("Plain"))
      |          c.button("more", view.choose("detail"))
      |        }
      |      })
      |      .build()
      |  }
      |}
      |""".stripMargin

  private def keyOf(member: String, name: String = "control") =
    VarKey(fh.view.model.NodeId.derived(member), name)

  private def write(
      ts: TestDashboard,
      conn: String,
      key: VarKey,
      value: String
  ) =
    ts.choose(conn, key, Some(value))

  test(
    "each member's control is its own, and kept while the member is away"
  ) {
    TestDashboard
      .fromWorkspace("set-member-vars", entry, List(a, b))
      .use { ts =>
        for {
          viewer <- ts.viewer()
          chose <- write(
            ts,
            viewer.document.conn,
            keyOf("set_member_vars_c_1_light_a"),
            "colour"
          )
          moved <- viewer.session.takeSent
          chosen <- viewer.session.state.map(_.innermost.vars)
          _ <- viewer.step(light("light.a", "off"))
          away <- viewer.session.state.map(_.innermost.vars)
          back <- viewer.step(a)
        } yield {
          val page = viewer.document.html
          // Both start on the mode their light is in.
          assertEquals(
            """class="[^"]*fh-track-kelvin""".r.findAllMatchIn(page).size >= 2,
            true,
            clue = page
          )
          assertEquals(chose._1, org.http4s.Status.NoContent, clue = chose)
          // Only light.a's choice moved, and only its head was sent: the
          // slider above the set and light.b declare `control` too.
          assertEquals(
            chosen,
            Map(keyOf("set_member_vars_c_1_light_a") -> "colour")
          )
          val sent = moved.flatMap(_.data).mkString("\n")
          assert(sent.contains("set_member_vars_c_1_light_a_head"), sent)
          assert(!sent.contains("set_member_vars_c_1_light_b"), sent)
          assert(!sent.contains("\"set_member_vars_c_0"), sent)
          assertEquals(away, chosen)
          // Back in the set, light.a shows the control chosen before it left.
          val arrived = back.flatMap(_.data).mkString("\n")
          assert(arrived.contains("set_member_vars_c_1_light_a"), arrived)
          assert(arrived.contains("fh-track-hue"), arrived)
        }
      }
      .timeout(60.seconds)
  }

  test("a link names one member's choice, and each member mirrors its own") {
    TestDashboard
      .fromWorkspace("set-member-vars", entry, List(a, b))
      .use { ts =>
        ts.page(s"?${keyOf("set_member_vars_c_1_light_a").urlParam}=colour")
          .map { page =>
            val heads = """max="360"""".r.findAllMatchIn(page).map(_.start)
            val (memberA, memberB) =
              (
                page.indexOf("""id="set_member_vars_c_1_light_a""""),
                page.indexOf("""id="set_member_vars_c_1_light_b"""")
              )
            assert(0 <= memberA && memberA < memberB, clue = page)
            assertEquals(
              heads.toList.map(i => memberA < i && i < memberB),
              List(true),
              clue = page
            )
            for (
              d <- List(
                "set_member_vars_c_0",
                "set_member_vars_c_1_light_a",
                "set_member_vars_c_1_light_b"
              )
            )
              assert(
                page.contains(s"""data-fh-url:control="['v.$d.control'"""),
                page
              )
          }
      }
      .timeout(60.seconds)
  }

  test("a choice survives the member moving to another clause and back") {
    TestDashboard
      .fromWorkspace("set-member-vars", byClause, List(a, b))
      .use { ts =>
        for {
          viewer <- ts.viewer()
          chose <- write(
            ts,
            viewer.document.conn,
            keyOf("set_member_vars_c_0_light_a"),
            "colour"
          )
          _ <- viewer.session.takeSent
          asCard <- viewer.step(light("light.a", "off"))
          kept <- viewer.session.state.map(_.innermost.vars)
          asSlider <- viewer.step(a)
        } yield {
          assertEquals(chose._1, org.http4s.Status.NoContent, clue = chose)
          // Off, light.a is a card: still in the set, with no `control`.
          val card = asCard.flatMap(_.data).mkString("\n")
          assert(card.contains("set_member_vars_c_0_light_a"), card)
          assert(!card.contains("fh-track-hue"), card)
          assertEquals(
            kept,
            Map(keyOf("set_member_vars_c_0_light_a") -> "colour")
          )
          val back = asSlider.flatMap(_.data).mkString("\n")
          assert(back.contains("set_member_vars_c_0_light_a"), back)
          assert(back.contains("fh-track-hue"), back)
        }
      }
      .timeout(60.seconds)
  }

  test("an If over a member's own variable swaps that member's branch alone") {
    TestDashboard
      .fromWorkspace("set-member-vars", ifInClause, List(a, b))
      .use { ts =>
        for {
          viewer <- ts.viewer()
          wrote <- write(
            ts,
            viewer.document.conn,
            keyOf("set_member_vars_c_0_light_a", "view"),
            "detail"
          )
          frames <- viewer.session.takeSent
        } yield {
          val page = viewer.document.html
          assertEquals("Plain".r.findAllMatchIn(page).size, 2, clue = page)
          assert(!page.contains("Detail"), page)
          assertEquals(wrote._1, org.http4s.Status.NoContent, clue = wrote)
          val sent = frames.flatMap(_.data).mkString("\n")
          assertEquals("Detail".r.findAllMatchIn(sent).size, 1, clue = sent)
          assert(sent.contains("set_member_vars_c_0_light_a"), sent)
          assert(!sent.contains("set_member_vars_c_0_light_b"), sent)
        }
      }
      .timeout(60.seconds)
  }

  test("two slider clauses each show their own heads, and a write swaps one") {
    TestDashboard
      .fromWorkspace(
        "set-member-vars",
        twoSliders,
        List(light("light.a", "off"))
      )
      .use { ts =>
        for {
          viewer <- ts.viewer()
          wrote <- write(
            ts,
            viewer.document.conn,
            keyOf("set_member_vars_c_0_light_a"),
            "colour"
          )
          swapped <- viewer.session.takeSent
          lit <- viewer.step(a)
        } yield {
          val page = viewer.document.html
          assert(page.contains("Dark") && !page.contains("Lit"), page)
          assertEquals(wrote._1, org.http4s.Status.NoContent, clue = wrote)
          // The dark clause's colour head, never the lit clause's.
          val sent = swapped.flatMap(_.data).mkString("\n")
          assert(sent.contains("fh-track-hue"), sent)
          assert(sent.contains("Dark") && !sent.contains("Lit"), sent)
          // Switched on, the lit clause shows the choice made while dark.
          val back = lit.flatMap(_.data).mkString("\n")
          assert(back.contains("Lit") && !back.contains("Dark"), back)
          assert(back.contains("fh-track-hue"), back)
        }
      }
      .timeout(60.seconds)
  }
}
