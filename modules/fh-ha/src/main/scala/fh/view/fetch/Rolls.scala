package fh.view.fetch

import cats.effect.std.Supervisor
import cats.effect.{IO, Ref, Resource}
import fs2.Stream
import fs2.concurrent.SignallingRef

import java.time.Instant
import scala.concurrent.duration.*

/** How long an [[Answer]] is the newest there is, which only its provider
  * knows.
  */
enum Holds {
  case Until(at: Instant)

  /** Until `moved` ends, which it must where the answer moved before it began.
    */
  case While(moved: IO[Unit])

  case Always
}

/** When the keys asked under are to be asked again (ADR 0031). An answer starts
  * its keys' rolls; a roll names the key and forgets it, so only what is asked
  * again keeps rolling. What waits ends with the [[Resource]] this came from.
  */
private[view] final class Rolls private (
    now: IO[Instant],
    due: SignallingRef[IO, Map[FetchKey, Instant]],
    waiting: Ref[IO, Map[(FetchRequest, Long), Set[FetchKey]]],
    supervisor: Supervisor[IO],
    failureTtl: FiniteDuration
) {

  /** `answer` to `request`, as `keys` ask it. A failed one holds as long as it
    * is remembered ([[SharedCache]]), or its keys would never be told of again.
    */
  def watched(request: FetchRequest, keys: Iterable[FetchKey])(
      answer: IO[Answer]
  ): IO[Answer] =
    answer
      .flatMap(held(request, keys, _, Some(answer)))
      .onError(_ =>
        now.flatMap(t => rollAt(keys, t.plusNanos(failureTtl.toNanos)))
      )

  // `again`: one whose time was up before it came is asked for once more, since
  // its keys would roll before the page that asked is there to be told. Once,
  // or a provider slower than its answers hold never answers.
  private def held(
      request: FetchRequest,
      keys: Iterable[FetchKey],
      a: Answer,
      again: Option[IO[Answer]]
  ): IO[Answer] =
    a.holds match {
      case Holds.Until(at) =>
        due.get.flatMap { m =>
          // It waits for its roll, so its time is not up: no clock to read.
          if (keys.forall(rollsBy(m, _, at))) IO.pure(a)
          else
            now.flatMap(t =>
              again
                .filterNot(_ => t.isBefore(at))
                .fold(rollAt(keys, at).as(a))(
                  _.flatMap(held(request, keys, _, None))
                )
            )
        }
      case Holds.While(moved) => await((request, a.version), keys, moved).as(a)
      case Holds.Always       => IO.pure(a)
    }

  // Only a key's first roll is kept: it forgets every request under it.
  private def rollAt(keys: Iterable[FetchKey], at: Instant): IO[Unit] =
    due.update(m => keys.foldLeft(m)(earliest(at)))

  // Every chart pull asks, and almost always for a key already held.
  private def rollsBy(
      m: Map[FetchKey, Instant],
      k: FetchKey,
      at: Instant
  ): Boolean = {
    val r = m.getOrElse(k, null)
    r != null && !r.isAfter(at)
  }

  private def earliest(at: Instant)(
      m: Map[FetchKey, Instant],
      k: FetchKey
  ): Map[FetchKey, Instant] =
    m.updated(k, m.get(k).filter(_.isBefore(at)).getOrElse(at))

  // One wait for each answer, however many ask.
  private def await(
      answer: (FetchRequest, Long),
      keys: Iterable[FetchKey],
      moved: IO[Unit]
  ): IO[Unit] =
    IO.whenA(keys.nonEmpty)(
      waiting
        .modify { m =>
          val waits = m.updated(answer, m.getOrElse(answer, Set.empty) ++ keys)
          val wait = moved *> waiting
            .modify(m => (m - answer, m.getOrElse(answer, Set.empty)))
            .flatMap(rollAt(_, Instant.MIN))
          (
            waits,
            IO.unlessA(m.contains(answer))(supervisor.supervise(wait).void)
          )
        }
        .flatten
        .uncancelable
    )

  /** Names each key once its answer holds no more, every key due at one instant
    * in one `changed`, without asking, and forgets it. Runs for the life of
    * what answers.
    */
  def ticks(changed: List[FetchKey] => IO[Unit]): IO[Unit] =
    due.discrete
      .switchMap(m =>
        if (m.isEmpty) Stream.empty
        else Stream.eval(tickAt(m.values.minBy(_.getEpochSecond), changed))
      )
      .compile
      .drain

  // `now` is read again after the sleep, so a stopped clock never ticks.
  private def tickAt(
      roll: Instant,
      changed: List[FetchKey] => IO[Unit]
  ): IO[Unit] =
    now.flatMap { t =>
      if (t.isBefore(roll))
        IO.sleep(java.time.Duration.between(t, roll).toNanos.nanos) *>
          tickAt(roll, changed)
      else
        // Whole: forgetting the requests wakes the stream, which would cancel
        // `changed`.
        due
          .modify { m =>
            val (over, rest) = m.partition((_, r) => !r.isAfter(t))
            (rest, over.keys.toList)
          }
          // A tick that lost the race to another has nothing left to name.
          .flatMap(over => IO.whenA(over.nonEmpty)(changed(over)))
          .uncancelable
    }
}

private[view] object Rolls {

  def create(
      now: IO[Instant] = IO.realTimeInstant,
      failureTtl: FiniteDuration = SharedCache.FailureTtl
  ): Resource[IO, Rolls] =
    for {
      supervisor <- Supervisor[IO]
      due <- SignallingRef[IO].of(Map.empty[FetchKey, Instant]).toResource
      waiting <- Ref[IO]
        .of(Map.empty[(FetchRequest, Long), Set[FetchKey]])
        .toResource
    } yield new Rolls(now, due, waiting, supervisor, failureTtl)
}
