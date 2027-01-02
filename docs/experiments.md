# Experiments

Measurements and spikes whose answer was "don't build it", kept so they are not rerun from
scratch. Each entry has the question, how it was measured, the numbers and the verdict, and what
would make it worth asking again. An experiment that led to a change belongs in that change's PR
or ADR, not here. The section below is the exception: how to measure, learned the hard way.

## Before measuring

- An `alloc.rate.norm` change in code the diff never runs is usually the JIT, not an allocation:
  rerun both sides with `-jvmArgsAppend -XX:-DoEscapeAnalysis`. Equal numbers there mean nothing
  new is allocated (#657: `publishIdle` +640 B and `pageSetPlain` +14 KB were this).
- Pass JFR as `-jvmArgsAppend -XX:StartFlightRecording=settings=…,filename=…`, not
  `-prof jfr:a;b`: sbt reads the `;` as a command separator and drops the benchmark filter.
  The same trap takes the async profiler's options; quoted inside the sbt command they survive:
  `sbt 'benchmarks/Jmh/run -prof "async:libPath=…;event=alloc;output=collapsed;dir=…" …'`.
  Its alloc profile also counts a `Level.Invocation` setup (`ValidateBench`'s decode, ~24%).

- The entries name `RenderBench`, which was split by topic into `PageBench`, `PullBench`,
  `PublishBench`, `ValueBench`, `ViewerBench`, `WireBench` and `StoreBench`. A bench whose question an
  entry answers is gone from them, and `git log -S<name>` finds it.

Recorded elsewhere:

- [`datastar-vs-htmx.md`](datastar-vs-htmx.md): stay on Datastar (#149).
- Draft PR #328: one rendering shared by many entities, concluded not to build (#108).
- Draft PR #371: Pkl never runs compiled; native-packager works on sbt 2.
- Draft PR #163: Nickel as the authoring language.

## Fixed-size collections for the renderer's indexes and a session's holds

2026-10-22, main at 0f013206. **Not worth doing.**

**Question.** Would arrays or presized maps, in place of `List` and `Map`, cut memory where a
collection's size is known when it is built? The candidates were the static indexes a renderer
builds once (`MemberGraph`, `NodeAncestry`, `PickGraph`, `allIndexed`) and the per-session
`holds`.

**How.** A throwaway `object` in `modules/benchmarks` (package `fh.view.runtime`) ran
`new RenderBench().setup()` and read its fixtures by reflection. JOL 0.17 (`jol-core`, already in
the coursier cache) was called by reflection, so it was not a dependency, and gave each object
graph's deep size, by class. What X adds to an owner is `size(owner, X) - size(owner)`.

```
java -Djol.magicFieldOffset=true \
  -cp <benchmarks classes>:<export benchmarks/Runtime/fullClasspath>:<jol-core-0.17.jar> <probe>
```

**Numbers.** Two fixtures: a 200-leaf tree (`signalled`) and a 200-member set (`set`).

| Per dashboard (one renderer) | tree | set |
|---|---|---|
| Renderer, deep | 1,543 KiB | 1,566 KiB |
| … of which the `Dashboard` it was built from | 295 KiB | 326 KiB |
| … the compiled CEL (`transforms`) | 358 KiB | 358 KiB |
| … `mainIndex` + `allIndexed` + `members` + `ancestry` + `surfaces` | 178 KiB | about 250 KiB |

The index rows overlap, so their sum is an upper bound. By class, `String` and its `byte[]` are
about 45% of a renderer. Collection nodes (`::`, CHAMP map nodes and their arrays, `Map3`,
tuples, `Some`) are about 25%, roughly 400 KiB.

| Per session (one browser) | tree | set |
|---|---|---|
| `holds` beyond what the renderer already holds | 67 KiB | 67 KiB |
| … of which the 200 digests (32-char hex `String` + `Some`) | 17 KiB | 17 KiB |

For scale, the add-on process is 410 to 510 MB RSS at boot, with and without draft #471's heap
flags, and a bare JVM is about 116 MB of that (the 0.1.44 memory audit).

**Verdict.** Halving every collection in a renderer would save about 200 KiB per dashboard, which
is about 0.05% of the process. A session's per-node signal maps are already Scala's specialised
`Map1`–`Map4`, and `holds` itself changes with every patch, so it has no fixed size to exploit.
Strings are the larger share, but deduplicating them is also bounded by well under 1 MiB per
dashboard.

**Worth asking again if** a dashboard reaches thousands of nodes or open sessions reach the
hundreds: then rerun the probe on that dashboard before choosing a structure.

## A digest's two `Long`s inline in `Held`

2026-10-22, the same probe. **Not worth doing.**

`Digest` (`FragmentLog.scala`) is a `case class` of two `Long`s, a 32-byte object, held as
`Option[Digest]` in `Held`, which adds a 16-byte `Some`. Inlining the two `Long`s into `Held`, with
a flag in place of the `Option`, would save about 48 B per node more: under 10 KiB per open
browser on a 200-node page. It changes `Held`'s shape, `merge` and the 20 places that construct
one.

When `Digest` was still a 32-character hex `String` (72 bytes with its `byte[]`), this entry
declined the `case class` too, saying speed would not change. A profile showed otherwise:
`HashCode.toString` was about 30% of making a digest, 1.8% of `RenderBench.page`. As two `Long`s,
`holdsSeed` (200 digests) went from 50.6 / 48.1 µs to 34.8 / 34.1 µs and from 179,136 to 158,336
B/op, in two alternating runs each with `-prof gc`. `page` and `pageSignals` moved within noise.

**Worth asking again if** the per-session figure above starts to matter, for the same reasons as
the previous entry.

## Sharing one render across a repaint storm

Measured on #130, recorded here 2026-10-24. **Not worth doing.**

**Question.** After a dashboard edit, the swap's repaint renders the body once per connected session,
and N browsers loading at once each render the whole page. Would one shared render (the cache, or
one memoised body per set of viewer inputs) be worth having?

**How.** A spike on #130's branch timed `renderBody` on real cards.

| dashboard | nodes | HTML | `renderBody` |
|---|---|---|---|
| shipped starter | 15 | 33 kB | 0.19 ms |
| 200 real cards (sliders and entity cards) | 335 | 257 kB | 5.7 ms |

Ten coincident loads of the 200-card page cost 57 ms of CPU between them while shipping 2.5 MB:
the render is about 2% of the work it feeds. A repaint storm follows a manual edit in the editor,
never anything a viewer does. The numbers predate CEL and #620, both of which made a render
cheaper.

**Worth asking again if** a deployment shows page renders on a profile, or sessions per dashboard
reach the dozens. #130 stays open for the effectful walk itself, which is wanted for other
reasons.

## One lookup map per plan for a template's names

2026-10-24, on #620. **Not worth doing.**

**Question.** A template hole is looked up through up to six maps in turn
(`NodeContext.fhGet`: bindings, live bindings, paint, constants, bake, structural), and
async-profiler put `String.equals` at 8% of `RenderBench.tickRender`'s own time. Would merging the
layers a paint cannot change (structural, constants, bindings) into one `java.util.HashMap` on the
`NodePlan`, built once, cut that?

**How.** That change, the suite green, then `-f 2 -wi 4 -i 5 -prof gc` before and after.

| µs/op | before | after |
|---|---|---|
| `page` | 612 ± 59 | 612 ± 44 |
| `pageSignals` | 799 ± 52 | 827 ± 62 |
| `tickRender` | 33.3 ± 2.9 | 33.6 ± 2.3 |
| `mustache` | 110 ± 8 | 117 ± 14 |

Allocation was unchanged (66.5 kB per `tickRender`). The maps are small enough that the layered
lookup costs about what one hash lookup does.

**Where `String.equals` goes.** Grouped by caller (async-profiler, collapsed stacks), 93% of it is
Scala's `==` on map and list keys (`BoxesRunTime.equals2`). Half is in `fhGet`: `List.contains`
over the signal slots for every hole of the patch form (18.5%), and the one comparison that
confirms each hash-map hit (about 30%). A hit compares characters because the template's name and
the map's key are different `String` objects. The rest builds the paint map, looks up `states` and
checks `EntityState.unavailable`. All of it is 8.6% of a tick, about 3 µs.

A `Set` for the signal slots and `unavailable` as a `val` were kept: `tickRender` 32.9 ± 1.5 →
30.1 ± 0.6 µs, and 31.7 ± 1.5 → 29.8 ± 1.3 in a second run.

**Interning, also not worth doing.** On top of those, interning the plan's keys and the template's
names (an override of `SimpleObjectHandler.find`, which mustache.java also calls with `null`) made
each hit a reference comparison and took `String.equals` from 8.6% to 4.7% of a tick, but no time
off it: `tickRender` 29.8, `page` 574, `pageSignals` 720 µs, all within noise. What is left, about
1.4 µs a tick, is `states.get` (a third) and Scala's small `Set`/`Map` classes, which compare every
element on a miss; that bounds what interning entity ids or hash-based small collections could buy.
Integer ids instead of names would buy no more than interning: a `String` caches its hash, so only
the confirming comparison costs.

**Worth asking again if** a profile attributes the time to `fhGet` itself, not to the template
around it.

## The components as a property of `site.pkl` (`site.c`)

2026-10-25, on #629. **Not worth doing.** The workspace `components.pkl` replaced it.

**Question.** Can `site.pkl` hold the components (`hidden c: components`), so that one amendment
(`c { devices { … } }`) configures every card, and a dashboard in its own file takes the same `c`
by importing `site.pkl`?

**Measured** on pkl-core 0.32.1 and pkl-lsp 0.8.0, against a copy of the library and on the
branch. These parts worked:

- late binding reaches the facade's functions;
- the `site.pkl` ↔ `kitchen.pkl` import cycle evaluates;
- `Analyzer.importGraph` lists both files;
- the server repaints a dashboard file on its edit;
- an old `site.pkl` that imports `components.pkl` as `c` still builds, because the import shadows
  the property.

Two problems sank it:

- **Nested code can't see the property.** The starter's `(c.grid) { children { c.title(…) } }`
  fails with "Cannot find property `c`", because an inherited property resolves only at a file's
  top level. pkl-lsp shows no error there, only an empty completion list. Every file would need
  `c {}`, `c = site.c` or `module.c`. Giving each `entry` its own `c` fixed one level only.
- **A class can't be named through a value.** `new c.Column` fails with "Expected `c` to be a
  module import".

Both are deliberate in Pkl. [pkl#909](https://github.com/apple/pkl/issues/909) calls the scoping
"expected behavior and the intentional design". [Discussion
#865](https://github.com/apple/pkl/discussions/865) gives the reason: an inherited name could
silently change what a name in a child file means. [pkl#1150](https://github.com/apple/pkl/issues/1150)
(inheriting imports through `amends`) is open. [pkl#289](https://github.com/apple/pkl/issues/289)
got the same `module.` answer. No pkl-lsp or pkl-intellij issue covers the missing diagnostic.
IntelliJ was not tested.

**Worth asking again if** Pkl resolves inherited properties in nested scopes, or #1150 lands.

## A faster dispatch for the value-language evaluator

2026-11-04, slot-conditions at 0fc5b8cb. **Not worth doing.**

**Question.** Should `Evaluator` (ADR 0035), which compiles a reading into closures once, move
to one of the three usual faster designs: a flat opcode VM with an instruction loop, Truffle
nodes with `@Specialization`, or a class generated per reading (ASM, Byte Buddy, or JDK 25's
`java.lang.classfile`)?

**How.** `RenderBench` under the JMH stack sampler, one fork:
`benchmarks/Jmh/run -i 3 -wi 3 -f 1 -prof stack:top=40 .*RenderBench.(page|tickRender)`, the share
of RUNNABLE samples whose top frame is in `Evaluator` or `Transform`. Per-evaluation cost from
`condition` and `conditionTree` (200 evaluations each).

**Numbers.** A condition costs about 40 ns (8.4 µs for 200), `conditionTree` allocating 0 B.
`Evaluator`'s frames are 2.3% of `page` and 3.6% of `tickRender`, most of it the entity read, a
map lookup any design keeps. The CEL engine's own frames, Mustache and map building each weigh
more.

**Verdict, per design.**

- **Opcode VM:** made for short-lived code with little warm-up; a reading here is compiled once
  and runs on every state change. It swaps a virtual call per step for a switch per instruction,
  values still boxed on an operand stack that needs one per call or per thread: no gain expected.
- **Truffle:** on OpenJDK 25, which the add-on runs (a jlinked Temurin 25), the optimizing Truffle
  runtime is available only through a polyglot isolate (GraalVM's runtime support table);
  in-heap it is the fallback interpreter. Its DSL is a Java annotation processor, so the nodes
  would be Java. An isolate cost hundreds of MB on a Pi when the add-on shipped one.
- **A class per reading:** fits a standard JVM and a hot path, and removes the one real cost
  closures leave: a closure class per step kind is shared by every reading, so HotSpot cannot
  inline across steps. Bounded by the 2–4% above, about half of it realistically, for a hidden
  class per distinct reading (unloaded on reload), metaspace on a Pi, and generated code to debug.

**Worth asking again if** `Evaluator`'s frames pass about 10% of a `tickRender` profile. A class
per reading, through `java.lang.classfile` (no dependency), would be the one to try first.

## `Percent` and `Fill` parsing a text operand once

2026-11-08, value-model-small at e92be6b0. **Not worth doing.**

**Question.** `Steps` checks a slider's min and max with `isNum`, then reads them with `dbl`, so a
text operand is parsed twice. Is one parse (`dbl` answering `NaN` for no number) cheaper?

**How.** `RenderBench.tickRender`, `-f 1 -wi 5 -i 5 -prof gc -jvmArgsAppend
-XX:-DoEscapeAnalysis`. Three builds: base ee8f7997, the change, and the change with the old
`Steps.scala` put back. The base was run again with `-f 2`.

**Numbers.** The base allocates 100,576 B/op (both runs, ±0). The change allocates 101,536 B/op,
whether the operands are parsed before or after the value. The old `Steps.scala` gives 100,576
again. Time is the same within error, at 35–37 µs.

**Verdict.** It allocates 960 B more per tick and saves no time, so the old code stays. The cause
is not found: by count, both versions build one `Option` per text operand.

**Worth asking again if** a profile shows `Steps.dbl` or `isNum` in a slider tick's top frames.

## Sort keys with unboxed numbers

2026-11-08, value-model-small. **Not worth doing.**

**Question.** `Evaluator.Keys` holds each candidate's parsed number as a boxed `Double` in its
`Array[Any]`. Would a primitive layout pay: an `Array[Double]` beside the values for a leader's
two reused buffers, and for a sort one flat buffer for every candidate, ordered by an insertion
sort over indices? A SIMD compare was ruled out first: the keys come from map lookups and
compiled readings, mix booleans, numbers, text and no value, branch per comparison, and a set
holds 10–20 candidates.

**How.** Estimated from `RenderBench` with escape analysis off (`-prof gc -jvmArgsAppend
-XX:-DoEscapeAnalysis`), after the keys stopped allocating a closure and a second box per
candidate and a leader started reusing two buffers: `leaderRow` (10 pills over 10 candidates)
3,120 B/op, `publishSetOrdered` 575,903 B/op.

**Numbers.** One 16 B box per number: about 1.6 KB of `leaderRow`'s 3,120 B, and under 1% of
`publishSetOrdered`, whose bytes are membership and rendering, not keys.

**Verdict.** A second array per key, or a hand-written sort, for at most 1.6 KB per row of
leaders per tick.

**Worth asking again if** a profile shows `Keys.into` or `Keys.compare` in a tick's top frames,
or sets grow to hundreds of candidates.

## cel-java's Pratt parser

2026-11-14, cel-015. **No effect here.**

**Question.** cel 0.15 adds `CelOptions.enablePrattParser`, announced as parsing 6–13x faster
with 5–7x fewer allocations. Would validation get cheaper?

**How.** `ValidateBench.validated` over its four fixtures, the option off and on through a
system-property switch in one build: B/op with escape analysis off, µs with it on, two forks.

**Numbers.** Allocation equal to within 800 B (taps 3,576,463 → 3,576,450 B/op, branches
1,113,298 → 1,112,498); every time inside the error bars (taps 1,279 ± 85 → 1,434 ± 265 µs,
starter 832 ± 91 → 802 ± 61).

**Verdict.** `Cel` memoizes each source's parse and AST process-wide (`asts`, `names`), so a
source is parsed once per process and validation never shows the parser.

**Worth asking again if** those caches go (per-validation scoping), or a profile of a cold start
shows CEL parsing.

## A set's equal guards, compiled once and run once per decision

2026-11-15, set-guard-sharing (#708). **No effect here.**

**Question.** A `where` lands as one guard per candidate, so a set of N carries N equal copies.
Would compiling equal guards once make the build cheaper? And would running a guard that reads
no member (it names every entity it reads, so it answers every candidate alike) once per
decision, not once per candidate, make a set's decision cheaper?

**How.** Compile: equal guards (by `ValueExpr.inputKey`, not `key`, which leaves out the
source's entity) sharing one compiled `Condition` in `Ready.Compile.set` and `Evaluator.present`;
`ValidateBench.validated` before and after. Run: a per-decision memo of member-free guards'
answers (an `IdentityHashMap` by compiled run) in `MemberGraph`'s decision and
`Evaluator.present`. One round, escape analysis off, before and after:
`RenderBench.publishSetNamedGuard` (200 candidates, one guard naming a ticked entity, so every
frame re-decides all 200), `publishSetGuarded`, `leaderRow`, `tickRender`.

**Numbers.** Compile: `validated` equal within error on all four fixtures. Run:
`publishSetNamedGuard` 197 ± 91 → 173 ± 143 µs, inside the error bars, and 137,817 → 141,345
B/op; `leaderRow` 3,120 → 3,360 B/op for the memo; the rest equal.

**Verdict.** Both dropped. A guard's CEL program was already shared per scope
(`Evaluator.Scope`), so sharing the compile saved only a small wrapper. The guard run is a map
lookup and a compare; next to deciding and placing 200 members it is noise, and the memo cost
more bytes than it saved. What costs is re-deciding every candidate when the named entity
changes, which neither touches.

**Worth asking again if** a member-free guard gets expensive (a CEL guard over a fetch or a
large list), a profile of a set's decision shows guard runs in its top frames, or the guard
moves to the set on the wire, which would make one compile and one decision fall out.

## A set's moved members, without copying its list per patch

When an ordered set's sort order changes, or members arrive or leave, a session is sent one
leave and one place per moved member, and `Patches.applied` copies the host's whole held list
(`Held.shows`) for each one, boxing as it compares. Is folding them worth a rewrite?

**How.** `RenderBench.publishSetOrderedFanout`: 200 members ordered by brightness, a frame
turning 20 lights on or off, so 20 move; ten sessions that fold what they were sent, as `Server`
does. Allocation profile (async-profiler, escape analysis off) after D6's A (a leave removes
its subtree's range, `longestRun` in loops).

**Numbers.** 4.78 MB/op for the ten sessions, ~450 KB each. Of the whole, the list copies in
`applied` (each leave's `filterNot`, each place's `placedIn`) are ~36% and the plan's position
map and run ~29%.

**Verdict.** Not built. The fix is hand-written, boxing-free list helpers, and the cost is
O(moved × members): it matters for a 200-member set reordering 20 at once, not for a room's
set, and a sort order changes far less often than members tick.

**Worth asking again if** a dashboard with a large ordered set shows the pull in a profile, or
a set's reorders become frequent (an order on a fast-moving value, such as power draw).

## A viewer's open cases, decided once a pull

`PickGraph.chosen` (the case roots a viewer's values pick) is derived again by each caller in
one pull: `Patches.owing`, and `Renderer.caseAsks` through `PickGraph.shownWithin`. Is passing
one answer down worth it?

**How.** `RenderBench.viewerPull` (a tab bar and an If over a variable, a 4-light set, ten
sessions), allocation profile (async-profiler, escape analysis off) after D6's D.

**Numbers.** 207,092 B/op; `chosen` is ~9% of it overall, ~4% under `owing` and about as much
from `caseAsks`.

**Verdict.** Not built. Sharing it means a new parameter threaded from the pull through
`Renderer`'s reads, for a few percent of a pull that is mostly per session anyway.

**Worth asking again if** a dashboard with many variable or viewer picks shows `chosen` near the
top of a pull's profile, or a third caller starts deriving it.

## The fragment log, without a map update per touched node

`Patches.record` marks each touched node with `FragmentLog.touched`, one immutable map update
each, so a frame copies a map path per node. Is a cheaper log worth it?

**How.** `RenderBench.publish` and `publishManyPopups` (the page bench's 200 leaves, one frame
through the recorder), allocation profile (async-profiler, escape analysis off) in D6's pass.

**Numbers.** `touched` is 31% of `publish` (18,408 B/op) and 26% of `publishManyPopups`
(21,184), about 6 KB a frame.

**Verdict.** Not built. It is paid once per slug per frame, never per session, and the
alternatives are no plainer: a batched `++` still copies paths, and a versions array by `Ix`
copied per frame costs about what it saves at this size, while the log must stay an immutable
value that sessions read while the recorder writes.

**Worth asking again if** frames touch far more nodes (a dashboard of thousands, or a recorder
that touches every node of a fill), or the log moves behind a single owner that could keep a
mutable table safely.

## A tick's signal frame, built once for every session

`Patches.signalFrame` is built per session on each pull: the signal values its nodes have now,
the ones that moved from what it holds, and two maps, the frame's payload and the session's new
holds. On an ordinary tick every session gets the same payload. Is sharing it worth it?

**How.** `RenderBench.resumeMorphs` and `resumeMorphsFanout` (ten sessions), and
`resumeSignalsFanout`; allocation profiles (async-profiler, escape analysis off) in D6's pass
and again after D6's E.

**Numbers.** `signalFrame` is ~38% of `resumeMorphs` (131,988 B/op) and 41% of
`resumeMorphsFanout` (615,305), ~25 KB a session. Of that, ~88% is building the two maps and
~11% the values themselves (`Renderer.signalsOf`), the only part that is the same for every
session.

**Verdict.** Not built. The maps are per session by nature, since each compares against that
session's `holds`. Sharing the payload only works for a session whose held signals are all
stale, so it means a second path for when a session is behind or ahead, for a saving that is
mostly map building.

**Worth asking again if** many sessions per slug becomes the normal case (a wall of tablets on
one dashboard), or a profile of a real tick shows `signalFrame` above the render itself.

## A compiled card shared across dashboards and reloads

Each `Dashboard.compiledIn` compiles every card it uses (`Templates.card`: mustache.java's compile,
then what the template reads off its tree, `readCodes` and `inExpression`). Nothing is shared
between two dashboards on the same theme, or with the serving dashboard on a reload. Is a cache
of compiled cards worth it?

**How.** `ValidateBench.validated` with allocation profiles (async-profiler, escape analysis
off), D6's H on fc2b3e67; the four checked-in snapshots compared card by card.

**Numbers.** The card compile is 43% of `validated` on the starter (1.71 MB/op, ~1.3 ms), 34%
on `branches`, 17% on `taps`: ~0.5 ms a dashboard against seconds of Pkl evaluation on a Pi.
A card of the same name has the same template in every snapshot (`page` has two), so the four
compile 43 cards where 25 are distinct.

**Verdict.** Not built. The render phase would not move: a compiled template is already run by
every session of a slug at once, and the renderer only looks one up by name. The cost is who
owns the cache. `factory.compile(Reader, name)` caches nothing (only `compile(name)` does), so
today a template is freed with its renderer; a global map would keep every template an edit
ever produced, a weakly held one frees at GC time behind everyone's back, and the plain shape,
`validated` taking the cards it may reuse and a reload seeding them from the serving renderers,
needs that map threaded through `Site.decode`, `DashboardBuild.decode` and `DumpRefresh`. A
reload no longer validates a dashboard that decodes equal to what it serves
(`DashboardBuild.decode`'s `live`), which took the case where sharing would have saved the most.

**Worth asking again if** a site of many dashboards on one theme is the normal case and a reload
or a dump refresh that changes every one of them shows up in a Pi's heap or reload time, or the
retained size of the compiled cards (unmeasured; a JOL count like `HoldsSize`) turns out large.

## The planner's per-client allocation, slimmed

D3.4's planner (`Patches.owing`: `covered`, `hostsAt`, `owe`'s closures) allocates ~2.1 KB per
client per pull that the `Patches.reordered` search it replaced did not. Worth a pass of its own?

**How.** `RenderBench.resumeMorphs`/`resumeMorphsFanout` (B/op, escape analysis off) across D3,
with async-profiler allocation profiles; retained `holds` from `HoldsSize`.

**Numbers.** `resumeMorphs` 130,311 → 133,323 B/op (+2.3%), `resumeMorphsFanout` 609,785 →
632,096 (+3.7%), times within error; what is left after the profile fix is the planner's ~2.1 KB
a client. It is garbage per pull, not held: a session's retained `holds` is ~75 KB for 200
leaves either way.

**Verdict.** Not built (2026-11-26). It scales with open viewers, not with dashboard size, and a
home has few; slimming it means specialising the one planner's closures for a cost no profile of
a real pull has shown.

**Worth asking again if** a Pi's GC shows up in a pull's latency with several tablets open, or
`viewerPull`/`resumeMorphsFanout` move by more than the gate on a later change to `owing`.

## A stable set's membership, rebuilt once a frame

A stable set's delta (`MemberGraph.keysMoved`) folds `applyOne` over the touched entities, and
each one that switches clause builds a fresh `GroupMembers`, so its `Presence` scan, again. A
frame where several members switch together (a scene) pays it once per member. Build it once
after the fold instead?

**How.** `RenderBench.publishClauseSwitches` against `publishClauseSwitch` (9258dac6): the
publisher pass on `clauseSetTree(200)`, 20 members switching clause per frame against one.

**Numbers.** 173 against 50 µs, 495 against 190 KB: ~6.5 µs and 15 KB per extra switch. That
is an upper bound on the rebuild's share, since the 20-switch frame also carries 19 more changes
through the reverse index and the log; no control with 20 changes and no switch was run.

**Verdict.** Not built (2026-11-26). It is paid once per slug per frame, not per viewer, and
only when many members of one set switch at once, which a scene does a few times a day: ~1 ms
on a Pi at worst.

**Worth asking again if** a dashboard's sets hold hundreds of candidates that switch together
often, or a Pi's profile of the recorder shows `GroupMembers.of` under `keysMoved`. Start with
the control (20 changes, no switch) to split the rebuild from the frame's other work.

## The recorder's per-change lookups, trimmed

`publishIdle(Set)` ran ~1.7 µs per frame slower after regions with equal B/op, and the new graphs
add lookups per change: `componentsFor` through a map per container, `PickGraph.dirtied`
concatenating two lists. Read the page root's map once and merge the two?

**How.** Both, built together, `-f 3 -prof gc` against 9baea638; then again on top of the GC fix
(57cf63c9), `-f 5`, the two sides back to back.

**Numbers.** Against 9baea638: `publishIdle` 3.75 → 3.80 µs, `publishIdleSet` 4.52 → 4.57, but
G1 was a quarter of the wall time then, so that run could not have seen a small saving. On the
fix: `publishIdle` 2.35 → 2.87 µs (±18%), `publishIdleSet` 3.92 → 3.37 (±13.5%): opposite ways,
both at the edge of the error; `publish`, `publishSet` within 2%.

**Verdict.** Not built (2026-11-27). The time was G1's: a dead `Shared` version kept every later
one alive through young collections, through its link to the next (since gone: no version refers
to another, and a late fill finds its successor in `Decided`).
With that fixed the benches are back at main's, and the trims buy nothing measurable.

**Worth asking again if** a cpu profile of the recorder, with `gc.time` small, shows these
lookups. Check `gc.time` before reading a time regression with equal B/op as cpu work.

## A per-node fragment folded and encoded as it is written

2026-11-27, `perf-later` at 60b0dc2a. **Not built.**

**Question.** The one-frame-writer work (#742) wanted one path for every `elements` line: the
fragment through `Sink.Folding` into a frame writer that encodes UTF-8 itself, so the regex
`collapse` and `getBytes` leave the frame path and a fragment is never copied on its way to bytes.

**How.** Built that way (every frame kind, the writer hand-encoding a character at a time, an ASCII
run in one loop), `-f 3 -prof gc` against 60b0dc2a; then a cpu profile of `RenderBench.wire`
(async-profiler, collapsed).

**Numbers.** B/op fell (`wire` 200,876 → 42,107, `tabFlip` 253,532 → 141,134) and time doubled:
`wire` 43.7 → 91.9 µs, `chartWindow` 65.9 → 162.1, `tabFlip` 126.2 → 189.3, `resumeFlip`
1224 → 1753. The profile: 73% of `wire` in `Folding.write` and the writer's loop, `String.charAt`
and its bounds check a third of it. Two Java loops per character lose to the regex and
`getBytes`'s intrinsics. The ASCII loop moved nothing.

**Verdict.** A fragment in hand is collapsed and encoded whole, its bytes a piece of the frame's
chunk, uncopied; only a walk folds as it writes. That keeps two copies of a fragment where the
per-character path had none, and is still under the old writer in both B/op and time.

**Worth asking again if** a JDK gives a public bulk encode into a caller's array (a
`String.getBytes` into an offset, for UTF-8), which would remove `getBytes`'s array too.

## `collapse` as a newline scan instead of a regex

2026-11-30, `signal-writer` at 595709b9. **Not built.**

**Question.** The entry above left the per-character fold losing to the regex's and `getBytes`'s
intrinsics. Would a scan that stays in intrinsics beat the regex (`\s*\r?\n\s*` through
`replaceAll`) in `Datastar.collapse`: trim by index, `indexOf('\n')` from newline to newline,
extend each side over the regex's `\s` set, append the spans between in bulk
(`StringBuilder.append(s, start, end)`)?

**How.** Built with no `Matcher` and one copy out (`toString`). 500,000 random strings from an
alphabet of every blank, control and non-ASCII-space character matched the regex's output
exactly, and `FoldingSinkPropertySuite` stayed green unchanged. `-f 3 -wi 3 -i 5 -w 2s -r 2s
-prof gc`, `.*(RenderBench.(wire|wireCommon)|VarWriteBench.(tabFlip|chartWindow))$` against
595709b9, then `wire` and `wireCommon` again on both sides.

**Numbers.** Base to scan, time in µs and B/op, first run:

| | time | B/op |
|---|---|---|
| `wire` | 32.27±2.57 → 29.68±1.03 | 96,924 → 98,930 (+2.1%) |
| `wireCommon` | 11.36±0.64 → 11.52±0.34 | 27,945 → 27,092 (-3.1%) |
| `chartWindow` | 48.21±1.95 → 47.58±0.98 | 111,064 → 111,263 (+0.2%) |
| `tabFlip` | 102.83±4.94 → 104.49±6.34 | 143,924 → 143,356 (-0.4%) |

Rerun: `wire` 30.33±0.86 → 31.89±1.72 µs (+5.2%) and 96,044 → 98,977 B/op (+3.1%);
`wireCommon` 11.48±0.54 → 11.40±0.34 µs and 28,799±1,335 → 27,892±1,379 B/op (-3.1%). `wire`'s
time moved the opposite way between runs, inside the error each time; its B/op was worse both
times, by more than its error; `wireCommon`'s -3.1% twice is inside its ±1,335.

**Verdict.** A tie on time and a loss on `wire`'s B/op, so it misses the gate (not worse on all
four, better on one beyond error). Dropping the regex bought no measurable time, and why `wire`
allocates about 2-3 kB more per call was not chased.

**Worth asking again if** a cpu profile of `RenderBench.wire` puts `collapse` itself high with
`gc.time` small, or fragments carry long runs of blanks with no newline, where the regex
backtracks and the scan would pass them in one go.

## Conflating the frames the recorder has waiting

2026-11-30, `signal-writer` at dcd49a6c. **Not built.**

**Question.** The recorder writes one log entry per store frame, so an entity changing an
attribute on every frame is recorded each time even when the next frame overwrites it. Per
client such an entity already collapses (the log keeps each place's latest and a pull reads
from its position). Would merging the frames waiting for the recorder (the union of what
changed, at the latest version) save enough to build?

**How.** A bench of `Server.recordFrame`'s pure steps (the carry `advance`, `decide`, `plan`,
`record`) for one entity whose `brightness` attribute changes on every frame, nothing else
moving, on the page fixture with one watched session, and on `viewerDash` with ten sessions on
two tabs. `-f 3 -wi 3 -i 5 -w 2s -r 2s -prof gc`. Not kept: it is a copy of
`RenderBench.publishPass` with the carry, the decisions and the per-viewer screens added, so
rebuild it from `recordFrame` if this is reopened.

**Numbers.** Per store frame:

| | time | B/op |
|---|---|---|
| one session, page fixture | 11.12 ± 0.41 µs | 4,809 |
| ten sessions on two tabs, viewer fixture | 14.74 ± 0.50 µs | 9,865 |

At 10 frames/s that is 0.011% and 0.015% of one core and 0.05 and 0.10 MB/s allocated; at 50 frames/s
0.056% and 0.074% of a core and 0.24 and 0.49 MB/s; at 1,000 frames/s (far past any HA entity)
1.1% and 1.5% of a core. The cost follows the distinct values the sessions hold, not their count:
the ten sessions share two sets of values.

**Verdict.** The recorder's cost under a spamming entity is a few hundredths of a percent of a
core, so conflating buys nothing worth the risk. The risk is real: the recorder's step
(`Renderer.advance`) and the logged version numbers are per frame, `KeptDecisionsPropertySuite`
pins a fold over frames, and a merged frame would need its own equivalence argument. Nothing
reads a frame between two pulls (`StateStore.frames` is read only by `Server.publisherFor`; a
`StateChange`'s `previous` is read by nothing outside tests), so it would be correct, only
pointless. What a spamming entity costs is its sessions' pulls, which already coalesce on the
doorbell.

**Worth asking again if** the recorder shows in a cpu profile of a real house (the bench omits
`Sessions.watching`, the log's `Ref`, the doorbell and the topic's delivery), or a dashboard reads
enough distinct viewer values that the plan per distinct values multiplies the 10 to 15 µs.

## jsoniter-scala against circe on the per-frame paths

2026-11-30, spike branch `jsoniter-spike` (3c084ff1) off `signal-writer` at beed67db. **Not
built.**

**Question.** Every JSON the runtime reads or writes is circe. jsoniter-scala codecs read and
write bytes with no `Json` tree between. What would a switch buy on the paths that pay per
frame (the WS decode of a frame, the signals frame), and what would it cost?

**How.** A `JsonBench` in the `benchmarks` module with jsoniter-scala 2.43.0 (core, and the
macros at `Provided`). Decode: a `subscribe_entities` delta (two entities, one with four
attributes, a context) and a `state_changed` event (10 attributes each side), from the text as
`receiveStreamDecode` gets it (parse to `Json`, the payload, `parsedPayload`, `event.as[..]`),
against `readFromString` into the same ha-api types by derived codecs (a field-name mapper for
`EntitiesEvent`'s short keys; attribute leaves kept as circe `Json` through a hand-written
codec). Signals: ten entries through `Datastar.patchSignals(Map)`, against a derived codec of
the fixed shape and a writer over the same sorted dotted paths. Decoded values and signals bytes
were asserted equal in setup. `-f 3 -wi 3 -i 5 -w 2s -r 2s -prof gc`.

**Numbers.**

| | circe | jsoniter-scala |
|---|---|---|
| decode `subscribe_entities` delta | 2.75 ± 0.37 µs, 9,269 B/op | 0.73 ± 0.02 µs, 2,336 B/op |
| decode `state_changed` | 6.56 ± 0.26 µs, 18,688 B/op | 3.17 ± 1.37 µs, 9,240 B/op |
| signals frame, ten entries | 2.00 ± 0.10 µs, 4,824 B/op | fixed shape 0.23 µs, 1,432 B/op; path writer 1.77 µs, 5,264 B/op |

**Verdict.** The decode is 2 to 4x faster and allocates a quarter to a half, which is about 2 µs
a frame: 0.01% of a core at 50 frames/s. The signals writer that handles the runtime's dynamic
shapes saves 11% of time and allocates 9% more; only a shape known at compile time (not what
the nodes produce) gets 8x. Against that, `Json` is a value type in the model
(`EntityState.attributes`, `Patch.Signals`, the CEL bindings, the dump and chart builders: 441
lines in `fh-dashboard-view`, 94 in `ha-api`), so jsoniter could sit only at the wire, beside
circe for everything else: two stacks and two error types. Its defaults need care on HA's
traffic: `mapMaxInsertNumber` is 1,024 and the first `subscribe_entities` frame holds every
entity, the discriminator must be the first key, and `BigDecimal` is capped at 34 digits.

**Worth asking again if** a frame rate in the hundreds a second is measured on a real house with
the decode visible in a cpu profile, or the first full-state frame (not measured here) shows as
a connect or reconnect stall.

## A disposable classloader for pkl, and another collector for the build's heap

2026-11-28, main at f199adbf. **Both rejected on measurement.**

**Question.** Two ways to stop the add-on's figure rising after a build, without a second JVM or
a `System.gc()`. (a) pkl-core's stdlib is a JVM-wide static whose Truffle inline caches keep the
evaluated site reachable; `evaluateOutputText` returns a `String`, so evaluating pkl-core in a
child-first classloader and dropping the loader would make the whole graph collectable. (b) Does a
collector other than SerialGC return a build's committed heap by itself, so the heap-ratio flags
and the explicit GC are unnecessary?

**How.** (a) A spike: pkl-core 0.33.0 in a `URLClassLoader` with the platform loader as parent,
`Class.forName` on a `Function<String,String>` wrapper, one evaluation per loader, loader dropped,
`System.gc()` three times, `WeakReference` on the loader. Bisected over the evaluation steps
(nothing / `preconfigured()` / `build()` / eval / eval + close), and repeated with a bare
`org.graalvm.polyglot.Engine` and no pkl on the loader, on Truffle 25.2.4 and the shipped
25.4.4.1.1. (b) `scripts/memory/heap-return.java`: `-Xms64M -Xmx512M -XX:ActiveProcessorCount=4`,
a 120 MB build transient held live and dropped to a 60 MB live set, 90 s of true idle, no explicit
GC, one reading a second.

**Numbers.** (a) a loader that only loads a class, or only calls `preconfigured()`, is collected.
`build()` — with no evaluation — keeps it ALIVE at +7 MB metaspace; a full eval at +12 MB per run,
~13 MB of metaspace never unloaded across runs. A bare `Engine.create()` + `close()` pins its
loader too, with no pkl and no languages on it. (b) committed after the burst / after 90 s idle:
Serial 136 / 136, G1 250 / 252, G1 with `G1PeriodicGCInterval=10s` 250 / 252, Shenandoah satb
190 / 191, generational 189 / 191 MiB. G1's periodic GC collects the garbage (used 248 → 127) but
does not uncommit. Shenandoah's worst pause was 0.3 ms against Serial's 10 ms, at ~40 MiB more RSS.

**Verdict.** The retention itself has since been removed without a loader (`PklBuild.unpinned`, ADR 0036).
A disposable classloader cannot isolate pkl: Truffle registers something JVM-global
when the engine is created, before any guest code runs, and `LogManager.reset()` does not release
it. And no collector uncommits on its own at this heap size, so the only ways to a smaller resting
figure are a smaller `-Xmx` or the explicit GC — the first is [ADR 0036](adr/0036-memory-is-a-size-not-a-sweep.md)'s answer. Serial stays.

**Worth asking again if** pkl-core or Truffle stop registering at engine creation (the classloader
route becomes real, and cheap), or a collector gains idle uncommit for a committed-but-empty heap.

## An evaluation worker: a second JVM kept across edits

2026-11-28, main at f199adbf. **Built, measured, removed.**

**Question.** pkl's evaluated site stays reachable through its static stdlib caches (~85 MB per
evaluation, up to three; the Pi held 285 MiB of tenured after a build). A child JVM per edit was
rejected on latency (1.2 s per edit, #710). Would one worker JVM, kept across an editing session
and exited after 60 s idle, move that pin out of the server while keeping the edits fast?

**How.** `PklEvalWorker` + `PklEvalClient` (deleted with this entry): one process for the server, a
NUL-separated request line and a length-prefixed reply, its own `-Xmx256M`, C1-only,
`FH_PKL_WORKER_IDLE_MS` 60 s and `FH_PKL_WORKER_EVALS` 20, selected by `FH_PKL_EVAL=worker`. Five
edits on the live house with `scripts/memory/scenario.sh`, which reports the whole process tree.

**Numbers.** Tree RSS MiB, 320M cap. In process + trim: boot 621, peak 660, idle 622. Worker +
trim: boot 748, peak 939, idle 562 once it had exited. Edits 2269/2765 ms against 1549/1719, and
1053 against 502 once warm (the worker is C1-only to keep its start cheap).

**Verdict.** (The pin has since been removed in process, `PklBuild.unpinned`, ADR 0036, so a worker
has nothing left to save.) The pin moves rather than disappearing: the worker evaluates in process too, so it
carries the same ~three pinned evaluations plus a second JVM's metaspace, code and threads. 1.5
points of idle for +279 MiB through an edit and half the speed is not a trade on a Pi, so the code
was removed rather than kept behind an off-by-default flag.

**Worth asking again if** the evaluator stops pinning in process (then a worker has nothing to
isolate), or on a host where the burst cost is irrelevant and only the idle figure is metered.

## A whole send as one event, and "add this member" after a lost send

2026-12-04, `live-sources-signals` at 1a85ecdc. **Not built.**

**Question.** After a send the page missed, a list a change decides is sent whole (ADR 0011,
statement 4: a send is one update, and every part of it must survive being sent again). Could it be
the usual leaves and places instead? The decision is ADR 0011's; this entry keeps the spike.

**How.** "Add this member" is right only if the server plans from the list the page has, so it needs
two things. (a) A send applied whole or not at all: one event of our own, unpacked by a small
handler on the bundle's exported `watcher`, run on the vendored Datastar over a stream that dies
mid-send. (b) The session's `holds` as each recent send left it, in `OracleSuite`.

**Numbers.** A three-part send cut short: 2 of 3 parts applied as separate events, 0 of 3 as one
event, 3 of 3 when it arrived. With (b) alone, a lamp that changed and changed back over a half-applied
send left a member on the page twice. With both, two runs of the suite found no wrong page.

**Verdict.** It works, for bytes on a rare path: a tab switch loses no send, so only a stream that
broke unnoticed pays, and only for lists a change since decides. The price is an event format and
page code of our own, and the per-send records step 1 of the live-sources plan deleted (`Kept`). A
position on every `holds` entry was tried too; it also passes, still fills the list, and is the
stamp step 10 deleted.

**Worth asking again if** streams are seen to break often on real tablets, with large lists in them.

## A node's digest from its render inputs, not its bytes

2026-08-30, main of then, issue #230 (was ADR 0029). **Not built.**

**Question.** A page load sent the document form but recorded a digest of the patch form in
`holds`, so the walk rendered each node a second time only to hash it. Would hashing the render's
inputs instead (`Digest.of(cardName, shownVars, cellClasses, id, childDigests)`) remove that
second render?

**How.** Built in full: an input digest per leaf and per member (recursive for members), `Painted`
carrying the digest instead of bytes, gated by a hedgehog suite holding equal digest ⟺ equal bytes.
`RenderBench`, `-f 1 -wi 4 -i 3 -prof gc`, interleaved against main.

**Numbers.** B/op, main → input digest: `page` 2,223,937 → 2,622,634 (+17.9%), `pageFlat`
4,666,644 → 5,261,698 (+12.7%), `pageNarrow` 5,302,695 → 6,033,703 (+13.8%), `pageSet`
4,889,556 → 5,671,944 (+16.0%). Input digests only on signalled nodes: still +12.8% to +16.0%. The
top allocation site was the canonical input string itself.

**Verdict.** A card's patch fragment is the smallest rendering in the system, so its canonical
inputs are about as large as its bytes and cost more to build than the bytes cost to hash. The
question has since gone: ADR 0012 keeps a node's byte-slot values in `holds` and compares them as
they are, so nothing is hashed and the walk renders no second form.

**Worth asking again if** something must be fingerprinted whose rendering is large next to its
inputs.

## One shared lookup helper in `placesOf`

2026-12-18, branch `changes-as-events` (#776). **Not built.**

**Question.** `MemberGraph.placesOf` dedups the touched candidates and finds each one's place in
two near-copies (a few, scanned; many, through a table). Would one helper for both read better at
no cost?

**How.** Built as `placeIn` (f5fd2af1). `RenderBench` lean A/B against 50c7600b, `-f 2 -prof gc`,
three runs, then escape analysis off for bytes.

**Numbers.** `publishSet` (20 touched, the table case): +15%, +23%, +8% time; bytes equal with
escape analysis off. The helper did a `get` and a `put` per candidate where the original did one
operation; with `putIfAbsent` still +4% and +16% over two runs, against a base that itself moved
between 5.0 and 6.9 µs.

**Verdict.** Tidiness only, and slower in every run, if within this machine's noise for the last
two. Reverted to the two copies (f327c5b3).

**Worth asking again if** `placesOf` changes for another reason, or a profile puts it near the top.

## Sharing per-candidate values between sets and aggregates

2026-12-19, branch `share-per-candidate` (#787, draft PR #795). **Not built.**

**Question.** A set's guard and an aggregate's `where` over the same candidates decide the same
conjuncts (a "term": one guard operand or one order term) once each. Would evaluating each term
once per candidate, shared by every set and aggregate that reads it, make a step cheaper? And
would `first()` holding its candidates in order, folded per change like a set, beat re-reading
every present candidate's order keys on each change?

**How.** `SharedTermsBench` (PR #795, cb0bb79e): 100 candidates, 10 sessions, a two-clause set
ordered by an attribute, with a count, an `any` and a `first(order)` over the same `where`;
`toggled` flips one candidate's presence, `dimmed` moves one's order key. JFR CPU shares on main
for it, `AggregateBench` and `RenderBench.publishSetGuarded`. Then the `first()` fold was built
(`Aggregate.Ordered`, the present places and keys in two vectors, placed through the set's
binary-search insert; the leader its head; 03a620b5, reverted in a00bd674) and A/B'd,
`-f 2 -prof gc`.

**Numbers.** Terms: duplicated guard evaluation 3.8% (`toggled`) and 3.7% (`dimmed`) of a frame,
aggregate presence checks ~6% and ~1%; `publishSetGuarded` duplicates nothing. The `first()`
re-read was the big item: 19.6% / 14.2% of `SharedTermsBench`, 33.6% of `AggregateBench.toggled`.
The fold, against that:

| bench | before | after |
|---|---|---|
| `AggregateBench.steps` | 1.44 µs, 3,224 B | 2.30 µs, 5,248 B |
| `AggregateBench.dimmed` | 14.9 µs | 18.2 µs (+26% B) |
| `AggregateBench.toggled` | 25.5 µs | 27.5 µs |
| `SharedTermsBench.toggled` / `dimmed` | 43.8 / 35.7 µs | 41.8 / 36.2 µs |

`RenderBench.publishSet*` and `BulkFoldBench` equal. In the fold's profile, rebuilding the two
vectors (`SetChanges.merged`, `VectorBuilder`) was 60% of it, plus comparing every key to decide
whether the order changed.

**Verdict.** Neither built. Terms save under 4%. The fold swaps an O(n) key read for an O(n)
copy: a set pays that copy because it needs positions to place elements, `first()` reads only
the head. At house sizes (tens of candidates) the re-read is about a microsecond per change.

**Worth asking again if** a `first()` runs over hundreds of candidates, an aggregate needs more
than the head (a `take(n)`), or terms get expensive (a CEL guard over a fetch). For `first()`, the
shape to try is a sorted tree keyed by (order key, place), O(log n) per change, not the set's
list.

## The converted attribute map, carried across a tick

`EntityState.javaAttributes`, the attributes as CEL reads them, is rebuilt at every state change,
also when no attribute moved. Carry it over?

**Numbers.** 3.4% of a signals tick's allocation (`RenderBench.resumeSignals`, async-profiler). The
same profile named items worth three and six times as much.

**Verdict.** Not built. It needs an `Attributes` type owning the JSON map and its derived view, a
hand-written `equals` on the core state type, and about 45 call sites changed.

**Worth asking again if** a profile puts it well above that.

## The starvation warning

**Question (2026-12-23).** On a Pi, cats-effect logs "Your CPU is probably starving" a few seconds
after `site.pkl evaluated`, and while the editor is in use. What runs on a compute thread that should
not?

**How measured.** The add-on jar booted against a real house on one core, with GC logged and the
starvation checker tightened to 200 ms / 50 ms.

**The numbers.** Pkl and file work is already on the blocking pool. The warning just before
`dashboard … compiled in` lands at the end of a stop-the-world `Pause Full (Metadata GC
Threshold)` in all three boots that warned there (164, 177 and 208 ms); a fourth had a 167 ms pause
and no warning. A pause stops every thread, so no pool avoids it. One or two earlier warnings per
boot, while the server starts, match no pause and are unexplained.

| boot (two runs each) | full GCs | late timers | RSS, settled |
|---|---|---|---|
| as shipped | 4, 4 | 2, 1 | 560, 640 MiB |
| `-XX:MetaspaceSize=192M` | 1, 1 | 2, 3 | 813, 763 MiB |

**Verdict: no flag.** Raising the threshold removes three of the four full collections and no
warnings, and costs about 190 MiB, because those collections are also what keeps the heap small.

Decoding and compiling do hold a compute thread: 2.3 s and 3.6 s cold on one core. Alone in a probe
(40 one-second timers beside 1 s steps of CPU, one core) that made timers 84-125 ms late, and at
most 8 ms late under `IO.blocking`, so they run there. On the real boot it changed no warning.

**While serving (2027-01-02).** The same answer. The 0.1.76 jar with its own checker, on four cores
each shared with four busy processes, a page's text edited four times: three warnings, each 3 to 13 ms
after the end of a pause, of 1065 (full), 213 and 213 ms (young). Evaluating the edits is what fills
the heap: 38 pauses, 2.2 s of their 16 s. The Pi itself logs no collections, so there it is inferred.

**Reopen if** a warning comes with no pause beside it: start the JVM with `-Xlog:gc`.

## jsoniter-scala for decoding the evaluated site

**Question (2026-12-23).** Is circe the cost when the evaluated site is decoded?

**The numbers.** A real 733 KB site on one core: parse 173 ms and decode 710 ms the first time, 17
and 125 ms the second, 2.3 and 11.6 ms after 60 rounds.

**Verdict: no.** 98 % of the first decode is the cold JVM, which another library would pay too, and
it happens beside an evaluation of several seconds. The per-frame paths are a separate entry above.

## A language server for CEL

2026-12-30. **Not worth doing.**

**Question.** The editor colours the CEL in a Pkl string. Would a CEL language server complete in it too?

**How.** Read the packages and their repositories; nothing was built. The one that runs in a browser is
`codemirror-cel` 0.1.1, a fork of `celsp` (Rust) as WASM in a worker.

**Verdict.** It takes a whole document per expression and variables of primitive, list or map types, so
it would know nothing of `value.state`, an entity's attributes or our own functions, which is what an
author would want completed; the string inside Pkl would be ours to map both ways. It is ~720 kB, has
had two releases, both in March 2026, and nobody else uses it.

**Reopen if** it takes typed declarations as cel-java does, or one is made by the CEL project itself.

## A class archive kept across restarts (AppCDS)

**Question (2026-12-23).** Class metadata is the largest part of the add-on outside the heap (144 MB
on the Pi). Does `-XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=…`, which maps the classes from
a file the previous run wrote, lower the resident memory?

**How measured.** The add-on jar on a real house, one core, 512M heap, site and minifier caches empty,
33 s after serving, two boots each; the archive written by an earlier boot.

| | settled RSS, MiB | private part | full GCs | first log to serving |
|---|---|---|---|---|
| no archive | 470, 475 | 438, 443 | 4, 4 | 20.8, 18.6 s |
| archive | 509, 512 | 466, 469 | 1, 1 | 15.9, 21.2 s |

**Verdict: no.** The full collections it saves are the ones the metaspace threshold triggers, and
those keep the heap small, so the process ends larger. It also costs a 110 MB file, about 3 s at the
exit that writes it, and an error line per boot, since the archive refuses
`--enable-native-access`. An earlier measurement (2026-11-15) had it 21 MiB smaller and booting 30 %
faster, on a build that forced full collections itself.

**Reopen if** boot time matters more than memory: measure more boots than two.

## Other ways to stop pkl keeping a site

2026-12-25, `pkl-unpinned` (#899), pkl 0.33.2. **None built; `unpin.pkl` stays.**

**Question.** `PklBuild.unpinned` works around pkl from outside: it evaluates a module that calls every
standard library method taking a function, four times. Is there a cleaner way, and does it slow a boot?

**What pkl does.** Its standard library is loaded once per JVM, on purpose (`StdLibModule`: "statically
shared singletons when running on JVM"). Each call of a passed function there goes through an
`ApplyVmFunction*Node`, whose `evalDirect` remembers the function's call target, three of them being
Truffle's default limit; the fourth replaces them all with `eval`, which remembers nothing. A call
target leads to the function's code, from there to the classes it used, and so to the whole evaluated
site. `Evaluator.close()` does not reach the shared part. pkl's main branch is the same, and five
searches of its issues found no report.

**How.** The reference house on a 22-core laptop, JVMs with `-XX:ActiveProcessorCount=4`.
`scripts/memory/pkl-live.java` for the live set; the holder was found in a heap dump's dominator tree.
The native binary is pkl's own release for linux-amd64, run as `pkl eval -f json site.pkl`. The loader
spike is one `URLClassLoader` per evaluation holding only `org.pkl`, with Truffle in its parent (the
earlier classloader entry had Truffle inside). Startup: ten fresh JVMs, alternating.

**Numbers.**

| | a build | memory |
|---|---|---|
| nothing | 0.7–1.2 s once warm | live 103, 177, 248, 31, 32, 46 MB after each of six |
| `unpin.pkl` | 0.9–1.0 s once warm | live 29–31 MB, once 45; server 502 MB at boot, 256M heap |
| native binary per build | 1.3 s, 3.6 s of CPU, same JSON | server 384 MB at boot, 128M heap, the site read from the eval cache; the child peaks at ~445 MB |
| a loader per build | 1.2–1.9 s | live 100 to 407 MB over five, every loader still alive |

First evaluation in a fresh process, mean of five: 1.92 s without `unpin.pkl`; 1.95 s with it, 0.57 of
that being the unpinning. The difference is inside the spread. Not timed on the Pi.

**Verdict.** The native binary is the cleanest shape, but its command line refuses a heap limit, so
every build adds ~445 MB beside the server, and it adds 88 MB to the image; its arm64 build was not
tried. A loader cannot work: Truffle keeps each loader it found a language through in a static map
(`LanguageCache.runtimeCaches`). Not tried: resetting the library's nodes by reflection, or a patched
pkl-core, both of which lean harder on pkl's insides than calling its public methods does.

If the workaround stops working the output stays right and the memory comes back, which at 256M can
run out. `PklUnpinnedSuite` fails first: when a finished evaluation is still held, and when pkl has a
method taking a function that `unpin.pkl` does not call.

**Worth asking again if** pkl clears or scopes its shared library (then delete `unpin.pkl`), or its
native binary takes a heap limit.

## Inlining the framework's stylesheet

2026-12-28, at 8e6ad3ef. **Not worth doing.**

**Question.** Lighthouse lists BeerCSS as the longest request the first paint waits for. Would
inlining it, and the text font's sheet, paint sooner?

**How.** A test page behind a proxy that gzipped and made the change, in Chromium on a first visit
with nothing cached. Slow is 1.6 Mbit/s, 150 ms and a quarter of the CPU speed (2 loads each);
Wi-Fi is 30 Mbit/s, 5 ms and half the CPU speed (4 loads each).

| First paint, gzipped | Linked | Inlined |
|---|---|---|
| No chart, slow | 708-716 ms | 620-640 ms |
| No chart, Wi-Fi | 76-100 ms | 80-100 ms |
| A chart shown, slow | 2048-2056 ms | 2052-2104 ms |

**Verdict.** At most 0.1 s, once per device, for some 17 KB more in every page. Whether the answers
are compressed at all is what counts: without gzip the first row is 1.9 s and the last 6.6 s.

**Reopen if** the sheet grows by a lot, or pages stop being served compressed.

## Sharing a node's render between viewers

2026-12-29, at 10f7c66c8. **Not worth keeping:** it was built, and is taken out.

**Question.** A cache per dashboard held each node's last HTML, keyed by its byte slots' values, so
that viewers woken by one change shared a card's render. What does it save?

**How.** What uses it was counted on a real site. The cost is `RenderBench`'s `resumeMorphs` and
`resumeMorphsFanout`: one and ten viewers pulling a tick that moves the HTML of 20 cards, with and
without the cache, taking turns.

**Numbers.** 2,048 of the site's 2,147 live values are signals, which never touched the cache. The
other 99 are in more-info popups, so it helped only when two browsers had the same popup open.

| 20 cards' HTML moved | With | Without |
|---|---|---|
| One viewer | noisy, 85 KB | 65 µs, 85-87 KB |
| Ten viewers | 213 µs, 384 KB | 301 µs, 522 KB |

**Verdict.** About 4.4 µs a card, for ten viewers together. Against it stood a key, eviction by viewers
on two windows, emptying on a swap, two suites, and a rule for every reader. The page's own walk and a
host's fill never went through it (#130, #224): a flip's fill is about 730 µs at ten viewers, once in
a while.

**Worth asking again if** cards' HTML moves often with many viewers on the same page. One render per
change set, handed to every session at that version, would then be the simpler shape to try.

## A shared base for cards that are a row

2026-12-29. **Not worth doing.**

**Question.** The tile and the slider both lay out an icon, a label and a reading in a row. Would one
base class for them make the library smaller?

**How.** Built on both cards; every golden stayed the same.

**Verdict.** 58 lines added and 64 removed, for a `row.` prefix throughout both cards and a special
case in `ActiveNode`.

**Worth asking again if** a third card needs the same row with the same options.

## A typed expression tree

2026-12-29. **Not worth doing.**

**Question.** The build types each expression and the compile types the nested ones again. Would typing
that answers a tree, which the compile then lowers, be less code or make a failing compile
impossible?

**How.** Read through, not built. The times were measured on a real site's 11,049 expressions.

**Numbers.** About 25 lines would go (the CEL iterator through `Evaluator.build`, `read` and `step`),
and a typed copy of every source and step that holds an expression is at least as many. Typing the
whole site takes 2-3 ms warm. Picking each comparison at build saves 3-4 ns each time it runs.

**Verdict.** Every expression is already type-checked and its CEL compiled before a dashboard is
served, so there is no safety to gain. The compile could still fail: a posted value read outside a
call is found there, not by the types. `StepsSuite` holds that every chain of three steps answers its
declared type.

**Worth asking again if** typing shows in a site's build time, or the build and the compile disagree
about a type.

## Cards written as `row { cardA { … } cardB { … } }`

2026-12-31. **Pkl cannot say it.**

**Question.** Could a page be nested blocks, a card's name and its body, with no call, no `new` and no
parentheses?

**How.** Each shape evaluated against a real home (Pkl 0.33.2), beside the same row written as today, and
both language servers asked what they complete in it.

**Answer.** In a body, `cardA { … }` is the property `cardA`, and a property is there once:

| Shape | |
|---|---|
| `row { entityCard { … } entityCard { … } }` | `Duplicate definition of member` |
| `c.entityCard(e) { … }` | a syntax error: an amended call needs its parentheses |
| `new c.Row { c.title("a") }` | `cannot have an element`: a typed object takes properties alone |
| `c.row(new { new { entity = e } })` | nothing says which card it is |
| `tiles(new { [e] { icon = "…" } })`, a `Mixin` of a `Mapping` | the same page as today, and completed; an entity is there once, and all are one kind of card |

Pkl's maintainers find `{}` alone
[too hidden, and ambiguous](https://github.com/apple/pkl/discussions/419).

**Worth asking again if** Pkl drops the parentheses of an amended call, or lets a typed object have
elements. [`foo.bar { }`](https://github.com/apple/pkl/issues/423), planned for 0.34, does neither.
