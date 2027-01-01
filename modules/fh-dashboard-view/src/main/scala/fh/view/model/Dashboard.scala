package fh.view.model

import fh.view.fetch.{Lives, Provider}
import cats.syntax.all.*
import fh.view.runtime.decide.{Cel, Evaluator, VarKey}
import fh.view.runtime.http.FrontendAssets
import fh.view.runtime.render.{CompiledTheme, Templates}
import io.circe.{Decoder, HCursor}
import io.circe.derivation.{Configuration, ConfiguredDecoder}

import scala.collection.immutable.ListMap

/** A template slot: what it shows, and how the card places it (Pkl's `Slot`).
  * The wire is flat, the [[ValueExpr]]'s fields beside these.
  *
  *   - `valueWhile`: a bool over the same subject; while it is not `true` the
  *     slot is `""`, decided before its steps run or any of its fetches is
  *     read.
  *   - `signal`: carry the value as a Datastar signal, so a change is one
  *     signal frame rather than a re-rendered card (ADR 0017). The card puts
  *     `{{{<slot>.bind}}}` on the element beside its `{{<slot>}}` hole.
  *   - `type`: what the card reads the value AS, which the binding is checked
  *     against: a `Class` needs a bool, a `Text` or `Style` text.
  */
final case class TemplateSlot(
    expr: ValueExpr,
    valueWhile: Option[ValueExpr] = None,
    signal: Option[SignalBind] = None,
    `type`: SlotType = SlotType.Text
):
  def literal: Option[String] = expr.literal

  def placement: Placement = Placement(signal, `type`)

object TemplateSlot:
  val Fields: Set[String] =
    ValueExpr.fieldNames ++ Set("valueWhile", "signal", "type")

  given Decoder[TemplateSlot] =
    Decoder.instance(c => Strict.only(c, Fields) *> fromFields(c))

  private[model] def fromFields(c: HCursor): Decoder.Result[TemplateSlot] =
    (
      ValueExpr.fields(c),
      c.getOrElse[Option[ValueExpr]]("valueWhile")(None),
      c.getOrElse[Option[SignalBind]]("signal")(None),
      c.getOrElse[SlotType]("type")(SlotType.Text)
    ).mapN(TemplateSlot.apply)

/** A node's slot, by the name its card's template places: a value (Pkl's
  * `Slot`) or nodes (`NodesSlot`). One map is one namespace, as a template's
  * names are. On the wire a value's fields sit beside its `kind`.
  */
enum Slot derives CanEqual:
  case Value(slot: TemplateSlot)
  case Nodes(fill: Fill)

object Slot:
  // Flat, so not derived: the discriminator leaves `kind` beside the fields.
  given Decoder[Value] = Decoder.instance(c =>
    Strict.only(c, TemplateSlot.Fields + "kind") *>
      TemplateSlot.fromFields(c).map(Value(_))
  )

  given Decoder[Slot] = ConfiguredDecoder.derived(using Strict.configuration)

/** What fills a nodes slot: nodes, or a set of them.
  *
  * A set is placed straight into its card's root, one node per present
  * candidate (ADR 0003). The runtime decides only presence and order: each
  * member is a [[Choice]] of its node, whose `by` is read for that candidate,
  * an unnamed read in it reading the candidate. A member's case index is the
  * clause that rendered it, which a nested set's id carries. No case holding is
  * not rendered. An empty `orderBy` means `candidates` is already in order;
  * `limit` applies after ordering.
  */
enum Fill derives CanEqual:
  case Nodes(choice: Choice[List[LayoutNode]])
  case Set(
      candidates: List[String] = Nil,
      members: Map[String, Choice[LayoutNode]] = Map.empty,
      orderBy: List[SortTerm] = Nil,
      limit: Option[Int] = None,
      of: IdKind = IdKind.Entity
  )

object Fill:
  given Decoder[Fill] = ConfiguredDecoder.derived(using Strict.configuration)

  extension (s: Fill.Set)
    /** The candidates that are entities: an area or a floor has no state. */
    def candidateEntities: List[String] =
      if (s.of == IdKind.Entity) s.candidates else Nil

    /** Candidates plus any entity a guard names. */
    def liveEntities: List[String] =
      (candidateEntities ++ s.members.values.flatMap(_.entities)).distinct

    /** Every node a member can be, with the case index that picks it. */
    def clauseNodes: List[(String, Int, LayoutNode)] =
      s.members.toList.sortBy(_._1).flatMap { (candidate, m) =>
        m.indexed.map((i, n) => (candidate, i, n))
      }

    def nodes: List[LayoutNode] = clauseNodes.map(_._3)

/** How a card places a slot: the signal it is bound as, and what it reads the
  * value as. A template slot's comes off the wire, a cell slot's from its key
  * ([[CellKey.placement]]).
  */
final case class Placement(signal: Option[SignalBind], `type`: SlotType)

object Placement:
  /** A `valueWhile`: decided before the slot it gates, never bound. */
  val Bool: Placement = Placement(None, SlotType.Bool)

/** A slot with its subject named and the node's inputs its CELs read, each
  * CEL's own inputs being in it: the build's bind pass, run lazily on the node
  * ([[LayoutNode.Component.bound]]). It fixes each name's definition and type,
  * not its value, which is resolved per render.
  *
  * @param subject
  *   the node's: what a condition that names no entity compares.
  */
