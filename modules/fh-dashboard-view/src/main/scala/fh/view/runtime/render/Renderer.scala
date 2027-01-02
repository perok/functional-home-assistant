package fh.view.runtime.render

import cats.effect.IO
import com.github.mustachejava.Mustache
import fh.view.runtime.decide.{
  Choices,
  Decisions,
  Evaluator,
  MemberGraph,
  PagePart,
  PickGraph,
  SessionDecisions,
  Shared,
  SourceIndex,
  SourceKey,
  SourceLog,
  Stamp,
  Steps,
  VarEnv,
  VarGraph,
  VarKey,
  Viewer,
  Viewing
}
import fh.view.runtime.homeassistant.{EntityState, Frame, StoreState, Watched}
import fh.view.build.LibPackage
import fh.view.fetch.{FetchKey, FetchSnapshot}
import fh.view.model.{
  Access,
  JsModule,
  Dashboard,
  DomId,
  FetchTemplate,
  Ix,
  NodeId,
  Reads,
  Ready,
  SlotAsk,
  SlotKey,
  SlotShape,
  Step,
  Lit,
  SetId,
  SignalBind,
  SignalId,
  SlotValue,
  TreeIndex,
  CallDecl,
  CallField,
  CallId,
  ThemeClasses
}
import scala.collection.immutable.BitSet
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Each byte slot's value: what a node's patch form is rendered from. Values,
  * not their text: a section reads `false` and `"false"` differently.
  */
private[runtime] final case class ByteValues(
    slots: Map[SlotKey, SlotValue]
) derives CanEqual

/** A walk's accumulator: how many nodes with a rendering of their own it
  * painted, and every signal its nodes read, a map per node: what a page load
  * has in its bytes, and a send has beside them ([[Send]]). `inner` writes the
  * part of the page in this one, in its hole ([[Renderer.holeNode]]).
  */
private[runtime] final class Trace(
    val form: SlotForm,
    val inner: Sink => Unit = _ => ()
) {
  var painted = 0
  private val seeded = List.newBuilder[Map[SignalId, SlotValue]]
  def seed(signals: Map[SignalId, SlotValue]): Unit =
    if (signals.nonEmpty) { val _ = seeded += signals }
  def seeds: List[Map[SignalId, SlotValue]] = seeded.result()
}

/** A host's rendering, a part per set member or a pick's case, and the signals
  * its nodes read.
  */
private[runtime] case class HostContent(
    html: String,
    seeds: List[Map[SignalId, SlotValue]]
)

/** Container kinds are templates splicing `children`, not cases here; a
  * choice's case, a popup among them, is a node of the tree holding it.
  */
class Renderer(val validated: Dashboard.Validated) {

  private val dashboard = validated.ready
  private val templates = validated.templates
  // Here, not beside the renderer, so a reload swaps rule and dashboard as one
  // value.
  val access: Access = validated.access

  val themeClasses: ThemeClasses = dashboard.theme.classes
  private val cells = new CellPaint(themeClasses)

  /** The head's part no patch undoes — the theme's module `scripts`, which have
    * run — so a mismatch reloads the page (ADR 0011); the rest is
    * [[PageHead.patchHash]]. Not the whole dashboard: a body edit would reload
    * for nothing. Stable across restarts, so an add-on restart does not refresh
    * every browser.
    */
  val reloadHash: String = Renderer.reloadFingerprint(dashboard)

  /** This renderer's identity, which a session's page ([[Painter]]) is stamped
    * with. Not the renderer itself: it would pin a whole replaced dashboard.
    */
  private[runtime] val generation: Stamp =
    Stamp(reloadHash)

  private val decisions =
    Decisions(
      dashboard,
      validated.dashboard.around
        .map((name, in) => VarKey(in.declarer, name))
        .toSet,
      generation
    )
  private val choices = Choices(dashboard, decisions)

  export choices.{adopt, anomalies, initialValuesFor, recheck, refusals}
  export decisions.{
    advance,
    attributes,
    componentAt,
    containerNodeIds,
    decide,
    decidesBy,
    deriveSession,
    entitiesForNode,
    fetchesForPage,
    gated,
    held,
    index,
    ixsOf,
    members,
    nodeAt,
    owedBy,
    owns,
    picks,
    presses,
    reads,
    readsAt,
    readsForPull,
    sourceIndex,
    vars,
    viewer,
    watched
  }

  /** What a session forgotten and made anew answers otherwise, which no log
    * names.
    */
  def sessionSources: List[SourceKey] =
    vars.keys.toList.map(SourceKey.Var(_)) ++
      dashboard.sessionFetches.map(SourceKey.Fetch(_))

  // Not exported: a test holds a step back, and an export is final.
  def shared(store: StoreState): Shared = decisions.shared(store)
  def step(prev: Shared, frame: Frame): Decisions.Stepped =
    decisions.step(prev, frame)

