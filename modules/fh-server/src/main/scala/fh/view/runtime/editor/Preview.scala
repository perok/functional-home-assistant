package fh.view.runtime.editor

import cats.effect.IO
import fh.view.model.PagePath
import fh.view.runtime.http.Server
import org.http4s.*
import org.http4s.dsl.io.*

/** The site with what the author has not saved ([[Draft]]), as pages. */
private[runtime] object Preview {

  /** A draft's own server, and the pages open on it. */
  final case class Pages(routes: HttpRoutes[IO], open: IO[Set[PagePath]])

  object Pages {
    def of(server: Server): Pages = Pages(server.routes, server.openPages)
  }

  def routes(draft: Draft, pages: Pages): HttpRoutes[IO] = {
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
