package fh.view.runtime.render

import cats.data.NonEmptyList
import fh.view.model.ClientModule

/** The one document head of a page, over the renderers of its parts, outermost
  * first. The theme and the title are the innermost's: the frame around it
  * wears the same theme and has no title.
  */
private[view] final class PageHead(parts: NonEmptyList[Renderer]) {

  val inner: Renderer = parts.last

  def reloadHash: String = inner.reloadHash

  /** Every part's, since each part's cards are in the one stylesheet. */
  val patchHash: String = parts.toList.map(_.patchHash).mkString("-")

  /** [[Renderer.styleTags]], the cards' css being every part's. */
  lazy val styleTags: List[String] =
    if (parts.tail.isEmpty) inner.styleTags
    else inner.styleTagsWith(parts.toList.flatMap(_.cardSheets))

  /** [[Renderer.scriptSet]], the cards' scripts being every part's. */
  lazy val scriptSet: String =
    if (parts.tail.isEmpty) inner.scriptSet
    else Renderer.scriptSet(entries)

  def inlineScripts: List[String] =
    Option.when(entries.nonEmpty)(scriptSet).toList

  private def entries: List[String] =
    parts.toList.flatMap(_.cardScripts).distinct ++ inner.themeScripts

  /** What any card of the page needs, painted yet or not. */
  lazy val modules: List[ClientModule] =
    parts.toList.flatMap(_.modules).distinct.sortBy(_.entry)
}

private[view] object PageHead {
  def of(renderer: Renderer): PageHead = PageHead(NonEmptyList.one(renderer))
}
