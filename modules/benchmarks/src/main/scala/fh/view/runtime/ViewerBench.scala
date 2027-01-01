package fh.view.runtime

import fh.view.runtime.decide.{
  Reached,
  SessionDecisions,
  Shared,
  SourceLog,
  VarEnv,
  VarKey,
  Viewer,
  Viewing
}
import fh.view.runtime.homeassistant.{
  EntityState,
  StateChange,
  StateStore,
  StoreState
}
import fh.view.runtime.render.{Patch, Patches, Renderer, Send, Sink}
import fh.view.testkit.TestCard
import fh.view.fetch.FetchSnapshot
import fh.view.testkit.Conds

import fh.view.model.{
  ValueType,
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  Op,
  Lit,
  Step,
  Value,
  ValueExpr,
  Slot
}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.traverse.*
import io.circe.Json
import fh.view.testkit.{DashboardBuilders, Sets, Slots}
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** What is decided per viewer: ten sessions, half on each of two tabs, and what
  * a pull and a page load cost each ([[ViewerBench.viewerDash]]).
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*ViewerBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class ViewerBench {
  import Tiles.*

  import ViewerBench.*

  private val viewers = TestRenderer(viewerDash())
  private val viewerPaint = states(ViewerEntities)
  private var viewerStates = viewerPaint
  private var viewerShared = stepped(viewers, viewerPaint)
  private var viewerSessions = Vector.tabulate(WireClients)(i =>
    viewerSession(viewers, viewerPaint, if (i % 2 == 0) "a" else "b")
  )
  private var viewerRot = 0
  private val logs = Logs()

  @Setup(Level.Trial)
  def setup(): Unit = {
    checkViewerShape()
  }

  /** One frame through the dashboard's step and every session's pull. It moves
    * a light in panel `a`, the light an If reads beside the tab, and one of a
    * set kept by either, which tab `b` alone gains or loses.
    */
  @Benchmark
  def viewerPull(bh: Blackhole): Unit = bh.consume(viewerOp())

  /** A page load on tab `b`, panel `a` left out. */
  @Benchmark
  def viewerPage(bh: Blackhole): Unit = {
    val s = viewerSessions(1)
    bh.consume(
      viewers.renderPageInto(
        Sink.buffer(viewers.pageBytesHint),
        Shared.of(viewerPaint).viewing(s.env),
        Viewing(FetchSnapshot.of(Map.empty, s.env))
      )
    )
  }

  /** A pick that showed both panels to everyone would still report a number.
    */
  private def checkViewerShape(): Unit = {
    val owed = viewerOp()
    val tag = s"Viewer $viewerRot"
    def hosts(sent: Send) = sent.html.filter {
      case _: (Patch.Fill | Patch.Place | Patch.Leave) => true
      case _                                           => false
    }
    viewerSessions.zip(owed).foreach { (s, patches) =>
      val morphs = patches.html.collect { case Patch.Morph(html) =>
        html
      }
      if (s.tab == "a" && !(morphs.sizeIs == 1 && morphs.head.contains(tag)))
        sys.error(s"a tab-a session must be owed the moved leaf; got $patches")
      // The If's light moved: `mode == "a"` holds for a tab-a viewer whatever
      // it does, and a tab-b viewer's case follows it (its page began on `off`).
      if (s.tab == "a" && hosts(patches).nonEmpty)
        sys.error(s"a tab-a session must keep its If's case; got $patches")
      // And the set light, which `mode == "a"` keeps for tab `a` only: tab
      // `b` has it placed or left, tab `a` a signal.
      if (s.tab == "b" && (morphs.nonEmpty || hosts(patches).sizeIs != 2))
        sys.error(
          s"a tab-b session must be owed the If's host and the set's; got $patches"
        )
    }
  }

  /** One state change of a light in panel `a` ([[ViewerPanelLeaves]] of them,
    * in turn), through the dashboard step, then each session's
    * `SessionSteps.changed` against its own screen.
    */
  private def viewerOp(): List[Send] = {
    viewerRot += 1
    val id = entityId(viewerRot % ViewerPanelLeaves)
    val was = viewerStates(id)
    val moved = was.copy(attributes =
      was.attributes.updated(
        "friendly_name",
        Json.fromString(s"Viewer $viewerRot")
      )
    )
    val light = entityId(ViewerIfLight)
    val lightWas = viewerStates(light)
    val lightNow =
      lightWas.copy(state = if (lightWas.state == "on") "off" else "on")
    val member = entityId(ViewerSetFirst)
    val memberWas = viewerStates(member)
    val memberNow =
      memberWas.copy(state = if (memberWas.state == "on") "off" else "on")
    val changes = List(
      StateChange.Moved(id, Some(was), moved),
      StateChange.Moved(light, Some(lightWas), lightNow),
      StateChange.Moved(member, Some(memberWas), memberNow)
    )
    val states = viewerStates
      .updated(id, moved)
      .updated(light, lightNow)
      .updated(member, memberNow)
    val version = viewerShared.version + 1
    // The fields that moved, as the store logs them.
    val logged =
      List(was -> moved, lightWas -> lightNow, memberWas -> memberNow)
        .flatMap((b, now) =>
          StateStore.moved(viewers.watched, Some(b), now, None)
        )
    val log = logs.written(viewers, logged, version)
    val next =
      viewers
        .step(
          viewerShared,
          fh.view.runtime.homeassistant.Frame(
            changes,
            StoreState(states, version, log),
            logged
          )
        )
        .next
    val keys = logged ++ next.derived.since(version)
    viewerStates = states
    viewerShared = next
    // Each session's decisions carried to its next pull, as its owner does.
    val pulled = viewerSessions.toList
      .traverse { s =>
        val viewer = new Viewer(
          s.env,
          viewers.held(s.decisions, SourceLog.empty, next),
          // Its own changes numbered with the store's: one of each an op.
          version
        )
        Patches
          .resume(
            viewers,
            keys,
            next,
            _ => IO.pure(FetchSnapshot.empty),
            _ => IO.pure(FetchSnapshot.of(Map.empty, s.env)),
            viewer,
            Reached(version - 1L, version - 1L)
          )
          .map(owed => s.copy(decisions = viewer.result) -> owed)
      }
      .unsafeRunSync()
    viewerSessions = pulled.map(_._1).toVector
    pulled.map(_._2)
  }
}

