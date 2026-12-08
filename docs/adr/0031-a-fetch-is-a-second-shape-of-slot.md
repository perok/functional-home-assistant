# ADR 0031 — A fetch is a second SHAPE of slot, and what its answer becomes is the transform's

A slot whose value comes from a provider is a different SHAPE from a slot that reads state — not a
state slot with extra fields. And a provider FETCHES: how its answer becomes what the card puts in
the hole is the slot's step, not the provider's business.

A fetch is a source like any other on the live path: its key in the shared log, one path for every
source, a tick coarser than its answer — the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (1, 4, 6).

## Context

Every slot value was a transform over one entity's current state, free to read. History is not: it
lives in HA's recorder, takes a round trip, is parameterised by entity and window, and is
**immutable below its newest point**.

## Decision 1 — a fetch is a source; validation produces two shapes

A reading's source may be a fetch, and validation turns a slot into one of two shapes — a state
slot or a fetch slot — that every site classifying a slot matches on.

**Why a shape and not fields.** Hung beside a state slot's fields, a fetch needed four guards
against combinations that should not have been spellable: read live, a sensor re-fetched its own
history every second; read once, the first chart froze forever; carried as a signal, kilobytes of SVG
rode every request. **When a value is re-read** and **where it comes from** are two axes, and
folding them fakes one with the other. With the split the guards delete, and a chart is not woken by
a state tick because a fetch slot has no entity to contribute — a property of the type.

## Decision 2 — the provider fetches; the transform draws

A provider answers `(version, json)`; how the answer is drawn is the slot's step (`json`, `chart`).
`entity` and `window` are the question, the rest is presentation. What fell out:

- **The `json` stage is the third-party contract**: the provider's own JSON, `[x, y]` pairs, which
  is what someone using their own chart library reads.
- **One fetch per question, one drawing per (question, stage)**: two cards charting one sensor over
  one window at two sizes cost one fetch and two drawings, because the keys say so.
- **A drawn value needs no expiry**: it is a function of an answer, and a version names one. The
  ANSWER cache stays the provider's, because when an answer moves is the provider's policy (a
  bucket, a push, never).
- **A slot's type names its hole** (ADR 0034): a drawing is raw text, so its slot is `textRaw`; JSON
  reaches a text slot only through a step that escapes it.

## Decision 3 — a fetch is also a CEL input

A fetch can be read by name in a STATE slot's CEL (ADR 0034): the slot keeps its entity and its
wake, and its expression gets the answer as data. One fetch, one provider and one cache serve both.
History answers every reading; the chart stage thins to what a drawing needs, so a chart and a
computation over one window are one fetch.

## Decision 4 — what history reads is the author's, typed on the wire

A window is **raw rows** over a span, or **long-term statistics** over a span at a period, picked by
the author (`p.history.raw(1.h)`, `p.history.statistics(7.d, "hour")`); the server picks nothing.

- **Statistics are worth asking for**: a power meter's day was 847 KB of raw rows in 439 ms, and
  27 KB of 5-minute statistics in 43 ms — most of a cold popup open.
- **The bucket is derived, not a knob**: the period for statistics, a fraction of the span for raw
  rows; the newest bucket is held up to now, as HA's own chart does.
- **Typed on the wire, decoded straight into the request** — no string grammar parsed back out.
- **A node variable picks a window by key** (ADR 0033): a choice over the windows the fetch lists,
  with a key no case takes refused, never hidden behind a fallback.
- A period no shorter than its span is a build error: HA answers it with nothing, forever.

## Decision 5 — a moved answer is a change to the fetch's key

Only a provider knows when its answer moves, so a moved answer is a change to the fetch's key and
takes the path every source takes (ADR 0011): a number, an entry in the shared log, the slots that
read the key, each session's pull. Nothing wakes a page by a path of the provider's own, so a new
provider touches only itself and its keys.

- **The key is the fetch as the dashboard declares it.** A window written down is **closed**: its
  key is its one request. A chosen window is **open**: the declaration, with each variable it reads
  named by its declaration and its value left free; a reader's values close it into a request. Equal
  declarations are one key however many cards, sessions or dashboards read them, so a variable
  cannot multiply keys, and the requests under one are bounded by its listed windows.
- **The key is shared**, also when a variable picks the window: the variable is the slot's own read.
- **A request starts the ticks.** History keeps, per key, when the bucket asked under it rolls, and
  logs every key due at that instant, forgetting their requests: a window still read keeps ticking,
  one nobody asks for stops. The provider is told nothing about dashboards.
- **A tick logs without fetching.** A session renders a chart only if it shows it. Comparing answers
  before logging would be exact, but history's window slides at every roll, so nearly every roll is
  a real change; it would pay for a provider whose data is pushed.
- The standing cost: every open dashboard with a 1 h chart re-renders once a minute — correct,
  since the chart did change.

Rejected: **the provider ringing dashboards with a predicate** over its questions (a second way to
wake a page beside the log); **piggybacking the state tick** (a quiet house never ticks); **letting
the browser ask on an interval** (a server decision moved into the page, contradicting §0).

## Consequences

- **A provider is a case in a closed sum**, not a registration, and the Pkl core names no provider
  and no drawing stage: each provider's question is typed in its own module, the chart stage beside
  the cards that draw with it.
- **Decoding and validating are pure and separate from resolving**: a bad fetch or chart size fails
  wherever a dashboard is built, with no store, HA or JavaScript engine.
- **Identity is the first component of every cache key**, before any per-user provider exists:
  recorder data is permission-scoped, so a key without it is a permission leak. Reads use the
  add-on's identity today; the person's token, as taps use (ADR 0023), would cost a connection per
  user.
- **Two viewers on two windows evict each other's render-cache entry**, each a render.
- **A failure is the chart's, not the page's.** A fetch or drawing that fails or times out answers
  with an error label in the chart's hole (an empty data hole) and a version below any real one; it
  is remembered briefly rather than retried by every render, and recovers at its key's next tick.

## Open questions

- **A pushed provider needs INTEREST** (issue #774): a subscription costs an open stream, so it must
  end when nobody reads its question. Interest is per question, derived from the sessions' reads,
  acquired on the first reader and released a linger after the last; a first answer is awaited, so
  the first paint stays complete.

How a chart is DRAWN is [ADR 0032](0032-a-chart-is-bytes.md).
