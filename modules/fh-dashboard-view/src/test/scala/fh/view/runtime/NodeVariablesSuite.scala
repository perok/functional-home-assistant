package fh.view.runtime

import fh.view.history.{HistoryFetch, HistoryRequest}
import fh.view.runtime.decide.{Shared, VarKey, Viewing}
import fh.view.runtime.homeassistant.EntityState
import fh.view.runtime.render.{Renderer, VarEnv}
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.DashboardBuilders

import fh.view.testkit.TestCard
import fh.view.testkit.PklFixture
import io.github.iltotore.iron.autoRefine
import fh.view.model.*
import fh.view.history.{ChartStyle, Window, Windows}
import fh.view.fetch.{FetchSnapshot, Staged}
import io.circe.parser.decode
import fh.view.testkit.DashboardBuilders.declared

/** Node variables (issue #209): a node declares a named choice, a descendant
  * reads it by name, and the chain decides which declaration wins. A render
  * resolves every fetch before the walk, which needs the input set enumerable
  * from the tree, so "an undeclared reference is a build error" is the
  * load-bearing assertion.
  */
class NodeVariablesSuite extends munit.FunSuite {

  private val chartCard = TestCard(
    "<div>{{{chart}}}</div>"
  )
  private val plainCard = TestCard("<span>{{name}}</span>")
  private val boxCard = TestCard(
    "<div>{{{children}}}</div>",
    regions = Set("children")
  )

  private val chosen: Choice[Window] =
    DashboardBuilders.chosenBy("window", Windows.presets)

  private def chartSlot(param: Choice[Window] = chosen) =
    TemplateSlot(
      ValueExpr(
        Value.Fetch(HistoryFetch("sensor.t", param)),
        List(Step.Chart(ChartStyle(width = 600)))
      ),
      `type` = SlotType.TextRaw
    )

  private def chartNode(param: Choice[Window] = chosen) =
    LayoutNode.Component(
      "chart",
      slots = Slots.values(Map("chart" -> chartSlot(param)))
    )

  private def box(
      vars: Map[String, String],
      kids: LayoutNode*
  ): LayoutNode.Component =
    LayoutNode.Component(
      "box",
      slots = Slots.kids(kids*),
      vars = declared(vars.toList*)
    )

  /** Named, so a test about addressing a choice does not depend on position. */
  private def named(
      id: String,
      vars: Map[String, String],
      kids: LayoutNode*
  ): LayoutNode.Component =
    box(vars, kids*).copy(id = Some(id))

  private def dash(root: LayoutNode) =
    Dashboard(
      cards = Sets.cards ++ Map(
        "chart" -> chartCard,
        "plain" -> plainCard,
        "box" -> boxCard
      ),
      card = root
    )

  /** Each read's preset key, so a test reads as the values a viewer picks. */
  private def windowOf(reads: List[SlotRead]): List[String] =
    reads.map(r =>
      Windows.presets
        .collectFirst {
          case (k, w) if r.fetch == HistoryRequest("sensor.t", w) => k
        }
        .getOrElse(fail(s"not a preset: ${r.fetch}"))
    )

