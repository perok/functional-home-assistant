package fh.view.runtime

import fh.view.runtime.decide.{Cel, Evaluator, Steps}
import fh.view.runtime.homeassistant.EntityState
import fh.view.testkit.Conds

import fh.view.model.{
  IdKind,
  Lit,
  Op,
  Part,
  SortTerm,
  Step,
  Value,
  ValueExpr,
  ValueType
}
import fh.view.testkit.DashboardBuilders.{noSubject, st}
import io.circe.Json

/** A condition compiled and decided against live state, for a set clause's
  * guard, a state pick's condition and a `Count` inside either; none needs a
  * renderer.
  */
class ConditionsSuite extends munit.FunSuite {

  private def cmp(
      property: String,
      op: Op,
      value: Json,
      entity: Option[String] = None
  ) = Conds.cmp(property, op, value, entity)

  private def isOn(entity: String) =
    cmp("state", Op.Eq, Json.fromString("on"), Some(entity))

  private def snapshot(states: EntityState*): Map[String, EntityState] =
    states.map(s => s.entityId -> s).toMap

  private def run(
      p: ValueExpr,
      st: EntityState,
      states: Map[String, EntityState]
  ) =
    Conds.run(p)(
      st,
      states,
      Evaluator.unanswered
    )

  private def holds(
      p: ValueExpr,
      st: EntityState,
      states: Map[String, EntityState]
  ) =
    Evaluator.holds(run(p, st, states))

  private def matches(p: ValueExpr, st: EntityState) = holds(p, st, Map.empty)

  test("a set of areas is present by what its guards name, with no state") {
    val rooms = ValueExpr(
      Value.Present(
        List("sofies_soverom", "stue"),
        Map("sofies_soverom" -> isOn("light.disco")),
        IdKind.Area
      )
    )
    def present(disco: String) =
      run(rooms, noSubject, snapshot(st("light.disco", disco)))
    assertEquals(present("on"), List("sofies_soverom", "stue"))
    assertEquals(present("off"), List("stue"))
    // What moves it is the disco light, never an area.
    assertEquals(rooms.entities, List("light.disco"))
    val readsItself = ValueExpr(
      Value.Present(
        List("stue"),
        Map("stue" -> cmp("state", Op.Eq, Json.fromString("on"), None)),
        IdKind.Area
      )
    )
    assert(
      readsItself.typed(Nil).left.exists(_.message.contains("no state")),
      clue = readsItself.typed(Nil)
    )
  }

  test("comparisons read state and attributes off the subject") {
    val s = st("sensor.x", "18", "battery" -> Json.fromInt(15))
    assert(matches(cmp("attr:battery", Op.Lt, Json.fromInt(20)), s))
    assert(!matches(cmp("attr:battery", Op.Gte, Json.fromInt(20)), s))
    assert(matches(cmp("state", Op.Lte, Json.fromInt(18)), s))
  }

  test("and / or / not combine") {
    val s = st("sensor.x", "18", "battery" -> Json.fromInt(15))
    val both = Conds.and(
      List(
        cmp("state", Op.Eq, Json.fromString("18")),
        cmp("attr:battery", Op.Lt, Json.fromInt(20))
      )
    )
    assert(matches(both, s))
    assert(
      matches(
        Conds.not(both),
        st("light.x", "18", "battery" -> Json.fromInt(50))
      )
    )
    // An attribute it does not report is no value, and so is its negation.
    assert(!matches(Conds.not(both), st("light.x", "18")))
    assert(
      matches(
        Conds.or(List(cmp("state", Op.Eq, Json.fromString("19")), both)),
        s
      )
    )
  }

  test("ORDERING ops are false unless BOTH sides parse as numbers") {
    // Not a total order: `Lt` and `Gt` are both false here, which a caller
    // assuming trichotomy would get wrong.
    val s = st("sensor.x", "warm")
    assert(!matches(cmp("state", Op.Lt, Json.fromInt(20)), s))
    assert(!matches(cmp("state", Op.Gt, Json.fromInt(20)), s))
    // Equality compares the raw strings.
    assert(matches(cmp("state", Op.Eq, Json.fromString("warm")), s))
    assert(matches(cmp("state", Op.Ne, Json.fromInt(20)), s))
  }

