package fh.view.build.edit

import fh.view.build.CardPlaces.Item
import org.pkl.parser.GenericParser
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*

/** What the editor lets be done to a card, and what is left of the text round
  * it: `‸` is where the card starts, before and after.
  */
class CardEditsSuite extends munit.FunSuite {

  private case class Moved(
      up: Option[String],
      down: Option[String],
      why: Option[String]
  )

  /** The text, and the item that starts at its `‸`. */
  private def marked(text: String): (String, Item) = {
    val lines = text.takeWhile(_ != '‸').split("\n", -1).nn
    (
      text.replace("‸", "").nn,
      Item("a.pkl", lines.length, lines.last.length + 1)
    )
  }

  private def made(text: String, edit: CardEdits.Edit): String =
    edit.changes.foldRight(text)((c, t) =>
      t.patch(c.from, c.insert, c.to - c.from)
    )

  private def moves(before: String): Moved = {
    val (text, item) = marked(before)
    def done(edit: CardEdits.Edit): String = {
      val moved = made(text, edit)
      val now = edit.item.get
      val at = moved.linesWithSeparators.take(now.line - 1).mkString.length +
        now.column - 1
      assertEquals(CardEdits.of(moved, now).why, None, clue = moved)
      moved.patch(at, "‸", 0)
    }
    val found = CardEdits.of(text, item)
    Moved(found.up.map(done), found.down.map(done), found.why)
  }

  private def removed(before: String): String = {
    val (text, item) = marked(before)
    val after = made(text, CardEdits.of(text, item).remove.get)
    val _ = GenericParser().parseModule(after)
    after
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

  private def itemsOf(node: Node): List[Item] =
    Option
      .when(node.`type` == NodeType.OBJECT_ELEMENT)(
        Item("a.pkl", node.span.lineBegin, node.span.colBegin)
      )
      .toList ++ node.children.asScala.flatMap(itemsOf)

  private def itemsOf(text: String): List[Item] =
    itemsOf(GenericParser().parseModule(text))

  private val library: List[String] =
    os.walk(
      os.pwd / "modules" / "fh-dashboard-view" / "src" / "main" / "resources" / "dashboards" / "lib" / "components"
    ).filter(_.ext == "pkl")
      .map(os.read(_))
      .toList

  test("moving back gives the text there was, in all of the library") {
    val back = for {
      text <- library
      item <- itemsOf(text)
      down <- CardEdits.of(text, item).down
      moved = made(text, down)
    } yield {
      val up = CardEdits.of(moved, down.item.get).up
      assertEquals(up.map(made(moved, _)), Some(text), clue = item)
    }
    assert(back.sizeIs > 50, clue = back.size)
  }

  test("a card is removed with its comments, and the others stand as before") {
    val gone = for {
      text <- library
      items = itemsOf(text)
      item <- items
      edit <- CardEdits.of(text, item).remove
    } yield {
      val after = made(text, edit)
      val left = itemsOf(after).size
      assert(left < items.size, clue = (item, after))
      assert(edit.changes.forall(_.insert.isEmpty), clue = edit)
    }
    assert(gone.sizeIs > 50, clue = gone.size)

    assertEquals(
      removed("""card = c.column(new {
        |  // Of no card.
        |
        |  // About a.
        |  ‸c.title("a") // and more
        |
        |  c.title("b")
        |})""".stripMargin),
      """card = c.column(new {
        |  // Of no card.
        |
        |  c.title("b")
        |})""".stripMargin
    )
    assertEquals(
      removed("a = new {\n  ‸b();\n\n  d()\n}"),
      "a = new {\n  d()\n}"
    )
    assertEquals(
      removed("a = new {\n  b()\n  ‸d(new {\n    e()\n  })\n}"),
      "a = new {\n  b()\n}"
    )
  }

  test("what shares a line with a card stays on it") {
    List(
      "a = new { ‸b(); d(); e() }" -> "a = new { d(); e() }",
      "a = new { b(); ‸d(); e() }" -> "a = new { b(); e() }",
      "a = new { b(); d(); ‸e() }" -> "a = new { b(); d() }",
      "a = new { ‸b() }" -> "a = new { }",
      "a = new { for (x in y) { z(x) } ‸b() }" ->
        "a = new { for (x in y) { z(x) } }",
      "a = new {\n  // of both\n  ‸b(); d() // too\n}" ->
        "a = new {\n  // of both\n  d() // too\n}",
      "a = new {\n  b(); ‸d() // of both\n}" ->
        "a = new {\n  b(); // of both\n}"
    ).foreach((before, after) => assertEquals(removed(before), after))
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
      val (plain, item) = marked(text)
      val moved = CardEdits.of(plain, item)
      assertEquals((moved.up, moved.down), (None, None), clue = text)
      assertEquals(moved.remove.isDefined, why == "only one", clue = text)
      assert(moved.why.exists(_.contains(why)), clue = (text, moved.why))
    }
  }

