# ADR 0031 — A fetch is a second SHAPE of slot, and what its answer becomes is the transform's

A slot whose value comes from a provider is a different SHAPE from a slot that reads state —
not a state slot with extra fields. And a provider FETCHES: how its answer becomes what the
card puts in the hole is the slot's step, not the provider's business.

A fetch is a source like any other on the live path: its key in the shared log, one path for
every source, a tick coarser than its answer. Those rules are the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (1, 4, 6).

## Context

Every slot value was a transform over one entity's current state, held in the `StateStore` and
free to read. History is not: it lives in HA's recorder, takes a round trip, is parameterised by
entity and window, and — the part that decides everything else — is **immutable below its newest
point**.

Two decisions came out of fitting that into the pipeline. They are here together because the
second only became visible after the first shipped, and reading either alone gives a misleading
picture of why the types look as they do.

## Decision 1 — a fetch is a source; validation produces two shapes

A fetch is a reading's source, `Value.Fetch(FetchTemplate)`. `Dashboard.validate` turns a slot into

```scala
enum SlotShape:
  case State(slot: BoundSlot)
  case Fetch(ask: SlotAsk)
```

and every site that classifies a slot matches on it.

### Why a shape and not fields

The first attempt hung `series: Option[String]` beside `transform`/`reads`/`signal`. It needed
**four guards**, which is the tell:

- `series` + `reads = live` puts the entity in `liveEntities`, so a sensor moving every second
  re-fetches its own history every second — correct output, silent cost;
- `series` + `reads = once` freezes the first chart in a process-wide memo keyed by entity;
- `series` + `signal` puts kilobytes of SVG into every action POST and every SSE reconnect;
- and the `once` memo needed an explicit bypass in `buildPlan` on top of the validation.

Four rejections of combinations that should not have been spellable. **`reads` answers *when is
this re-read, and does reading it wake the node*; a fetch answers *where does this value come
from*.** Two axes, and folding them fakes one with the other.

With the split, the guards do not get fixed — they **delete**. A `SlotShape.Fetch` has no `reads`
and no `signal` to read, so the combinations are unreachable rather than rejected. The property
that matters most falls out of the same fact: both entity lists are built from STATE slots, so a
fetch slot has no entity to contribute and **a chart is not a candidate on a state tick**. Nothing
arranges that; it is a property of the type.

### What is checked rather than made unrepresentable

`reads` is INERT on a fetch slot, which raises what the wire should SAY. It says `onRender`,
derived by the Pkl default and checked at build time — not because anything acts on it, but
because `"reads": "live"` beside a fetch is a lie the document tells whoever reads it, a
third-party tool included.

## Decision 2 — the provider fetches; the transform draws

The first build had the provider answer with markup: `Fragment(version, html)`, with the chart
style riding in the fetch's params. That put the presentation of a fetched value inside the thing
that fetches it.

The division was already written down without the types being able to act on it: *`entity` and
`window` are the question; the rest is how it is drawn.*

So: `FetchResolver.answer` returns `Answer(version, json)`, `FetchRequest.History` is
`(entityId, window)`, and `width`/`height`/`unit` moved to the slot's chart step.

### Why a step, and not a new field

A step already answers *how does this value become what the card puts in the hole*. What differs
between the shapes is the SOURCE: an entity, or a provider's answer. A fetch slot's first step is
a stage the renderer runs: `Step.Json`, the answer as its provider sent it, or `Step.Chart`.
`SlotShape` keeps each on the shape that can use it. A chart is not a simple step: that tier's
rule is "a static lookup and TOTAL", evaluated without the engine, and a chart renderer is
neither. The types say where each goes (ADR 0035): a chart takes a series and gives raw text,
which only a `textRaw` slot takes, and `json` gives JSON, which no slot takes until `jsonText`
makes it text.

### What the split bought

None of this was designed separately; all of it fell out.

- **The `json` stage is the third-party contract.** It is the provider's JSON —
  `{"points": [[epochMillis, value], …]}` — which is what
  someone using their own chart library reads against, so the shape is the chart libraries':
  `[x, y]` pairs, ECharts' own data form, where a null value would be a break in the line. How a
  card gets the payload to its script is the card's business, not the contract's; one that lifts
  it into a Datastar signal must know that a null object FIELD deletes a signal, which an array
  entry never is.
