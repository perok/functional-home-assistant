package fh.view.build.edit

import fh.view.build.{PklBuild, PklDraft, PklDump, SiteEvalCache}
import io.circe.syntax.*
import io.circe.{Codec, Json, parser}

import scala.io.Source
import scala.util.{Try, Using}

/** What the editor can add to a page (ADR 0037): the library's functions that
  * return a card or a tap, those of the workspace's own files, and the home's
  * entities, areas and floors.
  */
object CardCatalogue {

  private val Base = "fh-catalogue.pkl"

  private lazy val base: String =
    Using.resource(
      Source.fromInputStream(getClass.getResourceAsStream("catalogue.pkl"))
    )(_.mkString)

  /** One that was made, and of what. */
  final case class Kept(key: String, catalogue: Json) derives Codec.AsObject

  /** What a catalogue depends on: the library and the dump, by the checksums
    * they are resolved to, and the modules with functions or types of the
    * author's own. No page is, so an edit of one makes no other.
    */
  def key(workspace: os.Path, sources: PklDraft.Sources): String = {
    val pins = List("PklProject", "PklProject.deps.json")
      .map(workspace / _)
      .filter(os.isFile(_))
      .map(p => p.last -> os.read(p))
    val own = sources.toList.filterNot((_, text) => amends(text)).sorted
    val pkl = org.pkl.core.Release.current().version().toString
    SiteEvalCache.sha256(
      ((pkl -> base) :: pins ++ own).asJson.noSpaces.getBytes("UTF-8")
    )
  }

  // Workspaces may share a module cache.
  private def at(workspace: os.Path): (dir: os.Path, name: String) =
    (
      PklBuild.workspaceCacheDir(workspace) / "fh-catalogue",
      SiteEvalCache.sha256(workspace.toString.getBytes("UTF-8"))
    )

  def read(workspace: os.Path): Option[Kept] = {
    val (dir, name) = at(workspace)
    Try(os.read(dir / s"$name.json")).toOption
      .flatMap(parser.decode[Kept](_).toOption)
  }

  def write(workspace: os.Path, kept: Kept): Unit = {
    val (dir, name) = at(workspace)
    SiteEvalCache.put(dir, name, kept.asJson)
  }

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
        def all(of: String) =
          of -> Json.fromValues(
            found.flatMap(_.hcursor.get[List[Json]](of).getOrElse(Nil))
          )
        // Each has a name, by its class, for what can be called on its cards.
        found
          .reduce(_ deepMerge _)
          .deepMerge(
            Json.obj(all("cards"), all("taps"))
          )
      }
  }

  /** One that amends another module is a page, or the library with the author's
    * defaults: its functions are that one's.
    */
  private def offers(text: String): Boolean =
    !amends(text) && text.contains("function")

  private def amends(text: String): Boolean = Amends.findFirstIn(text).isDefined

  private val Amends = """(?m)^\s*amends\b""".r

  private def asked(file: String): String =
    s"""import "$Base" as catalogue
       |import ${PklDump.pklString(file)} as own
       |cards = catalogue.cardsOf(${PklDump.pklString(file)}, own)
       |taps = catalogue.tapsOf(${PklDump.pklString(file)}, own)
       |options = catalogue.optionsOf(own)
       |""".stripMargin
}
