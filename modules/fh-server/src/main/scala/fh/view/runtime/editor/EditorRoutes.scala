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
      // Whatever is there: `fh push --write` sends what is on another disk.
      case req @ PUT -> "edit" /: "file" /: rest =>
        req.bodyText.compile.string
          .flatMap(text =>
            write(
              List(
                EditorFiles
                  .Sent(rest.segments.map(_.decoded()).mkString("/"), text)
              )
            )(
              _.head.asJson
            )
          )

      // All that one push reads, so that the site is evaluated once.
      case req @ POST -> Root / "edit" / "files" =>
        req.as[List[EditorFiles.Sent]].flatMap(write(_)(_.asJson))
    }

  private def write(sent: List[EditorFiles.Sent])(
      answer: List[EditorFiles.Saved] => Json
  ): IO[Response[IO]] =
    files
      .put(sent)
      .flatMap(
        _.fold(
          refused =>
            Forbidden(
              Json.obj(
                "error" -> s"not an editable dashboard source: ${refused.mkString(", ")}".asJson
              )
            ),
          saved => Ok(answer(saved))
        )
      )
}

object EditorRoutes {

  // Named because it has no `.pkl` extension.
  val Manifest: String = "PklProject"
}
