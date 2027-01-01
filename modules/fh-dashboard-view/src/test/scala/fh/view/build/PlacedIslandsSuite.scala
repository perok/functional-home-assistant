package fh.view.build

import fh.view.history.HistoryProvider
import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.{Dashboard, LayoutNode, PagePath, SitePaths, Theme}
import fh.view.testkit.{DumpOnTimeout, PklFixture, TestCard}

/** What a site refuses of an island for where it stands: each through the real
  * `site.pkl`, one island at fault leaving the rest.
  */
class PlacedIslandsSuite extends DumpOnTimeout {

  private def decoded(islands: String): IO[Site.Decoded] =
    decodedSite(s"card = (c.islands) { islands {\n$islands\n} }")

  private def siteJson(islands: String): IO[io.circe.Json] =
    evaluated(s"card = (c.islands) { islands {\n$islands\n} }")

  private def decodedSite(body: String): IO[Site.Decoded] =
    evaluated(body).flatMap(
      Site.decode(_, providers = List(HistoryProvider.declared))
    )

  private def evaluated(body: String): IO[io.circe.Json] =
    IO.blocking(
      PklFixture
        .eval(
          "site",
          s"""amends "@fh-dashboard/site.pkl"
             |import "@fh-dashboard/components.pkl" as c
             |import "@fh-dashboard/entry.pkl"
             |import "@fh-dashboard/query.pkl" as q
             |import "@fh-home/dump.pkl"
             |
             |local room: entry = (entry) { card = c.title("Room") }
             |
             |$body
             |""".stripMargin
        )
        .value
    )

  private def checkOnly(name: String, why: String)(islands: String): IO[Unit] =
    decoded(islands).map { d =>
      val failed = d.islands.collect { case (n, Left(e)) => n -> e }
      assertEquals(failed.map(_._1), List(name), clue = failed)
      assert(failed.head._2.contains(why), clue = failed)
    }

  test("the site's card is an island of its own, first, round every page") {
    decoded(
      """  ["up"] { card = (c.islands) { islands { ["room"] = room } } }
        |  ["home"] { card = c.title("Home") }""".stripMargin
    ).map { d =>
      assertEquals(
        d.islands.map(_._1),
        List(Dashboard.RootSlug, "home", "room", "up")
      )
      assert(d.islands.forall(_._2.isRight), clue = d.islands)
      assertEquals(
        d.paths.pages.map(p => p.path.text -> p.islands.toList),
        List(
          "home" -> List(Dashboard.RootSlug, "home"),
          "up" -> List(Dashboard.RootSlug, "up"),
          "up/room" -> List(Dashboard.RootSlug, "up", "room")
        )
      )
    }
  }

  test("a site with no `c.islands` is one page, at /") {
    decodedSite("""card = c.title("Alone")""").map { d =>
      assertEquals(d.islands.map(_._1), List(Dashboard.RootSlug))
      assert(d.islands.forall(_._2.isRight), clue = d.islands)
      assertEquals(
        d.paths.pages.map(p => p.path -> p.islands.toList),
        List(PagePath.default -> List(Dashboard.RootSlug))
      )
    }
  }

  test("an island that carries a theme is refused: the site sets it") {
    val alone = Dashboard(Map.empty, LayoutNode.Component("x"), slug = "up")
      .copy(theme = Some(Theme()))
    val placed = PlacedIslands(Map("up" -> Right(alone)), SitePaths.flat(None))
    assert(
      placed("up").left.exists(_.contains("the site's to set")),
      clue = placed("up")
    )
  }

  test("nor is the site's own `c.islands` where it can be hidden") {
    decodedSite(
      """card = c.button("Open", c.view.popup("p", (c.islands) { islands { ["room"] = room } }))"""
    ).map(d =>
      assert(
        d.islands.toMap
          .apply(Dashboard.RootSlug)
          .left
          .exists(_.contains("can be hidden")),
        clue = d.islands
      )
    )
  }

  test("a `c.islands` is always on the page, and the only one") {
    checkOnly("up", "can be hidden")(
      """  ["up"] {
        |    card = (c.tabs) { tabs { ["a"] { (c.islands) { islands { ["room"] = room } } } } }
        |  }""".stripMargin
    ) *> checkOnly("up", "can be hidden")(
      """  ["up"] { card = c.button("Open", c.view.popup("p", (c.islands) { islands { ["room"] = room } })) }"""
    ) *> checkOnly("up", "can be hidden")(
      """  ["up"] {
        |    card = c.iff(q.from(dump.lights.all).where(q.eq(q.stateProp, "on")).any())
        |      .then((c.islands) { islands { ["room"] = room } })
        |  }""".stripMargin
    ) *> checkOnly("up", "can be hidden")(
      """  ["up"] {
        |    card = q.from(dump.lights.all).where(q.eq(q.stateProp, "on"))
        |      .render((_) -> (c.islands) { islands { ["room"] = room } }).build()
        |  }""".stripMargin
    ) *> checkOnly("up", "one `c.islands` at most")(
      """  ["up"] {
        |    card = (c.column) {
        |      children {
        |        (c.islands) { islands { ["room"] = room } }
        |        (c.islands) { islands { ["room"] = room } }
        |      }
        |    }
        |  }""".stripMargin
    )
  }

