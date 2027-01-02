package fh.view.runtime

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import cats.effect.std.Supervisor
import fh.view.runtime.homeassistant.StateStore
import fh.view.runtime.http.PageShell
import fh.view.runtime.session.{LiveSite, LiveSlug, PageWire, RendererState}
import fh.view.build.{DashboardBuild, Minifier, PklDump, Site}
import fh.view.model.{Access, Dashboard, SitePaths}
import fh.view.testkit.{HouseFixture, PklWorkspace, TestLog}
import fs2.concurrent.SignallingRef
import org.http4s.*
import org.http4s.headers.`Content-Type`
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** `Failed` on the hot paths: a self-contained error page, non-HTML consumers
  * seeing the slug as absent, and a live connection told to reload when its
  * slug breaks and when it recovers.
  */
class FailedDashboardSuite extends ServerHarness {

  private val boom = "boom: sensor.a exploded"

  private val failed = RendererState.Failed(boom)

  /** `use` gets the slug's own renderer ref, the one a reload writes, so it can
    * break and repair the slug and watch the wire. `start`, when given, is
    * written before `use` runs.
    */
  private def withLiveServer(start: Option[RendererState])(
      use: (TestDashboard, RendererState => IO[Unit]) => IO[Unit]
  ): IO[Unit] =
    live(liveLeafDash, Map("sensor.a" -> es("sensor.a", "a0"))) { ts =>
      for {
        slug <- ts.server.liveSlug(ts.slug)
        _ <- start.traverse_(slug.install)
        _ <- use(ts, slug.install)
      } yield ()
    }

