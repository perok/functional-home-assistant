package fh.view.build

import fh.view.runtime.validated
import fh.view.testkit.Sets

import fh.view.testkit.TestCard
import fh.view.testkit.Conds
import fh.view.testkit.asService

import fh.view.model.{
  CallDecl,
  IdKind,
  CardDef,
  CellKey,
  Dashboard,
  Fill,
  LayoutNode,
  Lit,
  Slot,
  Op,
  Part,
  Step,
  Value,
  ValueExpr
}
import scala.collection.immutable.ListMap
import fh.view.testkit.DashboardBuilders.{asComponent, asSet}
import fh.view.testkit.Sets.clausesOf
import fh.view.testkit.{
  FixtureEntity,
  FixtureEntries,
  HouseFixture,
  PklFixture,
  PklWorkspace,
  SmokeDashboard,
  TestPage,
  TextSnapshot
}
import io.circe.Json

class PklBuildSuite extends munit.FunSuite {

  /** Nested sets included. */
  private def sets(node: LayoutNode): List[Fill.Set] =
    node match {
      case c: LayoutNode.Component =>
        c.allChildren.flatMap(sets) ++
          c.set.toList.flatMap((_, s) => s :: s.nodes.flatMap(sets))
    }

  /** A slider's row: the `sliderHead` node in its `head` region. */
  /** A percent read: its attribute and its range. */
  private def percentOf(e: ValueExpr): Option[(String, Double, Double)] =
    def num(v: Value) = v match
      case Value.Literal(Lit.Whole(n)) => n.toDouble
      case Value.Literal(Lit.Real(d))  => d
      case _                           => Double.NaN
    (e.source, e.steps) match
      case (
            Value.Entity(_, Part.Attr(a), _, _),
            List(Step.Percent(lo, hi))
          ) =>
        Some((a, num(lo), num(hi)))
      case _ => None

  private def rowOf(node: LayoutNode.Component): LayoutNode.Component =
    node
      .regions("head")
      .collectFirst { case c: LayoutNode.Component => c }
      .getOrElse(fail(s"card '${node.card}' has no head node"))

  /** The `actions` region of a slider's head. */
  private def actionsOf(
      node: LayoutNode.Component
  ): List[LayoutNode.Component] =
    rowOf(node).regions.getOrElse("actions", Nil).collect {
      case c: LayoutNode.Component => c
    }

  private def cardNames(node: LayoutNode): List[String] =
    node match {
      case c: LayoutNode.Component =>
        c.card :: c.allChildren.flatMap(cardNames) ++
          c.set.toList.flatMap((_, s) => s.nodes.flatMap(cardNames))
    }

  test("PklBuild evaluates a pkl module to JSON via SourceEval dispatch") {
    val tmp = os.temp.dir()
    os.write(
      tmp / "test.pkl",
      """module test
        |
        |a = 1
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "test.pkl")
    assert(result.isRight, clue = result)
    val r = result.toOption.get
    assertEquals(r.value.hcursor.get[Int]("a").toOption, Some(1))
    assert(r.imports.contains(tmp / "test.pkl"))
  }

  test(
    "PklBuild renders an entry as `pkl eval -f json`: its output is honoured"
  ) {
    val tmp = os.temp.dir()
    os.write(
      tmp / "test.pkl",
      """module test
        |
        |a = 1
        |b: Int? = null
        |
        |output { renderer { converters { [Int] = (i) -> i + 1 } } }
        |""".stripMargin
    )
    val r = SourceEval.eval(tmp, "test.pkl").fold(e => fail(e), identity)
    assertEquals(r.value, Json.obj("a" -> Json.fromInt(2)))
  }

  test("PklBuild surfaces pkl errors as Left with file/line context") {
    val tmp = os.temp.dir()
    os.write(
      tmp / "bad.pkl",
      """module bad
        |
        |a: Int = "not an int"
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "bad.pkl")
    assert(result.isLeft, clue = result)
    assert(result.left.exists(_.contains("bad.pkl")), clue = result)
  }

  test("SourceEval rejects unknown extensions") {
    assert(SourceEval.eval(os.temp.dir(), "x.yaml").isLeft)
  }

  test("PklBuild.eval reports the entry's precise transitive imports only") {
    // An unrelated sibling that is never imported must stay out, unlike the
    // all-*.pkl superset fallback.
    val tmp = os.temp.dir()
    os.makeDir.all(tmp / "lib")
    os.write(
      tmp / "lib" / "helper.pkl",
      """module helper
        |answer = 42
        |""".stripMargin
    )
    os.write(
      tmp / "unrelated.pkl",
      """module unrelated
        |orphan = 1
        |""".stripMargin
    )
    os.write(
      tmp / "entry.pkl",
      """module entry
        |
        |import "lib/helper.pkl" as h
        |
        |x = h.answer
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "entry.pkl")
    assert(result.isRight, clue = result)
    val imports = result.toOption.get.imports

    assertEquals(
      imports,
      Set(
        tmp / "entry.pkl",
        tmp / "lib" / "helper.pkl"
      ),
      clue = imports
    )
    assert(!imports.contains(tmp / "unrelated.pkl"), clue = imports)
  }

  test(
    "PklBuild.eval excludes cache-backed @fh-dashboard imports from the watch set"
  ) {
    // `@fh-dashboard` is a cache package (ADR 0010): its `hass.pkl` resolves to
    // a `package://` URI, not a workspace file, so the import set is the probe
    // alone. `unrelated.pkl` guards against the all-*.pkl superset fallback.
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "unrelated.pkl",
      """module unrelated
        |orphan = 1
        |""".stripMargin
    )
    os.write(
      tmp / "probe.pkl",
      """import "@fh-dashboard/hass.pkl"
        |
        |light: hass.LightEntity = new { entity_id = "light.kitchen" }
        |id = light.entity_id
        |""".stripMargin
    )

    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val imports = result.toOption.get.imports

    assertEquals(imports, Set(tmp / "probe.pkl"), clue = imports)
    assert(!imports.contains(tmp / "unrelated.pkl"), clue = imports)
  }

  /** Bootstrap a package-form workspace at `tmp` and copy the library into
    * `tmp/lib/`, for relative `import "lib/<name>"` probes. Bootstrap seeds a
    * minimal dump so `@fh-home` resolves; [[writeDump]] overrides it.
    */
  private def copyLib(tmp: os.Path): Unit = {
    val _ = PklWorkspace.bootstrap(tmp)
    // The whole tree: a probe that copied only the files it names would fail on
    // whatever those import.
    os.copy(PklWorkspace.resourcesLib, tmp / "lib", replaceExisting = true)
  }

  /** Re-seed `@fh-home` from `source`. Its `import "@fh-dashboard/hass.pkl"`
    * then lands on the same `hass` identity `components.pkl` sees.
    */
  private def writeDump(tmp: os.Path, source: String): Unit =
    PklWorkspace.seedDump(tmp, source)

  private def evalProj(tmp: os.Path, entry: String) =
    SourceEval.eval(tmp, entry)

  /** A minimal published package over http, speaking the
    * `/system/pkl/packages/` protocol. Returns the port and a stop handle.
    */
  private def thirdPartyServer(): (Int, () => Unit) = {
    val zip = {
      val dir = os.temp.dir()
      os.write(dir / "mod.pkl", "greeting: String = \"from remote package\"\n")
      LibPackage.zipBytes(dir)
    }
    val metadata =
      s"""{"name":"thirdparty","packageUri":"package://fh.invalid/thirdparty@1.0.0",
         |"version":"1.0.0","packageZipUrl":"https://fh.invalid/thirdparty@1.0.0.zip",
         |"packageZipChecksums":{"sha256":"${LibPackage.sha256(
          zip
        )}"},"dependencies":{}}""".stripMargin
    val server = com.sun.net.httpserver.HttpServer
      .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      { ex =>
        val body: Array[Byte] = ex.getRequestURI.getPath match {
          case "/thirdparty@1.0.0.zip" => zip
          case "/thirdparty@1.0.0"     => metadata.getBytes
          case _                       => Array.emptyByteArray
        }
        if (body.isEmpty) ex.sendResponseHeaders(404, -1)
        else {
          ex.sendResponseHeaders(200, body.length.toLong)
          ex.getResponseBody.write(body)
        }
        ex.close()
      }
    )
    server.start()
    (server.getAddress.getPort, () => server.stop(0))
  }

  /** The staged workspace plus a remote dependency, mapped to the local server
    * by the manifest's own `evaluatorSettings.http.rewrites`, the documented
    * air-gap mechanism.
    */
  private def stageThirdParty(
      tmp: os.Path,
      port: Int,
      version: String
  ): Unit = {
    copyLib(tmp)
    writeThirdPartyManifest(tmp, port, version)
    os.write.over(
      tmp / "probe.pkl",
      """import "@thirdparty/mod.pkl" as m
        |msg: String = m.greeting
        |""".stripMargin
    )
  }

  private def writeThirdPartyManifest(
      tmp: os.Path,
      port: Int,
      version: String
  ): Unit =
    os.write.over(
      tmp / "PklProject",
      s"""amends ".fh/base.pkl"
         |evaluatorSettings {
         |  http {
         |    rewrites {
         |      ["https://fh.invalid/"] = "http://127.0.0.1:$port/"
         |    }
         |  }
         |  // This rewrite points somewhere base.pkl's instance-scoped entry
         |  // does not cover, so the origin has to be allowed too — exactly what
         |  // a user adding their own registry must do. Amending a Listing
         |  // APPENDS, so base.pkl's entries survive.
         |  allowedResources {
         |    "^http://127[.]0[.]0[.]1:$port/"
         |  }
         |}
         |dependencies {
         |  ["thirdparty"] { uri = "package://fh.invalid/thirdparty@$version" }
         |}
         |""".stripMargin
    )

  test(
    "a published third-party package resolves through the manifest's http.rewrites"
  ) {
    // The resolve path derives its HTTP client from the manifest's settings. A
    // hardcoded dummy died with "Dummy HTTP client cannot send request" on any
    // remote dep.
    val (port, stop) = thirdPartyServer()
    try {
      val tmp = os.temp.dir()
      stageThirdParty(tmp, port, "1.0.0")
      val result = evalProj(tmp, "probe.pkl")
      val msg = result.map(_.value.hcursor.get[String]("msg"))
      assertEquals(msg, Right(Right("from remote package")), clue = result)
    } finally stop()
  }

