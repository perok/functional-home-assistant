package fh.view.runtime

import fh.view.runtime.decide.{Changes, Member, MemberGraph, Shared, SourceKey}
import fh.view.runtime.homeassistant.{EntityState, StateChange}
import fh.view.runtime.render.Renderer
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.Conds

import fh.view.model.{
  CardDef,
  Dashboard,
  IdKind,
  Ix,
  SortTerm,
  LayoutNode,
  NodeId,
  Op,
  Ready,
  SetId,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.testkit.DashboardBuilders.{col, lit, st}
import fh.view.testkit.{PklFixture, TestCard}
import io.circe.Json

/** Presence and order, with no server: which candidates render, in what order,
  * and what one frame did, as a pure function of (candidates, state).
  * `SetMembershipSuite` covers the resulting patches.
  */
class MemberGraphSuite extends munit.FunSuite {

  private val gid: SetId = SetId.of(NodeId.derived("c"), Sets.fill())

  private def card(e: String, kind: String): LayoutNode.Component =
    LayoutNode.Component(kind, Slots.values(Map("entity_id" -> lit(e))))

  private def clause(
      e: String,
      when: Option[ValueExpr] = None,
      as: String = "entity"
  ): Sets.Clause = Sets.Clause(when, card(e, as))

  private def isOn(e: String): ValueExpr =
    Conds.cmp("state", Op.Eq, Json.fromString("on"), Some(e))

  private def set(
      candidates: List[String],
      clauses: String => List[Sets.Clause] = e => List(clause(e)),
      orderBy: List[SortTerm] = Nil,
      limit: Option[Int] = None
  ): LayoutNode.Component =
    Sets.node(
      candidates = candidates,
      members = candidates.map(e => e -> Sets.Member(clauses(e))).toMap,
      orderBy = orderBy,
      limit = limit
    )

  private val cards: Map[String, CardDef] = Sets.cards ++
    List("entity", "slider", "pill").map(_ -> TestCard("{{entity_id}}")) ++
    Map(
      "tile" -> TestCard("{{{children}}}", regions = Set(Sets.SlotName)),
      "col" -> TestCard("{{{children}}}", regions = Set(Sets.SlotName))
    )

  private lazy val tabs = PklFixture.shape(
    """card = (c.tabs) { tabs { ["A"] { t.hole("a") } ["B"] { t.hole("b") } } }"""
  )

  /** A real compiled dashboard holding `s` on the page, or in the case
    * [[caseSpelling]] of a tab bar, which shows the other one.
    */
  private def rendererOf(
      s: LayoutNode.Component,
      inCase: Boolean = false
  ): Renderer =
    TestRenderer(
      if (inCase)
        Dashboard(
          cards = cards ++ tabs.cards,
          card = tabs.fill("a" -> col(), "b" -> s)
        )
      else Dashboard(cards = cards, card = s)
    )

  private def graphOf(s: LayoutNode.Component): MemberGraph =
    rendererOf(s).members

  private val caseSpelling = "c_panel_0_1"

  /** The set in [[caseSpelling]]: the first in the tree. */
  private def caseSet(r: Renderer): SetId =
    SetId.of(
      r.index.all
        .find(ix => r.index.node(ix).set.isDefined)
        .map(r.index.id)
        .get,
      Sets.fill()
    )

  private object compile:
    def node(n: LayoutNode): Ready.Node = Conds.compiledAlone(n)

  extension (r: Renderer)
    // Every graph here but the tab case's has the page as its one container.
    private def affectedSets(changes: List[StateChange]): List[SetId] =
      r.affectedSetsWithin(changes, _ => true)

  private def snapshot(states: EntityState*): Map[String, EntityState] =
    states.map(s => s.entityId -> s).toMap

  private def prop(name: String, dir: SortTerm.Dir = SortTerm.Dir.Asc) =
    SortTerm(Conds.prop(name), dir)

  test("an unguarded clause is present whatever the state says") {
    val g = graphOf(set(List("light.a", "light.b")))
    assertEquals(
      g.memberEntities(
        gid,
        Shared.of(snapshot(st("light.a", "off"), st("light.b", "unavailable")))
      ),
      List("light.a", "light.b")
    )
  }

  test("falling off the end of the clauses means NOT RENDERED") {
    val g = graphOf(
      set(
        List("light.a", "light.b"),
        e => List(clause(e, Some(isOn(e))))
      )
    )
    assertEquals(
      g.memberEntities(
        gid,
        Shared.of(snapshot(st("light.a", "on"), st("light.b", "off")))
      ),
      List("light.a")
    )
  }

  test("a guard may name a DIFFERENT entity than the member") {
    val g = graphOf(
      set(
        List("light.a"),
        e => List(clause(e, Some(isOn("binary_sensor.hall"))))
      )
    )
    val shown = snapshot(st("light.a", "off"), st("binary_sensor.hall", "on"))
    val hidden = snapshot(st("light.a", "on"), st("binary_sensor.hall", "off"))
    assertEquals(g.memberEntities(gid, Shared.of(shown)), List("light.a"))
    assertEquals(g.memberEntities(gid, Shared.of(hidden)), Nil)
  }

  test("a candidate HA does not know is no member, guarded or not") {
    // As `.present()`: a guard on another entity holding does not bring it in.
    val guarded = graphOf(
      set(List("light.ghost"), e => List(clause(e, Some(isOn("sensor.hall")))))
    )
    val unguarded = graphOf(set(List("light.ghost"), e => List(clause(e))))
    val hall = st("sensor.hall", "on")
    for (g <- List(guarded, unguarded)) {
      assertEquals(g.memberEntities(gid, Shared.of(snapshot(hall))), Nil)
      assertEquals(
        g.memberEntities(
          gid,
          Shared.of(snapshot(hall, st("light.ghost", "off")))
        ),
        List("light.ghost")
      )
    }
  }

  test("the FIRST matching clause decides which node a member is") {
    val g = graphOf(
      set(
        List("light.a"),
        e =>
          List(clause(e, Some(isOn(e)), as = "slider"), clause(e, as = "pill"))
      )
    )
    def cardOf(s: Map[String, EntityState]) =
      g.membersOf(gid, Shared.of(s)).map(_.node.card).toList
    assertEquals(cardOf(snapshot(st("light.a", "on"))), List("slider"))
    assertEquals(cardOf(snapshot(st("light.a", "off"))), List("pill"))
  }

  test("with no orderBy the AUTHORED candidate order is the order") {
    val g = graphOf(set(List("light.z", "light.a")))
    assertEquals(
      g.memberEntities(
        gid,
        Shared.of(snapshot(st("light.z", "on"), st("light.a", "on")))
      ),
      List("light.z", "light.a")
    )
  }

  test("a numeric property sorts numerically, not lexicographically") {
    val g = graphOf(
      set(List("light.a", "light.b"), orderBy = List(prop("attr:brightness")))
    )
    val states = snapshot(
      st("light.a", "on", "brightness" -> Json.fromInt(10)),
      st("light.b", "on", "brightness" -> Json.fromInt(2))
    )
    assertEquals(
      g.memberEntities(gid, Shared.of(states)),
      List("light.b", "light.a")
    )
  }

  test("desc reverses it") {
    val g =
      graphOf(
        set(
          List("light.a", "light.b"),
          orderBy = List(prop("attr:brightness", SortTerm.Dir.Desc))
        )
      )
    val states = snapshot(
      st("light.a", "on", "brightness" -> Json.fromInt(10)),
      st("light.b", "on", "brightness" -> Json.fromInt(2))
    )
    assertEquals(
      g.memberEntities(gid, Shared.of(states)),
      List("light.a", "light.b")
    )
  }

  test("a Holds key puts the TRUE ones first under asc") {
    val g = graphOf(
      set(
        List("light.a", "light.b"),
        orderBy = List(
          SortTerm(isOn("light.b"), SortTerm.Dir.Asc)
        )
      )
    )
    val states = snapshot(st("light.a", "on"), st("light.b", "on"))
    assertEquals(
      g.memberEntities(gid, Shared.of(states)),
      List("light.a", "light.b")
    )
  }

  test("equal sort keys keep the authored order — the tiebreak is mandatory") {
    // Without a stable sort a live-ordered set reshuffles its ties every tick.
    val g = graphOf(
      set(List("light.z", "light.a", "light.m"), orderBy = List(prop("state")))
    )
    val states =
      snapshot(st("light.z", "on"), st("light.a", "on"), st("light.m", "on"))
    assertEquals(
      g.memberEntities(gid, Shared.of(states)),
      List("light.z", "light.a", "light.m")
    )
  }

  test("limit cuts AFTER ordering, and only the present members") {
    val g = graphOf(
      set(
        List("light.a", "light.b", "light.c"),
        e => List(clause(e, Some(isOn(e)))),
        orderBy = List(prop("attr:brightness")),
        limit = Some(2)
      )
    )
    val states = snapshot(
      st("light.a", "on", "brightness" -> Json.fromInt(30)),
      st("light.b", "off", "brightness" -> Json.fromInt(1)),
      st("light.c", "on", "brightness" -> Json.fromInt(20))
    )
    assertEquals(
      g.memberEntities(gid, Shared.of(states)),
      List("light.c", "light.a")
    )
  }

  /** `gid`'s keys before and after one change of `e`, the before made by a
    * reader and the after by the dashboard's step ([[MemberGraph.derive]]).
    */
  private def stepped(
      g: MemberGraph,
      before: Map[String, EntityState],
      after: Map[String, EntityState],
      e: String
  ): (List[Ix], List[Ix]) = {
    val (prev, next) = (Shared.of(before), Shared.of(after))
    val was = g.membersOf(gid, prev).map(_.node.ix).toList
    g.derive(
      Shared.Dirty(sets = Shared.Numbers.of(List(g.setNumber(gid)))),
      List(SourceKey.Entity(e)),
      prev,
      next,
      new Changes(next.version)
    )
    (was, g.membersOf(gid, next).map(_.node.ix).toList)
  }

  test("an arrival lands where a full materialisation would have put it") {
    val g = graphOf(
      set(
        List("light.a", "light.b", "light.c"),
        e => List(clause(e, Some(isOn(e))))
      )
    )
    val before =
      snapshot(st("light.a", "on"), st("light.b", "off"), st("light.c", "on"))
    val after =
      snapshot(st("light.a", "on"), st("light.b", "on"), st("light.c", "on"))
    val (was, now) = stepped(g, before, after, "light.b")
    assertNotEquals(now, was)
    assertEquals(now, g.membersOf(gid, Shared.of(after)).map(_.node.ix).toList)
    assertEquals(
      g.membersOf(gid, Shared.of(after)).map(_.entity).toList,
      List("light.a", "light.b", "light.c")
    )
  }

  test("a clause switch moves the set's keys, though the member stays") {
    // The arriving card may bind nothing live, so the key (the clause's root)
    // is the handle.
    val g = graphOf(
      set(
        List("light.a"),
        e =>
          List(clause(e, Some(isOn(e)), as = "slider"), clause(e, as = "pill"))
      )
    )
    val (was, now) = stepped(
      g,
      snapshot(st("light.a", "on")),
      snapshot(st("light.a", "off")),
      "light.a"
    )
    assertNotEquals(now, was)
  }

  test(
    "a switch between clauses with equal nodes moves the keys, limit or not"
  ) {
    // Hoisting lifts a slider's heads out of its node, so two slider clauses
    // can leave equal nodes over different surfaces: only the clause differs.
    val equalClauses = (e: String) =>
      List(clause(e, Some(isOn(e)), as = "slider"), clause(e, as = "slider"))
    val before = snapshot(st("light.a", "on"))
    val after = snapshot(st("light.a", "off"))
    List(None, Some(5)).foreach { limit =>
      val g = graphOf(set(List("light.a"), equalClauses, limit = limit))
      val (was, now) = stepped(g, before, after, "light.a")
      assertNotEquals(now, was, clue = s"limit $limit")
    }
  }

  test("a frame that only TICKS a member moves no membership") {
    val g = graphOf(set(List("light.a")))
    val (was, now) = stepped(
      g,
      snapshot(st("light.a", "on", "brightness" -> Json.fromInt(1))),
      snapshot(st("light.a", "on", "brightness" -> Json.fromInt(2))),
      "light.a"
    )
    assertEquals(now, was)
  }

  test("affectedSets wakes a set for a GUARD's entity, not only a candidate") {
    val r = rendererOf(
      set(
        List("light.a"),
        e => List(clause(e, Some(isOn("binary_sensor.hall"))))
      )
    )
    val s = snapshot(st("light.a", "on"), st("binary_sensor.hall", "on"))
    def touched(e: String) =
      r.affectedSets(List(StateChange.Moved(e, None, s(e))))
    assertEquals(touched("binary_sensor.hall"), List(gid))
    assertEquals(touched("light.a"), List(gid))
    assertEquals(
      r.affectedSets(
        List(StateChange.Moved("sensor.z", None, st("sensor.z", "1")))
      ),
      Nil
    )
  }

  test("affectedSets is scoped to the container the set lives in") {
    val r = rendererOf(set(List("light.a")), inCase = true)
    val caseGid = caseSet(r)
    val inCase = r.picks.containersSpelled(caseSpelling).toSet
    val ch = List(StateChange.Moved("light.a", None, st("light.a", "on")))
    assertEquals(
      r.affectedSetsWithin(ch, _ == r.picks.pageRoot),
      Nil
    )
    assertEquals(r.affectedSetsWithin(ch, inCase), List(caseGid))
  }

  test("a member id is derived from its KEY, sanitized") {
    assertEquals(
      g0.memberIdOf(gid, "light.kitchen_1"): String,
      "c_light_kitchen_1"
    )
  }

  /** `sanitize` is this regex, hand-rolled only because `String.replaceAll`
    * recompiles per call, once per member per paint. So the regex is the
    * specification.
    */
  test("sanitize is exactly the character class it replaced") {
    val Regex = "[^A-Za-z0-9_]"
    val alphabet =
      ('a' to 'e') ++ ('A' to 'B') ++ ('0' to '2') ++
        List('_', '.', '-', ' ', ':', '/', '@', '+', 'é', '☃', ' ')
    // The regex matches a surrogate pair as one character, one `_`, which a
    // per-`char` loop gets wrong; a lone surrogate is one character.
    val astral = List("😀", "a😀b", "😀😀", "\uD83D", "\uDE00", "a\uD83Db")
    val corpus =
      List("", "_", "light.kitchen", "  ", "...", "ÆØÅ", "a" * 40) ++
        astral ++
        alphabet.map(_.toString) ++
        alphabet.combinations(2).map(_.mkString).toList ++
        alphabet.map(c => s"light.$c$c" + "_1")
    corpus.foreach(s =>
      assertEquals(
        LayoutNode.sanitize(s),
        s.replaceAll(Regex, "_"),
        s"sanitize diverged on [$s]"
      )
    )
  }

  private val g0 = graphOf(set(List("light.kitchen_1")))

  test("a set nested in a member is enumerated, and inherits its tile's tree") {
    // A nested set in a case must not reach a viewer the case is not shown.
    val inner = set(List("light.b"))
    val outer = Sets.node(
      candidates = List("light.a"),
      members = Map(
        "light.a" -> Sets.Member(
          List(
            Sets.Clause(
              None,
              LayoutNode.Component("tile", Slots.kids(inner))
            )
          )
        )
      )
    )
    val r = rendererOf(outer, inCase = true)
    val g = r.members
    val innerId = SetId.of(
      LayoutNode.innerSetId(
        g.memberIdOf(caseSet(r), "light.a"),
        0,
        List(LayoutNode.Step(LayoutNode.DefaultRegion, 0))
      ),
      Sets.of(inner).get
    )
    assert(
      g.setContainer(innerId).isDefined,
      s"$innerId should be a set container"
    )

    val ch = List(StateChange.Moved("light.b", None, st("light.b", "on")))
    val inCase = r.picks.containersSpelled(caseSpelling).toSet
    // The owner, light.a, present: a member with no guard is.
    val owned = Shared.of(Map("light.a" -> st("light.a", "on")))
    assertEquals(r.affectedSetsWithin(ch, inCase, owned), List(innerId))
    assertEquals(r.affectedSetsWithin(ch, _ == r.picks.pageRoot, owned), Nil)
  }

  test(
    "a member's entities are its own AND its children's, but stop at a nested set"
  ) {
    val nested = LayoutNode.Component(
      "tile",
      Slots.values(
        Map(
          "entity_id" -> lit("light.a"),
          // This is what makes the tile itself track light.a.
          "state" -> TemplateSlot(ValueExpr(Value.Entity(Some("light.a"))))
        )
      ) ++ Slots.kids(
        LayoutNode.Component(
          "row",
          Slots.values(
            Map(
              "x" -> TemplateSlot(ValueExpr(Value.Entity(Some("sensor.k"))))
            )
          )
        ),
        set(List("light.deep"))
      )
    )
    // Descending into a nested set would wake the tile on every bulb inside it.
    assertEquals(
      Member.entitiesOf(compile.node(nested)).sorted,
      List("light.a", "sensor.k")
    )
  }

  private val onItself: ValueExpr =
    Conds.cmp("state", Op.Eq, Json.fromString("on"), None)

  test("equal guards on the member decide each member apart") {
    val s = set(
      List("light.a", "light.b", "light.c"),
      e => List(clause(e, Some(onItself)))
    )
    assertEquals(
      graphOf(s).memberEntities(
        gid,
        Shared.of(
          snapshot(
            st("light.a", "on"),
            st("light.b", "off"),
            st("light.c", "on")
          )
        )
      ),
      List("light.a", "light.c")
    )
  }

  test(
    "a guard naming no member decides those sharing it alike, and no other"
  ) {
    val hall = isOn("binary_sensor.hall")
    val g = graphOf(
      set(
        List("light.a", "light.b", "light.c"),
        e =>
          val guard = if (e == "light.c") isOn(e) else hall
          List(clause(e, Some(guard), as = "slider"), clause(e, as = "pill"))
      )
    )
    def cards(hallState: String, c: String) =
      g.membersOf(
        gid,
        Shared.of(
          snapshot(
            st("binary_sensor.hall", hallState),
            st("light.a", "off"),
            st("light.b", "off"),
            st("light.c", c)
          )
        )
      ).map(_.node.card)
        .toList
    assertEquals(cards("on", "off"), List("slider", "slider", "pill"))
    assertEquals(cards("off", "on"), List("pill", "pill", "slider"))
  }

  test("an area set decides by what its guards name, shared or not") {
    val disco = isOn("light.disco")
    val s = Sets.node(
      candidates = List("stue", "kjokken", "bad"),
      members = Map(
        "stue" -> Sets.Member(List(clause("stue", Some(disco)))),
        "kjokken" -> Sets.Member(List(clause("kjokken", Some(disco)))),
        "bad" -> Sets.Member(
          List(clause("bad", Some(isOn("fan.bad"))))
        )
      ),
      of = IdKind.Area
    )
    val g = graphOf(s)
    def present(d: String, fan: String) =
      g.memberEntities(
        gid,
        Shared.of(snapshot(st("light.disco", d), st("fan.bad", fan)))
      )
    assertEquals(present("on", "off"), List("stue", "kjokken"))
    assertEquals(present("off", "on"), List("bad"))
  }
}
