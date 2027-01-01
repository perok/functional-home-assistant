package fh.view.runtime.render

import fh.view.runtime.decide.Stamp
import fh.view.model.{CardScript, JsModule, Dashboard}

import io.circe.Json

/** The stylesheet and the script every page of the site links, named by their
  * content (ADR 0020): each holds what every island's cards bring, so going to
  * another island needs nothing of the head. A pair per theme worn, which is
  * one, the site's, but for a dashboard pushed alone.
  */
private[runtime] final class SiteFiles private (
    // Oldest first.
    of: List[Stamp],
    val byTheme: Map[CompiledTheme, SiteFiles.Pair],
    val modules: List[JsModule],
    // By name, newest first: a page written before an edit asks for its own.
    kept: List[(String, String)]
) {

  /** These, where `renderers` are what they were made of; else made anew. Of
    * two cards of one name the newer renderer's is taken: they differ while an
    * edit is being installed, one dashboard at a time, and after a push of one
    * alone.
    */
  def over(renderers: List[Renderer]): SiteFiles = {
    val (fresh, known) =
      renderers.partition(r => !of.exists(_ eq r.generation))
    if (fresh.isEmpty && known.size == of.size) this
    else
      SiteFiles.make(
        known.sortBy(r => of.indexWhere(_ eq r.generation)) ++ fresh,
        kept
      )
  }

  def content(name: String): Option[String] =
    kept.collectFirst { case (`name`, body) => body }
}

private[runtime] object SiteFiles {

  final case class Pair(css: String, js: String)

  val empty: SiteFiles = new SiteFiles(Nil, Map.empty, Nil, Nil)

  /** Tens of kB each; an edit installs one dashboard at a time, so one of them
    * can make several.
    */
  private val Kept = 32

  private def make(
      renderers: List[Renderer],
      before: List[(String, String)]
  ): SiteFiles = {
    val dashboards = renderers.map(_.validated.ready)
    val cards = dashboards.flatMap(_.cards).toMap.toList.sortBy(_._1)
    // Document order is the cascade (ADR 0020).
    val base = dashboards.map(_.css).distinct
    val sheets = cards.map(_._2.css).distinct
    val scripts = Dashboard.cardScriptsOf(cards)
    val made = dashboards.map(_.theme).distinct.map { theme =>
      theme -> (
        named(
          "css",
          (theme.tokensCss :: base ::: sheets ::: List(theme.styles))
            .filter(_.nonEmpty)
            .mkString("\n")
        ),
        named("js", scriptSet(scripts ++ theme.setups))
      )
    }
    new SiteFiles(
      renderers.map(_.generation),
      made.map { case (theme, (css, js)) =>
        theme -> Pair(s"assets/${css._1}", s"assets/${js._1}")
      }.toMap,
      cards.flatMap(_._2.jsModules).distinct.sortBy(_.address),
      (made.flatMap { case (_, (css, js)) => List(css, js) } ++ before)
        .distinctBy(_._1)
        .take(Kept)
    )
  }

  private def named(ext: String, body: String): (String, String) =
    s"site-${Renderer.fingerprint(body)}.$ext" -> body

  /** The scripts as the set `fhScripts` (`shell.ts`) makes the page run. */
  def scriptSet(scripts: List[CardScript]): String =
    scripts
      .map(c =>
        s"[${Json.fromString(c.card).noSpaces},\"${Renderer
            .fingerprint(c.body)}\",function(){${c.body}\n}]"
      )
      .mkString("fhScripts([", ",", "]);")
}
