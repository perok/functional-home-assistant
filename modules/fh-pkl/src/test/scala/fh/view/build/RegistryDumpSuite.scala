package fh.view.build

import api.homeassistant.ws.domain.{
  HaAccount,
  Area,
  Device,
  EntitiesEvent,
  Entity as RegistryEntity,
  Floor
}
import ha.runtime.definitions.{DeviceId, EntityId, ReadableEntityId}
import io.circe.Json

/** [[RegistryDump.build]] is the pure join at the heart of the registry dump,
  * so it is exercised directly — no live HA, no WebSocket.
  */
class RegistryDumpSuite extends munit.FunSuite {

  private def full(
      attributes: (String, Json)*
  ): EntitiesEvent.Full =
    EntitiesEvent.Full(state = "on", attributes = attributes.toMap)

  private def registryEntity(
      entityId: String,
      deviceId: Option[String] = None,
      areaId: Option[String] = None,
      hidden: Boolean = false,
      category: Option[String] = None
  ): RegistryEntity =
    RegistryEntity(
      area_id = areaId,
      categories = Json.obj(),
      config_entry_id = None,
      config_subentry_id = None,
      created_at = 0d,
      device_id = deviceId.map(DeviceId.of),
      disabled_by = None,
      entity_category = category,
      entity_id = ReadableEntityId.of(entityId),
      hidden_by = Option.when(hidden)(Json.fromString("user")),
      icon = None,
      id = EntityId.of(entityId),
      labels = Nil,
      modified_at = Json.Null,
      name = None,
      options = None,
      original_name = None,
      platform = "test",
      translation_key = None,
      unique_id = entityId
    )

  private def device(id: String, areaId: Option[String]): Device =
    Device(
      area_id = areaId,
      configuration_url = None,
      config_entry_id = None,
      config_subentry_id = None,
      connections = Nil,
      created_at = 0d,
      disabled_by = None,
      entry_type = None,
      hw_version = None,
      id = DeviceId.of(id),
      identifiers = Nil,
      labels = Nil,
      manufacturer = Some("ACME"),
      model = Some("M1"),
      model_id = None,
      serial_number = None,
      modified_at = Json.Null,
      name_by_user = None,
      name = s"device $id",
      sw_version = None,
      parent_device_id = None,
      via_device_id = None
    )

  private val kitchen =
    Area(
      Nil,
      "kitchen",
      0d,
      Some("ground"),
      None,
      None,
      Nil,
      Json.Null,
      "Kitchen",
      None,
      None
    )
  private val ground =
    Floor(Nil, 0d, "ground", None, Some(1), Json.Null, "Ground")

  /** Through [[RegistryDump.transform]], as `RegistryDump.fetch` does. */
  private def entityOf(dump: Json, key: String): Json =
    RegistryDump
      .transform(dump)
      .hcursor
      .downField("entities")
      .downField(key)
      .focus
      .getOrElse(Json.Null)

  private def field(dump: Json, key: String, name: String): Json =
    entityOf(dump, key).hcursor.downField(name).focus.getOrElse(Json.Null)

  test("a service says whether it takes a target, and of which kinds") {
    val services = io.circe.parser
      .parse("""{
        "light": { "turn_on": {
          "fields": {"effect": {}},
          "target": {"entity": [{"domain": ["light"], "supported_features": [4]}]}
        } },
        "homeassistant": {
          "toggle": { "fields": {}, "target": {} },
          "restart": { "description": "Restarts", "fields": {"safe_mode": {}} },
          "update_entity": { "fields": {"entity_id": {"required": true}} }
        },
        "mixed": { "do": { "target": {"entity": [{"domain": ["b", "a"]}, {"integration": "x"}]} } },
        "python_script": { "mine": { "name": "", "fields": {} } },
        "odd": 3
      }""")
      .fold(throw _, identity)
    val facts = RegistryDump
      .transform(
        RegistryDump.build(Map.empty, Nil, Nil, Nil, Nil, services = services)
      )
      .hcursor
      .downField("services")
    def of(domain: String, service: String) = {
      val c = facts.downField(domain).downField(service)
      (
        c.get[String]("target").toOption,
        c.get[List[String]]("domains").toOption
      )
    }
    assertEquals(of("light", "turn_on"), (Some("needed"), Some(List("light"))))
    assertEquals(of("homeassistant", "toggle"), (Some("needed"), Some(Nil)))
    assertEquals(of("mixed", "do"), (Some("needed"), Some(Nil)))
    assertEquals(of("homeassistant", "restart"), (Some("none"), None))
    assertEquals(of("homeassistant", "update_entity"), (Some("allowed"), None))
    assertEquals(of("python_script", "mine"), (Some("allowed"), None))
  }

