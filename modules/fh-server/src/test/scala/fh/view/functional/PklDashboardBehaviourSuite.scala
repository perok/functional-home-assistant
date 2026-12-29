package fh.view.functional

import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.TestServer
import io.circe.Json
import fh.view.testkit.{FixtureEntity, HouseFixture}

import scala.concurrent.duration.*

/** The Tier-A capstone (ADR 0009): [[DashboardBehaviourSuite]]'s behaviour, but
  * from a real Pkl entry through `TestServer.fromWorkspace`, the sequence
  * production's `run` uses. The dump is fetched from the fake's
  * `render_template`, and it and the seeded state come from one
  * [[FixtureEntity]] set, so they cannot drift.
  */
class PklDashboardBehaviourSuite extends DumpOnTimeout {

  /** The entry's entities, the fake's seed and the source of its dump. */
  private val entities: List[FixtureEntity] =
    List(HouseFixture.outsideTemp, HouseFixture.kitchenLight)

  private val entrySource =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |title = "Fixture Home"
       |
       |card = (c.column) {
       |  children {
       |    c.title("Fixture Home")
       |    c.entityCard(dump.entities.${HouseFixture.outsideTemp.dumpKey})
       |    c.entityCard(dump.entities.${HouseFixture.kitchenLight.dumpKey})
       |    c.button("Elsewhere", c.view.navigate("other"))
       |  }
       |}
       |""".stripMargin

  /** The one node with two guarded elements, so the button's `_<id>__busy` and
    * the input's `_<id>__busy_change` must never collide.
    */
  private val sliderEntry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
       |      end { c.pill(c.tap.call(c.tap.service("light/toggle"), dump.entities.${HouseFixture.kitchenLight.dumpKey})).icon("mdi:power") }
       |    }
       |  }
       |}
       |""".stripMargin

  private def withServer[A](f: TestServer => IO[A]): IO[A] =
    TestServer
      .fromWorkspace(
        "fixture-home",
        entrySource,
        entities,
        others = List("other" -> sliderEntry)
      )
      .use(f)
      .timeout(60.seconds)

  test("a Pkl-built dashboard renders the seeded live state") {
    withServer(_.page()).map { html =>
      assert(html.contains("Outside Temperature"), clue = html)
      assert(html.contains("12.4"), clue = html)
      assert(html.contains("°C"), clue = html)
      assert(html.contains("Kitchen"), clue = html)
      assert(html.contains(">on<"), clue = html)
    }
  }

  test("a link to the dashboard being served is marked current, and no other") {
    // The module cannot know its slug, so the mark is the renderer's answer:
    // the same entry under two slugs marks a different link each time.
    val nav =
      """amends "@fh-dashboard/entry.pkl"
        |
        |import "@fh-dashboard/components.pkl" as c
        |
        |card = (c.column) {
        |  children {
        |    c.button("Home", c.view.navigate("home"))
        |    c.pill(c.view.navigate("kitchen")).label("Kitchen")
        |  }
        |}
        |""".stripMargin
    def marked(slug: String): IO[List[String]] =
      TestServer
        .fromWorkspace(
          slug,
          nav,
          entities,
          others = List("home", "kitchen").filter(_ != slug).map(_ -> nav)
        )
        .use(_.page())
        .timeout(60.seconds)
        .map { html =>
          """<a class="fh-cell [^"]*fh-current-dashboard[^"]*" id="[^"]+" href="d/(\w+)" aria-current="page" data-class:fh-current-dashboard="[^"]*" data-attr:aria-current="[^"]*" data-on:click="fhNavigate\('d/\1'[^"]*">""".r
            .findAllMatchIn(html)
            .map(_.group(1))
            .toList
        }
    (marked("home"), marked("kitchen")).mapN { (home, kitchen) =>
      assertEquals(home, List("home"))
      assertEquals(kitchen, List("kitchen"))
    }
  }

  test("a navigating button reaches the browser as a real link") {
    withServer(_.page()).map { html =>
      // ADR 0002 end to end: c.navigate ships as an anchor with a relative href
      // against <base href>, which works before Datastar loads, and a click
      // that repaints in place once it has. Its size is BeerCSS's own class,
      // through the theme's class rules.
      assert(
        ("""<a class="fh-cell fh-button button fh-press large  " id="[^"]+" href="d/other" """ +
          """data-class:fh-current-dashboard="[^"]*" data-attr:aria-current="[^"]*" """ +
          """data-on:click="fhNavigate\('d/other', evt, \$conn, \$_nav\) && \(\$_var_page__page_path__pending = 'other'\)">""" +
          """<span class="fh-text"><span class="fh-text-run">Elsewhere</span></span></a>""").r
          .findFirstIn(html)
          .nonEmpty,
        clue = html
      )
    }
  }

