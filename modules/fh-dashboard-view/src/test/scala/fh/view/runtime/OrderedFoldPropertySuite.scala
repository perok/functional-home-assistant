package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, Viewing}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateChange,
  StoreState
}
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.SessionState
import fh.view.fetch.FetchSnapshot
import fh.view.model.*
import fh.view.testkit.DashboardBuilders.declared
import fh.view.testkit.{Conds, Sets, Slots, TestCard}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite
import io.circe.Json

/** A set ordered by brightness, folded over frames that each move several of
  * its members at once, ties included: the step's set, and a session's that
  * reads some frames and not others, render as one decided afresh. The other
  * fold suites move a member a frame, so none takes out more than one.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class OrderedFoldPropertySuite extends HedgehogSuite {
  import OrderedFoldPropertySuite.*

  private enum Act {
    case Frame(moved: List[(Int, Int)])
    case Read
  }

  private val genOp: Gen[Act] = Gen.frequency1(
    3 -> (for {
      is <- Gen.int(Range.constant(0, Lights - 1)).list(Range.linear(1, Lights))
      bs <- Gen.int(Range.constant(1, 4)).list(Range.singleton(Lights))
    } yield Act.Frame(is.distinct.zip(bs))),
    1 -> Gen.constant(Act.Read)
  )

  private def body(r: Renderer, shared: Shared): String =
    r.renderBodyTraced(shared, Viewing(FetchSnapshot.empty)).html

  private def run(session: Boolean)(ops: List[Act]): Result = {
    val r = TestRenderer(dashboard(session))
    var states = ids.indices.map(i => ids(i) -> light(i, 1 + i % 4)).toMap
    var version = 1L
    var log = SourceLog.empty.written(ids.toList.map(SourceKey.Entity(_)), 1L)
    var prev = r.shared(StoreState(states, version, log))
    var held = SessionState.initial
    val checks = List.newBuilder[Result]

    def read(): Unit = {
      val v = r.viewer(held, prev)
      val seen = body(r, prev.viewing(v))
      held = held.decided(v)
      val fresh = Shared.of(states, prev.version).viewing(r.vars.env(Map.empty))
      val _ = checks += seen ==== body(r, fresh)
    }

    ops.foreach {
      case Act.Frame(moved) =>
        val nows = moved
          .map((i, b) => light(i, b))
          .filterNot(now => states.get(now.entityId).contains(now))
        val changes: List[StateChange] = nows.map(now =>
          StateChange.Moved(now.entityId, states.get(now.entityId), now)
        )
        if (changes.nonEmpty) {
          states = states ++ nows.map(now => now.entityId -> now)
          version += 1
          val keys = changes.map(c => SourceKey.Entity(c.entityId))
          log = log.written(keys, version)
          prev = r.advance(
            prev,
            Frame(changes, StoreState(states, version, log), keys)
          )
        }
      case Act.Read => read()
    }
    read()
    Result.all(checks.result())
  }

  property(
    "the step's set, folded over frames moving several members, is the fresh sort",
    _.copy(testLimit = SuccessCount(200))
  ) {
    genOp.list(Range.linear(1, 12)).forAll.map(run(session = false))
  }

  property(
    "a session's set, folded over the frames since it read, is the fresh sort",
    _.copy(testLimit = SuccessCount(200))
  ) {
    genOp.list(Range.linear(1, 12)).forAll.map(run(session = true))
  }
}

object OrderedFoldPropertySuite {
  private val Lights = 8

  private val ids = Vector.tabulate(Lights)(i => s"light.l_$i")

  private def light(i: Int, brightness: Int) =
    EntityState(ids(i), "on", Map("brightness" -> Json.fromInt(brightness)))

  // `mode == "a"` or on: every light passes, but the set reads a variable, so
  // each session folds its own.
  private val viewerGuard = ValueExpr(
    Value.List(
      ValueType.Bool,
      List(
        ValueExpr(
          Value.Var("mode"),
          List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("a"))))
        ),
        Conds.cmp("state", Op.Eq, Json.fromString("on"))
      )
    ),
    List(Step.AnyOf)
  )

  private def tile(id: String) = LayoutNode.Component(
    "tile",
    Slots.values(
      Map(
        "entity_id" -> TemplateSlot(ValueExpr.literal(id)),
        "level" -> TemplateSlot(
          ValueExpr(Value.Entity(Some(id), Part.Attr("brightness")))
        )
      )
    )
  )

  private def dashboard(session: Boolean) = Dashboard(
    Sets.cards ++ Map(
      "tile" -> TestCard("<b>{{entity_id}} {{level}}</b>"),
      "col" -> TestCard("<div>{{{children}}}</div>", regions = Set("children"))
    ),
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = ids.toList,
          orderBy =
            List(SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc)),
          members = ids
            .map(id =>
              id -> Sets.Member(
                List(Sets.Clause(Option.when(session)(viewerGuard), tile(id)))
              )
            )
            .toMap
        )
      ),
      id = Some("root"),
      vars = declared("mode" -> "a")
    )
  )
}
