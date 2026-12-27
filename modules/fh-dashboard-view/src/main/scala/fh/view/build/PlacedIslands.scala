package fh.view.build

import cats.syntax.all.*
import fh.view.model.{Dashboard, PagePath, SitePaths}

/** What each island owes where it stands: a page is one document in the site's
  * theme, and a link goes to a page of the site (ADR 0002). `parsed` by name,
  * one that did not decode as why.
  */
private[view] final class PlacedIslands(
    parsed: Map[String, Either[String, Dashboard]],
    paths: SitePaths
) {

  def apply(name: String): Either[String, Dashboard] =
    for {
      d <- parsed(name)
      _ <- idsApart(d)
      _ <- linksLead(d)
      _ <- Either.cond(
        d.theme.isEmpty,
        (),
        s"it sets a theme, which is the site's to set — set it in ${Site.EntryFile}"
      )
    } yield d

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
      .filterOrElse(
        _ => served(Dashboard.RootSlug).forall(_.holdsIslands),
        s"the site has no `c.islands` to show '$name' in — push ${Site.EntryFile}"
      )
      .flatMap(_ => apply(name))

  /** Each link of `d` goes to a page there is, one that fails to build
    * included.
    */
  private def linksLead(d: Dashboard): Either[String, Unit] =
    d.index.all.toList
      .flatMap(ix =>
        d.index
          .node(ix)
          .valueSlots
          .get(Dashboard.LinkSlot)
          .flatMap(_.literal)
          .filter(url => PagePath.of(url).flatMap(paths.at).isEmpty)
          .map(url => s"'${url.stripPrefix("d/")}' (node '${d.index.id(ix)}')")
      ) match
      case Nil  => Right(())
      case dead =>
        Left(
          s"it links to no page: ${dead.mkString(", ")} — the pages are " +
            paths.all.map(_._1.text).filter(_.nonEmpty).mkString(", ")
        )

  private def served(name: String): Option[Dashboard] =
    parsed.get(name).flatMap(_.toOption)

  /** No id of `d` reads as one of an island around or inside it, whose ids all
    * start with its name. Of the root and one named like it, the other is at
    * fault.
    */
  private def idsApart(d: Dashboard): Either[String, Unit] =
    paths.pages
      .filter(_.islands.exists(_ == d.slug))
      .flatMap(_.islands.toList)
      .distinct
      .filter(_ != d.slug && !d.isRoot)
      .flatMap(served)
      .filter(_.holdsIslands)
      .collectFirstSome(o =>
        d.index.all
          .map(d.index.id)
          .find(_.startsWith(o.idPrefix))
          .map(id =>
            s"its node id '$id' starts with '${o.idPrefix}', as every id in " +
              s"${Dashboard.called(o.slug)} on the same page does — give the " +
              "node another id, or " +
              (if (o.isRoot) "set another `name` on this island"
               else "one of the two islands another `name`")
          )
      )
      .toLeft(())
}
