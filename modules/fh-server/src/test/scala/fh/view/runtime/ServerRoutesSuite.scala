package fh.view.runtime

import fh.view.runtime.decide.{Shared, VarKey}
import fh.view.runtime.http.{
  AssetCache,
  FrontendAssets,
  PageActions,
  PageShell,
  PageWire,
  PwaAssets
}
import fh.view.runtime.render.{Datastar, PatchMode}
import fh.view.testkit.TestCard
import fh.view.runtime.RendererTestOps.*

import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.{
  CallDecl,
  CallField,
  CardDef,
  Dashboard,
  IdKind,
  LayoutNode,
  NodeId,
  SlotValue,
  Theme,
  Value,
  ValueExpr,
  ValueType
}
import fh.view.testkit.{PklFixture, TestAuth}
import io.circe.JsonObject
import scala.collection.immutable.ListMap
import org.http4s.*
import org.http4s.headers.`Content-Type`
import org.http4s.implicits.*
import org.typelevel.ci.{CIString, CIStringSyntax}

import scala.concurrent.duration.*

/** The routes a browser hits directly: the document, its view-state carriers,
  * the `/system/pkl` endpoints, and the helpers those rest on.
  */
class ServerRoutesSuite extends ServerHarness {

  /** As an SSE reconnect does, and every action POST in its body. */

  test("selection round-trip: a tab variable of 1 opens the index-1 panel") {
    val r = tabsRenderer
    val env = r.vars.env(Map(VarKey(NodeId.derived("c"), "tab") -> "1"))
    assertEquals(
      r.picks.chosen(Shared.of(Map.empty).viewing(env)),
      r.picks.openOf(Set("c_panel_0_1"))
    )
    assert(
      r.renderBody(Map.empty, vars = env)
        .contains("""id="c_panel_0_1"""")
    )
    assert(
      r.picks.selectionAnomalies(env).isEmpty,
      clue = r.picks.selectionAnomalies(env)
    )
  }

  test(
    "selection round-trip: a value no tab takes shows none + warns"
  ) {
    // `refusals` keeps such a value off the session; this is the guard behind.
    // A choice with no otherwise shows nothing at a value no case takes.
    val r = tabsRenderer
    val env = r.vars.env(Map(VarKey(NodeId.derived("c"), "tab") -> "abc"))
    assert(r.picks.chosen(Shared.of(Map.empty).viewing(env)).isEmpty)
    assert(!r.renderBody(Map.empty, vars = env).contains("c_panel_0_"))
    assertEquals(r.picks.selectionAnomalies(env).size, 1)
  }

  private def posting(key: String, t: ValueType) = CallDecl.Service(
    ValueExpr.literal("light/turn_on"),
    ListMap(IdKind.Entity -> List(ValueExpr.literal("light.a"))),
    ListMap(key -> ValueExpr(Value.Posted(key, t)))
  )

  private def posted(d: CallDecl, json: String) =
    PageActions
      .callBody(s"""{"posted":$json}""")
      .flatMap(b => PageActions.postedValues(d, b.posted))

  test("a posted value is decoded as its source declares") {
    assertEquals(
      posted(posting("v", ValueType.Int), """{"v":128}"""),
      Right(Map("v" -> 128L))
    )
    assertEquals(
      posted(posting("v", ValueType.Text), """{"v":"Fire, slow"}"""),
      Right(Map("v" -> "Fire, slow"))
    )
    assertEquals(
      posted(
        posting("v", ValueType.List(ValueType.Real)),
        """{"v":[120,100]}"""
      ),
      Right(Map("v" -> List(120.0, 100.0)))
    )
  }

  test("a press posting the wrong type, too little or too much is refused") {
    val int = posting("v", ValueType.Int)
    List("""{"v":"128"}""", """{"v":1.5}""", "{}", """{"v":1,"w":2}""")
      .foreach(json => assert(posted(int, json).isLeft, clue = json))
  }

  test("a body that is not an object of objects is refused") {
    List("brightness=1", "[1]", """{"posted":[1]}""", """{"seen":"x"}""")
      .foreach(body => assert(PageActions.callBody(body).isLeft, clue = body))
    assertEquals(
      PageActions.callBody(""),
      Right(PageActions.CallBody(None, JsonObject.empty, JsonObject.empty))
    )
  }

  test("seen must name exactly the fields the node sees, as they are now") {
    def seen(json: String) =
      PageActions.callBody(s"""{"seen":$json}""").toOption.get.seen
    val now = List(
      CallField.Service -> ("lock/unlock": SlotValue),
      CallField.Data("on") -> (true: SlotValue)
    )
    assertEquals(
      PageActions.seenRefusal(
        now,
        seen("""{"service":"lock/unlock","data":{"on":true}}""")
      ),
      None
    )
    assertEquals(
      PageActions.seenRefusal(
        now,
        seen("""{"service":"lock/lock","data":{"on":true}}""")
      ),
      Some("""service: "lock/lock" shown, "lock/unlock" now""")
    )
    assert(
      PageActions
        .seenRefusal(now, seen("""{"service":"lock/unlock"}"""))
        .isDefined
    )
    assert(
      PageActions
        .seenRefusal(
          now,
          seen("""{"service":"lock/unlock","data":{"on":true,"x":1}}""")
        )
        .isDefined
    )
    assert(
      PageActions
        .seenRefusal(Nil, seen("""{"service":"lock/unlock"}"""))
        .isDefined
    )
    assertEquals(PageActions.seenRefusal(Nil, JsonObject.empty), None)
  }

  test("escapeHtml neutralizes HTML metacharacters") {
    assertEquals(
      PageShell.escapeHtml("""A & B <x> "q" 'z'"""),
      "A &amp; B &lt;x&gt; &quot;q&quot; &#39;z&#39;"
    )
  }

  private def titleDash(slug: String, title: Option[String]): Dashboard =
    Dashboard(
      cards = Map(
        "col" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set("children")
        )
      ),
      card = LayoutNode.Component("col"),
      slug = slug,
      title = title
    )