  /** Whether the page of `s` shows a reader of `key` at `at`
    * ([[Decisions.showsReader]]).
    */
  def showsReader(key: SourceKey, s: PagePart, at: Shared): Boolean =
    decisions.showsReader(key, recheck(s)._1, at)

  /** `reads: once` slot values by `(entityId, transform)`: they read only
    * identity, so they never change for this renderer's life. A racing fill
    * computes the same value. Typed, or a `bool` slot's `false` reaches a
    * section as the truthy string `"false"`.
    */
  private val identityCache =
    new java.util.concurrent.ConcurrentHashMap[(String, String), SlotValue]()

  /** Each field of a call that `node` sees, as its slot would show it now. */
  def seenNow(
      seen: List[(CallField, String)],
      node: Ready.Component,
      shared: Shared
  ): List[(CallField, SlotValue)] =
    seen.map { (field, name) =>
      val slot = node.slots(name)
      field -> slotValueOf(
        slot,
        slot.run(null, shared.states, Evaluator.unanswered)
      )
    }

  /** Whether the model's static walk reads `entityId`, rendered yet or not. */
  def references(entityId: String): Boolean =
    dashboard.referencedEntities.contains(entityId)

  def callOf(id: CallId): Option[Ready.Call] = dashboard.calls.get(id)

  /** Wider than [[references]] — see [[Dashboard.watchedEntities]]. */
  def watchedEntities: Set[String] = dashboard.watchedEntities

  export dashboard.theme.{
    stylesheets,
    deferredStylesheets,
    scripts,
    bannersTag,
    chromeColors,
    themeColors,
    themeColorTags
  }

  def title: Option[String] = dashboard.title

  /** The tree's root, `root` on a built dashboard: what a repaint morphs. */
  private[runtime] val rootId: NodeId = dashboard.index.id(Ix(0))

  /** The node the page's next island stands in, where this one has one. */
  private[runtime] val holeNode: Option[NodeId] =
    Ready
      .components(dashboard.card)
      .find(_.card == Dashboard.IslandsCard)
      .map(_.id)

  /** The cells beside the way to [[holeNode]], which a popup of an island in it
    * covers (`src/js/modal.ts`).
    */
  private val besideHole: Set[NodeId] = {
    val index = dashboard.index
    def beside(ix: Ix): List[Ix] = index.parent(ix).toList.flatMap { around =>
      val region = index.step(ix).map(_.region)
      index
        .children(around)
        .filter(c => c != ix && index.step(c).map(_.region) == region) ++
        beside(around)
    }
    holeNode.toList.flatMap(index.ixsOf).flatMap(beside).map(index.id).toSet
  }

  /** The body as a page load has it, with the signals baked into it: only tests
    * and benches call it.
    */
  private[runtime] def renderBodyTraced(
      shared: Shared,
      viewing: Viewing
  ): Traced =
    traced(dashboard.card, shared, viewing, SlotForm.Document)

  /** The body walked into `out`, answering what it reads and painted, nothing
    * of what `inner` wrote.
    */
  private[runtime] def renderBodyInto(
      out: Sink,
      shared: Shared,
      viewing: Viewing,
      inner: Sink => Unit = _ => (),
      form: SlotForm = SlotForm.Document
  ): Trace = {
    val trace = new Trace(form, inner)
    tracedInto(out, dashboard.card, shared, viewing, trace)
    trace
  }

  private[runtime] def pageBytesHint: Int =
    Renderer.NodeBytesHint * nodeCount(dashboard.card) + 4096

  /** The body of a page of this dashboard alone, returning how many nodes with
    * a rendering of their own it painted.
    */
  private[runtime] def renderPageInto(
      out: Sink,
      shared: Shared,
      viewing: Viewing
  ): Int = renderBodyInto(out, shared, viewing).painted

  /** [[renderPatch]], or the node by the full walk in the document form. Only
    * tests and benches call it.
    */
  private[runtime] def renderIndependently(
      id: NodeId,
      shared: Shared,
      viewing: Viewing,
      form: SlotForm = SlotForm.Patch
  ): Option[String] =
    if (form.isPatch) renderPatch(id, shared, viewing)
    else
      nodeAt(id, shared).collect {
        case c: Ready.Component if ownRenderingOf(c) =>
          traced(c, shared, viewing, form).html
      }

  /** Whether a member is its own patch target in every clause: a leaf card. A
    * member that can hold nodes is patched through them, and placed whole.
    */
  def memberIsTarget(id: NodeId): Boolean =
    members.clauseNodesAt(id).forall(ownRenderingOf)

  /** A member's whole element: what an arrival or a clause switch inserts. Per
    * viewer, since a member holding regions can show a viewer's choice.
    */
  def renderMemberTraced(
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): Option[Traced] =
    members
      .memberAt(id, shared)
      .map(m => traced(m.node, shared, viewing))

