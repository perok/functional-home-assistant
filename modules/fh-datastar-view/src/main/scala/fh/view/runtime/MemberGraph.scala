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
  * crosses a clause boundary ([[MemberGraph.derive]]).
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

/** When a member last came into its set's view and last left it, by its owner's
  * numbers, `Long.MinValue` for never; `clean`: it changed at neither before
  * the earlier of the two ([[GroupMembers.heldAt]]).
  */
private[runtime] final case class Seen(
    entered: Long,
    left: Long,
    clean: Boolean
)

private[runtime] object Seen {
  def entering(was: Option[Seen], at: Long): Seen = was match
    case None    => Seen(at, Long.MinValue, true)
    case Some(o) => Seen(at, o.left, o.entered == Long.MinValue)

  def leaving(was: Option[Seen], at: Long): Seen = was match
    case None    => Seen(Long.MinValue, at, true)
    case Some(o) => Seen(o.entered, at, o.left == Long.MinValue)
}

/** A set as its owner holds it. `members` are those shown, in order; `all`
  * every present member in order, a limited set's past its limit too, with its
  * order key at the same index of `orderKeys` (`null` for a set in candidate
  * order); `seen`, each member's last entry into view and exit, once it has
  * moved in or out.
  */
private[runtime] final class GroupMembers(
    val members: Vector[Member],
    val presence: Presence,
    val all: Vector[Member],
    val orderKeys: Vector[Array[Any]] | Null,
    val seen: Map[String, Seen]
) {

  lazy val entities: List[String] = members.toList.map(_.entity)

  def keyAt(i: Int): Array[Any] | Null =
    if (orderKeys == null) null else orderKeys.nn(i)

  /** Each member's root in its clause: what the host shows. */
  lazy val keys: IArray[Ix] = IArray.from(members.iterator.map(_.node.ix))

  /** Whether a page that has every change up to `n` holds `entity`'s element,
    * true where it cannot be told: a leave of what is not there only warns
    * (`PatchElementsNoTargetsFound`), a member left standing is wrong.
    *
    * Left at 3 and back at 5: a page at 6 holds it as shown now, one at 4 does
    * not, and one at 2 does, since it was in view until 3 — if `clean`; else
    * nothing says what it held before 3.
    */
  def heldAt(entity: String, n: Long, shown: Boolean): Boolean =
    seen.getOrElse(entity, null) match
      case null => shown
      case s    =>
        val entersLast = s.entered > s.left
        val earlier = if (entersLast) s.left else s.entered
        if (n >= math.max(s.entered, s.left)) shown
        else if (n >= earlier) !entersLast
        else if (s.clean) entersLast
        else true
}

private[runtime] object GroupMembers {
  val empty: GroupMembers =
    GroupMembers(
      Vector.empty,
      Presence(Vector.empty),
      Vector.empty,
      null,
      Map.empty
    )
}

