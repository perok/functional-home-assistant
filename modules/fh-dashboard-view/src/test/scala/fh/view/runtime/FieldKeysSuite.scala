package fh.view.runtime

import api.homeassistant.ws.domain.EntitiesEvent
import cats.effect.unsafe.implicits.global
import fh.view.runtime.decide.{
  Evaluator,
  Field,
  Out,
  Shared,
  SlotReads,
  SourceKey,
  SourceLog
}
import fh.view.runtime.homeassistant.{
  EntityState,
  Ingest,
  StateStore,
  StoreState,
  Watched
}
import fh.view.runtime.render.Renderer
import fh.view.model.{
  BoundSlot,
  Dashboard,
  EntityRead,
  IdKind,
  LayoutNode,
  NodeId,
  Part,
  Ready,
  Step,
  TemplateSlot,
  Value,
  ValueExpr
}
import fh.view.testkit.{Slots, TestCard}
import io.circe.Json
import io.circe.parser.parse

import scala.collection.immutable.BitSet
import scala.concurrent.duration.*

/** Source keys are fields: what the store logs, how an index answers a key, and
  * that the field reads the build keys are the entity reads it always had
  * (`liveEntities` and its kin), so no reader was dropped.
  */
class FieldKeysSuite extends munit.FunSuite {

  private val cards = Map(
    "leaf" -> TestCard("<b>{{state}}</b>"),
    "col" -> TestCard(
      "{{{children}}}",
      regions = Set(LayoutNode.DefaultRegion)
    )
  )

  private def leaf(read: ValueExpr) = LayoutNode.Component(
    "leaf",
    slots = Slots.values(Map("state" -> TemplateSlot(read)))
  )

  private val light = Some("light.a")
  private val byState = leaf(ValueExpr(Value.Entity(light)))
  private val byAttr =
    leaf(ValueExpr(Value.Entity(light, Part.Attr("brightness"))))
  private val byWhole = leaf(
    ValueExpr(
      Value.Entity(light, Part.Whole),
      List(Step.Cel("str(value.attr)"))
    )
  )

  private def rendererOf(leaves: LayoutNode*): Renderer =
    TestRenderer(
      Dashboard(
        cards,
        LayoutNode.Component("col", slots = Slots.kids(leaves*))
      )
    )

  private def field(id: String, f: Field) = SourceKey.Field(id, f)
  private val lastSeen = field("light.a", Field.Attr("last_seen"))
  private val brightness = field("light.a", Field.Attr("brightness"))
  private val onState = field("light.a", Field.State)

  private def owed(r: Renderer, key: SourceKey): Set[NodeId] =
    r.owedNodes(
      List(key),
      BitSet.empty,
      Shared.of(Map("light.a" -> EntityState("light.a", "on", Map.empty)))
    )

  test("a field key reaches that field's readers and the whole readers") {
    val r = rendererOf(byState, byAttr, byWhole)
    val unread = owed(r, lastSeen)
    val state = owed(r, onState)
    val bright = owed(r, brightness)
    val entity = owed(r, SourceKey.Entity("light.a"))

    assertEquals(unread.size, 1, clue = "only the whole read hears it")
    assertEquals(state.size, 2)
    assertEquals(bright.size, 2)
    assertEquals(state & bright, unread)
    assertEquals(entity, state | bright)
    assertEquals(entity.size, 3)
    assertEquals(owed(r, field("light.b", Field.State)), Set.empty[NodeId])
    assertEquals(owed(r, SourceKey.Entity("light.b")), Set.empty[NodeId])
  }

  test("an attribute nothing reads is no key of the index, a whole read is") {
    val narrow = rendererOf(byState, byAttr)
    assert(!narrow.reads(List(lastSeen)))
    assert(narrow.reads(List(brightness, onState)))
    assertEquals(
      narrow.watched.byEntity,
      Map(
        "light.a" ->
          Watched.Of.Fields(Set(Field.State, Field.Attr("brightness")))
      )
    )

    val wide = rendererOf(byState, byWhole)
    assert(wide.reads(List(lastSeen)))
    assertEquals(wide.watched.byEntity, Map("light.a" -> Watched.Of.All))
  }

