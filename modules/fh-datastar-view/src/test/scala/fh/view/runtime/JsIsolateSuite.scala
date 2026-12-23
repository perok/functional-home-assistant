package fh.view.runtime

import fh.view.testkit.DumpOnTimeout

import cats.effect.IO

import scala.concurrent.duration.*
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

/** The isolate library and the polyglot jars are resolved from one version
  * string in `build.sbt`, and a mismatch between them runs silently — correct
  * output, a different GraalJS
  * (`docs/issue-report-3-graalvm-polyglot-isolate.md`). `Engine.getVersion`
  * reports the LIBRARY's version, so compare it to the jars'.
  */
class JsIsolateSuite extends DumpOnTimeout {

  test("the isolate library is the polyglot jars' version") {
    // GraalVM publishes no isolate for macOS, where the minifier falls back.
    assume(sys.props("os.name") == "Linux", "no isolate off Linux")
    val jars = Option(
      getClass.getResourceAsStream(
        "/META-INF/graalvm/org.graalvm.polyglot/version"
      )
    ).map(in => Using.resource(in)(s => String(s.readAllBytes(), UTF_8).trim))
      .getOrElse(fail("no polyglot version resource on the classpath"))
    JsIsolate.engine
      .use(e => IO(assertEquals(e.getVersion, jars)))
      .recover {
        // A second test run in one sbt server: the native library is still
        // bound to the first run's classloader. CI runs once per JVM.
        case e: IllegalStateException
            if e.getMessage.contains("already loaded in another classloader") =>
          assume(false, "isolate held by an earlier run; restart sbt")
      }
  }

  test("a context closes while a script still runs on it") {
    JsIsolate.engineOrInHeap(_ => IO.unit).use { engine =>
      JsIsolate.context(engine).allocated.flatMap { (ctx, release) =>
        for {
          running <- IO
            .blocking(ctx.eval("js", "while (true) {}"))
            .attempt
            .start
          // Long enough for the loop to be running: too short passes falsely.
          _ <- IO.sleep(500.millis)
          _ <- release
          ended <- running.joinWithNever.timeout(60.seconds)
        } yield assert(ended.isLeft, "the loop ended by itself")
      }
    }
  }
}
