package fh.view.runtime.render

import fh.view.model.ClientModule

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
    modules: List[ClientModule],
    colors: List[(String, String)],
    banners: String
) derives CanEqual {

  /** What the page's cursor echoes of it (ADR 0011). */
  lazy val patchHash: String = Renderer.fingerprint(this.toString)
}

private[runtime] object PageHead {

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
