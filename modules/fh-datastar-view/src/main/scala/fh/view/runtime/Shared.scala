package fh.view.runtime

import fh.view.FHError
import fh.view.fetch.FetchSnapshot
import fh.view.history.Series
import fh.view.model.{NodeId, SignalId, SlotAsk, SlotRead, SlotValue, Step}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** What one state version decides, each thing once: which members a set holds
  * and in which clause, which branch a state group shows, and whether a
  * `valueWhile` holds. The pre-read, the walk, the render key and the paint ask
  * here, so they cannot disagree (pipeline doc §1a).
  *
  * Each decision has a scope from the build ([[Scope]]): one reading only state
  * and literals is the dashboard's, held by the slug's step from one snapshot
  * to the next ([[Decided]]); one reading a session's variables is that
  * session's, kept in its [[SessionDecisions]] by its owner and reached through
  * the [[Viewer]] this is [[viewing]] for. Asked with no viewer, a session's
  * decision raises. Each owner drops what its logs dirty as it moves on, so
  * whatever either holds holds here.
  *
  * One reading a fetch is made from the answers the store holds. With one
  * missing it is nobody's to keep, and made only inside a run
  * ([[Renderer.decide]]), from the run's answers; read [[asking]] one.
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

  /** What the step logged of the dashboard's picks and gates changing, up to
    * [[version]] ([[Renderer.step]]).
    */
  def derived: SourceLog = here.derived

  private def viewer: Viewer =
    if (viewedBy == null)
      throw FHError.internal(
        "a session's decision was asked with no viewer"
      )
    else viewedBy.nn

  /** The viewer's variables, by node. */
  def env: VarEnv = viewer.env

  /** A decision of this session's, kept under `k`: one worked out again is
    * settled against the one it dropped, which logs what changed
    * ([[Changes.logged]]). `null` while this run lacks an answer `fresh` needs.
    */
  private inline def mine[K, V <: AnyRef](
      v: Viewer,
      n: Int,
      k: K,
      kind: Decided.Dense[V],
      inline kept: Kept[K, V]
  )(inline keep: Kept[K, V] => Unit)(inline fresh: V | Null)(
      inline settle: (V | Null, V) => V
  ): V | Null = {
    val held = kept.now.getOrElse(k, null)
    if (held != null) held
    else {
      val f = fresh
      if (f == null) null
      else {
        val dropped = kept.was.getOrElse(k, null)
        val made = settle(if (dropped == null) null else dropped.value, f.nn)
        keep(kept.updated(k, made))
        if (!kind.reusable(n)) v.transient = true
        made
      }
    }
  }

  /** What the logs name after `at`, a session's numbers: the store's and the
    * session's own.
    */
  private def keysSince(at: Kept.Since, v: Viewer): List[SourceKey] = {
    val b = List.newBuilder[SourceKey]
    log.since(at.store + 1).foreach(b += _)
    v.own.since(at.log + 1).foreach(b += _)
    b.result()
  }

  /** Set `n`. One of the dashboard's is the step's ([[MemberGraph.derive]]): a
    * reader finding none (a snapshot no step made, or an answer missing) works
    * it out without keeping it. A session's folds the one it held with the keys
    * since it held (`fold`), as the step does; one it never held, dropped as
    * dirty, is logged whole.
    */
  def set(
      n: Int,
      scope: Scope,
      reads: Set[SlotRead],
      missing: => GroupMembers
  )(
      derive: Shared.Fetched => GroupMembers
  )(
      fold: (
          GroupMembers,
          Iterable[SourceKey],
          Shared.Fetched,
          Changes
      ) => GroupMembers
  ): GroupMembers =
    scope match
      case Scope.Shared =>
        val held = here.decided.sets.get(n, here)
        if (held != null) held
        else
          answered(reads) match
            case None    => missing
            case Some(f) =>
              run match
                case null          => derive(f)
                case r: Shared.Run => r.set(n)(derive(f))
      case Scope.Session(at) =>
        val v = viewer
        mine(v, n, n, here.decided.sets, v.sets)(v.sets = _)(
          answer(at, reads) { f =>
            val dropped = v.sets.was.getOrElse(n, null)
            if (dropped == null) derive(f)
            else fold(dropped.value, keysSince(dropped.since, v), f, v)
          }
        ) {
          case (null, fresh) =>
            if (v.dirty.sets.contains(n)) v.log(SourceKey.Set(n))
            fresh
          case (_, folded) => folded
        } match
          case null            => missing
          case m: GroupMembers => m

  /** Pick `n`'s case: the step's ([[PickGraph.derive]]) or the session's, as a
    * [[set]] is.
    */
  def branch(n: Int, scope: Scope)(
      derive: Shared.Fetched => Option[Int]
  ): Shared.Picked =
    scope match
      case Scope.Shared =>
        val held = here.decided.branches.get(n, here)
        if (held != null) held
        else Shared.Picked(derive(here))
      case Scope.Session(at) =>
        val v = viewer
        val kind = here.decided.branches
        mine(v, n, n, kind, v.branches)(v.branches = _)(
          Shared.Picked(derive(lookupAt(at, here)))
        )(kind.settle(n, _, _, v)).nn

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

  /** Whether the `valueWhile` numbered `n` holds at the slot's node `at`;
    * content shares a decision of the dashboard's, never a session's, whose
    * variables are those in scope at `at`. Kept as a [[branch]] is.
    */
  def gate(n: Int, at: NodeId, scope: Scope, reads: Set[SlotRead])(
      derive: Shared.Fetched => Boolean
  ): Shared.Gated =
    scope match
      case Scope.Shared =>
        val held = here.decided.gates.get(n, here)
        if (held != null) held
        else
          answered(reads).fold(Shared.Gated.no)(f => Shared.Gated(derive(f)))
      case Scope.Session(_) =>
        val v = viewer
        val kind = here.decided.gates
        mine(v, n, (n, at), kind, v.gates)(v.gates = _)(
          answer(at, reads)(f => Shared.Gated(derive(f)))
        )(kind.settle(n, _, _, v)) match
          case null            => Shared.Gated.no
          case g: Shared.Gated => g

  // `null` while this run lacks the answers.
  private def answer[V <: AnyRef](node: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => V
  ): V | Null =
    answered(reads) match
      case None    => null
      case Some(f) => derive(lookupAt(node, f))

  // The viewer's variables in scope at `at`, over `f`'s answers.
  private def lookupAt(at: NodeId, f: Shared.Fetched): Evaluator.Lookup = {
    val scope = viewer.env.getOrElse(at, Map.empty)
    new Evaluator.Lookup:
      def fetched(t: fh.view.model.FetchTemplate): Object = f.fetched(t)
      def variable(name: String): String | Null = Evaluator.held(scope, name)
      override def aggregate(n: Int): Evaluator.Aggregate.Value | Null =
        Shared.this.aggregate(n, at, this)
  }

  /** Aggregate `n` read at the node `at` through `in`: the step's, or the
    * viewer's, kept as a gate of its is ([[gate]]). `null` where neither holds
    * it, which works it out.
    */
  def aggregate(
      n: Int,
      at: NodeId,
      in: Evaluator.Lookup
  ): Evaluator.Aggregate.Value | Null = {
    val held = here.aggregate(n)
    val v = viewedBy
    if (held != null || v == null) held
    else
      here.decided.aggregateGraph match
        case g: AggregateGraph if g.session(n) != null =>
          val kind = here.decided.aggregates
          mine(v, n, (n, at), kind, v.aggregates)(v.aggregates = _) {
            val dropped = v.aggregates.was.getOrElse((n, at), null)
            if (dropped == null) g.session(n).nn.of(states, in)
            else
              g.next(
                n,
                dropped.value,
                keysSince(dropped.since, v),
                false,
                states,
                in
              )
          }(kind.settle(n, _, _, v))
        case _ => null
  }

  /** What a value at `at` reads of the viewer, no fetch among it. */
  def lookup(at: NodeId): Evaluator.Lookup = lookupAt(at, here)

  /** `reads`' answers, or `None` while this run lacks them: noted as needed, so
    * the walk reads what waits on them as not shown.
    */
  def answered(reads: Set[SlotRead]): Option[Shared.Fetched] =
    if (here.answers(reads)) Some(here)
    else
      run match
        case null =>
          throw FHError.internal(
            s"a decision reading ${reads.size} fetch(es) was reached outside a run"
          )
        case r: Shared.Run => r.answers(reads)
}

