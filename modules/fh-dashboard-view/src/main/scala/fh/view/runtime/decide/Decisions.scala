package fh.view.runtime.decide

import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.homeassistant.{EntityState, Frame, StoreState, Watched}
import fh.view.fetch.{FetchKey, FetchSnapshot}
import fh.view.model.{
  EntityRead,
  FetchTemplate,
  Fetching,
  Ix,
  NodeId,
  Ready,
  SlotAsk,
  SlotKey,
  SlotRead,
  Lit,
  SetId,
  TreeIndex,
  CallDecl
}
import scala.collection.immutable.BitSet
import scala.jdk.CollectionConverters.*

/** What a state means to one island, whoever looks: which cards read a key,
  * what is in each set and which case each pick shows, what a step works out
  * and what a viewer's screen is owed of it. No HTML: [[Choices]] is whether a
  * viewer's value is taken, and the render layer paints.
  *
  * @param around
  *   the variables of the islands around this one
  * @param generation
  *   the identity a session's decisions are held under
  */
private[runtime] final class Decisions(
    dashboard: Ready.Dashboard,
    around: Set[VarKey],
    val generation: Stamp
) {

  /** The tree's static nodes, under their ids, a choice's every case included;
    * a set's members are its own. Each is in its container
    * ([[TreeIndex.container]]).
    */
  private val walked: List[(NodeId, Ready.Node, Ix)] = {
    def walk(node: Ready.Node): List[(NodeId, Ready.Node, Ix)] =
      (node.id, node, dashboard.index.container(node.ix)) ::
        (node match {
          case c: Ready.Component =>
            c.content match
              case Ready.Content.Live(_, _: Ready.LiveFill.Set) => Nil
              case _ => c.allChildren.flatMap(walk)
        })
    walk(dashboard.card)
  }

  /** What each key makes stale in the decision cache, built from what each
    * decision reads.
    */
  private lazy val staleParts: List[(SourceKey, Shared.Dirty)] =
    members.staleByKey(vars.keyAt) ++ picks.staleByKey(vars.keyAt) ++
      gatesByKey ++ aggregates.staleByKey

  private val aggregates =
    AggregateGraph(dashboard.aggregates, vars.keys)

  private lazy val staleIndex: KeyIndex[Shared.Dirty] = KeyIndex.of(staleParts)

  // Its table is read only once the graphs are built.
  private val decided =
    Decided(
      staleIndex,
      aggregateGraph = aggregates
    )

  /** `store` as a first snapshot, carrying nothing: what a step starts from,
    * and what a reader reads before this renderer's step has published one.
    */
  def shared(store: StoreState): Shared = {
    val first = decided.at(store)
    val _ = derive(stepsOwn, Nil, null, first)
    first
  }

  // Everything the step works out.
  private lazy val stepsOwn: Shared.Dirty = Shared.Dirty(
    sets = members.stepNumbers,
    branches = picks.stepNumbers,
    gates = stepGateNumbers,
    aggregates = aggregates.all
  )

  /** The step works out what `dirty` names at `next`, before publishing it: the
    * keys of what differs from `prev`'s ([[Decided.Dense.derive]]), none where
    * that is null, since what paints from a first snapshot paints whole.
    * Aggregates first, then sets, as what reads one goes after it.
    */
  private def derive(
      dirty: Shared.Dirty,
      keys: List[SourceKey],
      prev: Shared | Null,
      next: Shared
  ): List[SourceKey] =
    // Most frames dirty nothing, and most others one kind.
    if (!dirty.nonEmpty) Nil
    else {
      val to = new Changes(next.version)
      if (dirty.aggregates.nonEmpty)
        aggregates.derive(dirty, keys, prev, next, to)
      if (dirty.sets.nonEmpty) members.derive(dirty, keys, prev, next, to)
      if (dirty.branches.nonEmpty) picks.derive(dirty.branches, prev, next, to)
      if (dirty.gates.nonEmpty) deriveGates(dirty.gates, prev, next, to)
      if (prev == null) Nil else to.logged
    }

  // The step's gates: the dashboard's reading no variable, by number.
  private lazy val stepGates: Array[Fetching.Gate | Null] = {
    val a = new Array[Fetching.Gate | Null](dashboard.gateCount)
    Ready
      .components(dashboard.card)
      .foreach(c =>
        c.slots.values.foreach(
          _.gate.foreach(g => if (Decisions.sharedGate(g)) a(g.number) = g)
        )
      )
    a
  }

  private lazy val stepGateNumbers: Shared.Numbers =
    Shared.Numbers.of(stepGates.indices.filter(stepGates(_) != null))

  private def deriveGates(
      ns: Shared.Numbers,
      prev: Shared | Null,
      next: Shared,
      to: Changes
  ): Unit = {
    val here = next.here
    val kind = here.decided.gates
    kind.derive(ns, stepGateNumbers, prev, next, to)(stepGates(_).nn.reads) {
      (n, was) =>
        val holds = gateValue(stepGates(n).nn, next, here)
        kind.settle(n, was, Shared.Gated(holds), to)
    }
  }

  /** Whether `at` is one of this renderer's snapshots. */
  def owns(at: Shared): Boolean = at.here.decided eq decided

  /** One step of a session's owner reading its decisions at `at` ([[Viewer]]).
    */
  def viewer(s: PagePart, at: Shared): Viewer =
    new Viewer(
      vars.env(s.values),
      held(s.decisions, s.log, at),
      s.own + 1,
      s.log
    )

  /** What `d` still holds at `at`, its session's own log being `own`
    * ([[Decided.held]]).
    */
  def held(d: SessionDecisions, own: SourceLog, at: Shared): SessionDecisions =
    decided.held(d, generation, own, at)

  /** A dashboard's step on one frame of the store: `frame`'s snapshot, and
    * whether anything here reads a changed key, which is when a session can be
    * owed something. Each changed key is looked up once. Each set, pick and
    * gate of the dashboard's it dirties is worked out before the snapshot is
    * published, and what changed logged in one write ([[derive]]).
    */
  def step(prev: Shared, frame: Frame): Decisions.Stepped = {
    val keys =
      if (frame.state.version == prev.version + 1) frame.keys
      else frame.state.log.since(prev.version + 1)
    val dirty = decided.dirtiedBy(keys)
    val next = decided.advance(prev, frame, dirty)
    // One write: the log takes a number's keys at once.
    next.here.logged(
      if (next.here.carried) derive(dirty, keys, prev, next)
      else derive(stepsOwn, keys, null, next)
    )
    // A key the table dirtied was read; only an idle frame asks the pull's
    // index as well.
    Decisions.Stepped(
      next,
      dirty.nonEmpty || frame.keys.exists(sourceIndex.reads)
    )
  }

  def advance(prev: Shared, frame: Frame): Shared = step(prev, frame).next

  /** Whether a set, gate or aggregate here reads `key`, so the step wants its
    * answer held.
    */
  def decidesBy(key: FetchKey): Boolean =
    staleIndex.reads(SourceKey.Fetch(key))

  /** Whether the page of `s` shows a reader of `key` at `at`, itself or through
    * what is decided by it. Where that waits on an answer not held, it counts
    * as shown: asking once too often is the cheaper mistake.
    */
  def showsReader(key: SourceKey, s: PagePart, at: Shared): Boolean = {
    val run = Shared.Run(FetchSnapshot.empty)
    val view = at.asking(run).viewing(viewer(s, at))
    val owed = owedBy(key :: decidedBy(key), picks.chosen(view), view)
    owed.reached || run.needs.nonEmpty
  }

  // The keys what `key` decides is logged under.
  private def decidedBy(key: SourceKey): List[SourceKey] =
    staleIndex.readersOrNull(key) match
      case null            => Nil
      case d: Shared.Dirty =>
        var keys: List[SourceKey] = Nil
        d.sets.foreach(n => keys = SourceKey.Set(n) :: keys)
        d.branches.foreach(n => keys = SourceKey.Pick(n) :: keys)
        d.gates.foreach(n => keys = SourceKey.Gate(n) :: keys)
        d.aggregates.foreach(n => keys = SourceKey.Aggregate(n) :: keys)
        keys

  /** What the store must compare for this dashboard to be woken. */
  lazy val watched: Watched =
    sourceIndex.watched ++ staleIndex.watched

  /** The attributes this dashboard names, by entity. */
  def attributes: Map[String, Set[String]] =
    sourceIndex.attributes |+| staleIndex.attributes

  // A key only a decision reads (a fetch slot's `valueWhile`) is still read.
  private def readsKey(k: SourceKey): Boolean =
    sourceIndex.reads(k) || staleIndex.reads(k)

  /** Whether anything on this dashboard reads one of `keys`. */
  def reads(keys: Iterable[SourceKey]): Boolean =
    keys.exists(readsKey)

  /** What `keys` owe a viewer whose values pick `open`, as `shared` decides:
    * each slot reading one whose card is on its screen, by what it moves (the
    * card's HTML, a signal, a host's nodes). Whatever kind a key is, it is
    * looked up the same way. A pick's host is then filled, a set's planned
    * against what the session shows, so one whose keys did not move costs a
    * comparison.
    */
  def owedBy(
      keys: List[SourceKey],
      open: BitSet,
      shared: Shared
  ): Decisions.Owed = {
    val owed = new Decisions.Owed
    // A key's readers often share a case, and each asking walks its chain.
    lazy val asked = scala.collection.mutable.BitSet.empty
    lazy val reached = scala.collection.mutable.BitSet.empty
    val shown: Ix => Boolean = c =>
      if (c == picks.pageRoot) true
      else if (asked.add(c.toInt)) {
        val r = picks.visibleContainer(c, open, shared)
        if (r) reached += c.toInt
        r
      } else reached(c.toInt)
    keys.foreach { k =>
      sourceIndex.readersOrNull(k) match
        case null       => ()
        case r: Readers =>
          r.all.foreach { reader =>
            reader.at match
              case Place.Tree(c, card) =>
                if (shown(c)) owed.add(card, reader.out)
              case p: Place.Member =>
                members.reach(p, shown, shared)(owed.add(_, reader.out))
              case p: Place.Members =>
                members.reach(p, shown, shared)(owed.add(_, reader.out))
          }
    }
    owed
  }

  /** The `valueWhile`s each key marks dirty: one decided over an entity, or
    * reading it, a fetch or a variable. A variable by its name alone: a gate in
    * a set member is decided at the member's node, which the build has not got,
    * so a choice drops each session gate reading that name.
    */
  private def gatesByKey: List[(SourceKey, Shared.Dirty)] = {
    val gates = Ready
      .components(dashboard.card)
      .flatMap(_.slots.values.flatMap(_.gate))
      .toList
    KeyIndex.reads(
      gates
        .flatMap(g =>
          (g.valueWhile.bound.ownFields ++ g.valueWhile.bound.valueFields)
            .map(_ -> g.number)
        )
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.toSet)
        .toMap
    )(g => Shared.Dirty(gates = Shared.Numbers.of(g))) ++
      gates.flatMap(g =>
        g.reads.toList.map(r =>
          SourceKey.Fetch(r.key) -> Shared.Dirty(gates =
            Shared.Numbers.of(List(g.number))
          )
        )
      ) ++ {
        val byName = gates
          .flatMap(g => g.variables.map(_ -> g.number))
          .groupMap(_._1)(_._2)
        vars.keys.toList.flatMap(k =>
          byName
            .get(k.name)
            .map(keys =>
              SourceKey.Var(k) -> Shared.Dirty(gates = Shared.Numbers.of(keys))
            )
        )
      }
  }

  /** Built once, from what each slot reads: the tree's cards, the members', and
    * each host's nodes slot.
    */
  lazy val sourceIndex: SourceIndex = SourceIndex.of(
    treeReaders(SlotReads.of) ++
      members.readersByKey(vars.keyAt, dashboard.fetchKey) ++
      picks.readersByPick(hostPlaces) ++ varHosts
  )

  /** Where the host of a set or a pick sits, once per clause it can be in. */
  private def hostPlaces(gid: NodeId): List[Place] =
    members.hostPlace(gid) match
      case Some(p) => List(p)
      case None    =>
        val host = picks.hostOf(gid)
        allIndexed.get(host) match
          case Some(n) =>
            List(Place.Tree(dashboard.index.container(n.ix), host))
          case None =>
            val clause = dashboard.picks.get(gid).flatMap(_.clause)
            members.placesOf(host).filter(p => clause.forall(_ == p.clause))

  // A pick computing over a variable, and a set, is reached by its own keys
  // instead, logged only when it changes.
  private def varHosts: List[(SourceKey, Readers)] =
    vars.hostsByVariable
      .filterNot((_, gid) =>
        picks.viewerPicks(gid) || members.setContainer(gid).isDefined
      )
      .flatMap((key, gid) =>
        hostPlaces(gid)
          .map(p => SourceKey.Var(key) -> Readers.one(p, Out.Nodes(gid)))
      )

  private val allIndexed: Map[NodeId, Ready.Node] =
    walked.map((id, n, _) => id -> n).toMap

  /** Each container's static nodes, in id order: the root's or a case's own,
    * not those of the containers inside it.
    */
  private val containerNodes: Map[Ix, List[NodeId]] =
    walked.groupMap(_._3)(_._1).view.mapValues(_.sorted).toMap

  private def treeReaders(
      slotReads: (
          Ready.Component,
          String => Option[VarKey],
          FetchTemplate => fh.view.fetch.FetchKey
      ) => List[(SourceKey, Out)]
  ): List[(SourceKey, Readers)] =
    walked.flatMap { case (id, c: Ready.Component, container) =>
      slotReads(c, vars.keyAt(id, _), dashboard.fetchKey(id, _))
        .map((k, out) => k -> Readers.one(Place.Tree(container, id), out))
    }

  /** Lazy: the member graph and the pick graph are built below. */
  lazy val vars: VarGraph =
    new VarGraph(
      // A group inside a member's clause has an id of its own, and sees its
      // host's scope.
      scopes = {
        val byNode = dashboard.varScopes.filter(_._2.nonEmpty)
        byNode ++ (picks.varPicks ++ picks.viewerPicks).flatMap(gid =>
          byNode.get(picks.hostOf(gid)).map(gid -> _)
        )
      },
      around = around,
      panelsSelected = picks.varPicks.toList
        .flatMap(gid => picks.varSelecting(gid).map(gid -> _))
        .toMap,
      viewerReads = picks.viewerPicks
        .map(gid => gid -> picks.viewerVariables(gid).toSet)
        .toMap ++ members.viewerSets,
      sourceIndex,
      gateIndex
    )

  // Kept: `VarGraph` takes it by name and every variable write asks it.
  private lazy val gateIndex: SourceIndex =
    SourceIndex.of(
      treeReaders(SlotReads.viaGate) ++
        members.readersByKey(
          vars.keyAt,
          dashboard.fetchKey,
          SlotReads.viaGate
        )
    )

  /** An ask at `node`: its [[FetchTemplate.by]] over `states` and the node's
    * variables, none where that decides nothing.
    */
  def readOf(
      ask: SlotAsk,
      states: Map[String, EntityState],
      vars: Map[String, String],
      node: NodeId
  ): Option[SlotRead] = ask.fetch.closed match
    case Some(request) => Some(SlotRead(request, ask.stage))
    case None          =>
      ask.resolve(
        dashboard.answer(states, Evaluator.Lookup.of(vars)),
        dashboard.fetchKey(node, ask.fetch)
      )

  /** `walk` until it reaches no decision whose fetches are unanswered: each
    * round answers what the last one found it needs, in one batch, and the
    * decisions made are kept, so the next walk only reads them. A walk reads
    * each [[Shared]] it is given through [[Shared.asking]] its run.
    */
  def decide[A](answer: Set[SlotRead] => IO[FetchSnapshot])(
      walk: Shared.Run => A
  ): IO[A] = {
    def round(have: FetchSnapshot): IO[A] =
      IO {
        val run = Shared.Run(have)
        val a = walk(run)
        if (run.needs.isEmpty) run.close()
        a -> run.needs
      }.flatMap { (a, needs) =>
        if (needs.isEmpty) IO.pure(a)
        else
          answer(needs).flatMap { more =>
            val next = have ++ more
            // Or the next round asks again, for ever.
            if (needs.forall(next.has)) round(next)
            else
              IO.raiseError(
                fh.view.FHError
                  .internal("a decision's fetches came back unanswered")
              )
          }
      }
    round(FetchSnapshot.empty)
  }

  /** `id` as it stands now: a set member is its current clause. */
  def componentAt(id: NodeId, shared: Shared): Option[Ready.Component] =
    nodeAt(id, shared).collect { case c: Ready.Component => c }

  /** A target has its own rendering ([[ownRenderingOf]]), so its descendants
    * are not asked, except a member's: a member is placed whole.
    */
  def readsForPull(
      targets: List[NodeId],
      hosts: List[NodeId],
      shared: Shared,
      env: VarEnv
  ): List[SlotRead] =
    ask(
      targets.flatMap(presentAt(_, shared)) ++
        hosts.flatMap { gid =>
          members.setContainer(gid) match {
            case Some(setId) => setAsks(setId, shared)
            case None        =>
              pickedCase(gid, shared)
                .flatMap(picks.cases(gid).lift)
                .toList
                .flatMap(caseAsks(_, shared))
          }
        },
      shared,
      env
    )

  /** Every ask whose slot has a value now, at this viewer's values. */
  private def ask(
      asks: List[(NodeId, Fetching)],
      shared: Shared,
      env: VarEnv
  ): List[SlotRead] =
    asks.flatMap { (id, f) =>
      if (f.gate.forall(g => gateHolds(g, id, shared)))
        f.asks.flatMap(
          readOf(_, shared.states, env.getOrElse(id, Map.empty), id)
        )
      else Nil
    }.distinct

  /** Whether the `valueWhile` of the slot at `at` holds, decided once in its
    * scope (the session's, reading a variable) by the pre-read, the render key
    * and the paint alike; only a real `true` holds.
    */
  def gateHolds(
      g: Fetching.Gate,
      at: NodeId,
      shared: Shared
  ): Boolean = gated(g, at, shared).holds

  /** The `valueWhile` `g` at the slot's node `at`, as its owner keeps it. */
  def gated(
      g: Fetching.Gate,
      at: NodeId,
      shared: Shared
  ): Shared.Gated =
    shared.gate(
      g.number,
      at,
      if (Decisions.sharedGate(g)) Scope.Shared else Scope.Session(at),
      g.reads
    )(gateValue(g, shared, _))

  /** One that bypasses an unavailable entity has its state's text, which holds
    * nothing.
    */
  private def gateValue(
      g: Fetching.Gate,
      shared: Shared,
      f: Shared.Fetched
  ): Boolean = {
    val decides = g.valueWhile
    val st: EntityState | Null =
      g.entity.fold(null)(shared.states.getOrElse(_, null))
    if (decides.bypassUnavailable && st != null && st.unavailable) false
    else
      decides.run(st, shared.states, f) match
        case b: Boolean => b
        case _          => decides.default.contains(Lit.Bool(true))
  }

  /** A session's owner at a pull, before reading its keys: each set of its own
    * that its logs dirtied and its screen shows is worked out again, then each
    * such aggregate and gate at every card on its screen reading its key, so
    * one that changed, or that it never held (a page's walk keeps its own), is
    * logged ([[Viewer.logged]]). One hidden waits for its reveal, a fill
    * (architecture §0a, 3). Its picks, all over variables, are worked out by
    * [[PickGraph.chosen]].
    */
  def deriveSession(
      viewer: Viewer,
      open: BitSet,
      shared: Shared
  ): Unit = {
    viewer.dirty.sets.foreach(
      members.deriveShown(_, picks.visibleContainer(_, open, shared), shared)
    )
    var read: List[SourceKey] = Nil
    viewer.dirty.aggregates.foreach(n =>
      if (aggregates.session(n) != null) read = SourceKey.Aggregate(n) :: read
    )
    if (read.nonEmpty)
      owedBy(read, open, shared).cards.keySet.asScala.foreach { card =>
        val in = shared.lookup(card)
        componentAt(card, shared).foreach(
          _.slots.values.foreach(
            _.moved.foreach {
              case Left(n) if viewer.dirty.aggregates.contains(n) =>
                val _ = in.aggregate(n)
              case _ => ()
            }
          )
        )
      }
    val dirty = viewer.dirty.gates
    if (dirty.nonEmpty) {
      var keys: List[SourceKey] = Nil
      dirty.foreach(n => keys = SourceKey.Gate(n) :: keys)
      owedBy(keys, open, shared).cards.keySet.asScala.foreach(card =>
        componentAt(card, shared).foreach(
          _.slots.values.foreach(
            _.gate.foreach(g =>
              if (dirty.contains(g.number) && !Decisions.sharedGate(g)) {
                val _ = gated(g, card, shared)
              }
            )
          )
        )
      )
    }
  }

  /** What renders at `id` now: a static node's own, a member's whole subtree in
    * its current clause, a node below one in that clause, and nothing for a
    * member that is not present.
    */
  private def presentAt(
      id: NodeId,
      shared: Shared
  ): List[(NodeId, Fetching)] =
    allIndexed.get(id) match {
      case Some(c: Ready.Component) => c.fetching.map(id -> _)
      case None                     =>
        members.nodeAt(id, shared) match {
          case Some((m, _)) if m.id == id => memberAsks(m, shared)
          case Some((_, c))               => c.fetching.map(id -> _)
          case None                       => Nil
        }
    }

  /** A present member's nodes', and its nested sets' present members'. */
  private def memberAsks(
      m: Member,
      shared: Shared
  ): List[(NodeId, Fetching)] =
    m.fetching ++ members.setsIn(m).flatMap(setAsks(_, shared))

  private def setAsks(
      gid: SetId,
      shared: Shared
  ): List[(NodeId, Fetching)] =
    members.membersOf(gid, shared).toList.flatMap(memberAsks(_, shared))

  /** Everything a member's subtree can ask, every clause's: the bound a
    * variable is held to, not what a render reads.
    */
  private lazy val everyClauseAsks: Map[NodeId, List[SlotAsk]] =
    members.memberIds.toList.flatMap { m =>
      val asks =
        members.clauseNodesOf(m).flatMap(Decisions.subtreeAsks).distinct
      Option.when(asks.nonEmpty)(m -> asks)
    }.toMap

  /** Test seam: the press of every call a node outside a set places, for a test
    * to post one the page has not opened.
    */
  def presses(slug: String): List[(CallDecl, String)] =
    allIndexed.toList.sortBy(_._1).flatMap { case (id, c: Ready.Component) =>
      c.calls.values.toList.map(p =>
        dashboard.calls(p.id).decl -> s"sse/call/$slug/${p.id}?node=$id"
      )
    }

  /** Every read a node can make, whatever its `valueWhile`s decide, over no
    * state.
    */
  def readsAt(id: NodeId, env: VarEnv): List[SlotRead] =
    fetchesForNode(id).flatMap(
      readOf(_, Map.empty, env.getOrElse(id, Map.empty), id)
    )

  /** A node of the static tree, or a member or a node below one as the member's
    * current clause has it.
    */
  def nodeAt(id: NodeId, shared: Shared): Option[Ready.Node] =
    allIndexed.get(id).orElse(members.nodeAt(id, shared).map(_._2))

  /** The dashboard's tree. */
  def index: TreeIndex = dashboard.index

  /** Every node spelled any of `ids`: a static node has one. */
  def ixsOf(ids: Iterable[NodeId]): Set[Ix] =
    ids.iterator.flatMap(dashboard.index.ixsOf).toSet

  /** Presence and order in every candidate set. Exposed rather than exported,
    * so a call site says `renderer.members.…` and never reads as though the
    * renderer decided membership.
    */
  val members: MemberGraph = new MemberGraph(
    allIndexed.collect(Function.unlift { case (id, c: Ready.Component) =>
      c.content match
        case Ready.Content.Live(_, Ready.LiveFill.Set(s)) => Some(id -> s)
        case _                                            => None
    }),
    dashboard.index
  )

  /** Selection and visibility, exposed on the same terms as [[members]]. */
  val picks: PickGraph =
    new PickGraph(
      dashboard.index,
      dashboard.picks,
      members
    )

  /** Empty for a candidate set (its members have ids of their own). */
  def entitiesForNode(
      id: NodeId,
      shared: Shared
  ): List[String] =
    nodeAt(id, shared) match {
      case Some(c: Ready.Component) => c.liveEntities
      case _                        => Nil
    }

  /** A member's are its whole subtree's ([[everyClauseAsks]]); a node below one
    * asks its own in every clause.
    */
  def fetchesForNode(id: NodeId): List[SlotAsk] =
    allIndexed.get(id) match {
      case Some(c: Ready.Component) =>
        c.fetches
      case _ =>
        everyClauseAsks.getOrElse(id, belowMemberAsks.getOrElse(id, Nil))
    }

  // Built once: a variable's bound asks it of every reader.
  private lazy val belowMemberAsks: Map[NodeId, List[SlotAsk]] =
    members.memberIdsBelow.flatMap { id =>
      val asks = members.clauseNodesAt(id).flatMap(_.fetches).distinct
      Option.when(asks.nonEmpty)(id -> asks)
    }.toMap

  /** What a container's own static nodes ask, and its sets' present members: a
    * nested container's are asked as it is shown.
    */
  private def asksOfContainer(
      container: Ix,
      shared: Shared
  ): List[(NodeId, Fetching)] =
    val ids = containerNodeIds(container)
    ids.flatMap(id =>
      allIndexed.get(id).toList.flatMap { case c: Ready.Component =>
        c.fetching.map(id -> _)
      }
    ) ++ ids.flatMap(
      members.setContainer(_).toList.flatMap(setAsks(_, shared))
    )

  /** A case's asks, the cases shown inside it included. */
  private def caseAsks(
      caseId: String,
      shared: Shared
  ): List[(NodeId, Fetching)] =
    picks
      .shownWithin(caseId, shared)
      .toList
      .flatMap(i => asksOfContainer(Ix(i), shared))

  /** The body and every case shown in it. An unselected tab is fetched when
    * switched to.
    */
  def fetchesForPage(shared: Shared, env: VarEnv): List[SlotRead] =
    ask(
      containersShown(shared).flatMap(asksOfContainer(_, shared)),
      shared,
      env
    )

  def containersShown(shared: Shared): List[Ix] =
    picks.pageRoot :: picks
      .shownCases(picks.chosen(shared), shared)
      .toList
      .map(Ix(_))

  /** The resume's second candidate set: nothing may have recorded a shown case
    * while nobody viewed it, so only re-rendering can tell.
    */
  def containerNodeIds(container: Ix): List[NodeId] =
    containerNodes.getOrElse(container, Nil)

  /** The index of the case `gid`'s pick shows, rendered lazily when the
    * template reaches the slot's hole. `None` for a node owning no pick, or one
    * showing nothing: the hole renders empty.
    */
  def pickedCase(gid: NodeId, shared: Shared): Option[Int] =
    if (picks.cases(gid).isEmpty) None
    else picks.decide(gid, shared)
}

