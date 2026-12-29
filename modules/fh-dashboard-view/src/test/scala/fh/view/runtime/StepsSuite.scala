package fh.view.runtime

import fh.view.runtime.decide.{Cel, Evaluator, Steps}
import fh.view.runtime.homeassistant.EntityState
import fh.view.testkit.Conds

import fh.view.model.*
import io.circe.Json

class StepsSuite extends munit.FunSuite {

  private def compile(src: String): Cel.Program =
    Cel.parse(src).fold(e => fail(e), identity)

  private def run(
      src: String,
      state: String,
      attributes: Map[String, Json] = Map.empty,
      entity: String = "sensor.x"
  ): String =
    Cel.run(
      compile(src),
      EntityState(entity, state, attributes)
    )

  test("a path is inside itself and what it starts, by whole parts") {
    val inside =
      (at: String) => Steps.formatWith(Step.Inside("home/up"), at, null, null)
    assertEquals(inside("home/up"), true)
    assertEquals(inside("home/up/room"), true)
    assertEquals(inside("home/upper"), false)
    assertEquals(inside("home"), false)
  }

  test("round to n decimals") {
    assertEquals(
      run("str(math.round(num(value.state) * 10.0) / 10.0)", "21.44"),
      "21.4"
    )
    assertEquals(
      run("str(math.round(num(value.state) * 10.0) / 10.0)", "21.46"),
      "21.5"
    )
    assertEquals(run("str(math.round(num(value.state)))", "1499.6"), "1500")
  }

  test("whole-number results drop the decimal point") {
    assertEquals(
      run("str(math.round(num(value.state) * 1000.0)) + ' W'", "1.5"),
      "1500 W"
    )
    assertEquals(
      run("str(num(value.state) * 1.8 + 32.0)", "100"),
      "212"
    )
  }

  test("arithmetic keeps real decimals") {
    assertEquals(
      run(
        "str(math.round((num(value.state) * 1.8 + 32.0) * 10.0) / 10.0)",
        "37"
      ),
      "98.6"
    )
  }

  test("string concat appends a unit") {
    assertEquals(run("value.state + ' kWh'", "5"), "5 kWh")
  }

  test("conditional maps a state to display text") {
    assertEquals(run("value.state == 'on' ? 'Open' : 'Closed'", "on"), "Open")
    assertEquals(
      run("value.state == 'on' ? 'Open' : 'Closed'", "off"),
      "Closed"
    )
  }

  test("string library functions") {
    assertEquals(run("value.state.replace('o', '0')", "on"), "0n")
  }

  test("same-entity: attr reads a sibling attribute, guarded") {
    assertEquals(
      run(
        "value.state + ' ' + ('unit_of_measurement' in value.attr ? value.attr['unit_of_measurement'] : '')",
        "21.5",
        attributes = Map("unit_of_measurement" -> Json.fromString("°C"))
      ),
      "21.5 °C"
    )
    // The shipped strings guard with `'x' in attr`; unguarded, the card shows
    // the error.
    assert(
      run(
        "value.state + ' ' + value.attr['unit_of_measurement']",
        "21.5"
      ).startsWith("cel error:"),
      clue =
        run("value.state + ' ' + value.attr['unit_of_measurement']", "21.5")
    )
  }

  test("same-entity: numeric attributes stay numeric for arithmetic") {
    assertEquals(
      run(
        "str(math.round(double(value.attr['brightness']) * 100.0 / 255.0)) + '%'",
        "on",
        attributes = Map("brightness" -> Json.fromInt(128))
      ),
      "50%"
    )
  }

  test("auto-unit pattern: append the unit only when present") {
    val expr = "value.state + ('unit_of_measurement' in value.attr" +
      " ? ' ' + value.attr['unit_of_measurement'] : '')"
    assertEquals(
      run(expr, "21.5", Map("unit_of_measurement" -> Json.fromString("°C"))),
      "21.5 °C"
    )
    assertEquals(run(expr, "42"), "42")
  }

  test("evaluation error renders the CEL message on the card (no crash)") {
    // The card shows the error rather than the raw value or a crashed render.
    val out =
      run("str(math.round(num(value.state) * 10.0) / 10.0)", "unavailable")
    assert(out.nonEmpty, clue = out)
    assertNotEquals(out, "unavailable")
  }

  // Unavailable/unknown entities never reach a transform; the renderer shows
  // the raw state (see RendererSuite).

