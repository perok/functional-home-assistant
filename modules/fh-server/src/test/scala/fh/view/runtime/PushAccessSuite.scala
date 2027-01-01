package fh.view.runtime

import cats.effect.IO
import fh.view.build.{Minifier, Site}
import fh.view.model.Access
import fh.view.testkit.{DumpOnTimeout, PklFixture, PklWorkspace, TestLog}
import fs2.concurrent.SignallingRef
import org.http4s.{Method, Request, Status, Uri}

/** `SiteAccessSuite`'s rule, for a dashboard no site decode sees. An admin-only
  * site served one to every login.
  */
class PushAccessSuite extends DumpOnTimeout {

  private def site(settings: String): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |$settings
       |card = (c.islands) { islands { ["home"] { card = c.title("hi") } } }
       |""".stripMargin

  private def workspace(settings: String): os.Path = {
    val ws = os.temp.dir()
    val _ = PklWorkspace.bootstrap(ws)
    os.write.over(ws / Site.EntryFile, site(settings))
    ws
  }

  private def push(ts: TestServer, slug: String, access: String): IO[Access] = {
    val alone = PklFixture
      .eval(
        "alone",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |$access
           |card = c.title("hi")
           |""".stripMargin
      )
      .value
    ts.gatedApp
      .run(
        Request[IO](Method.POST, Uri.unsafeFromString(s"/system/push/$slug"))
          .withEntity(alone.noSpaces)
      )
      .flatMap(r => IO(assertEquals(r.status, Status.Ok))) *>
      ts.site.serving.map(_(slug).access)
  }

  test("a dashboard pushed alone takes the rule of the site it joins") {
    TestServer.ofWorkspace(workspace("access = c.access.admin")).use {
      (ts, _) =>
        for {
          inherits <- push(ts, "inherits", "")
          own <- push(ts, "own", "access = c.access.public")
        } yield {
          assertEquals(inherits, Access.Admin)
          assertEquals(own, Access.Public)
        }
    }
  }

  test("a pushed dashboard follows the site's settings when they change") {
    val ws = workspace("access = c.access.public")
    TestServer.ofWorkspace(ws).use { (ts, _) =>
      for {
        imports <- SignallingRef[IO].of(Set.empty[fs2.io.file.Path])
        reload = SiteUpkeep.reloadSite(
          ws,
          ts.site,
          imports,
          log = TestLog.log,
          minifier = Minifier.none
        ) *> ts.site.serving
        _ <- push(ts, "inherits", "")
        _ <- push(ts, "own", "access = c.access.public")
        before <- ts.site.serving
        same <- reload
        _ <- IO.blocking(
          os.write.over(
            ws / Site.EntryFile,
            site("access = c.access.admin\ntheme { palette = \"dusk\" }")
          )
        )
        after <- reload
      } yield {
        assertEquals(before("inherits").access, Access.Public)
        assert(same("inherits") eq before("inherits"), "nothing moved")
        assertEquals(after("inherits").access, Access.Admin)
        assertEquals(after("own").access, Access.Public)
        assert(before("own").worn != after("own").worn, "the site's new theme")
        assertEquals(after("inherits").worn, after("home").worn)
        assertEquals(after("own").worn, after("home").worn)
      }
    }
  }
}
