package fh.view.runtime.render

import fh.view.model.JsModule
import io.circe.Json

/** The document head a page has, over all its parts. Values, not renderers: a
  * session keeps the one its page was sent, and would pin a replaced dashboard.
  *
  * @param reloadHash
  *   [[Renderer.reloadHash]]; a patch puts the rest right
  * @param title
  *   the innermost part's, or its slug
  * @param sheets
  *   the theme's links, as served, as `deferred` is
  * @param site
  *   the site's own files ([[SiteFiles]]), its stylesheet the last linked
  * @param modules
  *   what any card of the site needs, on this page yet or not
  */
private[runtime] final case class PageHead(
    reloadHash: String,
    title: String,
    sheets: List[String],
    deferred: List[String],
    site: SiteFiles.Pair,
    modules: List[JsModule],
    colors: List[(String, String)],
    banners: String
) derives CanEqual {

  /** What the page's cursor echoes of it (ADR 0011). */
  lazy val patchHash: String = Renderer.fingerprint(this.toString)

  /** Over `leaving`, the head the page has, only the parts that differ; all of
    * them where it is unknown.
    */
  def change(leaving: Option[PageHead]): PageHead.Change = {
    def moved[A](part: PageHead => A): Boolean =
      leaving.forall(part(_) != part(this))
    PageHead.Change(
      Option.when(moved(_.headCall))(
        Patch.Written(Datastar.script(headCall))
      ),
      (if (moved(_.title)) PageHead.titleTag(title) else "") +
        (if (moved(_.banners)) banners else "")
    )
  }

  /** The whole [[change]], patched rather than reloaded so a slider mid-drag
    * and the scroll position survive.
    */
  def patches: Send = {
    val h = change(None)
    Send(html = h.call.toList :+ Patch.Morph(h.elements))
  }

  /** `fhHead` (`shell.ts`), and the modules, which load on their own. */
  private def headCall: String = {
    val args = List(
      Json.fromValues(sheets.map(Json.fromString)),
      Json.fromValues(deferred.map(Json.fromString)),
      Json.fromString(site.css),
      Json.fromString(site.js),
      Json.fromValues(
        colors
          .map((m, c) => Json.arr(Json.fromString(m), Json.fromString(c)))
      )
    )
    PageHead.importCalls(modules) +
      args.map(_.noSpaces).mkString("fhHead(", ", ", ");")
  }
}

private[runtime] object PageHead {

  val TitleId: String = "fh-title"

  def titleTag(title: String): String =
    s"""<title id="$TitleId">${Escape.html(title)}</title>"""

  /** A [[PageHead]] as patches: `fhHead` for the links, the script and the
    * colours, and the elements replaced by id (title, banners).
    */
  final case class Change(call: Option[Patch], elements: String)

  // The browser runs a module once however often it is imported.
  def importCalls(modules: List[JsModule]): String =
    modules.map(m => s"import('./${m.url}');").mkString

  /** Of a page whose last part is `inner`: the theme is every part's, being the
    * site's.
    */
  def apply(
      inner: Renderer,
      files: SiteFiles,
      rewrite: String => String
  ): PageHead =
    PageHead(
      inner.reloadHash,
      inner.title.getOrElse(inner.validated.ready.slug),
      inner.stylesheets.map(rewrite),
      inner.deferredStylesheets.map(rewrite),
      files.byTheme(inner.validated.ready.theme),
      files.modules,
      inner.themeColors,
      inner.bannersTag
    )
}
