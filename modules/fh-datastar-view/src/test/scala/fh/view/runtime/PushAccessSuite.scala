package fh.view.runtime

import cats.effect.IO
import fh.view.build.Site
import fh.view.model.Access
import fh.view.testkit.{DumpOnTimeout, PklFixture, PklWorkspace}
import org.http4s.{Method, Request, Status, Uri}

/** `SiteAccessSuite`'s rule, for a dashboard no site decode sees. An admin-only
  * site served one to every login.
  */
class PushAccessSuite extends DumpOnTimeout {

  test("a dashboard pushed alone takes the rule of the site it joins") {
    val ws = os.temp.dir()
    val _ = PklWorkspace.bootstrap(ws)
    os.write.over(
      ws / Site.EntryFile,
      s"""amends "@fh-dashboard/site.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |access = c.access.admin
         |dashboards { ["home"] { card = c.title("hi") } }
         |""".stripMargin
    )
    def alone(access: String) = PklFixture
      .eval(
        "alone",
        s"""amends "@fh-dashboard/entry.pkl"
           |import "@fh-dashboard/components.pkl" as c
           |$access
           |card = c.title("hi")
           |""".stripMargin
      )
      .value
    TestServer.ofWorkspace(ws).use { (ts, _) =>
      def pushed(slug: String, access: String) =
        ts.gatedApp
          .run(
            Request[IO](
              Method.POST,
              Uri.unsafeFromString(s"/system/push/$slug")
            )
              .withEntity(alone(access).noSpaces)
          )
          .flatMap(r => IO(assertEquals(r.status, Status.Ok))) *>
          ts.site.serving.map(_(slug).access)
      for {
        inherits <- pushed("inherits", "")
        own <- pushed("own", "access = c.access.public")
      } yield {
        assertEquals(inherits, Access.Admin)
        assertEquals(own, Access.Public)
      }
    }
  }
}