  test("null result becomes empty (so the slot default can take over)") {
    // CEL has no `? x : null` (both arms share a type); null arrives as the
    // shipped slider strings produce it, a guarded read falling back to null.
    assertEquals(run("cel.bind(v, null, v)", "z"), "")
    assertEquals(
      run(
        "cel.bind(v, 'brightness' in value.attr ? value.attr['brightness'] : null, v)",
        "off"
      ),
      ""
    )
  }

  test("an optional renders like the null it means, never as its wrapper") {
    val attrs = Map("brightness" -> Json.fromInt(120))
    // An empty optional arrives as a plain `java.util.Optional`; without the
    // unwrap `String.valueOf` puts the literal `Optional.empty` in the DOM.
    assertEquals(run("value.attr[?'brightness']", "on", attrs), "120")
    assertEquals(run("value.attr[?'nope']", "on", attrs), "")
    assertEquals(run("optional.none()", "on"), "")
    assertEquals(run("optional.of('x')", "on"), "x")
    // `''` means absent, the rule `ValueExpr.default` applies one layer up.
    assertEquals(run("optional.ofNonZeroValue('')", "on"), "")

    // The guarded read without a ternary, byte for byte the spelling every
    // shipped transform uses.
    assertEquals(
      run("value.attr[?'brightness'].orValue('none')", "on", attrs),
      run(
        "'brightness' in value.attr ? value.attr['brightness'] : 'none'",
        "on",
        attrs
      )
    )
    assertEquals(
      run("value.attr[?'nope'].orValue('none')", "on", attrs),
      run("'nope' in value.attr ? value.attr['nope'] : 'none'", "on", attrs)
    )
  }

  test("identity bindings: domain and entity_id come from the entity id") {
    assertEquals(run("value.domain", "on", entity = "light.kitchen"), "light")
    assertEquals(
      run("value.entity_id", "on", entity = "light.kitchen"),
      "light.kitchen"
    )
  }

  // ADR 0016 bakes a tap's action at build time; a hand-written CEL map-index
  // over `domain` must still derive one.
  test("a map-indexed action over domain still resolves (fallback)") {
    val expr =
      """cel.bind(m, {'scene': 'scene/turn_on'}, """ +
        """value.domain in m ? m[value.domain] : 'homeassistant/toggle')"""
    assertEquals(run(expr, "on", entity = "scene.movie"), "scene/turn_on")
    assertEquals(
      run(expr, "on", entity = "light.kitchen"),
      "homeassistant/toggle"
    )
    // Identity-only: resolves with no usable state.
    assertEquals(
      run(expr, "unavailable", entity = "scene.movie"),
      "scene/turn_on"
    )
  }

  test("parse rejects malformed CEL and empty input") {
    assert(Cel.parse("'on' ? : 'x'").isLeft)
    assert(Cel.parse("   ").isLeft)
  }

  test("slider fill: --_end percent from the position attr, null-guarded") {
    // The static tier the slider bakes for a light: fill = 100 - value% of the
    // range, from the right (BeerCSS). `double(v)` is load-bearing: an attr
    // arrives as a Long, and bare `v - 1.0` compiles but throws at evaluation.
    val expr =
      "str(cel.bind(v, 'brightness' in value.attr ? value.attr['brightness'] : null, " +
        "v != null ? 100.0 - ((double(v) - 1.0) * 100.0 / (255.0 - 1.0)) : 100.0)) + '%'"
    assertEquals(
      run(
        expr,
        "on",
        attributes = Map("brightness" -> Json.fromInt(255)),
        entity = "light.kitchen"
      ),
      "0%" // full brightness = zero distance from the right = full fill
    )
    assertEquals(
      run(
        expr,
        "on",
        attributes = Map("brightness" -> Json.fromInt(128)),
        entity = "light.kitchen"
      ),
      "50%"
    )
    // Not rounded to 39%: ten digits, the stringifier's.
    assertEquals(
      run(
        expr,
        "on",
        attributes = Map("brightness" -> Json.fromInt(155)),
        entity = "light.kitchen"
      ),
      "39.3700787402%"
    )
    // An off light has no brightness: empty fill, not an eval error in the
    // style attribute.
    assertEquals(run(expr, "off", entity = "light.kitchen"), "100%")
  }

