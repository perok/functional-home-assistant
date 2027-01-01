package fh.view.build

import fh.view.fetch.Provider
import api.homeassistant.HomeAssistantApi
import api.homeassistant.ws.domain.EntitiesEvent
import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.render.CompiledTheme
import fh.view.FHError
import fh.view.model.{CallDecl, Dashboard, Theme}
import io.circe.Json
import fh.view.telemetry.Logging
import org.typelevel.log4cats.{Logger, LoggerFactory}

/** Pkl sources to a validated [[Dashboard]], for both `BuildApp` and the
  * in-memory runtime.
  *
  * Decoding and compiling are `IO.blocking` though they only compute: on a cold
  * JVM and one slow core each is seconds in one piece, and a compute thread
  * held that long keeps the timers it owns waiting (docs/experiments.md, "The
  * starvation warning at boot").
  */
object DashboardBuild {

  /** For a boot: the last dump while it can be served, so no page waits for
    * Home Assistant to start (ADR 0010), else the live one. `true` for the last
    * one, which a refresh must then follow.
    */
  def bootDumps(
      api: HomeAssistantApi[IO],
      dashboardsDir: os.Path,
      bundledLib: Option[LibPackage.Artifacts],
      loggerFactory: LoggerFactory[IO]
  ): IO[Boolean] = {
    val log = loggerFactory.getLoggerFromName(LoggerName)
    IO.blocking(DumpPackage.isCurrent(dashboardsDir))
      .flatTap(
        if (_)
          log.info(
            "serving the last dump while the home is read again"
          )
        else
          log.info("no dump to serve yet: reading the home first") *>
            prepareDumps(api, dashboardsDir, bundledLib, loggerFactory)
      )
  }

  /** Seed the live dump as the `@fh-home` package (ADR 0010); there is no loose
    * dump file.
    */
  def prepareDumps(
      api: HomeAssistantApi[IO],
      dashboardsDir: os.Path,
      bundledLib: Option[LibPackage.Artifacts] = None,
      loggerFactory: LoggerFactory[IO] = Logging.console
  ): IO[Unit] = {
    val log = loggerFactory.getLoggerFromName(LoggerName)
    RegistryDump.fetch(api, log.info(HaStarting)).timed.flatMap {
      (fetched, dump) =>
        log.info(s"registry fetched in ${fetched.toMillis} ms") *>
          // Never fatal: one odd integration must not stop the dump.
          PklDump
            .warnings(dump)
            .traverse_(w => log.warn(s"dump warning: $w")) *>
          IO.blocking(
            DumpPackage
              .seedFromText(dashboardsDir, PklDump.render(dump), bundledLib)
          ).timed
            .flatMap { (seeded, lines) =>
              lines.traverse_(log.info(_)) *>
                log.info(s"dump rendered and seeded in ${seeded.toMillis} ms")
            }
    }
  }

  /** What `dashboards` name that the home does not have, a line for each, once
    * Home Assistant has started. Only a warning: a service and an attribute
    * come and go with their integration. `reads` is the attributes they read,
    * by entity.
    */
  def unknownNames(
      api: HomeAssistantApi[IO],
      dashboards: Iterable[Dashboard],
      reads: Map[String, Set[String]]
  ): IO[List[String]] =
    RegistryDump.awaitRunning(api, IO.unit) *> (
      api.getServices.map(unknownServices(_, dashboards)),
      // An empty `entity_ids` means the whole house to HA.
      if (reads.isEmpty) IO.pure(Nil)
      else
        RegistryDump
          .snapshot(api, Some(reads.keySet))
          .map(unknownAttributes(_, reads))
    ).mapN((services, attributes) =>
      services.map(s =>
        s"a dashboard calls '$s', which Home Assistant does not have now"
      ) ++ attributes.map((name, of) =>
        s"a dashboard reads the attribute '$name', which Home Assistant does " +
          s"not document and none of these has now: ${of.take(3).mkString(", ")}" +
          (if (of.sizeIs > 3) s" and ${of.size - 3} more" else "")
      )
    )

