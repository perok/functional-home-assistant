package fh.view.runtime

import fh.view.runtime.decide.{Cel, Evaluator}
import fh.view.runtime.homeassistant.EntityState
import fh.view.testkit.Conds

import fh.view.model.{SortTerm, Op, Lit, Part, Step, Value, ValueExpr}
import io.circe.Json
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.util.concurrent.TimeUnit

/** Values worked out: reads and steps, CEL, and conditions, once per entity of
  * [[Tiles.Leaves]].
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 2 -prof gc .*ValueBench.*'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class ValueBench {
  import Tiles.*

  private val st = states(Leaves)

  // What the shipped cards read, weighted as they do.
  private val simpleProbes = List(
    Probe(Part.State, Step.Match(Map("on" -> Lit.Text("lit")), text(""))),
    Probe(Part.State),
    Probe(Part.Attr("brightness")),
    Probe(Part.State, Step.WithUnit(Value.Entity(None, unit))),
    Probe(Part.Attr("brightness"), Step.Percent(real(1.0), real(255.0)))
  )
  // The two of theirs that are CEL.
  private val engineShapes =
    List(CelShapes.TransformFillColor, CelShapes.TransformAttrLines).map(cparse)
  private val celProbes = CelShapes.LiveTransforms.map(cparse)

  private def cparse(src: String): Cel.Program =
    Cel.parse(src).fold(e => sys.error(s"$src: $e"), identity)

  private val isOnRun = Conds.run(
    Conds.cmp("state", Op.Eq, Json.fromString("on"), Some(entityId(0)))
  )

  /** The shipped mix: reads and steps without the engine, and the two that need
    * it.
    */
  @Benchmark
  def simple(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      simpleProbes.foreach(s => bh.consume(runProbe(s, e)))
      engineShapes.foreach(t => bh.consume(Cel.run(t, e)))
      i += 1
    }
  }

  /** The same shapes, all on the engine. */
  @Benchmark
  def cel(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      celProbes.foreach(p => bh.consume(Cel.run(p, e)))
      i += 1
    }
  }

  /** A bool slot's condition. */
  @Benchmark
  def condition(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      bh.consume(
        Evaluator.holds(isOnRun(st(entityId(i)), st, Evaluator.unanswered))
      )
      i += 1
    }
  }

  // Stops at the first light that is on.
  private lazy val anyOn = Conds.count(
    candidates = List.tabulate(Leaves)(entityId),
    when = List
      .tabulate(Leaves)(entityId)
      .map(id =>
        id -> Conds.cmp("state", Op.Eq, Json.fromString("on"), Some(id))
      )
      .toMap,
    op = Op.Gt,
    value = Json.fromInt(0)
  )

  private lazy val anyOnRun = Conds.run(anyOn)

  /** `q.from(lights).where(on).any()` over every leaf. */
  @Benchmark
  def countAny(bh: Blackhole): Unit =
    bh.consume(Evaluator.holds(anyOnRun(null, st, Evaluator.unanswered)))

  private lazy val leafStates = Array.tabulate(Leaves)(i => st(entityId(i)))

  private lazy val litNotDim = Conds.and(
    List(
      Conds.cmp("state", Op.Eq, Json.fromString("on")),
      Conds.not(
        Conds.or(
          List(
            Conds.cmp("attr:brightness", Op.Lt, Json.fromInt(50)),
            Conds.cmp("state", Op.Eq, Json.fromString("off"), Some(entityId(0)))
          )
        )
      )
    )
  )

  private lazy val litNotDimRun =
    Conds.run(litNotDim)

  /** An and over an or and a not: every kind of step a tree nests. */
  @Benchmark
  def conditionTree(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      bh.consume(
        Evaluator.holds(litNotDimRun(leafStates(i), st, Evaluator.unanswered))
      )
      i += 1
    }
  }

  private lazy val brightRun =
    Conds.run(Conds.cmp("attr:brightness", Op.Gt, Json.fromInt(100)))

  /** A guard over an attribute, on a state as a frame hands it over: a copy, so
    * nothing a read caches on it is there yet.
    */
  @Benchmark
  def conditionAttr(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      bh.consume(
        Evaluator.holds(
          brightRun(leafStates(i).copy(), st, Evaluator.unanswered)
        )
      )
      i += 1
    }
  }

  // Each pill lit while its own light leads, as `first().eq(e)` writes it.
  private lazy val leaders = Array.tabulate(Pills)(i =>
    Conds.run(
      Conds.first(
        candidates = List.tabulate(Pills)(entityId),
        orderBy =
          List(SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc)),
        entity = entityId(i)
      )
    )
  )

  /** A row of [[Pills]] pills over one candidate list, a leader per pill. */
  @Benchmark
  def leaderRow(bh: Blackhole): Unit = {
    var i = 0
    while (i < Pills) {
      bh.consume(Evaluator.holds(leaders(i)(null, st, Evaluator.unanswered)))
      i += 1
    }
  }
}
