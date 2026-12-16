package fh.view.runtime

import fh.view.FHError
import fh.view.fetch.FetchSnapshot
import fh.view.history.Series
import fh.view.model.{NodeId, SignalId, SlotAsk, SlotRead, SlotValue, Step}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicReference, AtomicReferenceArray}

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

  /** Set `n` ([[Decided.Sizes]]). One of the dashboard's is the step's
    * ([[MemberGraph.derive]]): a reader finding none (a snapshot no step made)
    * works it out without keeping it. A session's worked out again is compared
    * with the one it dropped (`changed`, at the session's next number), and
    * what changed logged ([[Viewer.logged]]); one it never held, dropped as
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
      changed: (GroupMembers, GroupMembers, Long) => (
          GroupMembers,
          List[SourceKey]
      )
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
        val held = v.sets.getOrElse(n, null)
        if (held != null) held
        else
          mine(at, reads)(derive) match
            case None        => missing
            case Some(fresh) =>
              val made = v.setsWas.getOrElse(n, null) match
                case null =>
                  if (v.dirty.sets.contains(n)) v.log(SourceKey.Set(n))
                  fresh
                case was: GroupMembers =>
                  val (kept, keys) = changed(was, fresh, v.next)
                  keys.foreach(v.log)
                  kept
              v.sets = v.sets.updated(n, made)
              made

  /** Pick `n`'s case. One of the dashboard's reading no fetch is the step's
    * ([[PickGraph.derive]]): a reader finding none (a snapshot no step made)
    * works it out without keeping it, so only the step writes one. A session's
    * is compared with the one it dropped, and only a different one is logged
    * ([[Viewer.logged]]).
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
        val held = v.branches.getOrElse(n, null)
        if (held != null) held
        else {
          val shows = derive(lookupAt(at, here))
          val made = v.was.getOrElse(n, null) match
            case was: Shared.Picked if was.shows == shows => was
            case _                                        =>
              v.log(SourceKey.Pick(n))
              Shared.Picked(shows)
          v.branches = v.branches.updated(n, made)
          if (!here.decided.branches.reusable(n)) v.transient = true
          made
        }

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
    * variables are those in scope at `at`. Kept by their owners as picks are
    * ([[branch]]).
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
        val k = (n, at)
        val held = v.gates.getOrElse(k, null)
        if (held != null) held
        else
          mine(at, reads)(derive) match
            case None        => Shared.Gated.no
            case Some(holds) =>
              val made = v.gatesWas.getOrElse(k, null) match
                case was: Shared.Gated if was.holds == holds => was
                case _                                       =>
                  v.log(SourceKey.Gate(n))
                  Shared.Gated(holds)
              v.gates = v.gates.updated(k, made)
              if (!here.decided.gates.reusable(n)) v.transient = true
              made

  // `None` while this run lacks the answers.
  private def mine[V](at: NodeId, reads: Set[SlotRead])(
      derive: Shared.Fetched => V
  ): Option[V] =
    answered(reads).map(f => derive(lookupAt(at, f)))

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
      here.decided.sessionAggregate(n) match
        case null                   => null
        case a: Evaluator.Aggregate =>
          val k = (n, at)
          val mine = v.aggregates.getOrElse(k, null)
          if (mine != null) mine
          else {
            val fresh = a.of(states, in)
            val was = v.aggregatesWas.getOrElse(k, null)
            val made =
              if (was != null && fresh.same(was)) was
              else {
                v.log(SourceKey.Aggregate(n))
                fresh
              }
            v.aggregates = v.aggregates.updated(k, made)
            made
          }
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
    * sets among `sets` whose order as a whole it moves, worked out whole.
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
  * any. `transient`: some are kept for their version alone. `was`, `gatesWas`
  * and `setsWas`: each pick, gate and set dropped since it was last made, what
  * a new one is compared with. `dirty`: the sets, picks and gates dropped as
  * dirty since a pull last worked them out again where shown
  * ([[Renderer.deriveSession]]).
  */
