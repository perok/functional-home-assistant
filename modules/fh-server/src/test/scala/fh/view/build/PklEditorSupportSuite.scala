package fh.view.build

import fh.view.runtime.editor.LanguageServer
import fh.view.runtime.validated
import fh.view.testkit.DumpOnTimeout

import cats.effect.{IO, Resource}
import fh.view.testkit.{HouseFixture, LspClient, PklFixture, PklWorkspace}
import io.circe.{ACursor, Json}

import scala.concurrent.duration.*

/** What the editor offers through the library: each case asks the language
  * server, through [[fh.view.runtime.editor.LspBridge.session]] as the page's
  * `@codemirror/lsp-client` connects, about one cursor position (`‸`) in a
  * workspace the backend has prepared, and is either [[Status.Works]] or a
  * recorded [[Status.Gap]], of both servers or of pkl-lsp alone. A gap that
  * starts working fails as well, so `docs/pkl-editor-support.md`, rendered from
  * the cases, stays true both ways.
  *
  * Each case's source also goes through the dashboard build, with `insert` at
  * the cursor, so no case asks about code the build refuses (a diagnostic case
  * asks about code it must refuse).
  */
class PklEditorSupportSuite extends DumpOnTimeout {
  import PklEditorSupportSuite.*

  override def munitIOTimeout: Duration = 3.minutes

