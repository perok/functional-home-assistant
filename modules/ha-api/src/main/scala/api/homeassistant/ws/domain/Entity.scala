package api.homeassistant.ws.domain

import ha.runtime.definitions.*
import io.circe.{Decoder, Encoder, Json}
// TODO make these into package api.homeassistant.ws private?

// TODO neotypes? https://github.com/kitlangton/neotype/blob/main/modules/neotype-circe/shared/src/main/scala/neotype/interop/circe/Main.scala

case class Manifest(
    domain: ManifestDomain,
    name: String,
    integration_type: Option[String]
) derives Encoder,
      Decoder

case class ConfigEntry(
    entry_id: EntryId,
    domain: ManifestDomain,
    title: String,
    source: String,
    state: String, // loaded not_loaded
    supported_options: Option[String],
    disabled_by: Option[String]
) derives Encoder,
      Decoder

case class Entity(
    area_id: Option[String],
    categories: Json,
    config_entry_id: Option[String], // TODO entryid?
    config_subentry_id: Option[String],
    created_at: Double,
    device_id: Option[DeviceId],
    disabled_by: Option[String],
    entity_category: Option[String],
    entity_id: ReadableEntityId,
    hidden_by: Option[Json],
    icon: Option[Json],
    id: EntityId,
    labels: List[Json],
    modified_at: Json,
    name: Option[String],
    options: Option[Json],
    original_name: Option[String],
    platform: String,
    translation_key: Option[String],
    unique_id: String
) {
  def bestName: String = name
    .orElse(original_name)
    .getOrElse(ReadableEntityId.toString(entity_id))
}

object Entity {
  given Decoder[Entity] = DecoderWithWarnMissing.ignoring(
    // Until HA 2026.10.
    "has_entity_name",
    // Since HA 2026.10, derived from `area_id`/`device_id`.
    "next_name_part"
  )
}
case class Device(
    area_id: Option[String],
    configuration_url: Option[String],
    // Since HA 2026.8.
    config_entry_id: Option[EntryId],
    config_subentry_id: Option[String],
    // HA 2026.12 omits this and most optional fields on a child device
    // (`parent_device_id` set).
    connections: List[List[String]] = Nil,
    created_at: Double,
    disabled_by: Option[String],
    entry_type: Option[String],
    hw_version: Option[String],
    id: DeviceId,
    identifiers: List[List[String]],
    labels: List[Json],
    manufacturer: Option[String],
    model: Option[String],
    model_id: Option[String],
    serial_number: Option[String],
    modified_at: Json,
    name_by_user: Option[String],
    name: String,
    sw_version: Option[String],
    // HA 2026.9: one outlet of a power strip, one level deep. Not
    // `via_device_id`, which is "reached through", not "part of".
    parent_device_id: Option[DeviceId],
    via_device_id: Option[String]
)

object Device {
  given Decoder[Device] = DecoderWithWarnMissing.ignoring(
    // Deprecated in HA 2026.8 for `config_entry_id`.
    "config_entries",
    "config_entries_subentries",
    "primary_config_entry",
    // Since HA 2026.10, derived from `area_id`/`parent_device_id`.
    "next_name_part"
  )
}

/** Unlike Jinja's `areas()`, carries `floor_id`. */
case class Area(
    aliases: List[String],
    area_id: String,
    created_at: Double,
    floor_id: Option[String],
    humidity_entity_id: Option[String],
    icon: Option[String],
    labels: List[String],
    modified_at: Json,
    name: String,
    picture: Option[String],
    temperature_entity_id: Option[String]
)

object Area {
  given Decoder[Area] = DecoderWithWarnMissing.derived
}

/** `level` orders floors (a basement is negative); Jinja's `floors()` lacks it.
  */
case class Floor(
    aliases: List[String],
    created_at: Double,
    floor_id: String,
    icon: Option[String],
    level: Option[Int],
    modified_at: Json,
    name: String
)

object Floor {
  given Decoder[Floor] = DecoderWithWarnMissing.derived
}

/** The whole identity and role source for dashboard access (issue #89). Not
  * [[DecoderWithWarnMissing]]: it warns and carries on, so a missing `is_admin`
  * would fail open.
  */
case class HaUser(
    id: String,
    name: String,
    is_admin: Boolean,
    is_owner: Boolean
) derives Decoder,
      Encoder.AsObject,
      CanEqual

/** Not [[HaUser]]: `config/auth/list` has no `is_admin`, the role is
  * `system-admin` group membership (verified against HA 2026.8.2).
  * `system_generated` accounts (Supervisor, Cast) are not people, and one of
  * them is an admin.
  */
case class HaAccount(
    id: String,
    name: String,
    group_ids: List[String],
    system_generated: Boolean,
    is_active: Boolean,
    is_owner: Boolean
) derives Decoder,
      CanEqual {

  def isAdmin: Boolean = group_ids.contains(HaAccount.AdminGroup)

  def isPerson: Boolean = !system_generated && is_active
}

object HaAccount {
  val AdminGroup: String = "system-admin"
}

case class DeviceTrigger(
    platform: "device",
    `type`: String,
    device_id: Option[DeviceId],
    entity_id: Option[EntityId],
    domain: String,
    subtype: Option[String],
    metadata: Json
) derives Encoder

object DeviceTrigger {
  given Decoder[DeviceTrigger] = DecoderWithWarnMissing.derived
}