  test("the ids of islands on one page are told apart by a name") {
    checkOnly("site", "set another `name`")(
      """  ["site"] { card = (c.islands) { islands { ["room"] = room } } }"""
    ) *> checkOnly("up", "starts with 'up_room_'")(
      """  ["up"] {
        |    card = (c.column) {
        |      children {
        |        (c.title("Up")) { id = "room_title" }
        |        (c.islands) { islands { ["up_room"] = room } }
        |      }
        |    }
        |  }""".stripMargin
    ) *> decoded(
      """  ["up stairs"] {
        |    card = (c.islands) { islands { ["room"] = room } }
        |  }
        |  ["site"] {
        |    name = "grounds"
        |    card = (c.islands) { islands { ["room"] = room } }
        |  }""".stripMargin
    ).map { d =>
      assert(d.islands.forall(_._2.isRight), clue = d.islands)
      // No id token, and it is what every id in it starts with.
      assert(
        d.islands.toMap
          .get("up stairs")
          .flatMap(_.toOption)
          .exists(v =>
            v.dashboard.index.all
              .forall(ix => v.dashboard.index.id(ix).startsWith("up_stairs_"))
          ),
        clue = d.islands
      )
      assertEquals(
        d.paths.pages.map(_.path.text),
        List("site", "site/room", "up stairs", "up stairs/room"),
        clue = d.paths
      )
    }
  }

  test("a card of one name is one card on the whole site") {
    def island(slug: String, css: String) =
      slug -> Right(
        Dashboard(
          Map("banner" -> TestCard("<i></i>", css = css)),
          LayoutNode.Component("banner"),
          slug = slug
        )
      )
    def placed(css: String) = PlacedIslands(
      Map(island("hall", ".b{color:red}"), island("yard", css)),
      SitePaths.flat(None)
    )
    val clash = placed(".b{color:blue}")
    assert(clash("hall").isRight)
    assert(
      clash("yard").left.exists(e =>
        e.contains("card 'banner'") && e.contains("'hall'")
      ),
      clue = clash("yard")
    )
    assert(placed(".b{color:red}")("yard").isRight)
  }

  test("a link goes to a page the site has, wherever it is written") {
    val links = List[(String, String => String)](
      "a button" -> (to => s"""c.button("Go", $to)"""),
      "loading the page" -> (to => s"""c.button("Go", $to.pageLoad())"""),
      "a pill" -> (to => s"""c.pill($to).label("Go")"""),
      "a card that is no anchor" -> (to =>
        s"""c.entityCard(dump.lights.all.first).tapAction($to)"""
      ),
      "in a popup" -> (to =>
        s"""c.button("Open", c.view.popup("p", c.button("Go", $to)))"""
      ),
      "on a closed tab" -> (to =>
        s"""(c.tabs) { tabs { ["a"] { c.title("A") }; ["b"] { c.button("Go", $to) } } }"""
      ),
      "in a set" -> (to =>
        s"""q.from(dump.lights.all).render((_) -> c.pill($to).label("Go")).build()"""
      )
    )
    val names = links.indices.map(i => s"home$i").toList
    // Each in an island of its own, so each is refused on its own.
    def linkingTo(path: String) =
      decoded(
        names
          .zip(links)
          .map { case (name, (_, card)) =>
            s"""  ["$name"] { card = ${card(
                s"""c.view.navigate("$path")"""
              )} }"""
          }
          .prepended(
            """  ["up"] { card = (c.islands) { default = "room"; islands { ["room"] = room } } }"""
          )
          .mkString("\n")
      )
    List("up", "up/room", "home0").traverse_(path =>
      linkingTo(path).map(d =>
        assert(d.islands.forall(_._2.isRight), clue = (path, d.islands))
      )
    ) *> List("room", "up/attic", "up/room/bed", "/home0", "").traverse_(path =>
      linkingTo(path).map { d =>
        val failed = d.islands.collect { case (n, Left(e)) => n -> e }
        assertEquals(failed.map(_._1).sorted, names, clue = path)
        failed.foreach { (name, why) =>
          val where = links(names.indexOf(name))._1
          assert(
            why.contains(s"links to no page: '$path'"),
            clue = (where, why)
          )
          assert(
            why.contains(
              s"the pages are ${(names ++ List("up", "up/room") ++ AdminSite.pages.map(_.text)).mkString(", ")}"
            ),
            clue = (where, why)
          )
        }
      }
    )
  }

