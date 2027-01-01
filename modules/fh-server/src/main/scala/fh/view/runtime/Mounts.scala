package fh.view.runtime

import cats.data.OptionT
import cats.effect.{IO, Ref, Resource}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.fetch.SessionProvider
import fh.view.runtime.http.Server
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.ci.CIString

/** Where what an instance of a provider serves is found
  * ([[SessionProvider.serves]], ADR 0031): an address of its own, for an admin
  * alone and for as long as the instance is held.
  */
private[runtime] final class Mounts private (
    gate: AuthGate,
    mounted: Ref[IO, Map[String, SessionProvider[Nothing, Nothing]]]
) {

  /** `open`, given the address each instance is mounted at: relative to the
    * server's base, as a page's links are.
    */
  def mounting[Q, C](
      open: String => SessionProvider.Open[Q, C]
  ): SessionProvider.Open[Q, C] =
    rolled =>
      for {
        id <- IO.randomUUID.map(_.toString).toResource
        provider <- open(Mounts.address(id))(rolled)
        _ <- Resource.make(mounted.update(_.updated(id, provider)))(_ =>
          mounted.update(_ - id)
        )
      } yield provider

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
          .flatMap(_.serves(wsb)(inner))
          .getOrElseF(NotFound())
    }
}

private[runtime] object Mounts {

  private val At = "provider"

  def create(gate: AuthGate): IO[Mounts] =
    Ref[IO]
      .of(Map.empty[String, SessionProvider[Nothing, Nothing]])
      .map(new Mounts(gate, _))

  private def address(id: String): String = s"$At/$id"
}
