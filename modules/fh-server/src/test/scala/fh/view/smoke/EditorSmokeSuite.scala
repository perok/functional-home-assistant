package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.{
  Locator,
  Page,
  Route,
  WebSocketFrame,
  WebSocketRoute
}
import com.microsoft.playwright.options.{
  AriaRole,
  KeyboardModifier,
  SelectOption
}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import fh.view.build.AdminSite
import fh.view.runtime.TestServer
import fh.view.runtime.http.Server
import fh.view.testkit.{FixtureEntity, HouseFixture, LspClient}

import io.circe.Json
import io.circe.syntax.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The editor as an author has it: the page's own client, its socket and the
  * language server it runs by default. What that knows of the library is
  * `PklEditorSupportSuite`'s; here, that its answers reach the page.
  */
class EditorSmokeSuite extends SmokeSuite {

  private val Entry =
    """amends "@fh-dashboard/entry.pkl"
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-home/dump.pkl" as dump
      |access = c.access.public
      |card = c.entityCard(dump.entities.light_kitchen)
      |""".stripMargin

  /** Where the file `name` is on the disk, as the editor is told. */
  private def pathOf(page: Page, name: String): String =
    page
      .evaluate(
        """name => JSON.parse(document.querySelector("fh-editor").getAttribute("files"))
          |  .files.find(f => f.name === name).path""".stripMargin,
        name
      )
      .toString

  /** What has the focus, what is offered, and what the status line says. */
  private val Shown =
    """() => {
      |  const root = document.querySelector("fh-editor").shadowRoot
      |  const text = (at) => root.querySelector(at)?.textContent.slice(0, 200)
      |  const on = root.activeElement
      |  return JSON.stringify({
      |    window: document.hasFocus(),
      |    focus: on && (on.id || on.className),
      |    offered: text(".cm-tooltip-autocomplete"),
      |    status: text("#fh-status"),
      |    picked: text("#fh-card-why"),
      |  })
      |}""".stripMargin

  /** The entry open in the editor; `route` gets each of its sockets, and the
    * server's first word on one comes `starting` late.
    */
  private def editing(
      route: Option[WebSocketRoute => Unit] = None,
      starting: FiniteDuration = Duration.Zero,
      home: List[FixtureEntity] = List(HouseFixture.kitchenLight)
  )(f: Page => Unit): IO[Unit] =
    editingOn(route, starting, home)((page, _) => f(page))

  private def editingOn(
      route: Option[WebSocketRoute => Unit] = None,
      starting: FiniteDuration = Duration.Zero,
      home: List[FixtureEntity] = List(HouseFixture.kitchenLight)
  )(f: (Page, TestServer) => Unit): IO[Unit] =
    withPageOn(
      TestServer.servedWorkspace(
        "home",
        Entry,
        home,
        bars = "header = c.title(\"Over it\")",
        languageServer = Some(LspClient.pkls)
      )
    ) { (page, ts) =>
      IO.blocking {
        val origin = signedIn(page, ts)
        val said = scala.collection.mutable.Queue.empty[String]
        val from = System.nanoTime()
        def note(way: String)(frame: WebSocketFrame): Unit = {
          val at = (System.nanoTime() - from).nanos.toMillis
          said += s"$at ms $way ${frame.text.take(300)}"
          if (said.sizeIs > 40) { val _ = said.dequeue() }
        }
        // `onWebSocket` is told of none that is routed.
        route.foreach { r =>
          page.routeWebSocket(
            "**/provider/*/lsp",
            { ws =>
              val server = ws.connectToServer()
              var first = true
              ws.onMessage { frame =>
                note("->")(frame)
                server.send(frame.text)
              }
              server.onMessage { frame =>
                if (first) { first = false; Thread.sleep(starting.toMillis) }
                note("<-")(frame)
                ws.send(frame.text)
              }
              r(ws)
            }
          )
        }
        page.onWebSocket { ws =>
          ws.onFrameSent(f => note("->")(f))
          ws.onFrameReceived(f => note("<-")(f))
        }
        page.navigate(s"$origin/${AdminSite.editor.url}?file=home-entry.pkl")
        assertThat(page.locator(".cm-content")).containsText("light_kitchen")
        try f(page, ts)
        catch {
          // Its failures on CI have not been had here: what was being said.
          case e: AssertionError =>
            println(said.mkString("the language server, last:\n", "\n", ""))
            println(s"the text: ${page.locator(".cm-content").textContent()}")
            println(s"the page: ${page.evaluate(Shown)}")
            throw e
        }
      }
    }

  /** A site with the editor on an island of its own, and a bar to both. */
  private def withEditorCard(
      windows: Server.SessionWindows = Server.SessionWindows.default
  )(f: (Page, String => Unit, String) => Unit): IO[Unit] =
    withEditorCardOn(windows)((page, _, go, origin) => f(page, go, origin))

  private def withEditorCardOn(
      windows: Server.SessionWindows
  )(f: (Page, TestServer, String => Unit, String) => Unit): IO[Unit] =
    withPageOn(
      TestServer.servedWorkspace(
        "home",
        Entry,
        List(HouseFixture.kitchenLight),
        others = List(
          "manage" ->
            """amends "@fh-dashboard/entry.pkl"
              |import "@fh-dashboard/components.pkl" as c
              |access = c.access.admin
              |card = c.admin.editor
              |""".stripMargin
        ),
        bars =
          """nav = c.row(new { c.button("Home", c.tap.navigate("home")) c.button("Admin", c.tap.navigate("manage")) })""",
        languageServer = Some(LspClient.pkls),
        windows = windows
      )
    ) { (page, ts) =>
      IO.blocking(
        f(
          page,
          ts,
          to => page.locator(s".fh-frame-bottom >> text=$to").click(),
          signedIn(page, ts)
        )
      )
    }

  test(
    "the editor is a card, and keeps its text while the page shows another"
  ) {
    withEditorCard() { (page, go, origin) =>
      def loaded: Boolean = page
        .evaluate(
          "() => performance.getEntriesByType('resource').some(r => /web[/]app-/.test(r.name))"
        ) == true
      page.navigate(origin)
      assertThat(page.locator("text=Kitchen").first()).isVisible()
      assert(!loaded)
      go("Admin")
      ready(page)
      assertThat(page.locator("#fh-preview-frame")).isVisible()
      val card = page.locator("fh-editor").boundingBox()
      val nav = page.locator(".fh-frame-bottom").boundingBox()
      // It has what the bar leaves, but for the page's margin.
      assert(nav.y - card.y - card.height < 20, clue = (card.height, nav.y))
      assert(card.y < 20, clue = card.y)

      write(page, "local mine = c.title(\"kept\")")
      go("Home")
      assertThat(page.locator("fh-editor")).hasCount(0)
      go("Admin")
      assertThat(page.locator(".cm-content")).containsText("local mine")
      assertThat(page.locator("#fh-status-file.unsaved")).hasCount(1)
      ready(page)
      write(page, "local a = mi")
      assertThat(offered(page, "mine")).isVisible()
      page.keyboard().press("Escape")

      page.locator("#fh-preview-slug").selectOption("manage")
      assertThat(page.frameLocator("#fh-preview-frame").locator("fh-editor"))
        .containsText("not shown in its own preview")
    }
  }

  test("a page away from the editor for long previews what is unsaved again") {
    withEditorCard(Server.SessionWindows.default.copy(linger = 1.second)) {
      (page, go, origin) =>
        val preview = page.frameLocator("#fh-preview-frame")
        def draft = page.locator("#fh-preview-frame").getAttribute("src")
        page.navigate(s"$origin/d/manage?file=home-entry.pkl")
        assertThat(preview.getByText("Kitchen").first).isVisible()
        val first = draft
        card(page, "c.title(\"unsaved\")")
        page.locator("#fh-status-file").click()
        assertThat(preview.getByText("unsaved")).isVisible()

        go("Home")
        assertThat(page.locator("fh-editor")).hasCount(0)
        // Until its draft is let go of: twice the limit, and some.
        page.waitForTimeout(3000)
        go("Admin")
        assertThat(preview.getByText("unsaved")).isVisible()
        assertNotEquals(draft, first)
    }
  }

