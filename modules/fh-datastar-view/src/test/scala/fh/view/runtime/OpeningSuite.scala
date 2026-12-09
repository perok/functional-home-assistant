package fh.view.runtime

class OpeningSuite extends munit.FunSuite {

  private val serving = Renderer.Stamp("h", "s")
  private val other = Renderer.Stamp("h", "s")

  // Painted at 3, last sent at 6, then processed a 7 that sent nothing.
  private val session = SessionState.initial.copy(
    position = 7,
    sent = 6,
    painter = Painter.By(serving, 3)
  )
  private val cursor = Server.Cursor("h", "s", 6)

  private case class Row(
      serving: Option[Renderer.Stamp] = Some(serving),
      cursor: Option[Server.Cursor] = Some(cursor),
      session: SessionState = session,
      marked: Option[Long] = None,
      head: Long = 7
  ) {
    def opening: Opening = Opening.of(serving, cursor, session, marked, head)
  }

  private val forgotten = session.copy(painter = Painter.Unpainted)

  import RepaintReason.*

  private val table: List[(String, Row, Opening)] = List(
    (
      "an echo of the newest send lost nothing",
      Row(),
      Opening.Resume(None)
    ),
    (
      "an echo behind lost what came after it",
      Row(cursor = Some(cursor.copy(send = 4))),
      Opening.Resume(Some(4))
    ),
    (
      "an echo of the painting lost every later send",
      Row(cursor = Some(cursor.copy(send = 3))),
      Opening.Resume(Some(3))
    ),
    (
      "a moved style alone still resumes",
      Row(cursor = Some(cursor.copy(styleHash = "s2"))),
      Opening.Resume(None)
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
      "a forgotten session resumes from the shared log, past the marker",
      Row(session = forgotten, marked = Some(5)),
      Opening.Resume(Some(6))
    ),
    (
      "a forgotten session's echo of the marker itself resumes",
      Row(session = forgotten, marked = Some(6)),
      Opening.Resume(Some(6))
    ),
    (
      "a forgotten session's page from before the marker repaints",
      Row(session = forgotten, marked = Some(7)),
      Opening.Repaint(Unpainted)
    ),
    (
      "a forgotten session's echo past the head repaints",
      Row(session = forgotten, marked = Some(5), head = 5),
      Opening.Repaint(Unpainted)
    ),
    (
      "a session told to reload",
      Row(
        session = session.copy(painter = Painter.Reloading(serving)),
        marked = Some(5)
      ),
      Opening.Repaint(Unpainted)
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
