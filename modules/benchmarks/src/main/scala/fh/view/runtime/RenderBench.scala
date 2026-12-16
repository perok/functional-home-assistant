package fh.view.runtime

import fh.view.testkit.TestCard
import fh.view.fetch.FetchSnapshot
import fh.view.runtime.RendererTestOps.*
import fh.view.testkit.Conds

import fh.view.model.{
  Ix,
  SlotType,
  SortTerm,
  ValueType,
  CardDef,
  Dashboard,
  LayoutNode,
  NodeId,
  Op,
  SignalBind,
  SignalId,
  Lit,
  Part,
  Step,
  Value,
  ValueExpr,
  Choice,
  Fill,
  Slot,
  TemplateSlot
}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.traverse.*
import io.circe.Json
import fh.view.testkit.{DashboardBuilders, Sets, Slots, TestPage}
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

/** What a page open costs, split into the parts we can act on separately.
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 1 -wi 2 -i 2 .*RenderBench.*'  # quick look
  * sbt 'benchmarks/Jmh/run -f 2 -wi 5 -i 5 .*RenderBench.*'  # with error bars
  * sbt 'benchmarks/Jmh/run -f 2 -wi 5 -i 5 -prof gc .*RenderBench.*'  # + bytes
  * }}}
  *
  * Read the Error column before believing a gap. On a shared machine it runs
  * ±20%, which is wide enough to swallow anything under about 1.5x — the
  * signal-slot result below clears it, the composition one does not.
  *
  * '''Run `-prof gc` as well as the timing.''' The server's target is a
  * Raspberry Pi 4, where allocation rate and peak live bytes decide more than
  * microseconds do — and the two do not rank the same work.
  * `gc.alloc.rate.norm` is bytes per op, and the composition result below is
  * significant in bytes while being inside the noise in time.
  *
  * ==Baseline==
  *
  * `-f 2 -wi 5 -i 5 -prof gc`, one machine, so read the RATIOS not the
  * absolutes. Recorded as the starting point for the streaming/sharing work, so
  * a later change has something honest to be measured against.
  *
  * '''These are the STARTING numbers, not the current ones.''' Two rows have
  * since moved and are marked; the paragraphs below carry what they moved to.
  *
  * {{{
  *                        us/op          B/op     what it is
  * -- the document ------------------------------------------------------
  * pageServe            1,521.0     3,782,170     render + digest + UTF-8
  * pageSignals          1,425.3     3,524,973     …render only, SHIPPED shape
  * page                   697.9     1,317,925     same leaves, no signal slots
  * pageFlat             1,458.6     3,356,670     same leaves, one container
  * pageNarrow           1,512.2     3,774,825     same leaves, ~8 levels
  * pageSet              1,338.5     3,769,906     as candidate-set members
  * pageSetPlain           763.8     1,553,136     …signal-less members
  * pageShared           1,339.5     3,474,212     200 leaves, 40 entities
  * -- a live tick, the REAL path ----------------------------------------
  * resumeSignals          261.7       442,296     MOVED -> 54 us / 81 kB
  * resumeSignalsPure      101.4       138,575     …no byte slot reads it
  * resumeMorphs           231.5       430,638     1 client, bytes moved
  * resumeSignalsFanout    892.3     1,491,181     MOVED with resumeSignals
  * -- pieces ------------------------------------------------------------
  * simple               1,065.5       960,912     transforms, production dispatch
  * cel                  1,596.1     1,058,235     …all six on the engine
  * celComplex             268.7       328,002     the hostile expression
  * mustache               133.8       392,001     200 executions + contexts
  * direct                  11.7        27,200     raw reads, no dispatch
  * wireTick                19.3        46,647     a bare 3-node render
  * wire                    53.5       239,874     structural tick, 10 clients
  * wireCommon              33.3       107,412     the encode, 10 clients
  * wireCommonShared         3.2        10,747     …encoded once, 10 reuse
  * }}}
  *
  * ONE run, so the rows are comparable with each other; across runs the same
  * row moves ±20% and only the ratios carry.
  *
  * What to take from it.
  *
  * '''The document is 128 kB and costs 2.2 MB to serve''' — 17x its own size.
  * Most of that is the WALK — transforms, mustache contexts, slot resolution —
  * which the SINK cannot touch.
  *
  * '''Half of what it used to cost was the signal SEED, and profiling is the
  * only reason anyone knows.''' `-prof gc` says how much; it never says where.
  * async-profiler over [[pageSignals]] put '''49%''' of a page open in
  * `Datastar.nestJs` + `SignalId.segments` — a per-level
  * `groupBy.toList.sortBy.collect` run once per LEVEL per NODE, over a
  * single-element list, for a name four segments deep. Sorting the rows once by
  * path and walking them by index took `pageSignals` from 3,399 kB to 2,044 kB
  * ('''−40%'''); precomputing the whole seed per node ([[Datastar.SignalSeed]])
  * took it to '''1,791 kB''', a further −12.6%, and the time from 1,275 µs to
  * 836 µs. [[page]], which has no signal slots, stayed put — the control that
  * says the change reached only what it meant to.
  *
  * '''Then the scratch buffers went.''' A patch render borrows one buffer per
  * thread ([[Sink.scratched]]) rather than allocating its own `char[1024]`.
  *
  * '''Profile [[pageWalkStream]], not [[pageSignals]].''' `pageSignals` buffers
  * the whole document, which production does not — that alone is ~19% of its
  * allocation profile (`RendererTestOps.renderPageTraced`). It is a fine A/B
  * arm; it is a misleading answer to "where does a page open go".
  *
  * '''Read a page row against its own A/B, not against a number written
  * here.''' `gc.alloc.rate.norm` is deterministic WITHIN a run (±200 B) and
  * drifts about '''2.6%''' BETWEEN runs on this box — [[page]] came back
  * anywhere from 1,295 kB to 1,329 kB across one session with no change to its
  * path. So a claim under ~3% needs the two arms measured back to back, which
  * is what the numbers above are; anything smaller is not a result.
  *
  * The lesson is the method, not the number: issue #237's "where the bytes
  * plausibly go" was read off the code and named `resolveTemplate` and
  * `executeResolved`, neither of which registers today. Profile before
  * choosing.
  *
  * '''The sink is the variable; fs2 is not.''' `renderPageInto` is pure over a
  * `Writer`, and http4s hands a buffered body out as a `Stream[IO, Byte]` just
  * as it does a streamed one — so pricing the sinks through `readOutputStream`
  * charged one of them for machinery both pay, and added an error wider than
  * the gap being read (2870 ± 3248 µs on one such arm). [[pageServe]] against
  * [[pageWalkStream]] is the comparison, and neither runs a stream.
  *
  * `-f 1 -wi 5 -i 5 -prof gc`, one run:
  *
  * {{{
  *                          us/op          B/op
  * pageServe            1,167 ±125     3,547,273   buffered walk + encode
  * pageWalkStream       1,305 ± 44     2,874,617   streamed walk
  * pageWalkStreamUnb.   1,327 ±256     3,603,954   …without the writer buffer
  * pageStreamBuffered   2,318 ±904     3,232,255   SHIPPED, end to end
  * }}}
  *
  * '''Streaming buys 672 kB of churn per page open''' — 19% — for 137 µs, or
  * 12%. Read those two rows and not the fs2 one: ±44 against ±904 is the
  * difference between a gap you can read and one you cannot. Streaming also
  * buys PEAK — the ~500 kB a concurrent open otherwise holds live across four
  * materialisations, which multiplies by open tabs — and nothing here measures
  * that (`SinkStreamingSuite` does).
  *
  * '''The writer buffer's win is churn, and only churn''' — 729 kB, against a
  * time difference inside the error.
  *
  * '''The pipe costs ~1,000 µs and ~358 kB''' (`pageStreamBuffered` minus
  * `pageWalkStream`) and is not a choice — ember pulls every body through it.
  * That row is here to map onto issue #237's whole-page-open numbers, not to
  * compare sinks with.
  *
  * '''An extra client on a signals tick costs 15 us and 36 kB''' —
  * `resumeSignalsFanout` minus `resumeSignals`, over nine, against 54 us and 81
  * kB for the first (2026-11-13, `-f 2 -prof gc`). A version's signal values
  * are worked out once for every session (ADR 0012).
  *
  * '''Sharing the encoded frame is a smaller prize than it looks.'''
  * [[wireCommon]] vs [[wireCommonShared]] is 10x — but that measures the encode
  * in ISOLATION. One encode is 1.5 us and ~5.8 kB, against that marginal
  * client: about '''10% of the time and 16% of the bytes'''. The rest is the
  * decision — the source log read, the visibility narrowing, the byte-slot
  * values compare, the signal diff. Do not quote the 10x as if it were a
  * tick-level number.
  *
  * '''A signals tick is the cheap one, and [[resumeSignalsPure]] is what says
  * so.''' `resumeSignals` is 54 us / 81 kB against `resumeSignalsPure`'s 50 us
  * / 79 kB: the shipped card, whose name reads `friendly_name`, costs what a
  * card with a literal name costs, because its byte-slot values equal what the
  * session holds and nothing renders (ADR 0012). When a name re-admitted the
  * entity to the key, a signals tick cost more than `resumeMorphs`. Keep this
  * pair: it is the only thing that would catch that regression.
  *
  * ==Why it exists==
  *
  * A page open is uncached by construction: [[Renderer]] never consults
  * [[RenderCache]] (that cache is applied per live tick, in [[Patches]]), so
  * opening a dashboard re-walks and re-renders every node. This says where that
  * time goes, because the three places it can go have different fixes:
  *
  *   - '''Transforms''' ([[simple]] / [[cel]]) — one evaluation per live slot:
  *     the fast catalog's dispatch against the engine-only baseline.
  *   - '''Mustache''' ([[mustache]]) — one `Template.execute` per node, context
  *     map included. The fix would be partials: one execution for the page.
  *   - '''Composition''' — a child renders to a `String` and each ancestor
  *     copies it into its own output. Isolated by [[pageNarrow]] vs
  *     [[pageFlat]]: same leaves and same real work, eight levels of copying
  *     against one.
  *
  * [[pageSignals]] against [[page]] prices ADR 0017's signal slots, which turn
  * out to dominate all three.
  *
  * ==Dead ends, recorded so they are not re-tried==
  *
  *   - '''A hand-rolled `nanoTime` loop.''' It ran seven measurements in one
  *     JVM, so each inherited the JIT state of the ones before it, and the
  *     per-bucket numbers moved 2x between runs of the same file. Raising
  *     warmup hid that rather than fixing it. Hence JMH, which forks.
  *   - '''Benchmarks under the module's own `src/test`.''' sbt-jmh's README
  *     documents that layout, but it needs `Jmh / compile := (Jmh /
  *     compile).dependsOn(Test / compile).value`, and sbt 2's task cache
  *     refuses a redefined `compile` — there is no `JsonFormat` for its
  *     `CompileAnalysis`. Hand-wiring the bytecode generator around that got as
  *     far as writing runner sources that `Jmh / compile` then would not pick
  *     up. A separate project on the plugin's DEFAULT layout needs none of it,
  *     and keeps jmh-core out of the add-on jar besides.
  *   - '''A transform memo keyed by `(entity, content stamp, transform)`.'''
  *     Unsound: a store stamp stands for an entity's content only for states
  *     stamped by `StateStore.update`, and nothing in the type says a `states`
  *     map came from there — `DashboardBuilders.st` defaults it to 0, so two
  *     different states share a key and the memo returns a stale value. Three
  *     suites caught it. A per-WALK memo keyed by `(entity, transform)` is
  *     sound (one walk sees one snapshot), but wants a walk-scoped type
  *     threaded through ~28 signatures; [[pageShared]] is here to say what that
  *     would be worth before anyone pays for it.
  *   - '''Benchmarking that memo without a per-walk scope.''' JMH re-renders
  *     the same `states` thousands of times, so a version-keyed memo never
  *     misses after the first iteration and reports the cost of a page whose
  *     every transform is precomputed — a state production never reaches.
  *     `pageSignals` "improved" 3816 -> 2042 us on a fixture with nothing to
  *     share, which is the tell.
  *   - '''A byte-ratio for the composition cost''' — bytes written over bytes
  *     the page holds. It is structurally 1.0 whatever the tree, because the
  *     `own` map it sums holds ONLY leaves (a container "has no rendering of
  *     its own"), so the nodes whose copying was in question are precisely the
  *     ones missing from it. It measured nothing and looked like a result.
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
class RenderBench {
  import RenderBench.*

  private var plain: Renderer = null
  private var signalled: Renderer = null
  private var valued: Renderer = null
  private var narrow: Renderer = null
  private var flat: Renderer = null
  private var set: Renderer = null
  // [[set]] with every member's name gated on one shared entity, and what a
  // client holds after its page: [[resumeEveryMember]].
  private var setShared: Renderer = null
  private var heldSetShared: Map[Ix, Held] = null
  private var stSun: Map[String, EntityState] = null
  // [[resumeEveryMemberStepped]]: the step's newest snapshot and its states.
  private var sunShared: Shared = null
  private var sunStates: Map[String, EntityState] = null
  private var setOrdered: Renderer = null
  private var heldOrdered: Vector[Map[Ix, Held]] = null
  private var setPlain: Renderer = null
  private var setGuarded: Renderer = null
  private var setNamedGuard: Renderer = null
  private var setTiles: Renderer = null
  private var manySets: Renderer = null
  private var shared: Renderer = null
  private var st: Map[String, EntityState] = null
  private var stShared: Shared = null
  private var heldStore: StoreState = null
  private var flipShared: Shared = null
  private var stLights: Map[String, EntityState] = null
  private var celProbes: List[Cel.Program] = null
  private var celComplex: Cel.Program = null
  // The explicit fast tier's probes and the two shipped shapes that stay on
  // the engine (fill colour, attribute comprehension) — the same 4-of-6 mix a
  // shipped page dispatches.
  private var simpleProbes: List[RenderBench.Probe] = null
  // A boolean input's condition, as CEL reading it through a named value.
  private var conditionViaCel: Cel.Program = null
  private lazy val isOn =
    Conds.cmp("state", Op.Eq, Json.fromString("on"), Some(entityId(0)))
  private lazy val isOnValue = Map(
    "on" -> isOn
  )
  // Compiled once, as a renderer's plan or a member graph compiles them.
  private lazy val isOnRun =
    Conds.run(isOn)
  private lazy val isOnInputs =
    Evaluator
      .named(isOnValue, Evaluator.Scope(""))
      .fold(
        m => throw AssertionError(m.message),
        n => Evaluator.activation(n.toList)
      )
  private var engineShapes: List[Cel.Program] = null
  private var entityTemplate: com.github.mustachejava.Mustache = null
  private var painted: List[String] = null
  // The wire bench's inputs: three real node bytes (morph payloads) and the
  // signal ids a value tick patches, plus the tick's node ids for the render
  // half.
  private var wireNodeIds: List[NodeId] = null
  private var wireRot = 0
  // The pull benches' fixture: what one client holds after a page open, and
  // the node each of the tick's entities is shown on.
  private var heldAfterPaint: Map[Ix, Held] = null
  // The same for [[set]]: the members the tick's entities are.
  private var heldAfterSetPaint: Map[Ix, Held] = null
  private var tickMemberIds: Vector[NodeId] = null
  private var tickNodeIds: Vector[NodeId] = null
  private var tickEntities: Vector[String] = null
  // The signal-only variant: same dashboard, name held as a literal, so no
  // slot reads the entity as bytes and the cache key cannot move.
  private var pure: Renderer = null
  private var heldPure: Map[Ix, Held] = null
  // The SLUG's cache, not the op's — see [[pull]].
  private var liveCache: RenderCache = null
  // The FILL fixture: a state group whose branch a flip re-supplies wholesale.
  private var flipped: Renderer = null
  private var flipStates: Map[String, EntityState] = null
  private var flipCache: RenderCache = null
  private var flipRot = 0
  // The PUBLISHER fixture. One store to ingest into, and a rotation counter
  // shared by every bench on this path so no two calls present the same frame.
  private var store: StateStore = null
  private var pubRot = 0
  // Built in setup, not per invocation: an alloc profile said building the
  // frame was 37% of what `publish` reported, i.e. the harness pricing itself.
  // Alternating is a real change on every entity every call.
  private var pubFrames: Vector[Frame] = null
  private var flipFrames: Vector[Frame] = null
  private var idleFrames: Vector[Frame] = null
  // [[publishHouse]]: one entity the page reads among the house's others.
  private var houseFrames: Vector[Frame] = null
  // [[publishUnreadAttr]]: [[houseFrames]]' shape, moving an attribute.
  private var unreadAttrFrames: Vector[Frame] = null
  private var pubIngests: Vector[List[Ingest]] = null
  private var dedupBatch: List[Ingest] = null
  // [[publishSetIfs]]: every member holds an If on its own window.
  private var setIfs: Renderer = null
  private var ifStates: Map[String, EntityState] = null
  private var setIfsFrames: Vector[Frame] = null
  // What the dashboard step holds between frames, per fixture
  // ([[publishPass]]).
  private val heldBy = scala.collection.mutable.Map.empty[Renderer, Shared]
  // The store's log each fixture's frames write, as the store would: a kept
  // decision is reused unless it names a key the decision reads. Only the keys
  // the renderer reads, as the store compares only watched fields: logging the
  // idle frames' twenty unwatched entities was ~9 KB a pass of the store's
  // work, not the step's.
  private val logBy = scala.collection.mutable.Map.empty[Renderer, SourceLog]

  private def logFor(
      renderer: Renderer,
      keys: List[SourceKey],
      version: Long
  ): SourceLog = {
    val log = logBy
      .getOrElse(renderer, SourceLog.empty)
      .written(keys.filter(k => renderer.reads(k :: Nil)), version)
    logBy(renderer) = log
    log
  }
  // [[memberClauseFlip]]: one member, and two ticks of its subject that switch
  // its clause and two that do not.
  private var clauseSet: Renderer = null
  private var clauseMember: NodeId = compiletime.uninitialized
  private var clauseFlips: Vector[Map[String, EntityState]] = null
  private var clauseSteady: Vector[Map[String, EntityState]] = null
  // Their snapshots: the step decides a set, so a render only reads it.
  private var clauseFlipsAt: Vector[Shared] = null
  private var clauseSteadyAt: Vector[Shared] = null
  private var clauseRot = 0
  // [[publishClauseSwitches]] and [[publishClauseSwitch]]: their own renderers,
  // since [[publishPass]] holds each one's previous version.
  private var clauseSetMany: Renderer = null
  private var clauseSetOne: Renderer = null
  private var oneSwitchFrames: Vector[Frame] = null
  // [[viewerPull]]: a tab bar over a node variable, one session per client.
  private var viewers: Renderer = null
  private var viewerStates: Map[String, EntityState] = null
  private var viewerPaint: Map[String, EntityState] = null
  private var viewerShared: Shared = null
  private var viewerCache: RenderCache = null
  private var viewerSessions: Vector[ViewerSession] = null
  private var viewerRot = 0
  // [[popupOpen]], [[popupClose]], [[publishManyPopups]]: the page fixture with
  // a more-info per leaf, none open.
  private var popups: Renderer = null
  private var popupShared: Shared = null
  private var popupCache: RenderCache = null
  private var heldPopupPage: Map[Ix, Held] = null
  private var heldPopupOpen: Map[Ix, Held] = null
  private var popupRot = 0

  @Setup(Level.Trial)
  def setup(): Unit = {
    st = states(Leaves)
    stShared = Shared.of(st)
    heldStore = StoreState(st, 1L, SourceLog.empty)
    stLights = st.view
      .mapValues(e => e.copy(attributes = LightAttributes ++ e.attributes))
      .toMap
    plain = Renderer.create(Dashboard(cards, tree(Leaves, 4, signals = false)))
    signalled =
      Renderer.create(Dashboard(cards, tree(Leaves, 4, signals = true)))
    valued = Renderer.create(Dashboard(cards, tree(Leaves, 4, valued = true)))
    narrow = Renderer.create(Dashboard(cards, tree(Leaves, 2, signals = true)))
    flat =
      Renderer.create(Dashboard(cards, tree(Leaves, Leaves, signals = true)))
    set = Renderer.create(Dashboard(cards, setTree(Leaves)))
    setShared = Renderer.create(
      Dashboard(
        cards,
        setTree(Leaves, nameWhile = Some(availableGuard(Some(SharedEntity))))
      )
    )
    stSun = st.updated(
      SharedEntity,
      EntityState(SharedEntity, "above_horizon", Map.empty)
    )
    heldSetShared = setShared.renderPageTraced(stSun).claims
    sunStates = stSun
    sunShared = setShared.shared(StoreState(stSun, 0L, SourceLog.empty))
    setOrdered =
      Renderer.create(Dashboard(cards, setTree(Leaves, orderBy = LitBrightest)))
    heldOrdered =
      Vector.fill(WireClients)(setOrdered.renderPageTraced(st).claims)
    setPlain =
      Renderer.create(Dashboard(cards, setTree(Leaves, signals = false)))
    setGuarded = Renderer.create(
      Dashboard(cards, setTree(Leaves, guard = Some(availableGuard(None))))
    )
    // Named on a ticked entity, so every frame re-decides the set.
    setNamedGuard = Renderer.create(
      Dashboard(
        cards,
        setTree(Leaves, guard = Some(availableGuard(Some(entityId(0)))))
      )
    )
    setTiles = Renderer.create(Dashboard(cards, tileSetTree(Leaves)))
    manySets = Renderer.create(Dashboard(cards, manySetsTree(Leaves)))
    shared = Renderer.create(
      Dashboard(cards, tree(Leaves, 4, signals = true, distinct = Distinct))
    )
    def cparse(src: String): Cel.Program =
      Cel
        .parse(src)
        .fold(
          e => sys.error(s"cel won't compile: $src [$e]"),
          identity
        )
    celProbes = CelShapes.LiveTransforms.map(cparse)
    celComplex = cparse(CelShapes.TransformComplex)
    // The shapes the library ACTUALLY emits, weighted as it emits them: the
    // state lookup is by far the most-used (icons, taps, inert guards, the
    // toggle), then the raw state, then the secondary line's guarded attr read,
    // then the slider's range pair. An earlier set led with `AttrOrId`, which
    // no component has ever called — so the number this produced was for a
    // shape that does not ship.
    simpleProbes = List(
      Probe(Part.State, Step.Match(Map("on" -> Lit.Text("lit")), text(""))),
      Probe(Part.State),
      Probe(Part.Attr("brightness")),
      Probe(Part.State, Step.WithUnit(Value.Entity(None, unit))),
      Probe(Part.Attr("brightness"), Step.Fill(real(1.0), real(255.0))),
      Probe(Part.Attr("brightness"), Step.Percent(real(1.0), real(255.0)))
    )
    engineShapes =
      List(CelShapes.TransformFillColor, CelShapes.TransformAttrLines).map(
        cparse
      )
    conditionViaCel = Cel
      .parse(Cel.Key("on", List("on" -> ValueType.Bool), None))
      .fold(e => sys.error(s"cel won't compile: on [$e]"), identity)
    entityTemplate = Templates.compile("entity", cards("entity").template)
    // Leaf bytes off the live path, for the wire benches below.
    painted = signalled
      .renderPageTraced(st)
      .own
      .keys
      .flatMap(
        signalled.renderIndependently(
          _,
          stShared,
          Viewing(FetchSnapshot.empty)
        )
      )
      .toList
    // The first leaves' own node ids — one per leaf, in fixture order — for
    // the tick render: `componentsFor` maps the entity to the node that
    // shows it.
    wireNodeIds = List
      .tabulate(3)(i => entityId(i))
      .flatMap(e => signalled.componentsFor(e).toList)
      .take(3)
    // What a client holds the instant its document finished painting — the
    // same seed `Server.renderPage` sets, so a pull below starts from a real
    // client's record rather than an empty one. An empty `holds` reads as
    // "unknown, send it" and would make every pull a morph, which is exactly
    // the case the suppression exists to avoid measuring. `claims`, not
    // `painted`: only it carries each host's list, and without one every
    // set's first structural change was a whole fill.
    heldAfterPaint = signalled.renderPageTraced(st).claims
    tickEntities = Vector.tabulate(TickEntities)(entityId)
    tickNodeIds = tickEntities.flatMap(signalled.componentsFor(_).toList)
    pure = Renderer.create(Dashboard(cards, tree(Leaves, 4, signalOnly = true)))
    heldPure = pure.renderPageTraced(st).claims
    liveCache = RenderCache.create.unsafeRunSync()
    flipped = Renderer.create(flipDash())
    // Disarmed, so the `else` branch is the one the fill supplies.
    flipStates =
      st + (FlipEntity -> EntityState(FlipEntity, "disarmed", Map.empty))
    flipShared = Shared.of(flipStates)
    flipCache = RenderCache.create.unsafeRunSync()
    store = StateStore.inMemory(flipStates).unsafeRunSync()
    pubFrames = Vector.tabulate(4)(i => publishFrame(st, i % 2))
    flipFrames = Vector.tabulate(4)(i => publishFrame(flipStates, i % 2))
    idleFrames = Vector.tabulate(4)(i => idleFrame(st, i % 2))
    houseFrames = Vector.tabulate(4) { i =>
      val read = publishFrame(st, i % 2, tickEntities.take(1).toList)
      val idle = idleFrame(read.states, i % 2)
      Frame(read.changes ++ idle.changes, idle.states)
    }
    unreadAttrFrames = Vector.tabulate(4)(i => unreadAttrFrame(st, i))
    pubIngests = flipFrames.map(f =>
      f.changes.map(c => Ingest.Replace(f.states(c.entityId)): Ingest)
    )
    dedupBatch = dedupIngests
    ifStates = st ++ List.tabulate(Leaves) { i =>
      windowId(i) -> EntityState(
        windowId(i),
        "off",
        Map.empty,
        lastUpdated = Some(BaseInstant)
      )
    }
    setIfs = Renderer.create(ifSetDash(Leaves))
    setIfsFrames = Vector.tabulate(4)(i => publishFrame(ifStates, i % 2))
    val (ifBefore, ifAfter) =
      (Shared.of(ifStates), Shared.of(windowFlip(1)._2))
    if (
      setIfs.picks.statePicks.count(g =>
        setIfs.picks.decide(g, ifBefore) !=
          setIfs.picks.decide(g, ifAfter)
      ) != 1
    )
      sys.error("publishSetIfsFlip flips no member's If")
    checkFillShape()
    checkPublishShape()
    reportHouseBytes()
    heldAfterSetPaint = set.renderPageTraced(st).claims
    // After `checkPublishShape`, whose frame left `set`'s membership held.
    tickMemberIds = tickEntities.flatMap(e =>
      set
        .owedBy(
          List(SourceKey.Entity(e)),
          scala.collection.immutable.BitSet.empty,
          heldBy(set)
        )
        .cards
        .keySet
        .toArray(Array.empty[NodeId])
        .toList
        .sorted
    )
    checkTickShapes()
    clauseSet = Renderer.create(Dashboard(cards, clauseSetTree(Leaves)))
    def lit(state: String, brightness: Int) =
      st.updated(
        entityId(0),
        st(entityId(0)).copy(
          state = state,
          attributes = st(entityId(0)).attributes
            .updated("brightness", Json.fromInt(brightness))
        )
      )
    clauseFlips = Vector(lit("on", 10), lit("off", 20))
    clauseSteady = Vector(lit("on", 10), lit("on", 20))
    clauseMember = clauseSet.members.memberIdOf(
      clauseSet.members.memberIds
        .flatMap(clauseSet.members.memberAt(_, stShared))
        .head
        .gid,
      entityId(0)
    )
    def clauseAt(s: Map[String, EntityState]) =
      clauseSet.members.memberAt(clauseMember, Shared.of(s)).map(_.clause)
    if (clauseFlips.map(clauseAt).distinct.sizeIs != 2)
      sys.error("memberClauseFlip switches no clause")
    if (clauseSteady.map(clauseAt).distinct.sizeIs != 1)
      sys.error("memberClauseSteady switches a clause")
    clauseFlipsAt = clauseFlips.map(stepped(clauseSet, _))
    clauseSteadyAt = clauseSteady.map(stepped(clauseSet, _))
    clauseSetMany = Renderer.create(Dashboard(cards, clauseSetTree(Leaves)))
    clauseSetOne = Renderer.create(Dashboard(cards, clauseSetTree(Leaves)))
    oneSwitchFrames = Vector.tabulate(4)(i =>
      publishFrame(st, i % 2, tickEntities.take(1).toList)
    )
    checkClauseSwitchShape(clauseSetMany, pubFrames, TickEntities)
    checkClauseSwitchShape(clauseSetOne, oneSwitchFrames, 1)
    viewers = Renderer.create(viewerDash())
    viewerPaint = states(ViewerEntities)
    viewerStates = viewerPaint
    viewerShared = viewers.shared(StoreState(viewerStates, 0L, SourceLog.empty))
    viewerCache = RenderCache.create.unsafeRunSync()
    viewerSessions = Vector.tabulate(WireClients)(i =>
      viewerSession(viewers, viewerPaint, if (i % 2 == 0) "a" else "b")
    )
    checkViewerShape()
    popups = Renderer.create(popupsDash(Leaves))
    popupShared = popups.shared(StoreState(st, 0L, SourceLog.empty))
    popupCache = RenderCache.create.unsafeRunSync()
    heldPopupPage = popups.renderPageTraced(st).claims
    heldPopupOpen = popupWrite(Some(popupId(0)), heldPopupPage)
    if (heldPopupOpen.sizeIs <= heldPopupPage.size)
      sys.error("popupOpen fills nothing")
    if (popupWrite(None, heldPopupOpen).sizeIs >= heldPopupOpen.size)
      sys.error("popupClose evicts nothing")
  }

  /** What `Server.commitVars` does with a write of the page's `popups`: the
    * host its pick fills patched, and what the session then holds.
    */
  private def popupWrite(
      value: Option[String],
      holds: Map[Ix, Held]
  ): Map[Ix, Held] = {
    val env = popups.vars.env(value.fold(Map.empty)(v => Map(PopupsKey -> v)))
    Patches
      .resume(
        popups,
        popupCache,
        List(SourceKey.Var(PopupsKey)),
        holds,
        popupShared,
        _ => IO.pure(FetchSnapshot.empty),
        _ => IO.pure(FetchSnapshot.of(Map.empty, env)),
        viewerOf(env),
        Reached(0L, 0L)
      )
      .unsafeRunSync()
      .foldLeft(holds)(Patches.applied(popups.index))
  }

  /** One viewer opening a more-info over a page that holds [[Leaves]] of them:
    * the popup's render and what it leaves the session holding.
    */
  @Benchmark
  def popupOpen(bh: Blackhole): Unit = {
    popupRot += 1
    bh.consume(popupWrite(Some(popupId(popupRot % Leaves)), heldPopupPage))
  }

  /** Closing it: what the session stops holding. */
  @Benchmark
  def popupClose(bh: Blackhole): Unit =
    bh.consume(popupWrite(None, heldPopupOpen))

  /** [[publish]]'s frame against the page with a more-info per leaf, none open:
    * an unopened popup should cost the step nothing.
    */
  @Benchmark
  def publishManyPopups(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(popups, pubFrames(pubRot % 4)))
  }

  /** [[viewerPull]] only prices per-viewer decisions if the pick separates the
    * viewers: a tab-`a` session is owed the moved leaf and a tab-`b` one
    * nothing. A pick that showed both panels to everyone would still run and
    * report a number.
    */
  private def checkViewerShape(): Unit = {
    val owed = viewerOp()
    val tag = s"Viewer $viewerRot"
    def hosts(patches: List[Addressed]) = patches.map(_.patch).filter {
      case _: (Patch.Fill | Patch.Place | Patch.Leave) => true
      case _                                           => false
    }
    viewerSessions.zip(owed).foreach { (s, patches) =>
      val morphs = patches.map(_.patch).collect { case Patch.Morph(html) =>
        html
      }
      if (s.tab == "a" && !(morphs.sizeIs == 1 && morphs.head.contains(tag)))
        sys.error(s"a tab-a session must be owed the moved leaf; got $patches")
      // The If's light moved: `mode == "a"` holds for a tab-a viewer whatever
      // it does, and a tab-b viewer's case follows it (its page began on `off`).
      if (s.tab == "a" && hosts(patches).nonEmpty)
        sys.error(s"a tab-a session must keep its If's case; got $patches")
      // And the set light, which `mode == "a"` keeps for tab `a` only: tab
      // `b` has it placed or left, tab `a` a signal.
      if (s.tab == "b" && (morphs.nonEmpty || hosts(patches).sizeIs != 2))
        sys.error(
          s"a tab-b session must be owed the If's host and the set's; got $patches"
        )
    }
  }

  /** One state change of a light in panel `a` ([[ViewerPanelLeaves]] of them,
    * in turn), through the dashboard step, then each session's `Server.changed`
    * against its own holds and screen. Holds stay as the page left them, so
    * every op prices the same work (see [[pull]]).
    */
  private def viewerOp(): List[List[Addressed]] = {
    viewerRot += 1
    val id = entityId(viewerRot % ViewerPanelLeaves)
    val was = viewerStates(id)
    val moved = was.copy(attributes =
      was.attributes.updated(
        "friendly_name",
        Json.fromString(s"Viewer $viewerRot")
      )
    )
    val light = entityId(ViewerIfLight)
    val lightWas = viewerStates(light)
    val lightNow =
      lightWas.copy(state = if (lightWas.state == "on") "off" else "on")
    val member = entityId(ViewerSetFirst)
    val memberWas = viewerStates(member)
    val memberNow =
      memberWas.copy(state = if (memberWas.state == "on") "off" else "on")
    val changes = List(
      StateChange.Moved(id, Some(was), moved),
      StateChange.Moved(light, Some(lightWas), lightNow),
      StateChange.Moved(member, Some(memberWas), memberNow)
    )
    val states = viewerStates
      .updated(id, moved)
      .updated(light, lightNow)
      .updated(member, memberNow)
    val version = viewerShared.version + 1
    val logged = changes.map(c => SourceKey.Entity(c.entityId))
    val log = logFor(viewers, logged, version)
    val next =
      viewers
        .step(
          viewerShared,
          fh.view.runtime.Frame(
            changes,
            StoreState(states, version, log),
            logged
          )
        )
        .next
    val keys = logged ++ next.derived.since(version)
    viewerStates = states
    viewerShared = next
    // Each session's decisions carried to its next pull, as its owner does.
    val pulled = viewerSessions.toList
      .traverse { s =>
        val viewer = new Viewer(
          s.env,
          viewers.held(s.decisions, SourceLog.empty, next),
          // Its own changes numbered with the store's: one of each an op.
          version
        )
        Patches
          .resume(
            viewers,
            viewerCache,
            keys,
            s.holds,
            next,
            _ => IO.pure(FetchSnapshot.empty),
            _ => IO.pure(FetchSnapshot.of(Map.empty, s.env)),
            viewer,
            Reached(version - 1L, version - 1L)
          )
          .map(owed => s.copy(decisions = viewer.result) -> owed)
      }
      .unsafeRunSync()
    viewerSessions = pulled.map(_._1).toVector
    pulled.map(_._2)
  }

  /** Per-viewer decisions: a tab bar over the plain variable `mode` (two panels
    * of [[ViewerPanelLeaves]] lights) and an If over `mode` and a light, ten
    * sessions half on each tab. One op moves a light in panel `a` and toggles
    * the If's light: a frame through the dashboard step and every session's
    * resume, so the per-viewer decisions are part of every pull here. A set of
    * [[ViewerSetLights]] lights kept by `mode == "a"` or the light being on
    * moves one of them too: tab `b` loses or gains it. A light's name is read
    * only while `mode == "b"`.
    */
  @Benchmark
  def viewerPull(bh: Blackhole): Unit = bh.consume(viewerOp())

  /** A page load for a session on tab `b`: the document the pick's other panel
    * is left out of.
    */
  @Benchmark
  def viewerPage(bh: Blackhole): Unit = {
    val s = viewerSessions(1)
    bh.consume(
      viewers.renderPageHolds(
        Sink.buffer(viewers.pageBytesHint),
        Shared.of(viewerPaint).viewing(s.env),
        Viewing(FetchSnapshot.of(Map.empty, s.env))
      )
    )
  }

  /** The two pull fixtures assert what they are, because the thing that makes
    * them different is a property of the CARD, not of this file: `signalTick`
    * moves only attributes the shipped card carries as signals, and if a slot
    * ever stops being a signal slot that tick starts producing morphs and
    * [[resumeSignals]] silently becomes a second [[resumeMorphs]] — still
    * green, still fast, and measuring the wrong thing.
    *
    * Checked once per trial, before any measurement, so the failure is a dead
    * benchmark rather than a plausible number.
    */
  private def checkTickShapes(): Unit = {
    def kinds(
        r: Renderer,
        held: Map[Ix, Held],
        tick: Int => Map[String, EntityState],
        keyed: String => List[SourceKey]
    ): List[Patch] = {
      wireRot += 1
      pull(r, held, tick(wireRot), 1, keyed = keyed).head.map(_.patch)
    }
    val sig = kinds(signalled, heldAfterPaint, signalTick, signalKeys)
    if (sig.exists(_.isInstanceOf[Patch.Morph]))
      sys.error(
        s"signalTick must suppress every morph; got ${sig.map(_.getClass.getSimpleName)}"
      )
    if (!sig.exists(_.isInstanceOf[Patch.Signals]))
      sys.error("signalTick produced no signals frame — nothing is measured")
    val bytes = kinds(
      signalled,
      heldAfterPaint,
      byteTick,
      id => List(SourceKey.Entity(id))
    )
    if (!bytes.exists(_.isInstanceOf[Patch.Morph]))
      sys.error(
        "byteTick must produce morphs; the name slot is not in the bytes"
      )
    // The signal-only card must reach the SAME conclusion as the shipped one:
    // the point of it is that it gets there without re-rendering, not that it
    // sends something different. A divergence here would mean the literal name
    // changed what the tick MEANS, and the comparison would be meaningless.
    val purest = kinds(pure, heldPure, signalTick, signalKeys)
    if (purest.exists(_.isInstanceOf[Patch.Morph]))
      sys.error("resumeSignalsPure must suppress every morph too")
    if (!purest.exists(_.isInstanceOf[Patch.Signals]))
      sys.error("resumeSignalsPure produced no signals frame")
    if (tickMemberIds.sizeIs != TickEntities)
      sys.error(s"resumeMembers ticks ${tickMemberIds.size} members")
    val members = kinds(set, heldAfterSetPaint, signalTick, signalKeys)
    if (!members.exists(_.isInstanceOf[Patch.Signals]))
      sys.error("resumeMembers produced no signals frame")
  }

  /** [[resumeFlip]] is only a fill bench if the pull actually fills. A branch
    * whose condition does not match, or a cursor the mutation is behind, gives
    * an empty batch that still runs and still reports a number.
    */
  private def checkFillShape(): Unit = {
    val one = pullFlip(1).head
    val filled = one.collect {
      case Addressed(Patch.Fill(_, _, html, _), _, _) =>
        html
    }
    if (filled.sizeIs != 1)
      sys.error(s"resumeFlip must emit exactly one host fill; got $one")
    if (!filled.head.contains("fh-entity"))
      sys.error("resumeFlip's fill carries no cards — the branch is empty")
  }

  /** The baseline: a whole page, no signal slots. */
  @Benchmark
  def page(bh: Blackhole): Unit = bh.consume(plain.renderPageTraced(st))

  /** [[page]] with every light carrying what a Hue colour bulb reports
    * ([[LightAttributes]]): what a CEL read of `attr` costs when the map is the
    * size a real one is.
    */
  @Benchmark
  def pageLightAttributes(bh: Blackhole): Unit =
    bh.consume(plain.renderPageTraced(stLights))

  /** The same page with two signal slots per card, which is what the shipped
    * cards look like. The gap against [[page]] is what ADR 0017 costs on a
    * FIRST PAINT — the case its own argument is not about, since its subject is
    * the live tick it makes cheaper.
    */
  @Benchmark
  def pageSignals(bh: Blackhole): Unit =
    bh.consume(signalled.renderPageTraced(st))

  /** [[pageSignals]] with each card's fill colour reading two expression
    * values: the only page here whose CEL is typed against named values, so the
    * only one that prices the compile key and the per-render activation
    * (`Evaluator.activation`). Rebuilding that key per render cost 139 KB a
    * page here (#615).
    */
  @Benchmark
  def pageValued(bh: Blackhole): Unit = bh.consume(valued.renderPageTraced(st))

  /** Same leaves, one container: composition copies the page's bytes once. */
  @Benchmark
  def pageFlat(bh: Blackhole): Unit = bh.consume(flat.renderPageTraced(st))

  /** Same leaves, binary tree: ~8 levels, so the bytes are recopied ~8 times.
    * The gap against [[pageFlat]] is the composition cost, and it is the only
    * number that speaks to whether Mustache partials would buy anything.
    */
  @Benchmark
  def pageNarrow(bh: Blackhole): Unit = bh.consume(narrow.renderPageTraced(st))

  /** The same leaves as members of a CANDIDATE SET rather than static nodes.
    *
    * A separate benchmark because the member path is a separate renderer: a
    * member is one patch unit covering a whole subtree, so it resolves, renders
    * and seeds differently from a static node — and it is the hotter of the
    * two, since a set re-renders every matched member on every event.
    */
  @Benchmark
  def pageSet(bh: Blackhole): Unit = bh.consume(set.renderPageTraced(st))

  /** [[pageSet]] with signal-less members: the gap is what the members' signal
    * slots cost a page open.
    */
  @Benchmark
  def pageSetPlain(bh: Blackhole): Unit =
    bh.consume(setPlain.renderPageTraced(st))

  /** [[pageSetPlain]] with each member a TILE — a column holding two leaves —
    * which is the shape a member's children take the child-plan path in
    * (`Renderer.resolveChild`), where a leaf member never goes.
    */
  @Benchmark
  def pageSetTiles(bh: Blackhole): Unit =
    bh.consume(setTiles.renderPageTraced(st))

  /** The same 200 leaves over only 40 DISTINCT entities — each shown five
    * times, which is what a real dashboard looks like once a light appears in
    * both its room and a summary.
    *
    * Against [[pageSignals]] (200 leaves, 200 distinct entities, so nothing to
    * share) this is what a per-`(entity, content, transform)` memo can win, and
    * [[pageSignals]] itself is what says whether the memo COSTS anything where
    * there is no duplication to exploit.
    */
  @Benchmark
  def pageShared(bh: Blackhole): Unit = bh.consume(shared.renderPageTraced(st))

  /** The EXPLICIT fast tier as the renderer runs it ([[RenderBench.runProbe]]):
    * the four opted-in read-and-format shapes evaluate without the engine (~45
    * B); the fill colour and the attribute comprehension stay on the engine,
    * exactly the shipped mix (4 of 6). The gap against [[cel]] (all six on the
    * engine) is what the tier saves per page, and against [[direct]] it prices
    * the dispatch on top of the raw read. `Reads.Once` slots excluded — the
    * renderer memoises those.
    */
  @Benchmark
  def simple(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      simpleProbes.foreach(s => bh.consume(runProbe(s, e)))
      engineShapes.foreach(t => bh.consume(Cel.run(t, e, "dashboard")))
      i += 1
    }
  }

  /** The fallback's worst case, once per entity: a hand-written expression as
    * hostile as the retired dynamic `$lookup($domain)` tier. Shipped nothing
    * uses it, but authors are not limited to the shipped shapes, so its cost is
    * what guarding against "someone writes something worse" has to swallow.
    */
  /** The SHIPPED engine ([[fh.view.runtime.Cel]]) at the same count and shapes:
    * each compiled once via `Cel.parse` and evaluated per entity through
    * `Cel.run` — the engine-only baseline the fast tier is measured against.
    * The gap against [[simple]] is what the catalog saves per evaluation.
    */
  @Benchmark
  def cel(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      celProbes.foreach(p => bh.consume(Cel.run(p, e, "dashboard")))
      i += 1
    }
  }

  /** A condition filling a bool slot (`active`, `disabled`, `cellClassWhen`),
    * once per entity: decided directly, against [[conditionCel]]'s CEL reading
    * the same decision through a named value.
    */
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

  // `q.from(lights).where(on).any()` over every leaf: against a whole number
  // the count stops at the first present light; against `0.0` (no build emits
  // one) it reads them all, the cost the early stop saves.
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
  private lazy val anyOnFull = anyOn.copy(steps =
    List(Step.Count, Step.Compare(Op.Gt, Value.Literal(Lit.Real(0.0))))
  )

  private lazy val anyOnRun =
    Conds.run(anyOn)
  private lazy val anyOnFullRun =
    Conds.run(anyOnFull)

  @Benchmark
  def countAny(bh: Blackhole): Unit =
    bh.consume(Evaluator.holds(anyOnRun(null, st, Evaluator.unanswered)))

  @Benchmark
  def countAnyFull(bh: Blackhole): Unit =
    bh.consume(Evaluator.holds(anyOnFullRun(null, st, Evaluator.unanswered)))

  @Benchmark
  def conditionCel(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      bh.consume(
        Cel.runValue(
          conditionViaCel,
          null,
          "dashboard",
          isOnInputs(st, Evaluator.unanswered)
        )
      )
      i += 1
    }
  }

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

  /** An and over an or and a not, per leaf: every kind of step a tree nests. */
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
    * nothing a read caches on the state is there yet.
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

  /** A row of [[Pills]] pills over one candidate list: a leader per pill. */
  @Benchmark
  def leaderRow(bh: Blackhole): Unit = {
    var i = 0
    while (i < Pills) {
      bh.consume(Evaluator.holds(leaders(i)(null, st, Evaluator.unanswered)))
      i += 1
    }
  }

  @Benchmark
  def celComplex(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      bh.consume(Cel.run(celComplex, e, "dashboard"))
      i += 1
    }
  }

  /** The hand-rolled fast path for the two TRIVIAL shapes — a bare `state` and
    * a guarded attribute read — which is what the catalog ships INSTEAD of an
    * engine for them (a read with no step). Same count and same three reads as
    * [[simple]], with the dispatch removed, so the gap between the two is what
    * recognizing-and-dispatching costs, and the gap against [[cel]] is the
    * floor the engines are compared against.
    */
  @Benchmark
  def direct(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val e = st(entityId(i))
      bh.consume(runProbe(StateRead, e))
      bh.consume(runProbe(NameSlot, e))
      bh.consume(runProbe(BrightnessRead, e))
      i += 1
    }
  }

  /** Mustache at the count one page performs, context construction included —
    * it is per-node work the walk cannot avoid either.
    */
  @Benchmark
  def mustache(bh: Blackhole): Unit = {
    var i = 0
    while (i < Leaves) {
      val m = new java.util.HashMap[String, AnyRef](8)
      val _ = m.put("cls", "fh-tile")
      val _ = m.put("icon", "lightbulb")
      val _ = m.put("name", "Tile number 7")
      val _ = m.put("state", "on lx")
      val _ = m.put("action", "@post('x')")
      val w = new java.io.StringWriter
      entityTemplate.execute(w, m)
      bh.consume(w.toString)
      i += 1
    }
  }

  /** The WIRE half of a STRUCTURAL tick, fanned to [[WireClients]] open
    * connections, each owed DIFFERENT nodes: three morphs and a signals frame
    * through [[Patches.encode]] (adjacent-morph merge, the collapse at the
    * Datastar edge) and the per-connection encode — `renderString` + UTF-8,
    * which is what http4s's SSE encoder does per event per socket.
    *
    * The gap against [[wireTick]] says how much of a busy house's tick is wire
    * bookkeeping vs the render itself.
    *
    * '''It does not say whether SHARING a frame across connections would buy
    * anything''', though it was once read that way. Every client here is owed a
    * different slice, so there is nothing to share by construction, and both
    * the shared and unshared worlds cost exactly this. That question is
    * [[wireCommon]] vs [[wireCommonShared]] — and note this fixture is also the
    * rarer tick: on a signal-slot dashboard the byte-slot values stand still
    * and the common tick sends ONE signals frame with no morph at all (ADR
    * 0017).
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
      val events = Patches.encode(
        List(
          Addressed(Patch.Morph(h1)),
          Addressed(Patch.Morph(h2)),
          Addressed(Patch.Morph(h3)),
          Addressed(
            Patch.Signals(
              Map(
                SignalId.derived(s"_e.$eid.state") -> Json.fromString("on"),
                SignalId.derived(s"_e.$eid.style.background") ->
                  Json.fromString("#ffb46b")
              )
            )
          )
        )
      )
      events.foreach(e => bh.consume(e.bytes))
      c += 1
    }
    wireRot += 1
  }

  /** '''The BUFFERED serve — the path that no longer ships.'''
    *
    * Kept as the comparison point for [[pageWalkStream]], which is what
    * `Server.renderPage` actually does now. `renderPageTraced` builds the page
    * as one `String`; serving it that way then encodes that String to UTF-8 for
    * the response body, which is a full copy of the document.
    *
    * Read the two together in ONE run or not at all — across runs the same row
    * moves ±20%, which is wider than the gap between them.
    */
  @Benchmark
  def pageServe(bh: Blackhole): Unit = {
    val t = signalled.renderPageTraced(st)
    // `holds` is seeded straight from the trace's values.
    bh.consume(t.own.size)
    bh.consume(t.html.getBytes(UTF_8))
  }

  /** '''The streamed walk, with NO fs2''' — the honest A/B against
    * [[pageServe]], because the only thing that differs between them is the
    * sink.
    *
    * The walk is pure over a `Writer`: `renderPageInto` takes the sink and
    * returns the trace, with no `IO` and no stream anywhere in it. Pricing it
    * through `readOutputStream` therefore charged the sink for a pipe and a
    * second fiber that http4s makes us pay whatever produces the body — ember
    * hands a buffered page out as a `Stream[IO, Byte]` too. Comparing the two
    * SINKS is the question; the transport is not a choice we have.
    *
    * Dropping fs2 also drops the noise it brought: the fs2-wrapped arms ran
    * ±3248 µs on 2870, an error wider than the score, which is why the time
    * half of the streaming trade went unresolved for so long.
    *
    * The writer chain is the shipped one — `BufferedWriter` over
    * `OutputStreamWriter` — so the incremental UTF-8 encode is still priced.
    * Only the destination is a discard.
    */
  @Benchmark
  def pageWalkStream(bh: Blackhole): Unit = {
    val sink = new RenderBench.CountingOutputStream
    val w = new java.io.BufferedWriter(
      new java.io.OutputStreamWriter(sink, UTF_8),
      Server.PageChunkBytes
    )
    val own = signalled.renderPageInto(
      Sink.streaming(w),
      stShared,
      Viewing(FetchSnapshot.empty)
    )
    w.flush()
    bh.consume(own.size)
    bh.consume(sink.count)
  }

  /** [[pageWalkStream]] without the `BufferedWriter` — what the buffer is
    * worth, asked without fs2 in the way.
    *
    * The walk writes in THOUSANDS of small pieces — a tag, an id, a slot value
    * — and every one is a `synchronized` call into `OutputStreamWriter`'s
    * `StreamEncoder`, which buffers the ENCODE at 8 kB but not the CALL. The
    * buffer collapses those calls, and what that is worth is 729 kB of churn
    * (3.60 MB against 2.87 MB) and NO time: 1327 ± 256 µs against 1305 ± 44.
    *
    * Measured through fs2 the same buffer appeared to buy 369 µs as well. It
    * does not; that was the pipe's noise, and this arm exists because the arm
    * that produced the wrong reading could not have told us so.
    */
  @Benchmark
  def pageWalkStreamUnbuffered(bh: Blackhole): Unit = {
    val sink = new RenderBench.CountingOutputStream
    val w = new java.io.OutputStreamWriter(sink, UTF_8)
    val own = signalled.renderPageInto(
      Sink.streaming(w),
      stShared,
      Viewing(FetchSnapshot.empty)
    )
    w.flush()
    bh.consume(own.size)
    bh.consume(sink.count)
  }

  /** '''The SHIPPED serve end to end''' — [[pageWalkStream]] plus the fs2 pipe
    * `Server.renderPage` actually hands to ember.
    *
    * Kept as the one row that maps onto issue #237's numbers, which are whole
    * page opens. It is NOT the row to read when comparing sinks: the pipe it
    * adds is paid by a buffered body too.
    *
    * Against [[pageWalkStream]] this is what the pipe costs: ~1,000 µs and ~358
    * kB. Read it for the absolute a page open pays, never for a comparison —
    * its error (±904 µs) is wide enough to swallow every gap the walk arms
    * resolve, which is how the writer buffer got credited with a time win it
    * does not have.
    */
  @Benchmark
  def pageStreamBuffered(bh: Blackhole): Unit = {
    val n = fs2.io
      .readOutputStream[cats.effect.IO](Server.PageChunkBytes) { os =>
        cats.effect.IO.blocking {
          val w = new java.io.BufferedWriter(
            new java.io.OutputStreamWriter(os, UTF_8),
            Server.PageChunkBytes
          )
          val own = signalled.renderPageInto(
            Sink.streaming(w),
            stShared,
            Viewing(FetchSnapshot.empty)
          )
          w.flush()
          own.size
        }.void
      }
      .compile
      .count
      .unsafeRunSync()
    bh.consume(n)
  }

  /** '''One client's real pull''' — [[Patches.resume]], not
    * `renderIndependently`.
    *
    * [[wireTick]] measures a bare render of nodes someone already decided to
    * send. The pull is what DECIDES: read the source log from this client's
    * position, narrow to what it can see, render each candidate through the
    * slug's [[RenderCache]], and compare against what this client already
    * holds. That comparison is the whole point of the design and none of it was
    * benchmarked.
    *
    * This is the SIGNALS tick, which is the frequent one (ADR 0017): the moved
    * attribute reaches only signal slots, so every node's patch-form bytes are
    * unchanged, every morph is suppressed, and the batch is one
    * `datastar-patch-signals` frame. The work is therefore all decision and no
    * output — the case the whole suppression machinery exists for.
    *
    * Reading an allocation profile of this: `signalTick` is ~9% of it and is
    * THIS METHOD'S fixture, not production — it mints the moved states each op,
    * which a real tick receives. Subtract it before taking any percentage here
    * as a share of a real tick.
    */
  /** A key every member of a [[Leaves]]-member set reads alike (each name is
    * gated on [[SharedEntity]]), whose move leaves every name as it was: the
    * one gate it dirties comes out the same and logs nothing, so the pull
    * reaches no member.
    */
  @Benchmark
  def resumeEveryMember(bh: Blackhole): Unit = {
    wireRot += 1
    val sun = EntityState(
      SharedEntity,
      if (wireRot % 2 == 0) "above_horizon" else "below_horizon",
      Map.empty
    )
    bh.consume(
      pull(
        setShared,
        heldSetShared,
        stSun.updated(SharedEntity, sun),
        1,
        changed = Vector(SharedEntity),
        keyed = id => List(SourceKey.Field(id, Field.State)),
        // No member is reached, so the set would be decided for nobody.
        snapshot = (_, states) => Shared.of(states)
      )
    )
  }

  /** [[resumeEveryMember]] as production runs it: the dashboard's step makes
    * each snapshot from the one before, so only what the move dirties is
    * decided again, then one pull reads it. Step included.
    */
  @Benchmark
  def resumeEveryMemberStepped(bh: Blackhole): Unit = {
    wireRot += 1
    val was = sunStates(SharedEntity)
    val sun = was.copy(state =
      if (wireRot % 2 == 0) "above_horizon" else "below_horizon"
    )
    val keys = List(SourceKey.Field(SharedEntity, Field.State))
    val states = sunStates.updated(SharedEntity, sun)
    val version = sunShared.version + 1
    val next = setShared
      .step(
        sunShared,
        fh.view.runtime.Frame(
          List(StateChange.Moved(SharedEntity, Some(was), sun)),
          StoreState(states, version, logFor(setShared, keys, version)),
          keys
        )
      )
      .next
    sunStates = states
    sunShared = next
    bh.consume(
      Patches
        .resume(
          setShared,
          liveCache,
          keys ++ next.derived.since(version),
          heldSetShared,
          next,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(version - 1L, 0L)
        )
        .unsafeRunSync()
    )
  }

  @Benchmark
  def resumeSignals(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        heldAfterPaint,
        signalTick(wireRot),
        1,
        keyed = signalKeys
      )
    )
  }

  /** [[resumeSignals]] with each ticked light reporting what a Hue colour bulb
    * does ([[LightAttributes]]): a new state converts what CEL reads of `attr`.
    */
  @Benchmark
  def resumeSignalsLight(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        heldAfterPaint,
        signalTick(wireRot, LightAttributes),
        1,
        keyed = signalKeys
      )
    )
  }

  /** [[resumeSignals]] where the ticked nodes are candidate-set MEMBERS, so
    * every render and cache key first finds the member (`MemberGraph.memberAt`)
    * — the one reader path a static node never takes.
    */
  @Benchmark
  def resumeMembers(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(set, heldAfterSetPaint, signalTick(wireRot), 1, keyed = signalKeys)
    )
  }

  /** One session's pull of a frame that logged nothing (the house's other
    * entities): what each session spent per such frame while every frame rang
    * the doorbell, and what a frame the slug reads none of no longer costs it.
    * The owner step around it is `SessionStepBench.ownerStep`.
    */
  @Benchmark
  def resumeIdle(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(pull(signalled, heldAfterPaint, st, 1, changed = Vector.empty))
  }

  /** [[resumeSignals]] on a card with no byte slot reading the entity: every
    * slot that reads it is a signal slot. The gap is what resolving the shipped
    * card's one byte slot (its name, `friendly_name`) costs a session's values
    * check (ADR 0012).
    */
  @Benchmark
  def resumeSignalsPure(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(pure, heldPure, signalTick(wireRot), 1, keyed = signalKeys)
    )
  }

  /** [[resumeSignals]] fanned to [[WireClients]] connections off ONE ring of
    * the doorbell, through ONE [[RenderCache]] — a house with ten tabs open.
    *
    * The gap against [[resumeSignals]] is what a tick actually costs per extra
    * client, and it is the number the cache exists to hold down: the render is
    * paid once and every further client should be paying only for its own
    * decision and its own frame. Ten times [[resumeSignals]] would mean the
    * cache is buying nothing.
    */
  @Benchmark
  def resumeSignalsFanout(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        heldAfterPaint,
        signalTick(wireRot),
        WireClients,
        keyed = signalKeys
      )
    )
  }

  /** '''A flip, pulled by every open connection.''' A state group's branch
    * changed, so each session re-supplies that host wholesale for its own
    * selection — the one path that renders a SUBTREE per connection rather than
    * a node, and the one that goes through no `RenderCache`
    * ([[https://github.com/perok/functional-home-assistant/issues/224 issue
    * #224]]).
    *
    * [[WireClients]] of them, because the waste this prices is per connection:
    * one client's flip is a fair cost, ten clients rendering identical bytes is
    * the thing worth removing. Against [[resumeFlipOne]] the gap IS the
    * duplication.
    */
  @Benchmark
  def resumeFlip(bh: Blackhole): Unit = {
    flipRot += 1
    encodeFlip(bh, pullFlip(WireClients))
  }

  /** The same flip for ONE connection — the floor the fanout is measured
    * against, and what a single-viewer house actually pays.
    */
  @Benchmark
  def resumeFlipOne(bh: Blackhole): Unit = {
    flipRot += 1
    encodeFlip(bh, pullFlip(1))
  }

  /** As `Server.pull` sends a non-empty pull: the cursor last. */
  private def encodeFlip(bh: Blackhole, pulls: List[List[Addressed]]): Unit =
    pulls.foreach(patches =>
      Patches
        .encode(
          patches :+ Addressed(
            Server.cursorPatch(Reached(flipRot.toLong, flipRot.toLong))
          )
        )
        .foreach(f => bh.consume(f.bytes))
    )

  /** A member's element as a clause switch inserts it, its subject alternating
    * between [[clauseSetTree]]'s two clauses on every call. Against
    * [[memberClauseSteady]] the gap is what a switch costs on top of a render:
    * every node in the member is a different node than the last call's.
    */
  @Benchmark
  def memberClauseFlip(bh: Blackhole): Unit = {
    clauseRot += 1
    bh.consume(memberRender(clauseFlipsAt(clauseRot % 2)))
  }

  /** The same member and the same tick, its clause holding still. */
  @Benchmark
  def memberClauseSteady(bh: Blackhole): Unit = {
    clauseRot += 1
    bh.consume(memberRender(clauseSteadyAt(clauseRot % 2)))
  }

  private def memberRender(states: Shared) =
    clauseSet.renderMemberTraced(
      clauseMember,
      states,
      Viewing(FetchSnapshot.empty)
    )

  /** One flip, replayed from a cursor before it, for `clients` connections.
    *
    * The logs name the flip's entity and the pick the step logged moving, which
    * is the whole of what a resuming client is owed for it. `holds` is empty
    * because a client that just missed a flip knows nothing about what is
    * inside the host it is about to be handed.
    */
  private def pullFlip(clients: Int): List[List[Addressed]] = {
    val keys = SourceKey.Entity(FlipEntity) :: flipped.picks.statePicks.toList
      .map(g => SourceKey.Pick(flipped.picks.numberOf(g)))
    (1 to clients).toList
      .traverse(_ =>
        Patches.resume(
          flipped,
          flipCache,
          keys,
          Map.empty,
          flipShared,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(0L, 0L)
        )
      )
      .unsafeRunSync()
  }

  /** '''The dashboard half of a frame''' ([[publishPass]]): the step each
    * dashboard runs ONCE however many browsers are connected, its sets
    * included.
    *
    * Everything else on this class prices the SESSION half, which scales with
    * tabs. This one scales with the HA EVENT RATE, so it is what a busy house
    * pays on a Pi whether anybody is looking or not.
    *
    * No rendering happens here and none should. A number that moves with the
    * leaf count is the source index; one that moves with the CANDIDATE count is
    * the membership rebuild.
    */
  @Benchmark
  def publish(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, pubFrames(pubRot % 4)))
  }

  /** The store's share of [[publish]]: the frame's keys written into the log,
    * which `StateStore.update` does once per frame for every dashboard. The
    * publish benches pay it too, since their frames carry their log; take it
    * off to read the step's own cost.
    */
  @Benchmark
  def publishLog(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(logFor(signalled, pubFrames(pubRot % 4).logged, pubRot.toLong))
  }

  /** The same frame against a dashboard that is one candidate set, so the frame
    * touches a container's member list, which the tree fixture never does.
    */
  @Benchmark
  def publishSet(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(set, pubFrames(pubRot % 4)))
  }

  /** [[publishSet]] ordered by [[LitBrightest]]: the touched set re-sorts, each
    * comparison reading both members' keys.
    */
  @Benchmark
  def publishSetOrdered(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setOrdered, pubFrames(pubRot % 4)))
  }

  /** [[publish]]'s frame against [[clauseSetTree]]: all [[TickEntities]]
    * members switch clause together, as a scene does to the lights a "lit
    * first" set lists. Against [[publishClauseSwitch]] the gap per extra switch
    * is what one membership update costs inside a frame that has others.
    */
  @Benchmark
  def publishClauseSwitches(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(clauseSetMany, pubFrames(pubRot % 4)))
  }

  /** The same set, one member switching per frame. */
  @Benchmark
  def publishClauseSwitch(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(clauseSetOne, oneSwitchFrames(pubRot % 4)))
  }

  /** Each frame must switch exactly `switches` members' clause, or the pair
    * prices something else.
    */
  private def checkClauseSwitchShape(
      renderer: Renderer,
      frames: Vector[Frame],
      switches: Int
  ): Unit = {
    val gid = renderer.members.memberIds
      .flatMap(renderer.members.memberAt(_, stShared))
      .head
      .gid
    def clauses(states: Map[String, EntityState]) = {
      val shared = Shared.of(states)
      frames.head.changes.map(c =>
        renderer.members
          .memberAt(renderer.members.memberIdOf(gid, c.entityId), shared)
          .map(_.clause)
      )
    }
    val switched = clauses(frames(0).states)
      .zip(clauses(frames(1).states))
      .count(_ != _)
    if (switched != switches)
      sys.error(s"$switched clause switches a frame, not $switches")
  }

  /** [[publishSetOrdered]] and then its pull for [[WireClients]] sessions, each
    * holding what its previous pulls sent it, as `Server` folds them.
    */
  @Benchmark
  def publishSetOrderedFanout(bh: Blackhole): Unit = {
    pubRot += 1
    val frame = pubFrames(pubRot % 4)
    bh.consume(publishPass(setOrdered, frame))
    val shared = heldBy(setOrdered)
    val keys = frame.changes.map(c => SourceKey.Entity(c.entityId)) ++
      shared.derived.since(shared.version)
    heldOrdered = heldOrdered.map { holds =>
      val patches = Patches
        .resume(
          setOrdered,
          liveCache,
          keys,
          holds,
          shared,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(shared.version - 1L, 0L)
        )
        .unsafeRunSync()
      bh.consume(patches)
      patches.foldLeft(holds)(Patches.applied(setOrdered.index))
    }
  }

  /** [[publishSet]] with one guard on every candidate, reading the member: one
    * compiled guard, run per candidate.
    */
  @Benchmark
  def publishSetGuarded(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setGuarded, pubFrames(pubRot % 4)))
  }

  /** The same with the guard naming one entity: its answer is every
    * candidate's.
    */
  @Benchmark
  def publishSetNamedGuard(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setNamedGuard, pubFrames(pubRot % 4)))
  }

  /** '''The question a pre-filter would answer''': what a frame costs when the
    * dashboard reads none of it. Against [[publish]] and [[publishSet]] this is
    * the floor a "does any slug care?" test could drop the pass to — and the
    * gap between them is all a pre-filter could ever save.
    */
  @Benchmark
  def publishIdle(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, idleFrames(pubRot % 4)))
  }

  /** A house's frame: one entity the page reads among [[TickEntities]] it does
    * not, which is what the measured floors see most (a changed entity reaches
    * one node). Each key is looked up once.
    */
  @Benchmark
  def publishHouse(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, houseFrames(pubRot % 4)))
  }

  /** One session's pull of [[publishHouse]]'s frame, in SSE bytes: what a house
    * frame costs on the wire. The session keeps what its pulls sent
    * (`houseHolds`) and the signal values its client therefore has
    * (`houseClient`), so the frames alternate as live ones do.
    */
  @Benchmark
  def houseFrameBytes(bh: Blackhole): Unit =
    bh.consume(housePull().bytes)

  private final case class HousePull(bytes: Int, sent: Int, repeats: Int)

  private var houseHolds: Map[Ix, Held] = Map.empty
  private var houseClient: Map[SignalId, Json] = Map.empty
  private var houseRot = 0

  private def housePull(): HousePull = {
    houseRot += 1
    val frame = houseFrames(houseRot % 4)
    val patches = Patches
      .resume(
        signalled,
        liveCache,
        // The keys the store logs for what this dashboard reads.
        frame.changes.flatMap {
          case StateChange.Moved(_, previous, current) =>
            StateStore.moved(signalled.watched, previous, current, None)
          case _: StateChange.Removed => Nil
        },
        houseHolds,
        Shared.of(frame.states),
        _ => IO.pure(FetchSnapshot.empty),
        _ => IO.pure(FetchSnapshot.empty),
        viewerOf(Map.empty),
        Reached(0L, 0L)
      )
      .unsafeRunSync()
    houseHolds = patches.foldLeft(houseHolds)(Patches.applied(signalled.index))
    val sent = patches.collect { case Addressed(Patch.Signals(v), _, _) => v }
    val values = sent.flatten
    val repeats = values.count((k, j) =>
      houseClient.get(k).exists(h => Json.eqJson.eqv(h, j))
    )
    houseClient = sent.foldLeft(houseClient)(_ ++ _)
    HousePull(
      Patches.encode(patches).foldLeft(0)(_ + _.bytes.size),
      values.size,
      repeats
    )
  }

  /** Setup's one report of [[houseFrameBytes]]: bytes, signals sent, and how
    * many of those repeat a value the client already had, over two cycles of
    * the frames.
    */
  private def reportHouseBytes(): Unit = {
    val page = signalled.renderPageTraced(st)
    houseHolds = heldAfterPaint
    houseClient = (page.painted.values.map(_.signals) ++ page.seededAt.values)
      .flatMap(_.iterator)
      .map((k, v) => k -> fh.view.model.SlotValue.json(v))
      .toMap
    val pulls = List.fill(8)(housePull())
    System.err.println(
      s"houseFrameBytes: bytes=${pulls.map(_.bytes)} " +
        s"signalsSent=${pulls.map(_.sent)} repeats=${pulls.map(_.repeats)}"
    )
  }

  /** [[publishHouse]]'s shape, its changes attributes nothing reads: one read
    * entity's `last_seen` among entities no dashboard names. Its keys are what
    * the store logs for this dashboard's reads, so a field nothing reads costs
    * the step no more than the unread entities do.
    */
  @Benchmark
  def publishUnreadAttr(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(signalled, unreadAttrFrames(pubRot % 4)))
  }

  /** The same idle frame against the candidate-set dashboard, where no set is
    * touched.
    */
  @Benchmark
  def publishIdleSet(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(set, idleFrames(pubRot % 4)))
  }

  /** [[publishSet]]'s frame against the same leaves split into [[ManySets]]
    * sets, of which the frame touches two: what a frame costs in the sets it
    * did NOT touch.
    */
  @Benchmark
  def publishManySets(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(manySets, pubFrames(pubRot % 4)))
  }

  /** The same frame plus the entity that CHOOSES a branch, so the pass also
    * dirties the state groups it decides.
    *
    * Alternating armed/disarmed means every call really flips, which is the
    * worst case rather than the common one — a condition that holds still
    * leaves after the first comparison.
    */
  @Benchmark
  def publishFlip(bh: Blackhole): Unit = {
    pubRot += 1
    val frame = flipFrames(pubRot % 4)
    val was = frame.states(FlipEntity)
    val now = was.copy(state = if (pubRot % 2 == 0) "armed" else "disarmed")
    bh.consume(
      publishPass(
        flipped,
        Frame(
          StateChange.Moved(FlipEntity, Some(was), now) :: frame.changes,
          frame.states.updated(FlipEntity, now),
          Some(SourceKey.Entity(FlipEntity) :: frame.logged)
        )
      )
    )
  }

  /** [[publishSet]]'s frame against [[ifSetDash]], every member holding an If
    * on its own window. The frame ticks lights, not windows: about
    * [[publishSet]], plus the branches those lights show in.
    */
  @Benchmark
  def publishSetIfs(bh: Blackhole): Unit = {
    pubRot += 1
    bh.consume(publishPass(setIfs, setIfsFrames(pubRot % 4)))
  }

  /** One member's window opening: one member's flip, whatever the set's size.
    */
  @Benchmark
  def publishSetIfsFlip(bh: Blackhole): Unit = {
    pubRot += 1
    val (change, states) = windowFlip(pubRot % Leaves)
    bh.consume(publishPass(setIfs, Frame(List(change), states)))
  }

  private def windowFlip(i: Int): (StateChange, Map[String, EntityState]) = {
    val was = ifStates(windowId(i))
    val now = was.copy(state = "on")
    (
      StateChange.Moved(windowId(i), Some(was), now),
      ifStates.updated(windowId(i), now)
    )
  }

  /** '''The ingest''' — `StateStore.update`, once per `subscribe_entities`
    * frame, before any of the above runs. Also per event rather than per tab.
    */
  @Benchmark
  def storeIngest(bh: Blackhole): Unit = {
    pubRot += 1
    // Re-stamped per invocation and NOT hoisted into setup: `stale` drops a
    // Replace that is not strictly newer, so a fixed pair of frames would be
    // applied once and refused forever after. The 20 copies are counted.
    val at = BaseInstant.plusSeconds(pubRot.toLong)
    bh.consume(
      store
        .update(pubIngests(pubRot % 4).map {
          case Ingest.Replace(s) =>
            Ingest.Replace(s.copy(lastUpdated = Some(at)))
          case other => other
        })
        .unsafeRunSync()
    )
  }

  /** The same batch when nothing in it actually moved.
    *
    * '''This is the reconnect path, not a corner.''' A new subscription
    * re-sends every entity as a `Replace`, and `StateStore`'s dedup is what
    * makes that cheap — the doc says so and nothing measured it. The store is
    * seeded with exactly these values, so every invocation takes that path
    * rather than only the ones after the first.
    *
    * The values carry the timestamps they were seeded with, and that is the
    * point: a steady HA re-sends the same `last_updated`, so
    * `EntityState.stale` refuses each Replace ABOVE the dedup and the batch
    * costs about what [[storeIngestEmpty]] does. Strip the timestamps off the
    * fixture and it takes a path production never takes — which is what an
    * earlier reading of this bench measured and blamed on the store.
    *
    * Even so it prices only the smaller half of the claim. Dedup's real payoff
    * is the frame that then does not happen ([[publish]] and everything
    * downstream of it), which no bench here reaches.
    */
  @Benchmark
  def storeIngestDedup(bh: Blackhole): Unit =
    bh.consume(store.update(dedupBatch).unsafeRunSync())

  /** The CONTROL for the two above: an empty batch, so everything they report
    * beyond this number is the batch and everything at or below it is the
    * `Ref.modify` and the `unsafeRunSync` round trip.
    *
    * Without it the pair reads as "an ingest costs 10 µs", when most of that is
    * the harness entering the runtime once per invocation — which production
    * does not do per frame.
    */
  @Benchmark
  def storeIngestEmpty(bh: Blackhole): Unit =
    bh.consume(store.update(Nil).unsafeRunSync())

  /** [[TickEntities]] entities whose content really moved, carrying the values
    * they moved FROM — [[rewound]] rewinds through `previous`, so a change that
    * lied about it would hand the membership diff an instant that never
    * existed.
    *
    * Setup-only: see [[pubFrames]].
    */
  private def publishFrame(
      base: Map[String, EntityState],
      rot: Int,
      ids: List[String] = tickEntities.toList
  ): Frame = {
    val moved = ids.map { id =>
      val prev = base(id)
      val next = prev.copy(
        state = if (rot % 2 == 0) "on" else "off",
        attributes = prev.attributes
          .updated("brightness", Json.fromInt(1 + (rot * 13) % 254))
      )
      StateChange.Moved(id, Some(prev), next)
    }
    Frame(
      moved,
      applied(base, moved)
    )
  }

  /** The first tick entity's `last_seen` moves, with the idle entities: the
    * keys are the store's own for what `signalled` reads.
    *
    * Setup-only: see [[pubFrames]].
    */
  private def unreadAttrFrame(
      base: Map[String, EntityState],
      rot: Int
  ): Frame = {
    val id = tickEntities.head
    val prev = base(id)
    val next = prev.copy(attributes =
      prev.attributes.updated("last_seen", Json.fromInt(rot + 1))
    )
    val read = StateChange.Moved(id, Some(prev), next)
    val idle = idleFrame(base, rot)
    val moved = read :: idle.changes
    val logged = moved.flatMap {
      case StateChange.Moved(_, previous, current) =>
        StateStore.moved(signalled.watched, previous, current, None)
      case _: StateChange.Removed => Nil
    }
    Frame(moved, applied(base, moved), Some(logged))
  }

  private def applied(
      base: Map[String, EntityState],
      changes: List[StateChange]
  ): Map[String, EntityState] =
    changes.foldLeft(base) { (m, c) =>
      c match {
        case StateChange.Moved(id, _, current) => m.updated(id, current)
        case StateChange.Removed(id, _)        => m - id
      }
    }

  private def rewound(
      states: Map[String, EntityState],
      changes: List[StateChange]
  ): Map[String, EntityState] =
    changes.foldLeft(states) { (m, c) =>
      c match {
        case StateChange.Moved(id, previous, _) =>
          previous.fold(m - id)(m.updated(id, _))
        case StateChange.Removed(id, previous) => m.updated(id, previous)
      }
    }

  /** `states` as the dashboard's step first publishes them, its sets, picks and
    * gates decided.
    */
  private def stepped(
      renderer: Renderer,
      states: Map[String, EntityState]
  ): Shared = renderer.shared(StoreState(states, 1L, SourceLog.empty))

  /** What one published frame costs a dashboard: its step ([[Renderer.step]]),
    * which decides every set, pick and gate of the dashboard's the frame
    * dirtied. How many decisions it logged, and one if anything read the frame.
    * The previous version's [[Shared]] is held between passes, as the step
    * holds it: a fresh renderer would price every set's first materialisation.
    */
  private def publishPass(renderer: Renderer, frame: Frame): Int = {
    val Frame(changes, states, _) = frame
    val prev = heldBy.getOrElse(
      renderer,
      renderer.shared(
        StoreState(
          rewound(states, changes),
          pubRot.toLong - 1L,
          SourceLog.empty
        )
      )
    )
    val log = logFor(renderer, frame.logged, pubRot.toLong)
    val stepped = renderer.step(
      prev,
      fh.view.runtime.Frame(
        changes,
        StoreState(states, pubRot.toLong, log),
        frame.logged
      )
    )
    val next = stepped.next
    heldBy(renderer) = next
    next.derived
      .since(next.version)
      .size + (if (stepped.read) 1 else 0)
  }

  /** The batch [[storeIngestDedup]] replays — the store's own seeded values, so
    * nothing in it can be a change.
    */
  private def dedupIngests: List[Ingest] =
    tickEntities.toList.map(id => Ingest.Replace(flipStates(id)))

  /** A frame of entities NO dashboard names — the house talking about itself.
    *
    * The ids are outside [[entityId]]'s range on purpose, so nothing in the
    * reverse index, no candidate list and no condition can match them. On a
    * real instance this is most of the traffic: 1070 entities exist and a
    * dashboard reads a few dozen.
    */
  private def idleFrame(base: Map[String, EntityState], rot: Int): Frame = {
    val moved = List.tabulate(TickEntities) { i =>
      val id = s"sensor.unwatched_$i"
      val next = EntityState(
        id,
        if (rot % 2 == 0) "on" else "off",
        Map("brightness" -> Json.fromInt(1 + (rot * 13) % 254)),
        lastUpdated = Some(BaseInstant.plusSeconds(rot.toLong + 1))
      )
      StateChange.Moved(id, Some(next.copy(state = "idle")), next)
    }
    Frame(
      moved,
      applied(base, moved)
    )
  }

  /** [[publish]] is only a step bench if the frame reaches the dashboard, and
    * [[publishSet]] a set bench if it decides a set. A frame reaching nothing
    * still runs and still reports a number.
    */
  private def checkPublishShape(): Unit = {
    val frame = pubFrames(1)
    if (publishPass(signalled, frame) == 0)
      sys.error("publish rang nobody: the source index found nothing")
    val _ = publishPass(set, frame)
    if (heldBy(set).here.decided.dirtiedBy(frame.logged).sets.isEmpty)
      sys.error("publishSet decided no set")
  }

  /** The same pull when the movement is in the BYTES — a `friendly_name`
    * change, which no slot carries as a signal — so every candidate really is a
    * morph and nothing is suppressed.
    *
    * Against [[resumeSignals]] this is what ADR 0017 buys on the live path,
    * measured where its argument actually lives. ([[pageSignals]] against
    * [[page]] prices signal slots on a FIRST PAINT, which is the case ADR 0017
    * is not about and where it is a straight cost.)
    */
  @Benchmark
  def resumeMorphs(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(signalled, heldAfterPaint, byteTick(wireRot), 1)
    )
  }

  /** [[resumeMorphs]] fanned to [[WireClients]]: the tick the render cache's
    * sharing is for, since every client really needs the new bytes.
    */
  @Benchmark
  def resumeMorphsFanout(bh: Blackhole): Unit = {
    wireRot += 1
    bh.consume(
      pull(
        signalled,
        heldAfterPaint,
        byteTick(wireRot),
        WireClients
      )
    )
  }

  /** One doorbell ring, `clients` sessions — the real shape of a tick. Each
    * client reads the tick's [[TickEntities]] off the source log against its
    * own `holds`, which is what makes the suppression decision per client.
    *
    * '''The cache is the slug's and OUTLIVES the op''', because in production
    * it does: `LiveSlug.cache` is created once and every tick reads it. A
    * `RenderCache.create` per op — which this did at first — makes every node
    * of every tick a cold miss, so it prices a render the running server would
    * often not do, and it hides the one thing worth knowing here (whether a
    * signals tick moves the cache key). It also made `resumeSignals` and
    * `resumeMorphs` come out the same, which is what sent us looking.
    */
  private def pull(
      renderer: Renderer,
      held: Map[Ix, Held],
      moved: Map[String, EntityState],
      clients: Int,
      changed: Vector[String] = tickEntities,
      keyed: String => List[SourceKey] = id => List(SourceKey.Entity(id)),
      snapshot: (Renderer, Map[String, EntityState]) => Shared = stepped(_, _)
  ): List[List[Addressed]] = {
    val keys = changed.toList.flatMap(keyed)
    // One per version, as the step publishes it to every session.
    val shared = snapshot(renderer, moved)
    (1 to clients).toList
      .traverse { _ =>
        Patches.resume(
          renderer,
          liveCache,
          keys,
          held,
          shared,
          _ => IO.pure(FetchSnapshot.empty),
          _ => IO.pure(FetchSnapshot.empty),
          viewerOf(Map.empty),
          Reached(0L, 0L)
        )
      }
      .unsafeRunSync()
  }

  /** What the store logs for a [[signalTick]]: the fields that moved. */
  private def signalKeys(id: String): List[SourceKey] =
    List(
      SourceKey.Field(id, Field.State),
      SourceKey.Field(id, Field.Attr("brightness"))
    )

  /** A tick that moves ONLY what signal slots read (`brightness`, and the state
    * word), so the patch form is byte-identical and the morph is suppressed.
    */
  private def signalTick(rot: Int): Map[String, EntityState] =
    signalTick(rot, Map.empty)

  private def signalTick(
      rot: Int,
      rest: Map[String, Json]
  ): Map[String, EntityState] =
    tickEntities.zipWithIndex.foldLeft(st) { case (acc, (e, i)) =>
      acc.updated(
        e,
        EntityState(
          e,
          if ((rot + i) % 2 == 0) "on" else "off",
          rest ++ Map(
            // UNCHANGED: this is the only attribute the bytes carry.
            "friendly_name" -> Json.fromString(s"Tile number $i"),
            "brightness" -> Json.fromInt(1 + (rot * 7 + i * 13) % 254),
            "unit_of_measurement" -> Json.fromString("lx")
          )
        )
      )
    }

  /** A tick that moves the NAME, which no slot carries as a signal — so every
    * candidate's bytes really move and every morph is sent.
    */
  private def byteTick(rot: Int): Map[String, EntityState] =
    tickEntities.zipWithIndex.foldLeft(st) { case (acc, (e, i)) =>
      acc.updated(
        e,
        EntityState(
          e,
          "on",
          Map(
            "friendly_name" -> Json.fromString(s"Tile $rot number $i"),
            "brightness" -> Json.fromInt(128),
            "unit_of_measurement" -> Json.fromString("lx")
          )
        )
      )
    }

  /** '''What thread C's pre-check would COST''', for the tick's twenty nodes.
    *
    * The check resolves only the slots that travel as BYTES and compares them
    * to what the cache entry was built from. On the shipped `entityCard` that
    * is exactly one slot — the name, a guarded attr read through the production
    * dispatch ([[RenderBench.runProbe]], ADR 0028's fast tier, no engine). The
    * signal slots are NOT in it: they are resolved on a signals tick
    * regardless, to fill the frame.
    *
    * Against [[tickRender]] — the render this replaces, same twenty nodes —
    * this is the whole trade, and it is the number that says whether thread C
    * is worth building. It deliberately does NOT go through the (private)
    * `Resolved` seam: a pre-check that built the full `Resolved` would resolve
    * every slot and give most of the saving back, which is exactly the risk
    * worth pricing before writing any of it.
    */
  @Benchmark
  def byteSlotResolve(bh: Blackhole): Unit = {
    val moved = signalTick(wireRot)
    var i = 0
    while (i < tickEntities.size) {
      val e = moved(tickEntities(i))
      bh.consume(runProbe(NameSlot, e))
      i += 1
    }
  }

  /** The render [[byteSlotResolve]] would replace: a cache-missing
    * `renderIndependently` for the same twenty nodes, which is what a signals
    * tick pays today per client for every node it then suppresses.
    *
    * [[wireTick]] is the same call at three nodes; this one is sized to the
    * tick so the two halves of the trade are directly comparable.
    */
  @Benchmark
  def tickRender(bh: Blackhole): Unit = {
    // One version for every node, as a pull reads it.
    val shared = Shared.of(signalTick(wireRot))
    val viewing = Viewing(FetchSnapshot.empty)
    tickNodeIds.foreach(id =>
      bh.consume(signalled.renderIndependently(id, shared, viewing))
    )
  }

  /** '''The tick that decides it, unshared.''' The COMMON value tick on a
    * signal-slot dashboard: one entity moved, its byte-slot values stood still,
    * so no morph goes out — just a `datastar-patch-signals` frame carrying the
    * two signal entries, with the cursor merged into it by [[Patches.encode]]
    * (adjacent signal frames join, which is every batch nothing separates).
    *
    * Every client is owed the SAME values, which is the case sharing is about
    * and the case [[wire]] deliberately is not: ten tabs on one dashboard, the
    * same tab selected. The cursor is the same for all of them too — it names
    * the version the doorbell rang at, not anything per-client. So all
    * [[WireClients]] frames here are byte-identical and the whole encode is
    * duplicated work.
    *
    * Against [[wireCommonShared]] this is the ceiling on what minting the frame
    * once per slug could buy. Measured, `-f 2 -wi 5 -i 5`, ten clients:
    *
    * {{{
    * wireCommon        32.459 ± 3.372 us/op   each client encodes
    * wireCommonShared   3.140 ± 0.459 us/op   encoded once, ten reuse
    * wireTick          18.368 ± 2.022 us/op   the slug-shared render
    * }}}
    *
    * 10.3x, and linear in the client count — 3.2 us per encode, ten of them —
    * which says the per-client cost on this path is ENTIRELY the encode.
    * Nothing else is in it. The 29 us of duplicated work is more than the whole
    * slug-shared render of the same tick, and it grows with every open tab
    * while the render does not.
    */
  @Benchmark
  def wireCommon(bh: Blackhole): Unit = {
    val eid = entityId(wireRot % Leaves)
    var c = 0
    while (c < WireClients) {
      Patches.encode(commonTick(eid)).foreach(e => bh.consume(e.bytes))
      c += 1
    }
    wireRot += 1
  }

  /** '''The same tick, shared.''' One encode for the slug; every client is
    * handed the frame already in hand.
    *
    * The gap against [[wireCommon]] is what a per-slug frame memo could save,
    * MINUS the lookup such a memo would cost per client — which this does not
    * model, so the real saving is smaller than the gap. Read it as an upper
    * bound: if the bound is not worth having, the memo certainly is not.
    */
  @Benchmark
  def wireCommonShared(bh: Blackhole): Unit = {
    val eid = entityId(wireRot % Leaves)
    val shared = Patches.encode(commonTick(eid))
    var c = 0
    while (c < WireClients) {
      shared.foreach(e => bh.consume(e.bytes))
      c += 1
    }
    wireRot += 1
  }

  /** One client's patches for the common tick — built fresh per call, because
    * `Patches.resume` builds them fresh per session and the point of the pair
    * above is which half of that survives sharing.
    */
  private def commonTick(eid: String): List[Addressed] =
    List(
      Addressed(
        Patch.Signals(
          Map(
            SignalId.derived(s"_e.$eid.state") -> Json.fromString("on"),
            SignalId.derived(s"_e.$eid.style.background") ->
              Json.fromString("#ffb46b")
          )
        )
      ),
      Addressed(
        Patch.Signals(
          Map(SignalId.derived("_v.store") -> Json.fromLong(wireRot.toLong))
        )
      )
    )

  /** The RENDER half of the same tick: one node's patch bytes against a state
    * snapshot the tick just moved — a cache-missing `renderIndependently`,
    * which is what a live tick renders per slug when the entity actually
    * changed.
    *
    * Against [[wire]] this prices the whole per-tick budget: the render is the
    * slug-shared half, the wire the per-connection half.
    */
  @Benchmark
  def wireTick(bh: Blackhole): Unit = {
    val rot = wireRot % Leaves
    val eid = entityId(rot)
    val moved = st.updated(
      eid,
      EntityState(
        eid,
        if (rot % 2 == 0) "on" else "off",
        Map(
          "friendly_name" -> Json.fromString(s"Tile number $rot"),
          "brightness" -> Json.fromInt(rot * 13 % 254),
          "unit_of_measurement" -> Json.fromString("lx")
        )
      )
    )
    wireNodeIds.foreach { id =>
      bh.consume(
        signalled.renderIndependently(
          id,
          Shared.of(moved),
          Viewing(FetchSnapshot.empty)
        )
      )
    }
    wireRot += 1
  }

  /** A version the renderer already holds, asked again: what each resume and
    * each send pays before it reads anything (`Server`).
    */
  @Benchmark
  def sharedHeld(bh: Blackhole): Unit =
    bh.consume(signalled.shared(heldStore))
}