final class SessionDecisions private[runtime] (
    private[runtime] val stamp: AnyRef | Null,
    private[runtime] val logAt: Long,
    private[runtime] val storeAt: Long,
    private[runtime] val sets: Map[Int, GroupMembers],
    private[runtime] val branches: Map[Int, Shared.Picked],
    private[runtime] val gates: Map[(Int, NodeId), Shared.Gated],
    private[runtime] val transient: Boolean,
    private[runtime] val was: Map[Int, Shared.Picked],
    private[runtime] val gatesWas: Map[(Int, NodeId), Shared.Gated],
    private[runtime] val setsWas: Map[Int, GroupMembers] = Map.empty,
    private[runtime] val dirty: Shared.Dirty = Shared.Dirty.none,
    private[runtime] val aggregates: SessionDecisions.Aggregates = Map.empty,
    private[runtime] val aggregatesWas: SessionDecisions.Aggregates = Map.empty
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
      // Every set is compared with the one it had: worked out afresh, an
      // unchanged one logs nothing.
      new SessionDecisions(
        stamp,
        logAt,
        storeAt,
        Map.empty,
        Map.empty,
        Map.empty,
        false,
        Map.empty,
        Map.empty,
        setsWas ++ sets,
        this.dirty ++ dirty,
        Map.empty,
        aggregatesWas ++ aggregates
      )
    else {
      val expire = moved && transient
      // Updated per pick dropped, since few are: a filter rebuilds both maps
      // on every pull (RenderBench.viewerPull).
      var kept = branches
      var dropped = was
      if (expire || !dirty.branches.isEmpty)
        branches.foreach((k, v) =>
          if (
            (expire && !by.branches.reusable(k)) || dirty.branches.contains(k)
          ) {
            kept = kept.removed(k)
            dropped = dropped.updated(k, v)
          }
        )
      var keptGates = gates
      var droppedGates = gatesWas
      var expired: List[Int] = Nil
      if (expire || !dirty.gates.isEmpty)
        gates.foreach((k, v) =>
          if (
            (expire && !by.gates.reusable(k._1)) || dirty.gates.contains(k._1)
          ) {
            keptGates = keptGates.removed(k)
            droppedGates = droppedGates.updated(k, v)
            if (!dirty.gates.contains(k._1)) expired = k._1 :: expired
          }
        )
      var keptSets = sets
      var droppedSets = setsWas
      if (!dirty.sets.isEmpty)
        sets.foreach((k, v) =>
          if (dirty.sets.contains(k)) {
            keptSets = keptSets.removed(k)
            droppedSets = droppedSets.updated(k, v)
          }
        )
      var keptAggregates = aggregates
      var droppedAggregates = aggregatesWas
      if (!dirty.aggregates.isEmpty)
        aggregates.foreach((k, v) =>
          if (dirty.aggregates.contains(k._1)) {
            keptAggregates = keptAggregates.removed(k)
            droppedAggregates = droppedAggregates.updated(k, v)
          }
        )
      new SessionDecisions(
        stamp,
        logAt,
        storeAt,
        keptSets,
        kept,
        keptGates,
        transient && !moved,
        dropped,
        droppedGates,
        droppedSets,
        // Kept until a pull works them out: a step that only reads (a press)
        // leaves them to the next.
        this.dirty ++ (if (expired.isEmpty) dirty
                       else
                         dirty.copy(gates =
                           dirty.gates | Shared.Numbers.of(expired)
                         )),
        keptAggregates,
        droppedAggregates
      )
    }
  }
}

object SessionDecisions {

  /** By number, at each node reading one. */
  private[runtime] type Aggregates =
    Map[(Int, NodeId), Evaluator.Aggregate.Value]

  val none: SessionDecisions =
    new SessionDecisions(
      null,
      0L,
      0L,
      Map.empty,
      Map.empty,
      Map.empty,
      false,
      Map.empty,
      Map.empty
    )

