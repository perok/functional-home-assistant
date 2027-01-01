package fh.view.runtime.editor

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.model.PagePath
import fh.view.runtime.Mounts
import fh.view.runtime.http.Server
import fh.view.runtime.session.LiveSite
import org.http4s.*
import org.http4s.dsl.io.*

/** What the editor's provider serves beside its answers: the preview, which is
  * the site with what the author has not saved ([[Draft]]), and the language
  * server.
  */
private[runtime] object EditorServes {

  private val Preview = "preview"
  private val Lsp = "lsp"

  def previewOf(draft: Draft): String = Mounts.address(Preview, draft.id)

  def languageServerOf(draft: Draft): String = Mounts.address(Lsp, draft.id)

  /** A draft, with both mounted under its id while it is held. */
  def opened(
      open: Resource[IO, Draft],
      serverOf: (String, LiveSite) => Resource[IO, EditorServes.Pages],
      languageServer: Option[LanguageServer],
      workspace: os.Path,
      mounts: Mounts
  ): Resource[IO, Draft] =
    for {
      draft <- open
      pages <- serverOf(draft.id, draft.shown)
      _ <- mounts.mount(Preview, draft.id)(_ => preview(draft, pages))
      _ <- languageServer.traverse_(server =>
        mounts.mount(Lsp, draft.id)(wsb =>
          HttpRoutes.of { case GET -> Root =>
            LspBridge.wsResponse(wsb, server, workspace)
          }
        )
      )
    } yield draft

  /** A draft's own server, and the pages open on it. */
  final case class Pages(routes: HttpRoutes[IO], open: IO[Set[PagePath]])

  object Pages {
    def of(server: Server): Pages = Pages(server.routes, server.openPages)
  }

  private def preview(draft: Draft, pages: Pages): HttpRoutes[IO] = {
    // Always with the overlay: a link in the page does not ask for it.
    def page(path: PagePath, req: Request[IO]): IO[Response[IO]] =
      pages.open.flatMap(draft.show(path, _)) *>
        pages.routes.orNotFound(
          req.withUri(req.uri.withQueryParam("edit", "1"))
        )
    HttpRoutes.of { req =>
      (req.method, req.uri.path.segments.map(_.decoded()).toList) match {
        case (GET, List("edit", EditorRoutes.OverlayCss)) =>
          EditorRoutes.overlayCss(req)
        case (GET, Nil)         => page(PagePath.default, req)
        case (GET, "d" :: keys) => page(PagePath(keys), req)
        case _                  => pages.routes.orNotFound(req)
      }
    }
  }
}
