package fh.view.runtime

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.fetch.{FetchRequest, FetchSnapshot, Staged}
import fh.view.history.Windows
import fh.view.runtime.RendererTestOps.*

import fh.view.model.{
  Choice,
  FetchTemplate,
  Part,
  SlotRead,
  SlotType,
  CardDef,
  Dashboard,
  Ix,
  LayoutNode,
  NodeId,
  Reads,
  SignalBind,
  SignalId,
  Lit,
  Step,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.testkit.DashboardBuilders.{asComponent, st}
import fh.view.testkit.{FixtureEntity, PklFixture}
import fh.view.testkit.TestIds.given

/** Signal slots (ADR 0017). The contract is negative, so every test asserts
  * what is not on the wire as well as what is: a broken implementation still
  * updates the card, because the morph the frame should replace is still sent.
  */
class SignalSlotSuite extends ServerHarness {

  /** Declared first: a fixture reads it, and a later constructor statement
    * would still be null. It is also, hashed, the tail of the signal path it
    * produces.
    */
  private val fillPct = "str(value.attr['brightness']) + '%'"

  // Each is also, hashed, the tail of its signal path (`t` + 8 hex of SHA-256;
  // see `Renderer.transformSegment`, which hashes everything but `state`).
  private val friendlyRead =
    "'friendly_name' in value.attr ? value.attr['friendly_name'] : value.entity_id"
  private val brightnessRead =
    "'brightness' in value.attr ? value.attr['brightness'] : null"
  private val rgbRead =
    "'rgb_color' in value.attr ? value.attr['rgb_color'] : null"
  private val tintRead = "'tint' in value.attr ? value.attr['tint'] : null"

  private val gaugeMarkup = "<b>{{label}}</b><i {{{value.bind}}}>{{value}}</i>"

  private val cards = Sets.cards ++ Map("gauge" -> TestCard(gaugeMarkup))

  private def gauge(entity: String): LayoutNode.Component =
    LayoutNode.Component(
      "gauge",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal(entity)),
          "label" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some(entity), Part.Whole),
              List(Step.Cel(friendlyRead))
            )
          ),
          "value" -> TemplateSlot(
            ValueExpr(Value.Entity(Some(entity))),
            signal = Some(SignalBind.Text)
          )
        )
      )
    )

  private val dash = Dashboard(cards, gauge("sensor.a"))
  private val leaf: NodeId = "c"

  /** Keyed by what it reads, not by the node showing it (issue #134). Spelled
    * through the production derivation: written out twice, a drift would bind a
    * signal nothing patches.
    */
  private def sig(entity: String, cel: String = ""): SignalId =
    val key =
      if (cel.isEmpty) "state"
      else
        ValueExpr(
          Value.Entity(Some(entity), Part.Whole),
          List(Step.Cel(cel))
        ).key
    Renderer.signalName(leaf, "", Some(entity), key, SignalBind.Text)

  /** A two-way binding stays scoped to its node (ADR 0025). */
  private def bound(node: NodeId, slot: String): SignalId =
    Renderer.signalName(node, slot, None, "", SignalBind.Bind)

  private def at(state: String, name: String = "Hall") =
    Map("sensor.a" -> st("sensor.a", state, "friendly_name" -> name.asJson))

  extension (s: String) private def asJson = io.circe.Json.fromString(s)

  private def renderer = Renderer.create(dash)

  /** Slot values are strings on the wire; [[Patch.Signals]] is `Json` so the
    * cursor, a nested object, can merge into the same patch.
    */
  private def frame(kv: (fh.view.model.SignalId, String)*): Patch.Signals =
    Patch.Signals(kv.map { case (k, v) =>
      k -> io.circe.Json.fromString(v)
    }.toMap)

  test("the document form carries the value inline AND seeds its signal") {
    val html = renderer.renderPage(at("21.4"))
    // Inline, for a browser that will never run JavaScript.
    assert(html.contains(">21.4<"), clue = html)
    // The seed makes a Datastar client correct before any frame. Nested,
    // because `mergePatch` would store a flat `_e.sensor.a.state` as one
    // literal key that the `$_e.sensor.a.state` read never matches.
    assert(
      html.contains("data-signals=\"{_e: {sensor: {a: {state: '21.4'}}}}\""),
      clue = html
    )
    assert(html.contains("data-text=\"$_e.sensor.a.state\""), clue = html)
  }

  test("the patch form carries neither the value nor the seed") {
    val patch =
      renderer
        .renderIndependently(
          leaf,
          Shared.of(at("21.4")),
          Viewing(FetchSnapshot.empty)
        )
        .get
    assertEquals(patch.contains("21.4"), false, clue = patch)
    assertEquals(patch.contains("data-signals"), false, clue = patch)
    // A morph that dropped the binding would leave the element inert for good.
    assert(patch.contains("data-text=\"$_e.sensor.a.state\""), clue = patch)
  }

  test("x.ifSignal renders its body in both forms, and only where x is one") {
    val write =
      """<u data-on:x="{{#value.signal}}${{value.signal}} = 1{{/value.signal}}"></u>"""
    def guarded(value: TemplateSlot) = Renderer.create(
      Dashboard(
        Map("gauge" -> TestCard(gaugeMarkup + write)),
        gauge("sensor.a").copy(slots =
          Slots.values(gauge("sensor.a").valueSlots + ("value" -> value))
        )
      )
    )
    val r = guarded(gauge("sensor.a").valueSlots("value"))
    val assigned = "data-on:x=\"$_e.sensor.a.state = 1\""
    val page = r.renderPage(at("21.4"))
    assert(page.contains(assigned), clue = page)
    // The patch form withholds the value, not the name: the section stays open.
    val patch =
      r.renderIndependently(
        leaf,
        Shared.of(at("21.4")),
        Viewing(FetchSnapshot.empty)
      ).get
    assert(patch.contains(assigned), clue = patch)
    val plain =
      guarded(TemplateSlot(ValueExpr(Value.Entity(Some("sensor.a")))))
        .renderPage(at("21.4"))
    assert(plain.contains("data-on:x=\"\""), clue = plain)
  }

  test("a walk records a node's byte-slot values, never its signal slots") {
    // What a session compares a tick against: the patch form's inputs, which
    // leave a signal slot's value out (it moves by a signal frame).
    val signalled =
      renderer.renderBodyTraced(
        Shared.of(at("21.4")),
        Viewing(FetchSnapshot.empty)
      )
    val signalledId = signalled.own.keys.head
    assertEquals(
      Some(signalled.own(signalledId).values),
      renderer.byteSlotValues(
        signalledId,
        Shared.of(at("21.4")),
        FetchSnapshot.empty
      )
    )
    assert(
      !signalled.own(signalledId).values.slots.values.toList.contains("21.4"),
      clue = signalled.own(signalledId).values
    )
    val signalledPatch = renderer
      .renderIndependently(
        signalledId,
        Shared.of(at("21.4")),
        Viewing(FetchSnapshot.empty)
      )
      .get
    assert(signalled.html.contains("21.4"), clue = signalled.html)
    assertEquals(signalledPatch.contains("21.4"), false, signalledPatch)
  }

  /** What a real client starts from. */
  private def documentHolds(
      r: Renderer,
      states: Map[String, EntityState]
  ): Map[Ix, Held] =
    r.renderPageTraced(states).painted.map { case (ix, p) =>
      ix -> p.held
    }

  private def resumeFrom(
      r: Renderer,
      was: Map[String, EntityState],
      now: Map[String, EntityState]
  ): List[Addressed] = {
    resumeNow(r, List("sensor.a"), documentHolds(r, was), now, was = was)
  }

  test("a signal-only change sends a frame and NO element patch") {
    val r = renderer
    val out = resumeFrom(r, at("21.4"), at("21.5"))
    assertEquals(
      out.map(_.patch),
      List(frame(sig("sensor.a") -> "21.5")),
      clue = events(out).map(_.render)
    )
    assertEquals(elementPatches(events(out)), Nil)
  }

  test("a change to a NON-signal slot still morphs the card") {
    val r = renderer
    val out = resumeFrom(r, at("21.4"), at("21.4", name = "Landing"))
    val morphs = out.map(_.patch).collect { case m: Patch.Morph => m }
    assertEquals(morphs.size, 1, clue = events(out).map(_.render))
    assert(morphs.head.html.contains("Landing"), clue = morphs.head.html)
    assertEquals(out.map(_.patch).collect { case s: Patch.Signals => s }, Nil)
  }

  test("a frame is not re-sent for a value the client already holds") {
    val r = renderer
    assertEquals(resumeFrom(r, at("21.4"), at("21.4")), Nil)
  }

  test("a value that moved and came back is current after a resume") {
    // A -> B -> A over frames the client missed: the server keeps no signal
    // value to compare, so the frame carries today's whatever the client has.
    val r = renderer
    val viaB = resumeFrom(r, at("21.5"), at("21.4"))
    // The entity as a whole moved (it left and came back): every read hears it.
    val fromA = resumeNow(
      r,
      List("sensor.a"),
      documentHolds(r, at("21.4")),
      at("21.4")
    )
    val expected = List(frame(sig("sensor.a") -> "21.4"))
    assertEquals(viaB.map(_.patch), expected)
    assertEquals(fromA.map(_.patch), expected)
  }

  test("the document's holds suppress the first tick's morph") {
    // Seeded from the document form while the pull renders the patch form, a
    // mismatch would send one pointless morph per signal node per page load.
    val r = renderer
    val out = resumeFrom(r, at("21.4"), at("21.5"))
    assertEquals(elementPatches(events(out)), Nil)
  }

  test("two signal slots on one node share ONE data-signals attribute") {
    // A per-slot seed puts two `data-signals` on one element and the browser
    // silently keeps one, so the second slot never updates.
    val two = Dashboard(
      Map(
        "pair" -> TestCard(
          "<i {{{value.bind}}}>{{value}}</i><u {{{other.bind}}}>{{other}}</u>"
        )
      ),
      LayoutNode.Component(
        "pair",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
            "value" -> TemplateSlot(
              ValueExpr(Value.Entity(Some("sensor.a"))),
              signal = Some(SignalBind.Text)
            ),
            "other" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("sensor.a"), Part.Whole),
                List(Step.Cel(friendlyRead))
              ),
              signal = Some(SignalBind.Text)
            )
          )
        )
      )
    )
    val html = Renderer.create(two).renderPage(at("21.4"))
    assertEquals(
      "data-signals".r.findAllIn(html).size,
      1,
      clue = html
    )
    assert(
      html.contains(
        "data-signals=\"{_e: {sensor: {a: " +
          s"{state: '21.4', ${sig("sensor.a", friendlyRead).segments.last}: " +
          "'Hall'}}}}\""
      ),
      clue = html
    )
  }

  test("a member's children name their signals under the MEMBER") {
    // A member's children have no ids, so their signals ride on the member's
    // wrapper. Naming them under a child would seed a signal no element binds.
    val set = Sets.node(
      candidates = List("light.a"),
      members = Map(
        "light.a" -> Sets.Member(
          List(
            Sets.Clause(node =
              LayoutNode.Component(
                "gauge",
                Slots.values(
                  Map(
                    "entity_id" -> TemplateSlot(
                      ValueExpr.literal("light.a")
                    ),
                    "label" -> TemplateSlot(
                      ValueExpr(
                        Value.Entity(Some("light.a"), Part.Whole),
                        List(Step.Cel(friendlyRead))
                      )
                    ),
                    "value" -> TemplateSlot(
                      ValueExpr(Value.Entity(Some("light.a"))),
                      signal = Some(SignalBind.Text)
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
    val r = Renderer.create(Dashboard(cards, set))
    val states = Map("light.a" -> st("light.a", "on"))
    val html = r.renderPage(states)
    assert(html.contains("data-text=\"$_e.light.a.state\""), clue = html)
    assertEquals(
      r.signalsFor("c_light_a", Shared.of(states), FetchSnapshot.empty),
      Map(sig("light.a") -> "on")
    )
  }

  /** Everything that moves with brightness: text, two-way bind, a custom
    * property and an attribute. Any one wrong re-renders the card and the other
    * three buy nothing, so the whole set is asserted.
    */
  private val sliderish = Dashboard(
    Map(
      "slider" -> TestCard(
        """<div class="slider" style="--_end: {{fill}}" {{{fill.bind}}}>""" +
          """<span class="fh-reading" {{{state.bind}}}>{{state}}</span>""" +
          """<input type="range" value="{{value}}" {{{value.bind}}}""" +
          """ data-on:change="{{#value.signal}}@post('x/' + ${{value.signal}}){{/value.signal}}" />""" +
          """<span style="background:{{tint}}" {{{tint.bind}}}></span></div>"""
      )
    ),
    LayoutNode.Component(
      "slider",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("light.a")),
          "state" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(brightnessRead))
            ),
            signal = Some(SignalBind.Text)
          ),
          "value" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(brightnessRead))
            ),
            signal = Some(SignalBind.Bind)
          ),
          "fill" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(fillPct))
            ),
            signal = Some(SignalBind.Style("--_end"))
          ),
          "tint" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(rgbRead))
            ),
            signal = Some(SignalBind.Attr("title"))
          )
        )
      )
    )
  )

  private def lit(brightness: Int) =
    Map(
      "light.a" -> st(
        "light.a",
        "on",
        "brightness" -> io.circe.Json.fromInt(brightness),
        "rgb_color" -> "warm".asJson
      )
    )

  test("each binding kind renders its own Datastar attribute") {
    val html = Renderer.create(sliderish).renderPage(lit(40))
    // The two-way one takes the signal's name, not a `$`-read, because it
    // writes back.
    assert(
      html.contains(s"""data-text="$$${sig("light.a", brightnessRead)}""""),
      clue = html
    )
    assert(
      html.contains(s"""data-attr:title="$$${sig("light.a", rgbRead)}""""),
      clue = html
    )
    assert(
      html.contains(s"""data-style:--_end="$$${sig("light.a", fillPct)}""""),
      clue = html
    )
    // Scoped to its node: an input writes it back, and must not drive another
    // card's readout.
    assert(html.contains("""data-bind="_c__value""""), clue = html)
    assert(html.contains("--_end: 40%"), clue = html)
    assert(html.contains("""value="40""""), clue = html)
    // A canned binding cannot compose a URL, so the action names the signal.
    assert(html.contains("""@post('x/' + $_c__value)"""), clue = html)
  }

  test("every wire spelling the authoring layer emits decodes") {
    // The other end of the `components.test.pkl` fact of the same name: the
    // kinds are declared twice, Pkl's and this enum, and a spelling only one
    // accepts binds nothing, silently.
    def bind(json: String) = io.circe.parser.decode[SignalBind](json)
    assertEquals(
      List(
        """{"kind": "Text"}""",
        """{"kind": "Bind"}""",
        """{"kind": "Style", "property": "--_end"}""",
        """{"kind": "Attr", "name": "value"}""",
        """{"kind": "Class", "name": "fh-disabled"}"""
      ).map(bind(_).toOption),
      List(
        SignalBind.Text,
        SignalBind.Bind,
        SignalBind.Style("--_end"),
        SignalBind.Attr("value"),
        SignalBind.Class("fh-disabled")
      ).map(Some(_))
    )
    assert(bind("""{"kind": "Attr"}""").isLeft)
    assert(bind("""{"kind": "Attr", "name": "x", "property": "y"}""").isLeft)
  }

  // `""` sets `disabled`, so only a real `false` turns it off. Both ends are
  // pinned, the seed and the no-JS bytes, because they fail independently.
  private val boolOff: Step.Match =
    Step.Match(
      Map("unavailable" -> Lit.Bool(true)),
      Value.Literal(Lit.Bool(false))
    )

  private val boolDash = Dashboard(
    Map(
      "sw" -> TestCard(
        """<button {{#off}}disabled{{/off}} {{{off.bind}}}>go</button>"""
      )
    ),
    LayoutNode.Component(
      "sw",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("light.a")),
          "off" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), bypassUnavailable = false),
              List(boolOff)
            ),
            signal = Some(SignalBind.Attr("disabled")),
            `type` = SlotType.Bool
          )
        )
      )
    )
  )

  test("a boolean slot binds bare, and seeds an unquoted boolean") {
    val html = Renderer.create(boolDash).renderPage(lit(40))
    val s = Renderer.signalName(
      leaf,
      "",
      Some("light.a"),
      ValueExpr(
        Value.Entity(Some("light.a"), bypassUnavailable = false),
        List(boolOff)
      ).key,
      SignalBind.Text
    )
    // Bare `$sig`: the value is a real boolean, so the plugin's own `false ->
    // removeAttribute` is the whole mechanism.
    assert(html.contains(s"""data-attr:disabled="$$$s""""), clue = html)
    // Unquoted: `'false'` would seed a truthy string, and the attribute would
    // be set with JS and clear without. Asserted on the leaf segment, since the
    // seed is nested.
    assert(html.contains(s"${s.segments.last}: false"), clue = html)
    assert(!html.contains("'false'"), clue = html)
  }

  test("a false slot leaves the attribute out of the plain HTML") {
    // Mustache drives `{{#off}}` off `java.lang.Boolean`, and the string
    // "false" is truthy there, so a stringified value would leave a no-JS
    // browser with a permanently disabled button while everything above passed.
    val off = Renderer.create(boolDash).renderPage(lit(40))
    assert(!off.contains("<button disabled"), clue = off)

    val on = Renderer
      .create(boolDash)
      .renderPage(Map("light.a" -> st("light.a", "unavailable")))
    assert(on.contains("<button disabled"), clue = on)
  }

  test("a boolean slot is boolean on every read path") {
    // The `once` memo held text, so its `false` reached a section as the
    // truthy "false". A read mode says WHEN a value is read, never what it is.
    // Two plan shapes: a literal subject, and none.
    val subjects = List(
      "literal" -> Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal("light.a"))
      ),
      "none" -> Map.empty[String, TemplateSlot]
    )
    // Of these, only a `once` slot may be read as `.jsValue` (`readErrors`).
    def dash(reads: Reads, subject: Map[String, TemplateSlot]): Dashboard =
      val read =
        if reads == Reads.Once then """ data-r="{{{on.jsValue}}}"""" else ""
      Dashboard(
        Map(
          "flag" -> TestCard(
            s"""<i{{#on}} class="on"{{/on}}$read></i>"""
          )
        ),
        LayoutNode.Component(
          "flag",
          Slots.values(
            subject + ("on" -> TemplateSlot(
              ValueExpr(
                Value.Entity(
                  Some("light.a"),
                  reads = reads,
                  bypassUnavailable = false
                ),
                List(boolOff)
              ),
              `type` = SlotType.Bool
            ))
          )
        )
      )
    for
      reads <- Reads.values.toList
      (shape, subject) <- subjects
    do
      val clue = s"reads=$reads subject=$shape"
      val off = Renderer.create(dash(reads, subject)).renderPage(lit(40))
      assert(!off.contains("""<i class="on""""), clue = s"$clue\n$off")
      assert(!off.contains("'false'"), clue = s"$clue\n$off")
      val on = Renderer
        .create(dash(reads, subject))
        .renderPage(Map("light.a" -> st("light.a", "unavailable")))
      assert(on.contains("""<i class="on""""), clue = s"$clue\n$on")
  }

  test(
    "a page load holds structure's seeds, so its first frame sends what moved"
  ) {
    // Structure has no bytes of its own, but its wrapper seeds its
    // signals like any node's. Left out of the page's holds, the first frame
    // after a load re-sent every value the client already had.
    val boxed = Dashboard(
      Map(
        "box" -> TestCard(
          """<div><b {{{state.bind}}}>{{state}}</b><i {{{bright.bind}}}>{{bright}}</i>{{{children}}}</div>""",
          regions = Set("children")
        ),
        "plain" -> TestCard("<p>x</p>")
      ),
      LayoutNode.Component(
        "box",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(ValueExpr.literal("light.a")),
            "state" -> TemplateSlot(
              ValueExpr(Value.Entity(Some("light.a"))),
              signal = Some(SignalBind.Text)
            ),
            "bright" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("light.a"), Part.Whole),
                List(Step.Cel(brightnessRead))
              ),
              signal = Some(SignalBind.Text)
            )
          )
        ) ++ Slots.kids(LayoutNode.Component("plain", Slots.values(Map.empty)))
      )
    )
    val r = Renderer.create(boxed)
    val holds = r.renderPageHolds(
      Sink.buffer(r.pageBytesHint),
      Shared.of(lit(40)),
      Viewing(FetchSnapshot.empty)
    )
    val out = resumeNow(
      r,
      List("light.a"),
      holds,
      lit(41),
      was = lit(40)
    )
    assertEquals(
      out.map(_.patch),
      List(frame(sig("light.a", brightnessRead) -> "41"))
    )
  }

  test("a brightness tick moves four values and sends no element patch") {
    val r = Renderer.create(sliderish)
    val out = resumeNow(
      r,
      List("light.a"),
      r.renderPageTraced(lit(40)).painted.map { case (ix, p) =>
        ix -> p.held
      },
      lit(41),
      was = lit(40)
    )
    assertEquals(
      out.map(_.patch),
      List(
        frame(
          sig("light.a", brightnessRead) -> "41",
          bound(leaf, "value") -> "41",
          sig("light.a", fillPct) -> "41%"
        )
      ),
      clue = events(out).map(_.render)
    )
    assertEquals(elementPatches(events(out)), Nil)
  }

  /** The signal values sent when `moved` goes from 1 to 2 and the fetch's key
    * is `ticked`, on one card with three signals: sensor.a's state, a CEL over
    * the input sensor.b, and a CEL over the inputs sensor.c and a fetch of
    * sensor.a's history.
    */
  private def sentByInputs(
      moved: Option[String],
      ticked: Boolean
  ): Set[String] = {
    val history = FetchTemplate("sensor.a", Choice.Fixed(Windows.day))
    def state(id: String) = ValueExpr(Value.Entity(Some(id)))
    def text(value: ValueExpr) =
      TemplateSlot(value, signal = Some(SignalBind.Text))
    val r = Renderer.create(
      Dashboard(
        Map(
          "three" -> TestCard(
            List("own", "input", "fetched")
              .map(s => s"<i {{{$s.bind}}}>{{$s}}</i>")
              .mkString
          )
        ),
        LayoutNode.Component(
          "three",
          Slots.values(
            Map(
              "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
              "own" -> text(state("sensor.a")),
              "input" -> text(
                ValueExpr(Value.Cel("'b=' + b", Map("b" -> state("sensor.b"))))
              ),
              "fetched" -> text(
                ValueExpr(
                  Value.Cel(
                    "'c=' + c + ' of ' + string(size(past))",
                    Map(
                      "c" -> state("sensor.c"),
                      "past" -> ValueExpr(Value.Fetch(history))
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
    val was = List("sensor.a", "sensor.b", "sensor.c")
      .map(id => id -> st(id, "1"))
      .toMap
    val read =
      SlotRead(FetchRequest.History("sensor.a", Windows.day), Step.Json)
    resumeNow(
      r,
      moved.toList,
      Map.empty,
      moved.fold(was)(m => was.updated(m, st(m, "2"))),
      was = was,
      fetched = FetchSnapshot.of(
        Map(read -> Staged(1L, """{"points":[[0,0.0],[60000,1.0]]}"""))
      ),
      ticked = Option.when(ticked)(read.key).toList
    ).map(_.patch)
      .collect { case Patch.Signals(values) => values.values }
      .flatten
      .flatMap(_.asString)
      .toSet
  }

  private def sentByInputs(moved: String): Set[String] =
    sentByInputs(Some(moved), ticked = false)

  test("a CEL signal is sent when an input of its own moves") {
    // The fetch is of sensor.a, but the signal reading it is not sent for
    // sensor.a: a moved answer is its own key.
    assertEquals(sentByInputs("sensor.a"), Set("2"))
    assertEquals(sentByInputs("sensor.b"), Set("b=2"))
    assertEquals(sentByInputs("sensor.c"), Set("c=2 of 2"))
  }

  test("a CEL signal reading a fetch is sent when the fetch's key ticks") {
    assertEquals(sentByInputs(None, ticked = true), Set("c=1 of 2"))
  }

  /** Nothing on the card paints it; only the click expression reads it (ADR
    * 0017).
    */
  private val lockService =
    "value.state == 'locked' ? 'lock/unlock' : 'lock/lock'"

  /** The template never learns which tier filled `service`. */
  private val lockCard = TestCard(
    """<article data-on:click="@post('a/' + {{{service.jsValue}}})">""" +
      """<span {{{state.bind}}}>{{state}}</span></article>"""
  )

  private def tile(service: TemplateSlot) = Dashboard(
    Map("lock" -> lockCard),
    LayoutNode.Component(
      "lock",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("lock.front")),
          "state" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("lock.front"), Part.Whole),
              List(Step.Cel("value.state"))
            ),
            signal = Some(SignalBind.Text)
          ),
          "service" -> service
        )
      )
    )
  )

  private val lockish = tile(
    TemplateSlot(
      ValueExpr(
        Value.Entity(Some("lock.front"), Part.Whole),
        List(Step.Cel(lockService))
      ),
      signal = Some(SignalBind.Handler)
    )
  )

  private def lock(state: String) =
    Map("lock.front" -> st("lock.front", state))

  test("one template serves a literal service and a signalled one") {
    val static = Renderer
      .create(tile(TemplateSlot(ValueExpr.literal("light/toggle"))))
      .renderPage(lock("locked"))
    assert(static.contains("""@post('a/' + 'light/toggle')"""), clue = static)
    assert(!static.contains("light/toggle'}"), clue = static)

    val live = Renderer.create(lockish).renderPage(lock("locked"))
    assert(
      live.contains(s"""@post('a/' + $$${sig("lock.front", lockService)})"""),
      clue = live
    )
  }

  test("a handler signal binds nothing, and the service leaves the bytes") {
    val html = Renderer.create(lockish).renderPage(lock("locked"))
    // Every other kind emits an attribute, so a `data-*` here would mean the
    // wrong kind.
    assert(!html.contains("""data-attr:service"""), clue = html)
    assert(
      !html.contains(s"""data-text="$$${sig("lock.front", lockService)}"""),
      clue = html
    )
    // The service is in the seed, for a correct first paint (ADR 0017), and
    // only there: the element is byte-identical either way, which keeps it in
    // the identity cache.
    def click(s: String): String =
      Renderer
        .create(lockish)
        .renderPage(lock(s))
        .split("data-on:click=", 2)(1)
        .takeWhile(_ != '>')
    assertEquals(click("locked"), click("unlocked"), clue = html)
  }

  test("locking moves the service signal and sends NO element patch") {
    val r = Renderer.create(lockish)
    val out = resumeNow(
      r,
      List("lock.front"),
      r.renderPageTraced(lock("locked")).painted.map { case (ix, p) =>
        ix -> p.held
      },
      lock("unlocked"),
      was = lock("locked")
    )
    assertEquals(
      out.map(_.patch),
      List(
        frame(
          sig("lock.front", "value.state") -> "unlocked",
          sig("lock.front", lockService) -> "lock/lock"
        )
      ),
      clue = events(out).map(_.render)
    )
    // The claim the design rests on: with the URL in the element, every
    // lock/unlock repainted the tile.
    assertEquals(elementPatches(events(out)), Nil)
  }

  /** A bare container over two signal leaves, so the leaves are the patch units
    * and a merge has to reach both.
    */
  private val twoNodes = Dashboard(
    cards + ("col" -> TestCard(
      "<div>{{{children}}}</div>",
      regions = Set("children")
    )),
    LayoutNode.Component(
      "col",
      slots = Slots.kids(gauge("sensor.a"), gauge("sensor.b"))
    )
  )

  /** The shape issue #134 was opened on. */
  private val twiceOver = Dashboard(
    cards + ("col" -> TestCard(
      "<div>{{{children}}}</div>",
      regions = Set("children")
    )),
    LayoutNode.Component(
      "col",
      slots = Slots.kids(gauge("sensor.a"), gauge("sensor.a"))
    )
  )

  test("one entity on two nodes is ONE signal, carried once") {
    // Node-scoped names made these two signals, equal forever, riding every
    // frame twice.
    val r = Renderer.create(twiceOver)
    val out =
      resumeNow(
        r,
        List("sensor.a"),
        documentHolds(r, at("21.4")),
        at("21.5"),
        was = at("21.4")
      )
    assertEquals(
      out.map(_.patch),
      List(frame(sig("sensor.a") -> "21.5")),
      clue = events(out).map(_.render)
    )
    assertEquals(elementPatches(events(out)), Nil)
    val html = r.renderPage(at("21.4"))
    assertEquals(
      "data-text=\"\\$_e\\.sensor\\.a\\.state\"".r.findAllIn(html).size,
      2,
      clue = html
    )
  }

  test(
    "issue #134's frame: one entity in three places, nine slots, three entries"
  ) {
    // #134's measurement: one light in three places through the same transforms
    // was 9 entries under node-scoped names, of which 3 were distinct.
    val trio = Map(
      "trio" -> TestCard(
        "<i {{{state.bind}}}>{{state}}</i><b {{{fill.bind}}}></b>" +
          "<u {{{tint.bind}}}></u>"
      ),
      "col" -> TestCard(
        "<div>{{{children}}}</div>",
        regions = Set("children")
      )
    )
    def place = LayoutNode.Component(
      "trio",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("light.a")),
          "state" -> TemplateSlot(
            ValueExpr(Value.Entity(Some("light.a"))),
            signal = Some(SignalBind.Text)
          ),
          "fill" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(fillPct))
            ),
            signal = Some(SignalBind.Style("--_end"))
          ),
          "tint" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("light.a"), Part.Whole),
              List(Step.Cel(rgbRead))
            ),
            signal = Some(SignalBind.Attr("title"))
          )
        )
      )
    )
    val r = Renderer.create(
      Dashboard(
        trio,
        LayoutNode.Component(
          "col",
          slots = Slots.kids(place, place, place)
        )
      )
    )
    // All three readings move; a fixture where only one moved would prove
    // nothing about sharing.
    def lightAt(bright: Int, state: String, rgb: String) =
      Map(
        "light.a" -> st(
          "light.a",
          state,
          "brightness" -> io.circe.Json.fromInt(bright),
          "rgb_color" -> rgb.asJson
        )
      )
    val out = resumeNow(
      r,
      List("light.a"),
      documentHolds(r, lightAt(40, "on", "warm")),
      lightAt(41, "dim", "cool"),
      was = lightAt(40, "on", "warm")
    )
    val entries = out.map(_.patch).collect { case s: Patch.Signals => s.values }
    assertEquals(entries.map(_.size), List(3), clue = entries)
    assertEquals(elementPatches(events(out)), Nil)
  }

  test("a fill seeds an entity the page has never shown") {
    // Why the seed cannot move to one document-level `data-signals`: a case
    // can introduce an entity nothing on the page reads, so no frame is coming
    // and the fill's own bytes are the only way to make it correct (ADR 0017).
    val tabs = PklFixture.shape(
      """card = (c.tabs) { tabs { ["A"] { t.hole("a") } ["B"] { t.hole("b") } } }"""
    )
    val r = Renderer.create(
      Dashboard(
        cards ++ tabs.cards,
        tabs.fill("a" -> gauge("sensor.a"), "b" -> gauge("sensor.unseen"))
      )
    )
    val states = at("21.4") ++
      Map(
        "sensor.unseen" -> st(
          "sensor.unseen",
          "7",
          "friendly_name" -> "New".asJson
        )
      )
    val page = r.renderPage(states)
    assertEquals(page.contains("sensor.unseen"), false, clue = page)
    val fill = r
      .renderCaseTraced(
        "c_panel_0",
        1,
        Shared.of(states),
        Viewing(FetchSnapshot.empty)
      )
      .map(_._2.html)
      .get
    assert(fill.contains("data-text=\"$_e.sensor.unseen.state\""), clue = fill)
    assert(
      fill.contains("data-signals=\"{_e: {sensor: {unseen: {state: '7'"),
      clue = fill
    )
  }

  private def both(a: String, b: String) =
    Map(
      "sensor.a" -> st("sensor.a", a, "friendly_name" -> "A".asJson),
      "sensor.b" -> st("sensor.b", b, "friendly_name" -> "B".asJson)
    )

  test("a frame MERGES every node the batch touched") {
    // `signalFrame` collects across all candidates, so two entities moving in
    // one HA frame are one frame.
    val r = Renderer.create(twoNodes)
    val held = r.renderPageTraced(both("1", "2")).painted.map { case (ix, p) =>
      ix -> p.held
    }
    val out =
      resumeNow(
        r,
        List("sensor.a", "sensor.b"),
        held,
        both("9", "8"),
        was = both("1", "2")
      )
    assertEquals(
      out.map(_.patch),
      List(
        frame(
          sig("sensor.a") -> "9",
          sig("sensor.b") -> "8"
        )
      ),
      clue = events(out).map(_.render)
    )
  }

  test("coalesced versions collapse to one frame carrying the LATEST value") {
    // Versions landing mid-render collapse into one pull. Safe because the pull
    // reads the keys since `position`, and a key holds no value, so a frame
    // renders the current snapshot.
    val r = renderer
    val out = resumeNow(
      r,
      List("sensor.a", "sensor.a"),
      documentHolds(r, at("21.4")),
      at("21.6"), // where it ended up, two moves later
      was = at("21.4")
    )
    assertEquals(
      out.map(_.patch),
      List(frame(sig("sensor.a") -> "21.6")),
      clue = events(out).map(_.render)
    )
  }

  private def fixture(states: Map[String, EntityState])(id: String) =
    FixtureEntity(id, states(id).state, states(id).attributes)

  test(
    "three frames over two nodes, then ONE pull: one event, both nodes"
  ) {
    // Three versions reach the log before this session pulls, two for the same
    // node: one pull must merge across versions and across nodes.
    live(twoNodes, both("21.4", "44")) { ts =>
      for {
        v <- ts.viewer()
        // HA sends every attribute on a change, the name the label reads
        // included.
        _ <- ts.record(fixture(both("21.5", "44"))("sensor.a"))
        _ <- ts.record(fixture(both("21.6", "44"))("sensor.a"))
        _ <- ts.record(fixture(both("21.6", "48"))("sensor.b"))
        first <- v.pull
        sent <- v.session.state.map(_.sent)
        again <- v.pull
      } yield {
        // `sensor.a` appears once despite moving twice.
        assertEquals(
          first.map(_.data),
          List(
            Some(
              s"""signals {"_cursor":{"send":${sent.store},"own":${sent.own}},"_e":{"sensor":""" +
                """{"a":{"state":"21.6"},"b":{"state":"48"}}}}"""
            )
          ),
          clue = first.map(_.render)
        )
        assertEquals(again, Nil)
      }
    }
  }

  test("a signal-only change in a send the page missed sends no HTML") {
    live(twoNodes, both("21.4", "44")) { ts =>
      for {
        // A page loaded before the dashboard's step watches its fields is owed
        // all of them again, HTML included.
        _ <- ts.awaitChangeSubscribers(1)
        doc <- ts.load()
        // Always echoing the document's number: what it is sent never arrives.
        connect = ts.get(doc.stream).flatMap(sseFrom(_)(isCursor))
        _ <- connect
        _ <- ts.record(fixture(both("21.5", "44"))("sensor.a"))
        _ <- connect
        back <- connect
      } yield {
        assertEquals(back.flatMap(_.elements), Nil)
        assert(back.flatMap(_.signals).exists(_.contains("21.5")), clue = back)
      }
    }
  }

  test("the cursor merges into a signals-only batch, and not past a morph") {
    // `encode` merges adjacent signal patches, and the cursor rides as a patch,
    // so a value tick is one event.
    val values = frame(sig("sensor.a") -> "21.5")
    val cursor = Server.cursorPatch(Reached(4L, 1L))
    assertEquals(
      Patches.encode(List(Addressed(values), Addressed(cursor))).map(_.data),
      List(
        Some(
          """signals {"_cursor":{"send":4,"own":1},""" +
            """"_e":{"sensor":{"a":{"state":"21.5"}}}}"""
        )
      )
    )
    // Echoing the cursor claims to have applied what came before it, so it must
    // not overtake a morph (ADR 0011).
    val withMorph = Patches.encode(
      List(
        Addressed(values),
        Addressed(Patch.Morph("<div id=\"c\"></div>")),
        Addressed(cursor)
      )
    )
    assertEquals(withMorph.size, 3, clue = withMorph.map(_.render))
    assertEquals(withMorph.last.data, Some(cursor.toSse.data.get))
  }

  test("a member leaving sends the remove and NO signal for it") {
    // A `Gone` is not a candidate, so nothing is sent for a departed value. The
    // client's store keeps it, which is safe: a member returning with the same
    // value reads a correct store, and a different value is a difference the
    // record sees. The leak is bounded, since a set's candidates are static
    // (ADR 0003).
    def member(id: String) = LayoutNode.Component(
      "gauge",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal(id)),
          "label" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some(id), Part.Whole),
              List(Step.Cel(friendlyRead))
            )
          ),
          "value" -> TemplateSlot(
            ValueExpr(Value.Entity(Some(id))),
            signal = Some(SignalBind.Text)
          )
        )
      )
    )
    // Two candidates: one leaving an otherwise empty set takes the wholesale
    // refill path instead.
    val set = Sets.node(
      candidates = List("light.a", "light.b"),
      members = List("light.a", "light.b").map { id =>
        id -> Sets.Member(
          List(Sets.Clause(when = Some(isOn), node = member(id)))
        )
      }.toMap
    )
    val r = Renderer.create(Dashboard(cards, set))
    val on =
      Map("light.a" -> st("light.a", "on"), "light.b" -> st("light.b", "on"))
    val gone = on.updated("light.a", st("light.a", "off"))
    val held = r.renderPageTraced(on).claims
    val out = resumeNow(r, List("light.a"), held, gone, was = on)
    assertEquals(
      out.map(_.patch.toSse),
      List(Datastar.remove(r.elementId("c_light_a").selector)),
      clue = events(out).map(_.render)
    )
  }

  // Validation: both failures are otherwise silent.

  test("a card that never places the binding is rejected") {
    val unbound = Dashboard(
      Map("gauge" -> TestCard("<i>{{value}}</i>")),
      LayoutNode.Component(
        "gauge",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
            "value" -> TemplateSlot(
              ValueExpr(Value.Entity(Some("sensor.a"))),
              signal = Some(SignalBind.Text)
            )
          )
        )
      )
    )
    assertEquals(
      unbound.validate(),
      List(
        "c: card 'gauge' has slot 'value' marked as a signal slot, but no " +
          "part of its template places {{{value.bind}}} — the value would " +
          "stop updating"
      )
    )
  }

  test("a handler slot is rejected unless the card READS it") {
    def card(tpl: String) = Dashboard(
      Map("t" -> TestCard(tpl)),
      LayoutNode.Component(
        "t",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(ValueExpr.literal("lock.front")),
            "service" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("lock.front"), Part.Whole),
                List(Step.Cel(lockService))
              ),
              signal = Some(SignalBind.Handler)
            )
          )
        )
      )
    )
    // There is no binding to place, so the `.bind` rule cannot be what checks
    // it.
    assertEquals(
      card("""<i data-on:click="@post('a')"></i>""").validate(),
      List(
        "c: card 't' never reads slots: service — its template names none " +
          "of them; drop them",
        "c: card 't' has slot 'service' marked as a signal slot, but no part " +
          "of its template places {{{service.jsValue}}} or {{service.signal}} " +
          "— the value would stop updating"
      )
    )
    // `.jsValue` is for composing a URL, `.signal` the bare name for anything
    // else.
    assertEquals(card("""<i x="{{{service.jsValue}}}"></i>""").validate(), Nil)
    assertEquals(
      card(
        """<i x="{{#service.signal}}${{service.signal}}{{/service.signal}}"></i>"""
      ).validate(),
      Nil
    )
  }

  test("a live non-signal slot cannot be read as a JS expression") {
    // A live value has no answer before the paint, and refusing it is the rule:
    // it would move the element's bytes every tick.
    val bad = Dashboard(
      Map(
        "t" -> TestCard(
          """<i x="{{{service.jsValue}}}"></i>"""
        )
      ),
      LayoutNode.Component(
        "t",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(ValueExpr.literal("lock.front")),
            "service" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("lock.front"), Part.Whole),
                List(Step.Cel(lockService))
              )
            )
          )
        )
      )
    )
    assertEquals(
      bad.validate(),
      List(
        "c: card 't' reads slot 'service' as {{{service.jsValue}}}, but the " +
          "slot is live and not a signal — its value moves in the element's " +
          "bytes, so make it a signal slot or a literal"
      )
    )
  }

  test("a constant literal cannot be a signal slot") {
    val constant = Dashboard(
      cards,
      LayoutNode.Component(
        "gauge",
        Slots.values(
          Map(
            "label" -> TemplateSlot(ValueExpr.literal("Hall")),
            "value" -> TemplateSlot(
              ValueExpr.literal("21.4"),
              signal = Some(SignalBind.Text)
            )
          )
        )
      )
    )
    assertEquals(
      constant.validate(),
      List(
        "c: slot 'value' is a constant literal and cannot be a signal slot " +
          "— a value that never moves has nothing to patch"
      )
    )
  }

  test("the subject slot must be a literal") {
    // `entity_id` names the entity Pkl gives every other slot, so it cannot
    // move: as a signal it would move in the browser alone, and the server
    // would keep resolving against the old entity.
    val subject = Dashboard(
      Map(
        "gauge" -> TestCard(
          "<i {{{entity_id.bind}}}>{{value}}</i>"
        )
      ),
      LayoutNode.Component(
        "gauge",
        Slots.values(
          Map(
            "entity_id" -> TemplateSlot(
              ValueExpr(
                Value.Entity(Some("sensor.a"), Part.Whole),
                List(Step.Cel("value.state"))
              ),
              signal = Some(SignalBind.Text)
            ),
            "value" -> TemplateSlot(
              ValueExpr(Value.Entity(Some("sensor.a")))
            )
          )
        )
      )
    )
    assertEquals(
      subject.validate(),
      List(
        "c: slot 'entity_id' must be a literal — it names the entity the " +
          "card's other slots read, which is a build-time fact"
      )
    )
  }

  /** Structure is never a patch target, but a signal is not bytes. Both halves
    * are asserted, validate accepting it and `signalsFor` updating it, because
    * either alone is a silent failure: the seed would be written once and never
    * updated.
    */
  private val structural = Dashboard(
    cards + ("frame" -> TestCard(
      "<section {{{tint.bind}}}>{{{body}}}</section>",
      regions = Set("body")
    )),
    LayoutNode.Component(
      "frame",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
          "tint" -> TemplateSlot(
            ValueExpr(
              Value.Entity(Some("sensor.a"), Part.Whole),
              List(Step.Cel(tintRead))
            ),
            signal = Some(SignalBind.Style("background"))
          )
        )
      ) ++ Slots.nodes(Map("body" -> List(gauge("sensor.a"))))
    )
  )

  private def tinted(tint: String, value: String = "21.4") =
    Map(
      "sensor.a" -> st(
        "sensor.a",
        value,
        "friendly_name" -> "Hall".asJson,
        "tint" -> tint.asJson
      )
    )

  test("a signal slot on a structural card is accepted") {
    assertEquals(structural.validate(), Nil)
  }

  test("a live BYTES slot on a structural card is still rejected") {
    // The half the rule still owns: `tint` as bytes could only reach the DOM by
    // patching the section, carrying the region's content with it.
    val bytes = structural.copy(card =
      structural.card.asComponent
        .copy(slots =
          Slots.values(
            Map(
              "entity_id" -> TemplateSlot(ValueExpr.literal("sensor.a")),
              "tint" -> TemplateSlot(
                ValueExpr(
                  Value.Entity(Some("sensor.a"), Part.Whole),
                  List(Step.Cel(tintRead))
                )
              )
            )
          )
        )
    )
    assert(
      bytes.validate().exists(_.contains("as BYTES")),
      clue = bytes.validate()
    )
  }

  test("structure seeds its signal on its own cell wrapper") {
    val html = Renderer.create(structural).renderPage(tinted("red"))
    assert(
      html.contains(
        "data-signals=\"{_e: {sensor: {a: " +
          s"{${sig("sensor.a", tintRead).segments.last}: 'red'}}}}\""
      ),
      clue = html
    )
    assert(
      html.contains(
        s"data-style:background=\"$$${sig("sensor.a", tintRead)}\""
      ),
      clue = html
    )
  }

  test("a change to structure's signal sends a frame and patches nothing") {
    val r = Renderer.create(structural)
    val holds = documentHolds(r, tinted("red"))
    val out =
      resumeNow(r, List("sensor.a"), holds, tinted("blue"), was = tinted("red"))
    assertEquals(
      out.map(_.patch),
      List(frame(sig("sensor.a", tintRead) -> "blue")),
      clue = events(out).map(_.render)
    )
    assertEquals(elementPatches(events(out)), Nil)
  }
}
