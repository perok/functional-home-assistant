package fh.view.runtime

import fh.view.runtime.decide.{SourceKey, SourceLog}

class SourceLogSuite extends munit.FunSuite {

  private val a = SourceKey.Pick(0)
  private val b = SourceKey.Gate(0)
  private val c = SourceKey.Entity("light.c")

  test("two writes at one number keep both") {
    // The step logs a frame's picks and its gates; neither may hide the other.
    val log = SourceLog.empty.written(List(a), 5L).written(List(b), 5L)
    assertEquals(log.since(5L).toSet, Set(a, b))
    assertEquals(log.since(6L).toList, Nil)
  }

  test("a key written again moves to its newer number") {
    val log = SourceLog.empty
      .written(List(a, c), 5L)
      .written(List(a), 7L)
    assertEquals(log.since(6L).toList, List(a))
    assertEquals(log.since(5L).toList, List(c, a))
    assertEquals(log.latest, 7L)
  }
}