object ViewerBench {
  import Tiles.*

  /** Lights in each panel of [[viewerDash]], and the few outside the tabs. */
  final val ViewerPanelLeaves = 20
  final val ViewerSetLights = 4
  final val ViewerSetFirst = 2 * ViewerPanelLeaves + 6
  final val ViewerGateLight = ViewerSetFirst + ViewerSetLights
  final val ViewerEntities = ViewerGateLight + 1

  /** The light the mixed If of [[viewerDash]] reads, toggled by every
    * [[viewerPull]] op.
    */
  final val ViewerIfLight = 2 * ViewerPanelLeaves + 5

  val ViewerMode: VarKey = VarKey(NodeId.derived("viewers"), "mode")

  /** One session on a tab. */
  final case class ViewerSession(
      tab: String,
      env: VarEnv,
      decisions: SessionDecisions
  )

  def viewerSession(
      renderer: Renderer,
      states: Map[String, EntityState],
      tab: String
  ): ViewerSession = {
    val env = renderer.vars.env(Map(ViewerMode -> tab))
    val shared = Shared.of(states)
    // Under the renderer's stamp, as `Renderer.viewer` makes it: unstamped,
    // the first pull would drop every decision.
    val viewer = new Viewer(
      env,
      renderer.held(SessionDecisions.none, SourceLog.empty, shared)
    )
    val _ = renderer.renderPageInto(
      Sink.buffer(renderer.pageBytesHint),
      shared.viewing(viewer),
      Viewing(FetchSnapshot.of(Map.empty, env))
    )
    ViewerSession(tab, env, viewer.result)
  }

