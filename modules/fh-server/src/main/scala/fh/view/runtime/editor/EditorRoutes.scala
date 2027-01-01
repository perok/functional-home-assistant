package fh.view.runtime.editor

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2

/** The editor: a CodeMirror page over the workspace's Pkl sources, with a
  * language server over `/lsp/pkl` ([[LspBridge]]). Its assets are classpath
  * resources; only the `.pkl` files are edited on disk. A write lands on disk
  * and the source watcher's reload repaints every preview. `dump.pkl` is
  * generated and never editable.
  */
final class EditorRoutes(
    dashboardsDir: os.Path,
    gate: AuthGate,
    languageServer: Option[LanguageServer]
) {

  private val files = EditorFiles(dashboardsDir)

  /** Admin over the whole group, so a route added later inherits it (ADR 0023).
    * The write path is clamped separately ([[EditorFiles]]).
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ GET -> Root / "edit" / EditorRoutes.OverlayCss =>
        StaticFile
          .fromResource(s"/editor/${EditorRoutes.OverlayCss}", Some(req))
          .getOrElseF(NotFound())

      // Whatever is there: `fh push --write` sends what is on another disk.
      case req @ PUT -> "edit" /: "file" /: rest =>
        req.bodyText.compile.string
          .flatMap(files.put(rest.segments.map(_.decoded()).toList, _))
          .flatMap(
            _.fold(
              Forbidden("""{"error":"not an editable dashboard source"}""")
            )(saved => Ok(saved.asJson))
          )

      case GET -> Root / "lsp" / "pkl" =>
        (languageServer match {
          case Some(server) => LspBridge.wsResponse(wsb, server, dashboardsDir)
          case None         =>
            ServiceUnavailable("""{"error":"no language server"}""")
        })
    }
}

object EditorRoutes {

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"

  val OverlayCss: String = "overlay.css"
}
