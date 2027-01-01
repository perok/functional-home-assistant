package fh.view.runtime

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.auth.{AuthGate, Requirement}
import fh.view.fetch.Provider
import fh.view.model.Access
import fh.view.runtime.http.Server
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.ci.CIString

/** Where what an instance of a provider serves is found ([[Provider.serves]],
  * ADR 0031): an address of its own, for whom the provider is for and as long
  * as the instance is held.
  */
private[runtime] final class Mounts private (
    gate: AuthGate,
    mounted: Ref[IO, Map[String, (Access, Provider.Serving)]]
) {

  /** Each instance at an address of its own: relative to the server's base, as
    * a page's links are.
    */
  def place(provider: Provider.Ready): Provider.Placed =
    Provider.Placed(
      provider.declared,
      rolled =>
        for {
          id <- IO.randomUUID.map(_.toString).toResource
          instance <- provider.open(Provider.Host(Mounts.address(id), rolled))
          _ <- instance.serves.traverse_(serving =>
            Resource.make(
              mounted.update(
                _.updated(id, (provider.declared.access, serving))
              )
            )(_ => mounted.update(_ - id))
          )
        } yield instance
    )

  /** What is mounted has a base of its own, as behind ingress: a page's links
    * are relative to it.
    */
  def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    HttpRoutes.of[IO] { case req @ _ -> Mounts.At /: id /: rest =>
      mounted.get.map(_.get(id)).flatMap {
        case None => gate.handleRequirement(req, Requirement.Admin)(NotFound())
        case Some((access, serving)) =>
          gate.handleRequirement(req, Requirement.FromAccess(access)) {
            val base = Server.ingressPrefixOf(req).getOrElse("") + "/" +
              Mounts.address(id)
            val inner = req
              .withUri(req.uri.withPath(rest.toAbsolute))
              .putHeaders(Header.Raw(CIString("X-Ingress-Path"), base))
            serving(wsb)(inner).getOrElseF(NotFound())
          }
      }
    }
}

private[runtime] object Mounts {

  private val At = "provider"

  def create(gate: AuthGate): IO[Mounts] =
    Ref[IO]
      .of(Map.empty[String, (Access, Provider.Serving)])
      .map(new Mounts(gate, _))

  private def address(id: String): String = s"$At/$id"
}
