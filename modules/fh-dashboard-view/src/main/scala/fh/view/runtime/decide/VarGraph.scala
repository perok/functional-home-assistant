package fh.view.runtime.decide

import fh.view.runtime.http.PageShell
import fh.view.runtime.render.VarEnv
import fh.view.model.{Dashboard, NodeId}

extension (key: VarKey)
  /** The declarer's `data-fh-url`, keyed by the name because a node may declare
    * several and an element holds one attribute per name. No param at the
    * default (ADR 0005), or for a variable with an initial transform, at the
    * session's initial value: a signal, since the node's bytes are shared by
    * every session.
    */
  def urlMirrorAttr(d: Dashboard.Declaration): String = {
    val unchanged =
      if (d.initialTransform.isDefined) s"$$${key.initialValueSignal}"
      else
        s"'${PageShell.escapeHtml(PageShell.escapeJsString(d.default.getOrElse("")))}'"
    val history = if (d.inHistory) "__history" else ""
    s"""data-fh-url:${key.name}$history="['${key.urlParam}', $$${key.committedSignal}, $unchanged]""""
  }

/** Who sees which node variable, beside [[PickGraph]] and [[MemberGraph]]:
  * scopes, a viewer's environment, and what a write reaches (ADR 0033).
  * `Renderer` renders with what it says and holds the write's check
  * ([[Renderer.refusals]]), which needs the fetches' parse.
  *
  * @param scopes
  *   the model's ([[Dashboard.varScopes]]), every node with one, each set
  *   member included under its own id.
  * @param around
  *   those an island around this one declares and holds: read here, and never
  *   opened, checked, committed or written to the URL here.
  * @param panelsSelected
  *   each pick over a variable, by the variable deciding it.
  * @param viewerReads
  *   each pick computing over variables (and state), and each set whose guards
  *   or order read them, by the variables it reads.
  */
