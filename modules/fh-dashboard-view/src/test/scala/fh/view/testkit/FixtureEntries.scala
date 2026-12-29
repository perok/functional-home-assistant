package fh.view.testkit

import fh.view.model.{Dashboard, Theme}
import io.circe.Json

/** Test-owned dashboards, not the shipped ones, which are free to evolve: one
  * concern each, so a change to one shape moves one file. Each has a wire
  * snapshot (`PklBuildSuite`) and a golden (`RenderGoldenSuite`); all but
  * [[theme]] wear an empty theme, so theme CSS is out of scope.
  */
object FixtureEntries {

  /** A test dashboard, built over the house plus the entities only it needs. */
  final case class Entry(
      slug: String,
      source: String,
      extras: List[FixtureEntity] = Nil,
      themed: Boolean = false
  ):
    // Once per test JVM: half a dozen suites read every entry.
    lazy val built: PklFixture.Built = PklFixture.eval(slug, source, dump)
    lazy val dashboard: Dashboard =
      PklFixture.decodeDashboard(
        slug,
        built.value,
        if (themed) PklFixture.defaultSiteTheme else Theme()
      )
    def dump: Json = HouseFixture.dumpWith(extras*)
    def entities: List[FixtureEntity] = HouseFixture.all ++ extras

  private val imports =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/query.pkl" as q
      |import "@fh-home/dump.pkl" as dump
      |""".stripMargin

  private val header =
    s"""$imports
       |
       |local kitchen = dump.entities.light_kitchen
       |local temp = dump.entities.sensor_outside_temp
       |""".stripMargin

  /** Each card's own default render, one per kind of entity, on and off. */
  val cards: Entry = Entry(
    "cards",
    header +
      s"""
        |card = (c.column) {
        |  children {
        |    c.entityCard(temp)
        |    c.entityCard(kitchen)
        |    c.entityCard(dump.entities.light_living_room)
        |    c.entityCard(dump.entities.climate_hallway)
        |    c.entityCard(dump.entities.binary_sensor_front_door)
        |    c.entityCard(dump.entities.media_player_tv)
        |    c.entityCard(dump.entities.lock_front_door)
        |    c.toggle(kitchen)
        |    c.toggle(dump.entities.light_living_room)
        |    c.toggle(dump.entities.light_plug)
        |    c.entityButton(kitchen)
        |    c.entityCard(dump.entities.light_spotlights)
        |    c.entityButton(dump.entities.light_spotlights).secondary("on")
        |  }
        |}
        |""".stripMargin,
    List(SmokeDashboard.switchLight, SmokeDashboard.longNameLight)
  )

  /** What an author composes without a template or CEL of their own: a card of
    * parts, and a shipped card with more in its places.
    */
  val parts: Entry = Entry(
    "parts",
    header +
      s"""
        |local lamp = dump.entities.light_living_room
        |local lock = dump.entities.lock_front_door
        |card = c.column(new {
        |  c.card(new {
        |    (c.title("Evening")) { start { c.icon("mdi:sofa").active(c.isOn(lamp)) }; end { c.tap.toggle(lamp) } }
        |    c.label("Lamps and warmth")
        |    c.entitySlider(kitchen)
        |    c.entityCard(temp)
        |    c.toggle(lamp)
        |    c.row(new { c.entityButton(kitchen); c.pill(c.tap.toggle(lamp)).label("Lamp") })
        |    c.card(new { c.label("A card in a card") })
        |  })
        |  (c.entityCard(kitchen)) {
        |    end { c.its.toggle }
        |    bottom { c.entitySlider(kitchen).value(c.its.percent); c.entityCard(temp) }
        |  }
        |  (c.lock.controls(lock) as c.EntityCard) { bottom { c.label("Shuts itself at ten") } }
        |  (c.entitySlider(kitchen)) { end { c.its.toggle } }
        |  c.card(new { (c.entitySlider(kitchen)) { members { c.entitySlider(lamp) } } })
        |  (c.toggle(lamp)) { secondary = "By the sofa"; bottom { c.thinSlider(lamp) } }
        |  c.toggle(kitchen).tapAction(c.view.moreInfo(kitchen))
        |  (c.entityCard(lamp)) { end { c.entitySwitch(lamp) } }
        |  (c.entitySlider(kitchen)) { bottom { c.entityCard(temp); c.entitySlider(lamp) } }
        |  (c.entitySlider(kitchen)) { members { c.entitySlider(lamp) }; bottom { c.label("Both") } }
        |})
        |""".stripMargin
  )

  /** What a tap does: a call, on an entity and on a set, more-info, two popups,
    * a navigation, a lock's own buttons, and a card of parts pressed as one.
    */
  val taps: Entry = Entry(
    "taps",
    header +
      """
        |local detail = new c.Column {
        |  children {
        |    c.title("Detail")
        |    c.button("Close", c.view.closePopup())
        |  }
        |}
        |
        |card = (c.column) {
        |  children {
        |    c.entityCard(kitchen).tapAction(c.tap.call(c.tap.service("homeassistant/toggle"), kitchen))
        |    c.entityCard(kitchen) |> c.informative
        |    c.entityCard(kitchen).tapAction(c.view.moreInfo(kitchen))
        |    c.entityCard(kitchen).tapAction(c.view.popup("detail", detail))
        |    c.button("Lights off", c.tap.call(c.tap.service("light/turn_off"), q.from(dump.lights.all).where(q.eq(q.stateProp, "on"))))
        |    c.button("Inline…", c.view.popup("inline", new c.Column {
        |      children {
        |        c.title("Inline")
        |        c.button("Close", c.view.closePopup())
        |      }
        |    }))
        |    c.lock.controls(dump.entities.lock_front_door)
        |    c.button("Home", c.view.navigate("home"))
        |    c.button("Match outside", (c.tap.call(c.tap.service("input_number/set_value"), temp)) {
        |      data { ["value"] = c.exprOf(temp, "double(value.state)") }
        |    }).secondary(c.exprOf(temp, "value.state"))
        |    c.button("Front door", c.tap.toggle(dump.entities.lock_front_door))
        |    c.card(new {
        |      (c.title("Kitchen")) { end { c.tap.toggle(kitchen) } }
        |      c.entityCard(temp).tapAction(null)
        |      c.entitySlider(kitchen)
        |    }).tapAction(c.view.navigate("home"))
        |  }
        |}
        |""".stripMargin
  )

  /** Both kinds of case, tab panels and branches, and a branch a node variable
    * picks.
    */
  val branches: Entry = Entry(
    "branches",
    header +
      """
        |local view = c.variable("view")
        |
        |card = (c.column) {
        |  children {
        |    (c.tabs) {
        |      tabs {
        |        ["Light"] { c.toggle(kitchen) }
        |        ["Text"] { c.title("Text") }
        |      }
        |    }
        |    c.iff(kitchen.state.eq("on"))
        |      .then(c.toggle(kitchen))
        |      .`else`(c.title("Off"))
        |    c.chooser(c.select(view).options(List("simple", "detail")), new {
        |      c.iff(view.valueIs("detail")).then(c.title("Detail")).`else`(c.title("Simple"))
        |    })
        |    c.chooser(c.select(c.variable("room")).options(List("hall", "attic")).style("dropdown"), new { c.label("A room") })
        |  }
        |}
        |""".stripMargin
  )

  private def lamp(id: String, name: String, state: String): FixtureEntity =
    FixtureEntity(
      s"light.$id",
      state,
      Map("friendly_name" -> Json.fromString(name))
    )

  /** A decision per viewer: a chooser's variable, an If whose chain reads it
    * and a light's state, so the case shown depends on both; and a set whose
    * guard reads it and a member's state (a keeps every member, b the lit
    * ones); a card whose second line has a value only while `mode` is b; and a
    * set whose order key reads it and a member's state (a lit first, b unlit
    * first). The sets and the card have lights of their own, so the kitchen
    * moves only the If.
    */
  val viewerDecisions: Entry = Entry(
    "viewer-decisions",
    header.replace(
      imports,
      imports +
        "import \"@fh-dashboard/core/node.pkl\" as nodeMod\n" +
        "import \"@fh-dashboard/core/slot.pkl\" as slotMod\n"
    ) +
      """
        |const local stateSlot = slotMod.slot("state")
        |
        |/// `<p>{{state}}</p>`, the light's state while `gate` holds: a plain byte slot.
        |local class Attic extends nodeMod.Node {
        |  card = "attic"
        |  cardDef = new nodeMod.CardDef { template = "<p>\(stateSlot)</p>" }
        |  hidden entityId: String
        |  hidden gate: slotMod.Expr
        |  slots {
        |    stateSlot.of(let (e = entityId) let (g = gate) new slotMod.Reading { source { of = e }; valueWhile = g })
        |  }
        |}
        |
        |local mode = c.variable("mode")
        |local hall = dump.entities.light_hall
        |local porch = dump.entities.light_porch
        |local attic = dump.entities.light_attic
        |local lit = c.expr("value.state == 'on'")
        |local ordered = q.from(List(dump.entities.light_desk, dump.entities.light_shelf, dump.entities.light_sofa))
        |  .orderBy(q.asc(q.any(List(
        |    q.all(List(mode.valueIs("a"), lit)),
        |    q.all(List(mode.valueIs("b"), q.not(lit)))
        |  ))))
        |
        |card = (c.column) {
        |  children {
        |    c.chooser(c.select(mode).options(List("a", "b")), new {
        |      c.iff(mode.valueIs("a"))
        |        .then(c.title("Mode a"))
        |        .elif(kitchen.state.eq("on"))
        |        .then(c.toggle(kitchen))
        |        .`else`(c.title("Neither"))
        |      q.from(List(hall, porch))
        |        .where(q.any(List(mode.valueIs("a"), q.eq(q.stateProp, "on"))))
        |        .render((e) -> c.toggle(e))
        |        .build()
        |      new Attic { entityId = attic.entity_id; gate = mode.valueIs("b") }
        |      ordered.render((e) -> c.toggle(e)).build()
        |    })
        |  }
        |}
        |""".stripMargin,
    List(
      lamp("hall", "Hall", "off"),
      lamp("porch", "Porch", "on"),
      lamp("attic", "Attic", "on"),
      lamp("desk", "Desk", "off"),
      lamp("shelf", "Shelf", "on"),
      lamp("sofa", "Sofa", "off")
    )
  )

  /** A candidate set: filtered, ordered and cut, and its leader as a condition.
    */
  val sets: Entry = Entry(
    "sets",
    header +
      """
        |local lights = q.from(dump.lights.all)
        |local brightest = lights.orderBy(q.desc(q.attr("brightness")))
        |
        |card = (c.column) {
        |  children {
        |    lights.where(q.eq(q.stateProp, "on")).render((e) -> c.toggle(e)).build()
        |    brightest.limit(1).render((e) -> c.toggle(e)).build()
        |    c.pill(c.tap.toggle(kitchen)).active(brightest.first().eq(kitchen))
        |  }
        |}
        |""".stripMargin
  )

  /** The slot shapes: CEL with and without an entity, attribute reads, another
    * entity's state, a live count read by name, the bool inputs and the cell
    * slots.
    */
  val readings: Entry = Entry(
    "readings",
    header +
      """
        |local lit = q.from(dump.lights.all).where(q.eq(q.stateProp, "on"))
        |
        |card = (c.column) {
        |  children {
        |    c.entityButton(kitchen)
        |      .cellClassWhen("warm", c.isOn(kitchen))
        |      .cellStyle("--fh-x", c.attr("brightness"))
        |    c.pill(c.tap.toggle(kitchen)).active(kitchen.state.isIn(List("on", "unknown")))
        |    c.button("Lights off", c.tap.call(c.tap.service("light/turn_off"), lit))
        |      .secondary(c.expr(#"string(lit) + ' on'"#))
        |      .disabled(lit.none())
        |      .inputs(new Mapping { ["lit"] = lit.count() })
        |    c.entityCard(temp)
        |      .value(c.expr(#"str(math.round(num(value.state) * 10.0) / 10.0) + ' ' + value.attr[?'unit_of_measurement'].orValue('')"#))
        |      .secondary(c.attr("device_class"))
        |    c.entityCard(kitchen).label(c.exprOf(dump.entities.light_living_room, "value.state"))
        |  }
        |}
        |""".stripMargin
  )

  /** A slot that has a value only while a condition holds, and a second line
    * read from another entity.
    */
  val progress: Entry = Entry(
    "progress",
    header +
      """
        |card = (c.column) {
        |  children {
        |    c.progress(dump.entities.sensor_washer_remaining)
        |      .total(dump.entities.sensor_washer_program_duration)
        |      .status(dump.entities.sensor_washer_status)
        |  }
        |}
        |""".stripMargin
  )

  /** A fetch: a chart, one whose window a chooser picks, readings of a history
    * by name, and a chart the server draws.
    */
  val charts: Entry = Entry(
    "charts",
    header +
      """
        |card = (c.column) {
        |  children {
        |    c.history.chart(temp)
        |    (c.history.chooser) { children { c.history.chart(temp).fromChooser() } }
        |    c.examples.historyReadings(temp)
        |    c.history.chart(temp).static()
        |  }
        |}
        |""".stripMargin
  )

  /** One light's slider: its values, a button in its pill, a switch with
    * nothing to drag, a name cut inside the fill, beside a second line and past
    * the fill's end, and a light with a colour of its own.
    */
  val sliders: Entry = Entry(
    "sliders",
    header +
      s"""
        |local long = "${SmokeDashboard.longName}"
        |local lamp = dump.entities.light_lamp
        |card = (c.column) {
        |  children {
        |    c.entitySlider(kitchen)
        |    c.entitySlider(kitchen).value(c.its.percent)
        |    (c.entitySlider(kitchen)) { end = new Listing { c.pill(c.tap.call(c.tap.service("light/toggle"), kitchen)).icon("mdi:power") } }
        |    c.entitySlider(dump.entities.light_plug).secondary(c.attr("friendly_name"))
        |    (c.entitySlider(kitchen).label(long)) { end = new Listing { c.tap.toggle(kitchen) } }
        |    c.entitySlider(kitchen).label(long).secondary(long)
        |    c.entitySlider(lamp.brightness).label(long)
        |    c.entitySlider(lamp.brightness).label(long).value(c.expr("'\\(long)'"))
        |  }
        |}
        |""".stripMargin,
    List(SmokeDashboard.switchLight, SmokeDashboard.colourLamp)
  )

  /** What is set to a number or a choice, per domain, and the more-info that
    * holds the same.
    */
  val settings: Entry = Entry(
    "settings",
    header +
      """
        |card = (c.column) {
        |  children {
        |    c.entitySlider(dump.entities.number_pump_delay)
        |    c.entitySlider(dump.entities.input_number_guests)
        |    c.entitySlider(dump.climates.heater.target)
        |    c.entitySlider(dump.entities.media_player_speaker)
        |    c.select(dump.entities.input_select_house_mode)
        |    c.select(dump.entities.media_player_speaker.sources).style("dropdown")
        |    c.select(dump.entities.media_player_hall.sources).style("dropdown")
        |    c.entityCard(dump.entities.number_pump_delay)
        |    c.entityCard(dump.entities.input_select_house_mode)
        |    c.select(dump.entities.input_select_house_mode).style("cycle")
        |  }
        |}
        |""".stripMargin,
    List(
      FixtureEntity(
        "number.pump_delay",
        "1.5",
        Map(
          "min" -> Json.fromDoubleOrNull(0),
          "max" -> Json.fromDoubleOrNull(10),
          "step" -> Json.fromDoubleOrNull(0.5),
          "unit_of_measurement" -> Json.fromString("min")
        )
      ),
      FixtureEntity(
        "input_number.guests",
        "4.0",
        Map(
          "min" -> Json.fromInt(0),
          "max" -> Json.fromInt(12),
          "step" -> Json.fromInt(1)
        )
      ),
      FixtureEntity(
        "climate.heater",
        "heat",
        Map(
          "supported_features" -> Json.fromInt(1),
          "hvac_modes" -> Json
            .arr(Json.fromString("off"), Json.fromString("heat")),
          "hvac_action" -> Json.fromString("heating"),
          "min_temp" -> Json.fromInt(5),
          "max_temp" -> Json.fromInt(30),
          "target_temp_step" -> Json.fromDoubleOrNull(0.1),
          "temperature" -> Json.fromDoubleOrNull(20.5),
          "current_temperature" -> Json.fromDoubleOrNull(19.8),
          "temperature_unit" -> Json.fromString("°C")
        )
      ),
      FixtureEntity(
        "media_player.speaker",
        "playing",
        Map(
          "volume_level" -> Json.fromDoubleOrNull(0.25),
          "source_list" -> Json
            .arr(Json.fromString("Radio"), Json.fromString("TV")),
          "source" -> Json.fromString("TV")
        )
      ),
      // Off, so on no source.
      FixtureEntity(
        "media_player.hall",
        "off",
        Map("source_list" -> Json.arr(Json.fromString("HDMI")))
      ),
      FixtureEntity(
        "input_select.house_mode",
        "home",
        Map(
          "options" -> Json.arr(
            Json.fromString("home"),
            Json.fromString("away")
          )
        )
      )
    )
  )

  /** The small controls, in the places a card has for them, among them a
    * speaker card with volume and source: no template and no CEL.
    */
  val steppers: Entry = Entry(
    "steppers",
    header +
      """
        |local heater = dump.climates.heater
        |local guests = dump.entities.input_number_guests
        |
        |card = (c.column) {
        |  children {
        |    (c.entityCard(heater).value(heater.attrs.current_temperature.withUnit())) { end { c.stepper(heater) } }
        |    (c.entityCard(heater).value(heater.attrs.current_temperature.withUnit())) { bottom { c.stepper(heater) } }
        |    (c.entityCard(guests)) { end { c.stepper(guests).pressStep(2) } }
        |    (c.entityCard(dump.entities.media_player_speaker)) { bottom { c.thinSlider(dump.entities.media_player_speaker); c.select(dump.entities.media_player_speaker.sources).style("dropdown") } }
        |    (c.entityCard(kitchen)) { end { c.stepper(kitchen) }; bottom { c.thinSlider(kitchen) } }
        |    c.stepper(dump.entities.number_pump_delay)
        |    c.climate.controls(heater)
        |  }
        |}
        |""".stripMargin,
    settings.extras
  )

  /** A ring over a sensor, and a thermostat made of one. */
  val gauges: Entry = Entry(
    "gauges",
    header +
      """
        |local guests = dump.entities.input_number_guests
        |
        |card = (c.column) {
        |  children {
        |    c.climate.thermostat(dump.climates.heater)
        |    c.gauge(guests, 0, 20).colour(c.expr("num(value.state) > 10.0 ? 'var(--fh-error)' : 'var(--fh-accent)'"))
        |  }
        |}
        |""".stripMargin,
    settings.extras
  )

  /** What is asked first, acts on nothing named, or leaves the dashboard. */
  val outward: Entry = Entry(
    "outward",
    header +
      """
        |card = (c.column) {
        |  children {
        |    c.button("Restart", c.view.confirmPopup("Restart Home Assistant?", c.tap.run(c.tap.service("homeassistant/restart"))))
        |    c.button("Manual", c.view.link("https://www.home-assistant.io/docs?a=1&b=2"))
        |    c.entityCard(kitchen).tapAction(c.view.link("https://example.org/kitchen"))
        |  }
        |}
        |""".stripMargin
  )

  /** A colour light's main controls: opened on its mode, and switched from a
    * dropdown beside the colour wheel.
    */
  val lightControls: Entry = Entry(
    "light-controls",
    header +
      """
        |local l = dump.entities.light_lamp
        |
        |card = (c.grid) {
        |  children {
        |    c.entitySlider(l).opensOn(List(l.colourTemp, l.colour))
        |    (c.entitySlider(l)) { end = new Listing { c.tap.toggle(l); c.its.mainControl.style("dropdown"); c.view.colourWheel(l.colour) } }
        |  }
        |}
        |""".stripMargin,
    List(SmokeDashboard.colourLamp)
  )

  /** A slider's rows: following the head's chooser, each with its own pill, one
    * too long to fit, and a card among them.
    */
  val sliderGroups: Entry = Entry(
    "slider-groups",
    header +
      s"""
        |local lamp = dump.entities.light_lamp
        |local lamp2 = dump.entities.light_lamp2
        |local dimmer = dump.entities.light_dimmer
        |
        |card = (c.column) {
        |  children {
        |    (c.entitySlider(lamp)) { end = new Listing { c.tap.toggle(lamp); c.its.mainControl }; members {
        |      c.entitySlider(lamp2).value(c.its.percent).icon(null).fromChooser()
        |      c.entitySlider(dimmer).value(c.its.percent).icon(null).fromChooser()
        |    } }
        |    (c.entitySlider(dimmer)) { end = new Listing { c.tap.toggle(dimmer) }; members {
        |      (c.entitySlider(lamp).value(c.its.percent).icon(null)) { label = "${SmokeDashboard.longName}" }
        |      c.entitySlider(lamp2).value(c.its.percent).icon(null)
        |    } }.secondary("Kitchen")
        |    (c.entitySlider(kitchen)) { members { c.entityCard(dump.entities.light_living_room) } }
        |  }
        |}
        |""".stripMargin,
    List(
      SmokeDashboard.colourLamp,
      SmokeDashboard.colourLamp2,
      SmokeDashboard.groupDimmer
    )
  )

  /** Pictures, drawn here so that none is fetched: as a part, whole and
    * cropped, and behind a card, a tinted one and one with a thinner coat.
    */
  val pictures: Entry = Entry(
    "pictures",
    header +
      """
        |local plan = "data:image/svg+xml,%3Csvg%20xmlns=%22http://www.w3.org/2000/svg%22%20width=%22400%22%20height=%22200%22%3E%3Crect%20width=%22400%22%20height=%22200%22%20fill=%22%23274%22/%3E%3Cpath%20d=%22M0%20200L140%2060L230%20150L300%2090L400%20200%22%20fill=%22%23fff%22/%3E%3Ccircle%20cx=%22330%22%20cy=%2245%22%20r=%2225%22%20fill=%22%23fd0%22/%3E%3C/svg%3E"
        |
        |card = (c.column) {
        |  children {
        |    c.image(plan).label("The hill")
        |    c.card(new { c.title("Hill"); c.image(plan).ratio("4/1") })
        |    c.card(new { c.title("Hill"); c.label("Under the sun"); c.entityCard(temp); c.entitySlider(kitchen) }).background(plan)
        |    c.entityCard(kitchen).background(plan)
        |    c.entitySlider(kitchen).background(plan)
        |    c.entityCard(temp).tint("color-mix(in srgb, orange 30%, var(--fh-surface))").background(plan)
        |    c.entityCard(temp).background(plan).cellStyle("--fh-coat", "50%")
        |  }
        |}
        |""".stripMargin
  )

  /** The containers, nested: a row of pills in a column, and a grid. */
  val layout: Entry = Entry(
    "layout",
    header +
      """
        |card = (c.column) {
        |  children {
        |    (c.row) {
        |      children {
        |        c.pill(c.tap.toggle(kitchen)).label("Kveld")
        |        c.pill(c.tap.toggle(kitchen)).label("Morgen")
        |      }
        |    }
        |    (c.grid) {
        |      children {
        |        c.button("A", c.tap.toggle(kitchen))
        |        c.button("B", c.tap.toggle(kitchen))
        |      }
        |    }
        |  }
        |}
        |""".stripMargin
  )

  /** The shipped theme's classes on the cards that carry them. Its wire
    * snapshot would repeat [[cards]]': the snapshot strips the theme.
    */
  val theme: Entry = Entry(
    "theme",
    imports +
      """
        |local kitchen = dump.entities.light_kitchen
        |
        |card = (c.column) {
        |  children {
        |    c.title("Theme")
        |    c.entityCard(kitchen)
        |    c.toggle(kitchen)
        |    c.entitySlider(kitchen)
        |    c.pill(c.tap.toggle(kitchen))
        |    c.button("Toggle", c.tap.toggle(kitchen))
        |    (c.tabs) {
        |      tabs {
        |        ["One"] { c.title("One") }
        |        ["Two"] { c.title("Two") }
        |      }
        |    }
        |  }
        |}
        |""".stripMargin,
    themed = true
  )

  val all: List[Entry] = List(
    cards,
    parts,
    taps,
    branches,
    viewerDecisions,
    sets,
    readings,
    progress,
    charts,
    sliders,
    settings,
    steppers,
    outward,
    gauges,
    lightControls,
    sliderGroups,
    layout,
    pictures,
    theme
  )

  /** Those with a wire snapshot. */
  val wired: List[Entry] = all.filterNot(_ == theme)
}
