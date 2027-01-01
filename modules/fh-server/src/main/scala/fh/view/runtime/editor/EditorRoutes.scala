package fh.view.runtime.editor

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.{
  BuildError,
  CardEdits,
  CardPlaces,
  NewCard,
  PklBuild,
  Site
}
import fh.view.model.{Access, PagePath}
import fh.view.runtime.http.{FrontendAssets, Server}
import fs2.Stream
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
    paths: IO[List[PagePath]],
    problem: Stream[IO, Option[String]]
) {

  /** Admin over the whole group, so a route added later inherits it (ADR 0023).
    * The write path is clamped separately ([[resolveEditable]]).
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ GET -> Root / "edit" =>
        (serveAsset(req, "index.html"))

      case req @ GET -> Root / "edit" / asset if staticAssets(asset) =>
        (serveAsset(req, asset))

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

      case req @ GET -> Root / "edit" / "build" => Ok(buildErrors(req))

      case req @ GET -> "edit" /: "file" /: rest =>
        (resolveEditable(rest) match {
          case None => NotFound()
          case _    =>
            fileService[IO](
              FileService.Config(dashboardsDir.toString, "edit/file")
            ).apply(req).getOrElseF(NotFound())
        })

      case req @ PUT -> "edit" /: "file" /: rest =>
        (resolveEditable(rest) match {
          case None =>
            Forbidden("""{"error":"not an editable dashboard source"}""")
          case Some(p) =>
            req.bodyText.compile.string.flatMap { body =>
              // Identical bytes are skipped: touching the file re-evaluates the
              // site and repaints every connected browser.
              IO.blocking {
                val same = os.exists(p) && os.read(p) == body
                if (!same) os.write.over(p, body)
                !same
              }.flatMap(saved(p, _))
            }
        })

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

  /** A [[BuildError]], or null, now and at each change, for as long as who
    * asked may see it: it quotes the source.
    */
  private def buildErrors(req: Request[IO]): Stream[IO, ServerSentEvent] =
    EditorRoutes.told(gate, req)(
      problem.map(_.map(BuildError.of(_, dashboardsDir)).asJson)
    )

  // The JavaScript is content-hashed and served from `/web`.
  private val staticAssets = Set("app.css", EditorRoutes.OverlayCss)

  private def serveAsset(req: Request[IO], name: String): IO[Response[IO]] =
    StaticFile
      .fromResource(s"/editor/$name", Some(req))
      .semiflatMap {
        case resp if name.endsWith(".html") =>
          val base = Server.ingressPrefixOf(req).fold("/")(p => s"$p/")

          (for {
            home <- defaultPath
            body <- resp.bodyText.compile.string
          } yield {
            val config = Json
              .obj(
                "defaultPath" -> Json.fromString(home.text),
                "basePath" -> Json.fromString(base),
                "lsp" -> Json.fromBoolean(languageServer.isDefined)
              )
              .noSpaces
            body
              .replace("__BASE__", base)
              .replace("__CONFIG__", config)
              // Content-hashed, so the markup cannot spell it.
              .replace("__APP_JS__", FrontendAssets.url("app"))
          }).map(s =>
            resp
              .withEntity(s)
              .withContentType(`Content-Type`(MediaType.text.html))
          )
        case resp => IO.pure(resp)
      }
      .getOrElseF(
        NotFound("editor index.html not found on the classpath (/editor)")
      )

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

  /** Each of `events`, for as long as who asked is an admin. */
  def told(gate: AuthGate, req: Request[IO])(
      events: Stream[IO, Json]
  ): Stream[IO, ServerSentEvent] =
    events
      .evalMap(e =>
        gate.of(req).map(Access.Admin.permits).map(Option.when(_)(e))
      )
      .unNoneTerminate
      .map(e => ServerSentEvent(Some(e.noSpaces)))
      .mergeHaltL(
        Stream
          .awakeEvery[IO](Server.KeepAliveInterval)
          .as(ServerSentEvent(comment = Some("keepalive")))
      )

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"

  val OverlayCss: String = "overlay.css"

  // Letters of any language. Starting with one rejects dot-files and `..`.
  private val SafeName =
    """^[\p{L}\p{N}][\p{L}\p{N}\p{M} ._-]*$""".r
}
