import FHCodegenPlugin.autoImport.*
import smithy4s.codegen.Smithy4sCodegenPlugin

val http4sVersion = "0.23.37"
// log4cats already arrives transitively (http4s logs through it); named here
// so the version the app logs on is chosen rather than inherited.
val log4catsVersion = "2.8.0"
val otel4sVersion = "1.1.0"
val hedgehodVersion = "0.15.0"
// Pinned to what otel4s-oteljava resolves, so the exporter cannot drift from
// the SDK it plugs into. otel4s' own SDK modules are NOT used: they moved to a
// separate repo and are still marked experimental.
val otelJavaVersion = "1.66.0"
val otelMiddlewareVersion = "0.19.0"
// The ONLY place a GraalVM version is written, for the polyglot jars AND for
// the isolate libraries the image stages — both resolved from this one string
// below, so they cannot disagree. They must not: a mismatched library and jar
// pair is not reported, it just runs as a different GraalJS than this names.
val graalVmVersion = "25.4.4.1.1"

// Two artifacts the image needs and no classpath may see. `hide` is what keeps
// them off compile, test and assembly while coursier still fetches and
// checksums them, and dependabot still reads the version.
//
// One configuration each, because the reason differs:
//   js-isolate  159 MB of `.so` per platform, against a fat jar that must be
//               the same bytes in both images.
//   pkl-lsp     an unrelocated JNA 5.14.0 inside a shaded CLI jar, which
//               fails `assembly` as soon as any other dependency brings its
//               own JNA; and its `exit` notification, which every LSP client
//               sends on disconnect, calls exitProcess(0) — embedded, a
//               closed editor tab would kill the dashboard.
lazy val JsIsolate = config("js-isolate").hide
lazy val PklLsp = config("pkl-lsp").hide

lazy val stageIsolateJars = taskKey[Seq[File]](
  "Stage both platforms' GraalJS isolate jars beside the add-on jar"
)

lazy val stagePklLsp = taskKey[File](
  "Stage the pkl-lsp CLI jar beside the add-on jar"
)

// The isolate for THIS machine, compile classpath only; the image stages both
// architectures itself. `os.arch` is the JVM's, so Rosetta/qemu resolve what
// they can actually load.
lazy val hostIsolateArtifact: Option[String] =
  Option
    .when(sys.props.get("os.name").exists(_.toLowerCase.startsWith("linux")))(
      sys.props.getOrElse("os.arch", "")
    )
    .flatMap {
      case "amd64" | "x86_64"  => Some("js-isolate-linux-amd64")
      case "aarch64" | "arm64" => Some("js-isolate-linux-aarch64")
      case _                   => None
    }

// ZIP entry prefixes the fat jar must not contain, checked on the BUILT jar:
// an isolate inside it passes CI on amd64 and dies on a Pi.
lazy val forbiddenJarEntries: Map[String, String] = Map(
  "com/oracle/truffle/isolate/" -> "a GraalJS ISOLATE (architecture-specific)",
  "META-INF/resources/engine/js-isolate-" ->
    "a GraalJS isolate native library (architecture-specific)",
  "com/oracle/truffle/js/" -> "the in-heap GraalJS language",
  "com/ibm/icu/" -> "ICU, which only the in-heap language needs"
)

// The hand-off point to the add-on image build, named once at BUILD level
// because it belongs to no single module: `home-addon/Dockerfile` COPYs out of
// it (its paths are relative to the repo root, which is the build context),
// and CI ships it between jobs as the `addon-jar` artifact. Anything that
// stages a file for the image writes here — which is also why the path is not
// a module's own `target`, and why it is a setting rather than three
// hand-stitched copies of the same string.
lazy val addonStage =
  settingKey[File]("Where the add-on image build picks its inputs up")
ThisBuild / addonStage := (ThisBuild / baseDirectory).value / "target" / "addon"

