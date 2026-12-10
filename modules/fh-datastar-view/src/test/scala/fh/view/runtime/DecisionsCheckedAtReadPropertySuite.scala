package fh.view.runtime

import fh.view.model.NodeId
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** A kept decision is reused exactly when its version's log names none of its
  * keys after the number it was made at ([[Decided]]): over random runs of
  * changes and reads, some behind the newest version, every read returns what
  * deciding afresh would, and derives exactly when no kept decision holds.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class DecisionsCheckedAtReadPropertySuite extends HedgehogSuite {

  private val keyCount = 6

  private def key(i: Int): SourceKey = SourceKey.Entity(s"sensor.k$i")

  private def gid(d: Int): NodeId = NodeId.derived(s"g$d")

  private enum Op {
    case Change(keys: Set[Int])
    case Read(decision: Int, back: Int)
  }

  private val genKeys: Gen[Set[Int]] =
    Gen
      .int(Range.linear(0, keyCount - 1))
      .list(Range.linear(1, 3))
      .map(_.toSet)

  private def genOp(decisions: Int): Gen[Op] =
    Gen.frequency1(
      1 -> genKeys.map(Op.Change(_)),
      2 -> (for {
        d <- Gen.int(Range.linear(0, decisions - 1))
        back <- Gen.int(Range.linear(0, 2))
      } yield Op.Read(d, back))
    )

  /** `reads(d)` is what decision `d` reads; it decides to the last number at
    * which one of them changed, which only a decision made afresh knows.
    */
  private def run(reads: List[Set[Int]], ops: List[Op]): Result = {
    val decided = new Decided(
      Shared.Marked(_ => true, _ => true),
      KeyIndex.of(reads.zipWithIndex.flatMap { (ks, d) =>
        ks.toList.map(k => key(k) -> Shared.Dirty(branches = Set(gid(d))))
      })
    )
    // A store per version, its index the version.
    var stores = Vector(StoreState(Map.empty, 0L, SourceLog.empty))
    var changes = Vector.empty[(Long, Set[Int])]
    // The model: the number each kept decision was made at.
    var kept = Map.empty[Int, Long]
    val checks = List.newBuilder[Result]

    def lastChange(d: Int, v: Long): Int =
      changes
        .collect { case (n, ks) if n <= v && ks.exists(reads(d)) => n.toInt }
        .maxOption
        .getOrElse(-1)

    ops.foreach {
      case Op.Change(ks) =>
        val v = stores.size.toLong
        stores :+= StoreState(
          Map.empty,
          v,
          stores.last.log.written(ks.toList.map(key), v)
        )
        changes :+= (v -> ks)
      case Op.Read(d, back) =>
        val v = math.max(0, stores.size - 1 - back).toLong
        val holds =
          kept.get(d).exists(from => from <= v && lastChange(d, v) <= from)
        var derived = false
        val got =
          decided.at(stores(v.toInt)).branch(gid(d), Scope.Shared, Set.empty) {
            _ =>
              derived = true
              Some(lastChange(d, v))
          }
        if (!holds && kept.get(d).forall(_ < v)) kept += d -> v
        checks += (got ==== Some(lastChange(d, v)))
          .log(s"decision $d read at $v")
        checks += (derived ==== !holds).log(s"decision $d derived at $v")
    }
    Result.all(checks.result())
  }

  property(
    "a kept decision is reused exactly when nothing it reads changed since",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for {
      reads <- genKeys.list(Range.linear(1, 4)).forAll
      ops <- genOp(reads.size).list(Range.linear(1, 30)).forAll
    } yield run(reads, ops)
  }
}
