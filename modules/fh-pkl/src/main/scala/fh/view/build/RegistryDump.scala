package fh.view.build

import api.homeassistant.HomeAssistantApi
import api.homeassistant.ws.domain.{
  Area,
  Device,
  EntitiesEvent,
  Entity as RegistryEntity,
  Floor,
  HaAccount
}
import cats.effect.IO
import cats.effect.std.Env
import cats.syntax.all.*
import fh.view.model.IdKind
import ha.runtime.definitions.{DeviceId, ReadableEntityId}
import io.circe.{Json, JsonObject}

import scala.concurrent.duration.*

/** What the authoring layer can see; [[PklDump]] decides how it is typed.
  *
  * Registries, not a Jinja template through `/api/template`: that truncates at
  * 262144 characters (the template already filled ~228k), and cannot reach
  * `entity_category` or a whole-device listing. See ADR 0013.
  */
object RegistryDump {

  /** Only static attributes: any change re-hashes the dump package and
    * re-evaluates every dashboard. Before adding one, look for it moving in a
    * day of HA's history (180s of deltas missed `icon`, [[isLive]]).
    * `entity_picture` carries a rotating `access_token` and is excluded.
    */
  val CapabilityAttributes: Set[String] = Set(
    // any domain
    "device_class",
    "unit_of_measurement",
    "state_class",
    "supported_features",
    // light
    "supported_color_modes",
    "effect_list",
    "min_color_temp_kelvin",
    "max_color_temp_kelvin",
    // number / input_number
    "min",
    "max",
    "step",
    "mode",
    // select / input_select
    "options",
    // climate
    "hvac_modes",
    "min_temp",
    "max_temp",
    "target_temp_step",
    "fan_modes",
    "preset_modes",
    "swing_modes",
    // media_player
    "source_list",
    "sound_mode_list",
    // vacuum / lawn_mower
    "fan_speed_list"
  )

  /** Attributes whose value moves, of which the dump says only that the entity
    * has one. `icon` often follows the state (a phone's battery). `min` and
    * `max` are settings on these domains and readings elsewhere (a price
    * sensor's lowest today). A media player's features follow what it plays: a
    * Chromecast's change with the app.
    */
  private def isLive(domain: String, attribute: String): Boolean =
    attribute match {
      case "icon"               => true
      case "min" | "max"        => !RangeDomains.contains(domain)
      case "supported_features" => domain == "media_player"
      case _                    => false
    }

  /** [[PklDump]] writes each entry once, by its name. */
  def iconField(icon: Option[HaIcons.Entry]): List[(String, Json)] =
    icon
      .map(i =>
        "ha_icon" -> Json
          .obj("name" -> Json.fromString(i.name), "icon" -> i.value)
      )
      .toList

  private val RangeDomains: Set[String] =
    Set("number", "input_number", "text", "input_text")

  /** An entity's attributes as the dump holds them: the fixed ones with their
    * values, the live ones by name.
    */
  def attributeFields(
      domain: String,
      attributes: Map[String, Json]
  ): List[(String, Json)] = {
    val (live, fixed) = attributes.partition((k, _) => isLive(domain, k))
    List(
      "attributes" -> Json.fromFields(fixed),
      "live" -> Json.fromValues(live.keys.toList.sorted.map(Json.fromString))
    )
  }

  // A light group helper's members, then a ZHA group's.
  private val MemberAttributes: List[String] =
    List("entity_id", "group_entities")

  /** Additive; the same static-only rule applies. */
  private def extraAttributes: IO[Set[String]] =
    Env[IO]
      .get("FH_DUMP_ATTRIBUTES")
      .map(
        _.fold(Set.empty[String])(
          _.split(",").map(_.trim).filter(_.nonEmpty).toSet
        )
      )

  /** Waits until Home Assistant has started: while it starts, whatever an
    * integration has not set up yet is missing. `starting` is told once, and
    * only when there is something to wait for.
    */
  def fetch(api: HomeAssistantApi[IO], starting: IO[Unit]): IO[Json] =
    awaitRunning(api, starting) *> extraAttributes.flatMap(extra =>
      fetchWith(api, CapabilityAttributes ++ extra)
    )

