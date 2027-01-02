package fh.view.runtime

import fh.view.runtime.decide.{Shared, Viewing}
import fh.view.runtime.render.Sink
import fh.view.fetch.FetchSnapshot
import fh.view.runtime.RendererTestOps.*

import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

/** A page's document, rendered: what each open costs.
  *
  * `-prof gc` always: the server is meant for a Raspberry Pi 4, where the bytes
  * allocated decide more than microseconds do. Across runs a row moves 20 % in
  * time and about 3 % in bytes, so what is compared is measured back to back.
  * [[pageWalkStream]] is what a server does; the others hold the whole page.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*PageBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class PageBench {
  import Tiles.*

  private val st = states(Leaves)
  private val stShared = Shared.of(st)
  private val plain = dash(tree(Leaves, 4, signals = false))
  private val signalled = dash(tree(Leaves, 4))
  private val valued = dash(tree(Leaves, 4, valued = true))
  private val set = dash(setTree(Leaves))

  /** [[Leaves]] cards with no signal slot. */
  @Benchmark
  def page(bh: Blackhole): Unit = bh.consume(plain.renderPageTraced(st))

  /** The same with the signal slots the shipped cards have: the gap is what
    * they cost a first paint (ADR 0017).
    */
  @Benchmark
  def pageSignals(bh: Blackhole): Unit =
    bh.consume(signalled.renderPageTraced(st))

  /** [[pageSignals]] with each fill colour's CEL reading two named values: the
    * one page that prices `Evaluator.activation`.
    */
  @Benchmark
  def pageValued(bh: Blackhole): Unit = bh.consume(valued.renderPageTraced(st))

  /** The same cards as members of a candidate set, which render on a path of
    * their own.
    */
  @Benchmark
  def pageSet(bh: Blackhole): Unit = bh.consume(set.renderPageTraced(st))

  /** The walk into the writer `Pages` uses, without the stream around it: the
    * pipe is the same whatever produces the body, and its error is wider than
    * what is read here.
    */
  @Benchmark
  def pageWalkStream(bh: Blackhole): Unit = {
    val sink = new CountingOutputStream
    val w = new java.io.BufferedWriter(
      new java.io.OutputStreamWriter(sink, UTF_8),
      Sink.ChunkBytes
    )
    val painted = signalled.renderPageInto(
      Sink.streaming(w),
      stShared,
      Viewing(FetchSnapshot.empty)
    )
    w.flush()
    bh.consume(painted)
    bh.consume(sink.count)
  }
}
