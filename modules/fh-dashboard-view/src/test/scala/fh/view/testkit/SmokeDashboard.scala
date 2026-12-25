package fh.view.testkit

import fh.view.model.Dashboard
import io.circe.Json

/** The dashboard the browser suites drive: the real `theme-beer.pkl`, since
  * these exist to exercise real CSS and JS, plus one of each interaction class
  * (a popup trigger, a tab bar, a brightness slider, `c.lock.controls`) over
  * the [[HouseFixture]] entities. The text font is pinned
  * ([[fontPinnedTheme]]), test-only, so the visual baselines are portable.
  */
object SmokeDashboard {

  /** BeerCSS's `--font` stack leads with `Inter` but never loads it, so each
    * machine falls back to a different system sans, enough to blow the
    * [[VisualSnapshot]] budget. `AssetCache` localizes `@fontsource/inter` like
    * the MDI icon font, leaving only sub-pixel antialiasing. The live theme
    * keeps its system stack.
    */
  private val fontPinnedTheme =
    """theme = (import("@fh-dashboard/theme-beer.pkl").theme) {
      |  stylesheets {
      |    "https://cdn.jsdelivr.net/npm/@fontsource/inter@5/latin.css"
      |  }
      |}""".stripMargin

  private val entrySource =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |title = "Smoke House"
       |
       |$fontPinnedTheme
       |
       |local detail = new c.Column {
       |  children {
       |    c.entityCard(dump.entities.${HouseFixture.kitchenLight.dumpKey})
       |    c.button("Close", c.view.closePopup())
       |  }
       |}
       |
       |card = (c.column) {
       |  children {
       |    c.title("Smoke House")
       |    c.entityCard(dump.entities.${HouseFixture.outsideTemp.dumpKey})
       |    c.entityCard(dump.entities.${HouseFixture.kitchenLight.dumpKey}).tapAction((c.view.popup("detail", detail)) { title = "Kitchen Detail" })
       |    c.button("Toggle Kitchen", c.tap.call("light/toggle", dump.entities.${HouseFixture.kitchenLight.dumpKey}))
       |    c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})
       |    c.lock.controls(dump.entities.${HouseFixture.frontLock.dumpKey})
       |    (c.tabs) {
       |      tabs {
       |        ["Lights"] { c.entityCard(dump.entities.${HouseFixture.livingRoomLight.dumpKey}) }
       |        ["Climate"] { c.entityCard(dump.entities.${HouseFixture.hallwayClimate.dumpKey}) }
       |      }
       |    }
       |  }
       |}
       |""".stripMargin

  val dashboard: Dashboard =
    PklFixture.buildDashboard("smoke-house", entrySource)

  /** Its own dashboard so photographing it does not move `full-dashboard.png`
    * too.
    */
  val appliance: Dashboard =
    PklFixture.buildDashboard(
      "smoke-appliance",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Appliance"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    (c.progress(dump.entities.${HouseFixture.washerRemaining.dumpKey})) {
         |      total = dump.entities.${HouseFixture.washerProgram.dumpKey}
         |      status = dump.entities.${HouseFixture.washerStatus.dumpKey}
         |    }
         |  }
         |}
         |""".stripMargin
    )

  /** The readout a drag must move itself, since it follows the position. Its
    * own dashboard: a card on [[dashboard]] is a new PNG baseline for a
    * behavioural test.
    */
  val percentSlider: Dashboard =
    PklFixture.buildDashboard(
      "smoke-percent",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Percent"
         |
          |$fontPinnedTheme
          |
          |card = (c.column) {
          |  children {
          |    c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey}).readout("percent")
          |  }
          |}
          |""".stripMargin
    )

  /** The power button carries an `i.mdi` icon and the busy binding: the
    * icon-turns-spinner case. Its own dashboard for the baseline reason.
    */
  val busyIcon: Dashboard =
    PklFixture.buildDashboard(
      "smoke-busy-icon",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Busy Icon"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey}).buttons(List(c.pill(c.tap.call("light/toggle", dump.entities.${HouseFixture.kitchenLight.dumpKey})).icon("mdi:power")))
         |  }
         |}
         |""".stripMargin
    )

  val longName = "Kitchen Ceiling Spotlights Above The Sink"

  /** A plain row, a group's head and a member row, each fitting and
    * overflowing. The squeezed badge and pushed-off readout appear only on
    * overflow and differ per shape (a member's head is a grid item), so one
    * long label proves nothing about the others.
    */
  val longLabelRows: Dashboard =
    PklFixture.buildDashboard(
      "smoke-long-label",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Long Label"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
         |      label = "Short"
         |      readout = "percent"
         |    }
         |    (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
         |      label = "$longName"
         |      readout = "percent"
         |    }
         |    (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
         |      label = "$longName"
         |      readout = "percent"
         |      members {
         |        (c.entitySlider(dump.entities.${HouseFixture.livingRoomLight.dumpKey})) {
         |          label = "$longName"
         |          readout = "percent"
         |        }
         |        (c.entitySlider(dump.entities.${HouseFixture.kitchenLight.dumpKey})) {
         |          label = "Short"
         |          readout = "percent"
         |        }
         |      }
         |    }
         |  }
         |}
         |""".stripMargin
    )

  /** Its only colour mode is `onoff`: HA's statement that it only switches. Not
    * in the house (see [[HouseFixture.dumpWith]]), so a scene seeds it with
    * `.entity(...)`.
    */
  val switchLight: FixtureEntity = FixtureEntity(
    "light.plug",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Plug"),
      "supported_color_modes" -> Json.arr(Json.fromString("onoff"))
    )
  )

  /** A switch beside the tile it should look like, and one whose label does not
    * fit a phone.
    */
  val switchCards: Dashboard =
    PklFixture.buildDashboard(
      "smoke-switch-cards",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Switch Cards"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    c.entityCard(dump.entities.${switchLight.dumpKey})
         |    c.toggle(dump.entities.${switchLight.dumpKey})
         |    (c.toggle(dump.entities.${switchLight.dumpKey})) { label = "$longName" }
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(switchLight)
    )

  /** A colour light that is on, warm and mid-bright: every `c.entitySlider(l)`
    * mode has a value to show.
    */
  val colourLamp: FixtureEntity = FixtureEntity(
    "light.lamp",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Lamp"),
      "supported_color_modes" -> Json.arr(
        Json.fromString("color_temp"),
        Json.fromString("hs")
      ),
      "min_color_temp_kelvin" -> Json.fromInt(2000),
      "max_color_temp_kelvin" -> Json.fromInt(6500),
      "color_temp_kelvin" -> Json.fromInt(3000),
      "brightness" -> Json.fromInt(150),
      "hs_color" -> Json.arr(Json.fromInt(30), Json.fromInt(60)),
      "rgb_color" -> Json.arr(
        Json.fromInt(255),
        Json.fromInt(179),
        Json.fromInt(102)
      )
    )
  )

  /** `c.entitySlider(l)` with modes in a grid cell, its usual home. */
  val lightSlider: Dashboard =
    PklFixture.buildDashboard(
      "smoke-light-slider",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Light Slider"
         |
         |$fontPinnedTheme
         |
         |card = (c.grid) { children { c.entitySlider(dump.entities.${colourLamp.dumpKey}) } }
         |""".stripMargin,
      HouseFixture.dumpWith(colourLamp)
    )

  /** [[lightSlider]] opening on the mode the light is in. */
  val lightSliderByMode: Dashboard =
    PklFixture.buildDashboard(
      "smoke-light-slider-by-mode",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Light Slider"
         |
         |$fontPinnedTheme
         |
         |local l = dump.entities.${colourLamp.dumpKey}
         |card = (c.grid) { children { c.entitySlider(l).opensOn(List(l.colourTemp, l.colour)) } }
         |""".stripMargin,
      HouseFixture.dumpWith(colourLamp)
    )

  /** [[lightSlider]] switching its modes from a dropdown on the pill, between a
    * power pill and the colour wheel's.
    */
  val lightSliderDropdown: Dashboard =
    PklFixture.buildDashboard(
      "smoke-light-slider-dropdown",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Light Slider Dropdown"
         |
         |$fontPinnedTheme
         |
         |local l = dump.entities.${colourLamp.dumpKey}
         |
         |card = (c.grid) {
         |  children {
         |    c.entitySlider(l)
         |      .buttons(List(c.tap.toggle(l), c.its.mainControl.style("dropdown"), c.view.colourWheel(l.colour)))
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(colourLamp)
    )

  /** A second colour lamp and a dimmer, the rows of [[lightSliderGroup]]. */
  val colourLamp2: FixtureEntity =
    colourLamp.copy(
      entityId = "light.lamp2",
      attributes = colourLamp.attributes +
        ("friendly_name" -> Json.fromString("Lamp 2"))
    )
  val groupDimmer: FixtureEntity = FixtureEntity(
    "light.dimmer",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Dimmer"),
      "supported_color_modes" -> Json.arr(Json.fromString("brightness")),
      "brightness" -> Json.fromInt(90)
    )
  )

  /** A colour light's slider over two rows, with a power button: the shape a
    * house's light groups take.
    */
  val lightSliderGroup: Dashboard =
    PklFixture.buildDashboard(
      "smoke-light-slider-group",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Light Slider Group"
         |
         |$fontPinnedTheme
         |
         |local head = dump.entities.${colourLamp.dumpKey}
         |card = (c.grid) {
         |  children {
         |    c.entitySlider(head).buttons(List(c.tap.toggle(head), c.its.mainControl)).withSubSliders(List(
         |      c.entitySlider(dump.entities.${colourLamp2.dumpKey}).readout("percent").icon(null).fromChooser(),
         |      c.entitySlider(dump.entities.${groupDimmer.dumpKey}).readout("percent").icon(null).fromChooser()
         |    ))
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(colourLamp, colourLamp2, groupDimmer)
    )

  /** A dimmer's slider with a power button over two colour rows, each with a
    * pill of its own: a kitchen's shape, where the head has no modes.
    */
  val lightSliderRows: Dashboard =
    PklFixture.buildDashboard(
      "smoke-light-slider-rows",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Light Slider Rows"
         |
         |$fontPinnedTheme
         |
         |local head = dump.entities.${groupDimmer.dumpKey}
         |card = (c.column) {
         |  children {
         |    c.entitySlider(head).buttons(List(c.tap.toggle(head))).secondary("Kitchen").withSubSliders(List(
         |      c.entitySlider(dump.entities.${colourLamp.dumpKey}).readout("percent").icon(null),
         |      c.entitySlider(dump.entities.${colourLamp2.dumpKey}).readout("percent").icon(null)
         |    ))
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(colourLamp, colourLamp2, groupDimmer)
    )

  /** A row of pills under a column: the nesting a column's inherited cell width
    * leaked through, stacking the pills.
    */
  val pillRowInColumn: Dashboard =
    PklFixture.buildDashboard(
      "smoke-pill-row",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Pill Row"
         |
         |$fontPinnedTheme
         |
         |local k = dump.entities.${HouseFixture.kitchenLight.dumpKey}
         |
         |card = (c.column) {
         |  children {
         |    (c.row) {
         |      children {
         |        c.pill(c.tap.call("light/toggle", k)).label("Kveld")
         |        c.pill(c.tap.call("light/toggle", k)).label("Morgen")
         |        c.pill(c.tap.call("light/toggle", k)).label("Film")
         |      }
         |    }
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(HouseFixture.kitchenLight)
    )

  /** Every card with a badge, on, off and with no off, and an off card inside
    * an on slider, in that DOM order.
    */
  val badgeLooks: Dashboard = {
    val on = HouseFixture.kitchenLight.dumpKey
    val off = HouseFixture.livingRoomLight.dumpKey
    PklFixture.buildDashboard(
      "smoke-badge-looks",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Badge Looks"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    c.entityCard(dump.entities.$on)
         |    c.toggle(dump.entities.$on)
         |    c.entitySlider(dump.entities.$on)
         |    c.entityCard(dump.entities.$off)
         |    c.toggle(dump.entities.$off)
         |    c.entityCard(dump.entities.${HouseFixture.outsideTemp.dumpKey})
         |    (c.entitySlider(dump.entities.$on)) { members { c.entityCard(dump.entities.$off) } }
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith()
    )
  }

  /** Nothing to drag, so the whole track is one button. A second line makes the
    * card taller than a button, the difference that made the target miss.
    */
  val switchSlider: Dashboard =
    PklFixture.buildDashboard(
      "smoke-switch",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Switch"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    c.entitySlider(dump.entities.${switchLight.dumpKey}).secondary(c.attr("friendly_name"))
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(switchLight)
    )

  /** [[longName]] as an entity's own name, so every card naming it takes it. */
  val longNameLight: FixtureEntity = FixtureEntity(
    "light.spotlights",
    "on",
    Map(
      "friendly_name" -> Json.fromString(longName),
      "supported_color_modes" -> Json.arr(Json.fromString("onoff"))
    )
  )

  /** The cards that hold a title in an `.fh-lines` column, on
    * [[longNameLight]]: the tile, and a button with a second line.
    */
  val longTitleCards: Dashboard =
    PklFixture.buildDashboard(
      "smoke-long-title",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Long Title"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    c.entityCard(dump.entities.${longNameLight.dumpKey})
         |    c.entityButton(dump.entities.${longNameLight.dumpKey}).secondary("on")
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(longNameLight)
    )

  /** A page frame: a header row (a title, a spacer, an end label) and a footer
    * stuck to the screen's edges, around a body of `rows` labels that grows, in
    * a column filling the screen.
    */
  val alpha: FixtureEntity = FixtureEntity(
    "light.alpha",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Alpha"),
      "brightness" -> Json.fromInt(200)
    )
  )

  val beta: FixtureEntity = FixtureEntity(
    "light.beta",
    "on",
    Map(
      "friendly_name" -> Json.fromString("Beta"),
      "brightness" -> Json.fromInt(100)
    )
  )

  /** [[alpha]] and [[beta]], brightest first, each showing its brightness. */
  val brightestFirst: Dashboard =
    PklFixture.buildDashboard(
      "smoke-brightest-first",
      s"""amends "@fh-dashboard/entry.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-dashboard/query.pkl" as q
         |import "@fh-home/dump.pkl" as dump
         |
         |title = "Smoke Brightest First"
         |
         |$fontPinnedTheme
         |
         |card = (c.column) {
         |  children {
         |    q.from(List(dump.entities.${alpha.dumpKey}, dump.entities.${beta.dumpKey}))
         |      .orderBy(q.desc(q.attr("brightness")))
         |      .render((e) -> c.entityCard(e).value(c.attr("brightness")))
         |      .build()
         |  }
         |}
         |""".stripMargin,
      HouseFixture.dumpWith(alpha, beta)
    )

  /** A dashboard and the site's frame with both its bars. */
  def layoutFill(rows: Int): (Dashboard, Dashboard) =
    PklFixture.buildSite(
      s"smoke-layout-fill-$rows",
      s"""amends "@fh-dashboard/site.pkl"
         |
         |import "@fh-dashboard/components.pkl" as c
         |
         |$fontPinnedTheme
         |
         |frame {
         |  header = (c.row) { children { c.title("Head"); c.spacer; c.label("End") } }.wrap()
         |  nav = (c.row) {
         |    children {
         |      for (l in List("A", "A longer label", "Mid")) {
         |        c.button(l, c.view.navigate("smoke-layout-fill-$rows")).icon("mdi:home").vertical().maxWidth("6rem")
         |      }
         |    }
         |  }.justify("center")
         |}
         |
         |dashboards {
         |  ["smoke-layout-fill-$rows"] {
         |    title = "Smoke Layout Fill"
         |    card = (c.column) {
         |      children {
         |        (c.row) { children { (c.column) { children { c.label("Tall"); c.label("Tall") } }; c.label("Stretched").stretch() } }
         |        (c.title("Mid")) { end = List(c.label("Button")); align = "center" }
         |        (c.title("Lined")) { end = List(c.label("B")); divider = true; align = "center" }
         |        (c.title("Left")) { end = List(c.label("B")); divider = true }.cellClass("left")
         |        (c.title("Right")) { end = List(c.label("B")); align = "right" }.cellClass("right")
         |        (c.row) {
         |          children {
         |            for (l in List("A", "A longer label")) { c.button(l, c.view.navigate("smoke-layout-fill-$rows")).cellClass("wrapped") }
         |          }
         |        }.wrap()
         |        for (i in IntSeq(1, $rows)) { c.label("Row " + i.toString()) }
         |      }
         |    }.grow()
         |  }
         |}
         |""".stripMargin
    )
}
