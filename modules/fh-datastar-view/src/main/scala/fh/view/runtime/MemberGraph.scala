package fh.view.runtime

import fh.view.fetch.FetchKey
import fh.view.model.{
  EntityRead,
  FetchTemplate,
  Fetching,
  IdKind,
  LayoutNode,
  MemberId,
  NodeId,
  Ready,
  SetId,
  Ix,
  SlotRead,
  TreeIndex,
  ValueExpr
}

/** A candidate set member materialised as an ordinary node. Its node is
  * state-derived (which clause matched), so it is replaced when the entity
  * crosses a clause boundary ([[MemberGraph.keepWarm]], or its first reader).
  */
private[runtime] object Member {

  /** The whole subtree's entities, the set membership index's edges. A nested
    * set's members patch themselves, so its root has none of theirs: descending
    * would wake the whole tile on any bulb inside it.
    */
  def fieldsOf(node: Ready.Node): List[EntityRead] = node match {
    case c: Ready.Component =>
      (c.liveFields ++ c.allChildren.flatMap(fieldsOf)).distinct
  }

  def entitiesOf(node: Ready.Node): List[String] =
    fieldsOf(node).map(_._1).distinct

  /** A member's components, each with its parent. Not a nested set's root, nor
    * its members, which are its own.
    */
  def subtree(
      node: Ready.Component
  ): List[(NodeId, Ready.Component, Option[NodeId])] = {
    def walk(
        n: Ready.Component,
        parent: Option[NodeId]
    ): List[(NodeId, Ready.Component, Option[NodeId])] =
      (n.id, n, parent) :: n.allChildren.flatMap { case k: Ready.Component =>
        k.content match
          case Ready.Content.Live(_, _: Ready.LiveFill.Set) => Nil
          case _ => walk(k, Some(n.id))
      }
    walk(node, None)
  }
}

private[runtime] case class Member(
    gid: SetId,
    entity: String,
    id: MemberId,
    node: Ready.Component,
    // Part of a nested set's id, so two clauses holding sets cannot share one.
    clause: Int
) {

  /** Its own node and every component below it, by id. */
  lazy val nodes: Map[NodeId, Ready.Component] =
    Member.subtree(node).map((at, n, _) => at -> n).toMap

  /** Its subtree in [[Member.subtree]]'s order: where [[Place.Members]] points.
    */
  lazy val ordered: IArray[Ready.Component] =
    IArray.from(Member.subtree(node).map(_._2))

  /** What its nodes read, each under its own id, in id order. */
  lazy val fetching: List[(NodeId, Fetching)] =
    nodes.toList.sortBy(_._1).flatMap((at, n) => n.fetching.map(at -> _))
}

/** Cached with its entity projection, so a frame that only ticks members costs
  * the frame, not the set.
  */
private[runtime] final case class GroupMembers(
    members: Vector[Member],
    entities: List[String],
    presence: Presence
) {

  /** Each member's root in its clause: what the host shows, one array per
    * decision however many sessions plan against it.
    */
  lazy val keys: IArray[Ix] = IArray.from(members.iterator.map(_.node.ix))
}

private object GroupMembers {
  val empty: GroupMembers = of(Vector.empty)

  def of(members: Vector[Member]): GroupMembers =
    arranged(members, Presence(members))

  def arranged(members: Vector[Member], presence: Presence): GroupMembers =
    GroupMembers(members, members.toList.map(_.entity), presence)
}

/** Who is present, in no particular order: all [[byCandidate]] reads, so a
  * decision that only reorders keeps its predecessor's.
  */
private[runtime] final class Presence(val members: Vector[Member]) {

  /** candidate -> its member, built once per presence: what a one-candidate
    * entry of the index looks up. Scanning the members per change instead cost
    * a set's frame 134 µs against 17 (`RenderBench.publishSet`).
    */
  lazy val byCandidate: java.util.HashMap[String, Member] = {
    val m = java.util.HashMap[String, Member]()
    members.foreach(x => m.put(x.entity, x))
    m
  }

  /** The same members, by reference: `memberOf` hands out each clause's one
    * [[Member]], and a structural `==` would walk their nodes.
    */
  def same(others: Vector[Member]): Boolean =
    members.corresponds(others)(_ eq _)
}

