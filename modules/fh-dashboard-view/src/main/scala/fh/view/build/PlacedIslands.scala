package fh.view.build

import cats.syntax.all.*
import fh.view.model.{Dashboard, PagePath, SitePaths}

/** What each island owes where it stands, and what it sees there: a page is one
  * document in the site's theme, a link goes to a page of the site, and a
  * variable of the islands around it is read as its own (ADR 0002). `parsed` by
  * name, one that did not decode as why.
  */
private[view] final class PlacedIslands(
    parsed: Map[String, Either[String, Dashboard]],
    paths: SitePaths
) {

  def apply(name: String): Either[String, Dashboard] =
    cardsClash.get(name).toLeft(()).flatMap(_ => placed(name))

  private def placed(name: String): Either[String, Dashboard] =
    for {
      d <- parsed(name)
      _ <- idsApart(d)
      _ <- linksLead(d)
      _ <- Either.cond(
        d.theme.isEmpty,
        (),
        s"it sets a theme, which is the site's to set — set it in ${Site.EntryFile}"
      )
      seen <- seeing(d)
    } yield seen

  /** [[apply]], for one that replaces the served one alone. What it holds is
    * the site's to say, so one that holds any is refused. Its cards may differ
    * from the site's of the same name: they are newer ([[SiteFiles]]).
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
      .flatMap(d =>
        paths.holes
          .get(SitePaths.Site)
          .filter(_.islands.contains(name))
          .flatMap(_ => paths.taken(name))
          .toLeft(d)
      )
      .flatMap(_ => placed(name))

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
          .filterNot(path => PagePath.of(s"d/$path").exists(paths.leadsTo))
          .map(path => s"'$path' (node '${d.index.id(ix)}')")
      ) match
      case Nil  => Right(())
      case dead =>
        Left(
          s"it links to no page: ${dead.mkString(", ")} — the pages are " +
            (paths.all.map(_._1) ++ paths.beside)
              .map(_.text)
              .filter(_.nonEmpty)
              .mkString(", ")
        )

  /** `d` with the variables it reads of the islands around it, the nearest
    * declaration of each. It is one island wherever it stands, so they are the
    * same in every place. One declared in none is for `Validate` to refuse,
    * which names the node reading it.
    */
  private def seeing(d: Dashboard): Either[String, Dashboard] = {
    val places = paths.pages
      .filter(_.islands.exists(_ == d.slug))
      .map(p => p.path -> p.islands.toList.takeWhile(_ != d.slug))
      .distinctBy(_._2)
    val own = d.index.node(d.index.root).vars.map(_.name).toSet
    // What it reads takes binding every slot, a fifth of a reload with nothing
    // changed, so it is not asked where there is nothing to read.
    def offered = places
      .flatMap(_._2)
      .distinct
      .exists(served(_).forall(!_.scopeInside.keySet.subsetOf(own)))
    val wanted =
      if (offered) (d.readsAround -- Dashboard.PageVars).toList.sorted else Nil
    if (wanted.isEmpty) Right(d)
    else
      places
        .traverse((path, around) =>
          around
            .traverse(name =>
              served(name)
                .map(_.scopeInside)
                .toRight(
                  s"it reads the variable '${wanted.head}' of the islands " +
                    s"around it, and ${Dashboard.called(name)} does not build"
                )
            )
            .map(seen =>
              path -> seen
                .foldLeft(Map.empty[String, Dashboard.InScope])(_ ++ _)
                .filter((name, _) => wanted.contains(name))
            )
        )
        .flatMap {
          case Nil                    => Right(d)
          case (path, seen) :: others =>
            def by(s: Map[String, Dashboard.InScope], name: String) =
              s.get(name).fold("nothing around it")(in => s"'${in.declarer}'")
            wanted
              .collectFirstSome(name =>
                others
                  .find(_._2.get(name) != seen.get(name))
                  .map((other, there) =>
                    s"it reads the variable '$name', which ${by(seen, name)} " +
                      s"declares at '${path.text}' and ${by(there, name)} at " +
                      s"'${other.text}'. An island is one wherever it stands: " +
                      "declare it around both, or give a copy of the island " +
                      "another `name`"
                  )
              )
              .toLeft(d.copy(around = seen))
        }
  }

  /** Why each island is refused whose card has other CSS or another script than
    * the one of its name in an island before it: the site has one file of each
    * (ADR 0020).
    */
  private lazy val cardsClash: Map[String, String] = {
    val cards = for {
      (island, d) <- parsed.toList.sortBy(_._1)
      (card, defn) <- d.toList.flatMap(_.cards)
    } yield (card, island, (defn.css, defn.script))
    cards
      .groupBy(_._1)
      .values
      .toList
      .flatMap { same =>
        val (card, first, owned) = same.head
        same.collect {
          case (_, island, brings) if brings != owned =>
            island -> (s"its card '$card' has other CSS or another script than " +
              s"the one in ${Dashboard.called(first)}: the site has one of " +
              "each name, so give one of them another `card` name")
        }
      }
      .toMap
  }

  private def served(name: String): Option[Dashboard] =
    parsed.get(name).flatMap(_.toOption)

  /** No id of `d` reads as one of another island on its page, whose ids all
    * start with its name: between `living` and `living_room` that is an id of
    * the shorter's. Of the root and one named like it, the other is at fault.
    */
  private def idsApart(d: Dashboard): Either[String, Unit] =
    paths.pages
      .filter(_.islands.exists(_ == d.slug))
      .flatMap(_.islands.toList)
      .distinct
      .filter(_ != d.slug && !d.isRoot)
      .flatMap(served)
      .filter(o => o.isRoot || d.idPrefix.length <= o.idPrefix.length)
      .collectFirstSome { o =>
        val List(shorter, longer) =
          List(d, o).sortBy(_.idPrefix.length): @unchecked
        shorter.index.all
          .map(shorter.index.id)
          .find(_.startsWith(longer.idPrefix))
          .map(id =>
            s"the node id '$id' of ${Dashboard.called(shorter.slug)} starts " +
              s"with '${longer.idPrefix}', as every id in " +
              s"${Dashboard.called(longer.slug)} on the same page does — give " +
              "the node another id, or " +
              (if (o.isRoot) "set another `name` on this island"
               else "one of the two islands another `name`")
          )
      }
      .toLeft(())
}
