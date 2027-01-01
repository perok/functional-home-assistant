package fh.view.history

import api.homeassistant.ws.domain.StatisticsPeriod
import cats.effect.IO
import fh.view.fetch.{FetchRequest, Provider}
import fh.view.model.{Choice, FetchTemplate, Gives}
import io.circe.derivation.{Configuration, ConfiguredEncoder}
import io.circe.syntax.*
import io.circe.{Encoder, Json}
import io.github.iltotore.iron.circe.given
import org.typelevel.log4cats.noop.NoOpLogger

import java.time.Instant

/** A question to `history`, as `providers/history.pkl` writes it. */
private object Question {
  private given Encoder[StatisticsPeriod] = Encoder[String].contramap(_.wire)
  private given Encoder[Window] = ConfiguredEncoder.derived[Window](using
    Configuration.default.withDiscriminator("kind")
  )

  def write(entity: String, window: Window): Json =
    Json.obj("entity" -> entity.asJson, "window" -> window.asJson)

  def read(name: String, input: Json): Option[(String, Window)] =
    Option.when(name == "series")(input).flatMap {
      _.as[HistoryProvider.Question].toOption.map(q => q.entity -> q.window)
    }
}

object HistoryRequest {
  def apply(entity: String, window: Window): FetchRequest =
    FetchRequest("history", "series", Question.write(entity, window))

  def unapply(r: FetchRequest): Option[(String, Window)] =
    Question.read(r.name, r.input)
}

object HistoryFetch {
  def apply(entity: String, window: Choice[Window]): FetchTemplate =
    FetchTemplate(
      "history",
      "series",
      window.map(Question.write(entity, _)),
      Gives.Series,
      ofSession = false
    )
}

object Histories {

  /** The provider over `source`, as the server starts it. */
  def over(
      source: SeriesSource,
      now: IO[Instant] = IO.realTimeInstant
  ): Provider.Placed =
    Provider.Placed(
      HistoryProvider,
      HistoryProvider.instance(
        HistoryProvider.Needs(source, now, NoOpLogger[IO]),
        "history"
      )
    )
}
