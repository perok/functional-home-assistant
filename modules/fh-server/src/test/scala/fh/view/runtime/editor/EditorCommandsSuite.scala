package fh.view.runtime.editor

import fh.view.FHError
import fh.view.fetch.EditorCommand
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*

/** What the editor's provider gives back for what a page posts: a change of the
  * text that was sent, or why there is none.
  */
class EditorCommandsSuite extends munit.CatsEffectSuite {

  private val workspace = FunFixture[os.Path](
    _ => os.temp.dir(prefix = "fh-commands"),
    os.remove.all(_)
  )

  private def run(ws: os.Path, command: EditorCommand.OfText, input: String) =
    EditorCommands(ws).run(command, parse(input).toOption.get)

  private def changes(output: Json): Option[Json] =
    output.hcursor.downField("edit").downField("changes").focus

  workspace.test(
    "what can be done to a card is said of the text that was sent"
  ) { ws =>
    run(
      ws,
      EditorCommand.Look,
      """{ "text": "a = new { b().e(); d() }",
          |  "item": { "file": "a.pkl", "line": 1, "column": 11 } }""".stripMargin
    ).map(can =>
      assertEquals(
        Right(can),
        parse(
          """{ "up": null, "why": null, "down": {
              |  "changes": [{ "from": 10, "to": 22, "insert": "d(); b().e()" }],
              |  "item": { "file": "a.pkl", "line": 1, "column": 16 } }, "remove": {
              |  "changes": [{ "from": 10, "to": 19, "insert": "" }],
              |  "item": null }, "after": true, "inside": false,
              |  "call": { "from": "a.pkl", "name": "b", "takes": [],
              |  "options": [{ "text": ".e()", "name": "e", "takes": [], "remove": {
              |  "changes": [{ "from": 13, "to": 17, "insert": "" }],
              |  "item": { "file": "a.pkl", "line": 1, "column": 11 } } }] } }""".stripMargin
        )
      )
    )
  }

  workspace.test("a card is added with the names the workspace has") { ws =>
    os.write(
      ws / "components.pkl",
      "amends \"@fh-dashboard/components.pkl\"\n"
    )
    run(
      ws,
      EditorCommand.Add,
      """{ "text": "a = new { b() }", "where": "after",
        |  "to": { "file": "a.pkl", "line": 1, "column": 11 },
        |  "card": { "from": "@fh-dashboard/components.pkl", "name": "title",
        |            "several": false,
        |            "takes": [{ "kind": "text", "value": "x" }] } }""".stripMargin
    ).map(added =>
      assertEquals(
        changes(added).toList
          .flatMap(_.asArray.toList.flatten)
          .flatMap(_.hcursor.get[String]("insert").toOption),
        List("import \"components.pkl\" as c\n\n", "; c.title(\"x\")")
      )
    )
  }

  workspace.test("a card is given something else") { ws =>
    run(
      ws,
      EditorCommand.Set,
      """{ "text": "a = new { b(1, 2) }", "index": 1,
        |  "item": { "file": "a.pkl", "line": 1, "column": 11 },
        |  "arg": { "kind": "number", "value": 3 } }""".stripMargin
    ).map(set =>
      assertEquals(
        changes(set),
        parse("""[{ "from": 15, "to": 16, "insert": "3" }]""").toOption
      )
    )
  }

  workspace.test(
    "an option of a card is given something else, or another is added"
  ) { ws =>
    def of(command: EditorCommand.OfText, what: String) =
      run(
        ws,
        command,
        s"""{ "text": "a = new { b(1).c(2) }", $what,
           |  "item": { "file": "a.pkl", "line": 1, "column": 11 } }""".stripMargin
      ).map(changes)
    for {
      set <- of(
        EditorCommand.Set,
        """"option": 0, "index": 0, "arg": { "kind": "number", "value": 3 }"""
      )
      called <- of(
        EditorCommand.Option,
        """"name": "d", "takes": [{ "kind": "text", "value": "x" }]"""
      )
    } yield {
      assertEquals(
        set,
        parse("""[{ "from": 17, "to": 18, "insert": "3" }]""").toOption
      )
      assertEquals(
        called,
        parse("""[{ "from": 19, "to": 19, "insert": ".d(\"x\")" }]""").toOption
      )
    }
  }

  workspace.test("a card is moved by another, or why not is said") { ws =>
    def moved(where: String) =
      run(
        ws,
        EditorCommand.Move,
        s"""{ "text": "a = new { b(); d() }", "where": "$where",
           |  "item": { "file": "a.pkl", "line": 1, "column": 11 },
           |  "to": { "file": "a.pkl", "line": 1, "column": 16 } }""".stripMargin
      )
    for {
      after <- moved("after")
      inside <- moved("inside")
    } yield {
      assertEquals(
        after.hcursor.downField("edit").downField("item").get[Int]("column"),
        Right(16)
      )
      assertEquals(
        inside,
        Json.obj("why" -> "It holds no cards of its own.".asJson)
      )
    }
  }

  workspace.test("an input of another shape is refused") { ws =>
    run(ws, EditorCommand.Move, """{ "text": "a = new { b() }" }""")
      .intercept[FHError]
      .map(e => assertEquals(e.status, 400))
  }
}
