package fh.view.runtime

import fh.view.runtime.decide.{Shared, VarKey, Viewing}
import fh.view.runtime.homeassistant.EntityState
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.runtime.RendererTestOps.*

import fh.view.model.{
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  Op,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.fetch.FetchSnapshot
import fh.view.testkit.{FixtureEntity, PklFixture}
import fh.view.testkit.DashboardBuilders.st
import fh.view.testkit.TestIds.given
import io.circe.Json
import org.http4s.Status

/** A set member's children are nodes of their own (#556): ids the static walk
  * would give them, patched as leaves, showing a viewer's choice.
  */
class MemberNodesSuite extends ServerHarness {

  private val cards = Sets.cards ++ Map(
    "tile" -> TestCard("<b>{{state}}</b>"),
    "col" -> TestCard(
      """<div>{{{children}}}</div>""",
      regions = Set("children")
    )
  )

  private def tile(id: String) = LayoutNode.Component(
    "tile",
    Slots.values(
      Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal(id)),
        "state" -> TemplateSlot(ValueExpr(Value.Entity(Some(id))))
      )
    )
  )

  private def col(children: LayoutNode*) =
    LayoutNode.Component("col", slots = Slots.kids(children*))

  private val whileOn: ValueExpr =
    Conds.cmp("state", Op.Eq, Json.fromString("on"))

  private val lights =
    List("light.c", "light.a", "light.b", "light.d", "light.e")

  // Each light a column of itself and a shared sensor: a member holding nodes.
  private val columns = Dashboard(
    cards = cards,
    card = Sets.node(
      candidates = lights,
      members = lights.map { id =>
        id -> Sets.Member(
          List(
            Sets.Clause(Some(whileOn), col(tile(id), tile("sensor.t")))
          )
        )
      }.toMap
    )
  )

  private val allOn =
    lights.map(id => id -> on(id)).toMap + ("sensor.t" -> st("sensor.t", "21"))

  private def viewing(dash: Dashboard, states: Map[String, EntityState])(
      f: TestServer.Viewer => cats.effect.IO[Unit]
  ) = live(dash, states)(_.viewer().flatMap(f))

  private def step(v: TestServer.Viewer, next: EntityState) =
    v.change(next).map(elementPatches)

  test("every element a member paints is a node the renderer can find") {
    val r = TestRenderer(columns)
    val html = r.renderBody(allOn)
    val painted =
      """id="([^"]+)"""".r.findAllMatchIn(html).map(_.group(1)).toList
    val leaves = painted.filter(id =>
      r.renderIndependently(
        id,
        Shared.of(allOn),
        Viewing(FetchSnapshot.empty)
      ).isDefined
    )
    // Two leaves per member, each renderable on its own.
    assertEquals(leaves.size, 2 * lights.size, clue = painted)
    painted.foreach { id =>
      val known = leaves.contains(id) ||
        r.members.setContainer(NodeId.derived(id)).isDefined ||
        r.index.ixsOf(NodeId.derived(id)).exists(r.index.parent(_).nonEmpty)
      assert(known, clue = s"'$id' is painted but nothing knows it: $html")
    }
  }

  test("a tick patches the child that binds it, never the member") {
    viewing(columns, allOn) { v =>
      for {
        _ <- step(v, off("light.e"))
        patches <- step(v, st("sensor.t", "22"))
      } yield {
        val sent = patches.mkString("\n")
        // Each present member's sensor tile, batched into one event.
        assertEquals(
          """id="(c_light_[a-z][^"]*)"""".r
            .findAllMatchIn(sent)
            .map(_.group(1))
            .toList
            .sorted,
          List("c_light_a_1", "c_light_b_1", "c_light_c_1", "c_light_d_1"),
          clue = sent
        )
        assert(!sent.contains("<b>on</b>"), clue = sent)
      }
    }
  }

  test("a member holding nodes arrives with its children's ids") {
    viewing(columns, allOn) { v =>
      for {
        _ <- step(v, off("light.e"))
        _ <- step(v, off("light.a"))
        patches <- step(v, on("light.a"))
      } yield {
        assertEquals(patches.size, 1, clue = patches)
        val p = patches.last
        assert(p.contains("mode before"), clue = p)
        List("c_light_a", "c_light_a_0", "c_light_a_1").foreach(id =>
          assert(p.contains(s"""id="$id""""), clue = p)
        )
      }
    }
  }

  test("a clause switch to a member holding nodes places it again") {
    // Off a tile, on a column: the column has no one element to morph.
    val switching = Dashboard(
      cards = cards,
      card = Sets.node(
        candidates = lights,
        members = lights.map { id =>
          id -> Sets.Member(
            List(
              Sets.Clause(
                Some(whileOn),
                col(tile(id), tile("sensor.t"))
              ),
              Sets.Clause(None, tile(id))
            )
          )
        }.toMap
      )
    )
    viewing(switching, allOn) { v =>
      for {
        _ <- step(v, off("light.e"))
        _ <- step(v, off("light.a"))
        patches <- step(v, on("light.a"))
      } yield {
        assert(patches.exists(_.contains("mode remove")), clue = patches)
        val inserted = patches.find(_.contains("mode before"))
        assert(
          inserted.exists(_.contains("""id="c_light_a_1"""")),
          clue = patches
        )
      }
    }
  }

  private val twoLights =
    List(FixtureEntity("light.a", "on"), FixtureEntity("light.b", "on"))

  // Each member is a group of panels chosen by `tab`, declared above the set.
  private def memberPanel(choice: String) = PklFixture.snippet(
    s"""local v = c.variable("tab")
       |card = (c.column) {
       |  vars { v.defaultingTo("0") }
       |  children {
       |    q.from(List(dump.entities.light_a, dump.entities.light_b))
       |      .render((e) ->
       |        let (n = if (e.entity_id == "light.a") "A" else "B")
       |        groupMod.group("div", "", $choice))
       |      .build()
       |    c.button("Second", v.choose("1"))
       |  }
       |}
       |""".stripMargin,
    twoLights*
  )

  private val tabbed = memberPanel(
    """nodeMod.match(v.value, new Mapping {
      |  ["0"] = t.label("\(n) first")
      |  ["1"] = t.label("\(n) second")
      |})""".stripMargin
  )

  private val twoOn =
    Map("light.a" -> on("light.a"), "light.b" -> on("light.b"))

  test("a choice inside a member shows this viewer's member") {
    assertEquals(tabbed.validate(), Nil)
    val r = TestRenderer(tabbed)
    // Each member's pick reads its own scope's value.
    val html = r.renderBody(
      twoOn,
      vars = Map(
        NodeId.derived("c_0_light_a_k0") -> Map("tab" -> "1"),
        NodeId.derived("c_0_light_b_k0") -> Map("tab" -> "0")
      )
    )
    assert(html.contains("A second") && !html.contains("A first"), clue = html)
    assert(html.contains("B first") && !html.contains("B second"), clue = html)
    // The member's root hosts its panel.
    assert(html.contains("""id="c_0_light_a""""), clue = html)
  }

  test("a write swaps each member's panel, not the member") {
    live(tabbed, twoOn) { ts =>
      for {
        v <- ts.viewer()
        wrote <- ts.choose(
          v.document.conn,
          VarKey(NodeId.derived("c"), "tab"),
          Some("1")
        )
        frames <- v.session.takeSent
      } yield {
        assertEquals(wrote._1, Status.NoContent, clue = wrote)
        val sent = frames.flatMap(_.data).mkString("\n")
        assert(
          sent.contains("A second") && sent.contains("B second"),
          clue = sent
        )
        assert(sent.contains("selector #c_0_light_a"), clue = sent)
        // The member itself is never re-sent: the case goes inside it.
        assert(!sent.contains("""id="c_0_light_a""""), clue = sent)
      }
    }
  }

  test("a branch chosen by live state inside a clause builds") {
    val flipping = PklFixture.snippet(
      """card = (c.column) {
        |  children {
        |    q.from(List(dump.entities.light_a, dump.entities.light_b))
        |      .render((e) ->
        |        groupMod.group("div", "",
        |          nodeMod.iff(q.entity(dump.entities.light_a).stateIs("on")).then(t.label("A first"))))
        |      .build()
        |  }
        |}
        |""".stripMargin,
      twoLights*
    )
    assertEquals(flipping.validate(), Nil)
  }

  test(
    "a member holding nodes that leaves and returns in one pull is placed once, as it is now"
  ) {
    // Its key says only that it moved, so its current place is sent: the
    // others are morphed, and nothing in it is sent beside its place.
    live(columns, allOn) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("light.a", "off"))
        _ <- ts.record(FixtureEntity("light.a", "on"))
        _ <- ts.record(FixtureEntity("sensor.t", "22"))
        patches <- v.pull.map(elementPatches)
      } yield {
        val sent = patches.mkString("\n")
        assert(!sent.contains("mode inner"), clue = patches)
        val List(morphs, leave, place) = patches: @unchecked
        assert(morphs.contains("22"), clue = patches)
        assert(!morphs.contains("""id="c_light_a"""), clue = patches)
        assert(leave.contains("mode remove"), clue = patches)
        assert(leave.contains("selector #c_light_a"), clue = patches)
        assert(place.contains("mode before"), clue = patches)
        assert(place.contains("selector #c_light_b"), clue = patches)
        assert(place.contains("22"), clue = patches)
      }
    }
  }

  test(
    "a leaf member that leaves and returns in one pull is placed, not morphed"
  ) {
    val notOff = Conds.cmp("state", Op.Ne, Json.fromString("off"))
    val leaves = Dashboard(
      cards = cards,
      card = Sets.node(
        candidates = lights,
        members = lights.map { id =>
          id -> Sets.Member(List(Sets.Clause(Some(notOff), tile(id))))
        }.toMap
      )
    )
    live(leaves, allOn) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("light.a", "off"))
        _ <- ts.record(FixtureEntity("light.a", "idle"))
        patches <- v.pull.map(elementPatches)
      } yield {
        assertEquals(patches.size, 2, clue = patches)
        assert(patches.head.contains("mode remove"), clue = patches)
        assert(patches.head.contains("selector #c_light_a"), clue = patches)
        assert(patches.last.contains("mode before"), clue = patches)
        assert(patches.last.contains("""id="c_light_a""""), clue = patches)
        assert(patches.last.contains("idle"), clue = patches)
      }
    }
  }
}
