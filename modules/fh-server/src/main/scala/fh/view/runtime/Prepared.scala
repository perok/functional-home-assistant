package fh.view.runtime

import cats.effect.IO
import cats.syntax.all.*
import fh.view.build.{
  CardPlaces,
  DashboardBuild,
  LibPackage,
  Minifier,
  PklDraft,
  Site
}
import fh.view.model.{Dashboard, SitePaths}
import fh.view.runtime.homeassistant.HaFeed
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.{LiveSite, RendererState}
import fh.view.telemetry.Logging
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.otel4s.trace.Tracer

/** What the site starts with. A dashboard that failed to build is registered as
  * failed, not skipped, so no slug the entrypoint names is silently absent.
  */
private[runtime] final case class Prepared(
    dashboards: Map[String, Either[String, Dashboard.Validated]],
    paths: SitePaths,
    imports: Set[os.Path],
    // `None` when the entrypoint did not evaluate.
    defaults: Option[Site.Defaults],
    // Built from the last dump, not the home as it is now.
    fromLastDump: Boolean = false,
    places: CardPlaces.Places = Map.empty,
    sources: PklDraft.Sources = Map.empty
) {

  lazy val states: Map[String, RendererState] =
    dashboards.map { case (slug, result) => slug -> LiveSite.stateOf(result) }

  /** What [[SiteUpkeep.reloadSite]] compares ([[LiveSite.Origin]]). */
  def content: Map[String, Either[String, LiveSite.Content]] =
    dashboards.view.mapValues(_.map(LiveSite.Content.of)).toMap

  /** The islands', without the site's own. */
  def slugs: List[String] =
    states.keys.toList.filterNot(_ == Dashboard.RootSlug)

  def built: List[(String, Renderer)] = states.toList.collect {
    case (slug, RendererState.Ready(r)) => slug -> r
  }
  def failed: List[(String, String)] = states.toList.collect {
    case (slug, RendererState.Failed(m)) => slug -> m
  }
}

private[runtime] object Prepared {

  /** Settle the dump and evaluate `site.pkl`; shared with `TestServer`. Nothing
    * is fatal: an entrypoint that will not evaluate registers one failed
    * dashboard under [[SitePaths.DefaultKey]], so `/` still shows the error.
    */
  def boot(
      feed: HaFeed,
      dashboardsDir: os.Path,
      bundledLib: Option[LibPackage.Artifacts],
      tracer: Tracer[IO] = Tracer.noop,
      loggerFactory: LoggerFactory[IO] = Logging.console,
      minifier: Minifier = Minifier.none
  ): IO[Prepared] = {
    val log = loggerFactory.getLoggerFromName(ServerApp.LoggerName)
    // No HTTP span covers this, and on a Pi it is seconds.
    tracer.span("dashboard.prepare").surround {
      tracer
        .span("dashboard.prepare.dump")
        .surround(
          DashboardBuild.bootDumps(
            feed.api,
            dashboardsDir,
            bundledLib,
            loggerFactory
          )
        )
        .flatMap(fromLastDump =>
          tracer
            .span("dashboard.prepare.eval")
            .surround(
              DashboardBuild
                .evalSite(
                  dashboardsDir,
                  log,
                  minifier,
                  providers = ShippedProviders.all
                )
            )
            .attempt
            .flatMap {
              case Right((site, evaluated)) =>
                IO.pure(
                  Prepared(
                    site.islands.toMap,
                    site.paths,
                    evaluated.imports,
                    Some(site.defaults),
                    places = evaluated.places,
                    sources = evaluated.sources
                  )
                )
              case Left(err) =>
                IO.pure(
                  Prepared(
                    Map(SitePaths.DefaultKey -> Left(Site.messageOf(err))),
                    SitePaths.flat(None),
                    Set(dashboardsDir / Site.EntryFile),
                    None
                  )
                )
            }
            .flatTap { prepared =>
              prepared.failed.traverse_ { case (slug, message) =>
                log.error(s"Island '$slug' failed to build: $message")
              }
            }
            .map(_.copy(fromLastDump = fromLastDump))
        )
    }
  }
}
