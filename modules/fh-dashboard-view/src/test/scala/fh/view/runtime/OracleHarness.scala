package fh.view.runtime

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.RendererState
import fh.view.model.{CallDecl, CallId, Dashboard, PagePath, SitePaths}
import fh.view.testkit.{FakePage, FixtureEntity, FixtureEntries, PklFixture}
import hedgehog.*
import hedgehog.munit.HedgehogSuite

import scala.concurrent.duration.*

/** The model-based oracle: whatever the steps, everything a viewer was sent,
  * applied to its page in order, is the page a fresh render gives now. Two
  * viewers share one real server per run; a failing run names its seed, and
  * `HEDGEHOG_SEED=<seed>` replays it.
  */
abstract class OracleHarness extends HedgehogSuite {

  override val munitTimeout: Duration = 5.minutes

  protected val (js, releaseJs) = FakePage.runtime.allocated.unsafeRunSync()

  override def afterAll(): Unit = releaseJs.unsafeRunSync()

  // A chart drawn on the page and its fresh twin read "now" apart; across a
  // history bucket their time axes differ.
  protected val stopped = IO.pure(java.time.Instant.now())

  /** A server for `d`, in the site's root where given one, and `n` browsers on
    * it, opened in order.
    */
  protected def served(
      d: Dashboard,
      entry: FixtureEntries.Entry,
      n: Int,
      frame: Option[Dashboard] = None,
      holder: Option[Dashboard] = None
  ): Resource[IO, (TestDashboard, Vector[FakeBrowser])] =
    val held = holder.map(inside(frame.toList*))
    val placed = inside(frame.toList ++ held*)(d)
    TestDashboard
      .resource(
        held.getOrElse(placed),
        entry.entities,
        others = held.as(placed).toList,
        historyClock = stopped,
        root = frame,
        paths = holder.map(h =>
          SitePaths(
            Map(
              SitePaths.Site -> only(h),
              h.slug -> only(d)
            )
          )
        )
      )
      .flatMap(ts =>
        Vector
          .fill(n)(FakeBrowser.open(ts, js))
          .sequence
          .map(ts -> _)
      )

  /** `d` as the build leaves it inside `outer`, outermost first. */
  protected def inside(outer: Dashboard*)(d: Dashboard): Dashboard =
    d.copy(around =
      outer
        .map(_.scopeInside)
        .foldLeft(Map.empty[String, Dashboard.InScope])(_ ++ _)
        .filter((name, _) => d.readsAround(name))
    )

  private def only(d: Dashboard) =
    SitePaths.Hole(Map(d.slug -> d.slug), Some(d.slug))

  /** What stands around the dashboard on its page, and what a reload makes of
    * each: the site's root, and an island that shows it by default.
    */
  protected final case class Around(
      frame: (Dashboard, Dashboard),
      holder: Option[(Dashboard, Dashboard)] = None
  )

  protected def build(e: FixtureEntries.Entry): Dashboard =
    e.dashboard

  /** `e`'s card as the first tab of a tab bar, with and without a second tab
    * holding a card: tabs are chosen by index, so installing the second over
    * the first drops the tab a viewer may be on.
    */
  protected def variants(e: FixtureEntries.Entry): (Dashboard, Dashboard) = {
    val body = "(?m)^card = ".r.replaceFirstIn(e.source, "local body = ")
    def under(extra: String) =
      PklFixture.buildDashboard(
        e.slug,
        s"""$body
           |card = (c.tabs) {
           |  tabs {
           |    ["main"] { body }
           |$extra
           |  }
           |}
           |""".stripMargin,
        e.dump
      )
    (under("""    ["extra"] { c.title("Extra") }"""), under(""))
  }

  /** For a run that never reloads: `e` as written, whose press indices the
    * run's steps name.
    */
  protected def unswapped(e: FixtureEntries.Entry): (Dashboard, Dashboard) = {
    val d = build(e)
    (d, d)
  }

  /** What a reload serves `d` with. */
  protected def renderer(d: Dashboard): Renderer = TestRenderer(d)

