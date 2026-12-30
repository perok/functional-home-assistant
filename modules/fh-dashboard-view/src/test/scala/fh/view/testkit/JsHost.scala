package fh.view.testkit

import cats.effect.{IO, Resource}
import io.circe.{Decoder, Json}
import io.circe.syntax.*

import java.io.{BufferedReader, BufferedWriter}
import java.nio.charset.StandardCharsets.UTF_8

/** JavaScript for the suites, on the Node the frontend's build needs anyway: V8
  * compiles what GraalJS on a stock JDK can only interpret, and the oracle's
  * pages are most of what the suites compute. One process, asked one thing at a
  * time (`js-host.cjs`).
  */
final class JsHost private (in: BufferedReader, out: BufferedWriter) {

  private def ask(op: String, fields: (String, Json)*): Json = synchronized {
    out.write(Json.obj(("op" -> op.asJson) +: fields*).noSpaces)
    out.write('\n')
    out.flush()
    val line = Option(in.readLine).getOrElse(
      throw IllegalStateException("node ended; what it said is above")
    )
    val reply = io.circe.parser.parse(line).fold(throw _, _.hcursor)
    reply.get[String]("error").foreach(e => throw IllegalStateException(e))
    reply.get[Json]("value").fold(throw _, identity)
  }

  private def number(value: Json): Int = value.as[Int].fold(throw _, identity)

  /** `source`, compiled once for every context that runs it. */
  def compile(name: String, source: String): JsHost.Script =
    JsHost.Script(
      number(ask("compile", "name" -> name.asJson, "source" -> source.asJson))
    )

  /** A context of its own, with the language's globals and `globals`. */
  def open(globals: (String, String)*): Context =
    Context(number(ask("open", "globals" -> globals.toMap.asJson)))

  final class Context private[JsHost] (id: Int) extends AutoCloseable {

    private def here(op: String, fields: (String, Json)*): Json =
      ask(op, ("context" -> id.asJson) +: fields*)

    def run(script: JsHost.Script): Unit = {
      val _ = here("run", "script" -> script.id.asJson)
    }

    def eval[A: Decoder](source: String): A =
      here("eval", "source" -> source.asJson).as[A].fold(throw _, identity)

    /** `target.method(args)`; null for what is no string, number or boolean.
      */
    def call(target: String, method: String, args: Json*): Json =
      here(
        "call",
        "object" -> target.asJson,
        "method" -> method.asJson,
        "args" -> args.asJson
      )

    /** Calls `target.method()` until it is false. */
    def exhaust(target: String, method: String): Unit = {
      val _ = here(
        "exhaust",
        "object" -> target.asJson,
        "method" -> method.asJson
      )
    }

    def close(): Unit = { val _ = here("close") }
  }
}

object JsHost {

  final class Script private[JsHost] (private[JsHost] val id: Int)

  val start: Resource[IO, JsHost] =
    Resource
      .make(IO.blocking {
        // A cap, since V8 otherwise lets closed contexts pile up to gigabytes
        // before it collects them, and several suites run at once.
        ProcessBuilder(
          "node",
          "--max-old-space-size=512",
          "-e",
          resource("/fh/js-host.cjs")
        )
          .redirectError(ProcessBuilder.Redirect.INHERIT)
          .start()
      })(p => IO.blocking { val _ = p.destroy() })
      .map(p => JsHost(p.inputReader(UTF_8), p.outputWriter(UTF_8)))

  def resource(path: String): String =
    Option(getClass.getResourceAsStream(path))
      .map(in =>
        try new String(in.readAllBytes, UTF_8)
        finally in.close()
      )
      .getOrElse(
        throw IllegalStateException(s"$path is not on the test classpath")
      )
}
