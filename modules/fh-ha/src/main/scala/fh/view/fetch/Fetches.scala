package fh.view.fetch

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.history.{ChartDraw, ChartStage, History, Window}
import fh.view.model.{NodeId, Step}

import io.circe.Json

import scala.concurrent.duration.FiniteDuration

/** Who a fetch reads as — part of every provider cache key, because HA scopes
  * recorder data by user and a per-user provider must not share by omission.
  */
opaque type FetchIdentity = String

object FetchIdentity {

  val Instance: FetchIdentity = "instance"

  def user(id: String): FetchIdentity = s"user:$id"
}

/** What a provider answers with: data (never markup — that is the stage's), and
  * the version it became current at.
  *
  * The version is all the runtime knows of when an answer moves, and it is
  * meant only per question: the same version is the same data. WHEN it moves is
  * the provider's policy — history's is its bucket. It keys the resolver's
  * staged values, so one that moves every call is never shared.
  */
final case class Answer(version: Long, data: Json) derives CanEqual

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

/** Who answers a fetch. `ofSession`: each session an answer of its own
  * ([[SessionProvider]]), so whatever reads one is per viewer, as what reads a
  * variable is; else everyone alike.
  */
enum FetchProvider(val name: String, val ofSession: Boolean) derives CanEqual {
  case History extends FetchProvider("history", ofSession = false)
  case Draft extends FetchProvider("draft", ofSession = true)
}

/** A fetch as a provider answers it: decoded typed, with any node variable's
  * choice already made. A closed sum, not a registry: adding a provider is a
  * case here, an arm in [[FetchResolver]], a decoder on
  * `fh.view.model.FetchTemplate`, and a typed class in its component's Pkl
  * module.
  */
enum FetchRequest derives CanEqual {
  case History(entityId: String, window: Window)

  /** Of the text one session has unsaved, so its own instance answers
    * ([[SessionProvider]]).
    */
  case Draft(question: DraftQuestion)

  def provider: FetchProvider = this match
    case _: History => FetchProvider.History
    case _: Draft   => FetchProvider.Draft
}

/** What a page asks about the text its viewer has unsaved. */
enum DraftQuestion derives CanEqual {

  /** What can be done to the card whose first character stands there, both
    * counted from 1.
    */
  case Card(file: String, line: Int, column: Int)

  /** Which draft it is, and why neither the site nor its text is built. */
  case Build
}

object DraftQuestion {

  /** `<file>:<line>:<column>`, as a page posts it; a file's name may hold
    * anything.
    */
  def card(at: String): Option[DraftQuestion] = at match {
    case Place(file, line, column) =>
      (line.toIntOption, column.toIntOption).mapN(Card(file, _, _))
    case _ => None
  }

  /** Why `at` names no card. */
  def refused(at: String): Option[String] =
    Option.when(card(at).isEmpty)(s"'$at' is not <file>:<line>:<column>")

  private val Place = """(.+):(\d+):(\d+)""".r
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
  * PROVIDER, since when one moves is the provider's policy (a bucket, a push,
  * never). A staged value is cached HERE, for every stage and every provider
  * alike: a stage is a function of an answer, and a version names an answer, so
  * nothing about a provider has to be known to share one.
  */
final class FetchResolver private (
    history: History,
    chart: ChartDraw,
    staged: SharedCache[FetchResolver.StageKey, String],
    draft: Option[SessionProvider[DraftQuestion]]
) {
  import FetchResolver.StageKey

  /** As one session asks: what is shared, and its own `draft`. */
  def withDraft(draft: SessionProvider[DraftQuestion]): FetchResolver =
    new FetchResolver(history, chart, staged, Some(draft))

  /** `keys` are the declarations closed into `request`, which its provider
    * ticks.
    */
  def answer(
      identity: FetchIdentity,
      request: FetchRequest,
      keys: Iterable[FetchKey]
  ): IO[Answer] =
    request match {
      case FetchRequest.History(entityId, window) =>
        history.answer(identity, entityId, window, keys)
      case FetchRequest.Draft(question) =>
        draft
          .liftTo[IO](
            FHError(403, "the unsaved text is an admin's to ask about")
          )
          .flatMap(_.answer(question, keys))
    }

  /** Tells `rolled` of each key asked under as its answer is about to move, for
    * the providers' lives. A key nobody asks for again is not told of again
    * (ADR 0031).
    */
  def ticks(rolled: List[FetchKey] => IO[Unit]): IO[Unit] =
    history.ticks(rolled)

  def stage(
      identity: FetchIdentity,
      fetch: FetchRequest,
      stage: Step.FetchStage,
      answered: Answer
  ): IO[Staged] =
    // A session's has nobody to share it with, and would outlive it.
    (if (fetch.provider.ofSession) run(stage, answered.data)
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

object FetchResolver {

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
      onFailure: SharedCache.OnFailure[StageKey] = SharedCache.ignore
  ): IO[FetchResolver] =
    SharedCache
      .create[StageKey, String](
        (added, other) =>
          other.question != added.question || other.stage != added.stage,
        failureTtl,
        onFailure
      )
      .map(new FetchResolver(history, chart, _, None))
}