final case class BoundSlot(
    expr: ValueExpr,
    inputs: Map[String, ValueExpr],
    valueWhile: Option[BoundSlot] = None,
    signal: Option[SignalBind] = None,
    `type`: SlotType = SlotType.Text,
    subject: Option[String] = None
):
  def literal: Option[String] = expr.literal

  def constant: Option[SlotValue] = expr.constant

  def default: Option[Lit] = expr.default

  /** Its value is classes the theme swaps ([[Step.ThemeClasses]]). */
  lazy val themed: Boolean = expr.steps.lastOption.contains(Step.ThemeClasses)

  def fetch: Option[FetchTemplate] = expr.source match
    case Value.Fetch(f) => Some(f)
    case _              => None

  /** The entity it reads, or a bool read without CEL is decided over: what its
    * signal is named by.
    */
  def entityId: Option[String] = expr.source match
    case Value.Entity(of, _, _, _)                  => of
    case _: Value.Cel                               => None
    case _ if typed.exists(_.out == ValueType.Bool) => subject
    case _                                          => None

  /** A fetch's answer is never pushed, and a CEL source with no live input is a
    * constant, held like a `once` read.
    */
  def reads: Reads = expr.source match
    case e: Value.Entity                             => e.reads
    case _: Value.Fetch                              => Reads.OnRender
    case _: Value.Cel if !allInputs.exists(_.isLive) => Reads.Once
    case _                                           => Reads.Live

  def bypassUnavailable: Boolean = expr.source match
    case e: Value.Entity => e.bypassUnavailable
    case _               => false

  def isBool: Boolean = `type` == SlotType.Bool

  /** A test of a variable in a bool signal that only paints: the one variable
    * read a signal may hold, since the browser reads it off the variable's own
    * signals, which each viewer has its own of.
    */
  def chosenSignal: Option[VarTest] = signal match
    case None | Some(SignalBind.Bind) => None
    case Some(_)                      => if isBool then expr.varTest else None

  /** Its type checked in order, and the key of each CEL it compiles: one source
    * compiles differently against other typed names or `value`.
    */
  lazy val typed: Either[ValueExpr.Mistyped, ValueExpr.Typed] =
    expr.typed(ValueExpr.env(inputs))

  /** Every entity that can move this slot besides its own: those its source and
    * its steps name, those of the live inputs it reads, and its
    * [[valueWhile]]'s.
    */
  def valueEntities: List[String] =
    (expr.source match
      case _: Value.Entity => expr.partEntities
      case _               => expr.entities
    ) ++ inputs.values.toList.flatMap(_.entities) ++
      valueWhile.toList.flatMap(w => w.entityId.toList ++ w.valueEntities)

  /** [[entityId]] as the read it is: the part it takes of its entity. */
  def ownFields: List[EntityRead] = expr.source match
    case e: Value.Entity                            => expr.sourceReads(e)
    case _: Value.Cel                               => Nil
    case _ if typed.exists(_.out == ValueType.Bool) =>
      subject.toList.map(_ -> Part.Whole)
    case _ => Nil

  /** [[valueEntities]] with the part each read takes. */
  def valueFields: List[EntityRead] =
    readFields ++ valueWhile.toList.flatMap(w => w.ownFields ++ w.valueFields)

  /** [[valueFields]] less its `valueWhile`'s: what moves the value it gives
    * while that holds.
    */
  def readFields: List[EntityRead] = readsBy(_ => None).flatMap(_.toOption)

  /** [[readFields]] as [[ValueExpr.readsBy]] names them. */
  def readsBy(
      number: ValueExpr => Option[Int]
  ): List[Either[Int, EntityRead]] =
    (expr.source match
      case _: Value.Entity => expr.partReads(number)
      case _               => expr.readsBy(number)
    ) ++ inputs.values.toList.flatMap(_.readsBy(number))

  /** The node variables it reads, its inputs' and `valueWhile`'s included. */
  def variables: List[String] =
    (readVariables ++ valueWhile.toList.flatMap(_.variables)).distinct

  /** [[ValueExpr.perViewer]], its inputs' and `valueWhile`'s included. */
  def perViewer: Boolean =
    expr.perViewer || inputs.values.exists(_.perViewer) ||
      valueWhile.exists(_.perViewer)

  /** [[variables]] less its `valueWhile`'s. */
  def readVariables: List[String] =
    (expr.variables ++ inputs.values.flatMap(_.variables)).distinct

  /** `validate` refuses a fetch slot without a stage: its series fits no slot.
    */
  def shape: SlotShape =
    fetch.fold(SlotShape.State(this))(q =>
      SlotShape.Fetch(
        SlotAsk(
          q,
          expr.steps
            .collectFirst { case s: Step.FetchStage => s }
            .getOrElse(Step.Json)
        )
      )
    )

  /** What a render must answer before it reads this slot: its own fetch, or the
    * fetches among the inputs it reads, as their answers.
    */
  def fetches: List[SlotAsk] = shape match
    case SlotShape.Fetch(ask) => List(ask)
    case SlotShape.State(_)   =>
      allInputs.map(_.source).collect { case Value.Fetch(f) =>
        SlotAsk(f, Step.Json)
      }

  /** The fetches of [[fetches]] whose answer moves it itself: one read inside
    * an aggregate `number` knows moves that instead.
    */
  def movedByFetch(number: ValueExpr => Option[Int]): List[FetchTemplate] =
    shape match
      case SlotShape.Fetch(ask) => List(ask.fetch)
      case SlotShape.State(_)   =>
        (expr :: inputs.values.toList).flatMap(_.fetchesBy(number)).distinct

  /** Every named input it reads, at any depth: the node's inputs, each CEL's
    * own, and theirs.
    */
  def allInputs: List[ValueExpr] =
    inputs.values.toList ++
      (expr :: inputs.values.toList)
        .flatMap(_.all)
        .flatMap(_.cels)
        .flatMap(_._2.values)

  /** What the renderer keys a value by (signal names, the once-cache): two
    * nodes saying the same thing over the same inputs share a signal. A themed
    * value's key has its [[Step.ThemeClasses]], so it never shares with text.
    */
  lazy val valueKey: String =
    expr.key + inputs.toList
      .sortBy(_._1)
      .map((n, v) => s"|$n=${v.inputKey}")
      .mkString + valueWhile.fold("")(w =>
      s"|while=${w.entityId.getOrElse("")}:${w.valueKey}"
    )

object BoundSlot:

  /** A node's reverse index entries: what its live slots read. */
  def liveEntities(slots: Iterable[BoundSlot]): List[String] =
    (entitiesOf(stateSlots(slots).filter(isLive)) ++ choosing(slots)).distinct

  /** [[liveEntities]] with the part each read takes. */
  def liveFields(slots: Iterable[BoundSlot]): List[EntityRead] =
    (fieldsOf(stateSlots(slots).filter(isLive)) ++ choosingFields(
      slots
    )).distinct

  /** Minus entities reached only through signal slots: what the render key and
    * the structure rule use. The two fail in opposite directions if swapped —
    * this list in the reverse index silently stops signal frames.
    */
  def liveEntitiesAsBytes(slots: Iterable[BoundSlot]): List[String] =
    (entitiesOf(byteSlots(slots)) ++ choosing(slots)).distinct

  private def byteSlots(slots: Iterable[BoundSlot]): List[BoundSlot] =
    stateSlots(slots).filter(s => isLive(s) && s.signal.isEmpty)

  // A fetch slot's own entity is no wake (its answer is never pushed), but
  // what picks its window is.
  private def choosing(slots: Iterable[BoundSlot]): List[String] =
    slots.toList.flatMap(_.fetch.toList.flatMap(_.entities))

  private def choosingFields(slots: Iterable[BoundSlot]): List[EntityRead] =
    slots.toList.flatMap(_.fetch.toList.flatMap(_.fields))

  private def stateSlots(slots: Iterable[BoundSlot]): List[BoundSlot] =
    slots.toList.flatMap(_.shape match
      case SlotShape.State(src) => Some(src)
      case SlotShape.Fetch(_)   => None)

  private def isLive(s: BoundSlot): Boolean =
    s.reads == Reads.Live && s.constant.isEmpty

  private def fieldsOf(slots: List[BoundSlot]): List[EntityRead] =
    slots.flatMap(s => s.ownFields ++ s.valueFields).distinct

  private def entitiesOf(slots: List[BoundSlot]): List[String] =
    slots.flatMap(s => s.entityId.toList ++ s.valueEntities).distinct

  def bind(inputs: Map[String, ValueExpr], subject: Option[String])(
      s: TemplateSlot
  ): BoundSlot =
    bindAt(inputs, s.placement, subject)(s.expr, s.valueWhile)

  /** By the identifiers the expression PARSES to, so a name inside a string
    * literal is not a read.
    */
  def bindAt(
      inputs: Map[String, ValueExpr],
      at: Placement,
      subject: Option[String]
  )(e: ValueExpr, valueWhile: Option[ValueExpr] = None): BoundSlot =
    val expr = e.about(subject)
    BoundSlot(
      expr,
      expr.readsNamed(inputs),
      valueWhile.map(bindAt(inputs, Placement.Bool, subject)(_)),
      at.signal,
      at.`type`,
      subject
    )