  test(
    "a tab come back to after long has a preview again, of what is unsaved"
  ) {
    withEditorCardOn(Server.SessionWindows.default.copy(linger = 1.second)) {
      (page, ts, _, origin) =>
        val preview = page.frameLocator("#fh-preview-frame")
        def draft = page.locator("#fh-preview-frame").getAttribute("src")
        def hidden(is: Boolean): Unit = page.frames.asScala.foreach { f =>
          val _ = f.evaluate(
            """is => { Object.defineProperty(document, "hidden", { value: is, configurable: true })
              |  document.dispatchEvent(new Event("visibilitychange")) }""".stripMargin,
            is
          )
        }
        page.navigate(s"$origin/d/manage?file=home-entry.pkl")
        assertThat(preview.getByText("Kitchen").first).isVisible()
        val first = draft
        card(page, "c.title(\"unsaved\")")
        page.locator("#fh-status-file").click()
        assertThat(preview.getByText("unsaved")).isVisible()

        hidden(true)
        val _ = ts.forgetConnections.unsafeRunSync()
        val _ = page.waitForFunction(
          "draft => fetch(draft).then(r => r.status === 404)",
          first
        )
        hidden(false)
        assertThat(page.locator("#fh-preview-frame"))
          .not()
          .hasAttribute("src", first)
        assertThat(preview.getByText("unsaved")).isVisible()
        assertThat(preview.locator(".fh-offline-sse")).isHidden()
    }
  }

  test("a reload hands over the editor's session, not its preview's") {
    editing() { page =>
      def reloaded(): Map[String, String] = {
        val stream = page.waitForRequest(
          "**/sse/dashboard/admin/edit/patch**",
          () => { page.reload(); () }
        )
        assertThat(
          page.frameLocator("#fh-preview-frame").getByText("Kitchen").first
        ).isVisible()
        org.http4s.Uri.unsafeFromString(stream.url).query.params
      }
      val before = reloaded()("conn")
      assertEquals(reloaded().get("prev"), Some(before))
    }
  }

  test("a preview can be watched elsewhere, on another page of it") {
    withEditorCard() { (page, _, origin) =>
      val preview = page.frameLocator("#fh-preview-frame")
      page.navigate(s"$origin/d/manage?file=home-entry.pkl")
      assertThat(preview.getByText("Kitchen").first).isVisible()
      val link = page
        .locator("#fh-preview-link")
        .evaluate("a => a.href")
        .toString

      val other = page.context().newPage()
      other.navigate(link.replace("/d/home", "/d/manage"))
      assertThat(other.locator("fh-editor"))
        .containsText("not shown in its own preview")
      card(page, "c.title(\"unsaved\")")
      page.locator("#fh-status-file").click()
      assertThat(preview.getByText("unsaved")).isVisible()

      other.navigate(link)
      assertThat(other.getByText("unsaved")).isVisible()
      card(page, "c.title(\"once more\")")
      page.locator("#fh-status-file").click()
      assertThat(other.getByText("once more")).isVisible()
      assertThat(preview.getByText("once more")).isVisible()
    }
  }

  /** `text` as the card of the entry, which ends with it. */
  private def card(page: Page, text: String): Unit = {
    atEnd(page)
    page.keyboard().press("Shift+ArrowUp")
    page.keyboard().insertText(s"card = $text\n")
  }

  /** Types `text` on a line of its own at the end of the file. */
  private def write(page: Page, text: String): Unit = {
    atEnd(page)
    page.keyboard().press("Enter")
    page.keyboard().`type`(text)
  }

  /** The preview can be there before the file is, and until then nothing can be
    * typed.
    */
  private def atEnd(page: Page): Unit = {
    assertThat(page.locator("#fh-status-file")).not().isEmpty()
    page.locator(".cm-content").click()
    page.keyboard().press("Control+End")
  }

  private def offered(page: Page, label: String): Locator =
    page
      .locator(".cm-tooltip-autocomplete li")
      .filter(new Locator.FilterOptions().setHasText(label))
      .first

  private def ready(page: Page): Unit =
    assertThat(page.locator("#fh-status-lsp")).hasText("Pkl help is on")

  test("completes and marks a mistake as it is written") {
    editing() { page =>
      ready(page)
      write(page, "local a = c.entityC")
      assertThat(offered(page, "entityCard")).isVisible()
      page.keyboard().press("Escape")
      write(page, "local b: Int = \"no\"")
      assertThat(page.locator(".cm-lintRange-error").first).isVisible()
      // Where the server's own messages show, such as those about a CLI.
      assertThat(page.locator(".cm-panel")).hasCount(0)
      page.getByText("entityCard").first.hover()
      assertThat(page.locator(".cm-lsp-hover-tooltip")).hasCount(1)
    }
  }

  test("nothing can be typed before a file is open, where it would be lost") {
    withEditorCard() { (page, go, origin) =>
      page.navigate(s"$origin/d/home")
      go("Admin")
      assertThat(page.locator("#fh-status-file")).not().isEmpty()
      var held = Option.empty[Route]
      page.route(command(page, "open"), r => held = Some(r))
      page.reload()
      page.waitForCondition(() => held.isDefined)
      val text = page.locator(".cm-content")
      assertThat(text).hasAttribute("contenteditable", "false")
      held.foreach(_.resume())
      assertThat(text).hasAttribute("contenteditable", "true")
    }
  }

  test("another file is opened under a message of the language server") {
    var socket = Option.empty[WebSocketRoute]
    editing(Some(ws => socket = Some(ws))) { page =>
      ready(page)
      var failed = List.empty[String]
      page.onPageError(e => failed ::= e)
      socket.foreach(
        _.send(
          """{"jsonrpc":"2.0","method":"window/showMessage","params":{"type":1,"message":"Out of order"}}"""
        )
      )
      val message = page.locator(".cm-dialog")
      assertThat(message).containsText("Out of order")
      page.locator("#fh-file-list li[data-name='PklProject']").click()
      assertThat(page.locator("#fh-status-file")).hasText("PklProject")
      assertThat(message).hasCount(0)
      assertThat(page.locator("#fh-status-msg")).hasText("")
      assertEquals(failed, Nil)
    }
  }

  test("what is offered goes once the text is left") {
    editing() { page =>
      ready(page)
      write(page, "local a = c.entityC")
      assertThat(offered(page, "entityCard")).isVisible()
      page.locator("#fh-preview-slug").focus()
      assertThat(page.locator(".cm-tooltip-autocomplete")).hasCount(0)
    }
  }

  // pkl-lsp, which one can go back to, is a JVM, seconds in starting on a Pi.
  test("a language server that is slow to start still answers") {
    editing(Some(_ => ()), starting = 4.seconds) { page =>
      ready(page)
      write(page, "local a = c.entityC")
      assertThat(offered(page, "entityCard")).isVisible()
    }
  }

  test("a lost language server comes back, knowing what was written") {
    var sockets = List.empty[WebSocketRoute]
    editing(Some(ws => sockets = ws :: sockets)) { page =>
      ready(page)
      write(page, "local mine = c.entityCard(dump.entities.light_kitchen)")
      sockets.head.close()
      assertThat(page.locator("#fh-status-lsp")).containsText("trying again")
      ready(page)
      assertEquals(sockets.size, 2)
      write(page, "local a = mi")
      assertThat(offered(page, "mine")).isVisible()
    }
  }

  test("a page whose sockets are not let through says so, until they are") {
    editingOn() { (page, ts) =>
      val help = page.locator("#fh-status-lsp")
      ready(page)
      ts.passSockets(false).unsafeRunSync()
      page.reload()
      assertThat(help).containsText("let WebSockets through")
      ts.passSockets(true).unsafeRunSync()
      ready(page)
    }
  }

  /** Each coloured run on screen, as `class text`. */
  private def coloured(page: Page): List[String] =
    page
      .locator(".cm-line [class^=hl-]")
      .evaluateAll(
        "runs => runs.map(e => e.className + ' ' + e.textContent).join('\\n')"
      )
      .toString
      .linesIterator
      .toList

  test("Pkl is coloured, and the CEL in its strings") {
    editing() { page =>
      write(page, "local a = c.expr(\"size(value.state) > 3\")")
      assertThat(page.locator(".hl-keyword").first).hasText("amends")
      val runs = coloured(page)
      List(
        "hl-string \"@fh-dashboard/entry.pkl\"",
        "hl-function entityCard",
        "hl-function expr",
        "hl-function size",
        "hl-property state",
        "hl-number 3"
      ).foreach(run => assert(runs.contains(run), clue = (run, runs)))
      assert(!runs.exists(_.contains("size(")), clue = runs)
    }
  }