  test("numbers compare numerically, not lexicographically") {
    val s = st("sensor.x", "9")
    assert(matches(cmp("state", Op.Lt, Json.fromInt(10)), s))
  }

  test("a guard may name a DIFFERENT entity than its subject") {
    val states = snapshot(st("light.a", "off"), st("binary_sensor.hall", "on"))
    assert(
      holds(
        isOn("binary_sensor.hall"),
        states("light.a"),
        states
      )
    )
  }

  test(
    "naming an entity the snapshot lacks is FALSE, not a read of the subject"
  ) {
    // Absent `entity` means the subject, so saying so beats silently answering
    // about it.
    val subject = st("light.a", "on")
    assertEquals(
      holds(isOn("light.ghost"), subject, snapshot(subject)),
      false
    )
  }

  test("matches without a snapshot treats a cross-entity guard as false") {
    // The single-state form cannot resolve one, so it declines rather than fall
    // through to the subject.
    assert(!matches(isOn("binary_sensor.hall"), st("light.a", "on")))
  }

  test(
    "an UNGUARDED candidate counts whatever its state; a guarded one must hold"
  ) {
    // One the snapshot has never seen does not, as in a set.
    val states =
      snapshot(st("light.a", "on"), st("light.b", "off"), st("light.c", "off"))
    val count = Conds.count(
      candidates = List("light.a", "light.b", "light.c", "light.unknown"),
      when = Map("light.a" -> isOn("light.a"), "light.b" -> isOn("light.b")),
      op = Op.Eq,
      value = Json.fromInt(2)
    )
    assert(holds(count, noSubject, states), clue = states)
  }

  test("a guarded candidate the snapshot lacks does not count") {
    val states = snapshot(st("light.a", "on"))
    val count = Conds.count(
      candidates = List("light.a", "light.gone"),
      when = Map(
        "light.a" -> isOn("light.a"),
        "light.gone" -> isOn("light.gone")
      ),
      op = Op.Eq,
      value = Json.fromInt(1)
    )
    assert(holds(count, noSubject, states))
  }

  test("equal guards on the candidate decide each by its own state") {
    val itself = cmp("state", Op.Eq, Json.fromString("on"), None)
    val ids = List("light.a", "light.b", "light.c")
    val present = ValueExpr(Value.Present(ids, ids.map(_ -> itself).toMap))
    val states =
      snapshot(st("light.a", "on"), st("light.b", "off"), st("light.c", "on"))
    assertEquals(run(present, noSubject, states), List("light.a", "light.c"))
  }

  test("a guard naming no candidate holds alike, but HA must know each") {
    val hall = isOn("sensor.hall")
    val ids = List("light.a", "light.gone", "light.b")
    val guards = ids.map(_ -> hall).toMap
    val present = ValueExpr(Value.Present(ids, guards))
    def states(h: String) =
      snapshot(st("sensor.hall", h), st("light.a", "off"), st("light.b", "off"))
    assertEquals(
      run(present, noSubject, states("on")),
      List("light.a", "light.b")
    )
    assertEquals(run(present, noSubject, states("off")), Nil)
    val two = Conds.count(ids, guards, Op.Eq, Json.fromInt(2))
    assert(holds(two, noSubject, states("on")))
  }

