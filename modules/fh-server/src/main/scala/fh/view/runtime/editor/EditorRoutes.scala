package fh.view.runtime.editor

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*

/** What of the editor is not its provider's ([[EditorProvider]],
  * [[EditorProvider]]): `fh push --write`, whose write the source watcher's
  * reload takes up, and the stylesheet of a page's overlay.
  */
final class EditorRoutes(
    dashboardsDir: os.Path,
    gate: AuthGate
) {

  private val files = EditorFiles(dashboardsDir)

  /** Admin over the whole group, so a route added later inherits it (ADR 0023).
    * The write path is clamped separately ([[EditorFiles]]).
    */
  val routes: HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ GET -> Root / "edit" / EditorRoutes.OverlayCss =>
        EditorRoutes.overlayCss(req)

      // Whatever is there: `fh push --write` sends what is on another disk.
      case req @ PUT -> "edit" /: "file" /: rest =>
        req.bodyText.compile.string
          .flatMap(files.put(rest.segments.map(_.decoded()).toList, _))
          .flatMap(
            _.fold(
              Forbidden("""{"error":"not an editable dashboard source"}""")
            )(saved => Ok(saved.asJson))
          )
    }
}

object EditorRoutes {

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"

  val OverlayCss: String = "overlay.css"

  def overlayCss(req: Request[IO]): IO[Response[IO]] =
    StaticFile
      .fromResource(s"/editor/$OverlayCss", Some(req))
      .getOrElseF(NotFound())
}
