package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{Access, Dashboard}
import fh.view.telemetry.Logging
import io.circe.{Json, JsonObject}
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

  /** What a dashboard that sets none takes from the site ([[wearing]]). */
  private val WornKeys = List("theme", "haptics")

  /** Slug-sorted, so logs and the default-slug fallback are stable. `worn` is
    * the site's, for a dashboard pushed alone to wear ([[wearing]]).
    */
  case class Decoded(
      dashboards: List[(String, Either[String, Dashboard.Validated])],
      default: Option[String],
      worn: JsonObject
  ) {
    def slugs: List[String] = dashboards.map(_._1)
  }

  /** Only the site shape raises; a failed dashboard is a `Left`, since the
    * others still serve. `sources` only locates invalid transforms.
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

        val siteWorn = worn(json)
        val themed =
          ds.toList.sortBy(_._1).map((slug, d) => slug -> wearing(siteWorn)(d))

        // One engine session for the whole site, not one per dashboard.
        minifier.prepare(themed.map(_._2)) *> themed
          .traverse { case (slug, value) =>
            DashboardBuild
              .decode(value, sources, Some(slug), minifier, live.get(slug))
              .map(_.withAccess(siteAccess))
              .attempt
              .timed
              .flatMap { (took, r) =>
                log
                  .info(s"dashboard '$slug' decoded in ${took.toMillis} ms")
                  .as(slug -> r.leftMap(messageOf))
              }
          }
          .map(
            Decoded(
              _,
              json.asObject
                .flatMap(_(DefaultKey))
                .flatMap(_.asString)
                .filter(_.nonEmpty),
              siteWorn
            )
          )
    }

  /** What `site`, the whole site's JSON, gives a dashboard that sets none. */
  def worn(site: Json): JsonObject =
    JsonObject.fromIterable(
      WornKeys.flatMap(k =>
        site.asObject.flatMap(_(k)).filterNot(_.isNull).map(k -> _)
      )
    )

  /** A dashboard with no theme (or `haptics`) of its own wears the site's,
    * which the wire carries once (ADR 0021). Before decoding, so the minifier
    * and the theme's classes see the theme the page is served in.
    */
  def wearing(worn: JsonObject)(dashboard: Json): Json =
    dashboard.mapObject(d =>
      worn.toList.foldLeft(d) { case (d, (k, v)) =>
        if (d(k).forall(_.isNull)) d.add(k, v) else d
      }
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
