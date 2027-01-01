package fh.view.runtime

import cats.effect.IO
import fh.view.model.Dashboard
import fh.view.runtime.decide.VarKey
import fh.view.runtime.http.PageWire
import fh.view.runtime.session.Reached
import fh.view.testkit.PklFixture
import io.circe.Json
import io.circe.parser.parse
import org.http4s.{Method, Request, Status}

/** What a stream's opening tells beside its cursor: what happened after the
  * numbers the page echoes, and nothing the page has (ADR 0011).
  */
class OpeningOwesSuite extends ServerHarness {

  /** Two variables, `quiet` one no HTML follows: what reads it is not shown.
    */
  private val dash: Dashboard = PklFixture.buildDashboard(
    "owes",
    """amends "@fh-dashboard/entry.pkl"
      |import "@fh-dashboard/components.pkl" as c
      |
      |local quiet = c.variable("quiet")
      |local shown = c.variable("shown")
      |
      |card = (c.column) {
      |  vars {
      |    quiet.defaultingTo("a")
      |    shown.defaultingTo("a")
      |  }
      |  children {
      |    c.select(quiet).options(List("a", "b"))
      |    c.select(shown).options(List("a", "b"))
      |    c.iff(shown.valueIs("a")).then(c.title("First")).`else`(
      |      c.iff(quiet.valueIs("a")).then(c.title("Second")).`else`(c.title("Third")))
      |  }
      |}
      |""".stripMargin
  )

  private def key(name: String): VarKey =
    TestRenderer(dash).vars.defaults.keys
      .find(_.name == name)
      .getOrElse(fail(s"no variable $name"))

  private val quiet = key("quiet")
  private val shown = key("shown")

  private def withPage(
      test: (TestDashboard, TestDashboard.Document) => IO[Unit]
  ): IO[Unit] =
    live(dash, Map.empty)(ts => ts.load().flatMap(test(ts, _)))

  private def choose(
      ts: TestDashboard,
      doc: TestDashboard.Document,
      key: VarKey,
      value: String
  ): IO[Unit] =
    ts.choose(doc.conn, key, Some(value))
      .map((status, _) => assert(status == Status.NoContent, clue = status))

  private def documentSend(doc: TestDashboard.Document): Reached =
    PageWire
      .cursorOf(Request[IO](Method.GET, doc.stream))
      .map(_.sends.head)
      .getOrElse(fail(s"no cursor on ${doc.stream}"))

  /** The number a page that applied everything echoes. */
  private def newest(
      ts: TestDashboard,
      doc: TestDashboard.Document
  ): IO[Reached] =
    ts.sessions.get(doc.conn).flatMap(_.get.state).map(_.parts.head.sent)

  /** The opening of a page that reached `at`, less its cursor. */
  private def openingAt(
      ts: TestDashboard,
      doc: TestDashboard.Document,
      at: Reached
  ): IO[Map[String, Json]] = {
    def param(field: String) =
      PageWire.cursorParam(PageWire.partField(0, field))
    ts.get(
      doc.stream
        .withQueryParam(param(PageWire.SendSignal), at.store)
        .withQueryParam(param(PageWire.OwnSignal), at.own)
    ).flatMap(sseFrom(_)(isCursor))
      .map { events =>
        val receipt = events.last.signals.getOrElse(fail("no receipt"))
        parse(receipt)
          .fold(throw _, identity)
          .asObject
          .fold(Map.empty)(_.toMap) - PageWire.CursorSignal
      }
  }

  private def told(vars: (VarKey, String)*): Map[String, Json] =
    vars
      .flatMap((k, v) =>
        List[(String, Json)](
          k.committedSignal -> Json.fromString(v),
          k.pendingSignal -> Json.fromString("")
        )
      )
      .toMap

  private val down = Map[String, Json](PageWire.HaDownSignal -> Json.True)

  test("a page just loaded is told nothing it was rendered with") {
    withPage((ts, doc) =>
      openingAt(ts, doc, documentSend(doc)).map(assertEquals(_, Map.empty))
    )
  }

  test("a choice whose commit was lost is told, and no other variable") {
    withPage((ts, doc) =>
      for {
        _ <- choose(ts, doc, shown, "b")
        opening <- openingAt(ts, doc, documentSend(doc))
      } yield assertEquals(opening, told(shown -> "b"))
    )
  }

  for (key <- List(shown, quiet))
    test(
      s"a choice the page has the commit of is not told again: ${key.name}"
    ) {
      // `quiet`'s sends no HTML: its number is on the commit all the same.
      withPage((ts, doc) =>
        for {
          _ <- choose(ts, doc, key, "b")
          at <- newest(ts, doc)
          opening <- openingAt(ts, doc, at)
        } yield {
          assert(documentSend(doc).own < at.own, clue = at)
          assertEquals(opening, Map.empty)
        }
      )
    }

  test("HA going down before the stream opens is told once, until it is had") {
    withPage((ts, doc) =>
      for {
        _ <- ts.haDown
        first <- openingAt(ts, doc, documentSend(doc))
        // That opening lost, then had.
        again <- openingAt(ts, doc, documentSend(doc))
        at <- newest(ts, doc)
        had <- openingAt(ts, doc, at)
      } yield assertEquals((first, again, had), (down, down, Map.empty))
    )
  }

  test("HA going down on an open stream is a numbered send") {
    withPage((ts, doc) =>
      for {
        resp <- ts.get(doc.stream)
        sent <- resp.body
          .through(org.http4s.ServerSentEvent.decoder[IO])
          .zipWithIndex
          .evalTap((_, i) => IO.whenA(i == 0)(ts.haDown))
          .map(_._1)
          .takeThrough(!isLiveness(_))
          .compile
          .toList
        at <- newest(ts, doc)
        had <- openingAt(ts, doc, at)
        lost <- openingAt(ts, doc, documentSend(doc))
      } yield {
        assert(isCursor(sent.last), clue = sent)
        assertEquals((had, lost), (Map.empty, down))
      }
    )
  }

  test("a page whose session is forgotten is told everything") {
    withPage((ts, doc) =>
      for {
        _ <- ts.forgetConnections
        opening <- openingAt(ts, doc, documentSend(doc))
      } yield assertEquals(
        opening,
        told(TestRenderer(dash).vars.committed(Map.empty).toList*) +
          (PageWire.HaDownSignal -> Json.False)
      )
    )
  }
}
