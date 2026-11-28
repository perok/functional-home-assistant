package fh.view.build

import io.circe.parser
import org.pkl.core.evaluatorSettings.TraceMode
import org.pkl.core.http.HttpClient
import org.pkl.core.module.ModuleKeyFactories
import org.pkl.core.packages.PackageResolver
import org.pkl.core.project.{Project, ProjectDependenciesResolver}
import org.pkl.core.{
  Analyzer,
  EvaluatorBuilder,
  ModuleSource,
  OutputFormat,
  SecurityManagers,
  StackFrameTransformers
}

import java.io.{FileOutputStream, PrintWriter, StringWriter}
import java.net.URI

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

/** In-process Pkl evaluation of an entry's `output`, as `pkl eval -f json`
  * renders it: the default `JsonRenderer` omits nulls, so absent optionals
  * decode as `None`, and an entry needs no `output` block.
  */
object PklBuild {

  private object Truffle

  /** The process's one claim on pkl-core. Its stdlib Truffle ASTs are shared
    * and specialize as they warm, so two concurrent evaluations can catch a
    * node mid-rewrite: an NPE deep in `pkl.semver` (#226, pkl-core 0.32.1).
    * Coverage is by call site: anything building an evaluator or loading a
    * `PklProject` must come through here.
    */
  def serialized[A](thunk: => A): A = Truffle.synchronized(thunk)

  /** In process, or in [[PklEvalWorker]]. `FH_PKL_EVAL=worker` asks for the
    * worker: the parent then holds the project, the graph and the cache, and
    * the evaluated site dies with the worker's idle timer
    * (docs/plan-memory-runtime.md). Anything else evaluates in process, where a
    * reload's speed matters more than the retained site.
    */
  private val configuredMode: PklEvalMode =
    if (sys.env.get("FH_PKL_EVAL").contains("worker")) PklEvalMode.Worker
    else PklEvalMode.InProcess

  /** Pkl errors carry their own carets and pass through verbatim. */
  def eval(
      dashboardsDir: os.Path,
      entryFile: String
  ): Either[String, SourceEval.Result] =
    evalWith(configuredMode, dashboardsDir, entryFile)

