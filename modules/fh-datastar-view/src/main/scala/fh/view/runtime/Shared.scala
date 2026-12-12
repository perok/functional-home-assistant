package fh.view.runtime

import fh.view.FHError
import fh.view.fetch.FetchSnapshot
import fh.view.history.Series
import fh.view.model.{
  NodeId,
  SetId,
  SignalId,
  SlotAsk,
  SlotRead,
  SlotValue,
  Step
}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray
import scala.collection.immutable.HashMap
import scala.jdk.CollectionConverters.*

/** What one state version decides, each thing once: which members a set holds
  * and in which clause, which branch a state group shows, and whether a
  * `valueWhile` holds. The pre-read, the walk, the render key and the paint ask
  * here, so they cannot disagree (pipeline doc §1a).
  *
  * Each decision has a scope from the build ([[Scope]]): one reading only
  * state, fetches and literals is the dashboard's, held by the slug's step from
  * one snapshot to the next ([[Decided]]); one reading a session's variables is
  * that session's, kept in its [[SessionDecisions]] by its owner and reached
  * through the [[Viewer]] this is [[viewing]] for. Asked with no viewer, a
  * session's decision raises. Each owner drops what its logs dirty as it moves
  * on, so whatever either holds holds here.
  *
  * A decision that reads a fetch is made only inside a run
  * ([[Renderer.decide]]), from its answers; read [[asking]] one.
  */
private[runtime] final class Shared private[runtime] (
    val states: Map[String, EntityState],
    val version: Long,
    private[runtime] val here: Decided.Version,
    private val run: Shared.Run | Null,
    private val viewedBy: Viewer | Null
) {

  /** The same decisions, made with `r`'s answers. */
  def asking(r: Shared.Run): Shared =
    new Shared(states, version, here, r, viewedBy)

  def viewing(v: Viewer): Shared =
    new Shared(states, version, here, run, v)

  /** The store's log, complete up to [[version]]. */
  def log: SourceLog = here.store.log

  private def viewer: Viewer =
    if (viewedBy == null)
      throw FHError.internal(
        "a decision reading a variable was asked with no viewer"
      )
    else viewedBy.nn

  /** The viewer's variables, by node. */
  def env: VarEnv = viewer.env

  def set(
      gid: SetId,
      scope: Scope,
      reads: Set[SlotRead],
      missing: => GroupMembers
  )(
      derive: Shared.Fetched => GroupMembers
  ): GroupMembers =
    scope match
      case Scope.Shared =>
        decide(here.decided.sets, gid, reads, missing)(derive)
      case Scope.Session(at) =>
        val v = viewer
        val held = v.sets.getOrElse(gid, null)
        if (held != null) held
        else
          mine(at, reads)(derive) match
            case None       => missing
            case Some(made) =>
              v.sets = v.sets.updated(gid, made)
              made

  /** Whether `gid`'s members are decided for this version, without deciding
    * them.
    */
  def madeSet(gid: SetId): Boolean = here.decided.sets.get(gid, here) != null

  /** A member of a set of the dashboard's scope: one of a session's set is its
    * set's.
    */
  def member(id: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => Option[Member]
  ): Option[Member] = decide(here.decided.members, id, reads, None)(derive)

  def branch(gid: NodeId, scope: Scope, reads: Set[SlotRead])(
      derive: Shared.Fetched => Option[Int]
  ): Option[Int] =
    scope match
      case Scope.Shared =>
        decide(here.decided.branches, gid, reads, None)(derive)
      case Scope.Session(at) =>
        val v = viewer
        val held = v.branches.getOrElse(gid, null)
        if (held != null) held
        else
          mine(at, reads)(derive) match
            case None       => None
            case Some(made) =>
              v.branches = v.branches.updated(gid, made)
              if (!here.decided.branches.reusable(gid)) v.transient = true
              made

  /** A node's signal values at this version, for a node no viewer's fetch or
    * variable reaches. Kept for this version only: any change may move them.
    */
  inline def signals(id: NodeId)(
      derive: => Map[SignalId, SlotValue]
  ): Map[SignalId, SlotValue] = {
    val kept = here.signals
    val got = kept.get(id)
    if (got != null) got.nn
    else {
      val v = derive
      val first = kept.putIfAbsent(id, v)
      if (first == null) v else first
    }
  }

  /** Whether the `valueWhile` `key` holds at the slot's node `at`; content
    * shares a decision of the dashboard's, never a session's, whose variables
    * are those in scope at `at`.
    */
  def holds(key: String, at: NodeId, scope: Scope, reads: Set[SlotRead])(
      derive: Shared.Fetched => Boolean
  ): Boolean =
    scope match
      case Scope.Shared =>
        decide(here.decided.gates, key, reads, java.lang.Boolean.FALSE)(f =>
          java.lang.Boolean.valueOf(derive(f))
        ).booleanValue
      case Scope.Session(_) =>
        val v = viewer
        val k = (key, at)
        val held = v.gates.getOrElse(k, null)
        if (held != null) held.booleanValue
        else
          mine(at, reads)(f => java.lang.Boolean.valueOf(derive(f))) match
            case None       => false
            case Some(made) =>
              v.gates = v.gates.updated(k, made)
              if (!here.decided.gates.reusable(key)) v.transient = true
              made.booleanValue

  // `None` while this run lacks the answers.
  private def mine[V](at: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => V
  ): Option[V] =
    answered(reads).map { f =>
      val scope = viewer.env.getOrElse(at, Map.empty)
      derive(new Evaluator.Lookup:
        def fetched(t: fh.view.model.FetchTemplate): Object = f.fetched(t)
        def variable(name: String): String | Null =
          Evaluator.held(scope, name))
    }

  /** `reads`' answers, or `None` while this run lacks them: noted as needed, so
    * the walk reads what waits on them as not shown.
    */
  def answered(reads: Set[SlotRead]): Option[Shared.Fetched] =
    if (reads.isEmpty) Some(Evaluator.unanswered)
    else
      run match
        case null =>
          throw FHError.internal(
            s"a decision reading ${reads.size} fetch(es) was reached outside a run"
          )
        case r: Shared.Run => r.answers(reads)

  // Not kept when missing: what stands in is only the walk's, until the next
  // round has the answers.
  private def decide[K, V](
      t: Decided.Table[K, V],
      k: K,
      reads: Set[SlotRead],
      missing: => V
  )(derive: Shared.Fetched => V): V = {
    val held = t.get(k, here)
    if (held != null) held.nn
    else
      answered(reads) match
        case Some(f) => t.once(k, here)(derive(f))
        case None    => missing
  }
}