private[runtime] object Shared {

  type Fetched = Evaluator.Lookup

  /** A pick's case. Its owner logs it ([[SourceKey.Pick]]) only when one it
    * works out differs from the one before, so its host is filled only then.
    */
  final case class Picked(shows: Option[Int])

  /** A `valueWhile`'s value, logged as a [[Picked]] is ([[SourceKey.Gate]]): a
    * slot it gates reads its key, so one that came out the same reaches
    * nothing.
    */
  final case class Gated(holds: Boolean)

  object Gated {

    /** Stands in while a run lacks the answers; never kept. */
    val no: Gated = Gated(false)
  }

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
    private var sets = Map.empty[Int, GroupMembers]

    /** A set of the dashboard's the step could not work out, lacking an answer:
      * this run's, read once per member on a walk.
      */
    private[Shared] def set(n: Int)(derive: => GroupMembers): GroupMembers =
      sets.getOrElse(
        n, {
          val made = derive
          sets = sets.updated(n, made)
          made
        }
      )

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

  /** The decisions a change makes stale, of each kind by number; `orders`, the
    * sets among `sets` every candidate of which it can move (an order term, a
    * fetch, a variable), folded over every candidate.
    */
  final case class Dirty(
      sets: Numbers = Numbers.none,
      orders: Numbers = Numbers.none,
      branches: Numbers = Numbers.none,
      gates: Numbers = Numbers.none,
      aggregates: Numbers = Numbers.none
  ) {
    def ++(o: Dirty): Dirty =
      if (!o.nonEmpty) this
      else if (!nonEmpty) o
      else
        Dirty(
          sets | o.sets,
          orders | o.orders,
          branches | o.branches,
          gates | o.gates,
          aggregates | o.aggregates
        )

    def nonEmpty: Boolean =
      sets.nonEmpty || branches.nonEmpty || gates.nonEmpty ||
        aggregates.nonEmpty
  }

  object Dirty {
    val none: Dirty = Dirty()

    given cats.Monoid[Dirty] = cats.Monoid.instance(none, _ ++ _)
  }

  /** The branches and gates some key can mark dirty. Any other is kept only for
    * the version it was made at: a decision the index missed is decided again
    * rather than kept stale. Every set and member has its candidate.
    */
  final case class Marked(branches: Numbers, gates: Numbers)

  /** Build numbers, a bit each in 64-bit words: word `i` is the mask of
    * [[Decided.Dense]]'s chunk `i`, so a step drops a chunk's at once.
    */
  final class Numbers private (private val words: Array[Long]) {
    def isEmpty: Boolean = words.length == 0
    def nonEmpty: Boolean = !isEmpty

    def word(i: Int): Long = if (i < words.length) words(i) else 0L

    def contains(n: Int): Boolean = (word(n >>> 6) & (1L << n)) != 0L

    def |(o: Numbers): Numbers =
      if (o.isEmpty) this
      else if (isEmpty) o
      else {
        val w = new Array[Long](math.max(words.length, o.size))
        var i = 0
        while (i < w.length) { w(i) = word(i) | o.word(i); i += 1 }
        new Numbers(w)
      }

    def without(o: Numbers): Numbers =
      Numbers.of(
        0.until(words.length << 6).filter(n => contains(n) && !o.contains(n))
      )

    private def size: Int = words.length

    // Each number set, lowest first; only the set bits are visited.
    def foreach(f: Int => Unit): Unit = {
      var i = 0
      while (i < words.length) {
        var w = words(i)
        while (w != 0L) {
          f((i << 6) | java.lang.Long.numberOfTrailingZeros(w))
          w &= w - 1
        }
        i += 1
      }
    }
  }

  object Numbers {
    val none: Numbers = new Numbers(Array.emptyLongArray)

    /** Several joined: the first taken as it is, one array for the rest. */
    final class Join {
      private var first = none
      private var words: Array[Long] | Null = null

      def add(o: Numbers): Unit =
        if (o.isEmpty || (o eq first)) ()
        else if (first.isEmpty) first = o
        else {
          val w = words match
            case null =>
              val w =
                new Array[Long](math.max(first.words.length, o.words.length))
              System.arraycopy(first.words, 0, w, 0, first.words.length)
              w
            case w: Array[Long] if w.length < o.words.length =>
              java.util.Arrays.copyOf(w, o.words.length)
            case w: Array[Long] => w
          var i = 0
          while (i < o.words.length) { w(i) |= o.words(i); i += 1 }
          words = w
        }

      def result: Numbers = words match
        case null           => first
        case w: Array[Long] => new Numbers(w)
    }

    def of(ns: IterableOnce[Int]): Numbers = {
      val all = ns.iterator.toArray
      if (all.isEmpty) none
      else {
        val w = new Array[Long]((all.max >>> 6) + 1)
        all.foreach(n => w(n >>> 6) |= 1L << n)
        new Numbers(w)
      }
    }
  }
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
  * any. `transient`: some are kept for their version alone. `dirty`: those
  * dropped as dirty since a pull last worked them out again where shown
  * ([[Renderer.deriveSession]]).
  */
final class SessionDecisions private[runtime] (
    private[runtime] val stamp: AnyRef | Null,
    private[runtime] val logAt: Long,
    private[runtime] val storeAt: Long,
    private[runtime] val keptSets: Kept[Int, GroupMembers] = Kept.none,
    private[runtime] val keptBranches: Kept[Int, Shared.Picked] = Kept.none,
    private[runtime] val keptGates: Kept[(Int, NodeId), Shared.Gated] =
      Kept.none,
    private[runtime] val keptAggregates: SessionDecisions.Aggregates =
      Kept.none,
    private[runtime] val transient: Boolean = false,
    private[runtime] val dirty: Shared.Dirty = Shared.Dirty.none
) {
  private[runtime] def sets: Map[Int, GroupMembers] = keptSets.now
  private[runtime] def branches: Map[Int, Shared.Picked] = keptBranches.now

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
    val expire = moved && transient
    val at = Kept.Since(this.storeAt, this.logAt)
    def less[K, V <: AnyRef](kept: Kept[K, V], kind: Decided.Dense[V])(
        number: K => Int
    ): Kept[K, V] = {
      val gone = kind.dirtied(dirty)
      if (gone.isEmpty && !expire) kept
      else
        kept.dropping(at) { k =>
          val n = number(k)
          gone.contains(n) || (expire && !kind.reusable(n))
        }
    }
    val expired =
      if (!expire) Shared.Dirty.none
      else
        Shared.Dirty(gates =
          Shared.Numbers
            .of(
              keptGates.now.keysIterator.map(_._1).filterNot(by.gates.reusable)
            )
        )
    new SessionDecisions(
      stamp,
      logAt,
      storeAt,
      less(keptSets, by.sets)(identity),
      less(keptBranches, by.branches)(identity),
      less(keptGates, by.gates)(_._1),
      less(keptAggregates, by.aggregates)(_._1),
      transient && !moved,
      // Kept until a pull works them out: a step that only reads (a press)
      // leaves them to the next.
      this.dirty ++ dirty ++ expired
    )
  }
}

