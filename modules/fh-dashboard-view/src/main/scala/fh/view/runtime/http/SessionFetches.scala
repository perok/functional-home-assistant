package fh.view.runtime.http

import cats.effect.{IO, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.session.{Sessions, Snapshots}
import fh.view.fetch.{FetchKey, Instance, Lives, Provider, Providers}
import fh.view.model.Step
import org.typelevel.log4cats.LoggerFactory

import scala.concurrent.duration.*

/** Who is answered by which instance of a provider (ADR 0031): everyone by the
  * one that lives with the server ([[SessionFetches.shared]]), and a session by
  * one of its own of each that lives with a session.
  *
  * @param rolled
  *   tells the page of a `conn` that answers of its own have moved
  */
private[runtime] final class SessionFetches(
    shared: Option[Providers],
    providers: List[Provider.Placed],
    sessions: Sessions,
    snapshots: Snapshots,
    rolled: (String, List[FetchKey]) => IO[Unit],
    linger: FiniteDuration,
    supervisor: Supervisor[IO]
) {

  private val each = providers.filter(_.provider.lives == Lives.WithSession)

  /** What answers the session of `conn`: what is shared, and an instance of its
    * own of each provider. It looks the session up by name, so it can be had
    * before the session is.
    */
  def of(conn: String): IO[Option[Providers]] =
    shared
      .traverse(everyone =>
        each
          .traverse(p =>
            Instance
              .whileShown(
                p.open,
                keys => supervisor.supervise(rolled(conn, keys)).void,
                keys =>
                  sessions
                    .get(conn)
                    .flatMap(_.existsM(snapshots.shows(_, keys))),
                linger,
                supervisor
              )
              .map(i => p.provider.name -> (p.provider.access, i))
          )
          .map(own => everyone.withOwn(own.toMap))
      )
}

private[runtime] object SessionFetches {

  /** What everyone is answered from, started here. */
  def shared(
      providers: List[Provider.Placed],
      loggerFactory: LoggerFactory[IO],
      clock: IO[java.time.Instant]
  ): Resource[IO, Providers] = {
    val log = loggerFactory.getLoggerFromName("fh.view.fetch")
    Providers.create(
      providers.filter(_.provider.lives == Lives.WithServer),
      onFailure = (k, e) =>
        log.warn(e)(
          s"${Step.key(k.stage)} of ${k.question} failed; " +
            "it shows its error until a retry"
        ),
      now = clock
    )
  }
}