private[runtime] object Shared {

  type Fetched = Evaluator.Lookup

  /** Shared with no one: a test's. Nothing it decides outlives its version. */
  def of(states: Map[String, EntityState], version: Long = 0L): Shared =
    Decided(carry = false).at(StoreState(states, version, SourceLog.empty))

  /** One walk's answers so far, and what it found it needs. A walk is
    * synchronous, so one thread writes it. Once its walk needs nothing more,
    * what the send goes on to read of it is the result, so a decision it lacks
    * the answers for raises rather than standing in as not shown.
    */
  final class Run(have: FetchSnapshot) {
    private var wanted = Set.empty[SlotRead]
    private var done = false

    def needs: Set[SlotRead] = wanted

    private[runtime] def close(): Unit = done = true

    private val fetched: Fetched = Evaluator.Lookup.answering(f =>
      Series.celPoints(have.staged(SlotAsk(f, Step.Json).fixed).value)
    )

    private[Shared] def answers(reads: Set[SlotRead]): Option[Fetched] =
      val missing = reads.filterNot(have.has)
      if (missing.isEmpty) Some(fetched)
      else if (done)
        throw FHError.internal(
          s"a decision reading ${missing.size} fetch(es) its run did not " +
            "reach was read after it"
        )
      else {
        wanted ++= missing
        None
      }
  }

  final case class Dirty(
      sets: Set[SetId] = Set.empty,
      members: Set[NodeId] = Set.empty,
      branches: Set[NodeId] = Set.empty,
      gates: Set[String] = Set.empty
  ) {
    def ++(o: Dirty): Dirty =
      if (!o.nonEmpty) this
      else if (!nonEmpty) o
      else
        Dirty(
          sets ++ o.sets,
          members ++ o.members,
          branches ++ o.branches,
          gates ++ o.gates
        )

    def nonEmpty: Boolean =
      sets.nonEmpty || members.nonEmpty || branches.nonEmpty || gates.nonEmpty
  }

  object Dirty {
    val none: Dirty = Dirty()

    given cats.Monoid[Dirty] = cats.Monoid.instance(none, _ ++ _)
  }

  /** The decisions some entity can mark dirty. Any other is kept only for the
    * version it was made at: a decision the index missed is decided again
    * rather than kept stale. Every set and member has its candidate.
    */
  final case class Marked(branch: NodeId => Boolean, gate: String => Boolean)
}

