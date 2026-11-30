package fh.view.runtime

import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.{FakePage, FixtureEntries, FixtureEntity, PklFixture}

/** What a tab switch costs: the stream drops and the page reconnects with its
  * cursor, within the linger. A frame lost in flight repaints the body, which
  * `docs/plan-after-regions-perf.md` ("The reconnect", B) sets out to change.
  */
class ReconnectSuite extends munit.CatsEffectSuite {

  private val js = ResourceSuiteLocalFixture("js", FakePage.runtime)

  override def munitFixtures = List(js)

  private def served(e: FixtureEntries.Entry) =
    TestServer
      .resource(
        PklFixture.buildDashboard(e.slug, e.source, e.dump),
        e.entities
      )
      .flatMap(ts => FakeBrowser.open(ts, js()).map(ts -> _))

  private def repainted(a: FakeBrowser): Boolean =
    a.lastOpening.exists(_.data.exists(_.startsWith("selector #root")))

  private def elements(a: FakeBrowser): Int =
    a.lastOpening.count(_.eventType.contains("datastar-patch-elements"))

  /** The server pulled and wrote to a stream the page no longer reads. */
  private def lostInFlight(ts: TestServer, a: FakeBrowser): IO[Unit] =
    ts.sessions
      .get(a.conn)
      .flatMap(_.traverse_ { s =>
        ts.server
          .liveSlug(ts.slug)
          .flatMap(live =>
            live.doorbell.get.flatMap(ts.server.pull(live, s, _))
          ) *> s.takeBacklog.void
      })

  test("nothing moved while down: the opening is its signals alone") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- a.drop
        _ <- a.connect
        r <- a.check
      } yield {
        assertEquals(elements(a), 0, a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  test("a tick while down resumes: only what it moved") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- a.drop
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- a.connect
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // `holds` is what was sent; the batch the client applied is kept, so the
  // opening resumes over it instead of repainting the body.
  test("a tick lost in flight resumes") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- lostInFlight(ts, a)
        _ <- a.drop
        _ <- a.connect
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // Without its batch number in the commit, the reconnect resumed over a DOM
  // that never got the panel, and nothing later corrected it.
  test("a choice lost in flight is resent") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        live <- ts.server.liveSlug(ts.slug)
        tab <- live.renderer.get.map(
          _.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get
        )
        _ <- a.choose(tab, Some("1"))
        _ <- ts.sessions.get(a.conn).flatMap(_.traverse_(_.takeBacklog.void))
        _ <- a.drop
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield assert(r == hedgehog.Result.Success, r)
    }
  }
}
