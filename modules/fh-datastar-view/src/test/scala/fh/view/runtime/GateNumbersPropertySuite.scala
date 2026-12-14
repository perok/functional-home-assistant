package fh.view.runtime

import fh.view.model.{Fetching, NodeId, Ready}
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** Equal logs nothing, for `valueWhile`s under both owners, as
  * [[PickNumbersPropertySuite]] has it for picks: over random runs of state and
  * variable changes, a gate's value is what deciding afresh gives, and its
  * number moves exactly when its value differs from the one its owner held
  * before.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class GateNumbersPropertySuite extends HedgehogSuite {

  private final case class Fixture(
      r: Renderer,
      base: Map[String, EntityState],
      ids: Vector[String],
      vars: Vector[VarKey],
      // Each gate reading no fetch, at a node it gates.
      gates: List[(Fetching.Gate, NodeId)]
  )

  private def fixture(e: FixtureEntries.Entry): Fixture = {
    val r =
      Renderer.create(PklFixture.buildDashboard(e.slug, e.source, e.dump))
    val base = e.entities.map(x => x.entityId -> x.toEntityState).toMap
    val gates = Ready
      .components(r.validated.ready.card)
      .flatMap(c => c.slots.values.flatMap(_.gate).map(_ -> c.id))
      .filter(_._1.reads.isEmpty)
      .toList
      .distinctBy((g, at) =>
        if (g.variables.isEmpty) (g.number, null) else (g.number, at)
      )
    Fixture(
      r,
      base,
      base.keys.filter(r.watchedEntities).toVector.sorted,
      r.vars.defaults.keys.toVector.sortBy(_.toString),
      gates
    )
  }

  private lazy val shared = fixture(FixtureEntries.progress)
  private lazy val session = fixture(FixtureEntries.viewerDecisions)

  private enum Op {
    case State(entity: Int, to: String)
    case Choose(variable: Int, value: String)
    // Whether the session's owner reads its gates after the op.
    case Read
  }

  private def genOp(f: Fixture): Gen[Op] =
    Gen.frequency1(
      4 -> (for {
        i <- Gen.int(Range.linear(0, f.ids.size - 1))
        to <- Gen.element1("0", "5", "12", "on", "off", "running")
      } yield Op.State(i, to)),
      (if (f.vars.isEmpty) 0 else 2) -> (for {
        i <- Gen.int(Range.linear(0, math.max(0, f.vars.size - 1)))
        v <- Gen.element1("a", "b")
      } yield Op.Choose(i, v)),
      2 -> Gen.constant(Op.Read)
    )

  private def run(f: Fixture, ops: List[Op]): Result = {
    val r = f.r
    val checks = List.newBuilder[Result]
    var states = f.base
    var log = SourceLog.empty
    var version = 1L
    var snap = r.shared(StoreState(states, version, log))
    var s = SessionState.initial
    // What the session's owner last made of each of its gates.
    var mine = Map.empty[(Int, NodeId), Shared.Gated]

    val stepGates = f.gates.filter(_._1.variables.isEmpty)
    val sessionGates = f.gates.filter(_._1.variables.nonEmpty)
    checks += Result
      .assert(if (f eq shared) stepGates.nonEmpty else sessionGates.nonEmpty)
      .log("the fixture has a gate of the owner it checks")

    def fresh(g: Fetching.Gate, at: NodeId, now: Shared): Boolean =
      r.gated(
        g,
        at,
        r.shared(StoreState(now.states, now.version, SourceLog.empty))
          .viewing(viewerOf(r.vars.env(s.values)))
      ).holds

    def read(): Unit = {
      val v = r.viewer(s, snap)
      val at = snap.viewing(v)
      sessionGates.foreach { (g, node) =>
        val k = (g.number, node)
        val got = r.gated(g, node, at)
        checks += (got.holds ==== fresh(g, node, snap)).log(s"$k's value")
        mine.get(k).foreach { was =>
          checks += (
            (got.since == was.since) ==== (got.holds == was.holds)
          ).log(s"$k's number moves exactly when its value does")
        }
        if (!mine.get(k).exists(_.holds == got.holds))
          checks += (got.since ==== v.at).log(s"$k changed at its step")
        mine = mine.updated(k, got)
      }
      s = s.copy(decisions = v.result)
    }

    ops.foreach {
      case Op.State(i, to) =>
        val id = f.ids(i)
        val now = states(id).copy(state = to)
        val keys = StateStore.moved(r.watched, states.get(id), now, None)
        states = states.updated(id, now)
        version += 1
        log = log.written(keys, version)
        val prev = snap
        snap =
          r.step(prev, Frame(Nil, StoreState(states, version, log), keys)).next
        stepGates.foreach { (g, node) =>
          val was = r.gated(g, node, prev)
          val got = r.gated(g, node, snap)
          checks += (got.holds ==== fresh(g, node, snap))
            .log(s"${g.number}'s value")
          checks += (
            (got eq was) ==== (got.holds == was.holds)
          ).log(s"${g.number} kept exactly when equal")
          if (got.holds != was.holds)
            checks += (got.since ==== Reached(version, 0L))
              .log(s"${g.number} changed at its frame")
        }
      case Op.Choose(i, value) =>
        val k = f.vars(i)
        s = s
          .copy(vars = s.vars.updated(k, value))
          .ownEvent(List(SourceKey.Var(k)))
      case Op.Read => read()
    }
    Result.all(checks.result())
  }

  property(
    "the step keeps a gate it works out equal, and moves its number otherwise",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for ops <- genOp(shared).list(Range.linear(1, 30)).forAll
    yield run(shared, ops)
  }

  property(
    "a session keeps the number of a gate its owner works out equal, and takes its step's otherwise",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for ops <- genOp(session).list(Range.linear(1, 30)).forAll
    yield run(session, ops)
  }
}