/** Decided once from the slot's source. The match makes a `live`, `once` or
  * signal fetch unreachable.
  */
enum SlotShape derives CanEqual:
  case State(slot: BoundSlot)
  case Fetch(ask: SlotAsk)

/** One slot's asks, read only while `gate` holds. */
final case class Fetching(asks: List[SlotAsk], gate: Option[Fetching.Gate])

object Fetching:
  /** A slot's `valueWhile` over the entity it is decided over: the one rule the
    * pre-read and the paint share ([[Ready.Slot.gate]]). `number` is its
    * [[key]]'s among the dashboard's, dense from 0: what its decision is kept
    * by.
    */
  final case class Gate(
      valueWhile: Ready.Slot,
      entity: Option[String],
      number: Int
  ):
    lazy val reads: Set[SlotRead] =
      SlotAsk.decision(valueWhile.bound.fetches.map(_.fetch))

    /** The node variables it reads: it is decided at the viewer's values of
      * them, in the order they are kept by, or once a version with none.
      */
    lazy val variables: List[String] = valueWhile.bound.variables.sorted

    lazy val key: String = Gate.keyOf(valueWhile)

  object Gate:
    /** By content, so two slots gated alike share one decision. */
    def keyOf(valueWhile: Ready.Slot): String =
      s"${valueWhile.entityId.getOrElse("")}|${valueWhile.valueKey}"

/** Where a signal slot's value lands (ADR 0017). The renderer emits the
  * attribute, not the card, so the plain form (no binding, no seed) stays one
  * predicate away. On the wire an object: `{"kind": "Style", "property":
  * "--_end"}`.
  *
  *   - `Text`: `data-text`, the element's whole text content.
  *   - `Style`: `data-style:<property>`; the value carries its own unit.
  *   - `Attr`: `data-attr:<name>`; a boolean value sets or removes it
  *     ([[SlotValue]]). The attribute, not the property: for `checked` use
  *     `Bind`.
  *   - `Class`: `data-class:<name>`, present while truthy: `false` and `""` are
  *     off, and `"false"` reads as on.
  *   - `Bind`: two-way `data-bind` on a form control; such a card needs a
  *     client signal in any form.
  *   - `Handler`: no attribute; the value is read by an event handler via
  *     `{{{<slot>.jsValue}}}` or `{{<slot>.signal}}`.
  */
enum SignalBind derives CanEqual:
  case Text
  case Bind
  case Style(property: String)
  case Attr(name: String)
  case Class(name: String)
  case Handler

object SignalBind:

  /** Strict: a typo turned into `data-text` would put a colour in an element's
    * text and look like a rendering bug.
    */
  given Decoder[SignalBind] =
    ConfiguredDecoder.derived(using Strict.configuration)

/** A card in the shared library. What it reads is its `template`'s names
  * ([[fh.view.runtime.render.Templates.card]]), which `validate` holds every
  * node of it to.
  *
  *   - `template`: the card's root element and its content, the root written by
  *     the Pkl library (ADR 0008) with the two [[CardDef.RootHoles]] the
  *     renderer fills: the node's cell classes inside its `class`, and its id,
  *     signal seed and cell bindings after it.
  *   - `layoutCell`: off for a root that must not be a layout box (the tab
  *     anchors under `.fh-tabs`): it has no `fh-cell` class, and `validate`
  *     refuses a node's `cell.layout` on it.
  *   - `regions`: the card's nodes slots, which its Pkl class lists in `slots`;
  *     a card is a leaf (none) or structure (some). Every region is filled by
  *     nodes with ids of their own, so a node's patch never carries a region's
  *     contents and a host changing cannot re-render what it hosts (ADR 0012).
  *     Markup that should move goes in a region as a node; a live bytes slot on
  *     structure is a build error, a signal slot is fine.
  *   - `css`: the card's own structure, after [[Dashboard.css]] and before
  *     `theme.styles` in the cascade (ADR 0020).
  *   - `script`: the body of a setup the card's markup needs, which may
  *     `return` its undo ([[CardScript]]); a theme cannot drop it.
  *   - `jsModules`: the script files it needs ([[JsModule]]).
  */
/** A script file a card's markup needs: where the card says it is, and the
  * `url` a page has it at.
  */
final case class JsModule private (address: String, url: String)
    derives CanEqual

object JsModule:
  def at(address: String): Either[String, JsModule] =
    FrontendAssets
      .at(address)
      .map(JsModule(address, _))
      .toRight(s"no script file at '$address'")

  given Decoder[JsModule] = Decoder.decodeString.emap(at)

/** A card's script, keyed on the page by its card, which is why a script
  * belongs to one card (`Validate`): the page runs `body` once per version and
  * calls what it returns before a new version or when the card leaves the
  * dashboard, so a morph, a swap or a navigation never runs two copies.
  */
final case class CardScript(card: String, body: String) derives CanEqual

case class CardDef(
    template: String,
    layoutCell: Boolean = true,
    regions: Set[String] = Set.empty,
    css: String = "",
    script: Option[String] = None,
    jsModules: List[JsModule] = Nil
) derives ConfiguredDecoder {

  /** Fixed nodes and a pick's case are spelled alike, which lets the document
    * walk thread both into one buffer (issue #237).
    */
  def holeOf(name: String): String = "{{{" + name + "}}}"

  def isStructure: Boolean = regions.nonEmpty

  /** What the template places as `{{{name}}}`, each once, outside every
    * section: the regions and the root's holes.
    */
  def holes: Set[String] = regions ++ CardDef.RootHoles
}

object CardDef:
  val CellClassesHole: String = "cellClasses"
  val CellHole: String = "cell"
  val RootHoles: Set[String] = Set(CellClassesHole, CellHole)

/** The node's cell slots, which the renderer places on its card's root
  * ([[CellKey]]): the layout builders' classes, classes by name, `"1"` for one
  * always there, and custom properties. In wire order, `layout` first, which is
  * the class attribute's. An object so it can grow `grid_options`-style fields
  * without a wire break.
  */
case class Cell(
    layout: List[String] = Nil,
    classes: ListMap[String, ValueExpr] = ListMap.empty,
    styles: ListMap[String, ValueExpr] = ListMap.empty
) derives ConfiguredDecoder:

  /** Keyed once for the render walk: a `ListMap` iterates by building a list,
    * and each root of each paint walks both.
    */
  def ready: Ready.Cell = Ready.Cell(
    layout.map(n => Cell.Entry(n, CellKey.Class(n), Some(true))) ++
      classes.toList.map((n, s) => Cell.Entry(n, CellKey.Class(n), s.constant)),
    styles.toList.map((p, s) => Cell.Entry(p, CellKey.Style(p), s.constant))
  )

  /** The entries that read: a literal class the renderer writes as it is. */
  def live: List[(CellKey, ValueExpr)] =
    classes.toList.collect {
      case (n, s) if s.constant.isEmpty => CellKey.Class(n) -> s
    } ++ styles.toList.collect {
      case (p, s) if s.constant.isEmpty => CellKey.Style(p) -> s
    }

object Cell:
  final case class Entry(
      name: String,
      key: CellKey,
      constant: Option[SlotValue]
  )

  private given Decoder[ListMap[String, ValueExpr]] = Strict.listMap