  test("slider fill colour: rgb_color wins, else the kelvin ramp, else blank") {
    // `double(k)`, since kelvin arrives as Long; `''` for the kelvin-absent
    // arm, since CEL types both ternary arms; `size(rgb)` gated behind
    // presence; and `str(...)`, which strips a whole double's `.0` where CEL's
    // `string(math.round(x))` keeps it.
    val expr =
      """cel.bind(rgb, 'rgb_color' in value.attr ? value.attr['rgb_color'] : null,
        |  cel.bind(k, 'color_temp_kelvin' in value.attr ? value.attr['color_temp_kelvin'] : null,
        |    (rgb != null && size(rgb) == 3)
        |      ? 'rgb(' + str(rgb[0]) + ',' + str(rgb[1]) + ',' + str(rgb[2]) + ')'
        |      : (k != null
        |          ? cel.bind(t, (double(k) - 2000.0) < 0.0 ? 0.0 : ((double(k) - 2000.0) > 4500.0 ? 1.0 : (double(k) - 2000.0) / 4500.0),
        |              'rgb(' + str(math.round(255.0 - 54.0 * t)) + ',' + str(math.round(166.0 + 60.0 * t)) + ',' + str(math.round(87.0 + 168.0 * t)) + ')')
        |          : '')))""".stripMargin
    def light(attrs: (String, Json)*): String =
      run(expr, "on", attributes = attrs.toMap, entity = "light.kitchen")

    assertEquals(
      light("rgb_color" -> Json.arr(List(255, 10, 20).map(Json.fromInt)*)),
      "rgb(255,10,20)"
    )
    assertEquals(
      light("color_temp_kelvin" -> Json.fromInt(2700)),
      "rgb(247,175,113)"
    )
    assertEquals(
      light("color_temp_kelvin" -> Json.fromInt(6500)),
      "rgb(201,226,255)"
    )
    assertEquals(
      light("color_temp_kelvin" -> Json.fromInt(1800)),
      "rgb(255,166,87)"
    )
    // A cover, a fan or an off light: `''`, so the slot's default takes over:
    // the accent, or a light's warm white.
    assertEquals(light("brightness" -> Json.fromInt(155)), "")
  }

  // Nothing stops an author writing a domain-keyed expression by hand, so the
  // fallback must still evaluate one correctly.
  test("slider fill: a hand-written domain-keyed expr still evaluates") {
    val expr =
      """cel.bind(v, {'light':'brightness','cover':'current_position'}[value.domain] in value.attr """ +
        """? value.attr[{'light':'brightness','cover':'current_position'}[value.domain]] : null, """ +
        """v != null ? str(math.round(100.0 - (double(v) - """ +
        """double({'light':1.0,'cover':0.0}[value.domain])) * 100.0 / """ +
        """(double({'light':255.0,'cover':100.0}[value.domain]) - double({'light':1.0,'cover':0.0}[value.domain])))) : '100')"""
    assertEquals(
      run(
        expr,
        "open",
        attributes = Map("current_position" -> Json.fromInt(75)),
        entity = "cover.blinds"
      ),
      "25"
    )
    assertEquals(run(expr, "off", entity = "light.kitchen"), "100")
  }

  // The simple tier (ADR 0028): a source read and its format steps are defined
  // by their idiomatic CEL spelling, and the engine's output on that spelling
  // over the hostile sweep is what the tier must render byte for byte. Where
  // the engine errors on a mistyped value and the tier renders its absent
  // form, the divergence is pinned here and documented on the step.

  private def on(part: Part, steps: Step*): ValueExpr =
    ValueExpr(Value.Entity(None, part), steps.toList)
  private def state(steps: Step*) = on(Part.State, steps*)
  private def attr(name: String, steps: Step*) = on(Part.Attr(name), steps*)
  private def text(s: String): Value.Operand = Value.Literal(Lit.Text(s))
  private def real(d: Double): Value.Operand = Value.Literal(Lit.Real(d))
  private def unit(name: String) =
    Step.WithUnit(Value.Entity(None, Part.Attr(name)))
  private def matchOf(cases: Map[String, String], otherwise: String) =
    Step.Match(cases.map((k, v) => k -> Lit.Text(v)), text(otherwise))

  /** What the renderer's evaluator makes of `shape` over `e`. */
  private def runShape(shape: ValueExpr, e: EntityState): String =
    val out = Steps.text(
      Conds.run(shape)(
        e,
        Map(e.entityId -> e),
        Evaluator.unanswered
      )
    )
    // As a slot shows it: nothing to show takes the reading's default.
    if (out.nonEmpty) out
    else shape.default.fold("")(l => Steps.text(l.raw))