object SessionDecisions {

  /** By number, at each node reading one. */
  private[runtime] type Aggregates =
    Kept[(Int, NodeId), Evaluator.Aggregate.Value]

  val none: SessionDecisions = new SessionDecisions(null, 0L, 0L)

  private[runtime] def of(
      stamp: AnyRef,
      logAt: Long,
      storeAt: Long
  ): SessionDecisions = new SessionDecisions(stamp, logAt, storeAt)
}

/** One kind of a session's decisions: those that hold, and each dropped since
  * it was last made, with where it held, which a new one is folded from or
  * settled against. A key is in one or the other: one dropped twice before it
  * is made again keeps where it held first.
  */
private[runtime] final class Kept[K, V](
    val now: Map[K, V],
    val was: Map[K, Kept.Dropped[V]]
) {
  def updated(k: K, v: V): Kept[K, V] =
    Kept(now.updated(k, v), was.removed(k))

  /** Those `gone` names, dropped as they held at `at`. */
  def dropping(at: Kept.Since)(gone: K => Boolean): Kept[K, V] = {
    // Updated per one dropped, since few are: a filter rebuilds both maps on
    // every pull (RenderBench.viewerPull).
    var kept = now
    var dropped = was
    now.foreachEntry((k, v) =>
      if (gone(k)) {
        kept = kept.removed(k)
        dropped = dropped.updated(k, Kept.Dropped(v, at))
      }
    )
    if (kept eq now) this else Kept(kept, dropped)
  }
}

