package fh.view.build

import io.circe.Json

import scala.io.Source
import scala.util.Using

/** What `/edit` can add to a page (ADR 0037): the library's functions that
  * return a card, those of the workspace's own files, and the home's entities,
  * areas and floors.
  */
object CardCatalogue {

  private val Base = "fh-catalogue.pkl"

  private lazy val base: String =
    Using.resource(
      Source.fromInputStream(getClass.getResourceAsStream("catalogue.pkl"))
    )(_.mkString)

  /** Of `sources`, the workspace's modules as they are with what is unsaved. A
    * file of theirs that does not compile has nothing to offer.
    */
  def of(pkl: PklDraft, sources: PklDraft.Sources): Either[String, Json] = {
    val files = sources.keys.toList.filter(f => offers(sources(f))).sorted
    val own = files.zipWithIndex.map((file, i) => s"fh-own-$i.pkl" -> file)
    val all = sources ++ own.map((name, file) => name -> asked(file)) +
      (Base -> base)
    def eval(entries: List[String]) =
      pkl
        .eval(all, entries, keep = true)
        .map(step => entries.map(step.rendered(_).value))
    val names = own.map(_._1)
    eval(Base :: names)
      .orElse(
        eval(List(Base)).map(
          _ ++ names.flatMap(n => eval(List(n)).getOrElse(Nil))
        )
      )
      .map { found =>
        val cards =
          found.flatMap(_.hcursor.get[List[Json]]("cards").getOrElse(Nil))
        found.head.deepMerge(Json.obj("cards" -> Json.fromValues(cards)))
      }
  }

  /** One that amends another module is a page, or the library with the author's
    * defaults: its functions are that one's.
    */
  private def offers(text: String): Boolean =
    Amends.findFirstIn(text).isEmpty && text.contains("function")

  private val Amends = """(?m)^\s*amends\b""".r

  private def asked(file: String): String =
    s"""import "$Base" as catalogue
       |import ${PklDump.pklString(file)} as own
       |cards = catalogue.cardsOf(${PklDump.pklString(file)}, own)
       |""".stripMargin
}
