package api.homeassistant.ws.domain

import io.circe.Decoder
import io.circe.derivation.{Configuration, ConfiguredDecoder}

import scala.deriving.Mirror

object DecoderWithWarnMissing {
  // `withDefaults`: plain `Decoder.derived` ignores a field's default, so a
  // `List` HA stops sending (child devices, 2026.12) failed the whole decode.
  private given Configuration = Configuration.default.withDefaults

  inline final def derived[A <: Product](using
      inline A: Mirror.Of[A]
  ): Decoder[A] = ignoring[A]()

  /** `known`: keys HA sends that nothing here reads, so not worth a line per
    * entry at every start.
    */
  inline final def ignoring[A <: Product](known: String*)(using
      inline A: Mirror.Of[A]
  ): Decoder[A] = {
    val decoder = ConfiguredDecoder.derived[A](using summon, A)

    // `Decoder.instance`, not `Decoder(...)`: the latter is circe's SUMMONER
    // (`apply[A](implicit d: Decoder[A])`), so passing the function positionally
    // supplies an implicit parameter explicitly and SAM-converts it.
    Decoder.instance { cursor =>
      decoder(cursor).map { entity =>
        val simpleName = entity.getClass.getSimpleName
        val allMissing =
          cursor.keys.toSet.flatten -- entity.productElementNames -- known
        if allMissing.nonEmpty then println(s"$simpleName missing: $allMissing")

        entity
      }
    }
  }
}