/** Copy one resolved jar into the stage under a name that carries no version,
  * so the Dockerfile holds no coordinate and no architecture mapping.
  *
  * The stamp records the SOURCE's file name, because after the rename nothing
  * about the target says which version is sitting there. Size and mtime cannot
  * substitute: `IO.copyFile` preserves mtime, and two versions of one jar can
  * be the same size, so a skip would leave the wrong bytes under the right name
  * — the silent library/jar drift of
  * `docs/issue-report-3-graalvm-polyglot-isolate.md`, self-inflicted. Without a
  * stamp at all it is 220 MB of copying per `assembly`.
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
  scalaVersion := "3.10.0",
  libraryDependencies ++= Seq(
    "org.typelevel" %% "cats-effect" % "3.7.1",
    "io.scalaland" %% "chimney" % "2.1.0",
    "com.lihaoyi" %% "pprint" % "0.9.6"
  )
)
addCommandAlias("doCodegen", "; fhTaskCodeGen ; home-codegen / scalafmt")
// Datastar dashboard: build phase (regenerate dashboard.json) and runtime
// server. There is nothing to name — a workspace has ONE entrypoint,
// `site.pkl`, holding every dashboard it serves (ADR 0021).
addCommandAlias(
  "dashboardBuild",
  "fh-datastar-view/runMain fh.view.build.BuildApp"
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
  // stagePklLsp first: `run / envVars` points PKL_LSP_JAR at what it writes,
  // and a dev run never assembles, which is the other thing that stages it.
  "; fh-datastar-view/stagePklLsp ; fh-datastar-view/runMain fh.view.runtime.ServerApp"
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
    runWithFlag("FH_UPDATE_SNAPSHOTS", "fh-datastar-view/testFull", state)
  },
  // The goldens against a git revision, ids numbered by first appearance: for
  // a change meant to move only ids.
  Command.args("dashboardGoldensVs", "<rev>") { (state, args) =>
    val flag = "FH_GOLDENS_AGAINST"
    sys.props.put(flag, args.headOption.getOrElse("HEAD"))
    try
      Command.process(
        "fh-datastar-view/testOnly *RenderGoldenSuite",
        state
      )
    finally sys.props.remove(flag)
  },
  Command.command("dashboardVisualSnapshotsUpdate") { state =>
    runWithFlag(
      "FH_UPDATE_VISUAL_SNAPSHOTS",
      "fh-datastar-view/testOnly fh.view.smoke.*",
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
  .dependsOn(`fh-domain`)
  .settings(
    commonSettings,
    // smithy4s spells a union's discriminator `$ordinal`, mirroring the name the
    // compiler itself generates for a sealed hierarchy — and Scala 3.9 started
    // warning (E230) that `$` is reserved for exactly that internal use. 14 of
    // them, in `src_managed` only, and `-Werror` makes them a build failure.
    // Scoped to the generated tree rather than excluding `warnError` for the
    // module (what `home-codegen` does): the hand-written WebSocket client lives
    // here too and is the half of this project the gate is for.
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
      // Logging. No backend here — this is a library; `fh-datastar-view`
      // brings the one binding the whole app logs through.
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion
    ),
    libraryDependencies ++= Seq(
      "org.scalameta" %% "munit" % "1.3.6" % Test,
      "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test,
      // Test-only: without a binding on the classpath slf4j prints two
      // "Failed to load class ... StaticLoggerBinder" lines at the top of
      // every run of this module's suites. The app's binding is not visible
      // here, because a library must not impose one.
      "ch.qos.logback" % "logback-classic" % "1.6.6" % Test
    )
  )

lazy val `fh-domain` = project
  .in(file("modules/fh-domain"))
  .settings(
    commonSettings,
    libraryDependencies ++= Seq(
      "org.typelevel" %% "shapeless3-deriving" % "3.6.0",
      "io.circe" %% "circe-core" % "0.14.17",
      "org.http4s" %% "http4s-core" % http4sVersion
    )
  )

lazy val `fh-api` = project // TODO needed?
  .in(file("modules/fh-api"))
  .settings(commonSettings)

// TODO? https://github.com/disneystreaming/smithy4s/blob/2522c02d3ffa901c2b6a9caa39035d31d9bfe2d0/build.sbt#L459-L462
// Though, can this val be referenced as a plugin to other projects here?
lazy val `fh-codegen-plugin` = project
  .in(file("modules/fh-codegen-plugin"))
  .dependsOn(`ha-api`, `fh-domain`)
  .settings(
    commonSettings,
    // TOdo alias instead
    // fhTaskCodeGen := (ThisBuild / scalafmt).dependsOn(fhTaskCodeGen),
    libraryDependencies ++= Seq(
      "org.scalameta" %% "scalafmt-core" % "3.11.5", // check latest version
      // "org.scalameta" %% "scalameta" % "4.12.7", https://github.com/scalameta/scalameta/issues/4145
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-jdk-http-client" % "0.10.0",
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17"
    )
  )

lazy val `fh-automation` = project // TODO needed?
  .in(file("modules/fh-automation"))
  .settings(commonSettings)

lazy val `home-codegen` =
  project // using ha-instance-codegen to generate instance code
    .enablePlugins(FHCodegenPlugin)
    .in(file("modules/home-codegen"))
    .dependsOn(`fh-codegen-plugin`, `fh-domain`)
    //   -> run scalafmt on src_managed folder
    .settings(
      commonSettings,
      // The one project the warning gate does not apply to: every source here
      // is written by `fhTaskCodeGen` and wiped by the next run, so a warning
      // is a bug report against the GENERATOR and there is nothing in this
      // directory to fix. It has one today — two HA devices whose names differ
      // only in case mint objects that collide on a case-insensitive
      // filesystem. CI never compiles this project (it needs a live HA), so
      // this only keeps a local `SBT_TPOLECAT_CI=1` run honest.
      tpolecatExcludeOptions += org.typelevel.scalacoptions.ScalacOptions.warnError,
      // Scalafix skips it for a blunter reason: generated names carry `:`
      // (`hci0-(DC:A6:32:2D:13:3A).scala`), and scalafix turns a relative path
      // into a URI, so those files abort the whole run with
      // `URISyntaxException: Illegal character in scheme name`.
      Compile / scalafix / unmanagedSources := Nil,
      Test / scalafix / unmanagedSources := Nil,
      fhCodegenPluginProject := `fh-codegen-plugin`,
      // Credentials come from `.env` (SERVER/SECRET), read at run time — see
      // `FHApi.fromEnv`. These placeholders only satisfy the task's signature.
      haSecret := "TODO",
      haUrl := "TODO"
    )

lazy val home = project // using the others as if they are libs
  .in(file("modules/home"))
  .dependsOn(`ha-api`, `home-codegen`)
  .settings(
    commonSettings,
    // assembly / assemblyMergeStrategy := {
    //  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
    //  case x                             => MergeStrategy.first
    // },
    run / fork := true,
    run / javaOptions ++= Seq(
      "-Dcats.effect.tracing.mode=full"
      // "-Dcats.effect.tracing.buffer.size=1024"
    ),
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-jdk-http-client" % "0.10.0"
    )
  )

lazy val `fh-datastar-view` = project
  .in(file("modules/fh-datastar-view"))
  .dependsOn(`ha-api`)
  // The frontend (src/js -> vite -> managed resources). `frontendBundle` is a
  // resource generator, so a plain compile/test/assembly builds it; node+npm
  // are therefore a build requirement for this module.
  .enablePlugins(NpmPlugin)
  .settings(
    commonSettings,
    run / fork := true,
    // ECharts, terser and csso, shipped as classpath resources for the SERVER
    // to evaluate — not bundled for a browser, which is why they do not go
    // through vite.
    //
    // npm dependencies rather than vendored blobs, for the reason #62 landed
    // for pkl-lsp: the version lives in the lockfile where dependabot reads it,
    // and nothing built is committed. `frontendInstall` is what puts them in
    // node_modules, so this depends on it rather than assuming it ran.
    Compile / resourceGenerators += Def.task {
      val modules = (Compile / frontendDirectory).value / "node_modules"
      val out = (Compile / resourceManaged).value
      val staged = Seq(
        modules / "echarts" / "dist" / "echarts.min.js" -> out / "chart" / "echarts.min.js",
        modules / "terser" / "dist" / "bundle.min.js" -> out / "minify" / "terser.min.js",
        modules / "csso" / "dist" / "csso.js" -> out / "minify" / "csso.js"
      )
      (Compile / frontendInstall).value
      Def.uncached {
        staged.map { case (source, target) =>
          if (!source.exists) sys.error(s"not installed: $source")
          if (
            !target.exists || IO.getModifiedTimeOrZero(target) <
              IO.getModifiedTimeOrZero(source)
          )
            IO.copyFile(source, target, preserveLastModified = true)
          target
        }
      }
    }.taskValue,
    // Where `PklEditorSupportSuite` finds pkl-lsp: tests run in the sbt
    // server's JVM, which no env var set for one command reaches.
    Test / resourceGenerators += Def.task {
      val jar = stagePklLsp.value
      val out = (Test / resourceManaged).value / "pkl-lsp-jar.txt"
      Def.uncached {
        IO.write(out, jar.getAbsolutePath)
        Seq(out)
      }
    }.taskValue,
    // No DASHBOARDS_DIR here on purpose: a local run serves the workspace it is
    // GIVEN (`sbt 'dashboardServe <dir>'`), and refuses to guess one. See the
    // `dashboardServe` alias above.
    run / envVars ++= (Test / envFromFile).value,
    // The pkl-lsp CLI jar the build stages. The add-on image sets the same
    // variable at its own path; nothing downloads it at runtime.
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
    libraryDependencies ++=
      hostIsolateArtifact.map("org.graalvm.js" % _ % graalVmVersion).toSeq,
    ivyConfigurations ++= Seq(JsIsolate, PklLsp),
    // Named by BUILDX's architecture spelling, not GraalVM's (`arm64`, not
    // `aarch64`). That is the whole reason this renames at all: the Dockerfile
    // can then say `js-isolate-$TARGETARCH.jar`.
    //
    // `Def.uncached` for the reason `NpmPlugin` documents: sbt 2 caches task
    // results by default and a `File` is not a valid cached output, because
    // the graph cannot see whether the file is still where it was put.
    stageIsolateJars := {
      val out = (ThisBuild / addonStage).value
      val resolved = update.value.select(configurationFilter(JsIsolate.name))
      val log = streams.value.log
      Def.uncached {
        IO.createDirectory(out)
        Seq("amd64" -> "amd64", "arm64" -> "aarch64").map {
          (dockerArch, graalArch) =>
            val source = resolved
              .find(_.getName.startsWith(s"js-isolate-linux-$graalArch-"))
              .getOrElse(
                sys.error(s"no js-isolate-linux-$graalArch jar resolved")
              )
            stageResolvedJar(source, out / s"js-isolate-$dockerArch.jar", log)
        }
      }
    },
    // GraalJS is on the compile classpath for local runs and kept out of the
    // fat jar. By jar NAME because sbt 2 no longer exposes a `ModuleID` here;
    // the post-assembly check is what catches a name that stops matching.
    assembly / assemblyExcludedJars := {
      val drop = Set(
        "js-language",
        "js-isolate-linux-amd64",
        "js-isolate-linux-aarch64",
        "regex",
        "icu4j",
        "xz",
        "truffle-runtime",
        "truffle-compiler"
      )
      (assembly / fullClasspath).value.filter { entry =>
        val name = entry.data.name.stripSuffix(".jar")
        drop.exists(d => name.startsWith(s"$d-"))
      }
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
    // One `assembly` leaves a complete build context for the Dockerfile, and
    // the built jar is read back against `forbiddenJarEntries`.
    assembly := {
      val built = assembly.dependsOn(stageIsolateJars, stagePklLsp).value
      // sbt 2 returns a `HashedVirtualFileRef`; this is the path it wrote.
      val jar = (assembly / assemblyOutputPath).value
      val zip = new java.util.zip.ZipFile(jar)
      val found =
        try {
          import scala.jdk.CollectionConverters.*
          zip
            .entries()
            .asScala
            .map(_.getName)
            .flatMap(n =>
              forbiddenJarEntries.find { case (p, _) => n.startsWith(p) }
            )
            .map { case (prefix, what) => s"$what ($prefix…)" }
            .toSet
        } finally zip.close()
      if (found.nonEmpty)
        sys.error(
          s"${jar.getName} contains ${found.toList.sorted.mkString("; ")} — " +
            "the add-on jar must run on both architectures and carry no " +
            "JavaScript of its own; see assembly/assemblyExcludedJars"
        )
      built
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
      "org.http4s" %% "http4s-core" % http4sVersion,
      "org.http4s" %% "http4s-dsl" % http4sVersion,
      "org.http4s" %% "http4s-ember-server" % http4sVersion,
      "org.http4s" %% "http4s-circe" % http4sVersion,
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",
      "io.github.iltotore" %% "iron-circe" % "3.4.1",
      // filesystem paths/IO for the build phase
      "com.lihaoyi" %% "os-lib" % "0.11.10",
      // pkl evaluation for the build phase (pure Java, needs JDK 17+)
      "org.pkl-lang" % "pkl-core" % "0.33.1",
      // already a runtime dep of pkl-core; explicit so PklDump can compile
      // against Lexer.maybeQuoteIdentifier (keep version in lockstep)
      "org.pkl-lang" % "pkl-parser" % "0.33.1",
      // mustache templating for runtime value injection (pure Java)
      "com.github.spullara.mustache.java" % "compiler" % "0.9.14",
      // CEL for per-slot value transforms (compile-once/eval-many planner
      // runtime; bundles the extension libraries — string/list/math/bindings/
      // comprehensions — in the same jar).
      "dev.cel" % "cel" % "0.15.0",
      // cel-java's own API takes and returns Guava collections, which Cel.scala
      // builds (`StructType.create`, `CelTypeProvider.types`). cel 0.15 asks
      // for 33.7.2-jre; this pin wins.
      "com.google.guava" % "guava" % "33.8.0-jre",
      // LTTB for chart series. The major version is the class-file baseline:
      // 21, because CI tests on JDK 21 (25.x fails there to load).
      "com.ggalmazor" % "downsampling" % "25.2.0",
      // The polyglot API for the GraalJS isolate. pkl-core already brings
      // polyglot and truffle-api (at 25.0.1, which these evict). The last two
      // are what the isolate artifact would bring transitively; depending on
      // it directly would put its 159 MB `.so` in the fat jar.
      "org.graalvm.polyglot" % "polyglot" % graalVmVersion,
      "org.graalvm.truffle" % "truffle-api" % graalVmVersion,
      "org.graalvm.sdk" % "nativebridge" % graalVmVersion,
      "org.graalvm.sdk" % "jniutils" % graalVmVersion,
      // The isolate libraries, staged into the image per architecture.
      "org.graalvm.js" % "js-isolate-linux-amd64" % graalVmVersion % JsIsolate,
      "org.graalvm.js" % "js-isolate-linux-aarch64" % graalVmVersion % JsIsolate,
      // In-heap GraalJS, the fallback where no isolate exists (macOS). Sound
      // because the SVG is byte-identical between the two modes.
      "org.graalvm.polyglot" % "js" % graalVmVersion,
      // The language server behind /edit, in the other hidden configuration:
      // staged beside the app jar and run as a subprocess (ADR 0010).
      "org.pkl-lang" % "pkl-lsp" % "0.9.0" % PklLsp,
      // Logging, and the ONE slf4j binding in the build. log4cats and an
      // unbound slf4j-api were already on the classpath via http4s, which
      // means http4s' own logging went nowhere; logback lights that up too.
      // Kept in this module because it assembles the add-on jar — a binding
      // belongs to the application, not to a library.
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion,
      "ch.qos.logback" % "logback-classic" % "1.6.6",
      "org.typelevel" %% "otel4s-oteljava" % otel4sVersion,
      "org.http4s" %% "http4s-otel4s-middleware-trace-server" % otelMiddlewareVersion,
      "org.http4s" %% "http4s-otel4s-middleware-trace-client" % otelMiddlewareVersion,
      "org.http4s" %% "http4s-otel4s-middleware-metrics" % otelMiddlewareVersion,
      "org.http4s" %% "http4s-server" % http4sVersion,
      "org.http4s" %% "http4s-client" % http4sVersion,
      // Runtime-only on purpose: nothing compiles against it, autoconfigure
      // picks it at boot, and it stays unloaded unless an endpoint is set.
      "io.opentelemetry" % "opentelemetry-exporter-otlp" % otelJavaVersion % Runtime,
      // In-memory span and log-record exporters. The only way to assert that a
      // log record carries the span it was written inside — which is the whole
      // claim `fh.view.runtime.Logging` makes, and otel4s ships no logs testkit
      // to check it with.
      "io.opentelemetry" % "opentelemetry-sdk-testing" % otelJavaVersion % Test,
      "org.scalameta" %% "munit" % "1.3.6" % Test,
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
      // The model-based oracle's fake page: the page GET parsed and patched by
      // id as the browser would, to compare with a fresh render.
      "org.jsoup" % "jsoup" % "1.24.1" % Test,
      // TestControl.executeEmbed: simulated time for ServerHarness suites
      // (issue #109 item 3) so IO.sleep-based polling in test bodies costs
      // nothing in wall clock instead of needing to be sped up.
      "org.typelevel" %% "cats-effect-testkit" % "3.7.1" % Test,
      // Browser smoke tests (docs/plan-playwright-smoke-tests.md): drives a
      // real Chromium in-JVM against the fixture-backed TestServer.
      "com.microsoft.playwright" % "playwright" % "1.65.1" % Test
    )
  )

// JMH benchmarks, in their own project so neither the benchmark nor jmh-core
// can reach the add-on jar `fh-datastar-view/assembly` builds.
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
  .dependsOn(`fh-datastar-view` % "compile->compile;compile->test")
  .enablePlugins(JmhPlugin)
  .settings(
    commonSettings,
    publish / skip := true,
    libraryDependencies ++= Seq(
      // CEL for the `engine-cel` comparison (RenderBench.cel / .celComplex).
      // Dev-tooling only: the shipped runtime is `fh-datastar-view`.
      // Bundles the extension libraries (strings/lists/math/
      // bindings/comprehensions) in the same jar.
      "dev.cel" % "cel" % "0.15.0",
      // Retained size of one session's `holds` (HoldsSize).
      "org.openjdk.jol" % "jol-core" % "0.17",
      // Plan 14 spike (JsonBench): jsoniter-scala against circe. The macros are
      // compile-time only.
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core" % "2.43.0",
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % "2.43.0" % Provided
    ),
    // JOL on JDK 25 cannot read a lambda's fields without attaching to itself.
    javaOptions ++= Seq(
      "-Djdk.attach.allowAttachSelf=true",
      "-XX:+EnableDynamicAgentLoading",
      "-Djol.magicFieldOffset=true"
    )
  )

lazy val root = project
  .in(file("."))
  .dependsOn(`ha-api`, `fh-domain`)
  .aggregate(
    `ha-api`,
    `fh-domain`,
    `fh-api`,
    `fh-codegen-plugin`,
    `fh-automation`,
    `home-codegen`,
    `fh-datastar-view`,
    benchmarks,
    home
  )
  .settings(
    name := "Functional home assistant",
    version := "0.1.0-SNAPSHOT",
    commonSettings,
    commands ++= snapshotUpdateCommands,
    // libraryDependencies += ("org.scalameta" %% "scalameta" % "4.11.0")
    // .cross(CrossVersion.for3Use2_13),
    libraryDependencies += "org.scalameta" %% "munit" % "1.3.6" % Test,
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-ember-client" % http4sVersion,
      "org.http4s" %% "http4s-ember-server" % http4sVersion,
      "org.http4s" %% "http4s-dsl" % http4sVersion
    )
  )
