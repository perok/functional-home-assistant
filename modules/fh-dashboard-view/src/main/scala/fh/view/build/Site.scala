package fh.view.build

import fh.view.fetch.Provider
import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{Access, Dashboard, PagePath, SitePaths, Theme}
import fh.view.telemetry.Logging
import io.circe.{Decoder, Json}
import org.typelevel.log4cats.Logger

/** The one entrypoint: every island by name, the site's own the root, and which
  * stands in which (ADR 0021). One evaluation, but each island decodes on its
  * own, so a boot can serve the rest and a held edit names every one at fault
  * (ADR 0018).
  */
object Site {

  /** The only `*.pkl` whose meaning its name fixes. */
  val EntryFile: String = "site.pkl"

  /** Its presence tells `fh push site.pkl` apart from a single island. */
  val IslandsKey: String = CardPlaces.IslandsKey

  private val InsideKey = "inside"

  /** What every island takes from the site, one pushed alone included (ADR
    * 0021): its theme, and its rule where the island sets none.
    */
  case class Defaults(theme: Theme, access: Access)

  /** `islands`: the root first, then by name. `paths`: where each stands. */
  case class Decoded(
      islands: List[(String, Either[String, Dashboard.Validated])],
      paths: SitePaths,
      defaults: Defaults
  ) {
    def slugs: List[String] = islands.map(_._1)
  }

  /** Only the site shape raises; a failed island is a `Left`, since the others
    * still serve. `sources` only locates invalid transforms. What `live`
    * already serves unchanged is given back as it is; the rest is compiled
    * together ([[DashboardBuild.compiler]]). `beside`: the pages there are
    * whatever the site says.
    */
  def decode(
      json: Json,
      sources: Set[os.Path] = Set.empty,
      log: Logger[IO] = Logging.console.getLoggerFromName("fh.view.build.Site"),
      minifier: Minifier = Minifier.none,
      live: Map[String, Dashboard.Validated] = Map.empty,
      beside: List[PagePath] = AdminSite.pages,
      providers: List[Provider.Declared] = Nil
  ): IO[Decoded] =
    json.asObject.flatMap(_(IslandsKey)).flatMap(_.asObject) match {
      case None     => notASite.raiseError[IO, Decoded]
      case Some(ds) =>
        for {
          root <- ds(Dashboard.RootSlug)
            .toRight(FHError.badCondition("the site has no root island"))
            .liftTo[IO]
          theme <- themeOf(root)
          // Unreadable falls back to the restrictive default (issue #89):
          // better a login than refusing the whole instance over one setting.
          access = root.hcursor.get[Access]("access").getOrElse(Access.default)
          paths <- pathsIn(json, beside)
            .leftMap(FHError.badCondition)
            .liftTo[IO]
          parsed <- ds.toList
            .sortBy((name, _) => (name != Dashboard.RootSlug, name))
            .traverse { (name, value) =>
              DashboardBuild
                .parse(value, Some(name))
                .flatTap(DashboardBuild.asksDeclared(_, providers))
                // The root's settings are every island's ([[Defaults]]).
                .map(d =>
                  if (d.isRoot) d.copy(theme = None, access = None) else d
                )
                .map(Dashboard.withOwnIds)
                .attempt
                .map(name -> _.leftMap(messageOf))
            }
          placed = PlacedIslands(parsed.toMap, paths)
          islands = parsed.map((name, _) =>
            name -> placed(name).map(d =>
              DashboardBuild.reused(d, theme, live.get(name)).toRight(d)
            )
          )
          compile <- DashboardBuild.compiler(
            islands.collect { case (_, Right(Left(d))) => d },
            theme,
            sources,
            minifier,
            live.values
          )
          built <- islands.traverse { (name, r) =>
            r.leftMap(FHError.badCondition)
              .liftTo[IO]
              .flatMap(_.fold(compile, IO.pure))
              .attempt
              .timed
              .flatMap { (took, v) =>
                log
                  .info(s"island '$name' compiled in ${took.toMillis} ms")
                  .as(name -> v.bimap(messageOf, _.withAccess(access)))
              }
          }
        } yield Decoded(built, paths, Defaults(theme, access))
    }

  private[build] def pathsIn(
      site: Json,
      beside: List[PagePath]
  ): Either[String, SitePaths] =
    site.hcursor
      .get[Map[String, SitePaths.Hole]](InsideKey)
      .leftMap(err => s"the site's `$InsideKey` does not decode: $err")
      .flatMap(SitePaths.from(_, beside))

  /** The library's `site.pkl` always sets a theme, a typed one, so a missing or
    * undecodable one is not the author's, and no dashboard can be served.
    */
  private def themeOf(root: Json): IO[Theme] =
    root.hcursor
      .get[Option[Theme]]("theme")
      .leftMap(err =>
        FHError.badCondition(s"the site's theme is not a valid Theme: $err")
      )
      .flatMap(_.toRight(FHError.badCondition("the site sets no theme")))
      .liftTo[IO]

  /** A `site.pkl` that amends `entry.pkl`. The file is the user's, so the
    * message is the instructions.
    */
  private def notASite: FHError =
    FHError.badCondition(
      s"$EntryFile is not a site, so there is nothing to serve. It reads like " +
        "a single island. It should start\n" +
        "  amends \"@fh-dashboard/site.pkl\"\n" +
        "and place each island in a `c.islands` of its card — inline,\n" +
        "  card = (c.islands) { islands { [\"home\"] { title = ...; card = ... } } }\n" +
        "or in its own file (one that starts with `amends " +
        "\"@fh-dashboard/entry.pkl\"`):\n" +
        "  card = (c.islands) { islands { [\"home\"] = import(\"my-island.pkl\") } }"
    )

  def messageOf(err: Throwable): String =
    Option(err.getMessage)
      .filter(_.nonEmpty)
      .getOrElse(err.getClass.getSimpleName)
}
