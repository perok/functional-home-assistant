package fh.view.runtime.render

import com.github.mustachejava.Mustache
import fh.view.runtime.decide.VarKey
import fh.view.model.{
  CardDef,
  Cell,
  Dashboard,
  NodeId,
  Ready,
  SignalBind,
  SignalId,
  SlotKey,
  SlotValue,
  ThemeClasses,
  VarTest
}

// What [[Renderer]] paints one node from: the plan built once, one paint's
// values, and the template context that reads them.

/** A signal slot's two renderings (ADR 0017). `Document` has the value inline
  * plus its `data-signals` seed: a page load stands on its own. `Patch`, all a
  * stream sends, has neither: the value goes beside it ([[Send]]), so a node's
  * byte-slot values do not move when only a signal slot does.
  */
private[runtime] enum SlotForm derives CanEqual {
  case Document, Patch

  def isPatch: Boolean = this == SlotForm.Patch
}

/** What a paint cannot change about one node, derived once per renderer so a
  * paint resolves only live slot values and signal values.
  */
private[runtime] final case class NodePlan(
    node: Ready.Component,
    tpl: Mustache,
    structural: Map[String, String],
    constants: Map[SlotKey, SlotValue],
    jsConstants: Map[SlotKey, String],
    dynamic: List[(SlotKey, Option[String], Planned.Live)],
    // The live slots the patch form carries: [[Renderer.valuesOf]]'s.
    byteSlots: List[ByteSlot],
    // Every slot: what `x.has` asks.
    slots: Map[SlotKey, Planned],
    signalled: Map[SlotKey, Signalled],
    signalNameBySlot: Map[SlotKey, SignalId],
    // The address variables are looked up by, never their values: a plan is
    // shared across sessions.
    id: NodeId,
    besideHole: Boolean,
    signalSeed: Datastar.SignalSeed,
    ownRendering: Boolean,
    nodeCount: Int,
    calls: Map[String, PlacedCall]
) {
  // Not `keySet`: that view filters through a builder, per cell, per paint.
  val signalSlots: Set[SlotKey] = signalNameBySlot.keysIterator.toSet
}

private[runtime] final case class ByteSlot(
    key: SlotKey,
    entity: Option[String],
    live: Planned.Live
)

/** A slot as its node's plan holds it: a value that never moves, folded once
  * with its JS spelling, or a live one, its source and steps composed into one
  * function so a paint walks no step list and looks nothing up.
  */
private[runtime] enum Planned:
  case Constant(value: SlotValue, js: String)
  case Live(source: Ready.Slot, at: NodeId)

/** A call as a node's plan fills `tapMod.post`: its id, and its `seen` object
  * and pending ask as JS.
  */
private[runtime] final case class PlacedCall(
    id: String,
    seen: String,
    pending: String
)

/** A signal slot's views. `bind` is in both forms: a morph that dropped it
  * would leave the element inert; only the value is withheld. It starts with
  * the space that parts it from the attribute before it.
  */
private[runtime] final case class Signalled(
    bind: String,
    signal: Option[SignalId],
    jsValue: String
)

private[runtime] object Signalled {

  def of(
      signal: SignalId,
      kind: SignalBind,
      themeClasses: ThemeClasses
  ): Signalled =
    Signalled(
      " " + Datastar.binding(signal, kind, themeClasses),
      Some(signal),
      // The value as a JS expression whatever the tier, so one template serves
      // a static tap and a state-dependent one (issue #133).
      s"$$$signal"
    )

  /** `test` on the variable's own signals: the ask while one is out, else the
    * commit, as every selection display reads (ADR 0025). Compared as strings,
    * since `'' == 0` and `Number('')` is 0. A choice is a token and needs no
    * escaping; a path is what the author named the islands.
    */
  def chosen(
      key: VarKey,
      test: VarTest,
      kind: SignalBind,
      themeClasses: ThemeClasses
  ): Signalled = {
    val held = s"($$${key.pendingSignal} || $$${key.committedSignal})"
    val read = test match
      case VarTest.Is(_, at)       => s"String($held) === '$at'"
      case VarTest.Inside(_, path) =>
        s"($held + '/').startsWith(${Datastar.jsLiteral(path + "/")})"
    Signalled(" " + Datastar.painting(read, kind, themeClasses), None, read)
  }
}