/** Whose a decision is, from what it reads (the build's): the dashboard's, the
  * same for every viewer, or a session's, reading the variables in scope at
  * `at`. A decision reading one of a session's is that session's too.
  */
private[runtime] enum Scope {
  case Shared
  case Session(at: NodeId)
}

/** One session's decisions, a value in its [[SessionState]] that only its owner
  * moves: made under renderer `stamp`, at store version `storeAt`, with what
  * its own log named up to `logAt` applied. Each holds at both:
  * [[Decided.held]] drops what either log names after them before a step reads
  * any. `transient`: some are kept for their version alone.
  */
final class SessionDecisions private[runtime] (
    private[runtime] val stamp: AnyRef | Null,
    private[runtime] val logAt: Long,
    private[runtime] val storeAt: Long,
    private[runtime] val sets: Map[SetId, GroupMembers],
    private[runtime] val branches: Map[NodeId, Option[Int]],
    private[runtime] val gates: Map[(String, NodeId), java.lang.Boolean],
    private[runtime] val transient: Boolean
) {

  /** These at `logAt` and `storeAt`, less what `dirty` names, and, when the
    * store moved, less what holds only at the version it was made at.
    */
  private[runtime] def dropping(
      dirty: Shared.Dirty,
      logAt: Long,
      storeAt: Long,
      by: Decided
  ): SessionDecisions = {
    val moved = storeAt != this.storeAt
    if (moved && !by.carries)
      SessionDecisions.of(stamp.nn, logAt, storeAt)
    else {
      val left =
        if (moved && transient)
          new SessionDecisions(
            stamp,
            logAt,
            storeAt,
            sets,
            branches.filter((k, _) => by.branches.reusable(k)),
            gates.filter((k, _) => by.gates.reusable(k._1)),
            false
          )
        else this
      new SessionDecisions(
        stamp,
        logAt,
        storeAt,
        left.sets.removedAll(dirty.sets),
        left.branches.removedAll(dirty.branches),
        if (dirty.gates.isEmpty) left.gates
        else left.gates.filterNot((k, _) => dirty.gates(k._1)),
        left.transient
      )
    }
  }
}

object SessionDecisions {
  val none: SessionDecisions =
    new SessionDecisions(null, 0L, 0L, Map.empty, Map.empty, Map.empty, false)

  private[runtime] def of(
      stamp: AnyRef,
      logAt: Long,
      storeAt: Long
  ): SessionDecisions =
    new SessionDecisions(
      stamp,
      logAt,
      storeAt,
      Map.empty,
      Map.empty,
      Map.empty,
      false
    )
}

/** One step of a session's owner reading its decisions: its variables, and what
  * it holds, added to as the step decides. One thread at a time: a step runs
  * one walk after another. [[result]] is what the step leaves.
  */
private[runtime] final class Viewer(val env: VarEnv, held: SessionDecisions) {
  private[runtime] var sets = held.sets
  private[runtime] var branches = held.branches
  private[runtime] var gates = held.gates
  private[runtime] var transient = held.transient

  def result: SessionDecisions =
    if (
      (sets eq held.sets) && (branches eq held.branches) &&
      (gates eq held.gates)
    )
      held
    else
      new SessionDecisions(
        held.stamp,
        held.logAt,
        held.storeAt,
        sets,
        branches,
        gates,
        transient
      )
}

/** One dashboard's decisions, owned by its slug's step: each snapshot carries
  * those of the one before, less what its frame dirties, looked up in `stale`,
  * built from what each decision reads ([[advance]]). So every decision a
  * snapshot holds holds there, and a reader holding an older one is never shown
  * a newer one's. What a snapshot's readers make there is kept in it, the first
  * of each, so every reader of it agrees, and goes on to the next with the
  * rest. A change no reader asks about costs no upkeep here.
  */