  private def agree(
      shape: ValueExpr,
      cel: String,
      probes: List[EntityState]
  ): Unit = {
    val compiled = compile(cel)
    probes.foreach { e =>
      assertEquals(
        runShape(shape, e),
        Cel.run(compiled, e),
        clue = s"[$cel] state=${e.state} attrs=${e.attributes}"
      )
    }
  }

  private def es(
      state: String,
      attrs: (String, Json)*
  ): EntityState =
    EntityState("light.kitchen", state, attrs.toMap)

  private def d(v: Double): Json = Json.fromDouble(v).get

  private val percentExpr =
    "value.attr[?'brightness'].optMap(v, " +
      "str(math.round((double(v) - 1.0) * 100.0 / (255.0 - 1.0))) + ' %')" +
      ".orValue('0 %')"
  private val fillExpr =
    "value.attr[?'brightness'].optMap(v, " +
      "str(100.0 - ((double(v) - 1.0) * 100.0 / (255.0 - 1.0))))" +
      ".orValue('100') + '%'"

  test("definition: state and the guarded attr read") {
    val probes = List(
      es("on"),
      es("on", "friendly_name" -> Json.fromString("Hall")),
      es("on", "friendly_name" -> Json.fromString("")),
      es("on", "friendly_name" -> Json.fromInt(7)),
      es(
        "on",
        "friendly_name" -> Json.arr(d(3.5), d(4.0))
      ), // exotic value: both paths String.valueOf it
      es("off", "brightness" -> Json.fromInt(200))
    )
    agree(state(), "value.state", probes)
    agree(attr("brightness"), "value.attr[?'brightness']", probes)
  }

  test("definition: unit suffix, literal prefix/suffix, and the state match") {
    val probes = List(
      es("on"),
      es("on", "unit_of_measurement" -> Json.fromString("°C")),
      es("on", "unit_of_measurement" -> Json.fromString("")),
      es("21.44"),
      es("locked"),
      es("unlocking"),
      es("jammed"),
      es("")
    )
    agree(
      state(unit("unit_of_measurement")),
      "value.state + value.attr[?'unit_of_measurement'].optMap(u, ' ' + u).orValue('')",
      probes
    )
    agree(state(Step.Prefix(text("lit: "))), "'lit: ' + value.state", probes)
    agree(state(Step.Suffix(text(" W"))), "value.state + ' W'", probes)
    agree(
      state(matchOf(Map("on" -> "Open"), "Closed")),
      "cel.bind(m, {'on': 'Open'}, value.state in m ? m[value.state] : 'Closed')",
      probes
    )
    agree(
      state(matchOf(Map("locked" -> "lock/unlock"), "lock/lock")),
      "cel.bind(m, {'locked': 'lock/unlock'}, value.state in m ? m[value.state] : 'lock/lock')",
      probes
    )
    // HA's `isWaiting`: a two-armed enum would need three transforms and three
    // signals.
    agree(
      state(
        matchOf(
          Map("locking" -> "true", "unlocking" -> "true", "opening" -> "true"),
          ""
        )
      ),
      "cel.bind(m, {'locking': 'true', 'unlocking': 'true', 'opening': 'true'}, " +
        "value.state in m ? m[value.state] : '')",
      probes
    )
    agree(
      state(
        matchOf(
          Map("locked" -> "mdi-lock", "unlocked" -> "mdi-lock-open"),
          "mdi-lock-alert"
        )
      ),
      "cel.bind(m, {'locked': 'mdi-lock', 'unlocked': 'mdi-lock-open'}, " +
        "value.state in m ? m[value.state] : 'mdi-lock-alert')",
      probes
    )
    agree(
      state(matchOf(Map.empty, "n/a")),
      "cel.bind(m, {}, value.state in m ? m[value.state] : 'n/a')",
      probes
    )
  }

  test("key: a Match key cannot be forged by a separator inside a value") {
    // A Match's arity is not fixed, so its key is length-prefixed: a collision
    // would put two transforms on one signal.
    val a = state(matchOf(Map("a" -> "b:c"), "z"))
    val b = state(matchOf(Map("a:b" -> "c"), "z"))
    assertNotEquals(a.key, b.key)
    assertEquals(
      state(matchOf(Map("x" -> "1", "y" -> "2"), "z")).key,
      state(matchOf(Map("y" -> "2", "x" -> "1"), "z")).key
    )
  }

