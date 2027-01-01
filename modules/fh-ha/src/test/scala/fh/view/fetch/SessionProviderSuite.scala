package fh.view.fetch

import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.testkit.DumpOnTimeout
import io.circe.Json

import scala.concurrent.duration.*

/** When one session's instance of a provider is there: from its first question,
  * for as long as its page shows a reader, and one limit on. On the fake clock.
  */
class SessionProviderSuite extends DumpOnTimeout {

  private val limit = 2.minutes
  private val key = FetchKey.Open("a", Nil)

  /** `opened` and `closed` count instances, `shown` is what the page shows. */
  private final class Session(
      val provider: SessionProvider[Unit, Unit],
      val opened: Ref[IO, Int],
      val closed: Ref[IO, Int],
      val shown: Ref[IO, Set[FetchKey]],
      val told: Ref[IO, List[FetchKey]],
      val failing: Ref[IO, Boolean]
  ) {

    /** Which instance answered. */
    def ask: IO[Long] = provider.answer((), List(key)).map(_.version)

    /** Which instance did it. */
    def tell: IO[Json] = provider.run((), Json.Null)

    def there: IO[Int] = (opened.get, closed.get).mapN(_ - _)
  }

  private def session[A](f: Session => IO[A]): IO[A] =
    TestControl.executeEmbed(
      Supervisor[IO].use(supervisor =>
        for {
          opened <- Ref[IO].of(0)
          closed <- Ref[IO].of(0)
          shown <- Ref[IO].of(Set[FetchKey](key))
          told <- Ref[IO].of(List.empty[FetchKey])
          failing <- Ref[IO].of(false)
          open = Resource
            .eval(failing.get.flatMap(IO.raiseWhen(_)(Exception("no"))))
            .flatMap(_ =>
              Resource.make(opened.updateAndGet(_ + 1))(_ =>
                closed.update(_ + 1)
              )
            )
            .map(n =>
              new SessionProvider[Unit, Unit] {
                def answer(question: Unit, keys: Iterable[FetchKey]) =
                  IO.pure(Answer(n.toLong, Json.Null))
                def run(command: Unit, input: Json) = IO.pure(Json.fromInt(n))
              }
            )
          provider <- SessionProvider.whileShown[Unit, Unit](
            _ => open,
            keys => told.update(_ ++ keys),
            keys => shown.get.map(s => keys.exists(s)),
            limit,
            supervisor
          )
          a <- f(Session(provider, opened, closed, shown, told, failing))
        } yield a
      )
    )

  test("nothing is open before a question, and one instance answers them all") {
    session(s =>
      for {
        before <- IO.sleep(1.hour) *> s.there
        many <- List.fill(5)(s.ask).parSequence
      } yield assertEquals((before, many), (0, List.fill(5)(1L)))
    )
  }

  test(
    "it stays while a card shows its answer, however long nothing is asked"
  ) {
    session(s => (s.ask *> IO.sleep(1.day) *> s.ask).map(assertEquals(_, 1L)))
  }

  test("it closes once nothing shows it, and the next question has another") {
    session(s =>
      for {
        _ <- s.ask
        _ <- s.shown.set(Set.empty)
        // The first limit sees that it was asked, the second that it was not.
        _ <- IO.sleep(limit + 1.second)
        still <- s.there
        _ <- IO.sleep(limit)
        gone <- s.there
        next <- s.ask
      } yield assertEquals((still, gone, next), (1, 0, 2L))
    )
  }

  // A page that was slow to draw shows what the closed one answered.
  test("its keys are told of as it closes, and not before") {
    session(s =>
      for {
        _ <- s.ask
        _ <- s.shown.set(Set.empty)
        _ <- IO.sleep(limit + 1.second)
        before <- s.told.get
        _ <- IO.sleep(limit)
        after <- s.told.get
      } yield assertEquals((before, after), (Nil, List(key)))
    )
  }

  test("a question keeps it, whatever the page shows yet") {
    session(s =>
      s.shown.set(Set.empty) *>
        List
          .fill(10)(s.ask <* IO.sleep(limit - 1.second))
          .sequence
          .map(assertEquals(_, List.fill(10)(1L)))
    )
  }

  test("a command opens it, keeps it, and is done by the one that answers") {
    session(s =>
      for {
        _ <- s.shown.set(Set.empty)
        done <- List.fill(5)(s.tell <* IO.sleep(limit - 1.second)).sequence
        asked <- s.ask
      } yield assertEquals((done, asked), (List.fill(5)(Json.fromInt(1)), 1L))
    )
  }

  test("one that cannot open says why, and is tried again") {
    session(s =>
      for {
        _ <- s.failing.set(true)
        why <- s.ask.attempt
        _ <- s.failing.set(false)
        then_ <- s.ask
      } yield {
        assertEquals(why.left.map(_.getMessage), Left("no"))
        assertEquals(then_, 1L)
      }
    )
  }

  test("it closes with the server") {
    for {
      closed <- Ref[IO].of(false)
      _ <- Supervisor[IO].use(
        SessionProvider
          .whileShown[Unit, Unit](
            _ =>
              Resource.make(
                IO.pure(new SessionProvider[Unit, Unit] {
                  def answer(question: Unit, keys: Iterable[FetchKey]) =
                    IO.pure(Answer(0L, Json.Null))
                  def run(command: Unit, input: Json) = IO.pure(Json.Null)
                })
              )(_ => closed.set(true)),
            _ => IO.unit,
            _ => IO.pure(true),
            limit,
            _
          )
          .flatMap(_.answer((), Nil))
      )
      after <- closed.get
    } yield assert(after)
  }
}
