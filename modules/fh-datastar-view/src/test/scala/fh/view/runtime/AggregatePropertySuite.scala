package fh.view.runtime

import fh.view.model.*
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Conds, Slots, TestCard}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite
import io.circe.Json

import scala.collection.immutable.BitSet

/** Equal logs nothing, for what a `count()`, `present()` or `first()` reads:
  * over random runs of state changes, an aggregate the step folded is what its
  * value gives worked out afresh, and its key is logged exactly when that
  * differs from the one before.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class AggregatePropertySuite extends HedgehogSuite {

  private val lights = List("light.a", "light.b", "light.c", "light.d")

  private def is(state: String, of: Option[String] = None) =
    Conds.cmp("state", Op.Eq, Json.fromString(state), of)

  private val on = lights.map(_ -> is("on")).toMap

  // `light.b` is present by another entity, `light.d` by its place alone.
  private val mixed = Map(
    "light.a" -> is("on"),
    "light.b" -> is("on", Some("switch.x")),
    "light.c" -> Conds.count(
      List("light.a", "light.d"),
      on,
      Op.Gt,
      Json.fromInt(0)
    )
  )

  private val byLevel = List(
    SortTerm(Conds.prop("attr:level"), SortTerm.Dir.Desc)
  )

  /** Each as it starts a value; what follows it reads only its answer. */
  private val aggregates = Vector(
    ValueExpr(Value.Present(lights, on)),
    ValueExpr(Value.Present(lights)),
    ValueExpr(Value.Present(lights, mixed)),
    ValueExpr(Value.Present(lights, on), List(Step.First(byLevel))),
    ValueExpr(Value.Present(lights, mixed), List(Step.First(Nil))),
    ValueExpr(
      Value.Present(
        List("sofie", "stue"),
        Map(
          "sofie" -> is("on", Some("switch.x")),
          "stue" -> is("on", Some("light.a"))
        ),
        IdKind.Area
      )
    )
  )

  private def shown(e: ValueExpr): ValueExpr =
    if (e.steps.isEmpty) e.copy(steps = List(Step.Count)) else e

  private val cards = Map(
    "leaf" -> TestCard("<b>{{state}}</b>"),
    "box" -> TestCard("<div>{{{children}}}</div>", regions = Set("children"))
  )

  private def page(values: Seq[ValueExpr]): Renderer =
    Renderer.create(
      Dashboard(
        cards,
        LayoutNode.Component(
          "box",
          slots = Slots.kids(
            values.map(v =>
              LayoutNode.Component(
                "leaf",
                slots = Slots.values(Map("state" -> TemplateSlot(v)))
              )
            )*
          ),
          vars = declared("mode" -> "a"),
          id = Some("root")
        )
      )
    )

  private val r = page(aggregates.map(shown))

  private def slots(r: Renderer): Vector[(NodeId, Ready.Slot)] =
    Ready
      .components(r.validated.ready.card)
      .flatMap(c => c.slots.get("state").map(c.id -> _))
      .toVector

  private val numbers: Vector[Int] =
    slots(r).map(_._2.moved).map {
      case List(Left(n)) => n
      case other         => sys.error(s"not one aggregate: $other")
    }

  // Under no renderer, so nothing is held and each is scanned.
  private val afresh: Vector[Map[String, EntityState] => Any] =
    aggregates.map { e =>
      val run = Conds
        .compiled(Evaluator.compile(e, Evaluator.Scope("")))
        .run
      states => run(null, states, Evaluator.unanswered)
    }

  private def heldAt(n: Int, at: Shared): Any =
    at.here.aggregate(n) match
      case p: Evaluator.Aggregate.Present => p.ids
      case l: Evaluator.Aggregate.Led     => l.id
      case o: Evaluator.Aggregate.InOrder => o.places
      case null                           => sys.error(s"$n is not held")

  // Each `first()`'s whole order, not only its head: a fold that misplaces a
  // member behind the leader shows only once the leader leaves.
  private val ordered: Vector[Evaluator.Aggregate.Ordered] =
    r.validated.ready.aggregates.collect {
      case o: Evaluator.Aggregate.Ordered => o
    }

  private def orderAt(o: Evaluator.Aggregate.Ordered, at: Shared): Vector[Int] =
    at.here.aggregate(o.number) match
      case w: Evaluator.Aggregate.InOrder => w.places
      case _ => sys.error(s"${o.number} is not held in order")

  private final case class Change(id: String, to: Option[EntityState])

  private val genChange: Gen[Change] = for {
    id <- Gen.elementUnsafe("switch.x" :: lights)
    state <- Gen.element1("on", "on", "off", "unavailable")
    level <- Gen.int(Range.linear(0, 3))
    gone <- Gen.frequency1(6 -> Gen.constant(false), 1 -> Gen.constant(true))
  } yield Change(
    id,
    Option.unless(gone)(
      EntityState(id, state, Map("level" -> Json.fromInt(level)))
    )
  )

  // A frame of several changes: each candidate touched is asked once.
  private val genFrames: Gen[List[List[Change]]] =
    genChange.list(Range.linear(1, 3)).list(Range.linear(1, 20))

  private def applied(
      r: Renderer,
      before: Map[String, EntityState],
      frame: List[Change]
  ): (Map[String, EntityState], List[SourceKey]) = {
    val (after, keys) =
      frame.foldLeft((before, List.empty[SourceKey])) {
        case ((states, keys), c) =>
          val was = states.get(c.id)
          c.to match
            case Some(now) =>
              (
                states.updated(c.id, now),
                (if (was.isEmpty) List(SourceKey.Entity(c.id))
                 else StateStore.moved(r.watched, was, now, None)) ++ keys
              )
            case None =>
              (
                states.removed(c.id),
                was.toList.map(_ => SourceKey.Entity(c.id)) ++ keys
              )
      }
    (after, keys.distinct)
  }

  private def run(frames: List[List[Change]]): Result = {
    val checks = List.newBuilder[Result]
    var states = Map.empty[String, EntityState]
    var log = SourceLog.empty
    var version = 1L
    var snap = r.shared(StoreState(states, version, log))
    frames.foreach { frame =>
      val (after, keys) = applied(r, states, frame)
      states = after
      version += 1
      log = log.written(keys, version)
      val prev = snap
      snap =
        r.step(prev, Frame(Nil, StoreState(states, version, log), keys)).next
      numbers.zip(afresh).zipWithIndex.foreach { case ((n, fresh), i) =>
        val was = heldAt(n, prev)
        val got = heldAt(n, snap)
        checks += (got ==== fresh(states)).log(s"aggregate $i")
        checks += (
          snap.derived.since(version).contains(SourceKey.Aggregate(n)) ====
            (got != was)
        ).log(s"aggregate $i logged exactly when it moved")
      }
      ordered.foreach { o =>
        checks += (orderAt(o, snap) ==== o
          .of(states, Evaluator.unanswered)
          .places).log(s"the order ${o.number}, folded, as a full sort's")
      }
    }
    Result.all(checks.result())
  }

  test("each first() holds its order") {
    same(ordered.size, 2)
  }

  property(
    "the step's aggregates are what their values give, logged when they moved",
    _.copy(testLimit = SuccessCount(300))
  ) {
    for frames <- genFrames.forAll yield run(frames)
  }

  private def same[A](got: A, want: A): Unit =
    _root_.munit.Assertions.assert(got == want, s"$got is not $want")

  test("a value over an aggregate is reached by its key alone") {
    slots(r).zip(numbers).foreach { case ((card, _), n) =>
      def owes(k: SourceKey) =
        r.owedBy(List(k), BitSet.empty, Shared.of(Map.empty))
          .cards
          .containsKey(card)
      same(owes(SourceKey.Aggregate(n)), true)
      ("switch.x" :: lights)
        .foreach(id => same(owes(SourceKey.Entity(id)), false))
    }
  }

  test("equal aggregates are one, and the rest of a value keeps its reads") {
    val level: Value.Operand = Value.Entity(Some("sensor.x"))
    def over(op: Op) = ValueExpr(
      Value.Present(lights, on),
      List(Step.Count, Step.Compare(op, level))
    )
    val two = slots(page(List(over(Op.Gt), over(Op.Lt)))).map(_._2.moved)
    same(two(0), two(1))
    same(two(0), List(Left(0), Right("sensor.x" -> Part.State)))
  }

  private def modeIs(v: String) = ValueExpr(
    Value.Var("mode"),
    List(Step.Compare(Op.Eq, Value.Literal(Lit.Text(v))))
  )

  // Present by the viewer's mode or by being on; one's leader, one nested.
  private val perViewer = {
    val either = lights.map(id =>
      id -> Conds.or(List(is("on"), modeIs(if (id < "light.c") "a" else "b")))
    )
    val ids = Value.Present(lights, either.toMap)
    Vector(
      ValueExpr(ids),
      ValueExpr(ids, List(Step.First(byLevel))),
      ValueExpr(Value.Present(lights, on), List(Step.First(byModeThenLevel)))
    )
  }

  private def byModeThenLevel =
    SortTerm(
      ValueExpr(
        Value.List(ValueType.Bool, List(modeIs("a"), is("on"))),
        List(Step.AllOf)
      )
    ) :: byLevel

  private val mine = page(perViewer.map(shown))

  private enum Event {
    case Frame(changes: List[Change])
    case Choose(mode: String)
    case Pull
  }

  private val genOps: Gen[List[Event]] =
    Gen
      .frequency1(
        4 -> genChange.list(Range.linear(1, 2)).map(Event.Frame(_)),
        2 -> Gen.element1("a", "b").map(Event.Choose(_)),
        3 -> Gen.constant(Event.Pull)
      )
      .list(Range.linear(1, 30))

  private def runSession(ops: List[Event]): Result = {
    val checks = List.newBuilder[Result]
    val mode = mine.vars.defaults.keys.head
    val cards = slots(mine).map { (card, slot) =>
      card -> slot.moved.collectFirst { case Left(n) => n }.get
    }
    var states = Map.empty[String, EntityState]
    var log = SourceLog.empty
    var version = 1L
    var snap = mine.shared(StoreState(states, version, log))
    var s = SessionState.initial

    // The page's walk reads each; a pull works out only what the logs dirtied.
    def read(v: Viewer): Vector[Any] = {
      val at = snap.viewing(v)
      cards.map((card, n) =>
        at.lookup(card).aggregate(n) match
          case p: Evaluator.Aggregate.Present => p.ids
          case l: Evaluator.Aggregate.Led     => l.id
          case o: Evaluator.Aggregate.InOrder => o.places
          case null                           => sys.error(s"$n is not held")
      )
    }
    val opened = mine.viewer(s, snap)
    var held = read(opened)
    s = s.decided(opened)

    ops.foreach {
      case Event.Frame(changes) =>
        val (after, keys) = applied(mine, states, changes)
        states = after
        version += 1
        log = log.written(keys, version)
        snap = mine
          .step(snap, Frame(Nil, StoreState(states, version, log), keys))
          .next
      case Event.Choose(v) =>
        s = s
          .copy(vars = s.vars.updated(mode, v))
          .ownEvent(List(SourceKey.Var(mode)))
      case Event.Pull =>
        val v = mine.viewer(s, snap)
        mine.deriveSession(v, BitSet.empty, snap.viewing(v))
        val logged = v.logged
        val got = read(v)
        val vars = Evaluator.Lookup.of(s.values.map((k, x) => k.name -> x))
        perViewer.zip(got).zipWithIndex.foreach { case ((e, value), i) =>
          val fresh = Conds
            .compiled(Evaluator.compile(e, Evaluator.Scope("")))
            .run(null, states, lookupOver(vars))
          checks += (value ==== fresh).log(s"aggregate $i")
          checks += (
            logged.contains(SourceKey.Aggregate(cards(i)._2)) ====
              (value != held(i))
          ).log(s"aggregate $i logged exactly when it moved")
        }
        v.dirty = Shared.Dirty.none
        held = got
        s = s.decided(v)
    }
    Result.all(checks.result())
  }

  // The declared value under what the session chose.
  private def lookupOver(chosen: Evaluator.Lookup): Evaluator.Lookup =
    new Evaluator.Lookup:
      def fetched(f: FetchTemplate): Object = chosen.fetched(f)
      def variable(name: String): String | Null =
        chosen.variable(name) match
          case null      => "a"
          case v: String => v

  property(
    "a session's aggregates are its own, logged at the pull that moved them",
    _.copy(testLimit = SuccessCount(300))
  ) {
    for ops <- genOps.forAll yield runSession(ops)
  }

  private def pastOf(window: Choice[fh.view.history.Window]) =
    ValueExpr(
      Value.Cel(
        "size(past) > 0",
        Map("past" -> ValueExpr(Value.Fetch(FetchTemplate("sensor.t", window))))
      )
    )

  private def present(guard: ValueExpr) =
    ValueExpr(Value.Present(lights, lights.map(_ -> guard).toMap))

  private val closed = pastOf(Choice.Fixed(fh.view.history.Windows.day))

  test("one reading a fetch at a viewer's window is numbered by nobody") {
    val scope = Evaluator.Scope("")
    val chosen = present(
      pastOf(
        fh.view.testkit.DashboardBuilders
          .chosenBy("window", fh.view.history.Windows.presets)
      )
    )
    val _ = Conds.compiled(Evaluator.compile(chosen, scope))
    val _ = Conds.compiled(Evaluator.compile(present(closed), scope))
    same(scope.aggregateNumber(chosen), None)
    same(scope.aggregateNumber(present(closed)), Some(0))
  }

  test("one reading a fetch is the step's: logged when its answer moves it") {
    val page1 = page(List(shown(present(closed))))
    val (card, slot) = slots(page1).head
    val n = slot.moved.collectFirst { case Left(n) => n }.get
    val key = SourceKey.Fetch(SlotAsk.decision(closed.fetches).head.key)
    val states = lights.map(id => id -> EntityState(id, "on", Map.empty)).toMap
    var snap = page1.shared(StoreState(states, 1L, SourceLog.empty))
    def roll(json: Option[String]): List[SourceKey] = {
      val version = snap.version + 1
      snap = page1
        .step(
          snap,
          loggedFrame(
            Nil,
            StoreState(
              states,
              version,
              snap.log,
              answers = json
                .map(j =>
                  SlotAsk.decision(closed.fetches).head.fetch -> HeldAnswer(j)
                )
                .toMap
            ),
            List(key)
          )
        )
        .next
      snap.derived.since(version).toList
    }
    val logs = List(SourceKey.Aggregate(n))
    same(snap.here.aggregate(n), null)
    same(roll(Some("""{"points":[[0,1.0]]}""")), logs)
    same(heldAt(n, snap), lights)
    same(roll(Some("""{"points":[[0,1.0],[60000,2.0]]}""")), Nil)
    same(roll(Some("""{"points":[]}""")), logs)
    same(heldAt(n, snap), Nil)
    same(roll(None), logs)
    same(snap.here.aggregate(n), null)
    // Its card waits for the aggregate, not for every roll.
    same(
      page1
        .owedBy(List(key), BitSet.empty, Shared.of(Map.empty))
        .cards
        .containsKey(card),
      false
    )
  }
}
