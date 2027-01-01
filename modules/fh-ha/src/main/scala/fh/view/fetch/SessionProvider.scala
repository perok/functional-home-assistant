package fh.view.fetch

import cats.effect.std.{Mutex, Supervisor}
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import io.circe.Json

import scala.concurrent.duration.FiniteDuration

/** A provider that keeps something between one session's questions, so it has
  * an instance for each session that asks it (ADR 0031).
  */
trait SessionProvider[-Q, -C] {

  /** `keys` as [[Providers.answer]] has them, for its instance to tell of.
    */
  def answer(question: Q, keys: Iterable[FetchKey]): IO[Answer]

  /** Does `command` with what the press posted, once; what it gives back to the
    * card that pressed.
    */
  def run(command: C, input: Json): IO[Json]
}

object SessionProvider {

  /** An instance, given what to tell of the keys whose answers moved. */
  type Open[Q, C] =
    (List[FetchKey] => IO[Unit]) => Resource[IO, SessionProvider[Q, C]]

  /** One session's: `open` from its first question, until `limit` goes by with
    * nothing asked and `shown` finds no card reading what was. The next
    * question then has a new one. So neither a closed tab nor a page left has
    * to say so.
    */
  def whileShown[Q, C](
      open: Resource[IO, SessionProvider[Q, C]],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO]
  ): IO[SessionProvider[Q, C]] =
    (Ref[IO].of(Option.empty[Instance[Q, C]]), Mutex[IO])
      .mapN((current, lock) =>
        new WhileShown(open, shown, limit, supervisor, current, lock)
      )

  private final case class Instance[Q, C](
      provider: SessionProvider[Q, C],
      keys: Ref[IO, Set[FetchKey]],
      asked: Ref[IO, Boolean]
  )

  private final class WhileShown[Q, C](
      open: Resource[IO, SessionProvider[Q, C]],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO],
      current: Ref[IO, Option[Instance[Q, C]]],
      // An instance is not let go of while a question is on its way to it.
      lock: Mutex[IO]
  ) extends SessionProvider[Q, C] {

    def answer(question: Q, keys: Iterable[FetchKey]): IO[Answer] =
      used(_.keys.update(_ ++ keys)).flatMap(_.answer(question, keys))

    def run(command: C, input: Json): IO[Json] =
      used(_ => IO.unit).flatMap(_.run(command, input))

    private def used(
        noting: Instance[Q, C] => IO[Unit]
    ): IO[SessionProvider[Q, C]] =
      lock.lock
        .surround(
          current.get
            .flatMap(_.fold(opened)(IO.pure))
            .flatTap(i => noting(i) *> i.asked.set(true))
        )
        .map(_.provider)

    // On a fiber of its own: the asker is a step, over long before.
    private def opened: IO[Instance[Q, C]] =
      Deferred[IO, Either[Throwable, Instance[Q, C]]].flatMap(ready =>
        supervisor.supervise(
          open
            .use(provider =>
              (Ref[IO].of(Set.empty[FetchKey]), Ref[IO].of(false))
                .mapN(Instance(provider, _, _))
                .flatMap(i =>
                  current.set(Some(i)) *> ready.complete(Right(i)) *>
                    (IO.sleep(limit) *> stays(i)).iterateWhile(identity)
                )
            )
            .void
            .handleErrorWith(e => ready.complete(Left(e)).void)
        ) *> ready.get.rethrow
      )

    private def stays(i: Instance[Q, C]): IO[Boolean] =
      lock.lock.surround(
        i.asked
          .getAndSet(false)
          // Not known to be left is not left; it is looked at again.
          .ifM(IO.pure(true), i.keys.get.flatMap(shown).handleError(_ => true))
          .flatTap(IO.unlessA(_)(current.set(None)))
      )
  }
}