private[runtime] object Kept {
  def none[K, V]: Kept[K, V] = Kept(Map.empty, Map.empty)

  /** A session's numbers: the store's version and its own log's. */
  final case class Since(store: Long, log: Long)

  /** A decision dropped as it held at `since`: what the logs name after that is
    * what moved it.
    */
  final case class Dropped[V](value: V, since: Since)
}

/** What an owner's decisions changed at its number `at`, each under its own
  * key, newest first: the step's at a snapshot, or a session's at a pull.
  */
private[runtime] class Changes(val at: Long) {
  private var keys: List[SourceKey] = Nil

  def logged: List[SourceKey] = keys

  def log(k: SourceKey): Unit = keys = k :: keys
}

/** One step of a session's owner reading its decisions: its variables, and what
  * it holds, added to as the step decides. One thread at a time: a step runs
  * one walk after another. [[result]] is what the step leaves, and [[logged]]
  * what its owner logs, at `next` ([[SessionState.decided]]).
  */
private[runtime] final class Viewer(
    val env: VarEnv,
    held: SessionDecisions,
    next: Long = 0L,
    // The session's own log, which a dropped decision's keys are read from.
    val own: SourceLog = SourceLog.empty
) extends Changes(next) {
  private[runtime] var sets = held.keptSets
  private[runtime] var branches = held.keptBranches
  private[runtime] var gates = held.keptGates
  private[runtime] var aggregates = held.keptAggregates
  private[runtime] var transient = held.transient
  private[runtime] var dirty: Shared.Dirty = held.dirty

  def result: SessionDecisions =
    if (
      (sets eq held.keptSets) && (branches eq held.keptBranches) &&
      (gates eq held.keptGates) && (aggregates eq held.keptAggregates) &&
      (dirty eq held.dirty)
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
        aggregates,
        transient,
        dirty
      )
}

