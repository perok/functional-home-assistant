package fh.view.runtime

import fh.view.runtime.session.PageWire
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.runtime.http.{PageActions, Server}
import fh.view.model.Dashboard
import fh.view.testkit.{
  DashboardBuilders,
  FakeConfig,
  FixtureDashboard,
  FixtureEntity,
  PklFixture
}
import io.circe.{Json, parser}
import org.http4s.{ServerSentEvent, Status}

import scala.concurrent.duration.*

/** A call HA has not answered within the answer window releases its control,
  * and is listened to: a failure is told to the page that pressed, wherever it
  * is by then.
  */
class LateFailureSuite extends ServerHarness {

  private val sensor = FixtureEntity("sensor.a", "warm")
  private val callNode = FixtureDashboard.call("light/toggle", sensor)
  private val Rejected = "call_service rejected by the fake"

  private val dash = liveLeafDash.copy(
    cards = liveLeafDash.cards + ("call" -> FixtureDashboard.cards("call")),
    card = DashboardBuilders.col(
      PklFixture.body(liveLeafDash).copy(id = None),
      callNode
    )
  )

  /** The server, and what lets HA answer its calls: late because the test says
    * so, not by the clock.
    */
  private def server(
      fails: Boolean = true,
      listen: FiniteDuration = 1.minute,
      others: List[Dashboard] = Nil
  ): Resource[IO, (TestDashboard, IO[Unit])] =
    Resource
      .eval(Deferred[IO, Unit])
      .flatMap(gate =>
        TestDashboard
          .resource(
            dash,
            List(sensor),
            config = FakeConfig(untilAnswer = gate.get, failCalls = fails),
            windows = Server.SessionWindows.default
              .copy(answer = 300.millis, listen = listen),
            others = others
          )
          .tupleRight(gate.complete(()).void)
      )

  /** The stream at `doc`, open while the resource is: the signal patches it has
    * sent.
    */
  private def reading(
      ts: TestDashboard,
      doc: TestDashboard.Document
  ): Resource[IO, IO[Vector[Json]]] =
    for {
      seen <- Resource.eval(Ref[IO].of(Vector.empty[ServerSentEvent]))
      resp <- Resource.eval(ts.get(doc.stream))
      _ <- resp.body
        .through(ServerSentEvent.decoder[IO])
        .evalMap(e => seen.update(_ :+ e))
        .compile
        .drain
        .background
      _ <- Resource.eval(
        TestDashboard.poll(seen.get)(_.exists(isCursor)).timeout(30.seconds)
      )
    } yield seen.get.map(
      _.flatMap(_.data)
        .flatMap(_.linesIterator)
        .filter(_.startsWith("signals "))
        .flatMap(l => parser.parse(l.stripPrefix("signals ")).toOption)
    )

  private def press(ts: TestDashboard, conn: String): IO[(Status, Json)] =
    ts.postResult(
      FixtureDashboard.pressOf(ts.slug, callNode, "c_1"),
      body = s"""{"${PageWire.ConnSignal}":"$conn"}"""
    ).map((status, body) => status -> parser.parse(body).getOrElse(Json.Null))

  private def signal(name: String)(j: Json): Option[String] =
    j.hcursor.get[String](name).toOption.filter(_.nonEmpty)
  private val toast = signal(PageWire.ToastSignal)
  private val error = signal("_c_1__error")

  private def toasts(seen: IO[Vector[Json]], n: Int = 1): IO[Vector[Json]] =
    TestDashboard
      .poll(seen.map(_.filter(toast(_).isDefined)))(_.sizeIs >= n)
      .timeout(30.seconds)

