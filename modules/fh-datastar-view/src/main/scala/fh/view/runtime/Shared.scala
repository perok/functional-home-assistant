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
import scala.jdk.CollectionConverters.*

/** What one state version decides, each thing once: which members a set holds
  * and in which clause, which branch a state group shows, and whether a
  * `valueWhile` holds. The pre-read, the walk, the render key and the paint ask
  * here, so they cannot disagree (pipeline doc §1a).
  *
  * A decision reading only state, fetches and literals is the same for every
  * viewer. One that also reads variables is made at the values they hold for
  * the viewer this is [[viewing]] for, and kept under them: viewers on equal
  * values share it, and asked with no viewer it raises.
  *
  * Decisions are kept once per dashboard, in [[Decided]], and checked against
  * this version's log when read.
  *
  * A decision that reads a fetch is made only inside a run
  * ([[Renderer.decide]]), from its answers; read [[asking]] one.
  */
private[runtime] final class Shared private[runtime] (
    val states: Map[String, EntityState],
    val version: Long,
    private[runtime] val here: Decided.Version,
    private val run: Shared.Run | Null,
    private val viewedBy: VarEnv | Null
) {

  /** The same decisions, made with `r`'s answers. */
  def asking(r: Shared.Run): Shared =
    new Shared(states, version, here, r, viewedBy)

  def viewing(env: VarEnv): Shared =
    new Shared(states, version, here, run, env)

  def viewer: VarEnv =
    if (viewedBy == null)
      throw FHError.internal(
        "a decision reading a variable was asked with no viewer"
      )
    else viewedBy.nn

  /** A pick's case read at the values of `names` in scope at `gid`; `derive`
    * reads them as variables.
    */
  def branchAt(gid: NodeId, names: List[String], reads: Set[SlotRead])(
      derive: Shared.Fetched => Option[Int]
  ): Option[Int] =
    decideAt(here.decided.viewerBranches, gid, gid, names, reads, None)(derive)

  /** As [[branchAt]], in scope at the set's node `at`. */
  def setAt(
      gid: SetId,
      at: NodeId,
      names: List[String],
      reads: Set[SlotRead],
      missing: => GroupMembers
  )(derive: Shared.Fetched => GroupMembers): GroupMembers =
    decideAt(here.decided.viewerSets, gid, at, names, reads, missing)(derive)

  private def decideAt[K, V](
      t: ByValues[K, V],
      k: K,
      at: NodeId,
      names: List[String],
      reads: Set[SlotRead],
      missing: => V
  )(derive: Shared.Fetched => V): V = {
    val scope = viewer.getOrElse(at, Map.empty)
    val values = names.map(n => scope.getOrElse(n, Evaluator.noVariable(n)))
    t.get(k, values, here) match
      case Some(v) => v
      case None    =>
        answered(reads) match
          case None    => missing
          case Some(f) =>
            val in = new Evaluator.Lookup:
              def fetched(t: fh.view.model.FetchTemplate): Object = f.fetched(t)
              def variable(name: String): String | Null =
                Evaluator.held(scope, name)
            t.once(k, at, names, values, here)(derive(in))
  }

  /** As [[branchAt]], in scope at the slot's node `at`. */
  def holdsAt(
      key: String,
      at: NodeId,
      names: List[String],
      reads: Set[SlotRead]
  )(derive: Shared.Fetched => Boolean): Boolean =
    decideAt(
      here.decided.viewerGates,
      key,
      at,
      names,
      reads,
      java.lang.Boolean.FALSE
    )(f => java.lang.Boolean.valueOf(derive(f))).booleanValue

  def set(gid: SetId, reads: Set[SlotRead], missing: => GroupMembers)(
      derive: Shared.Fetched => GroupMembers
  ): GroupMembers = decide(here.decided.sets, gid, reads, missing)(derive)

  /** Whether `gid`'s members are decided for this version, without deciding
    * them.
    */
  def madeSet(gid: SetId): Boolean = here.decided.sets.get(gid, here).isDefined

  def member(id: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => Option[Member]
  ): Option[Member] = decide(here.decided.members, id, reads, None)(derive)

  def branch(gid: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => Option[Int]
  ): Option[Int] = decide(here.decided.branches, gid, reads, None)(derive)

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

  def holds(key: String, reads: Set[SlotRead])(
      derive: Shared.Fetched => Boolean
  ): Boolean =
    decide(here.decided.gates, key, reads, java.lang.Boolean.FALSE)(f =>
      java.lang.Boolean.valueOf(derive(f))
    ).booleanValue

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

  /** The values live sessions hold, when they changed since the last step: an
    * entry no live session's values reach is dropped, which bounds the
    * per-values decisions by the sessions. `Unchanged` keeps every entry.
    */
  enum Live {
    case Unchanged
    case Now(envs: List[VarEnv])
  }
}

