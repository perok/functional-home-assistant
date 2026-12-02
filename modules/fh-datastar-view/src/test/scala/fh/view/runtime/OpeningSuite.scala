package fh.view.runtime

import fh.view.model.Ix

import scala.collection.immutable.BitSet

class OpeningSuite extends munit.FunSuite {

  private val serving = Renderer.Stamp("h", "s")
  private val other = Renderer.Stamp("h", "s")
  // Reaches a position at 3 or later.
  private val log = FragmentLog(Some(serving)).seeded(4)

  // Painted by send 3, then touched by sends 4 and 6.
  private val holds = Map(
    Ix(1) -> Held(),
    Ix(2) -> Held(sent = 4),
    Ix(3) -> Held(sent = 6)
  )
  private val session = SessionState.initial.copy(
    holds = holds,
    position = 7,
    sent = 6,
    painter = Painter.By(serving, 3)
  )
  private val cursor = Server.Cursor("h", "s", 6)

  private case class Row(
      serving: Option[Renderer.Stamp] = Some(serving),
      cursor: Option[Server.Cursor] = Some(cursor),
      log: FragmentLog = log,
      session: SessionState = session
  ) {
    def opening: Opening = Opening.of(serving, cursor, log, session)
  }

  import RepaintReason.*

  private val table: List[(String, Row, Opening)] = List(
    (
      "an echo of the newest send resumes over holds",
      Row(),
      Opening.Resume(holds, BitSet.empty)
    ),
    (
      "an echo behind forgets what came after it",
      Row(cursor = Some(cursor.copy(send = 4))),
      Opening.Resume(holds - Ix(3), BitSet(3))
    ),
    (
      "an echo of the painting forgets every later send",
      Row(cursor = Some(cursor.copy(send = 3))),
      Opening.Resume(Map(Ix(1) -> Held()), BitSet(2, 3))
    ),
    (
      "an echo between two sends forgets only the later",
      Row(cursor = Some(cursor.copy(send = 5))),
      Opening.Resume(holds - Ix(3), BitSet(3))
    ),
    (
      "a moved style alone still resumes",
      Row(cursor = Some(cursor.copy(styleHash = "s2"))),
      Opening.Resume(holds, BitSet.empty)
    ),
    ("a failed slug reloads", Row(serving = None), Opening.Reload),
    (
      "a moved head reloads",
      Row(cursor = Some(cursor.copy(headHash = "h2"))),
      Opening.Reload
    ),
    ("no cursor", Row(cursor = None), Opening.Repaint(NoCursor)),
    (
      "an echo before the painting",
      Row(cursor = Some(cursor.copy(send = 2))),
      Opening.Repaint(UnknownSend)
    ),
    (
      "an echo of a send never made",
      Row(cursor = Some(cursor.copy(send = 7))),
      Opening.Repaint(UnknownSend)
    ),
    (
      "a session not yet painted: a restart's or a reap's",
      Row(session = session.copy(painter = Painter.Unpainted)),
      Opening.Repaint(Unpainted)
    ),
    (
      "a session told to reload",
      Row(session = session.copy(painter = Painter.Reloading(serving))),
      Opening.Repaint(Unpainted)
    ),
    (
      "a log the serving renderer does not number",
      Row(log = log.copy(stamp = Some(other))),
      Opening.Repaint(OtherLog)
    ),
    (
      "a position before a gap nobody watched",
      Row(session = session.copy(position = 2)),
      Opening.Repaint(BeforeGap)
    ),
    (
      "holds painted by another renderer",
      Row(session = session.copy(painter = Painter.By(other, 3))),
      Opening.Repaint(HeldElsewhere)
    )
  )

  table.foreach((name, row, expected) =>
    test(name)(assertEquals(row.opening, expected))
  )
}