/** One dashboard's decisions, owned by its slug's step: each snapshot carries
  * those of the one before, less what its frame dirties, looked up in `stale`,
  * built from what each decision reads ([[advance]]). So every decision a
  * snapshot holds holds there, and a reader holding an older one is never shown
  * a newer one's. Every one is the step's, worked out before it is published
  * ([[Decided.Dense.derive]]); a reader only reads.
  *
  * Each decision is asked for by the number the build gave it, dense from 0 in
  * its kind, so a lookup is two array reads.
  */
private[runtime] final class Decided(
    marked: => Shared.Marked =
      Shared.Marked(Shared.Numbers.none, Shared.Numbers.none),
    stale: => KeyIndex[Shared.Dirty] = KeyIndex.empty[Shared.Dirty],
    carry: Boolean = true,
    // What works out an aggregate, the step's or a session's.
    val aggregateGraph: AggregateGraph | Null = null
) {
  import Decided.*

  /** Whether anything outlives the version it was made at. */
  def carries: Boolean = carry

  /** Whether one of `keys` moves every candidate of set `n`
    * ([[Shared.Dirty.orders]]).
    */
  def movesEvery(keys: Iterable[SourceKey], n: Int): Boolean = {
    val index = stale
    keys.exists { k =>
      val r = index.readersOrNull(k)
      r != null && r.orders.contains(n)
    }
  }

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

  private lazy val marks = marked

  val sets: Dense[GroupMembers] =
    Dense(0, carry, null, _.sets, SourceKey.Set(_), _ eq _)
  val branches: Dense[Shared.Picked] =
    Dense(
      1,
      carry,
      () => marks.branches,
      _.branches,
      SourceKey.Pick(_),
      _.shows == _.shows
    )
  val gates: Dense[Shared.Gated] =
    Dense(
      2,
      carry,
      () => marks.gates,
      _.gates,
      SourceKey.Gate(_),
      _.holds == _.holds
    )
  val aggregates: Dense[Evaluator.Aggregate.Value] =
    Dense(3, carry, null, _.aggregates, SourceKey.Aggregate(_), _.same(_))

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
    new Version(this, store, empty, null, SourceLog.empty).shared

  /** `frame`'s snapshot after `prev`'s, which this step made: what `prev` held
    * or the step wrote there, less what `dirty` names, which is what the log
    * names after `prev`, and `prev`'s derived log. A frame not after `prev`
    * carries nothing.
    */
  def advance(prev: Shared, frame: Frame, dirty: Shared.Dirty): Shared =
    if (frame.state.version <= prev.version) at(frame.state)
    else if (!carry)
      new Version(this, frame.state, empty, null, prev.derived).shared
    else {
      val next = prev.here.handed()
      val at = new Version(this, frame.state, next, dirty, prev.derived)
      sets.drop(prev.here, at, dirty)
      branches.drop(prev.here, at, dirty)
      gates.drop(prev.here, at, dirty)
      aggregates.drop(prev.here, at, dirty)
      at.shared
    }
}

