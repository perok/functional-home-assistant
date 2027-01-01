package fh.view.fetch

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.history.{ChartDraw, ChartStage, History, Window}
import fh.view.model.{NodeId, Step}

import api.homeassistant.ws.domain.HaUser
import fh.view.model.Access
import fs2.concurrent.Signal
import io.circe.{Decoder, Json}

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/** Who a fetch reads as — part of every provider cache key, because HA scopes
  * recorder data by user and a per-user provider must not share by omission.
  */
opaque type FetchIdentity = String

object FetchIdentity {

  val Instance: FetchIdentity = "instance"

  def user(id: String): FetchIdentity = s"user:$id"
}

/** What a provider answers with: data (never markup — that is the stage's), the
  * version it became current at, and how long it is the newest.
  *
  * The version is meant only per question: the same version is the same data.
  * It keys the resolver's staged values, so one that moves every call is never
  * shared.
  */
final case class Answer(version: Long, data: Json, holds: Holds)

object Answer {

  /** What `signal` has now, until it has another. */
  def of(signal: Signal[IO, (Json, Long)]): IO[Answer] =
    signal.get.map((data, version) =>
      Answer(
        version,
        data,
        // By version, so a move before the wait begins ends it.
        Holds.While(signal.waitUntil(_._2 != version))
      )
    )
}

/** What reaches the walk: bytes, and the provider's version they were drawn
  * from. Together, so a version without bytes cannot enter the cache. With
  * `isLabel`, `value` is instead the text of the dashboard's `failedLabel`.
  */
final case class Staged(
    version: Long,
    value: String,
    isLabel: Boolean = false
) derives CanEqual

object Staged {

  /** Below every real version, so the first answer after a failure moves the
    * render key.
    */
  val FailedVersion: Long = -1L

  /** A read that could not be answered, in its own hole: one chart's error,
    * never the page's, in the form its reader takes: markup where a drawing
    * would be, data for a script. A constant, and never a viewer's.
    */
  def failed(stage: Step.FetchStage): Staged = stage match
    case Step.Json     => Staged(FailedVersion, """{"error":"unavailable"}""")
    case _: Step.Chart =>
      Staged(FailedVersion, "Chart unavailable", isLabel = true)
}

/** A fetch as a provider answers it, with any node variable's choice already
  * made.
  */
enum FetchRequest derives CanEqual {
  case History(entityId: String, window: Window)

  /** One of what a [[Provider]] declares. Each session has an instance of its
    * own, so whatever reads one is per viewer, as what reads a variable is.
    */
  case Asked(provider: String, name: String)

  def ofSession: Boolean = this match
    case _: History => false
    case _: Asked   => true
}

/** A command as a call declares it: one of what the [[Provider]] `provider`
  * has, which the build checks.
  */
final case class ProviderCommand(provider: String, name: String)
    derives CanEqual,
      Decoder {
  def key: String = s"$provider.$name"
}

/** A fetch as the dashboard declares it: the source key its answers are logged
  * under (ADR 0031), shared by every card, session and dashboard declaring it
  * alike.
  */
enum FetchKey derives CanEqual {

  /** Its window written down: the one request it can ask. */
  case Closed(request: FetchRequest)

  /** Its window chosen: the declaration's content, and each node variable it
    * reads named by its declaration, its value left free. A reader's values
    * close it into a request.
    */
  case Open(fetch: String, declarations: List[FetchKey.Declared])
}

object FetchKey {

  /** A variable reference resolved by the scoping rules (ADR 0033). The
    * dashboard is in it because a declarer's id is unique only within one.
    */
  final case class Declared(dashboard: String, declarer: NodeId, name: String)
      derives CanEqual
}

/** Answers fetches and runs stages. Two methods because they dedupe at
  * different levels: one call per fetch, one staged value per (fetch, stage).
  *
  * The two levels are cached by different owners. An answer is cached by its
  * PROVIDER, which also says how long it holds ([[Holds]]). A staged value is
  * cached HERE, for every stage and every provider alike: a stage is a function
  * of an answer, and a version names an answer, so nothing about a provider has
  * to be known to share one.
  */
