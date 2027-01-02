package fh.view.runtime

import fh.view.runtime.homeassistant.{Ingest, StateStore}

import cats.effect.unsafe.implicits.global
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** The store taking in a frame, once however many dashboards and browsers there
  * are.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*StoreBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class StoreBench {
  import Tiles.*

  private val st = states(Leaves)
  private val store = StateStore.inMemory(st).unsafeRunSync()
  private val pubIngests = Vector.tabulate(2) { i =>
    val f = publishFrame(st, i)
    f.changes.map(c => Ingest.Replace(f.states(c.entityId)): Ingest)
  }
  private val dedupBatch: List[Ingest] =
    tickEntities.toList.map(id => Ingest.Replace(st(id)))
  private var pubRot = 0

  /** [[TickEntities]] entities that moved. */
  @Benchmark
  def storeIngest(bh: Blackhole): Unit = {
    pubRot += 1
    // Stamped per op: one that is not newer is refused. The copies are counted.
    val at = BaseInstant.plusSeconds(pubRot.toLong)
    bh.consume(
      store
        .update(pubIngests(pubRot % 2).map {
          case Ingest.Replace(s) =>
            Ingest.Replace(s.copy(lastUpdated = Some(at)))
          case other => other
        })
        .unsafeRunSync()
    )
  }

  /** The same that did not, as a new subscription sends them: with the
    * timestamps the store has, so each is refused before its content is
    * compared.
    */
  @Benchmark
  def storeIngestDedup(bh: Blackhole): Unit =
    bh.consume(store.update(dedupBatch).unsafeRunSync())

  /** Nothing at all: the runtime entered once an op, to take off the other two.
    */
  @Benchmark
  def storeIngestEmpty(bh: Blackhole): Unit =
    bh.consume(store.update(Nil).unsafeRunSync())
}
