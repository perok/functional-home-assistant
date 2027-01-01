package fh.view.runtime

import cats.effect.unsafe.implicits.global
import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.decide.{Painter, VarKey}
import fh.view.runtime.session.RendererState
import fh.view.model.NodeId
import fh.view.testkit.{FixtureEntries, HouseFixture}
import hedgehog.*

import scala.concurrent.duration.*

import OracleHarness.{leaning, nested}

/** Runs written down: what a property found, or reaches only in some seeds. */
class OracleSuite extends OracleHarness {

  /** The run that found it, kept because the properties reach it only in some
    * seeds: a repaint's seed whose text the element already carries is not
    * applied again (the bundle's morph sets only an attribute that differs), so
    * a page that missed the frames kept the value they left.
    */
  test("a forgotten page gets back a value that returned to its seed") {
    val e = FixtureEntries.taps
    val kitchen = e.entities.find(_.entityId == "light.kitchen").get
    val r = served(build(e), e, 1)
      .use { (ts, viewers) =>
        val a = viewers(0)
        for {
          _ <- ts.record(kitchen.copy(state = "off")) *> a.deliver
          _ <- FakeBrowser.forgetAll(ts, List(a))
          _ <- ts.record(kitchen.copy(state = "on"))
          _ <- a.connect *> a.deliver
          r <- a.check
        } yield r
      }
      .timeout(1.minute)
      .unsafeRunSync()
    // Thrown: this suite's `assert` is hedgehog's, which returns a Result.
    r match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** The shape a random run reaches rarely: one viewer on `b`, another left on
    * `a`, and the light that only `b`'s case reads moving both ways. A frame
    * the recorder missed for `b` leaves its page on the case it left.
    */
  test("viewer-decisions: a viewer's case follows a light the other ignores") {
    val e = FixtureEntries.viewerDecisions
    val kitchen = e.entities.find(_.entityId == "light.kitchen").get
    val mode = VarKey(NodeId.derived("c_0"), "mode")
    val r = served(build(e), e, 2)
      .use { (ts, viewers) =>
        val (a, b) = (viewers(0), viewers(1))
        for {
          _ <- b.choose(mode, Some("b")) *> b.deliver
          _ <- ts.record(kitchen.copy(state = "off")) *> a.deliver *> b.deliver
          off <- (a.check, b.check).mapN(_.and(_))
          _ <- ts.record(kitchen.copy(state = "on")) *> a.deliver *> b.deliver
          on <- (a.check, b.check).mapN(_.and(_))
        } yield off.and(on)
      }
      .timeout(1.minute)
      .unsafeRunSync()
    r match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A member only `a`'s values keep: its viewer goes to `b` and back while the
    * light inside it changes, and the page it returns to is the current one.
    */
  test("viewer-decisions: a member one viewer's values drop returns current") {
    val e = FixtureEntries.viewerDecisions
    val hall = e.entities.find(_.entityId == "light.hall").get
    val mode = VarKey(NodeId.derived("c_0"), "mode")
    val r = served(build(e), e, 1)
      .use { (ts, viewers) =>
        val v = viewers(0)
        for {
          _ <- v.choose(mode, Some("b")) *> v.deliver
          away <- v.check
          _ <- ts.record(hall.copy(state = "on")) *> v.deliver
          still <- v.check
          _ <- v.choose(mode, Some("a")) *> v.deliver
          back <- v.check
        } yield away.and(still).and(back)
      }
      .timeout(1.minute)
      .unsafeRunSync()
    r match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** An order key reading `mode` and a light: one change reorders `a`'s list
    * and `b`'s each its own way, and each live page is the fresh one.
    */
  test("viewer-decisions: a light reorders each viewer's list its own way") {
    val e = FixtureEntries.viewerDecisions
    val desk = e.entities.find(_.entityId == "light.desk").get
    val mode = VarKey(NodeId.derived("c_0"), "mode")
    val r = served(build(e), e, 2)
      .use { (ts, viewers) =>
        val (a, b) = (viewers(0), viewers(1))
        for {
          _ <- b.choose(mode, Some("b")) *> b.deliver
          _ <- ts.record(desk.copy(state = "on")) *> a.deliver *> b.deliver
          on <- (a.check, b.check).mapN(_.and(_))
          _ <- ts.record(desk.copy(state = "off")) *> a.deliver *> b.deliver
          off <- (a.check, b.check).mapN(_.and(_))
        } yield on.and(off)
      }
      .timeout(1.minute)
      .unsafeRunSync()
    r match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A popup opened while the stream is down sends nothing; the reconnect must
    * keep it, or the dialog stays on screen with the variable empty.
    */
  test(
    "taps: a popup opened while the stream was down survives the reconnect"
  ) {
    val e = FixtureEntries.taps
    run(unswapped(e), e, List(Step.Drop(1), Step.Press(1, 1))) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A press on a page a reload swapped, while down, repaints into no stream;
    * the porch changing after it reaches the page only through the reconnect's
    * opening.
    */
  test(
    "viewer-decisions: a reconnect after a swap sends what changed since"
  ) {
    val e = FixtureEntries.viewerDecisions
    run(
      variants(e),
      e,
      List(Step.Drop(0), Step.Reload, Step.Press(0, 0), Step.Change(4, 1))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** Back on a page a reload replaced while its stream was down: refused, the
    * swap's repaint showed the session's popup the URL had already closed.
    */
  test("taps: Back while down, after a reload, closes the popup") {
    val e = FixtureEntries.taps
    run(
      variants(e),
      e,
      List(Step.Press(0, 2), Step.Drop(0), Step.Reload, Step.Back(0))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** Back while down: its batch is never sent, so the opening owes what it
    * changed.
    */
  test("taps: Back while down, then reconnect") {
    val e = FixtureEntries.taps
    run(
      variants(e),
      e,
      List(Step.Press(0, 2), Step.Drop(0), Step.Back(0))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A choice whose batch breaks part way: its host is owed again whole. */
  test("branches: a press lost in flight converges") {
    val e = FixtureEntries.branches
    (0 to 2).foreach { applied =>
      run(
        unswapped(e),
        e,
        List(Step.Lose(0, applied), Step.Press(0, 1), Step.Connect(0))
      ) match
        case Result.Success => ()
        case failure        => throw AssertionError(failure.toString)
    }
  }

  /** A pull whose batch breaks part way, a member moving in it. */
  test("sets: a tick lost in flight converges") {
    val e = FixtureEntries.sets
    (0 to 2).foreach { applied =>
      run(
        unswapped(e),
        e,
        List(Step.Lose(0, applied), Step.Change(0, 1), Step.Connect(0))
      ) match
        case Result.Success => ()
        case failure        => throw AssertionError(failure.toString)
    }
  }

  /** CI's seed 326004596235: a choice's commit, which carries no number, lost
    * in flight, then a light moving. Nothing numbered was lost, so the resume
    * is a live send and places the member that moved: not a repeat.
    */
  test("viewer-decisions: a commit lost in flight is no lost send") {
    val e = FixtureEntries.viewerDecisions
    run(
      variants(e),
      e,
      List(Step.Lose(1, 0), Step.Press(1, 0), Step.Change(5, 1))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** Part of a batch applied, then the change undone: the page has what the
    * server's record says left again, so a member placed over it would double.
    */
  test("there and back over a half-applied batch converges") {
    for
      e <- List(FixtureEntries.branches, FixtureEntries.sets)
      applied <- 1 to 2
      entity <- 0 to 1
    do
      run(
        unswapped(e),
        e,
        List(
          Step.Lose(0, applied),
          Step.Change(entity, 1),
          Step.Change(entity, 0)
        )
      ) match
        case Result.Success => ()
        case failure        => throw AssertionError(failure.toString)
  }

  /** Back on a page whose session is forgotten: the browser has moved the URL
    * off the popup, and the session the reconnect makes takes the URL, not the
    * page's committed choices, which still name the popup.
    */
  /** The run CI found: a popup's fill reaches the page, the stream dies before
    * the commit behind it, and the session is forgotten. The page echoes no
    * popup and an old number, so only resending what each variable decides
    * closes the dialog on screen.
    */
  test("taps: a press's fill without its commit, then forgotten, converges") {
    val e = FixtureEntries.taps
    run(
      variants(e),
      e,
      List(Step.Lose(1, 1), Step.Press(1, 4), Step.Forget)
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  test("taps: Back on a forgotten page ends at its URL") {
    val e = FixtureEntries.taps
    run(
      unswapped(e),
      e,
      List(Step.Press(0, 1), Step.Forget, Step.Back(0))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** Back while the stream is down: the server commits the closed popup, the
    * commit waits for the stream, and the session is forgotten before it comes.
    * The page's committed signal still names the popup; its URL does not, and
    * the reconnect adopted the signal.
    */
  test("taps: Back while down, then forgotten, keeps the popup closed") {
    val e = FixtureEntries.taps
    run(
      unswapped(e),
      e,
      List(Step.Press(0, 2), Step.Drop(0), Step.Back(0), Step.Forget)
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** CI's seed 275756588347 (#806): Back while down closes the colour wheel,
    * then a press before the reconnect; the page kept the dialog open.
    */
  test("light-controls: Back while down, then a press, closes the popup") {
    val e = FixtureEntries.lightControls
    run(
      variants(e),
      e,
      List(Step.Press(1, 13), Step.Drop(1), Step.Back(1), Step.Press(1, 6))
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** Nothing is settled until Back's answer, which names its post's token: a
    * fake browser that dropped the header left the URL on the closed popup.
    */
  test("taps: Back from an open popup moves the URL with it") {
    val e = FixtureEntries.taps
    run(variants(e), e, List(Step.Press(0, 2), Step.Back(0))) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A tab pressed while the stream is down commits into a session that is then
    * forgotten, so the reconnect carries the old tab: an ask nothing would ever
    * answer stayed lit over the panel the page showed.
    */
  test("branches: a connect ends an ask its forgotten session never answered") {
    val e = FixtureEntries.branches
    run(
      unswapped(e),
      e,
      List(Step.Drop(1), Step.Press(1, 1), Step.Forget)
    ) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** A page forgotten while the other viewer is on `b`, where the hall is not
    * shown: its going unavailable is logged for nobody, so the reconnect's
    * sweep is all that can send it. The sweep took only the chosen cases and
    * missed the page's own container, the set's host in it.
    */
  test("viewer-decisions: a reconnect sweeps the page's own container") {
    val e = FixtureEntries.viewerDecisions
    val steps =
      List(Step.Forget, Step.Connect(0), Step.Press(0, 1), Step.Change(2, 2))
    run(unswapped(e), e, steps) match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** The swap a random run reaches rarely: a viewer on the tab the new
    * dashboard lacks, and the edit installed under it.
    */
  test("a reload drops the tab a viewer is on") {
    val e = FixtureEntries.sets
    val (a, b) = variants(e)
    val r = served(a, e, 1)
      .use { (ts, viewers) =>
        val v = viewers(0)
        for {
          live <- ts.server.liveSlug(ts.slug)
          tab <- live.renderer.get.map(
            _.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get
          )
          _ <- v.choose(tab, Some("1")) *> v.deliver
          _ <- live.install(RendererState.Ready(TestRenderer(b)))
          _ <- v.deliver
          r <- v.check
        } yield r
      }
      .timeout(1.minute)
      .unsafeRunSync()
    r match
      case Result.Success => ()
      case failure        => throw AssertionError(failure.toString)
  }

  /** `b` at 1 through each way a choice arrives, `a` opened at `x`: each is
    * checked over the start, so each keeps it. A refresh refuses a choice the
    * press refused too, so the properties above cannot see one refused wrongly.
    */
  private val b = VarKey(NodeId.derived("c"), "b")
  private val popups = VarKey(NodeId.derived("root"), "popups")

  private def keepsB(arrive: (TestDashboard, FakeBrowser) => IO[Unit]): Unit = {
    val held = served(build(leaning), leaning, 1)
      .use { (ts, viewers) =>
        arrive(ts, viewers(0)) *> ts.sessions
          .get(viewers(0).conn)
          .flatMap(_.traverse(_.state))
          .map(_.flatMap(_.innermost.vars.get(b)))
      }
      .timeout(1.minute)
      .unsafeRunSync()
    if (!held.contains("1")) throw AssertionError(s"b held $held, not 1")
  }

  test("leaning: a press taken only over its start is kept") {
    keepsB((_, v) => v.choose(b, Some("1")) *> v.deliver)
  }

  test("leaning: a link taken only over its start is kept") {
    val held = served(build(leaning), leaning, 0)
      .use((ts, _) =>
        ts.viewer("?v.c.b=1").flatMap(v => v.session.state <* v.leave)
      )
      .timeout(1.minute)
      .unsafeRunSync()
      .innermost
      .vars
      .get(b)
    if (!held.contains("1")) throw AssertionError(s"b held $held, not 1")
  }

  test("leaning: a reload keeps a choice taken only over its start") {
    keepsB((ts, v) =>
      v.choose(b, Some("1")) *> v.deliver *>
        ts.server
          .liveSlug(ts.slug)
          .flatMap(
            _.install(
              RendererState.Ready(TestRenderer(build(leaning)))
            )
          ) *> v.deliver
    )
  }

  test("leaning: Back to a choice taken only over its start keeps it") {
    keepsB((_, v) =>
      v.choose(b, Some("1")) *> v.deliver *>
        v.choose(popups, Some("moreinfo_sensor_outside_temp")) *> v.deliver *>
        v.back *> v.deliver
    )
  }

  /** What painted `v`'s page: a resume leaves it, a repaint replaces it. */
  private def painter(ts: TestDashboard, v: FakeBrowser): IO[Option[Painter]] =
    ts.sessions
      .get(v.conn)
      .flatMap(_.traverse(_.state.map(_.innermost.painter)))

  private def unrepainted(
      ts: TestDashboard,
      viewers: Vector[FakeBrowser]
  )(steps: IO[Unit]): IO[Result] =
    for {
      before <- viewers.traverse(painter(ts, _))
      _ <- steps
      after <- viewers.traverse(painter(ts, _))
      pages <- viewers.traverse(_.check)
    } yield Result
      .all(pages.toList)
      .and(Result.assert(after == before).log(s"repainted: $before -> $after"))

  private def holds(r: Result): Unit = r match
    case Result.Success => ()
    case failure        => throw AssertionError(failure.toString)

  // Plan principles 2 and 3: "shown" is asked by the session when it reads, so
  // none of these needs a repaint to converge.

  test("a change on a hidden tab lands while the viewer opens that tab") {
    val e = FixtureEntries.branches
    holds(
      served(build(e), e, 1)
        .use { (ts, viewers) =>
          val v = viewers(0)
          for {
            live <- ts.server.liveSlug(ts.slug)
            tab <- live.renderer.get.map(
              _.rendererOf.get.vars.defaults.keys.find(_.name == "tab").get
            )
            _ <- v.choose(tab, Some("1")) *> v.deliver
            r <- unrepainted(ts, viewers)(
              ts.record(HouseFixture.kitchenLight.copy(state = "off")) *>
                v.choose(tab, Some("0")) *> v.deliver
            )
          } yield r
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }

  test("a reconnect after a stretch no stream watched resumes") {
    val e = FixtureEntries.sets
    holds(
      served(build(e), e, 2)
        .use { (ts, viewers) =>
          unrepainted(ts, viewers)(
            viewers.traverse_(_.drop) *>
              ts.record(HouseFixture.kitchenLight.copy(state = "off")) *>
              ts.record(HouseFixture.livingRoomLight.copy(state = "on")) *>
              viewers.traverse_(v => v.connect *> v.deliver)
          )
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }

  /** Whether `v`'s page was painted at or before `n`: a resume keeps the page's
    * own number, a repaint takes the head's.
    */
  private def paintedBy(
      ts: TestDashboard,
      v: FakeBrowser,
      n: Long
  ): IO[Result] =
    painter(ts, v).map { p =>
      Result
        .assert(p.exists {
          case Painter.By(_, at) => at.store <= n
          case _                 => false
        })
        .log(s"painter $p, against $n")
    }

  test("a page whose session was forgotten resumes from the shared log") {
    val e = FixtureEntries.sets
    holds(
      served(build(e), e, 2)
        .use { (ts, viewers) =>
          for {
            _ <- FakeBrowser.forgetAll(ts, viewers.toList)
            before <- ts.store.current.map(_.version)
            _ <- ts.record(HouseFixture.kitchenLight.copy(state = "off"))
            _ <- ts.record(HouseFixture.livingRoomLight.copy(state = "on"))
            _ <- viewers.traverse_(v => v.connect *> v.deliver)
            resumed <- viewers.traverse(paintedBy(ts, _, before))
            pages <- viewers.traverse(_.check)
          } yield Result.all((resumed ++ pages).toList)
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }

  test("a page whose session was forgotten repaints under a new renderer") {
    val e = FixtureEntries.sets
    holds(
      served(build(e), e, 1)
        .use { (ts, viewers) =>
          val v = viewers(0)
          val renderer = TestRenderer(build(e))
          for {
            _ <- FakeBrowser.forgetAll(ts, viewers.toList)
            live <- ts.server.liveSlug(ts.slug)
            _ <- live.install(RendererState.Ready(renderer))
            _ <- v.connect *> v.deliver
            p <- painter(ts, v)
            page <- v.check
          } yield page.and(
            Result
              .assert(p.exists {
                case Painter.By(s, _) => s eq renderer.generation
                case _                => false
              })
              .log(s"painter $p, not the new renderer")
          )
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }

  test("a member that leaves and comes back between two pulls converges") {
    val kitchen = HouseFixture.kitchenLight
    holds(
      served(build(nested), nested, 1)
        .use { (ts, viewers) =>
          unrepainted(ts, viewers)(
            ts.record(kitchen.copy(state = "off")) *>
              ts.record(HouseFixture.frontDoor.copy(state = "on")) *>
              ts.record(kitchen) *> viewers.traverse_(_.deliver)
          )
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }

  test("a pick that flips away and back between two pulls converges") {
    val e = FixtureEntries.branches
    val kitchen = HouseFixture.kitchenLight
    holds(
      served(build(e), e, 1)
        .use { (ts, viewers) =>
          unrepainted(ts, viewers)(
            ts.record(kitchen.copy(state = "off")) *>
              ts.record(kitchen.copy(state = "on")) *>
              viewers.traverse_(_.deliver)
          )
        }
        .timeout(1.minute)
        .unsafeRunSync()
    )
  }
}
