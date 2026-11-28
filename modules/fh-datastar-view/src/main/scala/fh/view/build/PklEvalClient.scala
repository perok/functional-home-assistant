package fh.view.build

import java.io.{InputStream, OutputStream}
import java.nio.file.Path
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** The server's half of [[PklEvalWorker]]: one process for the server, kept
  * between evaluations, respawned when it exits (its idle timer, a crash, an
  * OOM) and killed with the JVM.
  *
  * `PklBuild` serialises evaluations, so the process serves one at a time; the
  * `synchronized` here is about the fields, not about concurrency of evals.
  * Serialising is what the in-process path does too (pkl's stdlib ASTs are
  * shared), so switching modes does not change ordering.
  */
private[build] object PklEvalClient {

  private val WorkerClass = "fh.view.build.PklEvalWorker"

  private var process: Process | Null = null
  private var in: InputStream | Null = null
  private var out: OutputStream | Null = null
  private var hooked = false

  private val maxHeap = sys.env.getOrElse("FH_PKL_WORKER_XMX", "256M")

  /** `Left` is what an author sees: a pkl error, verbatim. A transport failure
    * gets one respawn, because the worker exits on its own when idle.
    */
  def eval(
      dir: os.Path,
      entry: String,
      cache: os.Path
  ): Either[String, String] = this.synchronized {
    // Left: dead transport. Right(Left): an author error. Right(Right): JSON.
    def attempt(): Either[String, Either[String, String]] =
      try {
        if (process == null || !process.nn.isAlive) {
          stop()
          start()
        }
        val out0 = out.nn
        out0.write(
          PklEvalWire
            .request(dir.toString, entry, cache.toString)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        )
        out0.write('\n')
        out0.flush()
        PklEvalWire.readReply(in.nn)
      } catch {
        case NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.toString))
      }

    attempt() match {
      case Right(Right(json)) => Right(json)
      case Right(Left(error)) => Left(error)
      case Left(dead)         =>
        stop()
        attempt() match {
          case Right(Right(json)) => Right(json)
          case Right(Left(error)) => Left(error)
          case Left(again)        => Left(s"$dead; the retry said: $again")
        }
    }
  }

  private def start(): Unit = {
    val cmd = List(
      javaExecutable,
      // C2 never pays for itself in an editing session; C1 alone starts the
      // worker sooner. Its own heap is bounded and independent of max_heap,
      // which bounds the server.
      "-XX:TieredStopAtLevel=1",
      "-XX:+UseSerialGC",
      s"-Xmx$maxHeap",
      "-XX:+ExitOnOutOfMemoryError",
      "--enable-native-access=ALL-UNNAMED",
      "-cp",
      classpath,
      WorkerClass
    )
    val builder = new ProcessBuilder(cmd.asJava)
    // The worker writes the reply on stdout; anything it logs stays visible
    // in the add-on's log, where a crash is otherwise invisible.
    builder.redirectError(ProcessBuilder.Redirect.INHERIT)
    val started = builder.start()
    process = started
    in = started.getInputStream
    out = started.getOutputStream
    if (!hooked) {
      hooked = true
      Runtime.getRuntime.addShutdownHook(new Thread(() => stop()))
    }
  }

  private def stop(): Unit = {
    val p = process
    process = null
    in = null
    out = null
    if (p != null) {
      p.nn.destroy()
      try {
        val _ = p.nn.waitFor(2, TimeUnit.SECONDS)
      } catch { case NonFatal(_) => () }
      if (p.nn.isAlive) {
        val _ = p.nn.destroyForcibly()
      }
    }
  }

  private def javaExecutable: String =
    ProcessHandle.current.info.command.orElse("java")

  /** The add-on's `-cp` is the whole classpath, but under sbt `java.class.path`
    * is the launcher's and the test classpath lives only in the loaders.
    */
  private def classpath: String = {
    val loaders = Iterator
      .iterate[ClassLoader | Null](getClass.getClassLoader)(_.nn.getParent)
      .takeWhile(_ != null)
    val fromLoaders = loaders.flatMap {
      case u: java.net.URLClassLoader =>
        u.getURLs.nn.iterator.map(url => Path.of(url.nn.toURI).toString)
      case _ => Iterator.empty
    }
    (fromLoaders ++ System
      .getProperty("java.class.path")
      .nn
      .split(java.io.File.pathSeparatorChar)).distinct
      .mkString(java.io.File.pathSeparator)
  }
}