  test("a service says what each field takes, a section's too") {
    val services = io.circe.parser
      .parse("""{ "light": { "turn_on": {
        "target": {},
        "fields": {
          "transition": {"filter": {}, "selector": {"number": {"min": 0, "max": 300, "mode": "slider"}}},
          "entity_id": {"selector": {"entity": {}}},
          "advanced": {"collapsed": true, "fields": {
            "flash": {"required": true, "selector": {"select": {"options": ["long"], "custom_value": false}}},
            "kelvin": {"selector": {"color_temp": {"unit": "kelvin", "min": 2000, "max": 6500}}},
            "profile": {"example": "relax", "selector": {"object": {}}}
          }}
        }
      } } }""")
      .fold(throw _, identity)
    assertEquals(
      RegistryDump
        .transform(
          RegistryDump.build(Map.empty, Nil, Nil, Nil, Nil, services = services)
        )
        .hcursor
        .downField("services")
        .downField("light")
        .downField("turn_on")
        .get[Json]("fields"),
      Right(
        io.circe.parser
          .parse("""{
            "flash": {"required": true, "select": {"options": ["long"]}},
            "kelvin": {"number": {"min": 2000, "max": 6500, "unit": "kelvin"}},
            "profile": {},
            "transition": {"number": {"min": 0, "max": 300}}
          }""")
          .fold(throw _, identity)
      )
    )
  }

