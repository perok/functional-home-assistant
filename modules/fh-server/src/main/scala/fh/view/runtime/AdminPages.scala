package fh.view.runtime

import cats.effect.IO
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.{AdminSite, Minifier, Site}
import fh.view.runtime.http.Server
import fh.view.runtime.session.LiveSite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.Location
import org.typelevel.ci.CIString

/** The add-on's own pages, at `/admin/<page>`: a site beside the workspace's,
  * served whatever that one is (ADR 0037).
  *
  * @param loaded
  *   puts the site in what `pages` serves. Awaited by each request, since a
  *   page open across a restart asks for its stream first.
  */
private[runtime] final class AdminPages(
    gate: AuthGate,
    loaded: IO[Unit],
    pages: HttpRoutes[IO]
) {

  /** `own`: the server's. What a card on these pages asks is asked of it, under
    * the page's base.
    */
  def routes(own: HttpRoutes[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "edit"           => toEditor(req)
    case req @ GET -> Root / "admin" / "edit" => toEditor(req)
    case req @ GET -> Root / "admin"          => toEditor(req)
    case req @ _ -> "admin" /: rest           =>
      val inner = under(req, rest.toAbsolute)
      rest.segments.map(_.decoded()).headOption match {
        case Some("edit" | "lsp" | "system") => own.orNotFound(inner)
        case Some("d")                       =>
          admitted(req, AuthGate.orLogIn(req))(pages.orNotFound(inner))
        case _ => admitted(req)(pages.orNotFound(inner))
      }
  }

  /** A page of any site is under `d/` ([[fh.view.model.PagePath]]). */
  private def toEditor(req: Request[IO]): IO[Response[IO]] =
    SeeOther(
      Location(
        Uri(
          path = Uri.Path.unsafeFromString(s"${baseOf(req)}/d/edit"),
          query = req.uri.query
        )
      )
    )

  private def admitted(
      req: Request[IO],
      onInvalid: (Status, String) => Response[IO] = AuthGate.saySo
  )(answer: IO[Response[IO]]): IO[Response[IO]] =
    gate.handleRequirement(req, Requirement.Admin, onInvalid)(loaded *> answer)

  /** As behind ingress: a page's links are relative to its base. */
  private def under(req: Request[IO], path: Uri.Path): Request[IO] =
    req
      .withUri(req.uri.withPath(path))
      .putHeaders(Header.Raw(CIString("X-Ingress-Path"), baseOf(req)))

  private def baseOf(req: Request[IO]): String =
    s"${Server.ingressPrefixOf(req).getOrElse("")}/admin"
}

private[runtime] object AdminPages {

  /** At the first request and not at boot, which few need it after. */
  def load(into: LiveSite, minifier: Minifier): IO[Unit] =
    for {
      json <- AdminSite.json
      site <- Site.decode(json, minifier = minifier)
      _ <- into.settle(site.defaults, minifier)
      _ <- into.applySite(site.islands, site.paths, Map.empty, Map.empty)
    } yield ()
}
