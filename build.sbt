import smithy4s.codegen.Smithy4sCodegenPlugin

val http4sVersion = "0.23.37"
// log4cats already arrives transitively (http4s logs through it); named here
// so the version the app logs on is chosen rather than inherited.
val log4catsVersion = "2.8.0"
val otel4sVersion = "1.3.0"
val hedgehodVersion = "0.15.0"
// Pinned to what otel4s-oteljava resolves, so the exporter cannot drift from
// the SDK it plugs into. otel4s' own SDK modules are NOT used: they moved to a
// separate repo and are still marked experimental.
val otelJavaVersion = "1.68.0"
val otelMiddlewareVersion = "0.19.0"
// Also in `project/plugins.sbt`: the classes and what runs them go together.
val endiveVersion = "1.3.1"

// An artifact the image needs and no classpath may see. `hide` is what keeps it
// off compile, test and assembly while coursier still fetches and checksums it,
// and dependabot still reads the version: an unrelocated JNA 5.14.0 inside a
// shaded CLI jar, which fails `assembly` as soon as any other dependency brings
// its own JNA; and its `exit` notification, which every LSP client sends on
// disconnect, calls exitProcess(0) — embedded, a closed editor tab would kill
// the dashboard.
lazy val PklLsp = config("pkl-lsp").hide

lazy val stagePkls = taskKey[File](
  "Stage pkls, the default language server, for this machine"
)

lazy val stagePklLsp = taskKey[File](
  "Stage the pkl-lsp CLI jar beside the add-on jar"
)

// The hand-off point to the add-on image build, named once at BUILD level
// because it belongs to no single module: `home-addon/Dockerfile` COPYs out of
// it (its paths are relative to the repo root, which is the build context),
// and CI ships it between jobs as the `addon-jar` artifact. Anything that
// stages a file for the image writes here — which is also why the path is not
// a module's own `target`, and why it is a setting rather than
// hand-stitched copies of the same string.
lazy val addonStage =
  settingKey[File]("Where the add-on image build picks its inputs up")
ThisBuild / addonStage := (ThisBuild / baseDirectory).value / "target" / "addon"

/** Copy one resolved jar into the stage under a name that carries no version,
  * so the Dockerfile holds no coordinate.
  *
  * The stamp records the SOURCE's file name, because after the rename nothing
  * about the target says which version is sitting there. Size and mtime cannot
  * substitute: `IO.copyFile` preserves mtime, and two versions of one jar can
  * be the same size, so a skip would leave the wrong bytes under the right
  * name.
  */
def stageResolvedJar(source: File, target: File, log: sbt.util.Logger): File = {
  val stamp = file(target.getPath + ".source")
  val want = source.getName
  if (!target.exists || !stamp.exists || IO.read(stamp).trim != want) {
    IO.copyFile(source, target)
    IO.write(stamp, want)
    log.info(s"staged $want -> $target")
  }
  target
}
val MUnitFramework = new TestFramework("munit.Framework")

// Warnings are advisory while you work and fatal where the flag says so (#115).
// sbt-tpolecat defaults to `CiMode` — fatal — in EVERY invocation, which is why
// this build used to cancel it by excluding `warnError` outright; that made the
// warnings unenforceable anywhere, and #285 (a missing `else` that blanked a
// card) was named by `-Wvalue-discard` and shipped regardless.
//
// The DEFAULT is advisory and the flag is `SBT_TPOLECAT_CI` — the plugin's own
// env var, so nothing here re-reads the environment; `cicd.yml` sets it in the
// job env, which is the one place to look to know what CI enforces. It is not
// inferred from a generic `CI`, so a local run only becomes fatal when someone
// asks for it:
//
//   SBT_TPOLECAT_CI=1 sbt clean compile   # a fresh server, exactly like CI
//   sbt tpolecatCiMode <task>             # in an already-running server
//
// The second form is the one that works day to day: the env is read when the
// build LOADS, so exporting the variable at a shell that talks to a running sbt
// server changes nothing.
//
// `ThisBuild`, not `commonSettings`: the key is a tpolecat BUILD setting, and a
// project-scoped copy is simply never read (measured — the mode stayed
// `CiMode`).
ThisBuild / tpolecatDefaultOptionsMode := org.typelevel.sbt.tpolecat.DevMode