  private val header =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/core/node.pkl" as nodeMod
       |import "@fh-dashboard/core/slot.pkl" as slotMod
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-dashboard/theme.pkl" as themeMod
       |import "@fh-home/dump.pkl" as dump
       |
       |local light = dump.entities.${HouseFixture.kitchenLight.dumpKey}
       |
       |const local panel = slotMod.nodes("panel")
       |local class Probe extends nodeMod.Node {
       |  card = "probe"
       |  cardDef = new nodeMod.CardDef { template = "<b>\\(panel)</b>" }
       |}
       |
       |""".stripMargin

  val cases: List[Case] = List(
    Case(
      "the components inside a place's method",
      "card = c.entityCard(light).bottom(new { c.‸ })",
      "thinSlider(light)",
      Ask.Completion(Set("thinSlider", "entityCard")),
      Status.PklLspGap("it offers nothing there")
    ),
    Case(
      "one card for a place, not flagged",
      "card = c.entityCard(light).end(c.tap.tog‸gle(light)).bottom(c.thinSlider(light))",
      "",
      Ask.Clean,
      Status.Works
    ),
    Case(
      "a card's builders after a layout builder",
      "card = c.entityCard(light).columns(3).‸",
      """label("Hall")""",
      Ask.Completion(Set("label", "tapAction", "icon")),
      Status.Works
    ),
    Case(
      "a subclass's builders after one it inherits",
      "card = c.entitySlider(light).disabled(false).‸",
      "value(c.its.percent)",
      Ask.Completion(Set("value", "fromChooser")),
      Status.Works
    ),
    Case(
      "the components through the package import",
      "card = c.‸",
      "entityCard(light)",
      Ask.Completion(Set("entityCard", "entitySlider", "column")),
      Status.Works
    ),
    Case(
      "the attributes documented for an entity's kind",
      "card = c.entityCard(light).secondary(light.attrs.‸)",
      "color_mode",
      Ask.Completion(Set("brightness", "color_mode", "friendly_name")),
      Status.Works
    ),
    Case(
      "a reading's unit",
      "card = c.entityCard(light).secondary(c.attr(\"brightness\").‸)",
      "withUnit()",
      Ask.Completion(Set("withUnit")),
      Status.Works
    ),
    Case(
      "a misspelled attribute, flagged before the build",
      "card = c.entityCard(light).secondary(light.attrs.brigtn‸ess)",
      "",
      Ask.Diagnostic("brigtness"),
      Status.Works
    ),
    Case(
      "a string-literal union's values",
      """card = c.entityCard(light).stick("‸")""",
      "top",
      Ask.Completion(Set("top", "bottom")),
      Status.Works
    ),
    Case(
      "a set's entity inside `render((l) -> …)`",
      "card = (c.column) { children { q.from(dump.lights.all).render((l) -> c.entityCard(l).label(l.‸)).build() } }",
      "entity_id",
      Ask.Completion(Set("entity_id")),
      Status.Works
    ),
    Case(
      "what a set's property is compared with",
      "card = q.from(dump.lights.all).where(q.stateProp.‸).render((l) -> c.entityCard(l)).build()",
      "eq(\"on\")",
      Ask.Completion(Set("eq", "lt", "gte")),
      Status.Works
    ),
    Case(
      "a builder's doc comment on hover",
      "card = c.entityCard(light).colu‸mns(3)",
      "",
      Ask.Hover("surrounding grid"),
      Status.Works
    ),
    Case(
      "go to a component's definition",
      "card = c.entity‸Card(light)",
      "",
      Ask.Definition("/components.pkl"),
      Status.Works
    ),
    Case(
      "a value outside a union, flagged before the build",
      """card = c.entityCard(light).stick("le‸ft")""",
      "",
      Ask.Diagnostic("left"),
      Status.Works
    ),
    Case(
      "a number outside a constraint, flagged before the build",
      "card = c.entityCard(light).columns(1‸3)",
      "",
      Ask.Diagnostic("13"),
      Status.Works
    ),
    Case(
      "a nodes slot's handle",
      "card = let (h = panel.‸) new Probe { slots { h } }",
      "of(new Listing {})",
      Ask.Completion(Set("of")),
      Status.Works
    ),
    Case(
      "a value slot's builder on a nodes slot, flagged before the build",
      "card = new Probe { slots { panel.bi‸nd } }",
      "",
      Ask.Diagnostic("bind"),
      Status.Works
    ),
    Case(
      "the dump's entities",
      "card = c.entityCard(dump.entities.‸)",
      HouseFixture.kitchenLight.dumpKey,
      Ask.Completion(Set(HouseFixture.kitchenLight.dumpKey)),
      Status.Works
    ),
    Case(
      "an entity's kind on hover",
      s"card = c.entityCard(dump.entities.${HouseFixture.kitchenLight.dumpKey.patch(3, "‸", 0)})",
      "",
      Ask.Hover("Light"),
      Status.Gap(
        "the hover names the dump's class per entity (`E_light_kitchen`), not the kind it extends"
      )
    ),
    Case(
      "what an island inside another can set",
      """card = (c.islands) { islands { ["room"] { ‸ } } }""",
      """card = c.title("Room")""",
      Ask.Completion(Set("card = ", "title = ")),
      Status.Works
    ),
    Case(
      "a card's builders in a container, a letter in",
      "card = c.column(new { c.entityCard(light).la‸ })",
      """bel("Hall")""",
      Ask.Completion(Set("label")),
      Status.Works
    ),
    Case(
      "the components at the start of a line in a container",
      "card = c.column(new { c.‸ })",
      "entityCard(light)",
      Ask.Completion(Set("entityCard")),
      Status.PklLspGap(
        "nothing right after a dot that ends an element, a builder's too, in `children { … }` as well; it completes from the first letter"
      )
    ),
    Case(
      "the components in a container, a letter in",
      "card = c.column(new { c.e‸ })",
      "ntityCard(light)",
      Ask.Completion(Set("entityCard")),
      Status.Works
    ),
    Case(
      "a card's places",
      "card = (c.entityCard(light)) { ‸ }",
      "end { c.its.toggle }",
      Ask.Completion(Set("end = ", "bottom = ")),
      Status.Works
    ),
    Case(
      "what a slider's axis can be amended to",
      "card = (c.entitySlider(light)) { axis { ‸ } }",
      "max = 200",
      Ask.Completion(Set("attr = ", "service = ", "key = ", "min = ")),
      Status.Works
    ),
    Case(
      "an entity's fields inside a CEL string",
      """card = c.entityCard(light).secondary(c.expr("value.‸"))""",
      "state",
      Ask.Completion(Set("state", "attr")),
      Status.Gap("CEL is a string to Pkl: nothing inside it completes")
    ),
    Case(
      "a CEL typo, flagged before the build",
      """card = c.entityCard(light).secondary(c.expr("value.stat‸"))""",
      "",
      Ask.Diagnostic("stat"),
      Status.Gap(
        "CEL compiles in the build's validate, which the editor does not run"
      )
    ),
    Case(
      "the home's services",
      "card = c.button(\"On\", c.tap.call(dump.services.light.‸))",
      "turn_on, light",
      Ask.Completion(Set("turn_on", "turn_off")),
      Status.Works
    ),
    Case(
      "a misspelled service, flagged before the build",
      "card = c.button(\"On\", c.tap.call(dump.services.light.turn_o‸m, light))",
      "",
      Ask.Diagnostic("turn_om"),
      Status.Works
    ),
    Case(
      "a service's fields",
      "card = c.button(\"On\", c.tap.call((dump.services.light.turn_on) { data { ‸ } }, light))",
      "",
      Ask.Completion(Set("brightness_pct = ", "transition = ")),
      Status.Works
    ),
    Case(
      "a field's options",
      "card = c.button(\"On\", c.tap.call((dump.services.light.turn_on) { data { flash = \"‸\" } }, light))",
      "long",
      Ask.Completion(Set("long", "short")),
      Status.Works
    ),
    Case(
      "a misspelled field, flagged before the build",
      "card = c.button(\"On\", c.tap.call((dump.services.light.turn_on) { data { brightnes‸_pct = 50 } }, light))",
      "",
      Ask.Diagnostic("brightnes_pct"),
      Status.Works
    ),
    Case(
      "a percentage out of range",
      "card = c.button(\"On\", c.tap.call((dump.services.light.turn_on) { data { brightness_pct = 15‸0 } }, light))",
      "",
      Ask.Diagnostic("150"),
      Status.PklLspGap(
        "a constraint on a property's type is only checked by the build"
      )
    ),
    Case(
      "the domains with cards of their own",
      "card = c.domain.‸",
      "light.controls(light)",
      Ask.Completion(Set("light", "lock", "climate")),
      Status.Works
    ),
    Case(
      "a domain's cards",
      "card = c.domain.light.‸",
      "controls(light)",
      Ask.Completion(Set("controls")),
      Status.Works
    ),
    Case(
      "a service as text, with Home Assistant's dot, flagged before the build",
      """card = c.button("On", c.tap.call("light.turn‸_on", light))""",
      "",
      Ask.Diagnostic("light.turn_on"),
      Status.Works
    ),
    Case(
      "a set with no `render`, flagged before the build",
      "card = q.from(dump.lights.all).bui‸ld()",
      "",
      Ask.Diagnostic("build"),
      Status.Works
    ),
    Case(
      "a misspelled theme token, flagged before the build",
      """card = c.title((new themeMod.Theme { tokens { ["primry‸-color"] = "red" } }).tokens["primary-color"])""",
      "",
      Ask.Diagnostic("primry"),
      Status.Works
    ),
    Case(
      "a card's name as what a set renders, not flagged",
      "card = q.from(dump.lights.all).render(c.entity‸Card).build()",
      "",
      Ask.Clean,
      Status.Works
    ),
    Case(
      "an empty comment that ends a container, not flagged",
      "card = c.column(new {\n  c.title(\"Hall\")\n  //‸\n})",
      "",
      Ask.Clean,
      Status.Gap(
        "an error on the call, from Apple's grammar (tree-sitter-pkl 0.22.0); any text after the `//`, or no such line, avoids it"
      )
    )
  )

  private val sessions = List(LspClient.pkls, LspClient.pklLsp).map(s =>
    s -> ResourceSuiteLocalFixture(s.name, Session.resource(s))
  )
  override def munitFixtures = sessions.map(_._2)

  cases.foreach { k =>
    test(s"${k.name}: the build agrees") {
      val module = header + k.source.replace(Cursor, k.insert)
      val built = scala.util
        .Try(PklFixture.buildDashboard("probe", module))
        .toEither
        .flatMap(
          _.validated.left.map(e => RuntimeException(e.mkString("\n")))
        )
      k.ask match
        case _: Ask.Diagnostic =>
          assert(
            built.isLeft,
            s"the build accepts what the case calls wrong:\n$module"
          )
        case _ =>
          built.left.foreach(e =>
            fail(s"the build refuses the case:\n$module\n$e")
          )
    }
    sessions.foreach { (server, session) =>
      test(s"${k.name}: ${server.name}") {
        val gap = (k.status, server) match
          case (Status.Gap(_), _)                              => true
          case (Status.PklLspGap(_), LanguageServer.PklLsp(_)) => true
          case _                                               => false
        session().answer(k, header).map { answer =>
          if (gap)
            assert(
              !answer.holds,
              "now works: change its Status and update docs/pkl-editor-support.md"
            )
          else assert(answer.holds, s"${server.name} answered ${answer.seen}")
        }
      }
    }
  }

  // pkls keeps what it was told of a project, by a file no new dump changes.
  test("a new dump is what the next page completes") {
    val asked = cases.find(_.name == "the dump's entities").get
    val renamed =
      PklDump
        .render(HouseFixture.transformedDump)
        .replace("light_kitchen", "light_scullery")
    val after = asked.copy(ask = Ask.Completion(Set("light_scullery")))
    val plain = header.linesIterator
      .takeWhile(!_.startsWith("local light"))
      .mkString("", "\n", "\n")
    Resource.eval(Session.workspace).use { ws =>
      Session.on(LspClient.pkls, ws).use(_.answer(asked, header)).flatMap {
        before => IO(assert(before.holds, before.seen))
      } >>
        IO.blocking {
          val bundled = LibPackage.build(PklWorkspace.resourcesLib)
          val _ = DumpPackage.seedFromText(ws, renamed, Some(bundled))
          assert(PklBuild.eval(ws, Site.EntryFile).isRight)
        } >>
        Session
          .on(LspClient.pkls, ws)
          .use(_.answer(after, plain))
          .map(a => assert(a.holds, a.seen))
    }
  }

  test("docs/pkl-editor-support.md lists the cases as they are") {
    val doc = os.pwd / "docs" / "pkl-editor-support.md"
    val text = os.read(doc)
    val start = text.indexOf(TableStart)
    val end = text.indexOf(TableEnd)
    assert(start >= 0 && end > start, s"$doc has no $TableStart … $TableEnd")
    assertNoDiff(
      text.substring(start + TableStart.length, end).trim,
      table(cases),
      "paste the rendered table between the markers"
    )
  }
}

object PklEditorSupportSuite {

  val Cursor = "‸"
  val TableStart = "<!-- cases: generated by PklEditorSupportSuite -->"
  val TableEnd = "<!-- end of cases -->"

  enum Ask:
    /** Every name among the items, an item's label up to its `(`. */
    case Completion(includes: Set[String])
    case Hover(contains: String)

    /** A location whose uri ends with this. */
    case Definition(endsWith: String)

    /** Some diagnostic of the module mentions this. */
    case Diagnostic(contains: String)

    /** The module has no diagnostic but the header's unused names. */
    case Clean

  enum Status derives CanEqual:
    case Works
    case Gap(why: String)

    /** Works in pkls, the default. */
    case PklLspGap(why: String)

  final case class Case(
      name: String,
      source: String,
      insert: String,
      ask: Ask,
      status: Status
  )

  final case class Answer(holds: Boolean, seen: String)

  def table(cases: List[Case]): String =
    val rows = cases.map { k =>
      val ask = k.ask match
        case Ask.Completion(_) => "completion"
        case Ask.Hover(_)      => "hover"
        case Ask.Definition(_) => "definition"
        case Ask.Diagnostic(_) => "diagnostic"
        case Ask.Clean         => "no diagnostic"
      val (status, why) = k.status match
        case Status.Works          => ("works", "")
        case Status.Gap(why)       => ("**gap**", why)
        case Status.PklLspGap(why) => ("works", s"not in pkl-lsp: $why")
      s"| ${k.name} | $ask | `${k.source.replace("|", "\\|").replace("\n", "⏎")}` | $status | $why |"
    }
    ("| Case | Asks | Source (`‸` the cursor) | The editor | Why |" ::
      "|---|---|---|---|---|" :: rows).mkString("\n")

  /** One server for the suite, as one editor page holds one. */
  final class Session(lsp: LspClient, ws: os.Path) {
    private var n = 0

    def answer(k: Case, header: String): IO[Answer] = {
      n += 1
      val file = ws / s"case$n.pkl"
      val text = header + k.source.replace(Cursor, "")
      val at = header + k.source
      val before = at.substring(0, at.indexOf(Cursor))
      val line = before.count(_ == '\n')
      val char = before.length - before.lastIndexOf('\n') - 1
      val uri = file.toNIO.toUri.toString
      val doc = Json.obj("uri" -> Json.fromString(uri))
      val pos = Json.obj(
        "textDocument" -> doc,
        "position" -> Json.obj(
          "line" -> Json.fromInt(line),
          "character" -> Json.fromInt(char)
        )
      )
      IO.blocking(os.write.over(file, text)) >>
        lsp.notify(
          "textDocument/didOpen",
          Json.obj(
            "textDocument" -> Json.obj(
              "uri" -> Json.fromString(uri),
              "languageId" -> Json.fromString("pkl"),
              "version" -> Json.fromInt(1),
              "text" -> Json.fromString(text)
            )
          )
        ) >> ask(k.ask, pos, uri).guarantee(
          lsp.notify("textDocument/didClose", Json.obj("textDocument" -> doc))
        )
    }

    private def ask(a: Ask, pos: Json, uri: String): IO[Answer] = a match
      case Ask.Completion(includes) =>
        lsp.request("textDocument/completion", pos).map { r =>
          val result = r.hcursor.downField("result")
          val items = result
            .downField("items")
            .values
            .orElse(result.values)
            .toList
            .flatten
          val names = items
            .flatMap(_.hcursor.downField("label").as[String].toOption)
            // A method is labelled `icon(String)`, a string literal `"top"`.
            .map(_.takeWhile(_ != '(').stripPrefix("\"").stripSuffix("\""))
            .toSet
          Answer(includes.subsetOf(names), names.toList.sorted.mkString(", "))
        }
      case Ask.Hover(contains) =>
        lsp.request("textDocument/hover", pos).map { r =>
          val text =
            strings(r.hcursor.downField("result").downField("contents"))
          Answer(text.contains(contains), text)
        }
      case Ask.Definition(endsWith) =>
        lsp.request("textDocument/definition", pos).map { r =>
          val result = r.hcursor.downField("result")
          val all = result.values.toList.flatten.map(_.hcursor) :+ result
          // A package module is a `pkl-lsp://jar/<encoded zip path>!/…` uri.
          val uris = all.flatMap(c =>
            c.downField("uri")
              .as[String]
              .toOption
              .orElse(c.downField("targetUri").as[String].toOption)
              .map(java.net.URLDecoder.decode(_, "UTF-8"))
          )
          Answer(uris.exists(_.endsWith(endsWith)), uris.mkString(", "))
        }
      case Ask.Diagnostic(contains) =>
        messages(uri).map(ms =>
          Answer(
            ms.exists(_.exists(_.contains(contains))),
            ms.toList.flatten.mkString(" / ")
          )
        )
      case Ask.Clean =>
        messages(uri).map(ms =>
          Answer(
            ms.exists(_.forall(_.startsWith("Unused"))),
            ms.fold("no answer")(_.mkString(" / "))
          )
        )

    /** `None` when the server said nothing at all. */
    private def messages(uri: String): IO[Option[List[String]]] =
      lsp
        .diagnosticsFor(uri, 15.seconds)
        .map(
          _.map(
            _.hcursor
              .downField("diagnostics")
              .values
              .toList
              .flatten
              .flatMap(_.hcursor.downField("message").as[String].toOption)
          )
        )

    private def strings(c: ACursor): String =
      c.as[String]
        .toOption
        .orElse(c.downField("value").as[String].toOption)
        .orElse(
          c.values.map(_.map(j => strings(j.hcursor)).mkString("\n"))
        )
        .getOrElse("")
  }

  object Session {

    /** A workspace as the add-on serves it: bootstrapped, a dump seeded, and
      * built once, which resolves the project the way every build does.
      */
    def workspace: IO[os.Path] =
      IO.blocking {
        val root = os.temp.dir()
        val ws = root / "ws"
        val bundled = LibPackage.build(PklWorkspace.resourcesLib)
        val _ = PklWorkspace.bootstrapInto(ws, bundled, root / "cache")
        val _ = DumpPackage.seedFromText(
          ws,
          PklDump.render(HouseFixture.transformedDump),
          Some(bundled)
        )
        val _ = PklBuild.eval(ws, Site.EntryFile)
        ws
      }

    def resource(server: LanguageServer): Resource[IO, Session] =
      Resource.eval(workspace).flatMap(on(server, _))

    def on(server: LanguageServer, ws: os.Path): Resource[IO, Session] =
      for {
        // `@codemirror/lsp-client` replies to every server request this way.
        lsp <- LspClient.spawn(
          server,
          ws,
          (m, _) => Left(methodNotFound(m))
        )
        _ <- Resource.eval(
          lsp.request("initialize", editInitialize) >>
            lsp.notify("initialized", Json.obj())
        )
      } yield Session(lsp, ws)

    private def methodNotFound(method: String) = Json.obj(
      "code" -> Json.fromInt(-32601),
      "message" -> Json.fromString(s"Method not implemented: $method")
    )

    /** `@codemirror/lsp-client`'s `initialize` as `editor/app.ts` connects: no
      * `rootUri` passed, so null.
      */
    private val editInitialize: Json =
      Json.obj(
        "processId" -> Json.Null,
        "clientInfo" -> Json.obj(
          "name" -> Json.fromString("@codemirror/lsp-client")
        ),
        "rootUri" -> Json.Null,
        "capabilities" -> Json.obj(
          "textDocument" -> Json.obj(
            "completion" -> Json.obj(),
            "hover" -> Json.obj(),
            "definition" -> Json.obj(),
            "publishDiagnostics" -> Json.obj()
          )
        )
      )
  }
}