  test("divergence: the unit step treats a non-string unit as absent") {
    // The engine errors on `' ' + 5`, and its error text is not the contract;
    // the tier renders the state alone.
    val e = es("on", "unit_of_measurement" -> Json.fromInt(5))
    assertEquals(runShape(state(unit("unit_of_measurement")), e), "on")
    assert(
      Cel
        .run(
          compile(
            "value.state + ('unit_of_measurement' in value.attr ? ' ' + " +
              "value.attr['unit_of_measurement'] : '')"
          ),
          e
        )
        .startsWith("cel error:")
    )
  }

  test("divergence: an empty value takes no unit, so the default applies") {
    // CEL's spelling prints the unit alone, ` W`, for an empty state.
    val e = es("", "unit_of_measurement" -> Json.fromString("W"))
    assertEquals(runShape(state(unit("unit_of_measurement")), e), "")
    assertEquals(
      Cel.run(
        compile(
          "value.state + value.attr[?'unit_of_measurement'].optMap(u, ' ' + u).orValue('')"
        ),
        e
      ),
      " W"
    )
  }

  test(
    "definition: the slider's range percent and fill over the hostile sweep"
  ) {
    // Edges, knife edges, the full range and beyond, absent, and the string
    // form `double()` accepts: what the bench's Fill/Percent batteries swept.
    val brightnesses: List[Json] = List(
      d(-0.27), // raw = -0.5±ulp: the rounding mode's knife edge
      Json.fromInt(0), // below min: the negative arm
      Json.fromInt(1), // the min edge: exactly 0 %
      d(1.005),
      Json.fromInt(2),
      d(63.5),
      Json.fromInt(127),
      Json.fromInt(128), // exactly 50 %
      d(129.27),
      Json.fromInt(254),
      Json.fromInt(255), // the max edge: exactly 100 %
      Json.fromInt(256), // beyond max
      Json.fromString("128") // the engine's double() accepts string numbers
    )
    val probes: List[EntityState] =
      brightnesses.map(b => es("on", "brightness" -> b)) ++
        List(
          es("on"), // absent position: '0 %' / '100%'
          es("on", "brightness" -> Json.Null) // null attr is dropped as absent
        )
    // The builders' defaults (`simple.pkl`), which CEL spells as `orValue`.
    agree(
      attr("brightness", Step.Percent(real(1.0), real(255.0)))
        .copy(default = Some(Lit.Text("0 %"))),
      percentExpr,
      probes
    )
    agree(
      attr("brightness", Step.Fill(real(1.0), real(255.0)))
        .copy(default = Some(Lit.Text("100%"))),
      fillExpr,
      probes
    )
  }

  test("a state read as a number, and text that is none has no value") {
    def number(v: String) = runShape(state(Step.Number), es(v))
    assertEquals(number("21.0"), "21")
    assertEquals(number("-0.5"), "-0.5")
    List("unknown", "unavailable", "", "NaN", "12 W").foreach(v =>
      assertEquals(number(v), "", clue = v)
    )
  }

  test("definition: an item of a list, rounded, over the hostile sweep") {
    val hues = List("30.5", "0", "359.51", "0.49999999999999994", "-0.5")
    agree(
      attr("hs_color", Step.Element(0), Step.Round),
      "value.attr[?'hs_color'].optMap(hs, str(math.round(double(hs[0])))).orValue('')",
      es("on") :: hues.map(h =>
        es("on", "hs_color" -> Json.arr(d(h.toDouble), Json.fromInt(80)))
      )
    )
  }

  test("an item a list lacks, or of no list, is no value") {
    def item(at: Int, v: Json) =
      runShape(attr("x", Step.Element(at)), es("on", "x" -> v))
    val pair = Json.arr(Json.fromString("a"), Json.fromString("b"))
    assertEquals(item(1, pair), "b")
    assertEquals(item(2, pair), "")
    assertEquals(item(-1, pair), "")
    assertEquals(item(0, Json.arr()), "")
    assertEquals(item(0, Json.fromString("ab")), "")
    assertEquals(state(Step.Element(0)).typed(Nil).isLeft, true)
  }

  test("a state that is no finite number has no value in any number step") {
    val steps = List(
      Step.Number,
      Step.Round,
      Step.Duration(60.0),
      Step.Percent(real(0.0), real(1.0)),
      Step.Fill(real(0.0), real(1.0))
    )
    for {
      step <- steps
      v <- List("NaN", "Infinity", "-Infinity", "unknown")
    } assertEquals(runShape(state(step), es(v)), "", clue = (step, v))
  }