object RenderBench {

  /** One frame as the feed delivers it: the changes, and the states they leave
    * behind. Paired because a pass needs both and they must agree.
    */
  final case class Frame(
      changes: List[StateChange],
      states: Map[String, EntityState],
      // What the store would have logged; none: every changed entity.
      keys: Option[List[SourceKey]] = None
  ) {
    // Once per frame, not in the measured call: built per pass it was ~850
    // B/op of the bench's own.
    lazy val logged: List[SourceKey] =
      keys.getOrElse(changes.map(c => SourceKey.Entity(c.entityId)))
  }

  /** A discard that still counts, so the walk's bytes cannot be optimised away.
    *
    * `OutputStream.nullOutputStream()` would discard them, but it gives nothing
    * to hand a `Blackhole` — and a page whose bytes provably go nowhere is a
    * page the JIT may decline to produce.
    */
  final class CountingOutputStream extends java.io.OutputStream {
    var count: Long = 0L
    override def write(b: Int): Unit = count += 1
    override def write(b: Array[Byte], off: Int, len: Int): Unit = count += len
  }

  /** 200 leaves — the "big page" #213 measured, so the numbers are comparable
    * to the ones already recorded on issue #130.
    */
  final val Leaves = 200

  /** What every member of [[resumeEveryMember]]'s set reads alike. */
  final val SharedEntity = "sun.sun"