  // An edit is told to the grammar as a place in the text, so a wrong place
  // shows as colours that a reload would put right.
  test("the colours after editing are those of the file opened anew") {
    editing() { page =>
      ready(page)
      assertThat(page.locator(".hl-keyword").first).hasText("amends")
      page.locator(".cm-content").click()
      val keys = page.keyboard()
      List("Control+Home", "Enter", "ArrowUp").foreach(keys.press(_))
      keys.insertText("/* one\n two */ // three")
      List("Control+End", "Enter").foreach(keys.press(_))
      keys.insertText(
        "local s = \"\"\"\n  a \\(1 + 2) b\n  \"\"\"\nlocal t = 1\n"
      )
      // Over lines, and with the text between them gone.
      List("ArrowUp", "ArrowUp", "Shift+ArrowUp", "Shift+ArrowUp", "Delete")
        .foreach(keys.press(_))
      List("Control+z", "Control+z", "Control+y").foreach(keys.press(_))
      keys.insertText("x")
      val edited = coloured(page)
      val _ = page.waitForResponse(
        command(page, "save"),
        () => keys.press("Control+s")
      )
      val _ = page.waitForResponse(
        command(page, "open"),
        () => page.locator("#fh-file-list li.active").click()
      )
      assertThat(page.locator("#fh-status-msg")).hasText("")
      assertEquals(coloured(page), edited)
      assert(edited.exists(_.startsWith("hl-comment")), clue = edited)
    }
  }

  test("unsaved text is marked, and kept while another file is open") {
    editing() { page =>
      val entry = page.locator("#fh-file-list li[data-name='home-entry.pkl']")
      val unsaved = page.locator("#fh-file-list li.unsaved")
      assertThat(unsaved).hasCount(0)
      write(page, "// mine")
      assertThat(unsaved).hasText("home-entry.pkl")
      page.locator("#fh-file-list li[data-name='PklProject']").click()
      assertThat(page.locator("#fh-status-file")).hasText("PklProject")
      assertThat(page.locator(".cm-content")).not().containsText("// mine")
      assertThat(unsaved).hasText("home-entry.pkl")

      var asked = false
      page.onDialog { d => asked = d.`type`() == "beforeunload"; d.dismiss() }
      val _ = page.evaluate("() => { setTimeout(() => location.reload()) }")
      page.waitForCondition(() => asked)

      entry.click()
      assertThat(page.locator(".cm-content")).containsText("// mine")
      page.keyboard().press("Control+z")
      assertThat(unsaved).hasCount(0)
      page.keyboard().press("Control+y")
      assertThat(unsaved).hasCount(1)
      page.keyboard().press("Control+s")
      assertThat(page.locator("#fh-status-msg")).containsText("saved")
      assertThat(unsaved).hasCount(0)
    }
  }

  test("a name leads to where it is written, in the library too") {
    editing() { page =>
      val shown = page.locator("#fh-status-file")
      val readOnly = page.locator("#fh-read-only")
      val definition = page.locator("#fh-definition")
      def word(text: String): Locator =
        page
          .locator(".cm-line span", Page.LocatorOptions().setHasText(text))
          .last()
      val line = page.locator(".cm-activeLine")
      assertThat(definition).isVisible()

      word("entityCard").click()
      page.keyboard().press("F12")
      assertThat(shown).hasText("@fh-dashboard/components.pkl")
      assertThat(line).containsText("function entityCard(")
      assertThat(readOnly).isVisible()

      // On from there, as a phone asks.
      line.locator(".hl-function").last().click()
      definition.click()
      assertThat(shown).hasText("@fh-dashboard/components/entity.pkl")

      page.locator(".hl-comment").first().click()
      definition.click()
      assertThat(page.locator("#fh-status-msg"))
        .containsText("nothing is known")

      val text = page.locator(".cm-content").textContent()
      line.click()
      page.keyboard().`type`("mine")
      page.keyboard().press("Backspace")
      page.keyboard().press("Control+s")
      assertThat(page.locator("#fh-status-msg"))
        .containsText("cannot be changed")
      assertEquals(page.locator(".cm-content").textContent(), text)
      assertThat(page.locator("#fh-files li.unsaved")).hasCount(0)
      assertThat(page.locator("#fh-library-list li")).hasCount(2)

      // Back to where it was left, by the list.
      page.locator("#fh-file-list li[data-name='home-entry.pkl']").click()
      assertThat(readOnly).isHidden()
      assertThat(line).containsText("c.entityCard")

      word("light_kitchen").click(
        Locator
          .ClickOptions()
          .setModifiers(List(KeyboardModifier.CONTROL).asJava)
      )
      assertThat(shown).hasText("@fh-home/dump.pkl")
      assertThat(line).containsText("light_kitchen")

      // By a link in a hint, which says what it is of.
      page.locator("#fh-file-list li[data-name='home-entry.pkl']").click()
      word("entityCard").hover()
      page
        .locator(
          ".cm-tooltip a",
          Page.LocatorOptions().setHasText("components")
        )
        .first()
        .click()
      assertThat(shown).hasText("@fh-dashboard/components.pkl")
      assertThat(page.locator(".cm-tooltip")).hasCount(0)

      // One of the author's own can be written in.
      page.locator("#fh-file-list li[data-name='site.pkl']").click()
      word("home-entry.pkl").click()
      page.keyboard().press("F12")
      assertThat(shown).hasText("home-entry.pkl")
      assertThat(readOnly).isHidden()
    }
  }

  test("a file is deleted once that is confirmed, and one not used says so") {
    editing() { page =>
      val asked = scala.collection.mutable.Buffer.empty[String]
      var yes = false
      page.onDialog { d =>
        asked += d.message
        if (yes) d.accept() else d.dismiss()
      }
      def item(file: String) =
        page.locator(s"#fh-file-list li[data-name='$file']")
      def delete(file: String): Unit =
        item(file).getByRole(AriaRole.BUTTON).click()
      assertThat(item("components.pkl")).containsText("not used")
      assertThat(item("home-entry.pkl")).not().containsText("not used")
      List("site.pkl", "PklProject").foreach(f =>
        assertThat(item(f).getByRole(AriaRole.BUTTON)).hasCount(0)
      )

      delete("home-entry.pkl")
      assertEquals(asked.size, 1)
      assert(asked.last.contains("site.pkl reads it"), clue = asked)
      assertThat(item("home-entry.pkl")).isVisible()

      yes = true
      item("components.pkl").click()
      page.locator(".cm-content").click()
      page.keyboard().`type`("// mine")
      delete("components.pkl")
      assert(asked.last.contains("not saved"), clue = asked)
      assertThat(page.locator("#fh-status-msg")).containsText("kept as")
      assertThat(item("components.pkl")).hasCount(0)
      assertThat(page.locator("#fh-status-file")).hasText("site.pkl")
      assertThat(page.locator("#fh-file-list li.unsaved")).hasCount(0)
    }
  }

  test("the editor fills the screen, however low that is") {
    editing() { page =>
      // The last two as with a keyboard up, and a phone on its side.
      List(1200 -> 700, 390 -> 700, 390 -> 380, 700 -> 340).foreach { (w, h) =>
        page.setViewportSize(w, h)
        val low = page.evaluate(
          """() => {
            |  const page = document.scrollingElement
            |  const bar = document.querySelector("fh-editor").shadowRoot.querySelector("#fh-bar").getBoundingClientRect()
            |  return [page.scrollHeight - innerHeight, Math.round(bar.bottom) - innerHeight].join()
            |}""".stripMargin
        )
        assertEquals(low.toString, "0,0", clue = s"$w x $h")
      }
    }
  }

  test("a file is formatted, and why not is said") {
    editing() { page =>
      val format = page.locator("#fh-format")
      val said = page.locator("#fh-status-msg")
      val text = page.locator(".cm-content")
      format.click()
      assertThat(said).hasText("formatted")
      format.click()
      assertThat(said).hasText("already formatted")

      text.click()
      page.keyboard().press("Control+End")
      page.keyboard().insertText("local  x =  1\n")
      format.click()
      assertThat(said).hasText("formatted")
      assertThat(text).containsText("local x = 1")
      assertThat(page.locator("#fh-file-list li.unsaved")).hasCount(1)

      text.click()
      page.keyboard().press("Control+End")
      page.keyboard().insertText("local y = {{")
      page.keyboard().press("Shift+Alt+F")
      assertThat(said).containsText("there is a mistake")
      assertThat(text).containsText("local y = {{")

      page.locator("#fh-file-list li[data-name='site.pkl']").click()
      page
        .locator(".cm-line span", Page.LocatorOptions().setHasText("title"))
        .last()
        .click()
      page.keyboard().press("F12")
      assertThat(page.locator("#fh-read-only")).isVisible()
      assertThat(format).isHidden()
    }
  }