  /** What the cards of the page as shown need; a set counts whole, whoever is
    * in it now.
    */
  def modulesShown(shared: Shared): Set[JsModule] =
    if (dashboard.cards.values.forall(_.jsModules.isEmpty)) Set.empty
    else
      decisions
        .containersShown(shared)
        .iterator
        .flatMap(containerNodeIds)
        .flatMap(nodeAt(_, shared))
        .flatMap { case c: Ready.Component =>
          c.content match
            case Ready.Content.Live(_, _: Ready.LiveFill.Set) =>
              Ready.components(c)
            case _ => Iterator(c)
        }
        .flatMap(c => dashboard.cards.get(c.card).toList.flatMap(_.jsModules))
        .toSet

  /** A fill of either container: a set's members, in DOM order, or a state
    * group's branch.
    */
  private[runtime] def renderHost(
      container: NodeId,
      shared: Shared,
      viewing: Viewing
  ): HostContent =
    members.setContainer(container) match {
      case Some(setId) =>
        val shown = members
          .membersOf(setId, shared)
          .toList
          .map(m => traced(m.node, shared, viewing))
        HostContent(
          shown.map(_.html).mkString,
          shown.flatMap(_.seeds)
        )
      case None =>
        decisions
          .pickedCase(container, shared)
          .flatMap(renderCaseTraced(container, _, shared, viewing))
          .fold(HostContent("", Nil))((_, t) => HostContent(t.html, t.seeds))
    }

  /** The node a pick's or a set's patches go into, as `shared` has it where it
    * is inside a member.
    */
  private[runtime] def hostIx(container: NodeId, shared: Shared): Ix = {
    val host = picks.hostOf(container)
    nodeAt(host, shared).fold(index.ixsOf(host).head)(_.ix)
  }

  /** Case `i` of the pick `gid`, under its node id, as the host's walk would
    * place it.
    */
  private[runtime] def renderCaseTraced(
      gid: NodeId,
      i: Int,
      shared: Shared,
      viewing: Viewing
  ): Option[(NodeId, Traced)] =
    dashboard.picks
      .get(gid)
      .flatMap(_.choice.cases.lift(i))
      .map(node => node.id -> traced(node, shared, viewing))

  /** Whether a node may be a patch target: decided by its card alone.
    * Structure's element contains its regions, and a set's members are its
    * card's one region, so patching it would re-send them. It keeps its
    * [[elementId]] for structural patches. `Dashboard.validate` enforces the
    * same rule when it rejects a live bytes slot on structure.
    */
  private[runtime] def ownRenderingOf(node: Ready.Node): Boolean = node match {
    case c: Ready.Component =>
      !dashboard.cards.get(c.card).exists(_.isStructure)
  }

  /** The node's `.fh-cell` root: the one crossing from node id to DOM id. */
  def elementId(id: NodeId): DomId = DomId.derived(id)

  /** The element a pick's case or a set's members are patched into: its node's
    * root, the live fill being its card's whole template.
    */
  def hostId(gid: NodeId): DomId = elementId(picks.hostOf(gid))

  private[runtime] def valuesOf(
      plan: NodePlan,
      shared: Shared,
      fragments: FetchSnapshot
  ): ByteValues = {
    val in = lookupAt(fragments, plan.id, shared)
    val b = Map.newBuilder[SlotKey, SlotValue]
    plan.byteSlots.foreach { s =>
      val value =
        resolveSlotValue(s.entity, s.live, shared, fragments, plan.id, in)
      b += ((s.key, value))
    }
    ByteValues(b.result())
  }

  /** A node's patch form. `None` for an id that names nothing now, or
    * structure, which has none.
    */
  private[runtime] def renderPatch(
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): Option[String] =
    nodeAt(id, shared).collect {
      case c: Ready.Component if ownRenderingOf(c) =>
        val plan = planOf(id, c, shared)
        patchOf(plan, valuesOf(plan, shared, viewing.fragments))
    }

  /** A leaf's patch form is written directly, not taken from a [[traced]] walk,
    * which builds the document form and the trace a tick throws away. A leaf
    * has no children and no pick (its card declares no region), so this is its
    * whole body; its root's holes are the walk's ([[NodeContext.writeHole]]).
    * The patch form reads no signal value and no at-render class, so only the
    * byte slots are painted.
    */
  private def patchOf(plan: NodePlan, values: ByteValues): String =
    Sink.scratched { buf =>
      Templates.run(
        plan.tpl,
        buf,
        NodeContext(
          Resolved(plan, values.slots, Map.empty),
          SlotForm.Patch,
          buf,
          cells
        )
      )
      buf.result
    }

