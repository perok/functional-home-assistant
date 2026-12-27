package fh.view.runtime

import fh.view.runtime.decide.{Shared, SourceKey, SourceLog, VarKey}
import fh.view.runtime.homeassistant.{
  EntityState,
  Ingest,
  ServiceCalls,
  StateStore,
  StoreState
}
import fh.view.runtime.http.{AssetCache, PageWire, Server}
import fh.view.runtime.render.{
  Addressed,
  Patches,
  RenderCache,
  Renderer,
  SseFrame,
  VarEnv
}
import fh.view.runtime.session.{
  LiveSite,
  Reached,
  RendererState,
  Session,
  SessionState,
  Sessions,
  Tenure
}
import fh.view.testkit.DumpOnTimeout

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import fh.view.testkit.TestPage
import fh.view.testkit.Conds

import fh.view.fetch.FetchSnapshot
import api.homeassistant.HomeAssistantApi
import cats.effect.IO
import cats.effect.kernel.Ref
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fh.view.model.{
  CardDef,
  Dashboard,
  LayoutNode,
  Op,
  SitePaths,
  Value,
  ValueExpr,
  TemplateSlot
}
import fh.view.testkit.{FakeHomeAssistant, FixtureEntity, PklFixture}
import fh.view.testkit.DashboardBuilders.st
import fh.view.testkit.TestAuth
import fh.view.build.SystemPkl
import fh.view.telemetry.{Logging, Meters}
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.Json
import org.http4s.*
import org.http4s.implicits.*
import org.typelevel.otel4s.trace.Tracer

import scala.annotation.targetName
import scala.concurrent.duration.*

/** What the `Server` suites share. A trait so a harness can call `assertEquals`
  * and return `IO`.
  */
trait ServerHarness extends DumpOnTimeout {

  /** Real time unless a suite about concurrent interleavings opts in: there a
    * seeded TestControl is what makes the interleaving reproducible, and the
    * harness's IO.sleep poll loops resolve the moment every fiber is blocked.
    *
    * Under it, every background fiber a test starts must be supervised: a bare
    * `.start` outlives the test, and the driver never reaches quiescence, which
    * OOMs rather than hangs. Nor can it fetch a document or boot [[live]]: the
    * page route streams through `fs2.io.readOutputStream`, whose writer and
    * reader block each other, and TestControl runs `IO.blocking` inline on its
    * one thread, so the test hangs in `PipedStreamBuffer.read`. Server
    * topology, several live fibers coordinating through refs and streams, is
    * out of its scope anyway (typelevel/cats-effect#4104).
    */
  protected def simulateTime: Boolean = false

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

  @targetName("testIO")
  protected def test(
      name: String
  )(body: => IO[Unit])(using loc: munit.Location): Unit = if (!simulateTime)
    super.test(name)(body)
  else {
    import cats.effect.kernel.Outcome

    super.test(name)(
      TestControl
        .execute(body, seed = sys.env.get("FH_TEST_SEED"))
        .flatMap { c =>
          def embed: IO[Unit] = c.results.flatMap {
            case Some(Outcome.Succeeded(())) => IO.unit
            case Some(Outcome.Errored(e))    => IO.raiseError(e)
            case Some(Outcome.Canceled())    =>
              IO.raiseError(new java.util.concurrent.CancellationException())
            case None =>
              IO.raiseError(new TestControl.NonTerminationException())
          }
          // Drive to the program's completion, not to timer exhaustion:
          // `tickAll` returns only once no timer is armed, so a recurring one
          // (a stream keepalive) spins it forever after the outcome is decided.
          // The cap turns a livelock into a fast failure, and a failed run
          // prints its seed for FH_TEST_SEED.
          def drive(iterations: Int): IO[Unit] =
            if iterations > 100000 then
              IO.raiseError(
                new RuntimeException(
                  s"simulated runtime did not settle (iterations=$iterations, seed=${c.seed})"
                )
              )
            else
              c.results.flatMap {
                case Some(_) => IO.unit
                case None    =>
                  c.tickOne.flatMap { more =>
                    if more then drive(iterations + 1)
                    else
                      c.nextInterval.flatMap { n =>
                        // Deadlocked; [[embed]] raises NonTermination for it.
                        if n == Duration.Zero then IO.unit
                        else c.advanceAndTick(n) *> drive(iterations + 1)
                      }
                  }
              }
          drive(0)
            .flatMap(_ => embed)
            .onError(_ =>
              IO.println(
                s"[fh-test] '$name' failed; replay with FH_TEST_SEED=${c.seed}"
              )
            )
        }
    )
  }

