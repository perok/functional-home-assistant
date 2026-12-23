package fh.view.history

import cats.effect.IO
import cats.syntax.all.*
import fh.view.fetch.{Answer, FetchIdentity, FetchKey, SharedCache}
import fs2.Stream
import fs2.concurrent.SignallingRef
import io.circe.syntax.*

import java.time.Instant
import scala.concurrent.duration.*

/** `bucket` is the window's floor of "now", so an entry expires by its bucket
  * rolling rather than by a timer. Identity is in the key because HA scopes
  * recorder data by user.
  */
final case class SeriesKey(
    identity: FetchIdentity,
    entityId: String,
    window: Window,
    bucket: Instant
) {
  def expiresAt: Instant = bucket.plusSeconds(window.bucket.toSeconds)
}

/** The `history` provider: one entity's readings over one window, fetched once
  * per bucket and shared by everyone who asks, answered as DATA: every row of a
  * raw read, every bucket of a statistics one. HA does the reducing, by the
  * period asked; only the raw rows a statistics window falls back to are
  * averaged here, since its history command reduces nothing.
  */
final class History private (
    source: SeriesSource,
    cache: SharedCache[SeriesKey, Answer],
    now: IO[Instant],
    asked: SignallingRef[IO, Map[FetchKey, Instant]]
) {

  /** The bucket is the version, and it works as one because the past is
    * immutable: two renders inside it read the same points. The clock is read
    * here rather than handed in, because a bucket is this provider's policy — a
    * provider whose data is pushed has no use for one.
    *
    * `keys` are the declarations asking: each is ticked when this bucket rolls
    * ([[ticks]]), so a request is what starts its key's ticks.
    */
  def answer(
      identity: FetchIdentity,
      entityId: String,
      window: Window,
      keys: Iterable[FetchKey]
  ): IO[Answer] =
    now.flatMap { asOf =>
      ask(keys, window.bucketOf(asOf).plusSeconds(window.bucket.toSeconds)) *>
        answerAt(identity, entityId, window, asOf)
    }

  // Only a key's first roll is kept: its tick forgets every request under it.
  // Read first, so an ask that changes nothing wakes no ticker.
  private def ask(keys: Iterable[FetchKey], rolls: Instant): IO[Unit] =
    asked.get.flatMap { m =>
      IO.whenA(keys.exists(k => !rollsBy(m, k, rolls)))(
        asked.update(m => keys.foldLeft(m)(earliest(rolls)))
      )
    }

  // Every chart pull asks, and almost always for a key already held.
  private def rollsBy(
      m: Map[FetchKey, Instant],
      k: FetchKey,
      rolls: Instant
  ): Boolean = {
    val r = m.getOrElse(k, null)
    r != null && !r.isAfter(rolls)
  }

  private def earliest(rolls: Instant)(
      m: Map[FetchKey, Instant],
      k: FetchKey
  ): Map[FetchKey, Instant] =
    m.updated(k, m.get(k).filter(_.isBefore(rolls)).getOrElse(rolls))

  /** Names each key once a bucket asked under it rolls, every key due at one
    * instant in one `changed`, without fetching, and forgets its requests: a
    * key nobody asks for again stops. Runs for the provider's life.
    */
  def ticks(changed: List[FetchKey] => IO[Unit]): IO[Unit] =
    asked.discrete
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
        asked
          .modify { m =>
            val (due, rest) = m.partition((_, r) => !r.isAfter(t))
            (rest, due.keys.toList)
          }
          // A tick that lost the race to another has nothing left to name.
          .flatMap(due => IO.whenA(due.nonEmpty)(changed(due)))
          .uncancelable
    }

  // Encoded once, on the fetch: re-encoding per ask was 5 µs a read, all of a
  // warm chart pull's cost over a plain one (`FetchBench.pullChart`).
  private[history] def answerAt(
      identity: FetchIdentity,
      entityId: String,
      window: Window,
      asOf: Instant
  ): IO[Answer] = {
    val bucket = window.bucketOf(asOf)
    cache.get(SeriesKey(identity, entityId, window, bucket))(
      fetch(entityId, window, asOf)
        .map(s => Answer(bucket.getEpochSecond, s.asJson))
    )
  }

  private[history] def series(
      identity: FetchIdentity,
      entityId: String,
      window: Window,
      asOf: Instant
  ): IO[Series] =
    answerAt(identity, entityId, window, asOf)
      .flatMap(_.data.as[Series].liftTo[IO])

  private[history] def keys: IO[Set[SeriesKey]] = cache.keys

  /** The newest bucket ends minutes before now, and `heldUntil` carries it
    * there, as HA's own chart does.
    */
  private def fetch(entityId: String, window: Window, asOf: Instant) = {
    val start = window.startAt(asOf)
    val raw = source.raw(start, asOf, entityId).map(Series.fromHistory)
    (window match {
      case Window.Raw(_)                          => raw
      case Window.Statistics(_, period, fallback) =>
        source
          .statistics(start, asOf, entityId, period)
          .map(Series.fromStatistics)
          .flatMap(s =>
            if (s.isEmpty && fallback)
              raw.map(rows =>
                if (rows.points.length > window.periods)
                  rows.averagedBy(period, asOf)
                else rows
              )
            else IO.pure(s)
          )
    })
      .map(_.heldUntil(asOf))
  }
}

object History {

  def create(
      source: SeriesSource,
      failureTtl: FiniteDuration = SharedCache.FailureTtl,
      onFailure: SharedCache.OnFailure[SeriesKey] = SharedCache.ignore,
      now: IO[Instant] = IO.realTimeInstant
  ): IO[History] =
    // Expiry is asked PER KEY: windows bucket at different sizes, and sweeping
    // by the newest key's bucket evicted live 30 d entries whenever a 1 h one
    // landed.
    (
      SharedCache
        .create[SeriesKey, Answer](
          (added, other) => other.expiresAt.isAfter(added.bucket),
          failureTtl,
          onFailure
        ),
      SignallingRef[IO].of(Map.empty[FetchKey, Instant])
    ).mapN(new History(source, _, now, _))
}
