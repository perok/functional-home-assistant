package fh.view.runtime

import fh.view.model.NodeId
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** A kept decision is reused exactly when nothing it reads changed after it was
  * made, under both owners. The dashboard's: each snapshot of the step's chain
  * ([[Decided.advance]]) carries what the one before held or its readers made
  * there, less what its frame dirties, and a reader of an older snapshot sees
  * only that one's. A session's ([[Decided.held]]): what it holds less what the
  * store's log or its own names since. Over random runs of changes and reads,
  * every read returns what deciding afresh would, and derives exactly when the
  * model holds no kept decision.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class DecisionsCheckedAtReadPropertySuite extends HedgehogSuite {

  private val keyCount = 6

  private def key(i: Int): SourceKey = SourceKey.Entity(s"sensor.k$i")

  private def gid(d: Int): NodeId = NodeId.derived(s"g$d")

  private enum Op {
    // A store frame: the step's next snapshot.
    case Change(keys: Set[Int])
    // A read of the dashboard's decision at a snapshot `back` behind the newest.
    case Read(decision: Int, back: Int)
    // A change the session logs itself.
    case Own(keys: Set[Int])
    // A read of the session's decision at the newest snapshot.
    case Mine(decision: Int)
  }

  private val genKeys: Gen[Set[Int]] =
    Gen
      .int(Range.linear(0, keyCount - 1))
      .list(Range.linear(1, 3))
      .map(_.toSet)

  private def genOp(decisions: Int): Gen[Op] = {
    val decision = Gen.int(Range.linear(0, decisions - 1))
    Gen.frequency1(
      2 -> genKeys.map(Op.Change(_)),
      3 -> (for {
        d <- decision
        back <- Gen.int(Range.linear(0, 2))
      } yield Op.Read(d, back)),
      1 -> genKeys.map(Op.Own(_)),
      2 -> decision.map(Op.Mine(_))
    )
  }

  /** `reads(d)` is what decision `d` reads; it decides to the last numbers at
    * which one of them changed, which only a decision made afresh knows.
    */
  private def run(reads: List[Set[Int]], ops: List[Op]): Result = {
    val decided = new Decided(
      Shared
        .Marked(Shared.Numbers.of(0 until 64), Shared.Numbers.of(0 until 64)),
      KeyIndex.of(reads.zipWithIndex.flatMap { (ks, d) =>
        ks.toList.map(k =>
          key(k) -> Shared.Dirty(branches = Shared.Numbers.of(List(d)))
        )
      })
    )
    def dirties(d: Int, ks: Set[Int]): Boolean = ks.exists(reads(d))
    def last(changes: Vector[(Long, Set[Int])], d: Int, upTo: Long): Int =
      changes
        .collect { case (n, ks) if n <= upTo && dirties(d, ks) => n.toInt }
        .maxOption
        .getOrElse(-1)

    // The step's chain, its index the version, and the model: what each
    // snapshot carries and what its readers made there.
    var snaps = Vector(decided.at(StoreState(Map.empty, 0L, SourceLog.empty)))
    var changes = Vector.empty[(Long, Set[Int])]
    var carried = Vector(Set.empty[Int])
    var made = Vector(Set.empty[Int])

    // The session: its own log, what it holds, and the model of it.
    val stamp = new AnyRef
    var own = SourceLog.empty
    var ownChanges = Vector.empty[(Long, Set[Int])]
    var mine = SessionDecisions.of(stamp, 0L, 0L)
    var mineModel = Set.empty[Int]
    var mineAt = 0L
    var mineOwnAt = 0L

    val checks = List.newBuilder[Result]
    def check(got: Option[Int], want: Int, derived: Boolean, holds: Boolean)(
        what: String
    ): Unit = {
      checks += (got ==== Some(want)).log(what)
      checks += (derived ==== !holds).log(s"$what derived")
    }

    ops.foreach {
      case Op.Change(ks) =>
        val prev = snaps.last
        val v = snaps.size.toLong
        val logged = ks.toList.map(key)
        snaps :+= decided.advance(
          prev,
          Frame(
            Nil,
            StoreState(Map.empty, v, prev.log.written(logged, v)),
            logged
          ),
          decided.dirtiedBy(logged)
        )
        carried :+= (carried.last ++ made.last).filterNot(dirties(_, ks))
        made :+= Set.empty
        changes :+= (v -> ks)
      case Op.Read(d, back) =>
        val v = math.max(0, snaps.size - 1 - back)
        val holds = made(v)(d) || carried(v)(d)
        var derived = false
        // A first reader of the step's table, as sets and fetch-reading picks
        // still have one: the step's own picks keep theirs (PickGraph.derive).
        val here = snaps(v).here
        val got = decided.branches.get(d, here) match
          case null =>
            derived = true
            decided.branches
              .once(d, here)(
                Shared.Picked(Some(last(changes, d, v.toLong)), Reached(v, 0L))
              )
              .shows
          case p: Shared.Picked => p.shows
        if (!holds) made = made.updated(v, made(v) + d)
        check(got, last(changes, d, v.toLong), derived, holds)(
          s"the dashboard's $d read at $v"
        )
      case Op.Own(ks) =>
        val k = own.latest + 1
        own = own.written(ks.toList.map(key), k)
        ownChanges :+= (k -> ks)
      case Op.Mine(d) =>
        val at = snaps.last
        val v = new Viewer(
          Map.empty,
          decided.held(mine, stamp, own, at),
          Reached(at.version, own.latest)
        )
        mineModel = mineModel.filterNot(m =>
          changes.exists((n, ks) => n > mineAt && dirties(m, ks)) ||
            ownChanges.exists((n, ks) => n > mineOwnAt && dirties(m, ks))
        )
        mineAt = at.version
        mineOwnAt = own.latest
        val holds = mineModel(d)
        // Both numbers, so a decision kept past either log's change differs.
        val want = (last(changes, d, at.version) + 1) * 1000 +
          last(ownChanges, d, own.latest) + 1
        var derived = false
        val got =
          at.viewing(v)
            .branch(d, Scope.Session(gid(d)), Set.empty) { _ =>
              derived = true
              Some(want)
            }
            .shows
        mine = v.result
        if (!holds) mineModel += d
        check(got, want, derived, holds)(
          s"the session's $d read at ${at.version}"
        )
    }
    Result.all(checks.result())
  }

  property(
    "a kept decision is reused exactly when nothing it reads changed since, under both owners",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for {
      reads <- genKeys.list(Range.linear(1, 4)).forAll
      ops <- genOp(reads.size).list(Range.linear(1, 30)).forAll
    } yield run(reads, ops)
  }
}
