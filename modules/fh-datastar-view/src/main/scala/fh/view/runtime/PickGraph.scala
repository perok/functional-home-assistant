package fh.view.runtime

import fh.view.model.{Dashboard, EntityRead, Ix, NodeId, Ready, TreeIndex}

import scala.annotation.tailrec
import scala.collection.immutable.BitSet

/** Selection and visibility, beside [[MemberGraph]]; `Renderer` paints what
  * they say. A pick over a variable is decided per viewer, from the values of
  * the [[Viewer]] its [[Shared]] views for, and so is one computing over a
  * variable, alone or with state ([[viewerPicks]]); one over state alone is the
  * same for everyone, so its cases hide nothing from anybody. Visibility
  * derives from selection — one fact asked three ways.
  *
  * What may be hidden is a CONTAINER, a node of the [[TreeIndex]]: a pick's
  * case. Every node is in one, the innermost holding it (the root for the
  * page's own), and is shown while every container up its chain is picked.
  * Inside a renderer a container is its `Ix` and an open set a `BitSet` of
  * them: the cases the viewer's values pick ([[chosen]]).
  *
  * @param picks
  *   each choice, by its id ([[Dashboard.pickId]]).
  */
private[runtime] final class PickGraph(
    index: TreeIndex,
    picks: Map[NodeId, Ready.Pick],
    members: MemberGraph
) {

  private val pickHosts: Map[NodeId, (NodeId, Option[Int])] =
    picks.map((gid, p) => gid -> (p.host, p.clause))

  // By `Ix`, so a visibility walk boxes nothing. `null`: not a case.
  private val caseGid = new Array[NodeId](index.size)
  private val caseIdx = new Array[Int](index.size)
  picks.foreach((gid, p) =>
    p.choice.cases.zipWithIndex.foreach { (c, i) =>
      caseGid(c.ix.toInt) = gid
      caseIdx(c.ix.toInt) = i
    }
  )

  // The container its container's root sits in; -1 for a tree's root.
  private val above: Array[Int] =
    Array.tabulate(index.size)(i =>
      index.containerAbove(Ix(i)).fold(-1)(_.toInt)
    )

  /** The page's root: always shown, never in an open set. */
  val pageRoot: Ix = index.root

  private val containers: BitSet =
    BitSet.fromSpecific(
      index.all
        .filter(ix => index.isContainer(ix) && ix != pageRoot)
        .map(_.toInt)
    )

  /** The containers `spelled` names: one per clause it is under. */
  def containersSpelled(spelled: String): List[Ix] =
    index
      .ixsOf(NodeId.derived(spelled))
      .filter(ix => containers(ix.toInt))

  def hostOf(gid: NodeId): NodeId = {
    val h = pickHosts.getOrElse(gid, null)
    if (h == null) gid else h._1
  }

  /** The picks a node fills: one per clause of the member it is in. */
  def picksAt(host: NodeId): List[NodeId] = picksByHost.getOrElse(host, Nil)

  private val picksByHost: Map[NodeId, List[NodeId]] =
    pickHosts.toList.groupMap(_._2._1)(_._1)

  def caseOf(ix: Ix): Option[(NodeId, Int)] =
    Option(caseGid(ix.toInt)).map(_ -> caseIdx(ix.toInt))

  // Asked for every pick a shown check passes, so no `Some` per lookup.
  def clauseOf(gid: NodeId): Option[Int] = {
    val h = pickHosts.getOrElse(gid, null)
    if (h == null) None else h._2
  }

  /** The otherwise's last. */
  def cases(gid: NodeId): Vector[String] =
    casesOf.getOrElse(gid, Vector.empty)

  // Asked per member on every publish, so no `Option` per lookup.
  private val casesOf: Map[NodeId, Vector[String]] =
    picks.view.mapValues(_.cases.map(c => c: String)).toMap

  /** The pick showing case `id` and its index there: in a set member, the pick
    * of the clause `shared` has it in.
    */
  def pickShowing(id: String, shared: Shared): Option[(NodeId, Int)] =
    containersSpelled(id).iterator
      .map(_.toInt)
      .collect { case i if caseGid(i) != null => caseGid(i) -> caseIdx(i) }
      .find((gid, _) => groupShown(gid, shared))

  def memberAt(gid: NodeId, value: String): Option[Int] =
    picks.get(gid).flatMap(_.decide(value))

  /** In case order. */
  def memberValues(gid: NodeId): List[String] =
    picks
      .get(gid)
      .fold(Nil)(_.choice.byKey.toList.sortBy(_._2).map(_._1.toString))

  def isStatePick(gid: NodeId): Boolean = statePicks(gid)

  def varSelecting(gid: NodeId): Option[String] =
    picks.get(gid).flatMap(_.variable)

  /** A value no case takes and no otherwise catches shows nothing; every value
    * passed `refusals` or `validate`, so that is a guard, which this reports.
    */
  def selectionAnomalies(env: VarEnv): List[String] =
    panelChoices(env).toList.sortBy(_._1).collect { case (_, Left(w)) => w }

  // `env` is total over declarations and `validate` puts the variable in scope
  // at the host, so every such pick has an entry.
  private def panelChoices(env: VarEnv): Map[NodeId, Either[String, Int]] =
    varPicks.toList.flatMap { gid =>
      varSelecting(gid)
        .flatMap(name => env.get(gid).flatMap(_.get(name)))
        .map { raw =>
          gid -> memberAt(gid, raw).toRight(
            s"selection '$raw' for the choice at $gid is not " +
              s"${Dashboard.membersText(memberValues(gid))}; showing nothing"
          )
        }
    }.toMap

  /** Tabs, decided by a viewer's variable: the chosen case lives in the host,
    * which a patch never carries; planning it is per session
    * ([[Patches.resume]]).
    */
  val varPicks: Set[NodeId] =
    picks.collect { case (gid, p) if p.variable.isDefined => gid }.toSet

  private val varPickList: Array[NodeId] = varPicks.toArray.sorted

  /** Picks computing over a variable, alone or with state: a session's
    * decisions ([[Scope.Session]]), the variables read in the host's scope.
    */
  val viewerPicks: Set[NodeId] =
    picks.collect { case (gid, p) if p.readsViewer => gid }.toSet

  private val viewerPickList: Array[NodeId] = viewerPicks.toArray.sorted

  /** In the order its decision is kept by. */
  def viewerVariables(gid: NodeId): List[String] =
    picks.get(gid).filter(_.readsViewer).fold(Nil)(_.by.variables)

  /** The case roots the viewer's values pick, shown or not. A viewer pick is
    * decided even where nobody shows it: it reads no fetch (`chosenErrors`), so
    * that costs an entry in the session's decisions.
    */
  def chosen(shared: Shared): BitSet =
    BitSet.fromSpecific(
      (varPickList.iterator ++ viewerPickList.iterator).flatMap(gid =>
        decide(gid, shared).map(picks(gid).choice.cases(_).ix.toInt)
      )
    )

  /** Rendered once per slug for every viewer. */
  val statePicks: Set[NodeId] = picks.keySet -- varPicks -- viewerPicks

  /** The nodes `id` names, a pick by its host, one per clause. */
  private def nodesOf(id: NodeId): List[Ix] =
    picks.get(id) match
      case Some(p) => p.node.ix :: Nil
      case None    => index.ixsOf(id)

  /** Every container from `c` up to its tree's root is shown, or, with a
    * `stop`, up to one of its: a container outside `stop` is not. A case of a
    * pick a viewer decides is shown while `open` holds it: `open` is that
    * viewer's [[chosen]].
    */
  private def shownUpTo(
      from: Int,
      stop: BitSet,
      open: BitSet,
      shared: Shared
  ): Boolean = {
    // Once a walk, not once a step: a `BitSet`'s emptiness test allocates,
    // and `contains` rather than `apply`, which boxes.
    val bounded = stop.nonEmpty
    @tailrec def shown(c: Int): Boolean =
      if (bounded && stop.contains(c)) true
      else if (c == pageRoot.toInt) !bounded
      else {
        val gid = caseGid(c)
        val here =
          if (gid == null) open.contains(c)
          else
            groupShown(gid, shared) &&
            (if (isStatePick(gid))
               decide(gid, shared).contains(caseIdx(c))
             else open.contains(c))
        here && {
          val up = above(c)
          if (up < 0) !bounded else shown(up)
        }
      }
    shown(from)
  }

  /** `spelled` included. */
  def shownWithin(spelled: String, shared: Shared): BitSet = {
    val stop = BitSet.fromSpecific(containersSpelled(spelled).map(_.toInt))
    val open = chosen(shared)
    containers.filter(shownUpTo(_, stop, open, shared)) | stop
  }

  /** Every container [[visibleContainer]] with `open`, which is added whole: a
    * page opens on what the viewer chose, shown or not.
    */
  def shownCases(open: BitSet, shared: Shared): BitSet =
    open | containers.filter(
      shownUpTo(_, BitSet.empty, open, shared)
    )

  /** The whole chain, since `open` may hold a tab panel inside a hidden `If`; a
    * pick inside a set member counts only while the member is in that clause
    * ([[groupShown]]).
    */
  def visibleContainer(
      c: Ix,
      open: BitSet,
      shared: Shared
  ): Boolean = shownUpTo(c.toInt, BitSet.empty, open, shared)

  /** An unknown id counts as visible: over-sending costs bytes, under-sending
    * loses an update.
    */
  def visibleNode(id: NodeId, open: BitSet, shared: Shared): Boolean = {
    val ixs = nodesOf(id)
    ixs.isEmpty || ixs.exists(ix =>
      shownUpTo(index.container(ix).toInt, BitSet.empty, open, shared)
    )
  }

  /** The inverse of what each of `gids`' `by` reads. Exact, because `by` is
    * subject-free: nothing outside it can move a pick.
    */
  private def reading(gids: Set[NodeId]): Map[EntityRead, List[NodeId]] =
    gids.toList.sorted
      .flatMap(gid => picks(gid).by.fields.distinct.map(_ -> gid))
      .groupMap(_._1)(_._2)

  /** Each pick over state or per viewer as the nodes slot on its host, under
    * its own key, which its owner logs when its case changes; `placed` says
    * where a host sits.
    */
  private[runtime] def readersByPick(
      placed: NodeId => List[Place]
  ): List[(SourceKey, Readers)] =
    (statePicks ++ viewerPicks).toList.sorted.map(g =>
      SourceKey.Pick(numberOf(g)) ->
        Readers(placed(g).map(Reader(_, Out.Nodes(g))))
    )

  /** What each key makes stale in the decisions: the picks it decides, a viewer
    * pick's variables resolved by `keyAt`.
    */
  private[runtime] def staleByKey(
      keyAt: (NodeId, String) => Option[VarKey]
  ): List[(SourceKey, Shared.Dirty)] =
    (KeyIndex.reads(reading(statePicks ++ viewerPicks))(identity) ++
      readingFetches).map((key, g) =>
      key -> Shared.Dirty(branches = Shared.Numbers.of(g.map(numberOf)))
    ) ++
      viewerPickList.toList.flatMap(gid =>
        picks(gid).by.variables
          .flatMap(keyAt(gid, _))
          .distinct
          .map(k =>
            SourceKey.Var(k) ->
              Shared.Dirty(branches = Shared.Numbers.of(List(numberOf(gid))))
          )
      )

  private def readingFetches: List[(SourceKey, List[NodeId])] =
    (statePicks ++ viewerPicks).toList.sorted
      .flatMap(gid =>
        picks(gid).by.reads.toList.map(r => SourceKey.Fetch(r.key) -> gid)
      )
      .groupMap(_._1)(_._2)
      .toList

  /** A pick inside a member only while the member is present and in that
    * clause.
    */
  def groupShown(gid: NodeId, shared: Shared): Boolean =
    clauseOf(gid) match
      // Most picks are in no member: no closure for them.
      case None    => true
      case Some(k) =>
        members
          .memberOwning(hostOf(gid))
          .flatMap(members.memberAt(_, shared))
          .exists(_.clause == k)

  // A pick over a plain variable has none: it is looked up, which costs less
  // than keeping it would. One reading a fetch is each session's, made from
  // the answers it asks where it is shown: the step cannot work it out without
  // its provider fetching for nobody (ADR 0034).
  private val scopes: Map[NodeId, Scope] =
    (statePicks.map(gid =>
      gid -> (if (readsFetch(gid)) Scope.Session(gid) else Scope.Shared)
    ) ++
      viewerPicks.map(gid => gid -> Scope.Session(gid))).toMap

  // Each pick with its scope (`null`: looked up) and its decision's number
  // among the branches ([[Decided.Sizes]]), so a walk asks one map.
  private val decisions: Map[NodeId, (Ready.Pick, Scope | Null, Int)] =
    picks.keys.toList.sorted.zipWithIndex
      .map((gid, n) => gid -> (picks(gid), scopes.getOrElse(gid, null), n))
      .toMap

  def branchCount: Int = decisions.size

  private[runtime] def numberOf(gid: NodeId): Int = decisions(gid)._3

  /** The case `gid` shows, decided in its scope; `None` fills the host with
    * nothing.
    */
  private[runtime] def decide(gid: NodeId, shared: Shared): Option[Int] =
    decisions.getOrElse(gid, null) match
      case null         => None
      case (_, null, _) =>
        varSelecting(gid)
          .flatMap(name => shared.env.get(gid).flatMap(_.get(name)))
          .flatMap(memberAt(gid, _))
      case (_, _, _) => picked(gid, shared).nn.shows

  /** `gid`'s case, kept by its owner; null for a pick over a plain variable,
    * which keeps none: its variable is logged only when it changes.
    */
  private[runtime] def picked(gid: NodeId, shared: Shared): Shared.Picked |
    Null =
    decisions.getOrElse(gid, null) match
      case null | (_, null, _)  => null
      case (p, scope: Scope, n) =>
        shared.branch(n, scope, p.by.reads)(f =>
          p.decide(p.by.run(null, shared.states, f))
        )

  /** The numbers of the picks over state that read a fetch: each session's,
    * made where it is shown ([[Renderer.deriveSession]]).
    */
  private[runtime] lazy val ownedByFetch: Shared.Numbers =
    Shared.Numbers.of(statePicks.filter(readsFetch).map(numberOf))

  private def readsFetch(gid: NodeId): Boolean =
    picks.get(gid).exists(_.by.reads.nonEmpty)

  // The step's: the dashboard's picks reading no fetch, by number.
  private val stepPicks: Array[Ready.Pick | Null] = {
    val a = new Array[Ready.Pick | Null](decisions.size)
    decisions.values.foreach {
      case (p, Scope.Shared, n) => a(n) = p
      case _                    => ()
    }
    a
  }

  /** The step's pick numbers that no key marks dirty: worked out every step,
    * since none can say when they change.
    */
  private[runtime] def unmarked(marked: Shared.Numbers): Shared.Numbers =
    Shared.Numbers.of(
      stepPicks.indices.filter(n => stepPicks(n) != null && !marked.contains(n))
    )

  /** The step works out its picks numbered in `ns` at `next`, before publishing
    * it: the keys of those that differ from `prev`'s, the snapshot before (null
    * for a first, which names none: what paints from it paints whole). Only the
    * step writes a pick of its own (principle 3).
    */
  private[runtime] def derive(
      ns: Shared.Numbers,
      prev: Shared | Null,
      next: Shared
  ): List[SourceKey] = {
    val here = next.here
    val t = here.decided.branches
    var changed: List[SourceKey] = Nil
    ns.foreach { n =>
      val p = if (n < stepPicks.length) stepPicks(n) else null
      if (p != null) {
        val shows = p.decide(p.by.run(null, next.states, Evaluator.unanswered))
        val was = if (prev == null) null else t.get(n, prev.here)
        val _ = t.once(n, here)(
          if (was != null && was.shows == shows) was
          else {
            if (prev != null) changed = SourceKey.Pick(n) :: changed
            Shared.Picked(shows)
          }
        )
      }
    }
    changed
  }

  /** Every pick of the step's, for a snapshot carrying nothing. */
  private[runtime] lazy val stepNumbers: Shared.Numbers =
    Shared.Numbers.of(stepPicks.indices.filter(stepPicks(_) != null))
}