  test("a condition decides as the rule says, over a sweep") {
    // The literal's type picks the comparison: a number on the number line
    // (`21.0` is `21`), `ne` its negation; text as text, ordering numeric when
    // both parse; a bool as equality. A missing attribute or entity is no
    // value, which no comparison holds over, and and/or/not are Kleene's over
    // it. The oracle is the rule itself, `None` for no value.
    val subject =
      st(
        "sensor.x",
        "18",
        "t" -> Json.fromDoubleOrNull(21.0),
        "u" -> Json.fromString("on")
      )
    val states = snapshot(subject, st("binary_sensor.hall", "on"))
    val values = List(
      Json.fromString("on"),
      Json.fromString("18"),
      Json.fromString(""),
      Json.fromInt(18),
      Json.fromInt(21),
      Json.fromDoubleOrNull(21.0),
      Json.True
    )
    val cmps = for {
      property <- List("state", "attr:t", "attr:u", "attr:nope")
      op <- Op.values.toList
      value <- values
      entity <- List(None, Some("binary_sensor.hall"), Some("light.ghost"))
    } yield
      val read: Option[Any] = entity
        .fold(Some(subject))(states.get)
        .map(at =>
          Steps.read(
            if (property == "state") Part.State
            else Part.Attr(property.stripPrefix("attr:")),
            at
          )
        )
        .filter(_ != null)
      cmp(property, op, value, entity) -> read.map(v =>
        value.as[Lit].toOption.get match
          case l @ (Lit.Whole(_) | Lit.Real(_)) =>
            val n = Steps.number(l.raw).get
            if (op == Op.Ne) !Steps.number(v).contains(n)
            else Steps.number(v).exists(x => onLine(x, n, op))
          case Lit.Bool(b) =>
            op match
              case Op.Eq => Steps.text(v) == b.toString
              case Op.Ne => Steps.text(v) != b.toString
              case _     => false
          case Lit.Text(t) =>
            op match
              case Op.Eq => Steps.text(v) == t
              case Op.Ne => Steps.text(v) != t
              case _     =>
                (Steps.text(v).toDoubleOption, t.toDoubleOption) match
                  case (Some(x), Some(y)) => onLine(x, y, op)
                  case _                  => false
      )
    def and(a: Option[Boolean], b: Option[Boolean]) =
      if (a.contains(false) || b.contains(false)) Some(false)
      else if (a.isEmpty || b.isEmpty) None
      else Some(true)
    def not(a: Option[Boolean]) = a.map(!_)
    val pairs = cmps.zip(cmps.drop(7) ++ cmps.take(7))
    val trees = cmps ++ cmps.map((c, o) => Conds.not(c) -> not(o)) ++
      pairs.flatMap { case ((a, oa), (b, ob)) =>
        List(
          Conds.and(List(a, b)) -> and(oa, ob),
          Conds.or(List(a, Conds.not(b))) -> not(and(not(oa), ob))
        )
      } :+ (Conds.and(Nil) -> Some(true)) :+ (Conds.or(Nil) -> Some(false))
    trees.foreach((c, expected) =>
      assertEquals(holds(c, subject, states), expected.contains(true), clue = c)
    )
  }

  test(
    "a count stopped early answers as the full count, for every op and mix"
  ) {
    // `> 0` settles at the first present candidate, `== length` at the first
    // absent; every other op settles somewhere between.
    val on = st("light.on", "on")
    val states = snapshot(on)
    for {
      size <- 0 to 4
      mask <- 0 until (1 << size)
      ids = (0 until size).toList.map(i =>
        if ((mask >> i & 1) == 1) "light.on" else s"light.off$i"
      )
      guards = ids.map(id => id -> isOn(id)).toMap
      op <- Op.values.toList
      n <- -1 to size + 1
    } {
      val full = Evaluator
        .compile(ValueExpr(Value.Present(ids, guards)), Evaluator.Scope(""))
        .fold(
          m => fail(m.message),
          _.run(null, states, Evaluator.unanswered)
        ) match
        case present: List[?] => present.size
        case other            => fail(s"a tally gave $other")
      assertEquals(
        holds(
          Conds.count(ids, guards, op, Json.fromInt(n)),
          noSubject,
          states
        ),
        onLine(full.toDouble, n.toDouble, op),
        clue = (ids, op, n)
      )
    }
  }

  test("a list's AllOf, AnyOf and Count, empty lists included") {
    val s = st("light.a", "on")
    val off = (isOn("light.missing"))
    val on = (isOn("light.a"))
    def of(step: Step, items: ValueExpr*) =
      ValueExpr(Value.List(ValueType.Bool, items.toList), List(step))
    assert(!holds(of(Step.AllOf, off, on), s, snapshot(s)))
    assert(holds(of(Step.AnyOf, on, off), s, snapshot(s)))
    assert(holds(of(Step.AllOf), s, snapshot(s)))
    assert(!holds(of(Step.AnyOf), s, snapshot(s)))
    assertEquals(run(of(Step.Count, on, off), s, snapshot(s)), 2L)
  }

