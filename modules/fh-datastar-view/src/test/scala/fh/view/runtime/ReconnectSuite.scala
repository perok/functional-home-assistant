package fh.view.runtime

import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.{FakePage, FixtureEntries, FixtureEntity, PklFixture}

/** What a tab switch costs: the stream drops and the page reconnects with its
  * cursor, within the linger. A frame lost in flight resumes over the holds of
  * the batch the page applied ([[Kept]]); one older than the cap repaints.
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
            live.doorbell.get.flatMap(d => ts.server.pull(live, s, d.covered))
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

  private def toldBatch(ts: TestServer, a: FakeBrowser): IO[Long] =
    ts.sessions
      .get(a.conn)
      .flatMap(IO.fromOption(_)(IllegalStateException("no session")))
      .flatMap(_.state)
      .map(_.told.batch)

  // The window is not driven here: a session lingers no longer than its
  // entries are kept, so one that outlives the window is reaped and a
  // reconnect finds none (`KeptSuite` holds the window).
  test("a batch pushed out of the kept cap repaints") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        echoed <- toldBatch(ts, a)
        _ <- (0 to Kept.Cap).toList.traverse_ { i =>
          ts.record(
            FixtureEntity("light.kitchen", if (i % 2 == 0) "on" else "off")
          ) *> lostInFlight(ts, a)
        }
        state <- ts.sessions
          .get(a.conn)
          .flatMap(IO.fromOption(_)(IllegalStateException("no session")))
          .flatMap(_.state)
        _ <- a.drop
        _ <- a.connect
        r <- a.check
      } yield {
        assert(
          state.told.batch > echoed + Kept.Cap,
          clue = (echoed, state.told)
        )
        assertEquals(state.kept.entries.size, Kept.Cap)
        assertEquals(state.kept.holdsOf(echoed), None)
        assert(repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // The backlog reaches the page ahead of the opening, on top of what was
  // lost, so no kept batch describes that DOM. Found by OracleSuite's taps
  // (Press, Drop, Back) on CI.
  test("a choice queued while down, after a lost tick, repaints") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        live <- ts.server.liveSlug(ts.slug)
        tab <- live.renderer.get.map(
          _.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get
        )
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- lostInFlight(ts, a)
        _ <- a.drop
        _ <- a.choose(tab, Some("1"))
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assert(r == hedgehog.Result.Success, r)
        assert(repainted(a), a.lastOpening)
      }
    }
  }

  test("a choice and a tick both lost in flight resume") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        live <- ts.server.liveSlug(ts.slug)
        tab <- live.renderer.get.map(
          _.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get
        )
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- a.choose(tab, Some("1"))
        _ <- ts.sessions.get(a.conn).flatMap(_.traverse_(_.takeBacklog.void))
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- lostInFlight(ts, a)
        _ <- a.drop
        _ <- a.connect *> a.deliver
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
