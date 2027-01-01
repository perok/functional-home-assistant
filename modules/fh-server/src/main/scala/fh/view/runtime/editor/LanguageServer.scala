package fh.view.runtime.editor

import fh.view.build.{PklBuild, PklLspProject}

import cats.effect.IO
import fs2.io.process.ProcessBuilder
import io.circe.Json
import io.circe.parser.parse

/** The program that answers the editor about Pkl, one process per page
  * ([[LspBridge]]).
  */
private[view] enum LanguageServer {

  /** The default: a native binary, up in milliseconds. */
  case Pkls(binary: os.Path)

  /** Apple's own, on a JVM: what to go back to while pkls is young. */
  case PklLsp(jar: os.Path)

  def name: String = this match
    case Pkls(_)   => "pkls"
    case PklLsp(_) => "pkl-lsp"

  def path: os.Path = this match
    case Pkls(binary) => binary
    case PklLsp(jar)  => jar

  /** Once a connection: it evaluates the workspace's project, and waits for an
    * evaluation under way.
    */
  private[runtime] def launch(workspace: os.Path): IO[LanguageServer.Launch] =
    IO.blocking {
      val cache = PklBuild.workspaceCacheDir(workspace)
      LanguageServer.Launch(process(workspace, cache), options(cache))
    }

  private def process(workspace: os.Path, cache: os.Path): ProcessBuilder = {
    val program = this match
      case Pkls(binary) => ProcessBuilder(binary.toString)
      case PklLsp(jar)  =>
        ProcessBuilder(
          LanguageServer.javaExecutable,
          LanguageServer.JvmOptions :+ "-jar" :+ jar.toString
        )
    // Nothing else of this process' environment, which holds HA's token.
    program
      .withInheritEnv(false)
      .withExtraEnv(
        Map(
          "PATH" -> sys.env.getOrElse("PATH", "/usr/bin:/bin"),
          // Both find packages only under this, through the link the build keeps.
          "XDG_CACHE_HOME" -> PklLspProject.cacheHome(cache).toString,
          PklLspProject.DescribedEnv -> PklLspProject
            .described(workspace)
            .toString
        )
      )
  }

  private def options(cache: os.Path): Json = this match
    case Pkls(_) =>
      val cli = PklLspProject.cli(cache)
      Json.obj(
        "pkl" -> Json.obj(
          "cli" -> Json.obj("path" -> Json.fromString(cli.toString))
        )
      )
    case PklLsp(_) => Json.obj()

  /** What to ask before anything the page has to say of its files. pkls keeps
    * what it learnt of a project until `PklProject` changes, which a new dump
    * does not do, and answers without the packages while it is learning.
    */
  private[editor] def sync: Option[String] = this match
    case Pkls(_) =>
      Some(
        Json
          .obj(
            "jsonrpc" -> Json.fromString("2.0"),
            "id" -> Json.fromString(LanguageServer.SyncId),
            "method" -> Json.fromString("pkl/syncProjects")
          )
          .noSpaces
      )
    case PklLsp(_) => None
}

private[view] object LanguageServer {

  /** @param options
    *   what `initialize` says besides the client's own
    */
  final case class Launch(process: ProcessBuilder, options: Json)

  private val SyncId = "fh-sync"

  /** Whether this is the answer to [[LanguageServer.sync]]. */
  private[editor] def synced(message: String): Boolean =
    message.contains(SyncId) &&
      parse(message).toOption
        .exists(_.hcursor.get[String]("id").contains(SyncId))

  // A page's is mostly start-up: C2 and G1
  // cost it half its CPU and win no time back, not in completion either. The
  // heap is room for a workspace of 13 files, all open, which 128M held too;
  // one that outgrows it ends, which the page says, instead of going silent.
  private val JvmOptions = List(
    "-XX:TieredStopAtLevel=1",
    "-XX:+UseSerialGC",
    "-Xmx192m",
    "-XX:+ExitOnOutOfMemoryError"
  )

  /** pkl-lsp needs JDK 23+, and this app may run on an older one, so neither
    * `PATH` nor this JVM is trusted blindly: `PKL_LSP_JAVA`, this JVM if new
    * enough, the newest installed 23+, else this JVM (which fails visibly).
    */
  private def javaExecutable: String = {
    def bin(home: os.Path): String = (home / "bin" / "java").toString
    val self = os.Path(System.getProperty("java.home"))
    sys.env
      .get("PKL_LSP_JAVA")
      .filter(_.nonEmpty)
      .orElse(Option.when(Runtime.version().feature() >= 23)(bin(self)))
      .orElse(discoverJdk23)
      .getOrElse(bin(self))
  }

  private def discoverJdk23: Option[String] = {
    val roots = List(
      os.root / "usr" / "lib" / "jvm",
      os.root / "Library" / "Java" / "JavaVirtualMachines"
    )
    roots
      .filter(os.exists)
      .flatMap(r => os.list(r).filter(os.isDir))
      .map(d =>
        if (os.exists(d / "Contents" / "Home")) d / "Contents" / "Home" else d
      )
      .flatMap(home =>
        featureVersion(home)
          .filter(_ >= 23)
          .map(_ -> (home / "bin" / "java"))
      )
      .filter { case (_, java) => os.exists(java) }
      .sortBy(-_._1)
      .headOption
      .map(_._2.toString)
  }

  // `JAVA_VERSION` from `release`: `"25.0.3"` -> 25, `"1.8.0"` -> 8.
  private def featureVersion(home: os.Path): Option[Int] =
    scala.util
      .Try {
        os.read
          .lines(home / "release")
          .find(_.startsWith("JAVA_VERSION="))
          .map(_.split('=')(1).trim.replace("\"", ""))
          .map(_.stripPrefix("1.").takeWhile(_.isDigit).toInt)
      }
      .toOption
      .flatten
}
