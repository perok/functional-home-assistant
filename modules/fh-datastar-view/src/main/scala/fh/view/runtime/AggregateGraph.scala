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

  // A moved answer can move any candidate.
  private def rolled(a: Aggregate, keys: Iterable[SourceKey]): Boolean =
    a.reads.nonEmpty &&
      a.reads.exists(r => keys.exists(_ == SourceKey.Fetch(r.key)))

  /** The step works out those numbered in `ns` at `next`, before publishing it:
    * the keys of those that differ from `prev`'s (null for a first snapshot,
    * which names none). One reads only those numbered before it. One whose
    * fetch has no answer held is left out and named: whoever shows it works it
    * out for itself.
    */
  def derive(
      ns: Shared.Numbers,
      keys: Iterable[SourceKey],
      prev: Shared | Null,
      next: Shared
  ): List[SourceKey] =
    if (ns.isEmpty) Nil
    else {
      val here = next.here
      val t = here.decided.aggregates
      lazy val touched: Map[Int, List[Int]] =
        keys.iterator
          .flatMap(k =>
            touchedBy.readersOrNull(k) match
              case null                 => Nil
              case ts: List[(Int, Int)] => ts
          )
          .toList
          .groupMap(_._1)(_._2)
      var changed: List[SourceKey] = Nil
      ns.foreach { n =>
        if (session(n) == null && !here.answers(numbered(n).reads)) {
          if (prev != null) changed = SourceKey.Aggregate(n) :: changed
        } else if (session(n) == null) {
          val was = if (prev == null) null else t.get(n, prev.here)
          val made = (numbered(n), was) match
            case (a: Aggregate.Ids, w: Aggregate.Present)
                if here.carried && !rolled(a, keys) =>
              val at = touched
                .getOrElse(n, Nil)
                .foldLeft(w.at)((at, i) =>
                  if (a.is(a.candidates(i), next.states, here)) at.incl(i)
                  else at.excl(i)
                )
              if (at == w.at) w else a.present(at)
            case (a, _) => a.of(next.states, here)
          val kept = if (was != null && made.same(was)) was else made
          t.put(n, here, kept)
          if (prev != null && !(kept eq was))
            changed = SourceKey.Aggregate(n) :: changed
        }
      }
      changed
    }
}
