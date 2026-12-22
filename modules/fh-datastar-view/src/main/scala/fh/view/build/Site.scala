package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{Access, Dashboard, Theme}
import fh.view.telemetry.Logging
import io.circe.Json
import org.typelevel.log4cats.Logger

/** The one entrypoint: slug -> dashboard plus site-wide settings (ADR 0021).
  * One evaluation, but each dashboard decodes on its own, so a bad card is that
  * slug's error page rather than the instance's (ADR 0018).
  */
object Site {

  /** The only `*.pkl` whose meaning its name fixes. */
  val EntryFile: String = "site.pkl"

  /** Its presence tells `fh push site.pkl` apart from a single dashboard. */
  val DashboardsKey: String = "dashboards"

  private val DefaultKey = "default"

  private val AccessKey = "access"

  private val ThemeKey = "theme"

  /** Slug-sorted, so logs and the default-slug fallback are stable. `theme` is
    * the site's, worn by every dashboard that sets none, one pushed alone
    * included (ADR 0021).
    */
  case class Decoded(
      dashboards: List[(String, Either[String, Dashboard.Validated])],
      default: Option[String],
      theme: Theme
  ) {
    def slugs: List[String] = dashboards.map(_._1)
  }

  /** Only the site shape raises; a failed dashboard is a `Left`, since the
    * others still serve. `sources` only locates invalid transforms. What `live`
    * already serves unchanged is given back as it is; the rest is compiled,
    * then minified together.
    */
  def decode(
      json: Json,
      sources: Set[os.Path] = Set.empty,
      log: Logger[IO] = Logging.console.getLoggerFromName("fh.view.build.Site"),
      minifier: Minifier = Minifier.none,
      live: Map[String, Dashboard.Validated] = Map.empty
  ): IO[Decoded] =
    json.asObject.flatMap(_(DashboardsKey)).flatMap(_.asObject) match {
      case None     => missingDashboards.raiseError[IO, Decoded]
      case Some(ds) =>
        // Unreadable falls back to the restrictive default (issue #89): better
        // a login than refusing the whole instance over one setting.
        val siteAccess: Access =
          json.asObject
            .flatMap(_(AccessKey))
            .flatMap(_.as[Access].toOption)
            .getOrElse(Access.default)

        for {
          siteTheme <- themeOf(json)
          built <- ds.toList.sortBy(_._1).traverse { (slug, value) =>
            DashboardBuild
              .parse(value, Some(slug))
              .flatMap(d =>
                DashboardBuild
                  .reused(d, siteTheme, live.get(slug))
                  .fold(
                    DashboardBuild
                      .compile(d, siteTheme, sources)
                      .map(_ -> true)
                  )(v => IO.pure(v -> false))
              )
              .attempt
              .timed
              .flatMap { (took, r) =>
                log
                  .info(s"dashboard '$slug' decoded in ${took.toMillis} ms")
                  .as(slug -> r.leftMap(messageOf))
              }
          }
          fresh = built.collect { case (slug, Right((v, true))) => slug -> v }
          minified <- minifier
            .validated(fresh.map(_._2))
            .map(fresh.map(_._1).zip(_).toMap)
        } yield Decoded(
          built.map((slug, r) =>
            slug -> r
              .flatMap((v, isFresh) =>
                if (isFresh) minified(slug) else Right(v)
              )
              .map(_.withAccess(siteAccess))
          ),
          json.asObject
            .flatMap(_(DefaultKey))
            .flatMap(_.asString)
            .filter(_.nonEmpty),
          siteTheme
        )
    }

  /** A site's theme comes from the library's typed `Theme`, so one that does
    * not decode is the library's fault, and no dashboard can be served in it.
    */
  private def themeOf(site: Json): IO[Theme] =
    site.asObject
      .flatMap(_(ThemeKey))
      .filterNot(_.isNull)
      .fold(IO.pure(Theme()))(
        _.as[Theme]
          .leftMap(err =>
            FHError.badCondition(s"the site's theme is not a valid Theme: $err")
          )
          .liftTo[IO]
      )

  /** A `site.pkl` that amends `entry.pkl`. The file is the user's, so the
    * message is the instructions.
    */
  private def missingDashboards: FHError =
    FHError.badCondition(
      s"$EntryFile has no `$DashboardsKey`, so it names no dashboard. It reads " +
        "like a single dashboard rather than the site. It should start\n" +
        "  amends \"@fh-dashboard/site.pkl\"\n" +
        "and name each dashboard as a key — inline,\n" +
        "  dashboards { [\"home\"] { title = ...; card = ... } }\n" +
        "or in its own file (one that starts with `amends " +
        "\"@fh-dashboard/entry.pkl\"`):\n" +
        "  dashboards { [\"home\"] = import(\"my-dashboard.pkl\") }"
    )

  def messageOf(err: Throwable): String =
    Option(err.getMessage)
      .filter(_.nonEmpty)
      .getOrElse(err.getClass.getSimpleName)
}