private[runtime] object Decisions {

  /** Whether `g` is the dashboard's, the step's to work out: one reading a
    * variable is each session's (ADR 0034).
    */
  def sharedGate(g: Fetching.Gate): Boolean = g.variables.isEmpty

  /** A dashboard's step ([[Decisions.step]]): the next version's decisions, and
    * whether the frame changed a key anything here reads.
    */
  final case class Stepped(next: Shared, read: Boolean)

  /** What a pull's keys reach on one screen ([[Decisions.owedBy]]): per card,
    * in the order first reached, whether a slot in its HTML read one and which
    * signal slots did; and the hosts whose nodes slot read one. Mutable, as the
    * pull is per key and per reader.
    */
  final class Owed {
    val cards =
      new java.util.LinkedHashMap[NodeId, Owed.Card]()
    val hosts = scala.collection.mutable.LinkedHashSet.empty[NodeId]
    // Each set's logged members, by host.
    var members = Map.empty[NodeId, List[Int]]

    def reached: Boolean =
      !cards.isEmpty || hosts.nonEmpty || members.nonEmpty

    def add(card: NodeId, out: Out): Unit = out match
      case Out.Nodes(gid)     => hosts += gid
      case Out.Member(gid, n) =>
        members = members.updated(gid, n :: members.getOrElse(gid, Nil))
      case Out.Html      => at(card).html = true
      case Out.Signal(s) =>
        val c = at(card)
        if (!c.signals.contains(s)) c.signals = s :: c.signals

    private def at(card: NodeId): Owed.Card = {
      val c = cards.get(card)
      if (c != null) c
      else {
        val n = new Owed.Card
        cards.put(card, n)
        n
      }
    }
  }

  object Owed {
    final class Card {
      var html: Boolean = false
      var signals: List[SlotKey] = Nil
    }
  }

  /** A subtree's asks, which stop at a nested set: its members ask their own.
    */
  def subtreeAsks(node: Ready.Node): List[SlotAsk] =
    node match {
      case c: Ready.Component =>
        c.fetches ++ c.allChildren.flatMap(subtreeAsks)
    }
}
