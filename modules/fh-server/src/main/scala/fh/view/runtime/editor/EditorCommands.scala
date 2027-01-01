package fh.view.runtime.editor

import cats.effect.IO
import fh.view.build.CardPlaces
import fh.view.build.edit.{CardEdits, NewCard}
import fh.view.fetch.Provider
import io.circe.syntax.*
import io.circe.{Decoder, Json}

/** What the editor does to a text it sends ([[CardEdits]]): the text is the
  * page's, and what is typed is on no disk, so nothing here is a draft's.
  */
private[runtime] final class EditorCommands(dashboardsDir: os.Path) {
  private val ownComponents: IO[Boolean] =
    IO.blocking(os.exists(dashboardsDir / NewCard.OwnComponents))
}

private[runtime] object EditorCommands {

  val all: List[Provider.Command[EditorCommands]] = List(
    Provider.Command("look")((_: EditorCommands, l: Looked) =>
      IO(CardEdits.of(l.text, l.item))
    ),
    edit("move")((_, m: Moved) =>
      IO(CardEdits.move(m.text, m.item, m.to, m.where))
    ),
    edit("add")((e, a: Added) =>
      e.ownComponents.map(CardEdits.add(a.text, a.to, a.where, a.card, _))
    ),
    edit("set")((e, c: Changed) =>
      e.ownComponents.map(
        CardEdits.set(c.text, c.item, c.option, c.index, c.arg, _)
      )
    ),
    edit("option")((e, c: Called) =>
      e.ownComponents.map(CardEdits.option(c.text, c.item, c.name, c.takes, _))
    )
  )

  private def edit[I: Decoder](name: String)(
      make: (EditorCommands, I) => IO[Either[String, CardEdits.Edit]]
  ): Provider.Command[EditorCommands] =
    Provider.Command(name)((e: EditorCommands, input: I) =>
      make(e, input).map(
        _.fold(
          why => Json.obj("why" -> why.asJson),
          made => Json.obj("edit" -> made.asJson)
        )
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