  test("a page that goes breaks the links to it, in an island left as it was") {
    val linking =
      """  ["home"] { card = c.button("Up", c.view.navigate("up")) }"""
    for {
      both <- siteJson(s"""$linking
        |  ["up"] = room""".stripMargin)
      before <- Site.decode(both, providers = List(HistoryProvider.declared))
      live = before.islands.collect { case (n, Right(v)) => n -> v }.toMap
      _ = assertEquals(live.size, 3)
      alone <- siteJson(linking)
      after <- Site.decode(
        alone,
        providers = List(HistoryProvider.declared),
        live = live
      )
    } yield assert(
      after.islands.toMap.apply("home").left.exists(_.contains("'up'")),
      clue = after.islands
    )
  }

  /** `up` holding `room`, both under a site whose card declares `mode`. */
  private def reading(
      room: String,
      up: String = "",
      site: String = "vars { mode.defaultingTo(\"day\") }",
      more: String = ""
  ): String =
    s"""local mode = c.variable("mode")
       |local reads = c.iff(mode.valueIs("day")).then(c.title("Day")).`else`(c.title("Night"))
       |local reader: entry = (entry) { name = "reader"; card = $room }
       |card = (c.column) {
       |  id = "all"
       |  $site
       |  children { (c.islands) { islands {
       |    ["up"] {
       |      card = (c.column) {
       |        id = "all"
       |        $up
       |        children { (c.islands) { islands { ["room"] = reader } } }
       |      }
       |    }
       |    $more
       |  } } }
       |}""".stripMargin

  private def failures(d: Site.Decoded): Map[String, String] =
    d.islands.collect { case (n, Left(e)) => n -> e }.toMap

  /** The node declaring what `reader` reads as `mode`. */
  private def declarer(d: Site.Decoded): Option[String] =
    d.islands.toMap
      .apply("reader")
      .fold(fail(_), _.dashboard.around.get("mode"))
      .map(_.declarer)

  test("an island reads a variable of those around it, the nearest first") {
    val nearer = "vars { mode.defaultingTo(\"day\") }"
    for {
      far <- decodedSite(reading("reads"))
      near <- decodedSite(reading("reads", up = nearer))
      own <- decodedSite(
        reading(s"(c.column) { $nearer; children { reads } }")
      )
      // Unread, it is no part of the island.
      unread <- decodedSite(reading("""c.title("Room")"""))
      // Read there and declared below: the nearer hides it from its own alone.
      both <- decodedSite(
        reading(
          s"(c.column) { children { reads; (c.column) { $nearer; children { reads } } } }"
        )
      )
    } yield {
      for (d <- List(far, near, own, unread, both))
        assertEquals(failures(d), Map.empty[String, String])
      assertEquals(
        List(far, near, own, unread, both).map(declarer),
        List(Some("site_all"), Some("up_all"), None, None, Some("site_all"))
      )
    }
  }

  test(
    "one read or chosen that nothing around the island declares is refused"
  ) {
    List(
      "reads",
      """c.button("Night", mode.choose("night"))""",
      """c.history.chart(dump.entities.sensor_outside_temp).fromChooser()"""
    ).traverse_(card =>
      decodedSite(reading(card, site = "")).map { d =>
        assertEquals(failures(d).keySet, Set("reader"), clue = card)
        assert(
          failures(d)("reader").matches("(?s).*variable '(mode|window)'.*"),
          clue = d.islands
        )
      }
    )
  }

  // What the site declares is not seen beside its `c.islands`.
  test("a variable declared beside the islands is not around them") {
    decodedSite(
      """local mode = c.variable("mode")
        |card = (c.column) { children {
        |  (c.column) { vars { mode.defaultingTo("day") } }
        |  (c.islands) { islands { ["room"] { card = c.iff(mode.valueIs("day")).then(c.title("Day")) } } }
        |} }""".stripMargin
    ).map(d => assertEquals(failures(d).keySet, Set("room")))
  }

