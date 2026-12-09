package fh.view.runtime

import fh.view.FHError
import fh.view.model.NodeId
import fh.view.testkit.FixtureEntity

import java.util.concurrent.atomic.AtomicInteger

/** What a decision that reads a variable is, once per values: the memo under
  * [[Shared.branchAt]] and how it is kept ([[ByValues]], [[Decided]]), then
  * viewers on different tabs of a real server.
  */
class SharedViewerSuite extends ServerHarness {

  private val gid = NodeId.derived("g")

  private def mode(value: String): VarEnv = Map(gid -> Map("mode" -> value))

  private val a = mode("a")
  private val b = mode("b")

  private val states0 = Map("light.a" -> es("light.a", "on"))
  private val states1 = Map("light.a" -> es("light.a", "off"))
  private val states2 = Map("light.a" -> es("light.a", "unavailable"))

  /** A decision reading `mode`: case 0 at `a`, 1 elsewhere; `derived` counts
    * the derivations.
    */
  private def decide(shared: Shared, env: VarEnv, derived: AtomicInteger) =
    shared
      .viewing(env)
      .branchAt(gid, List("mode"), Set.empty) { in =>
        val _ = derived.incrementAndGet()
        Some(if (in.variable("mode") == "a") 0 else 1)
      }

  private def ask(shared: Shared, env: VarEnv, derived: AtomicInteger): Unit = {
    val _ = decide(shared, env, derived)
  }

  private val lightA = SourceKey.Entity("light.a")

  /** Its stale index: `light.a` dirties the pick at `gid`. */
  private def decided(marked: Boolean = true) = new Decided(
    Shared.Marked(_ => marked, _ => marked),
    KeyIndex.of(List(lightA -> Shared.Dirty(branches = Set(gid))))
  )

  // At 2 a key the pick does not read is logged, at 3 one it does.
  private val log1 = SourceLog.empty
  private val log2 = log1.written(List(SourceKey.Entity("sensor.other")), 2L)
  private val log3 = log2.written(List(lightA), 3L)

  private def frame(
      states: Map[String, EntityState],
      version: Long,
      log: SourceLog
  ) = Frame(Nil, StoreState(states, version, log), Nil)

  test("viewers on equal values share one decision, other values their own") {
    val derived = AtomicInteger(0)
    val shared = decided().at(StoreState(states0, 1L, log1))
    assertEquals(decide(shared, a, derived), Some(0))
    assertEquals(
      decide(shared, Map(gid -> Map("mode" -> "a")), derived),
      Some(0)
    )
    assertEquals(derived.get, 1)
    assertEquals(decide(shared, b, derived), Some(1))
    assertEquals(derived.get, 2)
    assertEquals(decide(shared, a, derived), Some(0))
    assertEquals(decide(shared, b, derived), Some(1))
    assertEquals(derived.get, 2)
  }

  test("a decision asked with no viewer raises, naming the missing viewer") {
    val shared = decided().at(StoreState(states0, 1L, log1))
    val e = intercept[FHError](
      shared.branchAt(gid, List("mode"), Set.empty)(_ => Some(0))
    )
    assert(e.getMessage.contains("no viewer"), clue = e.getMessage)
    intercept[FHError](shared.viewer)
  }

  test(
    "a kept decision is reused at every values; one its log dirtied is dropped at all"
  ) {
    val derived = AtomicInteger(0)
    val d = decided()
    val prev = d.at(StoreState(states0, 1L, log1))
    ask(prev, a, derived)
    ask(prev, b, derived)
    assertEquals(derived.get, 2)

    val kept = d.advance(
      frame(states1, 2L, log2),
      Shared.Dirty.none,
      Shared.Live.Unchanged
    )
    ask(kept, a, derived)
    ask(kept, b, derived)
    assertEquals(derived.get, 2, "nothing it reads was logged, so both hold")

    val dirtied = d.advance(
      frame(states2, 3L, log3),
      Shared.Dirty.none,
      Shared.Live.Unchanged
    )
    ask(dirtied, a, derived)
    ask(dirtied, b, derived)
    assertEquals(
      derived.get,
      4,
      "a dirty decision is made again at each values"
    )
  }

