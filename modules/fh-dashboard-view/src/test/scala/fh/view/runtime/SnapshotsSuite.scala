package fh.view.runtime

import cats.effect.IO
import fh.view.model.{Dashboard, LayoutNode, SitePaths}
import fh.view.runtime.homeassistant.StateStore
import fh.view.runtime.session.{LiveSite, Sessions, Snapshots}
import fh.view.testkit.{DumpOnTimeout, TestCard}
import org.typelevel.log4cats.noop.NoOpLogger

import scala.concurrent.duration.*

/** What a page being opened waits for, with no step running to publish it. */
class SnapshotsSuite extends DumpOnTimeout {

  test("a page being opened does not wait on an island that is gone") {
    val card = Dashboard(
      cards = Map("card" -> TestCard("<div>gone</div>")),
      card = LayoutNode.Component(card = "card")
    )
    for {
      site <- LiveSite.of(Map.empty, Map.empty, SitePaths.flat(None), None)
      none <- site.taken
      _ <- site.take(
        none.copy(islands = Map("gone" -> Right(TestRenderer(card).validated)))
      )
      live <- site.liveFor("gone").map(_.get)
      renderer <- site.rendererFor("gone").map(_.get)
      store <- StateStore.empty
      sessions <- Sessions.create
      snapshots = Snapshots(store, site, sessions, None, "", NoOpLogger[IO])
      opening <- snapshots.snapshot(live, renderer).start
      waits <- opening.joinWithNever.timeout(100.millis).attempt
      _ = assert(waits.isLeft, clue = "its step has published nothing")
      _ <- site.take(none)
      _ <- opening.joinWithNever.timeout(10.seconds)
    } yield ()
  }
}
