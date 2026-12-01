package fh.view.runtime

import fh.view.model.Ix

import scala.concurrent.duration.*
import scala.util.chaining.*

class OpeningSuite extends munit.FunSuite {

  private val serving = Renderer.Stamp("h", "s")
  private val other = Renderer.Stamp("h", "s")
  // Reaches a cursor at 4 or later.
  private val log = FragmentLog("L", Some(serving)).seeded(4)
  private val cursor = Server.Cursor("h", "s", "L", 7, 3)
  private val session =
    SessionState.initial.copy(told = Told(6, 3), painter = Painter.By(serving))

  private def resume(from: Long) = Opening.Resume(from, session.holds)

  // Batch 2's holds differ from the session's, so a resume over the wrong
  // map fails the row.
  private val keptHolds = Map(Ix(1) -> Held())
  private val keptSession = Kept
    .after(
      session.copy(told = Told(6, 2), holds = keptHolds),
      session,
      now = 0.seconds,
      window = 1.minute
    )
    .pipe(k => session.copy(kept = k))

  private case class Row(
      serving: Option[Renderer.Stamp] = Some(serving),
      cursor: Option[Server.Cursor] = Some(cursor),
      reconnect: Boolean = true,
      log: FragmentLog = log,
      storeVersion: Long = 10,
      session: SessionState = session
  ) {
    def opening: Opening =
      Opening.of(serving, cursor, reconnect, log, storeVersion, session)
  }

  import RepaintReason.*

  private val table: List[(String, Row, Opening)] = List(
    ("a reconnect resumes from its version", Row(), resume(7)),
    (
      "a document resumes after its version",
      Row(reconnect = false),
      resume(8)
    ),
    (
      "a moved style alone still resumes",
      Row(cursor = Some(cursor.copy(styleHash = "s2"))),
      resume(7)
    ),
    (
      "a session not yet painted resumes",
      Row(session = session.copy(painter = Painter.Unpainted)),
      resume(7)
    ),
    ("a failed slug reloads", Row(serving = None), Opening.Reload),
    (
      "a moved head reloads",
      Row(cursor = Some(cursor.copy(headHash = "h2"))),
      Opening.Reload
    ),
    ("no cursor", Row(cursor = None), Opening.Repaint(NoCursor)),
    (
      "another log's cursor",
      Row(cursor = Some(cursor.copy(logId = "M"))),
      Opening.Repaint(OtherLog)
    ),
    (
      "a log the serving renderer does not number",
      Row(log = log.copy(stamp = Some(other))),
      Opening.Repaint(OtherLog)
    ),
    (
      "a cursor ahead of the store",
      Row(storeVersion = 6),
      Opening.Repaint(AheadOfStore)
    ),
    (
      "a cursor before a gap nobody watched",
      Row(
        cursor = Some(cursor.copy(version = 2)),
        session = session.copy(told = Told(2, 3))
      ),
      Opening.Repaint(BeforeGap)
    ),
    (
      "a cursor a batch behind told, not kept",
      Row(cursor = Some(cursor.copy(batch = 2))),
      Opening.Repaint(BehindTold)
    ),
    (
      "a cursor a batch behind told, kept, resumes over that batch's holds",
      Row(
        cursor = Some(cursor.copy(batch = 2)),
        session = keptSession
      ),
      Opening.Resume(7, keptHolds)
    ),
    (
      "a kept batch painted by another renderer",
      Row(
        cursor = Some(cursor.copy(batch = 2)),
        session = keptSession.copy(painter = Painter.By(other))
      ),
      Opening.Repaint(HeldElsewhere)
    ),
    (
      "a version behind told alone resumes: a lost keepalive held nothing",
      Row(cursor = Some(cursor.copy(version = 5))),
      resume(5)
    ),
    (
      "holds painted by another renderer",
      Row(session = session.copy(painter = Painter.By(other))),
      Opening.Repaint(HeldElsewhere)
    )
  )

  table.foreach((name, row, expected) =>
    test(name)(assertEquals(row.opening, expected))
  )
}