  /** The attribute names that are probably misspelled, with who they are read
    * of: HA documents no such attribute for any of them
    * ([[HassAttributes.documents]]), and none reports it. One that is
    * unavailable, or gone, says nothing either way. A name one of several has
    * is right, as a set over sensors of many makes reads it (ADR 0013).
    */
  def unknownAttributes(
      home: Map[String, EntitiesEvent.Full],
      reads: Map[String, Set[String]]
  ): List[(String, List[String])] = {
    val answering = home.filter((_, e) => e.state != "unavailable")
    def missing(id: String, name: String): Boolean =
      !answering(id).attributes.contains(name) &&
        !HassAttributes.documents(id.takeWhile(_ != '.'), name)
    reads.toList
      .filter((id, _) => answering.contains(id))
      .flatMap((id, names) => names.toList.map(_ -> id))
      .groupMap(_._1)(_._2)
      .toList
      .collect {
        case (name, of) if of.forall(missing(_, name)) => name -> of.sorted
      }
      .sortBy(_._1)
  }

  /** The services `dashboards` call that are not among HA's `services`: only
    * `c.tap.service("…")` can name one.
    */
  def unknownServices(
      services: Json,
      dashboards: Iterable[Dashboard]
  ): List[String] = {
    val known = services.asObject.map(
      _.toList.flatMap((domain, services) =>
        services.asObject.toList.flatMap(_.keys).map(s => s"$domain/$s")
      )
    )
    val called = dashboards.toList
      .flatMap(_.calls.values.flatMap(_.each))
      .collect { case s: CallDecl.Service => s.service.literal }
      .flatten
    called.distinct.sorted.filterNot(known.getOrElse(Nil).contains)
  }

  /** What the log says when a read of the home has to wait. */
  val HaStarting: String =
    "Home Assistant is still starting: the home is read once it has"

  /** `bundledLib` is needed only for the first dump on a fresh workspace. */
  def evaluate(
      api: HomeAssistantApi[IO],
      dashboardsDir: os.Path,
      entry: String,
      bundledLib: Option[LibPackage.Artifacts] = None
  ): IO[SourceEval.Result] =
    prepareDumps(api, dashboardsDir, bundledLib) *> evalSource(
      dashboardsDir,
      entry
    )

  private def evalSource(
      dashboardsDir: os.Path,
      entry: String
  ): IO[SourceEval.Result] =
    IO.blocking(SourceEval.eval(dashboardsDir, entry))
      .flatMap(_.leftMap(new RuntimeException(_)).liftTo[IO])

  /** One dashboard, decoded, compiled and minified, in `site`'s theme, and with
    * its access where it sets none. Refused while `site` is `None`, until the
    * instance's site has evaluated. `sources` only locates bad transforms in
    * their source. `serving` is what [[compiler]] takes; `placed` makes it fit
    * where it is to stand ([[PlacedIslands.alone]]).
    */
  def decode(
      json: Json,
      site: Option[Site.Defaults],
      sources: Set[os.Path] = Set.empty,
      slug: Option[String] = None,
      minifier: Minifier = Minifier.none,
      serving: Iterable[Dashboard.Validated] = Nil,
      placed: Dashboard => Either[String, Dashboard] = Right(_),
      providers: List[Provider.Declared]
  ): IO[Dashboard.Validated] =
    for {
      d <- parse(json, slug)
        .flatTap(asksDeclared(_, providers))
        .flatMap(placed(_).leftMap(FHError.badCondition).liftTo[IO])
      defaults <- site
        .toRight(
          FHError.badCondition(
            "the site's theme is not known until " +
              s"${Site.EntryFile} evaluates"
          )
        )
        .liftTo[IO]
      compile <- compiler(List(d), defaults.theme, sources, minifier, serving)
      v <- compile(d)
    } yield v.withAccess(defaults.access)

  /** `v` under the site's settings as they are now; itself when nothing moved.
    * In a theme that does not compile it keeps the one it wears, since the
    * access must follow regardless.
    */
  def rejoin(
      v: Dashboard.Validated,
      site: Site.Defaults,
      minifier: Minifier,
      serving: Iterable[Dashboard.Validated]
  ): IO[Dashboard.Validated] = {
    val d = v.dashboard
    val dressed = reused(d, site.theme, Some(v)).fold(
      compiler(List(d), site.theme, Set.empty, minifier, serving)
        .flatMap(_(d))
        .handleError(_ => v)
    )(IO.pure)
    dressed.map { w =>
      val now = w.withAccess(site.access)
      if ((w eq v) && now.access == v.access) v else now
    }
  }

