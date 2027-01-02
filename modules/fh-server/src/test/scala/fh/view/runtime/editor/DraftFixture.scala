package fh.view.runtime.editor

import fh.view.runtime.SiteUpkeep
import cats.effect.{IO, Resource}
import fh.view.build.{Minifier, Site}
import fh.view.model.SitePaths
import fh.view.runtime.session.LiveSite
import fh.view.testkit.{HouseFixture, PklWorkspace, TestLog}
import fs2.concurrent.SignallingRef
import fs2.io.file.Path

/** A workspace of three pages and the site it is served as, with no server. */
private[editor] object DraftFixture {

  def island(title: String, more: String = ""): String =
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |import "helper.pkl"
       |card = c.column(new {
       |  c.title("$title")
       |  c.title(helper.word)
       |  $more
       |})
       |""".stripMargin

  def site(over: String): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |card = (c.frame) {
       |  header = c.title("$over")
       |  main = (c.islands) {
       |    default = "home"
       |    islands {
       |      ["home"] = import("home.pkl")
       |      ["away"] = import("away.pkl")
       |      ["here"] { card = c.title("written here") }
       |    }
       |  }
       |}
       |""".stripMargin

  final class Workspace(val dir: os.Path, val site: LiveSite) {

    val reload: IO[Unit] =
      SignallingRef[IO]
        .of(Set.empty[Path])
        .flatMap(
          SiteUpkeep.reloadSite(
            dir,
            site,
            _,
            log = TestLog.log,
            minifier = Minifier.none
          )
        )
  }

  val workspace: Resource[IO, Workspace] =
    for {
      dir <- Resource.make(
        IO.blocking(os.temp.dir(prefix = "fh-draft-suite"))
      )(dir => IO.blocking(os.remove.all(dir)))
      _ <- IO.blocking {
        val _ = PklWorkspace.bootstrap(
          dir,
          PklWorkspace.dumpOf(HouseFixture.all)
        )
        os.write.over(dir / Site.EntryFile, site("over it"))
        os.write(dir / "helper.pkl", "word = \"helped\"\n")
        os.write(dir / "home.pkl", island("at home"))
        os.write(dir / "away.pkl", island("far away"))
      }.toResource
      live <- LiveSite
        .of(Map.empty, Map.empty, SitePaths.flat(None), None)
        .toResource
      ws = Workspace(dir, live)
      _ <- ws.reload.toResource
    } yield ws
}
