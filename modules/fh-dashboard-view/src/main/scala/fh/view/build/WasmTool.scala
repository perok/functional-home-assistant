package fh.view.build

import fh.minify.WasmMachine
import _root_.run.endive.runtime.{ImportValues, Instance}
import _root_.run.endive.wasi.{WasiOptions, WasiPreview1}
import _root_.run.endive.wasm.{Parser, WasmModule}

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using
import scala.util.control.NonFatal

/** One instance of the minifier, for one batch: it never frees an answer. Its
  * calls are `modules/minify-wasm/rust/src/lib.rs`'s.
  */
private[build] final class WasmTool private (
    instance: Instance,
    stderr: ByteArrayOutputStream
) extends Minifier.Tool {

  def apply(piece: Minifier.Piece): Either[String, String] = {
    val source = piece.source.getBytes(UTF_8)
    val function = piece.lang match
      case Minifier.Lang.Css   => "css"
      case Minifier.Lang.Setup => "js"
    try {
      val at = instance.`export`("alloc").apply(source.length.toLong)(0)
      instance.memory().write(at.toInt, source)
      val answer =
        instance.`export`(function).apply(at, source.length.toLong)(0)
      val bytes =
        instance.memory().readBytes((answer >>> 32).toInt, answer.toInt)
      val text = String(bytes, 1, bytes.length - 1, UTF_8)
      if (bytes(0) == 0) Right(text) else Left(text)
    } catch {
      // A Rust panic traps as "unreachable" and says why only on stderr.
      case NonFatal(e) =>
        throw new IllegalStateException(
          s"the minifier crashed: ${stderr.toString(UTF_8).trim}",
          e
        )
    }
  }
}

private[build] object WasmTool {

  def apply(): WasmTool = {
    val stderr = ByteArrayOutputStream()
    val wasi = WasiPreview1
      .builder()
      .withOptions(WasiOptions.builder().withStderr(stderr).build())
      .build()
    val instance = Instance
      .builder(module)
      .withImportValues(
        ImportValues.builder().addFunction(wasi.toHostFunctions*).build()
      )
      .withMachineFactory(WasmMachine(_))
      .build()
    val _ = instance.`export`("_initialize").apply()
    new WasmTool(instance, stderr)
  }

  /** Which minifier this is, for a store of its results. */
  lazy val version: String = String(resource("Wasm.sha256").readAllBytes, UTF_8)

  private lazy val module: WasmModule =
    Using.resource(resource("Wasm.meta"))(Parser.parse(_))

  private def resource(name: String): InputStream =
    Option(classOf[WasmMachine].getResourceAsStream(name)).getOrElse(
      throw new IllegalStateException(s"$name is not beside WasmMachine")
    )
}