  /** A subtree's bytes, and the signals its nodes read. */
  private[runtime] case class Traced(
      html: String,
      seeds: List[Map[SignalId, SlotValue]]
  )

  // A static floor for sizing a buffer; a set's live membership is bounded by
  // its candidates and members.
  private def nodeCount(node: Ready.Node): Int = node match {
    case c: Ready.Component =>
      1 + (c.content match
        case Ready.Content.Fixed(r) =>
          r.values.iterator.flatten.map(nodeCount).sum
        // One case renders.
        case Ready.Content.Live(_, Ready.LiveFill.Pick(cases, _, _, _, _)) =>
          cases.map(nodeCount).maxOption.getOrElse(0)
        case Ready.Content.Live(_, Ready.LiveFill.Set(s)) =>
          math.max(s.candidates.size, s.members.size))
  }

  private def traced(
      node: Ready.Node,
      shared: Shared,
      viewing: Viewing,
      form: SlotForm = SlotForm.Patch
  ): Traced = {
    val trace = new Trace(form)
    val html = tracedHtml(node, shared, viewing, trace)
    Traced(html, trace.seeds)
  }

  /** A subtree's bytes, its trace into the caller's accumulator. The buffer is
    * presized: growing it is the copy this walk exists to remove.
    */
  private def tracedHtml(
      node: Ready.Node,
      shared: Shared,
      viewing: Viewing,
      trace: Trace
  ): String = {
    val out = Sink.buffer(
      Renderer.NodeBytesHint * (node match {
        case c: Ready.Component => planOf(c.id, c, shared).nodeCount
      })
    )
    tracedInto(out, node, shared, viewing, trace)
    out.result
  }

  /** A node's bytes appended to `out`, and every own-rendering node's byte-slot
    * values into `trace`. An accumulator, not per-level maps merged upward:
    * those allocated per node per paint and re-copied every ancestor's.
    */
  private def tracedInto(
      out: Sink,
      node: Ready.Node,
      shared: Shared,
      viewing: Viewing,
      trace: Trace
  ): Unit =
    node match {
      case c: Ready.Component =>
        val id = c.id
        val gid = c.group
        // Resolved once for both forms, and before a byte is written, so a
        // card that raises is its error alone; what a paint cannot change
        // comes from the plan ([[NodePlan]]).
        val resolved: Resolved | Null =
          try
            resolvePlanned(planOf(id, c, shared), shared, viewing.fragments)
          catch {
            case NonFatal(e) =>
              out.write(cannotShow(c, e))
              null
          }

        def bodyInto(
            resolved: Resolved,
            buf: Sink,
            form: SlotForm
        ): Unit = {
          def child(node: Ready.Node): Unit =
            tracedInto(buf, node, shared, viewing, trace)
          def hole(slot: String)(fill: => Unit) =
            Map(slot -> { (_: java.io.Writer) => fill })
          val holes: Map[String, java.io.Writer => Unit] = c.content match
            case Ready.Content.Fixed(r) =>
              r.map((region, nodes) =>
                region -> { (_: java.io.Writer) => nodes.foreach(child) }
              )
            case Ready.Content
                  .Live(slot, Ready.LiveFill.Pick(cases, _, _, _, _)) =>
              hole(slot) {
                decisions
                  .pickedCase(gid, shared)
                  .flatMap(cases.lift)
                  .foreach(child)
              }
            case Ready.Content.Live(slot, Ready.LiveFill.Set(s)) =>
              hole(slot) {
                members
                  .membersOf(SetId.of(id, s), shared)
                  .foreach(m => child(m.node))
              }
          val placed =
            if (holeNode.contains(id))
              holes + (Dashboard.InnerSlot -> { (_: java.io.Writer) =>
                Renderer.inHole(id, buf)(trace.inner)
              })
            else holes
          Templates.run(
            resolved.plan.tpl,
            buf,
            NodeContext(resolved, form, buf, cells, placed)
          )
        }

        if (resolved != null) {
          bodyInto(resolved, out, trace.form)
          if (resolved.plan.ownRendering) trace.painted += 1
          trace.seed(resolved.signals)
        }
    }

  private def templateOf(cardName: String): Mustache =
    templates.components.getOrElse(
      cardName,
      throw new IllegalStateException(
        s"unknown card '$cardName' — validate should have rejected this dashboard"
      )
    )

  private def live(source: Ready.Slot, at: NodeId): Planned.Live =
    Planned.Live(source, at)

