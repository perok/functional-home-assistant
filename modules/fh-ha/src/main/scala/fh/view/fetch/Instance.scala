package fh.view.fetch

import cats.effect.std.{Mutex, Supervisor}
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.FHError
import io.circe.Json

import scala.concurrent.duration.FiniteDuration

/** A [[Provider]] that runs, asked by the names it declares. */
trait Instance {

  def answer(request: FetchRequest): IO[Answer]

  def run(command: String, input: Json): IO[Json]

  def serves: Option[Provider.Serving] = None
}

/** An [[Instance]] as a page asks it, which tells of `keys` as their answers
  * hold no more.
  */
private[view] trait Running {

  def answer(
      request: FetchRequest,
      keys: Iterable[FetchKey]
  ): IO[Answer]

  def run(command: String, input: Json): IO[Json]
}

object Instance {

  /** What `a` does by `provider`'s declaration. A name that is not in it is no
    * built dashboard's.
    */
  def of[A](provider: Provider[?, A], a: A): Instance = new Instance {
    private val fetches = provider.fetches.map(f => f.name -> f).toMap
    private val commands = provider.commands.map(c => c.name -> c).toMap

    def answer(request: FetchRequest): IO[Answer] =
      found(fetches, request.name).flatMap(_.answer(a, request))

    def run(command: String, input: Json): IO[Json] =
      found(commands, command).flatMap(_.run(a, input))

    override def serves: Option[Provider.Serving] =
      provider.serves.map(_(a))

    private def found[B](all: Map[String, B], name: String): IO[B] =
      all
        .get(name)
        .liftTo[IO](
          FHError.badCondition(s"${provider.name} has no '$name'")
        )
  }

  /** Everyone's, there for as long as the server is. */
  private[view] def shared(i: Instance, rolls: Rolls): Running = new Running {
    def answer(request: FetchRequest, keys: Iterable[FetchKey]): IO[Answer] =
      rolls.watched(request, keys)(i.answer(request))

    def run(command: String, input: Json): IO[Json] = i.run(command, input)
  }

  /** One session's: `open` from its first question, until `limit` goes by with
    * nothing asked and `shown` finds no card reading what was. The next
    * question then has a new one. So neither a closed tab nor a page left has
    * to say so. `rolled` is told of a key as its answer holds no more, and of
    * all as it closes: a page may be about to show an answer it gave, and then
    * asks again.
    */
  private[view] def whileShown(
      open: Resource[IO, Instance],
      rolled: List[FetchKey] => IO[Unit],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO]
  ): IO[Running] =
    (Ref[IO].of(Option.empty[Held]), Mutex[IO])
      .mapN((current, lock) =>
        new WhileShown(
          open,
          rolled,
          shown,
          limit,
          supervisor,
          current,
          lock
        )
      )

  private final case class Held(
      provider: Instance,
      rolls: Rolls,
      keys: Ref[IO, Set[FetchKey]],
      asked: Ref[IO, Boolean]
  )

  private final class WhileShown(
      open: Resource[IO, Instance],
      rolled: List[FetchKey] => IO[Unit],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO],
      current: Ref[IO, Option[Held]],
      // An instance is not let go of while a question is on its way to it.
      lock: Mutex[IO]
  ) extends Running {

    def answer(
        request: FetchRequest,
        keys: Iterable[FetchKey]
    ): IO[Answer] =
      used(_.keys.update(_ ++ keys)).flatMap(i =>
        i.rolls.watched(request, keys)(
          i.provider.answer(request)
        )
      )

    def run(command: String, input: Json): IO[Json] =
      used(_ => IO.unit).flatMap(_.provider.run(command, input))

    private def used(
        noting: Held => IO[Unit]
    ): IO[Held] =
      lock.lock
        .surround(
          current.get
            .flatMap(_.fold(opened)(IO.pure))
            .flatTap(i => noting(i) *> i.asked.set(true))
        )

    // On a fiber of its own: the asker is a step, over long before.
    private def opened: IO[Held] =
      Deferred[IO, Either[Throwable, Held]].flatMap(ready =>
        supervisor.supervise(
          (open, Rolls.create()).tupled
            .flatTap((_, rolls) => rolls.ticks(rolled).background)
            .use((provider, rolls) =>
              (Ref[IO].of(Set.empty[FetchKey]), Ref[IO].of(false))
                .mapN(Held(provider, rolls, _, _))
                .flatMap(i =>
                  current.set(Some(i)) *> ready.complete(Right(i)) *>
                    (IO.sleep(limit) *> stays(i)).iterateWhile(identity) *>
                    i.keys.get
                )
            )
            .flatMap(keys => IO.whenA(keys.nonEmpty)(rolled(keys.toList)))
            .handleErrorWith(e => ready.complete(Left(e)).void)
        ) *> ready.get.rethrow
      )

    private def stays(i: Held): IO[Boolean] =
      lock.lock.surround(
        i.asked
          .getAndSet(false)
          // Not known to be left is not left; it is looked at again.
          .ifM(IO.pure(true), i.keys.get.flatMap(shown).handleError(_ => true))
          .flatTap(IO.unlessA(_)(current.set(None)))
      )
  }
}