  /** A tab bar over the node variable `mode`, as `c.chooser(c.select(mode))`
    * lowers to: two buttons choosing it, and a pick over it holding a panel per
    * value. Entities are disjoint per panel, and five lights sit outside. Below
    * them an If over `mode == "a"`, else a light being on, which is decided per
    * viewer.
    */
  def viewerDash(): Dashboard = {
    def panel(from: Int) =
      LayoutNode.Component(
        "col",
        slots = Slots.kids(
          List.tabulate(ViewerPanelLeaves)(j => leaf(true)(from + j))*
        )
      )
    def outside(j: Int) = leaf(true)(2 * ViewerPanelLeaves + j)
    Dashboard(
      cards = cards ++ Map(
        "ifhost" -> TestCard("""{{{branch}}}""", regions = Set("branch")),
        DashboardBuilders.ChoiceCard -> DashboardBuilders.choiceCard
      ),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          (List(outside(0), outside(1), outside(2)) ++
            DashboardBuilders.choices("mode", "a", "b") ++
            List(
              LayoutNode.Component(
                "ifhost",
                Map(
                  "branch" -> Slots.byVar(
                    "mode",
                    List("a" -> panel(0), "b" -> panel(ViewerPanelLeaves))
                  )
                )
              ),
              // `mode == "a"`, else the light on, else nothing: a tab-`a`
              // viewer's case never moves, a tab-`b` one's does with the light.
              LayoutNode.Component(
                "ifhost",
                Map(
                  "branch" -> Slots.chosen(
                    ValueExpr(
                      Value.List(
                        ValueType.Bool,
                        List(
                          ValueExpr(
                            Value.Var("mode"),
                            List(
                              Step.Compare(Op.Eq, Value.Literal(Lit.Text("a")))
                            )
                          ),
                          Conds.cmp(
                            "state",
                            Op.Eq,
                            Json.fromString("on"),
                            entity = Some(entityId(ViewerIfLight))
                          )
                        )
                      ),
                      List(Step.IndexOfTrue)
                    ),
                    List(
                      Lit.Whole(0) -> LayoutNode.Component("col"),
                      Lit.Whole(1) -> leaf(true)(ViewerIfLight)
                    )
                  )
                )
              ),
              // `mode == "a"` or lit: tab `a` keeps every member, tab `b` the
              // lit ones.
              Sets.node(
                candidates = List.tabulate(ViewerSetLights)(i =>
                  entityId(ViewerSetFirst + i)
                ),
                members = List
                  .tabulate(ViewerSetLights)(i =>
                    entityId(ViewerSetFirst + i) -> Sets.Member(
                      List(
                        Sets.Clause(
                          Some(
                            ValueExpr(
                              Value.List(
                                ValueType.Bool,
                                List(
                                  ValueExpr(
                                    Value.Var("mode"),
                                    List(
                                      Step.Compare(
                                        Op.Eq,
                                        Value.Literal(Lit.Text("a"))
                                      )
                                    )
                                  ),
                                  Conds.cmp(
                                    "state",
                                    Op.Eq,
                                    Json.fromString("on")
                                  )
                                )
                              ),
                              List(Step.AnyOf)
                            )
                          ),
                          leaf(true)(ViewerSetFirst + i)
                        )
                      )
                    )
                  )
                  .toMap
              ),
              // Named only while `mode == "b"`: tab `a` gets it empty.
              leaf(
                true,
                nameWhile = Some(
                  ValueExpr(
                    Value.Var("mode"),
                    List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("b"))))
                  )
                )
              )(ViewerGateLight),
              outside(3),
              outside(4)
            ))*
        ),
        id = Some("viewers"),
        vars = DashboardBuilders.declared("mode" -> "a")
      )
    )
  }
}
