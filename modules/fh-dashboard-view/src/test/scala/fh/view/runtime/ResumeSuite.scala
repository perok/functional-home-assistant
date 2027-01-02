package fh.view.runtime

import org.typelevel.otel4s.trace.Tracer
import fh.view.build.{Minifier, SystemPkl}
import fh.view.telemetry.{Logging, Meters}
import fh.view.runtime.decide.Reached
import fh.view.runtime.decide.VarKey
import fh.view.runtime.homeassistant.{ServiceCalls, StateStore}
import fh.view.runtime.http.{AssetCache, PageActions, Server}
import fh.view.runtime.render.{PageHead, SseFrame}
import fh.view.runtime.session.{LiveSite, PageWire, RendererState, Sessions}
import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.Conds

import api.homeassistant.HomeAssistantApi
import cats.effect.IO
import cats.effect.std.Supervisor
import fh.view.model.{
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  Op,
  SitePaths,
  Value,
  ValueExpr,
  TemplateSlot,
  Theme
}
import fh.view.testkit.{FakeHomeAssistant, FixtureEntity, PklFixture, TestAuth}
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.Json
import org.http4s.*
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** Resume on reconnect (ADR 0011). A wrong resume is silent, stale values
  * forever, since the server believes the browser is current, so each test
  * asserts both what the client gets and whether the full repaint
  * ([[ServerHarness.BodyRepaint]]) was used.
  */
class ResumeSuite extends ServerHarness {

  private val cold = Map("sensor.a" -> es("sensor.a", "cold"))

  test("cursorOf reads the resume cursor off the datastar signal param") {
    assertEquals(
      PageWire.cursorOf(Request[IO](Method.GET, uri"/sse/dashboard/d/patch")),
      None
    )
  }