  test("a file opened on a touch screen does not bring up the keyboard") {
    editing() { page =>
      def focused =
        page
          .evaluate(
            "() => document.querySelector('fh-editor').shadowRoot.activeElement?.className ?? ''"
          )
          .toString
      def open(file: String): Unit = {
        page.locator(s"#fh-file-list li[data-name='$file']").click()
        assertThat(page.locator("#fh-status-file")).hasText(file)
      }
      open("site.pkl")
      assert(focused.contains("cm-content"), clue = focused)
      val _ = page.evaluate(
        "() => { window.matchMedia = q => ({ matches: q.includes('coarse') }); document.querySelector('fh-editor').shadowRoot.activeElement.blur() }"
      )
      open("home-entry.pkl")
      assertEquals(focused, "")
      page.locator(".cm-content").click()
      assert(focused.contains("cm-content"), clue = focused)
    }
  }

  test("a long file scrolls in the editor, not the page") {
    editing() { page =>
      page.locator(".cm-content").click()
      page.keyboard().press("Control+End")
      page.keyboard().insertText("// more\n" * 200)
      assertThat(page.locator("#fh-status")).isInViewport()
      assertThat(page.locator(".cm-activeLine")).isInViewport()
    }
  }

  test("a word is found, and replaced, from the keyboard") {
    editing() { page =>
      page.locator(".cm-content").click()
      page.keyboard().press("Control+f")
      page.keyboard().`type`("light_kitchen")
      assertThat(page.locator(".cm-searchMatch")).hasCount(1)
      page.locator(".cm-search input[name=replace]").fill("light_hall")
      page.locator(".cm-search button[name=replaceAll]").click()
      page.keyboard().press("Escape")
      assertThat(page.locator(".cm-search")).hasCount(0)
      assertThat(page.locator(".cm-content")).containsText("light_hall")
    }
  }

  test("a card in the preview leads to the line that makes it") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val line = page.locator(".cm-activeLine")

      def goTo(text: String): Unit = {
        preview.getByText(text).first.hover()
        preview.getByText("go to line").click()
      }