  /** The banners are the theme's markup, so a page that shows them comes from
    * the library's theme, not a hand-built dashboard.
    */
  private lazy val libraryDash: Dashboard = PklFixture.buildDashboard(
    "home",
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |
      |card = c.title("x")
      |""".stripMargin
  )

  private def pageHtml(dash: Dashboard, query: String = ""): IO[String] =
    TestServer.resource(dash, Nil).use(_.page(query)).timeout(60.seconds)

  /** The page, and the site's stylesheet and script as it links them. */
  private def pageFiles(dash: Dashboard): IO[(String, String, String)] =
    TestServer
      .resource(dash, Nil)
      .use { ts =>
        def linked(html: String, ext: String) = {
          val url = s"assets/site-[0-9a-f]+[.]$ext".r
            .findFirstIn(html)
            .getOrElse(fail(s"no site $ext", clues(html)))
          ts.get(Uri.unsafeFromString(s"/$url")).flatMap { r =>
            assertEquals(r.status, Status.Ok)
            assertEquals(
              r.headers.get(ci"Cache-Control").map(_.head.value),
              Some("public, max-age=31536000, immutable")
            )
            r.as[String]
          }
        }
        for {
          html <- ts.page("")
          css <- linked(html, "css")
          js <- linked(html, "js")
        } yield (html, css, js)
      }
      .timeout(60.seconds)

  /** Strict, since the body is read after the server is gone. */
  private def response(
      uri: String,
      dash: Dashboard = titleDash("home", None)
  ): IO[Response[IO]] =
    TestServer
      .resource(dash, Nil)
      .use(_.get(Uri.unsafeFromString(uri)).flatMap(_.toStrict(None)))
      .timeout(60.seconds)

  test("the frontend bundles are served immutable, and only by built name") {
    // A rebuild is a new hashed URL, which makes `immutable` honest.
    val app = FrontendAssets.url("app")
    for {
      hit <- response("/" + app)
      cached = hit.headers.get(CIString("Cache-Control")).map(_.head.value)
      miss <- response("/web/app.js")
    } yield {
      assertEquals(hit.status, Status.Ok)
      assertEquals(cached, Some("public, max-age=31536000, immutable"))
      // A name the manifest does not list is not a route, so there is no
      // traversal to sanitise.
      assertEquals(miss.status, Status.NotFound)
    }
  }

  test("the PWA files are served, revalidated, and only the four of them") {
    // Fixed filenames the browser re-fetches to update, so revalidated: as
    // `immutable` a same-named redeploy would strand clients forever.
    for {
      manifest <- response("/manifest.webmanifest")
      sw <- response("/sw.js")
      icon <- response("/icon-512.png")
      cache = (r: Response[IO]) =>
        r.headers.get(CIString("Cache-Control")).map(_.head.value)
      miss <- response("/sw-ish.js")
      other <- response("/pwa/manifest.webmanifest")
    } yield {
      assertEquals(manifest.status, Status.Ok)
      assertEquals(
        manifest.headers.get[`Content-Type`].map(_.value),
        Some("application/manifest+json")
      )
      assertEquals(cache(manifest), Some("no-cache"))
      assertEquals(sw.status, Status.Ok)
      assertEquals(
        sw.headers.get[`Content-Type`].map(_.value),
        Some("application/javascript")
      )
      assertEquals(cache(sw), Some("no-cache"))
      assertEquals(icon.status, Status.Ok)
      assertEquals(
        icon.headers.get[`Content-Type`].map(_.value),
        Some("image/png")
      )
      assertEquals(cache(icon), Some("no-cache"))
      assertEquals(miss.status, Status.NotFound)
      // They live at the app root, not under `web/` or `pwa/`.
      assertEquals(other.status, Status.NotFound)
    }
  }

  test("a dashboard not served is a 404 page, its name escaped, linking home") {
    // An empty 404 leaves Chrome on its own error page, at no app URL.
    for {
      resp <- response("/d/%3Cb%3Enowhere")
      body <- resp.as[String]
    } yield {
      assertEquals(resp.status, Status.NotFound)
      assertEquals(
        resp.headers.get[`Content-Type`].map(_.mediaType),
        Some(MediaType.text.html)
      )
      assert(body.contains("No page '&lt;b&gt;nowhere'"), clue = body)
      assert(body.contains("""<a href="./">"""), clue = body)
    }
  }

  test("the manifest takes the background of the dashboard at /, per scheme") {
    // Both themeable members come from the dashboard at `/`, derived rather
    // than hardcoded so a retuned theme leaves no stale hex (ADR 0014). An
    // installed app caches the manifest, so a wrong value shows on a phone days
    // after the deploy.
    val themed = titleDash("home", None).copy(theme =
      Some(
        Theme(
          tokens = Map("primary-background-color" -> "#fafafa"),
          tokensDark = Map("primary-background-color" -> "#223344")
        )
      )
    )
    response("/manifest.webmanifest", themed).flatMap { r =>
      r.as[String].map { body =>
        val json = io.circe.parser.parse(body).toOption.get.hcursor
        val dark = json.downField("color_scheme_dark")

        // Pinned dark: a status bar is chrome, and the light value is a white
        // stripe above a dark page. When Chrome ships the override and
        // `ChromeColors.base` flips to light, these expectations change with
        // it.
        assertEquals(json.get[String]("theme_color").toOption, Some("#223344"))
        assertEquals(
          json.get[String]("background_color").toOption,
          Some("#223344")
        )

        // The override says the same, so the flip above is a one-word change.
        assertEquals(dark.get[String]("theme_color").toOption, Some("#223344"))
        assertEquals(
          dark.get[String]("background_color").toOption,
          Some("#223344")
        )

        assert(!body.contains("#fafafa"), clue = body)
      }
    }
  }

  test("a theme with ONE palette fills both the base and the override") {
    // A member left out falls back to the browser's white chrome on that
    // scheme.
    val themed = titleDash("home", None).copy(theme =
      Some(Theme(tokens = Map("primary-background-color" -> "#fafafa")))
    )
    response("/manifest.webmanifest", themed).flatMap { r =>
      r.as[String].map { body =>
        val json = io.circe.parser.parse(body).toOption.get.hcursor
        assertEquals(json.get[String]("theme_color").toOption, Some("#fafafa"))
        assertEquals(
          json
            .downField("color_scheme_dark")
            .get[String]("theme_color")
            .toOption,
          Some("#fafafa")
        )
      }
    }
  }

  test("a theme with no background token leaves the manifest as committed") {
    // No background, or an entrypoint that never evaluated, still gets an
    // installable manifest rather than a 500.
    response("/manifest.webmanifest").flatMap { r =>
      r.as[String].map { body =>
        val json = io.circe.parser.parse(body).toOption.get.hcursor
        assertEquals(json.get[String]("theme_color").toOption, Some("#111111"))
        assert(!body.contains("color_scheme_dark"), clue = body)
      }
    }
  }

  test("the page names an icon the server serves, and asks for no buffering") {
    TestServer
      .resource(titleDash("home", None), Nil)
      .use { s =>
        for {
          page <- s.pageResponse()
          html <- page.as[String]
          href = """<link rel="icon" href="([^"]+)">""".r
            .findFirstMatchIn(html)
            .map(_.group(1))
          icon <- href.traverse(h => s.get(Uri.unsafeFromString(s"/$h")))
        } yield {
          assertEquals(
            page.headers.get(CIString("X-Accel-Buffering")).map(_.head.value),
            Some("no")
          )
          assertEquals(icon.map(_.status), Some(Status.Ok), clue = html)
        }
      }
      .timeout(60.seconds)
  }

  test("every stream asks for no buffering") {
    TestServer
      .resource(titleDash("home", None), Nil)
      .use { s =>
        List(
          s"/sse/dashboard/${s.slug}/patch",
          s"/sse/dashboard/${s.slug}/recover",
          // Refused, and told to reload.
          "/sse/dashboard/gone/patch?conn=c"
        ).traverse_(uri =>
          s.get(Uri.unsafeFromString(uri)).map { r =>
            assertEquals(
              r.contentType.map(_.mediaType),
              Some(MediaType.`text/event-stream`),
              clue = uri
            )
            assertEquals(
              r.headers.get(CIString("X-Accel-Buffering")).map(_.head.value),
              Some("no"),
              clue = uri
            )
          }
        )
      }
      .timeout(60.seconds)
  }

  test("the page head links the manifest and registers the service worker") {
    pageHtml(titleDash("home", None)).map { html =>
      assert(
        html.contains(
          s"""<link rel="manifest" href="${PwaAssets.manifestUrl}">"""
        ),
        clue = html
      )
      // Nothing in the page spells `sw.js` out.
      assert(html.contains(s"fhRegisterSw('${PwaAssets.swUrl}')"), clue = html)
      // An unregistered SW is silent by design, so the call's presence is all
      // the page can assert.
      assert(
        FrontendAssets.content("shell").contains("window.fhRegisterSw="),
        clue = "shell must define fhRegisterSw"
      )
    }
  }

  test("a page on its way out stops painting connection banners") {
    // Navigating away aborts the stream, so the outgoing document would report
    // an outage. The base CSS hides the banners by the class set on `pagehide`;
    // `components.test.pkl` pins that half.
    IO {
      val shell = FrontendAssets.content("shell")
      // No quote character: the minifier rewrites string literals to backticks.
      assert(shell.contains("fh-leaving"), clue = shell)
      // `fhScroll`'s offset save, and this one.
      assertEquals(
        shell.sliding("pagehide".length).count(_ == "pagehide"),
        2,
        clue = shell
      )
    }
  }

  test("the phone's chrome follows the theme's background, per scheme") {
    val themed = titleDash("home", None).copy(theme =
      Some(
        Theme(
          tokens = Map("primary-background-color" -> "#fafafa"),
          tokensDark = Map("primary-background-color" -> "#111111")
        )
      )
    )
    pageHtml(themed).map { html =>
      assert(
        html.contains(
          """<meta name="theme-color" media="(prefers-color-scheme: light)" content="#fafafa" data-fh-head>"""
        ),
        clue = html
      )
      assert(
        html.contains(
          """<meta name="theme-color" media="(prefers-color-scheme: dark)" content="#111111" data-fh-head>"""
        ),
        clue = html
      )
      // An unqualified theme-color would win over either and pin one scheme.
      assertEquals(
        html.sliding(MetaTag.length).count(_ == MetaTag),
        2,
        clue = html
      )
    }
  }

  // The shell's own code names the attribute, so count the tags.
  private val MetaTag = """<meta name="theme-color""""

  test("a theme with ONE palette paints both schemes with it") {
    // A missing tag means the browser paints its own white chrome above a page
    // the theme coloured: the reported symptom.
    val lightOnly = titleDash("home", None).copy(theme =
      Some(Theme(tokens = Map("primary-background-color" -> "#fafafa")))
    )
    pageHtml(lightOnly).map { html =>
      assert(
        html.contains(
          """<meta name="theme-color" media="(prefers-color-scheme: dark)" content="#fafafa" data-fh-head>"""
        ),
        clue = html
      )
      assertEquals(
        html.sliding(MetaTag.length).count(_ == MetaTag),
        2,
        clue = html
      )
    }
  }

  test("a theme that names no background emits no theme-color at all") {
    // No meta keeps the browser's own chrome, which at least matches the
    // device.
    pageHtml(titleDash("home", None)).map { html =>
      assert(!html.contains(MetaTag), clue = html)
    }
  }

  test("the connection-lost banner LATCHES once the retries are exhausted") {
    // Every fetch type but retrying/error/retries-failed is "fine", so without
    // a latch any later event cleared the banner, and the 600ms debounce could
    // swallow the failure before it painted.
    pageHtml(libraryDash).map { html =>
      val handler = html.linesIterator
        .find(_.contains(s"data-on:${PageWire.StreamEvent}"))
        .getOrElse(fail(s"no stream handler in the shell: $html"))
      assert(handler.contains("$_sse >= 2 ? 2 :"), clue = handler)
      assert(handler.contains("'retries-failed' ? 2"), clue = handler)
      assert(handler.contains("'retrying'"), clue = handler)
      assert(html.contains("""data-show="$_sse == 1""""), clue = html)
      assert(html.contains("""data-show="$_sse >= 2""""), clue = html)
      // A blip is not latched: 1 must fall back to 0, or an ordinary refetch
      // pins "Reconnecting…".
      assert(!handler.contains("$_sse >= 1"), clue = handler)
      // The shell's own posts (Back and Forward) are sent once, as a tap is.
      val posts = "@post\\(".r.findAllMatchIn(html).size
      val once =
        """@post\('[^']*'(?:\s*\+\s*[\w.$]+)?,\s*\{retryMaxCount: 0""".r
      assert(posts > 0, clue = html)
      assertEquals(once.findAllMatchIn(html).size, posts, clue = html)
    }
  }

  test("only the STREAM's own fetch moves the connection banner") {
    // `datastar-fetch` fires for every fetch: bound directly, a rejected click
    // raised "Reconnecting…" on a live stream and a stream frame hid it during
    // a failed POST. The shell splits per event, since a debounced handler sees
    // only its window's last event, so the page must bind the filtered event.
    pageHtml(titleDash("home", None)).map { html =>
      val handler = html.linesIterator
        .find(_.contains(s"data-on:${PageWire.StreamEvent}"))
        .getOrElse(fail(s"no stream handler in the shell: $html"))
      assert(handler.contains("debounce"), clue = handler)
      assert(!html.contains("data-on:datastar-fetch__debounce"), clue = html)
      // The shell is inlined into this page, so both halves are checked.
      // Matched loosely, since the bundle is minified.
      val emitters =
        html
          .sliding(PageWire.StreamEvent.length)
          .count(_ == PageWire.StreamEvent)
      assert(emitters >= 2, clue = s"only $emitters mention(s) of the event")
      assert(
        html.contains("document.body"),
        clue = "shell.ts no longer filters the stream event to the <body> fetch"
      )
    }
  }

  test("the page restores its scroll offset, last of all") {
    // Crossing dashboards by a page load (ADR 0002) is a new document, which
    // holds a streaming fetch, so neither bfcache nor the browser restores the
    // offset.
    // Last in the body: the restore reads the document height.
    for {
      html <- pageHtml(titleDash("home", None))
    } yield {
      assert(html.contains("window.fhScroll="), html)
      // Bare substrings, since the shell is minified. `manual` matters: the
      // browser's `auto` restore would otherwise re-apply its own offset, 0
      // here, after ours.
      assert(html.contains("fh.scroll."), html)
      assert(html.contains("scrollRestoration"), html)
      assert(html.contains("manual"), html)
      // A separate script tag: a parse error in the shell does not stop it, so
      // a broken shell becomes a named console error.
      assert(html.contains("if(window.fhScroll)"), html)
      assert(
        html.contains("console.error('fh: the page shell did not run"),
        html
      )
      val call =
        s"<script>${PageShell.scrollCall}</script>"
      assert(html.contains(call), html)
      val after = html.drop(html.indexOf(call) + call.length)
      assertEquals(
        after.linesIterator.map(_.trim).filter(_.nonEmpty).toList,
        List("</body>", "</html>"),
        clue = html
      )
    }
  }

  test("the data-init SSE URL carries what the page is showing") {
    // The first connect carries no view state (data-init fires before Datastar
    // merges descendants' data-signals); the choices are on the session.
    val dash = titleDash("home", None)
    for {
      restored <- pageHtml(dash)
      plain <- pageHtml(dash)
    } yield {
      // The version this document was rendered at, so the first connect resumes
      // instead of inner-patching a body the document already has.
      List(
        PageWire.ReloadHashSignal,
        PageWire.PatchHashSignal,
        PageWire.partField(0, PageWire.SendSignal)
      ).foreach(f =>
        assert(
          restored.contains(s"${PageWire.cursorParam(f)}="),
          clue = (f, restored)
        )
      )
      assert(
        plain.contains(
          s"patch?${PageWire.cursorParam(PageWire.ReloadHashSignal)}="
        ),
        plain
      )
      // The default retry mode treats a stream the server ended as finished,
      // and ending it is how the server closes a stalled connection.
      assert(plain.contains("retry:'always'"), plain)
      // The default of 10 is for the page's whole life
      // (`DatastarMorphContractSuite`).
      assert(plain.contains("retryMaxCount:10000"), plain)
      // The cursor is `_`-prefixed so the default filter drops it; this include
      // puts it on the one request that reads it. The value is checked:
      // `SseRetry` interpolates `SseInclude`, and an object `val` reading one
      // declared later silently gets `null`. That shipped `include:'null'`, so
      // reconnects arrived with no cursor, `conn` or tab, and `CursorSuite`
      // could not see it.
      assert(
        plain.contains(s"filterSignals:{include:'${PageWire.SseInclude}'"),
        clue = (PageWire.SseInclude, plain)
      )
    }
  }

  test("page <title> uses the dashboard's authored title when present") {
    pageHtml(titleDash("home", Some("My Home"))).map { html =>
      assert(
        html.contains(s"""<title id="${PageShell.TitleId}">My Home</title>""")
      )
    }
  }

  test("page <title> falls back to the slug when no title is authored") {
    pageHtml(titleDash("energy", None)).map { html =>
      assert(
        html.contains(s"""<title id="${PageShell.TitleId}">energy</title>""")
      )
    }
  }

  test("page <title> escapes an authored title") {
    pageHtml(titleDash("x", Some("A & <B>"))).map { html =>
      assert(
        html.contains(
          s"""<title id="${PageShell.TitleId}">A &amp; &lt;B&gt;</title>"""
        )
      )
    }
  }

  test(
    "/system/pkl serves the byte-identical workspace scaffold to `fh init`"
  ) {
    // Machine-agnostic, so the harness's bare workspace is fine.
    TestServer
      .resource(titleDash("home", None), Nil)
      .use { ts =>
        def get(path: String) =
          ts.get(Uri.unsafeFromString(path))
            .flatMap(r => r.bodyText.compile.string.map((r.status, _)))
        (
          get("/system/pkl/base.pkl"),
          get("/system/pkl/PklProject"),
          get("/system/pkl/gitignore")
        ).tupled
      }
      .timeout(60.seconds)
      .map { (base, consumer, gitignore) =>
        assertEquals(base._1, Status.Ok)
        assertEquals(base._2, fh.view.build.AddonBootstrap.BaseManifest)
        assertEquals(consumer._2, fh.view.build.AddonBootstrap.ConsumerManifest)
        assertEquals(
          gitignore._2,
          fh.view.build.AddonBootstrap.GitignoreTemplate
        )
      }
  }

  test(
    "a page, a script, a refusal and a miss all carry the security headers"
  ) {
    TestServer
      .resource(titleDash("home", None), Nil)
      .use { ts =>
        val script = fh.view.runtime.http.FrontendAssets.url("datastar")
        List(
          ts.pageResponse() -> Status.Ok,
          ts.get(Uri.unsafeFromString(s"/$script")) -> Status.Ok,
          ts.run(Request[IO](Method.GET, uri"/system/pkl/base.pkl"), None) ->
            Status.Unauthorized,
          ts.get(uri"/web/nothing.js") -> Status.NotFound
        ).traverse_ { (answer, status) =>
          answer.map { r =>
            assertEquals(r.status, status)
            def header(name: CIString) =
              r.headers.get(name).map(_.head.value)
            assertEquals(header(ci"X-Content-Type-Options"), Some("nosniff"))
            assertEquals(header(ci"Referrer-Policy"), Some("same-origin"))
          }
        }
      }
      .timeout(60.seconds)
  }

  test("/system/pkl is refused without an admin, whatever it is asked for") {
    TestServer
      .resource(titleDash("home", None), Nil)
      .use { ts =>
        ts.auth.sessionFor(TestAuth.guest).flatMap { guest =>
          List(
            "packages",
            "packages/fh-home@1.0.0",
            "dump.pkl",
            "base.pkl",
            "PklProject",
            "gitignore"
          ).traverse { path =>
            val uri = Uri.unsafeFromString(s"/system/pkl/$path")
            val req = Request[IO](Method.GET, uri)
            (ts.run(req, None), ts.run(req, Some(guest)))
              .mapN((anon, notAdmin) => (path, anon.status, notAdmin.status))
          }
        }
      }
      .map(
        _.foreach((path, anon, notAdmin) =>
          assertEquals(
            (anon, notAdmin),
            (Status.Unauthorized, Status.Forbidden),
            clue = path
          )
        )
      )
  }

  test("page serves both connection indicators (SSE transport + HA feed)") {
    pageHtml(libraryDash).map { html =>
      assert(html.contains(PageWire.HaDownSignal), html)
      // Transport-down is derived client-side from the shell's own
      // [[PageWire.StreamEvent]], not `datastar-fetch`, which fires for every
      // fetch. Both are dispatched on `document` without bubbling, so
      // `__window` would never fire.
      assert(html.contains(s"data-on:${PageWire.StreamEvent}__document"), html)
      assert(html.contains("retries-failed"), html)
      assert(!html.contains("data-on-interval"), html)
      // Otherwise it paints before Datastar loads and flashes on every page
      // load.
      html
        .split("<")
        .filter(_.contains("data-show="))
        .foreach(tag => assert(tag.contains("""style="display:none""""), tag))
      assert(html.contains("Reconnecting to the dashboard"), html)
      assert(html.contains("Home Assistant unavailable"), html)
      assert(html.contains("fh-offline-sse"), html)
      assert(html.contains("fh-offline-ha"), html)
    }
  }

  test("a deferred stylesheet does not block the first paint") {
    val themed = titleDash("home", None).copy(theme =
      Some(
        Theme(
          stylesheets = List("https://example.test/frame.css"),
          deferredStylesheets = List("https://example.test/icons.css")
        )
      )
    )
    // Linked as the local copy the asset cache fetched at boot.
    def cached(url: String) = s"assets/${AssetCache.hashName(url)}"
    val frame = cached("https://example.test/frame.css")
    val icons = cached("https://example.test/icons.css")
    pageHtml(themed).map { html =>
      assert(
        html.contains(
          s"""<link rel="stylesheet" href="$frame" data-fh-head>"""
        ),
        clue = html
      )
      assert(
        html.contains(
          s"""<link rel="preload" as="style" href="$icons" onload="this.onload=null;this.rel='stylesheet'" data-fh-head>"""
        ),
        clue = html
      )
      // Without JS the preload never becomes a stylesheet.
      assert(
        html.contains(
          s"""<noscript><link rel="stylesheet" href="$icons"></noscript>"""
        ),
        clue = html
      )
      // A normal link would restore the blocking fetch. The `<noscript>` copy
      // is inert while scripting is on.
      val blocking = html.linesIterator
        .filter(l =>
          l.contains("rel=\"stylesheet\"") && !l.contains("noscript")
        )
        .toList
      // The theme's, then the site's own, whose rules come last (ADR 0020).
      assertEquals(blocking.length, 2, clue = blocking.toString)
      assert(blocking.last.contains("assets/site-"), blocking.toString)
      assert(html.indexOf("assets/site-") > html.indexOf(icons), html)
    }
  }

  test(
    "a theme's inline scripts are set-up bodies in the site's file, verbatim"
  ) {
    // Authored in the theme, and emitted raw: escaping would break its JS.
    val js = "document.addEventListener('pointerdown',e=>{if(e.x<1)return});"
    val dash = titleDash("home", None)
      .copy(theme = Some(Theme(inlineScripts = List(js))))
    pageFiles(dash).map { (html, _, script) =>
      assert(script.contains(s"function(){$js\n}"), script)
      assert(script.contains("\"theme:0\""), script)
      assert(!html.contains(js), html)
    }
  }

  test("card scripts are in the site's file once each, ahead of the theme's") {
    // A theme cannot drop a card's script; the page runs each once, by card.
    val aJs = "document.addEventListener('pointermove',()=>{});"
    val bJs = "document.addEventListener('pointerup',()=>{});"
    val themeJs = "void 0;"
    val base = titleDash("home", None)
    val dash = base.copy(
      cards = base.cards ++ Map(
        "a" -> TestCard("<i></i>", script = Some(aJs)),
        "b" -> TestCard("<b></b>", script = Some(bJs))
      ),
      theme = Some(Theme(inlineScripts = List(themeJs)))
    )
    pageFiles(dash).map { (_, _, script) =>
      assert(script.startsWith("fhScripts(["), script)
      assertEquals(script.lastIndexOf("fhScripts(["), 0)
      List(aJs, bJs).foreach { js =>
        assert(script.contains(js), script)
        assertEquals(script.indexOf(js), script.lastIndexOf(js), script)
      }
      assert(script.indexOf("\"a\",") < script.indexOf(aJs), script)
      assert(script.indexOf(bJs) < script.indexOf("\"theme:0\""), script)
    }
  }

  test("two cards carrying one script fail the build") {
    val base = titleDash("home", None)
    val shared = TestCard("<i></i>", script = Some("void 0;"))
    val dash =
      base.copy(cards = base.cards ++ Map("a" -> shared, "b" -> shared))
    assert(
      dash
        .validate()
        .exists(_.contains("cards 'a', 'b' carry the same script")),
      dash.validate()
    )
  }

  test("patchElements collapses multi-line fragments to a single data line") {
    val sse = Datastar.patchElements("<div>\n  <span>x</span>\n</div>")
    assertEquals(sse.eventType, Some("datastar-patch-elements"))
    assertEquals(sse.data, Some("elements <div> <span>x</span> </div>"))
    assert(!sse.data.get.contains("\n"), clue = sse.data)
  }

  test("patchElements is unchanged for single-line fragments") {
    assertEquals(
      Datastar.patchElements("""<div id="c">x</div>""").data,
      Some("""elements <div id="c">x</div>""")
    )
  }

  test(
    "multi-line patches prefix EVERY data line (http4s renders 'data:' once)"
  ) {
    // http4s 0.23 writes `data: ` once, then the string verbatim, so each
    // Datastar line needs its own prefix or the client drops it (a navigate or
    // popup body stayed empty until a refresh).
    val open = Datastar
      .patch(
        """<dialog id="x">hi</dialog>""",
        PatchMode.Append,
        Some("#popups")
      )
      .render
    assert(open.contains("data: selector #popups"), clue = open)
    assert(open.contains("data: mode append"), clue = open)
    assert(
      open.contains("""data: elements <dialog id="x">hi</dialog>"""),
      clue = open
    )
    assert(!open.contains("\nmode append"), clue = open)
    assert(!open.contains("\nelements "), clue = open)

    val inner =
      Datastar
        .patch("<i>e</i>", PatchMode.Inner, Some("#root"))
        .render
    assert(inner.contains("data: selector #root"), clue = inner)
    assert(inner.contains("data: mode inner"), clue = inner)
  }

}