  protected enum Step {
    case Change(entity: Int, state: Int)
    case Leave(entity: Int)
    case Press(viewer: Int, pick: Int)
    case Drop(viewer: Int)
    // The stream breaks under the next delivery that carries anything,
    // `applied` of its frames reaching the page.
    case Lose(viewer: Int, applied: Int)
    case Connect(viewer: Int)
    case Forget
    // The other variant installed into the slug, as a hot reload does.
    case Reload
    case Back(viewer: Int)
    case Forward(viewer: Int)
  }

  protected def statesOf(entityId: String): Vector[String] =
    entityId.takeWhile(_ != '.') match
      case "sensor"       => Vector("0", "12.4", "21.5")
      case "climate"      => Vector("heat", "off", "cool")
      case "media_player" => Vector("paused", "playing", "off")
      case "lock"         => Vector("locked", "unlocked")
      case "light" | "switch" | "binary_sensor" =>
        Vector("on", "off", "unavailable")
      case _ => Vector("on", "off")

  protected val genViewer = Gen.int(Range.constant(0, 1))

  protected def genStep(entities: Int): Gen[Step] = {
    val entity = Gen.int(Range.constant(0, entities - 1))
    Gen.frequency1(
      6 -> (for {
        e <- entity
        s <- Gen.int(Range.constant(0, 2))
      } yield Step.Change(e, s)),
      1 -> entity.map(Step.Leave(_)),
      5 -> (for {
        v <- genViewer
        p <- Gen.int(Range.constant(0, 20))
      } yield Step.Press(v, p)),
      2 -> genViewer.map(Step.Drop(_)),
      2 -> (for {
        v <- genViewer
        k <- Gen.int(Range.constant(0, 3))
      } yield Step.Lose(v, k)),
      2 -> genViewer.map(Step.Connect(_)),
      1 -> Gen.constant(Step.Forget),
      1 -> Gen.constant(Step.Reload),
      2 -> genViewer.map(Step.Back(_)),
      1 -> genViewer.map(Step.Forward(_))
    )
  }

  protected val CallPress = """sse/call/([^/]+)/([^?/]+)""".r.unanchored

  /** What a viewer may press that the oracle drives: a variable's choice, a
    * popup's open among them.
    */
  protected def drivable(
      b: FakeBrowser,
      page: List[Renderer]
  ): List[String] =
    b.page.presses.filter {
      case CallPress(slug, id) =>
        page
          .find(_.validated.dashboard.slug == slug)
          .flatMap(_.callOf(CallId.parse(id)))
          .exists(_.decl.isInstanceOf[CallDecl.SetVar])
      case _ => false
    }

