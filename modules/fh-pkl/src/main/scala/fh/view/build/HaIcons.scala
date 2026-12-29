package fh.view.build

import api.homeassistant.HomeAssistantApi
import cats.effect.IO
import cats.syntax.all.*
import io.circe.{Json, JsonObject}

/** The icons Home Assistant's own frontend draws, as `frontend/get_icons`
  * answers them: `components` by domain and device class (`_` for none),
  * `integrations` by integration, domain and `translation_key`. An answer moves
  * only with a version of Home Assistant or an integration, so it may enter the
  * dump.
  */
final case class HaIcons(components: Json, integrations: Json) {

  /** The entry the frontend uses for an entity that has no `icon` of its own
    * (`getEntityIcon`, `data/icons.ts`): its integration's, and its kind's for
    * whatever that one leaves unsaid.
    */
  def of(
      domain: String,
      deviceClass: Option[String],
      platform: Option[String],
      translationKey: Option[String]
  ): Option[HaIcons.Entry] = {
    val ofKind = List(deviceClass, Some("_")).flatten.collectFirstSome(cls =>
      HaIcons
        .entry(components, domain, cls)
        .map((if (cls == "_") domain else s"${domain}__$cls") -> _)
    )
    val ofIntegration = (platform, translationKey).flatMapN((p, k) =>
      HaIcons.entry(integrations, p, domain, k).map(s"${p}__${domain}__$k" -> _)
    )
    (ofIntegration, ofKind) match {
      case (Some((name, own)), Some((kind, rest)))
          if !own.contains("default") =>
        Some(
          HaIcons.Entry(
            s"${name}__$kind",
            Json.fromJsonObject(rest).deepMerge(Json.fromJsonObject(own))
          )
        )
      case _ =>
        ofIntegration
          .orElse(ofKind)
          .map((name, e) => HaIcons.Entry(name, Json.fromJsonObject(e)))
    }
  }
}

object HaIcons {

  val Empty: HaIcons = HaIcons(Json.obj(), Json.obj())

  /** `value` is HA's own: `default`, `state` (state -> icon) and `range` (from
    * this number up -> icon). Entities naming one entry share its `name`.
    */
  final case class Entry(name: String, value: Json)

  def fetch(api: HomeAssistantApi[IO]): IO[HaIcons] =
    (api.getIcons("entity_component"), api.getIcons("entity"))
      .mapN(HaIcons(_, _))

  /** Without what is said of attributes; none where that was all. */
  private def entry(tables: Json, path: String*): Option[JsonObject] =
    path
      .foldLeft(tables.hcursor: io.circe.ACursor)(_.downField(_))
      .as[JsonObject]
      .toOption
      .map(
        _.filter((k, v) =>
          Fields.contains(k) && !v.asObject.exists(_.isEmpty)
        )
      )
      .filter(_.nonEmpty)

  private val Fields = Set("default", "state", "range")
}