  /** Polled: `homeassistant_started` can fall between the look at the state and
    * the subscription, and is then never sent again.
    */
  private[build] def awaitRunning(
      api: HomeAssistantApi[IO],
      starting: IO[Unit]
  ): IO[Unit] =
    api.getConfigWS
      .map(_.hcursor.get[String]("state").toOption)
      .flatMap {
        case Some("RUNNING") | None => IO.unit
        case Some(_)                =>
          starting *> IO.sleep(StartedPoll) >> awaitRunning(api, IO.unit)
      }

  private val StartedPoll = 2.seconds

  private def fetchWith(
      api: HomeAssistantApi[IO],
      carried: Set[String]
  ): IO[Json] =
    (
      snapshot(api),
      api.configEntityRegistryList.map(_.values.toList),
      api.configDeviceRegistryList.map(_.values.toList),
      api.configAreaRegistryList,
      api.configFloorRegistryList,
      api.configAuthList,
      api.getServices,
      HaIcons.fetch(api)
    ).flatMapN(
      (
          states,
          registry,
          devices,
          areas,
          floors,
          accounts,
          services,
          icons
      ) =>
        IO.blocking(
          transform(
            build(
              states,
              registry,
              devices,
              areas,
              floors,
              accounts,
              carried,
              services,
              icons
            )
          )
        )
    )

  /** The first frame of `subscribe_entities`. The dump's is unfiltered, unlike
    * the runtime feed: an author writes the next dashboard against entities
    * nothing reads yet.
    */
  private[build] def snapshot(
      api: HomeAssistantApi[IO],
      only: Option[Set[String]] = None
  ): IO[Map[String, EntitiesEvent.Full]] =
    api.entities(only).use(_.head.compile.lastOrError).map(_.added)

  /** A left join from states: the registry also lists disabled entities (2296
    * against 1069 with state on the dev instance), and a few like `sun.sun`
    * have state but no registry row.
    */
  def build(
      states: Map[String, EntitiesEvent.Full],
      registry: List[RegistryEntity],
      devices: List[Device],
      areas: List[Area],
      floors: List[Floor],
      accounts: List[HaAccount] = Nil,
      carried: Set[String] = CapabilityAttributes,
      services: Json = Json.obj(),
      icons: HaIcons = HaIcons.Empty
  ): Json = {
    val byEntityId: Map[String, RegistryEntity] =
      registry.map(e => ReadableEntityId.toString(e.entity_id) -> e).toMap
    val deviceById: Map[String, Device] =
      devices.map(d => DeviceId.toString(d.id) -> d).toMap
    val floorOfArea: Map[String, String] =
      areas.flatMap(a => a.floor_id.map(a.area_id -> _)).toMap

    val entityJson = states.toList.sortBy(_._1).map { case (entityId, full) =>
      val reg = byEntityId.get(entityId)
      val device = reg.flatMap(_.device_id).map(DeviceId.toString)
      // The device's area unless overridden, as HA's `area_id()` does.
      val areaId =
        reg
          .flatMap(_.area_id)
          .orElse(device.flatMap(deviceById.get).flatMap(_.area_id))

      val domain = entityId.takeWhile(_ != '.')
      Json.fromFields(
        List(
          "entity_id" -> Json.fromString(entityId),
          "domain" -> Json.fromString(domain),
          // Only the state carries the composed name.
          "friendly_name" -> full.attributes
            .get("friendly_name")
            .getOrElse(Json.Null),
          "id_hidden" -> Json.fromBoolean(reg.exists(_.hidden_by.isDefined)),
          "entity_category" -> reg
            .flatMap(_.entity_category)
            .fold(Json.Null)(Json.fromString),
          // Which part an entity plays on its device, as its integration says
          // (#541). Static registry facts, so the content hash does not move.
          "platform" -> reg.map(_.platform).fold(Json.Null)(Json.fromString),
          "translation_key" -> reg
            .flatMap(_.translation_key)
            .fold(Json.Null)(Json.fromString),
          "original_name" -> reg
            .flatMap(_.original_name)
            .fold(Json.Null)(Json.fromString),
          "device_id" -> device.fold(Json.Null)(Json.fromString),
          "area_id" -> areaId.fold(Json.Null)(Json.fromString),
          "floor_id" -> areaId
            .flatMap(floorOfArea.get)
            .fold(Json.Null)(Json.fromString),
          "members" -> Json.fromValues(members(full))
        ) ++ iconField(
          icons.of(
            domain,
            full.attributes.get("device_class").flatMap(_.asString),
            reg.map(_.platform),
            reg.flatMap(_.translation_key)
          )
        ) ++ attributeFields(
          domain,
          full.attributes
            .filter((k, _) => carried.contains(k) || isLive(domain, k))
        )
      )
    }

    // Keyed here, deduplicated: two bulbs of one model share a name.
    val deviceJson = dedupeKeyed(
      devices.sortBy(d => DeviceId.toString(d.id)).map { d =>
        val name = d.name_by_user.getOrElse(d.name)
        slug(name) -> Json.fromFields(
          List(
            "device_id" -> Json.fromString(DeviceId.toString(d.id)),
            "device_name" -> Json.fromString(name),
            "area_id" -> d.area_id.fold(Json.Null)(Json.fromString),
            "manufacturer" -> d.manufacturer.fold(Json.Null)(Json.fromString),
            "model" -> d.model.fold(Json.Null)(Json.fromString)
          )
        )
      }
    )

    Json.obj(
      "floors" -> Json.fromValues(floors.sortBy(_.floor_id).map { f =>
        Json.fromFields(
          List(
            "floor_id" -> Json.fromString(f.floor_id),
            "floor_name" -> Json.fromString(f.name),
            "level" -> f.level.fold(Json.Null)(l => Json.fromInt(l))
          )
        )
      }),
      "areas" -> Json.fromValues(areas.sortBy(_.area_id).map { a =>
        Json.fromFields(
          List(
            "area_id" -> Json.fromString(a.area_id),
            "area_name" -> Json.fromString(a.name),
            "floor_id" -> a.floor_id.fold(Json.Null)(Json.fromString)
          )
        )
      }),
      "devices" -> deviceJson,
      "entities" -> Json.fromValues(entityJson),
      // Not Supervisor, Cast or the content user, two of which are admins.
      "users" -> Json.fromValues(
        accounts.filter(_.isPerson).sortBy(_.id).map { a =>
          Json.obj(
            "user_id" -> Json.fromString(a.id),
            "user_name" -> Json.fromString(a.name),
            "is_admin" -> Json.fromBoolean(a.isAdmin),
            "is_owner" -> Json.fromBoolean(a.is_owner)
          )
        }
      ),
      "services" -> serviceFacts(services)
    )
  }