// Scalafix's other half of #115: `sbt scalafixAll` applies `.scalafix.conf`.
// `RemoveUnused` reads the compiler's own -Wunused findings out of semanticdb,
// so it deletes exactly what the gate would fail on.
ThisBuild / semanticdbEnabled := true
ThisBuild / scalafixDependencies += "org.typelevel" %% "typelevel-scalafix" % "0.5.0"

val commonSettings = Seq(
  scalaVersion := "3.10.1",
  libraryDependencies ++= Seq(
    "org.typelevel" %% "cats-effect" % "3.7.1"
  ),
  // sbt packs everything that is in `resourceManaged`, and a run reads the
  // jars: what a generator made before it moved or changed its name was served
  // in place of what is made now.
  Compile / packageBin / mappings := Def.uncached {
    val conv = fileConverter.value
    val managed = (Compile / resourceManaged).value.toPath
    val made = (Compile / managedResources).value.map(_.toPath).toSet
    (Compile / packageBin / mappings).value.filter { (file, _) =>
      val path = conv.toPath(file)
      !path.startsWith(managed) || made(path)
    }
  }
)
// Datastar dashboard: build phase (regenerate dashboard.json) and runtime
// server. There is nothing to name — a workspace has ONE entrypoint,
// `site.pkl`, holding every dashboard it serves (ADR 0021).
addCommandAlias(
  "dashboardBuild",
  "fh-server/runMain fh.view.runtime.BuildApp"
)
addCommandAlias(
  // `sbt 'dashboardServe <dir>'` — the directory is REQUIRED (the alias
  // forwards the rest of the input; the forked run's cwd is the repo root, so a
  // relative path resolves from where sbt was started). The build sets no
  // `DASHBOARDS_DIR`: a default meant every run served one blessed workspace
  // whether or not that was the one you meant, and the add-on names its own in
  // `run.sh` anyway.
  //
  // The run bootstraps a package-form workspace there — its own home/, .fh/,
  // seeded entries, .pkl-cache — gitignored, exactly the shape the add-on
  // writes. So naming a directory that does not exist yet is how you get a
  // fresh scratch workspace, not an error.
  "dashboardServe",
  // Staged first: `run / envVars` points at what these write, and a dev run
  // never assembles, which is the other thing that stages them.
  "; fh-server/stagePkls ; fh-server/stagePklLsp ; fh-server/runMain fh.view.runtime.ServerApp"
)
// Rebaseline snapshots after an INTENTIONAL change.
//
// TWO gates, deliberately, because the two artifacts have opposite risk. The
// wire snapshots are regenerated often and reviewed as a JSON diff; the visual
// PNG baselines must NOT be regenerated on a developer machine at all (font
// rasterization differs from CI's, so a local rebaseline bakes this machine's
// rendering into the repo). One flag for both meant the routine operation
// silently rewrote the dangerous artifact.
//
// A COMMAND, not an `addCommandAlias` chain: sbt aborts the rest of a `;` chain
// when a task fails, so a trailing `sys.props.remove` never ran on the exact
// path that needs it most — leaving the persistent server stuck in regenerate
// mode, where every later run reports green while rewriting files. `try/finally`
// around `Command.process` clears it either way. (`sys.props`, not a shell
// export: sbt 2.0's server keeps its start-time env forever.)
lazy val snapshotUpdateCommands = Seq(
  Command.command("dashboardSnapshotsUpdate") { state =>
    // One process each: of a `;` chain, the first runs and the rest are queued
    // for after the flag is gone.
    List("fh-dashboard-view/testFull", "fh-server/testOnly *SentEventsSuite")
      .foldLeft(state)((s, c) => runWithFlag("FH_UPDATE_SNAPSHOTS", c, s))
  },
  // The goldens against a git revision, ids numbered by first appearance: for
  // a change meant to move only ids.
  Command.args("dashboardGoldensVs", "<rev>") { (state, args) =>
    val flag = "FH_GOLDENS_AGAINST"
    sys.props.put(flag, args.headOption.getOrElse("HEAD"))
    try
      Command.process(
        "fh-dashboard-view/testOnly *RenderGoldenSuite",
        state
      )
    finally sys.props.remove(flag)
  },
  Command.command("dashboardVisualSnapshotsUpdate") { state =>
    runWithFlag(
      "FH_UPDATE_VISUAL_SNAPSHOTS",
      "fh-server/testOnly fh.view.smoke.*",
      state
    )
  }
)