private[runtime] object Decided {

  // 64 a chunk, so a chunk's drops are one word of a [[Shared.Numbers]].
  private val Bits = 6
  private val Width = 1 << Bits
  private val Low = Width - 1

  type Chunk = Array[AnyRef | Null]

  /** One kind's decisions at a snapshot, by number, in chunks of [[Width]]: the
    * chunks of the snapshot before it until this one differs, so a step copies
    * only what it changes.
    */
  type Chunks = Array[Chunk | Null]

  private val Kinds = 4
  private val noChunks: Chunks = new Array[Chunk | Null](0)

  private def empty: Array[Chunks] = Array.fill(Kinds)(noChunks)

  /** One kind of decision, both owners': its key, when a new one is the one
    * before (`same`), and the dashboard's table of it. `lasting`: those that
    * may hold past the version they were made at, null for all.
    */
  final class Dense[V <: AnyRef](
      slot: Int,
      carries: Boolean,
      lasting: (() => Shared.Numbers) | Null,
      val dirtied: Shared.Dirty => Shared.Numbers,
      key: Int => SourceKey,
      same: (V, V) => Boolean
  ) {
    def reusable(n: Int): Boolean =
      carries && (lasting == null || lasting.nn().contains(n))

    def get(n: Int, at: Version): V | Null = {
      val chunks = at.chunks(slot)
      val i = n >>> Bits
      val c = if (i >= chunks.length) null else chunks(i)
      (if (c == null) null else c(n & Low)) match
        case null => null
        // A slot holds its kind's values alone.
        case v: AnyRef => v.asInstanceOf[V] // scalafix:ok DisableSyntax
    }

    /** The step's `v` for `n` at `at`, written before it publishes `at`: only
      * the step writes.
      */
    def put(n: Int, at: Version, v: V): Unit = {
      at.owned(slot, n >>> Bits)(n & Low) = v
      if (!reusable(n)) at.brief |= 1 << slot
    }

    /** `fresh` for `n`, or `was` where it is the same; else its key is logged.
      */
    def settle(n: Int, was: V | Null, fresh: V, to: Changes): V =
      if (was != null && same(was.nn, fresh)) was.nn
      else {
        to.log(key(n))
        fresh
      }

    /** The step works out those of `ns` that are its own at `next`, before
      * publishing it. `make` settles each against `prev`'s, null where that
      * held none. One whose fetch has no answer held is left out and logged:
      * whoever shows it works it out for itself.
      */
    def derive(
        ns: Shared.Numbers,
        mine: Shared.Numbers,
        prev: Shared | Null,
        next: Shared,
        to: Changes
    )(reads: Int => Set[SlotRead])(make: (Int, V | Null) => V): Unit = {
      val here = next.here
      ns.foreach(n =>
        if (mine.contains(n))
          if (here.answers(reads(n)))
            put(n, here, make(n, if (prev == null) null else get(n, prev.here)))
          else to.log(key(n))
      )
    }

    /** `next`, handed what `from` held, less what `dirty` names and what held
      * at `from` alone.
      */
    def drop(from: Version, next: Version, dirty: Shared.Dirty): Unit = {
      val gone = dirtied(dirty)
      val brief = lasting != null && (from.brief & (1 << slot)) != 0
      if (gone.nonEmpty || brief) {
        val chunks = next.chunks(slot)
        var i = 0
        while (i < chunks.length) {
          val c = chunks(i)
          var bits = gone.word(i)
          if (brief) bits |= ~lasting.nn().word(i)
          if (c != null)
            while (bits != 0L) {
              val j = java.lang.Long.numberOfTrailingZeros(bits)
              if (c(j) != null) next.owned(slot, i)(j) = null
              bits &= bits - 1
            }
          i += 1
        }
      }
    }
  }

  /** One snapshot as its readers see it: its store state and log, what it
    * decides, and what they share for it alone. `dirty` is what its log names
    * after the one before it, when the step made it; `before`, the derived log
    * up to it. As a lookup, what a decision of the dashboard's reads besides
    * state: its aggregates.
    */
  final class Version(
      val decided: Decided,
      val store: StoreState,
      // By a kind's slot. Plain: only the step writes, before it publishes
      // this, and readers get it through the publishing reference.
      kinds: Array[Chunks],
      dirty: Shared.Dirty | Null,
      before: SourceLog
  ) extends Evaluator.Lookup {
    def number: Long = store.version

    def fetched(f: fh.view.model.FetchTemplate): Object =
      store.answers.getOrElse(SlotAsk(f, Step.Json).fixed.fetch, null) match
        case null          => Evaluator.unanswered.fetched(f)
        case a: HeldAnswer => a.points

    /** Whether it holds an answer to each of `reads`. */
    def answers(reads: Set[SlotRead]): Boolean =
      reads.isEmpty || reads.forall(r => store.answers.contains(r.fetch))
    def variable(name: String): String | Null =
      Evaluator.unanswered.variable(name)
    override def aggregate(n: Int): Evaluator.Aggregate.Value | Null =
      decided.aggregates.get(n, this)

    // Written by the step alone, before it publishes this ([[logged]]).
    private var derivedLog = before

    /** The step's log of what its sets, picks and gates changed. */
    def derived: SourceLog = derivedLog

    /** `keys` changed at this number: the step's, before it publishes. */
    private[runtime] def logged(keys: List[SourceKey]): Unit =
      derivedLog = derivedLog.written(keys, number)

    /** Whether the step made this from the snapshot before it, carrying it on.
      */
    def carried: Boolean = dirty != null

    val shared: Shared = new Shared(store.entities, number, this, null, null)

    // Which chunks of a kind are this snapshot's alone; null: none, nor the
    // array of them.
    private var own: Array[Array[Boolean] | Null] | Null = null

    // The kinds some of which hold for this snapshot alone, a bit each.
    private[Decided] var brief: Int = 0

    def chunks(slot: Int): Chunks = kinds(slot)

    /** What the next snapshot starts from, shared with it from here on. */
    private[Decided] def handed(): Array[Chunks] = {
      own = null
      kinds.clone
    }

    /** Chunk `i` of `slot`'s to write in, copied where another snapshot has it.
      */
    private[Decided] def owned(slot: Int, i: Int): Chunk = {
      val owns = own match
        case o: Array[Array[Boolean] | Null] => o
        case null                            =>
          val o = new Array[Array[Boolean] | Null](Kinds)
          own = o
          o
      val mine = owns(slot) match
        case o: Array[Boolean] if i < o.length => o
        case o                                 =>
          val have = kinds(slot).length
          val size = if (i < have) have else math.max(i + 1, have * 2)
          kinds(slot) = java.util.Arrays.copyOf(kinds(slot), size).nn
          val grown =
            if (o == null) new Array[Boolean](size)
            else java.util.Arrays.copyOf(o, size).nn
          owns(slot) = grown
          grown
      kinds(slot)(i) match
        case c: Chunk if mine(i) => c
        case c                   =>
          val fresh = if (c == null) new Chunk(Width) else c.clone
          kinds(slot)(i) = fresh
          mine(i) = true
          fresh
    }

    private val signalValues =
      new AtomicReference[
        ConcurrentHashMap[NodeId, Map[SignalId, SlotValue]] | Null
      ]

    def signals: ConcurrentHashMap[NodeId, Map[SignalId, SlotValue]] = {
      val m = signalValues.get
      if (m != null) m
      else {
        val _ = signalValues.compareAndSet(null, new ConcurrentHashMap(16))
        signalValues.get.nn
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
    private val sets = Shared.Numbers.Join()
    private val orders = Shared.Numbers.Join()
    private val branches = Shared.Numbers.Join()
    private val gates = Shared.Numbers.Join()
    private val aggregates = Shared.Numbers.Join()
    add(first)

    def add(r: Shared.Dirty): Unit = {
      sets.add(r.sets)
      orders.add(r.orders)
      branches.add(r.branches)
      gates.add(r.gates)
      aggregates.add(r.aggregates)
    }

    def result: Shared.Dirty =
      Shared.Dirty(
        sets.result,
        orders.result,
        branches.result,
        gates.result,
        aggregates.result
      )
  }
}

/** One viewer's, for one send, beside the [[Shared]] it was read against: the
  * answers to the slot fetches the send reads (which carry the viewer's node
  * variables).
  */
final case class Viewing(fragments: FetchSnapshot)
