package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.{Dashboard, LayoutNode, PagePath, SitePaths, Theme}
import fh.view.testkit.{DumpOnTimeout, PklFixture}

/** What a site refuses of an island for where it stands: each through the real
  * `site.pkl`, one island at fault leaving the rest.
  */
class PlacedIslandsSuite extends DumpOnTimeout {

  private def decoded(islands: String): IO[Site.Decoded] =
    decodedSite(s"card = (c.islands) { islands {\n$islands\n} }")

  private def siteJson(islands: String): IO[io.circe.Json] =
    evaluated(s"card = (c.islands) { islands {\n$islands\n} }")

  private def decodedSite(body: String): IO[Site.Decoded] =
    evaluated(body).flatMap(Site.decode(_))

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
    ) *> checkOnly("room", "starts with 'up_'")(
      """  ["up"] {
        |    card = (c.islands) {
        |      islands { ["room"] { card = (c.title("Room")) { id = "up_title" } } }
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

  test("a link goes to a page the site has, wherever it is written") {
    val pages =
      """  ["up"] { card = (c.islands) { default = "room"; islands { ["room"] = room } } }
        |  ["home"] { card = %s }""".stripMargin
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
    links.traverse_ { (where, card) =>
      def at(path: String) = pages.format(card(s"""c.view.navigate("$path")"""))
      List("up", "up/room", "home").traverse_(path =>
        decoded(at(path)).map(d =>
          assert(d.islands.forall(_._2.isRight), clue = (where, d.islands))
        )
      ) *> List("room", "up/attic", "up/room/bed", "/home", "").traverse_(
        path =>
          decoded(at(path)).map { d =>
            val failed = d.islands.collect { case (n, Left(e)) => n -> e }
            assertEquals(failed.map(_._1), List("home"), clue = (where, path))
            assert(
              failed.head._2.contains(s"links to no page: '$path'"),
              clue = failed
            )
            assert(
              failed.head._2.contains("the pages are home, up, up/room"),
              clue = failed
            )
          }
      )
    }
  }

  test("a page that goes breaks the links to it, in an island left as it was") {
    val linking =
      """  ["home"] { card = c.button("Up", c.view.navigate("up")) }"""
    for {
      both <- siteJson(s"""$linking
        |  ["up"] = room""".stripMargin)
      before <- Site.decode(both)
      live = before.islands.collect { case (n, Right(v)) => n -> v }.toMap
      _ = assertEquals(live.size, 3)
      alone <- siteJson(linking)
      after <- Site.decode(alone, live = live)
    } yield assert(
      after.islands.toMap.apply("home").left.exists(_.contains("'up'")),
      clue = after.islands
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
    ).flatMap(Site.decode(_).attempt)
      .map(r =>
        assert(
          r.left.exists(_.getMessage.contains("'loop' is inside itself")),
          clue = r
        )
      )
  }
}
