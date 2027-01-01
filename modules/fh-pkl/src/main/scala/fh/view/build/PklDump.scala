package fh.view.build

import cats.syntax.all.*
import io.circe.{ACursor, Json, JsonObject}

/** The typed `dump.pkl` module, against `lib/hass.pkl`: every floor, area and
  * entity a named property, so a typo is an eval error (ADR 0013).
  *
  * `Listing` values are assigned, never amended: amending a null default is a
  * type error once forced. Nullable fields are omitted when absent.
  */
object PklDump {

  /** `transformed` is the output of [[RegistryDump.transform]]. */
  def render(transformed: Json): String = {
    val root = transformed.asObject.getOrElse(JsonObject.empty)

    def keyed(field: String): List[(String, JsonObject)] =
      root(field)
        .flatMap(_.asObject)
        .map(_.toList.flatMap { case (k, v) => v.asObject.map(k -> _) })
        .getOrElse(Nil)
        .sortBy(_._1)

    val entities = keyed("entities")
    val areas = keyed("areas")
    val floors = keyed("floors")
    val devices = keyed("devices")
    val users = keyed("users")

    // Member edges reference `e_*` consts; a group naming a removed or disabled
    // entity would otherwise dangle and fail every dashboard's eval.
    val known = entities.map(_._1).toSet

    val deviceSlugs: Map[String, String] =
      devices.flatMap { case (slug, dvo) =>
        str(dvo, "device_id").map(_ -> slug)
      }.toMap

    // One class per entity, carrying exactly its capabilities: reading one it
    // lacks is a Pkl error, not a null.
    val entityDecls = entities.map { case (key, eo) =>
      val caps =
        capabilityDecls(eo) ++ documentedAttributes(key, eo) ++
          schemaGroups(key, eo)
      val body = if (caps.isEmpty) "" else caps.mkString("\n") + "\n"
      s"""class ${entityClass(key)} extends ${entityType(eo)} {
         |$body}
         |
         |const hidden ${tick(s"e_$key")}: ${entityClass(
          key
        )} = ${entityLiteral(eo, known, deviceSlugs)}""".stripMargin
    }

    val iconDecls = entities
      .flatMap((_, eo) => haIcon(eo))
      .distinctBy(_._1)
      .sortBy(_._1)
      .map((name, icon) =>
        s"const hidden ${iconConst(name)}: hassIcons.EntityIcon = ${iconLiteral(icon)}"
      )

    // Each subclasses its `internal/dump-base.pkl` namespace, which declares the
    // property (so an empty house still has it) and derives `all`.
    val entitiesClass = namespace(
      "Entities",
      "entities",
      "EntityNamespace",
      named = entities.map { case (key, _) => key -> key }
    )

    val domainNamespaces = DomainNamespaces.flatMap { ns =>
      val members =
        entities.filter { case (_, eo) => namespaceOf(eo) == ns }
      Option.when(members.nonEmpty)(
        if (ns == Generic)
          namespace(
            ns.className,
            ns.property,
            ns.base,
            unnamed = members.map(_._1)
          )
        else
          namespace(
            ns.className,
            ns.property,
            ns.base,
            named = members.map((key, _) => ns.memberOf(key) -> key)
          )
      )
    }

    val areaClasses = areas.map { case (slug, ao) =>
      val areaId = str(ao, "area_id")
      val members = entities.filter { case (_, eo) =>
        str(eo, "area_id") == areaId && areaId.isDefined
      }
      val memberProps = members.map { case (key, _) =>
        s"  ${tick(key)}: ${entityClass(key)} = ${tick(s"e_$key")}"
      }
      // `hass.Area` derives `all` from it, and domains come out of that.
      val lists = Option
        .when(members.nonEmpty)(
          s"  allWithHidden = List(${members.map { case (key, _) => tick(key) }.mkString(", ")})"
        )
        .toList
      s"""class ${tick(s"Area_$slug")} extends hass.Area {
         |${(areaFields(ao) ++ memberProps ++ lists).mkString("\n")}
         |}""".stripMargin
    }

    // So an access rule names `dump.users.x`, not a raw HA id (ADR 0023).
    val usersClass = Option.when(users.nonEmpty)(
      container(
        "Users",
        "user",
        "hass.User",
        users.map { case (slug, uo) =>
          val fields = List(
            "user_id" -> str(uo, "user_id").map(pklString),
            "user_name" -> str(uo, "user_name").map(pklString),
            "is_admin" -> uo("is_admin").flatMap(_.asBoolean).map(_.toString),
            "is_owner" -> uo("is_owner").flatMap(_.asBoolean).map(_.toString)
          ).collect { case (k, Some(v)) => s"$k = $v" }
          slug -> s"hass.User = new { ${fields.mkString("; ")} }"
        }
      )
    )

    val areasClass = container(
      "Areas",
      "area",
      "hass.Area",
      areas.map { case (slug, _) => slug -> s"${tick(s"Area_$slug")} = new {}" }
    )

    // How the house is stacked; a floor with no level goes last.
    val floorsByLevel = floors.sortBy { case (slug, fo) =>
      val level = fo("level").flatMap(_.asNumber).flatMap(_.toInt)
      (level.isEmpty, level.getOrElse(0), slug)
    }

    val floorsClass = container(
      "Floors",
      "floor",
      "hass.Floor",
      floorsByLevel.map { case (slug, _) =>
        slug -> s"${tick(s"Floor_$slug")} = new {}"
      }
    )

    val floorClasses = floors.map { case (slug, fo) =>
      val floorAreas = fo("areas")
        .flatMap(_.asObject)
        .map(_.keys.toList.sorted)
        .getOrElse(Nil)
      val areaProps = floorAreas.flatMap { a =>
        val prop = s"  ${tick(floorAreaName(a))}: ${tick(s"Area_$a")} = new {}"
        if (floorAreaName(a) == a) List(prop)
        else
          List(s"  /// Area `$a`: the floor's own `$a` keeps the name.", prop)
      }
      val areasList = Option.when(floorAreas.nonEmpty)(
        s"  areas = List(${floorAreas.map(a => tick(floorAreaName(a))).mkString(", ")})"
      )
      val fields = List(
        str(fo, "floor_id").map(v => s"  floor_id = ${pklString(v)}"),
        str(fo, "floor_name").map(v => s"  floor_name = ${pklString(v)}"),
        fo("level")
          .flatMap(_.asNumber)
          .flatMap(_.toInt)
          .map(l => s"  level = $l")
      ).flatten
      s"""class ${tick(s"Floor_$slug")} extends hass.Floor {
         |${(fields ++ areaProps ++ areasList).mkString("\n")}
         |}""".stripMargin
    }

    val deviceClasses = devices.map { case (slug, dvo) =>
      val deviceId = str(dvo, "device_id")
      val memberProps = entities.collect {
        case (key, eo)
            if deviceId.isDefined && str(eo, "device_id") == deviceId =>
          s"  ${tick(key)}: ${entityClass(key)} = ${tick(s"e_$key")}"
      }
      val entityList = Option.when(memberProps.nonEmpty)(
        s"  entities = List(${entities
            .collect {
              case (key, eo)
                  if deviceId.isDefined && str(eo, "device_id") == deviceId =>
                tick(key)
            }
            .mkString(", ")})"
      )
      val fields = List(
        str(dvo, "device_id").map(v => s"  device_id = ${pklString(v)}"),
        str(dvo, "device_name").map(v => s"  device_name = ${pklString(v)}"),
        str(dvo, "area_id").map(v => s"  area_id = ${pklString(v)}"),
        str(dvo, "manufacturer").map(v => s"  manufacturer = ${pklString(v)}"),
        str(dvo, "model").map(v => s"  model = ${pklString(v)}")
      ).flatten
      // A const like the `e_*` it lists: a const entity's `device` can name
      // nothing else, and the namespace below holds this same object.
      s"""class ${tick(s"Device_$slug")} extends hass.Device {
         |${(fields ++ memberProps ++ entityList).mkString("\n")}
         |}
         |
         |const hidden ${tick(s"d_$slug")}: ${tick(
          s"Device_$slug"
        )} = new {}""".stripMargin
    }

    val devicesClass = Option.when(devices.nonEmpty)(
      container(
        "Devices",
        "device",
        "hass.Device",
        devices.map { case (slug, _) =>
          slug -> s"${tick(s"Device_$slug")} = ${tick(s"d_$slug")}"
        }
      )
    )

    val serviceDomains = keyed("services").filterNot(_._2.isEmpty)
    val serviceClasses = serviceDomains.map { case (domain, services) =>
      val sorted = services.toList.sortBy(_._1)
      val typed = sorted.flatMap { case (service, facts) =>
        serviceData(domain, service, facts)
      }
      val members = sorted.map { case (service, facts) =>
        val c = facts.hcursor
        val fields =
          s"name = ${pklString(s"$domain/$service")}" ::
            c.get[String]("target")
              .toOption
              .filter(_ != "allowed")
              .map(t => s"target = ${pklString(t)}")
              .toList :::
            c.get[List[String]]("domains")
              .toOption
              .map(ds => s"domains = List(${ds.map(pklString).mkString(", ")})")
              .toList
        val cls =
          if (dataFields(facts).isEmpty) "hass.Service"
          else serviceClass(domain, service)
        s"  ${tick(service)}: $cls = new { ${fields.mkString("; ")} }"
      }
      s"""${typed.map(_ + "\n\n").mkString}class ${tick(s"Services_$domain")} {
         |${members.mkString("\n")}
         |}""".stripMargin
    }
    val servicesClass = Option.when(serviceDomains.nonEmpty)(
      s"""class Services extends ServiceNamespace {
         |${serviceDomains
          .map((domain, _) =>
            s"  ${tick(domain)}: ${tick(s"Services_$domain")} = new {}"
          )
          .mkString("\n")}
         |}
         |
         |services: Services = new {}""".stripMargin
    )

    // By alias: it must resolve to the same URI the library's own
    // `import "hass.pkl"` does, or a dump entity is not a card's `hass.Entity`
    // (ADR 0010, "Module identity").
    s"""/// GENERATED from the live HA registry by PklDump — do not edit.
       |/// The entity/area/floor dump, typed against `hass.pkl`.
       |///
       |/// EXTENDS the shared base so the house-wide namespaces (`entities`,
       |/// `lights`, …, `generic`, each answering `all`) are a declared contract
       |/// with `List()` defaults, not properties this generator has to remember
       |/// to emit. `extends` rather than `amends` because an amending module may
       |/// not declare classes, and a dump is mostly classes.
       |extends "@fh-dashboard/internal/dump-base.pkl"
       |
       |import "@fh-dashboard/hass.pkl"
       |import "@fh-dashboard/hass/attributes.pkl" as hassAttributes
       |import "@fh-dashboard/hass/icons.pkl" as hassIcons
       |
       |${iconDecls.mkString("\n")}
       |
       |${entityDecls.mkString("\n\n")}
       |
       |$entitiesClass
       |
       |${domainNamespaces.mkString("\n\n")}
       |
       |${areaClasses.mkString("\n\n")}
       |
       |$areasClass
       |${usersClass.getOrElse("")}
       |
       |${floorClasses.mkString("\n\n")}
       |
       |$floorsClass
       |${deviceSection(deviceClasses, devicesClass)}
       |${(serviceClasses ++ servicesClass).mkString("\n\n")}
       |""".stripMargin
  }

  private def haIcon(eo: JsonObject): Option[(String, JsonObject)] =
    eo("ha_icon").flatMap { i =>
      val c = i.hcursor
      (c.get[String]("name"), c.get[JsonObject]("icon")).tupled.toOption
    }

  private def iconConst(name: String): String = tick(s"i_$name")

  /** Sorted, so that HA answering in another order is the same dump. */
  private def iconLiteral(icon: JsonObject): String = {
    def names(field: String): List[(String, String)] =
      icon(field)
        .flatMap(_.asObject)
        .fold(Nil)(_.toList.flatMap((k, v) => v.asString.map(k -> _)))
    def mapping(field: String, entries: List[(String, String)]) =
      Option.when(entries.nonEmpty)(
        s"$field { ${entries.map((k, v) => s"[$k] = ${pklString(v)}").mkString("; ")} }"
      )
    val ranges = names("range")
      .flatMap((k, v) => k.toDoubleOption.map(n => (n, k, v)))
      .sortBy(_._1)
      .map((_, k, v) => k -> v)
    List(
      str(icon, "default").map(d => s"default = ${pklString(d)}"),
      mapping("state", names("state").sorted.map((k, v) => pklString(k) -> v)),
      mapping("range", ranges)
    ).flatten.mkString("new { ", "; ", " }")
  }

  private def serviceClass(domain: String, service: String): String =
    tick(s"Service_${domain}__$service")

  private def dataFields(facts: Json): List[(String, Json)] =
    facts.hcursor.get[JsonObject]("fields").fold(_ => Nil, _.toList)

  /** The class of a service whose fields HA lists, and that of its data. */
  private def serviceData(
      domain: String,
      service: String,
      facts: Json
  ): Option[String] =
    Option.when(dataFields(facts).nonEmpty) {
      val data = tick(s"Data_${domain}__$service")
      val props = dataFields(facts).map { (name, f) =>
        fieldNote(f).fold("")(n => s"  /// $n\n") +
          s"  ${tick(name)}: ${fieldType(f)}?"
      }
      s"""class $data extends hass.ServiceData {
         |${props.mkString("\n")}
         |}
         |class ${serviceClass(domain, service)} extends hass.Service {
         |  data: $data
         |}""".stripMargin
    }

  /** What HA's selector says a field takes. Its range is that of the slider in
    * HA's form and not what the service takes (a `transition` may pass its 300
    * seconds), so only a percentage is held to it.
    */
  private def fieldType(field: Json): String = {
    val c = field.hcursor
    def multiple(kind: String) =
      c.downField(kind).get[Boolean]("multiple").contains(true)
    if (c.downField("number").succeeded) {
      val n = c.downField("number")
      (
        n.get[String]("unit"),
        bound(n, "min"),
        bound(n, "max")
      ) match {
        case (Right("%"), Some(a), Some(b)) => s"Number(isBetween($a, $b))"
        case _                              => "Number"
      }
    } else if (c.downField("boolean").succeeded) "Boolean"
    else if (
      c.downField("select").succeeded &&
      !c.downField("select").downField("custom_value").succeeded
    ) {
      // An option is its value, or `{value, label}`.
      val options = c
        .downField("select")
        .get[List[Json]]("options")
        .getOrElse(Nil)
        .flatMap(o =>
          o.asString.orElse(o.hcursor.get[String]("value").toOption)
        )
        .distinct
        .map(pklString)
        .mkString("|")
      if (options.isEmpty) "hass.DataValue"
      else if (multiple("select")) s"(List<$options>|Listing<$options>)"
      else s"($options)"
    }
    // A number too: a `number` entity's value is a text in HA's form.
    else if (c.downField("text").succeeded && !multiple("text"))
      "(String|Number)"
    else "hass.DataValue"
  }

  private def fieldNote(field: Json): Option[String] = {
    val c = field.hcursor
    val n = c.downField("number")
    val unit = n
      .get[String]("unit")
      .fold(_ => "", u => if (u == "%") " %" else s" $u")
    val range = (bound(n, "min"), bound(n, "max")) match {
      case (Some(a), Some(b)) =>
        Some(s"$a to $b$unit in Home Assistant's form.")
      case (Some(a), None) => Some(s"From $a$unit in Home Assistant's form.")
      case (None, Some(b)) => Some(s"Up to $b$unit in Home Assistant's form.")
      case (None, None)    => Option.when(unit.nonEmpty)(s"In$unit.")
    }
    val required =
      Option.when(c.get[Boolean]("required").contains(true))("Required.")
    Option.when(required.nonEmpty || range.nonEmpty)(
      (required ++ range).mkString(" ").replaceAll("\\s+", " ")
    )
  }

  /** A range's end, unless it stands for having none (the largest long). */
  private def bound(number: ACursor, end: String): Option[String] =
    number
      .get[BigDecimal](end)
      .toOption
      .filter(_.abs < BigDecimal(10).pow(15))
      .map(_.bigDecimal.stripTrailingZeros.toPlainString)

  /** `hass.Floor`'s own properties. A floor class names each of its areas as a
    * property, and an area slugged like one of these would override it.
    */
  private[build] val FloorMembers =
    Set("floor_id", "floor_name", "areas", "level", "all", "allWithHidden")

  private def floorAreaName(slug: String): String =
    if (FloorMembers.contains(slug)) s"${slug}_area" else slug

  /** A namespace class holding one property per member, in `members` order, and
    * the same members as its `all`. A member slugged `all` is renamed
    * `all_<kind>` so it cannot shadow the list.
    */
  private def container(
      className: String,
      kind: String,
      element: String,
      members: List[(String, String)]
  ): String = {
    val named = members.map { case (slug, decl) =>
      (if (slug == "all") s"all_$kind" else slug) -> decl
    }
    s"""class $className {
       |${named.map { case (n, decl) => s"  ${tick(n)}: $decl" }.mkString("\n")}
       |  hidden all: List<$element> = List(${named
        .map(n => tick(n._1))
        .mkString(", ")})
       |}
       |
       |${className.toLowerCase}: $className = new {}""".stripMargin
  }

  /** One of `internal/dump-base.pkl`'s entity namespaces, filled: `named` as
    * (property, entity key) members, and `allWithHidden` of every member in
    * entity-id order. `unnamed` members are listed without a property.
    */
  private def namespace(
      className: String,
      property: String,
      base: String,
      named: List[(String, String)] = Nil,
      unnamed: List[String] = Nil
  ): String = {
    val props = named.map { case (n, key) =>
      s"  ${tick(n)}: ${entityClass(key)} = ${tick(s"e_$key")}"
    }
    val refs = named.map(n => tick(n._1)) ++ unnamed.map(k => tick(s"e_$k"))
    val all =
      Option.when(refs.nonEmpty)(
        s"  allWithHidden = List(${refs.mkString(", ")})"
      )
    s"""class $className extends $base {
       |${(props ++ all).mkString("\n")}
       |}
       |
       |$property: $className = new {}""".stripMargin
  }

  /** The entity a file has as `dump.lights.kitchen`, by its key in
    * `dump.entities`.
    */
  private[build] def entityOf(
      property: String,
      member: String
  ): Option[String] =
    if (Set("all", "allWithHidden")(member)) None
    else if (property == "entities") Some(member)
    else
      DomainNamespaces
        .find(ns => ns.property == property && ns != Generic)
        .map(_.keyOf(member))

  /** A typed domain's house namespace: `kind` is the domain. A member slugged
    * `all` is `all_light` there, as in [[container]].
    */
  private case class DomainNamespace(
      entityType: String,
      property: String,
      className: String,
      base: String,
      kind: String
  ) derives CanEqual {
    def memberOf(key: String): String =
      key.stripPrefix(s"${kind}_") match {
        case "all" => s"all_$kind"
        case id    => id
      }

    def keyOf(member: String): String =
      if (member == s"all_$kind") s"${kind}_all" else s"${kind}_$member"
  }

  private val Generic =
    DomainNamespace("", "generic", "Generic", "GenericNamespace", "generic")

  /** One per selector in `hass.pkl`; a number or select is typed but has none,
    * so it lands in [[Generic]] as `hass.generic` puts it.
    */
  private val DomainNamespaces: List[DomainNamespace] = List(
    DomainNamespace(
      "hass.LightEntity",
      "lights",
      "Lights",
      "LightNamespace",
      "light"
    ),
    DomainNamespace(
      "hass.LockEntity",
      "locks",
      "Locks",
      "LockNamespace",
      "lock"
    ),
    DomainNamespace(
      "hass.SensorEntity",
      "sensors",
      "Sensors",
      "SensorNamespace",
      "sensor"
    ),
    DomainNamespace(
      "hass.BinarySensorEntity",
      "binarySensors",
      "BinarySensors",
      "BinarySensorNamespace",
      "binary_sensor"
    ),
    DomainNamespace(
      "hass.SwitchEntity",
      "switches",
      "Switches",
      "SwitchNamespace",
      "switch"
    ),
    DomainNamespace(
      "hass.SceneEntity",
      "scenes",
      "Scenes",
      "SceneNamespace",
      "scene"
    ),
    DomainNamespace(
      "hass.ScriptEntity",
      "scripts",
      "Scripts",
      "ScriptNamespace",
      "script"
    ),
    DomainNamespace(
      "hass.ButtonEntity",
      "buttons",
      "Buttons",
      "ButtonNamespace",
      "button"
    ),
    DomainNamespace(
      "hass.InputButtonEntity",
      "inputButtons",
      "InputButtons",
      "InputButtonNamespace",
      "input_button"
    ),
    DomainNamespace(
      "hass.ClimateEntity",
      "climates",
      "Climates",
      "ClimateNamespace",
      "climate"
    ),
    DomainNamespace("hass.FanEntity", "fans", "Fans", "FanNamespace", "fan"),
    Generic
  )

  private def namespaceOf(eo: JsonObject): DomainNamespace =
    DomainNamespaces.find(_.entityType == entityType(eo)).getOrElse(Generic)

  private def deviceSection(
      classes: List[String],
      devicesClass: Option[String]
  ): String =
    devicesClass.fold("")(dc => s"\n${classes.mkString("\n\n")}\n\n$dc\n")

  private def str(o: JsonObject, field: String): Option[String] =
    o(field).flatMap(_.asString)

  private def entityType(eo: JsonObject): String =
    str(eo, "domain") match {
      case Some("light")         => "hass.LightEntity"
      case Some("lock")          => "hass.LockEntity"
      case Some("sensor")        => "hass.SensorEntity"
      case Some("binary_sensor") => "hass.BinarySensorEntity"
      case Some("switch")        => "hass.SwitchEntity"
      case Some("number")        => "hass.NumberEntity"
      case Some("input_number")  => "hass.InputNumberEntity"
      case Some("select")        => "hass.SelectEntity"
      case Some("input_select")  => "hass.InputSelectEntity"
      case Some("media_player")  => "hass.MediaPlayerEntity"
      case Some("scene")         => "hass.SceneEntity"
      case Some("script")        => "hass.ScriptEntity"
      case Some("button")        => "hass.ButtonEntity"
      case Some("input_button")  => "hass.InputButtonEntity"
      case Some("climate")       => "hass.ClimateEntity"
      case Some("fan")           => "hass.FanEntity"
      case _                     => GenericEntity
    }

  private val GenericEntity = "hass.GenericEntity"

  /** Owned by `hass.Entity`; an attribute of the same name is skipped. */
  private val ReservedProperties = Set(
    "entity_id",
    "domain",
    "friendly_name",
    "area_id",
    "floor_id",
    "id_hidden",
    "device_id",
    "entity_category",
    "platform",
    "translation_key",
    "original_name",
    "members",
    "volatileAttrs",
    "attrs",
    "state",
    "reading",
    "haIcon"
  )

  /** Modelled by the domain's schema, so not redeclared per entity. */
  private val SchemaModelled: Map[String, Set[String]] = Map(
    "light" -> Set(
      "supported_color_modes",
      "supported_features",
      "min_color_temp_kelvin",
      "max_color_temp_kelvin",
      "effect_list",
      // Live, so only a widened dump carries it; `brightness` is the schema's
      // axis.
      "brightness"
    ),
    // Not `code_format`: no card asks for a code, so it stays per-entity.
    "lock" -> Set("supported_features"),
    "sensor" -> Set(
      "device_class",
      "state_class",
      "unit_of_measurement",
      "options"
    ),
    "binary_sensor" -> Set("device_class"),
    "select" -> Set("options"),
    "input_select" -> Set("options"),
    "number" -> NumberFields.toSet,
    "input_number" -> NumberFields.toSet,
    "media_player" -> Set("source_list"),
    "climate" -> Set("hvac_modes", "preset_modes"),
    "fan" -> Set("preset_modes")
  )

  private lazy val NumberFields: List[String] =
    List("min", "max", "step", "unit_of_measurement")

  private def entityClass(key: String): String = tick(s"E_$key")

  /** Assignments to fields the domain class declares; groups are
    * [[schemaGroups]].
    */
  private def schemaFields(eo: JsonObject): List[String] = {
    val attrs = eo("attributes").flatMap(_.asObject).getOrElse(JsonObject.empty)
    str(eo, "domain") match {
      case Some("light") =>
        val modes = attrs("supported_color_modes")
          .flatMap(_.asArray)
          .fold(Vector.empty[String])(_.flatMap(_.asString))
        val (known, unknown) = modes.partition(HassVocabulary.ColorModes)
        val features = attrs("supported_features")
          .flatMap(_.asNumber)
          .flatMap(_.toInt)
          .map(v => s"  supported_features = $v")
        Option
          .when(known.nonEmpty)(
            s"  colourModes = new Listing { ${known.map(pklString).mkString("; ")} }"
          )
          .toList ++ unknown.map(unvendored("supported_color_modes", _)) ++
          features
      case Some("lock") =>
        attrs("supported_features")
          .flatMap(_.asNumber)
          .flatMap(_.toInt)
          .map(v => s"  supported_features = $v")
          .toList
      case Some("sensor") =>
        vocabField(attrs, "device_class", HassVocabulary.SensorDeviceClasses) ++
          vocabField(attrs, "state_class", HassVocabulary.SensorStateClasses) ++
          str(attrs, "unit_of_measurement")
            .map(v => s"  unit_of_measurement = ${pklString(v)}")
            .toList ++
          options(attrs)
      case Some("select") | Some("input_select") => options(attrs)
      case Some("number") | Some("input_number") =>
        NumberFields.flatMap(assigned(attrs, _)).map("  " + _)
      case Some("binary_sensor") =>
        vocabField(
          attrs,
          "device_class",
          HassVocabulary.BinarySensorDeviceClasses
        )
      case _ => Nil
    }
  }

  /** An entity's `options`: a sensor's enum, a select's choices. */
  private def options(attrs: JsonObject): List[String] =
    attrs("options")
      .flatMap(pklTyped)
      .map { case (_, rendered) => s"  options = $rendered" }
      .toList

  /** `name` as the entity reports it, for a field the domain class declares. */
  private def assigned(
      attrs: JsonObject,
      name: String,
      field: String = ""
  ): Option[String] =
    attrs(name)
      .flatMap(pklTyped)
      .map { case (_, rendered) =>
        s"${if (field.isEmpty) name else field} = $rendered"
      }

  /** A field typed by a vendored union takes only the values that union names
    * (ADR 0013): HA adding one is not a breaking change, but assigning it here
    * would fail every dashboard that reads the field.
    */
  private def vocabField(
      attrs: JsonObject,
      name: String,
      known: Set[String]
  ): List[String] =
    str(attrs, name).toList.map { v =>
      if (known.contains(v)) s"  $name = ${pklString(v)}"
      else unvendored(name, v)
    }

  private def unvendored(name: String, value: String): String =
    s"  // $name $value is not in the vendored union; re-sync hass/"

  /** `hass/attributes.pkl`'s class for a kind `hass.pkl` has none of its own
    * for; a modelled one names its own.
    */
  private def documentedAttributes(key: String, eo: JsonObject): List[String] =
    str(eo, "domain")
      .filter(d =>
        entityType(eo) == GenericEntity && HassAttributes.ofDomain.contains(d)
      )
      .map(d =>
        s"  hidden attrs: hassAttributes.${HassAttributes.className(d)} = " +
          s"new { owner = ${tick(s"e_$key")} }"
      )
      .toList

  /** Each complete capability group, narrowed on the entity's own class
    * (`ColourTemp?` on the domain, `ColourTemp` here), so a named entity needs
    * no `!!` while generic code still guards. A partial group is dropped and
    * reported by [[warnings]]: Pkl's lazy required properties would blame the
    * schema much later.
    */
  private def schemaGroups(key: String, eo: JsonObject): List[String] = {
    val attrs = eo("attributes").flatMap(_.asObject).getOrElse(JsonObject.empty)
    // So a card given only the group knows its subject; the self-reference is
    // fine, module consts resolve lazily.
    val owner = s"owner = ${tick(s"e_$key")}"
    str(eo, "domain") match {
      case Some("light") =>
        val colourTemp = (
          attrs("min_color_temp_kelvin").flatMap(_.asNumber).flatMap(_.toInt),
          attrs("max_color_temp_kelvin").flatMap(_.asNumber).flatMap(_.toInt)
        ) match {
          case (Some(lo), Some(hi)) =>
            Some(
              "  hidden colourTemp: hass.ColourTemp = " +
                s"new { $owner; min_kelvin = $lo; max_kelvin = $hi }"
            )
          case _ => None
        }
        val colour = Option.when(
          attrs("supported_color_modes")
            .flatMap(_.asArray)
            .exists(_.flatMap(_.asString).exists(HassVocabulary.ColourModes))
        )(s"  hidden colour: hass.Colour = new { $owner }")
        val effects = attrs("effect_list")
          .flatMap(pklTyped)
          .map { case (_, rendered) =>
            s"  hidden effects: hass.Effects = new { $owner; list = $rendered }"
          }
        List(colourTemp, colour, effects).flatten
      case Some("climate") =>
        List(
          climateTarget(attrs, owner),
          optionsGroup(
            attrs,
            "hvac_modes",
            "hvacModes",
            "hass.HvacModes",
            owner
          ),
          optionsGroup(
            attrs,
            "preset_modes",
            "presets",
            "hass.ClimatePresets",
            owner
          )
        ).flatten
      case Some("media_player") =>
        optionsGroup(
          attrs,
          "source_list",
          "sources",
          "hass.Sources",
          owner
        ).toList
      case Some("fan") =>
        optionsGroup(
          attrs,
          "preset_modes",
          "presets",
          "hass.FanPresets",
          owner
        ).toList
      case _ => Nil
    }
  }

  /** `ClimateEntityFeature.TARGET_TEMPERATURE`, which one that only keeps to a
    * range lacks.
    */
  private val TargetTemperature = 1

  private def climateTarget(
      attrs: JsonObject,
      owner: String
  ): Option[String] =
    attrs("supported_features")
      .flatMap(_.asNumber)
      .flatMap(_.toInt)
      .filter(f => (f & TargetTemperature) != 0)
      .map { _ =>
        val fields = owner :: List(
          assigned(attrs, "min_temp", "min"),
          assigned(attrs, "max_temp", "max"),
          assigned(attrs, "target_temp_step")
        ).flatten
        s"  hidden target: hass.ClimateTarget = new { ${fields.mkString("; ")} }"
      }

  /** A list attribute as a `hass.Options` group; none where it is absent or
    * empty, since a choice of nothing is no choice.
    */
  private def optionsGroup(
      attrs: JsonObject,
      attr: String,
      property: String,
      groupType: String,
      owner: String
  ): Option[String] =
    attrs(attr)
      .filter(_.asArray.exists(_.nonEmpty))
      .flatMap(pklTyped)
      .map { case (_, rendered) =>
        s"  hidden $property: $groupType = new { $owner; list = $rendered }"
      }

  /** Not fatal: one odd integration must not stop the house's dump. */
  def warnings(transformed: Json): List[String] = {
    def objects(field: String): List[(String, JsonObject)] =
      transformed.hcursor
        .downField(field)
        .focus
        .flatMap(_.asObject)
        .map(_.toList.flatMap { case (k, v) => v.asObject.map(k -> _) })
        .getOrElse(Nil)

    val renamedAreas = objects("floors").sortBy(_._1).flatMap { case (f, fo) =>
      fo("areas")
        .flatMap(_.asObject)
        .fold(Nil)(_.keys.toList.sorted)
        .filter(a => floorAreaName(a) != a)
        .map(a =>
          s"floor $f: area '$a' is `${floorAreaName(a)}` on the floor, " +
            s"which has a '$a' of its own"
        )
    }

    renamedAreas ++ objects("entities")
      .sortBy(_._1)
      .filter { case (_, eo) =>
        str(eo, "domain").contains("light")
      }
      .flatMap { case (_, eo) =>
        val id = str(eo, "entity_id").getOrElse("?")
        val attrs =
          eo("attributes").flatMap(_.asObject).getOrElse(JsonObject.empty)
        val lo = attrs("min_color_temp_kelvin").isDefined
        val hi = attrs("max_color_temp_kelvin").isDefined
        val modes = attrs("supported_color_modes")
          .flatMap(_.asArray)
          .fold(Set.empty[String])(_.flatMap(_.asString).toSet)
        List(
          Option.when(lo != hi)(
            s"$id: colour temperature half-reported (min=$lo max=$hi) — " +
              "dropping the colourTemp group"
          ),
          Option.when(modes.contains("color_temp") && !(lo && hi))(
            s"$id: reports the color_temp mode but no kelvin range — " +
              "colourTemp will be null"
          )
        ).flatten
      }
  }

  /** Non-nullable, on the entity's own class: whether X exists is whether the
    * property does.
    */
  private def capabilityDecls(eo: JsonObject): List[String] = {
    val attrs = eo("attributes").flatMap(_.asObject).getOrElse(JsonObject.empty)
    val modelled =
      SchemaModelled.getOrElse(str(eo, "domain").getOrElse(""), Set.empty)
    val live = eo("live")
      .flatMap(_.asArray)
      .getOrElse(Vector.empty)
      .flatMap(_.asString)
      .map(name => s"  hidden $name: hass.Live = live(${pklString(name)})")
    live.toList ++ attrs.toList
      .filterNot { case (name, _) =>
        ReservedProperties.contains(name) || modelled.contains(name)
      }
      .sortBy(_._1)
      .flatMap { case (name, value) =>
        pklTyped(value).map { case (tpe, rendered) =>
          s"  ${tick(name)}: $tpe = $rendered"
        }
      }
  }

  private def entityLiteral(
      eo: JsonObject,
      known: Set[String],
      deviceSlugs: Map[String, String]
  ): String = {
    val memberRefs = eo("members")
      .flatMap(_.asArray)
      .getOrElse(Vector.empty)
      .flatMap(_.asString)
      .map(RegistryDump.entityKey)
      .filter(known.contains)
      .distinct
    val members = Option.when(memberRefs.nonEmpty)(
      s"  members = List(${memberRefs.map(k => tick(s"e_$k")).mkString(", ")})"
    )

    val fields = List(
      str(eo, "entity_id").map(v => s"  entity_id = ${pklString(v)}"),
      str(eo, "domain").map(v => s"  domain = ${pklString(v)}"),
      str(eo, "friendly_name").map(v => s"  friendly_name = ${pklString(v)}"),
      str(eo, "area_id").map(v => s"  area_id = ${pklString(v)}"),
      str(eo, "floor_id").map(v => s"  floor_id = ${pklString(v)}"),
      str(eo, "device_id").map(v => s"  device_id = ${pklString(v)}"),
      str(eo, "device_id")
        .flatMap(deviceSlugs.get)
        .map(slug => s"  device = ${tick(s"d_$slug")}"),
      str(eo, "entity_category").map(v =>
        s"  entity_category = ${pklString(v)}"
      ),
      str(eo, "platform").map(v => s"  platform = ${pklString(v)}"),
      str(eo, "translation_key").map(v =>
        s"  translation_key = ${pklString(v)}"
      ),
      str(eo, "original_name").map(v => s"  original_name = ${pklString(v)}"),
      haIcon(eo).map((name, _) => s"  haIcon = ${iconConst(name)}"),
      eo("id_hidden")
        .flatMap(_.asBoolean)
        .filter(identity)
        .as("  id_hidden = true")
      // Capability values are defaults on the entity's own class, not here.
    ).flatten ++ schemaFields(eo) ++ members.toList

    s"new {\n${fields.mkString("\n")}\n}"
  }

  /** None for objects, mixed arrays and nulls: a property is declared only when
    * its type can be stated, and a null is the same as absent.
    */
  private def pklTyped(j: Json): Option[(String, String)] =
    j.fold(
      None,
      b => Some("Boolean" -> b.toString),
      n =>
        Some(
          n.toLong
            .map(l => "Int" -> l.toString)
            .getOrElse("Float" -> n.toDouble.toString)
        ),
      s => Some("String" -> pklString(s)),
      arr =>
        val strings = arr.flatMap(_.asString)
        val numbers = arr.flatMap(_.asNumber)
        if (arr.nonEmpty && strings.sizeIs == arr.size)
          Some(
            "Listing<String>" ->
              s"new Listing { ${strings.map(pklString).mkString("; ")} }"
          )
        else if (arr.nonEmpty && numbers.sizeIs == arr.size)
          Some(
            "Listing<Number>" ->
              s"new Listing { ${numbers.map(_.toDouble).mkString("; ")} }"
          )
        else None
      ,
      _ => None
    )

  private def areaFields(ao: JsonObject): List[String] =
    List(
      str(ao, "area_id").map(v => s"  area_id = ${pklString(v)}"),
      str(ao, "area_name").map(v => s"  area_name = ${pklString(v)}"),
      str(ao, "floor_id").map(v => s"  floor_id = ${pklString(v)}")
    ).flatten

  // Pkl's own lexer, so the keyword set cannot drift from the evaluator.
  private[build] def tick(name: String): String =
    org.pkl.parser.Lexer.maybeQuoteIdentifier(name)

  // Escaping `\` first also defuses `\(` interpolation.
  private[build] def pklString(s: String): String = {
    val escaped = s
      .replace("\\", "\\\\")
      .replace("\"", "\\\"")
      .replace("\n", "\\n")
      .replace("\r", "\\r")
      .replace("\t", "\\t")
    s""""$escaped""""
  }
}