  /** `‸` the card, `†` the one it is put by. */
  private def movedTo(
      before: String,
      where: CardEdits.Where
  ): Either[String, String] = {
    val (text, item) = marked(before.replace("†", "").nn)
    val (_, to) = marked(before.replace("‸", "").nn.replace("†", "‸").nn)
    CardEdits.move(text, item, to, where).map { edit =>
      val after = made(text, edit)
      val now = edit.item.get
      assert(itemsOf(after).contains(now), clue = (now, after))
      assertEquals(itemsOf(after).size, itemsOf(text).size, clue = after)
      val at = after.linesWithSeparators.take(now.line - 1).mkString.length +
        now.column - 1
      after.patch(at, "‸", 0)
    }
  }

  test("a card goes after one in another list, with its comments") {
    assertEquals(
      movedTo(
        """card = c.column(new {
          |  // About a.
          |  ‸c.row(new {
          |    c.title("a")
          |  }) // and more
          |  c.row(new {
          |    c.row(new {
          |      †c.title("b"); // b's
          |      c.title("c")
          |    })
          |  })
          |})
          |""".stripMargin,
        CardEdits.Where.After
      ),
      Right("""card = c.column(new {
        |  c.row(new {
        |    c.row(new {
        |      c.title("b"); // b's
        |      // About a.
        |      ‸c.row(new {
        |        c.title("a")
        |      }) // and more
        |      c.title("c")
        |    })
        |  })
        |})
        |""".stripMargin)
    )
    List(
      "a = new { ‸b(); d(new { †e(); f() }) }" ->
        "a = new { d(new { e(); ‸b(); f() }) }",
      "a = new { †b(); d(new { e(); ‸f() }) }" ->
        "a = new { b(); ‸f(); d(new { e() }) }",
      "a = new {\n  †b(); d()\n  ‸e() // of e\n}" ->
        "a = new {\n  b(); ‸e() // of e\n; d()\n}"
    ).foreach((before, after) =>
      assertEquals(movedTo(before, CardEdits.Where.After), Right(after))
    )
  }

  test("a card goes last inside one that holds cards") {
    List(
      "a = new {\n  ‸b()\n  †c.row(new {})\n}" ->
        "a = new {\n  c.row(new {\n    ‸b()\n  })\n}",
      "a = new {\n  ‸b()\n  †c.row(new {\n    // none yet\n  }).wide()\n}" ->
        "a = new {\n  c.row(new {\n    // none yet\n    ‸b()\n  }).wide()\n}",
      "a = new {\n  ‸b()\n  †(c.row) {\n    gap = 1\n    children {\n      d()\n    }\n  }\n}" ->
        "a = new {\n  (c.row) {\n    gap = 1\n    children {\n      d()\n      ‸b()\n    }\n  }\n}",
      "a = new { ‸b(); †((c.f(x, new Listing { d() })) { y = 1 }) }" ->
        "a = new { ((c.f(x, new Listing { d(); ‸b() })) { y = 1 }) }",
      // Out of the row it is in, to the end of the one round that.
      "a = new { †r(new { r(new { ‸b(); d() }) }) }" ->
        "a = new { r(new { r(new { d() }); ‸b() }) }"
    ).foreach((before, after) =>
      assertEquals(movedTo(before, CardEdits.Where.Inside), Right(after))
    )
  }