  test("a range an entity reports with no width has no value") {
    val same = es("5", "lo" -> Json.fromInt(5), "hi" -> Json.fromInt(5))
    def bound(n: String): Value.Operand = Value.Entity(None, Part.Attr(n))
    assertEquals(
      runShape(state(Step.Percent(bound("lo"), bound("hi"))), same),
      ""
    )
    assertEquals(runShape(state(Step.Fill(bound("lo"), bound("hi"))), same), "")
    assertEquals(runShape(state(Step.Duration(3600.0)), es("1e308")), "")
  }

  test("what an expression answers is of the type it was given") {
    // `validate` places a value by its type alone, so a step whose arithmetic
    // and typing part shows up as a wrong value on a page, never as an error.
    val steps = List[Step](
      Step.Prefix(text("a")),
      Step.Suffix(text("a")),
      unit("u"),
      Step.Number,
      Step.Round,
      Step.Element(0),
      Step.Percent(real(0.0), real(9.0)),
      Step.Fill(real(0.0), real(9.0)),
      Step.Duration(60.0),
      matchOf(Map("on" -> "1"), "2"),
      Step.Match(Map("on" -> Lit.Bool(true)), Value.Literal(Lit.Bool(false))),
      Step.Count,
      Step.AllOf,
      Step.AnyOf,
      Step.IndexOfTrue,
      Step.Compare(Op.Gte, real(3.0)),
      Step.Compare(Op.Eq, text("on")),
      Step.Not,
      Step.Inside("on"),
      Step.Check(List(Step.Compare(Op.Ne, text("on"))))
    )
    val bools = Value.List(
      ValueType.Bool,
      List(state(Step.Compare(Op.Eq, text("on"))), state(Step.Not))
        .filter(_.typed(Nil).isRight)
    )
    val sources = List(
      Value.Entity(None, Part.State),
      Value.Entity(None, Part.Attr("x")),
      bools
    )
    val probes = for {
      s <- List("on", "21.5", "-3", "unknown", "NaN", "")
      x <- List(
        Json.Null,
        Json.fromInt(4),
        d(0.5),
        Json.True,
        Json.fromString("on"),
        Json.arr(d(30.5), Json.fromInt(80)),
        Json.arr()
      )
    } yield es(s, "x" -> x, "u" -> Json.fromString("W"))

    def isOf(v: Any, t: ValueType): Boolean = (v, t) match
      case (null, _) | (_, ValueType.Dyn)    => true
      case (_: String, ValueType.Text)       => true
      case (_: Boolean, ValueType.Bool)      => true
      case (_: Long, ValueType.Int)          => true
      case (_: Double, ValueType.Real)       => true
      case (vs: List[?], ValueType.List(of)) => vs.forall(isOf(_, of))
      case _                                 => false

    val chains = steps.map(List(_)) ++
      (for { a <- steps; b <- steps } yield List(a, b)) ++
      (for { a <- steps; b <- steps; c <- steps } yield List(a, b, c))
    val ran = for {
      source <- sources
      chain <- chains
      e = ValueExpr(source, chain)
      t <- e.typed(Nil).toOption.toList
    } yield {
      val run = Conds.run(e)
      probes.foreach { p =>
        val v = run(p, Map(p.entityId -> p), Evaluator.unanswered)
        assert(isOf(v, t.out), clue = (e.key, p.state, p.attributes, v, t.out))
      }
      chain
    }
    // Every step ran somewhere: one that types nowhere here proves nothing.
    assertEquals(steps.filterNot(ran.flatten.toSet), Nil)
  }

  private val durationExpr =
    "cel.bind(t, int(math.round(double(value.state) * 60.0)), " +
      "t <= 0 ? '0s' " +
      ": t >= 3600 ? str(t / 3600) + 'h ' + str(t % 3600 / 60) + 'm' " +
      ": t >= 60 ? str(t / 60) + 'm' " +
      ": str(t) + 's')"

  private val minutes = state(Step.Duration(60.0))