/** One paint's resolution as layers, not a merged map: the plan's constant
  * layers are read through the plan, one reference rather than one per layer
  * (each node allocates one of these per paint), and [[NodeContext.fhGet]]
  * reads them in precedence order.
  *
  * @param plan
  *   what the paint cannot change: the node's position (`structural`), its
  *   literal and `once` slot values and their `jsValue`s, its signal slots'
  *   views, every slot it sets (what `x.has` asks), and the slots the patch
  *   form withholds
  * @param paint
  *   the live slot values — empty when the card has none
  * @param signals
  *   the seed values, captured as they resolve
  */
private[runtime] final case class Resolved(
    plan: NodePlan,
    paint: Map[SlotKey, SlotValue],
    signals: Map[SignalId, SlotValue]
)

/** The template context, read in place. Not a `java.util.Map`: mustache.java
  * resolves those through `entrySet`, so a get-only map answers every name
  * empty (that cost a probe suite to find). Also where the patch form withholds
  * signal values, instead of a new map per signal slot per node. An unknown
  * name answers `null`, which `defaultValue("")` renders empty.
  */
private[runtime] final case class NodeContext(
    resolved: Resolved,
    form: SlotForm,
    // What the root's holes and the regions write into.
    out: Sink,
    cells: CellPaint,
    // Each region the walk fills, written at its `{{{name}}}`.
    override val writerHoles: Map[String, java.io.Writer => Unit] = Map.empty
) extends Templates.FhScope {

  override def writeHole(name: String, writer: java.io.Writer): Boolean =
    if (name == CardDef.CellClassesHole) {
      cells.classesInto(
        out,
        resolved.plan.node.cell,
        if (form.isPatch) null else resolved.paint
      )
      true
    } else if (name == CardDef.CellHole) {
      cells.cellInto(out, resolved, form)
      true
    } else super.writeHole(name, writer)

  def fhGet(name: String): AnyRef =
    if (form.isPatch && resolved.plan.signalSlots.contains(name)) ""
    else {
      // Flat, not nested `getOrElse`s: those defaults were capturing
      // lambdas, 5.7% of a page open (`RenderBench.page`); a constant
      // `null` default is not. No `Option` either, for the same reason.
      //
      // `AnyRef` because `paint` can hold a boxed `Boolean`, which must
      // reach mustache as one: the string "false" is a truthy section.
      var v: AnyRef | Null = null
      val p: SlotValue | Null = resolved.paint.getOrElse(name, null)
      if (p != null) v = SlotValue.scoped(p)
      if (v == null) {
        val c: SlotValue | Null = resolved.plan.constants.getOrElse(name, null)
        if (c != null) v = SlotValue.scoped(c)
      }
      if (v == null) v = resolved.plan.structural.getOrElse(name, null)
      v
    }

  override def fhView(slot: String, view: Templates.View): AnyRef =
    view match
      case Templates.View.Has =>
        java.lang.Boolean.valueOf(
          resolved.plan.slots.contains(slot) || resolved.plan.calls.contains(
            slot
          )
        )
      case Templates.View.CallId =>
        resolved.plan.calls.get(slot).map(_.id).orNull
      case Templates.View.Seen =>
        resolved.plan.calls.get(slot).map(_.seen).orNull
      case Templates.View.Pending =>
        resolved.plan.calls.get(slot).map(_.pending).orNull
      case Templates.View.Bind =>
        val s: Signalled | Null = resolved.plan.signalled.getOrElse(slot, null)
        if (s == null) null else s.bind
      case Templates.View.Signal =>
        val s: Signalled | Null = resolved.plan.signalled.getOrElse(slot, null)
        if (s == null) null else s.signal.orNull
      case Templates.View.JsValue =>
        val s: Signalled | Null = resolved.plan.signalled.getOrElse(slot, null)
        if (s != null) s.jsValue
        else {
          val c: String | Null = resolved.plan.jsConstants.getOrElse(slot, null)
          if (c != null) c
          else resolved.paint.get(slot).map(Datastar.jsValue).orNull
        }
}