  test("the step of a frame that moved only unread fields reads nothing") {
    val r = rendererOf(byState, byAttr)
    val states = Map("light.a" -> EntityState("light.a", "on", Map.empty))
    val prev = r.shared(StoreState(states, 1L, SourceLog.empty))
    def read(keys: List[SourceKey]) =
      r.step(
        prev,
        loggedFrame(Nil, StoreState(states, 2L, SourceLog.empty), keys)
      ).read
    assert(!read(List(lastSeen)))
    assert(!read(Nil))
    assert(read(List(brightness)))
    assert(read(List(lastSeen, onState)))
  }

  private def state(
      id: String,
      s: String,
      attrs: (String, Int)*
  ): EntityState =
    EntityState(id, s, attrs.map((k, v) => k -> Json.fromInt(v)).toMap)

  private def logged(store: StateStore, since: Long): Set[SourceKey] =
    store.current.unsafeRunSync().log.since(since).toSet

  private def watching(of: Watched.Of): Watched = Watched(Map("a" -> of))

  private def watch(store: StateStore, of: Watched.Of): Unit = {
    val _ = store.watch("s", watching(of)).unsafeRunSync()
  }

  test("a Replace is diffed whole: state, and each attribute added or gone") {
    val store = StateStore
      .inMemory(
        Map("a" -> state("a", "on", "x" -> 1, "y" -> 1, "same" -> 1))
      )
      .unsafeRunSync()
    watch(store, Watched.Of.All)
    store
      .update(state("a", "off", "x" -> 2, "z" -> 1, "same" -> 1))
      .unsafeRunSync()
    assertEquals(
      logged(store, 1L),
      Set[SourceKey](
        field("a", Field.State),
        field("a", Field.Attr("x")),
        field("a", Field.Attr("y")),
        field("a", Field.Attr("z"))
      )
    )
  }

  test("a Merge names its candidates, and only a real change is a key") {
    val store = StateStore
      .inMemory(Map("a" -> state("a", "on", "x" -> 1, "y" -> 1)))
      .unsafeRunSync()
    watch(store, Watched.Of.All)
    val delta = EntitiesEvent.Delta(
      plus = Some(
        EntitiesEvent.Patch(attributes =
          Map("x" -> Json.fromInt(1), "z" -> Json.fromInt(3))
        )
      ),
      minus = Some(EntitiesEvent.Unset(List("y")))
    )
    store.update(List(Ingest.Merge("a", delta))).unsafeRunSync()
    assertEquals(
      logged(store, 1L),
      Set[SourceKey](
        field("a", Field.Attr("y")),
        field("a", Field.Attr("z"))
      )
    )
  }

  test("only the fields some index reads are compared and logged") {
    val store = StateStore
      .inMemory(Map("a" -> state("a", "on", "x" -> 1, "y" -> 1)))
      .unsafeRunSync()
    watch(store, Watched.Of.Fields(Set(Field.Attr("x"))))
    store
      .update(state("a", "off", "x" -> 1, "y" -> 2))
      .unsafeRunSync()
    store.update(state("b", "on")).unsafeRunSync()
    val version = store.current.unsafeRunSync().version
    assertEquals(version, 2L, clue = "an unread change is still a version")
    assertEquals(logged(store, 1L), Set.empty[SourceKey])
    store.update(state("a", "off", "x" -> 2, "y" -> 2)).unsafeRunSync()
    assertEquals(
      logged(store, 3L),
      Set[SourceKey](field("a", Field.Attr("x")))
    )
  }

  test("an entity appearing or leaving is the entity's key, if watched") {
    val store = StateStore.inMemory(Map.empty).unsafeRunSync()
    watch(store, Watched.Of.Fields(Set(Field.State)))
    store.update(state("a", "on")).unsafeRunSync()
    store.update(state("b", "on")).unsafeRunSync()
    store.update(List(Ingest.Remove("a"))).unsafeRunSync()
    assertEquals(
      logged(store, 1L),
      Set[SourceKey](SourceKey.Entity("a")),
      clue = "b is read by no one"
    )
  }