def runWithFlag(flag: String, command: String, state: State): State = {
  sys.props.put(flag, "1")
  try Command.process(command, state)
  finally sys.props.remove(flag)
}

lazy val `ha-api` = project // todo add api layer here as well
  .in(file("modules/ha-api"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .settings(
    commonSettings,
    // smithy4s spells a union's discriminator `$ordinal`, mirroring the name the
    // compiler itself generates for a sealed hierarchy — and Scala 3.9 started
    // warning (E230) that `$` is reserved for exactly that internal use. 14 of
    // them, in `src_managed` only, and `-Werror` makes them a build failure.
    // Scoped to the generated tree rather than excluding `warnError` for the
    // module: the hand-written WebSocket client lives here too and is the half
    // of this project the gate is for.
    scalacOptions += "-Wconf:src=.*src_managed.*&id=E230:s",
    libraryDependencies ++= Seq(
      "com.disneystreaming.smithy4s" %% "smithy4s-core" % smithy4sVersion.value,
      "com.disneystreaming.smithy4s" %% "smithy4s-http4s" % smithy4sVersion.value,
      "org.typelevel" %% "cats-effect" % "3.7.1"
    ),
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-jdk-http-client" % "0.10.0",
      // Logging. No backend here — this is a library; `fh-server`
      // brings the one binding the whole app logs through.
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion
    ),
    libraryDependencies ++= Seq(
      "org.scalameta" %% "munit" % "1.3.7" % Test,
      "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test,
      // Test-only: without a binding on the classpath slf4j prints two
      // "Failed to load class ... StaticLoggerBinder" lines at the top of
      // every run of this module's suites. The app's binding is not visible
      // here, because a library must not impose one.
      "ch.qos.logback" % "logback-classic" % "1.6.10" % Test
    )
  )

// What anything built on Home Assistant's live state needs, whatever it does
// with it: the state store and its feed, the value language (`ValueExpr`, its
// steps and CEL) with the one evaluator, fetches and history, service calls,
// and telemetry. Nothing here knows a dashboard. The packages are those of
// `fh-dashboard-view`, so `private[runtime]` still spans both.
lazy val `fh-ha` = project
  .in(file("modules/fh-ha"))
  .dependsOn(`ha-api`)
  .settings(
    commonSettings,
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-client" % http4sVersion,
      // A provider can serve a socket (`SessionProvider.serves`).
      "org.http4s" %% "http4s-server" % http4sVersion,
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",
      "io.github.iltotore" %% "iron-circe" % "3.4.1",
      // CEL for per-slot value transforms (compile-once/eval-many planner
      // runtime; bundles the extension libraries — string/list/math/bindings/
      // comprehensions — in the same jar).
      "dev.cel" % "cel" % "0.16.0",
      // cel-java's own API takes and returns Guava collections, which Cel.scala
      // builds (`StructType.create`, `CelTypeProvider.types`). cel 0.15 asks
      // for 33.7.2-jre; this pin wins.
      "com.google.guava" % "guava" % "33.8.0-jre",
      // LTTB for chart series. The major version is the class-file baseline:
      // 21, because CI tests on JDK 21 (25.x fails there to load).
      "com.ggalmazor" % "downsampling" % "25.2.0",
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion,
      "org.typelevel" %% "otel4s-oteljava" % otel4sVersion,
      // In-memory span and log-record exporters. The only way to assert that a
      // log record carries the span it was written inside — which is the whole
      // claim `fh.view.telemetry.Logging` makes, and otel4s ships no logs testkit
      // to check it with.
      "io.opentelemetry" % "opentelemetry-sdk-testing" % otelJavaVersion % Test,
      "org.scalameta" %% "munit" % "1.3.7" % Test,
      // Lets tests return IO[Unit] directly (no unsafeRunSync / global runtime)
      // and adds IO-aware assertions (assertIO, IO#assertEquals).
      "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test,
      "org.typelevel" %% "log4cats-testing" % log4catsVersion % Test,
      // Property-based testing: equal byte-slot values must mean equal patch
      // bytes over GENERATED node shapes (ADR 0012), because a missed input
      // fails silently and permanently.
      "qa.hedgehog" %% "hedgehog-core" % hedgehodVersion % Test,
      "qa.hedgehog" %% "hedgehog-runner" % hedgehodVersion % Test,
      "qa.hedgehog" %% "hedgehog-munit" % hedgehodVersion % Test,
      // TestControl.executeEmbed: simulated time for a suite about pacing.
      "org.typelevel" %% "cats-effect-testkit" % "3.7.1" % Test,
      // Reads a drawn chart back, and is the oracle's fake page in
      // `fh-dashboard-view`: the page GET parsed and patched by id as the
      // browser would, to compare with a fresh render.
      "org.jsoup" % "jsoup" % "1.24.1" % Test,
      // A binding for the suites alone: the application brings its own.
      "ch.qos.logback" % "logback-classic" % "1.6.10" % Test
    )
  )

