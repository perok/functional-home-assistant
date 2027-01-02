package fh.view.auth

import api.homeassistant.ws.domain.HaUser
import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.ServerApp
import fh.view.telemetry.Logging
import fs2.Stream
import org.typelevel.log4cats.SelfAwareStructuredLogger

import scala.concurrent.duration.*

/** Asks HA again about the logins it once issued. */
private[view] object Revalidation {

  /** HA's own access-token life, so a revocation shows within one generation.
    */
  private val RevalidateAfter: FiniteDuration = 30.minutes

  /** What makes HA authoritative, not merely the thing that once issued a
    * login. `Dead` evicts; a raised error does not, or every network hiccup
    * would log the household out.
    *
    * The first pass runs immediately: `awakeEvery` sleeps first, and a session
    * revoked during downtime would otherwise be served for five minutes.
    */
  def every(
      sessions: AuthSessions,
      oauth: HaOAuth,
      identify: String => IO[HaUser],
      pause: FiniteDuration = 5.minutes,
      after: FiniteDuration = RevalidateAfter,
      log: SelfAwareStructuredLogger[IO] =
        Logging.console.getLoggerFromName(ServerApp.LoggerName)
  ): Stream[IO, Unit] = {
    val pass = once(sessions, oauth, identify, after, log)
    Stream.eval(pass) ++ Stream.awakeEvery[IO](pause).evalMap(_ => pass)
  }

  def once(
      sessions: AuthSessions,
      oauth: HaOAuth,
      identify: String => IO[HaUser],
      after: FiniteDuration = RevalidateAfter,
      log: SelfAwareStructuredLogger[IO] =
        Logging.console.getLoggerFromName(ServerApp.LoggerName)
  ): IO[Unit] =
    IO.realTimeInstant
      .map(_.minusSeconds(after.toSeconds))
      .flatMap(sessions.stale)
      .flatMap(_.traverse_ { case (id, session) =>
        // HA accepts back only the client_id it stored at login.
        oauth
          .refresh(
            session.refresh,
            org.http4s.Uri.unsafeFromString(session.clientId)
          )
          .flatMap {
            case RefreshOutcome.Dead =>
              log.info(
                s"[auth] session for ${session.user.name} is no longer valid at HA; signing out"
              ) *> sessions.remove(id)
            case RefreshOutcome.Renewed(tokens) =>
              // Re-read the user too: a role change is what this is for.
              (identify(tokens.accessToken), IO.realTimeInstant).flatMapN {
                (user, at) =>
                  sessions.renew(
                    id,
                    user,
                    tokens.refreshToken.getOrElse(session.refresh),
                    // Kept, so a tap soon after does not mint a second.
                    Some(
                      HaAccess(
                        tokens.accessToken,
                        at.plusSeconds(tokens.expiresIn)
                      )
                    )
                  )
              }
          }
          .handleErrorWith(e =>
            log.warn(
              s"[auth] could not re-check a session (leaving it alone): ${e.getMessage}"
            )
          )
      })
}