private[runtime] final class VarGraph(
    scopes: Map[NodeId, Map[String, Dashboard.InScope]],
    around: Set[VarKey],
    panelsSelected: Map[NodeId, String],
    viewerReads: Map[NodeId, Set[String]],
    sourceIndex: => SourceIndex,
    // The cards reading a variable through a `valueWhile` alone.
    viaGate: => SourceIndex
):

  private val seen: Map[VarKey, Dashboard.Declaration] =
    scopes.values.flatten.map { case (name, in) =>
      VarKey(in.declarer, name) -> in.declaration
    }.toMap

  // Who is looking is the server's alone: no signal holds it and no write
  // names it.
  private val declarations: Map[VarKey, Dashboard.Declaration] =
    seen -- around - Dashboard.ViewerKey

  /** Every variable in scope somewhere, those of the islands around included.
    */
  def keys: Iterable[VarKey] = seen.keys

  /** Whether anything here is moved by it. */
  def isRead(key: VarKey): Boolean =
    readersOf(key).nonEmpty || picksDecidedBy(key).nonEmpty

  /** Every declaration of its own, with the value it holds before anyone
    * chooses (`None`: no value).
    */
  val defaults: Map[VarKey, Option[String]] =
    declarations.view.mapValues(_.default).toMap

  /** The declarations a session may open elsewhere. */
  val initialTransforms: Map[VarKey, Dashboard.InitialTransform] =
    declarations.flatMap((key, d) => d.initialTransform.map(key -> _))

  /** Where a URL mirror compares to the session's initial value
    * ([[VarKey.urlMirrorAttr]]), its signal's one reader.
    */
  val mirroredInitials: Set[VarKey] =
    initialTransforms.keySet.filter(declarations(_).inUrl)

  /** The declarations a URL names. */
  val inUrl: Set[VarKey] = declarations.keySet.filter(declarations(_).inUrl)

  /** Those whose choices are history entries, which Back and Forward move. */
  val inHistory: Set[VarKey] =
    declarations.keySet.filter(declarations(_).inHistory)

  /** Total over declarations, so a control never shows the declared value over
    * a choice. No value is `''`, which no value a viewer can choose spells.
    */
  def committed(chosen: Map[VarKey, String]): Map[VarKey, String] =
    defaults.map((key, default) => key -> heldAt(key, default, chosen))

  /** What differs between two viewers' choices. A choice of what is held
    * already does not.
    */
  def moved(
      from: Map[VarKey, String],
      to: Map[VarKey, String]
  ): List[VarKey] =
    seen.toList.collect {
      case (key, d)
          if heldAt(key, d.default, from) != heldAt(key, d.default, to) =>
        key
    }

  private def heldAt(
      key: VarKey,
      default: Option[String],
      chosen: Map[VarKey, String]
  ): String =
    chosen.get(key).orElse(default).getOrElse("")

  /** Whether `node` reads one of `names` from an island around this one. */
  def readsAround(node: NodeId, names: List[String]): Boolean =
    names.exists(keyAt(node, _).exists(around))

  // Every node under one declarer chain sees the same scope, so a page has a
  // handful of distinct ones however many nodes it has.
  private val distinctScopes: Vector[Map[String, Dashboard.InScope]] =
    scopes.values.toVector.distinct

  private val scopeIndex: Map[NodeId, Int] = {
    val index = distinctScopes.zipWithIndex.toMap
    scopes.view.mapValues(index).toMap
  }

  /** Resolves each distinct scope once: building a map per node cost two thirds
    * of a quiet pull on a 274-node page (`VarEnvBench`).
    *
    * Never cached on the renderer or a `NodePlan`: both outlive a session, so a
    * choice held there would be served to the next viewer.
    */
  def env(chosen: Map[VarKey, String]): VarEnv =
    VarGraph.SharedEnv(
      scopeIndex,
      distinctScopes.map { scope =>
        // A builder, not `flatMap`: an `Option` per entry cost `env` 18%.
        val held = Map.newBuilder[String, String]
        scope.foreach { (name, in) =>
          val v = chosen.getOrElse(
            VarKey(in.declarer, name),
            in.declaration.default.orNull
          )
          if v != null then held += name -> v
        }
        held.result()
      }
    )

  /** Every node with a variable in scope, each set member's included. */
  def nodes: List[NodeId] = scopes.keys.toList

  /** The variable `name` as `node` reads it: its nearest declaration. */
  def keyAt(node: NodeId, name: String): Option[VarKey] =
    scopes.get(node).flatMap(_.get(name)).map(in => VarKey(in.declarer, name))

  /** Exact: a write both checks every reader and re-renders them. The cards
    * whose slots read it, off the index.
    */
  def readersOf(key: VarKey): List[NodeId] = {
    val k = SourceKey.Var(key)
    val direct = sourceIndex.readersOrNull(k)
    val gated = viaGate.readersOrNull(k)
    if (direct == null && gated == null) Nil
    else
      // Once per indexed key, never per posted one: every write asks it twice.
      readerCards
        .computeIfAbsent(
          key,
          _ =>
            (List(direct, gated).flatMap {
              case r: Readers => cardsOf(r)
              case null       => Nil
            }).distinct
        )
        .nn
  }

  private val readerCards =
    java.util.concurrent.ConcurrentHashMap[VarKey, List[NodeId]]()

  private def cardsOf(r: Readers): List[NodeId] =
    r.all.flatMap { r =>
      r.out match
        case Out.Nodes(_) | Out.Member(_, _) => None
        case _                               =>
          r.at match
            case Place.Tree(_, card)         => Some(card)
            case Place.Member(_, _, _, card) => Some(card)
            case _: Place.Members            => None
    }.distinct

  /** The hosts a write moves, each a nodes slot reading it: the panels it
    * selects, the picks computing over it and the sets whose guards or order
    * read it.
    */
  private[runtime] def hostsByVariable: List[(VarKey, NodeId)] = {
    val byPanel = panelsSelected.toList
      .sortBy(_._1)
      .flatMap((gid, name) => keyAt(gid, name).map(_ -> gid))
    val byViewer = viewerReads.toList
      .sortBy(_._1)
      .flatMap((gid, names) =>
        names.toList.flatMap(name => keyAt(gid, name).map(_ -> gid))
      )
    (byPanel ++ byViewer).distinct
  }

  private def declaredAt(gid: NodeId, key: VarKey): Boolean =
    scopes
      .get(gid)
      .flatMap(_.get(key.name))
      .exists(_.declarer == key.declarer)

  /** The panels a plain-variable write selects, whose every value must have a
    * case ([[Renderer.refusals]]).
    */
  def panelsSelectedBy(key: VarKey): List[NodeId] =
    panelsSelected.toList.sortBy(_._1).collect {
      case (gid, name) if name == key.name && declaredAt(gid, key) => gid
    }

  /** The hosts a write moves, planned as a tab press is: the panels it selects,
    * the picks computing over it and the sets whose guards or order read it. A
    * reader as much as a fetch is, so a write reaching one is not refused for
    * lacking a fetch.
    */
  def picksDecidedBy(key: VarKey): List[NodeId] =
    hostsByKey.getOrElse(key, Nil)

  private lazy val hostsByKey: Map[VarKey, List[NodeId]] =
    hostsByVariable.groupMap(_._1)(_._2).view.mapValues(_.distinct).toMap

private[runtime] object VarGraph {

  /** A [[VarEnv]] whose nodes point into the resolved distinct scopes, so it
    * costs nothing per node until one is looked up.
    */
  private final class SharedEnv(
      scopeIndex: Map[NodeId, Int],
      resolved: Vector[Map[String, String]]
  ) extends scala.collection.immutable.AbstractMap[
        NodeId,
        Map[String, String]
      ] {
    def get(id: NodeId): Option[Map[String, String]] =
      scopeIndex.get(id).map(resolved)
    def iterator: Iterator[(NodeId, Map[String, String])] =
      scopeIndex.iterator.map((id, i) => id -> resolved(i))
    override def size: Int = scopeIndex.size
    override def knownSize: Int = scopeIndex.size
    def removed(id: NodeId): Map[NodeId, Map[String, String]] =
      Map.from(iterator).removed(id)
    def updated[V >: Map[String, String]](
        id: NodeId,
        value: V
    ): Map[NodeId, V] =
      Map.from(iterator).updated(id, value)
  }
}
