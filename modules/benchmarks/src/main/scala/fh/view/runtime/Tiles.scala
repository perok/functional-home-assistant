package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, Steps, VarKey}
import fh.view.runtime.homeassistant.{EntityState, StateChange, StoreState}
import fh.view.runtime.render.Renderer
import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import fh.view.model.{
  SlotType,
  SortTerm,
  CardDef,
  Dashboard,
  LayoutNode,
  Op,
  SignalBind,
  Lit,
  Part,
  Step,
  Value,
  ValueExpr,
  Choice,
  Fill,
  Slot,
  TemplateSlot
}
import io.circe.Json
import fh.view.testkit.{DashboardBuilders, Sets, Slots, TestPage}

/** The dashboards the benches are about, all of one card shaped as the shipped
  * ones, and the frames that reach them.
  */
object Tiles {

  /** One frame as the feed delivers it: the changes, and the states they leave
    * behind. Paired because a pass needs both and they must agree.
    */
  final case class Frame(
      changes: List[StateChange],
      states: Map[String, EntityState],
      // What the store would have logged; none: every changed entity.
      keys: Option[List[SourceKey]] = None
  ) {
    // Once per frame, not in the measured call: built per pass it was ~850
    // B/op of the bench's own.
    lazy val logged: List[SourceKey] =
      keys.getOrElse(changes.map(c => SourceKey.Entity(c.entityId)))
  }

  /** A discard that still counts, so the walk's bytes cannot be optimised away.
    *
    * `OutputStream.nullOutputStream()` would discard them, but it gives nothing
    * to hand a `Blackhole` — and a page whose bytes provably go nowhere is a
    * page the JIT may decline to produce.
    */
  final class CountingOutputStream extends java.io.OutputStream {
    var count: Long = 0L
    override def write(b: Int): Unit = count += 1
    override def write(b: Array[Byte], off: Int, len: Int): Unit = count += len
  }

  /** 200 leaves — the "big page" #213 measured, so the numbers are comparable
    * to the ones already recorded on issue #130.
    */
  final val Leaves = 200

  /** What every member of [[resumeEveryMember]]'s set reads alike. */
  final val SharedEntity = "sun.sun"

  /** Open connections the [[PullBench.wire]] tick fans to — a house with ten
    * tabs open. The per-client cost multiplies by exactly this.
    */
  final val WireClients = 10

  /** Entities one tick moves. A real `state_changed` burst is a handful, not
    * the whole house: a light group answering one tap, a few sensors on the
    * same poll. Twenty of two hundred leaves.
    */
  final val TickEntities = 20

  /** [[PullBench.leaderRow]]'s pills, and the candidates they lead. */
  final val Pills = 10

  /** Lit first, then brightest: a condition key and a value key. */
  lazy val LitBrightest: List[SortTerm] = List(
    SortTerm(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
    SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc)
  )

  /** A slot's read and format steps, composed once as the renderer composes
    * one, its operands read off the same entity.
    */
  final case class Probe(part: Part, steps: Step.Simple*):
    val run: EntityState => Any =
      steps.foldLeft[EntityState => Any](e => Steps.read(part, e)) {
        (prev, f) =>
          val ops = Step.operands(f).map(operand)
          val a = ops.lift(0).getOrElse(absent)
          val b = ops.lift(1).getOrElse(absent)
          e => Steps.formatWith(f, prev(e), a(e), b(e))
      }

  private val absent: EntityState => Any = _ => null
  private def operand(v: Value): EntityState => Any = v match
    case Value.Literal(l) =>
      val c = l.raw
      _ => c
    case Value.Entity(_, part, _, _) => e => Steps.read(part, e)
    case _                           => _ => ""

  val unit = Part.Attr("unit_of_measurement")
  def text(s: String): Value.Operand = Value.Literal(Lit.Text(s))
  def real(d: Double): Value.Operand = Value.Literal(Lit.Real(d))

