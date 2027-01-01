package fh.view.history

import cats.effect.{IO, Resource}
import fh.view.fetch.{Lives, Provider}
import fh.view.model.{Access, Gives}
import io.circe.Decoder
import org.typelevel.log4cats.Logger

import java.time.Instant

/** Home Assistant's recorder, one entity's readings over one window. */
object HistoryProvider extends Provider[HistoryProvider.Needs, History] {

  final case class Needs(
      source: SeriesSource,
      now: IO[Instant],
      log: Logger[IO]
  )

  final case class Question(entity: String, window: Window) derives Decoder

  val name = "history"

  val access: Access = Access.Public

  val lives: Lives = Lives.WithServer

  def start(needs: Needs, address: String): Resource[IO, History] =
    Resource.eval(
      History.create(
        needs.source,
        onFailure = (k, e) =>
          needs.log.warn(e)(
            s"history of ${k.entityId} over ${k.window.key} could not " +
              "be fetched; its charts show their error until a retry"
          ),
        now = needs.now
      )
    )

  override val fetches: List[Provider.Fetch[History]] = List(
    Provider.Fetch("series", Gives.Series, (_: Question).window.problem)(
      // The feed's own user reads for everyone.
      (h: History, q: Question) =>
        h.answer(FetchIdentity.Instance, q.entity, q.window)
    )
  )
}
