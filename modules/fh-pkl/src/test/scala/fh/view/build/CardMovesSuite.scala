package fh.view.build

import fh.view.build.CardPlaces.Item
import org.pkl.parser.GenericParser
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*

/** Where `/edit` lets a card go, and what is left of the text round it: `‸` is
  * where the card starts, before and after.
  */
class CardMovesSuite extends munit.FunSuite {

  private case class Moved(
      up: Option[String],
      down: Option[String],
      why: Option[String]
  )

  private def moves(marked: String): Moved = {
    val before = marked.takeWhile(_ != '‸')
    val lines = before.split("\n", -1).nn
    val text = marked.replace("‸", "").nn
    val item = Item("a.pkl", lines.length, lines.last.length + 1)
    def done(edit: CardMoves.Edit): String = {
      val moved = text.patch(edit.from, edit.insert, edit.to - edit.from)
      val at =
        moved.linesWithSeparators.take(edit.item.line - 1).mkString.length +
          edit.item.column - 1
      assertEquals(CardMoves.of(moved, edit.item).why, None, clue = moved)
      moved.patch(at, "‸", 0)
    }
    val found = CardMoves.of(text, item)
    Moved(found.up.map(done), found.down.map(done), found.why)
  }

  private def check(text: String)(
      up: Option[String] = None,
      down: Option[String] = None
  )(using munit.Location): Unit = {
    val moved = moves(text)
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

  // Pkl's parser has that comment in the expression before it.
  test("a comment after a `!!` is still of the card under it") {
    check("a = new {\n  ‸b!! // of b\n  // About d.\n  d()\n}")(
      down = Some("a = new {\n  // About d.\n  d()\n  ‸b!! // of b\n}")
    )
    check("a = new {\n  d()\n  local n = b!!\n  // About e.\n  ‸e()\n}")(
      up = Some("a = new {\n  // About e.\n  ‸e()\n  local n = b!!\n  d()\n}")
    )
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

  test("moving back gives the text there was, in all of the library") {
    val lib =
      os.pwd / "modules" / "fh-dashboard-view" / "src" / "main" / "resources" / "dashboards" / "lib" / "components"
    def itemsOf(file: String, node: Node): List[Item] =
      Option
        .when(node.`type` == NodeType.OBJECT_ELEMENT)(
          Item(file, node.span.lineBegin, node.span.colBegin)
        )
        .toList ++ node.children.asScala.flatMap(itemsOf(file, _))
    def made(text: String, edit: CardMoves.Edit): String =
      text.patch(edit.from, edit.insert, edit.to - edit.from)
    val back = for {
      file <- os.walk(lib).filter(_.ext == "pkl").toList
      text = os.read(file)
      item <- itemsOf(file.last, GenericParser().parseModule(text))
      down <- CardMoves.of(text, item).down
      moved = made(text, down)
    } yield {
      val up = CardMoves.of(moved, down.item).up
      assertEquals(up.map(made(moved, _)), Some(text), clue = item)
    }
    assert(back.sizeIs > 50, clue = back.size)
  }

  test("the ends of a list are as far as a card goes") {
    assertEquals(
      List("a = new { ‸b(); d() }", "a = new { b(); ‸d() }")
        .map(moves)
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
      val moved = moves(text)
      assertEquals((moved.up, moved.down), (None, None), clue = text)
      assert(moved.why.exists(_.contains(why)), clue = (text, moved.why))
    }
  }
}