  /** `domain -> service -> {target, domains, fields}` of HA's `get_services`.
    * Without a `target`, HA may still take an `entity_id` field; and an
    * integration that describes nothing has said nothing, so it is allowed
    * either way.
    */
  private def serviceFacts(byDomain: Json): Json = {
    def facts(service: Json): Json = {
      val c = service.hcursor
      val fields = c.downField("fields").keys.fold(Set.empty[String])(_.toSet)
      val described = Json.obj("fields" -> Json.fromFields(fieldFacts(service)))
      val facts = c.get[Json]("target").toOption.filter(_.isObject) match {
        case Some(target) =>
          val kinds = target.hcursor
            .get[List[Json]]("entity")
            .getOrElse(Nil)
            .map(_.hcursor.get[List[String]]("domain").getOrElse(Nil))
          // One entry that names no domain takes any.
          val domains =
            if (kinds.exists(_.isEmpty)) Nil else kinds.flatten.distinct.sorted
          Json.obj(
            "target" -> Json.fromString("needed"),
            "domains" -> Json.fromValues(domains.map(Json.fromString))
          )
        case None =>
          val target =
            if (fields.contains("entity_id") || fields.isEmpty) "allowed"
            else "none"
          Json.obj("target" -> Json.fromString(target))
      }
      facts.deepMerge(described)
    }
    Json.fromFields(for {
      (domain, services) <- byDomain.asObject.toList.flatMap(_.toList)
      named <- services.asObject.toList
    } yield domain -> Json.fromJsonObject(named.mapValues(facts)))
  }

  /** What HA says of each field of a service, a section's among them, by name:
    * `required`, and the part of its form's selector that says what it takes. A
    * field named as a target key is left out, being the call's own to set
    * ([[fh.view.model.IdKind]]).
    */
  private def fieldFacts(service: Json): List[(String, Json)] = {
    def fields(of: Json): List[(String, Json)] =
      of.hcursor
        .get[JsonObject]("fields")
        .fold(_ => Nil, _.toList)
        .flatMap((name, f) =>
          if (f.hcursor.downField("fields").succeeded) fields(f)
          else List(name -> f)
        )
    fields(service)
      .filterNot((name, _) => name == "exclude" || IdKind.ofKey(name).isDefined)
      .sortBy(_._1)
      .map { (name, f) =>
        val selector = f.hcursor.downField("selector")
        val kind = SelectorKinds.collectFirst {
          case (hers, ours) if selector.downField(hers).succeeded =>
            ours -> selector.get[JsonObject](hers).fold(_ => Json.obj(), said)
        }
        val required = f.hcursor.get[Boolean]("required").contains(true)
        name -> Json.fromFields(
          Option.when(required)("required" -> Json.True).toList ++ kind
        )
      }
  }

