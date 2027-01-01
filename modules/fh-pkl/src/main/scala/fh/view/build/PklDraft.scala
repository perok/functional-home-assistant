package fh.view.build

import cats.syntax.all.*
import io.circe.parser
import org.pkl.core.{Evaluator, EvaluatorBuilder, ModuleSource, OutputFormat}
import org.pkl.core.project.Project

import scala.util.control.NonFatal

import PklDraft.*

/** Evaluates a workspace's modules with a text that is not on its disk, over
  * and over, for the editor's preview.
  *
  * Pkl keeps a module by its URI for as long as an evaluator lives, so each
  * step is a copy of the sources in a directory of its own, and the evaluator
  * then has the library and the dump from the step before: a page takes a third
  * of the time. They stand under one `PklProject`, since `@` is resolved only
  * below the directory that has it.
  */
final class PklDraft(workspace: os.Path) {

  private val home = os.temp.dir(prefix = "fh-draft")
  private var pinned = Pinned.empty
  private var steps = 0

  /** What each of `entries` renders with `sources` as the workspace's modules,
    * and where that copy of them is until the next step. An error names the
    * workspace's files. `keep` the evaluator for the next: not after a whole
    * site, which leaves it holding one.
    */
  def eval(
      sources: Sources,
      entries: List[String],
      keep: Boolean
  ): Either[String, Step] = PklBuild.serialized {
    val now = Pinned.of(workspace)
    if (now != pinned) {
      PklBuild.dropKept()
      os.list(home).foreach(os.remove.all(_))
      now.writeTo(home)
      pinned = now
    }
    os.remove.all(home / steps.toString)
    steps += 1
    val at = home / steps.toString
    others(workspace).foreach(p =>
      os.copy(p, at / p.relativeTo(workspace), createFolders = true)
    )
    sources.foreach((name, text) =>
      os.write(at / os.SubPath(name), text, createFolders = true)
    )
    try {
      val evaluator = PklBuild.kept(this, open())
      entries
        .traverse { entry =>
          val source = ModuleSource.path((at / os.SubPath(entry)).toNIO)
          val text = evaluator.evaluateOutputText(source)
          val places = CardPlaces.of(evaluator, source, at)
          parser
            .parse(text)
            .bimap(
              _.message,
              entry -> SourceEval.Result(_, Set.empty, places, sources)
            )
        }
        .map(rendered =>
          Step(rendered.toMap, sources.keySet.map(at / os.SubPath(_)))
        )
    } catch {
      case NonFatal(e) =>
        Left(
          PklBuild
            .authorsFrames(Option(e.getMessage).getOrElse(e.toString))
            .replace(uriOf(at), uriOf(workspace))
        )
    } finally if (!keep) PklBuild.dropKept()
  }

  private def open(): Evaluator = {
    val builder = EvaluatorBuilder.preconfigured()
    val project = home / "PklProject"
    if (os.exists(project)) {
      val _ = builder.applyFromProject(Project.loadFromPath(project.toNIO))
    }
    builder
      .setModuleCacheDir(PklBuild.workspaceCacheDir(workspace).toNIO)
      .setOutputFormat(OutputFormat.JSON)
      .build()
  }

  /** Let go of what is kept for the next step. */
  def rest(): Unit = PklBuild.serialized(PklBuild.dropKept(this))

  def close(): Unit = PklBuild.serialized {
    PklBuild.dropKept(this)
    os.remove.all(home)
  }
}

object PklDraft {

  /** A workspace's own modules: their text, by name as the editor has it. */
  type Sources = Map[String, String]

  final case class Step(
      rendered: Map[String, SourceEval.Result],
      files: Set[os.Path]
  )

  def sourcesOf(workspace: os.Path): Sources =
    files(workspace)
      .filter(_.ext == "pkl")
      .map(p => p.relativeTo(workspace).toString -> os.read(p))
      .toMap

  /** What a module may `read`. */
  private def others(workspace: os.Path): Seq[os.Path] =
    files(workspace).filter(_.ext != "pkl")

  private def files(workspace: os.Path): Seq[os.Path] =
    os.walk(
      workspace,
      skip = p => p.last.startsWith(".") || p.last.startsWith("PklProject")
    ).filter(os.isFile(_))

  private def uriOf(dir: os.Path): String = dir.toNIO.toUri.toString

  /** What `@` resolves by, as the last build left it: a change of it unsaved is
    * not drafted.
    */
  private final case class Pinned(files: List[(os.SubPath, String)])
      derives CanEqual {
    def writeTo(dir: os.Path): Unit =
      files.foreach((p, text) => os.write(dir / p, text, createFolders = true))
  }

  private object Pinned {
    val empty: Pinned = Pinned(Nil)

    /** What `base.pkl` reads, but for the token in `user_secret.json`: the last
      * build has fetched every package. The rest of `.fh` is not a draft's, and
      * `sessions.json` changes at each login.
      */
    private val Names: List[os.SubPath] = List(
      os.sub / "PklProject",
      os.sub / "PklProject.deps.json",
      os.sub / ".fh" / "base.pkl",
      os.sub / ".fh" / "machine.json",
      os.sub / ".fh" / "pins.json"
    )

    def of(workspace: os.Path): Pinned = {
      Pinned(
        Names
          .map(workspace / _)
          .filter(os.isFile(_))
          .map(p => p.subRelativeTo(workspace) -> os.read(p))
      )
    }
  }
}