/** Who is in every candidate set, and in what order: the graph decides presence
  * and order, the renderer paints (ADR 0003). Presence is a function of a
  * version, kept in its [[Shared]], which the dashboard step and every render
  * read; a set whose guards or order read a variable is a session's decision,
  * so what is below it is on the page only as a viewer's [[Shared]] has it.
  *
  * @param setNodes
  *   the statically indexed sets; nested ones are discovered from these.
  * @param index
  *   where each set's host sits: its container is who a patch may reach.
  */
private[runtime] final class MemberGraph(
    setNodes: Map[NodeId, Ready.SetFill],
    index: TreeIndex
) {

  private case class MemberSource(s: Ready.SetFill) {

    private val position: Map[String, Int] = s.candidates.zipWithIndex.toMap

    /** What its guards and order read: the set's decision and each member's.
      */
    val reads: Set[SlotRead] =
      s.members.values.flatMap(_.guard).flatMap(_.reads).toSet
        ++ s.order.fold(Set.empty[SlotRead])(_.reads)

    /** The node variables its guards and order read: none, and it is the
      * dashboard's decision.
      */
    val variables: List[String] =
      (s.members.toList.sortBy(_._1).flatMap(_._2.guard).flatMap(_.variables)
        ++ s.order.toList.flatMap(_.variables)).distinct

    /** Each candidate's reads: what its guard reads of it and of what it names,
      * and what the order's terms read of it (their other reads are
      * [[orderFields]]). An area or a floor has no state: only what its guard
      * names moves it.
      */
    private val movedByRead: List[(EntityRead, String)] =
      s.candidates.flatMap { cid =>
        val guard = s.members.get(cid).flatMap(_.guard)
        val reads =
          if (s.of != IdKind.Entity) guard.toList.flatMap(_.fields).distinct
          else
            ValueExpr.candidateReads(
              cid,
              guard.toList.flatMap(_.readsFor(cid)) ++
                s.order.toList.flatMap(_.readsFor(cid)).filter(_._1 == cid)
            )
        reads.map(_ -> cid)
      }

    /** What the set's host and its decision read of each candidate. */
    val movedReads: Map[EntityRead, List[String]] =
      movedByRead.groupMap(_._1)(_._2)

    val movedBy: Map[String, List[String]] =
      movedByRead
        .map((read, cid) => read._1 -> cid)
        .distinct
        .groupMap(_._1)(_._2)

    val candidates: Vector[String] = s.candidates.toVector

    /** What dirties the ordering as a whole, beyond each member's own. */
    val orderFields: List[EntityRead] = s.order.toList.flatMap(_.fields)

    def setId(at: NodeId): SetId = SetId.of(at, s)

    def ordinal(entityId: String): (Int, String) =
      (position.getOrElse(entityId, Int.MaxValue), entityId)

    def stable: Boolean = s.order.isEmpty && s.limit.isEmpty

    /** Over present members only: a hidden member's key moving emits nothing. A
      * cut member is absent, like one whose clauses did not match.
      */
    def arrange(
        members: Vector[Member],
        states: Map[String, EntityState],
        fetched: Shared.Fetched
    ): Vector[Member] = {
      val ordered = s.order match
        case None       => members
        case Some(keys) =>
          // Stable over candidate order: the tiebreak that stops ties
          // reshuffling on every tick.
          members
            .map(m => m -> keys.of(m.entity, states, fetched))
            .sortWith((a, b) => keys.compare(a._2, b._2) < 0)
            .map(_._1)
      s.limit.fold(ordered)(ordered.take)
    }

  }

  /** `owner`: the member a nested set hangs off. `root`: its host's container,
    * which its patches may reach only while shown.
    *
    * Not a case class: a frame dedups these, and structural hashing walks the
    * whole `SetFill` (`publishSet` 11 µs -> 1.4 ms).
    */
  private final class Source(
      val at: NodeId,
      val src: MemberSource,
      val owner: Option[NodeId],
      val root: Ix,
      // Its decision's number among the sets ([[Decided.Sizes]]).
      val number: Int,
      // The owner's clause it is inside; 0 for a set no member owns.
      val clause: Int = 0
  ) {
    val gid: SetId = src.setId(at)

    /** A session's when its guards or order read a variable. */
    val scope: Scope =
      if (src.variables.isEmpty) Scope.Shared else Scope.Session(at)

    /** Every member each candidate can be, one per case, built once: a snapshot
      * only picks which.
      */
    private val cases: Map[String, (Ready.MemberChoice, Vector[Member])] =
      src.s.members.map { case (e, m) =>
        e -> (m -> m.nodes.zipWithIndex.map { (node, i) =>
          member(this, e, node, i)
        })
      }

    /** The id `entityId`'s member has in every clause. */
    def idOf(entityId: String): MemberId = cases(entityId)._2.head.id

    /** Every member `entityId` can be, one per case. */
    def clauseMembers(entityId: String): List[Member] =
      cases.get(entityId).toList.flatMap(_._2)

    /** An entity HA does not know is no member, as in `.present()`. */
    def memberOf(
        entityId: String,
        states: Map[String, EntityState],
        fetched: Shared.Fetched
    ): Option[Member] = {
      val subject = states.getOrElse(entityId, null)
      if (subject == null && src.s.of == IdKind.Entity) None
      else
        cases.get(entityId).flatMap { (m, members) =>
          val picked =
            m.guard.fold(0)(g => m.pick(g.run(subject, states, fetched)))
          Option.when(picked >= 0)(members(picked))
        }
    }

    /** `was`'s presence kept when the same members are present: a limit cuts by
      * order, so there it is the arranged members'.
      */
    def materialise(
        states: Map[String, EntityState],
        fetched: Shared.Fetched,
        was: GroupMembers = GroupMembers.empty
    ): GroupMembers = {
      val present = src.candidates.flatMap(memberOf(_, states, fetched))
      val members = src.arrange(present, states, fetched)
      if (src.s.limit.nonEmpty) GroupMembers.of(members)
      else
        GroupMembers.arranged(
          members,
          if (was.presence.same(present)) was.presence else Presence(present)
        )
    }
  }

  /** Its node's: from the candidate, never the position, since a positional id
    * would rename every node after an arrival ([[LayoutNode.memberSegment]]).
    */
  def memberIdOf(setId: SetId, entityId: String): MemberId =
    sources(setId).idOf(entityId)

  // Runs while the graph is built, so it reads the source, not the maps.
  private def member(
      s: Source,
      entityId: String,
      node: Ready.Component,
      clause: Int
  ): Member = {
    val key = entityId
    Member(s.gid, key, MemberId.of(node.id), node, clause)
  }

  /** Every set, nested ones ("a tile per room") included with the member they
    * hang off. Enumerable up front because candidates are static, which makes
    * an inner set an ordinary container whose members patch themselves.
    */
  private val sourcesWithOwner: List[Source] = {
    var numbered = 0
    def next(): Int = { numbered += 1; numbered - 1 }
    def nested(outer: Source): List[Source] =
      for {
        candidate <- outer.src.s.candidates
        (node, ci) <- outer.src.s.members
          .get(candidate)
          .toList
          .flatMap(_.nodes.zipWithIndex)
        found <- setsIn(MemberId.of(node.id), ci, node)
      } yield found

    def setsIn(
        member: MemberId,
        clauseIdx: Int,
        node: Ready.Node
    ): List[Source] = node match {
      case c: Ready.Component =>
        c.content match {
          case Ready.Content.Live(_, Ready.LiveFill.Set(inner)) =>
            val found = Source(
              c.id,
              MemberSource(inner),
              Some(NodeId.derived(member)),
              index.container(c.ix),
              next(),
              clauseIdx
            )
            found :: nested(found)
          case Ready.Content.Live(_, Ready.LiveFill.Pick(cases, _, _, _, _)) =>
            cases.flatMap(setsIn(member, clauseIdx, _))
          case Ready.Content.Fixed(r) =>
            LayoutNode.steps(r).flatMap((_, k) => setsIn(member, clauseIdx, k))
        }
    }

    // A static host is one node.
    val roots = setNodes.toList.map { case (id, s) =>
      Source(
        id,
        MemberSource(s),
        None,
        index.container(index.ixsOf(id).head),
        next()
      )
    }
    roots ++ roots.flatMap(nested)
  }

  // Keyed by the id the set is found at, which is also its `SetId`.
  private val sources: Map[NodeId, Source] =
    sourcesWithOwner.map(s => s.at -> s).toMap

  private val byNumber: Array[Source] =
    sourcesWithOwner.sortBy(_.number).toArray

  def setCount: Int = byNumber.length

  /** Set `gid`'s decision's number. Only a test asks: the walk reaches a set
    * through its [[Source]], which carries it.
    */
  private[runtime] def setNumber(gid: SetId): Int = sources(gid).number

  private val setsByClause: Map[(NodeId, Int), List[SetId]] =
    sourcesWithOwner
      .flatMap(s => s.owner.map(o => (o, s.clause) -> s.gid))
      .groupMap(_._1)(_._2)

  /** The sets directly inside a member, in the clause it is in. */
  def setsIn(m: Member): List[SetId] =
    setsByClause.getOrElse((m.id, m.clause), Nil)

  /** id below a member -> the member. Each member indexes its own subtree
    * ([[Member.nodes]]); this only says whose an id is.
    */
  private lazy val ownerBelow: Map[NodeId, NodeId] =
    memberSlot.toList.flatMap { case (mid, (s, e, _)) =>
      s.clauseMembers(e).flatMap(_.nodes.keys).filterNot(_ == mid).map(_ -> mid)
    }.toMap

  /** The member a node belongs to: itself for a member, its member for a node
    * below one.
    */
  def memberOwning(id: NodeId): Option[NodeId] =
    if (memberSlot.contains(id)) Some(id) else ownerBelow.get(id)

  /** A member or a node below one, as its member's current clause has it. */
  def nodeAt(
      id: NodeId,
      shared: Shared
  ): Option[(Member, Ready.Component)] =
    memberOwning(id)
      .flatMap(memberAt(_, shared))
      .flatMap(m => m.nodes.get(id).map(m -> _))

  /** Every id below a member, every clause's. */
  def memberIdsBelow: Iterable[NodeId] = ownerBelow.keys

  /** What `id` can be in each clause, presence aside: a node's static reads. */
  def clauseNodesAt(id: NodeId): List[Ready.Component] =
    memberOwning(id).flatMap(memberSlot.get).toList.flatMap { (s, e, _) =>
      s.clauseMembers(e).flatMap(_.nodes.get(id))
    }

  /** entity -> every set's candidates it can decide, so a frame visits only the
    * sets it touched.
    */
  private val movedBy: Map[String, List[(Source, String)]] =
    sourcesWithOwner
      .flatMap(s =>
        s.src.movedBy.toList.flatMap { case (e, cids) => cids.map(e -> (s, _)) }
      )
      .groupMap(_._1)(_._2)

  /** The sets each read moves: a candidate, a name a guard reads, a name an
    * order term reads.
    */
  private lazy val dirtiesSets: Map[EntityRead, List[Int]] =
    sourcesWithOwner
      .flatMap(s => (s.src.movedReads.keys ++ s.src.orderFields).map(_ -> s))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.distinct.map(_.number))
      .toMap

  /** Where a set's host card sits: in the tree, or in the member it hangs off.
    */
  def hostPlace(id: NodeId): Option[Place] =
    sources
      .get(id)
      .map(s =>
        s.owner.flatMap(memberSlot.get) match
          case Some((outer, cid, _)) =>
            Place.Member(outer.gid, s.clause, cid, s.at)
          case None => Place.Tree(s.root, s.at)
      )

  /** Where `id` sits in each clause of the member it is below, if any. */
  def placesOf(id: NodeId): List[Place.Member] =
    memberOwning(id).flatMap(memberSlot.get).toList.flatMap { (s, cid, _) =>
      s.clauseMembers(cid).collect {
        case m if m.nodes.contains(id) => Place.Member(s.gid, m.clause, cid, id)
      }
    }

  /** What each key reaches through the sets, for the [[SourceIndex]]: each
    * member card's slots (one entry for every member where each candidate's
    * card at the same place reads the key alike, one per candidate otherwise),
    * and each set's nodes slot on its host. `varKey` and `fetchKey` resolve a
    * variable and a fetch a node reads.
    */
  private[runtime] def readersByKey(
      varKey: (NodeId, String) => Option[VarKey],
      fetchKey: (NodeId, FetchTemplate) => FetchKey,
      slotReads: (
          Ready.Component,
          String => Option[VarKey],
          FetchTemplate => FetchKey
      ) => List[(SourceKey, Out)] = SlotReads.of
  ): List[(SourceKey, Readers)] = {
    val slots = sourcesWithOwner.flatMap { s =>
      val read = for {
        cid <- s.src.candidates.toList
        m <- s.clauseMembers(cid)
        (n, at) <- m.ordered.toList.zipWithIndex
        (key, out) <- slotReads(n, varKey(n.id, _), fetchKey(n.id, _))
      } yield (m.clause, at, key, out) -> (cid, n.id)
      val all = s.src.candidates.size
      read.groupMap(_._1)(_._2).toList.flatMap { case ((k, at, key, out), cs) =>
        // A variable is one declarer's: its readers are named one by one.
        val everyMember = key match
          case _: SourceKey.Var => false
          case _                => cs.size == all
        if (everyMember)
          List(key -> Readers.one(Place.Members(s.gid, k, at), out))
        else
          cs.map((cid, card) =>
            key -> Readers.one(Place.Member(s.gid, k, cid, card), out)
          )
      }
    }
    val hosts = sourcesWithOwner.flatMap { s =>
      val reads =
        (s.src.movedReads.keys ++ s.src.orderFields).toList.distinct
          .map(SourceKey.of) ++ fetchKeys(s)
      hostPlace(s.gid).toList.flatMap(p =>
        reads.map(_ -> Readers.one(p, Out.Nodes(s.gid)))
      )
    }
    slots ++ hosts
  }

  private def fetchKeys(s: Source): List[SourceKey] =
    s.src.reads.toList.map(r => SourceKey.Fetch(r.key)).distinct

  /** What each entity makes stale in the decision cache: the sets it moves, and
    * its own candidates' member decisions, under a `limit` every member's,
    * since one arrival can cut another.
    */
  private[runtime] def staleByKey(
      keyAt: (NodeId, String) => Option[VarKey]
  ): List[(SourceKey, Shared.Dirty)] = {
    def all(s: Source): List[Int] =
      s.src.candidates.toList.map(e => memberSlot(s.idOf(e))._3)
    val dirtiesMembers: Map[EntityRead, Set[Int]] =
      sourcesWithOwner
        .flatMap { s =>
          val limited = s.src.s.limit.isDefined
          s.src.movedReads.toList.flatMap { (e, cids) =>
            (if (limited) all(s)
             else cids.map(c => memberSlot(s.idOf(c))._3))
              .map(e -> _)
          } ++ (if (limited)
                  s.src.orderFields.flatMap(e => all(s).map(e -> _))
                else Nil)
        }
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.toSet)
        .toMap
    // A fetch a set reads can move any of its members.
    val byFetch = sourcesWithOwner.flatMap(s =>
      fetchKeys(s).map(
        _ -> Shared.Dirty(
          sets = Shared.Numbers.of(List(s.number)),
          members = Shared.Numbers.of(all(s))
        )
      )
    )
    val byVariable = sourcesWithOwner.flatMap(s =>
      s.src.variables
        .flatMap(keyAt(s.at, _))
        .distinct
        .map(k =>
          SourceKey.Var(k) -> Shared
            .Dirty(sets = Shared.Numbers.of(List(s.number)))
        )
    )
    KeyIndex.reads(dirtiesSets)(g =>
      Shared.Dirty(sets = Shared.Numbers.of(g))
    ) ++
      KeyIndex.reads(dirtiesMembers)(m =>
        Shared.Dirty(members = Shared.Numbers.of(m))
      ) ++
      byFetch ++ byVariable
  }

  /** The cards `p` names that are on the page under a root `within` holds, as
    * `shared` has the set: a member present in the clause, a nested set's only
    * while its owner is present in the clause holding it, and a card in a case
    * below the member only while `within` holds that case.
    */
  def reach(
      p: Place.Member | Place.Members,
      within: Ix => Boolean,
      shared: Shared
  )(found: NodeId => Unit): Unit = {
    val (set, clause) = p match
      case Place.Member(g, k, _, _) => (g, k)
      case Place.Members(g, k, _)   => (g, k)
    val s = sources.getOrElse(set, null)
    if (s != null && within(s.root) && ownerPresent(s, shared)) {
      // Outside any case below its member, it is in the set's own.
      def shownIn(n: Ready.Component): Boolean = {
        val c = index.container(n.ix)
        c == s.root || within(c)
      }
      val g = groupOf(set, shared)
      p match
        case Place.Member(_, _, cid, card) =>
          val m = g.presence.byCandidate.get(cid)
          if (m != null && m.clause == clause) {
            val n = m.nodes.getOrElse(card, null)
            if (n != null) { if (shownIn(n)) found(card) }
            else
              // A nested set's host is no node of the member (`subtree` stops
              // at a set), but is in the case its root names.
              sources
                .get(card)
                .foreach(inner =>
                  if (inner.root == s.root || within(inner.root)) found(card)
                )
          }
        case Place.Members(_, _, at) =>
          g.members.foreach { m =>
            if (m.clause == clause && at < m.ordered.length) {
              val n = m.ordered(at)
              if (shownIn(n)) found(n.id)
            }
          }
    }
  }

  // Off the owner's set, which every walk decides, not `memberAt`: a member's
  // own decision is one the page may never have made, so it would ask again.
  private def ownerPresent(s: Source, shared: Shared): Boolean =
    s.owner.forall(o =>
      memberSlot
        .get(o)
        .exists((outer, _, _) =>
          groupOf(outer.gid, shared).members
            .exists(m => m.id == o && m.clause == s.clause)
        )
    )

  /** `next`'s decision of each stable set of `dirty` that `prev` made, from the
    * changed entities alone, so a frame that ticks one member costs that member
    * (277 µs a frame on a 2 000-entity house, against a 3.4 ms rescan). Upkeep
    * of the decision cache, nothing more: a set left dirty is made whole by its
    * first reader. An ordered or limited set would be rebuilt whole, which is a
    * reader's work and not done for nobody; one reading a fetch or a variable
    * needs the answers and values its readers hold.
    */
  def keepWarm(
      dirty: Shared.Numbers,
      changes: List[StateChange],
      prev: Shared,
      next: Shared
  ): Unit = {
    val warm = List.newBuilder[Source]
    dirty.foreach { n =>
      val s = byNumber(n)
      if (
        s.src.stable && s.src.reads.isEmpty && s.src.variables.isEmpty &&
        prev.madeSet(n)
      ) warm += s
    }
    warmUp(warm.result(), changes, prev, next)
  }

  private def warmUp(
      warm: List[Source],
      changes: List[StateChange],
      prev: Shared,
      next: Shared
  ): Unit = {
    if (warm.nonEmpty) {
      val touchedIn = changes
        .flatMap(c => movedBy.getOrElse(c.entityId, Nil))
        .distinct
        .groupMap(_._1.at)(_._2)
      warm.foreach(s =>
        val _ = keysMoved(s, touchedIn.getOrElse(s.at, Nil), prev, next)
      )
    }
  }

  /** member id -> its set, candidate and number among the members. Exact, so an
    * id is never parsed for its parent: a prefix test cannot tell
    * `c_1_light_a_b` (set `c_1`, `light.a_b`) from a member of set
    * `c_1_light_a`.
    */
  private val memberSlot: Map[NodeId, (Source, String, Int)] =
    sourcesWithOwner
      .flatMap(s => s.src.candidates.map(e => (s.idOf(e): NodeId) -> (s, e)))
      .zipWithIndex
      .map { case ((id, (s, e)), n) => id -> (s, e, n) }
      .toMap

  def memberCount: Int = memberSlot.size

  /** Every member id the candidates allow, present or not: the id space is
    * static (ADR 0003).
    */
  def memberIds: Iterable[NodeId] = memberSlot.keys

  /** What a member may render, one node per clause. */
  def clauseNodesOf(member: NodeId): List[Ready.Node] =
    memberSlot.get(member).toList.flatMap { case (s, e, _) =>
      s.src.s.members.get(e).toList.flatMap(_.nodes)
    }

  /** The only way to get a [[SetId]] for an arbitrary id. Off [[sources]], not
    * the static index, which lacks nested sets — that was silent when wrong.
    */
  def setContainer(id: NodeId): Option[SetId] = sources.get(id).map(_.gid)

  def membersOf(gid: SetId, shared: Shared): Vector[Member] =
    groupOf(gid, shared).members

  def keysOf(gid: SetId, shared: Shared): IArray[Ix] = groupOf(gid, shared).keys

  def memberEntities(gid: SetId, shared: Shared): List[String] =
    groupOf(gid, shared).entities

  private def groupOf(gid: SetId, shared: Shared): GroupMembers =
    sources.get(gid) match
      case None    => GroupMembers.empty
      case Some(s) => decided(s, shared)(s.materialise(shared.states, _))

  /** In its scope: reading a variable, at the values in scope at the set's node
    * for `shared`'s viewer, since a member's own declarations exist only once
    * it does.
    */
  private def decided(s: Source, shared: Shared)(
      derive: Shared.Fetched => GroupMembers
  ): GroupMembers =
    shared.set(s.number, s.scope, s.src.reads, GroupMembers.empty)(derive)

  /** Each set whose decision reads variables, by the variables it reads. */
  val viewerSets: Map[NodeId, Set[String]] =
    sourcesWithOwner.collect {
      case s if s.src.variables.nonEmpty =>
        (s.gid: NodeId) -> s.src.variables.toSet
    }.toMap

  /** Only a set with a `limit` needs its neighbours: order alone never decides
    * presence. A member of a set read per viewer is its set's, which the
    * session keeps already.
    */
  def memberAt(id: NodeId, shared: Shared): Option[Member] =
    memberSlot.get(id).flatMap { case (s, entityId, n) =>
      if (s.src.variables.nonEmpty)
        groupOf(s.gid, shared).members.find(_.id == id)
      else
        shared.member(n, s.src.reads)(f =>
          if (s.src.s.limit.isEmpty) s.memberOf(entityId, shared.states, f)
          else groupOf(s.gid, shared).members.find(_.id == id)
        )
    }

  private def keysMoved(
      s: Source,
      touched: List[String],
      prev: Shared,
      next: Shared
  ): Boolean = {
    val was = groupOf(s.gid, prev)
    // `was` stands in only while `next` does: one run answers both.
    val now = decided(s, next) { f =>
      if (s.src.stable)
        touched.foldLeft(was)(applyOne(s, _, _, next.states, f))
      else s.materialise(next.states, f, was)
    }
    !(now eq was) && !now.keys.sameElements(was.keys)
  }

  /** By clause, not by node: two clauses may hold equal nodes, and a switch
    * between them is still another key.
    */
  private def applyOne(
      s: Source,
      group: GroupMembers,
      entityId: String,
      states: Map[String, EntityState],
      fetched: Shared.Fetched
  ): GroupMembers = {
    val existing = group.members.find(_.entity == entityId)
    val arriving = s.memberOf(entityId, states, fetched)
    if (existing.map(_.clause) == arriving.map(_.clause)) group
    else {
      val without = group.members.filterNot(_.entity == entityId)
      GroupMembers.of(arriving.fold(without)(insertOrdered(s.src, without, _)))
    }
  }

  /** Where a full materialisation would put it. */
  private def insertOrdered(
      src: MemberSource,
      members: Vector[Member],
      arriving: Member
  ): Vector[Member] = {
    val ord = Ordering[(Int, String)]
    def at(m: Member) = src.ordinal(m.entity)
    val i = members.indexWhere(m => ord.gt(at(m), at(arriving)))
    if (i < 0) members :+ arriving else members.patch(i, List(arriving), 0)
  }
}
