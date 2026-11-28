package fh.view.build

import org.pkl.core.project.Project
import org.pkl.core.{EvaluatorBuilder, ModuleSource, OutputFormat}

import java.io.{ByteArrayOutputStream, InputStream, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

/** The site evaluation in a JVM that outlives one evaluation: the same idea as
  * `LspBridge`'s one-pkl-lsp-per-session, with an editing session instead of a
  * socket as the scope. It exists because pkl-core's stdlib is a JVM-wide
  * static whose Truffle inline caches keep the evaluated site reachable, so an
  * in-process evaluation raises the server's live set by ~85 MB and, on a small
  * heap, its committed size with it (docs/plan-memory-runtime.md).
  *
  * This is the child side. The parent ([[PklEvalClient]]) keeps the project,
  * the lockfile, the import graph and the site-eval cache; only the rendered
  * JSON crosses. It exits after `FH_PKL_WORKER_IDLE_MS` without a request (60
  * s) or `FH_PKL_WORKER_EVALS` evaluations (20), so an idle add-on holds
  * nothing of it — which is the state the supervisor reports.
  */
object PklEvalWorker {

  private def envLong(name: String, default: Long): Long =
    sys.env.get(name).flatMap(_.toLongOption).getOrElse(default)

  def main(args: Array[String]): Unit = {
    val idleMs = envLong("FH_PKL_WORKER_IDLE_MS", 60_000L)
    val maxEvals = envLong("FH_PKL_WORKER_EVALS", 20L)
    val in = new java.io.BufferedInputStream(System.in)
    val out = new java.io.BufferedOutputStream(System.out)
    var evals = 0L
    var running = true
    while (running && evals < maxEvals) {
      PklEvalWire.readLine(in, idleMs) match {
        case None =>
          // Idle or EOF: either way, this JVM goes away whole.
          running = false
        case Some(request) =>
          val reply = PklEvalWire.fields(request) match {
            case Some(Seq(dir, entry, cache)) =>
              try Right(evaluate(Path.of(dir), entry, Path.of(cache)))
              catch {
                case NonFatal(e) =>
                  Left(Option(e.getMessage).getOrElse(e.toString))
              }
            case _ => Left(s"malformed request: $request")
          }
          PklEvalWire.writeReply(out, reply)
          evals += 1
      }
    }
    // Not `sys.exit`: Truffle's threads must not keep this JVM alive, and
    // nothing here needs a shutdown hook.
    Runtime.getRuntime.halt(0)
  }

  /** The evaluation itself: pkl's own output text, as `pkl eval -f json`
    * renders it. The parent has already resolved the lockfile and the module
    * cache dir, so this only loads the project and evaluates.
    */
  private def evaluate(dir: Path, entry: String, cache: Path): String = {
    val builder = EvaluatorBuilder.preconfigured()
    val projectFile = dir.resolve("PklProject")
    if (Files.exists(projectFile))
      builder.applyFromProject(Project.loadFromPath(projectFile)): Unit
    builder.setModuleCacheDir(cache)
    val evaluator = builder.setOutputFormat(OutputFormat.JSON).build()
    try
      evaluator.evaluateOutputText(ModuleSource.path(dir.resolve(entry)))
    finally evaluator.close()
  }
}

/** The wire between the server and [[PklEvalWorker]]: one request line and one
  * length-prefixed reply. NUL separates the request fields because no path
  * contains one, so nothing needs escaping; the reply carries its payload's
  * length so multi-megabyte JSON crosses without a second encoding pass.
  */
private[build] object PklEvalWire {

  private val FieldSeparator = '\u0000'

  def request(dir: String, entry: String, cache: String): String =
    s"EVAL$FieldSeparator$dir$FieldSeparator$entry$FieldSeparator$cache"

  def fields(line: String): Option[Seq[String]] =
    line.split(FieldSeparator) match {
      case Array("EVAL", dir, entry, cache) => Some(Seq(dir, entry, cache))
      case _                                => None
    }

  def writeReply(out: OutputStream, reply: Either[String, String]): Unit = {
    val (tag, text) = reply.fold(e => "ERR" -> e, j => "OK" -> j)
    val bytes = text.getBytes(UTF_8)
    out.write(s"$tag ${bytes.length}\n".getBytes(UTF_8))
    out.write(bytes)
    out.flush()
  }

  /** Reads one reply. `None` means the stream ended or the worker is gone,
    * which the caller treats as a reason to respawn.
    */
  def readReply(in: InputStream): Either[String, Either[String, String]] =
    readLine(in, 0) match {
      case None         => Left("the evaluation worker closed the stream")
      case Some(header) =>
        header.split(' ') match {
          case Array(tag @ ("OK" | "ERR"), length) =>
            length.toIntOption
              .filter(_ >= 0)
              .flatMap(readExactly(in, _)) match {
              case None =>
                Left("the evaluation worker closed the stream mid-reply")
              case Some(bytes) =>
                val text = new String(bytes, UTF_8)
                Right(if (tag == "OK") Right(text) else Left(text))
            }
          case _ => Left(s"unexpected reply: $header")
        }
    }

  /** One line, or `None` at EOF or after `idleMs` without a byte (0 = wait
    * forever). Polling rather than a blocking read is what makes an idle exit
    * possible on a pipe.
    */
  def readLine(in: InputStream, idleMs: Long): Option[String] = {
    val buf = new ByteArrayOutputStream()
    val started = System.nanoTime
    var result: Option[String] = None
    var running = true
    while (running) {
      if (in.available() > 0) {
        val b = in.read()
        if (b < 0) {
          result = Option.when(buf.size > 0)(buf.toString(UTF_8))
          running = false
        } else if (b == '\n') {
          result = Some(buf.toString(UTF_8))
          running = false
        } else buf.write(b)
      } else if (
        idleMs > 0 && (System.nanoTime - started) / 1_000_000 >= idleMs
      )
        running = false
      else Thread.sleep(25)
    }
    result
  }

  private def readExactly(in: InputStream, length: Int): Option[Array[Byte]] = {
    val bytes = new Array[Byte](length)
    var offset = 0
    var ok = true
    while (ok && offset < length) {
      val read = in.read(bytes, offset, length - offset)
      if (read < 0) ok = false else offset += read
    }
    Option.when(ok)(bytes)
  }
}