  test(
    "a guarded tap renders its busy guard, indicator and class; unguarded taps do not"
  ) {
    withServer(_.page()).map { html =>
      // The default service tap is guarded (ADR 0016; `tap.pkl`'s
      // `pressAttrs`): a no-op click while in flight, `data-fh-tap` keeping
      // `_<id>__busy`, and `fh-disabled` plus `fh-loading` on the same
      // signal.
      assert(html.contains("data-fh-tap=\"fixture_home_c_2\""), clue = html)
      assert(
        html.contains(
          "data-class:fh-disabled=\"$_fixture_home_c_2__busy || $_e.light.kitchen."
        ),
        clue = html
      )
      assert(
        html.contains("data-class:fh-loading=\"$_fixture_home_c_2__busy\""),
        clue = html
      )
      // Neither guard subsumes the other: busy is this tap's POST in flight,
      // tapDisabled is an entity state that refuses the press.
      assert(
        html.contains(
          "data-on:click=\"$_fixture_home_c_2__busy ? '' : $_e.light.kitchen."
        ),
        clue = html
      )
      assert(
        raw"""\? '' : @post\('sse/call/fixture-home/[0-9a-f]{16}\?node=fixture_home_c_2'""".r
          .findFirstIn(html)
          .isDefined,
        clue = html
      )
      // The busy signal is created client-side by `data-fh-tap`, so only a
      // payload, which the bundle sends in place of the signals, keeps it out
      // of the request body. Sent once: no retry posts a stale press.
      assert(
        html.contains(
          "{retryMaxCount: 0, payload: {conn: $conn, posted: {}, seen: {} } })"
        ),
        clue = html
      )
      // A more-info tap is guarded too: the choice answers once the popup's
      // fetches have resolved, and a chart's fetch is a wait (issue #412).
      assert(html.contains("data-fh-tap=\"fixture_home_c_1\""), clue = html)
      assert(
        html.contains("data-on:click=\"$_fixture_home_c_1__busy"),
        clue = html
      )
      // A navigate repaints or loads the page: nothing to guard.
      assert(!html.contains("data-fh-tap=\"fixture_home_c_3\""), clue = html)
    }
  }

