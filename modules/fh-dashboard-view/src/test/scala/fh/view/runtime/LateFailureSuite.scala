package fh.view.runtime

import fh.view.runtime.session.PageWire
import cats.effect.{IO, Ref, Resource}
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

  private def server(
      fails: Boolean = true,
      listen: FiniteDuration = 1.minute,
      others: List[Dashboard] = Nil
  ): Resource[IO, TestDashboard] =
    TestDashboard.resource(
      dash,
      List(sensor),
      config = FakeConfig(callDelay = 1500.millis, failCalls = fails),
      windows = Server.SessionWindows.default
        .copy(answer = 300.millis, listen = listen),
      others = others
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
    server().use { ts =>
      ts.load()
        .flatMap(doc =>
          reading(ts, doc).use { seen =>
            for {
              before <- IO.realTime
              (status, answer) <- press(ts, doc.conn)
              told <- toasts(seen)
            } yield {
              assertEquals(status, Status.Ok)
              assertEquals(
                toast(answer),
                Some(PageActions.StillWorkingMessage)
              )
              assertEquals(error(answer), None, "nothing has failed yet")
              assertEquals(told.map(toast), Vector(Some(Rejected)))
              assertEquals(told.map(error), Vector(Some(Rejected)))
              val at = told.head.hcursor.get[Long](PageWire.ToastAtSignal)
              assert(
                at.exists(t =>
                  t >= before.toMillis && t < before.toMillis + 1000
                ),
                clue = s"the time of the press, not of the failure: $at"
              )
            }
          }
        )
    }
  }

  /** Past the moment [[server]]'s call ends, which the tests above are told of.
    */
  private def nothingTold(ts: TestDashboard, doc: TestDashboard.Document) =
    reading(ts, doc).use { seen =>
      for {
        (_, answer) <- press(ts, doc.conn)
        _ <- IO.sleep(2500.millis)
        all <- seen
      } yield {
        assertEquals(toast(answer), Some(PageActions.StillWorkingMessage))
        assertEquals(all.flatMap(toast), Vector.empty[String])
      }
    }

  test("a slow call that works says nothing more") {
    server(fails = false).use(ts => ts.load().flatMap(nothingTold(ts, _)))
  }

  test("a call that outlasts the listening is not reported as failed") {
    server(listen = 800.millis)
      .use(ts => ts.load().flatMap(nothingTold(ts, _)))
  }

  test(
    "a failure marks its control only if that was the control's last press"
  ) {
    server().use { ts =>
      ts.load()
        .flatMap(doc =>
          reading(ts, doc).use { seen =>
            for {
              _ <- press(ts, doc.conn)
              _ <- press(ts, doc.conn)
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
    server(others = List(dash.copy(slug = "second"))).use { ts =>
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
    server().use { ts =>
      ts.load()
        .flatMap(doc =>
          for {
            _ <- reading(ts, doc).use(_ => press(ts, doc.conn))
            _ <- IO.sleep(2.seconds)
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
