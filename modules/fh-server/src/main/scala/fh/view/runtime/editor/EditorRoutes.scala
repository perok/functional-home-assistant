package fh.view.runtime.editor

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.{CardEdits, CardPlaces, NewCard, PklBuild, Site}
import fh.view.model.PagePath
import io.circe.{Decoder, Json}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.server.staticcontent.*

/** The editor: a CodeMirror page over the workspace's Pkl sources, with a
  * language server over `/lsp/pkl` ([[LspBridge]]). Its assets are classpath
  * resources; only the `.pkl` files are edited on disk. A write lands on disk
  * and the source watcher's reload repaints every preview. `dump.pkl` is
  * generated and never editable.
  */
final class EditorRoutes(
    dashboardsDir: os.Path,
    gate: AuthGate,
    languageServer: Option[LanguageServer],
    // Per request: both change while the entrypoint is edited.
    defaultPath: IO[PagePath],
    paths: IO[List[PagePath]]
) {

  /** Admin over the whole group, so a route added later inherits it (ADR 0023).
    * The write path is clamped separately ([[resolveEditable]]).
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ GET -> Root / "edit" / EditorRoutes.OverlayCss =>
        StaticFile
          .fromResource(s"/editor/${EditorRoutes.OverlayCss}", Some(req))
          .getOrElseF(NotFound())

      case GET -> Root / "edit" / "about" =>
        defaultPath.flatMap(home =>
          Ok(
            Json.obj(
              "home" -> home.text.asJson,
              "lsp" -> languageServer.isDefined.asJson
            )
          )
        )

      case GET -> Root / "edit" / "files" =>
        (
          listFiles.flatMap(
            Ok(_).map(
              _.withContentType(`Content-Type`(MediaType.application.json))
            )
          )
        )

      // From the runtime: a path is keys in the entrypoint (ADR 0021).
      case GET -> Root / "edit" / "dashboards" =>
        (
          paths
            .map(ps => Json.fromValues(ps.map(_.text).map(Json.fromString)))
            .map(_.noSpaces)
            .flatMap(
              Ok(_).map(
                _.withContentType(`Content-Type`(MediaType.application.json))
              )
            )
        )

      case req @ GET -> "edit" /: "file" /: rest =>
        (resolveEditable(rest) match {
          case None => NotFound()
          case _    =>
            fileService[IO](
              FileService.Config(dashboardsDir.toString, "edit/file")
            ).apply(req).getOrElseF(NotFound())
        })

      // Whatever is there: `fh push --write` sends what is on another disk.
      case req @ PUT -> "edit" /: "file" /: rest =>
        editable(rest)(p =>
          req.bodyText.compile.string
            .flatMap(body => IO.blocking(write(p, body)))
            .flatMap(saved(p, _))
        )

      // The editor's save: of the text it had, or it is told what is there now.
      case req @ POST -> "edit" /: "file" /: rest =>
        editable(rest)(p =>
          req
            .asJsonDecode[EditorRoutes.Save]
            .flatMap(save =>
              IO.blocking {
                val now = if (os.exists(p)) os.read(p) else ""
                Either.cond(
                  EditorRoutes.sameText(now, save.replaces) ||
                    now == save.text,
                  write(p, save.text),
                  now
                )
              }.flatMap(_.fold(Conflict(_), saved(p, _)))
            )
        )

      // Of the text as sent: what is typed is on no disk.
      case req @ POST -> Root / "edit" / "card" =>
        req
          .asJsonDecode[EditorRoutes.Written]
          .flatMap(w => Ok(CardEdits.of(w.text, w.item).asJson))

      case req @ POST -> Root / "edit" / "card" / "move" =>
        req
          .asJsonDecode[EditorRoutes.Moved]
          .flatMap(m =>
            Ok(
              CardEdits
                .move(m.text, m.item, m.to, m.where)
                .fold(EditorRoutes.refused, EditorRoutes.edited)
            )
          )

      case req @ POST -> Root / "edit" / "card" / "add" =>
        req
          .asJsonDecode[EditorRoutes.Added]
          .flatMap(a =>
            ownComponents.flatMap(own =>
              Ok(
                CardEdits
                  .add(a.text, a.to, a.where, a.card, own)
                  .fold(EditorRoutes.refused, EditorRoutes.edited)
              )
            )
          )

      case req @ POST -> Root / "edit" / "card" / "set" =>
        req
          .asJsonDecode[EditorRoutes.Changed]
          .flatMap(c =>
            ownComponents.flatMap(own =>
              Ok(
                CardEdits
                  .set(c.text, c.item, c.option, c.index, c.arg, own)
                  .fold(EditorRoutes.refused, EditorRoutes.edited)
              )
            )
          )

      case req @ POST -> Root / "edit" / "card" / "option" =>
        req
          .asJsonDecode[EditorRoutes.Called]
          .flatMap(c =>
            ownComponents.flatMap(own =>
              Ok(
                CardEdits
                  .option(c.text, c.item, c.name, c.takes, own)
                  .fold(EditorRoutes.refused, EditorRoutes.edited)
              )
            )
          )

      case GET -> Root / "lsp" / "pkl" =>
        (languageServer match {
          case Some(server) => LspBridge.wsResponse(wsb, server, dashboardsDir)
          case None         =>
            ServiceUnavailable("""{"error":"no language server"}""")
        })
    }

  private val ownComponents: IO[Boolean] =
    IO.blocking(os.exists(dashboardsDir / NewCard.OwnComponents))

  private def editable(path: Uri.Path)(
      f: os.Path => IO[Response[IO]]
  ): IO[Response[IO]] =
    resolveEditable(path).fold(
      Forbidden("""{"error":"not an editable dashboard source"}""")
    )(f)

  /** Whether it was another text. Identical bytes are skipped: touching the
    * file re-evaluates the site and repaints every connected browser.
    */
  private def write(p: os.Path, text: String): Boolean = {
    val same = os.exists(p) && os.read(p) == text
    if (!same) os.write.over(p, text)
    !same
  }

  /** `used`: whether the entrypoint reads this file ([[PklBuild.fileImports]],
    * from disk now, not the running site). A note, not a gate: a gate would
    * refuse the first half of every two-file change. A failed analysis answers
    * a superset, so `false` is never confidently wrong.
    */
  private def saved(path: os.Path, changed: Boolean): IO[Response[IO]] =
    IO.blocking(PklBuild.fileImports(dashboardsDir, Site.EntryFile))
      .flatMap { reads =>
        val used =
          path == dashboardsDir / Site.EntryFile || reads.contains(path)
        Ok(
          Json
            .obj(
              "written" -> Json
                .fromString(path.relativeTo(dashboardsDir).toString),
              "used" -> Json.fromBoolean(used),
              // So `fh write` does not report work it did not do.
              "changed" -> Json.fromBoolean(changed)
            )
            .noSpaces
        ).map(_.withContentType(`Content-Type`(MediaType.application.json)))
      }

  /** `{ name, path, kind }`: `path` is the LSP document URI. */
  private def listFiles: IO[String] =
    IO.blocking(scanSources).map { case (top, lib, project) =>
      def entryJson(rel: String, p: os.Path, kind: String): Json =
        Json.obj(
          "name" -> Json.fromString(rel),
          "path" -> Json.fromString(p.toString),
          "kind" -> Json.fromString(kind)
        )

      def sorted(entries: List[Json]): List[Json] =
        entries.sortBy(_.hcursor.get[String]("name").toOption)

      val topJson =
        sorted(top.map { p =>
          entryJson(
            p.last,
            p,
            if (p.last == Site.EntryFile) "entry" else "module"
          )
        })
      val libJson = sorted(lib.map(p => entryJson(s"lib/${p.last}", p, "lib")))
      val projectJson =
        project.map(p => entryJson(EditorRoutes.Manifest, p, "manifest")).toList

      Json.arr((topJson ++ libJson ++ projectJson)*).noSpaces
    }

  // Blocking; only from [[listFiles]].
  private def scanSources: (List[os.Path], List[os.Path], Option[os.Path]) = {
    def pklFilesIn(dir: os.Path): List[os.Path] =
      if (os.exists(dir))
        os.list(dir)
          .filter(p => os.isFile(p) && p.last.endsWith(".pkl"))
          .toList
      else Nil

    // An edit takes effect: `PklBuild.staleLockfile` re-resolves on mtime.
    val manifest = dashboardsDir / EditorRoutes.Manifest
    (
      pklFilesIn(dashboardsDir),
      pklFilesIn(dashboardsDir / "lib").filter(_.last != "dump.pkl"),
      Option.when(os.exists(manifest))(manifest)
    )
  }

  /** `<name>.pkl`, `lib/<name>.pkl` or `PklProject` only, each segment a
    * [[EditorRoutes.SafeName]]: no traversal.
    */
  private def resolveEditable(rest: Uri.Path): Option[os.Path] = {
    val segs = rest.segments.map(_.decoded()).toList
    val ok =
      segs.nonEmpty &&
        segs.forall(EditorRoutes.SafeName.matches) &&
        (segs.last.endsWith(".pkl") ||
          segs == List(EditorRoutes.Manifest)) &&
        segs.last != "dump.pkl"
    if (!ok) None
    else
      segs match {
        case name :: Nil          => Some(dashboardsDir / name)
        case "lib" :: name :: Nil => Some(dashboardsDir / "lib" / name)
        case _                    => None
      }
  }
}

