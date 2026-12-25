package fh.view.runtime

import cats.data.NonEmptyList
import fh.view.runtime.http.PageWire
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.{
  Opening,
  Painter,
  Reached,
  RepaintReason,
  PagePart
}

class OpeningSuite extends munit.FunSuite {

  private val serving = Renderer.Stamp("h", "s")
  private val other = Renderer.Stamp("h", "s")

  private def at(store: Long, own: Long) = Reached(store, own)

  // Painted at (3, 1), a choice since; last sent at (6, 2), then processed a
  // store 7 that sent nothing.
  private val session = PagePart
    .on("d")
    .copy(
      position = 7,
      own = 2,
      sent = at(6, 2),
      painter = Painter.By(serving, at(3, 1))
    )
  private val cursor = PageWire.Cursor("h", "s", List(at(6, 2)))

  private case class Row(
      serving: Renderer.Stamp = serving,
      cursor: Option[PageWire.Cursor] = Some(cursor),
      session: PagePart = session,
      marked: Option[Long] = None,
      head: Long = 7
  ) {
    def opening: Opening =
      Opening
        .ofPage(
          serving.reloadHash,
          cursor,
          NonEmptyList.one(Opening.Found(session, serving, marked)),
          head
        )
        .head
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
      Row(cursor = Some(cursor.copy(sends = List(at(4, 2))))),
      Opening.Resume(Some(at(4, 2)))
    ),
    (
      "an echo behind in its own numbers alone lost the choice",
      Row(cursor = Some(cursor.copy(sends = List(at(6, 1))))),
      Opening.Resume(Some(at(6, 1)))
    ),
    (
      "an echo of the painting lost every later send",
      Row(cursor = Some(cursor.copy(sends = List(at(3, 1))))),
      Opening.Resume(Some(at(3, 1)))
    ),
    (
      "a moved style alone still resumes",
      Row(cursor = Some(cursor.copy(patchHash = "s2"))),
      Opening.Resume(None)
    ),
    (
      "a moved head reloads",
      Row(cursor = Some(cursor.copy(reloadHash = "h2"))),
      Opening.Reload
    ),
    ("no cursor", Row(cursor = None), Opening.Repaint(NoCursor)),
    (
      "an echo before the painting",
      Row(cursor = Some(cursor.copy(sends = List(at(2, 1))))),
      Opening.Repaint(UnknownSend)
    ),
    (
      "an echo before the painting's own number: the repaint was lost",
      Row(cursor = Some(cursor.copy(sends = List(at(3, 0))))),
      Opening.Repaint(UnknownSend)
    ),
    (
      "an echo of a send never made",
      Row(cursor = Some(cursor.copy(sends = List(at(7, 2))))),
      Opening.Repaint(UnknownSend)
    ),
    (
      "an echo of an own number never sent",
      Row(cursor = Some(cursor.copy(sends = List(at(6, 3))))),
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
      Opening.Resume(Some(at(6, 2)))
    ),
    (
      "a forgotten session's own number meets no marker",
      Row(
        session = forgotten,
        cursor = Some(cursor.copy(sends = List(at(6, 40)))),
        marked = Some(5)
      ),
      Opening.Resume(Some(at(6, 40)))
    ),
    (
      "a forgotten session's echo of the marker itself resumes",
      Row(session = forgotten, marked = Some(6)),
      Opening.Resume(Some(at(6, 2)))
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
      "a page painted by another renderer",
      Row(session = session.copy(painter = Painter.By(other, at(3, 1)))),
      Opening.Repaint(HeldElsewhere)
    )
  )

  table.foreach((name, row, expected) =>
    test(name)(assertEquals(row.opening, expected))
  )

  /** A page of two parts, echoing `outer` and `inner`. */
  private def two(
      outer: Reached,
      inner: Option[Reached],
      reloadHash: String = "h"
  ): List[Opening] =
    Opening
      .ofPage(
        reloadHash,
        Some(PageWire.Cursor("h", "s", outer :: inner.toList)),
        NonEmptyList.of(
          Opening.Found(session, serving, None),
          Opening.Found(session.copy(slug = "e", place = 1), serving, None)
        ),
        newest = 7
      )
      .toList

  private val newest = at(6, 2)
  private val beforePainting = at(2, 1)

  test("each part of a page resumes from its own numbers") {
    assertEquals(
      two(newest, Some(at(4, 2))),
      List(Opening.Resume(None), Opening.Resume(Some(at(4, 2))))
    )
  }

  test("an inner part that cannot resume leaves the outer one alone") {
    assertEquals(
      two(newest, Some(beforePainting)),
      List(Opening.Resume(None), Opening.Repaint(UnknownSend))
    )
    assertEquals(
      two(newest, None),
      List(Opening.Resume(None), Opening.Repaint(NoCursor))
    )
  }

  test("an outer part that cannot resume takes the inner one with it") {
    assertEquals(
      two(beforePainting, Some(newest)),
      List(Opening.Repaint(UnknownSend), Opening.Repaint(InRepainted))
    )
  }

  test("a moved head reloads the page whole") {
    assertEquals(
      two(newest, Some(newest), reloadHash = "h2"),
      List(Opening.Reload, Opening.Reload)
    )
  }
}