  test("a live title, label and icon move as signals, buttons beside or not") {
    val key = HouseFixture.kitchenLight.dumpKey
    val entry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |local lamp = dump.entities.$key
         |card = (c.column) {
         |  children {
         |    c.title(c.exprOf(lamp, "'Bare ' + value.state"))
         |    (c.title(c.exprOf(lamp, "'Head ' + value.state"))) { end { c.tap.toggle(lamp) } }
         |    c.label(c.exprOf(lamp, "'Label ' + value.state"))
         |    c.entityCard(lamp).icon(c.expr("value.state == 'on' ? 'mdi:fan' : 'mdi:fan-off'"))
         |  }
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-live", entry, entities)
      .use { ts =>
        for {
          html <- ts.page()
          sent <- ts.sentAfter(
            ts.change(HouseFixture.kitchenLight.entityId, "off")
          )
        } yield {
          List("Bare on", "Head on", "Label on", "mdi mdi-fan\"")
            .foreach(s => assert(html.contains(s), clue = s -> html))
          List("Bare off", "Head off", "Label off", "mdi mdi-fan-off")
            .foreach(s => assert(sent.contains(s), clue = s -> sent))
          assert(!sent.contains("<h2"), clue = sent)
        }
      }
      .timeout(60.seconds)
  }

  private val refusal = s"$$_e.${HouseFixture.kitchenLight.entityId}."

  test("a slider's value commit carries its own guarded, disabled input") {
    TestServer
      .fromWorkspace("fixture-slider", sliderEntry, entities)
      .use { ts =>
        ts.page().map { html =>
          // The range input commits on `change`, so it owns
          // `_<id>__busy_change` (`tap.pkl`'s `busyGuardChange` and friends),
          // ORed with the refusal: the signal reading whether the light is
          // unavailable, named by what it reads (hash elided).
          assert(
            html.contains("data-fh-tap=\"fixture_slider_c_0_head_0 change\""),
            clue = html
          )
          assert(
            html.contains(
              s"data-attr:disabled=\"$$_fixture_slider_c_0_head_0__busy_change || $refusal"
            ),
            clue = html
          )
          assert(
            html.contains(s"data-on:change=\"$refusal") && html.contains(
              s"? '' : $$_fixture_slider_c_0_head_0__busy_change ? '' : @post('sse/call/fixture-slider/"
            ),
            clue = html
          )
          // The busy look rides the track wrapper and the head badge; the input
          // itself is frozen through `data-attr:disabled` instead.
          assert(
            html
              .contains(
                s"data-class:fh-disabled=\"$$_fixture_slider_c_0_head_0__busy_change || $refusal"
              ),
            clue = html
          )
          assert(
            html
              .contains(
                "data-class:fh-loading=\"$_fixture_slider_c_0_head_0__busy_change\""
              ),
            clue = html
          )
          assert(
            html.contains(
              s"class=\"fh-badge fh-icon-shape fh-slider-icon fh-onoff\" data-class:fh-disabled=\"$$_fixture_slider_c_0_head_0__busy_change || $refusal"
            ),
            clue = html
          )
          // The power button is its own node (#151), so it cannot share the
          // commit's signal: a shared name would let one element's `finished`
          // clear the other's busy.
          val node = "fixture_slider_c_0_head_0_actions_0"
          val button = s"_${node}__busy"
          assert(html.contains(s"""data-fh-tap="$node""""), clue = html)
          assert(
            html.contains(s"""data-on:click="$$$button ? '' : """),
            clue = html
          )
          assert(
            html.contains(s"""data-class:fh-disabled="$$$button || """),
            clue = html
          )
          assert(
            html.contains(s"""data-class:fh-loading="$$$button""""),
            clue = html
          )
          // They differ in the node, so neither name is a prefix of the other.
          assert(
            !button.startsWith("_fixture_slider_c_0_head_0__busy"),
            clue = button
          )
        }
      }
      .timeout(60.seconds)
  }

  test(
    "busyVisual = false drops the busy look but keeps the guard and the freeze"
  ) {
    // The opt-out removes only the look. The guard, indicator and freeze must
    // stay byte-identical, or a fast control would lose its anti-spam when it
    // stopped dimming.
    val buttonEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    c.button("Toggle", (c.tap.call(c.tap.service("light/toggle"), dump.entities.${HouseFixture.kitchenLight.dumpKey})) { busyVisual = false })
         |  }
         |}
         |""".stripMargin
    val quietSliderEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
         |      busyVisual = false
         |    }
         |  }
         |}
         |""".stripMargin
    for {
      _ <- TestServer
        .fromWorkspace("fixture-quiet-button", buttonEntry, entities)
        .use { ts =>
          ts.page().map { html =>
            assert(
              html.contains("data-fh-tap=\"fixture_quiet_button_c_0\""),
              clue = html
            )
            assert(
              html.contains(
                "data-on:click=\"$_fixture_quiet_button_c_0__busy ? '' : "
              ),
              clue = html
            )
            assert(
              !html.contains(
                "data-class:fh-disabled=\"$_fixture_quiet_button_c_0__busy"
              ),
              clue = html
            )
            assert(!html.contains("data-class:fh-loading"), clue = html)
          }
        }
        .timeout(60.seconds)
      _ <- TestServer
        .fromWorkspace("fixture-quiet-slider", quietSliderEntry, entities)
        .use { ts =>
          ts.page().map { html =>
            assert(
              html.contains(
                "data-fh-tap=\"fixture_quiet_slider_c_0_head_0 change\""
              ),
              clue = html
            )
            assert(
              html.contains(
                s"data-attr:disabled=\"$$_fixture_quiet_slider_c_0_head_0__busy_change || $refusal"
              ),
              clue = html
            )
            assert(
              html.contains(s"data-on:change=\"$refusal") && html.contains(
                s"? '' : $$_fixture_quiet_slider_c_0_head_0__busy_change ? '' : @post('sse/call/fixture-quiet-slider/"
              ),
              clue = html
            )
            assert(
              !html.contains(
                "data-class:fh-disabled=\"$_fixture_quiet_slider_c_0__busy"
              ),
              clue = html
            )
            assert(!html.contains("data-class:fh-loading"), clue = html)
          }
        }
        .timeout(60.seconds)
    } yield ()
  }

  test("a state change streams a fragment through the Pkl-built dashboard") {
    withServer { ts =>
      ts.sentAfter(ts.frame(HouseFixture.outsideTemp.copy(state = "13.1")))
        .map(sent => assert(sent.contains("13.1"), clue = sent))
    }
  }

  // Tabs inside a conditional branch: state chooses the branch for every
  // viewer, the client chooses the tab. The fixture suites build this by hand,
  // which let a first-paint break through the real `Tabs`/`If` cards slip past
  // them.

  private val light = HouseFixture.kitchenLight // on
  private val temp = HouseFixture.outsideTemp
  private val other = HouseFixture.livingRoomLight

  private val branchEntities: List[FixtureEntity] = List(light, temp, other)

  /** `pkl-if`'s shape, minimised. */
  private val branchEntry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.title("Branch")
       |    c
       |      .iff(q.entity(dump.entities.${light.dumpKey}).stateIs("on"))
       |      .then((c.column) {
       |        children {
       |          c.title("Light is on")
       |          (c.tabs) {
       |            tabs {
       |              ["Lights"] {
       |                c.entityCard(dump.entities.${other.dumpKey})
       |              }
       |              ["Sensors"] {
       |                c.entityCard(dump.entities.${temp.dumpKey})
       |              }
       |            }
       |          }
       |        }
       |      })
       |      .`else`(c.title("Light is off"))
       |  }
       |}
       |""".stripMargin

  private def withBranchServer[A](f: TestServer => IO[A]): IO[A] =
    TestServer
      .fromWorkspace("branch-tabs", branchEntry, branchEntities)
      .use(f)
      .timeout(60.seconds)

  /** Three branches over two lights: the first condition to hold shows, so both
    * on is the first branch.
    */
  private val chainEntry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c
       |      .iff(q.entity(dump.entities.${light.dumpKey}).stateIs("on"))
       |      .then(c.title("Branch one"))
       |      .elif(q.entity(dump.entities.${other.dumpKey}).stateIs("on"))
       |      .then(c.title("Branch two"))
       |      .`else`(c.title("Branch neither"))
       |  }
       |}
       |""".stripMargin