  @targetName("testSync")
  protected def test(
      name: String
  )(body: => Unit)(using loc: munit.Location): Unit =
    super.test(name)(body)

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
  ): List[Addressed] = {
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
    RenderCache.create
      .flatMap(
        Patches.resume(
          renderer,
          _,
          keys,
          at,
          noDecisionFetches,
          _ => IO.pure(fetched),
          viewerOf(env),
          from
        )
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
    s"""c.iff(q.entity(dump.entities.alarm_h).stateIs("armed")).then($thenContent)""" +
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

  def events(out: List[Addressed]): List[SseFrame] =
    out.map(_.patch.toSse)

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

  /** Not part of the opening block; see [[LiveWorld.connect]] for why it is
    * still waited for.
    */
  def isLiveness(e: ServerSentEvent): Boolean =
    e.signals.exists(_.contains(PageWire.HaDownSignal))

  def isCursor(e: SseFrame): Boolean =
    e.signals.exists(_.contains(PageWire.SendSignal))

  /** Signals are left out: `haDown` rides its own merged stream, so its
    * position among the others is a scheduling detail.
    */
  def domEvents(
      events: List[ServerSentEvent]
  ): List[(String, Option[String], Option[String])] =
    events
      .filter(_.name == Elements)
      .map(e => (e.mode, e.selector, e.elements))

  /** A booted server and several clients, in-process through `routes.run`, over
    * a caller's [[Renderer]]. Kept for `RenderCacheContentionSuite` alone,
    * which counts renders through a subclass that [[TestServer]] cannot take;
    * everything else goes through [[TestServer]].
    */
  class LiveWorld(
      routes: org.http4s.HttpApp[IO],
      store: StateStore,
      sessions: Sessions,
      clients: Ref[IO, List[TestServer.LiveClient]],
      supervisor: Supervisor[IO]
  ) {

    /** `query` carries what a document would hand back, such as `?ui.<id>=<n>`
      * (see [[PageWire.Restore]]).
      */
    def connect(query: String = ""): IO[TestServer.LiveClient] =
      for {
        seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
        resp <- routes.run(
          Request[IO](
            Method.GET,
            Uri.unsafeFromString(s"/sse/dashboard/dashboard/patch$query")
          )
        )
        // Supervised: the body carries the connection's `keepAlive` stream, and
        // with no socket to close it a bare fiber outlives the test.
        _ <- supervisor.supervise(
          resp.body
            .through(ServerSentEvent.decoder[IO])
            .evalMap(e => seen.update(_ :+ e))
            .compile
            .drain
        )
        client = new TestServer.LiveClient(seen)
        // `_haDown` rides a branch merged into the connection stream, so it can
        // land either side of the cursor; waiting for the cursor alone left it
        // for the next drain. It always comes here: with no document, the
        // session starts at `None` and the first health value always patches.
        _ <- fs2.Stream
          .repeatEval(seen.get <* IO.sleep(10.millis))
          .find(es => es.exists(isCursor) && es.exists(isLiveness))
          .compile
          .drain
          .timeout(60.seconds)
        _ <- clients.update(_ :+ client)
      } yield client

    /** Two gates: [[served]] proves every session pulled this version, then
      * [[TestServer.LiveClient.arrived]] that the bytes landed. A client owed
      * nothing receives nothing, so "the frame is done" has to be asked of the
      * server.
      */
    def change(next: EntityState): IO[Unit] =
      recording *> store.update(next) *> settle

    /** One HA frame carrying several entities, as one store update. */
    def frame(nexts: List[EntityState]): IO[Unit] =
      recording *> store.update(nexts.map(Ingest.Replace(_))) *> settle

    /** A topic delivers only to current subscribers, and the dashboard's step
      * starts asynchronously, so a `store.update` that beats it rings nobody
      * and every later gate times out. Connecting a client does not imply it.
      */
    private def recording: IO[Unit] =
      store.changeSubscribers
        .filter(_ >= 1)
        .head
        .compile
        .drain
        .timeout(60.seconds)

    private def settle: IO[Unit] =
      served *> clients.get.flatMap(_.traverse_(_.arrived))

    /** Not `Sessions.floor`, which includes `Lingering` and `Fresh` sessions:
      * one with no stream never pulls, so waiting on it times out, and the test
      * that left it fails elsewhere, intermittently.
      */
    private def served: IO[Unit] =
      fs2.Stream
        .repeatEval(
          (store.current, sessions.forSlug("dashboard")).flatMapN {
            (now, all) =>
              all
                .traverse(s =>
                  (s.tenure.get, s.state.map(_.innermost.position)).tupled
                )
                .map(_.collect { case (_: Tenure.Held, at) => at })
                .map(live => live.nonEmpty && live.forall(_ >= now.version))
          } <* IO.sleep(5.millis)
        )
        .find(identity)
        .compile
        .drain
        .timeout(60.seconds)
  }

  /** [[TestServer]] over `dash`, seeded with `initial`; real time only, see
    * [[simulateTime]].
    */
  def live[A](
      dash: Dashboard,
      initial: Map[String, EntityState],
      windows: Server.SessionWindows = Server.SessionWindows.default
  )(use: TestServer => IO[A]): IO[A] =
    TestServer
      .resource(
        dash,
        initial.values.toList
          .map(e => FixtureEntity(e.entityId, e.state, e.attributes)),
        windows = windows
      )
      .use(use)
      .timeout(60.seconds)

  extension (v: TestServer.Viewer)
    /** [[TestServer.Viewer.step]] from the states these suites build. */
    def change(states: EntityState*): IO[List[SseFrame]] =
      v.step(states.map(s => FixtureEntity(s.entityId, s.state, s.attributes))*)

  def liveOne(dash: Dashboard, initial: Map[String, EntityState])(
      use: (TestServer, TestServer.LiveClient) => IO[Unit]
  ): IO[Unit] =
    live(dash, initial)(w => w.connect().flatMap(use(w, _)))

  def liveWorldOf(
      renderer: Renderer,
      initial: Map[String, EntityState]
  )(use: LiveWorld => IO[Unit]): IO[Unit] =
    (for {
      store <- StateStore.inMemory(initial)
      ref <- SignallingRef[IO].of(RendererState.Ready(renderer))
      sessions <- Sessions.create
      fake <- FakeHomeAssistant.create(Nil)
      clients <- Ref[IO].of(List.empty[TestServer.LiveClient])
      site <- LiveSite.of(
        Map("dashboard" -> ref),
        Map.empty,
        SitePaths.flat(None),
        None
      )
      _ <- Server
        .withSite(
          ServiceCalls.asInstance(HomeAssistantApi.fromWs(fake)),
          store,
          site,
          sessions,
          TestAuth.openGate,
          AssetCache.empty,
          Signal.constant(true),
          SystemPkl.empty,
          dumpRefresh = None,
          Server.SessionWindows.default,
          Tracer.noop,
          Logging.console,
          Meters.noop,
          fetches = None
        )
        .use(server =>
          // Scoped to `use`: its connect fibers must be gone before the
          // server releases.
          Supervisor[IO].use(supervisor =>
            use(
              new LiveWorld(
                server.routes.orNotFound,
                store,
                sessions,
                clients,
                supervisor
              )
            )
          )
        )
    } yield ()).timeout(60.seconds)

  /** [[tabsAt]] with two tabs, on sensor.a and sensor.b. */
  def twoTabsDash: Dashboard = tabsAt("sensor.a", "sensor.b")

}
