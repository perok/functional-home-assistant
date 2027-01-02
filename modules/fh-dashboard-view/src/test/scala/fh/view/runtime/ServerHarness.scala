package fh.view.runtime

import fh.view.runtime.decide.Reached
import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, VarEnv, VarKey}
import fh.view.runtime.homeassistant.{EntityState, StateStore, StoreState}
import fh.view.runtime.http.Server
import fh.view.runtime.render.{Patches, Renderer, Send, SseFrame}
import fh.view.runtime.session.{PageWire, Session, SessionState}
import fh.view.testkit.DumpOnTimeout

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.TestPage
import fh.view.testkit.Conds

import fh.view.fetch.FetchSnapshot
import cats.effect.IO
import cats.effect.std.Supervisor
import fh.view.model.{
  CardDef,
  Dashboard,
  LayoutNode,
  Op,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.testkit.{FixtureEntity, PklFixture}
import fh.view.testkit.DashboardBuilders.st
import fh.view.telemetry.Logging
import io.circe.Json
import org.http4s.*
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** What the `Server` suites share. A trait so a harness can call `assertEquals`
  * and return `IO`.
  */
trait ServerHarness extends DumpOnTimeout {

  /** A session whose owner has already stopped: enough to register and read,
    * and any step it is asked for is refused.
    */
  def ownerlessSession(slug: String): IO[Session] =
    Supervisor[IO].use(
      Session.create(
        SessionState.on(slug),
        _,
        Logging.console.getLoggerFromName("test")
      )
    )

  /** What a session is owed for `changed` entities at `states`, for its own
    * changed `vars`, and for `ticked` fetches. Given `was`, the page is at the
    * states before, and the dashboard steps to `states` as production's does,
    * logging what its sets, picks and gates changed.
    */
  def resumeNow(
      renderer: Renderer,
      changed: List[String],
      states: Map[String, EntityState],
      env: VarEnv = Map.empty,
      // The states before: keys are then what the store logs for the move
      // (`StateStore.moved`). Without them, each changed entity as a whole.
      was: Map[String, EntityState] = Map.empty,
      vars: List[VarKey] = Nil,
      fetched: FetchSnapshot = FetchSnapshot.empty,
      ticked: List[fh.view.fetch.FetchKey] = Nil
  ): Send = {
    val own = ticked.map(SourceKey.Fetch(_)) ++ vars.map(SourceKey.Var(_))
    val (at, keys, from) =
      if (was.isEmpty)
        (
          Shared.of(states),
          own ++ changed.map(SourceKey.Entity(_)),
          Reached(0L, 0L)
        )
      else {
        val moved = changed.distinct.flatMap(id =>
          states
            .get(id)
            .toList
            .flatMap(StateStore.moved(renderer.watched, was.get(id), _, None))
        )
        val before = renderer.shared(
          StoreState((states -- changed) ++ was, 1L, SourceLog.empty)
        )
        val next = renderer.advance(
          before,
          loggedFrame(Nil, StoreState(states, 2L, SourceLog.empty), moved)
        )
        (next, own ++ moved ++ next.derived.since(2L), Reached(1L, 0L))
      }
    Patches
      .resume(
        renderer,
        keys,
        at,
        noDecisionFetches,
        _ => IO.pure(fetched),
        viewerOf(env),
        from
      )
      .unsafeRunSync()
  }

  def tabsRenderer: Renderer = TestRenderer(tabsDash)

  /** The shipped tab bar at the root "c", tab `A` over sensor.a and `B` over
    * sensor.b.
    */
  def tabsDash: Dashboard = PklFixture.snippet(
    """card = (c.tabs) {
      |  tabs {
      |    ["A"] { t.state("sensor.a") }
      |    ["B"] { t.state("sensor.b") }
      |  }
      |}
      |""".stripMargin
  )

  /** A stream carrying this viewer's committed tabs, as a reconnect does
    * (`PageWire.SseInclude`): with no document, nothing else names them.
    */
  def onTabs(tabs: (String, Int)*): String =
    "?datastar=" + java.net.URLEncoder.encode(
      tabs
        .map((host, i) => s""""_var_${host}__tab":"$i"""")
        .mkString("{", ",", "}"),
      "UTF-8"
    )

  /** A page GET carrying ui state in the URL, as a refresh does. */
  def get(params: (String, String)*): Request[IO] =
    Request[IO](Method.GET, uri"/".withQueryParams(params.toMap))

  // No picks, so every session is owed the same live patches. Under
  // the page card, as a built dashboard is, so its repaint is [[BodyRepaint]].
  def liveLeafDash = TestPage.around(
    Dashboard(
      cards = Sets.cards ++ Map(
        "col" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set("children")
        ),
        "card" -> TestCard("<span>{{state}}</span>")
      ),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          LayoutNode.Component(
            "card",
            slots = Slots.values(
              Map(
                "state" -> TemplateSlot(
                  ValueExpr(Value.Entity(Some("sensor.a")))
                )
              )
            )
          )
        )
      )
    )
  )

  def on(id: String): EntityState = st(id, "on")

  def off(id: String): EntityState = st(id, "off")

  /** Each clause is `(extra guard, card, slots)`, additionally guarded on
    * `state == on`, so a candidate is present exactly while it is on.
    */
  def onSet(
      candidates: List[String],
      clauses: List[(Option[ValueExpr], String, Map[String, TemplateSlot])]
  ): LayoutNode.Component =
    Sets.node(
      candidates = candidates,
      members = candidates.map { id =>
        id -> Sets.Member(clauses.map { case (extra, card, slots) =>
          Sets.Clause(
            when = Some(
              extra.fold[ValueExpr](isOn)(e => Conds.and(List(isOn, e)))
            ),
            node = LayoutNode.Component(
              card,
              Slots.values(
                slots.updated("entity_id", TemplateSlot(ValueExpr.literal(id)))
              )
            )
          )
        })
      }.toMap
    )

  val isOn: ValueExpr = Conds.cmp("state", Op.Eq, Json.fromString("on"))

  def dynDash = Dashboard(
    cards = Sets.cards ++ Map("dot" -> TestCard("<span>{{state}}</span>")),
    // Sorted, which the placement assertions were written against; a set places
    // by authored order.
    card = onSet(
      List("light.a", "light.b", "light.c", "light.d", "light.z"),
      List(
        (
          None,
          "dot",
          Map("state" -> TemplateSlot(ValueExpr(Value.Entity(None))))
        )
      )
    )
  )

  def elementPatches(batch: List[SseFrame]): List[String] =
    batch.map(_.render).filterNot(_.contains("datastar-patch-signals"))

  def branchCard(entity: String): LayoutNode.Component =
    LayoutNode.Component(
      "card",
      slots = Slots.values(
        Map(
          "state" -> TemplateSlot(ValueExpr(Value.Entity(Some(entity))))
        )
      )
    )

  /** The house plus what [[ifSnippet]] conditions on. */
  val alarm: FixtureEntity = FixtureEntity("alarm.h", "armed")

  /** The shipped `If`: its row `<host>_branch_0` shows `thenContent` while
    * alarm.h == armed, and its row `<host>_branch_1` `elseContent` otherwise
    * (Pkl node expressions).
    */
  def ifSnippet(
      thenContent: String = """t.state("sensor.a")""",
      elseContent: Option[String] = Some("""t.state("sensor.b")""")
  ): String =
    s"""c.iff(dump.entities.alarm_h.state.eq("armed")).then($thenContent)""" +
      elseContent.fold("")(e => s".`else`($e)")

  /** An [[ifSnippet]] at "c_0", in a column. */
  def ifDash(
      thenContent: String = """t.state("sensor.a")""",
      elseContent: Option[String] = Some("""t.state("sensor.b")"""),
      extras: List[FixtureEntity] = Nil
  ): Dashboard =
    PklFixture.snippet(
      s"card = (c.column) { children { ${ifSnippet(thenContent, elseContent)} } }",
      (alarm :: extras)*
    )

  def es(id: String, state: String): EntityState = st(id, state)

  /** A repaint: the morph over the page card's root. */
  val BodyRepaint = s"selector #${Dashboard.PageRootId}"

  /** A card on sensor.shared at `c_0` and the shipped tab bar at `c_1`, whose
    * tab `i` shows a card on `sensors(i)`: the case `c_1_panel_0_<i>`.
    */
  def tabsAt(sensors: String*): Dashboard = PklFixture.snippet(
    s"""card = (c.column) {
       |  children {
       |    t.state("sensor.shared")
       |    (c.tabs) {
       |      tabs {
       |${sensors.zipWithIndex
        .map((e, i) => s"""        ["T$i"] { t.state("$e") }""")
        .mkString("\n")}
       |      }
       |    }
       |  }
       |}
       |""".stripMargin
  )

  /** [[tabsAt]] with one tab, on sensor.a. */
  def mixedTabsDash: Dashboard = tabsAt("sensor.a")

  /** A server-built event carries `data: ` on its continuation lines; a decoded
    * one, and an [[SseFrame]] read through its parser, do not. Tolerating both
    * lets the accessors read `sharedPatches` and the stream alike.
    */
  private def dataLine(data: Option[String], key: String): Option[String] =
    data.toList
      .flatMap(_.linesIterator)
      .map(l => if (l.startsWith("data: ")) l.drop("data: ".length) else l)
      .collectFirst {
        case l if l.startsWith(s"$key ") => l.drop(key.length + 1)
      }

  extension (e: ServerSentEvent) {

    def mode: String = dataLine(e.data, "mode").getOrElse("outer")
    def selector: Option[String] = dataLine(e.data, "selector")
    def elements: Option[String] = dataLine(e.data, "elements")
    def signals: Option[String] = dataLine(e.data, "signals")
    def name: String = e.eventType.getOrElse("")
  }

  extension (e: SseFrame) {
    def mode: String = dataLine(e.data, "mode").getOrElse("outer")
    def selector: Option[String] = dataLine(e.data, "selector")
    def elements: Option[String] = dataLine(e.data, "elements")
    def signals: Option[String] = dataLine(e.data, "signals")
    def name: String = e.eventType.getOrElse("")
  }

  def events(out: Send): List[SseFrame] = out.frames

  val Elements = "datastar-patch-elements"

  val Signals = "datastar-patch-signals"

  def sseFrom(
      resp: Response[IO]
  )(done: ServerSentEvent => Boolean): IO[List[ServerSentEvent]] =
    resp.body
      .through(ServerSentEvent.decoder[IO])
      .takeThrough(e => !done(e))
      .compile
      .toList

  def isCursor(e: ServerSentEvent): Boolean =
    e.signals.exists(_.contains(PageWire.SendSignal))

  /** Tells whether HA is down. */
  def isLiveness(e: ServerSentEvent): Boolean =
    e.signals.exists(_.contains(PageWire.HaDownSignal))

  def isCursor(e: SseFrame): Boolean =
    e.signals.exists(_.contains(PageWire.SendSignal))

  def domEvents(
      events: List[ServerSentEvent]
  ): List[(String, Option[String], Option[String])] =
    events
      .filter(_.name == Elements)
      .map(e => (e.mode, e.selector, e.elements))

  /** [[TestDashboard]] over `dash`, seeded with `initial`.
    */
  def live[A](
      dash: Dashboard,
      initial: Map[String, EntityState],
      windows: Server.SessionWindows = Server.SessionWindows.default
  )(use: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .resource(
        dash,
        initial.values.toList
          .map(e => FixtureEntity(e.entityId, e.state, e.attributes)),
        windows = windows
      )
      .use(use)
      .timeout(60.seconds)

  extension (v: TestDashboard.Viewer)
    /** [[TestDashboard.Viewer.step]] from the states these suites build. */
    def change(states: EntityState*): IO[List[SseFrame]] =
      v.step(states.map(s => FixtureEntity(s.entityId, s.state, s.attributes))*)

  def liveOne(dash: Dashboard, initial: Map[String, EntityState])(
      use: (TestDashboard, TestDashboard.LiveClient) => IO[Unit]
  ): IO[Unit] =
    live(dash, initial)(w => w.connect().flatMap(use(w, _)))

  /** [[tabsAt]] with two tabs, on sensor.a and sensor.b. */
  def twoTabsDash: Dashboard = tabsAt("sensor.a", "sensor.b")

}
