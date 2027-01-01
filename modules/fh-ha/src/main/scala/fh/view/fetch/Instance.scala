package fh.view.fetch

import cats.effect.std.Supervisor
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
    Ref[IO]
      .of(Option.empty[Held])
      .map(new WhileShown(open, rolled, shown, limit, supervisor, _))

  private type Opened = (Instance, Rolls)

  /** `asked`: since the clock last looked. */
  private final case class Held(
      ready: Deferred[IO, Either[Throwable, Opened]],
      keys: Set[FetchKey],
      asked: Boolean
  )

  private final class WhileShown(
      open: Resource[IO, Instance],
      rolled: List[FetchKey] => IO[Unit],
      shown: Set[FetchKey] => IO[Boolean],
      limit: FiniteDuration,
      supervisor: Supervisor[IO],
      current: Ref[IO, Option[Held]]
  ) extends Running {

    def answer(
        request: FetchRequest,
        keys: Iterable[FetchKey]
    ): IO[Answer] =
      used(keys).flatMap((i, rolls) =>
        rolls.watched(request, keys)(i.answer(request))
      )

    def run(command: String, input: Json): IO[Json] =
      used(Nil).flatMap(_._1.run(command, input))

    private def used(keys: Iterable[FetchKey]): IO[Opened] =
      Deferred[IO, Either[Throwable, Opened]]
        .flatMap(mine =>
          current
            .modify {
              case Some(h) =>
                (Some(h.copy(keys = h.keys ++ keys, asked = true)), IO.pure(h))
              case None =>
                val h = Held(mine, keys.toSet, asked = true)
                // On a fiber of its own: the asker is a step, over long before.
                (Some(h), supervisor.supervise(life(mine)).as(h))
            }
            .flatten
            .uncancelable
        )
        .flatMap(_.ready.get.rethrow)

    private def life(ready: Deferred[IO, Either[Throwable, Opened]]): IO[Unit] =
      (open, Rolls.create()).tupled
        .flatTap((_, rolls) => rolls.ticks(rolled).background)
        .use(o =>
          ready.complete(Right(o)) *> (IO.sleep(limit) *> left).untilDefinedM
        )
        .flatMap(keys => IO.whenA(keys.nonEmpty)(rolled(keys.toList)))
        .handleErrorWith(e => current.set(None) *> ready.complete(Left(e)).void)

    /** What was read of it, once it is let go of: not where it is asked while
      * the page is looked at.
      */
    private def left: IO[Option[Set[FetchKey]]] =
      current
        .getAndUpdate(_.map(_.copy(asked = false)))
        .flatMap(
          _.filterNot(_.asked).flatTraverse(h =>
            // Not known to be left is not left; it is looked at again.
            shown(h.keys)
              .handleError(_ => true)
              .ifM(
                IO.none,
                current.modify {
                  case Some(h) if !h.asked => (None, Some(h.keys))
                  case h                   => (h, None)
                }
              )
          )
        )
  }
}