  /** The dashboard its author wrote, under the name it goes by: its slug and
    * its ids are of that, before validation, so a `Validated` is not proven
    * against others.
    */
  def parse(json: Json, slug: Option[String] = None): IO[Dashboard] =
    IO.blocking(json.as[Dashboard])
      .flatMap(
        _.leftMap(err =>
          FHError.badCondition(s"dashboard is not a valid Dashboard: $err")
        ).liftTo[IO]
      )
      .map(d => slug.fold(d)(s => Dashboard.withOwnIds(d.copy(slug = s))))

  /** Refused where it asks what none of `providers` has. Of a dashboard's text
    * and not its compile, which a change of theme repeats.
    */
  def asksDeclared(
      d: Dashboard,
      providers: List[Provider.Declared]
  ): IO[Unit] =
    d.undeclared(providers) match {
      case Nil  => IO.unit
      case errs =>
        FHError.badCondition(errs.mkString("\n")).raiseError[IO, Unit]
    }

  /** `live`, when it was built from `d` in the theme `d` wears now. */
  def reused(
      d: Dashboard,
      siteTheme: Theme,
      live: Option[Dashboard.Validated]
  ): Option[Dashboard.Validated] =
    live.filter(l => l.dashboard == d && l.worn == d.wearing(siteTheme))

  /** Compiles any of `ds`. Each theme they wear is compiled once, first, and
    * the dashboards wearing it share that one; a theme something in `serving`
    * wears already is shared with it. One minifier batch for all of it, since a
    * batch may have to load the minifier.
    */
  def compiler(
      ds: List[Dashboard],
      siteTheme: Theme,
      sources: Set[os.Path],
      minifier: Minifier,
      serving: Iterable[Dashboard.Validated]
  ): IO[Dashboard => IO[Dashboard.Validated]] = {
    def ownPieces(d: Dashboard) = Minifier.piecesOf(d.css, d.cards)
    def themePieces(t: Theme) = Minifier.themePieces(t.styles, t.inlineScripts)
    val served = serving.map(v => v.worn -> v.ready.theme).toMap
    val unseen =
      ds.map(_.wearing(siteTheme)).distinct.filterNot(served.contains)
    minifier
      .minify(
        (ds.flatMap(ownPieces) ++ unseen.flatMap(themePieces)).map(_._2).toSet
      )
      .map { small =>
        val themes =
          served ++ unseen
            .map(t => t -> CompiledTheme(t, small.css, small.script))
        val locate = SourceEval.literalLocator(sources)
        d =>
          val worn = d.wearing(siteTheme)
          IO.blocking(d.compiledIn(themes(worn), locate))
            .map(
              _.leftMap(errs =>
                s"dashboard failed validation (${errs.size} error(s)):\n" +
                  errs.mkString("\n")
              ).flatMap(v =>
                small
                  .failed(ownPieces(d) ++ themePieces(worn))
                  .toLeft(v.inline(small.css, small.script))
              )
            )
            .flatMap(_.leftMap(FHError.badCondition).liftTo[IO])
      }
  }

  /** An evaluation error raises (no slug to blame); one dashboard's error is a
    * `Left` that costs only that slug. `live`: [[Site.decode]]'s.
    */
  def evalSite(
      dashboardsDir: os.Path,
      log: Logger[IO] = Logging.console.getLoggerFromName(LoggerName),
      minifier: Minifier = Minifier.none,
      live: Map[String, Dashboard.Validated] = Map.empty,
      providers: List[Provider.Declared]
  ): IO[(Site.Decoded, SourceEval.Result)] =
    evalSource(dashboardsDir, Site.EntryFile).timed.flatMap { (took, r) =>
      val how = if (r.fromCache) "read from the eval cache" else "evaluated"
      log.info(
        s"${Site.EntryFile} $how in ${took.toMillis} ms " +
          s"(${r.imports.size} workspace files)"
      ) *> Site
        .decode(
          r.value,
          r.imports,
          log,
          minifier,
          live,
          providers = providers
        )
        .map(_ -> r)
    }

  /** Issue #406: on a Pi a boot or a reload takes seconds, and these lines say
    * which phase took them.
    */
  private val LoggerName = "fh.view.build.DashboardBuild"
}