  /** Open connections the [[RenderBench.wire]] tick fans to — a house with ten
    * tabs open. The per-client cost multiplies by exactly this.
    */
  final val WireClients = 10

  /** Entities one tick moves. A real `state_changed` burst is a handful, not
    * the whole house: a light group answering one tap, a few sensors on the
    * same poll. Twenty of two hundred leaves.
    */
  final val TickEntities = 20

  /** [[publishManySets]]'s sets: ten candidates each, so a tick spans two. */
  final val ManySets = 20

  /** [[RenderBench.leaderRow]]'s pills, and the candidates they lead. */
  final val Pills = 10

  /** Lit first, then brightest: a condition key and a value key. */
  lazy val LitBrightest: List[SortTerm] = List(
    SortTerm(Conds.cmp("state", Op.Eq, Json.fromString("on"))),
    SortTerm(Conds.prop("attr:brightness"), SortTerm.Dir.Desc)
  )

  /** The shipped `entityCard`'s one BYTE slot. Every other slot on it is either
    * a literal or travels as a signal, which is precisely why one slot is what
    * re-admits the entity to the cache key (ADR 0012).
    *
    * Modelled as the secondary line's guarded attr read — one attribute lookup,
    * the cost class the pre-check pays. It was `AttrOrId("friendly_name")`,
    * which is wrong twice: nothing in the library ever called that shape, and
    * the shipped card does not read the name live at all — `slot.labelSlot`
    * bakes `friendly_name ?? entity_id` as a LITERAL off the dump. Whether the
    * pre-check therefore has any transform to resolve on that card is a
    * question for ADR 0012, not something this benchmark should answer by
    * modelling a slot the card does not have.
    */
  final val NameSlot: Probe = Probe(Part.Attr("friendly_name"))
  final val StateRead: Probe = Probe(Part.State)
  final val BrightnessRead: Probe = Probe(Part.Attr("brightness"))