  test("a card is not put where it cannot go, and why is said") {
    import CardEdits.Where.*
    List(
      ("a = new { ‸b(new { †d() }) }", After, "itself"),
      ("a = new { ‸b(); †d(1) }", Inside, "no cards"),
      ("a = new { ‸b(); †d(x).options(new { 1 }) }", Inside, "no cards"),
      ("a = new { ‸b(); †d(new { x = 1 }) }", Inside, "no cards"),
      ("a = new { †r(new { d(); ‸b() }) }", Inside, "already"),
      ("a = new { ‸b(); for (x in y) { †d() } }", After, "in a loop"),
      ("a = new { †b(); for (x in y) { ‸d() } }", After, "in a loop")
    ).foreach((text, where, why) =>
      assert(
        movedTo(text, where).left.exists(_.contains(why)),
        clue = (text, movedTo(text, where))
      )
    )
  }

  test("every card of the library's can go anywhere another can stand") {
    import CardEdits.Where.*
    val gone = for {
      text <- library
      items = itemsOf(text)
      (card, i) <- items.zipWithIndex
      // A fifth of the pairs, each card and each place among them.
      (to, j) <- items.zipWithIndex
      if (i + j) % 5 == 0
      where <- List(After, Inside)
      edit <- CardEdits.move(text, card, to, where).toOption
    } yield {
      val after = made(text, edit)
      assertEquals(itemsOf(after).size, items.size, clue = (card, to, after))
      assert(itemsOf(after).contains(edit.item.get), clue = (card, to, after))
    }
    assert(gone.sizeIs > 100, clue = gone.size)
  }

  /** `†` the card it is put by. */
  private def added(
      before: String,
      card: NewCard,
      where: CardEdits.Where = CardEdits.Where.After,
      ownComponents: Boolean = false,
      file: String = "a.pkl"
  ): String = {
    val (text, to) = marked(before.replace("†", "‸").nn)
    val edit = CardEdits
      .add(text, to.copy(file = file), where, card, ownComponents)
      .fold(fail(_), identity)
    val after = made(text, edit)
    assert(
      edit.item.map(_.copy(file = "a.pkl")).forall(itemsOf(after).contains),
      clue = (edit.item, after)
    )
    assertEquals(edit.item.isEmpty, card.several)
    after
  }

  private val Library = "@fh-dashboard/components.pkl"

  import NewCard.Arg

  private def toggle(key: String) =
    Arg.Call(Library, "tap.toggle", List(Arg.Entity(key)))

  test("a new card is written with the names the file has") {
    assertEquals(
      added(
        """amends "@fh-dashboard/entry.pkl"
          |import "components.pkl" as mine
          |import "@fh-home/dump.pkl"
          |card = mine.row(new {
          |  †mine.title("a")
          |})
          |""".stripMargin,
        NewCard(
          Library,
          "button",
          List(Arg.Text("Say \"hi\" \\(x)"), toggle("light_kitchen")),
          several = false
        )
      ),
      """amends "@fh-dashboard/entry.pkl"
        |import "components.pkl" as mine
        |import "@fh-home/dump.pkl"
        |card = mine.row(new {
        |  mine.title("a")
        |  mine.button("Say \"hi\" \\(x)", mine.tap.toggle(dump.entities.light_kitchen))
        |})
        |""".stripMargin
    )
  }

