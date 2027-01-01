package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.decide.Reached
import cats.effect.IO
import fh.view.runtime.homeassistant.EntityState
import fh.view.model.Dashboard
import fh.view.testkit.FixtureEntity
import org.http4s.*

import scala.concurrent.duration.*

/** '''The client's cursor is the only proof bytes were applied.''' A session's
  * position says what was sent: a stream broken mid-batch, or a frozen tab
  * whose socket kept filling, leaves it past bytes the DOM never got, and every
  * resume from it computes "nothing owed". That shipped: a backgrounded tab
  * never caught up.
  *
  * The number rides last in its send ([[SessionSteps.pull]]), so an echo of it
  * means everything before it applied, and what changed after it is owed again.
  * A pull owing nothing sends none, so the echo trails the position by design
  * (the third test).
  */
class AckedResumeSuite extends ServerHarness {

  private class Tab(ts: TestDashboard, val document: TestDashboard.Document) {

    /** The send the page rendered into itself. */
    val documentSend: Reached =
      PageWire
        .cursorOf(Request[IO](Method.GET, document.stream))
        .map(_.sends.head)
        .getOrElse(fail(s"no cursor on ${document.stream}"))

    /** Optionally quoting a different send than the client holds, the subject
      * here. Reading the opening block closes the stream: the tab has gone away
      * again.
      */
    def connect(send: Reached): IO[List[ServerSentEvent]] =
      ts.get(withSend(send))
        .flatMap(sseFrom(_)(isCursor))
        .timeout(60.seconds)

    /** Returns once the opening block has landed, so what the fiber collects
      * after is live traffic.
      */
    def held(send: Reached): IO[IO[Unit]] =
      for {
        seen <- IO.ref(Vector.empty[ServerSentEvent])
        resp <- ts.get(withSend(send))
        fiber <- resp.body
          .through(ServerSentEvent.decoder[IO])
          .evalMap(e => seen.update(_ :+ e))
          .compile
          .drain
          .start
        _ <- fs2.Stream
          .repeatEval(seen.get <* IO.sleep(10.millis))
          .find(_.exists(isCursor))
          .compile
          .drain
          .timeout(60.seconds)
      } yield fiber.cancel

    private def withSend(n: Reached): Uri =
      document.stream
        .withQueryParam(
          PageWire.cursorParam(PageWire.partField(0, PageWire.SendSignal)),
          n.store
        )
        .withQueryParam(
          PageWire.cursorParam(PageWire.partField(0, PageWire.OwnSignal)),
          n.own
        )
  }

  /** The document establishes the session, including its first send: the page
    * renders a cursor into itself.
    */
  private def withTab(f: (Tab, TestDashboard) => IO[Unit]): IO[Unit] =
    withTabOn(liveLeafDash, Map("sensor.a" -> es("sensor.a", "cold")))(f)

  private def withTabOn(
      dash: Dashboard,
      states: Map[String, EntityState]
  )(f: (Tab, TestDashboard) => IO[Unit]): IO[Unit] =
    live(dash, states) { ts =>
      ts.load().flatMap(doc => f(new Tab(ts, doc), ts))
    }

  private def sendOf(events: List[ServerSentEvent]): Reached = {
    val last = events
      .filter(isCursor)
      .flatMap(_.signals)
      .lastOption
      .getOrElse(fail("no cursor in the opening block"))
    def field(name: String): Long =
      last
        .split(s""""$name":""")
        .drop(1)
        .headOption
        .map(_.takeWhile(_.isDigit).toLong)
        .getOrElse(fail(s"no $name number in the opening block"))
    Reached(field(PageWire.SendSignal), field(PageWire.OwnSignal))
  }

  private def repainted(events: List[ServerSentEvent]): Boolean =
    events.exists(_.selector.contains("#root"))

  /** The ordinary tab switch, which must not get more expensive: a closed
    * stream sends nothing, and the missed change comes back as patches.
    */
  test("away, then back: the missed change resumes, no repaint") {
    withTab { (tab, ts) =>
      for {
        opening <- tab.connect(tab.documentSend)
        // The session lingers, so the slug is still watched and the frame
        // described.
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        back <- tab.connect(sendOf(opening))
      } yield {
        assert(
          back.flatMap(_.elements).exists(_.contains(">hot<")),
          clue = back
        )
        assert(!repainted(back), clue = back)
      }
    }
  }

  /** The server sent "hot" in a batch this client never acknowledges, so what
    * changed after its echo is sent again: never a resume from what was sent,
    * never a repaint.
    */
  test("an echo behind what we sent resends what came after it") {
    withTab { (tab, ts) =>
      for {
        opening <- tab.connect(tab.documentSend)
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        // Answered: from here the server believes this DOM holds "hot".
        served <- tab.connect(sendOf(opening))
        // It never applied what we claimed.
        back <- tab.connect(tab.documentSend)
      } yield {
        assert(served.flatMap(_.elements).exists(_.contains(">hot<")), served)
        assert(sendOf(served).store > tab.documentSend.store, clue = served)
        assert(!repainted(back), clue = back)
        assert(back.flatMap(_.elements).exists(_.contains(">hot<")), back)
      }
    }
  }

  /** '''The send number is not `position`.''' A frame touching nothing this
    * dashboard renders advances the position and takes no number, so the echo
    * trails the position. Gating on `position` would repaint on every tab
    * switch of every real dashboard.
    */
  test("a silent frame moves the position, not the send: still resumes") {
    withTabOn(
      twoTabsDash,
      Map(
        "sensor.a" -> es("sensor.a", "cold"),
        "sensor.b" -> es("sensor.b", "cold")
      )
    ) { (tab, ts) =>
      for {
        release <- tab.held(tab.documentSend)
        session <- ts.sessions
          .get(tab.document.conn)
          .map(_.getOrElse(fail(s"no session for ${tab.document.conn}")))
        before <- session.state
        // Read by the tab this viewer is not shown: rung, pulled, and owed
        // nothing. (An attribute nothing reads wakes no session at all.)
        _ <- ts.record(FixtureEntity("sensor.b", "hot"))
        // Its pull still ran and claimed the version.
        _ <- fs2.Stream
          .repeatEval(
            session.state.map(_.innermost.position) <* IO.sleep(10.millis)
          )
          .find(_ > before.innermost.position)
          .compile
          .drain
          .timeout(60.seconds)
        after <- session.state
        _ <- release
        back <- tab.connect(after.innermost.sent)
      } yield {
        // Without this the assertion below passes for the wrong reason.
        assertEquals(after.innermost.sent, before.innermost.sent)
        assert(!repainted(back), clue = back)
      }
    }
  }

  /** A number this session never sent names no DOM it knows. */
  test("an echo ahead of every send repaints") {
    withTab { (tab, _) =>
      tab
        .connect(Reached(Long.MaxValue, Long.MaxValue))
        .map(back => assert(repainted(back), clue = back))
    }
  }
}