  /** A read and its format steps, without the engine. */
  /** A slot's read and format steps, composed once as the renderer composes
    * one, its operands read off the same entity.
    */
  final case class Probe(part: Part, steps: Step.Simple*):
    val run: EntityState => Any =
      steps.foldLeft[EntityState => Any](e => Steps.read(part, e)) {
        (prev, f) =>
          val ops = Step.operands(f).map(operand)
          val a = ops.lift(0).getOrElse(absent)
          val b = ops.lift(1).getOrElse(absent)
          e => Steps.formatWith(f, prev(e), a(e), b(e))
      }

  private val absent: EntityState => Any = _ => null
  private def operand(v: Value): EntityState => Any = v match
    case Value.Literal(l) =>
      val c = l.raw
      _ => c
    case Value.Entity(_, part, _, _) => e => Steps.read(part, e)
    case _                           => _ => ""

  private val unit = Part.Attr("unit_of_measurement")
  private def text(s: String): Value.Operand = Value.Literal(Lit.Text(s))
  private def real(d: Double): Value.Operand = Value.Literal(Lit.Real(d))

  def runProbe(p: Probe, e: EntityState): String = Steps.text(p.run(e))

  /** Distinct entities behind [[RenderBench.pageShared]]'s leaves. */
  final val Distinct = 40

