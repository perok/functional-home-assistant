package fh.view.runtime

import fh.view.runtime.Evaluator.Aggregate

/** A dashboard's aggregates, those reading no variable worked out by its step:
  * the ids present under each distinct `count()`, `any()`, `present()`, and for
  * each `first()` those ids in order and their head, the leader. Only the
  * candidates a frame touched are asked again, and a key is logged only when
  * the answer differs, so a value over one is reached only then.
  */
private[runtime] final class AggregateGraph(
    numbered: Vector[Aggregate],
    variables: => Iterable[VarKey]
) {

  /** Aggregate `n`, where it is a session's. */
  def session(n: Int): Aggregate | Null =
    if (n < numbered.length && numbered(n).variables.nonEmpty) numbered(n)
    else null

  val all: Shared.Numbers = Shared.Numbers.of(
    numbered.indices.filter(session(_) == null)
  )

  /** What each key makes stale: a variable by its name alone, as a gate's is
    * ([[Renderer]]'s). A fetch's answer or a variable can move any candidate,
    * so those fold every one.
    */
  lazy val staleByKey: List[(SourceKey, Shared.Dirty)] =
    numbered.toList
      .flatMap(a =>
        a.fields.distinct.map(f => (SourceKey.of(f), false, a.number)) ++
          (a.reads.toList.map(r => SourceKey.Fetch(r.key)).distinct ++
            variables
              .filter(k => a.variables.contains(k.name))
              .map(SourceKey.Var(_))).map(k => (k, true, a.number))
      )
      .groupBy(_._1)
      .toList
      .map { (k, es) =>
        val ns = Shared.Numbers.of(es.map(_._3))
        k -> Shared.Dirty(
          aggregates = ns,
          wholeAggregates = Shared.Numbers.of(es.filter(_._2).map(_._3))
        )
      }

  // Key -> an aggregate, and the place of a candidate of its the key moves.
  private lazy val touchedBy: KeyIndex[List[(Int, Int)]] =
    KeyIndex.of(numbered.toList.flatMap { a =>
      val moved = a match
        case a: Aggregate.Ids     => a.moved
        case a: Aggregate.Ordered => a.moved
        case _: Aggregate.Leader  => Vector.empty
      moved.toList.zipWithIndex.flatMap((reads, i) =>
        reads.map(r => SourceKey.of(r) -> List(a.number -> i))
      )
    })

  /** The step works out those `dirty` names at `next`
    * ([[Decided.Dense.derive]]). One reads only those numbered before it.
    */
  def derive(
      dirty: Shared.Dirty,
      keys: Iterable[SourceKey],
      prev: Shared | Null,
      next: Shared,
      to: Changes
  ): Unit = {
    val here = next.here
    val kind = here.decided.aggregates
    kind.derive(dirty.aggregates, all, prev, next, to)(numbered(_).reads) {
      (n, was) =>
        val made =
          if (was == null) numbered(n).of(next.states, here)
          else
            this.next(
              n,
              was.nn,
              keys,
              !here.carried || dirty.wholeAggregates.contains(n),
              next.states,
              here
            )
        kind.settle(n, was, made, to)
    }
  }

  /** Aggregate `n` after `was`, its owner's, moved by `keys`: the step's at a
    * frame, a session's since it held it. The ids, and their order, are folded
    * from the candidates the keys touch, unless `whole` or a key moves every
    * one (`every`, a session's: the step's `whole` says it).
    */
  def next(
      n: Int,
      was: Aggregate.Value,
      keys: Iterable[SourceKey],
      whole: Boolean,
      states: Map[String, EntityState],
      in: Evaluator.Lookup,
      every: SourceKey => Boolean = _ => false
  ): Aggregate.Value =
    (numbered(n), was) match
      case (a: Aggregate.Ids, w: Aggregate.Present)
          if !whole && !keys.exists(every) =>
        var at = w.at
        keys.foreach { k =>
          val ts = touchedBy.readersOrNull(k)
          if (ts != null)
            ts.foreach((m, i) =>
              if (m == n)
                at =
                  if (a.is(a.candidates(i), states, in)) at.incl(i)
                  else at.excl(i)
            )
        }
        if (at == w.at) w else a.present(at)
      case (a: Aggregate.Ordered, w: Aggregate.InOrder)
          if !whole && !keys.exists(every) =>
        var touched = scala.collection.immutable.BitSet.empty
        keys.foreach { k =>
          val ts = touchedBy.readersOrNull(k)
          if (ts != null)
            ts.foreach((m, i) => if (m == n) touched = touched + i)
        }
        if (touched.isEmpty) w else a.folded(w, touched.toArray, states, in)
      case (a, _) => a.of(states, in)
}