  test("a non-empty batch advances the SEND number, and nothing else") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        batch <- v.change(es("sensor.a", "hot"))
        at <- v.cursor
      } yield {
        val raw = batch.map(_.render)
        assertEquals(raw.size, 2, clue = raw)
        assert(
          raw.last.contains(
            s""""${PageWire.SendSignal}":${at.sends.head.store}"""
          ),
          raw
        )
        // The hashes are constant for a renderer's life, and every signal is
        // serialised into every request, so a batch does not repeat them.
        assert(!raw.last.contains(PageWire.ReloadHashSignal), clue = raw)
        assert(!raw.last.contains(PageWire.PatchHashSignal), clue = raw)
      }
    }
  }

  test("a valid cursor resumes with the changed fragment, no body repaint") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        // Recorded and not pulled: the page was away.
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        opening <- v.reconnectAt(v.documentSend)
      } yield {
        assert(opening.contains(">hot<"), clue = opening)
        assert(!opening.contains(BodyRepaint), clue = opening)
      }
    }
  }

  /** The batch that took the member out was lost, so which members the page
    * shows is not known and the host is filled without the departed one: one
    * host, not the body. A page that lost nothing gets the remove alone ("a
    * returning page, its position ahead of its cursor included, ...").
    */
  test("a member that LEFT in a batch lost in flight is filled out") {
    val lights = List("light.a", "light.b", "light.c", "light.d")
    live(
      dynDash,
      lights.map(id => id -> on(id)).toMap + ("light.z" -> off("light.z"))
    ) { ts =>
      for {
        v <- ts.viewer()
        // The first membership change always repaints wholesale: there is no
        // per-entity base yet.
        _ <- v.change(on("light.z"))
        applied <- v.cursor
        left <- v.change(off("light.b"))
        opening <- v.reconnectAt(applied.sends.head)
      } yield {
        assertEquals(elementPatches(left).size, 1, clue = left)
        assert(opening.contains("selector #c\n"), clue = opening)
        assert(opening.contains("mode inner"), clue = opening)
        assert(opening.contains("id=\"c_light_a\""), clue = opening)
        assert(!opening.contains("id=\"c_light_b\""), clue = opening)
        assert(!opening.contains(BodyRepaint), clue = opening)
      }
    }
  }

  /** The source log is the store's, written whether or not anyone watches, so a
    * cursor from before a stretch nobody watched is resumed with what changed.
    */
  test("a stretch nobody watched is resumed, not repainted") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- v.change(es("sensor.a", "hot"))
        before <- v.cursor
        _ <- ts.record(FixtureEntity("sensor.a", "warm"))
        opening <- v.reconnectAt(before.sends.head)
      } yield {
        assert(!opening.contains(BodyRepaint), clue = opening)
        assert(opening.contains(">warm<"), clue = opening)
      }
    }
  }

  /** The set logs each member's arrival and departure, so a page catching up is
    * sent those since its position, however far that is ahead of the cursor it
    * last sent.
    */
  test(
    "a returning page, its position ahead of its cursor included, gets only the members that changed"
  ) {
    val lights = List("light.a", "light.b", "light.c", "light.d")
    live(
      dynDash,
      lights.map(id => id -> on(id)).toMap + ("light.z" -> off("light.z"))
    ) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("light.z", "on"))
        _ <- ts.record(FixtureEntity("light.b", "off"))
        patches <- v.pull.map(elementPatches)
      } yield {
        val sent = patches.mkString("\n")
        assertEquals(patches.size, 2, clue = patches)
        assert(patches.exists(_.contains("mode remove")), clue = sent)
        assert(sent.contains("selector #c_light_b"), clue = sent)
        assert(sent.contains("""id="c_light_z""""), clue = sent)
        // No repaint of the set, and no member that did not change.
        assert(!sent.contains("mode inner"), clue = sent)
        assert(!sent.contains("""id="c_light_c""""), clue = sent)
      }
    }
  }

  /** A page's members are those of the snapshot it renders. */
  test("a page shows the step's members") {
    val off = Map("light.a" -> es("light.a", "off"))
    val dash = Dashboard(
      cards = Sets.cards ++ Map("pill" -> TestCard("<b>{{state}}</b>")),
      card = Sets.node(
        candidates = List("light.a"),
        members = Map(
          "light.a" -> Sets.Member(
            List(
              Sets.Clause(
                Some(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
                LayoutNode.Component(
                  "pill",
                  Slots.values(
                    Map(
                      "state" -> TemplateSlot(
                        ValueExpr(Value.Entity(Some("light.a")))
                      )
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
    val renderer = TestRenderer(dash)
    (for {
      store <- StateStore.inMemory(off)
      ref <- SignallingRef[IO].of(RendererState.Ready(renderer))
      site <- LiveSite.of(
        Map("dashboard" -> ref),
        Map.empty,
        SitePaths.flat(None),
        None
      )
      sessions <- Sessions.create
      fake <- FakeHomeAssistant.create(Nil)
      page <- Supervisor[IO].use { supervisor =>
        val server = new Server(
          ServiceCalls.asInstance(HomeAssistantApi.fromWs(fake)),
          store,
          site,
          sessions,
          TestAuth.openGate,
          supervisor,
          AssetCache.empty,
          Signal.constant(true),
          SystemPkl.empty,
          dumpRefresh = None,
          Server.SessionWindows.default,
          Tracer.noop,
          Logging.console,
          Meters.noop,
          fetches = None,
          Minifier.none
        )
        // A page reads the snapshot the slug's step published.
        server.dashboardSteps.compile.drain.background.use { _ =>
          for {
            live <- server.liveSlug("dashboard")
            _ <- live.published.discrete
              .collectFirst { case Some(_) => () }
              .compile
              .drain
            _ <- store.update(es("light.a", "on"))
            now <- store.version
            _ <- live.published.discrete
              .collectFirst { case Some(at) if at.version >= now => () }
              .compile
              .drain
            resp <- server.routes.orNotFound.run(
              Request[IO](Method.GET, uri"/d/dashboard")
            )
            body <- resp.bodyText.compile.string
          } yield body
        }
      }
    } yield page).timeout(60.seconds).map { page =>
      assert(page.contains("id=\"c_light_a\""), clue = page)
    }
  }

  test("every doubt about the cursor falls back to the full body repaint") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- v.change(es("sensor.a", "hot"))
        c <- v.cursor
        none <- ts.reconnect(None, Some(v.document.conn))
        forgotten <- ts.reconnect(Some(c))
        before <- v.reconnectAt(
          v.documentSend.copy(store = v.documentSend.store - 1)
        )
        // The counter is the process's, which other suites move too.
        future <- v.reconnectAt(Reached(Long.MaxValue, Long.MaxValue))
      } yield {
        assert(none.contains(BodyRepaint), clue = none)
        // A forgotten session is no doubt: the shared log still reaches the
        // echo, so it resumes (ADR 0011).
        assert(!forgotten.contains(BodyRepaint), clue = forgotten)
        assert(before.contains(BodyRepaint), clue = before)
        assert(future.contains(BodyRepaint), clue = future)
      }
    }
  }

  /** Each owner numbers its own log (ADR 0011): a session minted for a page the
    * server forgot starts its own numbers at the page's, not at zero, or its
    * next echo would name a send from before its painting.
    */
  test("a forgotten session's own numbers continue from its page's") {
    live(liveLeafDash, cold) { ts =>
      val ownAt = """"own":(\d+)""".r
      def own(opening: String): Long =
        ownAt.findAllMatchIn(opening).toList.lastOption match
          case Some(m) => m.group(1).toLong
          case None    => fail(s"no own number in $opening")
      for {
        v <- ts.viewer()
        _ <- v.change(es("sensor.a", "hot"))
        c <- v.cursor
        echo = c.copy(sends =
          List(c.sends.head.copy(own = c.sends.head.own + 40))
        )
        first <- ts.reconnect(Some(echo), Some("forgotten-page"))
        sent = echo.copy(sends = List(echo.sends.head.copy(own = own(first))))
        again <- ts.reconnect(Some(sent), Some("forgotten-page"))
      } yield {
        assert(!first.contains(BodyRepaint), clue = first)
        assert(own(first) >= echo.sends.head.own, clue = first)
        assert(!again.contains(BodyRepaint), clue = again)
      }
    }
  }

  test("a client whose <head> has changed is reloaded, not patched") {
    // The one thing a body patch cannot repair: the previous theme's
    // stylesheets.
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- v.change(es("sensor.a", "hot"))
        opening <- v.cursor.flatMap(c =>
          ts.reconnect(Some(c.copy(reloadHash = "0000deadbeef")))
        )
      } yield {
        assert(
          opening.contains(s""""${PageWire.ReloadSignal}":true"""),
          opening
        )
        assert(!opening.contains(BodyRepaint), clue = opening)
        assert(!opening.contains(">hot<"), clue = opening)
      }
    }
  }

  /** The panel shows a client-chosen tab, so it is rendered per session. With
    * every viewer on the other tab, nothing records a change inside it; the
    * choice back to it was lost in flight, so the opening owes the panel.
    */
  test("a resume reconciles an OPEN tab's nodes, and only what differs") {
    val twoTabs = twoTabsDash
    live(
      twoTabs,
      Map(
        "sensor.shared" -> es("sensor.shared", "cold"),
        "sensor.a" -> es("sensor.a", "old"),
        "sensor.b" -> es("sensor.b", "B0")
      )
    ) { ts =>
      for {
        v <- ts.viewer("?v.c_1.tab=1")
        _ <- v.change(es("sensor.shared", "hot"))
        before <- v.cursor
        panelTick <- v.change(es("sensor.a", "new"))
        // Back on the first tab, a batch the page never applied.
        _ <- ts.choose(
          v.document.conn,
          VarKey(NodeId.derived("c_1"), "tab"),
          Some("0")
        )
        opening <- v.reconnectAt(before.sends.head)
      } yield {
        assertEquals(panelTick, Nil, clue = panelTick)
        // Reconciled on its own id with no entry at all (`fingerprint !=
        // stored`): otherwise the value never reaches the reconnected DOM.
        assert(opening.contains(">new<"), clue = opening)
        assert(opening.contains("""id="c_1_panel_0_0_0""""), clue = opening)
        assert(!opening.contains("""class="fh-tabs""""), clue = opening)
        assert(!opening.contains(BodyRepaint), clue = opening)
      }
    }
  }

  /** Nothing waits for a repaint: a pull between `install` and it, or a press
    * while the stream is down, diffed the new renderer against what the old one
    * painted.
    */
  test("a step after a swap answers with the repaint or reload, never a diff") {
    val reheaded = liveLeafDash.copy(theme =
      Some(Theme(scripts = List("https://example.test/theme.js")))
    )
    def text(fs: List[SseFrame]) = fs.flatMap(_.data).mkString("\n")
    live(liveLeafDash, Map("sensor.a" -> es("sensor.a", "cold"))) { ts =>
      for {
        pulled <- ts.viewer()
        pressed <- ts.viewer()
        slug <- ts.server.liveSlug(ts.slug)
        _ <- slug.install(
          RendererState.Ready(TestRenderer(liveLeafDash))
        )
        pullSent <- pulled.step(FixtureEntity("sensor.a", "hot")).map(text)
        back = ts.postResult(
          "sse/history",
          body = s"""{"${PageWire.ConnSignal}":"${pressed.document.conn}"}"""
        )
        // Back on the old page: repainted, not run, and the page reloads at its
        // URL (ADR 0024).
        stale <- back
        pressSent <- pressed.session.takeSent.map(text)
        again <- back
        _ <- slug.install(RendererState.Ready(TestRenderer(reheaded)))
        reloadSent <- pulled.pull.map(text)
        // Told once: the page is reloading, so nothing more is sent.
        after <- pulled.step(FixtureEntity("sensor.a", "cold")).map(text)
      } yield {
        assert(pullSent.contains(BodyRepaint), clue = pullSent)
        assert(pullSent.contains(">hot<"), clue = pullSent)
        assert(pressSent.contains(BodyRepaint), clue = pressSent)
        assert(stale._2.contains(PageActions.BackReloadedNotice), clue = stale)
        assertEquals(again._1, Status.NoContent, clue = again)
        assert(reloadSent.contains(PageWire.ReloadSignal), clue = reloadSent)
        assert(!reloadSent.contains(BodyRepaint), clue = reloadSent)
        assertEquals(after, "")
      }
    }
  }

  test("a dashboard edit repaints the tab selected now, not at connect") {
    // The shipped bar at "c_1" under a shared card, `el` the leaf element.
    def twoTabs(el: String) = PklFixture.snippet(
      s"""card = (c.column) {
         |  children {
         |    (t.state("sensor.shared")) { el = "$el" }
         |    (c.tabs) {
         |      tabs {
         |        ["A"] { (t.state("sensor.a")) { el = "$el" } }
         |        ["B"] { (t.state("sensor.b")) { el = "$el" } }
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    )
    live(
      twoTabs("span"),
      Map(
        "sensor.shared" -> es("sensor.shared", "S0"),
        "sensor.a" -> es("sensor.a", "A0"),
        "sensor.b" -> es("sensor.b", "B0")
      )
    ) { ts =>
      for {
        client <- ts.connect()
        conn <- client.drain.map(
          _.flatMap(_.data)
            .flatMap(s =>
              s""""${PageWire.ConnSignal}":"([^"]+)"""".r.findFirstMatchIn(s)
            )
            .map(_.group(1))
            .head
        )
        _ <- ts.choose(conn, VarKey(NodeId.derived("c_1"), "tab"), Some("1"))
        _ <- client.arrived *> client.drain
        slug <- ts.server.liveSlug(ts.slug)
        _ <- slug.install(
          RendererState.Ready(
            TestRenderer(twoTabs("em"))
          )
        )
        _ <- client.arrived
        sent <- client.drain.map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assert(sent.contains(BodyRepaint), clue = sent)
        assert(sent.contains("<em>B0</em>"), clue = sent)
        assert(!sent.contains("<em>A0</em>"), clue = sent)
      }
    }
  }

  private val abStates = Map(
    "sensor.shared" -> es("sensor.shared", "S0"),
    "sensor.a" -> es("sensor.a", "A0"),
    "sensor.b" -> es("sensor.b", "B0")
  )

  private def swapTo(ts: TestDashboard, d: Dashboard) =
    ts.server
      .liveSlug(ts.slug)
      .flatMap(_.install(RendererState.Ready(TestRenderer(d))))

  test("an edit removing the open tab moves its viewer to the declared one") {
    live(twoTabsDash, abStates) { ts =>
      for {
        client <- ts.connect(onTabs("c_1" -> 1))
        opened <- client.drain.map(_.flatMap(_.data).mkString("\n"))
        _ = assert(opened.contains("<span>B0</span>"), clue = opened)
        _ <- swapTo(ts, mixedTabsDash)
        _ <- client.arrived
        sent <- client.drain.map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assert(sent.contains("<span>A0</span>"), clue = sent)
        // The page's committed value follows, so its URL mirror does too.
        assert(sent.contains(""""_var_c_1__tab":"0""""), clue = sent)
      }
    }
  }

  test(
    "an edit while the stream is down is checked where the session next meets it"
  ) {
    // No stream, so no swap repaint: whichever entry point meets the new
    // dashboard first (here a pull) checks the session's values.
    live(twoTabsDash, abStates) { ts =>
      val tab = VarKey(NodeId.derived("c_1"), "tab")
      for {
        v <- ts.viewer("?v.c_1.tab=1")
        before <- v.session.state.map(_.innermost.vars.get(tab))
        _ <- swapTo(ts, mixedTabsDash)
        // A pull is one entry point; a recorded change would race the swap.
        _ <- ts.server.pull(v.session)
        after <- v.session.state.map(_.innermost.vars.get(tab))
      } yield {
        assertEquals(before, Some("1"))
        // Back to the declared tab, which a reconnect then renders.
        assertEquals(after, None)
      }
    }
  }

  test("reloadHash tracks what a patch cannot undo, and only that") {
    val base = TestRenderer(liveLeafDash)
    // Stable across restarts, so an add-on restart does not refresh every
    // browser.
    assertEquals(TestRenderer(liveLeafDash).reloadHash, base.reloadHash)
    // The repaint re-sends a changed body in full, so no reload.
    val editedCard = liveLeafDash.copy(
      cards = liveLeafDash.cards
        .updated("card", TestCard("<b>{{state}}</b>"))
    )
    assertEquals(TestRenderer(editedCard).reloadHash, base.reloadHash)
    // A module script that ran cannot be taken back.
    assertNotEquals(
      TestRenderer(
        liveLeafDash.copy(theme =
          Some(Theme(scripts = List("https://example.test/theme.js")))
        )
      ).reloadHash,
      base.reloadHash
    )
    // A link and the theme-color `fhHead` replaces, an inline script the set
    // `fhScripts` undoes, the banners: patched, not reloaded.
    List(
      Theme(stylesheets = List("https://example.test/other.css")),
      Theme(deferredStylesheets = List("https://example.test/icons.css")),
      Theme(tokens = Map("primary-background-color" -> "#fafafa")),
      Theme(inlineScripts = List("void 0;")),
      Theme(offlineBanners = "<p>Lost</p>")
    ).foreach { t =>
      val r = TestRenderer(liveLeafDash.copy(theme = Some(t)))
      assertEquals(r.reloadHash, base.reloadHash, clue = t)
      assertNotEquals(headOf(r).patchHash, headOf(base).patchHash, clue = t)
    }
  }

  private def scripted(js: String) = liveLeafDash.copy(cards =
    liveLeafDash.cards.updatedWith("card")(_.map(_.copy(script = Some(js))))
  )

  test("a card's script is patched, never a reason to reload") {
    val base = TestRenderer(liveLeafDash)
    List(scripted("void 0;"), scripted("void 1;")).foreach { d =>
      assertEquals(TestRenderer(d).reloadHash, base.reloadHash)
      assertNotEquals(headOf(TestRenderer(d)).patchHash, headOf(base).patchHash)
    }
    assertNotEquals(
      headOf(TestRenderer(scripted("void 0;"))).patchHash,
      headOf(TestRenderer(scripted("void 1;"))).patchHash
    )
  }

  test("an edited card script reaches a live page as the set it runs") {
    live(scripted("void 0;"), cold) { ts =>
      for {
        client <- ts.connect()
        _ <- client.arrived
        _ <- client.drain
        _ <- swapTo(ts, scripted("void 1;"))
        _ <- client.arrived
        sent <- client.drain.map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assert(!sent.contains(s""""${PageWire.ReloadSignal}":true"""), sent)
        // The file, whose one call undoes the old one and runs this.
        val (_, script) = linkedOf(TestRenderer(scripted("void 1;")))
        assert(script.contains("fhScripts([[\"card\","), script)
        assert(script.contains("void 1;") && !script.contains("void 0;"))
        val file = headOf(TestRenderer(scripted("void 1;"))).site.js
        assert(sent.contains(file), (file, sent))
      }
    }
  }

  test("an edited stylesheet reaches a live page through fhHead, no reload") {
    val sheet =
      (url: String) =>
        liveLeafDash.copy(theme = Some(Theme(stylesheets = List(url))))
    live(sheet("https://example.test/a.css"), cold) { ts =>
      for {
        client <- ts.connect()
        _ <- client.arrived
        _ <- client.drain
        _ <- swapTo(ts, sheet("https://example.test/b.css"))
        _ <- client.arrived
        sent <- client.drain.map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assert(!sent.contains(s""""${PageWire.ReloadSignal}":true"""), sent)
        // A sheet the cache did not fetch at boot is served from its URL, as
        // a page load would link it.
        assert(sent.contains("""fhHead(["https://example.test/b.css"]"""), sent)
      }
    }
  }

  test("patchHash tracks the patchable head, and reloadHash ignores it") {
    val base = TestRenderer(liveLeafDash)
    assertEquals(
      headOf(TestRenderer(liveLeafDash)).patchHash,
      headOf(base).patchHash
    )
    // The CSS and the title are patched, so they move patchHash, not
    // reloadHash.
    val restyled =
      liveLeafDash.copy(theme = Some(Theme(styles = ".card{color:red}")))
    val renamed = liveLeafDash.copy(title = Some("Renamed"))
    // A token beyond the chrome background.
    val retoned =
      liveLeafDash.copy(theme =
        Some(Theme(tokens = Map("primary-color" -> "#0af")))
      )
    List(restyled, renamed, retoned).foreach { d =>
      assertNotEquals(headOf(TestRenderer(d)).patchHash, headOf(base).patchHash)
      assertEquals(TestRenderer(d).reloadHash, base.reloadHash)
    }
  }

  test("a stale theme is patched into the head, not reloaded") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        opening <- v.cursor.flatMap(c =>
          ts.reconnect(
            Some(c.copy(patchHash = "0000deadbeef")),
            Some(v.document.conn)
          )
        )
      } yield {
        assert(
          opening.contains(headOf(TestRenderer(liveLeafDash)).site.css),
          opening
        )
        assert(
          opening.contains(s"""<title id="${PageHead.TitleId}">"""),
          opening
        )
        assert(
          opening.contains(headOf(TestRenderer(liveLeafDash)).site.js),
          opening
        )
        assert(
          !opening.contains(s""""${PageWire.ReloadSignal}":true"""),
          opening
        )
        assert(!opening.contains(BodyRepaint), clue = opening)
        assert(opening.contains(">hot<"), clue = opening)
      }
    }
  }

}