  private[runtime] def of(
      stamp: AnyRef,
      logAt: Long,
      storeAt: Long,
      dirty: Shared.Dirty = Shared.Dirty.none
  ): SessionDecisions =
    new SessionDecisions(
      stamp,
      logAt,
      storeAt,
      Map.empty,
      Map.empty,
      Map.empty,
      false,
      Map.empty,
      Map.empty,
      dirty = dirty
    )
}

/** One step of a session's owner reading its decisions: its variables, and what
  * it holds, added to as the step decides. One thread at a time: a step runs
  * one walk after another. [[result]] is what the step leaves, and [[logged]]
  * what its owner logs ([[SessionState.decided]]).
  */
private[runtime] final class Viewer(
    val env: VarEnv,
    held: SessionDecisions,
    // The number its owner logs this step's changes at ([[SessionState.decided]]).
    private[runtime] val next: Long = 0L
) {
  private[runtime] var sets = held.sets
  private[runtime] var branches = held.branches
  private[runtime] var gates = held.gates
  private[runtime] var aggregates = held.aggregates
  private[runtime] def aggregatesWas: SessionDecisions.Aggregates =
    held.aggregatesWas
  private[runtime] var transient = held.transient
  private[runtime] def was: Map[Int, Shared.Picked] = held.was
  private[runtime] def gatesWas: Map[(Int, NodeId), Shared.Gated] =
    held.gatesWas
  private[runtime] def setsWas: Map[Int, GroupMembers] = held.setsWas
  private[runtime] var dirty: Shared.Dirty = held.dirty

  /** The sets, picks and gates this step made differ from the ones they
    * replaced, newest first.
    */
  private[runtime] var logged: List[SourceKey] = Nil

  private[runtime] def log(k: SourceKey): Unit = logged = k :: logged

  def result: SessionDecisions =
    if (
      (sets eq held.sets) && (branches eq held.branches) &&
      (gates eq held.gates) && (dirty eq held.dirty) &&
      (aggregates eq held.aggregates)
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
        transient,
        held.was,
        held.gatesWas,
        held.setsWas,
        dirty,
        aggregates,
        held.aggregatesWas
      )
}

/** One dashboard's decisions, owned by its slug's step: each snapshot carries
  * those of the one before, less what its frame dirties, looked up in `stale`,
  * built from what each decision reads ([[advance]]). So every decision a
  * snapshot holds holds there, and a reader holding an older one is never shown
  * a newer one's. Every one is the step's, worked out before it is published
  * ([[MemberGraph.derive]], [[PickGraph.derive]], [[Renderer.deriveGates]]); a
  * reader only reads.
  *
  * Each decision is asked for by the number the build gave it, dense from 0 in
  * its kind, so a lookup is two array reads; `sizes` is how many there are.
  */
private[runtime] final class Decided(
    marked: => Shared.Marked =
      Shared.Marked(Shared.Numbers.none, Shared.Numbers.none),
    stale: => KeyIndex[Shared.Dirty] = KeyIndex.empty[Shared.Dirty],
    carry: Boolean = true,
    sizes: => Decided.Sizes = Decided.Sizes.none,
    // Aggregate `n`, where it is a session's.
    val sessionAggregate: Int => Evaluator.Aggregate | Null = _ => null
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

  private lazy val marks = marked
  private lazy val sized = sizes

  val sets: Dense[GroupMembers] =
    Dense(_ => carry, _.sets, 0, () => sized.sets)
  val branches: Dense[Shared.Picked] =
    Dense(
      n => carry && marks.branches.contains(n),
      _.branches,
      1,
      () => sized.branches
    )
  val gates: Dense[Shared.Gated] =
    Dense(n => carry && marks.gates.contains(n), _.gates, 2, () => sized.gates)
  val aggregates: Dense[Evaluator.Aggregate.Value] =
    Dense(_ => carry, _.aggregates, 3, () => sized.aggregates)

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
    new Version(this, store, Held.nothing, null, SourceLog.empty).shared

  /** `frame`'s snapshot after `prev`'s, which this step made: what `prev` held
    * or the step wrote there, less what `dirty` names, which is what the log
    * names after `prev`, and `prev`'s derived log. A frame not after `prev`
    * carries nothing.
    */
  def advance(prev: Shared, frame: Frame, dirty: Shared.Dirty): Shared =
    if (frame.state.version <= prev.version) at(frame.state)
    else if (!carry)
      new Version(this, frame.state, Held.nothing, null, prev.derived).shared
    else {
      val from = prev.here
      val h = from.held
      val s = sets.carry(from, dirty.sets)
      val b = branches.carry(from, dirty.branches)
      val g = gates.carry(from, dirty.gates)
      val a = aggregates.carry(from, dirty.aggregates)
      val next =
        if (
          (s eq h.sets) && (b eq h.branches) && (g eq h.gates) &&
          (a eq h.aggregates)
        ) h
        else Held(s, b, g, a)
      new Version(this, frame.state, next, dirty, prev.derived).shared
    }
}