  def runProbe(p: Probe, e: EntityState): String = Steps.text(p.run(e))

  def entityId(i: Int): String = s"light.tile_$i"

  /** An entity card shaped like the shipped ones: icon, name, state, a fill bar
    * and a tap target. The `.bind` holes render empty for a slot that is not a
    * signal slot, so ONE card set serves both dashboards and `signals` moves
    * only on the slot — which is what keeps [[PullBench.page]] and
    * [[PullBench.pageSignals]] a comparison of one variable.
    */
  def cards: Map[String, CardDef] = Sets.cards ++ Map(
    "entity" -> TestCard(
      template = """<div class="fh-entity {{cls}}">""" +
        """<i class="fh-icon">{{icon}}</i>""" +
        """<div class="fh-body"><span class="fh-name">{{name}}</span>""" +
        """<span class="fh-state" {{{state.bind}}}>{{state}}</span>""" +
        """<div class="fh-bar" {{{fill.bind}}}></div>""" +
        """<span class="fh-fillcolor" {{{fillColor.bind}}}></span>""" +
        """<button data-on-click="{{{action}}}" class="fh-tap">go</button>""" +
        """</div>"""
    ),
    "col" -> TestCard(
      template = """<div class="fh-col">{{{children}}}</div>""",
      regions = Set("children")
    )
  )