/** Who is shown, in no particular order: all [[byCandidate]] reads, so a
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

    val candidates: Vector[String] = s.candidates.toVector

    /** What dirties the ordering as a whole, beyond each member's own. */
    val orderFields: List[EntityRead] = s.order.toList.flatMap(_.fields)

    def setId(at: NodeId): SetId = SetId.of(at, s)

    def ordinal(entityId: String): (Int, String) =
      (position.getOrElse(entityId, Int.MaxValue), entityId)

    /** How many it shows of its ordered members. */
    val shows: Int = s.limit.getOrElse(Int.MaxValue)

    /** The present members in order, with their order keys, `null` in candidate
      * order. Stable over candidate order: the tiebreak that stops ties
      * reshuffling on every tick.
      */
    def arrange(
        members: Vector[Member],
        states: Map[String, EntityState],
        fetched: Shared.Fetched
    ): (Vector[Member], Vector[Array[Any]] | Null) =
      s.order match
        case None       => (members, null)
        case Some(keys) =>
          val sorted = members
            .map(m => m -> keys.of(m.entity, states, fetched))
            .sortWith((a, b) => keys.compare(a._2, b._2) < 0)
          (sorted.map(_._1), sorted.map(_._2))

    /** By the order's terms alone; 0 in candidate order. */
    def compare(a: Array[Any] | Null, b: Array[Any] | Null): Int =
      if (a == null || b == null) 0
      else s.order.fold(0)(_.compare(a.nn, b.nn))

    /** As a full sort has them: candidate order breaks a tie. */
    def before(
        a: Member,
        aKey: Array[Any] | Null,
        b: Member,
        bKey: Array[Any] | Null
    ): Boolean = {
      val c = compare(aKey, bKey)
      c < 0 || c == 0 && Ordering[(Int, String)]
        .lt(ordinal(a.entity), ordinal(b.entity))
    }

    /** Where `m`, keyed `key`, goes among `all` (keyed `keys`) less those at
      * `out` (ascending): after as many of the rest as it does not sort before,
      * as a full sort would put it. The rest are read in place, not copied: a
      * fold costs what it touched.
      */
    def insertAt(
        all: Vector[Member],
        keys: Vector[Array[Any]] | Null,
        out: Array[Int],
        m: Member,
        key: Array[Any] | Null
    ): Int = {
      // The rest's `r`th, by its index in `all`: `r` plus the taken-out before
      // it, those whose `out(o) - o` (the rest before them) is at most `r`.
      // Searched, not walked: a bulk fold probes once per member it puts back.
      def at(r: Int): Int = {
        var lo = 0
        var hi = out.length
        while (lo < hi) {
          val mid = (lo + hi) >>> 1
          if (out(mid) - mid <= r) lo = mid + 1 else hi = mid
        }
        r + lo
      }
      def after(r: Int): Boolean = {
        val i = at(r)
        before(all(i), if (keys == null) null else keys.nn(i), m, key)
      }
      var lo = 0
      var hi = all.length - out.length
      while (lo < hi) {
        val mid = (lo + hi) >>> 1
        if (after(mid)) lo = mid + 1 else hi = mid
      }
      lo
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
      // Its decision's number among the sets.
      val number: Int,
      // The owner's clause it is inside; 0 for a set no member owns.
      val clause: Int = 0
  ) {
    val gid: SetId = src.setId(at)

    /** The step's unless its guards or order read a variable: the store holds
      * the answers of the fetches they read (ADR 0034).
      */
    val stepped: Boolean = src.variables.isEmpty

    val scope: Scope = if (stepped) Scope.Shared else Scope.Session(at)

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

    /** Worked out afresh: every member's entry into view unknown. */
    def materialise(
        states: Map[String, EntityState],
        fetched: Shared.Fetched
    ): GroupMembers = {
      val present = src.candidates.flatMap(memberOf(_, states, fetched))
      val (all, keys) = src.arrange(present, states, fetched)
      val shown = cut(all)
      GroupMembers(shown, Presence(shown), all, keys, Map.empty)
    }

    /** `all` up to its limit. */
    def cut(all: Vector[Member]): Vector[Member] =
      if (all.length <= src.shows) all else all.take(src.shows)

    /** `was` after a key every candidate reads (a variable, a fetch, an order
      * term naming another entity, or a snapshot with no list of keys). Once
      * any member moved, every one is taken out, so what stays is the longest
      * run of the whole set: a few members dropping below one that stood still
      * move that one alone.
      */
    def foldedWhole(
        was: GroupMembers,
        states: Map[String, EntityState],
        lookup: Evaluator.Lookup,
        to: Changes
    ): GroupMembers = {
      val (all, keys) =
        src.arrange(
          src.candidates.flatMap(memberOf(_, states, lookup)),
          states,
          lookup
        )
      var i = 0
      if (all.length == was.all.length)
        while (
          i < all.length && (all(i) eq was.all(i)) &&
          src.compare(was.keyAt(i), if (keys == null) null else keys(i)) == 0
        ) i += 1
      if (i == was.all.length && i == all.length) was
      else
        noted(
          this,
          was,
          cut(all),
          all,
          keys,
          SetChanges.folded(
            was.all,
            all,
            Array.range(0, was.all.length),
            all,
            new Array[Int](all.length),
            src.shows,
            entity
          ),
          to
        )
    }

    /** `was` with the candidates `touched` worked out again and put where a
      * full sort would, the rest kept in their order, and noted.
      */
    def folded(
        was: GroupMembers,
        touched: List[String],
        states: Map[String, EntityState],
        lookup: Evaluator.Lookup,
        to: Changes
    ): GroupMembers = {
      val (cids, olds) = MemberGraph.placesOf(was.all, touched)
      // The candidates whose member or order key moved.
      var out: List[Int] = Nil
      var in: List[(Member, Array[Any] | Null)] = Nil
      var j = 0
      while (j < cids.length) {
        val cid = cids(j)
        val old = olds(j)
        j += 1
        memberOf(cid, states, lookup) match
          case None    => if (old >= 0) out = old :: out
          case Some(m) =>
            val key = src.s.order.fold[Array[Any] | Null](null)(
              _.of(cid, states, lookup)
            )
            val same = old >= 0 && (was.all(old) eq m) &&
              src.compare(was.keyAt(old), key) == 0
            if (!same) {
              if (old >= 0) out = old :: out
              in = (m, key) :: in
            }
      }
      if (out.isEmpty && in.isEmpty) was
      else {
        val taken = out.toArray.sorted
        val put = in.sortWith { case ((a, ka), (b, kb)) =>
          src.before(a, ka, b, kb)
        }.toVector
        val places = put
          .map((m, k) => src.insertAt(was.all, was.orderKeys, taken, m, k))
          .toArray
        val members = put.map(_._1)
        val all = SetChanges.merged(was.all, taken, members, places)
        val keys: Vector[Array[Any]] | Null =
          if (was.orderKeys == null) null
          else
            SetChanges.merged(was.orderKeys.nn, taken, put.map(_._2.nn), places)
        val change = SetChanges.folded(
          was.all,
          all,
          taken,
          members,
          places,
          src.shows,
          entity
        )
        noted(this, was, cut(all), all, keys, change, to)
      }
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
    * and each set's host, by the keys its owner logs alone: a member's, placed
    * or left, and the set's, filled. `varKey` and `fetchKey` resolve a variable
    * and a fetch a node reads.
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
      hostPlace(s.gid).toList.flatMap(p =>
        (SourceKey.Set(s.number) -> Readers.one(p, Out.Nodes(s.gid))) ::
          s.src.candidates.toList.map { e =>
            val n = memberSlot(s.idOf(e))._3
            SourceKey.Member(n) -> Readers.one(p, Out.Member(s.gid, n))
          }
      )
    }
    slots ++ hosts
  }

  private def fetchKeys(s: Source): List[SourceKey] =
    s.src.reads.toList.map(r => SourceKey.Fetch(r.key)).distinct

  /** What each key makes stale: the sets it moves, and the ordered sets whose
    * order as a whole it moves, folded over every candidate.
    */
  private[runtime] def staleByKey(
      keyAt: (NodeId, String) => Option[VarKey]
  ): List[(SourceKey, Shared.Dirty)] = {
    val reorders: Map[EntityRead, List[Int]] =
      sourcesWithOwner
        .flatMap(s => s.src.orderFields.map(_ -> s.number))
        .groupMap(_._1)(_._2)
    // A fetch a set reads can move any of its members, so never folded.
    val byFetch = sourcesWithOwner.flatMap { s =>
      val n = Shared.Numbers.of(List(s.number))
      fetchKeys(s).map(_ -> Shared.Dirty(sets = n, wholeSets = n))
    }
    // A variable every candidate's guard reads, so never folded either.
    val byVariable = sourcesWithOwner.flatMap { s =>
      val n = Shared.Numbers.of(List(s.number))
      s.src.variables
        .flatMap(keyAt(s.at, _))
        .distinct
        .map(k => SourceKey.Var(k) -> Shared.Dirty(sets = n, wholeSets = n))
    }
    KeyIndex.reads(dirtiesSets)(g =>
      Shared.Dirty(sets = Shared.Numbers.of(g))
    ) ++
      KeyIndex.reads(reorders)(g =>
        Shared.Dirty(
          sets = Shared.Numbers.of(g),
          wholeSets = Shared.Numbers.of(g)
        )
      ) ++
      byFetch ++ byVariable
  }

  /** Which candidates of which set each key moves, by the set's number: its
    * owner works out these alone ([[next]]).
    */
  private lazy val touchedBy: KeyIndex[List[(Int, String)]] =
    KeyIndex.of(
      sourcesWithOwner
        .flatMap(s =>
          s.src.movedReads.toList.flatMap((read, cids) =>
            cids.map(c => SourceKey.of(read) -> List(s.number -> c))
          )
        )
    )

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
    if (s != null && onPage(s, within, shared)) {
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

  /** Set number `n` worked out again, where it is a session's and on the page
    * under a root `within` holds.
    */
  private[runtime] def deriveShown(
      n: Int,
      within: Ix => Boolean,
      shared: Shared
  ): Unit = {
    val s = byNumber(n)
    if (!s.stepped && onPage(s, within, shared)) {
      val _ = groupOf(s.gid, shared)
    }
  }

  private def onPage(s: Source, within: Ix => Boolean, shared: Shared) =
    within(s.root) && ownerPresent(s, shared)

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

  /** The step works out each set of the dashboard's that `dirty` names at
    * `next` ([[Decided.Dense.derive]]). A set is folded from the candidates
    * `keys` touched, so a frame ticking one member costs that member (277 µs a
    * frame on a 2 000-entity house, against a 3.4 ms rescan); one whose order
    * as a whole a key moved, or on a snapshot carrying nothing, is folded over
    * every candidate.
    */
  private[runtime] def derive(
      dirty: Shared.Dirty,
      keys: Iterable[SourceKey],
      prev: Shared | Null,
      next: Shared,
      to: Changes
  ): Unit = {
    val here = next.here
    here.decided.sets.derive(dirty.sets, stepNumbers, prev, next, to)(
      byNumber(_).src.reads
    ) { (n, was) =>
      if (was == null) {
        to.log(SourceKey.Set(n))
        byNumber(n).materialise(next.states, here)
      } else
        this.next(
          n,
          was.nn,
          keys,
          !here.carried || dirty.wholeSets.contains(n),
          next.states,
          here,
          to
        )
    }
  }

  /** Set `n` after `was`, its owner's, moved by `keys`: the step's at a frame,
    * a session's since it held it. Folded over the candidates the keys touch,
    * or over every one where `whole` (a key every candidate reads).
    */
  private[runtime] def next(
      n: Int,
      was: GroupMembers,
      keys: IterableOnce[SourceKey],
      whole: Boolean,
      states: Map[String, EntityState],
      lookup: Evaluator.Lookup,
      to: Changes,
      every: SourceKey => Boolean = _ => false
  ): GroupMembers = {
    val s = byNumber(n)
    var all = whole
    var touched: List[String] = Nil
    val it = keys.iterator
    while (!all && it.hasNext) {
      val k = it.next()
      if (every(k)) all = true
      else {
        val ts = touchedBy.readersOrNull(k)
        if (ts != null) ts.foreach((m, c) => if (m == n) touched = c :: touched)
      }
    }
    if (all) s.foldedWhole(was, states, lookup, to)
    else s.folded(was, touched, states, lookup, to)
  }

  /** Every set of the dashboard's. */
  private[runtime] lazy val stepNumbers: Shared.Numbers =
    Shared.Numbers.of(byNumber.indices.filter(byNumber(_).stepped))

  private val entity: Member => String = _.entity

  /** `s` now, `change` from `was`: its members' entries into and exits from
    * view noted at the owner's number, `was`'s presence kept while the same
    * members show. Logs each changed member's key, or the set's when more than
    * half of what it shows changed, a fill then costing less than the places.
    */
  private def noted(
      s: Source,
      was: GroupMembers,
      shown: Vector[Member],
      all: Vector[Member],
      orderKeys: Vector[Array[Any]] | Null,
      change: SetChanges.Change,
      to: Changes
  ): GroupMembers = {
    val at = to.at
    var seen = was.seen
    change.entered.foreach(e =>
      seen = seen.updated(e, Seen.entering(seen.get(e), at))
    )
    change.left.foreach(e =>
      seen = seen.updated(e, Seen.leaving(seen.get(e), at))
    )
    if (!change.isEmpty)
      if (change.size * 2 > math.max(was.members.size, shown.size))
        to.log(SourceKey.Set(s.number))
      else
        change.keys
          .foreach(e => to.log(SourceKey.Member(memberSlot(s.idOf(e))._3)))
    GroupMembers(
      shown,
      if (change.samePresence) was.presence else Presence(shown),
      all,
      orderKeys,
      seen
    )
  }

  /** What a pull whose page has every change up to `at` (the owner's number)
    * does for the member keys `logged` of set `gid`, as `shared` has it now: a
    * member it may hold leaves, and each shown is placed before its successor,
    * back to front ([[SetChanges.steps]]). Every clause's id is one, so a leave
    * names any.
    */
  private[runtime] def steps(
      gid: SetId,
      logged: List[Int],
      at: Long,
      shared: Shared
  ): List[HostStep] = {
    val g = groupOf(gid, shared)
    val (leaves, places) = SetChanges.steps(
      g.members,
      logged.map(byMember(_)._2),
      entity,
      g.heldAt(_, at, _)
    )
    val s = sources(gid)
    leaves.map(e => HostStep.Leave(s.clauseMembers(e).head.node.ix)) ++
      places.map((m, before) =>
        HostStep.Place(m.node.ix, before.map(_.node.ix))
      )
  }

  /** Whether set `gid` is a session's, numbered in its own log. */
  private[runtime] def sessions(gid: SetId): Boolean =
    sources.get(gid).exists(!_.stepped)

  /** Set number `n`'s id. */
  private[runtime] def setAt(n: Int): SetId = byNumber(n).gid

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

  // Member number -> its set and candidate: what a logged member key names.
  private lazy val byMember: Array[(Source, String)] = {
    val a = new Array[(Source, String)](memberSlot.size)
    memberSlot.valuesIterator.foreach((s, e, n) => a(n) = (s, e))
    a
  }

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

  def memberEntities(gid: SetId, shared: Shared): List[String] =
    groupOf(gid, shared).entities

  private def groupOf(gid: SetId, shared: Shared): GroupMembers =
    sources.get(gid) match
      case None    => GroupMembers.empty
      case Some(s) => decided(s, shared)

  /** In its scope: reading a variable, at the values in scope at the set's node
    * for `shared`'s viewer, since a member's own declarations exist only once
    * it does.
    */
  private def decided(s: Source, shared: Shared): GroupMembers =
    shared.set(s.number, s.scope, s.src.reads, GroupMembers.empty)(
      s.materialise(shared.states, _)
    )((was, keys, f, to) =>
      next(
        s.number,
        was,
        keys,
        false,
        shared.states,
        f,
        to,
        shared.here.decided.movesEvery(s.number)(_.wholeSets)
      )
    )

  /** Each set whose decision reads variables, by the variables it reads. */
  val viewerSets: Map[NodeId, Set[String]] =
    sourcesWithOwner.collect {
      case s if s.src.variables.nonEmpty =>
        (s.gid: NodeId) -> s.src.variables.toSet
    }.toMap

  /** The member at `id` as its set shows it: a cut one is absent. */
  def memberAt(id: NodeId, shared: Shared): Option[Member] =
    memberSlot
      .get(id)
      .flatMap((s, entityId, _) =>
        Option(groupOf(s.gid, shared).presence.byCandidate.get(entityId))
      )
}