  protected def run(
      variants: (Dashboard, Dashboard),
      entry: FixtureEntries.Entry,
      steps: List[Step],
      // A reload moves each on its own, with the others, or not at all, by
      // turns.
      around: Option[Around] = None
  ): Result =
    served(
      variants._1,
      entry,
      2,
      around.map(_.frame._1),
      around.flatMap(_.holder.map(_._1))
    )
      .use { (ts, viewers) =>
        val byId = entry.entities.map(e => e.entityId -> e).toMap
        val page = ts.site
          .pageOf(PagePath(List(ts.slug)))
          .flatMap(_.flatTraverse(_.served))
          .map(_.toList.flatMap(_.toList.map(_.renderer)))
        def install(d: Dashboard): IO[Unit] = ts.server
          .liveSlug(d.slug)
          .flatMap(_.install(RendererState.Ready(renderer(d))))
        def either(vs: (Dashboard, Dashboard), first: Boolean) =
          if (first) vs._1 else vs._2
        for {
          first <- page
          // A part missing would leave the property to the others.
          _ = assertEquals(
            first.size,
            1 + List(around, around.flatMap(_.holder)).flatten.size
          )
          // A refresh, the reference, opens a start again, which the live
          // page never follows: an entity only a start reads stays still.
          startOnly = first
            .flatMap(_.vars.initialTransforms.values.map(_.entityId))
            .filterNot(id => first.exists(_.references(id)))
            .toSet
          ids = byId.keys
            .filter(id => first.exists(_.watchedEntities(id)) && !startOnly(id))
            .toVector
            .sorted
          reloads <- IO.ref(0)
          current <- IO.ref(
            byId.view.mapValues(e => Option(e.state)).toMap
          )
          // Deferred: traverse builds every step's IO before the first runs,
          // and a step reads the pages and the `up` flags the ones before it left.
          settled <- steps.traverse { step =>
            def action: IO[Unit] = step match
              case Step.Change(i, s) =>
                val id = ids(i % ids.size)
                val options = statesOf(id)
                val state = options(s % options.size)
                current.get.flatMap(m =>
                  IO.whenA(!m(id).contains(state))(
                    ts.record(byId(id).copy(state = state)) *>
                      current.update(_.updated(id, Some(state)))
                  )
                )
              case Step.Leave(i) =>
                val id = ids(i % ids.size)
                current.get.flatMap(m =>
                  IO.whenA(m(id).isDefined)(
                    ts.recordRemoval(id) *> current.update(_.updated(id, None))
                  )
                )
              case Step.Press(v, p) =>
                page.flatMap { rs =>
                  val options = drivable(viewers(v), rs)
                  IO.whenA(options.nonEmpty)(
                    viewers(v).post(options(p % options.size))
                  )
                }
              case Step.Drop(v)    => viewers(v).drop
              case Step.Lose(v, k) => viewers(v).breakNext(k)
              case Step.Connect(v) =>
                IO.unlessA(viewers(v).up)(viewers(v).connect)
              case Step.Forget =>
                FakeBrowser.forgetAll(ts, viewers.toList)
              case Step.Reload =>
                reloads.updateAndGet(_ + 1).flatMap { n =>
                  around match
                    case None    => install(either(variants, n % 2 == 0))
                    case Some(a) =>
                      val d = either(variants, n % 4 < 2)
                      val h = a.holder.map(either(_, n % 8 < 4))
                      val f = either(a.frame, n % 2 == 0)
                      install(f.copy(theme = d.theme)) *>
                        h.traverse_(h => install(inside(f)(h))) *>
                        install(inside(f :: h.toList*)(d))
                }
              case Step.Back(v)    => viewers(v).back
              case Step.Forward(v) => viewers(v).forward
            IO.defer(action) *> viewers.traverse_(_.deliver) *> IO.defer(
              viewers
                .filter(_.up)
                .traverse(_.check)
            )
          }
          _ <- viewers.traverse_(v => IO.defer(IO.unlessA(v.up)(v.connect)))
          _ <- viewers.traverse_(_.deliver)
          checked <- viewers.traverse(_.check)
        } yield Result.all(settled.flatten ++ checked)
      }
      .timeout(2.minutes)
      .unsafeRunSync()
}

object OracleHarness {