/** Where a slot is placed: a template slot by its name, a cell slot by its
  * [[CellKey]]. The name stays a bare `String` so a template's lookup allocates
  * nothing, and a cell key never equals one.
  */
type SlotKey = String | CellKey

enum CellKey:
  case Class(name: String)
  case Style(property: String)

  /** A class is on while its bool holds; a style carries its text. */
  def placement: Placement = this match
    case Class(n) => Placement(Some(SignalBind.Class(n)), SlotType.Bool)
    case Style(p) => Placement(Some(SignalBind.Style(p)), SlotType.Text)

object CellKey:
  given CanEqual[SlotKey, SlotKey] = CanEqual.derived

object SlotKey:
  /** For messages. */
  def label(k: SlotKey): String = k match
    case name: String            => name
    case CellKey.Class(name)     => s"cell.classes.$name"
    case CellKey.Style(property) => s"cell.styles.$property"

sealed trait LayoutNode extends LayoutNode.Identified
    derives ConfiguredDecoder {

  def authoredId: Option[String] = this match {
    case c: LayoutNode.Component => c.id
  }
}

object LayoutNode:

  /** Only a component has one: a tab bar's id reaches users through `ui.<id>`,
    * while set members are addressed by entity.
    */
  trait Identified:
    def authoredId: Option[String]

  /** The nodes slot Pkl's `children { … }` fills. Same string as
    * `core/node.pkl`'s `childrenSlot`.
    */
  val DefaultRegion: String = "children"

  /** Leaves and containers alike: a container is a template splicing its
    * regions, so a new kind needs no Scala. The injected vars are `id` and
    * `dashboardSlug`.
    */
  case class Component(
      card: String,
      slots: Map[String, Slot] = Map.empty,
      cell: Option[Cell] = None,
      // Replaces the position-derived id and roots its descendants' — see
      // `authoredIdErrors` for why it is checked.
      id: Option[String] = None,
      // Node variables (issue #209), resolved by name up the ancestors,
      // nearest wins. No allowed-values list: the write refuses what a reader
      // cannot parse.
      vars: List[Dashboard.Declaration] = Nil,
      // Inputs, this node's alone: never resolved up the
      // ancestors, and bound to the slots that read them ([[bound]]).
      inputs: Map[String, ValueExpr] = Map.empty,
      // By the name its template places it under: `{{{tap.callId}}}`.
      calls: Map[String, CallDecl] = Map.empty
  ) extends LayoutNode:

    /** [[slots]] split by kind, once: what every consumer reads. */
    private lazy val byKind: (Map[String, TemplateSlot], Map[String, Fill]) =
      (
        slots.collect { case (n, Slot.Value(s)) => n -> s },
        slots.collect { case (n, Slot.Nodes(f)) => n -> f }
      )

    lazy val valueSlots: Map[String, TemplateSlot] = byKind._1

    lazy val fills: Map[String, Fill] = byKind._2

    /** The nodes slot holding a set, by name: the card's whole template, so a
      * card holds one at most (`validate`).
      */
    lazy val set: Option[(String, Fill.Set)] =
      fills.collectFirst { case (n, s: Fill.Set) => n -> s }

    /** The nodes each nodes slot holds, where it is filled with nodes written
      * down: what renders with the node. A choice's case renders only while its
      * pick shows it ([[Dashboard.picks]]).
      */
    lazy val regions: Map[String, List[LayoutNode]] =
      fills.collect { case (n, Fill.Nodes(Choice.Fixed(ns))) => n -> ns }

    /** Each nodes slot's choice, by name. */
    lazy val chosen: Map[String, Choice.Chosen[List[LayoutNode]]] =
      fills.collect {
        case (n, Fill.Nodes(k: Choice.Chosen[List[LayoutNode]] @unchecked)) =>
          n -> k
      }

    /** Every node a nodes slot can hold, what ids are minted over: its fixed
      * nodes, or its choice's cases in order and the otherwise last, so case
      * `i` has the id a fixed node at index `i` would. A slot holds one fill,
      * so the two never meet.
      */
    lazy val slotNodes: Map[String, List[LayoutNode]] =
      if (chosen.isEmpty) regions
      else
        regions ++ chosen.map((n, k) =>
          n -> (k.cases.flatMap(_.value) ++ k.otherwise.toList.flatten)
        )

    /** [[valueSlots]] and the [[cell]]'s live ones, each with the inputs its
      * CEL names; a cell slot is placed by its key.
      */
    lazy val bound: Map[SlotKey, BoundSlot] =
      valueSlots.map((n, s) =>
        (n: SlotKey) -> BoundSlot.bind(readable, subjectEntity)(s)
      ) ++
        cell.toList
          .flatMap(_.live)
          .map((k, s) =>
            k -> BoundSlot.bindAt(readable, k.placement, subjectEntity)(s)
          )

    /** The names its CEL can read: its own inputs, and the page's variables. */
    def readable: Map[String, ValueExpr] =
      inputs ++ Dashboard.PageReads

    /** Every node below, a choice's every case included, in name order for a
      * reproducible walk; ids do not come from this.
      */
    def allChildren: List[LayoutNode] =
      slotNodes.toList.sortBy(_._1).flatMap(_._2)

    /** Each declared name and its default, `None` for no value. A repeated name
      * keeps the last; `validate` rejects one.
      */
    lazy val defaults: Map[String, Option[String]] =
      vars.map(d => d.name -> d.default).toMap

    /** `validate` holds `entity_id` to a literal. */
    lazy val subjectEntity: Option[String] =
      valueSlots.get(Dashboard.SubjectSlot).flatMap(_.literal)

  case class Step(region: String, index: Int)

  /** The default region contributes only its index, keeping a variable's URL
    * name, `v.<declarer id>.<name>`, short. `validate` rejects an all-digit
    * region name, so the two shapes cannot be confused.
    */
  def segment(s: Step): String =
    if s.region == DefaultRegion then s.index.toString
    else s"${sanitize(s.region)}_${s.index}"

  /** Without the `c` root, for ids nested under something else
    * ([[innerSetId]]).
    */
  def segments(path: List[Step]): String = path.map(segment).mkString("_")

  /** `c_1_0`; underscore-joined, so also a signal-name fragment. */
  def pathId(path: List[Step]): NodeId =
    NodeId.derived(if path.isEmpty then "c" else s"c_${segments(path)}")

  def rootId(node: Identified): NodeId =
    NodeId.derived(node.authoredId.getOrElse("c"))

  def childId(parent: NodeId, step: Step, child: Identified): NodeId =
    child.authoredId.fold(NodeId.derived(s"${parent}_${segment(step)}"))(
      NodeId.derived
    )

  /** Name order, for a reproducible walk; each step names its own region. */
  def steps[N](children: Map[String, List[N]]): List[(Step, N)] =
    children.toList.sortBy(_._1).flatMap { case (region, nodes) =>
      nodes.zipWithIndex.map { case (n, i) => Step(region, i) -> n }
    }

  /** An HTML id and signal-name fragment. Hand-rolled, not `replaceAll`, which
    * compiles its pattern per call: 13.4% of a candidate-set page open
    * (`RenderBench.pageSet`). Returns `s` itself when nothing changes.
    */
  def sanitize(s: String): String = {
    var i = 0
    while (i < s.length && safeIdChar(s.charAt(i))) i += 1
    if (i == s.length) s
    else {
      val out = new java.lang.StringBuilder(s.length)
      val _ = out.append(s, 0, i)
      while (i < s.length) {
        val c = s.charAt(i)
        if (safeIdChar(c)) {
          val _ = out.append(c)
          i += 1
        } else {
          val _ = out.append('_')
          // A surrogate pair is one `_`, as it was under the regex.
          i +=
            (if (
               Character.isHighSurrogate(c) && i + 1 < s.length &&
               Character.isLowSurrogate(s.charAt(i + 1))
             ) 2
             else 1)
        }
      }
      out.toString
    }
  }

  private def safeIdChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
      (c >= '0' && c <= '9') || c == '_'

  /** No clause index, since one case of a member renders. */
  def memberSegment(setId: String, key: String): String =
    s"${setId}_${sanitize(key)}"

  /** A set nested below a set member: `<member>_<case>_<path>`. The case keeps
    * two cases' sets apart, since their member ids are one. Read by the
    * runtime's member graph and walk, and the model's scope walk.
    */
  def innerSetId(member: NodeId, clause: Int, path: List[Step]): NodeId =
    NodeId.derived(s"${member}_${clause}_${segments(path)}")

  /** A node's id `path` down from a set member, as [[childId]] mints it step by
    * step: a clause has no authored ids (`validate`).
    */
  def innerCaseId(member: NodeId, path: List[Step]): NodeId =
    NodeId.derived(s"${member}_${segments(path)}")

  /** A child's id, given where a walk is below a set member: a nested set's is
    * [[innerSetId]], everything else's [[childId]].
    */
  def childIdWithin(
      parent: NodeId,
      step: Step,
      child: LayoutNode,
      within: Option[(NodeId, Int, List[Step])]
  ): NodeId =
    (child, within) match {
      case (c: Component, Some((member, clause, path))) if c.set.isDefined =>
        innerSetId(member, clause, path :+ step)
      case _ => childId(parent, step, child)
    }

