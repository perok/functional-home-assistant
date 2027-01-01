package fh.view.runtime

import io.circe.Decoder
import io.circe.parser.decode
import io.circe.syntax.*

/** Where `/edit` lets a card go, and what is left of the text round it
  * (`moves.ts`): `‸` is where the card starts, before and after.
  */
class MovesSuite extends munit.FunSuite {

  private case class Moves(
      up: Option[String],
      down: Option[String],
      why: Option[String]
  ) derives Decoder

  private def moves(texts: String*): List[Moves] = {
    val module = os.pwd / "modules" / "fh-dashboard-view"
    val out = os
      .proc("node", module / "src" / "test" / "js" / "editor" / "moves.mjs")
      .call(stdin = texts.asJson.noSpaces, stderr = os.Pipe)
      .out
      .text()
    decode[List[Moves]](out).fold(throw _, identity)
  }

  private def check(text: String)(
      up: Option[String] = None,
      down: Option[String] = None
  )(using munit.Location): Unit = {
    val moved = moves(text).head
    assertEquals(moved.why, None)
    up.foreach(t => assertEquals(moved.up, Some(t)))
    down.foreach(t => assertEquals(moved.down, Some(t)))
  }

  test("a card changes places with the next, each with its own comments") {
    val apart =
      """card = c.column(new {
        |  // Free, of no card.
        |
        |  // About a.
        |  ‸c.title("a") // and more
        |
        |  // About b.
        |  // Two lines.
        |  c.row(new {
        |    c.title("b")
        |  })
        |  c.title("c")
        |})
        |""".stripMargin
    val moved =
      """card = c.column(new {
        |  // Free, of no card.
        |
        |  // About b.
        |  // Two lines.
        |  c.row(new {
        |    c.title("b")
        |  })
        |
        |  // About a.
        |  ‸c.title("a") // and more
        |  c.title("c")
        |})
        |""".stripMargin
    check(apart)(down = Some(moved))
    check(moved)(up = Some(apart))
  }

  test("cards on one line stay on it") {
    check("a = new { ‸b(); d() }")(down = Some("a = new { d(); ‸b() }"))
    check("a = new {\n  ‸b() // of b\n  d(); e()\n}")(
      down = Some("a = new {\n  d() // of b\n  ‸b(); e()\n}")
    )
    check("a = new { for (x in y) { z(x) } ‸b() }")(
      up = Some("a = new { ‸b(); for (x in y) { z(x) } }")
    )
  }

  test("a loop, a condition and a spread are passed whole, a setting is not") {
    check(
      """a = new {
        |  ‸b()
        |  local n = 1
        |  for (x in y) {
        |    z(x)
        |  }
        |  when (n) { p() } else { q() }
        |  ...r
        |}""".stripMargin
    )(down =
      Some(
        """a = new {
          |  for (x in y) {
          |    z(x)
          |  }
          |  local n = 1
          |  ‸b()
          |  when (n) { p() } else { q() }
          |  ...r
          |}""".stripMargin
      )
    )
    check("a = new {\n  when (n) {\n    b()\n    ‸d()\n  }\n  e()\n}")(
      up = Some("a = new {\n  when (n) {\n    ‸d()\n    b()\n  }\n  e()\n}")
    )
  }

  test("the ends of a list are as far as a card goes") {
    assertEquals(
      moves("a = new { ‸b(); d() }", "a = new { b(); ‸d() }")
        .map(m => (m.up.isDefined, m.down.isDefined, m.why)),
      List((false, true, None), (true, false, None))
    )
  }

  test("where moving it would not be of that card alone, it says so") {
    val loop = "a loop"
    val function = "the function rooms"
    List(
      "a = new { for (x in y) { ‸b(x); d(x) } }" -> loop,
      "a = new { for (x in y) { c.row(new { ‸b(x); d(x) }) } }" -> loop,
      "function rooms(x) = c.row(new { ‸b(x); d(x) })" -> function,
      "a { function rooms(x) = c.row(new { ‸b(x); d(x) }) }" -> function,
      "a = q.render((x) -> c.row(new { ‸b(x); d(x) }))" -> "a function",
      "a = ‸b()" -> "no item of a list",
      "a = new { b = 1; ‸d() }" -> "only one",
      "a = new { ‸b(); d(; }" -> "not finished"
    ).foreach { (text, why) =>
      val moved = moves(text).head
      assertEquals((moved.up, moved.down), (None, None), clue = text)
      assert(moved.why.exists(_.contains(why)), clue = (text, moved.why))
    }
  }
}
