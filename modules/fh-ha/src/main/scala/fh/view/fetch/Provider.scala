package fh.view.fetch

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.Access
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import org.http4s.HttpRoutes
import org.http4s.server.websocket.WebSocketBuilder2

/** What a page can ask besides live state (ADR 0031), declared as a plain
  * value: the build reads it with nothing running. `A` is what runs, and
  * `Needs` what that takes to start.
  */
trait Provider[-Needs, A] {

  def name: String

  /** Who is answered, whatever the island that asks lets in. */
  def access: Access

  /** All that one instance holds. Each session has its own, from its first
    * question until nothing asks or shows it ([[Instance.whileShown]]).
    */
  def start(needs: Needs, host: Provider.Host): Resource[IO, A]

  def fetches: List[Provider.Fetch[A]] = Nil

  def commands: List[Provider.Command[A]] = Nil

  /** What is no value, as pages or a socket, at [[Provider.Host.address]]. */
  def serves: Option[A => Provider.Serving] = None

  final def declared: Provider.Declared =
    Provider.Declared(name, access, fetches.map(_.name), commands.map(_.name))

  final def on(needs: Needs): Provider.Ready =
    Provider.Ready(
      declared,
      host => start(needs, host).map(Instance.of(this, _))
    )
}

object Provider {

  type Serving = WebSocketBuilder2[IO] => HttpRoutes[IO]

  /** What an instance is given: where what it serves is found, relative to the
    * server's base as a page's links are, and whom to tell of the keys whose
    * answers moved.
    */
  final case class Host(address: String, rolled: List[FetchKey] => IO[Unit])

  /** `keys` as [[Providers.answer]] has them, for the instance to tell of. */
  final class Fetch[-A](
      val name: String,
      val answer: (A, Iterable[FetchKey]) => IO[Answer]
  )

  final class Command[-A] private (
      val name: String,
      val run: (A, Json) => IO[Json]
  ) {

    /** One of what is part of a `B`. */
    def in[B](part: B => A): Command[B] =
      new Command(name, (b, input) => run(part(b), input))
  }

  object Command {

    /** Done once, with what the press posted; what it gives back is for the
      * card that pressed.
      */
    def apply[A, I: Decoder, O: Encoder](
        name: String
    )(run: (A, I) => IO[O]): Command[A] =
      new Command(
        name,
        (a, input) =>
          input
            .as[I]
            .leftMap(e => FHError.badCondition(e.getMessage))
            .liftTo[IO]
            .flatMap(run(a, _))
            .map(_.asJson)
      )
  }

  /** What the build checks a dashboard against. */
  final case class Declared(
      name: String,
      access: Access,
      fetches: List[String],
      commands: List[String]
  )

  /** One that can be started, given where it is to be. */
  final class Ready(
      val declared: Declared,
      val open: Host => Resource[IO, Instance]
  )

  /** One whose place is settled ([[Host.address]]). */
  final class Placed(
      val declared: Declared,
      val open: (List[FetchKey] => IO[Unit]) => Resource[IO, Instance]
  )
}