  /** `once` reads only identity, so the plan holds it; the memo is keyed by
    * entity, which is why a fetch slot never enters it.
    */
  private def plan(
      source: Ready.Slot,
      at: NodeId,
      shared: Shared
  ): Planned = source.constant match
    case Some(flag: Boolean) => Planned.Constant(flag, Datastar.jsValue(flag))
    case Some(n: Double)     => Planned.Constant(n, Datastar.jsValue(n))
    case Some(literal: String) if source.isNumber =>
      val n = slotValueOf(source, literal)
      Planned.Constant(n, Datastar.jsValue(n))
    case Some(literal: String) =>
      val text = classed(source, literal)
      Planned.Constant(text, Datastar.jsLiteral(text))
    case None if source.fetch.isEmpty && source.reads == Reads.Once =>
      val once = identityCache.computeIfAbsent(
        (source.entityId.getOrElse(""), source.valueKey),
        _ =>
          // A fetch is live, so a `once` value reads none.
          resolveStateSlotValue(
            source.entityId,
            live(source, at),
            shared,
            Evaluator.unanswered
          )
      )
      Planned.Constant(once, Datastar.jsValue(once))
    case None => live(source, at)

  private def withheld(
      planned: Planned.Live,
      shared: Shared
  ): Boolean =
    planned.source.gate.exists(!decisions.gateHolds(_, planned.at, shared))

  /** One plan per node an id shows, matched by identity: bounded only because
    * every node is built once (a member's with the graph, see the pipeline
    * doc), so a node built per paint would grow its list forever.
    */
  private val nodePlans =
    new java.util.concurrent.ConcurrentHashMap[String, List[NodePlan]]()

  private[runtime] def planOf(
      id: NodeId,
      node: Ready.Component,
      shared: Shared
  ): NodePlan = {
    val cached = nodePlans.getOrDefault(id, Nil)
    cached.find(_.node eq node).getOrElse {
      val p = buildPlan(id, node, shared)
      nodePlans.put(id, p :: cached)
      p
    }
  }

  private def buildPlan(
      id: NodeId,
      c: Ready.Component,
      shared: Shared
  ): NodePlan = {
    val slots = c.slots.view.mapValues(plan(_, id, shared)).toMap
    // A signal slot is always `live` and non-literal, so its name is constant
    // per node.
    val named = c.slots.toList.flatMap { case (slot, src) =>
      src.signalBind.filter(_ => src.chosenSignal.isEmpty).map { kind =>
        (
          slot,
          kind,
          Renderer.signalName(
            id,
            SlotKey.label(slot),
            src.entityId,
            // Two choosers on a page have a value each.
            src.valueKey + src.bound.variables.sorted
              .flatMap(vars.keyAt(id, _))
              .map(k => s"|${k.committedSignal}")
              .mkString,
            kind
          )
        )
      }
    }
    // No signal of its own to seed or send: it reads its declarer's. Missed,
    // it would fall into the byte slots and read the variable in a patch.
    val chosen = c.slots.toList.flatMap { case (slot, src) =>
      for {
        kind <- src.signalBind
        test <- src.chosenSignal
      } yield slot -> Signalled.chosen(
        vars
          .keyAt(id, test.name)
          .getOrElse(
            throw fh.view.FHError.internal(
              s"$id reads the variable '${test.name}', which validate found declared"
            )
          ),
        test,
        kind,
        themeClasses
      )
    }
    val signalled = named.map { case (slot, kind, signal) =>
      slot -> Signalled.of(signal, kind, themeClasses)
    }.toMap ++ chosen
    NodePlan(
      node = c,
      tpl = templateOf(c.card),
      structural = Dashboard.structuralVars(id, dashboard.slug),
      constants = slots.collect { case (k, Planned.Constant(v, _)) => k -> v },
      jsConstants =
        slots.collect { case (k, Planned.Constant(_, js)) => k -> js },
      dynamic = slots.toList.collect { case (k, l: Planned.Live) =>
        (k, l.source.entityId, l)
      },
      // A live cell slot is always a signal, so only names are left.
      byteSlots = slots.toList.collect {
        case (k, l: Planned.Live) if !signalled.contains(k) =>
          ByteSlot(k, l.source.entityId, l)
      },
      slots = slots,
      signalled = signalled,
      signalNameBySlot = named.map { case (slot, _, signal) =>
        slot -> signal
      }.toMap,
      id = id,
      besideHole = besideHole(id),
      signalSeed = Datastar.seedFor(named.map(_._3)),
      ownRendering = ownRenderingOf(c),
      // Once, not per paint: it walks the subtree.
      nodeCount = nodeCount(c),
      calls = c.calls.map((name, p) =>
        name -> PlacedCall(
          p.id,
          seenOf(p, signalled),
          pendingOf(p, id)
        )
      )
    )
  }

  /** The ask a choice writes as its press starts, on the pending signal of the
    * declaration the node reads: the assignment `tap.pending` fills. A clear
    * asks nothing, since `pending || committed` cannot hold "nothing", and
    * neither does one among other steps, which shows once it is made.
    */
  private def pendingOf(p: Ready.Placed, id: NodeId): String =
    dashboard.calls.get(p.id).map(_.decl) match
      case Some(CallDecl.SetVar(name, Some(value))) =>
        vars.keyAt(id, name).fold("")(k => s"$$${k.pendingSignal} = '$value'; ")
      case _ => ""