  /** @param signalOnly
    *   hold the NAME as a literal, so no byte slot reads the entity. Not a
    *   shipped shape — the shipped card's name reads `friendly_name` — but the
    *   difference is what one byte-reading slot costs, which is what
    *   [[PullBench.resumeSignalsPure]] prices.
    * @param valued
    *   the fill colour reads inputs ([[TransformFillColorValued]]).
    */
  def leaf(
      signals: Boolean,
      signalOnly: Boolean = false,
      valued: Boolean = false,
      nameWhile: Option[ValueExpr] = None
  )(
      i: Int
  ): LayoutNode.Component = {
    // Pkl names the card's entity on every reading of it.
    val subject = Some(entityId(i))
    LayoutNode.Component(
      "entity",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(
            ValueExpr.literal(entityId(i))
          ),
          "cls" -> TemplateSlot(ValueExpr.literal("fh-tile")),
          // Literal now (entity.pkl): the entity's icon is a registry fact.
          "icon" -> TemplateSlot(ValueExpr.literal("mdi:lightbulb")),
          "name" -> TemplateSlot(
            if (signalOnly) ValueExpr.literal(s"Tile number $i")
            else
              // Opted in (ADR 0028) — see [[NameSlot]] on what this models and
              // what the shipped card actually does.
              ValueExpr(Value.Entity(subject, Part.Attr("friendly_name"))),
            valueWhile = nameWhile
          ),
          "state" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject),
              List(
                Step.WithUnit(
                  Value.Entity(subject, Part.Attr("unit_of_measurement"))
                )
              )
            ),
            signal = Option.when(signals)(SignalBind.Text)
          ),
          "fill" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject, part = Part.Attr("brightness"))
            ),
            signal = Option.when(signals)(SignalBind.Style("--fh-value"))
          ),
          "fillColor" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject, Part.Whole),
              List(
                Step.Cel(
                  if (valued) TransformFillColorValued
                  else CelShapes.TransformFillColor
                )
              )
            ),
            signal = Option.when(signals)(SignalBind.Style("background"))
          ),
          // Every dashboard has action slots, and ADR 0016 made them build-time
          // literals; leaving the hole out would not match a shipped card.
          "action" -> TemplateSlot(
            ValueExpr.literal(
              s"@post('sse/action/light/toggle/${entityId(i)}')"
            ),
            `type` = SlotType.TextRaw
          )
        )
      ),
      inputs = if (valued) FillColorInputs else Map.empty
    )
  }

  /** `leaves` leaves under columns of `branching` children each, stacked until
    * one root remains.
    *
    * Branching, not depth, is the knob, and that is what makes the sweep
    * honest: a narrow tree is a DEEP one, and its containers — one per
    * `branching` nodes per level — are the nodes whose bytes composition
    * copies. Fixing the leaf count and squeezing `branching` holds the real
    * work still while multiplying the copying, which is the only way to see the
    * copying by itself.
    */
  def tree(
      leaves: Int,
      branching: Int,
      signals: Boolean = true,
      signalOnly: Boolean = false,
      valued: Boolean = false
  ): LayoutNode = {
    def stack(items: List[LayoutNode]): LayoutNode =
      if (items.sizeIs == 1) items.head
      else
        stack(
          items
            .grouped(math.max(2, branching))
            .map(g => LayoutNode.Component("col", slots = Slots.kids(g*)))
            .toList
        )
    stack(List.tabulate(leaves)(leaf(signals, signalOnly, valued)))
  }

  def popupId(i: Int): String = s"info_$i"

  val PopupsKey: VarKey = VarKey(Dashboard.PageRootId, "popups")

  /** [[tree]] in a page card whose `popups` holds a more-info per leaf, as
    * `components/popup.pkl` collects them: a match over the page's `popups`,
    * each case its entity's card and a second card of it, the shape
    * `moreInfoBody` holds.
    */
  def popupsDash(leaves: Int): Dashboard = {
    val page = TestPage.around(Dashboard(cards, tree(leaves, 4)))
    val host = LayoutNode.Component(
      "col",
      Map(
        LayoutNode.DefaultRegion -> Slot.Nodes(
          Fill.Nodes(
            DashboardBuilders.chosenBy(
              "popups",
              List
                .tabulate(leaves)(i =>
                  popupId(i) -> List[LayoutNode](
                    LayoutNode.Component(
                      "col",
                      slots =
                        Slots.kids(leaf(signals = true)(i), leaf(false)(i)),
                      id = Some(popupId(i))
                    )
                  )
                )
                .toMap
            )
          )
        )
      ),
      id = Some("popups")
    )
    page.copy(card = page.card match
      case c: LayoutNode.Component =>
        c.copy(
          slots = c.slots.updated(
            "popups",
            Slot.Nodes(Fill.Nodes(Choice.Fixed(List(host))))
          ),
          vars = List(Dashboard.Declaration("popups", None, inHistory = true))
        ))
  }

  /** Leaves in EACH branch of the flip fixture. Smaller than [[Leaves]] on
    * purpose: a state group holds a section of a dashboard, not the whole page,
    * and the number that matters for a fill is what one host contains.
    */
  final val FlipLeaves = 20

  /** The entity whose state chooses the branch — an alarm, the shipped shape
    * for a pick over state.
    */
  final val FlipEntity = "alarm.house"

  /** A choice over state under the root column: an `ifhost` whose one region
    * holds whichever branch the state picks, each branch a real subtree of
    * [[FlipLeaves]] entity cards.
    *
    * This is the fixture the FILL benches need and nothing else here had — the
    * page benches are one tree with no picks in it, so a wholesale host
    * re-supply was unmeasured (issue #224).
    */
  def flipDash: Dashboard =
    Dashboard(
      cards = cards + ("ifhost" -> TestCard(
        template = """{{{branch}}}""",
        regions = Set("branch")
      )),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          LayoutNode.Component(
            "ifhost",
            Map(
              "branch" -> Slots.iff(
                Conds.cmp(
                  "state",
                  Op.Eq,
                  Json.fromString("armed"),
                  entity = Some(FlipEntity)
                ),
                tree(FlipLeaves, 4),
                Some(tree(FlipLeaves, 4))
              )
            )
          )
        )
      )
    )

  /** The same leaves, as one candidate set: every entity a candidate, each with
    * a single clause rendering the same card. Unguarded, membership is total,
    * so this measures the RENDER path rather than predicate evaluation.
    */
  def setTree(
      leaves: Int,
      signals: Boolean = true,
      orderBy: List[SortTerm] = Nil,
      guard: Option[ValueExpr] = None,
      nameWhile: Option[ValueExpr] = None
  ): LayoutNode =
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List.tabulate(leaves)(entityId),
          orderBy = orderBy,
          members = List
            .tabulate(leaves)(i =>
              entityId(i) -> Sets.Member(
                List(
                  Sets.Clause(guard, leaf(signals, nameWhile = nameWhile)(i))
                )
              )
            )
            .toMap
        )
      )
    )

  /** [[tileSetTree]] with two clauses per member, `on` and otherwise, each its
    * own column of two leaves: the shape a "lit lights first" tile has.
    */
  def clauseSetTree(leaves: Int): LayoutNode = {
    def tile(i: Int) =
      LayoutNode.Component(
        "col",
        slots = Slots.kids(leaf(true)(i), leaf(false)(i))
      )
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List.tabulate(leaves)(entityId),
          members = List
            .tabulate(leaves)(i =>
              entityId(i) -> Sets.Member(
                List(
                  Sets.Clause(
                    when = Some(
                      Conds.cmp("state", Op.Eq, Json.fromString("on"))
                    ),
                    node = tile(i)
                  ),
                  Sets.Clause(node = tile(i))
                )
              )
            )
            .toMap
        )
      )
    )
  }

  def windowId(i: Int): String = s"binary_sensor.window_$i"

  /** [[setTree]], each member a column of its leaf and an If on its window:
    * `then` a second card of its light, `else` an empty column.
    */
  def ifSetDash(leaves: Int): Dashboard =
    Dashboard(
      cards + ("ifhost" -> TestCard(
        template = """{{{branch}}}""",
        regions = Set("branch")
      )),
      LayoutNode.Component(
        "col",
        slots = Slots.kids(
          Sets.node(
            candidates = List.tabulate(leaves)(entityId),
            members = List
              .tabulate(leaves)(i =>
                entityId(i) -> Sets.Member(
                  List(
                    Sets.Clause(node =
                      LayoutNode.Component(
                        "col",
                        slots = Slots.kids(
                          leaf(true)(i),
                          LayoutNode.Component(
                            "ifhost",
                            Map(
                              "branch" -> Slots.iff(
                                Conds.cmp(
                                  "state",
                                  Op.Eq,
                                  Json.fromString("on"),
                                  entity = Some(windowId(i))
                                ),
                                leaf(true)(i),
                                Some(LayoutNode.Component("col"))
                              )
                            )
                          )
                        )
                      )
                    )
                  )
                )
              )
              .toMap
          )
        )
      )
    )

  /** Every fixture state carries one, because a real feed always does (measured
    * against the live instance: 0 of 1070 entities without a `last_updated`). A
    * store fixture without them takes paths production never takes —
    * `EntityState.stale` short-circuits on the timestamp, so a `Replace` that
    * has none reaches a dedup it would otherwise never see.
    */
  final val BaseInstant: java.time.Instant =
    java.time.Instant.parse("2026-09-04T06:00:00Z")

  def states(leaves: Int): Map[String, EntityState] =
    List
      .tabulate(leaves) { i =>
        entityId(i) -> EntityState(
          entityId(i),
          if (i % 3 == 0) "off" else "on",
          lastUpdated = Some(BaseInstant),
          attributes = Map(
            "friendly_name" -> Json.fromString(s"Tile number $i"),
            "brightness" -> Json.fromInt(1 + (i * 7) % 254),
            "unit_of_measurement" -> Json.fromString("lx"),
            // Half the cards take the rgb_color branch of the fill colour, the
            // rest the kelvin-ramp/null branch, like a real house's mix.
            "rgb_color" -> Json.arr(
              List(i % 256, (i * 3) % 256, (i * 5) % 256).map(Json.fromInt)*
            ),
            "color_temp_kelvin" -> Json.fromInt(2000 + (i * 97) % 4500)
          )
        )
      }
      .toMap

  private val TransformFillColorValued =
    CelShapes.TransformFillColor
      .replace("2000.0", "lo")
      .replace("4500.0", "span")
  private val FillColorInputs: Map[String, ValueExpr] =
    Map("lo" -> ValueExpr(real(2000.0)), "span" -> ValueExpr(real(4500.0)))

  def dash(card: LayoutNode): Renderer = TestRenderer(Dashboard(cards, card))

  /** A guard every candidate passes, reading the member, or `id`. */
  def available: ValueExpr = availableOf(None)
  def availableOf(id: String): ValueExpr = availableOf(Some(id))
  private def availableOf(of: Option[String]): ValueExpr =
    ValueExpr(
      Value.Entity(of, Part.State),
      List(Step.Compare(Op.Ne, Value.Literal(Lit.Text("unavailable"))))
    )

  val tickEntities: Vector[String] = Vector.tabulate(TickEntities)(entityId)

  /** The log each dashboard's frames write, of the keys it reads alone, as the
    * store compares only watched fields.
    */
  final class Logs {
    private val by = scala.collection.mutable.Map.empty[Renderer, SourceLog]

    def written(
        renderer: Renderer,
        keys: List[SourceKey],
        version: Long
    ): SourceLog = {
      val log = by
        .getOrElse(renderer, SourceLog.empty)
        .written(keys.filter(k => renderer.reads(k :: Nil)), version)
      by(renderer) = log
      log
    }
  }

  /** [[TickEntities]] entities whose content really moved, carrying the values
    * they moved FROM — [[rewound]] rewinds through `previous`, so a change that
    * lied about it would hand the membership diff an instant that never
    * existed.
    */
  def publishFrame(
      base: Map[String, EntityState],
      rot: Int,
      ids: List[String] = tickEntities.toList
  ): Frame = {
    val moved = ids.map { id =>
      val prev = base(id)
      val next = prev.copy(
        state = if (rot % 2 == 0) "on" else "off",
        attributes = prev.attributes
          .updated("brightness", Json.fromInt(1 + (rot * 13) % 254))
      )
      StateChange.Moved(id, Some(prev), next)
    }
    Frame(
      moved,
      applied(base, moved)
    )
  }

  def applied(
      base: Map[String, EntityState],
      changes: List[StateChange]
  ): Map[String, EntityState] =
    changes.foldLeft(base) { (m, c) =>
      c match {
        case StateChange.Moved(id, _, current) => m.updated(id, current)
        case StateChange.Removed(id, _)        => m - id
      }
    }

  /** A frame of entities NO dashboard names — the house talking about itself.
    *
    * The ids are outside [[entityId]]'s range on purpose, so nothing in the
    * reverse index, no candidate list and no condition can match them. On a
    * real instance this is most of the traffic: 1070 entities exist and a
    * dashboard reads a few dozen.
    */
  def idleFrame(base: Map[String, EntityState], rot: Int): Frame = {
    val moved = List.tabulate(TickEntities) { i =>
      val id = s"sensor.unwatched_$i"
      val next = EntityState(
        id,
        if (rot % 2 == 0) "on" else "off",
        Map("brightness" -> Json.fromInt(1 + (rot * 13) % 254)),
        lastUpdated = Some(BaseInstant.plusSeconds(rot.toLong + 1))
      )
      StateChange.Moved(id, Some(next.copy(state = "idle")), next)
    }
    Frame(
      moved,
      applied(base, moved)
    )
  }

  /** `states` as the dashboard's step first publishes them, its sets, picks and
    * gates decided.
    */
  def stepped(
      renderer: Renderer,
      states: Map[String, EntityState]
  ): Shared = renderer.shared(StoreState(states, 1L, SourceLog.empty))
}