object EditorRoutes {

  /** A card, by where it stands in a text. */
  private final case class Written(text: String, item: CardPlaces.Item)
      derives Decoder

  private final case class Added(
      text: String,
      to: CardPlaces.Item,
      where: CardEdits.Where,
      card: NewCard
  ) derives Decoder

  /** `option`: whose argument it is, where it is not the card's own
    * (`CardCall.options`).
    */
  private final case class Changed(
      text: String,
      item: CardPlaces.Item,
      option: Option[Int],
      index: Int,
      arg: NewCard.Arg
  ) derives Decoder

  private final case class Called(
      text: String,
      item: CardPlaces.Item,
      name: String,
      takes: List[NewCard.Arg]
  ) derives Decoder

  private def refused(why: String): Json = Json.obj("why" -> why.asJson)
  private def edited(edit: CardEdits.Edit): Json =
    Json.obj("edit" -> edit.asJson)

  private final case class Moved(
      text: String,
      item: CardPlaces.Item,
      to: CardPlaces.Item,
      where: CardEdits.Where
  ) derives Decoder

  /** `replaces`: the text of the file as the editor last had it. */
  private final case class Save(text: String, replaces: String) derives Decoder

  /** As CodeMirror has a text, whose lines end in `\n` whatever the file's do.
    */
  private def sameText(a: String, b: String): Boolean =
    a.replaceAll("\r\n?", "\n") == b.replaceAll("\r\n?", "\n")

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"

  val OverlayCss: String = "overlay.css"

  // Letters of any language. Starting with one rejects dot-files and `..`.
  private val SafeName =
    """^[\p{L}\p{N}][\p{L}\p{N}\p{M} ._-]*$""".r
}