  test("a new card brings the imports the file does not have") {
    val gauge = NewCard(
      Library,
      "gauge",
      List(Arg.Entity("sensor_co2"), Arg.Number(400), Arg.Number(1.5)),
      several = false
    )
    assertEquals(
      added("import \"x.pkl\" // x\n\nc = 1\na = new { †b() }", gauge),
      """import "x.pkl" // x
        |import "@fh-dashboard/components.pkl" as c2
        |import "@fh-home/dump.pkl" as dump
        |
        |c = 1
        |a = new { b(); c2.gauge(dump.entities.sensor_co2, 400, 1.5) }""".stripMargin
    )
    assertEquals(
      added(
        "module m\n\na = new { †b() }",
        NewCard(Library, "row", List(Arg.Cards), several = false),
        ownComponents = true
      ),
      "module m\n\nimport \"components.pkl\" as c\n\na = new { b(); c.row(new {}) }"
    )
    assertEquals(
      added(
        "a = new { †b(new {}) }",
        NewCard(
          "floor-lights.pkl",
          "sections",
          List(Arg.Floor("1st")),
          several = true
        ),
        CardEdits.Where.Inside,
        file = "lib/a.pkl"
      ),
      """import "@fh-home/dump.pkl" as dump
        |import "../floor-lights.pkl" as floorLights
        |
        |a = new { b(new {
        |  ...floorLights.sections(dump.floors.`1st`)
        |}) }""".stripMargin
    )
    assertEquals(
      added(
        "function f() = 1\na = new { †b() }",
        NewCard("a.pkl", "f", Nil, several = false)
      ),
      "function f() = 1\na = new { b(); f() }"
    )
  }

  private def call(before: String): Option[CardCall] = {
    val (text, item) = marked(before)
    CardEdits.of(text, item).call
  }

  private def set(
      before: String,
      index: Int,
      arg: Arg,
      option: Option[Int] = None
  ): String = {
    val (text, item) = marked(before)
    val edit = CardEdits
      .set(text, item, option, index, arg, ownComponents = false)
      .toOption
      .get
    val after = made(text, edit)
    // Still the one picked.
    val now = CardEdits.of(after, edit.item.get).call.get
    val takes = option.fold(now.takes)(now.options(_).takes)
    assertEquals(takes(index).arg, Some(arg), clue = after)
    after
  }

  private def options(text: String, item: Item): List[String] =
    CardEdits.of(text, item).call.get.options.map(_.text)

  /** `name` called on the card as well. */
  private def called(before: String, name: String, takes: Arg*): String = {
    val (text, item) = marked(before)
    val edit = CardEdits
      .option(text, item, name, takes.toList, ownComponents = false)
      .toOption
      .get
    val after = made(text, edit)
    val now = CardEdits.of(after, edit.item.get).call.get.options
    assert(
      now.exists(o =>
        o.name.contains(name) && o.takes.map(_.arg) == takes.toList.map(Some(_))
      ),
      clue = after
    )
    assertEquals(now.size, options(text, item).size + 1, clue = after)
    after
  }

  /** Each of the card's options taken out, by itself. */
  private def without(before: String): List[String] = {
    val (text, item) = marked(before)
    val all = options(text, item)
    CardEdits.of(text, item).call.get.options.zipWithIndex.map { (o, i) =>
      val after = made(text, o.remove)
      assertEquals(
        options(after, o.remove.item.get),
        all.patch(i, Nil, 1),
        clue = after
      )
      after
    }
  }

  private val Imports = """import "@fh-dashboard/components.pkl" as c
                          |import "@fh-home/dump.pkl"
                          |import "../own.pkl"
                          |""".stripMargin

  test("what a form writes is what it reads back") {
    val args = List(
      Arg.Entity("light a"),
      Arg.Area("a"),
      Arg.Floor("1st"),
      Arg.Text("Say \"hi\" \\(x)\n\tå"),
      Arg.Number(BigDecimal("-1.5")),
      Arg.Switch(true),
      Arg.Switch(false),
      toggle("b"),
      Arg.Call(Library, "tap.navigate", List(Arg.Text("pkl-demo/x"))),
      Arg.Call(
        Library,
        "tap.confirmPopup",
        List(Arg.Text("Sure?"), toggle("b"))
      ),
      Arg.Call("own.pkl", "mine", Nil),
      Arg.Call("a.pkl", "mine", List(Arg.Number(1))),
      Arg.Cards
    )
    val card = NewCard(Library, "some.any", args, several = false)
    val (text, item) = marked(s"${Imports}a = new { ‸b() }")
    val edit = CardEdits
      .add(text, item, CardEdits.Where.After, card, ownComponents = false)
      .toOption
      .get
    val read = CardEdits.of(made(text, edit), edit.item.get).call.get
    assertEquals((read.from, read.name), (Library, "some.any"))
    assertEquals(read.takes.map(_.arg), args.map(Some(_)))
  }

