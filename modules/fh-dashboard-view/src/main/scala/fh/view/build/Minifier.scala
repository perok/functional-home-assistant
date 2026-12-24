package fh.view.build

import cats.effect.std.Mutex
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.telemetry.Logging
import fh.view.model.CardDef
import org.typelevel.log4cats.Logger

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.immutable.ListMap

/** The site's inline CSS and JS, minified before it is served (#153). Authors
  * write them readable, comments and all; the page carries none of that.
  */
trait Minifier {

  /** Every piece in one batch. */
  def minify(pieces: Set[Minifier.Piece]): IO[Minifier.Minified]
}

object Minifier {

  /** Leaves everything as written. */
  val none: Minifier = _ => IO.pure(Minified(Map.empty))

  /** The Rust minifier in `modules/minify-wasm`. Its classes load and warm up
    * only for pieces `store` has not seen, and its memory goes with the batch.
    * `store` is content-addressed and keyed on the module too: an unchanged
    * boot runs nothing, and a new minifier starts over. Pruned to
    * [[KeptFiles]].
    */
  def stored(
      store: os.Path,
      log: Logger[IO] = Logging.console.getLoggerFromName(LoggerName)
  ): IO[Minifier] = withTool(store, IO.blocking(WasmTool()), log)

  /** Minifies one piece, or says why it does not parse. */
  private[build] type Tool = Piece => Either[String, String]

  private[build] def withTool(
      store: os.Path,
      start: IO[Tool],
      log: Logger[IO]
  ): IO[Minifier] =
    (Mutex[IO], Ref.of[IO, ListMap[Piece, String]](ListMap.empty)).mapN {
      (lock, failures) => Stored(store, start, lock, failures, log)
    }

  enum Lang(val ext: String) derives CanEqual:
    case Css extends Lang("css")
    // A card's or a theme's inline script: a function body, so it may `return`
    // its undo.
    case Setup extends Lang("setup.js")

  case class Piece(lang: Lang, source: String) derives CanEqual

  /** A batch's results. A piece it does not hold is served as written. */
  final class Minified(done: Map[Piece, Either[String, String]]) {
    def css(s: String): String = of(Piece(Lang.Css, s))
    def script(s: String): String = of(Piece(Lang.Setup, s))
    private def of(p: Piece): String =
      done.get(p).flatMap(_.toOption).getOrElse(p.source)

    /** What of `pieces` did not parse, each naming where it sits. */
    def failed(pieces: List[(String, Piece)]): Option[String] = {
      val bad = pieces.flatMap { (where, p) =>
        done.get(p).flatMap(_.left.toOption).map(e => s"$where: $e")
      }
      Option.when(bad.nonEmpty)(
        s"${bad.size} inline CSS/JS piece(s) could not be minified:\n" +
          bad.mkString("\n")
      )
    }
  }

  /** A dashboard's own pieces, each with the place an error names. */
  def piecesOf(
      css: String,
      cards: Map[String, CardDef]
  ): List[(String, Piece)] =
    cssPiece("the dashboard's css", css) ++
      cards.toList.sortBy(_._1).flatMap { (name, c) =>
        cssPiece(s"card '$name' css", c.css) ++
          c.script.map(s"card '$name' script" -> Piece(Lang.Setup, _))
      }

  /** A theme's pieces, as [[piecesOf]]. */
  def themePieces(
      styles: String,
      inlineScripts: List[String]
  ): List[(String, Piece)] =
    cssPiece("theme styles", styles) ++
      inlineScripts.zipWithIndex.collect {
        case (js, i) if js.nonEmpty =>
          s"theme inlineScripts[$i]" -> Piece(Lang.Setup, js)
      }

  private def cssPiece(where: String, s: String): List[(String, Piece)] =
    Option.when(s.nonEmpty)(where -> Piece(Lang.Css, s)).toList

  private final class Stored(
      store: os.Path,
      start: IO[Tool],
      lock: Mutex[IO],
      // Kept in memory only: a failure reruns once the author has fixed it.
      failures: Ref[IO, ListMap[Piece, String]],
      log: Logger[IO]
  ) extends Minifier {

    def minify(pieces: Set[Piece]): IO[Minified] =
      results(pieces).map(Minified(_))

    private def results(
        pieces: Set[Piece]
    ): IO[Map[Piece, Either[String, String]]] =
      lock.lock.surround {
        for {
          failed <- failures.get
          known <- IO.blocking(pieces.toList.flatMap { p =>
            failed
              .get(p)
              .map(e => p -> Left(e))
              .orElse(stored(p).map(s => p -> Right(s)))
          }.toMap)
          missing = pieces.filterNot(known.contains).toList
          ran <-
            if (missing.isEmpty) alreadyDone(known).as(Map.empty)
            else run(missing)
        } yield known ++ ran
      }

    // Said, so that a boot with nothing to do does not read as no minifier.
    private def alreadyDone(known: Map[Piece, Either[String, String]]) = {
      val bad = known.values.count(_.isLeft)
      log
        .info(
          s"${known.size - bad} inline CSS/JS piece(s) already minified ($bad failed)"
        )
        .whenA(known.nonEmpty)
    }

    private def run(
        missing: List[Piece]
    ): IO[Map[Piece, Either[String, String]]] =
      start
        .flatMap(tool => IO.blocking(missing.map(p => p -> tool(p)).toMap))
        .timed
        .flatMap { (took, done) =>
          val bad = done.collect { case (p, Left(e)) => p -> e }
          IO.blocking(done.foreach {
            case (p, Right(s)) => keep(p, s)
            case _             => ()
          }) *>
            failures.update(m => (m ++ bad).takeRight(KeptFailures)) *>
            log
              .info(
                s"minified ${done.size} inline CSS/JS piece(s) in " +
                  s"${took.toMillis} ms, start included (${bad.size} failed)"
              )
              .as(done)
        }
        // A broken minifier is no reason to refuse a dashboard: served as
        // written, and not stored, so the next start tries again.
        .handleErrorWith(e =>
          log
            .warn(e)("the minifier failed; serving CSS/JS as written")
            .as(missing.map(p => p -> Right(p.source)).toMap)
        )

    private def fileOf(p: Piece): os.Path =
      store / s"${LibPackage.sha256((WasmTool.version + "\n" + p.lang.ext + "\n" + p.source).getBytes(UTF_8))}.${p.lang.ext}"

    // A hit is touched, so pruning drops what no dashboard has asked for longest.
    private def stored(p: Piece): Option[String] = {
      val f = fileOf(p)
      Option.when(os.isFile(f)) {
        val _ = os.mtime.set(f, System.currentTimeMillis())
        os.read(f)
      }
    }

    private def keep(p: Piece, minified: String): Unit = {
      os.write.over(fileOf(p), minified, createFolders = true)
      val all = os.list(store)
      if (all.size > KeptFiles)
        all.sortBy(os.mtime(_)).take(all.size - KeptFiles).foreach(os.remove)
    }
  }

  private val KeptFiles = 512
  private val KeptFailures = 64
  private val LoggerName = "fh.view.build.Minifier"

}
