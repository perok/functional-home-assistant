package fh.view.build

import cats.effect.IO
import fh.view.model.Dashboard
import fh.view.runtime.{ShippedProviders, TestServer}
import fh.view.testkit.{PklFixture, PklWorkspace, TestLog}
import io.circe.Json
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.syntax.literals.*

/** Every island wears the site's theme, which the wire carries once. One pushed
  * alone wears that of the site the instance serves.
  */
class SiteThemeSuite extends munit.CatsEffectSuite {

  private val oneCard = """card = c.title("hi")"""

  private def evalSite(siteBody: String) = {
    val tmp = os.temp.dir()
    val _ = PklWorkspace.bootstrap(tmp)
    os.write.over(
      tmp / Site.EntryFile,
      s"""amends "@fh-dashboard/site.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |
         |$siteBody
         |""".stripMargin
    )
    SourceEval
      .eval(tmp, Site.EntryFile)
      .fold(e => fail(s"site eval failed: $e"), identity)
  }

  private def primary(t: Json): Option[String] =
    t.hcursor.downField("tokens").get[String]("primary-color").toOption

  test("every island wears the site's theme; the wire holds it once") {
    val result = evalSite(
      s"""theme { palette = "dusk" }
         |card = (c.islands) { islands { ["home"] { $oneCard } } }""".stripMargin
    )
    val islands = result.value.hcursor.downField(Site.IslandsKey)
    def themeOf(slug: String) = islands.downField(slug).downField("theme").focus
    val sitePrimary = themeOf(Dashboard.RootSlug).flatMap(primary)
    assert(sitePrimary.isDefined, clue = themeOf(Dashboard.RootSlug))
    assertEquals(themeOf("home"), None)
    Site
      .decode(
        result.value,
        result.imports,
        providers = ShippedProviders.all,
        log = TestLog.log,
        minifier = Minifier.none
      )
      .map { site =>
        assertEquals(
          site.islands.collect { case (slug, Right(v)) =>
            slug -> v.worn.tokens.get("primary-color")
          }.toMap,
          Map(Dashboard.RootSlug -> sitePrimary, "home" -> sitePrimary)
        )
      }
  }

  test("a reload that changes one dashboard keeps the site's compiled theme") {
    def site(title: String) = evalSite(
      s"""card = (c.islands) {
         |  islands {
         |    ["edited"] { card = c.title("$title") }
         |    ["same"] { $oneCard }
         |  }
         |}""".stripMargin
    ).value
    def built(d: Site.Decoded) = d.islands.map { (slug, r) =>
      slug -> r.fold(e => fail(s"$slug: $e"), identity)
    }.toMap
    for {
      before <- Site
        .decode(
          site("a"),
          providers = ShippedProviders.all,
          log = TestLog.log,
          minifier = Minifier.none
        )
        .map(built)
      after <- Site
        .decode(
          site("b"),
          providers = ShippedProviders.all,
          live = before,
          log = TestLog.log,
          minifier = Minifier.none
        )
        .map(built)
    } yield {
      assert(after("same").ready eq before("same").ready)
      assert(!(after("edited").ready eq before("edited").ready))
      assert(after("edited").ready.theme eq before("same").ready.theme)
    }
  }

  test("a dashboard pushed alone wears the theme of the site it joins") {
    val sitePrimary = PklFixture.defaultSiteTheme.tokens.get("primary-color")
    val alone = PklFixture
      .eval(
        "alone",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |access = c.access.public
           |$oneCard
           |""".stripMargin
      )
      .value
    assertEquals(alone.hcursor.downField("theme").focus, None)
    TestServer
      .fromWorkspace(
        "home",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |access = c.access.public
           |$oneCard
           |""".stripMargin,
        Nil
      )
      .use { ts =>
        for {
          pushed <- ts.gatedApp.run(
            Request[IO](Method.POST, uri"/system/push/alone")
              .withEntity(alone.noSpaces)
          )
          page <- ts.gatedApp.run(
            Request[IO](Method.GET, uri"/d/alone")
          )
          html <- page.body.through(fs2.text.utf8.decode).compile.string
          url = "assets/site-[0-9a-f]+[.]css".r
            .findFirstIn(html)
            .getOrElse(fail("no stylesheet", clues(html.take(3000))))
          css <- ts.gatedApp
            .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/$url")))
            .flatMap(_.as[String])
        } yield {
          assertEquals(pushed.status, Status.Ok)
          assertEquals(page.status, Status.Ok)
          assert(sitePrimary.isDefined)
          assert(sitePrimary.exists(css.contains), clue = css.take(3000))
        }
      }
  }

  test("before the site has evaluated, no dashboard installs") {
    val alone = PklFixture
      .eval(
        "alone",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |access = c.access.public
           |$oneCard
           |""".stripMargin
      )
      .value
    TestServer.fromWorkspace("home", "card = nope", Nil).use { ts =>
      for {
        r <- ts.gatedApp.run(
          Request[IO](Method.POST, uri"/system/push/alone")
            .withEntity(alone.noSpaces)
        )
        why <- r.body.through(fs2.text.utf8.decode).compile.string
      } yield {
        assertEquals(r.status, Status.BadRequest, clue = why)
        assert(why.contains("the site's theme is not known"), clue = why)
      }
    }
  }

  test("a site with no theme is refused") {
    val site = Json.obj(
      Site.IslandsKey -> Json.obj(Dashboard.RootSlug -> Json.obj()),
      "inside" -> Json.obj()
    )
    Site
      .decode(
        site,
        providers = ShippedProviders.all,
        log = TestLog.log,
        minifier = Minifier.none
      )
      .attempt
      .map {
        case Left(e) => assert(e.getMessage.contains("sets no theme"), clue = e)
        case ok      => fail(s"expected a refusal, got $ok")
      }
  }

  // The fixture's decode applies the same rule; a dashboard that drifted from
  // it would test a theme production never serves.
  test("a fixture dashboard wears the default site's theme") {
    val d: Dashboard = PklFixture.buildDashboard(
      "fixture",
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |$oneCard
         |""".stripMargin
    )
    assertEquals(
      d.theme.flatMap(_.tokens.get("primary-color")),
      PklFixture.defaultSiteTheme.tokens.get("primary-color")
    )
  }
}
