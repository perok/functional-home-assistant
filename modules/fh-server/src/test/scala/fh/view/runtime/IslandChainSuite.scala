package fh.view.runtime

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.build.Site
import fh.view.model.{Dashboard, NodeId, SitePaths}
import fh.view.model.SitePaths.Hole
import fh.view.runtime.decide.{Shared, VarKey}
import fh.view.runtime.homeassistant.{Frame, StoreState}
import fh.view.runtime.http.PageWire
import fh.view.runtime.render.Renderer
import fh.view.runtime.render.Renderer.Stepped
import fh.view.runtime.session.RendererState
import fh.view.testkit.{
  FixtureEntity,
  HouseFixture,
  PklFixture,
  PklWorkspace,
  TestAuth
}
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

  private def server[A](source: String = house())(
      use: TestServer => IO[A]
  ): IO[A] = edited(source)((_, ts) => use(ts))

  /** With where its site is written, for an edit. */
  private def edited[A](source: String)(
      use: (os.Path, TestServer) => IO[A]
  ): IO[A] =
    Resource
      .eval(IO.blocking {
        val ws = os.temp.dir()
        val _ =
          PklWorkspace.bootstrap(ws, PklWorkspace.dumpOf(HouseFixture.all))
        os.write.over(ws / Site.EntryFile, source)
        ws
      })
      .flatMap(ws =>
        TestServer.ofWorkspace(ws, HouseFixture.all).map((ts, _) => (ws, ts))
      )
      .use(use(_, _))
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
      doc <- html(ts, path).map(TestDashboard.Document.of)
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
    )(s""""${Dashboard.PathKey.pendingSignal}"""")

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
            """id="bedroom_root""""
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
        // The island that stays is told where the page is now, which its links
        // follow in the browser (`FrameNavigateSmokeSuite`).
        val at = Dashboard.PathKey.committedSignal
        assert(moved.contains(s""""$at":"upstairs/wing/attic""""), clue = moved)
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
          "upstairs/bath" -> List(Dashboard.RootSlug, "upstairs", "bath")
        )
        assert(
          bath.contains(s""""${PageWire.PathSignal}":"d/upstairs/bath""""),
          clue = bath
        )
        // The hole's content alone: a link in what stays follows the path's
        // signals.
        for (sent <- List(bath, deeper, out))
          assertEquals(
            sent.linesIterator.count(_.startsWith("elements ")),
            1,
            clue = sent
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
        assert(
          sent.contains(s""""${PageWire.PathSignal}":"d/upstairs/bedroom""""),
          clue = sent
        )
        assert(!sent.contains("mode "), clue = sent)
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
          TestDashboard.pressIn(b, "upstairs_hall_1").getOrElse(fail(b))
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
    val rules = Map(
      "upstairs" -> "c.access.admin",
      "bath" -> "c.access.public",
      "garden" -> "c.access.public"
    )
    server(house(rules)) { ts =>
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

  // A page waits for the step of every island it shows.
  test("an island whose step raises starts over, and its pages go on") {
    server() { ts =>
      for {
        page <- open(ts, "d/upstairs/wing/attic")
        wing <- ts.server.liveSlug("wing")
        broken <- wing.renderer.get
          .map(_.rendererOf.get.validated)
          .map(v =>
            new Renderer(v) {
              override def step(prev: Shared, frame: Frame): Stepped =
                sys.error("no step")
            }
          )
        _ <- wing.install(RendererState.Ready(broken))
        _ <- wing.published.discrete
          .find(_.exists(broken.owns))
          .compile
          .drain
          .timeout(10.seconds)
        light = FixtureEntity("light.kitchen", _)
        _ <- page.sent(ts.record(light("off")))("\"p3\"")
        _ <- wing.renderer.discrete
          .find(_.rendererOf.exists(_ ne broken))
          .compile
          .drain
          .timeout(10.seconds)
        _ <- page.sent(ts.record(light("on")))("\"p3\"")
        _ <- page.sent(ts.record(light("off")))("\"p3\"")
      } yield ()
    }
  }

  test("an island that cannot even start says so on its pages") {
    server() { ts =>
      for {
        wing <- ts.server.liveSlug("wing")
        v <- wing.renderer.get.map(_.rendererOf.get.validated)
        _ <- wing.install(
          RendererState.Ready(new Renderer(v) {
            override def shared(state: StoreState): Shared =
              sys.error("no start")
          })
        )
        _ <- wing.renderer.discrete
          .find(_.rendererOf.isEmpty)
          .compile
          .drain
          .timeout(10.seconds)
        attic <- html(ts, "d/upstairs/wing/attic")
      } yield assert(attic.contains("no start"), clue = attic)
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
        places <- ts.site.placesWith("upstairs")
        _ <- ts.site.place(
          SitePaths(
            places.holes.updated(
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

  private def pushed(
      ts: TestServer,
      name: String,
      entry: String
  ): IO[(Status, String)] =
    IO.blocking(PklFixture.eval(name, entry).value.noSpaces)
      .flatMap(json => ts.postResult(s"system/push/$name", body = json))

  test("an island pushed alone stays where it stood, unless it holds others") {
    def entry(card: String) =
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |card = $card
         |""".stripMargin
    server() { ts =>
      for {
        attic <- pushed(ts, "attic", entry("""c.title("Pushed")"""))
        shown <- html(ts, "d/upstairs/wing/attic")
        loose <- pushed(ts, "cellar", entry("""c.title("In the cellar")"""))
        own <- html(ts, "d/cellar")
        // What it holds is not in what is pushed.
        holder <- pushed(
          ts,
          "cellar",
          entry("""(c.islands) { islands { ["x"] { card = c.title("X") } } }""")
        )
        held <- pushed(ts, "wing", entry("""c.title("No room")"""))
        // Its own page, new with this push, is one it can link to.
        links = (to: String) =>
          entry(s"""c.button("Go", c.view.navigate("$to"))""")
        linking <- pushed(ts, "attic", links("upstairs/bath"))
        itself <- pushed(ts, "shelter", links("shelter"))
        dead <- pushed(ts, "shelter", links("nowhere"))
      } yield {
        assertEquals(
          (linking._1, itself._1),
          (Status.Ok, Status.Ok),
          clue = (linking, itself)
        )
        assertEquals(dead._1, Status.BadRequest, clue = dead)
        assert(dead._2.contains("no page: 'nowhere'"), clue = dead)
        assertEquals(attic._1, Status.Ok, clue = attic)
        assert(shown.contains("Pushed"), clue = shown)
        assert(shown.contains("""id="wing_root""""), clue = shown)
        assertEquals(loose._1, Status.Ok, clue = loose)
        assert(own.contains("In the cellar"), clue = own)
        for (refused <- List(holder, held)) {
          assertEquals(refused._1, Status.BadRequest, clue = refused)
          assert(refused._2.contains("push site.pkl"), clue = refused)
        }
      }
    }
  }

  // A page shows several islands at once, and the next before the last has left.
  test("an island pushed alone has ids of its own, as the site gives it") {
    def ids(page: String) =
      """ id="([^"]*)"""".r.findAllMatchIn(page).map(_.group(1)).toSet
    server() { ts =>
      for {
        built <- html(ts, "d/upstairs/wing/attic")
        _ <- pushed(
          ts,
          "attic",
          """amends "@fh-dashboard/entry.pkl"
            |import "@fh-dashboard/components.pkl" as c
            |card = (c.column) { children { c.title("Pushed") } }
            |""".stripMargin
        )
        own <- html(ts, "d/upstairs/wing/attic")
      } yield {
        assert(own.contains("Pushed"), clue = own)
        assertEquals(ids(own) -- ids(built), Set.empty)
        assert(ids(own)("attic_c_0"), clue = own)
      }
    }
  }

  test("an island that comes to hold others is repainted where it stood") {
    // Its ids start with its name from then on, its root's too.
    val before = house()
    val after = before.replace(
      """["shed"] = room("shed")""",
      """["shed"] { card = (c.column) { children { c.title("Holding"); (c.islands) { islands { ["box"] = room("box") } } } } }"""
    )
    edited(before) { (ws, ts) =>
      for {
        page <- open(ts, "d/garden/shed")
        sent <- page.sent(ts.edit(ws / Site.EntryFile, after))("Holding")
        in <- goTo(ts, page, "d/garden/shed/box")
      } yield {
        assert(sent.contains("selector #garden_islands-in"), clue = sent)
        assert(sent.contains("""id="shed_root""""), clue = sent)
        assert(in.contains("In the box"), clue = in)
      }
    }
  }

  test("a popup covers what stands beside the island it is in, and no less") {
    server() { ts =>
      html(ts, "d/upstairs/wing/attic").map { page =>
        def covered(id: String) =
          s"""<[^>]* id="$id"[^>]*>""".r
            .findFirstIn(page)
            .getOrElse(fail(id, clues(page)))
            .contains("""data-preserve-attr="inert"""")
        for (id <- List("upstairs_light", "upstairs_hall", "wing_light"))
          assert(covered(id), clue = id)
        // The way to the island, and what is in it, which its own page card
        // covers.
        for (
          id <- List(
            "upstairs_root",
            "upstairs_islands",
            "wing_root",
            "attic_light"
          )
        )
          assert(!covered(id), clue = id)
      }
    }
  }

  private def press(ts: TestServer, page: Open, path: String, node: String) =
    html(ts, path)
      .map(TestDashboard.pressIn(_, node).getOrElse(fail(s"no press on $node")))
      .flatMap(url =>
        ts.postResult(
          url,
          body = s"""{"${PageWire.ConnSignal}":"${page.conn}"}"""
        )
      )

  private val Mode = VarKey(NodeId.derived("site_all"), "mode")

  private def held(ts: TestServer, page: Open): IO[List[Option[String]]] =
    ts.sessions
      .get(page.conn)
      .flatMap(_.get.state)
      .map(_.parts.toList.map(_.values.get(Mode)))

  test("a choice in one island moves all that read it, and is committed last") {
    server(moded) { ts =>
      for {
        page <- open(ts, "d/up/room")
        fromSite <- page.sent(press(ts, page, "d/up/room", "site_night"))(
          s"""${Mode.committedSignal}":"night""""
        )
        inside <- held(ts, page)
        fromRoom <- page.sent(press(ts, page, "d/up/room", "room_day"))(
          s"""${Mode.committedSignal}":"day""""
        )
        after <- held(ts, page)
      } yield {
        // The site's own, the floor's and the room's.
        for (text <- List("The site at night", "Up at night", "Room at night"))
          assert(fromSite.contains(text), clue = (text, fromSite))
        assertEquals(
          Mode.committedSignal.r.findAllIn(fromSite).size,
          1,
          clue = fromSite
        )
        assert(
          fromSite.indexOf(Mode.committedSignal) >
            fromSite.lastIndexOf("at night"),
          clue = fromSite
        )
        assertEquals(inside, List.fill(3)(Some("night")))
        for (text <- List("The site by day", "Up by day", "Room by day"))
          assert(fromRoom.contains(text), clue = (text, fromRoom))
        assertEquals(after, List.fill(3)(Some("day")))
      }
    }
  }

  test("an island gone to opens at the value chosen, as one loaded does") {
    server(moded) { ts =>
      for {
        page <- open(ts, "d/home")
        _ <- page.sent(press(ts, page, "d/home", "site_night"))("night")
        in <- goTo(ts, page, "d/up/room")
        loaded <- html(ts, s"d/up/room?${Mode.urlParam}=night")
      } yield {
        for (
          sent <- List(in, loaded); text <- List("Up at night", "Room at night")
        )
          assert(sent.contains(text), clue = (text, sent))
        assert(!in.contains("The site at night"), clue = in)
        assertEquals(
          s"""data-fh-url:mode""".r.findAllIn(loaded).size,
          1,
          clue = loaded
        )
      }
    }
  }

  test("an island's own choices end as it is left, those around it live on") {
    // `level` is the room's, `mode` the site's.
    val source = moded
      .replace(
        "card = (c.column) {\n                  children {",
        """card = (c.column) {
        |                  vars { level.defaultingTo("low") }
        |                  children {
        |                    (c.button("High", level.choose("high"))) { id = "high" }
        |                    c.iff(level.valueIs("high")).then(c.title("Room high")).`else`(c.title("Room low"))""".stripMargin
      )
      .replace(
        "local mode = c.variable(\"mode\")",
        "local mode = c.variable(\"mode\")\nlocal level = c.variable(\"level\")"
      )
    server(source) { ts =>
      for {
        page <- open(ts, "d/up/room")
        high <- page.sent(press(ts, page, "d/up/room", "room_high"))("high")
        _ <- page.sent(press(ts, page, "d/up/room", "site_night"))("night")
        _ <- goTo(ts, page, "d/home")
        back <- goTo(ts, page, "d/up/room")
      } yield {
        assert(high.contains("Room high"), clue = high)
        assert(back.contains("Room low"), clue = back)
        assert(!back.contains("Room high"), clue = back)
        assert(back.contains("Room at night"), clue = back)
      }
    }
  }

  test("the island declaring a variable alone refuses a value of it") {
    server(moded) { ts =>
      for {
        page <- open(ts, "d/up/room")
        refused <- press(ts, page, "d/up/room", "room_never")
        still <- held(ts, page)
        // The site takes it, and the room has no case for it.
        dusk <- page.sent(press(ts, page, "d/up/room", "room_dusk"))("dusk")
        now <- held(ts, page)
        fresh <- html(ts, s"d/up/room?${Mode.urlParam}=dusk")
        dropped <- html(ts, s"d/up/room?${Mode.urlParam}=never")
      } yield {
        assert(
          refused._2.contains("'never' is not a value 'mode' can take"),
          clue = refused
        )
        assertEquals(still, List.fill(3)(None))
        assert(dusk.contains("The site at dusk"), clue = dusk)
        assertEquals(now, List.fill(3)(Some("dusk")))
        for (gone <- List("Room by day", "Room at night"))
          assert(!fresh.contains(gone), clue = fresh)
        assert(dropped.contains("Room by day"), clue = dropped)
      }
    }
  }

  test("Back takes every island back to the entry's value") {
    server(moded) { ts =>
      for {
        page <- open(ts, "d/up/room")
        _ <- page.sent(press(ts, page, "d/up/room", "site_night"))("night")
        back <- page.sent(
          ts.postAnswer(
            "sse/history",
            body = s"""{"${PageWire.ConnSignal}":"${page.conn}"}""",
            headers = Headers(Header.Raw(PageWire.BackHeader, "t1"))
          )
        )("t1")
        after <- held(ts, page)
      } yield {
        for (text <- List("The site by day", "Up by day", "Room by day"))
          assert(back.contains(text), clue = (text, back))
        assertEquals(after, List.fill(3)(None))
      }
    }
  }

  test("an edit of the default moves the islands that read it") {
    edited(moded) { (ws, ts) =>
      for {
        page <- open(ts, "d/up/room")
        sent <- page.sent(
          ts.edit(
            ws / Site.EntryFile,
            moded.replace("defaultingTo(\"day\")", "defaultingTo(\"night\")")
          )
        )("Room at night")
        // A push reads it where the island stands.
        pushed <- pushed(
          ts,
          "room",
          """amends "@fh-dashboard/entry.pkl"
            |import "@fh-dashboard/components.pkl" as c
            |card = c.iff(c.variable("mode").valueIs("night")).then(c.title("Pushed at night"))
            |""".stripMargin
        )
        loaded <- html(ts, "d/up/room")
      } yield {
        assert(sent.contains("The site at night"), clue = sent)
        assertEquals(pushed._1, Status.Ok, clue = pushed)
        assert(loaded.contains("Pushed at night"), clue = loaded)
      }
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

  /** A site with a `mode`, which its card, `up` and the room in that each read;
    * only the site's own has no case for `never`, and the room none for `dusk`.
    */
  private val moded: String =
    """amends "@fh-dashboard/site.pkl"
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/core/node.pkl" as nodeMod
      |import "@fh-dashboard/core/group.pkl" as groupMod
      |
      |local mode = c.variable("mode")
      |local function said(who: String) = new Mapping<String, nodeMod.LayoutNode> {
      |  ["day"] = c.title("\(who) by day")
      |  ["night"] = c.title("\(who) at night")
      |}
      |local function choose(at: String) = (c.button(at, mode.choose(at))) { id = at }
      |
      |card = (c.column) {
      |  id = "all"
      |  vars { mode.defaultingTo("day").inHistory() }
      |  children {
      |    choose("night")
      |    groupMod.inner("div", "said", nodeMod.match(mode.value, (said("The site")) {
      |      ["dusk"] = c.title("The site at dusk")
      |    }))
      |    (c.islands) { default = "home"; islands {
      |      ["home"] { card = c.title("Home") }
      |      ["up"] {
      |        card = (c.column) {
      |          children {
      |            groupMod.inner("div", "said", nodeMod.match(mode.value, said("Up")))
      |            (c.islands) { islands {
      |              ["room"] {
      |                card = (c.column) {
      |                  children {
      |                    groupMod.inner("div", "said", nodeMod.match(mode.value, said("Room")))
      |                    choose("day")
      |                    choose("dusk")
      |                    choose("never")
      |                  }
      |                }
      |              }
      |            } }
      |          }
      |        }
      |      }
      |    } }
      |  }
      |}
      |""".stripMargin

  /** `rules`: the `access` of the islands that set one. */
  private def house(rules: Map[String, String] = Map.empty): String = {
    def access(name: String) = rules.get(name).fold("")(r => s"access = $r")
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/entry.pkl"
       |import "@fh-home/dump.pkl" as dump
       |
       |local light = (c.toggle(dump.entities.light_kitchen)) { id = "light" }
       |local here = c.button("Here", c.view.navigate("upstairs/wing"))
       |local function room(name: String): entry = (entry) {
       |  card = (c.column) { children { c.title("In the \\(name)"); light } }
       |}
       |// In two islands, under one name.
       |local bath: entry = (room("bath")) { ${access("bath")} }
       |
       |card = (c.frame) { main = (c.islands) { id = "islands"; default = "home"; islands {
       |  ["home"] = room("home")
       |  ["upstairs"] {
       |    ${access("upstairs")}
       |    card = (c.column) {
       |      children {
       |        light
       |        here
       |        c.button("Upstairs", c.view.navigate("upstairs"))
       |        c.button("Wing", c.view.navigate("upstairs/wing"))
       |        c.button("Bath", c.view.navigate("upstairs/bath"))
       |        (c.tabs) {
       |          id = "hall"
       |          tabs {
       |            ["first"] { c.title("In the first tab") }
       |            ["second"] { c.title("In the second tab") }
       |          }
       |        }
       |        (c.islands) {
       |          id = "islands"
       |          default = "bedroom"
       |          islands {
       |            ["bedroom"] = room("bedroom")
       |            ["bath"] = bath
       |            ["wing"] {
       |              card = (c.column) {
       |                children {
       |                  light
       |                  here
       |                  (c.islands) {
       |                    id = "islands"
       |                    islands {
       |                      ["attic"] {
       |                        card = (c.column) { children { c.title("In the attic"); light; here } }
       |                      }
       |                    }
       |                  }
       |                }
       |              }
       |            }
       |          }
       |        }
       |      }
       |    }
       |  }
       |  ["garden"] {
       |    ${access("garden")}
       |    card = (c.islands) {
       |      id = "islands"
       |      islands { ["bath"] = bath; ["shed"] = room("shed") }
       |    }
       |  }
       |} } }
       |""".stripMargin
  }
}
