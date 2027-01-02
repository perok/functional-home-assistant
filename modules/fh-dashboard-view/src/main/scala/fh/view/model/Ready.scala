package fh.view.model

import cats.syntax.all.*
import fh.view.runtime.decide.{Cel, Evaluator}
import fh.view.runtime.homeassistant.EntityState
import fh.view.runtime.render.CompiledTheme
import fh.view.fetch.FetchKey

import scala.collection.immutable.ListMap

/** The compiled model: what `Dashboard.compiledIn` walks the wire into, every
  * expression beside its run, and all the runtime reads. A class here stands in
  * for a wire class that holds an expression or a node; the rest are shared.
  */
object Ready:

  /** Shared with [[LayoutNode]], so one id scheme mints both trees' ids. */
  sealed trait Node extends LayoutNode.Identified:
    def ix: Ix
    def id: NodeId

  /** `ix`, `id`, `clause` and `group` are its [[TreeIndex]] entry's: the render
    * walk reads them rather than minting ids per paint.
    */
  final case class Component(
      ix: Ix,
      id: NodeId,
      clause: Option[Int],
      group: NodeId,
      card: String,
      slots: Map[SlotKey, Slot],
      content: Content,
      cell: Option[Cell],
      authoredId: Option[String],
      vars: List[fh.view.model.Dashboard.Declaration],
      subjectEntity: Option[String],
      calls: Map[String, Placed] = Map.empty
  ) extends Node:

    /** Every node its nodes slots hold, a pick's every case included; not a
      * set's members, which are their own.
      */
    lazy val regions: Map[String, List[Node]] = content match
      case Content.Fixed(r)                     => r
      case Content.Live(slot, p: LiveFill.Pick) => Map(slot -> p.cases)
      case Content.Live(_, _: LiveFill.Set)     => Map.empty

    /** Name order, for a reproducible walk; ids do not come from this. */
    def allChildren: List[Node] = regions.toList.sortBy(_._1).flatMap(_._2)

    /** The reverse index. Empty means static HTML, never patched. */
    lazy val liveEntities: List[String] =
      BoundSlot.liveEntities(slots.values.map(_.bound))

    /** [[liveEntities]] with the part each read takes: what the index keys. */
    lazy val liveFields: List[EntityRead] =
      BoundSlot.liveFields(slots.values.map(_.bound))

    /** [[liveEntities]] without signal slots: those that can move its bytes. */
    lazy val liveEntitiesAsBytes: List[String] =
      BoundSlot.liveEntitiesAsBytes(slots.values.map(_.bound))

    /** Per slot, each with the `valueWhile` it waits for. Not in
      * [[liveEntities]]: otherwise a sensor ticking every second would refetch
      * its history every second. One whose `valueWhile` alone reads a fetch is
      * here for that one. Ungated where its `valueWhile` reads nothing: asking
      * too much is safe where too little raises.
      */
    lazy val fetching: List[Fetching] =
      slots.values.toList.flatMap { s =>
        val asks = s.shape match
          case SlotShape.State(src) => src.fetches
          case SlotShape.Fetch(q)   => List(q)
        val gate = s.gate.filter(g =>
          g.entity.isDefined || g.variables.nonEmpty || g.reads.nonEmpty
        )
        Option.when(asks.nonEmpty || gate.exists(_.reads.nonEmpty))(
          Fetching(asks, gate)
        )
      }

    /** Every ask, whatever the `valueWhile`s decide: what a variable's value is
      * checked against (ADR 0023).
      */
    lazy val fetches: List[SlotAsk] = fetching.flatMap(_.asks).distinct

    /** The node variables its slots read: a write re-renders it for that
      * viewer. Not a `chosenSignal`'s, which the browser follows itself.
      */
    lazy val variables: Set[String] =
      slots.values
        .filter(_.chosenSignal.isEmpty)
        .flatMap(_.bound.variables)
        .toSet

    /** Whether its signals' values are every viewer's at a state version. Not
      * where it reads a fetch: an answer has a version of its own, so two
      * viewers at one version of the store may hold different ones.
      */
    lazy val signalsShared: Boolean =
      fetching.isEmpty && !slots.values.exists(s =>
        s.signal.isDefined && s.chosenSignal.isEmpty && s.bound.perViewer
      )

  /** What a node's nodes slots hold: nodes written down, or one live fill,
    * which is its card's whole template (`validate`).
    */
  enum Content:
    case Fixed(regions: Map[String, List[Node]])
    case Live(slot: String, fill: LiveFill)

  enum LiveFill:
    /** Every case, the otherwise last, and what shows one: `by` read once, a
      * node `variable` per viewer, and its case looked up ([[Ready.Pick]]).
      */
    case Pick(
        cases: List[Node],
        by: Condition,
        variable: Option[String],
        byKey: Map[Any, Int],
        otherwise: Option[Int]
    )
    case Set(fill: SetFill)

  /** A node's set: `order` is `None` where the candidates are already in order.
    * Not a case class: `MemberGraph`'s sources hold it, and hashing one walked
    * every member (`publishSet` 11 µs -> 1.4 ms).
    */
  final class SetFill(
      val candidates: List[String],
      val members: Map[String, MemberChoice],
      val order: Option[Evaluator.Keys],
      val limit: Option[Int],
      val of: IdKind = IdKind.Entity
  )

  /** What renders for one candidate: `guard` read for it, and the case it reads
    * as, else nothing. `byKey` is each case's key as the evaluator reads it
    * ([[Lit.raw]]) to its index in `nodes`; an unguarded member is its one
    * node.
    */
  final case class MemberChoice(
      guard: Option[Condition],
      nodes: Vector[Component],
      byKey: Map[Any, Int]
  ):
    /** The index of the node `read` picks, else -1. Keyed by the raw value, not
      * [[Lit.key]]'s string: a member is decided on every change its guard
      * reads, and the string cost `publishSetNamedGuard` 17% more allocation.
      */
    def pick(read: Any): Int = read match
      case i: java.lang.Integer =>
        byKey.getOrElse(java.lang.Long.valueOf(i.longValue), -1)
      case _ => byKey.getOrElse(read, -1)

  /** A guard or a pick's condition, and the entities, fetches and node
    * variables it reads; `variables` is in a fixed order, which a per-values
    * memo keys by.
    */
  final case class Condition(
      run: Evaluator.Run,
      entities: List[String],
      fields: List[EntityRead],
      reads: Set[SlotRead],
      variables: List[String],
      // What it reads run for a candidate, the candidate's own fields included,
      // which `fields` (named entities only) leaves out.
      readsFor: String => List[EntityRead]
  )

  /** A slot's run, and its bind pass's facts, each read once: a paint reads
    * them per slot, and several are `def`s on [[BoundSlot]] (`shape`
    * allocates).
    */
  final case class Slot(
      bound: BoundSlot,
      run: Evaluator.Run,
      valueWhile: Option[Slot],
      gate: Option[Fetching.Gate],
      // What moves its value besides its own entity: an aggregate the step
      // holds by its number.
      moved: List[Either[Int, EntityRead]],
      // The fetches that move it, none read only inside such an aggregate.
      movedByFetch: List[FetchTemplate]
  ):
    val entityId: Option[String] = bound.entityId
    val reads: Reads = bound.reads
    val constant: Option[SlotValue] = bound.constant
    val default: Option[Lit] = bound.default
    val themed: Boolean = bound.themed
    val fetch: Option[FetchTemplate] = bound.fetch
    val shape: SlotShape = bound.shape
    val valueKey: String = bound.valueKey
    val signal: Option[SignalBind] = bound.signal

    /** Never for a literal (`validate` rejects it) or a non-live slot, whose
      * inline seed is the whole story. Answering `None` everywhere yields the
      * plain form (ADR 0017).
      */
    val signalBind: Option[SignalBind] =
      signal.filter(_ => constant.isEmpty && reads == Reads.Live)
    val isBool: Boolean = bound.isBool
    val chosenSignal: Option[VarTest] = bound.chosenSignal
    val isNumber: Boolean = bound.`type` == SlotType.Number
    val bypassUnavailable: Boolean = bound.bypassUnavailable

  /** A cell's entries, keyed once for the render walk; its live slots are its
    * node's [[Component.slots]].
    */
  final case class Cell(
      classSlots: List[fh.view.model.Cell.Entry],
      styleSlots: List[fh.view.model.Cell.Entry]
  )

  /** A pick where it stands: its host `node`, whose id, clause and cases' ids
    * are the pick's, and what decides it. Its key is the host's `group`.
    */
  final case class Pick(node: Component, choice: LiveFill.Pick):
    def host: NodeId = node.id
    def clause: Option[Int] = node.clause
    val cases: Vector[NodeId] = choice.cases.map(_.id).toVector
    def by: Condition = choice.by
    def variable: Option[String] = choice.variable

    /** Decided at the viewer's values and reading state too, or a computed read
      * of a variable: not a lookup of one, so kept per values.
      */
    def readsViewer: Boolean = variable.isEmpty && by.variables.nonEmpty

    /** The case `read` picks: the one keyed by it, else the otherwise, else
      * none. Keyed by the raw value, as [[MemberChoice.pick]] is.
      */
    def decide(read: Any): Option[Int] =
      (read match
        case i: java.lang.Integer =>
          choice.byKey.get(java.lang.Long.valueOf(i.longValue))
        case _ => choice.byKey.get(read)
      ).orElse(choice.otherwise)

  /** A declared call ready to run at the press: its steps, in order. */
  sealed trait Call:
    def decl: CallDecl
    def steps: List[Step]

  /** What one step of a press runs. */
  sealed trait Step extends Call:
    def steps: List[Step] = List(this)

  /** Every field ready to run, and the fetches any of them reads, which the
    * press answers first.
    */
  final class ServiceCall(
      val decl: CallDecl.Service,
      val service: Evaluator.Run,
      val target: ListMap[IdKind, List[Evaluator.Run]],
      val exclude: ListMap[IdKind, List[Evaluator.Run]],
      val data: ListMap[String, Evaluator.Run],
      val reads: Set[SlotRead]
  ) extends Step

  final case class SetVarCall(decl: CallDecl.SetVar) extends Step

  final case class CommandCall(decl: CallDecl.Command) extends Step

  final case class SequenceCall(decl: CallDecl.Sequence, steps: List[Step])
      extends Call

  /** A call as a node places it: its id, and each field the node sees with the
    * slot the build added for it, a `Handler` signal holding the field's output
    * as the page shows it.
    */
  final case class Placed(id: CallId, seen: List[(CallField, String)])

  /** Every component under `n`: each case of a pick, and each node a set's
    * members can render.
    */
  def components(n: Node): Iterator[Component] = n match
    case c: Component =>
      Iterator(c) ++ (c.content match
        case Content.Live(_, LiveFill.Set(s)) =>
          s.members.values.iterator.flatMap(_.nodes)
        case _ => c.allChildren.iterator
      ).flatMap(components)

  /** A seen field's slot: a name no Pkl slot can have, holding a `.`. */
  def seenSlot(call: String, field: CallField): String =
    s"$call.seen.${field.name}"

  /** The compile walk, from `validate`'s typing of each slot; a `Left` is an
    * expression `validate` passed but that does not compile.
    */
  final class Compile(scope: Evaluator.Scope):
    private type Built[A] = Evaluator.Built[A]

    // Each gate's number, by its key, in the order the walk meets them.
    private val gates = scala.collection.mutable.HashMap.empty[String, Int]

    private def gate(w: Slot): Fetching.Gate =
      Fetching.Gate(
        w,
        w.entityId,
        gates.getOrElseUpdate(Fetching.Gate.keyOf(w), gates.size)
      )

    def dashboard(
        d: fh.view.model.Dashboard,
        theme: CompiledTheme
    ): Built[Dashboard] =
      val i = d.index
      (
        node(i, i.root),
        d.calls.toList.traverse((id, decl) => call(decl).map(id -> _)),
        i.all.toList
          .flatMap(i.node(_).vars.flatMap(_.initialTransform))
          .map(_.celKey)
          .distinct
          .traverse(k => scope.program(k).map(k -> _)),
        d.choiceBys.traverse(by =>
          Evaluator.compile(by, scope).map(by.inputKey -> _.run)
        )
      ).mapN((card, calls, initials, choices) =>
        Dashboard(
          i,
          d.cards,
          card,
          theme,
          picksIn(card).toMap,
          d.slug,
          d.title,
          d.css,
          d.referencedEntities,
          d.watchedEntities,
          calls.toMap,
          initials.toMap,
          choices.toMap,
          d.varScopes,
          openFetches(card, d.varScopes, d.slug),
          gates.size,
          scope.aggregates
        )
      )

    /** Each chosen fetch a node reads, keyed by its declaration: every variable
      * its window reads resolved where the node reads it.
      */
    private def openFetches(
        card: Node,
        scopes: Map[NodeId, Map[String, fh.view.model.Dashboard.InScope]],
        slug: String
    ): Map[NodeId, Map[String, FetchKey]] =
      components(card)
        .map { c =>
          val scope = scopes.getOrElse(c.id, Map.empty)
          c.id -> c.slots.values
            .flatMap(_.bound.fetches)
            .map(_.fetch)
            .filter(_.closed.isEmpty)
            .map(f =>
              f.key -> FetchKey.Open(
                f.key,
                f.variables.distinct.sorted.flatMap(name =>
                  scope
                    .get(name)
                    .map(in => FetchKey.Declared(slug, in.declarer, name))
                )
              )
            )
            .toMap
        }
        .filter(_._2.nonEmpty)
        .toMap

    def node(i: TreeIndex, at: Ix): Built[Component] =
      val c = i.node(at)
      val kids = i.children(at)
      val byStep = kids.flatMap(k => i.step(k).map(_ -> k)).toMap
      val placed = placedCalls(c)
      val seenSlots = placed.toList.flatMap((name, seen) =>
        seen.map((field, b) => (Ready.seenSlot(name, field): SlotKey) -> b)
      )
      (
        (c.bound.toList ++ seenSlots).traverse((k, b) => slot(b).map(k -> _)),
        c.slotNodes.toList.traverse((r, ns) =>
          ns.indices.toList
            .traverse(n => node(i, byStep(LayoutNode.Step(r, n))))
            .map(r -> _)
        ),
        c.set.traverse((slot, s) => set(i, i.clauses(at), s).map(slot -> _)),
        c.chosen.toList.traverse((slot, k) =>
          condition(k.by).map(slot -> (k, _))
        )
      ).mapN((slots, regions, filled, chosen) =>
        Component(
          at,
          i.id(at),
          i.within(at).map(_._2),
          i.group(at),
          c.card,
          slots.toMap,
          content(regions.toMap, filled, chosen.headOption),
          c.cell.map(_.ready),
          c.id,
          c.vars,
          c.subjectEntity,
          placed.map((name, seen) =>
            name -> Placed(
              c.calls(name).id,
              seen.map((field, _) => field -> Ready.seenSlot(name, field))
            )
          )
        )
      )

    /** A set's or a pick's host holds nothing else (`validate`). */
    private def content(
        regions: Map[String, List[Node]],
        set: Option[(String, SetFill)],
        pick: Option[(String, (Choice.Chosen[List[LayoutNode]], Condition))]
    ): Content = (set, pick) match
      case (Some((slot, s)), _)          => Content.Live(slot, LiveFill.Set(s))
      case (None, Some((slot, (k, by)))) =>
        Content.Live(
          slot,
          LiveFill.Pick(
            regions(slot),
            by,
            Choice.plainVariable(k.by),
            k.cases.zipWithIndex.map((kc, i) => kc.is.raw -> i).toMap,
            k.otherwise.map(_ => k.cases.size)
          )
        )
      case (None, None) => Content.Fixed(regions)

    /** Every pick in `n`'s tree, a set member's every clause included, by the
      * host's `group`.
      */
    private def picksIn(n: Node): List[(NodeId, Pick)] = n match
      case c: Component =>
        c.content match
          case Content.Live(_, p: LiveFill.Pick) =>
            (c.group -> Pick(c, p)) :: p.cases.flatMap(picksIn)
          case Content.Live(_, LiveFill.Set(s)) =>
            s.members.values.toList.flatMap(_.nodes).flatMap(picksIn)
          case Content.Fixed(r) => r.values.toList.flatten.flatMap(picksIn)

    /** Per call the node places, each field of what it does that reads live
      * state, as the slot that holds it: the press is held to what the page
      * last knew, whether or not anything paints it, since a page that is
      * behind is behind everywhere. A fetch's answer moves between the render
      * and the press, and a posted value exists only at the press, so a field
      * reading either is decided there.
      */
    private def placedCalls(
        c: LayoutNode.Component
    ): Map[String, List[(CallField, BoundSlot)]] =
      if (c.calls.isEmpty) Map.empty
      else
        c.calls.map((name, decl) =>
          name -> decl.doing.collect {
            case (field, e)
                if e.entityReads.nonEmpty && e.fetches.isEmpty &&
                  !e.readsPosted =>
              field -> BoundSlot(
                e,
                Map.empty,
                signal = Some(SignalBind.Handler),
                `type` = e.typed(Nil).map(_.out) match
                  case Right(ValueType.Bool)                 => SlotType.Bool
                  case Right(ValueType.Int | ValueType.Real) =>
                    SlotType.Number
                  case _ => SlotType.Text
              )
          }
        )

    def set(
        i: TreeIndex,
        clauses: Map[String, List[Ix]],
        s: Fill.Set
    ): Built[SetFill] =
      (
        s.members.toList.traverse((e, m) =>
          member(i, clauses.getOrElse(e, Nil), m).map(e -> _)
        ),
        s.orderBy match
          case Nil   => Right(None)
          case terms => Evaluator.Keys.of(terms, scope).map(Some(_))
      ).mapN((members, order) =>
        SetFill(s.candidates, members.toMap, order, s.limit, s.of)
      )

    private def member(
        i: TreeIndex,
        clauses: List[Ix],
        m: Choice[LayoutNode]
    ): Built[MemberChoice] = m match
      case Choice.Fixed(_) =>
        node(i, clauses.head).map(c => MemberChoice(None, Vector(c), Map.empty))
      case Choice.Chosen(by, cases, _) =>
        (
          condition(by),
          clauses.traverse(node(i, _))
        ).mapN((guard, nodes) =>
          MemberChoice(
            Some(guard),
            nodes.toVector,
            cases.zipWithIndex.map((k, i) => k.is.raw -> i).toMap
          )
        )
    private def call(decl: CallDecl): Built[Call] = decl match
      case d: CallDecl.Service  => service(d)
      case d: CallDecl.SetVar   => Right(SetVarCall(d))
      case d: CallDecl.Command  => Right(CommandCall(d))
      case d: CallDecl.Sequence =>
        d.each
          .traverse {
            case s: CallDecl.Service => service(s)
            case v: CallDecl.SetVar  => Right(SetVarCall(v))
            case c: CallDecl.Command => Right(CommandCall(c))
          }
          .map(SequenceCall(d, _))

    private def service(d: CallDecl.Service): Built[ServiceCall] =
      def run(e: ValueExpr) = Evaluator.compile(e, scope.call).map(_.run)
      def keys(m: ListMap[IdKind, List[ValueExpr]]) =
        m.toList
          .traverse((k, es) => es.traverse(run).map(k -> _))
          .map(ListMap.from)
      (
        run(d.service),
        keys(d.target),
        keys(d.exclude),
        d.data.toList.traverse((k, e) => run(e).map(k -> _)).map(ListMap.from)
      ).mapN((service, target, exclude, data) =>
        ServiceCall(
          d,
          service,
          target,
          exclude,
          data,
          SlotAsk.decision(d.all.flatMap(_.fetches))
        )
      )

    private def slot(b: BoundSlot): Built[Slot] =
      for
        typed <- b.typed
        named <- Evaluator.named(b.inputs, scope)
        c <- Evaluator.compiled(b.expr, typed, scope, named)
        valueWhile <- b.valueWhile.traverse(slot)
      yield Slot(
        b,
        c.run,
        valueWhile,
        valueWhile.map(gate),
        b.readsBy(scope.aggregateNumber),
        b.movedByFetch(scope.aggregateNumber)
      )

    private def condition(e: ValueExpr): Built[Condition] =
      Evaluator
        .compile(e, scope)
        .map(c =>
          Condition(
            c.run,
            e.entities,
            e.fields,
            SlotAsk.decision(e.fetches),
            e.variables,
            id => e.about(Some(id)).fields
          )
        )

  /** The wire's whole-dashboard facts, read off it once by the walk. */
  final case class Dashboard(
      index: TreeIndex,
      cards: Map[String, CardDef],
      card: Node,
      theme: CompiledTheme,
      picks: Map[NodeId, Pick],
      slug: String,
      title: Option[String],
      css: String,
      referencedEntities: Set[String],
      watchedEntities: Set[String],
      calls: Map[CallId, Call],
      // Where a session opens a node variable, by its transform.
      initials: Map[Cel.Key, Cel.Program],
      // What decides each fetch not written down, by its `inputKey`.
      choices: Map[String, Evaluator.Run],
      varScopes: Map[NodeId, Map[String, fh.view.model.Dashboard.InScope]],
      // Each chosen fetch's key, by the node reading it and its content.
      openFetches: Map[NodeId, Map[String, FetchKey]],
      // How many `valueWhile` gates the walk numbered ([[Fetching.Gate]]).
      gateCount: Int,
      // The aggregates the step holds, each after those it reads.
      aggregates: Vector[Evaluator.Aggregate]
  ):
    /** The key of the fetch `f` read at `node`. */
    def fetchKey(node: NodeId, f: FetchTemplate): FetchKey = f.closed match
      case Some(request) => FetchKey.Closed(request)
      case None          =>
        openFetches
          .getOrElse(node, Map.empty)
          .getOrElse(
            f.key,
            throw fh.view.FHError.internal(
              s"${f.key} at $node, which the compile did not see"
            )
          )

    /** Each fetch here that a session's own provider answers. A slot's alone:
      * `validate` lets no decision read one.
      */
    lazy val sessionFetches: List[FetchKey] =
      components(card)
        .flatMap(c =>
          c.fetches
            .map(_.fetch)
            .filter(_.ofSession)
            .map(fetchKey(c.id, _))
        )
        .toList
        .distinct

    /** What a [[FetchTemplate.by]] reads over `states` and `in`. */
    def answer(
        states: Map[String, EntityState],
        in: Evaluator.Lookup
    ): ValueExpr => Any = by =>
      choices
        .getOrElse(
          by.inputKey,
          throw fh.view.FHError.internal(
            "a chosen input the compile did not see"
          )
        )(null, states, in)
