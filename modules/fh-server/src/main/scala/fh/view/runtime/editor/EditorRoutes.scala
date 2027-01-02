package fh.view.runtime.editor

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.circe.CirceEntityDecoder.circeEntityDecoder
import org.http4s.dsl.io.*

/** What of the editor is not its provider's ([[EditorProvider]]):
  * `fh push --write`, whose write the source watcher's reload takes up.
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
      // Over whatever is there, as it is from another disk. All that one push
      // reads at once, so that the site is evaluated once.
      case req @ POST -> Root / "edit" / "files" =>
        req
          .as[List[EditorFiles.Sent]]
          .flatMap(files.put)
          .flatMap(
            _.fold(
              refused =>
                Forbidden(
                  Json.obj(
                    "error" -> s"not an editable dashboard source: ${refused.mkString(", ")}".asJson
                  )
                ),
              saved => Ok(saved.asJson)
            )
          )
    }
}

object EditorRoutes {

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"
}
