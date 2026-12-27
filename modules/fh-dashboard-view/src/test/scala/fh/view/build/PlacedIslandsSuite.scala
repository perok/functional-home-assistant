package fh.view.build

import cats.effect.IO
import fh.view.model.Dashboard
import fh.view.testkit.{DumpOnTimeout, PklFixture}

/** What a site refuses of an island for where it stands: each through the real
  * `site.pkl`, one island at fault leaving the rest.
  */
class PlacedIslandsSuite extends DumpOnTimeout {

  private def decoded(islands: String): IO[Site.Decoded] =
    IO.blocking(
      PklFixture
        .eval(
          "site",
          s"""amends "@fh-dashboard/site.pkl"
             |import "@fh-dashboard/components.pkl" as c
             |import "@fh-dashboard/entry.pkl"
             |import "@fh-dashboard/theme-beer.pkl" as beer
             |import "@fh-dashboard/query.pkl" as q
             |import "@fh-home/dump.pkl"
             |
             |local dusk = (beer.theme) { palette = "dusk" }
             |local room: entry = (entry) { card = c.title("Room") }
             |
             |islands {
             |$islands
             |}
             |""".stripMargin
        )
        .value
    ).flatMap(Site.decode(_))

  private def checkOnly(name: String, why: String)(islands: String): IO[Unit] =
    decoded(islands).map { d =>
      val failed = d.islands.collect { case (n, Left(e)) => n -> e }
      assertEquals(failed.map(_._1), List(name), clue = failed)
      assert(failed.head._2.contains(why), clue = failed)
    }

  test("an island is compiled once, in the theme of the one around it") {
    decoded(
      """  ["up"] {
        |    theme = dusk
        |    card = (c.islands) { islands { ["room"] = room } }
        |  }
        |  ["home"] { card = c.title("Home") }""".stripMargin
    ).map { d =>
      val built = d.islands.toMap
        .map((n, r) => n -> r.fold(e => fail(e), identity))
      assertEquals(built.keySet, Set("up", "home", "room"))
      assertEquals(built("room").worn, built("up").worn)
      assertNotEquals(built("room").worn, built("home").worn)
      // One around each theme that stands in the site's own hole.
      assertEquals(
        d.frames.map(_.dashboard.slug).toSet,
        Set(Dashboard.FrameSlug, built("up").dashboard.frameSlug)
      )
    }
  }

  test("a page wears one theme, the outermost island's") {
    checkOnly("room", "set it on 'up'")(
      """  ["up"] {
        |    card = (c.islands) { islands { ["room"] = (room) { theme = dusk } } }
        |  }""".stripMargin
    ) *> checkOnly("room", "different themes")(
      """  ["up"] { theme = dusk; card = (c.islands) { islands { ["room"] = room } } }
        |  ["down"] { card = (c.islands) { islands { ["room"] = room } } }""".stripMargin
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
            |islands { ["loop"] = loop }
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