- **The fetch/draw split is structural.** `FetchSnapshot.resolve` deduplicates one call per FETCH and
  one drawing per `(fetch, stage)` — `SlotRead` is that pair. Two cards charting one sensor over one window at different sizes cost one fetch and two
  drawings *because the keys say so*.
- **The staged-value cache needs no expiry, and no provider.** A series has a shelf life — it
  stops being current when its bucket rolls, which is what decides when a version moves. A staged
  value has none: it is a function of an answer, and a version names one, so `FetchResolver` keys
  every stage's output by `(question, stage, version)` and replaces in place. That is the half of
  the series cache's eviction it does not need (both are a `SharedCache`, told what retires an
  entry). The ANSWER cache stays the provider's, because when an answer moves is the provider's
  policy — a bucket, a push, never — and the runtime knows a version only as "same data, never
  goes back".
- **The raw-hole rule generalises.** It was "a fetch slot's value is markup, so its hole must be
  `{{{x}}}`". It is now every slot's: a slot declares its type, the type names its hole (ADR
  0034), and what the stages make must fit the type. A drawing is raw text, so its slot is
  `textRaw`; JSON reaches a text slot through `jsonText`, escaped, because it is an attribute
  payload.

## Decision 3 — a fetch is also a CEL input

A fetch can be read by name in a STATE slot's CEL, as an input (ADR 0034): the slot
keeps its entity, its wake and its signal, and its expression gets the answer beside `value`. A
fetch slot is the case with no entity, its answer staged into the hole; a value fetch is the case
with one, its answer read as data. One fetch, one provider and one cache serve both. A value fetch
is a `SlotAsk` with the `json` stage, counted among the node's fetches, so the pre-read and
the render key need nothing new.

History answers every reading, and the chart stage thins to about 300 before it draws. Thinning
keeps the shape of a line and drops the single reading a computation wants (a day of minute rows
thinned to 300 kept 100 where a countdown started at 101), and how many points a drawing needs is
the drawing's: so a chart and a computation over one window are one fetch. Thinning that is
cached at the provider, for a data card's payload, would be a stage of its own when one needs it.

## Decision 4 — what history reads is the author's, typed on the wire