  // The transform shapes the shipped components use today, in the exact CEL
  // bytes they ship (single-sourced from [[CelShapes]]).
  final val TransformName = CelShapes.TransformName
  final val TransformUnit = CelShapes.TransformUnit
  final val TransformFill = CelShapes.TransformFill
  final val TransformPercent = CelShapes.TransformPercent
  final val TransformFillColor = CelShapes.TransformFillColor
  final val TransformAttrLines = CelShapes.TransformAttrLines
  final val TransformComplex = CelShapes.TransformComplex

  /** [[TransformFillColor]] with its kelvin range read from inputs, so its
    * program is typed against named values ([[RenderBench.pageValued]]).
    */
  final val TransformFillColorValued =
    TransformFillColor.replace("2000.0", "lo").replace("4500.0", "span")
  final val FillColorInputs: Map[String, ValueExpr] =
    Map(
      "lo" -> ValueExpr(real(2000.0)),
      "span" -> ValueExpr(real(4500.0))
    )

  /** A tap's action as the builder bakes it for one entity (ADR 0016): a
    * build-time literal per entity, so the card's action hole stays filled but
    * no engine runs for it.
    */
  def actionLiteral(i: Int, distinct: Int): String =
    s"@post('sse/action/light/toggle/${entityId(i % distinct)}')"