final class Providers private (
    history: History,
    chart: ChartDraw,
    staged: SharedCache[Providers.StageKey, String],
    rolls: Rolls,
    own: Map[String, (Access, Running)],
    viewer: Option[HaUser]
) {
  import Providers.StageKey

  /** As one session asks: what is shared, and its `own` instances. */
  def withOwn(own: Map[String, (Access, Running)]): Providers =
    new Providers(history, chart, staged, rolls, own, viewer)

  /** Asked by `viewer`; by nobody until this says. */
  def as(viewer: Option[HaUser]): Providers =
    new Providers(history, chart, staged, rolls, own, viewer)

  /** `keys` are the declarations closed into `request`, told of once the answer
    * holds no more.
    */
  def answer(
      identity: FetchIdentity,
      request: FetchRequest,
      keys: Iterable[FetchKey]
  ): IO[Answer] =
    request match {
      case FetchRequest.History(entityId, window) =>
        rolls.watched(request, keys)(
          history.answer(identity, entityId, window)
        )
      case asked: FetchRequest.Asked =>
        instance(asked.provider).flatMap(_.answer(asked, keys))
    }

  /** Runs `command` once, for the session these are; what it gives back. */
  def run(command: ProviderCommand, input: Json): IO[Json] =
    instance(command.provider).flatMap(_.run(command.name, input))

  /** Who may ask is decided here alone, and before one is started. */
  private def instance(provider: String): IO[Running] =
    own
      .get(provider)
      .toRight(FHError.badCondition(s"this page has no provider '$provider'"))
      .flatMap((access, i) =>
        Either.cond(
          access.permits(viewer),
          i,
          FHError(
            403,
            if (access == Access.Admin) "only an admin may do that"
            else "you may not do that"
          )
        )
      )
      .liftTo[IO]

  /** [[Rolls.ticks]] of what is shared; a session's own tells that session. */
  def ticks(rolled: List[FetchKey] => IO[Unit]): IO[Unit] =
    rolls.ticks(rolled)

  def stage(
      identity: FetchIdentity,
      fetch: FetchRequest,
      stage: Step.FetchStage,
      answered: Answer
  ): IO[Staged] =
    // A session's has nobody to share it with, and would outlive it.
    (if (fetch.ofSession) run(stage, answered.data)
     else
       staged.get(StageKey((identity, fetch), stage, answered.version))(
         run(stage, answered.data)
       )).map(Staged(answered.version, _))

  private def run(stage: Step.FetchStage, data: Json): IO[String] =
    stage match
      case Step.Json         => IO(data.noSpaces)
      case Step.Chart(style) => ChartStage.draw(chart, style, data)

  private[fetch] def keys: IO[Set[StageKey]] = staged.keys
}

object Providers {

  /** Who asked, and what: identity is part of it because what a provider
    * answers may depend on who reads.
    */
  type Question = (FetchIdentity, FetchRequest)

  /** The question is in the key because a version alone does not name an answer
    * — two sensors over one window share a bucket. The stage carries every
    * style field: a 600px drawing served for a 300px ask is a squashed axis
    * rather than a visible error.
    */
  final case class StageKey(
      question: Question,
      stage: Step.FetchStage,
      version: Long
  )

  /** A staged value needs no expiry: it is replaced in place when its answer's
    * version moves.
    */
  def create(
      history: History,
      chart: ChartDraw = ChartStage.svg,
      failureTtl: FiniteDuration = SharedCache.FailureTtl,
      onFailure: SharedCache.OnFailure[StageKey] = SharedCache.ignore,
      now: IO[Instant] = IO.realTimeInstant
  ): Resource[IO, Providers] =
    (
      SharedCache
        .create[StageKey, String](
          (added, other) =>
            other.question != added.question || other.stage != added.stage,
          failureTtl,
          onFailure
        )
        .toResource,
      Rolls.create(now, failureTtl)
    )
      .mapN(new Providers(history, chart, _, _, Map.empty, None))
}
