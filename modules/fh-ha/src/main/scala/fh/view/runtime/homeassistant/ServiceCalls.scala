package fh.view.runtime.homeassistant

import api.homeassistant.{HomeAssistantApi, ServiceTarget, Unanswered}
import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import io.circe.Json
import org.http4s.client.Client
import org.http4s.headers.{Authorization, `Content-Type`}
import org.http4s.{AuthScheme, Credentials, MediaType, Method, Request, Uri}

import java.io.IOException
import java.net.ConnectException
import java.net.http.HttpConnectTimeoutException

/** How an action reaches HA. A seam because of identity (issue #198): HA
  * attributes a `call_service` to the connection's owner, so on the shared
  * socket every tap is the add-on's. `req` carries who pressed.
  */
trait ServiceCalls {
  def call(
      req: Request[IO],
      domain: String,
      service: String,
      target: ServiceTarget,
      serviceData: Json
  ): IO[Unit]
}

object ServiceCalls {

  /** One call as the person holding the token. */
  type CallAs =
    String => (
        domain: String,
        service: String,
        target: ServiceTarget,
        serviceData: Json
    ) => IO[Unit]

  /** Not a legacy path: with no login there is nobody else to be, and ingress
    * authenticates a user without giving us their token.
    */
  def asInstance(api: HomeAssistantApi[IO]): ServiceCalls =
    (_, domain, service, target, serviceData) =>
      api.callService(domain, service, target, serviceData).void

  /** Over REST, not a socket per tap: HA attributes the call to the token's
    * user either way, and HTTP needs no handshake and no lifecycle. `core` is
    * where user tokens are accepted (`HaOAuth.coreBase`).
    */
  def overRest(client: Client[IO], core: Uri): CallAs =
    token =>
      (domain, service, target, serviceData) =>
        client
          .run(
            Request[IO](
              Method.POST,
              core / "api" / "services" / domain / service
            )
              // The target's fields at the top level, beside the service's own.
              .withEntity(serviceData.deepMerge(target.json).noSpaces)
              .withContentType(`Content-Type`(MediaType.application.json))
              .putHeaders(
                Authorization(Credentials.Token(AuthScheme.Bearer, token))
              )
          )
          .use(answer =>
            answer.bodyText.compile.string
              .flatMap(said => refusal(answer.status.code, said).raiseError)
              .unlessA(answer.status.isSuccess)
          )
          .adaptError {
            // Never sent, so nothing can have run.
            case e: (ConnectException | HttpConnectTimeoutException) => e
            case e: IOException => new Unanswered(e)
          }

  /** A bare `vol.Invalid` or unknown service answers `400: Bad Request` with no
    * message; a service's `Unauthorized` is a 401, which means "not allowed"
    * only because `UserCalls` refreshes a token before it expires.
    */
  private def refusal(status: Int, body: String): FHError = {
    val said = io.circe.parser
      .parse(body)
      .toOption
      .flatMap(_.hcursor.get[String]("message").toOption)
    FHError.badCondition(status match {
      case 401  => "Home Assistant does not allow you to do that."
      case code =>
        said.getOrElse(s"Home Assistant refused the action (HTTP $code).")
    })
  }
}