  test("a failed slug serves a text/html error page naming slug and message") {
    withLiveServer(Some(failed)) { (ts, _) =>
      for {
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/d/dashboard")
        )
        body <- resp.body.through(fs2.text.utf8.decode).compile.string
      } yield {
        assertEquals(resp.status, Status.Ok)
        assertEquals(
          resp.headers.get[`Content-Type`].map(_.mediaType),
          Some(MediaType.text.html)
        )
        assert(
          body.contains("Island dashboard failed to build"),
          clue = body
        )
        assert(body.contains(htmlEscape(boom)), clue = body)
        assert(
          body.contains("href=\"d/admin/edit?file=site.pkl\""),
          clue = body
        )
      }
    }
  }

  test("nodeDebug sees a failed slug as absent, like an unknown one") {
    withLiveServer(Some(failed)) { (ts, _) =>
      ts.gatedApp
        .run(Request[IO](Method.GET, uri"/edit/node/dashboard/c_0/debug"))
        .map(resp => assertEquals(resp.status, Status.NotFound))
    }
  }

  test("a failed slug declares no calls, so no action from it reaches HA") {
    withLiveServer(Some(failed)) { (ts, _) =>
      for {
        resp <- ts.gatedApp.run(
          Request[IO](
            Method.POST,
            uri"/sse/call/dashboard/0123456789abcdef?node=c_0"
          )
        )
        body <- resp.bodyText.compile.string
        calls <- ts.fake.recordedCalls
      } yield {
        // A failed dashboard has no renderer and so declares no call (ADR
        // 0023): the action is refused, which matters because its page is a
        // diagnostics dump. The refusal is 200 with signals (ADR 0024), so the
        // message proves it.
        assertEquals(resp.status, Status.Ok)
        assert(
          body.contains("no tap on this dashboard makes the call"),
          clue = body
        )
        assertEquals(calls.map(_.service), Vector.empty, clue = calls)
      }
    }
  }

  test(
    "a live connection is told to reload when its slug breaks, and recovers"
  ) {
    withLiveServer(None) { (ts, install) =>
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dashboard/patch")
        )
        _ <- Supervisor[IO].use { supervisor =>
          supervisor.supervise(
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalMap(e => seen.update(_ :+ e))
              .compile
              .drain
          ) *>
            // After the opening block, or the break could land in it.
            fs2.Stream
              .repeatEval(seen.get <* IO.sleep(10.millis))
              .find(_.exists(isCursor))
              .compile
              .drain
              .timeout(60.seconds) *>
            // The error document has no root or head to patch, so a reload.
            install(failed) *> awaitReloads(seen, 1) *>
            install(
              RendererState.Ready(TestRenderer(liveLeafDash))
            ) *>
            awaitReloads(seen, 2)
        }
        reloads <- seen.get
      } yield {
        val reloadEvents = reloads.filter(reloadEvent)
        assert(reloadEvents.sizeIs >= 2, clue = reloadEvents)
      }
    }
  }

  test(
    "the error page reloads via Datastar on the recover stream, not a meta-refresh"
  ) {
    withLiveServer(Some(failed)) { (ts, _) =>
      for {
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/d/dashboard")
        )
        body <- resp.body.through(fs2.text.utf8.decode).compile.string
      } yield {
        // Recovery is Datastar's `@get` on the recover stream, with the reload
        // a `data-effect` on `_reload`: no hand-rolled EventSource.
        assert(body.contains(PageShell.DatastarScript), clue = body)
        assert(body.contains("sse/dashboard/dashboard/recover"), clue = body)
        assert(body.contains("data-effect"), clue = body)
        assert(
          body.contains(s"{${PageWire.ReloadSignal}: false}"),
          clue = body
        )
        assert(body.contains("window.location.reload()"), clue = body)
        assert(!body.contains("EventSource"), clue = body)
        assert(!body.contains("http-equiv"), clue = body)
      }
    }
  }

  test(
    "a recover stream is not reloaded on open under a failed slug, " +
      "but reloads when the slug recovers"
  ) {
    recoveryReload(RendererState.Ready(TestRenderer(liveLeafDash)))
  }

  test(
    "a recover stream reloads when a still-failed slug's error message changes"
  ) {
    recoveryReload(
      RendererState.Failed("boom: the edit is STILL broken")
    )
  }

  /** Open the recover stream under `Failed`, prove the open completed and
    * nothing reload-triggering follows, then flip and require exactly one
    * reload. The flips are recovery, and a re-broken edit whose new message the
    * page must show.
    */
  private def recoveryReload(flip: RendererState): IO[Unit] =
    withLiveServer(Some(failed)) { (ts, install) =>
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dashboard/recover")
        )
        _ <- Supervisor[IO].use { supervisor =>
          supervisor.supervise(
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalMap(e => seen.update(_ :+ e))
              .compile
              .drain
          ) *>
            // The marker exists only once the stream subscribed under the
            // current state, so it proves the open ran under Failed. A reload
            // here would loop, since the page just loaded.
            awaitMarker(seen) *>
            assertNothing(seen) *>
            install(flip) *>
            awaitReloads(seen, 1)
        }
        reloads <- seen.get
      } yield {
        val reloadEvents = reloads.filter(reloadEvent)
        assertEquals(reloadEvents.size, 1, clue = reloadEvents)
      }
    }

  test(
    "a recover stream opened under an already-recovered slug reloads immediately"
  ) {
    withLiveServer(None) { (ts, _) =>
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dashboard/recover")
        )
        _ <- Supervisor[IO].use { supervisor =>
          supervisor.supervise(
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalMap(e => seen.update(_ :+ e))
              .compile
              .drain
          ) *>
            awaitReloads(seen, 1)
        }
        reloads <- seen.get
      } yield {
        val reloadEvents = reloads.filter(reloadEvent)
        // The fix landed between render and connect, so the transition's
        // reload went to nobody and the stream says it now.
        assert(reloadEvents.sizeIs >= 1, clue = reloadEvents)
      }
    }
  }

  test("a recover stream on an unknown slug is a 404") {
    withLiveServer(Some(failed)) { (ts, _) =>
      ts.gatedApp
        .run(Request[IO](Method.GET, uri"/sse/dashboard/nope/recover"))
        .map(resp => assertEquals(resp.status, Status.NotFound))
    }
  }

  test("a live stream on an unknown slug is a 404, not an empty SSE") {
    // The gate is on the stream's own single lookup, so this is the recover
    // 404's question: a stale double lookup would have answered 200 with a body
    // ending at once.
    withLiveServer(Some(failed)) { (ts, _) =>
      ts.gatedApp
        .run(Request[IO](Method.GET, uri"/sse/dashboard/nope/patch"))
        .map(resp => assertEquals(resp.status, Status.NotFound))
    }
  }

  test(
    "a bookmarked SSE URL on a failed slug is still answered with a reload"
  ) {
    withLiveServer(Some(failed)) { (ts, _) =>
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dashboard/patch")
        )
        _ <- Supervisor[IO].use { supervisor =>
          supervisor.supervise(
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalMap(e => seen.update(_ :+ e))
              .compile
              .drain
          ) *>
            awaitReloads(seen, 1)
        }
        reloads <- seen.get
      } yield {
        val reloadEvents = reloads.filter(reloadEvent)
        assert(reloadEvents.sizeIs >= 1, clue = reloadEvents)
      }
    }
  }

  test(
    "an error page whose slug the fix removes reloads: a boot whose site " +
      "would not evaluate, then repaired"
  ) {
    // A broken boot knows no slug but the placeholder; the repair drops it
    // rather than recovering it, so a page following only its renderer stayed
    // on the error until reloaded by hand.
    booted(Broken).use { case (ws, ts) =>
      for {
        _ <- awaitSlugs(ts.site)(_ == List(SitePaths.DefaultKey))
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dashboard/recover")
        )
        _ <- Supervisor[IO].use { supervisor =>
          supervisor.supervise(
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalMap(e => seen.update(_ :+ e))
              .compile
              .drain
          ) *>
            awaitMarker(seen) *>
            ts.edit(ws / Site.EntryFile, kitchenSite()) *>
            awaitReloads(seen, 1)
        }
      } yield ()
    }
  }

  private def awaitHeld(ts: TestServer)(
      pred: Option[String] => Boolean
  ): IO[Unit] =
    ts.site.held.waitUntil(pred).timeout(60.seconds)

  private def served(ts: TestServer, slug: String): IO[RendererState] =
    ts.site.liveFor(slug).flatMap(_.get.renderer.get)

  test("the source watcher repairs a broken boot, and holds a broken edit") {
    booted(Broken).use { case (ws, ts) =>
      for {
        _ <- ts.edit(ws / Site.EntryFile, kitchenSite())
        _ <- awaitState(ts, "dash")(_.isInstanceOf[RendererState.Ready])
        before <- served(ts, "dash")
        _ <- ts.edit(ws / Site.EntryFile, Broken)
        _ <- awaitHeld(ts)(_.isDefined)
        during <- served(ts, "dash")
        page <- ts.get(uri"/d/dash")
        _ <- ts.edit(ws / Site.EntryFile, kitchenSite(title = "Fixed"))
        _ <- awaitHeld(ts)(_.isEmpty)
        _ <- awaitState(ts, "dash")(
          _.rendererOf.exists(_.title == "Fixed".some)
        )
      } yield {
        assert(during eq before, clue = during)
        assertEquals(page.status, Status.Ok)
      }
    }
  }

  /** Evaluates, and does not compile: its CEL is not an expression. */
  private val brokenSecond =
    """  ["second"] {
      |    title = "Second"
      |    card = c.entityCard(dump.entities.light_kitchen).label(c.expr("value.state +"))
      |  }""".stripMargin

  test("one dashboard that does not compile holds the whole edit back") {
    booted(kitchenSite(secondKey)).use { case (ws, ts) =>
      for {
        dash <- served(ts, "dash")
        second <- served(ts, "second")
        _ <- ts.edit(
          ws / Site.EntryFile,
          kitchenSite(brokenSecond, title = "Renamed", access = "public")
        )
        _ <- awaitHeld(ts)(_.exists(_.contains("island 'second'")))
        dashHeld <- served(ts, "dash")
        secondHeld <- served(ts, "second")
        access <- ts.site.permissionFor("dash").map(_.access)
      } yield {
        assert(dashHeld eq dash, clue = dashHeld)
        assert(secondHeld eq second, clue = secondHeld)
        assertNotEquals(access, Access.Public)
      }
    }
  }

  test("a boot with one dashboard broken serves the others") {
    booted(kitchenSite(brokenSecond)).use { case (_, ts) =>
      (served(ts, "dash"), served(ts, "second")).mapN { (dash, second) =>
        assert(dash.isInstanceOf[RendererState.Ready], clue = dash)
        assert(second.isInstanceOf[RendererState.Failed], clue = second)
      }
    }
  }

  test("an open page is told of a held edit, and what it shows stays") {
    booted(kitchenSite()).use { case (ws, ts) =>
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/dash/patch?conn=k1")
        )
        _ <- resp.body
          .through(ServerSentEvent.decoder[IO])
          .evalMap(e => seen.update(_ :+ e))
          .compile
          .drain
          .background
          .surround(
            fs2.Stream
              .eval(ts.edit(ws / Site.EntryFile, Broken))
              .append(
                fs2.Stream
                  .repeatEval(seen.get <* IO.sleep(10.millis))
                  .find(_.exists(_.data.exists(_.contains("does not compile"))))
                  .drain
              )
              .compile
              .drain
              .timeout(60.seconds)
          )
        told <- seen.get
        why <- ts.site.held.get
      } yield {
        assert(!told.exists(reloadEvent), clue = told)
        // Under Pkl's heading: the reason itself.
        val reason = why.toList.flatMap(_.linesIterator).drop(1).head
        assert(
          told.exists(_.data.exists(_.contains(reason))),
          clue = (reason, told)
        )
      }
    }
  }

  test(
    "membership follows the entrypoint: a key added serves, a key removed 404s " +
      "and stops recording"
  ) {
    // #141 (ADR 0021). The recorder is the part that would silently rot: a
    // removed slug keeping its recorder diffs every batch forever, so it is
    // checked through the store's subscriber count.
    booted(kitchenSite()).use { case (ws, ts) =>
      for {
        // The dashboard's, and the site's root's.
        _ <- awaitSubscribers(ts.store, 2)
        _ <- ts.edit(ws / Site.EntryFile, kitchenSite(secondKey))
        _ <- awaitSlugs(ts.site)(_ == List("dash", "second"))
        added <- ts.get(uri"/d/second")
        _ <- awaitSubscribers(ts.store, 3)
        _ <- ts.edit(ws / Site.EntryFile, kitchenSite())
        _ <- awaitSlugs(ts.site)(_ == List("dash"))
        gone <- ts.get(uri"/d/second")
        _ <- awaitSubscribers(ts.store, 2)
      } yield {
        assertEquals(added.status, Status.Ok)
        assertEquals(gone.status, Status.NotFound)
      }
    }
  }

  /** What an open page is told while `edit` happens; its stream must end. */
  private def toldWhile(ts: TestServer, page: Uri)(
      edit: IO[Unit]
  ): IO[Vector[ServerSentEvent]] =
    ts.gatedApp
      .run(Request[IO](Method.GET, page))
      .flatMap { resp =>
        assertEquals(resp.status, Status.Ok)
        Ref[IO].of(Vector.empty[ServerSentEvent]).flatMap { seen =>
          val read = resp.body
            .through(ServerSentEvent.decoder[IO])
            .evalMap(e => seen.update(_ :+ e))
            .compile
            .drain
          val opened = fs2.Stream
            .repeatEval(seen.get <* IO.sleep(10.millis))
            .find(_.nonEmpty)
            .compile
            .drain
          read.background.use(ended =>
            opened *> seen.set(Vector.empty) *> edit *> ended
          ) *> seen.get
        }
      }
      .timeout(60.seconds)

  test("an open page reloads when its dashboard is removed from the site") {
    booted(kitchenSite(secondKey)).use { case (ws, ts) =>
      toldWhile(ts, uri"/sse/dashboard/second/patch?conn=k1")(
        ts.edit(ws / Site.EntryFile, kitchenSite())
      ).map(told => assertEquals(told.count(reloadEvent), 1, clue = told))
    }
  }

  test("an open page reloads, to pass the gate again, when its rule changes") {
    // Only the rule moved, so nothing else would repaint the page: an open one
    // went on streaming to a viewer the new rule refuses.
    booted(kitchenSite(access = "public")).use { case (ws, ts) =>
      toldWhile(ts, uri"/sse/dashboard/dash/patch?conn=k1")(
        ts.edit(ws / Site.EntryFile, kitchenSite(access = "admin"))
      ).map(told => assert(told.exists(reloadEvent), clue = told))
    }
  }

  test("a page reconnecting to a dashboard that is gone is told to reload") {
    withLiveServer(Some(failed)) { (ts, _) =>
      for {
        resp <- ts.gatedApp.run(
          Request[IO](Method.GET, uri"/sse/dashboard/nope/patch?conn=k1")
        )
        told <- resp.body
          .through(ServerSentEvent.decoder[IO])
          .compile
          .toVector
          .timeout(60.seconds)
      } yield {
        assertEquals(resp.status, Status.Ok)
        assertEquals(told.count(reloadEvent), 1, clue = told)
      }
    }
  }

  test("a file dropped in becomes a dashboard, through the watcher") {
    // A new file is nobody's import yet, so only the workspace directory's
    // watch can see it; `edit` waits for that watch. Also pinned: a `Created`
    // `*.pkl` event survives the lockfile filter.
    booted(globSite).use { case (ws, ts) =>
      ts.edit(ws / "attic.dashboard.pkl", atticDashboard) *>
        awaitSlugs(ts.site)(_.contains("attic")) *>
        ts.site.names.map(assertEquals(_, List("attic", "dash")))
    }
  }

  test("the lockfile the reload itself rewrites does not trigger a reload") {
    // `PklProject.deps.json` is rewritten by the reload's own evaluation, so
    // reacting to it would feed itself. Asserted on the filter, not by a loop
    // that would hang the suite.
    val lockfile = fs2.io.file.Path("/ws/PklProject.deps.json")
    val source = fs2.io.file.Path("/ws/kitchen.dashboard.pkl")
    val manifest = fs2.io.file.Path("/ws/PklProject")
    assert(!SiteUpkeep.isSourceEvent(modified(os.Path(lockfile.toString))))
    assert(SiteUpkeep.isSourceEvent(created(os.Path(source.toString))))
    assert(SiteUpkeep.isSourceEvent(modified(os.Path(manifest.toString))))
    // Overflow names no path and must pass: events were lost, so a reload is
    // owed.
    assert(SiteUpkeep.isSourceEvent(fs2.io.file.Watcher.Event.Overflow(1)))
  }

  test("a reload that changes nothing does not touch the registry") {
    // The watcher fires on anything in the workspace, and installing `Ready`
    // rotates the fragment log and repaints every browser, so an unchanged
    // dashboard is not re-installed. Observed through the state's identity.
    staged(Broken).use { ws =>
      for {
        _ <- IO.blocking(os.write.over(ws / Site.EntryFile, kitchenSite()))
        ref <- SignallingRef[IO].of(
          RendererState.Failed("seeded broken")
        )
        site <- LiveSite.of(
          Map("dash" -> ref),
          Map(
            "dash" -> (Left("seeded broken"): Either[String, LiveSite.Content])
          ),
          SitePaths.flat(Some("dash")),
          None
        )
        imports <- SignallingRef[IO].of(Set.empty[fs2.io.file.Path])
        reload = reloadOf(ws, site, imports)
        _ <- reload
        built <- ref.get
        _ <- reload
        again <- ref.get
        // Per slug, so one author's edit repaints one dashboard.
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(secondKey))
        )
        _ <- reload
        afterAdd <- ref.get
        names <- site.names
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(title = "Renamed"))
        )
        _ <- reload
        afterEdit <- ref.get
      } yield {
        assert(built.isInstanceOf[RendererState.Ready], clue = built)
        assert(again eq built, clue = "an unchanged reload replaced the state")
        assert(afterAdd eq built, clue = "adding a sibling repainted this one")
        assertEquals(names, List("dash", "second"))
        assert(!(afterEdit eq built), clue = "an edit did not re-install")
      }
    }
  }

  test("a reload applies a changed site access rule to unchanged dashboards") {
    staged(Broken).use { ws =>
      for {
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(access = "admin"))
        )
        ref <- SignallingRef[IO].of(RendererState.Failed("seeded"))
        site <- LiveSite.of(
          Map("dash" -> ref),
          Map("dash" -> (Left("seeded"): Either[String, LiveSite.Content])),
          SitePaths.flat(Some("dash")),
          None
        )
        imports <- SignallingRef[IO].of(Set.empty[fs2.io.file.Path])
        _ <- reloadOf(ws, site, imports)
        before <- site.permissionFor("dash")
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(access = "public"))
        )
        _ <- reloadOf(ws, site, imports)
        after <- site.permissionFor("dash")
      } yield {
        assertEquals(before.access.rules, List(Access.Admin))
        assertEquals(after.access.rules, List(Access.Public))
      }
    }
  }

  // A site setting resolved into `Validated` and left out of `Content` would
  // change on disk and never reach a served dashboard.
  test("a reload compares all that a dashboard was resolved with") {
    val served = TestRenderer(liveLeafDash).validated
    val content = LiveSite.Content.of(served)
    // `ready` and `templates` are compiled from the rest and the theme, which
    // `Content` names `worn`.
    assertEquals(
      content.productElementNames.toSet - "worn",
      served.productElementNames.toSet -- Set("ready", "templates")
    )
  }

  test("a reload validates only the dashboards it changed") {
    // A slug that decodes equal to what it serves is handed back as served,
    // so `planSite` drops it without its validate having run.
    staged(Broken).use { ws =>
      def eval(live: Map[String, Dashboard.Validated]) =
        DashboardBuild
          .evalSite(
            ws,
            live = live,
            providers = ShippedProviders.all,
            log = TestLog.log,
            minifier = Minifier.none
          )
          .map(
            _._1.islands.collect { case (slug, Right(v)) => slug -> v }.toMap
          )
      for {
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(secondKey))
        )
        first <- eval(Map.empty)
        same <- eval(first)
        _ <- IO.blocking(
          os.write.over(
            ws / Site.EntryFile,
            kitchenSite(secondKey, title = "Renamed")
          )
        )
        edited <- eval(first)
      } yield {
        assertEquals(first.keySet, Set(Dashboard.RootSlug, "dash", "second"))
        first.foreach((slug, v) =>
          assert(same(slug).ready eq v.ready, clue = slug)
        )
        assert(!(edited("dash").ready eq first("dash").ready))
        assert(edited("second").ready eq first("second").ready)
      }
    }
  }

  test("the default slug falls back when the site drops it") {
    staged(Broken).use { ws =>
      for {
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(secondKey, "second"))
        )
        ref <- SignallingRef[IO].of(
          RendererState.Failed("seeded broken")
        )
        // Seeded as broken, so the first reload is a real change.
        site <- LiveSite.of(
          Map("dash" -> ref),
          Map(
            "dash" -> (Left("seeded broken"): Either[String, LiveSite.Content])
          ),
          SitePaths.flat(Some("dash")),
          None
        )
        imports <- SignallingRef[IO].of(Set.empty[fs2.io.file.Path])
        _ <- reloadOf(ws, site, imports)
        chosen <- site.defaultPath
        _ <- IO.blocking(os.write.over(ws / Site.EntryFile, kitchenSite()))
        _ <- reloadOf(ws, site, imports)
        fallback <- site.defaultPath
      } yield {
        assertEquals(chosen.text, "second")
        assertEquals(fallback.text, "dash")
      }
    }
  }

  test("a reload never reclaims a PUSHED slug, and never drops one it kept") {
    // ADR 0010, checked against the registry: a pushed slug is in no
    // entrypoint, so every reload sees it as unnamed and must leave it serving.
    staged(Broken).use { ws =>
      for {
        ref <- SignallingRef[IO].of(
          RendererState.Failed("seeded broken")
        )
        site <- LiveSite.of(
          Map("dash" -> ref),
          Map(
            "dash" -> (Left("seeded broken"): Either[String, LiveSite.Content])
          ),
          SitePaths.flat(Some("dash")),
          None
        )
        imports <- SignallingRef[IO].of(Set.empty[fs2.io.file.Path])
        _ <- site.installPushed(
          "preview",
          RendererState.Ready(TestRenderer(liveLeafDash))
        )
        // The first also drops "second", so the removal path ran.
        _ <- IO.blocking(
          os.write.over(ws / Site.EntryFile, kitchenSite(secondKey, "second"))
        )
        _ <- reloadOf(ws, site, imports)
        withSecond <- site.names
        _ <- IO.blocking(os.write.over(ws / Site.EntryFile, kitchenSite()))
        _ <- reloadOf(ws, site, imports)
        after <- site.names
        preview <- site.liveFor("preview").flatMap(_.get.renderer.get)
      } yield {
        assertEquals(withSecond, List("dash", "preview", "second"))
        assertEquals(after, List("dash", "preview"))
        assert(
          preview.isInstanceOf[RendererState.Ready],
          clue = preview
        )
      }
    }
  }

  test("planSite: what changes, what is left alone, what is reclaimed") {
    // The registry's record of each slug's origin is the only input besides the
    // new site.
    val dash = liveLeafDash
    def validated(d: Dashboard) =
      Right(d.validated.fold(e => fail(e.mkString("\n")), identity))
    val renamed = dash.copy(title = Some("Renamed"))
    val content = LiveSite.Content.of(TestRenderer(dash).validated)
    for {
      live <- LiveSlug.of("d", RendererState.Failed("x"))
      current = Map(
        "same" -> LiveSite
          .Entry(live, LiveSite.Origin.FromSite(Right(content))),
        "edited" -> LiveSite
          .Entry(live, LiveSite.Origin.FromSite(Right(content))),
        "broken" -> LiveSite
          .Entry(live, LiveSite.Origin.FromSite(Right(content))),
        "fixed" -> LiveSite
          .Entry(live, LiveSite.Origin.FromSite(Left("was bad"))),
        "dropped" -> LiveSite
          .Entry(live, LiveSite.Origin.FromSite(Right(content))),
        "pushed" -> LiveSite.Entry(live, LiveSite.Origin.Pushed)
      )
      plan = LiveSite.planSite(
        current,
        List(
          "same" -> validated(dash),
          "edited" -> validated(renamed),
          "broken" -> Left("it broke"),
          "fixed" -> validated(dash),
          "added" -> validated(dash)
        )
      )
    } yield {
      assertEquals(
        plan.installs.map(_._1),
        List("added", "broken", "edited", "fixed")
      )
      assertEquals(
        plan.installs.map(_._3),
        List(
          LiveSite.Change.Added("added", None),
          LiveSite.Change.Broke("broken", "it broke"),
          LiveSite.Change.Rebuilt("edited"),
          LiveSite.Change.Recovered("fixed")
        )
      )
      assertEquals(plan.removals, Set("dropped"))
    }
  }

  private def reloadOf(
      ws: os.Path,
      site: LiveSite,
      imports: SignallingRef[IO, Set[fs2.io.file.Path]]
  ) =
    SiteUpkeep.reloadSite(ws, site, imports, TestLog.log, Minifier.none)

  private val Broken = "this is not valid pkl"

  /** A package-form workspace on the fixture house, with `site` as its
    * entrypoint.
    */
  private def staged(site: String): Resource[IO, os.Path] =
    for {
      tmp <- IO.blocking(os.temp.dir(prefix = "fh-repair")).toResource
      _ <- IO.blocking {
        val _ =
          PklWorkspace.bootstrap(
            tmp,
            PklDump.render(HouseFixture.transformedDump)
          )
        os.write.over(tmp / Site.EntryFile, site)
      }.toResource
    } yield tmp

  private def booted(site: String): Resource[IO, (os.Path, TestServer)] =
    for {
      ws <- staged(site)
      booted <- TestServer.ofWorkspace(ws, HouseFixture.all)
    } yield (ws, booted._1)

  private def awaitSubscribers(store: StateStore, n: Int): IO[Unit] =
    store.changeSubscribers
      .filter(_ == n)
      .head
      .compile
      .drain
      .timeout(60.seconds)

  /** Builds only while the fixture house is the dump. `extra` adds keys,
    * `default` the preferred slug.
    */
  private def kitchenSite(
      extra: String = "",
      default: String = "",
      title: String = "Kitchen",
      access: String = ""
  ) =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |${if (access.isEmpty) "" else s"access = c.access.$access"}
       |card = (c.islands) {
       |${if (default.isEmpty) "" else s"""default = "$default""""}
       |islands {
       |  ["dash"] {
       |    title = "$title"
       |    card = (c.grid) {
       |      children {
       |        c.title(dump.entities.light_kitchen.entity_id)
       |      }
       |    }
       |  }
       |$extra
       |} }
       |""".stripMargin

  /** By the `*.dashboard.pkl` glob, resolved on every evaluation, so a file
    * appearing is a dashboard appearing.
    */
  private def globSite =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |card = (c.islands) { islands {
       |  ["dash"] { card = c.title(dump.entities.light_kitchen.entity_id) }
       |  for (path, dash in import*("*.dashboard.pkl")) {
       |    [path.replaceAll(".dashboard.pkl", "")] = dash
       |  }
       |} }
       |""".stripMargin

  private val atticDashboard =
    """amends "@fh-dashboard/entry.pkl"
      |import "@fh-dashboard/components.pkl" as c
      |title = "Attic"
      |card = c.title("attic")
      |""".stripMargin

  private def awaitSlugs(site: LiveSite)(
      pred: List[String] => Boolean
  ): IO[Unit] =
    fs2.Stream
      .repeatEval(site.names <* IO.sleep(10.millis))
      .find(pred)
      .compile
      .drain
      .timeout(60.seconds)

  private def created(p: os.Path): fs2.io.file.Watcher.Event =
    fs2.io.file.Watcher.Event.Created(
      fs2.io.file.Path.fromNioPath(p.toNIO),
      1
    )

  private val secondKey =
    """  ["second"] {
      |    title = "Second"
      |    card = c.title("second")
      |  }""".stripMargin

  /** Counts, since `seen` accumulates: asking whether one exists is answered by
    * an earlier reload, green alone and red under load.
    */
  private def awaitReloads(
      seen: Ref[IO, Vector[ServerSentEvent]],
      atLeast: Int
  ): IO[Unit] =
    fs2.Stream
      .repeatEval(seen.get <* IO.sleep(10.millis))
      .find(_.count(reloadEvent) >= atLeast)
      .compile
      .drain
      .timeout(60.seconds)

  /** [[PageStreams.recoverOpenMarker]], a comment the browser's EventSource
    * drops before Datastar, so awaiting it proves the open without anything
    * reload-triggering.
    */
  private def awaitMarker(
      seen: Ref[IO, Vector[ServerSentEvent]]
  ): IO[Unit] =
    fs2.Stream
      .repeatEval(seen.get <* IO.sleep(10.millis))
      .find(_.exists(isMarker))
      .compile
      .drain
      .timeout(60.seconds)

  private def isMarker(e: ServerSentEvent): Boolean =
    e.comment.contains("recover-open")

  private def assertNothing(
      seen: Ref[IO, Vector[ServerSentEvent]]
  ): IO[Unit] =
    seen.get.map(events => assert(!events.exists(reloadEvent), clue = events))

  private def awaitState(ts: TestServer, slug: String)(
      pred: RendererState => Boolean
  ): IO[Unit] =
    fs2.Stream
      .repeatEval(
        ts.site
          .liveFor(slug)
          .flatMap(_.traverse(_.renderer.get)) <* IO.sleep(10.millis)
      )
      .find(_.exists(pred))
      .compile
      .drain
      .timeout(60.seconds)

  private def modified(p: os.Path): fs2.io.file.Watcher.Event =
    fs2.io.file.Watcher.Event.Modified(
      fs2.io.file.Path.fromNioPath(p.toNIO),
      1
    )

  private def reloadEvent(e: ServerSentEvent): Boolean =
    e.signals.exists(_.contains(s""""${PageWire.ReloadSignal}":true"""))

  private def htmlEscape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
