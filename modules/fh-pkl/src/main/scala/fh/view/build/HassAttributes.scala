package fh.view.build

/** The attributes Home Assistant documents, whether or not an entity reports
  * them now: a player that is off has no `media_title`, a lock that is
  * unavailable none of its own. Names only, and never in the dump, whose
  * content hash would then follow what an entity happens to report (ADR 0013).
  *
  * Read off HA 2027.1's sources: `homeassistant/const.py` for [[OfAnyEntity]],
  * and for [[ofDomain]] the `*EntityStateAttribute` and
  * `*EntityCapabilityAttribute` in each `components/<domain>/const.py`, less
  * what [[RegistryDump.CapabilityAttributes]] carries. A kind that is not here
  * documents none of its own.
  */
private[build] object HassAttributes {

  /** Whether HA documents `name` for an entity of `domain`. */
  def documents(domain: String, name: String): Boolean =
    OfAnyEntity(name) || RegistryDump.CapabilityAttributes(name) ||
      ofDomain.get(domain).exists(_(name))

  /** The class in `hass/attributes.pkl` holding a domain's, which
    * `HassVocabularySuite` holds to these.
    */
  def className(domain: String): String =
    domain.split('_').map(_.capitalize).mkString

  val OfAnyEntity: Set[String] = Set(
    "assumed_state",
    "attribution",
    "device_class",
    "entity_picture",
    "friendly_name",
    "group_entities",
    "icon",
    "latitude",
    "longitude",
    "restored",
    "supported_features",
    "unit_of_measurement"
  )

  val ofDomain: Map[String, Set[String]] = Map(
    "air_quality" -> Set(
      "air_quality_index",
      "carbon_dioxide",
      "carbon_monoxide",
      "nitrogen_dioxide",
      "nitrogen_monoxide",
      "nitrogen_oxide",
      "ozone",
      "particulate_matter_0_1",
      "particulate_matter_10",
      "particulate_matter_2_5",
      "sulphur_dioxide"
    ),
    "alarm_control_panel" -> Set(
      "changed_by",
      "code_arm_required",
      "code_format"
    ),
    "automation" -> Set("current", "id", "last_triggered"),
    "calendar" -> Set(
      "all_day",
      "description",
      "end_time",
      "location",
      "message",
      "start_time"
    ),
    "camera" -> Set("access_token", "brand", "model_name", "motion_detection"),
    "climate" -> Set(
      "current_humidity",
      "current_temperature",
      "fan_mode",
      "humidity",
      "hvac_action",
      "max_humidity",
      "min_humidity",
      "preset_mode",
      "swing_horizontal_mode",
      "swing_horizontal_modes",
      "swing_mode",
      "target_humidity_step",
      "target_temp_high",
      "target_temp_low",
      "temperature",
      "temperature_unit"
    ),
    "counter" -> Set("editable", "initial", "maximum", "minimum"),
    "cover" -> Set(
      "closed_tilt_positions",
      "current_position",
      "current_tilt_position",
      "is_closed",
      "open_tilt_position",
      "supported_speeds",
      "tilt_end_angle",
      "tilt_start_angle"
    ),
    "device_tracker" -> Set(
      "gps_accuracy",
      "host_name",
      "in_zones",
      "ip",
      "mac",
      "source_type",
      "tracking_type"
    ),
    "event" -> Set("event_type", "event_types", "press_count"),
    "fan" -> Set(
      "direction",
      "oscillating",
      "percentage",
      "percentage_step",
      "preset_mode"
    ),
    "geo_location" -> Set("source"),
    "group" -> Set("auto", "entity_id", "order"),
    "humidifier" -> Set(
      "action",
      "available_modes",
      "current_humidity",
      "humidity",
      "max_humidity",
      "min_humidity",
      "target_humidity_step"
    ),
    "image" -> Set("access_token"),
    "input_boolean" -> Set("editable"),
    "input_button" -> Set("editable"),
    "input_datetime" -> Set(
      "day",
      "editable",
      "has_date",
      "has_time",
      "hour",
      "minute",
      "month",
      "second",
      "timestamp",
      "year"
    ),
    "input_number" -> Set("editable", "initial"),
    "input_select" -> Set("editable"),
    "input_text" -> Set("editable"),
    "light" -> Set(
      "brightness",
      "color_mode",
      "color_temp_kelvin",
      "effect",
      "hs_color",
      "rgb_color",
      "rgbw_color",
      "rgbww_color",
      "xy_color"
    ),
    "lock" -> Set("changed_by", "code_format"),
    "media_player" -> Set(
      "app_id",
      "app_name",
      "entity_picture_local",
      "group_members",
      "is_volume_muted",
      "media_album_artist",
      "media_album_name",
      "media_artist",
      "media_channel",
      "media_content_id",
      "media_content_type",
      "media_duration",
      "media_episode",
      "media_playlist",
      "media_position",
      "media_position_updated_at",
      "media_season",
      "media_series_title",
      "media_title",
      "media_track",
      "repeat",
      "shuffle",
      "sound_mode",
      "source",
      "volume_level"
    ),
    "person" -> Set(
      "device_trackers",
      "editable",
      "gps_accuracy",
      "id",
      "in_zones",
      "source",
      "user_id"
    ),
    "remote" -> Set("activity_list", "current_activity"),
    "scene" -> Set("entity_id", "id"),
    "schedule" -> Set("editable", "next_event"),
    "script" -> Set("current", "last_action", "last_triggered"),
    "sensor" -> Set("last_reset"),
    "siren" -> Set("available_tones"),
    "sun" -> Set(
      "azimuth",
      "elevation",
      "next_dawn",
      "next_dusk",
      "next_midnight",
      "next_noon",
      "next_rising",
      "next_setting",
      "rising"
    ),
    "text" -> Set("pattern"),
    "timer" -> Set(
      "duration",
      "editable",
      "finishes_at",
      "last_transition",
      "remaining",
      "restore"
    ),
    "update" -> Set(
      "auto_update",
      "display_precision",
      "in_progress",
      "installed_version",
      "latest_version",
      "release_summary",
      "release_url",
      "skipped_version",
      "title",
      "update_percentage"
    ),
    "vacuum" -> Set("fan_speed"),
    "valve" -> Set("current_position", "is_closed"),
    "water_heater" -> Set(
      "away_mode",
      "current_temperature",
      "operation_list",
      "operation_mode",
      "target_temp_high",
      "target_temp_low",
      "temperature",
      "temperature_unit"
    ),
    "weather" -> Set(
      "apparent_temperature",
      "cloud_coverage",
      "dew_point",
      "humidity",
      "ozone",
      "precipitation_unit",
      "pressure",
      "pressure_unit",
      "temperature",
      "temperature_unit",
      "uv_index",
      "visibility",
      "visibility_unit",
      "wind_bearing",
      "wind_gust_speed",
      "wind_speed",
      "wind_speed_unit"
    ),
    "zone" -> Set("device_trackers", "editable", "passive", "persons", "radius")
  )
}