  test("a call is found under what is made of it, and names its file") {
    def named(card: String) = call(s"${Imports}a = new { ‸$card }")
      .map(c => (c.from, c.name, c.takes.map(_.text)))
    assertEquals(
      named("""(c.row(1).columns(2).gap(3)) { x = f(4) }"""),
      Some((Library, "row", List("1")))
    )
    assertEquals(named("c.row(1)!!"), Some((Library, "row", List("1"))))
    assertEquals(named("mine(1, 2)"), Some(("a.pkl", "mine", List("1", "2"))))
    assertEquals(
      named("c.domain.climate.thermostat(1)"),
      Some((Library, "domain.climate.thermostat", List("1")))
    )
    // Above the workspace.
    assertEquals(named("own.f()"), None)
    // Of no module, or not of its own.
    assertEquals(named("some.f()"), None)
    assertEquals(named("(c.frame) { x = f(4) }"), None)
    assertEquals(named("card"), None)
  }

  test("what is called on a card is what is set in its braces") {
    val card = """((c.f(1).columns(6)) {
                 |  // of it
                 |  icon = "m"; end { c.g(2).hug() }
                 |  for (x in y) { z = x }
                 |} { a = 1 }).hug()""".stripMargin
    val read = call(s"${Imports}a = new { ‸$card }").get
    assertEquals(read.takes.map(_.text), List("1"))
    assertEquals(
      read.options.map(o => (o.text, o.name, o.takes.map(_.text))),
      List(
        (".columns(6)", Some("columns"), List("6")),
        ("icon = \"m\"", Some("icon"), List("\"m\"")),
        ("end { c.g(2).hug() }", Some("end"), List("{ c.g(2).hug() }")),
        ("for (x in y) { z = x }", None, Nil),
        ("a = 1", Some("a"), List("1")),
        (".hug()", Some("hug"), Nil)
      )
    )
    // Not the card's own.
    assertEquals(
      call(
        s"${Imports}a = new { ‸(c.f()) { local a = 1; b: Int = 2 } }"
      ).get.options
        .map(_.name),
      List(None, None)
    )
  }

  test("an option is changed where it is written") {
    val card = "‸(f(1).icon(\"m\")) { value = \"a\" }"
    assertEquals(
      set(s"a = new { $card }", 0, Arg.Text("n"), option = Some(0)),
      "a = new { (f(1).icon(\"n\")) { value = \"a\" } }"
    )
    assertEquals(
      set(s"a = new { $card }", 0, Arg.Text("b"), option = Some(1)),
      "a = new { (f(1).icon(\"m\")) { value = \"b\" } }"
    )
  }

  test("an option is added as a call, on a line of its own where others are") {
    assertEquals(
      called(s"${Imports}a = new { ‸f(1); b() }", "hug"),
      s"${Imports}a = new { f(1).hug(); b() }"
    )
    assertEquals(
      called(
        s"${Imports}a = new { ‸(f(1).b()) { x = 1 } }",
        "tapAction",
        toggle("k")
      ),
      s"${Imports}a = new { (f(1).b().tapAction(c.tap.toggle(dump.entities.k))) { x = 1 } }"
    )
    assertEquals(
      called(
        """a = new {
          |  // of it
          |  ‸f(1)
          |    .icon("m") // m
          |}""".stripMargin,
        "size",
        Arg.Text("small")
      ),
      """a = new {
        |  // of it
        |  f(1)
        |    .icon("m")
        |    .size("small") // m
        |}""".stripMargin
    )
    assertEquals(
      called("a = new { ‸f() }", "end", toggle("k")),
      """import "@fh-dashboard/components.pkl" as c
        |import "@fh-home/dump.pkl" as dump
        |
        |a = new { f().end(c.tap.toggle(dump.entities.k)) }""".stripMargin
    )
    val (text, item) = marked("a = new { ‸(c.tabs) { x = 1 } }")
    assert(
      CardEdits
        .option(text, item, "hug", Nil, ownComponents = false)
        .left
        .exists(_.contains("no function"))
    )
  }

