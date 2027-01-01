package fh.view.fetch

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.{Access, Gives}
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import org.http4s.HttpRoutes
import org.http4s.server.websocket.WebSocketBuilder2

import java.util.{Collections, WeakHashMap}

/** What a page can ask besides live state (ADR 0031), declared as a plain
  * value: the build reads it with nothing running. `A` is what runs, and
  * `Needs` what that takes to start.
  */
trait Provider[-Needs, A] {

  def name: String

  /** Who is answered, whatever the island that asks lets in. */
  def access: Access

  def lives: Lives

  /** All that one instance holds, `address` being where what it serves is
    * found, relative to the server's base as a page's links are.
    */
  def start(needs: Needs, address: String): Resource[IO, A]

  def fetches: List[Provider.Fetch[A]] = Nil

  def commands: List[Provider.Command[A]] = Nil

  /** What is no value, as pages or a socket. */
  def serves: Option[A => Provider.Serving] = None

  final def declared: Provider.Declared =
    Provider.Declared(
      name,
      access,
      lives,
      fetches.map(_.declared),
      commands.map(_.name)
    )

  final def on(needs: Needs): Provider.Ready =
    Provider.Ready(
      declared,
      address => start(needs, address).map(Instance.of(this, _))
    )
}

/** When an instance starts and ends. */
enum Lives derives CanEqual {

  /** One for everyone, from server start to server stop. */
  case WithServer

  /** One each, from a session's first question until nothing asks or shows it
    * ([[Instance.whileShown]]).
    */
  case WithSession
}

object Provider {

  type Serving = WebSocketBuilder2[IO] => HttpRoutes[IO]

  final class Fetch[-A] private (
      val declared: FetchDeclared,
      val answer: (A, FetchRequest) => IO[Answer]
  ) {
    def name: String = declared.name
  }

  object Fetch {

    /** `problem` is why an input it can read is none to ask. */
    def apply[A, I](
        name: String,
        gives: Gives,
        problem: I => Option[String] = (_: I) => None
    )(answer: (A, I) => IO[Answer])(using input: Decoder[I]): Fetch[A] = {
      // A warm chart is asked for again and again by the same request, which its
      // dashboard holds, and the entry goes with it.
      val read = Collections.synchronizedMap(
        new WeakHashMap[FetchRequest, Decoder.Result[I]]
      )
      new Fetch(
        FetchDeclared(
          name,
          gives,
          input
            .decodeJson(_)
            .fold(
              e => Some(s"asks $name what it does not take: ${e.getMessage}"),
              problem
            )
        ),
        (a, request) =>
          IO(read.computeIfAbsent(request, r => input.decodeJson(r.input)))
            .flatMap(
              _.leftMap(e => FHError.badCondition(e.getMessage)).liftTo[IO]
            )
            .flatMap(answer(a, _))
      )
    }
  }

  /** A fetch as the build checks one that asks it. */
  final class FetchDeclared(
      val name: String,
      val gives: Gives,
      val problem: Json => Option[String]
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
      lives: Lives,
      fetches: List[FetchDeclared],
      commands: List[String]
  )

  /** One that can be started, given its address. */
  final class Ready(
      val declared: Declared,
      val open: String => Resource[IO, Instance]
  )

  /** One whose address is settled. */
  final class Placed(
      val declared: Declared,
      val open: Resource[IO, Instance]
  )
}