  test("a frame carries the keys its change wrote") {
    val store = StateStore
      .inMemory(Map("a" -> state("a", "on", "x" -> 1)))
      .unsafeRunSync()
    watch(store, Watched.Of.All)
    val next = (for {
      seen <- store.frames.drop(1).take(1).compile.lastOrError.start
      _ <- store.changeSubscribers.filter(_ >= 1).head.compile.drain
      _ <- store.update(state("a", "on", "x" -> 2))
      frame <- seen.joinWithNever
    } yield frame).timeout(60.seconds).unsafeRunSync()
    assertEquals(next.keys, List[SourceKey](field("a", Field.Attr("x"))))
  }

  test(
    "watching more than before owes the sessions that read an older version"
  ) {
    val store = StateStore
      .inMemory(Map("a" -> state("a", "on")))
      .unsafeRunSync()
    store.update(state("a", "off")).unsafeRunSync()
    // A session already sent the current one.
    val position = store.version.unsafeRunSync()
    val rang = store
      .watch("s", watching(Watched.Of.Fields(Set(Field.State))))
      .unsafeRunSync()
    assert(rang)
    assertEquals(
      logged(store, position + 1),
      Set[SourceKey](SourceKey.Entity("a"))
    )
    assert(
      !store
        .watch("s", watching(Watched.Of.Fields(Set(Field.State))))
        .unsafeRunSync(),
      "nothing new to catch up"
    )
    store.unwatch("s").unsafeRunSync()
    assertEquals(
      store.current.unsafeRunSync().watched,
      Watched.none
    )
  }

  // ---- no reader is dropped: the field reads are the entity reads' ids ----

  private def components(n: Ready.Node): List[Ready.Component] = n match
    case c: Ready.Component =>
      c :: (c.content match
        case Ready.Content.Live(_, Ready.LiveFill.Set(s)) =>
          s.members.values.toList.flatMap(_.nodes).flatMap(components)
        case _ => c.allChildren.flatMap(components))

  private def snapshots: List[(String, Dashboard)] =
    os.list(
      os.pwd / "modules" / "fh-dashboard-view" / "src" / "test" / "resources" /
        "snapshots"
    ).toList
      .filter(_.ext == "json")
      .sortBy(_.last)
      .map { p =>
        p.last -> parse(os.read(p))
          .fold(e => fail(s"${p.last}: $e"), identity)
          .as[Dashboard]
          .fold(e => fail(s"${p.last}: $e"), identity)
      }

  test("the fields that can move a card's HTML name every entity that can") {
    val cards = snapshots.flatMap((_, d) =>
      components(
        d.validated
          .fold(e => fail(e.mkString("; ")), identity)
          .ready
          .card
      )
    )
    // A fetch or a variable moves the HTML without an entity key.
    val keyed = cards
      .filter(c => c.fetching.isEmpty && c.variables.isEmpty)
      .map(c =>
        c -> SlotReads.of(c, _ => None, _ => fail("reads no fetch")).collect {
          case (k: SourceKey.Entity, Out.Html) => k.id
          case (k: SourceKey.Field, Out.Html)  => k.id
        }
      )
    assert(keyed.exists(_._2.nonEmpty))
    keyed.foreach((c, reads) =>
      assertEquals(reads.toSet, c.liveEntitiesAsBytes.toSet, clue = c.id)
    )
  }

  test("every reader's field reads name the entities its entity reads did") {
    val all = snapshots
    assert(all.nonEmpty)
    all.foreach { (name, d) =>
      val ready =
        d.validated.fold(e => fail(e.mkString("; ")), identity).ready
      val nodes = components(ready.card)
      assert(nodes.nonEmpty, clue = name)
      nodes.foreach { c =>
        assertEquals(
          c.liveFields.map(_._1).toSet,
          c.liveEntities.toSet,
          clue = s"$name ${c.id}"
        )
        c.slots.values.flatMap(_.gate).foreach { g =>
          val bound = g.valueWhile.bound
          assertEquals(
            (bound.ownFields ++ bound.valueFields).map(_._1).toSet,
            (g.entity.toList ++ bound.valueEntities).toSet,
            clue = s"$name ${c.id} gate"
          )
        }
      }
      ready.picks.values.foreach { p =>
        assertEquals(
          p.by.fields.map(_._1).toSet,
          p.by.entities.toSet,
          clue = s"$name pick"
        )
      }
      nodes
        .flatMap(_.content match
          case Ready.Content.Live(_, Ready.LiveFill.Set(s)) =>
            s.members.values.toList.flatMap(_.guard)
          case _ => Nil)
        .foreach(g =>
          assertEquals(
            g.fields.map(_._1).toSet,
            g.entities.toSet,
            clue = s"$name guard"
          )
        )
    }
  }