  test("definition: a duration reading over the hostile sweep") {
    // Where a hand-rolled formatter and the engine part: each tier's first and
    // last value, the rounding knife edge, and the negative arm a stopped
    // countdown reaches.
    val readings = List(
      "-5", // overshot: clamps rather than showing a negative
      "0",
      "0.008", // 0.48s -> rounds to 0, so the clamp arm, not '0s' by luck
      "0.009", // 0.54s -> rounds to 1
      "0.5", // 30s
      "0.99", // 59.4 -> 59s, the last second-tier value
      "1", // exactly 60s -> the minute tier's first
      "1.5",
      "59", // the last minute-tier value
      "60", // exactly 3600s -> the hour tier's first, and 0 minutes
      "60.5",
      "253", // the live washer's own reading: 4h 13m
      "1439",
      "2322" // the live washer's lifetime total, in the same unit
    )
    agree(minutes, durationExpr, readings.map(es(_)))
  }

  test("definition: a duration in SECONDS is the same shape, unscaled") {
    // The scale is the whole difference between two integrations reporting the
    // same wash.
    val secondsExpr = durationExpr.replace("* 60.0", "* 1.0")
    val readings = List("0", "1", "59", "60", "3599", "3600", "15180")
    agree(state(Step.Duration(1.0)), secondsExpr, readings.map(es(_)))
  }

  test("a duration reads as a person would say it") {
    // Agreeing with CEL does not make either right; these are the readings.
    def fmt(v: String) = runShape(minutes, es(v))
    assertEquals(fmt("253"), "4h 13m")
    assertEquals(fmt("60"), "1h 0m")
    assertEquals(fmt("59"), "59m")
    assertEquals(fmt("1"), "1m")
    assertEquals(fmt("0.5"), "30s")
    assertEquals(fmt("0"), "0s")
    assertEquals(fmt("-5"), "0s")
  }

  test("divergence: a duration renders EMPTY on an unreadable state") {
    // A dishwasher between programmes reports `unknown`. `0s` would claim it
    // just finished, so the absent form is empty and the slot default takes
    // over.
    assertEquals(runShape(minutes, es("unknown")), "")
    assertEquals(runShape(minutes, es("unavailable")), "")
    assertEquals(runShape(minutes, es("")), "")
    assert(
      Cel
        .run(compile(durationExpr), es("unknown"))
        .startsWith("cel error:")
    )
  }

  test(
    "divergence: percent/fill give no value on unparseable values"
  ) {
    // The engine errors on `double("")` / `double("on")`; the tier gives no
    // value, as for an absent attribute, and the reading's default shows.
    val empty = es("on", "brightness" -> Json.fromString(""))
    val word = es("on", "brightness" -> Json.fromString("on"))
    assertEquals(
      runShape(attr("brightness", Step.Percent(real(1.0), real(255.0))), empty),
      ""
    )
    assertEquals(
      runShape(attr("brightness", Step.Fill(real(1.0), real(255.0))), word),
      ""
    )
    assert(
      Cel
        .run(compile(percentExpr), empty)
        .startsWith("cel error:")
    )
  }

  test("the key is injective across shapes and stable") {
    assertEquals(state().key, "state")
    assertEquals(attr("brightness").key, "attr:brightness")
    assertNotEquals(attr("x").key, state(unit("x")).key)
    assertNotEquals(
      attr("x", Step.Percent(real(1.0), real(2.0))).key,
      attr("x", Step.Fill(real(1.0), real(2.0))).key
    )
    assertEquals(
      attr("x", Step.Percent(real(1.0), real(255.0))).key,
      attr("x", Step.Percent(real(1.0), real(255.0))).key
    )
    // Otherwise one appliance's minutes would paint into the other's seconds.
    assertNotEquals(minutes.key, state(Step.Duration(1.0)).key)
  }

  // The wire form: every step and value is an object whose `kind` names its
  // case. A structure missing an argument, or carrying one it does not know,
  // must fail loudly, not render blank.

  private def decode(src: String) = io.circe.parser.decode[Step](src)

  private def whole(n: Long): Value.Operand = Value.Literal(Lit.Whole(n))
  private def within(lo: Long, hi: Long): List[Step] = List(
    Step.Check(List(Step.Compare(Op.Gte, whole(lo)))),
    Step.Check(List(Step.Compare(Op.Lte, whole(hi))))
  )

  test("a check passes the value through while its test holds") {
    val kept = state(within(0, 100)*).copy(default = Some(Lit.Text("none")))
    assertEquals(runShape(kept, es("50")), "50")
    assertEquals(runShape(kept, es("0")), "0")
    assertEquals(runShape(kept, es("100")), "100")
  }