/** A [[Decided.Table]] of decisions kept per values: one entry per decision,
  * holding each values' answer, so a dirty decision drops every values at once.
  */
private[runtime] final class ByValues[K, V](
    reusable: K => Boolean,
    dirtied: (Shared.Dirty, K) => Boolean
) {
  private val table =
    new Decided.Table[K, ByValues.Entry[V]](reusable, dirtied)

  def get(k: K, values: List[String], here: Decided.Version): Option[V] =
    table.get(k, here).flatMap(e => Option(e.answers.get(values)).map(_.nn))

  def once(
      k: K,
      at: NodeId,
      names: List[String],
      values: List[String],
      here: Decided.Version
  )(derive: => V): V = {
    val e = table
      .get(k, here)
      .getOrElse(table.once(k, here)(new ByValues.Entry(at, names)))
    val v = derive
    val held = e.answers.putIfAbsent(values, v)
    if (held != null) held.nn else v
  }

  def prune(envs: List[VarEnv]): Unit =
    table.values.foreach { e =>
      val reached = envs.map { env =>
        val scope = env.getOrElse(e.at, Map.empty)
        e.names.map(scope.getOrElse(_, ""))
      }.toSet
      e.answers.keySet.removeIf(v => !reached(v))
    }
}

private[runtime] object ByValues {
  final class Entry[V](val at: NodeId, val names: List[String]) {
    val answers = new ConcurrentHashMap[List[String], V]()
  }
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
  val viewerBranches: ByValues[NodeId, Option[Int]] =
    ByValues(branchKept, (d, k) => d.branches(k))
  val viewerSets: ByValues[SetId, GroupMembers] =
    ByValues(always, (d, k) => d.sets(k))
  val viewerGates: ByValues[String, java.lang.Boolean] =
    ByValues(gateKept, (d, k) => d.gates(k))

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

  /** `frame`'s version, after dropping the per-values decisions no live session
    * reaches when `live` moved. `dirty` is what the frame's keys dirty, which
    * the version's first check against its own number need not work out again:
    * on `publishSet` that second join was 2.5 KB a frame.
    */
  def advance(frame: Frame, dirty: Shared.Dirty, live: Shared.Live): Shared = {
    live match
      case Shared.Live.Unchanged => ()
      case Shared.Live.Now(envs) =>
        viewerBranches.prune(envs)
        viewerSets.prune(envs)
        viewerGates.prune(envs)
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

  /** One kind of decision, one entry per decision. `reusable` says whether one
    * may hold past the version it was made at; `dirtied` whether a set of stale
    * decisions names it.
    */
  final class Table[K, V](
      val reusable: K => Boolean,
      val dirtied: (Shared.Dirty, K) => Boolean
  ) {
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

    def values: Iterator[V] = {
      val m = held
      if (m == null) Iterator.empty
      else m.nn.values.iterator.asScala.map(_.value)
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

    def holds[K](t: Table[K, ?], k: K, e: Kept[?]): Boolean =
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