/** All presentation, so the server is tied to no CSS framework.
  *
  *   - `tokens`/`tokensDark`: HA theme variables as `--<name>`; the dark set
  *     applies under `prefers-color-scheme: dark`.
  *   - `stylesheets`: render-blocking.
  *   - `deferredStylesheets`: loaded without blocking first paint, so only for
  *     what the layout survives without (an icon font).
  *   - `scripts`: module scripts, run after first paint.
  *   - `inlineScripts`: setup bodies run before first paint (document listeners
  *     the first element needs), in the card-script set, so each may return its
  *     undo. Emitted verbatim, like `styles`.
  *   - `offlineBanners`: the connection banners' markup, placed in the page
  *     shell; empty shows none.
  *   - `classes`: what the theme adds to, or puts in place of, an `fh-` class
  *     in card and cell markup ([[ThemeClasses]]).
  */
case class Theme(
    tokens: Map[String, String] = Map.empty,
    tokensDark: Map[String, String] = Map.empty,
    stylesheets: List[String] = Nil,
    deferredStylesheets: List[String] = Nil,
    scripts: List[String] = Nil,
    inlineScripts: List[String] = Nil,
    styles: String = "",
    offlineBanners: String = "",
    classes: ThemeClasses = ThemeClasses.empty
) derives ConfiguredDecoder

/** The build phase's artifact.
  *
  *   - `card`: the tree's root, a built dashboard's page card (`core/page.pkl`,
  *     the node `root`). A dashboard a test writes in Scala may root at any
  *     card, rendered with no frame.
  *   - `theme`: the site's, which only the root sets and every island wears
  *     (ADR 0021).
  *   - `slug`: the site's `islands` key, applied by `DashboardBuild.decode`
  *     before validation.
  *   - `css`: the base every dashboard gets, here rather than on [[Theme]] so a
  *     theme cannot drop it, only override it (ADR 0020).
  *   - `failedLabel`: a template with a `{{text}}` hole, the line shown where a
  *     read could not be answered. Empty shows nothing.
  *   - `title`: `None` falls back to the slug.
  *   - `access`: `None` until the build folds in the site default.
  *   - `around`: the variables it reads of the islands around it, by name, as
  *     they are at its place (`PlacedIslands`). Never on the wire.
  */