// Pkl evaluated against a typed dump of the home: the dump built from HA's
// registries, packaged and pinned, and an entry evaluated to JSON. What the
// JSON means, the library an entry amends and the workspace's scaffold are the
// application's. Packages as in `fh-ha`.
lazy val `fh-pkl` = project
  .in(file("modules/fh-pkl"))
  .dependsOn(`fh-ha` % "compile->compile;test->test")
  .settings(
    commonSettings,
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",
      // filesystem paths/IO for the build phase
      "com.lihaoyi" %% "os-lib" % "0.11.10",
      // pkl evaluation for the build phase (pure Java, needs JDK 17+). With
      // what it says it needs only at run time: `PklDump` calls its parser's
      // `Lexer`, and `CardPlaces` reads Truffle's source positions.
      "org.pkl-lang" % "pkl-core" % "0.33.2" % "compile->runtime",
      "org.scalameta" %% "munit" % "1.3.7" % Test,
      "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test
    )
  )

lazy val `fh-dashboard-view` = project
  .in(file("modules/fh-dashboard-view"))
  // The test half for its test libraries, and `DumpOnTimeout` and the chart
  // fixtures.
  .dependsOn(`fh-pkl` % "compile->compile;test->test")
  // The frontend (src/js -> vite -> managed resources). `frontendBundle` is a
  // resource generator, so a plain compile/test/assembly builds it; node+npm
  // are therefore a build requirement for this module.
  .enablePlugins(NpmPlugin, WasmPlugin)
  .settings(
    commonSettings,
    // The CSS and JS minifier (its README): Rust, committed as wasm, on the
    // classpath as JVM classes.
    wasmModule := (ThisBuild / baseDirectory).value /
      "modules" / "minify-wasm" / "minify.wasm",
    wasmClassName := "fh.minify.Wasm",
    Compile / unmanagedJars += {
      val jar = wasmJar.value
      Attributed.blank(
        fileConverter.value
          .toVirtualFile(jar.toPath): xsbti.HashedVirtualFileRef
      )
    },
    // The add-on's own site, evaluated here and not on a Pi (`AdminSite`).
    Compile / resourceGenerators += Def.task {
      val dashboards =
        (Compile / resourceDirectory).value / "dashboards"
      val source = dashboards / "admin_site.pkl"
      val out = (Compile / resourceManaged).value / "admin_site.json"
      val stamp = target.value / "admin-site.stamp"
      val build = (ThisBuild / baseDirectory).value / "build.sbt"
      val conv = fileConverter.value
      val cp = (`fh-pkl` / Compile / fullClasspath).value
        .map(e => conv.toPath(e.data).toString)
      val log = streams.value.log
      Def.uncached {
        NpmPlugin.stamped(
          stamp,
          (dashboards / "lib").allPaths.get() ++ Seq(source, build),
          force = !out.exists
        ) {
          log.info(s"evaluating $source")
          val code = Fork.java(
            ForkOptions().withOutputStrategy(OutputStrategy.LoggedOutput(log)),
            Seq(
              "-cp",
              cp.mkString(java.io.File.pathSeparator),
              "fh.view.build.PklText",
              source.getPath,
              out.getPath
            )
          )
          if (code != 0) sys.error(s"$source did not evaluate")
        }
        Seq(out)
      }
    }.taskValue,
    // The browser suites are tagged "Slow", as in `fh-server`.
    Test / testQuick / testOptions +=
      Tests.Argument(MUnitFramework, "--exclude-tags=Slow"),
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-dsl" % http4sVersion,
      "org.http4s" %% "http4s-ember-server" % http4sVersion % Test,
      "org.http4s" %% "http4s-circe" % http4sVersion,
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",
      // mustache templating for runtime value injection (pure Java)
      "com.github.spullara.mustache.java" % "compiler" % "0.9.14",
      // Runs the minifier's classes. The version is `project/plugins.sbt`'s.
      "run.endive" % "runtime" % endiveVersion,
      "run.endive" % "wasi" % endiveVersion,
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion,
      // A binding for the suites alone: `fh-server` brings the application's.
      "ch.qos.logback" % "logback-classic" % "1.6.10" % Test,
      "org.http4s" %% "http4s-server" % http4sVersion,
      "org.http4s" %% "http4s-client" % http4sVersion,
      // Drives a real Chromium in-JVM: the Datastar contract suite here, the
      // smoke suites in `fh-server`.
      "com.microsoft.playwright" % "playwright" % "1.65.2" % Test
    )
  )