  test("an elif chain shows the first branch whose condition holds") {
    TestServer
      .fromWorkspace("elif-chain", chainEntry, List(light, other))
      .use { ts =>
        def shown: IO[List[String]] =
          ts.page().map { html =>
            List("Branch one", "Branch two", "Branch neither")
              .filter(html.contains)
          }
        // No client is connected, so the frame is recorded and not pulled: the
        // page is each branch's first paint.
        def set(a: String, b: String): IO[Unit] =
          ts.record(light.copy(state = a), other.copy(state = b))
        for {
          both <- set("on", "on") *> shown
          second <- set("off", "on") *> shown
          neither <- set("off", "off") *> shown
          first <- set("on", "off") *> shown
        } yield {
          assertEquals(both, List("Branch one"))
          assertEquals(second, List("Branch two"))
          assertEquals(neither, List("Branch neither"))
          assertEquals(first, List("Branch one"))
        }
      }
      .timeout(60.seconds)
  }

  test("first paint: the branch's tab panel carries its content") {
    withBranchServer(_.page()).map { html =>
      assert(html.contains("Light is on"), clue = html)
      assert(html.contains("Lights"), clue = html)
      assert(html.contains("Sensors"), clue = html)
      // The selected panel is not empty: before any script runs, an empty host
      // is a blank dashboard.
      assert(html.contains("Living Room"), clue = html)
      assert(!html.contains("Outside Temperature"), clue = html)
    }
  }

  /** Written out because it is the contract: the pick's host, the
    * `v.<host>.tab` param and the renderer's node id are this one string, and
    * they have silently drifted apart.
    */
  private val tabsHost = "branch_tabs_c_1_branch_0_0_1"

  /** A connect carrying this viewer's committed tab, as a reconnect does
    * (`PageWire.SseInclude`): a stream opened with no page has no session to
    * hold the choice.
    */
  private def onTab(host: String, i: Int): String =
    "?datastar=" + java.net.URLEncoder.encode(
      s"""{"_var_${host}__tab":"$i"}""",
      "UTF-8"
    )

  private def flip(ts: TestServer): IO[Unit] =
    ts.change(light.entityId, "off") *> ts.frame(light)

  test("each tab is guarded on its own busy signal (issue #412)") {
    withBranchServer(_.page()).map { html =>
      val tabs =
        s"""<a [^>]*\\$$_var_${tabsHost}__tab__pending = '\\d'[^>]*>""".r
          .findAllIn(html)
          .toList
      assertEquals(tabs.size, 2, clue = html)
      // One signal per tab (ADR 0019): a shared one would let one tab's
      // answer clear another's guard.
      val signals = tabs.map { a =>
        val sig = """data-fh-tap="([A-Za-z0-9_]+)"""".r
          .findFirstMatchIn(a)
          .fold(fail("an unguarded tab", clues(a)))(m =>
            s"_${m.group(1)}__busy"
          )
        assert(a.contains(s"data-on:click=\"$$$sig ? '' : "), clue = a)
        assert(a.contains(s"data-class:fh-busy-after=\"$$${sig}_slow\""), a)
        sig
      }
      assertEquals(signals.distinct.size, 2, clue = signals)
    }
  }

  test("first paint on the second tab: that panel's content, not the default") {
    withBranchServer(_.page(s"?v.$tabsHost.tab=1")).map { html =>
      assert(html.contains("Outside Temperature"), clue = html)
      assert(!html.contains("Living Room"), clue = html)
    }
  }

  test("a flip re-reveals the client's OWN tab, not the group's default") {
    withBranchServer { ts =>
      // The branch is re-rendered for the slug with no client, so only the fill
      // can put this viewer's panel in it.
      ts.sentAfter(flip(ts), query = onTab(tabsHost, 1)).map { live =>
        // The branch and this viewer's panel arrive in one patch, so no frame
        // shows an empty tabs card. Not counted: how many flips land after
        // opening is timing.
        val branchPatch = live.linesIterator
          .filter(_.startsWith("elements "))
          .find(_.contains("Light is on"))
        assert(branchPatch.isDefined, clue = live)
        assert(
          branchPatch.exists(_.contains("Outside Temperature")),
          clue = ("the branch must arrive with this viewer's panel", live)
        )
        // The default tab's content must reach nothing this client was sent
        // after opening.
        assert(!live.contains("Living Room"), clue = live)
      }
    }
  }

  test("the OTHER client keeps the default tab across the same flip") {
    withBranchServer { ts =>
      ts.sentAfter(flip(ts)).map { live =>
        val branchPatch = live.linesIterator
          .filter(_.startsWith("elements "))
          .find(_.contains("Light is on"))
        assert(
          branchPatch.exists(_.contains("Living Room")),
          clue = ("the default tab's viewer gets ITS panel", live)
        )
        assert(!live.contains("Outside Temperature"), clue = live)
      }
    }
  }

  /** The tab's signals are the page shell's, so a re-revealed bar carries no
    * seed of them that could reset the highlight to another tab than the one
    * shown. Invisible to a content check, so asserted on the wire.
    */
  test("a re-revealed bar cannot reset THIS client's committed tab") {
    withBranchServer { ts =>
      ts.sentAfter(flip(ts), query = onTab(tabsHost, 1)).map { live =>
        assert(live.contains("Light is on"), clue = live)
        assert(!live.contains(s"_var_${tabsHost}__tab:"), clue = live)
        assert(!live.contains(s"ui_$tabsHost"), clue = live)
        // Nor of the pending ask, which the page shell seeds once.
        assert(!live.contains(s"_var_${tabsHost}__tab__pending:"), clue = live)
      }
    }
  }

