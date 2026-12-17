package fh.view.runtime

import fh.view.runtime.Evaluator.Aggregate

/** A dashboard's aggregates, those reading no variable worked out by its step:
  * the ids present under each distinct `count()`, `any()`, `present()`, and
  * each `first()`'s leader. Only the candidates a frame touched are asked
  * again, and a key is logged only when the answer differs, so a value over one
  * is reached only then.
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

  /** A variable by its name alone, as a gate's is ([[Renderer]]'s). */
  lazy val staleByKey: List[(SourceKey, Shared.Dirty)] =
    numbered.toList
      .flatMap(a =>
        (a.fields.distinct.map(SourceKey.of) ++
          a.reads.toList.map(r => SourceKey.Fetch(r.key)).distinct ++
          variables
            .filter(k => a.variables.contains(k.name))
            .map(SourceKey.Var(_)))
          .map(_ -> a.number)
      )
      .groupMap(_._1)(_._2)
      .toList
      .map((k, ns) => k -> Shared.Dirty(aggregates = Shared.Numbers.of(ns)))

  // Key -> an aggregate, and the place of a candidate of its the key moves.
  private lazy val touchedBy: KeyIndex[List[(Int, Int)]] =
    KeyIndex.of(numbered.toList.flatMap {
      case a: Aggregate.Ids =>
        a.moved.toList.zipWithIndex.flatMap((reads, i) =>
          reads.map(r => SourceKey.of(r) -> List(a.number -> i))
        )
      case _: Aggregate.Leader => Nil
    })

  // A moved answer, or a variable it reads, can move any candidate.
  private def rolled(a: Aggregate, keys: Iterable[SourceKey]): Boolean =
    keys.exists {
      case SourceKey.Fetch(k) => a.reads.exists(_.key == k)
      case SourceKey.Var(k)   => a.variables.contains(k.name)
      case _                  => false
    }

  /** The step works out those numbered in `ns` at `next`
    * ([[Decided.Dense.derive]]). One reads only those numbered before it.
    */
  def derive(
      ns: Shared.Numbers,
      keys: Iterable[SourceKey],
      prev: Shared | Null,
      next: Shared,
      to: Changes
  ): Unit = {
    val here = next.here
    val kind = here.decided.aggregates
    kind.derive(ns, all, prev, next, to)(numbered(_).reads) { (n, was) =>
      val made =
        if (was == null) numbered(n).of(next.states, here)
        else this.next(n, was.nn, keys, !here.carried, next.states, here)
      kind.settle(n, was, made, to)
    }
  }

  /** Aggregate `n` after `was`, its owner's, moved by `keys`: the step's at a
    * frame, a session's since it held it. The ids are folded from the
    * candidates the keys touch, unless `whole` or a key moves any of them.
    */
  def next(
      n: Int,
      was: Aggregate.Value,
      keys: Iterable[SourceKey],
      whole: Boolean,
      states: Map[String, EntityState],
      in: Evaluator.Lookup
  ): Aggregate.Value =
    (numbered(n), was) match
      case (a: Aggregate.Ids, w: Aggregate.Present)
          if !whole && !rolled(a, keys) =>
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
      case (a, _) => a.of(states, in)
}
