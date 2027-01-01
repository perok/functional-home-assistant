package fh.view.build

import io.circe.parser
import org.pkl.core.evaluatorSettings.TraceMode
import org.pkl.core.http.HttpClient
import org.pkl.core.module.ModuleKeyFactories
import org.pkl.core.packages.PackageResolver
import org.pkl.core.project.{Project, ProjectDependenciesResolver}
import org.pkl.core.{
  Analyzer,
  Evaluator,
  EvaluatorBuilder,
  ImportGraph,
  ModuleSource,
  OutputFormat,
  SecurityManagers,
  StackFrameTransformers
}

import java.io.{FileOutputStream, PrintWriter, StringWriter}
import java.net.URI

import scala.concurrent.blocking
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
    * `PklProject` must come through here. `blocking`, for a caller on a compute
    * thread: enough of them waiting would stop this process from serving the
    * package the holder may be fetching from it.
    */
  def serialized[A](thunk: => A): A =
    blocking(Truffle.synchronized(thunk))

  /** The one evaluator that outlives an evaluation ([[PklDraft]]), and how many
    * steps it has taken. One in the process, and under [[serialized]], since it
    * holds what it has read: 60 MB, and 4 more a step.
    */
  private var held: Option[(PklDraft, Evaluator, Int)] = None

  private val KeptSteps = 10

  private[build] def kept(by: PklDraft, open: => Evaluator): Evaluator = {
    val (evaluator, steps) = held match {
      case Some((of, evaluator, steps)) if (of eq by) && steps < KeptSteps =>
        (evaluator, steps)
      case _ =>
        dropKept()
        unpinned
        (open, 0)
    }
    held = Some((by, evaluator, steps + 1))
    evaluator
  }

  private[build] def dropKept(): Unit = {
    held.foreach(_._2.close())
    held = None
  }

  private[build] def dropKept(by: PklDraft): Unit =
    if (held.exists(_._1 eq by)) dropKept()

  private[build] val UnpinModule = "/fh/view/build/unpin.pkl"

  /** Run before the first evaluation, so that none is kept once it is done:
    * without it pkl's standard library holds up to three whole sites, and the
    * heap has to be sized for them (ADR 0036). Four times, since a call site
    * remembers three functions and each evaluation brings new ones.
    */
  private lazy val unpinned: Unit =
    val module = ModuleSource.text(
      new String(
        getClass.getResourceAsStream(UnpinModule).nn.readAllBytes(),
        java.nio.charset.StandardCharsets.UTF_8
      )
    )
    (1 to 4).foreach(_ =>
      val evaluator = Evaluator.preconfigured()
      try evaluator.evaluateOutputText(module)
      finally evaluator.close()
    )

  /** Pkl errors carry their own carets and pass through as [[authorsFrames]].
    *
    * In process, always: evaluating in a worker process was built and measured
    * and did not pay for itself: the peak is higher and edits are slower
    * (docs/experiments.md, "An evaluation worker").
    */
  def eval(
      dashboardsDir: os.Path,
      entryFile: String
  ): Either[String, SourceEval.Result] = serialized {
    val entry = dashboardsDir / os.SubPath(entryFile)
    try {
      val sources = PklDraft.sourcesOf(dashboardsDir)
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
        case Some(SiteEvalCache.Entry(json, places)) =>
          Right(
            SourceEval.Result(
              json,
              workspaceFiles(dashboardsDir, entry, before),
              places,
              sources,
              fromCache = true
            )
          )
        case None =>
          // Not both in the heap at once.
          dropKept()
          unpinned
          val evaluator = builder.setOutputFormat(OutputFormat.JSON).build()
          val source = ModuleSource.path(entry.toNIO)
          val (text, places) =
            try
              (
                evaluator.evaluateOutputText(source),
                CardPlaces.of(evaluator, source, dashboardsDir)
              )
            finally evaluator.close()
          parser.parse(text).left.map(_.message).map { json =>
            key.foreach(
              SiteEvalCache
                .write(evalCache, _, SiteEvalCache.Entry(json, places))
            )
            // A package the evaluation fetched was invisible to the analysis.
            val graph =
              before.orElse(importGraph(dashboardsDir, entry, project))
            SourceEval.Result(
              json,
              workspaceFiles(dashboardsDir, entry, graph),
              places,
              sources
            )
          }
      }
    } catch {
      case NonFatal(e) =>
        Left(authorsFrames(Option(e.getMessage).getOrElse(e.toString)))
    }
  }

  /** A Pkl error without the frames inside our library and Pkl's own: they bury
    * the author's line. All of them when none is the author's.
    */
  private[build] def authorsFrames(message: String): String = {
    val parts = message.split("\n\n").toList
    def at(part: String) =
      part.linesIterator.toList.lastOption.filter(_.startsWith("at "))
    val (ours, rest) = parts.partition(at(_).exists(OurFrame.matches))
    if (ours.isEmpty || !rest.exists(at(_).isDefined)) message
    else rest.mkString("\n\n").stripTrailing + "\n"
  }

  private val OurFrame =
    s"""at .* \\((?:projectpackage|package)://[^)]*/${LibPackage.Name}@.*\\)|at pkl\\..*""".r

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
          .getOrElse(os.Path(PklCache.default))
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

  /** Which of the workspace's files each of them imports, as far as the entry
    * reaches. `None` as [[importGraph]].
    */
  def importsByFile(
      dashboardsDir: os.Path,
      entryFile: String
  ): Option[Map[os.Path, Set[os.Path]]] = serialized {
    def own(uri: URI) =
      Option
        .when(uri.getScheme == "file")(fileOf(uri))
        .filter(_.startsWith(dashboardsDir))
    analysed(
      dashboardsDir,
      dashboardsDir / os.SubPath(entryFile),
      Try(loadProject(dashboardsDir)).toOption.flatten
    ).map(
      _.imports.asScala.toList
        .flatMap((uri, imports) =>
          own(uri).map(_ -> imports.asScala.flatMap(i => own(i.uri)).toSet)
        )
        .toMap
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
  ): Option[Set[URI]] =
    analysed(dashboardsDir, entry, project)
      .map(graph =>
        graph.imports.keySet.asScala.toSet ++
          graph.resolvedImports.values.asScala.toSet
      )
      .filter(_.nonEmpty)

  private def analysed(
      dashboardsDir: os.Path,
      entry: os.Path,
      project: Option[Project]
  ): Option[ImportGraph] = {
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
      analyzer.importGraph(entry.toNIO.toUri)
    }.toOption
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
          .map(fileOf)
          .filter(_.startsWith(dashboardsDir))
      )
      .filter(_.nonEmpty)
      .getOrElse(superset(dashboardsDir)) + entry

  /** The file of a `file:` URI of Pkl's, which leaves a letter outside ASCII as
    * it is where an import names it; Java then refuses it ("Bad escape").
    */
  def fileOf(uri: URI): os.Path =
    os.Path(java.nio.file.Paths.get(URI.create(uri.toASCIIString)))

  // Over-watching is harmless: any change re-evaluates everything.
  private def superset(dashboardsDir: os.Path): Set[os.Path] =
    os.walk(dashboardsDir)
      .filter(p => os.isFile(p) && p.ext == "pkl")
      .toSet
}