  /** What the press confirms, `{service: $…, data: {'k': $…}, '2.service':
    * $…}`: each seen field's signal, read as the page holds it.
    */
  private def seenOf(
      p: Ready.Placed,
      signalled: Map[SlotKey, Signalled]
  ): String = {
    def js(slot: String) = signalled.get(slot).fold("null")(_.jsValue)
    val service = p.seen.collectFirst { case (CallField.Service, s) =>
      s"service: ${js(s)}"
    }
    val data = p.seen.collect { case (CallField.Data(k), s) =>
      s"'$k': ${js(s)}"
    }
    val later = p.seen.collect { case (f: CallField.Later, s) =>
      s"'${f.name}': ${js(s)}"
    }
    (service.toList ++ Option.when(data.nonEmpty)(
      data.mkString("data: {", ", ", "}")
    ) ++ later)
      .mkString("{", ", ", "}")
  }

  private def resolvePlanned(
      plan: NodePlan,
      shared: Shared,
      fragments: FetchSnapshot
  ): Resolved = {
    // The only map a paint builds.
    val paintB = Map.newBuilder[SlotKey, SlotValue]
    paintB.sizeHint(plan.dynamic.size)
    val signalB =
      if (plan.signalNameBySlot.isEmpty) None
      else Some(Map.newBuilder[SignalId, SlotValue])
    // One per node: its slots read the same answers and variables.
    val in = lookupAt(fragments, plan.id, shared)
    plan.dynamic.foreach { case (slot, srcEntity, source) =>
      val value =
        resolveSlotValue(srcEntity, source, shared, fragments, plan.id, in)
      paintB += ((slot, value))
      plan.signalNameBySlot
        .get(slot)
        .foreach(sig => signalB.foreach(_ += ((sig, value))))
    }
    Resolved(
      plan,
      paint = paintB.result(),
      signalB.fold(Map.empty[SignalId, SlotValue])(_.result())
    )
  }

  /** The signal `slot` of `node` is sent as, from its plan (built once): a
    * member's is its candidate's. `null` for a slot with none.
    */
  private[runtime] def signalNameOf(
      id: NodeId,
      node: Ready.Node,
      shared: Shared,
      slot: SlotKey
  ): SignalId | Null = node match {
    case c: Ready.Component =>
      planOf(id, c, shared).signalNameBySlot.getOrElse(slot, null)
  }

  /** The signal values one node carries (ADR 0017), never its children's:
    * descending would name a child's signal under its parent and leave the
    * child's binding on a signal nothing writes.
    */
  private[runtime] def signalsOf(
      id: NodeId,
      node: Ready.Node,
      shared: Shared,
      fragments: FetchSnapshot
  ): Map[SignalId, SlotValue] =
    // Not gated on own rendering: structure's signal slots would be seeded
    // once and then never move.
    node match {
      case c: Ready.Component if c.signalsShared =>
        shared.signals(id)(signalsOfSlots(id, c, shared, fragments))
      case node => signalsOfSlots(id, node, shared, fragments)
    }

  /** Through the plan: re-deriving the names per tick was 9.4% of a signals
    * tick's allocation (`PullBench.resumeSignals`).
    */
  private def signalsOfSlots(
      id: NodeId,
      node: Ready.Node,
      shared: Shared,
      fragments: FetchSnapshot
  ): Map[SignalId, SlotValue] = node match {
    case c: Ready.Component =>
      val plan = planOf(id, c, shared)
      if (plan.signalNameBySlot.isEmpty) Map.empty
      else {
        val b = Map.newBuilder[SignalId, SlotValue]
        b.sizeHint(plan.signalNameBySlot.size)
        val in = lookupAt(fragments, id, shared)
        plan.dynamic.foreach { case (slot, srcEntity, source) =>
          plan.signalNameBySlot
            .get(slot)
            .foreach(sig =>
              b += ((
                sig,
                resolveStateSlotValue(srcEntity, source, shared, in)
              ))
            )
        }
        b.result()
      }
  }

