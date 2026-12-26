package fh.view.runtime

import fh.view.runtime.decide.SourceLog
import fh.view.runtime.homeassistant.{EntityState, StateStore, StoreState}
import fh.view.runtime.render.{Patches, RenderCache, Renderer}
import fh.view.runtime.session.Reached
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.fetch.FetchSnapshot

import fh.view.model.{
  Dashboard,
  LayoutNode,
  Op,
  Part,
  SortTerm,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.testkit.TestIds.setId
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json

/** [[Patches.resume]]: where a resuming client's members get their position
  * back. The ordering argument (ADR 0011) is the whole of the correctness, so
  * these test which anchor each insert names, for the member keys the set's
  * owner logged between the page's number and now ([[MemberGraph.steps]]).
  */
class ResumePatchesSuite extends munit.FunSuite {

  // One set at the root, ordered by `rank`, so members are
  // `c_<sanitized entity>`.
  private val renderer = TestRenderer(
    Dashboard(
      cards =
        Sets.cards ++ Map("dot" -> TestCard("<span>{{state}} {{x}}</span>")),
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
                      "state" -> TemplateSlot(ValueExpr(Value.Entity(None))),
                      "x" -> TemplateSlot(
                        ValueExpr(Value.Entity(None, Part.Attr("x")))
                      )
                    )
                  )
                )
              )
            )
          )
        }.toMap,
        orderBy = List(SortTerm(Conds.prop("attr:rank")))
      )
    )
  )

  private val all = List("light.a", "light.b", "light.c", "light.d")

  // Ranked in candidate order unless told otherwise.
  private def on(id: String, rank: Int = -1, x: Boolean = false) =
    EntityState(
      id,
      "on",
      Map("rank" -> Json.fromInt(if (rank < 0) all.indexOf(id) else rank)) ++
        (if (x) Map("x" -> Json.True) else Map.empty)
    )

  private def off(id: String) = EntityState(id, "off", Map.empty)

  private val states = all.map(id => id -> on(id)).toMap

  private def cid(entity: String) =
    renderer.members.memberIdOf(setId("c"), entity)

  /** What a page rendered at the first of `versions` is owed at the last: each
    * after the first a frame of the store, logging what it moved
    * ([[StateStore.moved]]), and stepped as production steps it.
    */
  private def resume(
      versions: List[Map[String, EntityState]],
      by: Renderer = renderer,
      lost: Boolean = false
  ): List[String] = {
    val first = by.shared(StoreState(versions.head, 1L, SourceLog.empty))
    val at = versions.tail.foldLeft(first) { (prev, now) =>
      val keys = now.values.toList.flatMap(st =>
        StateStore.moved(by.watched, prev.states.get(st.entityId), st, None)
      )
      by.advance(
        prev,
        loggedFrame(Nil, StoreState(now, prev.version + 1, prev.log), keys)
      )
    }
    // As the session's pull reads them ([[SessionSteps.changed]]).
    val keys = (at.log.since(2L) ++ at.derived.since(2L)).toList
    // A fresh cache per call, so no test depends on what another rendered.
    RenderCache.create
      .flatMap(
        Patches
          .resume(
            by,
            _,
            keys,
            at,
            noDecisionFetches,
            _ => IO.pure(FetchSnapshot.empty),
            viewerOf(Map.empty),
            Reached(1L, 0L),
            lost
          )
      )
      .unsafeRunSync()
      .frames
      .map(_.render)
  }

  private def without(ids: String*) =
    states ++ ids.map(id => id -> off(id))

  test("an arrival is placed, anchored on the next member") {
    val out = resume(List(without("light.b"), states))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(0).contains("selector #" + cid("light.c")), clue = out)
    assert(out(0).contains("mode before"), clue = out)
  }

  test("a reorder leaves and places the member outside the longest run") {
    // The leave first, so the place is idempotent in any client DOM.
    val out = resume(
      List(states.updated("light.b", on("light.b", rank = 0)), states)
        .map(_.updated("light.a", on("light.a", rank = 1)))
    )
    assertEquals(out.size, 2, clue = out)
    assert(out(0).contains("mode remove"), clue = out(0))
    assert(out(0).contains("selector #" + cid("light.b")), clue = out(0))
    assert(out(1).contains("selector #" + cid("light.c")), clue = out(1))
    assert(out(1).contains("mode before"), clue = out(1))
  }

  test("the last member appends into the group root instead") {
    // Nothing sorts after light.d, so no anchor.
    val out = resume(List(without("light.d"), states))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode append"), clue = out)
    assert(out(0).contains("selector #c"), clue = out)
  }

  test("placements go back to front so every anchor exists") {
    // Front to back would anchor b on c before c exists; this places c on d,
    // then b on the just-placed c.
    val out = resume(List(without("light.b", "light.c"), states))
    assertEquals(out.size, 2, clue = out)
    assert(out(0).contains(s"""id="${cid("light.c")}""""), clue = out)
    assert(out(0).contains("selector #" + cid("light.d")), clue = out)
    assert(out(1).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(1).contains("selector #" + cid("light.c")), clue = out)
  }

  test("morphs precede placements") {
    val out = resume(
      List(
        without("light.b"),
        states.updated("light.a", on("light.a", x = true))
      )
    )
    assertEquals(out.size, 2, clue = out)
    // Rendered now, from the current snapshot.
    assert(out(0).contains(s"""id="${cid("light.a")}""""), clue = out)
    assert(out(1).contains("mode before"), clue = out)
  }

  test("a tick on an arriving member rides its placement") {
    // One insert, not a morph and an insert; its content is rendered fresh.
    val out = resume(
      List(
        without("light.b"),
        states.updated("light.b", on("light.b", x = true))
      )
    )
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode before"), clue = out)
  }

  test("after a lost send a host is filled with what it shows now") {
    val gone = List(states, without("light.b"))
    assertEquals(resume(gone).map(_.contains("mode remove")), List(true))
    val out = resume(gone, lost = true)
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode inner"), clue = out)
    assert(!out(0).contains(s"""id="${cid("light.b")}""""), clue = out)
    assert(out(0).contains(s"""id="${cid("light.a")}""""), clue = out)
  }

  /** One member of two clauses, which mint the same ids: `light.a` on is the
    * first, reading sensor.x, off the second, reading sensor.y.
    */
  private object TwoClauses {
    val r: Renderer = TestRenderer(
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
    val offStates: Map[String, EntityState] =
      List("light.a", "sensor.x", "sensor.y")
        .map(id => id -> EntityState(id, "off", Map.empty))
        .toMap
  }

  test("a change in one clause sends nothing to a viewer shown the other") {
    import TwoClauses.*
    def sent(id: String) =
      resume(
        List(
          offStates,
          offStates.updated(id, EntityState(id, "on", Map.empty))
        ),
        r
      )
    assertEquals(sent("sensor.x"), Nil)
    // The control: the same change in the clause shown is sent.
    assertEquals(sent("sensor.y").size, 1, clue = sent("sensor.y"))
  }

  test("a departed member is a removal, not a group repaint") {
    val out = resume(List(states, without("light.b")))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode remove"), clue = out)
    assert(out(0).contains("selector #" + cid("light.b")), clue = out)
  }

  test("a key that arrived and left again between pulls is not inserted") {
    // Nor left: the page never held it, so a remove would find nothing.
    val out = resume(
      List(without("light.b"), states, without("light.b"))
    )
    assertEquals(out, Nil)
  }

  test("a set more than half of whose shown members changed is filled") {
    // A fill carries what is under its host and does not cover itself; its
    // members are not morphed.
    val out = resume(List(without(all*), states))
    assertEquals(out.size, 1, clue = out)
    assert(out(0).contains("mode inner"), clue = out)
    assert(out(0).contains("selector #c"), clue = out)
  }

  test("keys nothing reads owe nothing") {
    assertEquals(resume(List(states, states)), Nil)
  }
}
