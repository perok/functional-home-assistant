package fh.view.runtime

import fh.view.telemetry.Logging
import fh.view.history.HistoryProvider
import cats.data.NonEmptyList
import cats.effect.unsafe.implicits.global
import fh.view.runtime.decide.{SourceLog, Viewing}
import fh.view.runtime.homeassistant.StoreState
import fh.view.runtime.render.{Patches, Renderer, Sink}
import fh.view.build.{AddonBootstrap, Minifier, PklDump, Site, SourceEval}
import fh.view.fetch.FetchSnapshot
import fh.view.model.{Dashboard, PagePath}
import fh.view.testkit.PklWorkspace
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

/** A page of a whole site over [[HouseShape]], built through Pkl as a boot
  * builds it, under the Pi's heap and collector (`home-addon/run.sh`). Every
  * other page bench is synthetic and one island alone; this is the one whose
  * B/op carries to the Pi. Its time carries in direction only.
  *
  * `site`: `starter` is the seeded one, whose page is the root and `home`;
  * `nested` puts the same `home` a level further in, under a bar of links, so
  * the two apart are what an island costs.
  *
  * `pageWalk` is a page load's body (the shipped writer chain, as
  * `RenderBench.pageWalkStream`); `repaint` is what a stream's opening sends
  * when it cannot resume; `reload` is a site read again with nothing changed,
  * after Pkl; `pageWalkCold` is the first walk in a fresh JVM, and its B/op
  * counts the setup's Pkl evaluation (the gc profiler charges a trial's setup
  * to its first iteration), so read its time only. The minifier is off, so the
  * head's CSS is the unminified text.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(
  value = 3,
  jvmArgsAppend = Array("-XX:+UseSerialGC", "-Xms64M", "-Xmx512M")
)
class HouseBench {

  @Param(Array("starter", "nested"))
  var site: String = ""

  private var json: io.circe.Json = null
  private var served: Map[String, Dashboard.Validated] = null
  private var parts: NonEmptyList[Patches.Painting] = null

  @Setup(Level.Trial)
  def setup(): Unit = {
    val ws = os.temp.dir()
    val _ =
      PklWorkspace.bootstrap(ws, PklDump.render(HouseShape.transformedDump))
    os.write.over(ws / Site.EntryFile, AddonBootstrap.starterSite)
    if (site == "nested") {
      os.write(ws / "starter.pkl", AddonBootstrap.starterSite)
      os.write.over(ws / Site.EntryFile, HouseBench.Nested)
    }
    json = SourceEval.eval(ws, Site.EntryFile).fold(e => sys.error(e), _.value)
    val decoded = Site
      .decode(
        json,
        providers = List(HistoryProvider),
        log = Logging.console.getLoggerFromName("bench"),
        minifier = Minifier.none
      )
      .unsafeRunSync()
    served = decoded.islands
      .map((name, d) => name -> d.fold(e => sys.error(e), identity))
      .toMap
    // Nothing renders here, or `pageWalkCold` would not be cold.
    parts = decoded.paths
      .at(PagePath(Nil))
      .getOrElse(sys.error("no page at /"))
      .islands
      .map(name => painting(Renderer(served(name))))
    assert(parts.size == (if (site == "nested") 3 else 2), parts.size)
  }

  private def painting(renderer: Renderer): Patches.Painting = {
    // A fresh session, as a page load opens one: the sliders read `control`.
    val env = renderer.vars.env(renderer.initialValuesFor(HouseShape.states))
    Patches.Painting(
      renderer,
      renderer
        .shared(StoreState(HouseShape.states, 0L, SourceLog.empty))
        .viewing(env),
      Viewing(FetchSnapshot.of(Map.empty, env))
    )
  }

  private def walk(): (Long, Int) = {
    val sink = new RenderBench.CountingOutputStream
    val w = new java.io.BufferedWriter(
      new java.io.OutputStreamWriter(sink, UTF_8),
      Sink.ChunkBytes
    )
    var painted = 0
    def paint(left: List[Patches.Painting])(out: Sink): Unit = left match
      case Nil     => ()
      case p :: in =>
        painted += p.renderer
          .renderBodyInto(out, p.shared, p.viewing, paint(in))
          .painted
    val out = Sink.streaming(w)
    paint(parts.toList)(out)
    w.flush()
    (sink.count, painted)
  }

  private def repaintFrames() = Patches.repaint(parts, hole = None).frames

  @Benchmark
  def pageWalk(bh: Blackhole): Unit = bh.consume(walk())

  @Benchmark
  def repaint(bh: Blackhole): Unit = {
    bh.consume(repaintFrames().foldLeft(0)(_ + _.bytes.size))
  }

  @Benchmark
  def reload(bh: Blackhole): Unit =
    bh.consume(
      Site
        .decode(
          json,
          providers = List(HistoryProvider),
          live = served,
          log = Logging.console.getLoggerFromName("bench"),
          minifier = Minifier.none
        )
        .unsafeRunSync()
    )

  /** `Dashboard.compiledIn` and the renderer's construction, the source index
    * included: what a boot, a reload or a dump refresh pays per dashboard after
    * Pkl. The dashboard was validated once in setup, so its slots' typing is
    * cached, as a reload's is not; read it for the change between two trees.
    */
  @Benchmark
  @BenchmarkMode(Array(Mode.SingleShotTime))
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  @Warmup(iterations = 0)
  @Measurement(iterations = 5)
  @Fork(
    value = 5,
    jvmArgsAppend = Array("-XX:+UseSerialGC", "-Xms64M", "-Xmx512M")
  )
  def build(bh: Blackhole): Unit = bh.consume(
    TestRenderer(served("home").dashboard)
  )

  @Benchmark
  @BenchmarkMode(Array(Mode.SingleShotTime))
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  @Warmup(iterations = 0)
  @Measurement(iterations = 1)
  @Fork(
    value = 10,
    jvmArgsAppend = Array("-XX:+UseSerialGC", "-Xms64M", "-Xmx512M")
  )
  def pageWalkCold(bh: Blackhole): Unit = bh.consume(walk())
}

object HouseBench {
  private val Nested: String =
    """amends "@fh-dashboard/site.pkl"
      |import "components.pkl" as c
      |import "starter.pkl" as starter
      |
      |card = (c.frame) {
      |  nav = (c.row) {
      |    children { c.button("Floor", c.view.navigate("floor")).icon("mdi:home") }
      |  }
      |  main = (c.islands) {
      |    islands {
      |      ["floor"] {
      |        card = (c.column) {
      |          children {
      |            c.title("Floor")
      |            (c.islands) {
      |              default = "home"
      |              islands { ["home"] = starter.card.main.islands["home"] }
      |            }
      |          }
      |        }
      |      }
      |    }
      |  }
      |}
      |""".stripMargin
}
