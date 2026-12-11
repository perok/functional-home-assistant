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
import java.util.concurrent.atomic.AtomicReference

/** What one state version decides, each thing once: which members a set holds
  * and in which clause, which branch a state group shows, and whether a
  * `valueWhile` holds. The pre-read, the walk, the render key and the paint ask
  * here, so they cannot disagree (pipeline doc §1a).
  *
  * Each decision has a scope from the build ([[Scope]]): one reading only
  * state, fetches and literals is the dashboard's, kept once in [[Decided]];
  * one reading a session's variables is that session's, kept in its
  * [[SessionDecisions]] by its owner and reached through the [[Viewer]] this is
  * [[viewing]] for. Asked with no viewer, a session's decision raises. Either
  * is checked against this version's log when read.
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
        if (held != null && here.holds(here.decided.viewerSets, gid, held.nn))
          held.nn.value
        else {
          val made = mine(at, reads)(derive)
          if (made == null) missing
          else {
            v.sets = v.sets.updated(gid, made.nn)
            made.nn.value
          }
        }

  /** Whether `gid`'s members are decided for this version, without deciding
    * them.
    */
  def madeSet(gid: SetId): Boolean = here.decided.sets.get(gid, here).isDefined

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
        if (
          held != null && here.holds(here.decided.viewerBranches, gid, held.nn)
        )
          held.nn.value
        else {
          val made = mine(at, reads)(derive)
          if (made == null) None
          else {
            v.branches = v.branches.updated(gid, made.nn)
            made.nn.value
          }
        }

  /** A node's signal values at this version, for a node no viewer's fetch or
    * variable reaches. Kept for this version only: any change may move them.
    */
  inline def signals(id: NodeId)(
      derive: => Map[SignalId, SlotValue]
  ): Map[SignalId, SlotValue] = {
    val got = here.signals.get(id)
    if (got != null) got.nn
    else {
      val v = derive
      val _ = here.signals.putIfAbsent(id, v)
      v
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
        if (held != null && here.holds(here.decided.viewerGates, k, held.nn))
          held.nn.value
        else {
          val made = mine(at, reads)(derive)
          if (made == null) false
          else {
            v.gates = v.gates.updated(k, made.nn)
            made.nn.value
          }
        }

  // `null` while this run lacks the answers.
  private def mine[V](at: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => V
  ): Decided.Kept[V] | Null =
    answered(reads) match
      case None    => null
      case Some(f) =>
        val scope = viewer.env.getOrElse(at, Map.empty)
        val in = new Evaluator.Lookup:
          def fetched(t: fh.view.model.FetchTemplate): Object = f.fetched(t)
          def variable(name: String): String | Null =
            Evaluator.held(scope, name)
        new Decided.Kept(derive(in), version)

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
  )(derive: Shared.Fetched => V): V =
    t.get(k, here) match
      case Some(v) => v
      case None    =>
        answered(reads) match
          case Some(f) => t.once(k, here)(derive(f))
          case None    => missing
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
  * moves: made under renderer `stamp`, with what its own log named up to
  * `logAt` applied. Each is checked against the store's log when read, as the
  * dashboard's are; a choice drops what reads it ([[Renderer.viewer]]).
  */
final class SessionDecisions private[runtime] (
    private[runtime] val stamp: AnyRef | Null,
    private[runtime] val logAt: Long,
    private[runtime] val sets: Map[SetId, Decided.Kept[GroupMembers]],
    private[runtime] val branches: Map[NodeId, Decided.Kept[Option[Int]]],
    private[runtime] val gates: Map[(String, NodeId), Decided.Kept[Boolean]]
) {

  private[runtime] def dropping(
      dirty: Shared.Dirty,
      at: Long
  ): SessionDecisions =
    new SessionDecisions(
      stamp,
      at,
      sets.removedAll(dirty.sets),
      branches.removedAll(dirty.branches),
      if (dirty.gates.isEmpty) gates
      else gates.filterNot((k, _) => dirty.gates(k._1))
    )
}

object SessionDecisions {
  val none: SessionDecisions =
    new SessionDecisions(null, 0L, Map.empty, Map.empty, Map.empty)

  private[runtime] def of(stamp: AnyRef, at: Long): SessionDecisions =
    new SessionDecisions(stamp, at, Map.empty, Map.empty, Map.empty)
}

/** One step of a session's owner reading its decisions: its variables, and what
  * it holds, added to as the step decides. One thread at a time: a step runs
  * one walk after another. [[result]] is what the step leaves.
  */
private[runtime] final class Viewer(val env: VarEnv, held: SessionDecisions) {
  private[runtime] var sets = held.sets
  private[runtime] var branches = held.branches
  private[runtime] var gates = held.gates

  def result: SessionDecisions =
    if (
      (sets eq held.sets) && (branches eq held.branches) &&
      (gates eq held.gates)
    )
      held
    else new SessionDecisions(held.stamp, held.logAt, sets, branches, gates)
}

/** One dashboard's decisions, each kept once with the number it was made at and
  * the number it is known to hold up to. A reader further on reuses one when
  * its version's log names nothing that dirties it in between, looked up in
  * `stale`, built from what each decision reads; a reader behind the number a
  * decision was made at decides apart and keeps nothing. Nothing is copied per
  * frame, so a change no reader asks about costs no upkeep here.
  */
private[runtime] final class Decided(
    marked: Shared.Marked = Shared.Marked(_ => false, _ => false),
    stale: => KeyIndex[Shared.Dirty] = KeyIndex.empty[Shared.Dirty],
    carry: Boolean = true
) {
  import Decided.*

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

  val sets: Table[SetId, GroupMembers] = Table(always, (d, k) => d.sets(k))
  val members: Table[NodeId, Option[Member]] =
    Table(always, (d, k) => d.members(k))
  val branches: Table[NodeId, Option[Int]] =
    Table(branchKept, (d, k) => d.branches(k))
  val gates: Table[String, java.lang.Boolean] =
    Table(gateKept, (d, k) => d.gates(k))
  val viewerBranches: Kind[NodeId] = Kind(branchKept, (d, k) => d.branches(k))
  val viewerSets: Kind[SetId] = Kind(always, (d, k) => d.sets(k))
  val viewerGates: Kind[(String, NodeId)] =
    Kind(k => gateKept(k._1), (d, k) => d.gates(k._1))

  // The last two versions asked for, so readers of one share its log scans and
  // signal values: the step makes the next while readers still read the last.
  private val recent = new AtomicReference[List[Version]](Nil)

  /** `store`'s version, the same for every reader of it. */
  def at(store: StoreState): Shared = {
    val held = recent.get.nn
    held.find(_.isOf(store)) match
      case Some(v) => v.shared
      case None    => keep(new Version(this, store)).shared
  }

  // Not `updateAndGet`: its function captures `store` and `made`, one more
  // object per version.
  @annotation.tailrec
  private def keep(made: Version): Version = {
    val held = recent.get.nn
    held.find(_.isOf(made.store)) match
      case Some(v)                                                        => v
      case None if held.sizeIs < 2 || held.exists(_.number < made.number) =>
        if (recent.compareAndSet(held, newestTwo(made, held))) made
        else keep(made)
      case None => made
  }

  /** `frame`'s version. `dirty` is what the frame's keys dirty, which the
    * version's first check against its own number need not work out again: on
    * `publishSet` that second join was 2.5 KB a frame.
    */
  def advance(frame: Frame, dirty: Shared.Dirty): Shared = {
    val next = at(frame.state)
    if (frame.keys.nonEmpty) next.here.seed(next.version - 1, dirty)
    next
  }
}

private[runtime] object Decided {

  /** A decision and the numbers it holds over: made at `from`, and checked
    * against the log up to [[checked]]. Raised by any reader that checked
    * further; a racing lower write only loses what that reader learned.
    */
  final class Kept[V](val value: V, val from: Long) {
    @volatile private var upTo: Long = from

    def checked: Long = upTo

    def reach(n: Long): Unit = if (n > upTo) upTo = n
  }

  /** One kind of decision. `reusable` says whether one may hold past the
    * version it was made at; `dirtied` whether a set of stale decisions names
    * it.
    */
  sealed class Kind[K](
      val reusable: K => Boolean,
      val dirtied: (Shared.Dirty, K) => Boolean
  )

  /** A kind of the dashboard's decisions, one entry per decision. */
  final class Table[K, V](
      reusable: K => Boolean,
      dirtied: (Shared.Dirty, K) => Boolean
  ) extends Kind[K](reusable, dirtied) {
    // Made on the first keep: a `Shared.of` per node (`wireTick`) builds seven
    // tables, most never filled.
    @volatile private var held: ConcurrentHashMap[K, Kept[V]] | Null = null

    private def kept: ConcurrentHashMap[K, Kept[V]] = {
      val m = held
      if (m != null) m.nn
      else
        synchronized {
          if (held == null) held = new ConcurrentHashMap[K, Kept[V]]()
          held.nn
        }
    }

    def get(k: K, at: Version): Option[V] = {
      val m = held
      val e = if (m == null) null else m.nn.get(k)
      if (e != null && at.holds(this, k, e.nn)) Some(e.nn.value) else None
    }

    // Not `compute`: a derivation that asks for another key in the same table
    // (a group's member, under a `limit`) throws "Recursive update".
    def once(k: K, at: Version)(derive: => V): V =
      keep(k, new Kept(derive, at.number), at)

    /** What every reader of `at` gets: a decision another kept first, when it
      * holds there, so two readers of one version agree.
      */
    @annotation.tailrec
    private def keep(k: K, made: Kept[V], at: Version): V = {
      val m = kept
      val was = m.get(k)
      if (was == null)
        if (m.putIfAbsent(k, made) == null) made.value
        else keep(k, made, at)
      else if (at.holds(this, k, was.nn)) was.nn.value
      else if (was.nn.from < made.from)
        if (m.replace(k, was.nn, made)) made.value
        else keep(k, made, at)
      else made.value
    }
  }

  /** One store version as its readers see it: its log, and what they share for
    * it alone.
    */
  final class Version(val decided: Decided, val store: StoreState) {
    def number: Long = store.version

    val shared: Shared = new Shared(store.entities, number, this, null, null)

    val signals = new ConcurrentHashMap[NodeId, Map[SignalId, SlotValue]]()

    // By the number a decision was checked to: the decisions the keys logged
    // since then dirty. Most readers ask with the same one or two. Not a map:
    // a boxed key and a capturing lambda on every read cost `publish` 9 KB a
    // frame.
    @volatile private var since: List[Since] = Nil

    // The version too: a fetch's tick moves it over the same entities.
    def isOf(s: StoreState): Boolean =
      (s.entities eq store.entities) && s.version == number

    def holds[K](t: Kind[K], k: K, e: Kept[?]): Boolean =
      if (e.from == number) true
      else if (e.from > number || !t.reusable(k)) false
      else if (number <= e.checked) true
      else if (t.dirtied(dirtySince(e.checked), k)) false
      else {
        e.reach(number)
        true
      }

    private def dirtySince(checked: Long): Shared.Dirty = {
      val found = find(since, checked)
      if (found != null) found.nn
      else {
        val d = decided.dirtiedBy(store.log.since(checked + 1))
        seed(checked, d)
        d
      }
    }

    /** What the keys logged after `checked` dirty, known already. */
    def seed(checked: Long, dirty: Shared.Dirty): Unit = {
      val held = since
      // A racing reader's entry may be lost: it is only made again.
      if (find(held, checked) == null)
        since = (Since(checked, dirty) :: held).take(4)
    }

    @annotation.tailrec
    private def find(l: List[Since], checked: Long): Shared.Dirty | Null =
      l match
        case s :: rest =>
          if (s.checked == checked) s.dirty else find(rest, checked)
        case Nil => null
  }

  private final class Since(val checked: Long, val dirty: Shared.Dirty)

  /** `made` among `held` (newest first, at most two), the newest two. */
  private def newestTwo(made: Version, held: List[Version]): List[Version] =
    held match
      case a :: b :: _ =>
        if (made.number >= a.number) made :: a :: Nil
        else if (made.number >= b.number) a :: made :: Nil
        else held
      case a :: Nil =>
        if (made.number >= a.number) made :: held else a :: made :: Nil
      case Nil => made :: Nil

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