      page.locator(".cm-content").click()
      page.keyboard().press("Control+Home")
      page.keyboard().insertText("// written since\n")
      goTo("Kitchen")
      assertThat(line)
        .hasText("card = c.entityCard(dump.entities.light_kitchen)")
      page.locator("#fh-status").hover()
      assertThat(preview.getByText("go to line")).isHidden()
      goTo("Over it")
      assertThat(page.locator("#fh-status-file")).hasText("site.pkl")
      assertThat(line).hasText("header = c.title(\"Over it\")")
    }
  }

  test("the preview shows what is unsaved once the author leaves the text") {
    editingOn() { (page, ts) =>
      val preview = page.frameLocator("#fh-preview-frame")
      val message = page.locator(".fh-build-message")
      val status = page.locator("#fh-status-build")
      def leave(): Unit = page.locator("#fh-status-file").click()
      def titled(text: String): Unit = card(page, text)

      assertThat(preview.getByText("Kitchen").first).isVisible()
      titled("c.title(\"unsaved\")")
      page.waitForTimeout(500)
      assertThat(preview.getByText("Kitchen").first).isVisible()
      leave()
      assertThat(preview.getByText("unsaved")).isVisible()
      assertThat(preview.getByText("Over it")).isVisible()

      titled("c.nope(1)")
      leave()
      assertThat(message).containsText("Cannot find method `nope`")
      assertThat(status)
        .hasText("The unsaved text does not compile: home-entry.pkl:5")
      assertThat(preview.getByText("unsaved")).isVisible()

      titled("c.title(\"mended\")")
      leave()
      assertThat(preview.getByText("mended")).isVisible()
      assertThat(message).hasCount(0)
      assertThat(status).isHidden()
      assert(
        !ts.page().unsafeRunSync().contains("mended"),
        "it is in the page others are served"
      )
    }
  }

  test("a tap that picks a card does not press it") {
    editingOn() { (page, ts) =>
      val preview = page.frameLocator("#fh-preview-frame")
      val button = preview.locator("button").getByText("Kitchen")
      val pick = page.locator("#fh-pick")
      def calls = ts.fake.recordedCalls.unsafeRunSync().size

      card(page, "c.entityButton(dump.entities.light_kitchen)")
      pick.click()
      button.click()
      page.locator("#fh-card-line").click()
      assertThat(page.locator(".cm-activeLine")).containsText("entityButton")
      page.waitForTimeout(500)
      assertEquals(calls, 0)

      pick.click()
      button.click()
      page.waitForCondition(() => calls == 1)
    }
  }

  test("a card is picked while the preview still waits for a picture") {
    editing() { page =>
      // Never answered, so the page's `load` does not come.
      page.route("**/never.png", _ => ())
      card(
        page,
        """c.column(new {
          |  c.title("one")
          |  c.title("two").background("https://pictures.test/never.png")
          |})""".stripMargin
      )
      page.locator("#fh-pick").click()
      val one =
        page.frameLocator("#fh-preview-frame").getByText("one").first
      assertThat(one).isVisible()
      // Loads it anew.
      page.locator("#fh-preview-slug").dispatchEvent("change")
      one.click(new Locator.ClickOptions().setForce(true))
      assertThat(page.locator("#fh-card-text")).hasText("c.title(\"one\")")
    }
  }

  test("cards are added by the one picked, and into the one just added") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val after = page.locator("#fh-add-after")
      val inside = page.locator("#fh-add-inside")
      def add(name: String): Unit = {
        page.locator("#fh-card-add").click()
        page.locator(s"#fh-add-cards button[data-name='$name']").click()
      }
      card(page, "c.column(new {\n  c.title(\"one\")\n})")
      page.locator("#fh-pick").click()
      preview
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))

      add("row")
      assertThat(inside).isDisabled()
      after.click()
      assertThat(text).containsText("c.title(\"one\")  c.row(new {})")

      page.locator("#fh-card-add").click()
      // There, and not to be chosen.
      assertThat(page.locator("#fh-add-cards button[data-name=iff]"))
        .isDisabled()
      // Found by what it is called, and by its name in the text.
      for (find <- List("heading", "title")) {
        page.locator("#fh-add-find").fill(find)
        assertThat(page.locator("#fh-add-cards button[data-name=title]"))
          .containsText("Heading")
      }
      page.locator("#fh-add-close").click()
      add("title")
      assertThat(inside).isDisabled()
      page.locator("#fh-add-takes input").fill("two")
      inside.click()
      assertThat(preview.getByText("two").first).isVisible()

      add("entityCard")
      assertThat(page.locator("#fh-add-takes select"))
        .containsText("light.kitchen")
      after.click()
      assertThat(text).containsText("c.entityCard(dump.entities.light_kitchen)")
      assertThat(page.locator("#fh-add")).isHidden()
      assertThat(page.locator("#fh-card-remove")).isEnabled()
    }
  }

  private def addOption(form: Locator, name: String): Unit = {
    form.getByText("Add an option").click()
    form.locator(s".offers [data-name=$name]").click()
  }

  test("options and choices say what they are for") {
    editing() { page =>
      val form = page.locator("#fh-set")
      card(
        page,
        "c.column(new {\n  c.title(\"told\")\n  c.entityCard(dump.entities.light_kitchen)\n})"
      )
      page.locator("#fh-pick").click()
      val preview = page.frameLocator("#fh-preview-frame")
      assertThat(preview.getByText("told").first).isVisible()
      preview
        .getByText("Kitchen")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      val offer = form.locator(".offers [data-name=textOverflow]")
      assertThat(offer).isHidden()
      form.getByText("Add an option").click()
      assertThat(offer.locator("small")).not().isEmpty()
      offer.click()
      assertThat(offer).isHidden()
      assertThat(form.locator(".more .choice"))
        .containsText("slides one line by exactly what does not fit")
      form.locator(".more select").selectOption("scroll")
      form.locator(".more button").click()
      assertThat(page.locator(".cm-content"))
        .containsText(".textOverflow(\"scroll\")")
      assertThat(form.locator(".option select")).hasValue("scroll")
    }
  }

  test("a yes or no is a switch, and is on where it is added") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val form = page.locator("#fh-set")
      val switch = form.getByRole(AriaRole.SWITCH)
      card(
        page,
        "c.column(new {\n  c.title(\"slides\")\n  c.entitySlider(dump.entities.light_kitchen)\n})"
      )
      page.locator("#fh-pick").click()
      assertThat(preview.getByText("slides").first).isVisible()
      preview
        .getByText("Kitchen")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      addOption(form, "busyVisual")
      assertThat(switch).isChecked()
      form.locator(".more button").click()
      assertThat(text).containsText("light_kitchen).busyVisual(true)")
      switch.click()
      assertThat(text).containsText("light_kitchen).busyVisual(false)")
      assertThat(switch).not().isChecked()
    }
  }

  test("an icon is found by what it is called, or typed out") {
    editing() { page =>
      val text = page.locator(".cm-content")
      val field = page.locator("#fh-set [role=combobox]")
      val offers = page.locator("#fh-set [role=option]")
      card(
        page,
        "c.column(new {\n  c.title(\"icons\")\n  c.button(\"Press\", c.tap.navigate(\"home\")).icon(\"hue:bulb\")\n})"
      )
      page.locator("#fh-pick").click()
      val preview = page.frameLocator("#fh-preview-frame")
      assertThat(preview.getByText("icons").first).isVisible()
      preview
        .getByText("Press")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      // One of another set is an icon too.
      assertThat(field).hasValue("hue:bulb")
      val undrawn = page.getByText("Only mdi: icons can be drawn")
      assertThat(undrawn).isVisible()

      // By an alias: `food-steak` is also `beef`.
      field.fill("beef")
      offers
        .filter(new Locator.FilterOptions().setHasText("mdi:food-steak (beef)"))
        .click()
      assertThat(field).hasValue("mdi:food-steak")
      assertThat(undrawn).isHidden()
      assertThat(offers.first).isHidden()
      assertThat(text).containsText(".icon(\"mdi:food-steak\")")

      // The name itself before those with more to it, and by the keys.
      field.fill("mdi:fa")
      assertThat(offers.first).isVisible()
      field.fill("fan")
      assertThat(offers.first).containsText("fan")
      page.keyboard().press("ArrowDown")
      page.keyboard().press("Enter")
      assertThat(field).hasValue("mdi:fan")
      assertThat(text).containsText(".icon(\"mdi:fan\")")

      // What is typed is given, offered or not.
      field.fill("hue:lamp")
      page.keyboard().press("Tab")
      assertThat(text).containsText(".icon(\"hue:lamp\")")
    }
  }

  test("one of many entities is found by a part of its name") {
    val lamps = (1 to 60).toList.map(n =>
      FixtureEntity(
        s"light.lamp_$n",
        "on",
        Map("friendly_name" -> s"Lamp $n".asJson)
      )
    )
    editing(home = HouseFixture.kitchenLight :: lamps) { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val field = page.locator("#fh-set [role=combobox]")
      val offers = page.locator("#fh-set [role=option]")
      card(
        page,
        "c.column(new {\n  c.title(\"lamps\")\n  c.entityCard(dump.entities.light_kitchen)\n})"
      )
      page.locator("#fh-pick").click()
      assertThat(preview.getByText("lamps").first).isVisible()
      preview
        .getByText("Kitchen")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      assertThat(field).hasValue("Kitchen (light.kitchen)")

      // All of them at first, as far as anybody reads.
      field.click()
      assertThat(offers).hasCount(50)
      field.fill("lamp 33")
      assertThat(offers).hasText("Lamp 33 (light.lamp_33)")
      assertThat(offers.locator("b")).hasText("light")
      // Looking is no choice.
      page.keyboard().press("Escape")
      assertThat(field).hasValue("Kitchen (light.kitchen)")
      assertThat(offers.first).isHidden()

      // By its id, and a tap.
      field.fill("lamp_33")
      offers.first.click()
      assertThat(field).hasValue("Lamp 33 (light.lamp_33)")
      assertThat(offers.first).isHidden()
      assertThat(text).containsText("c.entityCard(dump.entities.light_lamp_33)")

      // And by the keys alone.
      field.fill("lamp 4")
      page.keyboard().press("ArrowDown")
      page.keyboard().press("Enter")
      assertThat(text).containsText("c.entityCard(dump.entities.light_lamp_40)")
    }
  }

  // `few` are a list to choose from, and many a field to find one in.
  for ((few, lamps) <- List(true -> 2, false -> 20))
    test(
      s"an entity given in another way is swapped for one of ${
          if (few) "few" else "many"
        }"
    ) {
      val home = HouseFixture.kitchenLight :: (1 to lamps).toList.map(n =>
        FixtureEntity(
          s"light.lamp_$n",
          "on",
          Map("friendly_name" -> s"Lamp $n".asJson)
        )
      )
      editing(home = home) { page =>
        val preview = page.frameLocator("#fh-preview-frame")
        val text = page.locator(".cm-content")
        val field =
          page.locator(if (few) "#fh-set select" else "#fh-set [role=combobox]")
        def choose(name: String): Unit =
          if (few) { val _ = field.first.selectOption(name) }
          else {
            field.fill(name)
            page.locator("#fh-set [role=option]").first.click()
          }
        card(
          page,
          "c.column(new {\n  c.title(\"lamps\")\n  c.entityCard(dump.lights.all.first)\n})"
        )
        page.locator("#fh-pick").click()
        assertThat(preview.getByText("lamps").first).isVisible()
        preview
          .getByText("Kitchen")
          .first
          .click(new Locator.ClickOptions().setForce(true))
        page.locator("#fh-card-form").click()
        if (few)
          assertThat(field.first.locator("option:checked"))
            .hasText("dump.lights.all.first")
        else
          assertThat(field).hasAttribute("placeholder", "dump.lights.all.first")
        choose("Lamp 2 (light.lamp_2)")
        assertThat(text).containsText(
          "c.entityCard(dump.entities.light_lamp_2)"
        )
      }
    }

  test("the cards of the last time are offered while new ones are looked up") {
    editing() { page =>
      val status = page.locator("#fh-status-cards")
      val listed = page.locator("#fh-add-cards")
      def list(name: String): String =
        s"""{"cards":[{"from":"own.pkl","name":"$name","doc":"","several":false,"takes":[]}],"entities":[],"areas":[],"floors":[]}"""
      var over = false
      page.route(
        command(page, "cards"),
        { route =>
          val node = route.request().url().split("node=").last
          val name = if (over) "after" else "before"
          val kept =
            s"""{"catalogue":${list(name)},"holds":$over,"looks":10}"""
          route.fulfill(
            new Route.FulfillOptions()
              .setContentType("application/json")
              .setBody(Json.obj(s"_${node}__output" -> kept.asJson).noSpaces)
          )
        }
      )
      card(page, "c.column(new {\n  c.title(\"one\")\n})")
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-add").click()
      assertThat(listed).hasText("before  own.pkl")
      assertThat(status).hasText("Refreshing cards…")
      over = true
      // What the server says once it has looked.
      val _ = page.evaluate(
        """() => {
          |  const editor = document.querySelector("fh-editor")
          |  const told = JSON.parse(editor.getAttribute("told"))
          |  told.cards = { looks: 11, why: null }
          |  editor.setAttribute("told", JSON.stringify(told))
          |}""".stripMargin
      )
      assertThat(listed).hasText("after  own.pkl")
      assertThat(status).hasText("")
    }
  }

  test("a change in the form says over the preview that it is being built") {
    editingOn() { (page, ts) =>
      val preview = page.frameLocator("#fh-preview-frame")
      val field = page.locator("#fh-set input[type=text]")
      val building = page.locator("#fh-building")
      def tap(title: String): Unit = preview
        .getByText(title)
        .first
        .click(new Locator.ClickOptions().setForce(true))
      card(page, "c.column(new {\n  c.title(\"one\")\n  c.title(\"two\")\n})")
      page.locator("#fh-pick").click()
      tap("one")
      page.locator("#fh-card-form").click()
      assertThat(field).hasValue("one")
      assertThat(building).isHidden()

      // The page hears late of the second text, which is the form's.
      ts.stallStreamAt("built&quot;:2", 3.seconds).unsafeRunSync()
      val _ = page.waitForResponse(
        command(page, "write"),
        () => { field.fill("first"); field.press("Tab") }
      )
      assertThat(building).isVisible()
      // The page under it is still there to tap.
      tap("two")
      assertThat(preview.getByText("first").first).isVisible()
      assertThat(building).isHidden()
      assertThat(field).hasValue("two")
    }
  }

  test("what is pressed while a change is on its way is done after it") {
    editing() { page =>
      val form = page.locator("#fh-card-form")
      val field = page.locator("#fh-set input[type=text]")
      card(page, "c.column(new {\n  c.title(\"one\")\n  c.title(\"two\")\n})")
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      form.click()
      assertThat(field).hasValue("one")

      var held = Option.empty[Route]
      page.route(command(page, "set"), r => held = Some(r))
      field.fill("first")
      // It is what leaves the field, too.
      page.locator("#fh-card-down").click()
      page.waitForCondition(() => held.isDefined)
      List("down", "move", "add", "remove").foreach(can =>
        assertThat(page.locator(s"#fh-card-$can")).isEnabled()
      )
      held.foreach(_.resume())
      assertThat(page.locator(".cm-content"))
        .containsText("c.title(\"two\")  c.title(\"first\")")
      assertThat(page.locator("#fh-card-down")).isDisabled()
      assertThat(field).hasValue("first")
    }
  }

  test("the text is shown once a change on its way is in it") {
    editing() { page =>
      val text = page.locator(".cm-content")
      val field = page.locator("#fh-set input[type=text]")
      card(page, "c.column(new {\n  c.title(\"one\")\n  c.title(\"two\")\n})")
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      assertThat(field).hasValue("one")

      var held = Option.empty[Route]
      page.route(command(page, "set"), r => held = Some(r))
      field.fill("first")
      page.locator("#fh-card-line").click()
      page.waitForCondition(() => held.isDefined)
      assertThat(field).isVisible()
      held.foreach(_.resume())
      assertThat(field).isHidden()
      assertThat(text).containsText("c.title(\"first\")")
      // Typed at once, it takes nothing from what was set.
      text.click()
      page.keyboard().press("Control+End")
      page.keyboard().`type`("// typed")
      assertThat(text).containsText("// typed")
      assertThat(text).containsText("c.title(\"first\")")
    }
  }

  test("what a picked card is given is changed in a form, and in the text") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val form = page.locator("#fh-set")
      val fields = form.locator("input[type=text]")
      val options = form.locator(".option")
      def tap(text: String): Unit =
        preview
          .getByText(text)
          .first
          .click(new Locator.ClickOptions().setForce(true))
      card(
        page,
        """c.column(new {
          |  c.title("one").columns(6)
          |  c.button("two", c.tap.toggle(dump.entities.light_kitchen))
          |  c.title("th" + "ree")
          |  for (t in List("four")) { c.title(t) }
          |  new c.SectionTitle { text = "five" }
          |})""".stripMargin
      )
      page.locator("#fh-pick").click()
      tap("one")
      assertThat(form).isHidden()
      // The text is at what was picked, and the form takes its place.
      assertThat(page.locator(".cm-activeLine")).containsText("\"one\"")
      page.locator("#fh-card-form").click()
      assertThat(text).isHidden()
      assertThat(fields).hasValue("one")
      assertThat(options).hasText("columns✕")
      assertThat(options.locator("input")).hasValue("6")

      // What is written goes into the text once it is left, by a tap too.
      fields.fill("first")
      tap("two")
      assertThat(text).containsText("c.title(\"first\").columns(6)")
      assertThat(preview.getByText("first").first).isVisible()

      assertThat(fields).hasValue("two")
      // What the tap does, then what that is given: a tap of its own, for one.
      val does = form.locator("label select")
      def titled(title: String) = new SelectOption().setLabel(title)
      does.first.selectOption(titled("Ask first"))
      form.locator("label span input[type=text]").first.fill("Sure?")
      does.nth(1).selectOption(titled("Turn lights off"))
      assertThat(text).containsText(
        "c.tap.confirmPopup(\"Sure?\", c.tap.lights.off(dump.entities.light_kitchen))"
      )
      does.first.selectOption(titled("Go to a page"))
      assertThat(text).containsText("c.tap.navigate(\"home\")")
      assertThat(does).hasCount(2)
      fields.fill("second")
      page.keyboard().press("Tab")
      assertThat(text)
        .containsText("c.button(\"second\", c.tap.navigate(\"home\"))")
      assertThat(page.locator("#fh-card-text")).containsText("second")

      tap("three")
      assertThat(form.locator("code")).hasText("\"th\" + \"ree\"")
      assertThat(fields).hasCount(0)

      // Options: added as calls, changed, and taken out again.
      tap("second")
      assertThat(fields).hasValue("second")
      val add = form.locator(".more button")
      addOption(form, "icon")
      assertThat(add).isDisabled()
      fields.last.fill("mdi:fan")
      add.click()
      assertThat(text).containsText("(\"home\")).icon(\"mdi:fan\")")
      assertThat(preview.locator("i.mdi-fan").first).isVisible()
      assertThat(form.locator(".offers [data-name=icon]")).hasCount(0)
      addOption(form, "vertical")
      add.click()
      assertThat(text).containsText(".icon(\"mdi:fan\").vertical()")
      options.first.locator("input").fill("mdi:lamp")
      page.keyboard().press("Tab")
      assertThat(text).containsText(".icon(\"mdi:lamp\").vertical()")
      form.getByTitle("Remove icon").click()
      assertThat(options).hasCount(1)
      assertThat(options).hasText("vertical✕")
      assertThat(text).containsText("(\"home\")).vertical()")

      // No form, and why; the next that has one shows it.
      val asForm = page.locator("#fh-card-form")
      val why = page.locator("#fh-card-why")
      tap("four")
      assertThat(why).containsText("a loop")
      assertThat(asForm).hasAttribute("aria-pressed", "true")
      assertThat(form).isHidden()
      tap("five")
      assertThat(why).containsText("no form")
      assertThat(form).isHidden()
      tap("second")
      assertThat(why).isEmpty()
      assertThat(fields).hasValue("second")

      page.locator("#fh-card-line").click()
      assertThat(form).isHidden()
      assertThat(text).isVisible()
      assertThat(page.locator(".cm-activeLine")).containsText("second")

      // With none picked, what to do; and a file is opened as its text.
      page.locator("#fh-card-form").click()
      page.locator("#fh-pick").click()
      assertThat(page.locator("#fh-form-none")).isVisible()
      page.locator("#fh-file-list li[data-name='site.pkl']").click()
      assertThat(text).isVisible()
    }
  }

  test("what is typed in the form while the cards are looked up is kept") {
    editing() { page =>
      var gone = false
      page.route(
        command(page, "cards"),
        { route =>
          val answer = route.fetch()
          val name = s"_${route.request().url().split("node=").last}__output"
          val kept = io.circe.parser
            .parse(answer.text())
            .flatMap(_.hcursor.get[String](name))
            .flatMap(io.circe.parser.parse)
            .fold(throw _, identity)
            .deepMerge(
              if (gone) Json.obj("holds" -> false.asJson) else Json.obj()
            )
          route.fulfill(
            new Route.FulfillOptions()
              .setResponse(answer)
              .setBody(Json.obj(name -> kept.noSpaces.asJson).noSpaces)
          )
        }
      )
      card(page, "c.column(new {\n  c.title(\"one\")\n})")
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()
      val title = page.locator("#fh-set input[type=text]").first
      assertThat(title).hasValue("one")
      assertThat(page.locator("#fh-status-cards")).hasText("")
      gone = true
      // Of the home's refresh, which the editor asks for the cards after.
      page.route(
        "**/system/dump/refresh",
        _.fulfill(
          new Route.FulfillOptions()
            .setContentType("application/json")
            .setBody("""{"status":"swapped"}""")
        )
      )
      val _ = page.waitForResponse(
        command(page, "cards"),
        () => page.locator("#fh-dump-refresh").click()
      )
      assertThat(page.locator("#fh-status-cards"))
        .hasText("Refreshing cards…")
      title.fill("half")
      gone = false
      val _ = page.evaluate(
        """() => {
          |  const editor = document.querySelector("fh-editor")
          |  const told = JSON.parse(editor.getAttribute("told"))
          |  told.cards = { looks: 1000, why: null }
          |  editor.setAttribute("told", JSON.stringify(told))
          |}""".stripMargin
      )
      assertThat(page.locator("#fh-status-cards")).hasText("")
      // Drawn anew, it would have lost the focus.
      page.keyboard().`type`("way")
      assertThat(title).hasValue("halfway")
      page.keyboard().press("Tab")
      assertThat(page.locator(".cm-content"))
        .containsText("c.title(\"halfway\")")
    }
  }

  test("what is typed in the form while a change is on its way is kept") {
    editing() { page =>
      val text = page.locator(".cm-content")
      val form = page.locator("#fh-set")
      val title = form.locator("input[type=text]").first
      val columns = form.locator(".option input")

      /** The answer of the command `name` held while `f` runs. */
      def held(name: String)(f: => Unit): Unit = {
        var route = Option.empty[Route]
        page.route(command(page, name), r => route = Some(r))
        f
        page.waitForCondition(() => route.isDefined)
        // The form is told once the card is looked up in the new text.
        val _ =
          page.waitForResponse(
            command(page, "look"),
            () => route.foreach(_.resume())
          )
        // Not before: it lets go of what is held.
        page.unroute(command(page, name))
        page.waitForTimeout(200)
      }
      card(
        page,
        "c.column(new { c.button(\"one\", " +
          "c.tap.toggle(dump.entities.light_kitchen)).columns(6) })"
      )
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("one")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      page.locator("#fh-card-form").click()

      held("set") {
        title.fill("first")
        columns.fill("1")
      }
      assertThat(text).containsText("c.button(\"first\"")
      // Drawn anew, it would have lost the focus, and the rest of what is typed.
      page.keyboard().`type`("2")
      assertThat(columns).hasValue("12")
      page.keyboard().press("Tab")
      assertThat(text).containsText(".columns(12)")

      // Its fields are drawn anew by another option, so until then none is typed in.
      held("option") {
        addOption(form, "icon")
        form.locator(".more input").fill("mdi:fan")
        form.locator(".more button").click()
        assertThat(title).isDisabled()
      }
      assertThat(title).isEnabled()
      assertThat(text).containsText(".icon(\"mdi:fan\")")
    }
  }

  test("a card that is off is picked as any other") {
    editing() { page =>
      card(
        page,
        """c.column(new {
          |  c.button("one", c.tap.toggle(dump.entities.light_kitchen)).disabled(true)
          |  c.button("two", c.tap.toggle(dump.entities.light_kitchen)).disabled(true)
          |})""".stripMargin
      )
      page.locator("#fh-pick").click()
      page
        .frameLocator("#fh-preview-frame")
        .getByText("two")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      assertThat(page.locator("#fh-card-text")).containsText("\"two\"")
    }
  }

  test("a picked card is moved by another, and into one") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val written = page.locator("#fh-card-text")
      def tap(text: String): Unit =
        preview
          .getByText(text)
          .first
          .click(new Locator.ClickOptions().setForce(true))
      def moveTo(from: String, to: String): Unit = {
        tap(from)
        page.locator("#fh-card-move").click()
        assertThat(page.locator("#fh-card-remove")).isHidden()
        tap(to)
        assertThat(page.locator("#fh-card-why")).containsText("Put c.title")
      }
      card(
        page,
        """c.column(new {
          |  c.title("one")
          |  c.row(new {
          |    c.title("two")
          |  })
          |  c.title("three")
          |})""".stripMargin
      )
      page.locator("#fh-pick").click()
      moveTo("one", "two")
      assertThat(page.locator("#fh-card-inside")).isDisabled()
      page.locator("#fh-card-after").click()
      assertThat(text).containsText("c.title(\"two\")    c.title(\"one\")  })")
      assertThat(written).hasText("c.title(\"one\")")
      assertThat(page.locator("#fh-card-remove")).isEnabled()
      // Drawn as it is now: "one" is beside "two".
      page.waitForCondition { () =>
        val tops = List("one", "two")
          .map(t => Option(preview.getByText(t).first.boundingBox()))
        tops.forall(_.isDefined) && tops.flatten.map(_.y).distinct.sizeIs == 1
      }

      moveTo("three", "two")
      page.locator("#fh-card-around").click()
      assertThat(written).containsText("c.row(new {")
      page.locator("#fh-card-inside").click()
      assertThat(text).containsText("c.title(\"one\")    c.title(\"three\")")
      page.waitForCondition { () =>
        val tops = List("one", "two", "three")
          .map(t => Option(preview.getByText(t).first.boundingBox()))
        // None while it is drawn again.
        tops.forall(_.isDefined) && tops.flatten.map(_.y).distinct.sizeIs == 1
      }
    }
  }

  test("a picked card is moved in its list, and stays the one picked") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val up = page.locator("#fh-card-up")
      val down = page.locator("#fh-card-down")
      val why = page.locator("#fh-card-why")
      val text = page.locator(".cm-content")

      // Its card is over the text while picking, so that it takes the tap.
      def tap(text: String): Unit =
        preview
          .getByText(text)
          .first
          .click(new Locator.ClickOptions().setForce(true))

      /** The texts in the preview, from the top. */
      def order(texts: String*): Unit =
        page.waitForCondition { () =>
          val tops =
            texts.map(preview.getByText(_).first.boundingBox()).map(_.y)
          tops == tops.sorted && tops.distinct.sizeIs == tops.size
        }
      def picked(text: String): Unit =
        page.waitForCondition(() =>
          preview
            .locator(".fh-cell[id]")
            .filter(new Locator.FilterOptions().setHasText(text))
            .last
            .evaluate("e => getComputedStyle(e).outlineStyle") == "solid"
        )

      card(
        page,
        """c.column(new {
          |  c.title("one")
          |  c.title("two") // of two
          |  for (t in List("three", "four")) { c.title(t) }
          |})""".stripMargin
      )
      page.locator("#fh-pick").click()
      tap("one")
      assertThat(page.locator("#fh-card-text")).hasText("c.title(\"one\")")
      assertThat(up).isDisabled()
      down.click()
      order("two", "one", "three")
      picked("one")
      // Past the loop, and no further.
      down.click()
      order("two", "three", "four", "one")
      picked("one")
      assertThat(down).isDisabled()
      assertThat(text).containsText("c.title(\"two\") // of two")
      assertThat(page.locator("#fh-file-list li.unsaved")).hasCount(1)

      tap("four")
      assertThat(why).containsText("a loop")
      assertThat(up).isDisabled()
      assertThat(down).isDisabled()

      page.locator("#fh-card-around").click()
      assertThat(page.locator("#fh-card-text")).containsText("c.column(new {")
      assertThat(why).containsText("not written in a list")

      tap("two")
      page.locator("#fh-card-remove").click()
      assertThat(preview.getByText("two")).hasCount(0)
      assertThat(text).not().containsText("of two")
      assertThat(page.locator("#fh-card")).isHidden()
      page.locator("#fh-undo").click()
      assertThat(preview.getByText("two").first).isVisible()
      assertThat(text).containsText("c.title(\"two\") // of two")

      // The text changed by hand: what was picked may be anywhere.
      tap("two")
      assertThat(down).isEnabled()
      write(page, "// mine")
      assertThat(page.locator("#fh-card")).isHidden()

      // Nor is what the server says of a text that is written on meanwhile.
      var asked = Option.empty[Route]
      page.route(command(page, "look"), r => asked = Some(r))
      tap("two")
      page.waitForCondition(() => asked.isDefined)
      write(page, "// more")
      val _ =
        page.waitForResponse(command(page, "look"), () => asked.get.resume())
      assertThat(page.locator("#fh-card")).isHidden()
    }
  }

  test(
    "a card tapped before the preview has the text is not taken for another"
  ) {
    editing() { page =>
      val one = page.frameLocator("#fh-preview-frame").getByText("one").first
      val why = page.locator("#fh-card-why")
      def tap(): Unit = one.click(new Locator.ClickOptions().setForce(true))
      card(page, "c.column(new {\n  c.title(\"one\")\n  c.title(\"two\")\n})")
      page.locator("#fh-pick").click()
      tap()
      assertThat(page.locator("#fh-card-text")).hasText("c.title(\"one\")")

      page.locator(".cm-content").click()
      page.keyboard().press("Control+End")
      (1 to 4).foreach(_ => page.keyboard().press("ArrowUp"))
      page.keyboard().press("End")
      page.keyboard().insertText("\n  c.title(\"zero\")")
      // Tapped while the text is still on its way.
      var held = Option.empty[Route]
      page.route(command(page, "write"), r => held = Some(r))
      tap()
      page.waitForCondition(() => held.isDefined)
      // Long enough to be looked up in the text before, were it not waited for.
      page.waitForTimeout(500)
      held.foreach(_.resume())
      page.unroute(command(page, "write"))
      assertThat(why).containsText("Tap the card again")
      assertThat(page.locator("#fh-card-remove")).isDisabled()
      assertThat(
        page.frameLocator("#fh-preview-frame").getByText("zero").first
      ).isVisible()
      tap()
      assertThat(page.locator("#fh-card-text")).hasText("c.title(\"one\")")
    }
  }

  test(
    "a file saved by another program is taken over, and unsaved text is kept"
  ) {
    editingOn() { (page, ts) =>
      val preview = page.frameLocator("#fh-preview-frame")
      val text = page.locator(".cm-content")
      val unsaved = page.locator("#fh-file-list li.unsaved")
      val file = os.Path(
        pathOf(page, "home-entry.pkl")
      )

      def elsewhere(titles: String*): Unit = {
        val cards = titles.map(t => s"  c.title(\"$t\")\n").mkString
        ts.edit(
          file,
          s"""amends "@fh-dashboard/entry.pkl"
             |import "@fh-dashboard/components.pkl" as c
             |access = c.access.public
             |card = c.column(new {
             |$cards})
             |""".stripMargin
        ).unsafeRunSync()
        assertThat(preview.getByText(titles.head).first).isVisible()
      }

      elsewhere("first", "second")
      assertThat(text).containsText("c.title(\"second\")")
      page.locator("#fh-pick").click()
      assertThat(preview.locator("html.fh-picking")).hasCount(1)
      preview
        .getByText("second")
        .first
        .click(new Locator.ClickOptions().setForce(true))
      assertThat(page.locator("#fh-card-text")).hasText("c.title(\"second\")")
      assertThat(page.locator("#fh-card-up")).isEnabled()
      assertThat(text).containsText("c.title(\"second\")")
      assertThat(unsaved).hasCount(0)

      def back(): Unit = {
        val _ = page.evaluate("() => window.dispatchEvent(new Event('focus'))")
      }
      elsewhere("third", "second")
      back()
      assertThat(text).containsText("c.title(\"third\")")

      write(page, "// mine")
      elsewhere("fourth", "second")
      val _ = page.waitForResponse(command(page, "open"), () => back())
      page.waitForTimeout(200)
      assertThat(text).containsText("// mine")
      assertThat(text).not().containsText("fourth")
      assertThat(unsaved).hasCount(1)

      val said = page.locator("#fh-status-msg")
      page.keyboard().press("Control+s")
      assertThat(said).containsText("was changed elsewhere since")
      assertThat(unsaved).hasCount(1)
      assert(os.read(file).contains("fourth"))
      page.keyboard().press("Control+s")
      assertThat(said).containsText("saved ✓")
      assertThat(unsaved).hasCount(0)
      assert(os.read(file).contains("// mine"))
    }
  }

  test("the editor has a way to the start page, wide or narrow") {
    editing() { page =>
      val editor = page.url()
      List(1200 -> 700, 390 -> 700).foreach { (w, h) =>
        page.setViewportSize(w, h)
        page.navigate(editor)
        page.locator("#fh-home").click()
        // In the same window: an installed app has no other way back.
        assertThat(page.locator("article.fh-entity")).isVisible()
        assertThat(page.locator("fh-editor")).hasCount(0)
      }
    }
  }

  test("a narrow page shows one pane at a time, and saves from any") {
    editing() { page =>
      val panes = Map(
        "Files" -> "#fh-files",
        "Editor" -> "#fh-main",
        "Preview" -> "#fh-preview"
      )
      def tab(name: String): Locator =
        page.locator("#fh-bar").getByText(name)
      def shown(name: String): Unit = panes.foreach { (of, pane) =>
        if (of == name) {
          assertThat(page.locator(pane)).isVisible()
          assertEquals(page.locator(pane).boundingBox().width, 390.0)
        } else assertThat(page.locator(pane)).isHidden()
      }

      panes.values.foreach(p => assertThat(page.locator(p)).isVisible())
      panes.keys.foreach(name => assertThat(tab(name)).isHidden())

      page.setViewportSize(390, 700)
      shown("Editor")
      val save = page.locator("#fh-save")
      assertThat(save).isDisabled()
      write(page, "// mine")

      tab("Preview").click()
      shown("Preview")
      val _ =
        page.waitForResponse(command(page, "save"), () => save.click())
      assertThat(page.locator("#fh-status-msg")).containsText("saved")
      assertThat(save).isDisabled()

      val preview = page.frameLocator("#fh-preview-frame")
      preview.getByText("Kitchen").first.hover()
      preview.getByText("go to line").click()
      shown("Editor")
      assertThat(page.locator(".cm-activeLine")).containsText("entityCard")

      tab("Files").click()
      shown("Files")
      page.locator("#fh-file-list li[data-name='site.pkl']").click()
      shown("Editor")
      assertThat(page.locator(".cm-content")).containsText("Over it")
    }
  }

  test("a narrow page tells what was picked under the preview") {
    editing() { page =>
      val preview = page.frameLocator("#fh-preview-frame")
      val main = page.locator("#fh-main")
      val peek = page.locator("#fh-peek")
      def tap(text: String): Unit =
        preview
          .getByText(text)
          .first
          .click(new Locator.ClickOptions().setForce(true))
      card(
        page,
        "c.column(new {\n  c.title(\"one\")\n  c.title(\"two\")\n  c.title(\"three\")\n})"
      )
      page.locator("#fh-pick").click()
      tap("one")
      assertThat(page.locator("#fh-card-text")).containsText("one")
      assertThat(peek).isHidden()

      page.setViewportSize(390, 700)
      page.locator("[data-pane=preview]").click()
      tap("two")
      assertThat(peek).containsText("c.title(\"two\")")
      page.locator("#fh-peek-edit").click()
      assertThat(main).isVisible()
      page.locator("#fh-card-form").click()
      assertThat(page.locator("#fh-set input")).hasValue("two")

      // Where it is to go is in the preview.
      page.locator("#fh-card-move").click()
      assertThat(main).isHidden()
      tap("three")
      assertThat(peek).containsText("Put c.title(\"two\") here?")
      page.locator("#fh-card-after").click()
      assertThat(page.locator(".cm-content"))
        .containsText("c.title(\"three\")  c.title(\"two\")")
      assertThat(peek).containsText("c.title(\"two\")")
    }
  }

  test("why the site does not compile stands under the line, until it does") {
    editingOn() { (page, ts) =>
      val message = page.locator(".fh-build-message")
      val status = page.locator("#fh-status-build")

      /** Ctrl+S, and the server told of the file as its watcher would be. */
      def save(): Unit = {
        val _ = page.waitForResponse(
          command(page, "save"),
          () => page.keyboard().press("Control+s")
        )
        val file = os.Path(
          pathOf(page, "home-entry.pkl")
        )
        ts.edit(file, os.read(file)).unsafeRunSync()
      }

      assertThat(status).isHidden()
      page.locator(".cm-content").click()
      page.keyboard().press("Control+End")
      page.keyboard().insertText("title = c.nope(1)\n")
      save()
      assertThat(message).containsText("Cannot find method `nope`")
      // A run to each colour.
      assertEquals(
        page.locator(".fh-build-at").allTextContents().asScala.mkString,
        "c.nope(1)"
      )
      assertThat(status).hasText("The site does not compile: home-entry.pkl:6")

      // From another file, its line is a click away.
      page.locator("#fh-file-list li[data-name='site.pkl']").click()
      assertThat(message).hasCount(0)
      status.click()
      assertThat(message).hasCount(1)
      assertThat(page.locator(".cm-activeLine")).hasText("title = c.nope(1)")

      page.keyboard().press("Control+Home")
      page.keyboard().insertText("// above\n")
      assertThat(message).hasCount(1)
      page.keyboard().press("Control+End")
      page.keyboard().press("Shift+ArrowUp")
      page.keyboard().press("Delete")
      save()
      assertThat(status).isHidden()
      assertThat(message).hasCount(0)
    }
  }
}
