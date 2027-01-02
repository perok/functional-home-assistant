package fh.view.runtime.editor

import cats.effect.IO
import cats.syntax.all.*
import fh.view.build.{DumpPackage, LibPackage, PackageRef, PklBuild, Site}
import io.circe.{Decoder, Encoder}

/** The files of a workspace the editor offers, which are all it writes: a file
  * is named by its segments, and any other name is none. It reads those of the
  * library and the dump as well, by the names an import has for them
  * (`@fh-dashboard/components.pkl`).
  */
private[runtime] final class EditorFiles(dashboardsDir: os.Path) {
  import EditorFiles.*

  /** `read` is [[read]]'s, where that is known. */
  def list(read: Option[Set[os.Path]]): IO[List[Source]] =
    IO.blocking {
      val (top, lib, project) = scanSources
      def source(name: String, p: os.Path, kind: String) =
        Source(
          name,
          p.toString,
          kind,
          os.mtime(p),
          read.map(r => !deletable(p) || r.contains(p))
        )
      top
        .map(p =>
          source(
            p.last,
            p,
            if (p.last == Site.EntryFile) "entry" else "module"
          )
        )
        .sortBy(_.name) ++
        lib.map(p => source(s"lib/${p.last}", p, "lib")).sortBy(_.name) ++
        project.map(source(EditorRoutes.Manifest, _, "manifest"))
    }

  /** The files the entrypoint reads, from disk now, not the running site. A
    * failed analysis gives more than those.
    */
  def read: IO[Set[os.Path]] =
    IO.blocking(PklBuild.fileImports(dashboardsDir, Site.EntryFile))

  /** Not what a site cannot be without. */
  private def deletable(p: os.Path): Boolean =
    p != dashboardsDir / Site.EntryFile &&
      p != dashboardsDir / EditorRoutes.Manifest

  /** Puts it away, and says where. None where there is no such file, or it may
    * not go.
    */
  def delete(file: List[String]): IO[Option[String]] =
    editable(file).filter(deletable).flatTraverse { p =>
      IO.realTimeInstant.flatMap(now =>
        IO.blocking(Option.when(os.exists(p)) {
          val kept = os.sub / ".fh" / "deleted" /
            s"${p.last}.${now.toString.replace(':', '-')}"
          os.move(p, dashboardsDir / kept, createFolders = true)
          kept.toString
        })
      )
    }

  /** None where there is no such file. */
  def text(file: List[String]): IO[Option[String]] =
    file match {
      case s"@$name" :: inside if Packages.contains(name) =>
        PackageRef
          .locked(dashboardsDir, name)
          .flatMap(_.flatTraverse { ref =>
            IO.blocking(PklBuild.workspaceCacheDir(dashboardsDir))
              .flatMap(ref.text(_, inside.mkString("/")))
          })
      case _ =>
        editable(file).flatTraverse(p =>
          IO.blocking(Option.when(os.exists(p))(os.read(p)))
        )
    }

  /** Over whatever is there, in this order, and close enough together to be
    * taken up as one change. None is written where one may not be: those.
    */
  def put(files: List[Sent]): IO[Either[List[String], List[Saved]]] = {
    val (refused, sent) = files.partitionMap(f =>
      editable(f.file.split("/", -1).toList).map(_ -> f.text).toRight(f.file)
    )
    if (refused.nonEmpty) IO.pure(Left(refused))
    else
      IO.blocking(sent.map((p, text) => p -> write(p, text)))
        .flatMap(written => read.map(r => written.map(saved(r, _, _))))
        .map(Right(_))
  }

  /** Over the text the editor had; or else what is there now. */
  def save(
      file: List[String],
      text: String,
      replaces: String
  ): IO[Option[Either[String, Saved]]] =
    editable(file).traverse(p =>
      IO.blocking {
        val now = if (os.exists(p)) os.read(p) else ""
        Either.cond(
          sameText(now, replaces) || now == text,
          write(p, text),
          now
        )
      }.flatMap(_.traverse(changed => read.map(saved(_, p, changed))))
    )

  /** Whether it was another text. Identical bytes are skipped: touching the
    * file re-evaluates the site and repaints every connected browser.
    */
  private def write(p: os.Path, text: String): Boolean = {
    val same = os.exists(p) && os.read(p) == text
    if (!same) os.write.over(p, text)
    !same
  }

  private def saved(
      reads: Set[os.Path],
      path: os.Path,
      changed: Boolean
  ): Saved =
    Saved(
      path.relativeTo(dashboardsDir).toString,
      path == dashboardsDir / Site.EntryFile || reads.contains(path),
      changed
    )

  // Blocking.
  private def scanSources: (List[os.Path], List[os.Path], Option[os.Path]) = {
    def pklFilesIn(dir: os.Path): List[os.Path] =
      if (os.exists(dir))
        os.list(dir)
          .filter(p => os.isFile(p) && p.last.endsWith(".pkl"))
          .toList
      else Nil

    // An edit takes effect: `PklBuild.staleLockfile` re-resolves on mtime.
    val manifest = dashboardsDir / EditorRoutes.Manifest
    (
      pklFilesIn(dashboardsDir),
      pklFilesIn(dashboardsDir / "lib").filter(_.last != "dump.pkl"),
      Option.when(os.exists(manifest))(manifest)
    )
  }

  /** `<name>.pkl`, `lib/<name>.pkl` or `PklProject` only, each segment a
    * [[EditorFiles.SafeName]]: no traversal.
    */
  private def editable(segs: List[String]): Option[os.Path] = {
    val ok =
      segs.nonEmpty &&
        segs.forall(EditorFiles.SafeName.matches) &&
        (segs.last.endsWith(".pkl") ||
          segs == List(EditorRoutes.Manifest)) &&
        segs.last != "dump.pkl"
    if (!ok) None
    else
      segs match {
        case name :: Nil          => Some(dashboardsDir / name)
        case "lib" :: name :: Nil => Some(dashboardsDir / "lib" / name)
        case _                    => None
      }
  }
}

private[runtime] object EditorFiles {

  /** The packages whose files can be read. */
  private val Packages = Set(LibPackage.Name, DumpPackage.Name)

  /** `path` is the document's for the language server, `changed` when it was
    * last written, `used` whether the entrypoint reads it, once that is known.
    */
  final case class Source(
      name: String,
      path: String,
      kind: String,
      changed: Long,
      used: Option[Boolean]
  ) derives Encoder.AsObject

  /** A file's whole text, by its path in the workspace. */
  final case class Sent(file: String, text: String) derives Decoder

  /** `used`: whether the entrypoint reads this file. A note, not a gate: a gate
    * would refuse the first half of every two-file change. `changed`: so
    * `fh write` does not report work it did not do.
    */
  final case class Saved(written: String, used: Boolean, changed: Boolean)
      derives Encoder.AsObject

  /** As CodeMirror has a text, whose lines end in `\n` whatever the file's do.
    */
  private def sameText(a: String, b: String): Boolean =
    a.replaceAll("\r\n?", "\n") == b.replaceAll("\r\n?", "\n")

  // Letters of any language. Starting with one rejects dot-files and `..`.
  private val SafeName =
    """^[\p{L}\p{N}][\p{L}\p{N}\p{M} ._-]*$""".r
}