  /** The mode is a parameter, not only the environment, so a suite can drive
    * both paths without setting a variable before the JVM starts.
    */
  private[build] def evalWith(
      mode: PklEvalMode,
      dashboardsDir: os.Path,
      entryFile: String
  ): Either[String, SourceEval.Result] = serialized {
    val entry = dashboardsDir / os.SubPath(entryFile)
    try {
      val project = loadProject(dashboardsDir)
      // One builder, so pkl derives the manifest's settings once and the
      // resolve reuses them.
      val builder = EvaluatorBuilder.preconfigured()
      project.foreach(builder.applyFromProject)
      project.foreach(ensureLockfile(dashboardsDir, _, builder))
      // After `applyFromProject`, which leaves its own default when the
      // project declares none; the seeded packages live here.
      val moduleCache = cacheDir(dashboardsDir, project)
      project.foreach(PklLspProject.refresh(dashboardsDir, _, moduleCache))
      builder.setModuleCacheDir(moduleCache.toNIO)
      val evalCache = SiteEvalCache.dir(moduleCache)
      val before = importGraph(dashboardsDir, entry, project)
      val key = before.map(SiteEvalCache.key(dashboardsDir, _))
      key.flatMap(SiteEvalCache.read(evalCache, _)) match {
        case Some(json) =>
          Right(
            SourceEval.Result(
              json,
              workspaceFiles(dashboardsDir, entry, before),
              fromCache = true
            )
          )
        case None =>
          val text = mode match {
            case PklEvalMode.Worker =>
              PklEvalClient.eval(dashboardsDir, entryFile, moduleCache)
            case PklEvalMode.InProcess =>
              val evaluator =
                builder.setOutputFormat(OutputFormat.JSON).build()
              try
                Right(
                  evaluator.evaluateOutputText(ModuleSource.path(entry.toNIO))
                )
              finally evaluator.close()
          }
          text
            .flatMap(t => parser.parse(t).left.map(_.message))
            .map { json =>
              key.foreach(SiteEvalCache.write(evalCache, _, json))
              // A package the evaluation fetched was invisible to the analysis.
              val graph =
                before.orElse(importGraph(dashboardsDir, entry, project))
              SourceEval.Result(
                json,
                workspaceFiles(dashboardsDir, entry, graph)
              )
            }
      }
    } catch {
      case NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.toString))
    }
  }

  /** For `PackageResolver`, the one consumer that takes its manager as an
    * argument. Needed since pkl 0.32 checks the allowlist against the
    * post-rewrite URL, which is the instance's plain-http LAN address;
    * `.fh/base.pkl` declares the widening.
    */
  def securityManagerFor(project: Project): org.pkl.core.SecurityManager =
    serialized {
      val builder = EvaluatorBuilder.preconfigured()
      builder.applyFromProject(project)
      securityManagerFrom(builder)
    }

  /** The builder holds lists, not a manager (`getSecurityManager` is null until
    * `build()`); they already include pkl's defaults.
    */
  private def securityManagerFrom(
      builder: EvaluatorBuilder
  ): org.pkl.core.SecurityManager =
    SecurityManagers
      .standardBuilder()
      // Starts empty: defaults are not implied.
      .addAllowedModules(builder.getAllowedModules)
      .addAllowedResources(builder.getAllowedResources)
      .build()

  private def loadProject(dashboardsDir: os.Path): Option[Project] = {
    val projectFile = dashboardsDir / "PklProject"
    Option.when(os.exists(projectFile))(Project.loadFromPath(projectFile.toNIO))
  }

  /** Before `evaluate`, and as a file: the evaluator cannot be handed resolved
    * deps in memory, and pkl-lsp, the CLI and `fh` read it anyway. Selection,
    * not network isolation: a locked but uncached dep is fetched during eval.
    *
    * The resolver's `PackageResolver` never sees the project, so its manager
    * and client come from `builder` — the wiring the CLI omits in
    * `project resolve <dir>` (docs/issue-report-1-…). A failed fetch keeps the
    * previous lockfile (resolved before writing).
    */
  private def ensureLockfile(
      dashboardsDir: os.Path,
      project: Project,
      builder: EvaluatorBuilder
  ): Unit = {
    val depsJson = dashboardsDir / "PklProject.deps.json"
    if (staleLockfile(dashboardsDir, depsJson)) {
      val resolver = new ProjectDependenciesResolver(
        project,
        PackageResolver.getInstance(
          securityManagerFrom(builder),
          builder.getHttpClient,
          cacheDir(dashboardsDir, Some(project)).toNIO
        ),
        new PrintWriter(new StringWriter)
      )
      // Before opening: `FileOutputStream` truncates.
      val resolved = resolver.resolve()
      val out = new FileOutputStream(depsJson.toNIO.toFile)
      try resolved.writeTo(out)
      finally out.close()
    }
  }

  /** Otherwise a pin bump silently serves the old pin forever (ADR 0010). */
  private def staleLockfile(
      dashboardsDir: os.Path,
      depsJson: os.Path
  ): Boolean =
    !os.exists(depsJson) || {
      val lockTime = os.mtime(depsJson)
      // Including `.fh/base.pkl` and `.fh/pins.json`, which a dump rewrites.
      os.walk(dashboardsDir, maxDepth = 2)
        .exists(p =>
          (p.last == "PklProject" ||
            ((p.last == "base.pkl" || p.last == "pins.json") &&
              (p / os.up).last == ".fh")) &&
            os.mtime(p) > lockTime
        )
    }

  /** Shared by resolver, evaluator and analyzer. None declared is the normal
    * case off the add-on; the fallback is pkl's default, as the seed uses.
    */
  private[view] def workspaceCacheDir(dashboardsDir: os.Path): os.Path = {
    val projectFile = dashboardsDir / "PklProject"
    val project = Try(
      Option.when(os.exists(projectFile))(
        Project.loadFromPath(projectFile.toNIO)
      )
    ).toOption.flatten
    cacheDir(dashboardsDir, project)
  }

  private def cacheDir(
      dashboardsDir: os.Path,
      project: Option[Project]
  ): os.Path =
    project match {
      case Some(p) =>
        Option(p.getEvaluatorSettings.moduleCacheDir())
          .map { path =>
            // pkl resolves a relative moduleCacheDir against the project dir.
            if (path.isAbsolute) os.Path(path)
            else dashboardsDir / os.RelPath(path.toString)
          }
          .getOrElse(os.Path(AddonBootstrap.defaultCacheDir))
      // No project, no package deps.
      case None => dashboardsDir / ".pkl-cache"
    }

  /** Static analysis only, cheap enough per request; glob imports included.
    * Never throws and errs toward "read": a false "unread" would send an author
    * hunting a bug in their own file.
    */
  def fileImports(dashboardsDir: os.Path, entryFile: String): Set[os.Path] =
    serialized {
      val entry = dashboardsDir / os.SubPath(entryFile)
      val project = Try(loadProject(dashboardsDir)).toOption.flatten
      workspaceFiles(
        dashboardsDir,
        entry,
        importGraph(dashboardsDir, entry, project)
      )
    }

  /** Every module the entry reaches, packages and the stdlib included, by
    * static analysis. The cache dir and declared dependencies must reach the
    * `Analyzer`, or the `@` aliases do not resolve. `None` when the analysis
    * fails or finds nothing.
    */
  private def importGraph(
      dashboardsDir: os.Path,
      entry: os.Path,
      project: Option[Project]
  ): Option[Set[URI]] = {
    val factories =
      List(
        ModuleKeyFactories.standardLibrary,
        ModuleKeyFactories.file,
        ModuleKeyFactories.projectpackage,
        ModuleKeyFactories.pkg
      )
    Try {
      val analyzer = new Analyzer(
        StackFrameTransformers.defaultTransformer,
        false,
        // Defaults suffice: it fetches nothing and reads the cache through
        // allowed schemes (verified by making the fallback fatal).
        SecurityManagers.defaultManager,
        factories.asJava,
        cacheDir(dashboardsDir, project).toNIO,
        project.map(_.getDependencies).orNull,
        HttpClient.dummyClient(),
        TraceMode.COMPACT
      )
      val graph = analyzer.importGraph(entry.toNIO.toUri)
      graph.imports.keySet.asScala.toSet ++ graph.resolvedImports.values.asScala.toSet
    }.toOption.filter(_.nonEmpty)
  }

  /** The watch set: the graph's `file:` modules under the workspace, since
    * package imports (the lib, the dump) are immutable. Without a usable graph,
    * every `*.pkl` under the dir.
    */
  private def workspaceFiles(
      dashboardsDir: os.Path,
      entry: os.Path,
      graph: Option[Set[URI]]
  ): Set[os.Path] =
    graph
      .map(
        _.filter(_.getScheme == "file")
          .map(u => os.Path(java.nio.file.Paths.get(u)))
          .filter(_.startsWith(dashboardsDir))
      )
      .filter(_.nonEmpty)
      .getOrElse(superset(dashboardsDir)) + entry

  // Over-watching is harmless: any change re-evaluates everything.
  private def superset(dashboardsDir: os.Path): Set[os.Path] =
    os.walk(dashboardsDir)
      .filter(p => os.isFile(p) && p.ext == "pkl")
      .toSet
}

/** Where an evaluation runs. `docs/plan-memory-runtime.md` §1: in process it is
  * faster and leaves the evaluated site reachable through pkl's static stdlib
  * caches; in a worker it is ~1.2 s slower per cold start and leaves nothing
  * behind.
  */
private[build] enum PklEvalMode:
  case InProcess
  case Worker
