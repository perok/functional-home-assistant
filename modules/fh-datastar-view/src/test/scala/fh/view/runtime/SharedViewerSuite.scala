package fh.view.runtime

import fh.view.FHError
import fh.view.model.NodeId
import fh.view.testkit.FixtureEntity

import java.util.concurrent.atomic.AtomicInteger

/** What a decision that reads a variable is: a session's, made once by its
  * owner and held in its [[SessionDecisions]] ([[Viewer]]), dropped when either
  * log names what it reads ([[Decided.held]]) as the step drops the dashboard's
  * ([[Decided.advance]]); then viewers on different tabs of a real server.
  */
class SharedViewerSuite extends ServerHarness {

  private val gid = NodeId.derived("g")
  // The pick's decision's number.
  private val pick = 0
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
      .branch(pick, session, Set.empty) { in =>
        val _ = derived.incrementAndGet()
        Some(if (in.variable("mode") == "a") 0 else 1)
      }
      .shows

  private def ask(shared: Shared, v: Viewer, derived: AtomicInteger): Unit = {
    val _ = decide(shared, v, derived)
  }

  // The renderer the decisions were made under.
  private val stamp = new AnyRef

  private def fresh(env: VarEnv) =
    new Viewer(env, SessionDecisions.of(stamp, 0L, 1L), Reached(1L, 0L))

  /** The session's next step at `at`, as its owner takes it. */
  private def after(d: Decided, env: VarEnv, held: Viewer, at: Shared) =
    new Viewer(
      env,
      d.held(held.result, stamp, SourceLog.empty, at),
      Reached(at.version, 0L)
    )

  private val lightA = SourceKey.Entity("light.a")

  /** Its stale index: `light.a` dirties the pick at `gid`. */
  private def decided(marked: Boolean = true) = new Decided(
    if (marked)
      Shared
        .Marked(Shared.Numbers.of(0 until 64), Shared.Numbers.of(0 until 64))
    else Shared.Marked(Shared.Numbers.none, Shared.Numbers.none),
    KeyIndex.of(
      List(lightA -> Shared.Dirty(branches = Shared.Numbers.of(List(pick))))
    )
  )

  // At 2 a key the pick does not read is logged, at 3 one it does.
  private val log1 = SourceLog.empty
  private val log2 = log1.written(List(SourceKey.Entity("sensor.other")), 2L)
  private val log3 = log2.written(List(lightA), 3L)

  /** The slug's step from `prev` to `version`, as [[Renderer.step]] takes it.
    */
  private def step(
      d: Decided,
      prev: Shared,
      states: Map[String, EntityState],
      version: Long,
      log: SourceLog
  ) =
    d.advance(
      prev,
      Frame(Nil, StoreState(states, version, log), Nil),
      d.dirtiedBy(log.since(prev.version + 1))
    )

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
      decide(shared, after(d, a, mine, shared), derived),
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
    assert(
      d.branches.get(pick, shared.here) == null,
      "nothing in the dashboard's"
    )
  }

  test("a decision asked with no viewer raises, naming the missing viewer") {
    val shared = decided().at(StoreState(states0, 1L, log1))
    val e = intercept[FHError](
      shared.branch(pick, session, Set.empty)(_ => Some(0))
    )
    assert(e.getMessage.contains("no viewer"), clue = e.getMessage)
    intercept[FHError](shared.env)
  }

  test(
    "a session's kept decision is held until the store's log names what it reads"
  ) {
    val derived = AtomicInteger(0)
    val d = decided()
    val prev = d.at(StoreState(states0, 1L, log1))
    val onA = fresh(a)
    val onB = fresh(b)
    ask(prev, onA, derived)
    ask(prev, onB, derived)
    assertEquals(derived.get, 2)

    val kept = step(d, prev, states1, 2L, log2)
    ask(kept, after(d, a, onA, kept), derived)
    ask(kept, after(d, b, onB, kept), derived)
    assertEquals(derived.get, 2, "nothing it reads was logged, so both hold")

    val dirtied = step(d, kept, states2, 3L, log3)
    ask(dirtied, after(d, a, onA, dirtied), derived)
    ask(dirtied, after(d, b, onB, dirtied), derived)
    assertEquals(derived.get, 4, "each session makes its dirty one again")
  }

  test(
    "a snapshot carries what the one before held or made, less what its frame dirties, and never a newer one's"
  ) {
    val d = decided()
    // A first reader of the step's table, as sets and fetch-reading picks
    // still have one: the step's own picks keep theirs (PickGraph.derive).
    def plain(s: Shared, derived: AtomicInteger) =
      d.branches.get(pick, s.here) match
        case null =>
          val _ = derived.incrementAndGet()
          d.branches.once(pick, s.here)(
            Shared.Picked(Some(0), Reached(s.version, 0L))
          )
        case p: Shared.Picked => p
    val derived = AtomicInteger(0)
    val v1 = d.at(StoreState(states0, 1L, log1))
    val _ = plain(v1, derived)
    val v2 = step(d, v1, states1, 2L, log2)
    val _ = plain(v2, derived)
    assertEquals(derived.get, 1, "its frame dirties nothing it reads")
    val v3 = step(d, v2, states2, 3L, log3)
    val _ = plain(v3, derived)
    assertEquals(derived.get, 2, "its frame dirties it")

    val behind = AtomicInteger(0)
    val w1 = d.at(StoreState(states0, 1L, log1))
    val w2 = step(d, w1, states1, 2L, log2)
    val _ = plain(w2, behind)
    val _ = plain(w1, behind)
    assertEquals(behind.get, 2, "made at 2, so not 1's")
    val _ = plain(w1, behind)
    val _ = plain(w2, behind)
    assertEquals(behind.get, 2, "each keeps its own")
  }

  test("a decision no marked entity can dirty is kept for its version alone") {
    val derived = AtomicInteger(0)
    val d = decided(marked = false)
    val prev = d.at(StoreState(states0, 1L, log1))
    val mine = fresh(a)
    ask(prev, mine, derived)
    ask(prev, mine, derived)
    assertEquals(derived.get, 1)
    val next = step(d, prev, states1, 2L, log2)
    ask(next, after(d, a, mine, next), derived)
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
