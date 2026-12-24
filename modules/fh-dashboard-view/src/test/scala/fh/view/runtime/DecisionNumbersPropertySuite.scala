package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, VarKey}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateStore,
  StoreState
}
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.SessionState
import fh.view.model.Ready
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** Equal logs nothing, for picks and `valueWhile`s under both owners: over
  * random runs of state and variable changes, a decision is what deciding
  * afresh gives, and its key is logged exactly when it differs from the one its
  * owner held before. The dashboard's: the step's chain ([[Renderer.step]])
  * keeps one it worked out equal as the same record, and logs the rest in the
  * snapshot's derived log at the frame's number. A session's: its owner,
  * reading only at some steps, logs one unequal to the one it last made
  * ([[Viewer.logged]]).
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class DecisionNumbersPropertySuite extends HedgehogSuite {

  /** One decision where it is read; a key names it at every node reading it. */
  private final case class Decision(
      name: String,
      key: SourceKey,
      sessions: Boolean,
      at: Shared => AnyRef
  )

  private final case class Fixture(
      r: Renderer,
      base: Map[String, EntityState],
      ids: Vector[String],
      vars: Vector[VarKey],
      decisions: List[Decision],
      states: List[String],
      choices: List[String]
  )

  private def fixture(
      e: FixtureEntries.Entry,
      states: List[String],
      choices: List[String]
  )(decisions: Renderer => List[Decision]): Fixture = {
    val r =
      TestRenderer(PklFixture.buildDashboard(e.slug, e.source, e.dump))
    val base = e.entities.map(x => x.entityId -> x.toEntityState).toMap
    Fixture(
      r,
      base,
      base.keys.filter(r.watchedEntities).toVector.sorted,
      r.vars.defaults.keys.toVector.sortBy(_.toString),
      decisions(r),
      states,
      choices
    )
  }

  private def picks(r: Renderer): List[Decision] = {
    def of(gid: fh.view.model.NodeId, sessions: Boolean) = Decision(
      s"pick $gid",
      SourceKey.Pick(r.picks.numberOf(gid)),
      sessions,
      r.picks.picked(gid, _).nn
    )
    r.picks.statePicks.toList.sorted.map(of(_, false)) ++
      r.picks.viewerPicks.toList.sorted.map(of(_, true))
  }

  // Those reading no fetch, one of the dashboard's at one node it gates.
  private def gates(r: Renderer): List[Decision] =
    Ready
      .components(r.validated.ready.card)
      .flatMap(c => c.slots.values.flatMap(_.gate).map(_ -> c.id))
      .filter(_._1.reads.isEmpty)
      .toList
      .distinctBy((g, at) => (g.number, Option.when(g.variables.nonEmpty)(at)))
      .map((g, at) =>
        Decision(
          s"gate ${g.number} at $at",
          SourceKey.Gate(g.number),
          g.variables.nonEmpty,
          r.gated(g, at, _)
        )
      )

  private val pickStates = List("on", "off", "unavailable")
  private val pickChoices = List("a", "b", "simple", "detail")
  private val gateStates = List("0", "5", "12", "on", "off", "running")

  private lazy val sharedPicks =
    fixture(FixtureEntries.branches, pickStates, pickChoices)(picks)
  private lazy val sessionPicks =
    fixture(FixtureEntries.viewerDecisions, pickStates, pickChoices)(picks)
  private lazy val sharedGates =
    fixture(FixtureEntries.progress, gateStates, List("a", "b"))(gates)
  private lazy val sessionGates =
    fixture(FixtureEntries.viewerDecisions, gateStates, List("a", "b"))(gates)

  private enum Op {
    case State(entity: Int, to: String)
    case Choose(variable: Int, value: String)
    // Whether the session's owner reads its decisions after the op.
    case Read
  }

  private def genOp(f: Fixture): Gen[Op] =
    Gen.frequency1(
      4 -> (for {
        i <- Gen.int(Range.linear(0, f.ids.size - 1))
        to <- Gen.elementUnsafe(f.states)
      } yield Op.State(i, to)),
      (if (f.vars.isEmpty) 0 else 2) -> (for {
        i <- Gen.int(Range.linear(0, math.max(0, f.vars.size - 1)))
        v <- Gen.elementUnsafe(f.choices)
      } yield Op.Choose(i, v)),
      2 -> Gen.constant(Op.Read)
    )

  private def run(
      f: Fixture,
      sessions: Boolean,
      ops: List[Op],
      chosen: Boolean = true
  ): Result = {
    val r = f.r
    val checks = List.newBuilder[Result]
    var states = f.base
    var log = SourceLog.empty
    var version = 1L
    var snap = r.shared(StoreState(states, version, log))
    var s = SessionState.initial
    // What the session's owner last made of each of its own.
    var mine = Map.empty[String, AnyRef]

    val (ofSession, ofStep) = f.decisions.partition(_.sessions)
    if (chosen)
      checks += Result
        .assert((if (sessions) ofSession else ofStep).nonEmpty)
        .log("the fixture has a decision of the owner it checks")

    def fresh(d: Decision): AnyRef =
      d.at(
        r.shared(StoreState(snap.states, snap.version, SourceLog.empty))
          .viewing(viewerOf(r.vars.env(s.values)))
      )

    def read(): Unit = {
      val v = r.viewer(s, snap)
      val at = snap.viewing(v)
      var moved = Set.empty[SourceKey]
      ofSession.foreach { d =>
        val got = d.at(at)
        checks += Result.assert(got.equals(fresh(d))).log(s"${d.name}'s value")
        if (!mine.get(d.name).exists(_.equals(got))) moved += d.key
        mine = mine.updated(d.name, got)
      }
      ofSession.map(_.key).distinct.foreach { k =>
        checks += (v.logged.contains(k) ==== moved(k))
          .log(s"$k logged exactly when what it names moved")
      }
      s = s.decided(v)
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
        ofStep.foreach { d =>
          val was = d.at(prev)
          val got = d.at(snap)
          checks += Result
            .assert(got.equals(fresh(d)))
            .log(s"${d.name}'s value")
          checks += ((got eq was) ==== got.equals(was))
            .log(s"${d.name} kept exactly when equal")
          checks += (
            snap.derived.since(version).contains(d.key) ==== !got.equals(was)
          ).log(s"${d.name} logged at its frame exactly when it moved")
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

  for {
    (kind, ofStep, ofSession) <- List(
      ("pick", () => sharedPicks, () => sessionPicks),
      ("gate", () => sharedGates, () => sessionGates)
    )
  } {
    property(
      s"the step keeps a $kind it works out equal, and logs it otherwise",
      _.copy(testLimit = SuccessCount(200))
    ) {
      for ops <- genOp(ofStep()).list(Range.linear(1, 30)).forAll
      yield run(ofStep(), false, ops)
    }

    property(
      s"a session's owner logs a $kind only when it works it out unequal",
      _.copy(testLimit = SuccessCount(200))
    ) {
      for ops <- genOp(ofSession()).list(Range.linear(1, 30)).forAll
      yield run(ofSession(), true, ops)
    }
  }

  // Nothing decides again what no key dirties, so a decision the stale index
  // misses is kept stale: every dashboard's, for both owners.
  for (e <- FixtureEntries.wired) {
    lazy val f = fixture(e, pickStates ++ gateStates, pickChoices)(r =>
      picks(r) ++ gates(r)
    )
    property(
      s"${e.slug}: each pick and gate is what deciding afresh gives",
      _.copy(testLimit = SuccessCount(50))
    ) {
      if (f.decisions.isEmpty || f.ids.isEmpty)
        Gen.constant(()).forAll.map(_ => Result.success)
      else
        for ops <- genOp(f).list(Range.linear(1, 30)).forAll
        yield Result.all(
          List(run(f, false, ops, false), run(f, true, ops, false))
        )
    }
  }
}