  /** Resolves before any state arrives, so a `domain` action still works. Keeps
    * a boolean boolean ([[SlotValue]]); `false` never falls through to
    * `default`.
    */
  private def resolveSlotValue(
      srcEntity: Option[String],
      source: Planned.Live,
      shared: Shared,
      fragments: FetchSnapshot,
      node: NodeId,
      in: Evaluator.Lookup
  ): SlotValue = source.source.shape match {
    case SlotShape.Fetch(_) if withheld(source, shared) =>
      ""
    // Answered before the walk began; `FetchSnapshot` raises on a miss. A
    // choice that decides no case asks nothing, and reads as no value.
    case SlotShape.Fetch(ask) =>
      decisions.readOf(ask, shared.states, fragments.varsAt(node), node) match
        case Some(read) =>
          val answer = fragments.staged(read)
          if (answer.isLabel) failedLabelText(answer.value) else answer.value
        case None =>
          source.source.default match
            case Some(Lit.Bool(b)) => b
            case d                 => d.fold("")(l => Steps.text(l.raw))
    case SlotShape.State(_) =>
      resolveStateSlotValue(srcEntity, source, shared, in)
  }

  private val failures =
    new java.util.concurrent.ConcurrentHashMap[NodeId, Throwable]()

  /** Each node that has raised under this renderer, and what it last raised.
    * One that shows again stays: a page may still have it as failed, since no
    * page's DOM is known, so a pull that reaches it sends it whole
    * ([[Patches.resume]]).
    */
  private[runtime] def failed: Map[NodeId, Throwable] =
    if (failures.isEmpty) Map.empty else failures.asScala.toMap

  /** What stands in for `node`, which raised `e` as it was worked out, so the
    * rest of the page goes on: its cell, with what went wrong to open. A press
    * on it is not one on the card around it. Raises for a node the page's next
    * island stands in, which only a repaint can put back.
    */
  private[runtime] def cannotShow(node: Ready.Node, e: Throwable): String = {
    val c = node match { case c: Ready.Component => c }
    if (holeNode.exists(index.ixsOf(_).exists(index.contains(c.ix, _)))) throw e
    val was = failures.put(c.id, e)
    // Once, not at every change of what it reads.
    if (was == null || was.toString != e.toString)
      Renderer.log.error(
        s"'${dashboard.slug}': the card '${c.card}' at ${c.id} cannot be shown",
        e
      )
    val out = Sink.buffer(512)
    out.write("""<div class="fh-cell""")
    cells.classesInto(out, c.cell, null)
    out.write(
      s"""" id="${c.id}" onclick="event.stopPropagation()">""" +
        """<details data-preserve-attr="open" style="padding:.75rem 1rem">""" +
        // The arrow, which the framework takes away.
        """<summary style="display:list-item;list-style:revert">""" +
        """<span style="display:inline-block">""" +
        failedLabelText(Renderer.CannotShow) +
        """</span></summary><pre style="margin:.5rem 0 0;white-space:pre-wrap;overflow-wrap:anywhere">""" +
        Escape.html(s"${c.card} ${c.id}: $e") +
        "</pre></details></div>"
    )
    out.result
  }

  /** `id` and all it holds, as it is shown now. */
  private[runtime] def renderWhole(
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): Option[Traced] =
    nodeAt(id, shared).map(traced(_, shared, viewing))

  /** The dashboard's `failedLabel` filled in. */
  private def failedLabelText(text: String): String = {
    val out = new java.io.StringWriter()
    Templates.run(
      templates.failedLabel,
      out,
      Renderer.FailedLabelScope(Map("text" -> text))
    )
    out.toString
  }

  /** What `node`'s slots read besides state: a fetch value's answer as CEL
    * reads it, and the node's variables at the values the answers were fetched
    * for.
    */
  private def lookupAt(
      fragments: FetchSnapshot,
      node: NodeId,
      shared: Shared
  ): Evaluator.Lookup = new Evaluator.Lookup:
    def fetched(f: FetchTemplate): Object =
      decisions
        .readOf(
          SlotAsk(f, Step.Json),
          shared.states,
          fragments.varsAt(node),
          node
        )
        .fold(null)(r => f.gives.read(fragments.staged(r).value))
    def variable(name: String): String | Null =
      Evaluator.held(fragments.varsAt(node), name)
    override def aggregate(n: Int): Evaluator.Aggregate.Value | Null =
      shared.aggregate(n, node, this)

  private[runtime] def resolveStateSlotValue(
      srcEntity: Option[String],
      planned: Planned.Live,
      shared: Shared,
      fetched: Evaluator.Lookup
  ): SlotValue = {
    val source = planned.source
    val st: EntityState | Null =
      srcEntity.fold(null)(shared.states.getOrElse(_, null))
    if (withheld(planned, shared)) ""
    // The bypass, not the transform, keeps an unavailable entity readable.
    else if (source.bypassUnavailable && st != null && st.unavailable) st.state
    else {
      slotValueOf(source, planned.source.run(st, shared.states, fetched))
    }
  }

