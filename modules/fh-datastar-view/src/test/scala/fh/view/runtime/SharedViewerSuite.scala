package fh.view.runtime

import fh.view.FHError
import fh.view.model.NodeId
import fh.view.testkit.FixtureEntity

import java.util.concurrent.atomic.AtomicInteger

/** What a decision that reads a variable is: a session's, made once by its
  * owner and held in its [[SessionDecisions]] ([[Viewer]]), checked against the
  * store's log when read as the dashboard's are ([[Decided]]); then viewers on
  * different tabs of a real server.
  */
class SharedViewerSuite extends ServerHarness {

  private val gid = NodeId.derived("g")
  private val session = Scope.Session(gid)

  private def mode(value: String): VarEnv = Map(gid -> Map("mode" -> value))

  private val a = mode("a")
  private val b = mode("b")

  private val states0 = Map("light.a" -> es("light.a", "on"))
  private val states1 = Map("light.a" -> es("light.a", "off"))
  private val states2 = Map("light.a" -> es("light.a", "unavailable"))

  /** A decision reading `mode`: case 0 at `a`, 1 elsewhere; `derived` counts
    * the derivations.
    */
  private def decide(shared: Shared, v: Viewer, derived: AtomicInteger) =
    shared
      .viewing(v)
      .branch(gid, session, Set.empty) { in =>
        val _ = derived.incrementAndGet()
        Some(if (in.variable("mode") == "a") 0 else 1)
      }

  private def ask(shared: Shared, v: Viewer, derived: AtomicInteger): Unit = {
    val _ = decide(shared, v, derived)
  }

  private def fresh(env: VarEnv) = new Viewer(env, SessionDecisions.none)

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

  test(
    "a session decides once, keeps it in what it holds, and shares it with no one"
  ) {
    val derived = AtomicInteger(0)
    val d = decided()
    val shared = d.at(StoreState(states0, 1L, log1))
    val mine = fresh(a)
    assertEquals(decide(shared, mine, derived), Some(0))
    assertEquals(decide(shared, mine, derived), Some(0))
    assertEquals(derived.get, 1)
    assertEquals(
      decide(shared, new Viewer(a, mine.result), derived),
      Some(0),
      "its next step holds it"
    )
    assertEquals(derived.get, 1)
    assertEquals(decide(shared, fresh(a), derived), Some(0))
    assertEquals(
      derived.get,
      2,
      "another session on equal values decides its own"
    )
    assertEquals(decide(shared, fresh(b), derived), Some(1))
    assertEquals(
      d.branches.get(gid, shared.here),
      None,
      "nothing in the dashboard's"
    )
  }

  test("a decision asked with no viewer raises, naming the missing viewer") {
    val shared = decided().at(StoreState(states0, 1L, log1))
    val e = intercept[FHError](
      shared.branch(gid, session, Set.empty)(_ => Some(0))
    )
    assert(e.getMessage.contains("no viewer"), clue = e.getMessage)
    intercept[FHError](shared.env)
  }

  test(
    "a session's kept decision is checked at read: reused until its log names what it reads"
  ) {
    val derived = AtomicInteger(0)
    val d = decided()
    val prev = d.at(StoreState(states0, 1L, log1))
    val onA = fresh(a)
    val onB = fresh(b)
    ask(prev, onA, derived)
    ask(prev, onB, derived)
    assertEquals(derived.get, 2)

    val kept = d.advance(frame(states1, 2L, log2), Shared.Dirty.none)
    ask(kept, new Viewer(a, onA.result), derived)
    ask(kept, new Viewer(b, onB.result), derived)
    assertEquals(derived.get, 2, "nothing it reads was logged, so both hold")

    val dirtied = d.advance(frame(states2, 3L, log3), Shared.Dirty.none)
    ask(dirtied, new Viewer(a, onA.result), derived)
    ask(dirtied, new Viewer(b, onB.result), derived)
    assertEquals(derived.get, 4, "each session makes its dirty one again")
  }

  test(
    "a reader behind a kept decision of the dashboard's decides apart, and never replaces it"
  ) {
    def plain(s: Shared, derived: AtomicInteger) =
      s.branch(gid, Scope.Shared, Set.empty) { _ =>
        val _ = derived.incrementAndGet()
        Some(0)
      }
    val derived = AtomicInteger(0)
    val d = decided()
    val v3 = d.at(StoreState(states2, 3L, log3))
    val v1 = d.at(StoreState(states0, 1L, log1))
    val _ = plain(v3, derived)
    val _ = plain(v1, derived)
    assertEquals(derived.get, 2, "made after it, so not v1's")
    val _ = plain(v1, derived)
    assertEquals(derived.get, 3, "v1's was not kept")
    val _ = plain(v3, derived)
    assertEquals(derived.get, 3, "v3's is still kept")
  }

  test("a decision no marked entity can dirty is kept for its version alone") {
    val derived = AtomicInteger(0)
    val d = decided(marked = false)
    val prev = d.at(StoreState(states0, 1L, log1))
    val mine = fresh(a)
    ask(prev, mine, derived)
    ask(prev, mine, derived)
    assertEquals(derived.get, 1)
    val next = d.advance(frame(states1, 2L, log2), Shared.Dirty.none)
    ask(next, new Viewer(a, mine.result), derived)
    assertEquals(derived.get, 2)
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
}
