package fh.view.runtime

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{Site, SourceEval}
import fh.view.model.{Dashboard, LayoutNode}
import fh.view.runtime.decide.SourceKey
import fh.view.runtime.http.PageWire
import fh.view.testkit.{
  FixtureEntity,
  HouseFixture,
  PklWorkspace,
  TestAuth,
  TestCard
}
import org.http4s.{Method, Request, ServerSentEvent, Status, Uri}
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** The site's frame as a part of every page: who gets through it, and what it
  * does to the site when it, or a dashboard's look, changes.
  */
class SiteFrameSuite extends ServerHarness {

  private def site(settings: String, dashboards: String): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |$settings
       |dashboards {
       |$dashboards
       |}
       |""".stripMargin

  private val home = """  ["home"] { card = c.title("Home") }"""

  private def homeWith(settings: String) =
    s"""  ["home"] { card = c.title("Home"); $settings }"""

  private val litNav =
    "nav = c.toggle(dump.entities.light_kitchen)"

  private def booted(source: String): Resource[IO, (os.Path, TestServer)] =
    for {
      ws <- Resource.eval(IO.blocking {
        val dir = os.temp.dir()
        val _ = PklWorkspace.bootstrap(dir)
        os.write.over(dir / Site.EntryFile, source)
        dir
      })
      booted <- TestServer.ofWorkspace(ws, HouseFixture.all)
    } yield (ws, booted._1)

  private def pageAs(ts: TestServer, slug: String, as: Option[String]) =
    ts.run(
      Request[IO](Method.GET, Uri.unsafeFromString(s"/d/$slug")),
      as = as
    ).map(_.status)

  private val framePress = """sse/call/_site/[^?'"]+\?node=[A-Za-z0-9_]+""".r

  /** The press the frame's bar places, off the page as the admin sees it. */
  private def pressOfFrame(ts: TestServer): IO[String] =
    ts.page()
      .map(html =>
        framePress
          .findFirstIn(html)
          .getOrElse(fail("no call in the bar", clues(html)))
      )

  test("a frame that sets a rule asks it of every dashboard, public ones too") {
    val source = site(
      s"frame { access = c.access.admin; $litNav }",
      homeWith("access = c.access.public")
    )
    booted(source).use { (_, ts) =>
      for {
        guest <- ts.auth.sessionFor(TestAuth.guest)
        press <- pressOfFrame(ts)
        nobody <- pageAs(ts, "home", None)
        refused <- pageAs(ts, "home", Some(guest))
        admin <- pageAs(ts, "home", Some(ts.auth.defaultSession))
        pressed <- ts.post(press, as = Some(guest))
        calls <- ts.fake.recordedCalls
      } yield {
        assertNotEquals(nobody, Status.Ok)
        assertEquals(refused, Status.Forbidden)
        assertEquals(admin, Status.Ok)
        assertEquals(pressed, Status.Forbidden)
        assertEquals(calls.size, 0)
      }
    }
  }

  test("a frame without a rule adds none: who gets a dashboard gets its bars") {
    val source = site(
      s"access = c.access.admin\nframe { $litNav }",
      home + "\n" +
        """  ["wall"] { access = c.access.public; card = c.title("Wall") }"""
    )
    booted(source).use { (_, ts) =>
      for {
        press <- pressOfFrame(ts)
        wall <- pageAs(ts, "wall", None)
        house <- pageAs(ts, "home", None)
        pressed <- ts.post(press, as = None)
      } yield {
        assertEquals(wall, Status.Ok)
        assertNotEquals(house, Status.Ok)
        assertEquals(pressed, Status.NoContent)
      }
    }
  }

  test("who may open no dashboard may press nothing in the bars") {
    val source =
      site(s"access = c.access.admin\nframe { $litNav }", home)
    booted(source).use { (_, ts) =>
      for {
        guest <- ts.auth.sessionFor(TestAuth.guest)
        press <- pressOfFrame(ts)
        pressed <- ts.post(press, as = Some(guest))
        calls <- ts.fake.recordedCalls
      } yield {
        assertEquals(pressed, Status.Forbidden)
        assertEquals(calls.size, 0)
      }
    }
  }

  test("the frame is no page: not served, not listed, not a dashboard's key") {
    booted(site(s"frame { $litNav }", home)).use { (_, ts) =>
      for {
        page <- pageAs(ts, Dashboard.FrameSlug, Some(ts.auth.defaultSession))
        names <- ts.site.names
      } yield {
        assertEquals(page, Status.NotFound)
        assertEquals(names, List("home"))
      }
    } *> IO
      .blocking {
        val dir = os.temp.dir()
        val _ = PklWorkspace.bootstrap(dir)
        os.write.over(
          dir / Site.EntryFile,
          site("", home.replace("home", Dashboard.FrameSlug))
        )
        SourceEval
          .eval(dir, Site.EntryFile)
          .fold(e => fail(e.toString), _.value)
      }
      .flatMap(Site.decode(_).attempt)
      .map(r =>
        assert(
          r.left.exists(_.getMessage.contains(Dashboard.FrameSlug)),
          clue = r
        )
      )
  }

  test("a dashboard's id may not start as the frame's do") {
    val d = Dashboard(
      cards = Map("box" -> TestCard("<b></b>")),
      card = LayoutNode.Component(
        "box",
        id = Some(Dashboard.FrameIdPrefix + "bar")
      )
    )
    assert(
      d.validated.left.exists(_.exists(_.contains(Dashboard.FrameIdPrefix))),
      clue = d.validated
    )
  }

  private def reloadEvent(e: ServerSentEvent): Boolean =
    e.data.exists(_.contains(s"\"${PageWire.ReloadSignal}\":true"))

  /** What an open page is told while `edit` happens, until `enough`. */
  private def toldWhile(ts: TestServer, edit: IO[Unit])(
      enough: ServerSentEvent => Boolean
  ): IO[Vector[ServerSentEvent]] =
    (
      ts.gatedApp
        .run(Request[IO](Method.GET, uri"/sse/dashboard/home/patch?conn=k1"))
        .flatMap { resp =>
          IO.ref(false).flatMap { opened =>
            resp.body
              .through(ServerSentEvent.decoder[IO])
              .evalTap(e =>
                IO.whenA(e.data.exists(_.contains(PageWire.CursorSignal)))(
                  opened
                    .getAndSet(true)
                    .flatMap(was => edit.start.void.unlessA(was))
                )
              )
              .takeThrough(e => !enough(e))
              .compile
              .toVector
          }
        }
        .timeout(60.seconds)
    )

  /** What an open page is sent as it goes from `home` to `to`. */
  private def landing(ts: TestServer, to: String) =
    toldWhile(
      ts,
      ts.postResult(
        "sse/navigate",
        body = s"""{"${PageWire.ConnSignal}":"k1","path":"d/$to"}"""
      ).void
    )(_.data.exists(_.contains(s""""${PageWire.NavSignal}"""")))
      .map(_.dropWhile(!_.data.exists(_.contains("fhLeave("))))

  test("a navigation sends the frame again only where the target has its own") {
    val source = site(
      s"""import "@fh-dashboard/theme-beer.pkl" as beer
         |frame { $litNav }""".stripMargin,
      home + "\n" +
        """  ["away"] { card = c.title("Away") }
          |  ["dusk"] { card = c.title("Dusk"); theme = (beer.theme) { palette = "dusk" } }""".stripMargin
    )
    booted(source).use { (_, ts) =>
      for {
        same <- landing(ts, "away")
        shown <- ts.sessions.get("k1").flatMap(_.get.state)
        // The stream is gone, so this is a page of its own.
        other <- landing(ts, "dusk")
      } yield {
        def sends(events: Vector[ServerSentEvent], text: String) =
          events.exists(_.data.exists(_.contains(text)))
        assert(sends(same, "Away"), clue = same)
        assert(!sends(same, "Kitchen"), clue = same)
        assertEquals(shown.parts.toList.flatMap(_.shows), List("away"))
        // In the frame's hole, which a page load writes as the landing does.
        assert(sends(same, """<div id="site_islands-in"""), clue = same)
        assert(!sends(same, """id="site_root""""), clue = same)
        assert(sends(other, "Dusk") && sends(other, "Kitchen"), clue = other)
        assert(sends(other, """id="site_root""""), clue = other)
      }
    }
  }

  test("a change two parts show reaches the page in one send") {
    val source = site(
      s"frame { $litNav }",
      """  ["home"] { card = c.toggle(dump.entities.light_kitchen) }"""
    )
    booted(source).use { (_, ts) =>
      for {
        v <- ts.viewer()
        // Each part's step publishes in its own time, so more than once.
        sends <- (1 to 20).toList.traverse(i =>
          ts.record(
            FixtureEntity("light.kitchen", if (i % 2 == 0) "on" else "off")
          ) *> (v.pull, v.pull).tupled
        )
      } yield sends.foreach { (first, second) =>
        val cursor = first.flatMap(_.data).filter(_.contains("_cursor"))
        assert(
          cursor.exists(c => c.contains("\"p0\"") && c.contains("\"p1\"")),
          clue = first
        )
        assertEquals(cursor.size, 1)
        assertEquals(second, Nil)
      }
    }
  }

  test("versions published out of order leave no part behind the store") {
    // Two writers number a version each and publish in either order. A part
    // left at the older one would keep a pull waiting until the next change.
    booted(site(s"frame { $litNav }", home)).use { (_, ts) =>
      for {
        parts <- List(Dashboard.FrameSlug, "home").traverse(ts.server.liveSlug)
        _ <- (1 to 500).toList.traverse_(_ =>
          List
            .fill(4)(ts.store.changed(List(SourceKey.Dashboard("home"))))
            .parSequence
            .flatMap(numbers =>
              parts.traverse_(
                _.published.discrete
                  .find(_.exists(_.version == numbers.max))
                  .compile
                  .drain
                  .timeout(10.seconds)
              )
            )
        )
      } yield ()
    }
  }

  test("an edit to the frame repaints an open page, bars and dashboard") {
    booted(site("""frame { header = c.title("Before") }""", home)).use {
      (ws, ts) =>
        toldWhile(
          ts,
          ts.edit(
            ws / Site.EntryFile,
            site("""frame { header = c.title("After") }""", home)
          )
        )(_.data.exists(_.contains("After"))).map { told =>
          assert(!told.exists(reloadEvent), clue = told)
          assert(told.last.data.exists(_.contains("Home")), clue = told.last)
        }
    }
  }

  test("a dashboard given a theme of its own takes a frame in that theme") {
    booted(site(s"frame { $litNav }", home)).use { (ws, ts) =>
      toldWhile(
        ts,
        ts.edit(
          ws / Site.EntryFile,
          site(
            s"""import "@fh-dashboard/theme-beer.pkl" as beer
               |frame { $litNav }""".stripMargin,
            homeWith("""theme = (beer.theme) { palette = "dusk" }""")
          )
        )
      )(e => reloadEvent(e) || e.data.exists(_.contains("_site.home/"))) *> ts
        .page()
        .map(html => assert(html.contains("sse/call/_site.home/"), clue = html))
    }
  }

  // A transform the build refuses: Pkl evaluates it, the compile does not.
  private val brokenFrame =
    """frame { header = (c.title("x")).cellStyle("--x", c.expr("nosuchname")) }"""

  test("a frame that does not build shows its error, as a broken site does") {
    booted(site(brokenFrame, home)).use { (_, ts) =>
      ts.page()
        .map(html => assert(html.contains("nosuchname"), clue = html))
    }
  }

  test("an edit that breaks the frame leaves the site as it was") {
    booted(site("""frame { header = c.title("Kept") }""", home)).use {
      (ws, ts) =>
        toldWhile(
          ts,
          ts.edit(ws / Site.EntryFile, site(brokenFrame, home))
        )(_.data.exists(_.contains(PageWire.ToastSignal))) *>
          ts.page().map(html => assert(html.contains("Kept"), clue = html))
    }
  }
}