// The add-on: boots everything, logs people in through HA, serves the editor,
// and assembles the jar the image runs. What it serves is the modules' below;
// an application beside the dashboard is wired in here.
lazy val `fh-server` = project
  .in(file("modules/fh-server"))
  // The test half for its fixtures and test libraries.
  .dependsOn(`fh-dashboard-view` % "compile->compile;test->test")
  .settings(
    commonSettings,
    run / fork := true,
    // Where the suites find the language servers: tests run in the sbt
    // server's JVM, which no env var set for one command reaches.
    Test / resourceGenerators += Def.task {
      val pkls = stagePkls.value
      val jar = stagePklLsp.value
      val out = (Test / resourceManaged).value
      Def.uncached {
        Seq("pkls-bin.txt" -> pkls, "pkl-lsp-jar.txt" -> jar).map {
          (name, at) =>
            IO.write(out / name, at.getAbsolutePath)
            out / name
        }
      }
    }.taskValue,
    // No DASHBOARDS_DIR here on purpose: a local run serves the workspace it is
    // GIVEN (`sbt 'dashboardServe <dir>'`), and refuses to guess one. See the
    // `dashboardServe` alias above.
    run / envVars ++= (Test / envFromFile).value,
    // The language servers the build stages. The add-on image sets the same
    // variables at its own paths; nothing downloads them at runtime.
    run / envVars += "PKLS_BIN" ->
      ((ThisBuild / addonStage).value / s"pkls-${Pkls.host}").toString,
    run / envVars += "PKL_LSP_JAR" ->
      ((ThisBuild / addonStage).value / "pkl-lsp.jar").toString,
    // Fat jar for the HA add-on image (home-addon/Dockerfile COPYs it from
    // this fixed, gitignored path).
    assembly / mainClass := Some("fh.view.runtime.ServerApp"),
    // pkl-core embeds Truffle, whose versioned classes only load when the
    // (uber) jar manifest says Multi-Release — without it startup fails with
    // "Truffle could not be initialized".
    assembly / packageOptions +=
      Package.ManifestAttributes("Multi-Release" -> "true"),
    assembly / assemblyOutputPath := Def.uncached(
      (ThisBuild / addonStage).value / "fh-dashboard.jar"
    ),
    ivyConfigurations += PklLsp,
    // `Def.uncached` for the reason `NpmPlugin` documents: sbt 2 caches task
    // results by default and a `File` is not a valid cached output, because
    // the graph cannot see whether the file is still where it was put.
    stagePkls := {
      val out = (ThisBuild / addonStage).value
      val log = streams.value.log
      Def.uncached(Pkls.stage(Pkls.host, out, log))
    },
    stagePklLsp := {
      val out = (ThisBuild / addonStage).value
      val resolved = update.value.select(configurationFilter(PklLsp.name))
      val log = streams.value.log
      Def.uncached {
        IO.createDirectory(out)
        // By name, not `.head`: the configuration resolves pkl-lsp's declared
        // dependencies too, and only the shaded CLI jar is runnable.
        val source = resolved
          .find(_.getName.startsWith("pkl-lsp-"))
          .getOrElse(sys.error("no pkl-lsp jar resolved"))
        stageResolvedJar(source, out / "pkl-lsp.jar", log)
      }
    },
    // One `assembly` leaves a complete build context for the Dockerfile.
    assembly := {
      val out = (ThisBuild / addonStage).value
      val log = streams.value.log
      Pkls.Image.foreach(Pkls.stage(_, out, log))
      assembly.dependsOn(stagePklLsp).value
    },
    assembly / assemblyMergeStrategy := {
      // JPMS descriptors from multi-release deps (circe/cats/pkl-core) —
      // meaningless on a flat classpath. Do NOT blanket-discard META-INF:
      // pkl-core and http4s need their META-INF/services entries (the
      // default strategy concatenates those).
      case "module-info.class" => MergeStrategy.discard
      case PathList("META-INF", "versions", _, "module-info.class") =>
        MergeStrategy.discard
      // smithy4s ships duplicate smithy manifests; unused at runtime.
      case PathList("META-INF", "smithy", _*) => MergeStrategy.first
      // Each Endive jar's list of what it bundles.
      case "THIRD-PARTY.txt" => MergeStrategy.concat
      // OSGi bundle metadata (okhttp, jspecify, the otel exporters) — read by
      // an OSGi container, and there is none here.
      case path if path.endsWith("OSGI-INF/MANIFEST.MF") =>
        MergeStrategy.discard
      case x => (assembly / assemblyMergeStrategy).value(x)
    },
    // The `smoke` package is Playwright-driven and is the slowest part of the
    // suite (issue #109 item 3); every test declared through SmokeSuite
    // carries the "Slow" munit tag (see SmokeSuite.test). Default
    // `test`/`testQuick` exclude it; `testFull` (and CI) still run everything
    // via the unfiltered Test/testFull/testOptions.
    Test / testQuick / testOptions +=
      Tests.Argument(MUnitFramework, "--exclude-tags=Slow"),
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-dsl" % http4sVersion,
      "org.http4s" %% "http4s-ember-server" % http4sVersion,
      // The language server the editor can go back to, in the other hidden configuration:
      // staged beside the app jar and run as a subprocess (ADR 0010).
      "org.pkl-lang" % "pkl-lsp" % "0.10.0" % PklLsp,
      // Logging, and the ONE slf4j binding in the build. log4cats and an
      // unbound slf4j-api were already on the classpath via http4s, which
      // means http4s' own logging went nowhere; logback lights that up too.
      // Kept in this module because it assembles the add-on jar — a binding
      // belongs to the application, not to a library.
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion,
      "ch.qos.logback" % "logback-classic" % "1.6.10",
      "org.http4s" %% "http4s-otel4s-middleware-trace-server" % otelMiddlewareVersion,
      "org.http4s" %% "http4s-otel4s-middleware-trace-client" % otelMiddlewareVersion,
      "org.http4s" %% "http4s-otel4s-middleware-metrics" % otelMiddlewareVersion,
      // Runtime-only on purpose: nothing compiles against it, autoconfigure
      // picks it at boot, and it stays unloaded unless an endpoint is set.
      "io.opentelemetry" % "opentelemetry-exporter-otlp" % otelJavaVersion % Runtime
    )
  )

