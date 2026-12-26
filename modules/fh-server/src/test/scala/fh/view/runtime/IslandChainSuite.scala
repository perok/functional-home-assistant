package fh.view.runtime

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import fh.view.model.{Access, Dashboard, SitePaths}
import fh.view.model.SitePaths.Hole
import fh.view.runtime.http.PageWire
import fh.view.runtime.session.RendererState
import fh.view.testkit.{FixtureEntity, HouseFixture, PklFixture, TestAuth}
import org.http4s.{Header, Headers, Method, Request, ServerSentEvent}
import org.http4s.{Status, Uri}

import scala.concurrent.duration.*

/** Pages of any number of islands: which path shows which, what a page is let
  * in by, and what going from one to another sends.
  *
  * The house: `upstairs` shows its bedroom unless asked for its bath or its
  * wing; `wing` shows nothing of its own accord, and holds the attic; the bath
  * stands in the garden as well.
  */
class IslandChainSuite extends ServerHarness {
  import IslandChainSuite.*

  private def server[A](
      islands: List[Dashboard] = all,
      frame: Dashboard = plainFrame
  )(use: TestServer => IO[A]): IO[A] =
    TestServer
      .resource(
        islands.head,
        HouseFixture.all,
        others = islands.tail,
        access = Access.Authenticated,
        frame = Some(frame),
        paths = Some(house)
      )
      .use(use)
      .timeout(90.seconds)

  private def get(
      ts: TestServer,
      path: String,
      as: Option[String]
  ): IO[(Status, String)] =
    ts.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/$path")), as)
      .flatMap(r => r.bodyText.compile.string.map(r.status -> _))

  private def html(ts: TestServer, path: String): IO[String] =
    get(ts, path, Some(ts.auth.defaultSession)).map { (status, body) =>
      assertEquals(status, Status.Ok, clue = path)
      body
    }

  private final case class Open(
      conn: String,
      seen: Ref[IO, Vector[ServerSentEvent]]
  ) {

    /** What it is sent from `act` on, until `enough` of it came. */
    def sent(act: IO[Any])(enough: String): IO[String] =
      seen.set(Vector.empty) *> act *>
        (IO.sleep(10.millis) *> seen.get)
          .map(_.flatMap(_.data).mkString("\n"))
          .iterateUntil(_.contains(enough))
          .timeout(30.seconds)
  }

  /** The page at `path`, its stream open and its opening in. */
  private def open(ts: TestServer, path: String): IO[Open] =
    for {
      doc <- html(ts, path).map(TestServer.Document.of)
      seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
      opened <- Deferred[IO, Unit]
      resp <- ts.get(doc.stream)
      _ <- resp.body
        .through(ServerSentEvent.decoder[IO])
        .evalTap(e =>
          seen.update(_ :+ e) *> IO.whenA(isCursor(e))(opened.complete(()).void)
        )
        .compile
        .drain
        .start
      _ <- opened.get.timeout(30.seconds)
    } yield Open(doc.conn, seen)

