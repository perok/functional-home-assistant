package fh.view.build

import cats.syntax.all.*
import fh.view.model.{Dashboard, SitePaths}

/** What each island owes where it stands: a page is one document in one theme,
  * so its islands share both (ADR 0002). `parsed` by name, one that did not
  * decode as why.
  */
private[view] final class PlacedIslands(
    parsed: Map[String, Either[String, Dashboard]],
    paths: SitePaths
) {

  def apply(name: String): Either[String, Dashboard] =
    for {
      d <- parsed(name)
      _ <- idsApart(d)
      dressed <- dressed(d)
    } yield dressed

  /** [[apply]], for one that replaces the served one alone. What it holds is
    * the site's to say, so one that holds any is refused.
    */
  def alone(name: String): Either[String, Dashboard] =
    parsed(name)
      .filterOrElse(
        d => !d.holdsIslands && !paths.holes.contains(name),
        s"'$name' holds other islands, which only the site names — push " +
          s"${Site.EntryFile}"
      )
      .flatMap(_ => apply(name))

  private def served(name: String): Option[Dashboard] =
    parsed.get(name).flatMap(_.toOption)

  /** No id of `d` reads as one of an island around or inside it, whose ids all
    * start with its name, nor as one of the frame's.
    */
  private def idsApart(d: Dashboard): Either[String, Unit] = {
    val others = paths.pages
      .filter(_.islands.exists(_ == d.slug))
      .flatMap(_.islands.toList)
      .distinct
      .filter(_ != d.slug)
      .flatMap(served)
      .filter(_.holdsIslands)
    val frames = Dashboard.FrameIdPrefix
    val asFrame = Option.when(d.holdsIslands && d.idPrefix.startsWith(frames))(
      s"it holds other islands, so every id in it starts with '${d.idPrefix}', " +
        s"and those in the site's frame start with '$frames' — set another " +
        "`name`; its key, and so its URL, stays"
    )
    asFrame
      .orElse(
        others.collectFirstSome(o =>
          d.index.all
            .map(d.index.id)
            .find(_.startsWith(o.idPrefix))
            .map(id =>
              s"its node id '$id' starts with '${o.idPrefix}', as every id in " +
                s"'${o.slug}' on the same page does — give one of the two " +
                "another `name`"
            )
        )
      )
      .toLeft(())
  }

  /** `d` in the theme its pages wear, which is the outermost island's to set:
    * one compiled island per name, so one theme for all the pages it is on.
    */
  private def dressed(d: Dashboard): Either[String, Dashboard] = {
    val outer = paths.outermost.getOrElse(d.slug, List(d.slug))
    val worn =
      outer.flatMap(o => served(o).map(o -> _.theme)).distinctBy(_._2)
    if (d.theme.nonEmpty && !outer.contains(d.slug))
      Left(
        "it sets a theme, but a page wears one, the outermost island's — " +
          s"set it on '${outer.head}'"
      )
    else
      worn match
        case (one, _) :: (other, _) :: _ =>
          Left(
            s"it is on the pages of '$one' and '$other', which wear " +
              "different themes — give one of them a copy with another `name`"
          )
        case List((_, theme)) if theme != d.theme =>
          Right(d.copy(theme = theme))
        case _ => Right(d)
  }
}
