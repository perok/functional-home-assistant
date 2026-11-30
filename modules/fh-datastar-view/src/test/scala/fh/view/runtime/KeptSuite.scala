package fh.view.runtime

import fh.view.model.Ix

import scala.concurrent.duration.*

class KeptSuite extends munit.FunSuite {

  private val window = 1.minute

  private def holdsAt(batch: Long): Map[Ix, Held] =
    Map(Ix(batch.toInt) -> Held())

  /** Each batch `1..n` replaces the one before it, all at `now`. */
  private def batches(
      n: Int,
      now: FiniteDuration = 0.seconds,
      from: SessionState = SessionState.initial.copy(
        told = Told(0, 0),
        holds = holdsAt(0)
      )
  ): SessionState =
    (1 to n).foldLeft(from) { (was, b) =>
      val next =
        was.copy(told = Told(b.toLong, b.toLong), holds = holdsAt(b.toLong))
      next.copy(kept = Kept.after(was, next, now, window))
    }

  test("a replaced batch is kept with the holds it left") {
    val s = batches(2)
    assertEquals(s.kept.holdsOf(0), Some(holdsAt(0)))
    assertEquals(s.kept.holdsOf(1), Some(holdsAt(1)))
  }

  test("the batch told last is not kept: it is the session's holds") {
    assertEquals(batches(2).kept.holdsOf(2), None)
  }

  test("nothing told, nothing kept: no cursor can echo -1") {
    val s = batches(1, from = SessionState.initial)
    assertEquals(s.kept.holdsOf(-1), None)
    assertEquals(s.kept.entries.size, 0)
  }

  test("a step that keeps the batch keeps the same instance") {
    val s = batches(3)
    val again = s.copy(position = s.position + 1)
    assert(Kept.after(s, again, 0.seconds, window) eq s.kept)
  }

  test("at most Cap entries, the oldest dropped first") {
    val s = batches(Kept.Cap + 44)
    assertEquals(s.kept.entries.size, Kept.Cap)
    // Batches 0 .. Cap + 43 are replaced; the first 44 are over the cap.
    assertEquals(s.kept.holdsOf(43), None)
    assert(s.kept.holdsOf(44).isDefined)
    assert(s.kept.holdsOf((Kept.Cap + 43).toLong).isDefined)
  }

  test("an entry goes once it was replaced longer ago than the window") {
    val s = batches(2, now = 0.seconds)
    val later = (window + 1.second)
    val again = s.copy(told = Told(3, 3), holds = holdsAt(3))
    val kept = Kept.after(s, again, later, window)
    // 0 and 1 were replaced at 0; 2 is replaced just now.
    assertEquals(kept.entries.map(_.batch), Vector(2L))
  }

  test("an entry exactly one window old is still kept") {
    val s = batches(1, now = 0.seconds)
    val again = s.copy(told = Told(2, 2), holds = holdsAt(2))
    assertEquals(
      Kept.after(s, again, window, window).entries.map(_.batch),
      Vector(0L, 1L)
    )
  }

  test("a window counts from the replacement, not from the batch") {
    // Batch 0 is told at some long-ago time but replaced only now.
    val s = batches(0)
    val again = s.copy(told = Told(1, 1), holds = holdsAt(1))
    assertEquals(
      Kept.after(s, again, 10.minutes, window).entries.map(_.batch),
      Vector(0L)
    )
  }

  test("a backlog's batches are never kept, nor any before them") {
    val b3 = batches(3)
    val voided = b3.copy(kept = Kept.voidedThrough(3))
    def step(was: SessionState, b: Long) =
      val next = was.copy(told = Told(b, b), holds = holdsAt(b))
      next.copy(kept = Kept.after(was, next, 0.seconds, window))
    val later = step(step(voided, 4), 5)
    assertEquals(later.kept.entries.map(_.batch), Vector(4L))
    assertEquals(later.kept.holdsOf(3), None)
  }

  test("holds of another renderer are dropped when the painter moves") {
    val s = batches(3)
    val swapped = s.copy(
      told = Told(4, 4),
      painter = Painter.By(Renderer.Stamp("h", "s"))
    )
    assertEquals(
      Kept.after(s, swapped, 0.seconds, window).entries,
      Vector.empty
    )
  }
}
