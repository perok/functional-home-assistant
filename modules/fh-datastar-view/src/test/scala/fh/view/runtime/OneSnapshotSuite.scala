package fh.view.runtime

import fh.view.testkit.FixtureEntity

import java.lang.ref.WeakReference

/** One snapshot a pull: a session reads the snapshot its slug's step published
  * ([[Server.LiveSlug.published]]), never a newer store state, and a snapshot
  * holds nothing of the one before it, so an old one is collectable once
  * nothing reads it.
  */
class OneSnapshotSuite extends ServerHarness {

  test("a pull reads the step's snapshot, never the store's newest") {
    live(liveLeafDash, Map("sensor.a" -> es("sensor.a", "A0"))) { ts =>
      for {
        v <- ts.viewer()
        live <- ts.server.liveSlug(ts.slug)
        _ <- ts.record(FixtureEntity("sensor.a", "A1"))
        first <- live.published.get
        _ <- ts.record(FixtureEntity("sensor.a", "A2"))
        // As if the step had not published A2's yet.
        _ <- live.published.set(first)
        behind <- v.pull
        at <- v.session.state.map(_.position)
        _ <- ts.record(FixtureEntity("sensor.a", "A3"))
        caught <- v.pull
        newest <- ts.store.version
        now <- v.session.state.map(_.position)
      } yield {
        assert(behind.exists(_.render.contains("A1")), clue = behind)
        assert(!behind.exists(_.render.contains("A2")), clue = behind)
        assertEquals(Some(at), first.map(_.version))
        assert(caught.exists(_.render.contains("A3")), clue = caught)
        assertEquals(now, newest)
      }
    }
  }

  // Made in a method of its own, so no local of the caller holds the first.
  private def chain(d: Decided): (WeakReference[Decided.Version], Shared) = {
    val first = d.at(StoreState(Map.empty, 1L, SourceLog.empty))
    val _ =
      first.branch(0, Scope.Shared, Set.empty)(_ => Some(0))
    val next = d.advance(
      first,
      Frame(Nil, StoreState(Map.empty, 2L, SourceLog.empty), Nil),
      Shared.Dirty.none
    )
    (WeakReference(first.here), next)
  }

  test("a snapshot holds nothing of the one before it") {
    val d = new Decided(
      Shared.Marked(
        Shared.Numbers.of(0 until 64),
        Shared.Numbers.of(0 until 64)
      )
    )
    val (first, next) = chain(d)
    val collected = (1 to 50).exists { _ =>
      System.gc()
      first.get == null
    }
    assert(collected, "the first snapshot is still reachable")
    assertEquals(
      next.branch(0, Scope.Shared, Set.empty)(_ =>
        fail("carried, so not made again")
      ),
      Some(0)
    )
  }
}