  private def goTo(
      ts: TestServer,
      page: Open,
      path: String
  ): IO[String] =
    page.sent(
      ts.post(
        "sse/navigate",
        body = s"""{"${PageWire.ConnSignal}":"${page.conn}","path":"$path"}"""
      ).map(assertEquals(_, Status.NoContent, clue = path))
    )(s""""${PageWire.NavSignal}"""")

  private def shown(ts: TestServer, page: Open): IO[(String, List[String])] =
    ts.sessions
      .get(page.conn)
      .flatMap(_.get.state)
      .map(s => s.path.text -> s.slugs.toList)

  test("a path shows its islands, one in the other, and the defaults below") {
    server() { ts =>
      for {
        stopped <- html(ts, "d/upstairs")
        written <- html(ts, "d/upstairs/bedroom")
        bath <- html(ts, "d/upstairs/bath")
        empty <- html(ts, "d/upstairs/wing")
        attic <- html(ts, "d/upstairs/wing/attic")
        nowhere <- List("d/upstairs/attic", "d/bedroom", "d/home/bath", "d/")
          .traverse(get(ts, _, Some(ts.auth.defaultSession)).map(_._1))
      } yield {
        for (page <- List(stopped, written)) {
          assert(page.contains("In the bedroom"), clue = page)
          // Each in the hole of the one before it.
          val order = List(
            """id="site_islands-in"""",
            """id="upstairs_root"""",
            """id="upstairs_islands-in"""",
            """id="root""""
          ).map(page.indexOf(_))
          assert(order.forall(_ >= 0), clue = (order, page))
          assertEquals(order, order.sorted)
          assert(
            page.contains("sse/dashboard/upstairs/bedroom/patch"),
            clue = page
          )
        }
        assert(bath.contains("In the bath") && !bath.contains("In the bedroom"))
        assert(
          empty.contains(
            """<div id="wing_islands-in" class="fh-inner"></div>"""
          ),
          clue = empty
        )
        assert(attic.contains("In the attic"), clue = attic)
        assertEquals(nowhere, List.fill(4)(Status.NotFound))
      }
    }
  }

  test("every island reads the page's path, and a link above it is lit") {
    server() { ts =>
      for {
        attic <- html(ts, "d/upstairs/wing/attic")
        page <- open(ts, "d/upstairs")
        moved <- goTo(ts, page, "d/upstairs/wing/attic")
      } yield {
        def lit(in: String) =
          """<a class="[^"]*fh-current-dashboard[^>]*href="([^"]*)"""".r
            .findAllMatchIn(in)
            .map(_.group(1))
            .toList
        // Each island's own link to the wing, and the one to what holds it.
        assertEquals(
          lit(attic).sorted,
          List("d/upstairs", "d/upstairs/wing") ++
            List.fill(3)("d/upstairs/wing"),
          clue = attic
        )
        // The island that stays is told where the page is now.
        assertEquals(lit(moved).sorted, lit(attic).sorted, clue = moved)
      }
    }
  }

  test("a change all parts show reaches the page in one send") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/wing/attic")
        light = FixtureEntity("light.kitchen", "off")
        sent <- page.sent(ts.record(light))("\"p3\"")
      } yield {
        val cursors =
          sent.linesIterator.filter(_.contains(PageWire.CursorSignal)).toList
        assertEquals(cursors.size, 1, clue = sent)
        // The frame, `p0`, shows no light.
        for (part <- List("p1", "p2", "p3"))
          assert(cursors.head.contains(s""""$part""""), clue = cursors)
      }
    }
  }

