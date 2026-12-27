package fh.view.runtime

import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.{Reached, RendererState}
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.{FakePage, FixtureEntries, FixtureEntity, PklFixture}

/** What a tab switch costs: the stream drops and the page reconnects with its
  * cursor, within the linger. What was lost in flight, or never sent because no
  * stream was attached, is sent after the send the page echoes (ADR 0011); none
  * of it repaints.
  */
class ReconnectSuite extends DumpOnTimeout {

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
  private def lostInFlight(a: FakeBrowser): IO[Unit] =
    a.breakNext(0) *> a.deliver

  /** A pull into the stream, not yet delivered. */
  private def pulled(ts: TestServer, a: FakeBrowser): IO[Unit] =
    ts.sessions
      .get(a.conn)
      .flatMap(_.traverse_ { s =>
        ts.server
          .liveSlug(ts.slug)
          .flatMap(live => ts.server.pull(live, s))
      })

  private def tabOf(ts: TestServer): IO[VarKey] =
    ts.server
      .liveSlug(ts.slug)
      .flatMap(_.renderer.get)
      .map(_.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get)

  private def sent(ts: TestServer, a: FakeBrowser): IO[Reached] =
    ts.sessions
      .get(a.conn)
      .flatMap(IO.fromOption(_)(IllegalStateException("no session")))
      .flatMap(_.state)
      .map(_.innermost.sent)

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

  // The log names what changed since the number the page reached, so the opening sends that again instead of repainting.
  test("a tick lost in flight resumes") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- lostInFlight(a)
        _ <- a.connect
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // Nothing is kept per batch, so how many sends the page missed does not
  // matter: any one this session sent resumes.
  test("many batches lost in flight still resume") {
    served(FixtureEntries.sets).use { (ts, a) =>
      for {
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        echoed <- sent(ts, a)
        // Each pulled into the stream, none reaching the page: the cursor it
        // echoes is `echoed`.
        _ <- (0 to 40).toList.traverse_ { i =>
          ts.record(
            FixtureEntity("light.kitchen", if (i % 2 == 0) "on" else "off")
          ) *> pulled(ts, a)
        }
        _ <- lostInFlight(a)
        last <- sent(ts, a)
        _ <- a.connect
        r <- a.check
      } yield {
        assert(last.store > echoed.store + 40, clue = (echoed, last))
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // A choice made with no stream is sent nowhere, and its batch's number never
  // reaches the page, so the opening owes it.
  test("a choice while down, after a lost tick, resumes") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- lostInFlight(a)
        _ <- a.choose(tab, Some("1"))
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assert(r == hedgehog.Result.Success, r)
        assert(!repainted(a), a.lastOpening)
      }
    }
  }

  test("a choice and a tick both lost in flight resume") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.deliver
        _ <- a.breakNext(0)
        _ <- a.choose(tab, Some("1"))
        _ <- ts.record(FixtureEntity("light.kitchen", "on"))
        _ <- a.deliver
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // Without its send number in the commit, the reconnect resumed over a DOM
  // that never got the panel, and nothing later corrected it.
  test("a choice lost in flight is resent") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- a.breakNext(0)
        _ <- a.choose(tab, Some("1"))
        _ <- a.deliver
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  test("a choice that arrived is not sent again") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- a.choose(tab, Some("1"))
        _ <- a.deliver
        _ <- a.drop
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assertEquals(elements(a), 0, a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // An edit changes no HA state: without a number of its own, the page would
  // echo the newest one as if the repaint had arrived.
  test("a repaint lost in flight repaints") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        live <- ts.server.liveSlug(ts.slug)
        now <- live.renderer.get.map(_.rendererOf.get)
        _ <- live.install(
          RendererState.Ready(Renderer(now.validated))
        )
        _ <- lostInFlight(a)
        _ <- a.connect
        r <- a.check
      } yield {
        assert(repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  test("a choice sends the HA changes already waiting") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- a.deliver
        session <- ts.sessions.get(a.conn).map(_.get)
        _ <- ts.record(FixtureEntity("light.kitchen", "off"))
        _ <- a.choose(tab, Some("1"))
        position <- session.state.map(_.innermost.position)
        waiting <- ts.store.current.map(_.log.since(position + 1).toList)
        _ <- a.deliver
        r <- a.check
      } yield {
        assertEquals(waiting, Nil)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }

  // Part of a batch applied: its trailing number did not, so all of it is
  // owed again.
  test("a batch cut after its first frame resumes") {
    served(FixtureEntries.branches).use { (ts, a) =>
      for {
        tab <- tabOf(ts)
        _ <- a.breakNext(1)
        _ <- a.choose(tab, Some("1"))
        _ <- a.deliver
        _ <- a.connect *> a.deliver
        r <- a.check
      } yield {
        assert(!repainted(a), a.lastOpening)
        assert(r == hedgehog.Result.Success, r)
      }
    }
  }
}