  test(
    "a reader behind a kept decision decides apart, and never replaces it"
  ) {
    def plain(s: Shared, derived: AtomicInteger) =
      s.branch(gid, Set.empty) { _ =>
        val _ = derived.incrementAndGet()
        Some(0)
      }
    for (byValues <- List(false, true)) {
      def fill(s: Shared, derived: AtomicInteger): Unit =
        if (byValues) ask(s, a, derived) else { val _ = plain(s, derived) }
      val clue = s"byValues=$byValues"

      val derived = AtomicInteger(0)
      val d = decided()
      val v3 = d.at(StoreState(states2, 3L, log3))
      val v1 = d.at(StoreState(states0, 1L, log1))
      fill(v3, derived)
      fill(v1, derived)
      assertEquals(derived.get, 2, s"made after it, so not v1's ($clue)")
      fill(v1, derived)
      assertEquals(derived.get, 3, s"v1's was not kept ($clue)")
      fill(v3, derived)
      assertEquals(derived.get, 3, s"v3's is still kept ($clue)")
    }
  }

  test("a decision no marked entity can dirty is kept for its version alone") {
    val derived = AtomicInteger(0)
    val d = decided(marked = false)
    val prev = d.at(StoreState(states0, 1L, log1))
    ask(prev, a, derived)
    ask(prev, a, derived)
    assertEquals(derived.get, 1)
    val next = d.advance(
      frame(states1, 2L, log2),
      Shared.Dirty.none,
      Shared.Live.Unchanged
    )
    ask(next, a, derived)
    assertEquals(derived.get, 2)
  }

  test(
    "values no live viewer holds are pruned on a step, and kept while unchanged"
  ) {
    val derived = AtomicInteger(0)
    val d = decided()
    val prev = d.at(StoreState(states0, 1L, log1))
    ask(prev, a, derived)
    ask(prev, b, derived)
    assertEquals(derived.get, 2)

    val unchanged = d.advance(
      frame(states1, 2L, log2),
      Shared.Dirty.none,
      Shared.Live.Unchanged
    )
    ask(unchanged, a, derived)
    ask(unchanged, b, derived)
    assertEquals(derived.get, 2, "an unchanged live set prunes nothing")

    val log = log2.written(List(SourceKey.Entity("sensor.other")), 3L)
    val pruned =
      d.advance(
        frame(states2, 3L, log),
        Shared.Dirty.none,
        Shared.Live.Now(List(a))
      )
    ask(pruned, a, derived)
    assertEquals(derived.get, 2, "the live values stay kept")
    ask(pruned, b, derived)
    assertEquals(derived.get, 3, "the values nobody holds were dropped")
  }

  private val abStates = Map(
    "sensor.shared" -> es("sensor.shared", "S0"),
    "sensor.a" -> es("sensor.a", "A0"),
    "sensor.b" -> es("sensor.b", "B0")
  )

  test(
    "two viewers on two tabs: a change in a tab's panel reaches only its viewer"
  ) {
    live(twoTabsDash, abStates) { ts =>
      for {
        onTab0 <- ts.viewer()
        onTab1 <- ts.viewer("?v.c_1.tab=1")
        _ <- ts.record(FixtureEntity("sensor.a", "A1"))
        a0 <- onTab0.pull
        a1 <- onTab1.pull
        _ <- ts.record(FixtureEntity("sensor.b", "B1"))
        b0 <- onTab0.pull
        b1 <- onTab1.pull
      } yield {
        assert(a0.exists(_.render.contains("A1")), clue = a0)
        assertEquals(a1, Nil)
        assertEquals(b0, Nil)
        assert(b1.exists(_.render.contains("B1")), clue = b1)
      }
    }
  }

  test("a viewer that revealed new values is watched under both") {
    live(twoTabsDash, abStates) { ts =>
      val tab = VarKey(NodeId.derived("c_1"), "tab")
      for {
        v <- ts.viewer()
        before <- v.session.watching
        _ <- v.session.reveal(Map(tab -> "1"))
        during <- v.session.watching
        all <- ts.sessions.watching(ts.slug)
      } yield {
        assertEquals(before, List(Map.empty[VarKey, String]))
        assertEquals(
          during.toSet,
          Set(Map.empty[VarKey, String], Map(tab -> "1"))
        )
        assertEquals(all.toSet, during.toSet)
      }
    }
  }
}
