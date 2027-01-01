package fh.view.runtime

import fh.view.runtime.session.PageWire
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{Site, SourceEval}
import fh.view.model.Dashboard
import fh.view.runtime.decide.SourceKey
import fh.view.testkit.{FixtureEntity, HouseFixture, PklWorkspace, TestAuth}
import org.http4s.{Method, Request, ServerSentEvent, Status, Uri}
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** The site's own island, a frame, as a part of every page: who gets through
  * it, and what it does to the site when it changes.
  */
class SiteFrameSuite extends ServerHarness {

  private def site(
      bars: String,
      dashboards: String,
      settings: String = ""
  ): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |$settings
       |card = (c.frame) {
       |  $bars
       |  main = (c.islands) {
       |    id = "islands"
       |    islands {
       |$dashboards
       |    }
       |  }
       |}
       |""".stripMargin

  private val home = """  ["home"] { card = c.title("Home") }"""

  private val litNav =
    "nav = c.toggle(dump.entities.light_kitchen)"

  private def booted(source: String): Resource[IO, (os.Path, TestServer)] =
    for {
      ws <- Resource.eval(IO.blocking {
        val dir = os.temp.dir()
        val _ = PklWorkspace.bootstrap(
          dir,
          PklWorkspace.dumpOf(HouseFixture.all)
        )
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

  test("the site's rule is a default: who gets a dashboard gets the bars") {
    val source = site(
      litNav,
      home + "\n" +
        """  ["wall"] { access = c.access.public; card = c.title("Wall") }""",
      settings = "access = c.access.admin"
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

  test("a menu in a bar has the admins' link for admins alone") {
    val menu =
      """nav = c.row(new {
        |  c.button("Menu", c.view.popup("menu", c.column(new {
        |    c.button("Home", c.view.navigate("home"))
        |    c.iff(c.access.admin).then(c.button("Admin", c.view.navigate("manage")))
        |  }))).icon("mdi:menu")
        |})""".stripMargin
    val admin =
      """  ["manage"] { access = c.access.admin; card = c.title("Admin") }"""
    booted(site(menu, home + "\n" + admin)).use { (_, ts) =>
      def links(as: String): IO[List[String]] =
        ts.run(
          Request[IO](
            Method.GET,
            uri"/d/home".withQueryParam("v.site_root.popups", "menu")
          ),
          as = Some(as)
        ).flatMap(_.bodyText.compile.string)
          .map(html =>
            List("d/home", "d/manage")
              .filter(to => html.contains(s"""href="$to""""))
          )
      for {
        user <- ts.auth.sessionFor(TestAuth.guest)
        forAdmin <- links(ts.auth.defaultSession)
        forUser <- links(user)
      } yield {
        assertEquals(forAdmin, List("d/home", "d/manage"))
        assertEquals(forUser, List("d/home"))
      }
    }
  }

  test("who may open no dashboard may press nothing in the bars") {
    val source =
      site(litNav, home, settings = "access = c.access.admin")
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
    booted(site(litNav, home)).use { (_, ts) =>
      for {
        page <- pageAs(ts, Dashboard.RootSlug, Some(ts.auth.defaultSession))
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
          site("", home.replace("home", Dashboard.RootSlug))
        )
        val r = SourceEval.eval(dir, Site.EntryFile).map(_.value)
        assert(
          r.left.exists(_.contains(s"the name '${Dashboard.RootSlug}'")),
          clue = r
        )
      }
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
    )(_.data.exists(_.contains(s""""${Dashboard.PathKey.pendingSignal}"""")))
      .map(
        _.dropWhile(!_.data.exists(_.contains(s""""${PageWire.PathSignal}"""")))
      )

  test("a navigation leaves the frame as it is") {
    val source =
      site(litNav, home + "\n" + """  ["away"] { card = c.title("Away") }""")
    booted(source).use { (_, ts) =>
      for {
        same <- landing(ts, "away")
        shown <- ts.sessions.get("k1").flatMap(_.get.state)
      } yield {
        def sends(events: Vector[ServerSentEvent], text: String) =
          events.exists(_.data.exists(_.contains(text)))
        assert(sends(same, "Away"), clue = same)
        assert(!sends(same, "Kitchen"), clue = same)
        assertEquals(shown.path.text, "away")
        // In the frame's hole, which a page load writes as the landing does.
        assert(sends(same, """<div id="site_islands-in"""), clue = same)
        assert(!sends(same, """id="site_root""""), clue = same)
      }
    }
  }

  test("a change two parts show reaches the page in one send") {
    val source = site(
      litNav,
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
    booted(site(litNav, home)).use { (_, ts) =>
      for {
        parts <- List(Dashboard.RootSlug, "home").traverse(ts.server.liveSlug)
        _ <- (1 to 500).toList.traverse_(_ =>
          List
            .fill(4)(ts.store.changed(List(SourceKey.Dashboard("home"))))
            .parSequence
            .flatMap(numbers =>
              parts.traverse_(
                _.published.discrete
                  // Or past it: a step starting numbers a version of its own.
                  .find(_.exists(_.version >= numbers.max))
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
    booted(site("""header = c.title("Before")""", home)).use { (ws, ts) =>
      toldWhile(
        ts,
        ts.edit(
          ws / Site.EntryFile,
          site("""header = c.title("After")""", home)
        )
      )(_.data.exists(_.contains("After"))).map { told =>
        assert(!told.exists(reloadEvent), clue = told)
        assert(told.last.data.exists(_.contains("Home")), clue = told.last)
      }
    }
  }

  // A transform the build refuses: Pkl evaluates it, the compile does not.
  private val brokenFrame =
    """header = (c.title("x")).cellStyle("--x", c.expr("nosuchname"))"""

  test("a frame that does not build shows its error, as a broken site does") {
    booted(site(brokenFrame, home)).use { (_, ts) =>
      ts.page()
        .map(html => assert(html.contains("nosuchname"), clue = html))
    }
  }

  test("an edit that breaks the frame leaves the site as it was") {
    booted(site("""header = c.title("Kept")""", home)).use { (ws, ts) =>
      toldWhile(
        ts,
        ts.edit(ws / Site.EntryFile, site(brokenFrame, home))
      )(_.data.exists(_.contains(PageWire.ToastSignal))) *>
        ts.page().map(html => assert(html.contains("Kept"), clue = html))
    }
  }
}