  // ---- what a value depends on, it declares ----

  /** One way a value is run, and the reads that wake it. */
  private final case class Declared(
      what: String,
      subject: Option[String],
      run: Evaluator.Run,
      reads: List[EntityRead]
  )

  /** A node's slots, a pick's condition, and a set's guard and order keys per
    * candidate.
    */
  private def declared(
      nodes: List[Ready.Component],
      picks: List[Ready.Pick]
  ): List[Declared] = {
    val slots = for {
      c <- nodes if c.fetching.isEmpty && c.variables.isEmpty
      (name, s) <- c.slots.toList
    } yield Declared(
      s"${c.id} $name",
      s.entityId,
      s.run,
      BoundSlot.liveFields(List(s.bound))
    )
    val conditions = picks
      .filter(_.by.variables.isEmpty)
      .map(p => Declared(s"pick ${p.host}", None, p.by.run, p.by.fields))
    val guards = nodes.flatMap(_.content match
      case Ready.Content.Live(_, Ready.LiveFill.Set(s))
          if s.of == IdKind.Entity =>
        s.members.toList.flatMap((cid, m) =>
          m.guard
            .filter(_.variables.isEmpty)
            .map(g =>
              Declared(s"guard $cid", Some(cid), g.run, g.readsFor(cid))
            )
        )
      case _ => Nil)
    val orders = nodes.flatMap(_.content match
      case Ready.Content.Live(_, Ready.LiveFill.Set(s))
          if s.of == IdKind.Entity =>
        s.order
          .filter(_.variables.isEmpty)
          .toList
          .flatMap(k =>
            s.candidates.map(cid =>
              Declared(
                s"order $cid",
                Some(cid),
                (_, w, l) => k.of(cid, w, l).toList,
                k.readsFor(cid) ++ k.fields
              )
            )
          )
      case _ => Nil)
    slots ++ conditions ++ guards ++ orders
  }