  def entityId(i: Int): String = s"light.tile_$i"

  /** An entity card shaped like the shipped ones: icon, name, state, a fill bar
    * and a tap target. The `.bind` holes render empty for a slot that is not a
    * signal slot, so ONE card set serves both dashboards and `signals` moves
    * only on the slot — which is what keeps [[RenderBench.page]] and
    * [[RenderBench.pageSignals]] a comparison of one variable.
    */
  def cards: Map[String, CardDef] = Sets.cards ++ Map(
    "entity" -> TestCard(
      template = """<div class="fh-entity {{cls}}">""" +
        """<i class="fh-icon">{{icon}}</i>""" +
        """<div class="fh-body"><span class="fh-name">{{name}}</span>""" +
        """<span class="fh-state" {{{state.bind}}}>{{state}}</span>""" +
        """<div class="fh-bar" {{{fill.bind}}}></div>""" +
        """<span class="fh-fillcolor" {{{fillColor.bind}}}></span>""" +
        """<button data-on-click="{{{action}}}" class="fh-tap">go</button>""" +
        """</div>"""
    ),
    "col" -> TestCard(
      template = """<div class="fh-col">{{{children}}}</div>""",
      regions = Set("children")
    )
  )

  /** @param signalOnly
    *   hold the NAME as a literal, so no byte slot reads the entity. Not a
    *   shipped shape — the shipped card's name reads `friendly_name` — but the
    *   difference is what one byte-reading slot costs, which is what
    *   [[RenderBench.resumeSignalsPure]] prices.
    * @param valued
    *   the fill colour reads inputs ([[TransformFillColorValued]]).
    */
  def leaf(
      signals: Boolean,
      distinct: Int = Int.MaxValue,
      signalOnly: Boolean = false,
      valued: Boolean = false,
      nameWhile: Option[ValueExpr] = None
  )(
      i: Int
  ): LayoutNode.Component = {
    // Pkl names the card's entity on every reading of it.
    val subject = Some(entityId(i % distinct))
    LayoutNode.Component(
      "entity",
      Slots.values(
        Map(
          "entity_id" -> TemplateSlot(
            ValueExpr.literal(entityId(i % distinct))
          ),
          "cls" -> TemplateSlot(ValueExpr.literal("fh-tile")),
          // Literal now (entity.pkl): the entity's icon is a registry fact.
          "icon" -> TemplateSlot(ValueExpr.literal("mdi:lightbulb")),
          "name" -> TemplateSlot(
            if (signalOnly) ValueExpr.literal(s"Tile number $i")
            else
              // Opted in (ADR 0028) — see [[NameSlot]] on what this models and
              // what the shipped card actually does.
              ValueExpr(Value.Entity(subject, Part.Attr("friendly_name"))),
            valueWhile = nameWhile
          ),
          "state" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject),
              List(
                Step.WithUnit(
                  Value.Entity(subject, Part.Attr("unit_of_measurement"))
                )
              )
            ),
            signal = Option.when(signals)(SignalBind.Text)
          ),
          "fill" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject, part = Part.Attr("brightness")),
              List(
                Step.Fill(
                  Value.Literal(Lit.Real(1.0)),
                  Value.Literal(Lit.Real(255.0))
                )
              )
            ),
            signal = Option.when(signals)(SignalBind.Style("--_end"))
          ),
          "fillColor" -> TemplateSlot(
            ValueExpr(
              Value.Entity(subject, Part.Whole),
              List(
                Step.Cel(
                  if (valued) TransformFillColorValued else TransformFillColor
                )
              )
            ),
            signal = Option.when(signals)(SignalBind.Style("background"))
          ),
          // Every dashboard has action slots, and ADR 0016 made them build-time
          // literals; leaving the hole out would not match a shipped card.
          "action" -> TemplateSlot(
            ValueExpr.literal(actionLiteral(i, distinct)),
            `type` = SlotType.TextRaw
          )
        )
      ),
      inputs = if (valued) FillColorInputs else Map.empty
    )
  }

  /** `leaves` leaves under columns of `branching` children each, stacked until
    * one root remains.
    *
    * Branching, not depth, is the knob, and that is what makes the sweep
    * honest: a narrow tree is a DEEP one, and its containers — one per
    * `branching` nodes per level — are the nodes whose bytes composition
    * copies. Fixing the leaf count and squeezing `branching` holds the real
    * work still while multiplying the copying, which is the only way to see the
    * copying by itself.
    */
  def tree(
      leaves: Int,
      branching: Int,
      signals: Boolean = true,
      distinct: Int = Int.MaxValue,
      signalOnly: Boolean = false,
      valued: Boolean = false
  ): LayoutNode = {
    def stack(items: List[LayoutNode]): LayoutNode =
      if (items.sizeIs == 1) items.head
      else
        stack(
          items
            .grouped(math.max(2, branching))
            .map(g => LayoutNode.Component("col", slots = Slots.kids(g*)))
            .toList
        )
    stack(List.tabulate(leaves)(leaf(signals, distinct, signalOnly, valued)))
  }

  def popupId(i: Int): String = s"info_$i"

  val PopupsKey: VarKey = VarKey(Dashboard.PageRootId, "popups")

  /** [[tree]] in a page card whose `popups` holds a more-info per leaf, as
    * `components/popup.pkl` collects them: a match over the page's `popups`,
    * each case its entity's card and a second card of it, the shape
    * `moreInfoBody` holds.
    */
  def popupsDash(leaves: Int): Dashboard = {
    val page = TestPage.around(Dashboard(cards, tree(leaves, 4)))
    val host = LayoutNode.Component(
      "page_popups",
      Map(
        LayoutNode.DefaultRegion -> Slot.Nodes(
          Fill.Nodes(
            DashboardBuilders.chosenBy(
              "popups",
              List
                .tabulate(leaves)(i =>
                  popupId(i) -> List[LayoutNode](
                    LayoutNode.Component(
                      "col",
                      slots =
                        Slots.kids(leaf(signals = true)(i), leaf(false)(i)),
                      id = Some(popupId(i))
                    )
                  )
                )
                .toMap
            )
          )
        )
      ),
      id = Some("popups")
    )
    page.copy(card = page.card match
      case c: LayoutNode.Component =>
        c.copy(
          slots = c.slots.updated(
            "popups",
            Slot.Nodes(Fill.Nodes(Choice.Fixed(List(host))))
          ),
          vars = List(Dashboard.Declaration("popups", None, inHistory = true))
        ))
  }

  /** Leaves in EACH branch of the flip fixture. Smaller than [[Leaves]] on
    * purpose: a state group holds a section of a dashboard, not the whole page,
    * and the number that matters for a fill is what one host contains.
    */
  final val FlipLeaves = 20

  /** The entity whose state chooses the branch — an alarm, the shipped shape
    * for a pick over state.
    */
  final val FlipEntity = "alarm.house"

  /** A choice over state under the root column: an `ifhost` whose one region
    * holds whichever branch the state picks, each branch a real subtree of
    * [[FlipLeaves]] entity cards.
    *
    * This is the fixture the FILL benches need and nothing else here had — the
    * page benches are one tree with no picks in it, so a wholesale host
    * re-supply was unmeasured (issue #224).
    */
  def flipDash(signals: Boolean = true): Dashboard =
    Dashboard(
      cards = cards + ("ifhost" -> TestCard(
        template = """{{{branch}}}""",
        regions = Set("branch")
      )),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          LayoutNode.Component(
            "ifhost",
            Map(
              "branch" -> Slots.iff(
                Conds.cmp(
                  "state",
                  Op.Eq,
                  Json.fromString("armed"),
                  entity = Some(FlipEntity)
                ),
                tree(FlipLeaves, 4, signals),
                Some(tree(FlipLeaves, 4, signals))
              )
            )
          )
        )
      )
    )

  /** The host of the two branches is the root column's only child, so its id is
    * `c_0` by the same derivation every other node here uses; the branches are
    * its `branch` slot's nodes, `c_0_branch_0` and the otherwise [[FlipElse]].
    */
  final val FlipContainer: NodeId = NodeId.derived("c_0")
  final val FlipElse: NodeId = NodeId.derived("c_0_branch_1")

  /** The same leaves, as one candidate set: every entity a candidate, each with
    * a single clause rendering the same card. Unguarded, membership is total,
    * so this measures the RENDER path rather than predicate evaluation.
    */
  def setTree(
      leaves: Int,
      signals: Boolean = true,
      orderBy: List[SortTerm] = Nil,
      guard: Option[ValueExpr] = None,
      nameWhile: Option[ValueExpr] = None
  ): LayoutNode =
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List.tabulate(leaves)(entityId),
          orderBy = orderBy,
          members = List
            .tabulate(leaves)(i =>
              entityId(i) -> Sets.Member(
                List(
                  Sets.Clause(guard, leaf(signals, nameWhile = nameWhile)(i))
                )
              )
            )
            .toMap
        )
      )
    )

  /** A guard every candidate passes, reading the member, or `of` when named:
    * equal on every candidate either way, as a `where` lands.
    */
  def availableGuard(of: Option[String]): ValueExpr =
    ValueExpr(
      Value.Entity(of, Part.State),
      List(Step.Compare(Op.Ne, Value.Literal(Lit.Text("unavailable"))))
    )

  /** [[setTree]] with every clause a column of two signal-less leaves. */
  def tileSetTree(leaves: Int): LayoutNode =
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List.tabulate(leaves)(entityId),
          members = List
            .tabulate(leaves)(i =>
              entityId(i) -> Sets.Member(
                List(
                  Sets.Clause(node =
                    LayoutNode.Component(
                      "col",
                      slots = Slots.kids(leaf(false)(i), leaf(false)(i))
                    )
                  )
                )
              )
            )
            .toMap
        )
      )
    )

  /** [[tileSetTree]] with two clauses per member, `on` and otherwise, each its
    * own column of two leaves: the shape a "lit lights first" tile has.
    */
  def clauseSetTree(leaves: Int): LayoutNode = {
    def tile(i: Int) =
      LayoutNode.Component(
        "col",
        slots = Slots.kids(leaf(true)(i), leaf(false)(i))
      )
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List.tabulate(leaves)(entityId),
          members = List
            .tabulate(leaves)(i =>
              entityId(i) -> Sets.Member(
                List(
                  Sets.Clause(
                    when = Some(
                      Conds.cmp("state", Op.Eq, Json.fromString("on"))
                    ),
                    node = tile(i)
                  ),
                  Sets.Clause(node = tile(i))
                )
              )
            )
            .toMap
        )
      )
    )
  }

  /** [[setTree]]'s leaves as [[ManySets]] sibling sets, in candidate order. */
  def manySetsTree(leaves: Int): LayoutNode =
    LayoutNode.Component(
      "col",
      slots = Slots.kids(
        List
          .tabulate(leaves)(identity)
          .grouped(leaves / ManySets)
          .toList
          .map(is =>
            Sets.node(
              candidates = is.map(entityId),
              members = is
                .map(i =>
                  entityId(i) -> Sets.Member(
                    List(Sets.Clause(node = leaf(true)(i)))
                  )
                )
                .toMap
            )
          )*
      )
    )

  /** Lights in each panel of [[viewerDash]], and the few outside the tabs. */
  final val ViewerPanelLeaves = 20
  final val ViewerSetLights = 4
  final val ViewerSetFirst = 2 * ViewerPanelLeaves + 6
  final val ViewerGateLight = ViewerSetFirst + ViewerSetLights
  final val ViewerEntities = ViewerGateLight + 1

  /** The light the mixed If of [[viewerDash]] reads, toggled by every
    * [[viewerPull]] op.
    */
  final val ViewerIfLight = 2 * ViewerPanelLeaves + 5

  val ViewerMode: VarKey = VarKey(NodeId.derived("viewers"), "mode")

  /** One session on a tab: what `Server.renderPage` records for it. */
  final case class ViewerSession(
      tab: String,
      env: VarEnv,
      holds: Map[Ix, Held],
      decisions: SessionDecisions
  )

  def viewerSession(
      renderer: Renderer,
      states: Map[String, EntityState],
      tab: String
  ): ViewerSession = {
    val env = renderer.vars.env(Map(ViewerMode -> tab))
    val shared = Shared.of(states)
    // Under the renderer's stamp, as `Renderer.viewer` makes it: unstamped,
    // the first pull would drop every decision.
    val viewer = new Viewer(
      env,
      renderer.held(SessionDecisions.none, SourceLog.empty, shared)
    )
    val holds = renderer.renderPageHolds(
      Sink.buffer(renderer.pageBytesHint),
      shared.viewing(viewer),
      Viewing(FetchSnapshot.of(Map.empty, env))
    )
    ViewerSession(tab, env, holds, viewer.result)
  }

  /** A tab bar over the node variable `mode`, as `c.chooser(c.select(mode))`
    * lowers to: two buttons choosing it, and a pick over it holding a panel per
    * value. Entities are disjoint per panel, and five lights sit outside. Below
    * them an If over `mode == "a"`, else a light being on, which is decided per
    * viewer.
    */
  def viewerDash(): Dashboard = {
    def panel(from: Int) =
      LayoutNode.Component(
        "col",
        slots = Slots.kids(
          List.tabulate(ViewerPanelLeaves)(j => leaf(true)(from + j))*
        )
      )
    def outside(j: Int) = leaf(true)(2 * ViewerPanelLeaves + j)
    Dashboard(
      cards = cards ++ Map(
        "ifhost" -> TestCard("""{{{branch}}}""", regions = Set("branch")),
        DashboardBuilders.ChoiceCard -> DashboardBuilders.choiceCard
      ),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          (List(outside(0), outside(1), outside(2)) ++
            DashboardBuilders.choices("mode", "a", "b") ++
            List(
              LayoutNode.Component(
                "ifhost",
                Map(
                  "branch" -> Slots.byVar(
                    "mode",
                    List("a" -> panel(0), "b" -> panel(ViewerPanelLeaves))
                  )
                )
              ),
              // `mode == "a"`, else the light on, else nothing: a tab-`a`
              // viewer's case never moves, a tab-`b` one's does with the light.
              LayoutNode.Component(
                "ifhost",
                Map(
                  "branch" -> Slots.chosen(
                    ValueExpr(
                      Value.List(
                        ValueType.Bool,
                        List(
                          ValueExpr(
                            Value.Var("mode"),
                            List(
                              Step.Compare(Op.Eq, Value.Literal(Lit.Text("a")))
                            )
                          ),
                          Conds.cmp(
                            "state",
                            Op.Eq,
                            Json.fromString("on"),
                            entity = Some(entityId(ViewerIfLight))
                          )
                        )
                      ),
                      List(Step.IndexOfTrue)
                    ),
                    List(
                      Lit.Whole(0) -> LayoutNode.Component("col"),
                      Lit.Whole(1) -> leaf(true)(ViewerIfLight)
                    )
                  )
                )
              ),
              // `mode == "a"` or lit: tab `a` keeps every member, tab `b` the
              // lit ones.
              Sets.node(
                candidates = List.tabulate(ViewerSetLights)(i =>
                  entityId(ViewerSetFirst + i)
                ),
                members = List
                  .tabulate(ViewerSetLights)(i =>
                    entityId(ViewerSetFirst + i) -> Sets.Member(
                      List(
                        Sets.Clause(
                          Some(
                            ValueExpr(
                              Value.List(
                                ValueType.Bool,
                                List(
                                  ValueExpr(
                                    Value.Var("mode"),
                                    List(
                                      Step.Compare(
                                        Op.Eq,
                                        Value.Literal(Lit.Text("a"))
                                      )
                                    )
                                  ),
                                  Conds.cmp(
                                    "state",
                                    Op.Eq,
                                    Json.fromString("on")
                                  )
                                )
                              ),
                              List(Step.AnyOf)
                            )
                          ),
                          leaf(true)(ViewerSetFirst + i)
                        )
                      )
                    )
                  )
                  .toMap
              ),
              // Named only while `mode == "b"`: tab `a` gets it empty.
              leaf(
                true,
                nameWhile = Some(
                  ValueExpr(
                    Value.Var("mode"),
                    List(Step.Compare(Op.Eq, Value.Literal(Lit.Text("b"))))
                  )
                )
              )(ViewerGateLight),
              outside(3),
              outside(4)
            ))*
        ),
        id = Some("viewers"),
        vars = DashboardBuilders.declared("mode" -> "a")
      )
    )
  }

  def windowId(i: Int): String = s"binary_sensor.window_$i"

  /** [[setTree]], each member a column of its leaf and an If on its window:
    * `then` a second card of its light, `else` an empty column.
    */
  def ifSetDash(leaves: Int): Dashboard =
    Dashboard(
      cards + ("ifhost" -> TestCard(
        template = """{{{branch}}}""",
        regions = Set("branch")
      )),
      LayoutNode.Component(
        "col",
        slots = Slots.kids(
          Sets.node(
            candidates = List.tabulate(leaves)(entityId),
            members = List
              .tabulate(leaves)(i =>
                entityId(i) -> Sets.Member(
                  List(
                    Sets.Clause(node =
                      LayoutNode.Component(
                        "col",
                        slots = Slots.kids(
                          leaf(true)(i),
                          LayoutNode.Component(
                            "ifhost",
                            Map(
                              "branch" -> Slots.iff(
                                Conds.cmp(
                                  "state",
                                  Op.Eq,
                                  Json.fromString("on"),
                                  entity = Some(windowId(i))
                                ),
                                leaf(true)(i),
                                Some(LayoutNode.Component("col"))
                              )
                            )
                          )
                        )
                      )
                    )
                  )
                )
              )
              .toMap
          )
        )
      )
    )

  /** Every fixture state carries one, because a real feed always does (measured
    * against the live instance: 0 of 1070 entities without a `last_updated`). A
    * store fixture without them takes paths production never takes —
    * `EntityState.stale` short-circuits on the timestamp, so a `Replace` that
    * has none reaches a dedup it would otherwise never see.
    */
  final val BaseInstant: java.time.Instant =
    java.time.Instant.parse("2026-09-04T06:00:00Z")

  /** The rest of what a Hue colour bulb reports, beside [[states]]' own. */
  final val LightAttributes: Map[String, Json] = Map(
    "min_color_temp_kelvin" -> Json.fromInt(2000),
    "max_color_temp_kelvin" -> Json.fromInt(6535),
    "min_mireds" -> Json.fromInt(153),
    "max_mireds" -> Json.fromInt(500),
    "effect_list" -> Json.arr(
      List("None", "candle", "fire", "prism", "sparkle", "opal", "glisten")
        .map(Json.fromString)*
    ),
    "supported_color_modes" ->
      Json.arr(Json.fromString("color_temp"), Json.fromString("xy")),
    "color_mode" -> Json.fromString("xy"),
    "hs_color" -> Json.arr(Json.fromDoubleOrNull(30.5), Json.fromInt(80)),
    "xy_color" ->
      Json.arr(Json.fromDoubleOrNull(0.55), Json.fromDoubleOrNull(0.4)),
    "effect" -> Json.fromString("None"),
    "mode" -> Json.fromString("normal"),
    "dynamics" -> Json.fromString("none"),
    "supported_features" -> Json.fromInt(44)
  )

  def states(leaves: Int): Map[String, EntityState] =
    List
      .tabulate(leaves) { i =>
        entityId(i) -> EntityState(
          entityId(i),
          if (i % 3 == 0) "off" else "on",
          lastUpdated = Some(BaseInstant),
          attributes = Map(
            "friendly_name" -> Json.fromString(s"Tile number $i"),
            "brightness" -> Json.fromInt(1 + (i * 7) % 254),
            "unit_of_measurement" -> Json.fromString("lx"),
            // Half the cards take the rgb_color branch of the fill colour, the
            // rest the kelvin-ramp/null branch, like a real house's mix.
            "rgb_color" -> Json.arr(
              List(i % 256, (i * 3) % 256, (i * 5) % 256).map(Json.fromInt)*
            ),
            "color_temp_kelvin" -> Json.fromInt(2000 + (i * 97) % 4500)
          )
        )
      }
      .toMap
}