  test(
    "an unresolvable remote dep fails naming the package and keeps the lockfile"
  ) {
    val (port, stop) = thirdPartyServer()
    val tmp = os.temp.dir()
    stageThirdParty(tmp, port, "1.0.0")
    assert(evalProj(tmp, "probe.pkl").isRight)
    stop()
    val lockBefore = os.read(tmp / "PklProject.deps.json")

    // A version neither the warm cache nor the dead registry has: re-resolution
    // must fail loudly with pkl's error, and the previous lockfile must survive
    // (resolve-before-write).
    writeThirdPartyManifest(tmp, port, "2.0.0")
    val _ = os.mtime.set(tmp / "PklProject", System.currentTimeMillis() + 1000)
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isLeft, clue = result)
    assert(result.left.exists(_.contains("thirdparty")), clue = result)
    assertEquals(os.read(tmp / "PklProject.deps.json"), lockBefore)
  }

  test("hass.pkl types the dump's entity shapes with a generic fallback") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "lib/hass.pkl"
        |
        |// A capability whose values travel together is ONE nullable group on the
        |// domain class: null means unsupported, non-null means every field is
        |// there. Unmodelled attributes still land on the per-entity class.
        |class E_light_kitchen extends hass.LightEntity {
        |  icon: String = "mdi:bulb"
        |}
        |
        |light: E_light_kitchen = new {
        |  entity_id = "light.kitchen"
        |  friendly_name = "Kitchen"
        |  area_id = "kitchen"
        |  colourModes = new Listing { "color_temp" }
        |  colourTemp = new hass.ColourTemp { owner = light; min_kelvin = 2000; max_kelvin = 6535 }
        |  effects = new hass.Effects { list = new Listing { "colorloop" }; owner = light }
        |}
        |
        |// the group IS the predicate, and one guard yields every value in it
        |hasTemp = light.supportsColourTemp
        |kelvinSpan = light.colourTemp.max_kelvin - light.colourTemp.min_kelvin
        |effectNames = light.effects.list
        |
        |tv: hass.GenericEntity = new {
        |  entity_id = "media_player.tv"
        |  domain = "media_player"
        |}
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.downField("light").get[String]("domain").toOption,
      Some("light")
    )
    assertEquals(c.get[Boolean]("hasTemp").toOption, Some(true))
    assertEquals(c.get[Int]("kelvinSpan").toOption, Some(4535))
    assertEquals(
      c.get[List[String]]("effectNames").toOption,
      Some(List("colorloop"))
    )
    assertEquals(
      c.downField("tv").get[String]("domain").toOption,
      Some("media_player")
    )
    os.write.over(
      tmp / "probe.pkl",
      """module probe
        |import "lib/hass.pkl"
        |bad: hass.SensorEntity = new { entity_id = "NotAnId" }
        |""".stripMargin
    )
    assert(SourceEval.eval(tmp, "probe.pkl").isLeft)
  }

  /** `RegistryDump.transform`'s output shape. The friendly_name exercises
    * string escaping.
    */
  private val fakeTransformedDump = io.circe.parser
    .parse("""
      {
        "areas": {
          "kjokken": { "area_id": "kitchen_1", "floor_id": "g", "area_name": "Kjøkken" }
        },
        "floors": {
          "ground_floor": {
            "floor_id": "g",
            "floor_name": "Ground floor",
            "areas": {
              "kjokken": { "area_id": "kitchen_1", "floor_id": "g", "area_name": "Kjøkken" }
            }
          }
        },
        "entities": {
          "light_kitchen": {
            "entity_id": "light.kitchen",
            "friendly_name": "Kitchen \"main\" light",
            "domain": "light",
            "area_id": "kitchen_1",
            "floor_id": "g",
            "attributes": { "color_mode": "color_temp", "effect_list": ["colorloop"] }
          },
          "sensor_temp": {
            "entity_id": "sensor.temp",
            "friendly_name": null,
            "domain": "sensor",
            "area_id": "kitchen_1",
            "attributes": {}
          },
          "switch_garage": {
            "entity_id": "switch.garage",
            "friendly_name": "Garage",
            "domain": "switch",
            "attributes": {}
          }
        }
      }
    """)
    .toOption
    .get

  /** `body` in a workspace whose home has a few services, or what the author is
    * told.
    */
  private def withServices(body: String): Either[String, Json] = {
    val services = Json.obj(
      "light" -> Json.obj(
        "turn_on" -> Json.obj(
          "target" -> Json.fromString("needed"),
          "domains" -> Json.arr(Json.fromString("light")),
          "fields" -> io.circe.parser
            .parse("""{
              "brightness_pct": {"number": {"min": 0.0, "max": 100.0, "unit": "%"}},
              "transition": {"required": true, "number": {"min": 0.0, "max": 300.0, "unit": "seconds"}},
              "flash": {"select": {"options": ["long", {"value": "short", "label": "Short"}]}},
              "modes": {"select": {"options": ["a", "b"], "multiple": true}},
              "effect": {"text": {}},
              "white": {"boolean": {}},
              "class": {}
            }""")
            .fold(throw _, identity)
        )
      ),
      // Both are words of Pkl's own.
      "switch" -> Json.obj("open" -> Json.obj()),
      "homeassistant" -> Json.obj(
        "restart" -> Json.obj("target" -> Json.fromString("none"))
      )
    )
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(
      tmp,
      PklDump.render(
        fakeTransformedDump.deepMerge(Json.obj("services" -> services))
      )
    )
    os.write(
      tmp / "probe.pkl",
      s"""module probe
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-dashboard/query.pkl" as q
         |import "@fh-home/dump.pkl" as dump
         |
         |v = $body
         |""".stripMargin
    )
    evalProj(tmp, "probe.pkl").map(_.value)
  }

  test("the dump names every service, checked against what it acts on") {
    val light = "dump.entities.light_kitchen"
    def refused(body: String, says: String) = {
      val r = withServices(body)
      assert(r.left.exists(_.contains(says)), clue = r)
    }
    val fine = withServices(
      s"List(c.tap.call(dump.services.light.turn_on, $light).service, dump.services.`switch`.`open`.name)"
    )
    assertEquals(
      fine.flatMap(_.hcursor.get[List[String]]("v").left.map(_.message)),
      Right(List("light/turn_on", "switch/open"))
    )
    refused(s"c.tap.call(dump.services.light.turn_onn, $light)", "turn_on")
    refused(
      "c.tap.call(dump.services.light.turn_on, dump.entities.switch_garage)",
      "switch.garage is not light"
    )
    refused(
      s"c.tap.call(dump.services.homeassistant.restart, $light)",
      "does not act on anything named"
    )
    refused(s"""c.tap.call("light/turn_on", $light)""", "Service")
  }

  test("a service's data is typed by the fields Home Assistant lists") {
    def called(data: String) = withServices(
      s"""c.tap.call((dump.services.light.turn_on) { data { $data } }, dump.entities.light_kitchen)
         |  .with("mine", true).data.toMap()""".stripMargin
    ).flatMap(_.hcursor.get[Json]("v").left.map(_.message))
    def refused(data: String, says: String) = {
      val r = called(data)
      assert(r.left.exists(_.contains(says)), clue = r)
    }
    // A `transition` past its range: that is the slider's in HA's form, which
    // the service takes more than.
    assertEquals(
      called(
        "brightness_pct = 50; transition = 600; flash = \"short\"; effect = 3; " +
          "modes = List(\"a\"); white = false; `class` { tag = \"door\"; list = List(1, \"b\"); actions { new { title = \"Close\" } } }"
      ),
      io.circe.parser
        .parse("""{
        "brightness_pct": 50, "transition": 600, "flash": "short", "effect": 3,
        "modes": ["a"], "white": false, "class": {"tag": "door", "list": [1, "b"], "actions": [{"title": "Close"}]},
        "mine": true
      }""")
        .left
        .map(_.message)
    )
    // What is not set is not sent.
    assertEquals(
      called(""),
      Right(Json.obj("mine" -> Json.True))
    )
    refused("brightnes_pct = 50", "brightness_pct")
    refused("brightness_pct = 255", "isBetween(0, 100)")
    refused("flash = \"quick\"", "\"long\"|\"short\"")
    refused("transition = \"slow\"", "Number")
  }

  test("an error in our library is told at the author's line") {
    val told = withServices(
      """dump.entities.light_kitchen.attrs.rgb_color"""
    ).left.getOrElse("")
    assert(told.contains("no attribute 'rgb_color'"), clue = told)
    assert(told.contains("at probe#v"), clue = told)
    assert(!told.contains("fh-dashboard@"), clue = told)
    assert(!told.contains("pkl.base"), clue = told)
  }

  test("an entity of any kind offers what Home Assistant documents for it") {
    val kinds = HassAttributes.ofDomain.toList.map((domain, names) =>
      // The one every light has, whatever its colour modes.
      domain -> (if (domain == "light") "color_mode" else names.min)
    )
    val d = PklFixture.buildDashboard(
      "attrs",
      s"""amends "@fh-dashboard/entry.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |card = c.column(new {
         |${kinds
          .map((domain, name) =>
            s"  c.label(dump.entities.${domain}_one.attrs.$name)"
          )
          .mkString("\n")}
         |})
         |""".stripMargin,
      HouseFixture.dumpWith(
        kinds.map((domain, _) =>
          FixtureEntity(s"$domain.one", "on", Map.empty)
        )*
      )
    )
    assertEquals(d.validated.left.toOption, None)
  }

  test("a set nobody said how to show cannot be placed") {
    val told = withServices(
      "(c.column) { children { q.from(dump.lights.all).build() } }"
    )
    assert(told.left.exists(_.contains("render")), clue = told)
  }

  test("a dashboard's service the home lacks is named") {
    val d = pipeline(FixtureEntries.taps)
    val called = DashboardBuild.unknownServices(Json.obj(), List(d))
    assert(called.nonEmpty)
    val known = Json.fromFields(
      called.map(_.split("/", 2)).groupMap(_(0))(_(1)).toList.map {
        (domain, services) =>
          domain -> Json.fromFields(services.map(_ -> Json.obj()))
      }
    )
    assertEquals(
      DashboardBuild.unknownServices(known, List(d)),
      Nil
    )
  }

  test("PklDump.render emits typed declarations, plain when legal") {
    val src = PklDump.render(fakeTransformedDump)
    // By alias, not a file sibling: the alias lands `hass` on the URI
    // `components.pkl` sees (ADR 0010, "Module identity").
    assert(src.contains("import \"@fh-dashboard/hass.pkl\""), clue = src)
    // A class per entity, extending the domain class (ADR 0013).
    assert(
      src.contains("class E_light_kitchen extends hass.LightEntity"),
      clue = src
    )
    assert(
      src.contains("const hidden e_light_kitchen: E_light_kitchen"),
      clue = src
    )
    assert(src.contains("class Area_kjokken extends hass.Area"), clue = src)
    assert(
      src.contains("class Floor_ground_floor extends hass.Floor"),
      clue = src
    )
    assert(
      src.contains("friendly_name = \"Kitchen \\\"main\\\" light\""),
      clue = src
    )
    // Narrowed to non-null on the class of the entity that has one (ADR 0013).
    assert(
      src.contains(
        "hidden effects: hass.Effects = new { owner = e_light_kitchen; list = new Listing { \"colorloop\" } }"
      ),
      clue = src
    )
    assert(
      src.contains("allWithHidden = List(light_kitchen, sensor_temp)"),
      clue = src
    )
    // `///` doc lines are skipped: their markdown backticks are not quoting.
    val code = src.linesIterator.filterNot(_.trim.startsWith("///"))
    assert(!code.exists(_.contains("`")), clue = src)
  }

  test("PklDump.render backticks reserved-word and digit-leading names") {
    // "New" slugs to the keyword `new`, "3rd floor" to the digit-leading
    // `3rd_floor`.
    val awkwardDump = io.circe.parser
      .parse("""
        {
          "areas": {
            "new": { "area_id": "new_1", "floor_id": "f3", "area_name": "New" }
          },
          "floors": {
            "3rd_floor": {
              "floor_id": "f3",
              "floor_name": "3rd floor",
              "areas": {
                "new": { "area_id": "new_1", "floor_id": "f3", "area_name": "New" }
              }
            }
          },
          "entities": {
            "light_lamp": {
              "entity_id": "light.lamp",
              "friendly_name": "Lamp",
              "domain": "light",
              "area_id": "new_1",
              "floor_id": "f3",
              "attributes": {}
            }
          }
        }
      """)
      .toOption
      .get
    val src = PklDump.render(awkwardDump)
    // The `Area_`/`Floor_` prefix makes the class names legal, so only the bare
    // slug used as a property key is ticked.
    assert(src.contains("class Area_new extends hass.Area"), clue = src)
    assert(src.contains("class Floor_3rd_floor extends hass.Floor"), clue = src)
    assert(src.contains("`new`: Area_new = new {}"), clue = src)
    assert(src.contains("`3rd_floor`: Floor_3rd_floor = new {}"), clue = src)
    assert(src.contains("areas = List(`new`)"), clue = src)
    assert(
      src.contains("const hidden e_light_lamp: E_light_lamp"),
      clue = src
    )

    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, src)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-home/dump.pkl" as dump
        |
        |areaId = dump.areas.`new`.area_id
        |floorName = dump.floors.`3rd_floor`.floor_name
        |viaFloor = dump.floors.`3rd_floor`.`new`.light_lamp.entity_id
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(c.get[String]("areaId").toOption, Some("new_1"))
    assertEquals(c.get[String]("floorName").toOption, Some("3rd floor"))
    assertEquals(c.get[String]("viaFloor").toOption, Some("light.lamp"))
  }

  test("a tap declares exactly the call it makes, on any target (#389)") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(fakeTransformedDump))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-home/dump.pkl" as dump
        |
        |node = (c.column) {
        |  children {
        |    c.button("Off", c.tap.lights.off(dump.areas.kjokken))
        |    c.button("Floor", c.tap.call(c.tap.service("switch/turn_off"), dump.floors.ground_floor))
        |    c.button("Toggle", c.tap.toggle(dump.entities.light_kitchen))
        |    c.entityCard(dump.entities.light_kitchen)
        |      .tapAction(c.tap.call(c.tap.service("light/turn_on"), dump.entities.light_kitchen).with("effect", "colorloop"))
        |  }
        |}
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    val node =
      c.downField("node").as[LayoutNode].fold(e => fail(e.toString), identity)
    val dashboard = Dashboard(cards = Map.empty, card = node)
    def lit(s: String) = ValueExpr.literal(s)
    def on(key: IdKind, id: String) = ListMap(key -> List(lit(id)))
    assertEquals(
      dashboard.calls.values.toSet,
      Set(
        CallDecl.Service(lit("light/turn_off"), on(IdKind.Area, "kitchen_1")),
        CallDecl.Service(lit("switch/turn_off"), on(IdKind.Floor, "g")),
        CallDecl
          .Service(lit("light/toggle"), on(IdKind.Entity, "light.kitchen")),
        CallDecl.Service(
          lit("light/turn_on"),
          on(IdKind.Entity, "light.kitchen"),
          ListMap("effect" -> lit("colorloop"))
        )
      )
    )
  }

  test("generated dump.pkl evaluates against hass.pkl with dot-path access") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(fakeTransformedDump))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-home/dump.pkl" as dump
        |
        |flat = dump.entities.light_kitchen.entity_id
        |viaFloor = dump.floors.ground_floor.kjokken.light_kitchen.entity_id
        |areaLightCount = hass.lights(dump.areas.kjokken.all).length
        |noArea = dump.entities.switch_garage.entity_id
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(c.get[String]("flat").toOption, Some("light.kitchen"))
    assertEquals(c.get[String]("viaFloor").toOption, Some("light.kitchen"))
    assertEquals(c.get[Int]("areaLightCount").toOption, Some(1))
    assertEquals(c.get[String]("noArea").toOption, Some("switch.garage"))
  }

  test("every namespace answers `all`: floors by level, the rest by name") {
    val house = io.circe.parser
      .parse("""
        {
          "areas": {
            "all": { "area_id": "all_1", "area_name": "All" },
            "bad": { "area_id": "bad_1", "area_name": "Bad" }
          },
          "floors": {
            "loft": { "floor_id": "l", "floor_name": "Loft", "level": 2 },
            "shed": { "floor_id": "s", "floor_name": "Shed" },
            "cellar": { "floor_id": "c", "floor_name": "Cellar", "level": -1 },
            "ground": { "floor_id": "g", "floor_name": "Ground", "level": 0 }
          },
          "devices": { "hub": { "device_id": "d1", "device_name": "Hub" } },
          "users": { "peri": { "user_id": "u1", "user_name": "Peri" } },
          "entities": {}
        }
      """)
      .toOption
      .get
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(house))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-home/dump.pkl" as dump
        |
        |floors = dump.floors.all.map((f) -> f.floor_id)
        |areas = dump.areas.all.map((a) -> a.area_id)
        |renamed = dump.areas.all_area.area_id
        |devices = dump.devices.all.map((d) -> d.device_id)
        |users = dump.users.all.map((u) -> u.user_id)
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.get[List[String]]("floors").toOption,
      Some(List("c", "g", "l", "s"))
    )
    assertEquals(
      c.get[List[String]]("areas").toOption,
      Some(List("all_1", "bad_1"))
    )
    assertEquals(c.get[String]("renamed").toOption, Some("all_1"))
    assertEquals(c.get[List[String]]("devices").toOption, Some(List("d1")))
    assertEquals(c.get[List[String]]("users").toOption, Some(List("u1")))
  }

  test("a floor's area named like one of the floor's own fields is renamed") {
    val house = io.circe.parser
      .parse("""
        {
          "areas": {
            "level": { "area_id": "lv", "area_name": "Level" },
            "areas": { "area_id": "ar", "area_name": "Areas" },
            "all": { "area_id": "al", "area_name": "All" },
            "hall": { "area_id": "h", "area_name": "Hall" }
          },
          "floors": {
            "ground": {
              "floor_id": "g", "floor_name": "Ground", "level": 0,
              "areas": { "level": {}, "areas": {}, "all": {}, "hall": {} }
            }
          },
          "entities": {}
        }
      """)
      .toOption
      .get
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(house))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-home/dump.pkl" as dump
        |
        |local g = dump.floors.ground
        |level = g.level
        |areas = g.areas.map((a) -> a.area_id)
        |renamed = List(g.level_area, g.areas_area, g.all_area).map((a) -> a.area_id)
        |kept = g.hall.area_id
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(c.get[Int]("level").toOption, Some(0))
    assertEquals(
      c.get[List[String]]("areas").toOption,
      Some(List("al", "ar", "h", "lv"))
    )
    assertEquals(
      c.get[List[String]]("renamed").toOption,
      Some(List("lv", "ar", "al"))
    )
    assertEquals(c.get[String]("kept").toOption, Some("h"))
    val warned = PklDump.warnings(house)
    List("level", "areas", "all").foreach { slug =>
      assert(warned.exists(_.contains(s"${slug}_area")), clue = warned)
    }
  }

  test("the names a floor's area gives way to are exactly hass.Floor's own") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(HouseFixture.transformedDump))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "pkl:reflect"
        |import "@fh-dashboard/hass.pkl"
        |
        |names = reflect.Class(hass.Floor).properties.keys.toList()
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    assertEquals(
      result.toOption.get.value.hcursor.get[Set[String]]("names").toOption,
      Some(PklDump.FloorMembers)
    )
  }

  test("an entity hidden in HA is off every default list, and still named") {
    val stashed = io.circe.parser
      .parse("""
        { "entities": { "light_stashed": {
            "entity_id": "light.stashed", "domain": "light",
            "area_id": "kitchen_1", "floor_id": "g", "id_hidden": true,
            "attributes": {} } } }
      """)
      .toOption
      .get
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(fakeTransformedDump.deepMerge(stashed)))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-home/dump.pkl" as dump
        |
        |house = dump.lights.all.map((e) -> e.entity_id)
        |room = hass.lights(dump.areas.kjokken.all).length
        |floor = hass.lights(dump.floors.ground_floor.all).length
        |withHidden = hass.lights(dump.entities.allWithHidden).length
        |byName = dump.entities.light_stashed.entity_id
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.get[List[String]]("house").toOption,
      Some(List("light.kitchen"))
    )
    assertEquals(c.get[Int]("room").toOption, Some(1))
    assertEquals(c.get[Int]("floor").toOption, Some(1))
    assertEquals(c.get[Int]("withHidden").toOption, Some(2))
    assertEquals(c.get[String]("byName").toOption, Some("light.stashed"))
  }

  test("a modelled domain's house-wide list is derived, and partitions `all`") {
    // The generator fills each namespace; `dump.locks.all` comes from the base's
    // selector. A domain modelled in `hass.pkl` but left in `generic` reads as
    // "no locks in this house", silently.
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(
      tmp,
      PklDump.render(
        io.circe.parser
          .parse("""
            {
              "areas": {},
              "floors": {},
              "entities": {
                "lock_front": {
                  "entity_id": "lock.front", "domain": "lock",
                  "attributes": { "supported_features": 1 }
                },
                "media_player_tv": {
                  "entity_id": "media_player.tv", "domain": "media_player",
                  "attributes": {}
                }
              }
            }
          """)
          .toOption
          .get
      )
    )
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-home/dump.pkl" as dump
        |
        |lockIds = dump.locks.all.map((l) -> l.entity_id)
        |latch = dump.locks.all.first.supportsOpen
        |genericIds = dump.generic.all.map((e) -> e.entity_id)
        |allCount = dump.entities.all.length
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.get[List[String]]("lockIds").toOption,
      Some(List("lock.front"))
    )
    assertEquals(c.get[Boolean]("latch").toOption, Some(true))
    assertEquals(
      c.get[List[String]]("genericIds").toOption,
      Some(List("media_player.tv"))
    )
    assertEquals(c.get[Int]("allCount").toOption, Some(2))
  }

  test("a scene, a script and both buttons are typed, listed and fired") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(
      tmp,
      PklDump.render(
        io.circe.parser
          .parse("""
            {
              "areas": {},
              "floors": {},
              "entities": {
                "light_sofa": {
                  "entity_id": "light.sofa", "domain": "light", "attributes": {}
                },
                "scene_kveld": {
                  "entity_id": "scene.kveld", "domain": "scene",
                  "attributes": {}, "members": ["light.sofa"]
                },
                "script_night": {
                  "entity_id": "script.night", "domain": "script", "attributes": {}
                },
                "button_restart": {
                  "entity_id": "button.restart", "domain": "button", "attributes": {}
                },
                "input_button_bell": {
                  "entity_id": "input_button.bell", "domain": "input_button",
                  "attributes": {}
                }
              }
            }
          """)
          .toOption
          .get
      )
    )
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-home/dump.pkl" as dump
        |import "@fh-dashboard/components.pkl" as c
        |
        |scenes = dump.scenes.all.map((s) -> s.entity_id)
        |sets = dump.scenes.kveld.members.map((m) -> m.entity_id)
        |fired = (dump.scripts.all + dump.buttons.all + dump.inputButtons.all)
        |  .map((x) -> c.tap.activate(x).service)
        |sceneTap = c.tap(dump.scenes.kveld).service
        |genericCount = dump.generic.all.length
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.get[List[String]]("scenes").toOption,
      Some(List("scene.kveld"))
    )
    assertEquals(
      c.get[List[String]]("sets").toOption,
      Some(List("light.sofa"))
    )
    assertEquals(
      c.get[List[String]]("fired").toOption,
      Some(List("script/turn_on", "button/press", "input_button/press"))
    )
    assertEquals(c.get[String]("sceneTap").toOption, Some("scene/turn_on"))
    assertEquals(c.get[Int]("genericCount").toOption, Some(0))
  }

  test("every domain namespace is its selector over `dump.entities.all`") {
    // The generator decides which namespace an entity lands in; the selectors
    // are what an author filters a scope with. One house holding every domain
    // must give the same answer both ways, and name each member once.
    val tmp = os.temp.dir()
    copyLib(tmp)
    val domains = List(
      "light",
      "lock",
      "sensor",
      "binary_sensor",
      "switch",
      "scene",
      "script",
      "button",
      "input_button",
      "number",
      "media_player"
    )
    val entities = domains.map { d =>
      s""""${d}_a": { "entity_id": "$d.a", "domain": "$d", "attributes": {} }"""
    } :+
      """"scene_all": { "entity_id": "scene.all", "domain": "scene", "attributes": {} }"""
    writeDump(
      tmp,
      PklDump.render(
        io.circe.parser
          .parse(
            s"""{ "areas": {}, "floors": {}, "entities": { ${entities.mkString(
                ","
              )} } }"""
          )
          .toOption
          .get
      )
    )
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-home/dump.pkl" as dump
        |
        |local all = dump.entities.all
        |local ids = (xs: List<hass.Entity>) -> xs.map((e) -> e.entity_id)
        |agree = List(
        |  dump.lights.all == hass.lights(all),
        |  dump.locks.all == hass.locks(all),
        |  dump.sensors.all == hass.sensors(all),
        |  dump.binarySensors.all == hass.binarySensors(all),
        |  dump.switches.all == hass.switches(all),
        |  dump.scenes.all == hass.scenes(all),
        |  dump.scripts.all == hass.scripts(all),
        |  dump.buttons.all == hass.buttons(all),
        |  dump.inputButtons.all == hass.inputButtons(all),
        |  dump.generic.all == hass.generic(all)
        |)
        |generic = ids.apply(dump.generic.all)
        |byName = List(dump.lights.a, dump.scenes.a, dump.scenes.all_scene).map((e) -> e.entity_id)
        |count = all.length
        |""".stripMargin
    )

    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(
      c.get[List[Boolean]]("agree").toOption,
      Some(List.fill(10)(true))
    )
    assertEquals(
      c.get[List[String]]("generic").toOption,
      Some(List("media_player.a", "number.a"))
    )
    assertEquals(
      c.get[List[String]]("byName").toOption,
      Some(List("light.a", "scene.a", "scene.all"))
    )
    assertEquals(c.get[Int]("count").toOption, Some(12))
  }

  test("a bare `new Theme {}` is a whole theme, popups included") {
    // Every Theme property has a default, so a third-party theme states only
    // what it changes. What the defaults must still give: a frame that passes
    // validation and hosts a popup without a warning, and the HA tokens every
    // `--fh-*` variable a card reads falls back to.
    val dashboard = PklFixture.buildSiteDashboard(
      "bare",
      """amends "@fh-dashboard/site.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-dashboard/theme.pkl" as th
        |import "@fh-home/dump.pkl" as dump
        |theme = new th.Theme {}
        |card = (c.islands) {
        |  islands {
        |    ["bare"] {
        |      card = (c.column) {
        |        children {
        |          c.button("Open", c.view.popup("x", c.title("x")))
        |          c.entitySlider(dump.lights.all.first)
        |        }
        |      }
        |    }
        |  }
        |}
        |""".stripMargin
    )
    assertEquals(dashboard.validate(), Nil)
    assert(TestPage.popups(dashboard).nonEmpty, clue = dashboard.card)
    val theme = dashboard.theme.getOrElse(fail("no theme"))
    assertEquals(theme.tokens.get("primary-color"), Some("#03a9f4"))
    assert(theme.tokensDark.nonEmpty)
    // The slider card's CSS makes its range input inert on touch and relies on
    // its own gesture script to drive it, whatever the theme.
    assertEquals(theme.inlineScripts, Nil)
    val script =
      fh.view.runtime.linkedOf(fh.view.runtime.TestRenderer(dashboard))._2
    assert(script.contains("pointerdown"), clue = script)
  }

  test(
    "theme-beer.pkl emits the {tokens, tokensDark, stylesheets, styles} shape, its container on the page's main"
  ) {
    // The probe re-exposes the theme so the assertions read a pinned shape,
    // independent of the lib module's other exports.
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |import "lib/theme-beer.pkl" as themeMod
        |theme = themeMod.theme
        |""".stripMargin
    )
    val result = SourceEval.eval(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val probe = result.toOption.get.value.hcursor
    val theme = probe.downField("theme")
    assertEquals(
      theme.downField("classes").get[String]("fh-main").toOption,
      Some("fh-main responsive")
    )
    assertEquals(
      theme.downField("tokens").get[String]("primary-color").toOption,
      Some("#326765")
    )
    assert(
      theme.downField("tokensDark").keys.exists(_.nonEmpty),
      clue = result
    )
    assert(
      theme
        .get[List[String]]("stylesheets")
        .toOption
        .exists(_.exists(_.contains("beercss"))),
      clue = result
    )
    // Deferred and nowhere in the blocking list, or a second render-blocking
    // `<link>` for the same URL undoes the deferral.
    assert(
      theme
        .get[List[String]]("deferredStylesheets")
        .toOption
        .exists(_.exists(_.contains("materialdesignicons"))),
      clue = result
    )
    assert(
      !theme
        .get[List[String]]("stylesheets")
        .toOption
        .exists(_.exists(_.contains("materialdesignicons"))),
      clue = result
    )
    // The text font stays blocking: swapping it mid-paint reflows every line
    // (see `interCdn`).
    assert(
      theme
        .get[List[String]]("stylesheets")
        .toOption
        .exists(_.exists(_.contains("inter"))),
      clue = result
    )
    // A theme's `styles` is the paint layer (ADR 0020), so it must carry the
    // palette, including the `--fh-*` re-pointing the cards' colours resolve
    // to.
    assert(
      theme.get[String]("styles").toOption.exists(_.contains("--fh-text-dim:")),
      clue = result
    )
    assert(
      !theme.get[String]("styles").toOption.exists(_.contains(".fh-row{")),
      clue = "the layout contract must not be back in the theme: " + result
    )
    assert(
      !theme
        .get[List[String]]("inlineScripts")
        .toOption
        .exists(_.exists(_.contains("pointerdown"))),
      clue = "the slider's gesture script is the card's, not the theme's: " +
        result
    )
  }

  // What the guides say each role can do, as the author would write it (ADR
  // 0015): neither a template nor CEL in the first two.
  test("a room's card is a function of parts") {
    val d = PklFixture.snippet(
      """local function room(name, lights) = c.card(new {
        |  (c.title(name)) {
        |    start { c.icon("mdi:sofa") }
        |    end { c.tap.toggle(lights.first) }
        |  }
        |  for (l in lights) { c.entitySlider(l) }
        |})
        |card = c.column(new { room("Sofa", dump.lights.all); room("Hall", dump.lights.all) })
        |""".stripMargin
    )
    assert(
      Set("card", "icon", "sectionHead", "slider").subsetOf(d.cards.keySet),
      clue = d.cards.keySet
    )
  }

  test("a shipped card takes more beside and under its text") {
    val d = PklFixture.snippet(
      """card = (c.entityCard(dump.lights.all.first)) {
        |  end { c.its.toggle }
        |  bottom { c.label("Reading lamp"); c.row(new { c.toggle(dump.lights.all.first) }) }
        |}
        |""".stripMargin
    )
    assert(
      Set("tile", "button", "label", "switch").subsetOf(d.cards.keySet),
      clue = d.cards.keySet
    )
  }

  test("a theme of one's own is the default one amended") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "mine.pkl",
      s"""import "@fh-dashboard/theme-beer.pkl" as beer
         |theme = (beer.theme) {
         |  palette = "dusk"
         |  styles = super.styles + ".fh-card{border-radius:0}"
         |}
         |""".stripMargin
    )
    val styles = evalProj(tmp, "mine.pkl").toOption
      .flatMap(
        _.value.hcursor.downField("theme").get[String]("styles").toOption
      )
      .getOrElse("")
    assert(styles.endsWith(".fh-card{border-radius:0}"), clue = styles)
    assert(styles.contains("--fh-raise"), clue = styles)
  }

  test("a dashboard's registry is the cards it uses, and so is its CSS") {
    val dashboard = PklFixture.buildDashboard(
      "used",
      """amends "@fh-dashboard/entry.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |card = (c.column) { children { c.title("only this") } }
        |""".stripMargin
    )
    // The page card and its popups group come with every dashboard.
    assertEquals(
      dashboard.cards.keySet,
      Set("page", "group_div__false", "fhcol", "sectionTitle")
    )
    // The slider's structure CSS ships with a slider, not with every page.
    assert(
      !dashboard.cards.values.exists(_.css.contains(".fh-slider-head{")),
      clue = dashboard.cards.keySet
    )
  }

  test("a node on the wire names its card and does not carry it") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |import "@fh-dashboard/components.pkl" as c
        |node = new c.SectionTitle { text = "x" }
        |""".stripMargin
    )
    val nodeResult = evalProj(tmp, "probe.pkl")
    assert(nodeResult.isRight, clue = nodeResult)
    val nodeKeys =
      nodeResult.toOption.get.value.hcursor.downField("node").keys
    assert(
      nodeKeys.exists(ks => !ks.exists(_ == "cardDef")),
      clue = nodeKeys
    )
  }

  /** The shipped starter, against a house that populates its "Low battery"
    * section, which `HouseFixture` does not: a set member's popup is collected
    * as any other.
    */
  test("the starter's low-battery cards' more-info popups are on the page") {
    val dump = HouseFixture.dumpWith(
      FixtureEntity(
        "sensor.remote_battery",
        "7",
        Map(
          "friendly_name" -> Json.fromString("Remote Battery"),
          "device_class" -> Json.fromString("battery"),
          "unit" -> Json.fromString("%")
        )
      )
    )
    val built = PklFixture.eval("site", AddonBootstrap.starterSite, dump)
    val home = built.value.hcursor
      .downField("islands")
      .downField("home")
      .focus
      .getOrElse(fail("the starter names no dashboard 'home'"))
    val d = home.as[Dashboard].fold(err => fail(s"decode: $err"), identity)
    assert(
      TestPage.popups(d).contains("moreinfo_sensor_remote_battery"),
      clue = TestPage.popups(d).keySet
    )
  }

  /** "Renders on any installation" is the starter's design property, so it is
    * checked against a dump it was not written for: `HouseFixture` has no
    * switches.
    */
  test("the bundled starter dashboard builds against an arbitrary house") {
    val d = PklFixture.buildSiteDashboard(
      "home",
      fh.view.build.AddonBootstrap.starterSite
    )
    assertEquals(d.validate(), Nil)
    // The layout names no concrete entity; the sections are queries over the
    // dump's lists. Only the code after `card =` is checked: the header
    // mentions `dump.entities.`.
    val layout = AddonBootstrap.starterSite.dropWhile(_ != '\n')
    assert(
      !layout.substring(layout.indexOf("card =")).contains("dump.entities")
    )

    val sets = {
      def walk(n: LayoutNode): List[Fill.Set] = n match {
        case c: LayoutNode.Component =>
          c.set.map(_._2).toList ++ c.allChildren.flatMap(walk)
      }
      walk(d.card)
    }
    assertEquals(sets.length, 3, clue = sets)
    // The on light keeps both renderings because the guard is live.
    val lights = sets.head
    assertEquals(
      lights.candidates.sorted,
      List("light.kitchen", "light.living_room")
    )
    assertEquals(lights.clausesOf("light.kitchen").length, 2)
    // No candidates builds; it is not an error.
    assertEquals(sets(1).candidates, Nil)
    // `device_class` is registry data, so the temperature sensor is selected
    // out at build time.
    assertEquals(sets(2).candidates, Nil)
  }

  /** A test dashboard through the build's own steps: decoded and validated. */
  private def pipeline(e: FixtureEntries.Entry): Dashboard = {
    val built = PklFixture.eval(e.slug, e.source, e.dump)
    val d =
      built.value.as[Dashboard].fold(err => fail(s"decode: $err"), identity)
    assertEquals(
      d.validate(SourceEval.literalLocator(built.imports)),
      Nil,
      clue = e.slug
    )
    d
  }

  test("every test dashboard builds through the full pipeline and validates") {
    FixtureEntries.all.foreach(pipeline)
  }

  test("the taps dashboard collects its popups") {
    val d = pipeline(FixtureEntries.taps)
    assert(
      Set("fhcol", "sectionTitle", "tile", "entityInfo", "button", "popup")
        .subsetOf(d.cards.keySet),
      clue = d.cards.keySet
    )
    // One per id: the light's two openers share its more-info, and the lock's
    // "Open" is on the page and again inside the lock's more-info.
    assertEquals(
      TestPage.popups(d).keySet,
      Set(
        "detail",
        "inline",
        "moreinfo_light_kitchen",
        "moreinfo_lock_front_door",
        "confirm_open_lock_front_door"
      )
    )
    // The fixture light reports no colour modes, so its controls are a
    // tappable card, not a slider.
    assertEquals(
      cardNames(TestPage.popups(d)("moreinfo_light_kitchen")),
      List(
        "popup",
        "fhcol",
        "tile",
        "fhcol",
        "tile",
        "entityInfo",
        "button",
        // The header, ending on the ✕.
        "sectionHead",
        "button"
      )
    )
  }

  test("the sets dashboard keeps its sets") {
    val d = pipeline(FixtureEntries.sets)
    assertEquals(sets(d.card).size, 2, clue = d.card)
  }

  test("the branches dashboard builds tabs + If into picks") {
    val d = pipeline(FixtureEntries.branches)
    assert(
      d.cards.contains("tabs") && d.cards.contains("ifhost"),
      clue = d.cards.keySet
    )
    // The picks are derived from the choices' `Chosen` fills.
    val cases = d.picks.values.flatMap(_.cases).toSet
    assert(cases.sizeIs >= 2, clue = cases)
    assert(d.picks.values.exists(_.choice.otherwise.isDefined), clue = d.picks)
  }

  private def probeComponent(body: String): LayoutNode.Component = {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      s"""module probe
         |
         |import "@fh-dashboard/hass.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |
         |$body
         |
         |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    result.toOption.get.value.hcursor
      .downField("node")
      .as[LayoutNode]
      .toOption
      .get
      .asComponent
  }

  test("a clause node NAMES its candidate, and bakes its label") {
    // A clause knows its candidate: the id is a literal slot and the name is
    // baked, so neither costs a runtime read.
    val set = probeSet(
      """node = q.from(hass.lights(dump.areas.stue.all)).render((e) -> c.entityCard(e)).build()"""
    )
    val node = set
      .clausesOf("light.taklys")
      .head
      .node
      .asComponent
    assertEquals(node.valueSlots("entity_id").literal, Some("light.taklys"))
    assertEquals(node.valueSlots("label").literal, Some("Taklys"))
  }

  /** Over the real dump: the Pkl-to-model path `SetSuite` picks up from. */
  private def probeSet(body: String): Fill.Set = probeNode(body).asSet

  /** The node holding the set: its `group`. */
  private def probeNode(body: String): LayoutNode.Component = {
    val tmp = os.temp.dir()
    copyLib(tmp)
    writeDump(tmp, PklDump.render(setDump))
    os.write(
      tmp / "probe.pkl",
      s"""module probe
         |
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-dashboard/query.pkl" as q
         |import "@fh-dashboard/hass.pkl"
         |import "@fh-home/dump.pkl" as dump
         |
         |$body
         |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    result.toOption.get.value.hcursor
      .downField("node")
      .as[LayoutNode]
      .toOption
      .get
      .asComponent
  }

  // Two lights in `stue`, one in `bad`, plus a motion sensor to gate them on.
  private def setDump = io.circe.parser
    .parse("""
      {
        "areas": {
          "stue": { "area_id": "stue", "area_name": "Stue" },
          "bad": { "area_id": "bad", "area_name": "Bad" }
        },
        "entities": {
          "light_taklys": {
            "entity_id": "light.taklys", "friendly_name": "Taklys",
            "domain": "light", "area_id": "stue", "attributes": {}
          },
          "light_lampe": {
            "entity_id": "light.lampe", "friendly_name": "Lampe",
            "domain": "light", "area_id": "stue", "attributes": {}
          },
          "light_bad": {
            "entity_id": "light.bad", "friendly_name": "Bad",
            "domain": "light", "area_id": "bad", "attributes": {}
          },
          "sensor_motion": {
            "entity_id": "binary_sensor.motion", "friendly_name": "Motion",
            "domain": "binary_sensor", "area_id": "stue", "attributes": {}
          }
        }
      }
    """)
    .toOption
    .get

  test("a query over the real dump decodes as a set the renderer can consume") {
    // A registry condition selects and never reaches the wire; a live one
    // becomes the member's guard.
    val set = probeSet(
      """node = q.from(hass.lights(dump.areas.stue.all))
        |  .where(q.eq(q.stateProp, "on"))
        |  .render((e) -> c.entityCard(e))
        |  .build()""".stripMargin
    )
    assertEquals(set.candidates.sorted, List("light.lampe", "light.taklys"))
    val clause = set.clausesOf("light.taklys").head
    assertEquals(
      clause.when,
      Some(Conds.cmp("state", Op.Eq, Json.fromString("on")))
    )
    val node = clause.node.asComponent
    assertEquals(node.subjectEntity, Some("light.taklys"))
    assertEquals(set.liveEntities.sorted, set.candidates.sorted)
  }

  test("a cross-entity guard rides as `entity`, and joins liveEntities") {
    // The sensor is not a candidate, so only the guard names it. `liveEntities`
    // must learn it from there or the members are never woken.
    val set = probeSet(
      """node = q.from(hass.lights(dump.areas.stue.all) + hass.lights(dump.areas.bad.all))
        |  .where(q.candidate((_e) -> q.entity(dump.areas.stue.sensor_motion).stateIs("on")))
        |  .render((e) -> c.entityCard(e))
        |  .build()""".stripMargin
    )
    val guard = set.clausesOf("light.taklys").head.when.get
    assertEquals(
      guard,
      Conds.cmp(
        "state",
        Op.Eq,
        Json.fromString("on"),
        Some("binary_sensor.motion")
      )
    )
    assert(
      set.liveEntities.contains("binary_sensor.motion"),
      clue = set.liveEntities
    )
    assert(
      !set.candidates.contains("binary_sensor.motion"),
      clue = set.candidates
    )
  }

  test("a set validates as a dashboard, clause nodes included") {
    val set = probeNode(
      """node = q.from(hass.lights(dump.areas.stue.all) + hass.lights(dump.areas.bad.all))
        |  .render((e) -> c.entityCard(e))
        |  .build()""".stripMargin
    )
    val cards = Map(
      set.card -> Sets.card,
      "tile" -> TestCard(
        // `tile` marks `value` and `tapDisabled` as signal slots, and
        // `validate` rejects a card that declares one without placing its
        // binding — or, for a handler, its read (ADR 0017).
        "<b>{{label}}</b><i {{{value.bind}}}>{{value}}</i>" +
          "<u data-on:click=\"{{#tapDisabled.signal}}{{tapDisabled.signal}}{{/tapDisabled.signal}}{{{tap.callId}}}\"></u>" +
          // The rest of what the library tile reads, so every slot is read.
          "{{#icon}}{{#onoff}}{{#tappable}}{{#busy}}{{#busyVisual}}" +
          "{{/busyVisual}}{{/busy}}{{/tappable}}{{/onoff}}{{/icon}}"
      )
    )
    assertEquals(Dashboard(cards = cards, card = set).validate(), Nil)
    val broken = set.copy(slots = set.slots.map {
      case (n, Slot.Nodes(s: Fill.Set)) =>
        n -> Slot.Nodes(s.copy(candidates = s.candidates :+ "light.ghost"))
      case other => other
    })
    assert(
      Dashboard(cards = cards, card = broken)
        .validate()
        .exists(
          _.contains("light.ghost")
        ),
      clue = Dashboard(cards = cards, card = broken).validate()
    )
  }

  test("call-style entityCard emits the same node JSON as the `new` form") {
    // Compared as raw node JSON, not just the decoded model.
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |
        |x: hass.LightEntity = new { entity_id = "light.kitchen" }
        |
        |call = (c.entityCard(x)) { tapAction = c.tap.call(c.tap.service("homeassistant/toggle"), x) }
        |ctor = new c.EntityCard { entity = x; tapAction = c.tap.call(c.tap.service("homeassistant/toggle"), x) }
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val cur = result.toOption.get.value.hcursor
    val call = cur.downField("call").focus
    val ctor = cur.downField("ctor").focus
    assert(call.isDefined && ctor.isDefined, clue = cur.keys)
    assertEquals(call, ctor, clue = (call, ctor))
  }

  test("builder methods emit the same node JSON as the amend form") {
    // Each method amends `this` and returns the same class, so late binding
    // re-derives `slots`.
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |
        |x: hass.LightEntity = new { entity_id = "light.kitchen" }
        |
        |cardBuilder = c.entityCard(x).tapAction(c.tap.call(c.tap.service("homeassistant/toggle"), x)).label("Office")
        |cardAmend = (c.entityCard(x)) { tapAction = c.tap.call(c.tap.service("homeassistant/toggle"), x); label = "Office" }
        |cardCtor = new c.EntityCard { entity = x; tapAction = c.tap.call(c.tap.service("homeassistant/toggle"), x); label = "Office" }
        |
        |btnBuilder = c.button("Close", c.view.closePopup()).label("Dismiss")
        |btnAmend = new c.Button { label = "Dismiss"; tapAction = c.view.closePopup() }
        |
        |sliderBuilder = c.entitySlider(x).label("Lamp").min(10).max(200)
        |sliderAmend = new c.EntitySlider { entity = x; label = "Lamp"; min = 10; max = 200 }
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val cur = result.toOption.get.value.hcursor
    def focus(k: String) = cur.downField(k).focus
    assertEquals(focus("cardBuilder"), focus("cardAmend"))
    assertEquals(focus("cardBuilder"), focus("cardCtor"))
    assertEquals(focus("btnBuilder"), focus("btnAmend"))
    assertEquals(focus("sliderBuilder"), focus("sliderAmend"))
  }

  test("cell builders emit fh- classes, identical to the property form") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |
        |// A sensor: a light's entity card carries a live `fh-active`, which
        |// assigning `cell` replaces along with everything else.
        |x: hass.SensorEntity = new { entity_id = "sensor.outside" }
        |
        |builder = c.entityCard(x).columns(3).cellClass("hero")
        |amend = (c.entityCard(x)) {
        |  cell = new c.Cell { layout { "fh-cols-3" } classes { ["hero"] = true } }
        |}
        |full = c.entityCard(x).fullWidth()
        |custom = c.entityCard(x).cellClass("my-hero")
        |// One span per node: a later span REPLACES an earlier one (and a card's
        |// default), because both emit a flex-basis rule and which wins would
        |// otherwise be decided by stylesheet order, not the author's last word.
        |respan = c.entityCard(x).columns(3).fullWidth().cellClass("hero").columns(6)
        |// A `Tabs` DEFAULTS its span (a section, not a third of a grid row) and
        |// is still overridable per node — before the split `.columns(n)` here
        |// was accepted and then silently dropped, the wrapper being denied.
        |tabsDefault = (c.tabs) { tabs { ["A"] { c.entityCard(x) } } }
        |tabsSized = ((c.tabs) { tabs { ["A"] { c.entityCard(x) } } }).columns(6)
        |// `hug` is NOT a span (it is the fill/shrink question, not the how-wide
        |// one), so it survives a span and composes with it rather than being
        |// replaced. A Pill defaults to it, the same self-defaulted-cell move.
        |hugged = c.entityCard(x).hug()
        |pill = c.pill(c.view.navigate("under")).label("Underetasje")
        |pillSized = c.pill(c.view.navigate("under")).label("Underetasje").columns(6)
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val cur = result.toOption.get.value.hcursor
    assertEquals(cur.downField("builder").focus, cur.downField("amend").focus)
    // The ones always there, in wire order: the layout builders' first.
    def classes(k: String) = {
      val cell = cur.downField(k).downField("cell")
      for {
        layout <- cell.get[List[String]]("layout").toOption
        rest <- cell.get[io.circe.JsonObject]("classes").toOption
      } yield layout ++ rest.toList.collect {
        case (c, v) if v.asBoolean.contains(true) => c
      }
    }
    assertEquals(classes("builder"), Some(List("fh-cols-3", "hero")))
    assertEquals(classes("full"), Some(List("fh-cols-full")))
    assertEquals(classes("custom"), Some(List("my-hero")))
    assertEquals(classes("respan"), Some(List("fh-cols-6", "hero")))
    assertEquals(classes("tabsDefault"), Some(List("fh-cols-full")))
    assertEquals(classes("tabsSized"), Some(List("fh-cols-6")))
    assertEquals(classes("hugged"), Some(List("fh-hug")))
    assertEquals(classes("pill"), Some(List("fh-hug")))
    assertEquals(classes("pillSized"), Some(List("fh-hug", "fh-cols-6")))
    // The null default is dropped from the wire JSON. A sensor, which has no
    // live `fh-active` to carry.
    val plain = probeComponent(
      """s: hass.SensorEntity = new { entity_id = "sensor.outside" }
        |node = new c.EntityCard { entity = s }""".stripMargin
    )
    assertEquals(plain.cell, None)
  }

  test(
    "Grid group-centering: default emits no marker, centered(false) emits fh-start"
  ) {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/components.pkl" as c
        |
        |base = (c.grid) {}
        |packed = c.grid.centered(false)
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val cur = result.toOption.get.value.hcursor
    def clazz(k: String) =
      cur
        .downField(k)
        .downField("wireSlots")
        .downField("class")
        .get[String]("source")
        .toOption
    // Centred is the grid's baseline, so it emits no `class`; left-packing
    // rides on `fh-start`.
    assertEquals(clazz("base"), None)
    assertEquals(clazz("packed"), Some("fh-start"))
  }

  test(
    "a render lambda's cell lands on the clause node, the set's on the set"
  ) {
    val set = probeSet(
      """node = q.from(hass.lights(dump.areas.stue.all))
        |  .render((e) -> c.entityCard(e).fullWidth())
        |  .build()""".stripMargin
    )
    val node = set
      .clausesOf("light.taklys")
      .head
      .node
      .asComponent
    assertEquals(node.cell.map(_.layout), Some(List("fh-cols-full")))
    val sized = probeNode(
      """node = (q.from(hass.lights(dump.areas.stue.all))
        |  .render((e) -> c.entityCard(e))
        |  .build()).fullWidth()""".stripMargin
    )
    assertEquals(sized.cell.map(_.layout), Some(List("fh-cols-full")))
    assertEquals(
      sized.asSet
        .clausesOf("light.taklys")
        .head
        .node
        .asComponent
        .cell
        .toList
        .flatMap(c =>
          c.layout ++ c.classes.collect {
            case (c, s) if s.constant.isDefined => c
          }
        ),
      Nil
    )
  }

  test("If builder and amend forms produce identical wire output") {
    // The chain re-derives the choice across calls (late binding).
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-dashboard/query.pkl" as q
        |import "@fh-dashboard/hass.pkl"
        |
        |local lamp: hass.LightEntity = new { entity_id = "light.kitchen" }
        |
        |builder = c.iff(q.entity(lamp).stateIs("on"))
        |  .then(c.title("a"))
        |  .then(c.title("b"))
        |  .`else`(c.title("q"))
        |
        |amend = (c.iff(q.entity(lamp).stateIs("on"))) {
        |  `then` {
        |    c.title("a")
        |    c.title("b")
        |  }
        |  `else` {
        |    c.title("q")
        |  }
        |}
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val cur = result.toOption.get.value.hcursor
    val builder = cur.downField("builder").focus
    val amend = cur.downField("amend").focus
    assert(builder.isDefined && amend.isDefined, clue = cur.keys)
    assertEquals(builder, amend, clue = (builder, amend))
  }

  test("q.entity names the entity on the term, not as a property test") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-dashboard/query.pkl" as q
        |import "@fh-dashboard/hass.pkl"
        |local lamp: hass.LightEntity = new { entity_id = "light.kitchen" }
        |p = q.entity(lamp).stateIs("on")
        |""".stripMargin
    )
    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val p = result.toOption.get.value.hcursor.downField("p").as[ValueExpr]
    // Naming the entity makes the predicate one lookup, and the reverse index
    // exact.
    assertEquals(
      p,
      Right(
        Conds.cmp(
          "state",
          Op.Eq,
          Json.fromString("on"),
          entity = Some("light.kitchen")
        )
      )
    )
  }

  test("exprOf threads an explicit entityId into the emitted slot") {
    val node = probeComponent(
      """light: hass.LightEntity = new { entity_id = "light.kitchen" }
        |power: hass.SensorEntity = new { entity_id = "sensor.power" }
        |
        |node = new c.EntityCard {
        |  entity = light
        |  value = c.exprOf(power, "value.state")
        |}""".stripMargin
    )
    val value = node.bound("value")
    assertEquals(value.entityId, Some("sensor.power"))
    assertEquals(value.literal, None)
    assertEquals(value.expr.cels.headOption.map(_._1), Some("value.state"))
    val plain = probeComponent(
      """light: hass.LightEntity = new { entity_id = "light.kitchen" }
        |node = new c.EntityCard { entity = light; value = c.expr("value.state") }""".stripMargin
    )
    // Pkl names the card's own entity on a reading that names none.
    assertEquals(plain.bound("value").entityId, Some("light.kitchen"))
  }

  test(
    "a card with no entity leaves a reading of its entity unnamed, cell slots too"
  ) {
    // `validate` refuses it, naming the slot (`SimpleReadsSuite`).
    def node(chain: String) = probeComponent(
      s"""node = c.button("Go", c.view.navigate("x"))$chain"""
    )
    assert(
      node(""".secondary(c.attr("device_class"))""")
        .bound("secondary")
        .expr
        .readsMissingSubject
    )
    assert(
      node(""".cellStyle("--fh-x", c.attr("brightness"))""")
        .bound(CellKey.Style("--fh-x"))
        .expr
        .readsMissingSubject
    )
    // A CEL may read no entity: it has no source, and its compile says whether
    // it reads one.
    assertEquals(
      node(""".secondary(c.expr("page_path"))""")
        .bound("secondary")
        .expr
        .source,
      Value.Cel("page_path")
    )
  }

  test(
    "a navigating button is an anchor: `href`, its click a repaint unless it is a page load"
  ) {
    val nav =
      probeComponent("""node = c.button("Home", c.view.navigate("other"))""")
    // Relative, so it resolves against `<base href>` (ingress-safe).
    assertEquals(nav.valueSlots("href").literal, Some("d/other"))
    assertEquals(
      nav.valueSlots("onclick").literal,
      Some(
        "fhNavigate('d/other', evt, $conn, $_nav) && " +
          s"($$${Dashboard.PathKey.pendingSignal} = 'other')"
      )
    )
    val loaded = probeComponent(
      """node = c.button("Home", c.view.navigate("other").pageLoad())"""
    )
    assertEquals(loaded.valueSlots("href").literal, Some("d/other"))
    assert(!loaded.valueSlots.contains("onclick"), clue = loaded.valueSlots)
    val toggle = probeComponent(
      """light: hass.LightEntity = new { entity_id = "light.kitchen" }
        |node = c.button("Toggle", c.tap.call(c.tap.service("homeassistant/toggle"), light))""".stripMargin
    )
    assert(!toggle.valueSlots.contains("href"), clue = toggle.valueSlots)
    // The template assembles the URL around the service (ADR 0017), so no slot
    // carries `@post`.
    assertEquals(
      toggle.calls("tap").asService.service.literal,
      Some("homeassistant/toggle")
    )
  }

  test("Row cssClass emits a literal `class` slot") {
    val row = probeComponent(
      """node = new c.Row {
        |  cssClass = "tabbar"
        |  children { new c.SectionTitle { text = "x" } }
        |}""".stripMargin
    )
    assertEquals(row.card, "fhrow")
    assertEquals(row.valueSlots("class").literal, Some("tabbar"))
    val plain = probeComponent(
      """node = new c.Row { children { new c.SectionTitle { text = "x" } } }"""
    )
    assert(!plain.valueSlots.contains("class"), clue = plain.valueSlots)
  }

  test("Slider on a cover resolves the cover spec as string literals") {
    val slider = probeComponent(
      """cover: hass.GenericEntity = new { entity_id = "cover.blind"; domain = "cover" }
        |node = new c.EntitySlider { entity = cover }""".stripMargin
    )
    assertEquals(slider.card, "slider")
    assertEquals(
      rowOf(slider).calls("tap").asService.service.literal,
      Some("cover/set_cover_position")
    )
    assertEquals(
      rowOf(slider).calls("tap").asService.data.keys.headOption,
      Some("position")
    )
    assertEquals(rowOf(slider).valueSlots("min").literal, Some("0"))
    assertEquals(rowOf(slider).valueSlots("max").literal, Some("100"))
    // Opted in: the guarded read as structure, presence implicit (ADR 0028).
    assertEquals(
      Option(rowOf(slider).valueSlots("value").expr.source).collect {
        case Value.Entity(_, part, _, _) => part
      },
      Some(Part.Attr("current_position"))
    )
  }

  test("a slider in a QUERY bakes its config as literals") {
    // A candidate is a known entity, so `action`/`key`/`min`/`max` come from
    // the entity's axis at build time.
    val set = probeSet(
      """node = q.from(hass.lights(dump.areas.stue.all)).render((e) -> c.entitySlider(e)).build()"""
    )
    val row = rowOf(
      set
        .clausesOf("light.taklys")
        .head
        .node
        .asComponent
    )
    val slots = row.valueSlots
    assertEquals(slots("entity_id").literal, Some("light.taklys"))
    assertEquals(
      row.calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(
      row.calls("tap").asService.data.keys.toList,
      List("brightness")
    )
    assertEquals(slots("min").literal, Some("1"))
    assertEquals(slots("max").literal, Some("255"))
    // The position stays live, since it reads state, but names the attribute
    // directly.
    assertEquals(
      slots("value").expr.source,
      Value.Entity(None, Part.Attr("brightness"), bypassUnavailable = false)
    )
    // The bottom of the range, which the press's range check lets through.
    assertEquals(slots("value").expr.default, Some(fh.view.model.Lit.Text("1")))
  }

  test("a slider with children is the same card, holding ordinary nodes") {
    val group = probeComponent(
      """light: hass.GenericEntity = new { entity_id = "light.lys"; domain = "light" }
        |a: hass.GenericEntity = new { entity_id = "light.a"; domain = "light" }
        |cover: hass.GenericEntity = new { entity_id = "cover.blind"; domain = "cover" }
        |node = (c.entitySlider(light)) { members { for (m in List(a, cover)) { c.entitySlider(m).value(c.its.percent) } }; icon = "mdi:lightbulb-group"; end { c.pill(c.tap.call(c.tap.service("homeassistant/toggle"), light)).icon("mdi:power") } }
        |""".stripMargin
    )
    assertEquals(group.card, "slider")
    assertEquals(group.valueSlots("group").expr.constant, Some(true))
    // A head does not repeat a value its rows carry.
    assert(
      !rowOf(group).valueSlots.contains("state"),
      clue = group.valueSlots.keySet
    )
    assertEquals(
      rowOf(group).valueSlots("entity_id").literal,
      Some("light.lys")
    )
    assertEquals(
      rowOf(group).calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(
      rowOf(group).valueSlots("icon").literal,
      Some("mdi mdi-lightbulb-group")
    )
    // `buttons` fill the head's `actions` region (#151): the press gets a
    // node, and so a busy signal, of its own.
    val actions = actionsOf(group)
    // The shared pill: a glyph, no label and the `lit` tint are not about
    // sliders.
    assertEquals(actions.map(_.card), List("button"))
    assertEquals(
      actions.head.valueSlots("chip").expr.constant,
      Some(true)
    )
    assertEquals(
      actions.head.calls("tap").asService.service.literal,
      Some("homeassistant/toggle")
    )
    assertEquals(
      actions.head
        .calls("tap")
        .asService
        .target
        .values
        .flatten
        .headOption
        .flatMap(_.literal),
      Some("light.lys")
    )
    assertEquals(
      actions.head.valueSlots("glyph").literal,
      Some("mdi mdi-power")
    )
    assertEquals(actions.head.valueSlots("round").expr.constant, Some(true))

    // `allChildren` would include the head.
    val members =
      group.regions("children").collect { case c: LayoutNode.Component => c }
    assertEquals(members.map(_.card), List("slider", "slider"))
    assertEquals(
      members.map(rowOf(_).valueSlots("entity_id").literal),
      List(Some("light.a"), Some("cover.blind"))
    )
    assertEquals(
      members.map(rowOf(_).calls("tap").asService.data.keys.headOption),
      List(Some("brightness"), Some("position"))
    )
    // It reads out its level, off its own range, not its state.
    assertEquals(
      percentOf(rowOf(members.head).valueSlots("state").expr),
      Some(("brightness", 1.0, 255.0))
    )
    assertEquals(
      percentOf(rowOf(members(1)).valueSlots("state").expr),
      Some(("current_position", 0.0, 100.0))
    )
    // That reading is the position, so a drag moves it locally. The head reads
    // out nothing, so its `data-on:input` paints the fill alone.
    assertEquals(
      rowOf(members.head).valueSlots("dragPercent").expr.constant,
      Some(true)
    )
    assert(
      !rowOf(group).valueSlots.contains("dragPercent"),
      clue = group.valueSlots.keySet
    )

    val plain = probeComponent(
      """light: hass.GenericEntity = new { entity_id = "light.lys"; domain = "light"; haIcon = new hass.EntityIcon { default = "mdi:lightbulb" } }
        |node = c.entitySlider(light)
        |""".stripMargin
    )
    assertEquals(
      rowOf(plain).valueSlots.keySet -- Set("entity_id", "label", "state"),
      Set(
        "value",
        "fill",
        "fillColor",
        "tapDisabled",
        "min",
        "max",
        "icon",
        "busyVisual",
        "onoff"
      ),
      clue = rowOf(plain).valueSlots.keySet
    )
    assertEquals(rowOf(plain).calls.keySet, Set("tap"))
    // Its on look rides the cell, as a reading the renderer binds.
    assert(
      rowOf(plain).cell
        .exists(_.classes.get("fh-active").exists(_.literal.isEmpty)),
      clue = rowOf(plain).cell
    )
    assertEquals(plain.valueSlots.keySet, Set.empty[String])
    assertEquals(rowOf(plain).bound("state").valueKey, "state")
    // Home Assistant's for its kind: the probe entity has no `icon` of its own.
    assertEquals(
      rowOf(plain).valueSlots("icon").literal,
      Some("mdi mdi-lightbulb")
    )
    val bare = probeComponent(
      """light: hass.GenericEntity = new { entity_id = "light.lys"; domain = "light" }
        |node = c.entitySlider(light).icon(null)
        |""".stripMargin
    )
    assert(
      !rowOf(bare).valueSlots.contains("icon"),
      clue = bare.valueSlots.keySet
    )
  }

  test("a slider's value takes an expression, not just the two names") {
    // `percentExpr` and friends are the card's hidden properties, spliceable
    // instead of re-derived.
    val own = probeComponent(
      """light: hass.GenericEntity = new { entity_id = "light.lys"; domain = "light" }
        |node = (c.entitySlider(light)) { value = c.expr("\(percentExpr) + ' · ' + value.state") }
        |""".stripMargin
    )
    val state = rowOf(own).bound("state")
    assert(
      state.valueKey.contains("value.attr[?'brightness']"),
      clue = state.valueKey
    )
    assert(
      state.valueKey.endsWith("""+ ' · ' + value.state"""),
      clue = state.valueKey
    )
    val other = probeComponent(
      """light: hass.GenericEntity = new { entity_id = "light.lys"; domain = "light" }
        |power: hass.GenericEntity = new { entity_id = "sensor.w"; domain = "sensor" }
        |node = (c.entitySlider(light)).value(c.exprOf(power, #"value.state + ' W'"#))
        |""".stripMargin
    )
    assertEquals(rowOf(other).bound("state").entityId, Some("sensor.w"))
    assertEquals(
      rowOf(other).bound("state").expr.cels.headOption.map(_._1),
      Some("""value.state + ' W'""")
    )
    assertEquals(
      rowOf(other).valueSlots("entity_id").literal,
      Some("light.lys")
    )
  }

  test("a Slider on a non-slider domain (static sensor) fails the constraint") {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      """module probe
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |sensor: hass.GenericEntity = new { entity_id = "sensor.temp"; domain = "sensor" }
        |node = new c.EntitySlider { entity = sensor }
        |""".stripMargin
    )
    assert(evalProj(tmp, "probe.pkl").isLeft)
  }

  /** Whether Pkl accepts a probe defining its own card class. The rule is the
    * leaf/structure split's guarantee (ADR 0012), enforced in the authoring
    * layer rather than by `Dashboard.validate`. Imports `core/` because a card
    * author writes against it (ADR 0015).
    */
  private def cardShapeAccepted(body: String): Boolean = {
    val tmp = os.temp.dir()
    copyLib(tmp)
    os.write(
      tmp / "probe.pkl",
      s"""module probe
         |import "@fh-dashboard/hass.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-dashboard/core/node.pkl" as nodeMod
         |import "@fh-dashboard/core/slot.pkl" as slotMod
         |$body
         |""".stripMargin
    )
    evalProj(tmp, "probe.pkl").isRight
  }

  private def structuralCard(value: String, binding: String = ""): String =
    s"""class Probe extends nodeMod.Node {
       |  card = "probe"
       |  cardDef = new nodeMod.CardDef {
       |    template = #"<div>{{temp}}{{{children}}}</div>"#
       |  }
       |  slots { (slotMod.slot("temp")) { value = $value$binding } }
       |}
       |node = new Probe {}""".stripMargin

  /** A live bytes slot on structure is a build error: its patch would carry
    * everything the card holds.
    *
    * The positives vary only the slot against the same card, so a probe that
    * stops evaluating for an unrelated reason, such as a renamed class, fails
    * them too instead of passing the negative.
    */
  test("Pkl rejects a live BYTES slot on a card that holds regions") {
    assert(
      !cardShapeAccepted(
        structuralCard("""new slotMod.Reading { source { of = "sensor.t" } }""")
      ),
      "a live slot on structure must be rejected"
    )
    // A literal is fine: the rule is about the value. `Grid` is this shape.
    assert(
      cardShapeAccepted(structuralCard(""""hello"""")),
      "a literal slot on structure is fine"
    )
    // So is a signal slot: its value never becomes bytes in this element. It is
    // seeded on the wrapper and updated by its own frame (ADR 0017).
    assert(
      cardShapeAccepted(
        structuralCard(
          """new slotMod.Reading { source { of = "sensor.t" } }""",
          """; signal = slotMod.asText"""
        )
      ),
      "a signal slot on structure is fine"
    )
    // And a live slot read without tracking: `onRender`/`once` never put the
    // card in a diff set.
    assert(
      cardShapeAccepted(
        structuralCard(
          """new slotMod.Reading { source { of = "sensor.t"; reads = "once" } }"""
        )
      ),
      "a non-live read on structure is fine"
    )
  }

  test("Pkl accepts Grid unchanged — a LITERAL slot on a bare container") {
    // `Grid` holds its children and a `class` slot on the same element, but the
    // value is a plain String that never varies with state. Banning the shape
    // by type would reject the library's most basic cards.
    assert(
      cardShapeAccepted(
        """node = (c.grid.cssClass("hero")) { children { c.title("x") } }"""
      )
    )
  }

  test("floorView emits one section per area-with-lights (title + sliders)") {
    // Floor `over`: `stue` with two lights, `bad` with one sensor and no
    // lights, which floorView must skip.
    val tmp = os.temp.dir()
    copyLib(tmp)
    val fakeDump = io.circe.parser
      .parse("""
        {
          "areas": {
            "stue": { "area_id": "stue_area", "floor_id": "over", "area_name": "Stue" },
            "bad": { "area_id": "bad_area", "floor_id": "over", "area_name": "Bad" }
          },
          "floors": {
            "over": {
              "floor_id": "over",
              "floor_name": "Overetasje",
              "areas": {
                "stue": { "area_id": "stue_area", "floor_id": "over", "area_name": "Stue" },
                "bad": { "area_id": "bad_area", "floor_id": "over", "area_name": "Bad" }
              }
            }
          },
          "entities": {
            "light_stue_1": {
              "entity_id": "light.stue_1", "friendly_name": "Stue 1",
              "domain": "light", "area_id": "stue_area", "attributes": {}
            },
            "light_stue_2": {
              "entity_id": "light.stue_2", "friendly_name": "Stue 2",
              "domain": "light", "area_id": "stue_area", "attributes": {}
            },
            "sensor_bad_1": {
              "entity_id": "sensor.bad_1", "friendly_name": "Bad temp",
              "domain": "sensor", "area_id": "bad_area", "attributes": {}
            }
          }
        }
      """)
      .toOption
      .get
    writeDump(tmp, PklDump.render(fakeDump))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-home/dump.pkl" as dump
        |
        |node = c.recipes.floorView(dump.floors.over)
        |""".stripMargin
    )

    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val node = result.toOption.get.value.hcursor
      .downField("node")
      .as[LayoutNode]
      .toOption
      .get
      .asComponent

    assertEquals(node.card, "fhcol")
    val areaCols = node.allChildren.collect { case c: LayoutNode.Component =>
      c
    }
    assertEquals(areaCols.map(_.card), List("fhcol"))

    val inner = areaCols.head.allChildren.collect {
      case c: LayoutNode.Component =>
        c
    }
    assertEquals(inner.map(_.card), List("sectionTitle", "slider", "slider"))
    assertEquals(inner(0).valueSlots("label").literal, Some("Stue"))
    assertEquals(
      rowOf(inner(1)).valueSlots("entity_id").literal,
      Some("light.stue_1")
    )
    assertEquals(
      rowOf(inner(2)).valueSlots("entity_id").literal,
      Some("light.stue_2")
    )
    assertEquals(
      rowOf(inner(1)).calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(rowOf(inner(1)).valueSlots("min").literal, Some("1"))
    assertEquals(rowOf(inner(1)).valueSlots("max").literal, Some("255"))
  }

  // Wire snapshots: the fixture entries' evaluated `{cards, root}` JSON,
  // before decode, minus `theme`, with sorted keys.
  // Regenerate with `sbt dashboardSnapshotsUpdate` and review the diff.

  private def checkSnapshot(name: String, actual: String): Unit =
    TextSnapshot.check(
      TextSnapshot.resources / "snapshots" / s"$name.json",
      actual
    )

  private def bareWire(dashboard: Json): String =
    dashboard.mapObject { o =>
      val bare = o.remove("theme").remove("css")
      o("cards").fold(bare)(cards => bare.add("cards", stripCardCss(cards)))
    }.spaces2SortKeys

  /** Stripped like `theme`: CSS arrives in three places (ADR 0020), and every
    * rule tweak would churn the snapshot. The CSS layers are asserted in
    * `src/test/pkl`.
    */
  private def stripCardCss(cards: Json): Json =
    cards.asObject.fold(cards)(o =>
      Json.fromJsonObject(o.mapValues(_.mapObject(_.remove("css"))))
    )

  // A capability is a nullable group (ADR 0013), so a control takes the group
  // as its parameter and the site's `!= null` guard is the same fact.

  private def lightProbe(caps: String, node: String): String =
    s"""class E_light_a extends hass.LightEntity {}
       |l: E_light_a = new {
       |  entity_id = "light.a"
       |  friendly_name = "A"
       |$caps
       |}
       |node = $node""".stripMargin

  test("a colourTemp axis retunes the slider onto the light's own range") {
    val s = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "color_temp" }
          |  colourTemp = new hass.ColourTemp { owner = l; min_kelvin = 2000; max_kelvin = 6535 }""".stripMargin,
        "c.entitySlider(l.colourTemp!!)"
      )
    )
    assertEquals(s.card, "slider")
    assertEquals(
      rowOf(s).calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(
      rowOf(s).calls("tap").asService.data.keys.headOption,
      Some("color_temp_kelvin")
    )
    // The light's bounds, not the domain's brightness 1..255.
    assertEquals(rowOf(s).valueSlots("min").literal, Some("2000"))
    assertEquals(rowOf(s).valueSlots("max").literal, Some("6535"))
    // The handle tracks the value it writes, not brightness.
    assertEquals(
      Option(rowOf(s).valueSlots("value").expr.source).collect {
        case Value.Entity(_, part, _, _) => part
      },
      Some(Part.Attr("color_temp_kelvin"))
    )
  }

  test("a colour axis slides the hue and posts it as hs_color = [h, 100]") {
    val s = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "hs" }
          |  colour = new hass.Colour { owner = l }""".stripMargin,
        "c.entitySlider(l.colour!!)"
      )
    )
    val row = rowOf(s)
    assertEquals(
      row.calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(
      row.calls("tap").asService.data.keys.headOption,
      Some("hs_color")
    )
    assertEquals(row.valueSlots("min").literal, Some("0"))
    assertEquals(row.valueSlots("max").literal, Some("360"))
    // The rest of the list after the dragged hue: full saturation.
    assertEquals(row.valueSlots("valueRest").literal, Some("100"))
    // The hue is `hs_color[0]`, guarded: a light that is off reports none.
    assertEquals(
      row.bound("value").expr.cels.headOption.map(_._1),
      Some(
        "value.attr[?'hs_color'].optMap(hs, double(hs[0])).optMap(v, math.round(v)).orValue(0.0)"
      )
    )
    assertEquals(
      row.bound("fill").expr.cels.headOption.map(_._1),
      Some(
        "value.attr[?'hs_color'].optMap(hs, double(hs[0])).optMap(v, str(100.0 - (v - 0.0) * 100.0 / (360.0 - 0.0)) + '%').orValue('100%')"
      )
    )
  }

  test("a brightness axis carries no list rest") {
    val s = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "brightness" }""",
        "c.entitySlider(l)"
      )
    )
    assert(
      !rowOf(s).valueSlots.contains("valueRest"),
      clue = rowOf(s).valueSlots
    )
  }

  test("lightControls adds a hue slider for a light with the colour group") {
    val col = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "color_temp"; "hs" }
          |  colourTemp = new hass.ColourTemp { owner = l; min_kelvin = 2000; max_kelvin = 6535 }
          |  colour = new hass.Colour { owner = l }""".stripMargin,
        "c.light.controls(l)"
      )
    )
    val kids = col.allChildren.collect { case c: LayoutNode.Component => c }
    assertEquals(
      kids.map(k => rowOf(k).calls("tap").asService.data.keys.headOption),
      List(Some("brightness"), Some("color_temp_kelvin"), Some("hs_color"))
    )
  }

  test("lightControls emits one control per capability the light has") {
    val col = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "color_temp"; "xy" }
          |  colourTemp = new hass.ColourTemp { owner = l; min_kelvin = 2000; max_kelvin = 6535 }
          |  effects = new hass.Effects { owner = l; list = new Listing { "off"; "Color loop" } }""".stripMargin,
        "c.light.controls(l)"
      )
    )
    assertEquals(col.card, "fhcol")
    val kids = col.allChildren.collect { case c: LayoutNode.Component => c }
    assertEquals(kids.map(_.card), List("slider", "slider", "selectDropdown"))
    assertEquals(
      rowOf(kids(0)).calls("tap").asService.data.keys.headOption,
      Some("brightness")
    )
    assertEquals(
      rowOf(kids(1)).calls("tap").asService.data.keys.headOption,
      Some("color_temp_kelvin")
    )
    val options = kids(2).allChildren.collect { case c: LayoutNode.Component =>
      c
    }
    assertEquals(
      options.map(_.valueSlots("label").literal),
      List(Some("off"), Some("Color loop"))
    )
    // The value is the call's, as the author typed it: the page never spells it.
    assertEquals(
      options(1).calls("tap").asService.service.literal,
      Some("light/turn_on")
    )
    assertEquals(
      options(1).calls("tap").asService.data.view.mapValues(_.literal).toMap,
      Map("effect" -> Some("Color loop"))
    )
    // Exact bytes: the transform string ships and hashes as written, so its
    // shape is a contract. The colour-temperature span is the light's own range
    // baked (4535.0), not a constant.
    assertEquals(
      rowOf(kids(0)).bound("fillColor").expr.cels.headOption.map(_._1),
      Some("""value.attr[?'rgb_color'].optMap(rgb,
        |  size(rgb) == 3
        |    ? 'rgb(' + str(rgb[0]) + ',' + str(rgb[1]) + ',' + str(rgb[2]) + ')'
        |    : '').orValue('')""".stripMargin)
    )
    assertEquals(
      rowOf(kids(1)).bound("fillColor").expr.cels.headOption.map(_._1),
      Some(
        """value.attr[?'color_temp_kelvin'].optMap(k,
        |  cel.bind(t,
        |    (double(k) - 2000.0) < 0.0 ? 0.0 :
        |    ((double(k) - 2000.0) > 4535.0
        |      ? 1.0 : (double(k) - 2000.0) / 4535.0),
        |    'rgb(' + str(math.round(255.0 - 54.0 * t))
        |    + ',' + str(math.round(166.0 + 60.0 * t))
        |    + ',' + str(math.round(87.0 + 168.0 * t)) + ')')).orValue('')""".stripMargin
      )
    )
  }

  test("a switch-only light gets a tappable card and NO sliders") {
    val col = probeComponent(
      lightProbe(
        """  colourModes = new Listing { "onoff" }""",
        "c.light.controls(l)"
      )
    )
    val kids = col.allChildren.collect { case c: LayoutNode.Component => c }
    assertEquals(kids.map(_.card), List("tile"))
    assertEquals(kids.head.valueSlots("tappable").expr.constant, Some(true))
  }

  test("a generated entity reaches THROUGH its group with no null-proof") {
    // A dashboard naming the entity passes the group to something needing it
    // non-null, with no `!!`; the same value read off a
    // `List<hass.LightEntity>` must still be guarded.
    val tmp = os.temp.dir()
    copyLib(tmp)
    val fakeDump = io.circe.parser
      .parse("""
        {
          "areas": {}, "floors": {},
          "entities": {
            "light_a": {
              "entity_id": "light.a", "friendly_name": "A", "domain": "light",
              "attributes": {
                "supported_color_modes": ["color_temp"],
                "min_color_temp_kelvin": 2000, "max_color_temp_kelvin": 6535
              }
            },
            "light_plug": {
              "entity_id": "light.plug", "friendly_name": "Plug",
              "domain": "light",
              "attributes": { "supported_color_modes": ["onoff"] }
            }
          }
        }
      """)
      .toOption
      .get
    writeDump(tmp, PklDump.render(fakeDump))
    os.write(
      tmp / "probe.pkl",
      """module probe
        |
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-dashboard/hass.pkl"
        |import "@fh-home/dump.pkl" as dump
        |
        |// the specific entity: no `!!` anywhere on this line
        |node = c.entitySlider(dump.entities.light_a.colourTemp)
        |
        |// ...and the SAME value seen generically is still nullable
        |lights: List<hass.LightEntity> = List(dump.entities.light_a, dump.entities.light_plug)
        |guarded = lights.map((l) -> l.colourTemp?.min_kelvin ?? -1)
        |""".stripMargin
    )

    val result = evalProj(tmp, "probe.pkl")
    assert(result.isRight, clue = result)
    val c = result.toOption.get.value.hcursor
    assertEquals(c.get[List[Int]]("guarded").toOption, Some(List(2000, -1)))
    val node = c
      .downField("node")
      .as[LayoutNode]
      .toOption
      .get
      .asComponent
    assertEquals(rowOf(node).valueSlots("min").literal, Some("2000"))
    assertEquals(rowOf(node).valueSlots("max").literal, Some("6535"))
  }

  test("every test dashboard's wire JSON matches its checked-in snapshot") {
    FixtureEntries.wired.foreach(e =>
      checkSnapshot(
        e.slug,
        bareWire(PklFixture.eval(e.slug, e.source, e.dump).value)
      )
    )
  }

  /** The shipped starter is the house-shaped one, so its size is the measure of
    * what a wire change costs a real dashboard.
    */
  test("the starter's wire JSON matches the checked-in snapshot") {
    val site = PklFixture.eval("site", AddonBootstrap.starterSite).value
    checkSnapshot(
      "starter",
      bareWire(
        site.hcursor
          .downField("islands")
          .downField("home")
          .focus
          .getOrElse(fail("the starter names no dashboard 'home'"))
      )
    )
  }

  // The smoke suites need a browser, and they were the only thing validating a
  // progress card with a bar: the shipped card placed its signals by hand and
  // every dashboard using `.total` was rejected at load.
  test("every smoke dashboard validates") {
    List(
      SmokeDashboard.dashboard,
      SmokeDashboard.appliance,
      SmokeDashboard.percentSlider,
      SmokeDashboard.busyIcon,
      SmokeDashboard.longLabelRows,
      SmokeDashboard.switchSlider
    ).foreach { d =>
      d.validated.left
        .foreach(e => fail(s"${d.slug}: ${e.mkString("; ")}"))
    }
  }
}