  test("IndexOfTrue is the first item that holds, and no value for none") {
    val s = st("light.a", "on")
    val on = isOn("light.a")
    val off = isOn("light.missing")
    def of(items: ValueExpr*) =
      ValueExpr(
        Value.List(ValueType.Bool, items.toList),
        List(Step.IndexOfTrue)
      )
    assertEquals(run(of(on, off), s, snapshot(s)), 0L)
    assertEquals(run(of(off, on, on), s, snapshot(s)), 1L)
    assertEquals(run(of(off, off), s, snapshot(s)), null)
    assertEquals(run(of(), s, snapshot(s)), null)
    // An attribute the entity does not report reads no value, which does not
    // hold, and the chain goes on.
    val unreported = cmp("brightness", Op.Gt, Json.fromInt(10), Some("light.a"))
    assertEquals(run(of(unreported, on), s, snapshot(s)), 1L)
  }

  test(
    "IndexOfTrue stops at the first item that holds, and takes a bool list"
  ) {
    // A read of a variable where none is in hand raises: an item after the
    // one that holds is never run.
    val unread = ValueExpr(
      Value.Var("never"),
      List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("a"))))
    )
    val on = isOn("light.a")
    val s = st("light.a", "on")
    assertEquals(
      run(
        ValueExpr(
          Value.List(ValueType.Bool, List(on, unread)),
          List(Step.IndexOfTrue)
        ),
        s,
        snapshot(s)
      ),
      0L
    )
    assertEquals(
      ValueType.after(Step.IndexOfTrue, ValueType.List(ValueType.Bool)),
      Right(ValueType.Int)
    )
    assert(ValueType.after(Step.IndexOfTrue, ValueType.Bool).isLeft)
  }

  test("CEL decides a guard, a list's item and an order term as steps do") {
    def celOn(entity: Option[String]) =
      ValueExpr(Value.Entity(entity), List(Step.Cel("value == 'on'")))
    def count(guard: String => ValueExpr) = Conds.count(
      candidates = List("light.a", "light.b"),
      when = Map("light.a" -> guard("light.a"), "light.b" -> guard("light.b")),
      op = Op.Eq,
      value = Json.fromInt(1)
    )
    def anyOf(item: String => ValueExpr) =
      ValueExpr(
        Value.List(ValueType.Bool, List(item("light.a"))),
        List(Step.AnyOf)
      )
    def lead(term: ValueExpr) = Conds.first(
      candidates = List("light.a", "light.b"),
      orderBy = List(SortTerm(term)),
      entity = "light.b"
    )
    val celTerm = ValueExpr(Value.Entity(), List(Step.Cel("value == 'on'")))
    for (
      a <- List("on", "off");
      b <- List("on", "off")
    ) {
      val states = snapshot(st("light.a", a), st("light.b", b))
      val s = noSubject
      def same(cel: ValueExpr, plain: ValueExpr) =
        assertEquals(holds(cel, s, states), holds(plain, s, states), (a, b))
      same(count(e => celOn(Some(e))), count(isOn))
      same(anyOf(e => celOn(Some(e))), anyOf(isOn))
      same(
        lead(celTerm),
        lead(Conds.cmp("state", Op.Eq, Json.fromString("on")))
      )
    }
    assertEquals(
      count(e => celOn(Some(e))).entities.toSet,
      Set("light.a", "light.b")
    )
  }

  test("a guard whose CEL fails leaves its member absent") {
    val failing =
      ValueExpr(Value.Entity(), List(Step.Cel("int(value) > 0")))
    val states = snapshot(st("light.a", "on"))
    val none = Conds.count(
      candidates = List("light.a"),
      when = Map("light.a" -> failing),
      op = Op.Eq,
      value = Json.fromInt(0)
    )
    assert(holds(none, noSubject, states))
  }

  test("one scope builds each CEL program once") {
    val scope = Evaluator.Scope("")
    val k = Cel.Key("value == 'on'", Nil, Some(ValueType.Text))
    assert(Conds.compiled(scope.program(k)) eq Conds.compiled(scope.program(k)))
  }

  test("a read of an entity the snapshot lacks is no value, not a stand-in") {
    val ghost = ValueExpr(Value.Entity(Some("light.ghost")))
    assertEquals(run(ghost, noSubject, Map.empty), null)
  }

  private def onLine(l: Double, r: Double, op: Op): Boolean = op match
    case Op.Eq  => l == r
    case Op.Ne  => l != r
    case Op.Lt  => l < r
    case Op.Lte => l <= r
    case Op.Gt  => l > r
    case Op.Gte => l >= r
}