  /** The other half: a change no value declares it reads logs nothing, so the
    * store compares no field beyond what a slot, a pick, or a set's guard and
    * order read (a candidate nothing reads is read for its state).
    */
  test("the store watches no field no value declares") {
    val checked = snapshots.map { (name, d) =>
      val ready =
        d.validated.fold(e => fail(e.mkString("; ")), identity).ready
      val nodes = components(ready.card)
      val setReads = nodes.flatMap(_.content match
        case Ready.Content.Live(_, Ready.LiveFill.Set(s)) =>
          s.candidates.flatMap { cid =>
            val guard = s.members.get(cid).flatMap(_.guard).toList
            if (s.of != IdKind.Entity) guard.flatMap(_.fields)
            else
              ValueExpr.candidateReads(
                cid,
                guard.flatMap(_.readsFor(cid)) ++
                  s.order.toList.flatMap(k => k.readsFor(cid) ++ k.fields)
              )
          }
        case _ => Nil)
      val declared = (nodes
        .flatMap(_.slots.values)
        .flatMap(s => BoundSlot.liveFields(List(s.bound)))
        ++ ready.picks.values.flatMap(_.by.fields) ++ setReads)
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.toSet)
        .toMap
      val watched = TestRenderer(d).watched.byEntity
      watched.size -> watched.toList.flatMap { (id, of) =>
        val parts = declared.getOrElse(id, Set.empty)
        val beyond =
          if (parts(Part.Whole)) Nil
          else
            of match
              case Watched.Of.All        => List("every field")
              case Watched.Of.Fields(fs) =>
                fs.toList.collect {
                  case Field.State if !parts(Part.State)     => "state"
                  case Field.Attr(n) if !parts(Part.Attr(n)) => n
                }
        beyond.map(f => s"$name: $id $f")
      }
    }
    assert(checked.map(_._1).sum > 0, "no dashboard watches anything")
    val failures = checked.flatMap(_._2)
    assert(failures.isEmpty, failures.take(15).mkString("\n"))
  }

  private def attrsNamed(e: ValueExpr): List[String] =
    e.all.flatMap(x =>
      (x.source :: x.parts.collect { case ValueExpr.Inner.Operand(v) => v })
        .collect { case Value.Entity(_, Part.Attr(n), _, _) => n }
    )

  private def candidatesNamed(e: ValueExpr): List[String] =
    e.all.map(_.source).collect { case Value.Present(cs, _, _) => cs }.flatten

  private val statePool = Vector(
    "on",
    "off",
    "unknown",
    "unavailable",
    "3",
    "12.5",
    "2026-10-12T05:30:00+00:00",
    "2026-10-12T19:00:00+00:00"
  )

  /** The property behind "an attribute nothing reads wakes nothing": a field
    * outside a value's declared reads, or an entity it reads nothing of
    * appearing or leaving, never moves the value, so no frame it sleeps through
    * owed it anything.
    */
  test("a field outside a value's declared reads never moves it") {
    val rnd = new scala.util.Random(20261207L)
    val lookup = Evaluator.Lookup.answering(f => fail(s"reads a fetch: $f"))
    val failures = snapshots.flatMap { (name, d) =>
      val ready =
        d.validated.fold(e => fail(e.mkString("; ")), identity).ready
      val nodes = components(ready.card)
      val runs = declared(nodes, ready.picks.values.toList)
      val exprs = nodes
        .flatMap(_.slots.values)
        .flatMap(s => s.bound.expr :: s.bound.inputs.values.toList)
      val sets = nodes.flatMap(_.content match
        case Ready.Content.Live(_, Ready.LiveFill.Set(s)) => s.candidates
        case _                                            => Nil)
      val ids = (runs.flatMap(r => r.subject.toList ++ r.reads.map(_._1)) ++
        sets ++ exprs.flatMap(candidatesNamed)).distinct
      val attrs = (runs.flatMap(_.reads).collect { case (_, Part.Attr(n)) =>
        n
      } ++ exprs.flatMap(attrsNamed) ++ List(
        "brightness",
        "friendly_name"
      )).distinct
      def world(): Map[String, EntityState] =
        ids.flatMap { id =>
          Option.when(rnd.nextInt(6) != 0)(
            id -> EntityState(
              id,
              statePool(rnd.nextInt(statePool.size)),
              attrs
                .flatMap(a =>
                  Option.when(rnd.nextBoolean())(
                    a -> Json.fromInt(rnd.nextInt(256))
                  )
                )
                .toMap
            )
          )
        }.toMap
      def moves(
          w: Map[String, EntityState],
          id: String
      ): List[(Option[Part], Map[String, EntityState])] = w.get(id) match
        case None => List(None -> w.updated(id, EntityState(id, "on", Map())))
        case Some(st) =>
          val other = statePool.filterNot(_ == st.state)
          (None -> (w - id)) ::
            (Some(Part.State) -> w.updated(
              id,
              st.copy(state = other(rnd.nextInt(other.size)))
            )) ::
            attrs.map(a =>
              Some(Part.Attr(a)) -> w.updated(
                id,
                st.copy(attributes =
                  st.attributes.updated(a, Json.fromInt(256 + rnd.nextInt(9)))
                )
              )
            )
      def heard(r: Declared, id: String, part: Option[Part]): Boolean =
        r.reads.exists((rid, p) =>
          rid == id && (part.isEmpty || p == Part.Whole || part.contains(p))
        )
      def value(r: Declared, w: Map[String, EntityState]): Any =
        scala.util
          .Try(r.run(r.subject.flatMap(w.get).orNull, w, lookup))
          .fold(e => s"threw ${e.getClass.getName}", identity)
      assert(runs.nonEmpty, clue = name)
      for {
        _ <- (1 to 6).toList
        w = world()
        r <- runs
        base = value(r, w)
        if java.util.Objects.equals(base, value(r, w))
        id <- ids
        (part, moved) <- moves(w, id)
        if !heard(r, id, part)
        now = value(r, moved)
        if !java.util.Objects.equals(now, base)
      } yield s"$name ${r.what}: ${part.fold(s"$id appearing or leaving")(
          p => s"$id $p"
        )} moved $base to $now; it declares ${r.reads.filter(_._1 == id)}"
    }
    assert(failures.isEmpty, failures.distinct.take(15).mkString("\n"))
  }
}