private[runtime] final class Decided(
    marked: Shared.Marked = Shared.Marked(_ => false, _ => false),
    stale: => KeyIndex[Shared.Dirty] = KeyIndex.empty[Shared.Dirty],
    carry: Boolean = true
) {
  import Decided.*

  /** Whether anything outlives the version it was made at. */
  def carries: Boolean = carry

  /** The decisions `keys` make stale. */
  def dirtiedBy(keys: IterableOnce[SourceKey]): Shared.Dirty = {
    val index = stale
    // Most frames dirty nothing, and many one entry: that is taken as it is,
    // and builders are made only for a second.
    var first: Shared.Dirty | Null = null
    var joined: Joined | Null = null
    keys.iterator.foreach { k =>
      val r = index.readersOrNull(k)
      if (r != null)
        if (first == null) first = r
        else {
          if (joined == null) joined = Joined(first.nn)
          joined.nn.add(r.nn)
        }
    }
    if (first == null) Shared.Dirty.none
    else if (joined == null) first.nn
    else joined.nn.result
  }

  private val always: Any => Boolean = _ => carry
  private val branchKept: NodeId => Boolean = k => carry && marked.branch(k)
  private val gateKept: String => Boolean = k => carry && marked.gate(k)

  val sets: Table[SetId, GroupMembers] = Table(always, _.sets, 0)
  val members: Table[NodeId, Option[Member]] = Table(always, _.members, 1)
  val branches: Table[NodeId, Option[Int]] = Table(branchKept, _.branches, 2)
  val gates: Table[String, java.lang.Boolean] = Table(gateKept, _.gates, 3)

  /** What `d` still holds at `at`, its session's own log being `own`: made
    * under `stamp`, less what either log names since, and what was kept for its
    * version alone once the store moved; else none.
    */
  def held(
      d: SessionDecisions,
      stamp: AnyRef,
      own: SourceLog,
      at: Shared
  ): SessionDecisions = {
    val logged = own.latest
    if (!(d.stamp eq stamp) || at.version < d.storeAt)
      SessionDecisions.of(stamp, logged, at.version)
    else if (d.logAt >= logged && d.storeAt == at.version) d
    else {
      val mine =
        if (d.logAt >= logged) Shared.Dirty.none
        else dirtiedBy(own.since(d.logAt + 1))
      val store =
        if (d.storeAt == at.version) Shared.Dirty.none
        else at.here.dirtySince(d.storeAt)
      d.dropping(mine ++ store, logged, at.version, this)
    }
  }

  /** `store` as a first snapshot: nothing is carried into it. */
  def at(store: StoreState): Shared =
    new Version(this, store, Held.nothing, null).shared

  /** `frame`'s snapshot after `prev`'s, which this step made: what `prev` held
    * or its readers made there, less what `dirty` names, which is what the log
    * names after `prev`. A frame not after `prev` carries nothing.
    */
  def advance(prev: Shared, frame: Frame, dirty: Shared.Dirty): Shared =
    if (!carry || frame.state.version <= prev.version) at(frame.state)
    else {
      val from = prev.here
      val h = from.held
      val s = sets.carry(from, dirty.sets)
      val m = members.carry(from, dirty.members)
      val b = branches.carry(from, dirty.branches)
      val g = gates.carry(from, dirty.gates)
      val next =
        if (
          (s eq h.sets) && (m eq h.members) && (b eq h.branches) && (g eq h.gates)
        )
          h
        else Held(s, m, b, g)
      new Version(this, frame.state, next, dirty).shared
    }
}