  test("a reference resolves to the nearest declaring ancestor's value") {
    val d = dash(box(Map("window" -> "7d"), chartNode()))
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)), List("7d"))
  }

  test("a node that declares nothing is TRANSPARENT to the chain") {
    // An intermediate container need not know a variable exists: the scope is
    // threaded, and a node with no declaration adds nothing.
    val d = dash(
      box(
        Map("window" -> "30d"),
        box(Map.empty, box(Map.empty, chartNode()))
      )
    )
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)), List("30d"))
  }

  test("a nested declaration SHADOWS for its own subtree, and only that") {
    // One control over three charts, one differing: what makes ancestor-chain
    // resolution load-bearing.
    val d = dash(
      box(
        Map("window" -> "24h"),
        chartNode(),
        box(Map("window" -> "1h"), chartNode())
      )
    )
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)).sorted, List("1h", "24h"))
  }

  test("no node declares a variable the page itself sets") {
    Dashboard.PageVars.foreach(name =>
      assertEquals(
        dash(box(Map(name -> "x"))).validate(),
        List(
          s"c: the variable '$name' is one the page itself sets — name it " +
            "something else"
        )
      )
    )
  }

  test(
    "a declaration that is not shadowed keeps its name for every node below"
  ) {
    val kept = Dashboard.Declaration("window", Some("24h"), shadowable = false)
    def under(inner: LayoutNode) = dash(
      LayoutNode.Component(
        "box",
        slots = Slots.kids(inner, box(Map("window" -> "1h"))),
        vars = List(kept),
        id = Some("top")
      )
    )
    assertEquals(
      under(box(Map.empty, box(Map("window" -> "1h")))).validate(),
      List
        .fill(2)(
          "the variable 'window' is declared by 'top' above, which no node " +
            "below may declare again — name it something else"
        )
        .zip(List("top_0_0", "top_1"))
        .map((m, at) => s"$at: $m")
    )
    // The page's `popups` is one, so a card cannot hide it from its openers.
    val errs = PklFixture
      .snippet(
        """card = (c.column) { vars { c.variable("popups").defaultingTo("x") } }
          |""".stripMargin
      )
      .validate()
    assert(errs.exists(_.contains("'popups' is declared by 'root'")), errs)
  }

  test("a node's own declaration is in scope for its own slots") {
    val d = dash(
      LayoutNode.Component(
        "chart",
        slots = Slots.values(Map("chart" -> chartSlot())),
        vars = declared("window" -> "7d")
      )
    )
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)), List("7d"))
  }

  test("a written-down window reads no variable at all") {
    // It has nowhere for a write to land, so nothing has to refuse one.
    val t = Option(chartSlot(Choice.Fixed(Windows.day)).expr.source).collect {
      case Value.Fetch(f) => f
    }.get
    assertEquals(t.variables, Nil)
    assertEquals(
      t.resolve(FetchTemplate.atDeclared(Map("window" -> Some("7d")))),
      Some(HistoryRequest("sensor.t", Windows.day))
    )
  }

  test("a reference with no declarer is a build error naming both") {
    val errs = dash(box(Map.empty, chartNode())).validate()
    assertEquals(errs.size, 1, clue = errs)
    assert(errs.head.contains("'window'"), clue = errs.head)
    assert(errs.head.contains("no ancestor declares"), clue = errs.head)
    // The node, so an author can find it.
    assert(errs.head.startsWith("c_0:"), clue = errs.head)
  }

  test("a declaration is a NAME and a value, and nothing else is checked") {
    // What a variable may hold is its readers' question; a declaration alone
    // can only get its name wrong.
    val d = dash(box(Map("window" -> "24h"), chartNode()))
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)), List("24h"))
  }

  test("a name that is not a plain token is refused where it is WRITTEN") {
    // Checked at the declaration, so a broken name cannot sit silent until
    // referenced. A token, since it is spelled into signal names and the URL
    // mirror.
    val errs =
      dash(
        box(Map("my window" -> "24h"), chartNode(Choice.Fixed(Windows.hour)))
      )
        .validate()
    assertEquals(errs.size, 1, clue = errs)
    assert(errs.head.contains("'my window'"), clue = errs.head)
    assert(errs.head.contains("plain name"), clue = errs.head)
  }

  test("a declared value the table has no option for is a build error") {
    // The build checks what the dashboard asks before anybody chooses; every
    // later value is untrusted input, refused at the write.
    val errs = dash(box(Map("window" -> "4h"), chartNode())).validate()
    assert(errs.exists(_.contains("'4h' is not one of")), clue = errs)
  }

  private def setOf(clause: LayoutNode) = Sets.node(
    candidates = List("sensor.t"),
    members = Map(
      "sensor.t" -> Sets.Member(
        List(Sets.Clause(node = clause))
      )
    )
  )

  test(
    "a variable read inside a candidate set resolves through the set's scope"
  ) {
    // Candidates and member ids are fixed at build time, so a member reads the
    // scope at its set like any node (ADR 0033).
    val d = dash(box(Map("window" -> "7d"), setOf(chartNode())))
    assertEquals(d.validate(), Nil)
    assertEquals(windowOf(d.fetchesIn(d.card)), List("7d"))
    val r = Renderer(
      d.validated.fold(e => fail(e.mkString), identity)
    )
    val set = r.members
      .setContainer(NodeId.derived("c_0"))
      .getOrElse(fail("no set at c_0"))
    val member: NodeId = r.members.memberIdOf(set, "sensor.t")
    val window = VarKey(NodeId.derived("c"), "window")
    assertEquals(r.vars.readersOf(window), List(member))
    val chosen = r.vars.env(Map(window -> "1h"))
    assertEquals(windowOf(r.readsAt(member, chosen)), List("1h"))
  }

  test("a declaration inside a set's clause is each member's own") {
    // Member ids are fixed at build time, so each member's copy of the clause
    // is its own declarer and its readers resolve to it (#556).
    val d =
      dash(box(Map.empty, setOf(box(Map("window" -> "24h"), chartNode()))))
    assertEquals(d.validate(), Nil)
    val r = Renderer(
      d.validated.fold(e => fail(e.mkString), identity)
    )
    val set = r.members
      .setContainer(NodeId.derived("c_0"))
      .getOrElse(fail("no set at c_0"))
    val member: NodeId = r.members.memberIdOf(set, "sensor.t")
    val window = VarKey(member, "window")
    assertEquals(r.vars.defaults.get(window), Some(Some("24h")))
    assert(r.vars.readersOf(window).nonEmpty, clue = r.vars.readersOf(window))
  }

  test("a popup starts with the root's scope") {
    // A case of the page's `popups`, so the page's variables reach it and its
    // opener's do not: one popup may be opened from many places.
    def dashboard(inPopup: String) = PklFixture.snippet(
      s"""local window = c.variable("window")
         |card = (c.column) {
         |  vars { window.defaultingTo("24h") }
         |  children { c.button("Open", c.view.popup("help", $inPopup)) }
         |}
         |""".stripMargin
    )
    val d = dashboard("""c.button("Close", c.view.closePopup())""")
    assertEquals(d.validate(), Nil)
    assertEquals(
      d.varScopes
        .get(NodeId.derived("help"))
        .flatMap(_.get("popups"))
        .map(_.declarer),
      Some(Dashboard.PageRootId)
    )
    val errs =
      dashboard("""c.button("Week", window.choose("7d"))""").validate()
    assert(errs.exists(_.contains("'window'")), clue = errs)
  }

  test("a choice's case starts with the scope of the node it fills") {
    // A tab panel or an `If` branch has exactly one host, so a chooser above a
    // tab bar reaches the charts in its panels.
    val library = PklFixture.shape(
      """local window = c.variable("window")
        |card = (c.column) {
        |  vars { window.defaultingTo("7d") }
        |  children { (c.tabs) { tabs { ["A"] { t.hole("chart") } } } }
        |}
        |""".stripMargin
    )
    val d = Dashboard(
      cards = library.cards + ("chart" -> chartCard),
      card = library.fill("chart" -> chartNode())
    )
    val errs = d.validate()
    assert(!errs.exists(_.contains("no ancestor declares")), clue = errs)
    assertEquals(windowOf(d.allFetches), List("7d"))
    assertEquals(
      d.varScopes
        .get(NodeId.derived("c_0_panel_0_0_0"))
        .flatMap(_.get("window"))
        .map(_.declarer),
      Some(NodeId.derived("c"))
    )
  }

  test("the build asks what the dashboard asks: one read, at the default") {
    // A viewer's later value is checked at the write.
    val d = dash(box(Map("window" -> "7d"), chartNode()))
    assertEquals(windowOf(d.fetchesIn(d.card)), List("7d"))
    assertEquals(windowOf(d.allFetches), List("7d"))
  }

  private val states =
    Map("sensor.t" -> EntityState("sensor.t", "21.4", Map.empty))

  private def readAt(window: String) = SlotRead(
    HistoryRequest("sensor.t", Windows.presets(window)),
    Step.Chart(ChartStyle(width = 600))
  )

  // The request and stage: which declaration asked is `FetchKeySuite`'s.
  private def asked(r: Renderer, env: VarEnv): List[SlotRead] =
    r.fetchesForPage(Shared.of(Map.empty), env)
      .map(q => SlotRead(q.fetch, q.stage))

  /** The answers a viewer was given, and the values they were fetched for. */
  private def paint(r: Renderer, env: VarEnv, drawn: (String, String)*) =
    r.renderBodyTraced(
      Shared.of(states),
      Viewing(
        FetchSnapshot.of(
          drawn.map((w, svg) => readAt(w) -> Staged(100L, svg)).toMap,
          env
        )
      )
    ).html

  test("the renderer resolves a chart's window from the declaring ancestor") {
    val d = dash(box(Map("window" -> "7d"), chartNode()))
    val r = TestRenderer(d)
    val html = paint(r, r.vars.env(Map.empty), "7d" -> "<svg id='seven'/>")
    assert(html.contains("<svg id='seven'/>"), clue = html)
  }

  test("a viewer's choice overrides the declared value") {
    val d = dash(named("panel", Map("window" -> "24h"), chartNode()))
    val r = TestRenderer(d)
    val chose7d =
      r.vars.env(Map(VarKey(NodeId.derived("panel"), "window") -> "7d"))
    assertEquals(
      asked(r, chose7d),
      List(readAt("7d"))
    )
    assert(
      paint(r, chose7d, "7d" -> "<svg id='chosen'/>").contains("chosen")
    )
  }

  test("two viewers on two windows are two reads, and neither sees the other") {
    val d = dash(named("panel", Map("window" -> "24h"), chartNode()))
    val r = TestRenderer(d)
    val a = r.vars.env(Map(VarKey(NodeId.derived("panel"), "window") -> "1h"))
    val b = r.vars.env(Map(VarKey(NodeId.derived("panel"), "window") -> "30d"))

    assertEquals(
      asked(r, a),
      List(readAt("1h"))
    )
    assertEquals(
      asked(r, b),
      List(readAt("30d"))
    )
    assert(paint(r, a, "1h" -> "<svg id='hour'/>").contains("hour"))
    assert(paint(r, b, "30d" -> "<svg id='month'/>").contains("month"))

    // The key moves with them, so one viewer's bytes are never served for
    // another's span. Asked of the chart: the panel is structure and has no
    // key.
    val chartId = LayoutNode.childId(
      LayoutNode.rootId(d.card),
      LayoutNode.Step(LayoutNode.DefaultRegion, 0),
      chartNode()
    )
    def keyFor(env: VarEnv, window: String) =
      r.byteSlotValues(
        chartId,
        Shared.of(states),
        FetchSnapshot.of(
          Map(readAt(window) -> Staged(100L, s"<svg id='$window'/>")),
          env
        )
      )
    assert(keyFor(a, "1h").isDefined)
    assertNotEquals(keyFor(a, "1h"), keyFor(b, "30d"))
  }

  test("a choice is addressed to the DECLARER, so a shadow is untouched") {
    // Choosing on the outer `window` must not move the chart that shadows it.
    val inner = named("inner", Map("window" -> "1h"), chartNode())
    val d = dash(named("panel", Map("window" -> "24h"), chartNode(), inner))
    val r = TestRenderer(d)
    val env =
      r.vars.env(Map(VarKey(NodeId.derived("panel"), "window") -> "30d"))
    assertEquals(
      asked(r, env).toSet,
      Set(readAt("30d"), readAt("1h"))
    )
  }

  test("every node in scope sees its own declarers' values, chosen or not") {
    // Nodes share their scope's resolution, so this pins that sharing never
    // hands a node a neighbour's declarer.
    val inner = named("inner", Map("window" -> "1h"), chartNode(), chartNode())
    val d = dash(
      named("panel", Map("window" -> "24h"), chartNode(), box(Map.empty, inner))
    )
    val r = TestRenderer(d)
    val chosen = Map(VarKey(NodeId.derived("inner"), "window") -> "7d")
    val env = r.vars.env(chosen)
    val scoped = d.varScopes.filter(_._2.nonEmpty)
    assertEquals(env.keySet, scoped.keySet)
    scoped.foreach { (id, scope) =>
      assertEquals(
        env.get(id),
        Some(scope.flatMap { case (name, in) =>
          chosen
            .get(VarKey(in.declarer, name))
            .orElse(in.declaration.default)
            .map(name -> _)
        }),
        clue = id
      )
    }
    assertEquals(
      env.values.toSet,
      Set(Map("window" -> "24h"), Map("window" -> "7d"))
    )
    assertEquals(env, Map.from(env))
  }

  test("a choice naming a variable nothing declares is inert, not an error") {
    // A stale URL naming a lost node matches no scope and is never read.
    val d = dash(named("panel", Map("window" -> "24h"), chartNode()))
    val r = TestRenderer(d)
    val env = r.vars.env(
      Map(
        VarKey(NodeId.derived("gone"), "window") -> "7d",
        VarKey(NodeId.derived("panel"), "nosuch") -> "7d"
      )
    )
    assertEquals(
      asked(r, env),
      List(readAt("24h"))
    )
  }

  test("two windows under two declarations are two reads, not one") {
    val d = dash(
      box(
        Map("window" -> "24h"),
        chartNode(),
        box(Map("window" -> "1h"), chartNode())
      )
    )
    assertEquals(d.fetchesIn(d.card).size, 2)
  }

  test("a window decodes as written, a `Chosen` object as its cases") {
    assertEquals(
      decode[Choice[Window]]("""{"kind":"Raw","span":3600}"""),
      Right(Choice.Fixed(Windows.hour))
    )
    assertEquals(
      decode[Choice[Window]](
        """{"kind":"Chosen","by":{"source":{"kind":"Var","name":"window"}},
          |"cases":[{"is":"1h","value":{"kind":"Raw","span":3600}}]}""".stripMargin
      ),
      Right(DashboardBuilders.chosenBy("window", Map("1h" -> Windows.hour)))
    )
    assertEquals(
      decode[Choice[Window]](
        """{"kind":"Chosen","by":true,"cases":[],
          |"otherwise":{"kind":"Raw","span":3600}}""".stripMargin
      ),
      Right(
        Choice.Chosen(
          ValueExpr(Value.Literal(Lit.Bool(true))),
          Nil,
          Some(Windows.hour)
        )
      )
    )
    // The table the cases replaced: a field the decoder does not know.
    assert(
      decode[Choice[Window]](
        """{"kind":"Chosen","by":"window","cases":[],"options":{}}"""
      ).isLeft
    )
  }

  test("a node with no declaration carries none on the wire") {
    val d = decode[LayoutNode]("""{"kind":"Component","card":"plain"}""")
      .map { case c: LayoutNode.Component =>
        c.vars
      }
    assertEquals(d, Right(Nil), clue = d)
  }
}
