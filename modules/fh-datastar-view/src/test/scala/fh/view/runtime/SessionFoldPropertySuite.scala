package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, VarKey, Viewing}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateChange,
  StoreState
}
import fh.view.runtime.render.SlotForm
import fh.view.runtime.session.SessionState
import fh.view.runtime.RendererTestOps.ownNodes

import fh.view.model.NodeId
import fh.view.testkit.{FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

/** A session's decisions, each folded from the one it held with the keys logged
  * since, as the step folds its own: over random runs of light changes and
  * writes of the viewer's `mode` (`FixtureEntries.viewerDecisions`, whose sets
  * and If read it), read at some versions and not others, the session renders
  * every body and node patch as a viewer deciding afresh does.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class SessionFoldPropertySuite extends HedgehogSuite {

  private val entry = FixtureEntries.viewerDecisions
  private val mode = VarKey(NodeId.derived("c_0"), "mode")
  private lazy val dash =
    PklFixture.buildDashboard(entry.slug, entry.source, entry.dump)
  private lazy val r = TestRenderer(dash)
  private lazy val base: Map[String, EntityState] =
    entry.entities.map(x => x.entityId -> x.toEntityState).toMap
  private lazy val lights: Vector[String] =
    base.keys.filter(r.watchedEntities).toVector.sorted

  private enum Step {
    case Light(i: Int, on: Boolean)
    case Mode(value: String)
    case Read(everything: Boolean)
  }

  private val genStep: Gen[Step] = Gen.frequency1(
    5 -> (for {
      i <- Gen.int(Range.constant(0, 99))
      on <- Gen.boolean
    } yield Step.Light(i, on)),
    2 -> Gen.element1("a", "b").map(Step.Mode(_)),
    3 -> Gen.boolean.map(Step.Read(_))
  )

  private def render(shared: Shared): String = {
    val body = r.renderBodyTraced(
      shared,
      Viewing(RenderGoldenSuite.answers(r, dash, shared, Nil))
    )
    val nodes = r.ownNodes(body.html, shared).toList.sorted
    val answers = RenderGoldenSuite.answers(r, dash, shared, nodes)
    (body.html ::
      nodes.flatMap(
        r.renderIndependently(_, shared, Viewing(answers), SlotForm.Patch)
      )).mkString("\n")
  }

  private def run(steps: List[Step]): Result = {
    var states = base
    var version = 1L
    var log = SourceLog.empty.written(
      lights.toList.map(SourceKey.Entity(_)),
      version
    )
    var prev = r.shared(StoreState(states, version, log))
    var session = SessionState.initial
    val checks = List.newBuilder[Result]

    def read(everything: Boolean): Unit = {
      val v = r.viewer(session, prev)
      val held = prev.viewing(v)
      val seen = if (everything) render(held) else ""
      if (!everything) {
        val _ = r.renderBodyTraced(
          held,
          Viewing(RenderGoldenSuite.answers(r, dash, held, Nil))
        )
      }
      session = session.decided(v)
      if (everything) {
        val fresh =
          Shared.of(states, prev.version).viewing(r.vars.env(session.values))
        val _ = checks += seen ==== render(fresh)
      }
    }

    steps.foreach {
      case Step.Light(i, on) =>
        val id = lights(i % lights.size)
        val s = if (on) "on" else "off"
        states.get(id).filterNot(_.state == s).foreach { p =>
          val current = base(id).copy(state = s)
          states = states.updated(id, current)
          version += 1
          val keys = List(SourceKey.Entity(id))
          log = log.written(keys, version)
          prev = r.advance(
            prev,
            Frame(
              List(StateChange.Moved(id, Some(p), current)),
              StoreState(states, version, log),
              keys
            )
          )
        }
      case Step.Mode(value) =>
        session = session
          .copy(vars = session.vars.updated(mode, value))
          .ownEvent(List(SourceKey.Var(mode)))
      case Step.Read(everything) => read(everything)
    }
    read(everything = true)
    Result.all(checks.result())
  }

  property(
    "a session's folded decisions render as a fresh viewer's",
    _.copy(testLimit = SuccessCount(100))
  ) {
    genStep.list(Range.linear(1, 20)).forAll.map(run)
  }
}
