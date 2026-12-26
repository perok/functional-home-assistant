package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{Access, Dashboard, SitePaths, Theme}
import fh.view.telemetry.Logging
import io.circe.Json
import org.typelevel.log4cats.Logger

/** The one entrypoint: slug -> dashboard plus site-wide settings (ADR 0021).
  * One evaluation, but each dashboard decodes on its own, so a boot can serve
  * the rest and a held edit names every dashboard at fault (ADR 0018).
  */
object Site {

  /** The only `*.pkl` whose meaning its name fixes. */
  val EntryFile: String = "site.pkl"

  /** Its presence tells `fh push site.pkl` apart from a single dashboard. */
  val DashboardsKey: String = "dashboards"

  private val DefaultKey = "default"

  private val AccessKey = "access"

  private val ThemeKey = "theme"

  private val FrameKey = "frame"

  /** What a dashboard takes from the site, one pushed alone included (ADR
    * 0021): the theme and the rule where it sets none, and the frame it is
    * shown in ([[Dashboard.framed]]).
    */
  case class Defaults(theme: Theme, access: Access, frame: Dashboard) {

    /** The frame `d` is shown in, wearing what `d` does. */
    def frameOf(d: Dashboard): Dashboard =
      frame.copy(slug = d.frameSlug, theme = d.theme)
  }

  /** Slug-sorted, so logs and the default-slug fallback are stable. `frames`:
    * the site's frame, in each theme a dashboard that built wears. `paths`:
    * where each stands.
    */
  case class Decoded(
      dashboards: List[(String, Either[String, Dashboard.Validated])],
      frames: List[Dashboard.Validated],
      paths: SitePaths,
      defaults: Defaults
  ) {
    def slugs: List[String] = dashboards.map(_._1)

    /** All that is served, by slug; the frames first, so an edit of both
      * repaints a page once.
      */
    def served: List[(String, Either[String, Dashboard.Validated])] =
      frames.map(f => f.dashboard.slug -> Right(f)) ++ dashboards
  }

  /** Only the site shape raises; a failed dashboard is a `Left`, since the
    * others still serve. `sources` only locates invalid transforms. What `live`
    * already serves unchanged is given back as it is; the rest is compiled
    * together ([[DashboardBuild.compiler]]).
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
          frame <- frameOf(json)
          defaults = Defaults(siteTheme, siteAccess, frame)
          _ <- ds.keys
            .find(Dashboard.isFrameSlug)
            .traverse_(k =>
              FHError
                .badCondition(s"'$k' names the site's frame, not a dashboard")
                .raiseError[IO, Unit]
            )
          parsed <- ds.toList.sortBy(_._1).traverse { (slug, value) =>
            DashboardBuild
              .parse(value, Some(slug))
              .map(d =>
                DashboardBuild.reused(d, siteTheme, live.get(slug)).toRight(d)
              )
              .attempt
              .map(slug -> _)
          }
          frames = parsed
            .collect { case (_, Right(d)) =>
              defaults.frameOf(d.fold(identity, _.dashboard))
            }
            .prepended(frame)
            .distinctBy(_.slug)
            .map(f =>
              DashboardBuild.reused(f, siteTheme, live.get(f.slug)).toRight(f)
            )
          compile <- DashboardBuild.compiler(
            parsed.collect { case (_, Right(Left(d))) => d } ++
              frames.collect { case Left(f) => f },
            siteTheme,
            sources,
            minifier,
            live.values
          )
          built <- parsed.traverse { (slug, r) =>
            r.liftTo[IO]
              .flatMap(_.fold(compile, IO.pure))
              .attempt
              .timed
              .flatMap { (took, v) =>
                log
                  .info(s"dashboard '$slug' compiled in ${took.toMillis} ms")
                  .as(
                    slug -> v.bimap(messageOf, _.withAccess(siteAccess))
                  )
              }
          }
          shown = built.collect { case (_, Right(v)) =>
            v.dashboard.frameSlug
          }.toSet + Dashboard.FrameSlug
          framed <- frames
            .filter(f => shown(f.fold(identity, _.dashboard).slug))
            .traverse(_.fold(compile, IO.pure))
            .adaptError { case err =>
              FHError.badCondition(s"the site's frame: ${messageOf(err)}")
            }
        } yield Decoded(
          built,
          framed.map(_.withAccess(Access.Public)),
          SitePaths.flat(
            json.asObject
              .flatMap(_(DefaultKey))
              .flatMap(_.asString)
              .filter(_.nonEmpty)
          ),
          defaults
        )
    }

  /** The library's `site.pkl` always sets a theme, a typed one, so a missing or
    * undecodable one is not the author's, and no dashboard can be served.
    */
  private def themeOf(site: Json): IO[Theme] =
    site.asObject
      .flatMap(_(ThemeKey))
      .filterNot(_.isNull)
      .toRight(FHError.badCondition("the site sets no theme"))
      .flatMap(
        _.as[Theme].leftMap(err =>
          FHError.badCondition(s"the site's theme is not a valid Theme: $err")
        )
      )
      .liftTo[IO]

  /** Always set by the library's `site.pkl`, like the theme. */
  private def frameOf(site: Json): IO[Dashboard] =
    site.asObject
      .flatMap(_(FrameKey))
      .toRight(FHError.badCondition("the site sets no frame"))
      .liftTo[IO]
      .flatMap(DashboardBuild.parse(_))
      .map(Dashboard.framed)
      .adaptError { case err =>
        FHError.badCondition(s"the site's frame: ${messageOf(err)}")
      }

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