  /** A set in a set's member and an If in a member: not in
    * `FixtureEntries.all`, which would need snapshots and goldens for a shape
    * only the oracle reads.
    */
  val nested = FixtureEntries.Entry(
    "oracle-nested",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    q.from(dump.lights.all)
       |      .where(q.eq(q.stateProp, "on"))
       |      .render((l) -> (c.column) {
       |        children {
       |          c.entityCard(l)
       |          c.iff(dump.entities.binary_sensor_front_door.state.eq("on"))
       |            .then(c.title("Open"))
       |            .`else`(c.title("Shut"))
       |          q.from(List(dump.entities.light_kitchen, dump.entities.light_living_room))
       |            .where(q.eq(q.stateProp, "on"))
       |            .render((i) -> c.toggle(i))
       |            .build()
       |        }
       |      })
       |      .build()
       |  }
       |}
       |""".stripMargin
  )

  /** Signals of the viewer's own beside ones all share: a variable alone, with
    * a light's state, and on a card holding others, under two variables of one
    * name. No style over the light: Datastar puts back the first HTML's where
    * one comes out empty, as a removed light's does.
    */
  val viewerSignals = FixtureEntries.Entry(
    "oracle-viewer-signals",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |local mode = c.variable("mode")
       |local kitchen = dump.entities.light_kitchen
       |local chosen = c.chooser(c.select(mode).options(List("a", "b")), new {
       |  c.title("Read").cellStyle("--fh-mode", mode.value)
       |  c.title("Lit").cellClassWhen("fh-lit", q.any(List(mode.valueIs("a"), kitchen.state.eq("on"))))
       |  (c.column) { children { c.toggle(kitchen) } }.cellStyle("--fh-held", mode.value)
       |})
       |
       |card = (c.column) { children { chosen; chosen } }
       |""".stripMargin
  )

  /** What can raise where a light is unavailable: a member as it enters, one
    * card or several, bytes and signals, and a container around a live card.
    */
  val raising = FixtureEntries.Entry(
    "oracle-raising",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |local kitchen = dump.entities.light_kitchen
       |local living = dump.entities.light_living_room
       |local shown = q.from(dump.lights.all).where(q.ne(q.stateProp, "off"))
       |
       |card = (c.column) {
       |  children {
       |    shown.render((l) -> c.toggle(l)).build()
       |    shown.render((l) -> (c.column) { children { c.toggle(l); c.entityInfo(l) } }).build()
       |    c.entityInfo(living)
       |    (c.column) {
       |      children {
       |        c.toggle(living)
       |        c.iff(living.state.eq("on")).then(c.toggle(kitchen))
       |      }
       |    }.cellClassWhen("fh-lit", c.isOn(kitchen))
       |  }
       |}
       |""".stripMargin
  )

  /** Reads `mode` and `level` of the islands around it, in every way a node
    * can, and chooses the first: `c` only some of the site's builds take, and
    * `b` no window here does.
    */
  val reading = FixtureEntries.Entry(
    "oracle-reading",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-dashboard/providers/history.pkl" as h
       |import "@fh-home/dump.pkl" as dump
       |
       |local mode = c.variable("mode")
       |local level = c.variable("level")
       |local view = c.variable("view")
       |local kitchen = dump.entities.light_kitchen
       |
       |card = (c.column) {
       |  children {
       |    c.select(mode).options(List("a", "b", "c"))
       |    c.iff(mode.valueIs("a"))
       |      .then(c.toggle(kitchen))
       |      .elif(level.valueIs("2"))
       |      .then(c.title("Two"))
       |    c.iff(mode.valueIs("b"))
       |      .then(c.title("Mode b"))
       |      .elif(kitchen.state.eq("on"))
       |      .then(c.title("Lit"))
       |    q.from(dump.lights.all)
       |      .where(q.any(List(mode.valueIs("a"), q.eq(q.stateProp, "on"))))
       |      .render((e) -> c.toggle(e))
       |      .build()
       |    c.history.chart(dump.entities.sensor_outside_temp).window((p) ->
       |      p.history.chosen(mode, new Mapping { ["a"] = h.presets["1h"]; ["c"] = h.presets["7d"] }))
       |    c.chooser(c.select(view).options(List("1h", "7d")), new {
       |      c.history.chart(dump.entities.sensor_outside_temp).window((p) -> p.history.chosen(view, h.presets))
       |      c.iff(q.any(List(view.valueIs("7d"), level.valueIs("2")))).then(c.title("Either"))
       |    })
       |  }
       |}
       |""".stripMargin
  )

  /** A window picked by `a + '_' + b`, `a` opened at `x` though declared `y`:
    * `b` at 1 is taken only over the start, at 3 only over the declaration
    * (ed39c541).
    */
  val leaning = FixtureEntries.Entry(
    "oracle-leaning",
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/core/simple.pkl" as simpleMod
       |import "@fh-dashboard/providers/history.pkl" as h
       |import "@fh-home/dump.pkl" as dump
       |
       |local a = c.variable("a")
       |local b = c.variable("b")
       |local both = (a.value) {
       |  steps { new simpleMod.Cel { src = "value + '_' + b"; inputs = new Mapping { ["b"] = b.value } } }
       |}
       |local window = new h.Chosen {
       |  by = both
       |  cases {
       |    new h.Case { `is` = "y_2"; value = h.presets["1h"] }
       |    new h.Case { `is` = "x_2"; value = h.presets["24h"] }
       |    new h.Case { `is` = "x_1"; value = h.presets["7d"] }
       |    new h.Case { `is` = "y_3"; value = h.presets["30d"] }
       |  }
       |}
       |
       |card = (c.column) {
       |  vars {
       |    a.defaultingTo("y").withInitialTransform(dump.entities.light_kitchen, "value.state == 'on' ? 'x' : 'z'")
       |    b.defaultingTo("2")
       |  }
       |  children {
       |    c.select(a).options(List("x", "y", "z"))
       |    c.select(b).options(List("1", "2", "3"))
       |    c.history.chart(dump.entities.sensor_outside_temp).window(window)
       |    c.entityCard(dump.entities.sensor_outside_temp)
       |  }
       |}
       |""".stripMargin
  )
}
