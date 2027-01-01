package fh.view.runtime

import api.homeassistant.HomeAssistantApi
import cats.effect.std.Mutex
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{
  DashboardBuild,
  DumpRefresh,
  Minifier,
  PklDump,
  RegistryDump,
  Site
}
import fh.view.runtime.editor.EditorRoutes
import fh.view.runtime.homeassistant.HaFeed
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.LiveSite
import fh.view.telemetry.Logging
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import fs2.io.file.{Path, Watcher}
import org.typelevel.log4cats.SelfAwareStructuredLogger

import scala.concurrent.duration.*

/** Keeps the served site what the workspace and the home say: evaluated again
  * when a source changes, and against a new dump when the home does.
  */
private[runtime] final class SiteUpkeep private (
    workspace: os.Path,
    feed: HaFeed,
    site: LiveSite,
    imports: SignallingRef[IO, Set[Path]],
    // Serialises the endpoint against the registry watcher.
    refreshing: Mutex[IO],
    minifier: Minifier,
    log: SelfAwareStructuredLogger[IO]
) {
  import SiteUpkeep.*

  private val reload: IO[Unit] =
    reloadSite(workspace, site, imports, log, minifier)

  val refreshDump: IO[DumpRefresh.Result] =
    refreshing.lock.surround(
      refreshOnce(feed.api, workspace, reload, log, minifier)
    )

  /** @param fromLastDump
    *   the site was built from the last dump, not the home as it is now
    */
  def watch(
      sources: Resource[IO, SourceWatcher],
      registry: Boolean,
      fromLastDump: Boolean
  ): Resource[IO, Unit] =
    for {
      watcher <- sources
      _ <- watchSources(watcher, reload, imports).compile.drain.background
      _ <-
        if (registry)
          watchRegistryEvents(
            feed.api,
            feed.healthy,
            refreshDump,
            log
          ).compile.drain.background.void
        else
          refreshOnceConnected(
            feed.healthy,
            refreshDump.void,
            log
          ).background.void.whenA(fromLastDump)
    } yield ()
}