  /** The selectors that say what type a field takes, and that type. The rest
    * pick a thing in HA's form, and are left open.
    */
  private val SelectorKinds = List(
    "number" -> "number",
    "color_temp" -> "number",
    "boolean" -> "boolean",
    "select" -> "select",
    "text" -> "text"
  )

  /** Of a selector, what types the field or tells its author something. */
  private def said(selector: JsonObject): Json = Json.fromFields(
    selector.toList.collect {
      case (k @ ("min" | "max" | "options" | "multiple"), v) => k -> v
      case ("unit_of_measurement" | "unit", v)               => "unit" -> v
      case ("custom_value", v @ Json.True) => "custom_value" -> v
    }
  )

  /** `_2`, `_3`, ... on a repeat; input order decides who keeps the bare slug,
    * so sort first.
    */
  private def dedupeKeyed(entries: List[(String, Json)]): Json = {
    val (out, _) =
      entries.foldLeft((List.empty[(String, Json)], Map.empty[String, Int])) {
        case ((acc, seen), (slug, value)) =>
          val n = seen.getOrElse(slug, 0)
          val key = if (n == 0) slug else s"${slug}_${n + 1}"
          ((key -> value) :: acc, seen.updated(slug, n + 1))
      }
    Json.fromJsonObject(JsonObject.fromIterable(out.reverse))
  }

  private def members(full: EntitiesEvent.Full): List[Json] =
    MemberAttributes
      .flatMap(full.attributes.get)
      .flatMap(_.asArray)
      .flatten
      .filter(_.isString)

  /** Lists into objects keyed by identifier: entities by `entity_id`, the rest
    * by slugged name. Each floor also gets its own areas, keyed the same way.
    */
  def transform(raw: Json): Json = {
    def keyBy(arr: Json, keyField: String, key: String => String): Json =
      arr.asArray match {
        case None        => arr
        case Some(items) =>
          val entries = items.flatMap { item =>
            item.hcursor.get[String](keyField).toOption.map { raw =>
              key(raw) -> item
            }
          }
          Json.fromJsonObject(JsonObject.fromIterable(entries))
      }

    raw.asObject match {
      case None      => raw
      case Some(obj) =>
        val areasArr = obj("areas").getOrElse(Json.arr())
        val areaItems = areasArr.asArray.getOrElse(Vector.empty)

        def withAreas(floor: Json): Json = {
          val fid = floor.hcursor.get[String]("floor_id").toOption
          val mine = Json.fromValues(
            areaItems.filter(a =>
              a.hcursor.get[String]("floor_id").toOption == fid
            )
          )
          floor.deepMerge(Json.obj("areas" -> keyBy(mine, "area_name", slug)))
        }

        val floorsArr = obj("floors").getOrElse(Json.arr())
        val enrichedFloors = floorsArr.asArray match {
          case Some(items) => Json.fromValues(items.map(withAreas))
          case None        => floorsArr
        }

        Json.fromJsonObject(
          obj
            .add("areas", keyBy(areasArr, "area_name", slug))
            .add("floors", keyBy(enrichedFloors, "floor_name", slug))
            .add(
              "entities",
              keyBy(
                obj("entities").getOrElse(Json.arr()),
                "entity_id",
                entityKey
              )
            )
            .add(
              "users",
              keyBy(obj("users").getOrElse(Json.arr()), "user_name", slug)
            )
        )
    }
  }

  private[build] def entityKey(id: String): String = id.replace(".", "_")

  // `ø`/`æ` do not decompose under NFD, hence the explicit folds.
  private[build] def slug(name: String): String =
    java.text.Normalizer
      .normalize(
        name.toLowerCase.replace("ø", "o").replace("æ", "ae").replace("å", "a"),
        java.text.Normalizer.Form.NFD
      )
      .replaceAll("\\p{M}+", "")
      .replaceAll("[^a-z0-9]+", "_")
      .replaceAll("^_+|_+$", "")
}