private[runtime] object MemberGraph {

  // Up to this many touched, a scan beats a table: a tick touches one or two,
  // and hash tables made a session's fold cost more than folding every
  // candidate (RenderBench.viewerPull).
  private val Few = 8

  /** Each of `touched` once, and where it is among `all` by entity, -1 for
    * none.
    */
  def placesOf(
      all: Vector[Member],
      touched: List[String]
  ): (Array[String], Array[Int]) = {
    val n = touched.length
    var cids = new Array[String](n)
    var k = 0
    val index: java.util.HashMap[String, Integer] | Null =
      if (n <= Few) null else new java.util.HashMap[String, Integer](n * 2)
    // One hash operation a touched candidate: `publishSet` touches twenty.
    touched.foreach { x =>
      val first =
        if (index == null) placeIn(cids, k, null, x) < 0
        else index.nn.putIfAbsent(x, k) == null
      if (first) { cids(k) = x; k += 1 }
    }
    if (k < n) cids = java.util.Arrays.copyOf(cids, k)
    val at = new Array[Int](k)
    java.util.Arrays.fill(at, -1)
    var found = 0
    var i = 0
    while (i < all.length && found < k) {
      val j = placeIn(cids, k, index, all(i).entity)
      if (j >= 0) { at(j) = i; found += 1 }
      i += 1
    }
    (cids, at)
  }

  // `x`'s place among the first `k` of `cids`, by `index` where there is one;
  // -1 for none.
  private def placeIn(
      cids: Array[String],
      k: Int,
      index: java.util.HashMap[String, Integer] | Null,
      x: String
  ): Int =
    if (index == null) {
      var j = 0
      while (j < k && cids(j) != x) j += 1
      if (j < k) j else -1
    } else
      index.nn.get(x) match
        case null       => -1
        case p: Integer => p.intValue
}
