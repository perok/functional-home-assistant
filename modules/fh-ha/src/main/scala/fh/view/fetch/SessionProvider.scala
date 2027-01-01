package fh.view.fetch

import cats.effect.std.{Mutex, Supervisor}
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*

import scala.concurrent.duration.FiniteDuration

/** A provider that keeps something between one session's questions, so it has
  * an instance for each session that asks it (ADR 0031).
  */
trait SessionProvider[-Q] {

  /** `keys` as [[FetchResolver.answer]] has them, for its instance to tell of.
    */
  def answer(question: Q, keys: Iterable[FetchKey]): IO[Answer]
}

object SessionProvider {

  /** An instance, given what to tell of the keys whose answers moved. */
  type Open[Q] =
    (List[FetchKey] => IO[Unit]) => Resource[IO, SessionProvider[Q]]

  /** One session's: `open` from its first question, until `limit` goes by with
    * nothing asked and `shown` finds no card reading what was. The next
    * question then has a new one. So neither a closed tab nor a page left has
    * to say so.
    */
  def whileShown[Q](
      open: Resource[IO, SessionProvider[Q]],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO]
  ): IO[SessionProvider[Q]] =
    (Ref[IO].of(Option.empty[Instance[Q]]), Mutex[IO])
      .mapN((current, lock) =>
        new WhileShown(open, shown, limit, supervisor, current, lock)
      )

  private final case class Instance[Q](
      provider: SessionProvider[Q],
      keys: Ref[IO, Set[FetchKey]],
      asked: Ref[IO, Boolean]
  )

  private final class WhileShown[Q](
      open: Resource[IO, SessionProvider[Q]],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO],
      current: Ref[IO, Option[Instance[Q]]],
      // An instance is not let go of while a question is on its way to it.
      lock: Mutex[IO]
  ) extends SessionProvider[Q] {

    def answer(question: Q, keys: Iterable[FetchKey]): IO[Answer] =
      lock.lock
        .surround(
          current.get
            .flatMap(_.fold(opened)(IO.pure))
            .flatTap(i => i.keys.update(_ ++ keys) *> i.asked.set(true))
        )
        .flatMap(_.provider.answer(question, keys))

    // On a fiber of its own: the asker is a step, over long before.
    private def opened: IO[Instance[Q]] =
      Deferred[IO, Either[Throwable, Instance[Q]]].flatMap(ready =>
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

    private def stays(i: Instance[Q]): IO[Boolean] =
      lock.lock.surround(
        i.asked
          .getAndSet(false)
          // Not known to be left is not left; it is looked at again.
          .ifM(IO.pure(true), i.keys.get.flatMap(shown).handleError(_ => true))
          .flatTap(IO.unlessA(_)(current.set(None)))
      )
  }
}