A history fetch reads a **window**: `Raw(span)`, the recorder's rows, or `Statistics(span, period,
fallback)`, HA's long-term statistics. The author picks (`p.history.raw(1.h)`,
`p.history.statistics(7.d, "hour")`, with `providers.pkl` imported as `p`); the server picks
nothing. The four windows a chart used to be limited to (`1h`/`24h`/`7d`/`30d`) are now only
more-info's presets (`p.history.presets`). HA takes
any span, and statistics at `5minute` up to `year`.

- **Why statistics are worth asking for.** A power meter's 24 h of raw rows was 23,691 rows and
  847 KB in 439 ms over WS, all to draw 300 points; its 5-minute statistics were 287 rows and 27 KB
  in 43 ms. A popup waits for its fetches, so that read was most of a cold popup open.
- **`fallback` is off unless asked for.** Only an entity with a `state_class` has statistics, so
  without it such a chart draws nothing. More-info turns it on, because it shows any sensor.
- **No raw tail.** The newest bucket ends minutes before now (1–5 minutes at `5minute`, measured),
  and `Series.heldUntil` carries it there. HA's own more-info chart draws statistics the same way.
  Its cost: a sudden change appears at the next bucket, not at once.
- **The bucket is derived, not a knob:** the period for statistics, and a 720th of the span (at
  least a minute) for raw rows, which gives the presets 1 min, 5 min, 1 h and 1 h. Cache entries
  are the distinct windows on screen, and only an author adds one. A statistics bucket rolls a
  minute after its period ends (`Window.StatisticsLag`): HA writes the period's row seconds after
  the boundary, and a fetch in between would miss it for a whole period.
- **Only the types a line reads.** A statistics call names its `types`
  (`HomeAssistantApi.LineTypes`: `mean` for a measurement, `state` for a total); HA answers every
  type when none is named. So `StatisticPoint` holds each type as its own option rather than as a
  `min`/`mean`/`max` band, which a call asking for a subset would answer half of. A min/max band
  around the line asks for those two as well.
- **Typed on the wire, decoded straight into the request.** The fetch's `entity` and `window` are
  fields, decoded by circe into `FetchTemplate`, as the fast expressions decode
  (ADR 0028 point 3). The string `params` map parsed by its provider afterwards was dropped: a
  window would have needed a string grammar (`"7d@hour"`) parsed back out again.
- **A node variable picks a window by key.** A variable lives in a URL and a signal, so it holds a
  string; a `Chosen` window carries its cases, each a key and a window, and `Renderer.refusals`
  refuses a key no case takes (ADR 0033 has the `Choice` and its wire). Simple's `Match` was
  considered and rejected: it maps a live entity's state, which nobody controls, so it must be
  total, and its `otherwise` would hide a bad key instead of refusing it. A `Choice` keeps that
  difference: its `otherwise` is optional, and without one a key no case takes is refused.
- **A period no shorter than the span is a build error.** HA answers `hour` over one hour with
  nothing (measured), so the chart would be blank forever.

## Decision 5 — a moved answer is a change to the fetch's key

A provider is a source like HA's state, and only it knows when its answer moves: a bucket rolling,
a push arriving, or never. So a moved answer is a change to the fetch's key, and it takes the path
every source takes (ADR 0011): a number from the one counter, an entry in the shared log, the slots
the index says read the key, and each session's pull for its own screen. Nothing is woken by a path
of the provider's own, so a new provider touches only itself and its keys. The change is the
DATA's, not the drawing's: a `json` read of the same fetch is reached too.

- **The key is the fetch as the dashboard declares it** (`SourceKey.Fetch(FetchKey)`), worked out
  at compile (`Ready.Dashboard.fetchKey`). A window written down is **closed**: its key is its one
  request (`FetchKey.Closed`). A chosen window is **open** (`FetchKey.Open`): the declaration's
  content, and each variable its `by` reads resolved by the scoping rules (ADR 0033) to the
  dashboard, the declaring node and the name, its value left free. A reader's values close it into
  the request it asks; a `SlotRead` carries the key it was closed from. Equal declarations are one
  key however many cards, sessions or dashboards read them. The answer cache stays keyed by the
  request, so equal requests share one answer, and a `FetchSnapshot` holds answers by request and
  stage alone.
- **The key is shared, in the shared log**, also when a variable picks the window: the variable is
  the slot's own read (its `Var` key, in the session's log), not the key's. A tick for one window
  reruns the readers of the key's other windows too; their answer has not moved, so they send
  nothing.
- **A request starts the ticks.** `FetchResolver` hands the provider the keys closed into each
  request. History keeps, per key, the first roll of a bucket asked under it, and one fiber for the
  server's life (`History.ticks`, started in `Server.historyFetches`) sleeps to the earliest, logs
  every key due at that instant in one `StateStore.changed`, and forgets their requests. The
  readers it dirtied ask again, so a window still read keeps ticking and one nobody asks for stops:
  a dashboard edit, a variable switch and a closed dashboard need no telling, since a window
  nobody reads ticks at most once more. The provider is told nothing about dashboards.
- **A decision over a fetch is decided afresh after its key's tick**: the decision cache's table
  takes the fetch keys a set's guards and order, a pick's `by` and a `valueWhile` read.
- A tick logs without fetching. A session renders the chart only if it shows it, and one whose
  bucket did not move hits the caches. When exactly a tick fires is the provider's detail: it only
  bounds how stale a chart gets. Comparing answers before logging would be exact, and is later.
- The standing cost: every open dashboard holding a 1 h chart re-renders once a minute. Correct,
  since the chart did change, and it is new load on a house where nothing is happening.

Three alternatives were rejected. **The provider ringing the dashboards with a predicate** over
its questions (`moved: Stream[IO, Question => Boolean]`), touching every node whose ask could
resolve to a moved one. It works, and it is a second way to wake a page beside the log, with its
own rule for who is reached; through the log a fetch is one more source, and the core does not
change for it. **Piggybacking the state tick** is nearly free and does not fix the motivating case:
a quiet house never ticks. **Letting the browser ask** (`data-on-interval` on chart nodes) moves a
server-truth decision into the page, costs a request per chart per interval, and contradicts §0,
where the server decides what a client is owed.

## Consequences

- **A provider is a case in a closed sum**, not a registration: `FetchRequest`, `FetchTemplate`'s
  decoder and `FetchResolver`, all pointed at by the compiler. Same for a stage. There is no plugin story
  to pay for, and one `match` says in code what exists where a name→instance map says only what
  somebody remembered.
- **The Pkl core names no provider and no drawing stage.** `core/slot.pkl`'s `Fetch` holds only
  a `provider` String and `core/simple.pkl` knows only `json` and `jsonText`; the provider's question
  (`HistoryFetch`) and its windows are typed in the provider's module (`providers/history.pkl`, a
  tier of its own: ADR 0015), and the chart stage beside the cards
  that draw with it (`components/base/chart.pkl`). An unknown provider is a decode failure naming the known ones.
- **A provider is typed in the model, as a stage is.** `FetchTemplate` is history's question, and
  a second provider makes it a sum, as `FetchRequest` is. `Step.Chart` carries a `ChartStyle`,
  typed at both ends (`components/base/chart.pkl`'s `ChartParams`). Each is decoded with the wire, so
  no value is parsed twice.
- **Decoding and validating are pure and separate from resolving**, which removes the wiring
  hazard entirely. Checking a chart needs no store, no HA connection and no JavaScript engine, so a
  bad fetch or a bad chart size fails wherever a dashboard is built (both as the wire is decoded;
  a window's period against its span, and a chosen window's declared key, in
  `Dashboard.validate`), rather than wherever somebody remembered to pass a provider in.
- **Identity is the first component of every cache key**, before any per-user provider exists.
  Recorder data is permission-scoped, so a key that omits it is a permission leak rather than a
  performance bug — and retrofitting one is how that leak gets written. Today every read is the
  add-on's own identity and everyone shares. Whether it should be the person's token is open, and
  it is the same question issue #198 asked of taps — "what happens if we use the access_token we
  are given on login?" — which was closed without being answered in the code: every call is still
  the add-on's. For reads the cost is a second HA connection per user, and whether history is
  worth that is a judgement about cost, not a technical blocker.
- **Two viewers on two windows evict each other's cache entry.** The render key is a node's
  byte-slot values (ADR 0012), a chart's answer among them, so two sessions holding different
  reads hold different values and each install replaces the other's
  (`RenderCacheSuite`: a render each, every pull).

## Open questions

- **A pushed provider also needs INTEREST**, which history does not: a subscription costs an open
  HA stream, so it must end when nobody reads its question. History's ticks need none, since a
  tick forgets its requests (Decision 5). Interest is per question, not per session — a session's
  reads change while it lives (a tab closed, a variable set), and two sessions on one question
  share one subscription. It is derived, not stored: a session's held nodes, their asks, and its
  own values give its questions. A count per question acquires the provider's
  `subscribe(question): Resource` on 0 → 1 and releases it one session-linger after 1 → 0, so a
  reconnect or a tab flicker does not churn it. **A first answer is awaited**, bounded by
  `SharedCache.Timeout` and answered by the error label after it, like any answer — not a
  placeholder filled in later, which would break §0's complete render.

- **A failed chart recovers at its next tick.** Its failure is remembered for `FailureTtl` and
  then retried, but no change says the retry is due, so it waits for its key's next roll.

- **A failure is the chart's, not the page's.** A fetch or drawing that fails, or takes longer
  than `SharedCache.Timeout`, is answered with `Staged.failed` and a version below any real one,
  so the next good answer moves the render key. A chart's hole gets the runtime's error LABEL — the
  same structure as the library's `label`, styled by the base CSS every dashboard carries, so no
  card has to remember to handle it; a data hole is left empty, since it is escaped. The page and
  the live stream carry on; only a read that does not resolve — a wiring bug — raises. A failure is
  remembered for a short window rather than retried by every render, which would otherwise each
  wait out the timeout again.

## What this does not decide

How a chart is DRAWN — ECharts under GraalJS, and why not a browser chart — is
[ADR 0032](0032-a-chart-is-bytes.md).