private[runtime] object Decided {

  /** What a snapshot carries in from the ones before it, each entry holding
    * there. Persistent, so a step shares what it does not change.
    */
  final case class Held(
      sets: HashMap[SetId, GroupMembers],
      members: HashMap[NodeId, Option[Member]],
      branches: HashMap[NodeId, Option[Int]],
      gates: HashMap[String, java.lang.Boolean]
  )

  object Held {
    val nothing: Held =
      Held(HashMap.empty, HashMap.empty, HashMap.empty, HashMap.empty)
  }

  /** One kind of the dashboard's decisions. `reusable` says whether one may
    * hold past the version it was made at. What a snapshot's readers make is
    * kept in its slot `made`, and only the reusable carried on.
    */
  final class Table[K, V](
      val reusable: K => Boolean,
      in: Held => HashMap[K, V],
      made: Int
  ) {
    // A miss is two probes at most; a snapshot carrying nothing skips one.
    def get(k: K, at: Version): V | Null = {
      val held = in(at.held)
      val v = if (held.isEmpty) null else held.getOrElse(k, null)
      if (v != null) v else at.madeOrNull[K, V](made).getOrNull(k)
    }

    // Not a `compute`: a derivation that asks for another key in the same
    // table (a group's member, under a `limit`) throws "Recursive update".
    def once(k: K, at: Version)(derive: => V): V = {
      val v = derive
      val first = at.madeIn[K, V](made).putIfAbsent(k, v)
      if (first == null) v else first
    }

    /** What `at` hands the next snapshot: what it carried in and its readers
      * made there, less `gone` and what holds at `at` alone. `concat` from a
      * map copies each node of the tree once and fills it in place, so a
      * snapshot that decided hundreds pays for the nodes they touch, not a path
      * each.
      */
    def carry(at: Version, gone: Set[K]): HashMap[K, V] = {
      val m = at.madeOrNull[K, V](made)
      val held = in(at.held)
      // Dropped first, and what this frame drops is never added: a hot
      // decision is made at each snapshot and dirtied by the next frame.
      val kept = if (gone.isEmpty) held else held.removedAll(gone)
      if (m == null || m.isEmpty) kept
      else kept.concat(AsMap(m, k => !gone.contains(k) && reusable(k)))
    }
  }

  /** `m`'s entries `keep` takes, for [[HashMap.concat]] alone. `concat` walks
    * an immutable `Map` by `foreachEntry`, run here on `forEach`; `m.asScala`
    * is a mutable one, so `concat` iterates it instead: an entry and a tuple
    * per key.
    */
  private final class AsMap[K, V](
      m: ConcurrentHashMap[K, V],
      keep: K => Boolean
  ) extends scala.collection.immutable.AbstractMap[K, V] {
    override def isEmpty: Boolean = m.isEmpty
    override def foreachEntry[U](f: (K, V) => U): Unit =
      m.forEach((k, v) => if (keep(k)) { val _ = f(k, v) })
    def get(k: K): Option[V] = {
      val v = m.get(k)
      if (v == null || !keep(k)) None else Some(v)
    }
    def iterator: Iterator[(K, V)] =
      m.asScala.iterator.filter((k, _) => keep(k))
    def removed(k: K): Map[K, V] = HashMap.from(this).removed(k)
    def updated[V1 >: V](k: K, v: V1): Map[K, V1] =
      HashMap.from(this).updated(k, v)
  }

  extension [K, V](m: ConcurrentHashMap[K, V] | Null)
    private def getOrNull(k: K): V | Null = if (m == null) null else m.get(k)

  private val Slots = 5
  private val SignalSlot = 4

  /** One snapshot as its readers see it: its store state and log, what it
    * carries in, and what they share for it alone. `dirty` is what its log
    * names after the one before it, when the step made it.
    */
  final class Version(
      val decided: Decided,
      val store: StoreState,
      val held: Held,
      dirty: Shared.Dirty | Null
  ) {
    def number: Long = store.version

    val shared: Shared = new Shared(store.entities, number, this, null, null)

    def signals: ConcurrentHashMap[NodeId, Map[SignalId, SlotValue]] =
      madeIn(SignalSlot, 16)

    // What readers made here, the first of each, by a table's slot (and the
    // signal values'): a map made on its first entry, as most frames make none.
    private val made = new AtomicReferenceArray[AnyRef](Slots)

    def madeOrNull[K, V](slot: Int): ConcurrentHashMap[K, V] | Null =
      made.get(slot).asInstanceOf[ConcurrentHashMap[K, V] | Null]

    def madeIn[K, V](slot: Int, size: Int = 2): ConcurrentHashMap[K, V] = {
      val m = madeOrNull[K, V](slot)
      if (m != null) m
      else {
        val _ =
          made.compareAndSet(slot, null, new ConcurrentHashMap[K, V](size))
        madeOrNull[K, V](slot).nn
      }
    }

    /** What the log names after `n` dirties: on a step one version on, the
      * frame's, already known.
      */
    def dirtySince(n: Long): Shared.Dirty =
      if (n == number - 1 && dirty != null) dirty.nn
      else decided.dirtiedBy(store.log.since(n + 1))
  }

  /** Entries of several keys joined once each, rather than a new set per key.
    */
  final class Joined(first: Shared.Dirty) {
    private val sets = Set.newBuilder[SetId]
    private val members = Set.newBuilder[NodeId]
    private val branches = Set.newBuilder[NodeId]
    private val gates = Set.newBuilder[String]
    add(first)

    def add(r: Shared.Dirty): Unit = {
      sets ++= r.sets
      members ++= r.members
      branches ++= r.branches
      gates ++= r.gates
    }

    def result: Shared.Dirty =
      Shared.Dirty(
        sets.result(),
        members.result(),
        branches.result(),
        gates.result()
      )
  }
}

/** One viewer's, for one send, beside the [[Shared]] it was read against: the
  * answers to the slot fetches the send reads (which carry the viewer's node
  * variables).
  */
final case class Viewing(fragments: FetchSnapshot)