  test("a slow call releases its control, and its failure is told later") {
    server().use { (ts, answer) =>
      ts.load()
        .flatMap(doc =>
          reading(ts, doc).use { seen =>
            for {
              before <- IO.realTime
              (status, pressed) <- press(ts, doc.conn)
              after <- IO.realTime
              _ <- answer
              told <- toasts(seen)
            } yield {
              assertEquals(status, Status.Ok)
              assertEquals(
                toast(pressed),
                Some(PageActions.StillWorkingMessage)
              )
              assertEquals(error(pressed), None, "nothing has failed yet")
              assertEquals(told.map(toast), Vector(Some(Rejected)))
              assertEquals(told.map(error), Vector(Some(Rejected)))
              val at = told.head.hcursor.get[Long](PageWire.ToastAtSignal)
              assert(
                at.exists(t => t >= before.toMillis && t <= after.toMillis),
                clue = s"the time of the press, not of the failure: $at"
              )
            }
          }
        )
    }
  }

  /** A second past the answer: a failure told later than that is missed, never
    * reported where there is none.
    */
  private def nothingTold(ts: TestDashboard, answer: IO[Unit]) =
    ts.load()
      .flatMap(doc =>
        reading(ts, doc).use { seen =>
          for {
            (_, pressed) <- press(ts, doc.conn)
            _ <- answer
            _ <- IO.sleep(1.second)
            all <- seen
          } yield {
            assertEquals(toast(pressed), Some(PageActions.StillWorkingMessage))
            assertEquals(all.flatMap(toast), Vector.empty[String])
          }
        }
      )

  test("a slow call that works says nothing more") {
    server(fails = false).use(nothingTold(_, _))
  }

  test("a call that outlasts the listening is not reported as failed") {
    server(listen = 800.millis)
      .use((ts, answer) => nothingTold(ts, IO.sleep(1.second) *> answer))
  }

  test(
    "a failure marks its control only if that was the control's last press"
  ) {
    server().use { (ts, answer) =>
      ts.load()
        .flatMap(doc =>
          reading(ts, doc).use { seen =>
            for {
              _ <- press(ts, doc.conn)
              _ <- press(ts, doc.conn)
              _ <- answer
              told <- toasts(seen, 2)
            } yield {
              // By the press each names: under load the two can arrive swapped.
              val pressed =
                told
                  .sortBy(_.hcursor.get[Long](PageWire.ToastAtSignal).toOption)
              assertEquals(pressed.map(error), Vector(None, Some(Rejected)))
            }
          }
        )
    }
  }

  test("a page that has navigated is told, and no control of its is marked") {
    server(others = List(dash.copy(slug = "second"))).use { (ts, answer) =>
      ts.load()
        .flatMap(doc =>
          reading(ts, doc).use { seen =>
            for {
              _ <- press(ts, doc.conn)
              (status, _) <- ts.postResult(
                "sse/navigate",
                body =
                  s"""{"${PageWire.ConnSignal}":"${doc.conn}","path":"d/second"}"""
              )
              moved <- ts.sessions.get(doc.conn).flatMap(_.traverse(_.state))
              _ <- answer
              told <- toasts(seen)
            } yield {
              assertEquals(
                moved.map(_.innermost.slug),
                Some("second"),
                s"navigated: $status"
              )
              assertEquals(told.map(toast), Vector(Some(Rejected)))
              assertEquals(told.map(error), Vector(None))
            }
          }
        )
    }
  }

  test("a page whose stream is down is told once it is back") {
    server().use { (ts, answer) =>
      ts.load()
        .flatMap(doc =>
          for {
            _ <- reading(ts, doc).use(_ => press(ts, doc.conn))
            _ <- TestDashboard
              .poll(ts.sessions.streamOf(doc.conn))(_.isEmpty)
              .timeout(30.seconds)
            _ <- answer
            // Or the failure could come to a stream that is back already.
            _ <- IO.sleep(500.millis)
            down <- ts.sessions.streamOf(doc.conn)
            told <- reading(ts, doc).use(toasts(_))
          } yield {
            assertEquals(down.isDefined, false, "the stream was still open")
            assertEquals(told.map(toast), Vector(Some(Rejected)))
          }
        )
    }
  }
}