case class Dashboard(
    cards: Map[String, CardDef],
    card: LayoutNode,
    theme: Option[Theme] = None,
    slug: String = "dashboard",
    title: Option[String] = None,
    css: String = "",
    failedLabel: String = "",
    access: Option[Access] = None,
    around: Map[String, Dashboard.InScope] = Map.empty
):

  def isRoot: Boolean = slug == Dashboard.RootSlug

  /** Whether islands stand in it. */
  lazy val holdsIslands: Boolean =
    def holds(n: LayoutNode): Boolean = n match
      case c: LayoutNode.Component =>
        c.card == Dashboard.IslandsCard || Dashboard.childrenOf(c).exists(holds)
    holds(card)

  /** What its ids start with ([[Dashboard.withOwnIds]]): its name, as an id can
    * spell it, but for a leading `_`: a signal's name takes `__` for the end of
    * an id. Two that come out alike are refused where they meet
    * (`PlacedIslands`).
    */
  def idPrefix: String =
    slug.replaceAll("[^A-Za-z0-9_]", "_").replaceAll("^_+", "") + "_"

  /** Every entity this dashboard can ever address — what a viewer's variable
    * value may make a fetch read (ADR 0023). Static and sound: a set's
    * candidate list is fixed at build time (ADR 0003). A tap is bounded by
    * [[calls]] instead.
    */
  lazy val referencedEntities: Set[String] = {
    def fromSlots(
        slots: Map[SlotKey, BoundSlot],
        subject: Option[String]
    ): List[String] =
      slots.values.toList.flatMap(s => s.entityId.toList ++ s.valueEntities) ++
        subject.toList

    def walk(n: LayoutNode): List[String] = n match {
      case c: LayoutNode.Component =>
        fromSlots(c.bound, c.subjectEntity) ++ c.allChildren.flatMap(walk) ++
          c.set.toList.flatMap((_, s) =>
            s.candidateEntities ++ s.nodes.flatMap(walk)
          )
    }

    walk(card).toSet
  }

  /** Every call a node of this dashboard places, by id: the allowlist for the
    * call route (ADR 0023). Equal declarations are one entry.
    */
  lazy val calls: Map[CallId, CallDecl] = {
    def walk(n: LayoutNode): List[CallDecl] = n match {
      case c: LayoutNode.Component =>
        c.calls.values.toList ++ c.allChildren.flatMap(walk) ++
          c.set.toList.flatMap((_, s) => s.nodes.flatMap(walk))
    }

    walk(card)
      .map(d => d.id -> d)
      .toMap
  }

  /** What the live subscription asks HA for: [[referencedEntities]] plus what
    * only decides — clause guards and state conditions, whose entity may be
    * rendered nowhere. With the narrower set a dashboard paints right and then
    * never reacts.
    */
  lazy val watchedEntities: Set[String] = {
    def deciders(n: LayoutNode): List[String] = n match {
      case c: LayoutNode.Component =>
        c.vars.flatMap(_.initialTransform).map(_.entityId) ++
          c.allChildren.flatMap(deciders) ++
          c.set.toList.flatMap((_, s) =>
            s.members.values.toList.flatMap(_.entities) ++
              s.nodes.flatMap(deciders)
          )
    }

    // A call is evaluated at the press, and an entity only a call or a set
    // call's guard names would otherwise be missing from the store.
    referencedEntities ++ calls.values.flatMap(_.all.flatMap(_.entities)) ++
      deciders(card) ++ picks.values.flatMap(_.choice.by.entities)
  }

  /** Every nodes slot's `Chosen` fill, by its id ([[Dashboard.pickId]]), with
    * its cases' node ids: case `i` has the id a fixed node at index `i` of the
    * slot would, the otherwise after the cases
    * ([[LayoutNode.Component.slotNodes]]). The build's hoist walks the cases
    * under the same ids.
    */
  lazy val picks: Map[NodeId, Dashboard.Pick] =
    index.all
      .flatMap { ix =>
        val kids = index.children(ix)
        index.node(ix).chosen.toList.sortBy(_._1).map { (slot, k) =>
          Dashboard.Pick(
            index.id(ix),
            slot,
            k,
            index.within(ix),
            kids.filter(index.step(_).exists(_.region == slot)).map(index.id)
          )
        }
      }
      .map(p => p.group -> p)
      .toMap

  /** Every node, the one walk minting ids ([[TreeIndex]]). */
  lazy val index: TreeIndex = TreeIndex.of(card)

  /** Human-readable errors, empty when valid. `locateTransform` maps a
    * transform to a source location for the message.
    */
  def validate(
      locateTransform: String => Option[String] = _ => None
  ): List[String] =
    Validate(this, locateTransform, cardsIn(None), failedLabelIn(None)).left
      .getOrElse(Nil)

  /** The theme this dashboard is served in. */
  def wearing(siteTheme: Theme): Theme = theme.getOrElse(siteTheme)

  // Each template once, `theme`'s classes applied, so what a build checks is
  // what renders. Without one the checks answer the same: `theme.pkl` holds a
  // class rule to `[\w -]*`, so it places no hole.
  private def cardsIn(
      theme: Option[ThemeClasses]
  ): Map[String, Either[String, Templates.Card]] =
    cards.map((name, cd) =>
      name -> Templates.card(
        name,
        theme.fold(cd.template)(_.rewriteTemplate(cd.template)),
        cd.holes
      )
    )

  private def failedLabelIn(
      theme: Option[ThemeClasses]
  ): Either[String, Templates.Card] =
    Templates.card(
      "failedLabel",
      theme.fold(failedLabel)(_.rewriteTemplate(failedLabel)),
      Set.empty
    )

  def allFetches: List[SlotRead] =
    fetchesIn(card)

  /** Every expression a decision reads, beside where it is read: a set's
    * clauses and order, a `valueWhile` and the inputs it reads, a choice over
    * state, a set a press acts on. Each asks its fetches every version, so none
    * reads a window a variable chooses.
    */
  lazy val decisionExprs: List[(String, ValueExpr)] = {
    def walk(n: LayoutNode): List[(String, ValueExpr)] = n match
      case c: LayoutNode.Component =>
        c.bound.toList.sortBy((k, _) => SlotKey.label(k)).flatMap { (k, s) =>
          s.valueWhile.toList
            .flatMap(w => w.expr :: w.inputs.values.toList)
            .map(s"slot '${SlotKey.label(k)}''s valueWhile" -> _)
        } ++ c.allChildren.flatMap(walk) ++ c.set.toList.flatMap { (_, s) =>
          s.orderBy.map("a set's order" -> _.by) ++
            s.members.toList.sortBy(_._1).flatMap { (_, m) =>
              m match
                case Choice.Chosen(by, _, _) => List("a set's clause" -> by)
                case Choice.Fixed(_)         => Nil
            } ++ s.nodes.flatMap(walk)
        }

    // A choice reading a variable is decided per viewer, so it is left out
    // (and reads no fetch: `chosenErrors`).
    walk(card) ++ picks.toList.sortBy(_._1).collect {
      case (gid, p) if p.choice.by.variables.isEmpty =>
        s"the choice at '$gid'" -> p.choice.by
    } ++ calls.toList
      .sortBy(_._1)
      .flatMap((_, d) => d.all.map(d.named -> _))
  }

  /** Every fetch a decision reads ([[decisionExprs]]), beside where. */
  lazy val decisionFetches: List[(String, FetchTemplate)] =
    decisionExprs.flatMap((where, e) => e.fetches.map(where -> _)).distinct

  /** Node variables in scope at every node, by name (issue #209). A choice's
    * case is a node below its host, so a chooser above a tab bar reaches the
    * charts in its panels. A set member is walked under its own id
    * ([[LayoutNode.memberSegment]], static since the candidates are), starting
    * from the set's scope, so a clause's declaration is that member's own
    * (#556). Every clause of a candidate shares the id, so their scopes merge:
    * a choice survives the member moving to another clause. Under them all, the
    * page's variables where they are read, and what is [[around]].
    */
  lazy val varScopes: Map[NodeId, Map[String, Dashboard.InScope]] = {
    val page =
      around ++ Dashboard.PageScope.view.filterKeys(readsAround)
    index.all.toList
      .groupMapReduce(index.id)(ix => page ++ ownScopes(ix.toInt))(_ ++ _)
  }

  /** What its own nodes declare at or above each, by `Ix`. */
  private lazy val ownScopes: Vector[Map[String, Dashboard.InScope]] = {
    val scopes =
      scala.collection.mutable.ArrayBuffer.empty[Map[String, Dashboard.InScope]]
    // Pre-order: a parent's scope is in before its children's.
    index.all.foreach { ix =>
      // A nested declaration replacing the entry is shadowing.
      scopes += index.parent(ix).fold(Map.empty)(p => scopes(p.toInt)) ++
        index
          .node(ix)
          .vars
          .map(d => d.name -> Dashboard.InScope(index.id(ix), d))
    }
    scopes.toVector
  }

  /** The variables it reads or chooses that none of its own nodes declares
    * there: the page's own, or one of an island around it.
    */
  lazy val readsAround: Set[String] =
    index.all.flatMap { ix =>
      val c = index.node(ix)
      val read = c.bound.values.flatMap(_.variables) ++
        c.chosen.values.flatMap(_.by.variables) ++
        c.set.toList.flatMap((_, s) =>
          s.orderBy.toList.flatMap(_.by.variables) ++
            s.members.values.flatMap {
              case Choice.Chosen(by, _, _) => by.variables
              case Choice.Fixed(_)         => Nil
            }
        ) ++
        c.calls.values.flatMap(_.each).collect {
          case CallDecl.SetVar(name, _) => name
        }
      read.filterNot(ownScopes(ix.toInt).contains)
    }.toSet

  /** What an island in its `c.islands` sees of it. */
  def scopeInside: Map[String, Dashboard.InScope] =
    index.all
      .find(index.node(_).card == Dashboard.IslandsCard)
      .fold(Map.empty)(ix => ownScopes(ix.toInt))

  /** At declared values. A clause that will not match still contributes: the
    * snapshot is resolved before the walk decides.
    */
  def fetchesIn(
      n: LayoutNode,
      start: Dashboard.Declared = Map.empty
  ): List[SlotRead] =
    scopedSlots(n, start).flatMap { case (s, scope) =>
      s.fetches.flatMap(a =>
        a.fetch
          .resolve(FetchTemplate.atDeclared(scope))
          .map(SlotRead(_, a.stage))
      )
    }.distinct

  /** What decides every fetch not written down, each compiled once
    * ([[Ready.Compile]]). A decision's is (`validate`), so a slot's are all.
    */
  lazy val choiceBys: List[ValueExpr] =
    scopedSlots(card, Map.empty)
      .flatMap(_._1.fetches)
      .flatMap(_.fetch.by)
      .distinctBy(_.inputKey)

  /** What it asks that none of `providers` answers, or answers otherwise than
    * is written.
    */
  def undeclared(providers: List[Provider[?, ?]]): List[String] = {
    def offered[A](
        provider: String,
        name: String,
        what: String,
        has: Provider[?, ?] => List[A],
        nameOf: A => String
    ): Either[String, (Provider[?, ?], A)] =
      for {
        p <- providers
          .find(_.name == provider)
          .toRight(
            s"unknown provider '$provider', asked for its $what '$name' — one of " +
              providers.map(_.name).mkString(", ")
          )
        one <- has(p)
          .find(nameOf(_) == name)
          .toRight(
            s"the provider '$provider' has no $what '$name' — one of " +
              has(p).map(nameOf).mkString(", ")
          )
      } yield (p, one)

    def fetchErrors(
        where: String,
        f: FetchTemplate,
        decides: Boolean
    ): List[String] =
      offered(f.provider, f.name, "fetch", _.fetches, _.name).fold(
        List(_),
        (p, its) => {
          val asked = s"'${f.provider}.${f.name}'"
          Option
            .when(f.gives != its.gives)(
              s"$where takes $asked for ${f.gives.wire}, which it gives as " +
                its.gives.wire
            )
            .toList ++
            Option.when(f.ofSession != (p.lives == Lives.WithSession))(
              s"$where takes $asked for " +
                (if (f.ofSession) "one page's own, which it is not"
                 else "the same on every page, which it is not")
            ) ++
            Option.when(decides && p.access != Access.Public)(
              s"$where reads $asked, which does not answer everyone: a " +
                "decision is made once for every viewer"
            ) ++
            f.input.all.flatMap(its.problem(_)).map(e => s"$where $e")
        }
      )

    val shown = for {
      ix <- index.all.toList
      (k, slot) <- index
        .node(ix)
        .bound
        .toList
        .sortBy((k, _) => SlotKey.label(k))
      ask <- slot.fetches
      e <- fetchErrors(
        s"${index.id(ix)}: slot '${SlotKey.label(k)}'",
        ask.fetch,
        decides = false
      )
    } yield e
    val decided = decisionFetches.flatMap(fetchErrors(_, _, decides = true))
    val pressed = calls.values.toList
      .flatMap(_.each)
      .collect { case CallDecl.Command(c, _) =>
        offered(c.provider, c.name, "command", _.commands, _.name)
          .fold(List(_), _ => Nil)
      }
      .flatten
    (shown ++ decided ++ pressed).distinct
  }

  /** `scope` is where a tree starts. */
  private def scopedSlots(
      n: LayoutNode,
      scope: Dashboard.Declared
  ): List[(BoundSlot, Dashboard.Declared)] = n match
    case c: LayoutNode.Component =>
      val here = scope ++ c.defaults
      c.bound.values.toList.map(_ -> here) ++
        c.allChildren.flatMap(scopedSlots(_, here)) ++
        c.set.toList.flatMap((_, s) => s.nodes.flatMap(scopedSlots(_, here)))

  /** [[validate]] plus the compiled tree and templates, so the renderer never
    * recompiles or defends against a bad expression. `theme` is the one it
    * wears, compiled, shared with every dashboard that wears it.
    */
  def compiledIn(
      theme: CompiledTheme,
      locateTransform: String => Option[String]
  ): Either[List[String], Dashboard.Validated] =
    val worn = Some(theme.classes)
    for
      templates <- Validate(
        this,
        locateTransform,
        cardsIn(worn),
        failedLabelIn(worn)
      )
      ready <- Ready
        .Compile(Evaluator.Scope())
        .dashboard(this, theme)
        .leftMap(m => List(m.message))
    yield Dashboard.Validated(this, ready, templates)

