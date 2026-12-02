package fh.view.runtime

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
  Ix,
  LayoutNode,
  NodeId,
  Op,
  Value,
  ValueExpr,
  TemplateSlot,
  Theme
}
import fh.view.testkit.{FakeHomeAssistant, FixtureEntity, PklFixture, TestAuth}
import fh.view.telemetry.Logging
import fs2.concurrent.SignallingRef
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
      Server.cursorOf(Request[IO](Method.GET, uri"/sse/dashboard/d/patch")),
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
          raw.last.contains(s""""${Server.SendSignal}":${at.send}"""),
          raw
        )
        // The hashes are constant for a renderer's life, and every signal is
        // serialised into every request, so a batch does not repeat them.
        assert(!raw.last.contains(Server.HeadHashSignal), clue = raw)
        assert(!raw.last.contains(Server.StyleHashSignal), clue = raw)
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

  /** The batch that took the member out was lost, so the set's list it stamped
    * is forgotten and the host filled without the departed member: one host,
    * not the body. A page whose list is held gets the remove alone ("a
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
        opening <- v.reconnectAt(applied.send)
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

  /** An unwatched slug records nothing, the normal state of a home instance.
    * The versions it passed over are described nowhere, so a cursor from before
    * the gap gets the repaint.
    */
  test(
    "a stretch nobody watched records nothing, and repaints whoever returns"
  ) {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- v.change(es("sensor.a", "hot"))
        before <- v.cursor
        recorded <- ts.log.map(logged)
        _ <- v.leave
        _ <- ts.record(FixtureEntity("sensor.a", "warm"))
        unrecorded <- ts.log.map(logged)
        opening <- ts.reconnect(Some(before))
      } yield {
        assert(recorded.nonEmpty, clue = recorded)
        // No cursor below a gap is answered with a delta, so that history is
        // dropped too.
        assertEquals(
          unrecorded,
          Map.empty[Ix, Long],
          clue = "a frame nobody was watching writes nothing, and forgets"
        )
        assert(opening.contains(BodyRepaint), clue = opening)
        assert(opening.contains(">warm<"), clue = opening)
      }
    }
  }

  /** The log keeps no history of who left or arrived, so a page catching up is
    * sent by comparing the list it holds to the decided one, however far its
    * position is ahead of the cursor it last sent.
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

  /** '''A resume may only claim what the changelog covered''', not what the
    * store holds. The recorder runs on its own fiber, so `store.version` can
    * name a change `since` cannot see; claiming it skips the pull that would
    * carry it (`version <= position`), lost until the entity next moves.
    *
    * `LiveUpdateSmokeSuite` failed on this every time and was twice written off
    * as flaky. The window is the recorder's fiber, which the assembled server
    * closes too fast to observe, so this server has no recorder: the change is
    * logged by hand and the doorbell never rings.
    */
  test("an opening resume claims the changelog's version, not the store's") {
    val hot = es("sensor.a", "hot")
    val renderer = Renderer.create(liveLeafDash)
    (for {
      store <- StateStore.inMemory(cold)
      ref <- SignallingRef[IO].of(Server.RendererState.Ready(renderer))
      site <- Server.LiveSite.of(
        Map("dashboard" -> ref),
        Map.empty,
        "dashboard"
      )
      live <- site.liveFor("dashboard").map(_.get)
      sessions <- Sessions.create
      fake <- FakeHomeAssistant.create(Nil)
      result <- Supervisor[IO].use { supervisor =>
        val server = new Server(
          ServiceCalls.asInstance(HomeAssistantApi.fromWs(fake)),
          store,
          site,
          sessions,
          TestAuth.openGate,
          supervisor
        )
        for {
          before <- store.frames.take(1).compile.lastOrError
          // A page painted at `before`, with send 1; registered, so the slug
          // records (one nobody watches records nothing).
          session <- Session.create(
            "dashboard",
            supervisor,
            Logging.console.getLoggerFromName("test"),
            SessionState.initial.copy(
              position = before.state.version,
              sent = 1L,
              painter = Painter.By(renderer.generation, 1L)
            )
          )
          _ <- sessions.register("watching", session)
          // What a recorder does with its first frame.
          _ <- live.seed(renderer, before.state.version)
          _ <- store.update(hot)
          after <- store.frames.take(1).compile.lastOrError
          _ <- server.recordFrame(
            "dashboard",
            renderer,
            live.log,
            renderer.shared(before.state),
            Frame(
              List(StateChange.Moved("sensor.a", cold.get("sensor.a"), hot)),
              after.state
            )
          )
          opening <- TestServer.reconnect(
            server.routes.orNotFound,
            "dashboard",
            Some(Server.Cursor(renderer.headHash, renderer.styleHash, 1L)),
            Some("watching")
          )
          claimed <- session.state.map(_.position)
        } yield (opening, claimed, before.state.version)
      }
    } yield result).timeout(30.seconds).map { (opening, claimed, before) =>
      assert(opening.contains(">hot<"), clue = opening)
      assert(!opening.contains(BodyRepaint), clue = opening)
      // The doorbell never rang, so the log covers nothing past the paint.
      assertEquals(claimed, before)
    }
  }

  /** '''A page's members are those of the snapshot it renders''', not those the
    * recorder last held. The page claims `store.version`, so a membership
    * behind the store would be claimed and never sent: the recorder logs the
    * arrival at that same version, which the client skips. Same window as the
    * test above, so again no recorder: one frame is recorded by hand, the
    * arrival is not.
    */
  test("a page read ahead of the recorder shows the store's members") {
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
    val renderer = Renderer.create(dash)
    (for {
      store <- StateStore.inMemory(off)
      ref <- SignallingRef[IO].of(Server.RendererState.Ready(renderer))
      site <- Server.LiveSite.of(
        Map("dashboard" -> ref),
        Map.empty,
        "dashboard"
      )
      live <- site.liveFor("dashboard").map(_.get)
      sessions <- Sessions.create
      fake <- FakeHomeAssistant.create(Nil)
      page <- Supervisor[IO].use { supervisor =>
        val server = new Server(
          ServiceCalls.asInstance(HomeAssistantApi.fromWs(fake)),
          store,
          site,
          sessions,
          TestAuth.openGate,
          supervisor
        )
        for {
          before <- store.frames.take(1).compile.lastOrError
          _ <- server.recordFrame(
            "dashboard",
            renderer,
            live.log,
            renderer.shared(StoreState(Map.empty, before.state.version - 1)),
            Frame(
              List(StateChange.Moved("light.a", None, off("light.a"))),
              before.state
            )
          )
          _ <- store.update(es("light.a", "on"))
          resp <- server.routes.orNotFound.run(
            Request[IO](Method.GET, uri"/d/dashboard")
          )
          body <- resp.bodyText.compile.string
        } yield body
      }
    } yield page).timeout(30.seconds).map { page =>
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
        before <- v.reconnectAt(v.documentSend - 1)
        // The counter is the process's, which other suites move too.
        future <- v.reconnectAt(Long.MaxValue)
      } yield {
        assert(none.contains(BodyRepaint), clue = none)
        assert(forgotten.contains(BodyRepaint), clue = forgotten)
        assert(before.contains(BodyRepaint), clue = before)
        assert(future.contains(BodyRepaint), clue = future)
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
          ts.reconnect(Some(c.copy(headHash = "0000deadbeef")))
        )
      } yield {
        assert(opening.contains(s""""${Server.ReloadSignal}":true"""), opening)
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
        opening <- v.reconnectAt(before.send)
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
    val scripted = liveLeafDash.copy(cards =
      liveLeafDash.cards.updatedWith("card")(
        _.map(_.copy(script = Some("void 0;")))
      )
    )
    def text(fs: List[SseFrame]) = fs.flatMap(_.data).mkString("\n")
    live(liveLeafDash, Map("sensor.a" -> es("sensor.a", "cold"))) { ts =>
      for {
        pulled <- ts.viewer()
        pressed <- ts.viewer()
        slug <- ts.server.liveSlug(ts.slug)
        _ <- slug.install(
          Server.RendererState.Ready(Renderer.create(liveLeafDash))
        )
        pullSent <- pulled.step(FixtureEntity("sensor.a", "hot")).map(text)
        back = ts.postResult(
          s"sse/history/${ts.slug}",
          body = s"""{"${Server.ConnSignal}":"${pressed.document.conn}"}"""
        )
        // Back on the old page: repainted, not run, and the page reloads at its
        // URL (ADR 0024).
        stale <- back
        pressSent <- pressed.session.takeSent.map(text)
        again <- back
        _ <- slug.install(Server.RendererState.Ready(Renderer.create(scripted)))
        reloadSent <- pulled.pull.map(text)
        // Told once: the page is reloading, so nothing more is sent.
        after <- pulled.step(FixtureEntity("sensor.a", "cold")).map(text)
      } yield {
        assert(pullSent.contains(BodyRepaint), clue = pullSent)
        assert(pullSent.contains(">hot<"), clue = pullSent)
        assert(pressSent.contains(BodyRepaint), clue = pressSent)
        assert(stale._2.contains(Server.BackReloadedNotice), clue = stale)
        assertEquals(again._1, Status.NoContent, clue = again)
        assert(reloadSent.contains(Server.ReloadSignal), clue = reloadSent)
        assert(!reloadSent.contains(BodyRepaint), clue = reloadSent)
        assertEquals(after, "")
      }
    }
  }

  /** A recorder's first frame is the state it subscribed at, recorded nowhere:
    * after a swap, a session painted below that is owed what no log holds.
    */
  test("a pull from a position the log does not reach repaints") {
    def text(fs: List[SseFrame]) = fs.flatMap(_.data).mkString("\n")
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        at <- ts.store.version
        slug <- ts.server.liveSlug(ts.slug)
        // As a recorder that subscribed at `at` seeds its log.
        _ <- slug.log.update(_.seeded(at))
        sent <- v.pull.map(text)
        position <- v.session.state.map(_.position)
      } yield {
        assert(sent.contains(BodyRepaint), clue = sent)
        assert(sent.contains(">hot<"), clue = sent)
        assertEquals(position, at)
      }
    }
  }

  /** A swap installs the next log before `switchMap` stops the old recorder:
    * that recorder's keys are its renderer's, so it must neither seed nor write
    * the new log, and the doorbell rings only for what was written.
    */
  test("a recorder whose log another renderer numbers leaves it alone") {
    val hot = es("sensor.a", "hot")
    val renderer = Renderer.create(liveLeafDash)
    (for {
      store <- StateStore.inMemory(cold)
      ref <- SignallingRef[IO].of(Server.RendererState.Ready(renderer))
      site <- Server.LiveSite.of(
        Map("dashboard" -> ref),
        Map.empty,
        "dashboard"
      )
      live <- site.liveFor("dashboard").map(_.get)
      sessions <- Sessions.create
      _ <- ownerlessSession("dashboard").flatMap(
        sessions.register("watching", _)
      )
      fake <- FakeHomeAssistant.create(Nil)
      seen <- Supervisor[IO].use { supervisor =>
        val server = new Server(
          ServiceCalls.asInstance(HomeAssistantApi.fromWs(fake)),
          store,
          site,
          sessions,
          TestAuth.openGate,
          supervisor
        )
        for {
          before <- store.frames.take(1).compile.lastOrError
          _ <- store.update(hot)
          after <- store.frames.take(1).compile.lastOrError
          _ <- live.install(
            Server.RendererState.Ready(Renderer.create(liveLeafDash))
          )
          next <- live.log.get
          seeded <- live.seed(renderer, before.state.version)
          written <- server
            .recordFrame(
              "dashboard",
              renderer,
              live.log,
              renderer.shared(before.state),
              Frame(
                List(StateChange.Moved("sensor.a", cold.get("sensor.a"), hot)),
                after.state
              )
            )
            .map(_._2)
          left <- live.log.get
        } yield (seeded, written, next, left)
      }
    } yield seen).timeout(30.seconds).map { (seeded, written, next, left) =>
      assert(!seeded, clue = "seeded another renderer's log")
      assertEquals(
        written,
        Server.Recorded.Elsewhere,
        clue = "wrote another renderer's log"
      )
      assertEquals(left, next)
    }
  }

  /** `applySite` publishes a new slug before installing the state it was made
    * with: a page served in between quotes the slug's first log.
    */
  test("installing the renderer a log is numbered by keeps the log") {
    val state = Server.RendererState.Ready(Renderer.create(liveLeafDash))
    (for {
      live <- Server.LiveSlug.of(state)
      first <- live.log.get
      _ <- live.install(state)
      same <- live.log.get
      _ <- live.install(
        Server.RendererState.Ready(Renderer.create(liveLeafDash))
      )
      swapped <- live.log.get
    } yield (first, same, swapped)).map { (first, same, swapped) =>
      assert(same eq first)
      assert(!(swapped eq first))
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
              s""""${Server.ConnSignal}":"([^"]+)"""".r.findFirstMatchIn(s)
            )
            .map(_.group(1))
            .head
        )
        _ <- ts.choose(conn, VarKey(NodeId.derived("c_1"), "tab"), Some("1"))
        _ <- client.arrived *> client.drain
        slug <- ts.server.liveSlug(ts.slug)
        _ <- slug.install(
          Server.RendererState.Ready(
            Renderer.create(twoTabs("em"))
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

  private def swapTo(ts: TestServer, d: Dashboard) =
    ts.server
      .liveSlug(ts.slug)
      .flatMap(_.install(Server.RendererState.Ready(Renderer.create(d))))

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
        before <- v.session.state.map(_.vars.get(tab))
        _ <- swapTo(ts, mixedTabsDash)
        // A pull is one entry point; a recorded change would race the swap.
        live <- ts.server.liveSlug(ts.slug)
        at <- v.session.state.map(_.position + 1)
        _ <- ts.server.pull(live, v.session, at)
        after <- v.session.state.map(_.vars.get(tab))
      } yield {
        assertEquals(before, Some("1"))
        // Back to the declared tab, which a reconnect then renders.
        assertEquals(after, None)
      }
    }
  }

  test("headHash tracks <head>, and only <head>") {
    val base = Renderer.create(liveLeafDash).headHash
    // Stable across restarts, so an add-on restart does not refresh every
    // browser.
    assertEquals(Renderer.create(liveLeafDash).headHash, base)
    // The repaint re-sends a changed body in full, so no reload.
    val editedCard = liveLeafDash.copy(
      cards = liveLeafDash.cards
        .updated("card", TestCard("<b>{{state}}</b>"))
    )
    assertEquals(Renderer.create(editedCard).headHash, base)
    // Nothing can un-apply a stylesheet.
    val editedTheme = liveLeafDash.copy(theme =
      Theme(stylesheets = List("https://example.test/other.css"))
    )
    assertNotEquals(Renderer.create(editedTheme).headHash, base)
    // Still a head `<link>` no patch can take back.
    val editedDeferred = liveLeafDash.copy(theme =
      Theme(deferredStylesheets = List("https://example.test/icons.css"))
    )
    assertNotEquals(Renderer.create(editedDeferred).headHash, base)
    val editedScript =
      liveLeafDash.copy(theme = Theme(inlineScripts = List("void 0;")))
    assertNotEquals(Renderer.create(editedScript).headHash, base)
    // The one token that reaches the head as markup: the `<meta
    // name="theme-color">` pair.
    val editedChrome = liveLeafDash.copy(theme =
      Theme(tokens = Map("primary-background-color" -> "#fafafa"))
    )
    assertNotEquals(Renderer.create(editedChrome).headHash, base)
  }

  test("a card's script is head, not body: changing it reloads") {
    val base = Renderer.create(liveLeafDash).headHash
    val scripted = liveLeafDash.copy(cards =
      liveLeafDash.cards.updatedWith("card")(
        _.map(_.copy(script = Some("void 0;")))
      )
    )
    assertNotEquals(Renderer.create(scripted).headHash, base)
  }

  test("styleHash tracks the patchable head, and headHash ignores it") {
    val base = Renderer.create(liveLeafDash)
    assertEquals(Renderer.create(liveLeafDash).styleHash, base.styleHash)
    // Inline CSS and the title are patched, so they move styleHash, not
    // headHash.
    val restyled =
      liveLeafDash.copy(theme = Theme(styles = ".card{color:red}"))
    val renamed = liveLeafDash.copy(title = Some("Renamed"))
    // Only the chrome background, which the theme-color pair is built from,
    // reloads.
    val retoned =
      liveLeafDash.copy(theme = Theme(tokens = Map("primary-color" -> "#0af")))
    List(restyled, renamed, retoned).foreach { d =>
      assertNotEquals(Renderer.create(d).styleHash, base.styleHash)
      assertEquals(Renderer.create(d).headHash, base.headHash)
    }
  }

  test("a stale theme is patched into the head, not reloaded") {
    live(liveLeafDash, cold) { ts =>
      for {
        v <- ts.viewer()
        _ <- ts.record(FixtureEntity("sensor.a", "hot"))
        opening <- v.cursor.flatMap(c =>
          ts.reconnect(
            Some(c.copy(styleHash = "0000deadbeef")),
            Some(v.document.conn)
          )
        )
      } yield {
        assert(
          opening.contains(s"""<style id="${Renderer.ThemeStyleId}">"""),
          opening
        )
        assert(opening.contains(s"""<title id="${Server.TitleId}">"""), opening)
        assert(!opening.contains(s""""${Server.ReloadSignal}":true"""), opening)
        assert(!opening.contains(BodyRepaint), clue = opening)
        assert(opening.contains(">hot<"), clue = opening)
      }
    }
  }

}
