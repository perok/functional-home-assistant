package fh.view.fetch

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{NodeId, SlotRead, Step}

/** Every fetch a render reads, answered — a second snapshot beside the
  * `Map[String, EntityState]` one, resolved BEFORE the walk because a render is
  * a synchronous string build and answering is `IO`.
  *
  * TOTAL over what it was built for, so [[value]] cannot miss (architecture
  * §0): a read [[resolve]] could not answer holds [[Staged.failed]].
  *
  * It also carries this viewer's node variables, so a read is always resolved
  * against the values its answers were fetched for, and a slot reading one
  * (`Value.Var`) reads it from here. They are per render, not on a `NodePlan`,
  * which is shared across sessions.
  */
final class FetchSnapshot private (
    // By request and stage: a read's key names who asked, not the answer.
    private val answers: Map[FetchRequest, Map[Step.FetchStage, Staged]],
    private val vars: Map[NodeId, Map[String, String]]
) {

  def varsAt(node: NodeId): Map[String, String] =
    vars.getOrElse(node, Map.empty)

  def has(read: SlotRead): Boolean =
    answers.getOrElse(read.fetch, Map.empty).contains(read.stage)

  /** A decision run's rounds so far: its answers grow, its vars are none. */
  def ++(more: FetchSnapshot): FetchSnapshot =
    new FetchSnapshot(
      more.answers.foldLeft(answers) { case (m, (q, byStage)) =>
        m.updated(q, m.getOrElse(q, Map.empty) ++ byStage)
      },
      vars
    )

  def staged(read: SlotRead): Staged =
    answers
      .getOrElse(read.fetch, Map.empty)
      .getOrElse(
        read.stage,
        // A wiring bug (the caller resolved a different set), so loud.
        throw FHError.internal(
          s"render reads ${FetchSnapshot.describe(read)} but it was " +
            "not resolved for this render — the caller resolved a different " +
            "set, or none at all"
        )
      )
}

object FetchSnapshot {

  /** For a render that reads no fetch. Never a default argument. */
  val empty: FetchSnapshot = new FetchSnapshot(Map.empty, Map.empty)

  /** Answers already in hand. The whole map at once: a snapshot is never grown
    * during a walk.
    */
  def of(
      answers: Map[SlotRead, Staged],
      vars: Map[NodeId, Map[String, String]] = Map.empty
  ): FetchSnapshot = new FetchSnapshot(byRequest(answers), vars)

  private def byRequest(
      answers: Iterable[(SlotRead, Staged)]
  ): Map[FetchRequest, Map[Step.FetchStage, Staged]] =
    answers.foldLeft(Map.empty[FetchRequest, Map[Step.FetchStage, Staged]]) {
      case (m, (read, s)) =>
        m.updated(
          read.fetch,
          m.getOrElse(read.fetch, Map.empty).updated(read.stage, s)
        )
    }

  /** Answer every fetch a render needs, in parallel. A failure is that read's,
    * not the render's; the caches bound each wait.
    */
  def resolve(
      resolver: FetchResolver,
      reads: List[SlotRead],
      vars: Map[NodeId, Map[String, String]],
      identity: FetchIdentity
  ): IO[FetchSnapshot] = {
    val wanted = reads.distinct
    // Two levels: one call per FETCH, one drawing per (fetch, stage).
    for {
      answers <- wanted
        .groupMap(_.fetch)(_.key)
        .toList
        .parTraverse((q, keys) =>
          resolver.answer(identity, q, keys.distinct).attempt.map(q -> _)
        )
        .map(_.toMap)
      // Two reads differing by key alone are staged twice, from the cache.
      staged <- wanted.parTraverse { read =>
        answers(read.fetch)
          .liftTo[IO]
          .flatMap(resolver.stage(identity, read.fetch, read.stage, _))
          .attempt
          .map(s => read -> s.getOrElse(Staged.failed(read.stage)))
      }
    } yield new FetchSnapshot(byRequest(staged), vars)
  }

  private def describe(read: SlotRead): String = s"fetch '${read.fetch}'"
}
