package fh.view.auth

import api.homeassistant.{HomeAssistantApi, ServiceTarget}
import cats.effect.IO
import cats.syntax.all.*
import fh.view.FHError
import fh.view.runtime.homeassistant.ServiceCalls
import io.circe.Json
import org.http4s.{Request, Uri}

import scala.concurrent.duration.*

/** Calls made as whoever is logged in, so HA attributes them to a person. */
object UserCalls {

  /** As the person who pressed. No auth session falls back
    * ([[ServiceCalls.asInstance]]).
    */
  def asUser(
      fallback: HomeAssistantApi[IO],
      callAs: ServiceCalls.CallAs,
      sessions: AuthSessions,
      oauth: HaOAuth
  ): ServiceCalls = new ServiceCalls {

    def call(
        req: Request[IO],
        domain: String,
        service: String,
        target: ServiceTarget,
        serviceData: Json
    ): IO[Unit] =
      AuthSessions
        .cookieOf(req)
        .flatTraverse(id => sessions.get(id).map(_.tupleLeft(id)))
        .flatMap {
          case None =>
            fallback.callService(domain, service, target, serviceData).void
          case Some((id, session)) =>
            tokenFor(id, session).flatMap(
              callAs(_)(domain, service, target, serviceData)
            )
        }

    /** The margin is the mechanism: an expired token would be refused like a
      * forbidden call (`ServiceCalls.refusal`), so refresh early instead of
      * classifying.
      */
    private def tokenFor(id: String, session: AuthSession): IO[String] =
      IO.realTimeInstant.flatMap { now =>
        session.access.filter(
          _.expiresAt.isAfter(now.plusSeconds(Margin))
        ) match {
          case Some(a) => IO.pure(a.token)
          case None    => mint(id, session)
        }
      }

    private def mint(id: String, session: AuthSession): IO[String] =
      oauth
        .refresh(session.refresh, Uri.unsafeFromString(session.clientId))
        .flatMap {
          case RefreshOutcome.Dead =>
            // Dropping the session also cuts their open streams
            // (`AuthSessions.watch`), so the page stops with the button.
            sessions.remove(id) *>
              FHError
                .badCondition(
                  "Your Home Assistant login is no longer valid — sign in again."
                )
                .raiseError[IO, String]
          case RefreshOutcome.Renewed(tokens) =>
            IO.realTimeInstant.flatMap { at =>
              val access =
                HaAccess(tokens.accessToken, at.plusSeconds(tokens.expiresIn))
              sessions
                .tokenMinted(
                  id,
                  tokens.refreshToken.getOrElse(session.refresh),
                  access
                )
                .as(access.token)
            }
        }
  }

  private val Margin: Long = 60.seconds.toSeconds
}
