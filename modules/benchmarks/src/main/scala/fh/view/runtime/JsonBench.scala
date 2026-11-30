package fh.view.runtime

import api.homeassistant.ws.domain.EntitiesEvent
import api.homeassistant.ws.protocol.server.{
  Event,
  WSCommandPhaseServer,
  WSCommandPhaseServerPayload
}
import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fh.view.model.SignalId
import io.circe.{Decoder, Json}
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

/** Plan 14: circe against jsoniter-scala on the two paths that pay per store
  * frame. Spike, in this module only.
  *
  * Decode: a `subscribe_entities` delta frame (what the dashboard runs on) and
  * a `state_changed` event, from the frame's text as `receiveStreamDecode` gets
  * it to the typed value (`parse` to a `Json`, the payload, `parsedPayload`,
  * `event.as[..]`), against bytes to the same value types with jsoniter-scala's
  * macro codecs. The attribute leaves stay circe's `Json` on both sides.
  *
  * Encode: one signals frame of ten entries through `Datastar.patchSignals`,
  * against a derived codec of the fixed shape (the upper bound) and a writer
  * over the same sorted dotted paths.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
class JsonBench {
  import JsonBench.*

  @Benchmark
  def decodeEntitiesCirce(bh: Blackhole): Unit =
    bh.consume(circeEntities(EntitiesText))

  @Benchmark
  def decodeEntitiesJsoniter(bh: Blackhole): Unit =
    bh.consume(readFromString(EntitiesText)(using EntitiesCodec))

  @Benchmark
  def decodeStateChangedCirce(bh: Blackhole): Unit =
    bh.consume(circeStateChanged(StateChangedText))

  @Benchmark
  def decodeStateChangedJsoniter(bh: Blackhole): Unit =
    bh.consume(readFromString(StateChangedText)(using StateChangedCodec))

  @Benchmark
  def signalsCirce(bh: Blackhole): Unit =
    bh.consume(Datastar.patchSignals(Values))

  @Benchmark
  def signalsJsoniterFixed(bh: Blackhole): Unit =
    bh.consume(frameOf(writeFixed))

  @Benchmark
  def signalsJsoniterPaths(bh: Blackhole): Unit =
    bh.consume(frameOf(writePaths))

  @Setup(Level.Trial)
  def checked(): Unit = {
    // A bench of two things that differ is no bench.
    val a = circeEntities(EntitiesText)
    val b = readFromString(EntitiesText)(using EntitiesCodec)
    if (a.map(_.toString) != b.map(f => f.event.toString))
      sys.error(s"entities differ:\n$a\n$b")
    val c = circeStateChanged(StateChangedText)
    val d = readFromString(StateChangedText)(using StateChangedCodec)
    if (c.map(_.toString) != d.map(_.event.toString))
      sys.error(s"state_changed differ:\n$c\n$d")
    val expected = Datastar.patchSignals(Values).render
    List(frameOf(writeFixed), frameOf(writePaths)).foreach { f =>
      if (f.render != expected)
        sys.error(s"signals differ:\n${f.render}\n$expected")
    }
  }
}

object JsonBench {

  // --- the frames, as HA sends them ---

  val EntitiesText: String =
    """[{"id":5,"type":"event","event":{"c":{"light.kitchen":{"+":{"s":"on","a":{"brightness":200,"color_mode":"brightness","rgb_color":[255,180,107],"friendly_name":"Kitchen"},"lc":1764543000.123,"lu":1764543001.5,"c":"01JD5Z7Q8K0W3M9X2A4B6C8D0E"}},"sensor.hall_temperature":{"+":{"s":"21.4","lu":1764543001.7,"c":{"id":"01JD5Z7Q8K0W3M9X2A4B6C8D0F","parent_id":null,"user_id":null}}}}}}]"""

  val StateChangedText: String = {
    def state(on: Boolean, brightness: Int, at: String) =
      s"""{"entity_id":"light.kitchen","state":"${
          if (on) "on" else "off"
        }","attributes":{"min_color_temp_kelvin":2000,"max_color_temp_kelvin":6535,"min_mireds":153,"max_mireds":500,"supported_color_modes":["brightness","color_temp"],"color_mode":"brightness","brightness":$brightness,"friendly_name":"Kitchen","supported_features":44,"off_with_transition":false},"last_changed":"$at","last_reported":"$at","last_updated":"$at","context":{"id":"01JD5Z7Q8K0W3M9X2A4B6C8D0E","parent_id":null,"user_id":"a1b2c3d4e5f60718293a4b5c6d7e8f90"}}"""
    s"""[{"id":2,"type":"event","event":{"event_type":"state_changed","data":{"entity_id":"light.kitchen","old_state":${state(
        false,
        0,
        "2026-11-30T11:59:00.000000+00:00"
      )},"new_state":${state(
        true,
        200,
        "2026-11-30T12:00:01.500000+00:00"
      )}},"origin":"LOCAL","time_fired":"2026-11-30T12:00:01.500000+00:00","context":{"id":"01JD5Z7Q8K0W3M9X2A4B6C8D0E","parent_id":null,"user_id":"a1b2c3d4e5f60718293a4b5c6d7e8f90"}}}]"""
  }

  // --- circe, as the code reads a frame today (`receiveStreamDecode`) ---

  private val batch: Decoder[List[WSCommandPhaseServerPayload]] =
    Decoder.instance(c =>
      if (c.value.isArray)
        Decoder.decodeList[WSCommandPhaseServerPayload].apply(c)
      else c.as[WSCommandPhaseServerPayload].map(List(_))
    )

  private def circe[A: Decoder](text: String): List[A] =
    io.circe.parser
      .decode[List[WSCommandPhaseServerPayload]](text)(using batch)
      .fold(e => throw e, identity)
      .map(p =>
        p.parsedPayload.fold(e => throw e, identity) match {
          case WSCommandPhaseServer.event(event) =>
            event.as[A].fold(e => throw e, identity)
          case other => sys.error(s"expected an event, got $other")
        }
      )

  def circeEntities(text: String): List[EntitiesEvent] = circe(text)
  def circeStateChanged(text: String): List[Event] = circe(text)

  // --- jsoniter-scala: the same value types, from the text ---

  /** `Json` leaves built from tokens, so the value types match circe's. */
  given JsonValueCodec[Json] = new JsonValueCodec[Json] {
    def nullValue: Json = Json.Null

    def decodeValue(in: JsonReader, default: Json): Json = {
      val b = in.nextToken()
      if (b == '"') {
        in.rollbackToken()
        Json.fromString(in.readString(null))
      } else if (b == 't' || b == 'f') {
        in.rollbackToken()
        Json.fromBoolean(in.readBoolean())
      } else if (b == 'n') {
        in.readNullOrError(Json.Null, "expected null")
      } else if (b == '[') {
        val items = Vector.newBuilder[Json]
        if (!in.isNextToken(']')) {
          in.rollbackToken()
          while ({
            items += decodeValue(in, default)
            in.isNextToken(',')
          }) ()
          if (!in.isCurrentToken(']')) in.arrayEndOrCommaError()
        }
        Json.fromValues(items.result())
      } else if (b == '{') {
        val fields = Vector.newBuilder[(String, Json)]
        if (!in.isNextToken('}')) {
          in.rollbackToken()
          while ({
            val k = in.readKeyAsString()
            fields += (k -> decodeValue(in, default))
            in.isNextToken(',')
          }) ()
          if (!in.isCurrentToken('}')) in.objectEndOrCommaError()
        }
        Json.fromFields(fields.result())
      } else {
        in.rollbackToken()
        Json.fromBigDecimal(in.readBigDecimal(null))
      }
    }

    def encodeValue(x: Json, out: JsonWriter): Unit =
      sys.error("decode only")
  }

  final case class EntitiesFrame(id: Int, `type`: String, event: EntitiesEvent)
  final case class StateChangedFrame(id: Int, `type`: String, event: Event)

  // HA's own short keys, mapped here: the ha-api types carry no annotations.
  // `mapMaxInsertNumber`: the first frame holds every entity, past the 1024
  // default.
  private val EntitiesCodec: JsonValueCodec[List[EntitiesFrame]] =
    JsonCodecMaker.make(
      CodecMakerConfig
        .withFieldNameMapper({
          case "added"       => "a"
          case "changed"     => "c"
          case "removed"     => "r"
          case "state"       => "s"
          case "attributes"  => "a"
          case "lastChanged" => "lc"
          case "lastUpdated" => "lu"
          case "plus"        => "+"
          case "minus"       => "-"
        })
        .withMapMaxInsertNumber(1000000)
    )

  private val StateChangedCodec: JsonValueCodec[List[StateChangedFrame]] =
    JsonCodecMaker.make(CodecMakerConfig)

  // --- the signals frame ---

  val Values: Map[SignalId, Json] = Map(
    "_cursor.storeVersion" -> Json.fromLong(184223L),
    "_cursor.batch" -> Json.fromLong(9871L),
    "_e.light.kitchen.state" -> Json.fromString("on"),
    "_e.light.kitchen.brightness" -> Json.fromString("78%"),
    "_e.light.hall.state" -> Json.fromString("off"),
    "_e.light.hall.brightness" -> Json.fromString("0%"),
    "_e.sensor.temp.state" -> Json.fromString("21.4"),
    "_e.sensor.hum.state" -> Json.fromString("40"),
    "_e.climate.living.state" -> Json.fromString("heat"),
    "_e.climate.living.target" -> Json.fromDoubleOrNull(22.5)
  ).map((k, v) => SignalId.derived(k) -> v)

  // Alphabetical, as the nested writer sorts, so the bytes are the same.
  final case class Cursor(batch: Long, storeVersion: Long)
  final case class LightFields(brightness: String, state: String)
  final case class Lights(hall: LightFields, kitchen: LightFields)
  final case class Sensor(state: String)
  final case class Sensors(hum: Sensor, temp: Sensor)
  final case class ClimateFields(state: String, target: Double)
  final case class Climates(living: ClimateFields)
  final case class E(climate: Climates, light: Lights, sensor: Sensors)
  final case class Fixed(_cursor: Cursor, _e: E)

  private val fixed = Fixed(
    Cursor(9871L, 184223L),
    E(
      Climates(ClimateFields("heat", 22.5)),
      Lights(LightFields("0%", "off"), LightFields("78%", "on")),
      Sensors(Sensor("40"), Sensor("21.4"))
    )
  )

  private val FixedCodec: JsonValueCodec[Fixed] =
    JsonCodecMaker.make(CodecMakerConfig)

  private val Head = "data: signals ".getBytes(UTF_8)
  private val Tail = "\nevent: datastar-patch-signals\n\n".getBytes(UTF_8)

  /** The signals line, `write`'s object and the event line, in one array. */
  private def frameOf(write: (Array[Byte], Int) => Int): SseFrame = {
    val buf = new Array[Byte](1024)
    System.arraycopy(Head, 0, buf, 0, Head.length)
    val end = write(buf, Head.length)
    System.arraycopy(Tail, 0, buf, end, Tail.length)
    SseFrame(fs2.Chunk.array(java.util.Arrays.copyOf(buf, end + Tail.length)))
  }

  private def writeFixed(buf: Array[Byte], from: Int): Int =
    writeToSubArray(fixed, buf, from, buf.length - Tail.length)(using
      FixedCodec
    )

  private given JsonValueCodec[Array[(Array[String], Json)]] =
    new JsonValueCodec[Array[(Array[String], Json)]] {
      def nullValue: Array[(Array[String], Json)] = null
      def decodeValue(
          in: JsonReader,
          default: Array[(Array[String], Json)]
      ): Array[(Array[String], Json)] = sys.error("encode only")
      def encodeValue(
          x: Array[(Array[String], Json)],
          out: JsonWriter
      ): Unit = nest(out, x, 0, x.length, 0)
    }

  private def nest(
      out: JsonWriter,
      paths: Array[(Array[String], Json)],
      from: Int,
      until: Int,
      depth: Int
  ): Unit = {
    out.writeObjectStart()
    var i = from
    while (i < until) {
      val segment = paths(i)._1(depth)
      var j = i + 1
      while (j < until && paths(j)._1(depth) == segment) j += 1
      out.writeKey(segment)
      if (paths(i)._1.length == depth + 1) leaf(out, paths(i)._2)
      else nest(out, paths, i, j, depth + 1)
      i = j
    }
    out.writeObjectEnd()
  }

  private def leaf(out: JsonWriter, json: Json): Unit =
    json.fold(
      out.writeNull(),
      out.writeVal(_),
      n => n.toLong.fold(out.writeVal(n.toDouble))(out.writeVal(_)),
      out.writeVal(_),
      _ => sys.error("no arrays in a signals leaf"),
      _ => sys.error("no objects in a signals leaf")
    )

  private val byPath: java.util.Comparator[(Array[String], Json)] =
    (x, y) => {
      val (a, b) = (x._1, y._1)
      var i = 0
      var c = 0
      while (c == 0 && i < a.length && i < b.length) {
        c = a(i).compareTo(b(i))
        i += 1
      }
      if (c != 0) c else Integer.compare(a.length, b.length)
    }

  private def writePaths(buf: Array[Byte], from: Int): Int = {
    val paths = new Array[(Array[String], Json)](Values.size)
    var i = 0
    Values.foreach { (k, v) =>
      paths(i) = (k.segments, v)
      i += 1
    }
    java.util.Arrays.sort(paths, byPath)
    writeToSubArray(paths, buf, from, buf.length - Tail.length)
  }
}
