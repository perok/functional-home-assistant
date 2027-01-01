import sbt.*
import Keys.*

import _root_.run.endive.build.time.compiler.{Config, Generator}
import _root_.run.endive.compiler.InterpreterFallback

/** Turns a wasm module into a jar of JVM classes, so the server runs it with no
  * engine and no native library. The jar holds
  *
  *   - `<name>Machine` and its helper classes, the module's code;
  *   - `<name>.meta`, the module less its code;
  *   - `<name>.sha256`, which the code's version is known by (the `.meta` does
  *     not change with the code).
  */
object WasmPlugin extends AutoPlugin {
  override def trigger = noTrigger

  object autoImport {
    lazy val wasmModule = settingKey[File]("The wasm module to compile")
    lazy val wasmClassName =
      settingKey[String]("Prefix of the generated classes, package included")
    lazy val wasmJar = taskKey[File]("The module as a jar of JVM classes")
  }

  import autoImport.*

  override lazy val projectSettings: Seq[Setting[?]] = Seq(
    wasmJar := {
      val module = wasmModule.value
      val name = wasmClassName.value
      val out = target.value / "wasm"
      val log = streams.value.log
      // For the reason `NpmPlugin` documents.
      Def.uncached {
        val jar = out / s"${module.base}.jar"
        val stamp = out / s"${module.base}.stamp"
        val sha = Hash.toHex(Hash(module))
        val want =
          s"$sha $name ${classOf[Generator].getProtectionDomain.getCodeSource.getLocation}"
        if (!jar.exists || !stamp.exists || IO.read(stamp) != want) {
          log.info(s"compiling $module to JVM classes")
          val classes = out / "classes"
          IO.delete(classes)
          IO.createDirectory(classes)
          val generator = new Generator(
            Config
              .builder()
              .withWasmFile(module.toPath)
              .withName(name)
              .withTargetClassFolder(classes.toPath)
              .withTargetSourceFolder((out / "sources").toPath)
              .withTargetWasmFolder(classes.toPath)
              // A function over the JVM's 64 KB method limit is split rather
              // than interpreted. Every stylesheet goes through two of them.
              .withMethodSplitting(true)
              .withInterpreterFallback(InterpreterFallback.FAIL)
              .build()
          )
          generator.generateMetaWasm(generator.generateResources())
          IO.write(classes / (name.replace('.', '/') + ".sha256"), sha)
          IO.zip(Path.allSubpaths(classes), jar, Some(0L))
          IO.write(stamp, want)
        }
        jar
      }
    }
  )
}