  test("an option is taken out, and the braces with the last in them") {
    assertEquals(
      without("a = new { ‸(f(1).icon(\"m\").b()) { x = 1; y = 2 } }"),
      List(
        "a = new { (f(1).b()) { x = 1; y = 2 } }",
        "a = new { (f(1).icon(\"m\")) { x = 1; y = 2 } }",
        "a = new { (f(1).icon(\"m\").b()) { y = 2 } }",
        "a = new { (f(1).icon(\"m\").b()) { x = 1 } }"
      )
    )
    assertEquals(
      without("a = new { ‸(f(1)) { x = 1 }; b() }"),
      List("a = new { f(1); b() }")
    )
    assertEquals(
      without("a = new { ‸(f(1)) { x = 1 } { y = 1 } }"),
      List("a = new { (f(1)) { y = 1 } }", "a = new { (f(1)) { x = 1 } }")
    )
    assertEquals(
      without("""a = new { ‸(f(1)
                |  .icon("m") // m
                |  .b()) {
                |  // of x
                |  x = 1
                |  y { z() }
                |} }""".stripMargin),
      List(
        """a = new { (f(1) // m
          |  .b()) {
          |  // of x
          |  x = 1
          |  y { z() }
          |} }""".stripMargin,
        """a = new { (f(1)
          |  .icon("m") // m
          |) {
          |  // of x
          |  x = 1
          |  y { z() }
          |} }""".stripMargin,
        """a = new { (f(1)
          |  .icon("m") // m
          |  .b()) {
          |  y { z() }
          |} }""".stripMargin,
        """a = new { (f(1)
          |  .icon("m") // m
          |  .b()) {
          |  // of x
          |  x = 1
          |} }""".stripMargin
      )
    )
  }

  test("an entity is the same one by each name the home has for it") {
    def read(given_ : String) =
      call(s"${Imports}a = new { ‸c.f($given_) }").get.takes.head.arg
    assertEquals(read("dump.lights.kitchen"), Some(Arg.Entity("light_kitchen")))
    assertEquals(
      read("dump.binarySensors.`1st`"),
      Some(Arg.Entity("binary_sensor_1st"))
    )
    // `light.all`, since `all` is every one of them.
    assertEquals(read("dump.lights.all_light"), Some(Arg.Entity("light_all")))
    assertEquals(
      read("c.tap.toggle(dump.switches.fan)"),
      Some(toggle("switch_fan"))
    )
  }

  test("what is given in another way is left to the text") {
    val all = List(
      "dump.lights.all",
      "dump.entities.all",
      "dump.services.light",
      "dump.devices.x",
      "\"a \\(b)\"",
      "#\"raw\"#",
      "dump.entities.x.name",
      "stue",
      "c.tap.toggle(stue)",
      "c.tap.toggle(dump.entities.x).confirm()",
      "1 + 2",
      "null"
    )
    val read = call(s"${Imports}a = new { ‸c.f(${all.mkString(", ")}) }").get
    assertEquals(read.takes, all.map(CardCall.Given(_, None)))
  }

  test("one argument is changed, and nothing else of the text") {
    assertEquals(
      set(
        s"""${Imports}a = new {
           |  // of it
           |  ‸(c.gauge(dump.entities.x, /* least */ 1, 2 /* most */).icon("m")) { y = 1 }
           |}""".stripMargin,
        1,
        Arg.Number(-3)
      ),
      s"""${Imports}a = new {
         |  // of it
         |  (c.gauge(dump.entities.x, /* least */ -3, 2 /* most */).icon("m")) { y = 1 }
         |}""".stripMargin
    )
    assertEquals(
      set("import \"x.pkl\"\n\na = new { ‸b(1) }", 0, Arg.Entity("x")),
      "import \"x.pkl\"\nimport \"@fh-home/dump.pkl\" as dump\n\na = new { b(dump.entities.x) }"
    )
  }

  test("a card a loop makes has no form, and why is said") {
    val (text, item) =
      marked(s"${Imports}a = new { for (x in y) { ‸c.title(x) } }")
    assertEquals(CardEdits.of(text, item).call, None)
    assert(
      CardEdits
        .set(text, item, None, 0, Arg.Text("a"), ownComponents = false)
        .left
        .exists(_.contains("loop"))
    )
  }
}