private[runtime] object Decided {

  /** What a snapshot carries in from the ones before it, each entry holding
    * there, by kind. Persistent, so a step shares what it does not change.
    */
  final case class Held(
      sets: Chunks,
      branches: Chunks,
      gates: Chunks,
      aggregates: Chunks
  )

  object Held {
    val nothing: Held = Held(null, null, null, null)
  }

  /** How many decisions of each kind the build numbered, in chunks: what the
    * step writes at a snapshot is kept in arrays that size, grown past it only
    * for a fixture that numbered none ([[Shared.of]]).
    */
  final case class Sizes(sets: Int, branches: Int, gates: Int, aggregates: Int)

  object Sizes {
    val none: Sizes = Sizes(0, 0, 0, 0)

    def numbered(
        sets: Int,
        branches: Int,
        gates: Int,
        aggregates: Int
    ): Sizes =
      Sizes(chunks(sets), chunks(branches), chunks(gates), chunks(aggregates))
  }

  // 64 a chunk, so a chunk's drops are one word of a [[Shared.Numbers]].
  private val Bits = 6
  private val Width = 1 << Bits
  private val Low = Width - 1

  private def chunks(size: Int): Int = (size + Low) >>> Bits

  /** Carried decisions by number, in chunks of [[Width]]: a snapshot shares the
    * chunks it does not change. Never written once published.
    */
  type Chunks = Array[Array[AnyRef | Null] | Null] | Null

  type Chunk = AtomicReferenceArray[AnyRef | Null]

  type Made = AtomicReferenceArray[Chunk | Null]

  /** One kind of the dashboard's decisions, by number. `reusable` says whether
    * one may hold past the version it was made at. What the step writes at a
    * snapshot is kept in its slot `made`, and only the reusable carried on.
    */
  final class Dense[V <: AnyRef](
      val reusable: Int => Boolean,
      in: Held => Chunks,
      made: Int,
      size: () => Int
  ) {
    def get(n: Int, at: Version): V | Null = {
      val i = n >>> Bits
      val held = in(at.held)
      val c = if (held == null || i >= held.length) null else held(i)
      val v = if (c == null) null else c(n & Low)
      if (v != null) kind(v)
      else {
        val m = at.madeOrNull(made)
        val mc = if (m == null || i >= m.length) null else m.get(i)
        val got = if (mc == null) null else mc.get(n & Low)
        if (got == null) null else kind(got)
      }
    }

    // Chunks hold this kind's values alone, erased to share one shape.
    private def kind(v: AnyRef): V =
      v.asInstanceOf[V] // scalafix:ok DisableSyntax

    /** The step's `v` for `n` at `at`, written before it publishes `at`: only
      * the step writes (principle 1).
      */
    def put(n: Int, at: Version, v: V): Unit =
      at.chunk(made, n >>> Bits, size()).set(n & Low, v)

    /** What `at` hands the next snapshot: what it carried in and its readers
      * made there, less `gone` and what holds at `at` alone. A chunk this
      * changes is copied and one left empty dropped; the rest are shared.
      */
    def carry(at: Version, gone: Shared.Numbers): Chunks = {
      val m = at.madeOrNull(made)
      val held = in(at.held)
      if (m == null && gone.isEmpty) held
      else {
        val heldCount = if (held == null) 0 else held.length
        val count = math.max(heldCount, if (m == null) 0 else m.length)
        var out: Array[Array[AnyRef | Null] | Null] | Null = null
        var i = 0
        while (i < count) {
          val hc = if (i < heldCount) held.nn(i) else null
          val mc = if (m == null || i >= m.length) null else m.get(i)
          val drop = gone.word(i)
          if (mc != null || (hc != null && drop != 0L)) {
            val next = merged(i, hc, mc, drop)
            if (!(next eq hc)) {
              if (out == null)
                out =
                  if (held == null) new Array(count)
                  else java.util.Arrays.copyOf(held, count)
              out.nn(i) = next
            }
          }
          i += 1
        }
        if (out == null) held else out
      }
    }

    // Chunk `i`: what it held, less `drop`, with what the step wrote that may
    // hold on. Held and made never share a number: the step writes only what
    // its frame dropped, or what is kept for one version.
    private def merged(
        i: Int,
        hc: Array[AnyRef | Null] | Null,
        mc: Chunk | Null,
        drop: Long
    ): Array[AnyRef | Null] | Null = {
      def at(j: Int): AnyRef | Null =
        if (((drop >>> j) & 1L) != 0L) null
        else {
          val h = if (hc == null) null else hc(j)
          if (h != null) h
          else if (mc == null) null
          else {
            val v = mc.get(j)
            if (v != null && reusable((i << Bits) | j)) v else null
          }
        }
      // Counted first, so a chunk the frame empties is never copied.
      var any = false
      var differs = false
      var j = 0
      while (j < Width) {
        val v = at(j)
        if (v != null) any = true
        if (!(v eq (if (hc == null) null else hc(j)))) differs = true
        j += 1
      }
      if (!any) null
      else if (!differs) hc
      else {
        val out = new Array[AnyRef | Null](Width)
        var k = 0
        while (k < Width) { out(k) = at(k); k += 1 }
        out
      }
    }
  }

  private val Kinds = 4

  /** One snapshot as its readers see it: its store state and log, what it
    * carries in, and what they share for it alone. `dirty` is what its log
    * names after the one before it, when the step made it; `before`, the
    * derived log up to it. As a lookup, what a decision of the dashboard's
    * reads besides state: its aggregates.
    */
  final class Version(
      val decided: Decided,
      val store: StoreState,
      val held: Held,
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

    // What the step wrote here, by a kind's slot: made on its first entry, as
    // most frames write none.
    private val made = new AtomicReferenceArray[Made | Null](Kinds)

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

    def madeOrNull(slot: Int): Made | Null = made.get(slot)

    /** Chunk `i` of `slot`'s, made on its first write. Chunks are made and the
      * array grown under this snapshot's lock alone, so no chunk is made twice
      * or lost to a copy; an entry is written lock-free.
      */
    def chunk(slot: Int, i: Int, size: Int): Chunk = {
      val m = madeOrNull(slot)
      val c = if (m == null || i >= m.length) null else m.get(i)
      if (c != null) c
      else
        synchronized {
          val top = madeOrNull(slot) match
            case t: Made if i < t.length => t
            case t                       =>
              val was = if (t == null) 0 else t.length
              val grown = new Made(math.max(size, math.max(i + 1, was * 2)))
              var k = 0
              while (k < was) { grown.set(k, t.nn.get(k)); k += 1 }
              made.set(slot, grown)
              grown
          top.get(i) match
            case null =>
              val fresh = new Chunk(Width)
              top.set(i, fresh)
              fresh
            case have: Chunk => have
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