// JMH benchmarks, in their own project so neither the benchmark nor jmh-core
// can reach the add-on jar `fh-server/assembly` builds.
//
// Benchmarks go in `src/main/scala` because that is JmhPlugin's documented
// layout — it instruments the Compile classes. (The README's `src/test`
// variant needs `Jmh / compile := (Jmh / compile).dependsOn(...)`, which sbt
// 2's task cache rejects: `compile` has no `JsonFormat` for its
// `CompileAnalysis` result. A separate project sidesteps that question rather
// than working around it.)
//
// `package fh.view.runtime`, deliberately: what a page open costs is measured
// through `renderPageTraced`, which — like `Traced` and `Painted` — is
// `private[runtime]`. Package-private is checked by PACKAGE, not by
// compilation unit, so a dependent project in that package reaches it and the
// runtime needs no widened API to be measurable.
lazy val benchmarks = project
  .in(file("modules/benchmarks"))
  // Also on the TEST config: `RendererTestOps` is where the buffered
  // convenience forms of the render entry points live now that no production
  // caller reaches them, and the page benchmarks are the other caller. One copy
  // of that shim, not a second one here.
  .dependsOn(`fh-dashboard-view` % "compile->compile;compile->test")
  .enablePlugins(JmhPlugin)
  .settings(
    commonSettings,
    publish / skip := true,
    libraryDependencies ++= Seq(
      // CEL for the `engine-cel` comparison (RenderBench.cel / .celComplex).
      // Dev-tooling only: the shipped runtime is `fh-dashboard-view`.
      // Bundles the extension libraries (strings/lists/math/
      // bindings/comprehensions) in the same jar.
      "dev.cel" % "cel" % "0.16.0"
    )
  )

lazy val root = project
  .in(file("."))
  .dependsOn(`ha-api`)
  .aggregate(
    `ha-api`,
    `fh-ha`,
    `fh-pkl`,
    `fh-dashboard-view`,
    `fh-server`,
    benchmarks
  )
  .settings(
    name := "Functional home assistant",
    version := "0.1.0-SNAPSHOT",
    commonSettings,
    commands ++= snapshotUpdateCommands,
    // libraryDependencies += ("org.scalameta" %% "scalameta" % "4.11.0")
    // .cross(CrossVersion.for3Use2_13),
    libraryDependencies += "org.scalameta" %% "munit" % "1.3.7" % Test,
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-ember-client" % http4sVersion,
      "org.http4s" %% "http4s-ember-server" % http4sVersion,
      "org.http4s" %% "http4s-dsl" % http4sVersion
    )
  )
