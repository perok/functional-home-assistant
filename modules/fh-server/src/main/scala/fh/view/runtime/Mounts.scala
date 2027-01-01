package fh.view.runtime

import cats.data.OptionT
import cats.effect.{IO, Ref, Resource}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.runtime.http.Server
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.ci.CIString

/** What a session's provider serves that is no value: pages, a socket (ADR
  * 0031). An instance has one address, for an admin alone and for as long as it
  * is held, and its own routes say what is under that.
  */
private[runtime] final class Mounts private (
    gate: AuthGate,
    mounted: Ref[IO, Map[String, Mounts.Serves]]
) {

  def mount(id: String)(serves: Mounts.Serves): Resource[IO, Unit] =
    Resource.make(mounted.update(_.updated(id, serves)))(_ =>
      mounted.update(_ - id)
    )

  /** What is mounted has a base of its own, as behind ingress: a page's links
    * are relative to it.
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    AuthGate.require(gate, Requirement.Admin) {
      case req @ _ -> Mounts.At /: id /: rest =>
        val base = Server.ingressPrefixOf(req).getOrElse("") + "/" +
          Mounts.address(id)
        val inner = req
          .withUri(req.uri.withPath(rest.toAbsolute))
          .putHeaders(Header.Raw(CIString("X-Ingress-Path"), base))
        OptionT(mounted.get.map(_.get(id)))
          .flatMap(_(wsb)(inner))
          .getOrElseF(NotFound())
    }
}

private[runtime] object Mounts {

  private val At = "provider"

  type Serves = WebSocketBuilder2[IO] => HttpRoutes[IO]

  def create(gate: AuthGate): IO[Mounts] =
    Ref[IO].of(Map.empty[String, Serves]).map(new Mounts(gate, _))

  /** Relative to the server's base, as a page's links are. */
  def address(id: String): String = s"$At/$id"
}