  test("an entity with state but no registry row is kept") {
    val dump = RegistryDump.build(
      states = Map("sun.sun" -> full()),
      registry = Nil,
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    assertEquals(
      field(dump, "sun_sun", "entity_id"),
      Json.fromString("sun.sun")
    )
    assertEquals(field(dump, "sun_sun", "domain"), Json.fromString("sun"))
  }

  test("a registry row with no state is dropped (disabled entities)") {
    val dump = RegistryDump.build(
      states = Map.empty,
      registry = List(registryEntity("light.disabled")),
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    assertEquals(entityOf(dump, "light_disabled"), Json.Null)
  }

  test("an entity inherits its device's area, and the area's floor") {
    val dump = RegistryDump.build(
      states = Map("light.a" -> full()),
      registry = List(registryEntity("light.a", deviceId = Some("d1"))),
      devices = List(device("d1", Some("kitchen"))),
      areas = List(kitchen),
      floors = List(ground)
    )
    assertEquals(field(dump, "light_a", "area_id"), Json.fromString("kitchen"))
    assertEquals(field(dump, "light_a", "floor_id"), Json.fromString("ground"))
    assertEquals(field(dump, "light_a", "device_id"), Json.fromString("d1"))
  }

  test("an entity's own area overrides its device's") {
    val dump = RegistryDump.build(
      states = Map("light.a" -> full()),
      registry = List(
        registryEntity("light.a", deviceId = Some("d1"), areaId = Some("attic"))
      ),
      devices = List(device("d1", Some("kitchen"))),
      areas = List(kitchen),
      floors = List(ground)
    )
    assertEquals(field(dump, "light_a", "area_id"), Json.fromString("attic"))
  }

  test("hidden_by and entity_category come off the registry") {
    val dump = RegistryDump.build(
      states = Map("switch.a" -> full(), "switch.b" -> full()),
      registry = List(
        registryEntity("switch.a", hidden = true, category = Some("config")),
        registryEntity("switch.b")
      ),
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    assertEquals(field(dump, "switch_a", "id_hidden"), Json.True)
    assertEquals(
      field(dump, "switch_a", "entity_category"),
      Json.fromString("config")
    )
    assertEquals(field(dump, "switch_b", "id_hidden"), Json.False)
    assertEquals(field(dump, "switch_b", "entity_category"), Json.Null)
  }

  test("platform, translation_key and original_name come off the registry") {
    val dump = RegistryDump.build(
      states = Map("sensor.a" -> full(), "sensor.b" -> full()),
      registry = List(
        registryEntity("sensor.a").copy(
          platform = "bambu_lab",
          translation_key = Some("remaining_time"),
          original_name = Some("Remaining time")
        )
      ),
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    assertEquals(
      field(dump, "sensor_a", "platform"),
      Json.fromString("bambu_lab")
    )
    assertEquals(
      field(dump, "sensor_a", "translation_key"),
      Json.fromString("remaining_time")
    )
    assertEquals(
      field(dump, "sensor_a", "original_name"),
      Json.fromString("Remaining time")
    )
    // No registry entry, no facts.
    List("platform", "translation_key", "original_name").foreach { f =>
      assertEquals(field(dump, "sensor_b", f), Json.Null, clue = f)
    }
  }

  test("members come from either group attribute") {
    val lightGroup =
      full("entity_id" -> Json.arr(Json.fromString("light.x")))
    val zigbeeGroup =
      full("group_entities" -> Json.arr(Json.fromString("light.y")))
    val dump = RegistryDump.build(
      states = Map("light.g1" -> lightGroup, "light.g2" -> zigbeeGroup),
      registry = Nil,
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    assertEquals(
      field(dump, "light_g1", "members"),
      Json.arr(Json.fromString("light.x"))
    )
    assertEquals(
      field(dump, "light_g2", "members"),
      Json.arr(Json.fromString("light.y"))
    )
  }

  test("only capability attributes survive; live values are dropped") {
    val dump = RegistryDump.build(
      states = Map(
        "light.a" -> full(
          "supported_color_modes" -> Json.arr(Json.fromString("xy")),
          "brightness" -> Json.fromInt(200),
          "color_temp_kelvin" -> Json.fromInt(3000),
          "rgb_color" -> Json.arr(Json.fromInt(1))
        )
      ),
      registry = Nil,
      devices = Nil,
      areas = Nil,
      floors = Nil
    )
    val attrs = entityOf(dump, "light_a").hcursor
      .downField("attributes")
      .focus
      .flatMap(_.asObject)
      .map(_.keys.toSet)
      .getOrElse(Set.empty)
    assertEquals(attrs, Set("supported_color_modes"))
  }

  test(
    "a value that moves is in the dump by name, so its change is no change"
  ) {
    def rendered(icon: String, low: Double) =
      PklDump.render(
        RegistryDump.transform(
          RegistryDump.build(
            states = Map(
              "sensor.price" -> full(
                "icon" -> Json.fromString(icon),
                "min" -> Json.fromDoubleOrNull(low)
              ),
              "number.setpoint" -> full("min" -> Json.fromInt(5))
            ),
            registry = Nil,
            devices = Nil,
            areas = Nil,
            floors = Nil
          )
        )
      )
    val src = rendered("mdi:cash", 1.2)
    assertEquals(rendered("mdi:cash-off", 1.9), src)
    assert(src.contains("hidden icon: hass.Live = live(\"icon\")"), clue = src)
    assert(src.contains("hidden min: hass.Live = live(\"min\")"), clue = src)
    // A number's is a setting.
    assert(src.contains("  min = 5"), clue = src)
  }

  test("what a media player can do now is no fact about the home") {
    def rendered(entity: String, features: Int) =
      PklDump.render(
        RegistryDump.transform(
          RegistryDump.build(
            states = Map(
              entity -> full("supported_features" -> Json.fromInt(features))
            ),
            registry = Nil,
            devices = Nil,
            areas = Nil,
            floors = Nil
          )
        )
      )
    assertEquals(
      rendered("media_player.cast", 152461),
      rendered("media_player.cast", 152463)
    )
    // A lock's says whether it has a latch.
    assertNotEquals(rendered("lock.front", 0), rendered("lock.front", 1))
  }

  test("entity_picture is NOT carried — it re-hashes the dump package") {
    // Picture URLs carry a rotating access_token, which would move the dump's
    // content version every frame and re-evaluate every dashboard. On a live
    // instance it was the only capability attribute changing over 180s.
    assert(!RegistryDump.CapabilityAttributes.contains("entity_picture"))
  }

  test("the carried attribute set is widenable (FH_DUMP_ATTRIBUTES)") {
    val states = Map(
      "sensor.a" -> full(
        "device_class" -> Json.fromString("power"),
        "house_specific" -> Json.fromString("keep me")
      )
    )
    def attrsOf(carried: Set[String]) =
      entityOf(
        RegistryDump.build(states, Nil, Nil, Nil, Nil, Nil, carried),
        "sensor_a"
      ).hcursor
        .downField("attributes")
        .focus
        .flatMap(_.asObject)
        .map(_.keys.toSet)
        .getOrElse(Set.empty)

    assertEquals(
      attrsOf(RegistryDump.CapabilityAttributes),
      Set("device_class")
    )
    assertEquals(
      attrsOf(RegistryDump.CapabilityAttributes + "house_specific"),
      Set("device_class", "house_specific")
    )
  }

  /** An access rule names its people from the dump (ADR 0023). HA's listing
    * also carries Supervisor, Cast and the content user, two of them admins on
    * the live instance.
    */
  test("only real people reach the dump's users") {
    def account(
        id: String,
        name: String,
        groups: List[String] = Nil,
        generated: Boolean = false,
        active: Boolean = true
    ) = HaAccount(id, name, groups, generated, active, is_owner = false)

    // Through `transform` too: the slug keying is what an author reads
    // (`dump.users.peri`), and it lives there.
    val dump = RegistryDump.transform(
      RegistryDump.build(
        Map.empty,
        Nil,
        Nil,
        Nil,
        Nil,
        List(
          account("u1", "Peri", List(HaAccount.AdminGroup)),
          account("u2", "Heidi"),
          // An admin, and still not a person.
          account(
            "sup",
            "Supervisor",
            List(HaAccount.AdminGroup),
            generated = true
          ),
          // Deactivated: cannot log in, so cannot be who a dashboard is for.
          account("old", "Former", active = false)
        )
      )
    )
    val users = dump.hcursor.downField("users")
    assertEquals(
      users.keys.map(_.toList),
      Some(List("peri", "heidi")),
      clue = dump
    )
    assertEquals(
      users.downField("peri").get[String]("user_id").toOption,
      Some("u1")
    )
    // The role is derived from the group, since the listing carries no flag.
    assertEquals(
      users.downField("peri").get[Boolean]("is_admin").toOption,
      Some(true)
    )
    assertEquals(
      users.downField("heidi").get[Boolean]("is_admin").toOption,
      Some(false)
    )
  }

  test("devices are keyed by slug, and a repeated name is suffixed") {
    val dump = RegistryDump.build(
      states = Map.empty,
      registry = Nil,
      devices = List(
        device("d1", None).copy(name = "Hue bulb"),
        device("d2", None).copy(name = "Hue bulb")
      ),
      areas = Nil,
      floors = Nil
    )
    val keys = dump.hcursor
      .downField("devices")
      .focus
      .flatMap(_.asObject)
      .map(_.keys.toList)
      .getOrElse(Nil)
    assertEquals(keys, List("hue_bulb", "hue_bulb_2"))
  }
}
