package ha.runtime.definitions

import io.circe.{Codec, Decoder, Encoder}

opaque type ManifestDomain = String
object ManifestDomain {
  inline def of(in: String): ManifestDomain = in
  given Codec[ManifestDomain] = Codec.from(Decoder[String], Encoder[String])
}