  test("an island in two places reads one declaration, or is refused") {
    def twice(declared: String) =
      s"""["down"] {
         |  card = (c.column) {
         |    id = "all"
         |    $declared
         |    children { (c.islands) { islands { ["room"] = reader } } }
         |  }
         |}""".stripMargin
    val own = "vars { mode.defaultingTo(\"day\") }"
    for {
      same <- decodedSite(reading("reads", more = twice("")))
      apart <- decodedSite(reading("reads", more = twice(own)))
      nowhere <- decodedSite(
        reading("reads", up = own, site = "", more = twice(""))
      )
      unread <- decodedSite(reading("""c.title("Room")""", more = twice(own)))
    } yield {
      for (d <- List(same, unread))
        assertEquals(failures(d), Map.empty[String, String])
      assertEquals(failures(apart).keySet, Set("reader"))
      assert(
        failures(apart)("reader").contains(
          "'mode', which 'down_all' declares at 'down/room' and 'site_all' at 'up/room'"
        ),
        clue = failures(apart)
      )
      assert(
        failures(nowhere)("reader")
          .contains("which nothing around it declares at 'down/room'"),
        clue = failures(nowhere)
      )
    }
  }

  test("what an island has no case for is no fault of the site's value") {
    decodedSite(
      reading(
        """c.history.chart(dump.entities.sensor_outside_temp)
          |  .over((p) -> p.history.chosen(mode, p.history.presets))""".stripMargin
      )
    ).map(d => assertEquals(failures(d), Map.empty[String, String]))
  }

  test("an edit of a declaration rebuilds the islands reading it, no other") {
    val other = """["other"] = room"""
    def site(default: String) =
      evaluated(
        reading(
          "reads",
          site = s"vars { mode.defaultingTo(\"$default\") }",
          more = other
        )
      )
    for {
      before <- site("day").flatMap(
        Site.decode(_, providers = List(HistoryProvider.declared))
      )
      live = before.islands.collect { case (n, Right(v)) => n -> v }.toMap
      _ = assertEquals(live.size, 4, clue = before.islands)
      after <- site("night").flatMap(
        Site.decode(_, providers = List(HistoryProvider.declared), live = live)
      )
    } yield assertEquals(
      after.islands.collect {
        case (n, Right(v)) if v.dashboard ne live(n).dashboard => n
      }.toSet,
      Set(Dashboard.RootSlug, "reader")
    )
  }

  test("an island whose holder does not decode says so") {
    evaluated(reading("reads"))
      .map(
        _.hcursor
          .downField(Site.IslandsKey)
          .downField("up")
          .withFocus(_ => io.circe.Json.obj())
          .top
          .get
      )
      .flatMap(Site.decode(_, providers = List(HistoryProvider.declared)))
      .map(d =>
        assert(
          failures(d)("reader").contains("island 'up' does not build"),
          clue = failures(d)
        )
      )
  }

  test("a site with an island inside itself is refused") {
    IO.blocking(
      PklFixture
        .eval(
          "site",
          """amends "@fh-dashboard/site.pkl"
            |import "@fh-dashboard/components.pkl" as c
            |import "@fh-dashboard/entry.pkl"
            |
            |local loop: entry = (entry) {
            |  name = "loop"
            |  card = (c.islands) { islands { ["again"] = loop } }
            |}
            |card = (c.islands) { islands { ["loop"] = loop } }
            |""".stripMargin
        )
        .value
    ).flatMap(
      Site.decode(_, providers = List(HistoryProvider.declared)).attempt
    ).map(r =>
      assert(
        r.left.exists(_.getMessage.contains("'loop' is inside itself")),
        clue = r
      )
    )
  }

  test("a link may go to the add-on's own pages, and no island has their key") {
    val linking =
      s"""["home"] { card = c.button("Edit", c.view.navigate("${AdminSite.editor.text}")) }"""
    val key = AdminSite.editor.keys.head
    def refused(islands: String): IO[String] =
      decoded(islands).attempt.map(
        _.fold(_.getMessage, d => fail(s"not refused: ${d.paths}"))
      )
    for {
      linked <- decoded(linking)
      _ = assertEquals(failures(linked), Map.empty)
      why <- refused(s"""["$key"] { card = c.title("Mine") }""")
      _ = assert(
        why.contains(s"the key '$key' is the add-on's own"),
        clue = why
      )
      // It is the site's own keys that are taken, not an island's further in.
      deeper <- decoded(
        s"""["up"] { card = (c.islands) { islands { ["$key"] { card = c.title("Mine") } } } }"""
      )
      _ = assertEquals(failures(deeper), Map.empty)
      pushed = PlacedIslands(
        linked.islands
          .map((name, d) => name -> d.map(_.dashboard))
          .toMap
          .updated(key, deeper.islands.toMap.apply(key).map(_.dashboard)),
        linked.paths.of(linked.slugs.toSet + key)
      ).alone(key)
    } yield assert(
      pushed.left.exists(_.contains(s"the key '$key' is the add-on's own")),
      clue = pushed
    )
  }
}