  // Two tab bars side by side, one with a bar nested in its first panel, and a
  // chart in every branch. A chart is the expensive render (a recorder fetch),
  // so which sensors the recorder is asked for is which branches rendered.

  private val nestedX1 = HouseFixture.outsideTemp
  private val nestedX2 = HouseFixture.washerRemaining
  private val nestedY = HouseFixture.washerProgram

  private val nestedEntry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    (c.tabs) { tabs { ["A"] { c.title("a-one") } ["B"] { c.title("b-one") } } }
       |    (c.tabs) {
       |      tabs {
       |        ["X"] {
       |          (c.tabs) {
       |            tabs {
       |              ["X1"] { c.history.chart(dump.entities.${nestedX1.dumpKey}) }
       |              ["X2"] { c.history.chart(dump.entities.${nestedX2.dumpKey}) }
       |            }
       |          }
       |        }
       |        ["Y"] { c.history.chart(dump.entities.${nestedY.dumpKey}) }
       |      }
       |    }
       |  }
       |}
       |""".stripMargin

  /** The contract, written out as `tabsHost` is: the bars' ids, the inner one
    * inside the outer bar's first panel.
    */
  private val siblingBar = "nested_tabs_c_0"
  private val outerBar = "nested_tabs_c_1"
  private val innerBar = "nested_tabs_c_1_panel_0_0_0"

  private def withNestedServer[A](
      f: (TestServer, IO[Set[String]]) => IO[A]
  ): IO[A] =
    cats.effect.Ref[IO].of(Set.empty[String]).flatMap { asked =>
      TestServer
        .fromWorkspace(
          "nested-tabs",
          nestedEntry,
          List(nestedX1, nestedX2, nestedY),
          fh.view.testkit.FakeConfig(recorder =
            Some((from, _, entityId) =>
              asked
                .update(_ + entityId)
                .as(
                  List(api.homeassistant.ws.domain.HistoryPoint("1.0", from))
                )
            )
          )
        )
        .use(ts => f(ts, asked.getAndSet(Set.empty)))
        .timeout(60.seconds)
    }

  test("tab bars side by side and nested render only the branches chosen") {
    withNestedServer { (ts, asked) =>
      for {
        first <- ts.page()
        firstAsked <- asked
        linked <- ts.page(s"?v.$siblingBar.tab=1&v.$innerBar.tab=1")
        linkedAsked <- asked
        _ <- ts.page(s"?v.$outerBar.tab=1&v.$innerBar.tab=1")
        hiddenAsked <- asked
      } yield {
        assert(first.contains("a-one") && !first.contains("b-one"), first)
        assertEquals(firstAsked, Set(nestedX1.entityId))
        // Each bar is chosen on its own.
        assert(linked.contains("b-one") && !linked.contains("a-one"), linked)
        assertEquals(linkedAsked, Set(nestedX2.entityId))
        // A choice inside a panel that is not shown renders nothing.
        assertEquals(hiddenAsked, Set(nestedY.entityId))
      }
    }
  }

  test(
    "opening a tab renders that panel and no panel beside or inside another"
  ) {
    withNestedServer { (ts, asked) =>
      for {
        doc <- ts.load()
        _ <- asked
        y <- ts.choose(
          doc.conn,
          fh.view.runtime.decide
            .VarKey(fh.view.model.NodeId.derived(outerBar), "tab"),
          Some("1")
        )
        yAsked <- asked
      } yield {
        assertEquals(y._1, org.http4s.Status.NoContent)
        assertEquals(yAsked, Set(nestedY.entityId))
      }
    }
  }

  test("a window chooser over a tab bar redraws only the panel shown") {
    // The panels inherit the chooser's scope, so a choice reaches both charts,
    // but a write re-renders only what this viewer is shown: the hidden
    // panel's chart is fetched at the new window when it is opened, not
    // before.
    val chooserEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    (c.history.chooser) {
         |      children {
         |        (c.tabs) {
         |          tabs {
         |            ["T"] { c.history.chart(dump.entities.${nestedX1.dumpKey}).fromChooser() }
         |            ["H"] { c.history.chart(dump.entities.${nestedX2.dumpKey}).fromChooser() }
         |          }
         |        }
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    val (chooser, bar) = ("chooser_tabs_c_0", "chooser_tabs_c_0_0")
    cats.effect.Ref[IO].of(Set.empty[(String, Long)]).flatMap { log =>
      val asked = log.getAndSet(Set.empty)
      TestServer
        .fromWorkspace(
          "chooser-tabs",
          chooserEntry,
          List(nestedX1, nestedX2),
          fh.view.testkit.FakeConfig(recorder =
            Some((from, to, entityId) =>
              log
                .update(
                  _ + (entityId -> java.time.Duration.between(from, to).toHours)
                )
                .as(
                  List(api.homeassistant.ws.domain.HistoryPoint("1.0", from))
                )
            )
          )
        )
        .use { ts =>
          def choose(conn: String, declarer: String, name: String, v: String) =
            ts.choose(
              conn,
              fh.view.runtime.decide.VarKey(
                fh.view.model.NodeId.derived(declarer),
                name
              ),
              Some(v)
            )
          for {
            doc <- ts.load()
            loaded <- asked
            week <- choose(doc.conn, chooser, "window", "7d")
            chosen <- asked
            opened <- choose(doc.conn, bar, "tab", "1")
            revealed <- asked
          } yield {
            assertEquals(loaded, Set(nestedX1.entityId -> 24L))
            assertEquals(week._1, org.http4s.Status.NoContent)
            assertEquals(chosen, Set(nestedX1.entityId -> 168L))
            assertEquals(opened._1, org.http4s.Status.NoContent)
            assertEquals(revealed, Set(nestedX2.entityId -> 168L))
          }
        }
        .timeout(60.seconds)
    }
  }

  test("a slider on a light that only switches renders a button, not a range") {
    // One shared template renders two shapes (issue #128), which a Pkl test
    // cannot prove: the inverted section over an absent slot is mustache.java's
    // to evaluate.
    val plug = FixtureEntity(
      "light.plug",
      "on",
      Map(
        "friendly_name" -> Json.fromString("Plug"),
        "supported_color_modes" -> Json.arr(Json.fromString("onoff"))
      )
    )
    val plugEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    c.entitySlider(dump.entities.${plug.dumpKey}).value(c.its.percent)
         |  }
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-plug", plugEntry, List(plug))
      .use { ts =>
        ts.page().map { html =>
          assert(html.contains("class=\"fh-slider-toggle\""), clue = html)
          assert(!html.contains("type=\"range\""), clue = html)
          // The refusal's signal is named by a hash of what it reads.
          assert(
            (raw"""data-on:click="\$$_fixture_plug_c_0_head_0__busy_change \? '' : """ +
              raw"""\$$_e\.light\.plug\.t[0-9a-f]{8} \? '' : """ +
              raw"""@post\('sse/call/fixture-plug/[0-9a-f]{16}\?node=fixture_plug_c_0_head_0'""").r
              .findFirstIn(html)
              .isDefined,
            clue = html
          )
          // The switch-fill token: a switch-only light reports no colour.
          assert(html.contains("--fh-fill: 0%"), clue = html)
          assert(
            html.contains("--fh-fill-colour: var(--fh-default-color)"),
            clue = html
          )
          // A percentage of an axis it lacks would read 0 % forever.
          assert(html.contains(">on<"), clue = html)
          assert(!html.contains(">0 %<"), clue = html)
        }
      }
      .timeout(60.seconds)
  }

  // `CallByState`: the four domains whose service the live state picks.
  // `components.test.pkl` sees neither `Dashboard.validate` nor rendered bytes,
  // which let a validate rule demanding a var the card no longer places ship
  // green.

  private def lockAt(state: String) = FixtureEntity(
    "lock.front_door",
    state,
    Map("friendly_name" -> Json.fromString("Front Door"))
  )

  private val lockEntry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    // The lock's own verb: its card's default opens more-info.
       |    c.entityCard(dump.entities.${lockAt("locked").dumpKey})
       |      .tapAction(c.tap.toggle(dump.entities.${lockAt(
        "locked"
      ).dumpKey}))
       |  }
       |}
       |""".stripMargin

  private def lockPage(state: String): IO[(String, String)] =
    TestServer
      .fromWorkspace("fixture-lock", lockEntry, List(lockAt(state)))
      .use(_.page().map { html =>
        // By content: the offline banner's reload button carries the page's
        // first `data-on:click`.
        val click = html
          .split("data-on:click=\"")
          .toList
          .map(_.takeWhile(_ != '"'))
          .find(_.contains("sse/call"))
        (html, click.getOrElse(fail(s"no action click in: $html")))
      })

  test("a lock's tap confirms the service it showed, from a signal") {
    (lockPage("locked"), lockPage("unlocked"))
      .mapN {
        case ((lockedHtml, lockedClick), (unlockedHtml, unlockedClick)) => {
          // Identical either way, so it stays in the identity cache and a
          // lock/unlock costs a signals frame, not a repaint.
          assertEquals(lockedClick, unlockedClick)
          assert(
            lockedClick.contains("seen: {service: $_e.lock.front_door."),
            clue = lockedClick
          )
          assert(!lockedClick.contains("lock/unlock"), clue = lockedClick)
          assert(!lockedClick.contains("lock/lock"), clue = lockedClick)
          // A build-time node id, not a click-time `dataset` read.
          assert(!lockedClick.contains("dataset"), clue = lockedClick)

          // The service is in the seed, correct for the state, so a first paint
          // needs no frame.
          assert(lockedHtml.contains("'lock/unlock'"), clue = lockedHtml)
          assert(unlockedHtml.contains("'lock/lock'"), clue = unlockedHtml)

          // Transitional states join the disabled look (ADR 0016), so a tap
          // mid-move cannot fight the running command.
          assert(
            lockedHtml.contains(" || $_e.lock.front_door."),
            clue = lockedHtml
          )
        }
      }
      .timeout(60.seconds)
  }

  test("a lock mid-move is disabled, and a lock at rest is not") {
    (lockPage("locked"), lockPage("unlocking"))
      .mapN {
        case ((restHtml, _), (movingHtml, _)) => {
          assert(
            movingHtml.contains("fh-tile fh-tappable fh-disabled"),
            clue = movingHtml
          )
          assert(
            !restHtml.contains("fh-tile fh-tappable fh-disabled"),
            clue = restHtml
          )
        }
      }
      .timeout(60.seconds)
  }

  test(
    "passthrough JSON rides a signal attribute, and a new window re-fetches it"
  ) {
    // The provider's JSON is in the node's bytes, escaped, inside the attribute
    // that lifts it into a client-only signal.
    val readingsEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    (c.history.chooser) {
         |      children {
         |        c.examples.historyReadings(dump.entities.${HouseFixture.outsideTemp.dumpKey}).fromChooser()
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    val lifted =
      """data-signals:(_hist_[A-Za-z0-9_]+)="(\{&quot;points&quot;:[^"]*)"""".r
    TestServer
      .fromWorkspace("fixture-readings", readingsEntry, entities)
      .use { ts =>
        for {
          day <- ts.page()
          declarer = """data-fh-url:window="\['v\.([A-Za-z0-9_]+)\.window'""".r
            .findFirstMatchIn(day)
            .map(_.group(1))
            .getOrElse(fail("no chooser on the page", clues(day)))
          week <- ts.page(s"?v.$declarer.window=7d")
        } yield {
          val (dayAt, weekAt) =
            (lifted.findFirstMatchIn(day), lifted.findFirstMatchIn(week))
          assert(dayAt.isDefined, clue = day)
          assert(weekAt.isDefined, clue = week)
          // So the series never rides an action or a reconnect.
          assert(dayAt.get.group(1).startsWith("_"), clue = dayAt.get.group(1))
          assertNotEquals(weekAt.get.group(2), dayAt.get.group(2))
        }
      }
      .timeout(60.seconds)
  }

  test("a window chooser reaches the browser addressing its own node") {
    // The bar is composed in Pkl from `{{id}}` tokens, and `{{id}}` is minted
    // by the renderer, the id `SessionSteps.setVar` resolves a declarer by. Only an
    // end-to-end page checks that they agree.
    val windowEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    ((c.history.chooser).defaultingTo("7d")) {
         |      children {
         |        c.entityCard(dump.entities.${HouseFixture.outsideTemp.dumpKey})
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-windows", windowEntry, entities)
      .use { ts =>
        ts.page().map { html =>
          // An unfilled token ships as a literal: the page looks fine and every
          // press 404s.
          assert(!html.contains("{{id}}"), clue = html)
          // Off the bar's markup: the seed also names the chooser in the
          // more-info popup.
          val ids =
            """data-fh-url:window="\['v\.([A-Za-z0-9_]+)\.window', \$_var_\1__window, '[^']*'\]"""".r
              .findAllMatchIn(html)
              .map(_.group(1))
              .toSet
          assertEquals(ids.size, 1, clue = ids)
          val id = ids.head
          assert(
            html.contains(
              s"$$_var_${id}__window__pending = '7d'; " +
                "@post('sse/call/fixture-windows/" +
                fh.view.model.CallDecl
                  .SetVar("window", fh.view.model.VarValue.of("7d"))
                  .id +
                "?node="
            ),
            clue = html
          )
          // With no viewer choice the page seeds the declared window, which the
          // charts were drawn at.
          assert(html.contains(s"_var_${id}__window: '7d'"), clue = html)
          List("1h", "24h", "7d", "30d")
            .foreach(w => assert(html.contains(s">$w</a>"), clue = w))
        }
      }
      .timeout(60.seconds)
  }

  test(
    "each window is guarded on its own busy signal, posting to its chooser"
  ) {
    // The buttons are nodes below the chooser, so the ask names the chooser,
    // resolved per node, and the press and the guard name each button. Only a
    // real page shows both ids landed where they belong.
    val windowEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.column) {
         |  children {
         |    (c.history.chooser) {
         |      children {
         |        c.history.chart(dump.entities.${HouseFixture.outsideTemp.dumpKey}).fromChooser()
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-window-guards", windowEntry, entities)
      .use { ts =>
        ts.page().map { html =>
          assert(!html.contains("@@"), clue = html)
          val chooser =
            """data-fh-url:window="\['v\.([A-Za-z0-9_]+)\.window'""".r
              .findFirstMatchIn(html)
              .fold(fail("no chooser on the page", clues(html)))(_.group(1))
          val buttons =
            """<a [^>]*__window__pending = '[^>]*>""".r.findAllIn(html).toList
          assertEquals(buttons.size, 4, clue = html)
          val signals = buttons.map { a =>
            assert(
              """@post\('sse/call/fixture-window-guards/[0-9a-f]{16}\?node=([A-Za-z0-9_]+)'""".r
                .findFirstMatchIn(a)
                .exists(m => a.contains(s"""data-fh-tap="${m.group(1)}"""")),
              a
            )
            assert(a.contains(s"$$_var_${chooser}__window__pending = '"), a)
            val sig = """data-fh-tap="([A-Za-z0-9_]+)"""".r
              .findFirstMatchIn(a)
              .fold(fail("an unguarded window", clues(a)))(m =>
                s"_${m.group(1)}__busy"
              )
            assert(a.contains(s"data-on:click=\"$$$sig ? '' : "), clue = a)
            assert(a.contains(s"data-class:fh-busy-after=\"$$${sig}_slow\""), a)
            sig
          }
          assertEquals(signals.distinct.size, 4, clue = signals)
          assert(!signals.exists(_.contains(s"_${chooser}__busy")), signals)
        }
      }
      .timeout(60.seconds)
  }

  test("a dashboard says what happens to a label that does not fit") {
    // Both are classes, the island's on its root: the stylesheet is the whole
    // site's, so nothing of one island may be in it.
    val textEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |textOverflow = "scroll"
         |
         |card = (c.column) {
         |  children {
         |    c.entityCard(dump.entities.${HouseFixture.outsideTemp.dumpKey})
         |    c.entityCard(dump.entities.${HouseFixture.kitchenLight.dumpKey})
         |      .textOverflow("wrap")
         |  }
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-text", textEntry, entities)
      .use { ts =>
        ts.page().map { html =>
          assert(
            "<div class=\"[^\"]*fh-text-scroll[^\"]*\"[^>]*id=\"[^\"]*root\"".r
              .findFirstIn(html)
              .isDefined,
            clue = html
          )
          // It beats the island's by being nearer, which is why a custom
          // property carries the mode: a selector would let file order decide.
          assert(html.contains("fh-text-wrap"), clue = html)
          assert(
            html.contains(
              """<span class="fh-text"><span class="fh-text-run">Kitchen"""
            ),
            clue = html
          )
          assert(
            html.contains(
              """<span class="fh-reading fh-text"><span class="fh-text-run" data-text="""
            ),
            clue = html
          )
        }
      }
      .timeout(60.seconds)
  }

  test("an appliance's countdown, status and bar all move by signals alone") {
    // The tile is structure, so anything on it that moved by bytes would be
    // refused at build; the bar is a leaf, so a reading it painted inline would
    // re-send it whole on every tick.
    val appliance = List(
      HouseFixture.washerRemaining,
      HouseFixture.washerProgram,
      HouseFixture.washerStatus
    )
    val applianceEntry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |card = (c.progress(dump.entities.${HouseFixture.washerRemaining.dumpKey})) {
         |  total = dump.entities.${HouseFixture.washerProgram.dumpKey}
         |  status = dump.entities.${HouseFixture.washerStatus.dumpKey}
         |}
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-appliance", applianceEntry, appliance)
      .use { ts =>
        for {
          client <- ts.connect()
          _ <- client.drain
          _ <- ts.change(HouseFixture.washerRemaining.entityId, "46")
          _ <- ts.change(HouseFixture.washerProgram.entityId, "90")
          _ <- ts.change(HouseFixture.washerStatus.entityId, "Paused")
          sent <- client.drain
        } yield {
          assert(
            !sent.exists(_.eventType.contains("datastar-patch-elements")),
            clue = sent
          )
          val data = sent.flatMap(_.data).mkString
          List("\"46\"", "46m", "\"90\"", "Paused")
            .foreach(v => assert(data.contains(v), clue = s"$v in $data"))
        }
      }
      .timeout(60.seconds)
  }

  test("an entity's own icon and a sensor's min follow HA without a rebuild") {
    val battery = FixtureEntity(
      "sensor.phone_battery",
      "50",
      Map(
        "icon" -> Json.fromString("mdi:battery-50"),
        "device_class" -> Json.fromString("battery"),
        "min" -> Json.fromInt(11)
      )
    )
    val entry =
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |local e = dump.entities.${battery.dumpKey}
         |card = c.entityCard(e).secondary(e.min)
         |""".stripMargin
    TestServer
      .fromWorkspace("fixture-icon", entry, List(battery))
      .use { ts =>
        def sentFor(client: TestServer.LiveClient, icon: String, low: Int) =
          ts.frame(
            battery.copy(attributes =
              battery.attributes ++ Map(
                "icon" -> Json.fromString(icon),
                "min" -> Json.fromInt(low)
              )
            )
          ) *> client.drain.map(_.flatMap(_.data).mkString)
        for {
          html <- ts.page()
          client <- ts.connect()
          _ <- client.drain
          low <- sentFor(client, "mdi:battery-20", 7)
          foreign <- sentFor(client, "hue:bulb", 7)
        } yield {
          assert(html.contains("mdi mdi-battery-50"), clue = html)
          assert(html.contains(">11<"), clue = html)
          assert(low.contains("mdi mdi-battery-20"), clue = low)
          assert(low.contains("\"7\""), clue = low)
          // No glyph for another icon set: Home Assistant's default for a battery.
          assert(
            foreign.contains("\"mdi mdi-battery-unknown\""),
            clue = foreign
          )
        }
      }
      .timeout(60.seconds)
  }
}