object Dashboard:

  /** A pick's id: its host's, and inside a set member's clause
    * `<host>_k<clause>`, since every clause of a member gives its nodes the
    * same ids, so two clauses' sliders would pool their heads into one pick
    * (#556). No derived node id has a lone `k<n>` segment, since a step is an
    * index or `<region>_<index>` ([[LayoutNode.segment]]) and an entity id
    * carries a `.`.
    */
  def pickId(host: NodeId, clause: Option[Int]): NodeId =
    clause.fold(host)(k => NodeId.derived(s"${host}_k$k"))

  /** What a variable-selected group's members are selected at, for a message:
    * an index group as the range an author thinks of.
    */
  def membersText(values: List[String]): String =
    if (values == values.indices.map(_.toString).toList)
      s"a member index (0..${values.size - 1})"
    else s"one of its members' values (${values.mkString(", ")})"

  /** A node variable as seen from a node: who declared it, and how. */
  final case class InScope(declarer: NodeId, declaration: Declaration)

  /** The variables in scope at a node, by name, each at its declared value
    * (`None`: no value).
    */
  type Declared = Map[String, Option[String]]

  /** One node's declaration of a node variable: its default (`None`: it holds
    * no value until a viewer chooses), whether a choice is mirrored into the
    * URL (ADR 0005) and pushed as a history entry, and where a session opens it
    * instead of at the default, evaluated once as the session opens and never
    * followed, so a head does not move under the viewer's finger. One that is
    * not `shadowable` may not be declared again below it.
    */
  final case class Declaration(
      name: String,
      default: Option[String],
      inUrl: Boolean = true,
      initialTransform: Option[InitialTransform] = None,
      inHistory: Boolean = false,
      shadowable: Boolean = true
  )

  object Declaration:
    /** The wire's `default` is a value or `{}`, since a `null` is dropped (ADR
      * 0006); an absent one is still an error.
      */
    private given Decoder[Option[String]] = Decoder.instance(c =>
      c.as[String]
        .map(Some(_))
        .orElse(c.as[io.circe.JsonObject].map(_ => None))
    )

    given Decoder[Declaration] = Decoder.instance(c =>
      for
        name <- c.get[String]("name")
        default <- c
          .downField("default")
          .success
          .toRight(
            io.circe.DecodingFailure("a declaration has no default", c.history)
          )
          .flatMap(_.as[Option[String]])
        inUrl <- c.getOrElse[Boolean]("inUrl")(true)
        initial <- c.get[Option[InitialTransform]]("initialTransform")
        inHistory <- c.getOrElse[Boolean]("inHistory")(false)
        shadowable <- c.getOrElse[Boolean]("shadowable")(true)
      yield Declaration(name, default, inUrl, initial, inHistory, shadowable)
    )

  /** Where a session opens a node variable: CEL over one entity's state. */
  final case class InitialTransform(entityId: String, transform: String)
      derives ConfiguredDecoder:
    /** The one spelling of its key: validated, compiled and run by it. */
    def celKey: Cel.Key = Cel.Key(transform)

  /** The slot naming a card's subject, which Pkl names on every other slot that
    * names no entity. Not HA's `entity_id` field or `fh.Entity`'s, which share
    * only the spelling.
    */
  val SubjectSlot: String = "entity_id"

  /** The slot holding the URL a tap navigates to (`tap.pkl`'s `navPath`), held
    * to a page the site has (`PlacedIslands`).
    */
  val LinkSlot: String = "navPath"

  /** A CEL identifier. A reserved word fails the expression's compile. */
  val InputName: scala.util.matching.Regex =
    "[A-Za-z_][A-Za-z0-9_]*".r

  /** A CSS custom property name; a plain property would fight the theme. */
  val CustomProperty: scala.util.matching.Regex = "--[A-Za-z0-9_-]+".r

  // `card` is the page here and `root` on the wire, where `card` is the
  // author's, the page's body.
  given Decoder[Dashboard] = {
    given Decoder[Map[String, InScope]] = Decoder.const(Map.empty)
    given Configuration = summon[Configuration].withTransformMemberNames {
      case "card" => "root"
      case other  => other
    }
    ConfiguredDecoder.derived[Dashboard]
  }

  /** Constructed only by [[Dashboard.compiledIn]]: the type is the proof, so
    * its constructor, `apply` and `copy` are private to the model.
    */
  case class Validated private[model] (
      dashboard: Dashboard,
      // What the runtime walks; `dashboard` is the source it came from.
      ready: Ready.Dashboard,
      templates: Templates,
      // Resolved once by the build ([[withAccess]]). The default is the
      // restrictive one, so forgetting to resolve demands a login.
      access: Access = Access.default
  ):
    def withAccess(siteDefault: Access): Validated =
      copy(access = dashboard.access.getOrElse(siteDefault))

    /** The theme it is served in, as authored: its own or the site's. */
    def worn: Theme = ready.theme.authored

    /** Its own inline CSS and JS, each through `css` or `script`: what the
      * minifier replaces; its theme comes minified. `dashboard` stays as
      * authored, so an unchanged build is still recognised.
      */
    def inline(css: String => String, script: String => String): Validated =
      val cards = ready.cards.view
        .mapValues(c => c.copy(css = css(c.css), script = c.script.map(script)))
        .toMap
      copy(ready =
        ready.copy(
          cards = cards,
          css = css(ready.css)
        )
      )

  def cardScriptsOf(cards: List[(String, CardDef)]): List[CardScript] =
    cards
      .sortBy(_._1)
      .flatMap((name, c) => c.script.map(CardScript(name, _)))

  /** What a failed read gives [[Dashboard.failedLabel]]. */
  val FailedLabelHoles: Set[String] = Set("text")

  /** The page card's node, the root of a built dashboard's tree. */
  val PageRootId: NodeId = NodeId.PageRoot

  /** Where a walk is below a set member: the member, its clause and the steps
    * down from it, which a nested set's id spells ([[LayoutNode.innerSetId]]).
    */
  type Within = Option[(NodeId, Int, List[LayoutNode.Step])]

  /** The choice filling `host`'s nodes slot `slot`, `within` a set member's
    * clause where it is in one, and its cases' node ids in order, the
    * otherwise's last.
    */
  final case class Pick(
      host: NodeId,
      slot: String,
      choice: Choice.Chosen[List[LayoutNode]],
      within: Within,
      cases: List[NodeId]
  ):
    def clause: Option[Int] = within.map(_._2)
    def group: NodeId = Dashboard.pickId(host, clause)

  /** The vars the renderer gives every node, a pure function of its id. Here
    * rather than in `Renderer` so [[injectedStatic]] is derived from it.
    */
  def structuralVars(id: NodeId, slug: String): Map[String, String] =
    Map(
      "id" -> id,
      // For a URL built in a template: every call names whose it is.
      "dashboardSlug" -> slug
    )

  /** The backend-injected vars a template may read without the node setting
    * them.
    */
  val injectedStatic: Set[String] =
    structuralVars(NodeId.derived(""), "").keySet

  /** How a template places a slot's view. */
  def spell(slot: String, view: Templates.View): String = view match
    case Templates.View.Has    => s"{{#$slot.has}}…{{/$slot.has}}"
    case Templates.View.Signal => s"{{$slot.signal}}"
    case v                     => s"{{{$slot.${v.spelling}}}}"

  /** The card the page's next island stands in (`base/islands.pkl`), and its
    * nodes slot, which the walk fills ([[Renderer.renderBodyInto]]).
    */
  val IslandsCard: String = "islands"
  val InnerSlot: String = "inner"

  /** The site's own island, round every page, which no path names. */
  val RootSlug: String = "_site"

  /** `slug` in a message to its author. */
  def called(slug: String): String =
    if (slug == RootSlug) "the site's own card" else s"island '$slug'"

  /** What [[PagePath.Name]] reads. */
  val PathKey: VarKey = VarKey(NodeId.derived("page"), PagePath.Name)

  /** What [[Access.Viewer]] reads. */
  val ViewerKey: VarKey = VarKey(PathKey.declarer, Access.Viewer)

  /** The page's variables: no node declares one, so it is one key, and one
    * signal, on every island of a page. The session sets them, and nobody else
    * can ([[fh.view.runtime.session.PagePart.values]]).
    */
  val PageVars: Set[String] = Set(PathKey.name, ViewerKey.name)

  /** Those an expression's CEL reads by name. */
  private[model] val PageReads: Map[String, ValueExpr] =
    Map(PathKey.name -> ValueExpr(Value.Var(PathKey.name)))

  private val PageScope: Map[String, InScope] =
    PageVars
      .map(name =>
        name -> InScope(
          PathKey.declarer,
          Declaration(name, default = None, inUrl = false)
        )
      )
      .toMap

  /** `d` with every id starting with its name. Several islands are in one
    * document, and what a navigation sends of the next is there before the last
    * has left it.
    */
  def withOwnIds(d: Dashboard): Dashboard = {
    // The unnamed take theirs from the nearest named above, which the root is.
    def prefixed(n: LayoutNode): LayoutNode = n match
      case c: LayoutNode.Component =>
        c.copy(
          id = c.id.map(d.idPrefix + _),
          slots = c.slots.view.mapValues {
            case Slot.Nodes(Fill.Nodes(ch)) =>
              Slot.Nodes(Fill.Nodes(ch.map(_.map(prefixed))))
            case Slot.Nodes(s: Fill.Set) =>
              Slot.Nodes(
                s.copy(members =
                  s.members.view.mapValues(_.map(prefixed)).toMap
                )
              )
            case v => v
          }.toMap
        )
    d.copy(card = prefixed(d.card))
  }

  /** Every node a slot of `c` can hold, a set's clauses included. */
  private def childrenOf(c: LayoutNode.Component): List[LayoutNode] =
    c.allChildren ++ c.set.toList.flatMap((_, s) => s.nodes)

  /** A slot the server reads itself, so no template need name it. */
  def readByRenderer(slot: String): Boolean =
    slot == SubjectSlot || slot == LinkSlot