private[runtime] object SiteUpkeep {

  def create(
      workspace: os.Path,
      feed: HaFeed,
      site: LiveSite,
      imported: Set[os.Path],
      minifier: Minifier,
      log: SelfAwareStructuredLogger[IO]
  ): IO[SiteUpkeep] =
    for {
      imports <- SignallingRef[IO].of(watchedSet(workspace, imported))
      refreshing <- Mutex[IO]
    } yield SiteUpkeep(
      workspace,
      feed,
      site,
      imports,
      refreshing,
      minifier,
      log
    )

  /** Re-evaluate the entrypoint and bring the live site in line, or keep it as
    * it is when the entrypoint does not compile whole (ADR 0018); behind both
    * the source watcher and a dump swap ([[refreshOnce]]). What changed is
    * decided by [[LiveSite.applySite]] against each slug's origin.
    */
  def reloadSite(
      dashboardsDir: os.Path,
      site: LiveSite,
      importsRef: SignallingRef[IO, Set[Path]],
      log: SelfAwareStructuredLogger[IO] =
        Logging.console.getLoggerFromName(ServerApp.LoggerName),
      minifier: Minifier = Minifier.none
  ): IO[Unit] =
    site.serving
      .flatMap(
        DashboardBuild
          .evalSite(dashboardsDir, log, minifier, _, ShippedProviders.all)
          .attempt
      )
      .flatMap {
        case Left(err) =>
          site.hold(Site.messageOf(err)) *> logHeld(site, log)
        case Right((decoded, evaluated)) =>
          for {
            // Held or not: the fix may be in a file only the edit imports.
            _ <- importsRef.set(watchedSet(dashboardsDir, evaluated.imports))
            applied <- site.applySite(
              decoded.islands,
              decoded.paths,
              evaluated.places,
              evaluated.sources
            )
            _ <- applied.fold(logHeld(site, log))(_ =>
              site.settle(decoded.defaults, minifier)
            )
            changes = applied.orEmpty
            _ <- report(changes, log)
            reloaded = changes.collect {
              case c @ (_: LiveSite.Change.Added | _: LiveSite.Change.Broke |
                  _: LiveSite.Change.Recovered | _: LiveSite.Change.Rebuilt) =>
                c.describe._1
            }
            _ <- IO.whenA(changes.nonEmpty)(
              log.info(s"Dashboards reloaded (${reloaded.mkString(", ")})")
            )
          } yield ()
      }

  private def logHeld(
      site: LiveSite,
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    site.held.get.flatMap(
      _.traverse_(why =>
        log.warn(
          s"the site does not compile, so what is served stays: $why"
        )
      )
    )

  private def report(
      changes: List[LiveSite.Change],
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    changes.traverse_(_.describe._2.traverse_(log.info(_)))

  /** `file:` imports only: the lib and the dump are immutable packages (ADR
    * 0010), and a dump change goes through `DumpRefresh`.
    */
  private def watchedSet(
      dashboardsDir: os.Path,
      imports: Set[os.Path]
  ): Set[Path] =
    (imports +
      (dashboardsDir / Site.EntryFile) +
      // So a new package dependency re-resolves the lockfile
      // (`PklBuild.staleLockfile`).
      (dashboardsDir / EditorRoutes.Manifest) +
      // The directory, so a new file is noticed: a glob import exists so that
      // dropping one in adds a dashboard.
      dashboardsDir)
      .map(fs2Path)

  /** The directory watch also sees `PklProject.deps.json`, which the reload
    * itself rewrites, and `.fh/`. Overflow passes: events were lost.
    */
  def isSourceEvent(event: Watcher.Event): Boolean =
    event match {
      case Watcher.Event.Overflow(_)       => true
      case Watcher.Event.NonStandard(_, _) => false
      case _                               =>
        val name = eventPath(event).fold("")(_.fileName.toString)
        name.endsWith(".pkl") || name == EditorRoutes.Manifest
    }

  private def eventPath(event: Watcher.Event): Option[Path] = event match {
    case Watcher.Event.Created(p, _)  => Some(p)
    case Watcher.Event.Modified(p, _) => Some(p)
    case Watcher.Event.Deleted(p, _)  => Some(p)
    case _                            => None
  }

  private val watchedEvents = List(
    Watcher.EventType.Created,
    Watcher.EventType.Modified,
    Watcher.EventType.Deleted
  )

  /** What the source reload asks of a file watcher. Ours and not fs2's
    * `Watcher`, which is sealed, so a test could not stand in for it.
    */
  trait SourceWatcher {
    def watch(path: Path): IO[IO[Unit]]
    def events: Stream[IO, Watcher.Event]
  }

  object SourceWatcher {
    val default: Resource[IO, SourceWatcher] =
      Watcher.default[IO].map { watcher =>
        new SourceWatcher {
          def watch(path: Path): IO[IO[Unit]] =
            watcher.watch(path, watchedEvents)
          def events: Stream[IO, Watcher.Event] = watcher.events()
        }
      }
  }

  private def watchSources(
      watcher: SourceWatcher,
      reload: IO[Unit],
      importsRef: SignallingRef[IO, Set[Path]]
  ): Stream[IO, Unit] = {
    val reconcile =
      Stream
        .eval(cats.effect.kernel.Ref[IO].of(Map.empty[Path, IO[Unit]]))
        .flatMap { active =>
          importsRef.discrete.evalMap { imports =>
            active.get.flatMap { current =>
              val toAdd = imports -- current.keySet
              val toCancel = current.keySet -- imports
              for {
                added <- toAdd.toList
                  .traverse(p => watcher.watch(p).tupleLeft(p))
                _ <- toCancel.toList
                  .traverse_(p => current.getOrElse(p, IO.unit))
                _ <- active.set((current ++ added) -- toCancel)
              } yield ()
            }
          }
        }

    val reloadOnChange =
      watcher.events
        .filter(isSourceEvent)
        .debounce(200.millis)
        .evalMap(_ => reload)

    reloadOnChange.concurrently(reconcile)
  }

  /** A rejection only warns: the dashboards keep the current dump until fixed.
    */
  private def refreshOnce(
      api: HomeAssistantApi[IO],
      dashboardsDir: os.Path,
      reload: IO[Unit],
      log: SelfAwareStructuredLogger[IO],
      minifier: Minifier
  ): IO[DumpRefresh.Result] =
    RegistryDump
      .fetch(api, log.info(DashboardBuild.HaStarting))
      .flatTap(
        PklDump.warnings(_).traverse_(w => log.warn(s"dump warning: $w"))
      )
      .flatMap(dump => IO.blocking(PklDump.render(dump)))
      .flatMap(
        DumpRefresh.refresh(
          _,
          dashboardsDir,
          minifier,
          ShippedProviders.all
        )
      )
      .flatTap {
        case DumpRefresh.Unchanged =>
          // The answer to most registry events.
          log.debug("dump refresh: home unchanged")
        case DumpRefresh.Swapped(version, seedLog, moved) =>
          seedLog.traverse_(log.info(_)) *>
            log.info(
              s"dump refreshed -> $version; moved: ${RefreshPace.summary(moved)}"
            ) *> reload
        case DumpRefresh.Rejected(errors) =>
          log.warn(
            "dump refresh rejected — the new dump breaks dashboards " +
              "that build today; keeping the current dump:"
          ) *>
            errors.traverse_ { case (slug, err) =>
              log.warn(s"  '$slug': $err")
            }
      }

  /** Devices too, since a rename can fire only the device event; and
    * `component_loaded`, the only event for YAML entities with no registry
    * entry.
    */
  private val DumpEvents = List(
    "entity_registry_updated",
    "device_registry_updated",
    "area_registry_updated",
    "floor_registry_updated",
    "component_loaded"
  )

  /** Debounced: one integration fires dozens of events. Re-subscribes per
    * connection and refreshes on every reconnect, so an event lost in the gap
    * is re-derived rather than replayed. A change is a full re-evaluation, not
    * a patch, which [[RefreshPace]] spaces out.
    */
  private def watchRegistryEvents(
      api: HomeAssistantApi[IO],
      healthy: Signal[IO, Boolean],
      refresh: IO[DumpRefresh.Result],
      log: SelfAwareStructuredLogger[IO]
  ): Stream[IO, Unit] = {
    Stream.eval(RefreshPace(log)).flatMap { pace =>
      val runRefresh = pace(refresh).handleErrorWith(err =>
        log.error(err)("registry-driven dump refresh failed")
      )
      healthy.discrete
        .filter(identity)
        .switchMap { _ =>
          val events = Stream
            .emits(DumpEvents)
            .map(t => Stream.resource(api.rawEvents(t)).flatten)
            .parJoinUnbounded
            .debounce(RegistryQuiet)
            .evalMap(_ => runRefresh)
          Stream.exec(runRefresh) ++ events
        }
    }
  }

  private val RegistryQuiet = 5.seconds

  /** The refresh after a boot where no registry event brings another: tried
    * again on each connection until one succeeds, since Home Assistant drops
    * the connection when it restarts.
    */
  def refreshOnceConnected(
      healthy: Signal[IO, Boolean],
      refresh: IO[Unit],
      log: SelfAwareStructuredLogger[IO]
  ): IO[Unit] =
    healthy.discrete
      .filter(identity)
      .switchMap(_ =>
        Stream.eval(
          refresh
            .onError(log.error(_)("dump refresh after boot failed"))
            .attempt
        )
      )
      .find(_.isRight)
      .compile
      .drain

  /** `Some` from the first emission, even empty: the feed then declines to
    * subscribe, since an empty `entity_ids` means the whole house to HA. `None`
    * is only the boot value. `drafted` is each open draft's ([[Draft]]).
    */
  def narrowFeed(
      site: LiveSite,
      drafted: Signal[IO, Map[String, Set[String]]],
      wanted: SignallingRef[IO, Option[Set[String]]]
  ): IO[Unit] =
    site.watchedEntities
      .switchMap(ids => drafted.discrete.map(_.values.foldLeft(ids)(_ ++ _)))
      .changes
      .evalMap(ids => wanted.set(Some(ids)))
      .compile
      .drain

  /** Tells what the dashboards name that the home does not have, after each
    * change of what is served and each connection. The same findings again are
    * told once.
    */
  def warnUnknown(
      renderers: Stream[IO, List[Renderer]],
      healthy: Signal[IO, Boolean],
      api: HomeAssistantApi[IO],
      log: SelfAwareStructuredLogger[IO]
  ): Stream[IO, Unit] =
    healthy.discrete.changes
      .switchMap(if (_) renderers else Stream.never[IO])
      // An edit installs its dashboards one by one.
      .debounce(1.second)
      .switchMap(serving =>
        Stream
          .eval(
            DashboardBuild.unknownNames(
              api,
              serving.map(_.validated.dashboard),
              serving.foldMap(_.attributes)
            )
          )
          .handleErrorWith(e =>
            Stream.exec(log.debug(s"names not checked: ${e.getMessage}"))
          )
      )
      .changes
      .evalMap(_.traverse_(log.warn(_)))

  private def fs2Path(p: os.Path): Path = Path.fromNioPath(p.toNIO)
}
