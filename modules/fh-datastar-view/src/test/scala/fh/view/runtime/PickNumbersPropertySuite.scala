package fh.view.runtime

import fh.view.model.NodeId
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** Equal logs nothing, for picks under both owners: over random runs of state
  * and variable changes, a pick's case is what deciding afresh gives, and its
  * number moves exactly when its case differs from the one its owner held
  * before. The dashboard's: the step's chain ([[Renderer.step]]) keeps a pick
  * it worked out equal as the same record. A session's: its owner, reading only
  * at some steps, keeps the number of a case equal to the one it last made, and
  * takes its step's numbers otherwise.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class PickNumbersPropertySuite extends HedgehogSuite {

  private final case class Fixture(
      r: Renderer,
      base: Map[String, EntityState],
      ids: Vector[String],
      vars: Vector[VarKey]
  )

  private def fixture(e: FixtureEntries.Entry): Fixture = {
    val r =
      Renderer.create(PklFixture.buildDashboard(e.slug, e.source, e.dump))
    val base = e.entities.map(x => x.entityId -> x.toEntityState).toMap
    Fixture(
      r,
      base,
      base.keys.filter(r.watchedEntities).toVector.sorted,
      r.vars.defaults.keys.toVector.sortBy(_.toString)
    )
  }

  private lazy val shared = fixture(FixtureEntries.branches)
  private lazy val session = fixture(FixtureEntries.viewerDecisions)

  private enum Op {
    case State(entity: Int, to: String)
    case Choose(variable: Int, value: String)
    // Whether the session's owner reads its picks after the op.
    case Read
  }

  private def genOp(f: Fixture): Gen[Op] =
    Gen.frequency1(
      4 -> (for {
        i <- Gen.int(Range.linear(0, f.ids.size - 1))
        to <- Gen.element1("on", "off", "unavailable")
      } yield Op.State(i, to)),
      (if (f.vars.isEmpty) 0 else 2) -> (for {
        i <- Gen.int(Range.linear(0, math.max(0, f.vars.size - 1)))
        v <- Gen.element1("a", "b", "simple", "detail")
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
    // What the session's owner last made of each of its picks.
    var mine = Map.empty[NodeId, Shared.Picked]

    val stepPicks =
      r.picks.statePicks
        .filter(r.validated.ready.picks(_).by.reads.isEmpty)
        .toList
        .sorted
    val sessionPicks = r.picks.viewerPicks.toList.sorted

    def fresh(gid: NodeId, at: Shared): Option[Int] =
      r.picks.decide(
        gid,
        r.shared(StoreState(at.states, at.version, SourceLog.empty))
          .viewing(viewerOf(r.vars.env(s.values)))
      )

    def read(): Unit = {
      val v = r.viewer(s, snap)
      val at = snap.viewing(v)
      sessionPicks.foreach { gid =>
        val got = r.picks.picked(gid, at).nn
        checks += (got.shows ==== fresh(gid, snap)).log(s"$gid's case")
        mine.get(gid).foreach { was =>
          checks += (
            (got.since == was.since) ==== (got.shows == was.shows)
          ).log(s"$gid's number moves exactly when its case does")
        }
        if (!mine.get(gid).exists(_.shows == got.shows))
          checks += (got.since ==== v.at).log(s"$gid changed at its step")
        mine = mine.updated(gid, got)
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
        stepPicks.foreach { gid =>
          val was = r.picks.picked(gid, prev).nn
          val got = r.picks.picked(gid, snap).nn
          checks += (got.shows ==== fresh(gid, snap)).log(s"$gid's case")
          checks += (
            (got eq was) ==== (got.shows == was.shows)
          ).log(s"$gid kept exactly when equal")
          if (got.shows != was.shows)
            checks += (got.since ==== Reached(version, 0L))
              .log(s"$gid changed at its frame")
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
    "the step keeps a pick it works out equal, and moves its number otherwise",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for ops <- genOp(shared).list(Range.linear(1, 30)).forAll
    yield run(shared, ops)
  }

  property(
    "a session keeps the number of a pick its owner works out equal, and takes its step's otherwise",
    _.copy(testLimit = SuccessCount(200))
  ) {
    for ops <- genOp(session).list(Range.linear(1, 30)).forAll
    yield run(session, ops)
  }
}
