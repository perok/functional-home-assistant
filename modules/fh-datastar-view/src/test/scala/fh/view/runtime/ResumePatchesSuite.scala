package fh.view.runtime

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.fetch.FetchSnapshot

import fh.view.model.{
  CardDef,
  Dashboard,
  LayoutNode,
  Op,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.model.{Ix, NodeId}
import fh.view.testkit.TestIds.setId
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json

/** [[Patches.resume]]: where a resuming client's members get their position
  * back. The ordering argument (ADR 0011) is the whole of the correctness, so
  * these test which anchor each insert names, against the list a viewer holds
  * ([[Patches.planHost]]).
  */
class ResumePatchesSuite extends munit.FunSuite {

  // One set at the root, so members are `c_<sanitized entity>`.
  private val renderer = Renderer.create(
    Dashboard(
      cards = Sets.cards ++ Map("dot" -> TestCard("<span>{{state}}</span>")),
      card = Sets.node(
        candidates = List("light.a", "light.b", "light.c", "light.d"),
        members = List("light.a", "light.b", "light.c", "light.d").map { id =>
          id -> Sets.Member(
            List(
              Sets.Clause(
                Some(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
                LayoutNode.Component(
                  "dot",
                  Slots.values(
                    Map(
                      "entity_id" -> TemplateSlot(ValueExpr.literal(id)),
                      "state" -> TemplateSlot(ValueExpr(Value.Entity(None)))
                    )
                  )
                )
              )
            )
          )
        }.toMap
      )
    )
  )

  private def on(id: String) = EntityState(id, "on", Map.empty)

  private val states =
    List("light.a", "light.b", "light.c", "light.d")
      .map(id => id -> on(id))
      .toMap

  private def cid(entity: String) =
    renderer.members.memberIdOf(setId("c"), entity)

  private val host: Ix = renderer.hostIx(setId("c"), Shared.of(states))

  private def key(entity: String): Ix = renderer.index.ixsOf(cid(entity)).head

  /** The set's page as a client holds it: these members, in this order. */
  private def showing(entities: String*): Map[Ix, Held] =
    Map(host -> Held(shows = Some(IArray.from(entities.map(key)))))

  private val all = List("light.a", "light.b", "light.c", "light.d")

  /** What a client holding `holds` is owed for the entities `changed`, some of
    * which it was sent and `lost`.
    */
  private def resume(
      changed: List[String],
      holds: Map[Ix, Held],
      now: Map[String, EntityState] = states,
      by: Renderer = renderer,
      lost: Boolean = false
  ): List[String] =
    // A fresh cache per call, so no test depends on what another rendered.
    RenderCache.create
      .flatMap(
        Patches
          .resume(
            by,
            _,
            changed.map(SourceKey.Entity(_)),
            holds,
            Shared.of(now),
            noDecisionFetches,
            _ => IO.pure(FetchSnapshot.empty),
            viewerOf(Map.empty),
            behindAll,
            lost
          )
      )
      .unsafeRunSync()
      .map(_.patch.toSse.render)

  test("an arrival is placed, anchored on the next member") {
    val out = resume(List("light.b"), showing("light.a", "light.c", "light.d"))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(0).contains("selector #" + cid("light.c")), clue = out)
    assert(out(0).contains("mode before"), clue = out)
  }

  test("a reorder leaves and places the member outside the longest run") {
    // The leave first, so the place is idempotent in any client DOM.
    val out = resume(
      List("light.b"),
      showing("light.b", "light.a", "light.c", "light.d")
    )
    assertEquals(out.size, 2, clue = out)
    assert(out(0).contains("mode remove"), clue = out(0))
    assert(out(0).contains("selector #" + cid("light.b")), clue = out(0))
    assert(out(1).contains("selector #" + cid("light.c")), clue = out(1))
    assert(out(1).contains("mode before"), clue = out(1))
  }

  test("the last member appends into the group root instead") {
    // Nothing sorts after light.d, so no anchor.
    val out = resume(List("light.d"), showing("light.a", "light.b", "light.c"))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode append"), clue = out)
    assert(out(0).contains("selector #c"), clue = out)
  }

  test("placements go back to front so every anchor exists") {
    // Front to back would anchor b on c before c exists; this places c on d,
    // then b on the just-placed c.
    val out = resume(List("light.b", "light.c"), showing("light.a", "light.d"))
    assertEquals(out.size, 2, clue = out)
    assert(out(0).contains(s"""id="${cid("light.c")}""""), clue = out)
    assert(out(0).contains("selector #" + cid("light.d")), clue = out)
    assert(out(1).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(1).contains("selector #" + cid("light.c")), clue = out)
  }

  test("morphs precede placements") {
    val out = resume(
      List("light.a", "light.b"),
      showing("light.a", "light.c", "light.d")
    )
    assertEquals(out.size, 2, clue = out)
    // Rendered now, from the current snapshot.
    assert(out(0).contains(s"""id="${cid("light.a")}""""), clue = out)
    assert(out(1).contains("mode before"), clue = out)
  }

  test("a tick on an arriving member rides its placement") {
    // One insert, not a morph and an insert; its content is rendered fresh.
    val ticked =
      states.updated(
        "light.b",
        EntityState("light.b", "on", Map("x" -> Json.True))
      )
    val out = resume(
      List("light.b"),
      showing("light.a", "light.c", "light.d"),
      ticked
    )
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode before"), clue = out)
  }

  test("after a lost send a host is filled with what it shows now") {
    // The list says what was sent, not what arrived: it already lacks light.b,
    // which the page may still show.
    val gone =
      states.updated("light.b", EntityState("light.b", "off", Map.empty))
    val held = showing("light.a", "light.c", "light.d")
    assertEquals(resume(List("light.b"), held, gone), Nil)
    val out = resume(List("light.b"), held, gone, lost = true)
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode inner"), clue = out)
    assert(!out(0).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(0).contains(s"""id="${cid("light.a")}""""), clue = out)
  }

  /** One member of two clauses, which mint the same ids: `light.a` on is the
    * first, reading sensor.x, off the second, reading sensor.y.
    */
  private object TwoClauses {
    val r: Renderer = Renderer.create(
      Dashboard(
        cards = Sets.cards ++ Map("dot" -> TestCard("<span>{{state}}</span>")),
        card = Sets.node(
          candidates = List("light.a"),
          members = Map(
            "light.a" -> Sets.Member(
              List(
                Sets.Clause(
                  Some(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
                  dot("sensor.x")
                ),
                Sets.Clause(None, dot("sensor.y"))
              )
            )
          )
        )
      )
    )
    private def dot(reads: String) = LayoutNode.Component(
      "dot",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("light.a")),
          "state" -> TemplateSlot(ValueExpr(Value.Entity(Some(reads))))
        )
      )
    )
    val member: NodeId = r.members.memberIdOf(setId("c"), "light.a")
    val offStates: Map[String, EntityState] =
      List("light.a", "sensor.x", "sensor.y")
        .map(id => id -> EntityState(id, "off", Map.empty))
        .toMap
    val shown: Ix = r.nodeAt(member, Shared.of(offStates)).map(_.ix).get
    val holds: Map[Ix, Held] = Map(
      r.hostIx(setId("c"), Shared.of(offStates)) ->
        Held(shows = Some(IArray(shown)))
    )
  }

  test("a change in one clause sends nothing to a viewer shown the other") {
    import TwoClauses.*
    def sent(id: String) = resume(List(id), holds, offStates, r)
    assertEquals(sent("sensor.x"), Nil)
    // The control: the same change in the clause shown is sent.
    assertEquals(sent("sensor.y").size, 1, clue = sent("sensor.y"))
  }

  test("a departed member is a removal, not a group repaint") {
    val gone =
      states.updated("light.b", EntityState("light.b", "off", Map.empty))
    val out = resume(List("light.b"), showing(all*), gone)
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode remove"), clue = out)
    assert(out(0).contains("selector #" + cid("light.b")), clue = out)
  }

  test("a key that arrived and left again between pulls is not inserted") {
    val gone =
      states.updated("light.b", EntityState("light.b", "off", Map.empty))
    val out = resume(
      List("light.b"),
      showing("light.a", "light.c", "light.d"),
      gone
    )
    assertEquals(out, Nil)
  }

  test("a host that arrives whole is filled, and its members are not morphed") {
    // A fill carries what is under its host, and is never suppressed by
    // covering itself.
    val out = resume(List("light.a"), Map.empty)
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode inner"), clue = out)
    assert(out(0).contains("selector #c"), clue = out)
  }

  test("keys nothing reads owe nothing") {
    assertEquals(resume(Nil, showing(all*)), Nil)
  }
}