  test("a failed check is no value, so the slot's default shows") {
    val kept = state(within(0, 100)*).copy(default = Some(Lit.Text("none")))
    List("101", "-1", "unknown").foreach(s =>
      assertEquals(runShape(kept, es(s)), "none", clue = s)
    )
    assertEquals(
      Conds.run(state(within(0, 100)*))(
        es("101"),
        Map.empty,
        Evaluator.unanswered
      ),
      null
    )
  }

  test("a check may test in CEL, over the value") {
    val kept = state(
      Step.Check(List(Step.Cel("value.size() > 2")))
    ).copy(default = Some(Lit.Text("short")))
    assertEquals(runShape(kept, es("abc")), "abc")
    assertEquals(runShape(kept, es("ab")), "short")
  }

  test("a check's test must end in a bool") {
    assert(
      state(Step.Check(List(Step.Count))).typed(Nil).isLeft ||
        state(Step.Check(List(Step.Prefix(text("x"))))).typed(Nil).isLeft
    )
    val bad = state(Step.Check(List(Step.Prefix(text("x")))))
    assert(bad.typed(Nil).left.exists(_.message.contains("not a bool")))
    assertEquals(
      state(Step.Check(List(Step.Compare(Op.Gte, whole(1)))))
        .typed(Nil)
        .map(_.out),
      Right(ValueType.Text)
    )
  }

  test("a check's CEL is among its expression's CELs, in order") {
    val e = state(Step.Cel("value"), Step.Check(List(Step.Cel("value != ''"))))
    assertEquals(e.cels.map(_._1), List("value", "value != ''"))
    assertEquals(e.typed(Nil).map(_.keys.size), Right(2))
  }

  test("a check is part of an expression's key") {
    assertNotEquals(
      state(within(0, 100)*).key,
      state(within(0, 99)*).key
    )
  }

  test("every step the Pkl module can spell decodes into a runtime shape") {
    // Written in two languages, so only this checks they agree; a literal,
    // since a list derived from the Scala enum would agree with itself.
    List(
      """{"kind":"Prefix","text":"x"}""",
      """{"kind":"Suffix","text":"x"}""",
      """{"kind":"WithUnit","unit":{"kind":"Entity","part":{"kind":"Attr","name":"u"}}}""",
      """{"kind":"Percent","min":1,"max":255}""",
      """{"kind":"Fill","min":1,"max":255.0}""",
      """{"kind":"Duration","scale":60}""",
      """{"kind":"Element","at":0}""",
      """{"kind":"Round"}""",
      """{"kind":"Match","cases":{"on":"Open"},"otherwise":"Closed"}""",
      """{"kind":"Cel","src":"value.state"}""",
      """{"kind":"Check","steps":[{"kind":"Compare","op":"gte","to":1}]}""",
      """{"kind":"Chart"}"""
    ).foreach { src =>
      assert(
        decode(src).isRight,
        s"$src is spellable in Pkl but does not decode"
      )
    }
  }

  test("a step outside that set, or a field it does not know, is refused") {
    assert(decode("""{"kind":"AttrOrId","attribute":"x"}""").isLeft)
    assert(decode("""{"kind":"Prefix","text":"x","literal":"y"}""").isLeft)
  }

  test("a missing argument fails the decode rather than defaulting") {
    // The typed Pkl constructors cannot produce these, which is why nothing
    // downstream would catch them.
    assert(decode("""{"kind":"Prefix"}""").isLeft, "prefix with no text")
    assert(decode("""{"kind":"Percent"}""").isLeft, "percent with no range")
    assert(
      decode("""{"kind":"Percent","min":1}""").isLeft,
      "percent with only half a range"
    )
    assert(
      decode("""{"kind":"Match","cases":{}}""").isLeft,
      "match with no otherwise"
    )
  }

  test("the decoder reads a format and a match off real JSON") {
    assertEquals(
      decode("""{"kind":"Percent","min":1,"max":255}"""),
      Right(
        Step.Percent(Value.Literal(Lit.Whole(1)), Value.Literal(Lit.Whole(255)))
      )
    )
    // `"false"` would be truthy as a Mustache section.
    assertEquals(
      decode("""{"kind":"Match","cases":{"on":true},"otherwise":false}"""),
      Right(
        Step.Match(Map("on" -> Lit.Bool(true)), Value.Literal(Lit.Bool(false)))
      )
    )
  }
}