/** The card root's holes. One per renderer: the classes are its theme's. */
private[runtime] final class CellPaint(themeClasses: ThemeClasses) {

  // A cell's classes are fixed, so each is swapped once per renderer rather
  // than per paint: `expand` allocates for every class the theme leaves alone.
  private val classTexts =
    new java.util.concurrent.ConcurrentHashMap[String, String]()
  private val expand: java.util.function.Function[String, String] =
    cls => themeClasses.expand(cls).map(" " + _).mkString

  /** The root's `{{{cellClasses}}}` hole, and a set's: each with its leading
    * space; `validate` checks they are plain class tokens. A live class only
    * where `paint` is given (the document form) and holds it truthy; its
    * binding is [[bindingsInto]].
    */
  def classesInto(
      buf: Sink,
      cell: Option[Ready.Cell],
      paint: Map[SlotKey, SlotValue] | Null
  ): Unit = cell match
    case Some(c) =>
      c.classSlots.foreach { e =>
        val on = e.constant.exists(SlotValue.truthy) || (paint != null && {
          val v: SlotValue | Null = paint.getOrElse(e.key, null)
          v != null && SlotValue.truthy(v)
        })
        if (on) {
          val _ = buf.append(classTexts.computeIfAbsent(e.name, expand))
        }
      }
    case None => ()

  /** In both forms, and AFTER the root's own `data-signals`: the bundle applies
    * an element's attributes in order, so a binding ahead of the seed reads a
    * signal that does not exist yet (`Cannot read properties of undefined`, the
    * first `LiveCellClassSmokeSuite` run).
    */
  private def bindingsInto(
      buf: Sink,
      cell: Option[Ready.Cell],
      r: Resolved
  ): Unit = {
    def bind(e: Cell.Entry): Unit =
      if (e.constant.isEmpty) {
        val s: Signalled | Null = r.plan.signalled.getOrElse(e.key, null)
        if (s != null) {
          val _ = buf.append(s.bind)
        }
      }
    cell match
      case Some(c) =>
        c.classSlots.foreach(bind)
        c.styleSlots.foreach(bind)
      case None => ()
  }

  /** The root's `{{{cell}}}` hole, after its `class`: the styles inline (a live
    * one in the document form only, its binding repaints it after a morph; a
    * constant in both, since nothing else would), then the id, the one
    * `data-signals` seed for the whole node (ADR 0017; document form only,
    * since a second `data-signals` on an element is silently dropped), the cell
    * bindings and the URL mirror.
    */
  def cellInto(
      buf: Sink,
      resolved: Resolved,
      form: SlotForm
  ): Unit = {
    val plan = resolved.plan
    val c = plan.node
    c.cell match
      case Some(cell) if cell.styleSlots.nonEmpty =>
        val props = cell.styleSlots.flatMap(e =>
          e.constant
            .orElse(
              if (form.isPatch) None else resolved.paint.get(e.key)
            )
            .map(v => e.name + ":" + SlotValue.text(v))
        )
        if (props.nonEmpty)
          val _ = buf
            .append(""" style="""")
            .append(Escape.html(props.mkString(";")))
            .append('"')
      case _ => ()
    buf
      .append(""" id="""")
      .append(plan.id)
      .append('"')
    if (plan.besideHole)
      val _ = buf.append(""" data-preserve-attr="inert"""")
    if (!form.isPatch)
      Datastar.seedAttrInto(buf, plan.signalSeed, resolved.signals)
    bindingsInto(buf, c.cell, resolved)
    // On the declarer, so a param lives as long as what it chooses for, not
    // as long as a control choosing it (ADR 0005).
    c.vars.filter(_.inUrl).sortBy(_.name).foreach { d =>
      val _ = buf
        .append(' ')
        .append(
          urlMirrorAttr(VarKey(plan.id, d.name), d)
        )
    }
  }

  /** The declarer's `data-fh-url`, keyed by the name because a node may declare
    * several and an element holds one attribute per name. No param at the
    * default (ADR 0005), or for a variable with an initial transform, at the
    * session's initial value: a signal, since the node's bytes are shared by
    * every session.
    */
  private def urlMirrorAttr(
      key: VarKey,
      d: Dashboard.Declaration
  ): String = {
    val unchanged =
      if (d.initialTransform.isDefined) s"$$${key.initialValueSignal}"
      else
        s"'${Escape.html(Escape.jsString(d.default.getOrElse("")))}'"
    val history = if (d.inHistory) "__history" else ""
    s"""data-fh-url:${key.name}$history="['${key.urlParam}', $$${key.committedSignal}, $unchanged]""""
  }
}
