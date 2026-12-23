package ha.runtime.definitions

import io.circe.{Codec, Decoder, Encoder}

opaque type EntityId = String

object EntityId {
  inline def of(in: String): EntityId = in
  inline def toString(in: EntityId): String = in
  given Codec[EntityId] = Codec.from(Decoder[String], Encoder[String])
}
