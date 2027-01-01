package fh.view.runtime

import fh.view.runtime.decide.{Shared, Viewing}
import fh.view.runtime.render.{Patch, Send}
import fh.view.fetch.FetchSnapshot
import fh.view.runtime.RendererTestOps.*

import fh.view.model.SignalId
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** Frames turned into bytes, once per client.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*WireBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class WireBench {
  import Tiles.*

  private val stShared = Shared.of(states(Leaves))
  private val painted = {
    val signalled = dash(tree(Leaves, 4))
    signalled
      .ownNodes(signalled.renderPageTraced(states(Leaves)).html, stShared)
      .flatMap(
        signalled
          .renderIndependently(_, stShared, Viewing(FetchSnapshot.empty))
      )
      .toList
  }
  private var wireRot = 0

  /** Three cards and a signals frame to each of [[WireClients]] clients, every
    * one owed different cards.
    */
  @Benchmark
  def wire(bh: Blackhole): Unit = {
    var c = 0
    while (c < WireClients) {
      val rot = wireRot + c
      val h1 = painted(rot % painted.size)
      val h2 = painted((rot + 7) % painted.size)
      val h3 = painted((rot + 13) % painted.size)
      val eid = s"light.tile_${rot % Leaves}"
      val sent = Send(
        Map(
          SignalId.derived(s"_e.$eid.state") -> Json.fromString("on"),
          SignalId.derived(s"_e.$eid.style.background") ->
            Json.fromString("#ffb46b")
        ),
        List(Patch.Morph(h1), Patch.Morph(h2), Patch.Morph(h3))
      )
      sent.frames.foreach(e => bh.consume(e.bytes))
      c += 1
    }
    wireRot += 1
  }

  /** The commonest tick: one entity's signals, the same to each of
    * [[WireClients]] clients, encoded for each.
    */
  @Benchmark
  def wireCommon(bh: Blackhole): Unit = {
    val eid = entityId(wireRot % Leaves)
    var c = 0
    while (c < WireClients) {
      commonTick(eid).frames.foreach(e => bh.consume(e.bytes))
      c += 1
    }
    wireRot += 1
  }

  /** One client's patches for the common tick — built fresh per call, because
    * `Patches.resume` builds them fresh per session and the point of the pair
    * above is which half of that survives sharing.
    */
  private def commonTick(eid: String): Send =
    Send(
      Map(
        SignalId.derived(s"_e.$eid.state") -> Json.fromString("on"),
        SignalId.derived(s"_e.$eid.style.background") ->
          Json.fromString("#ffb46b")
      ),
      receipt =
        Map(SignalId.derived("_v.store") -> Json.fromLong(wireRot.toLong))
    )
}