  test("a navigation sends what differs, in the hole of the last that stays") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/bedroom")
        bath <- goTo(ts, page, "d/upstairs/bath")
        at <- shown(ts, page)
        deeper <- goTo(ts, page, "d/upstairs/wing/attic")
        out <- goTo(ts, page, "d/home")
      } yield {
        assertEquals(
          at,
          "upstairs/bath" -> List(Dashboard.FrameSlug, "upstairs", "bath")
        )
        assert(
          bath.contains(
            """fhLeave("d/upstairs/bath", true, ["v.site_","v.upstairs_"])"""
          ),
          clue = bath
        )
        assert(bath.contains("""<div id="upstairs_islands-in""""), clue = bath)
        assert(bath.contains("In the bath"), clue = bath)
        for (kept <- List("""id="upstairs_root"""", """id="site_root""""))
          assert(!bath.contains(kept), clue = (kept, bath))
        // Two islands, one in the other, in the same hole.
        assert(deeper.contains("""<div id="upstairs_islands-in""""), deeper)
        assert(deeper.contains("""id="wing_root""""), clue = deeper)
        assert(deeper.contains("In the attic"), clue = deeper)
        assert(out.contains("""<div id="site_islands-in""""), clue = out)
        assert(out.contains("""["v.site_"])"""), clue = out)
      }
    }
  }

  test("going up to an island that shows nothing empties its hole") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/wing/attic")
        up <- goTo(ts, page, "d/upstairs/wing")
        at <- shown(ts, page)
        down <- goTo(ts, page, "d/upstairs/wing/attic")
      } yield {
        assertEquals(at._2.last, "wing")
        assert(
          up.contains("""<div id="wing_islands-in" class="fh-inner"></div>"""),
          clue = up
        )
        assert(!up.contains("""id="wing_root""""), clue = up)
        assert(down.contains("In the attic"), clue = down)
        assert(!down.contains("""id="wing_root""""), clue = down)
      }
    }
  }

  test("a path to what is shown already changes the URL and paints nothing") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs")
        sent <- goTo(ts, page, "d/upstairs/bedroom")
      } yield {
        assert(sent.contains("""fhLeave("d/upstairs/bedroom", true, ["v."])"""))
        assert(sent.contains("fhLanded("), clue = sent)
        assert(!sent.contains("_root\""), clue = sent)
        assert(!sent.contains("In the bedroom"), clue = sent)
      }
    }
  }

  test("a choice made in an island that stays is kept") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/bedroom")
        press <- html(ts, "d/upstairs").map(b =>
          TestServer.pressIn(b, "upstairs_hall_1").getOrElse(fail(b))
        )
        chosen <- page.sent(
          ts.post(
            press,
            body = s"""{"${PageWire.ConnSignal}":"${page.conn}"}"""
          )
        )("In the second tab")
        away <- goTo(ts, page, "d/upstairs/bath")
        choices <- ts.sessions
          .get(page.conn)
          .flatMap(_.get.state)
          .map(_.showing("upstairs").toList.flatMap(_.vars.values))
      } yield {
        assertEquals(choices, List("1"), clue = chosen)
        assert(!away.contains("In the second tab"), clue = away)
      }
    }
  }

  test(
    "a page asks each rule on its path; one island's press, any of its pages"
  ) {
    val islands = List(
      home,
      upstairs.copy(access = Some(Access.Admin)),
      bedroom,
      bath.copy(access = Some(Access.Public)),
      wing,
      attic,
      garden.copy(access = Some(Access.Public)),
      shed
    )
    server(islands) { ts =>
      for {
        guest <- ts.auth.sessionFor(TestAuth.guest)
        statuses <- List(
          "d/home",
          "d/upstairs/bedroom",
          "d/upstairs/bath",
          "d/garden/bath",
          "d/garden/shed"
        ).traverse(p =>
          (get(ts, p, None), get(ts, p, Some(guest)))
            .mapN((nobody, user) => p -> (nobody._1, user._1))
        )
        page <- html(ts, "d/upstairs/bath")
        // The bath is on a page anyone may open, so its light is theirs too.
        bathPress <- IO(
          "sse/call/bath/[^'\"?]+\\?node=[A-Za-z0-9_]+".r
            .findFirstIn(page)
            .getOrElse(fail(page))
        )
        upstairsPress <- IO(
          "sse/call/upstairs/[^'\"?]+\\?node=upstairs_light[A-Za-z0-9_]*".r
            .findFirstIn(page)
            .getOrElse(fail(page))
        )
        pressed <- ts.post(bathPress, as = None)
        refused <- ts.post(upstairsPress, as = Some(guest))
      } yield {
        val see = Status.SeeOther
        assertEquals(
          statuses,
          List(
            // The site's own rule, where no island on the way sets one.
            "d/home" -> (see, Status.Ok),
            "d/upstairs/bedroom" -> (see, Status.Forbidden),
            "d/upstairs/bath" -> (see, Status.Forbidden),
            "d/garden/bath" -> (Status.Ok, Status.Ok),
            // Public around it, and it says nothing of its own.
            "d/garden/shed" -> (Status.Ok, Status.Ok)
          )
        )
        assertEquals(pressed, Status.NoContent)
        assertEquals(refused, Status.Forbidden)
      }
    }
  }

  test("an island that fails takes over the pages it is on, and no other") {
    server() { ts =>
      for {
        _ <- ts.server
          .liveSlug("wing")
          .flatMap(_.install(RendererState.Failed("the wing does not compile")))
        attic <- html(ts, "d/upstairs/wing/attic")
        bedroom <- html(ts, "d/upstairs/bedroom")
      } yield {
        assert(attic.contains("the wing does not compile"), clue = attic)
        assert(attic.contains("sse/dashboard/wing/recover"), clue = attic)
        assert(bedroom.contains("In the bedroom"), clue = bedroom)
      }
    }
  }

  test("a page whose path comes to name other islands reloads, no other does") {
    def reloads(page: Open) = page.seen.get.map(
      _.exists(
        _.data.exists(_.contains(s""""${PageWire.ReloadSignal}":true"""))
      )
    )
    server() { ts =>
      for {
        bath <- open(ts, "d/upstairs/bath")
        attic <- open(ts, "d/upstairs/wing/attic")
        home <- open(ts, "d/home")
        _ <- ts.site.place(
          SitePaths(
            house.holes.updated(
              "upstairs",
              Hole(Map("bath" -> "bedroom", "wing" -> "wing"), Some("bath"))
            )
          )
        )
        _ <- reloads(bath).iterateUntil(identity).timeout(10.seconds)
        // By now they had their chance to.
        others <- (reloads(attic), reloads(home)).tupled
      } yield assertEquals(others, (false, false))
    }
  }

  test("a Back asked at a path the page has left changes nothing") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/bedroom")
        _ <- goTo(ts, page, "d/upstairs/bath")
        session <- ts.sessions.get(page.conn).map(_.get)
        before <- session.state
        ask = (path: String) =>
          ts.postAnswer(
            "sse/history",
            body = s"""{"${PageWire.ConnSignal}":"${page.conn}"}""",
            headers = Headers(Header.Raw(PageWire.PathHeader, path))
          ).map(_._1)
        // The URL of the page left, which stopped at the default.
        left <- ask("d/upstairs")
        after <- session.state
      } yield {
        assertEquals(left, Status.NoContent)
        assertEquals(after, before)
      }
    }
  }
}

object IslandChainSuite {

  private def island(slug: String, body: String): Dashboard =
    Dashboard.holder(
      PklFixture
        .buildDashboard(
          slug,
          s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |import "@fh-dashboard/components/base/islands.pkl" as islandsMod
           |import "@fh-home/dump.pkl" as dump
           |
           |local light = (c.toggle(dump.entities.light_kitchen)) { id = "light" }
           |local here = c.button("Here", c.view.navigate("upstairs/wing"))
           |local inner = new islandsMod.Islands { id = "islands" }
           |
           |card = (c.column) {
           |  children {
           |$body
           |  }
           |}
           |""".stripMargin
        )
        .copy(theme = None)
    )

  private def room(slug: String): Dashboard =
    island(slug, s"""    c.title("In the $slug")\n    light""")

  private val home = room("home")
  private val bedroom = room("bedroom")
  private val bath = room("bath")
  private val attic =
    island(
      "attic",
      """    c.title("In the attic")
      |    light
      |    here""".stripMargin
    )
  private val shed = room("shed")
  private val garden = island("garden", "    inner")
  private val wing = island("wing", "    light\n    here\n    inner")
  private val upstairs = island(
    "upstairs",
    """    light
      |    here
      |    c.button("Upstairs", c.view.navigate("upstairs"))
      |    c.button("Wing", c.view.navigate("upstairs/wing"))
      |    c.button("Bath", c.view.navigate("upstairs/bath"))
      |    (c.tabs) {
      |      id = "hall"
      |      tabs {
      |        ["first"] { c.title("In the first tab") }
      |        ["second"] { c.title("In the second tab") }
      |      }
      |    }
      |    inner""".stripMargin
  )

  private val all =
    List(home, upstairs, bedroom, bath, wing, attic, garden, shed)

  private val plainFrame: Dashboard = PklFixture.defaultSiteFrame

  private val house = SitePaths(
    Map(
      SitePaths.Site -> Hole(
        Map("home" -> "home", "upstairs" -> "upstairs", "garden" -> "garden"),
        Some("home")
      ),
      "upstairs" -> Hole(
        Map("bedroom" -> "bedroom", "bath" -> "bath", "wing" -> "wing"),
        Some("bedroom")
      ),
      "wing" -> Hole(Map("attic" -> "attic"), None),
      "garden" -> Hole(Map("bath" -> "bath", "shed" -> "shed"), None)
    )
  )
}
