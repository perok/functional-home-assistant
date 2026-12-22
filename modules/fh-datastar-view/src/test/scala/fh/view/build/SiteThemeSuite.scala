package fh.view.build

import cats.effect.IO
import fh.view.model.Dashboard
import fh.view.runtime.TestServer
import fh.view.testkit.{PklFixture, PklWorkspace}
import io.circe.Json
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.syntax.literals.*

/** Where a dashboard's theme comes from: its own, else the site's, which the
  * wire carries once and compiling gives the rest. A dashboard pushed alone
  * wears the site the instance serves.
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
         |import "@fh-dashboard/theme.pkl" as th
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

  test(
    "a dashboard that sets no theme wears the site's; the wire holds it once"
  ) {
    val result = evalSite(
      s"""theme { palette = "dusk" }
         |dashboards {
         |  ["home"] { $oneCard }
         |  ["own"] { theme = new th.Theme { tokens { ["primary-color"] = "#123456" } }; $oneCard }
         |}""".stripMargin
    )
    val wire = result.value.hcursor
    val sitePrimary = wire.downField("theme").focus.flatMap(primary)
    assert(sitePrimary.isDefined, clue = wire.downField("theme").focus)
    assertEquals(
      wire
        .downField(Site.DashboardsKey)
        .downField("home")
        .downField("theme")
        .focus,
      None
    )
    Site.decode(result.value, result.imports).map { site =>
      val theme = site.dashboards.collect { case (slug, Right(v)) =>
        slug -> v.worn.tokens.get("primary-color")
      }.toMap
      assertEquals(theme.get("home"), Some(sitePrimary))
      assertEquals(theme.get("own"), Some(Some("#123456")))
    }
  }

  test("a reload that changes one dashboard keeps the site's compiled theme") {
    def site(title: String) = evalSite(
      s"""dashboards {
         |  ["edited"] { card = c.title("$title") }
         |  ["same"] { $oneCard }
         |  ["own"] { theme = new th.Theme { styles = ".x{}" }; $oneCard }
         |}""".stripMargin
    ).value
    def built(d: Site.Decoded) = d.dashboards.map { (slug, r) =>
      slug -> r.fold(e => fail(s"$slug: $e"), identity)
    }.toMap
    for {
      before <- Site.decode(site("a")).map(built)
      after <- Site.decode(site("b"), live = before).map(built)
    } yield {
      assert(after("same").ready eq before("same").ready)
      assert(!(after("edited").ready eq before("edited").ready))
      assert(after("edited").ready.theme eq before("same").ready.theme)
      assert(!(after("own").ready.theme eq after("same").ready.theme))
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
        } yield {
          assertEquals(pushed.status, Status.Ok)
          assertEquals(page.status, Status.Ok)
          assert(sitePrimary.isDefined)
          assert(sitePrimary.exists(html.contains), clue = html.take(3000))
        }
      }
  }

  test(
    "before the site has evaluated, only a dashboard with a theme installs"
  ) {
    def alone(theme: String) = PklFixture
      .eval(
        "alone",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |import "@fh-dashboard/theme.pkl" as th
           |access = c.access.public
           |$theme
           |$oneCard
           |""".stripMargin
      )
      .value
    TestServer.fromWorkspace("home", "card = nope", Nil).use { ts =>
      def push(body: Json) = ts.gatedApp
        .run(
          Request[IO](Method.POST, uri"/system/push/alone")
            .withEntity(body.noSpaces)
        )
        .flatMap(r =>
          r.body.through(fs2.text.utf8.decode).compile.string.map(r.status -> _)
        )
      for {
        refused <- push(alone(""))
        own <- push(alone("theme = new th.Theme {}"))
      } yield {
        assertEquals(refused._1, Status.BadRequest, clue = refused)
        assert(refused._2.contains("sets no theme"), clue = refused)
        assertEquals(own._1, Status.Ok, clue = own)
      }
    }
  }

  test("a site with no theme is refused") {
    Site.decode(Json.obj(Site.DashboardsKey -> Json.obj())).attempt.map {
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
