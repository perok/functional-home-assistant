package fh.view.runtime.editor

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.build.{CardEdits, CardPlaces, NewCard}
import fh.view.fetch.EditorCommand
import io.circe.syntax.*
import io.circe.{Decoder, Json}

/** What the editor does to a text it sends ([[CardEdits]]): the text is the
  * page's, and what is typed is on no disk, so nothing here is a draft's.
  */
private[runtime] final class EditorCommands(dashboardsDir: os.Path) {
  import EditorCommands.*

  def run(command: EditorCommand.OfText, input: Json): IO[Json] =
    command match {
      case EditorCommand.Look =>
        read[Looked](input).map(l => CardEdits.of(l.text, l.item).asJson)
      case EditorCommand.Move =>
        of[Moved](input)(m => IO(CardEdits.move(m.text, m.item, m.to, m.where)))
      case EditorCommand.Add =>
        of[Added](input)(a =>
          ownComponents.map(CardEdits.add(a.text, a.to, a.where, a.card, _))
        )
      case EditorCommand.Set =>
        of[Changed](input)(c =>
          ownComponents.map(
            CardEdits.set(c.text, c.item, c.option, c.index, c.arg, _)
          )
        )
      case EditorCommand.Option =>
        of[Called](input)(c =>
          ownComponents.map(
            CardEdits.option(c.text, c.item, c.name, c.takes, _)
          )
        )
    }

  private val ownComponents: IO[Boolean] =
    IO.blocking(os.exists(dashboardsDir / NewCard.OwnComponents))
}

private[runtime] object EditorCommands {

  def read[A: Decoder](input: Json): IO[A] =
    input
      .as[A]
      .leftMap(e => FHError.badCondition(e.getMessage))
      .liftTo[IO]

  private def of[A: Decoder](input: Json)(
      edit: A => IO[Either[String, CardEdits.Edit]]
  ): IO[Json] =
    read[A](input)
      .flatMap(edit)
      .map(
        _.fold(
          why => Json.obj("why" -> why.asJson),
          made => Json.obj("edit" -> made.asJson)
        )
      )

  private final case class Looked(text: String, item: CardPlaces.Item)
      derives Decoder

  private final case class Moved(
      text: String,
      item: CardPlaces.Item,
      to: CardPlaces.Item,
      where: CardEdits.Where
  ) derives Decoder

  private final case class Added(
      text: String,
      to: CardPlaces.Item,
      where: CardEdits.Where,
      card: NewCard
  ) derives Decoder

  /** `option`: whose argument it is, where it is not the card's own
    * (`CardCall.options`).
    */
  private final case class Changed(
      text: String,
      item: CardPlaces.Item,
      option: Option[Int],
      index: Int,
      arg: NewCard.Arg
  ) derives Decoder

  private final case class Called(
      text: String,
      item: CardPlaces.Item,
      name: String,
      takes: List[NewCard.Arg]
  ) derives Decoder
}
