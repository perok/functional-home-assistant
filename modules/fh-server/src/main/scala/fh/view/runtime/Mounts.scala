package fh.view.runtime

import cats.data.OptionT
import cats.effect.{IO, Ref, Resource}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.AdminSite
import fh.view.runtime.http.Server
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.ci.CIString

/** What a session's provider serves that is no value: pages, a socket (ADR
  * 0031). Each has an address under the editor's page, whichever page shows the
  * card, for an admin alone and for as long as the instance holds it.
  */
private[runtime] final class Mounts private (
    gate: AuthGate,
    mounted: Ref[IO, Map[(String, String), Mounts.Serves]]
) {

  def mount(name: String, id: String)(
      serves: Mounts.Serves
  ): Resource[IO, Unit] =
    Resource.make(mounted.update(_.updated((name, id), serves)))(_ =>
      mounted.update(_ - ((name, id)))
    )

  /** What is mounted has a base of its own, as behind ingress: a page's links
    * are relative to it.
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ Mounts.At(name, id, rest) =>
        val base = Server.ingressPrefixOf(req).getOrElse("") + "/" +
          Mounts.address(name, id)
        val inner = req
          .withUri(req.uri.withPath(rest.toAbsolute))
          .putHeaders(Header.Raw(CIString("X-Ingress-Path"), base))
        OptionT(mounted.get.map(_.get((name, id))))
          .flatMap(_(wsb)(inner))
          .getOrElseF(NotFound())
    }
}

private[runtime] object Mounts {

  type Serves = WebSocketBuilder2[IO] => HttpRoutes[IO]

  def create(gate: AuthGate): IO[Mounts] =
    Ref[IO].of(Map.empty[(String, String), Serves]).map(new Mounts(gate, _))

  /** Relative to the server's base, as a page's links are. */
  def address(name: String, id: String): String =
    s"${AdminSite.editor.url}/$name/$id"

  private lazy val under =
    Uri.Path.unsafeFromString(s"/${AdminSite.editor.url}")

  private object At {
    def unapply(req: Request[IO]): Option[(String, String, Uri.Path)] =
      Option
        .when(req.uri.path.startsWith(under))(
          req.uri.path.splitAt(under.segments.size)._2
        )
        .collect { case name /: id /: rest => (name, id, rest) }
  }
}