  /** Where a value leaves the language: a bool slot is `true` only for `true`,
    * a text slot with nothing to show takes its default.
    */
  private def slotValueOf(source: Ready.Slot, v: Any): SlotValue =
    if (source.isNumber)
      Renderer
        .number(v)
        .orElse(source.default.flatMap(l => Renderer.number(l.raw)))
        .getOrElse("")
    else if (source.isBool)
      v match
        case b: Boolean => b
        case _          =>
          source.default match
            case Some(Lit.Bool(b)) => b
            case _                 => false
    else
      v match
        case b: Boolean => b
        case _          =>
          val s = Steps.text(v)
          if (s.nonEmpty) classed(source, s)
          else
            source.default match
              case Some(Lit.Bool(b)) => b
              case d                 =>
                classed(source, d.fold("")(l => Steps.text(l.raw)))

  /** The one swap of a themed value's classes, wherever it resolves. */
  private def classed(source: Ready.Slot, value: String): String =
    if (source.themed) themeClasses.expandAll(value)
    else value
}

object Renderer {

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[Renderer])

  private[runtime] val CannotShow = "Could not show this card"

  /** What stands in the hole `node`, in an element that is the server's and not
    * the card's: a landing replaces it whole, with no renderer of the island
    * around it.
    */
  private[runtime] def inHole[A](node: NodeId, out: Sink)(
      fill: Sink => A
  ): A = {
    out.write(s"""<div id="${holeId(node)}" class="fh-inner">""")
    val a = fill(out)
    out.write("</div>")
    a
  }

  /** A `-` is in no node id. */
  private[runtime] def holeId(node: NodeId): String = s"$node-in"

  /** A number slot's value: a number, or text that is one. */
  def number(v: Any): Option[Double] = v match
    case n: Long   => Some(n.toDouble)
    case n: Int    => Some(n.toDouble)
    case d: Double => Option.when(d.isFinite)(d)
    case s: String => s.trim.toDoubleOption.filter(_.isFinite)
    case _         => None

  private final class FailedLabelScope(values: Map[String, String])
      extends Templates.FhScope {
    def fhGet(name: String): AnyRef = values.getOrElse(name, null)
  }

  /** [[Renderer.reloadHash]]. Not the `<base href>`, which is per request. Over
    * the model, not the JSON text: `toString` is deterministic, since the maps
    * are `String`-keyed and hold no identity hashes.
    */
  private[runtime] def reloadFingerprint(dashboard: Ready.Dashboard): String =
    fingerprint(dashboard.theme.scripts.toString)

  private[runtime] def fingerprint(s: String): String =
    LibPackage.sha256(s.getBytes("UTF-8")).take(12)

  val BannersId: String = "fh-banners"

  /** One derivation for both ends — the binding the card places and the name
    * the pull patches — since a drift would freeze the value silently (ADR
    * 0017). `_`-prefixed so live values never ride a request.
    *
    * A display signal is keyed by what it reads, `_e.<domain>.<object>.
    * <transform>`, so one entity on three cards is one signal (issue #134). The
    * pinned bundle's reference regex needs `\w+` segments; HA slugifies entity
    * ids, and anything else is hashed, since a stray character would silently
    * parse as another path.
    */
  def signalName(
      id: NodeId,
      slot: String,
      entity: Option[String],
      transform: String,
      kind: SignalBind
  ): SignalId = kind match {
    // Interaction state, scoped to its control: shared, one card's drag would
    // drive another's readout (ADR 0025).
    case SignalBind.Bind => SignalId.derived(s"_${id}__$slot")
    case _               => displayPath(entity, transform)
  }

  /** Memoised: it runs per signal slot per render and may hash. Static, since
    * it reads no dashboard; a reload leaves a few short, still-correct entries.
    */
  private def displayPath(entity: Option[String], transform: String): SignalId =
    displayPaths.computeIfAbsent(
      (entity, transform),
      key =>
        SignalId.derived(
          s"_e.${entitySegments(key._1)}.${transformSegment(key._2)}"
        )
    )

  private val displayPaths =
    new java.util.concurrent.ConcurrentHashMap[
      (Option[String], String),
      SignalId
    ]()

  private def isWord(s: String): Boolean =
    s.nonEmpty && s.forall(c => c.isLetterOrDigit || c == '_')

  private def entitySegments(entity: Option[String]): String = entity match {
    case Some(id) =>
      id.split('.') match {
        case Array(domain, obj) if isWord(domain) && isWord(obj) => id
        case _                                                   =>
          s"x${shortHash(id)}"
      }
    // No entity reads an empty state, so such slots genuinely share one.
    case None => "_x"
  }

  /** Not the slot name, which would break sharing or collide. The two forms'
    * prefixes are disjoint, so the mapping stays injective.
    */
  private def transformSegment(transform: String): String = transform match {
    case "state" => "state"
    case other   => s"t${shortHash(other)}"
  }

  private def shortHash(s: String): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .take(4)
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** A shipped leaf is 1-2 kB with its root and seed; 512 made every leaf grow
    * twice.
    */
  private[runtime] val NodeBytesHint = 1024

}
