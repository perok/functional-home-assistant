# Plan: the live path driven by sources

How a change becomes bytes in a browser, rebuilt around **sources** (what can change a page)
instead of around the screens being watched. Today the per-slug recorder decides, at write time
and for every session at once, what is shown, and logs only that; most of the live path's special
cases exist to cover what that leaves out. Measured on the maintainer's two floor dashboards: a
changed entity reaches one node (median; at most three), no change moved a node's bytes (every
live update was a signal), and about 1,070 of a 1,116-entity house is on neither floor. The work
per change is small; the shape is what costs.

**State:** stage 1 built and CI green (`live-sources-cursor`, draft #761, step 1: one cursor),
stacked on #759 (`ring-relevant`). Stage 2 built and CI green (`live-sources-index`, draft #762, step 2:
one index). Stage 3 built (`live-sources-log`, draft #763, steps 5 and 6: the source log, choices as
sources; the per-dashboard step ~1.3 µs a frame against the recorder's 4.5), CI green. Stage 4 in
progress: step 3 built (`live-sources-fields`, draft #764, field keys: an attribute nothing reads
wakes no session); step 4 built (`live-sources-cel`, a CEL over `value` keys the fields it names:
182 of the house's 204 whole-entity CEL reads); next step 7 (`live-sources-signals`).

The long-term aim is a core that is generic over sources: HA state, a session's choices, fetch
answers, and later a clock or a calendar, each added without touching the core. HA stays the main
source; nothing here removes it from the model, but no new code reads an entity id where a source
key would do.

## Working this plan

Stacked, one stage at a time. Each stage is led from a fresh session, on a branch stacked on the
previous stage's last branch, with a draft PR; it is done when that branch's CI is green and the
State line above says so.

| stage | steps | branch | led how |
|---|---|---|---|
| 0 | the plan | `live-sources` (#760) | done |
| 1 | 1, one cursor | `live-sources-cursor` (#761) | built |
| 2 | 2, one index | `live-sources-index` (#762) | built |
| 3 | 5 and 6, the source log and choices | `live-sources-log` (#763) | built |
| 4 | 3, 4, 7 | `live-sources-fields`, `-cel`, `-signals` | a worker per step; the lead gates each |
| 5 | 8, fetch as a source | after a design round with the maintainer | — |
| 6 | 9, pacing; then the whole-plan bench sweep, the docs section, and this plan deleted | `live-sources-pacing` | the lead |

- **A stage ends by starting the next.** Its lead's last act is the start instructions for the
  next stage, at the end of its final message, ready to paste into a fresh session: the branch
  to stack on and the new branch, what to read, who does what, the gate, and whatever this stage
  learned that changes the next. A stage that changed the plan rewrites it in place first.
- **Gate per step:** the tests below; the step's benches `-f 3 -wi 3 -i 5 -w 2s -r 2s -prof gc`
  before and after on one machine, numbers in the commit message; the architecture doc,
  terminology and ADRs updated in the same commit as the code. Locally
  `sbt 'fh-datastar-view/testOnly * -- --exclude-tags=Slow'` (no browser driver here); the smoke
  suites in CI.
- **Whole-plan bench sweep, before the plan is deleted.** Each step measures only against the
  branch below it, so drift across the stack goes unseen (stage 2 slowed `publish*` and step 5
  undid it; `selectChange` rose ~10% in stage 3). The last stage runs #759's base against its
  own last branch on one quiet machine, same flags: all of `RenderBench`, `VarWriteBench`,
  `SessionStepBench` and `FetchBench` (benches renamed or retired along the way mapped to their
  replacements), plus the bytes a house frame sends. The numbers go in the docs-section commit,
  with every regression accepted along the way listed with its reason.
- **Tools:** Metals MCP first for Scala lookups, compiles and single suites; sbt for whole-module
  runs and benches.

## Principles

A change that breaks one of these is going astray. They move into the architecture doc as a
section of its own when the last step lands (§ Docs), and the ADRs point to it.

1. **Sources drive everything.** A source gives keys, a scope (shared, or per session), its
   current value, and reports only real changes: it owns its "is different". Adding a source
   touches the source and the index, nothing in the core.
2. **The log is on the source side and blind to screens.** One per process: a source key → the
   version it last changed at, latest wins, no values (they stay in the source). Nothing about a
   dashboard, a node, a session or a screen is in it. Shared sources share one version counter.
   Per dashboard, a change costs a key filter and the decision cache's upkeep, nothing more.
3. **"Shown" is asked when a session reads, for that session.** Keys since its position → index →
   derivations → those on its own screen (a `TreeIndex` range check). Nothing decides visibility
   for sessions at write time. Hidden work is never done; becoming shown sends the subtree whole.
4. **One path for every source.** A state change, a choice and a fetch answer go the same way:
   key → index → derivations → screen → patch.
5. **Scope comes from what a derivation reads**, per derivation (ADR 0033's "decided where its
   most local source lives", made general): a set, a pick, a gate or a slot reading only shared
   sources is made once per version for every session; one reading a variable is made per viewer
   values, shared by sessions on equal values; a plain variable is a lookup. Known at build,
   never from who is watching.
6. **Relevance is exact before anything reruns.** A derivation reruns only when a key it reads
   changed: the state, or one attribute. A change nothing on a screen reads wakes nobody and sends
   nothing. A repeated value is acceptable only where a transform maps two inputs to one output.
7. **The output kind picks the patch.** A signal value → a signal patch; a node's render → a
   morph; a host's decided keys → host steps against what the session shows; newly shown → whole,
   signals included. Nothing is patched inside a range another patch of the same send sends whole
   (a fill, a place, a leave). Morphs never nest: a morph is a node's own html, and structure is
   never a morph target.
8. **Caches are performance only.** `RenderCache`, the decision tables, the signal memo, the
   fetch caches: keyed by what they read, added or dropped per kind on measurement, a memo rather
   than single-flight unless measured otherwise (ADR 0012). Turning one off must not change what
   a browser ends up showing. A send is consistent because it reads ONE snapshot (the store's
   version and its answers), not because a memo decided once.
9. **A session keeps three things.** Its choices (a source; the URL's `v.` params mirror them).
   Its cursor: the send number, the one id a reconnect echoes; `position` is how far it has read
   the log. And what its browser shows of the structure: each host's shown roots, in order
   (`shows`), each entry stamped with the send that set it, which host steps are planned
   against. The byte values and signals it was sent are a cache (8). A reaped session repaints.
10. **The first paint is complete** (architecture §0). Unchanged; restated because a log redesign
    is where a hole-then-patch would get in.

## Architecture (target)

```
GLOBAL (one per process)
  HA feed ─► store (current values) ─┐
  fetch provider (answer caches) ────┤  each source says "is different" itself
  clock, … ──────────────────────────┤
                                     ▼
  SOURCE LOG  key ─► version   latest wins · no values · one counter for shared sources
                                     │ each new version
PER DASHBOARD (static after build)   ▼
  index: key ─► derivations (slot value · decision · render · host), each with its scope
  changed keys ∩ index? ─► advance the decision cache, ring the doorbell (coalescing)
  caches (performance only): RenderCache · decisions · signals
                                     │ a ring, or the session's own choice
PER SESSION                          ▼
  keys since position ─► index ─► derivations on MY screen
    ─► evaluate at one snapshot (shared through the caches) ─► patch by kind:
       signal ─► signal patch · render ─► morph · host ─► steps vs shows · shown ─► whole
  holds: shows (+ cached values sent), each stamped with its send number · position
  a choice is a per-session source: same index, same path, not paced
```

What moves against today's map (architecture §1): the `FragmentLog` leaves the slug for the
global scope and holds source keys, not places; the recorder's plan and record go, leaving a key
filter; the session's pull reads keys instead of places and keeps its planning.

## Sources: where each lives

| source | key | scope | "is different" | versioned by | in the shared log |
|---|---|---|---|---|---|
| HA entity | a field (the state, or one attribute); the entity when it appeared, left, or is read whole | shared | the store compares content (`sameContent`), then only the fields some renderer reads | the store's version | yes |
| HA health | — | shared | a `healthy` flip | — | no: its own signal, restated on every opening (step 1) |
| choice | the variable (`VarKey`) | the session's | a write that changes the value | the session's send number | no: the session's own path (step 6) |
| fetch answer, fixed request | the request | shared | the answer against the cached one (step 8) | the store's version | yes (step 8) |
| fetch answer, a variable picks the window | the request at the viewer's values | per viewer values | the same | the send number | no: the session's path (step 8) |
| clock, calendar, … (later) | e.g. the minute | shared | a tick | the store's version | yes |

A source shared by every session writes the shared log under the one version counter; a source
of one session's never does, and its change runs on that session's owner. Both reach the same
index and the same patching.

## Vocabulary

- **source**, as the value model already uses it (`Value.Entity`, `Var`, `Fetch`), now also the
  runtime thing that changes and is logged. **Source key**, **source log**.
- **derivation**: anything computed from sources: a slot's value, a decision, a render, a
  host's keys. Not "cell" (ADR 0008: a card's root element) and not "input" (a node's CEL
  inputs).
- **session**: the server's record of one tab. **Viewer values**: the choices a derivation is
  kept per. The runtime docs stop saying "per connection", "per client" and "per tab".

## Tests: how to tell we are on course

**Must hold.** A change here means we strayed, unless it is listed as intended below.
- `OracleSuite`: whatever the steps, what a viewer was sent, applied in order, is a fresh render.
- `AckedResumeSuite` (sent ≠ applied), `ViewerDecisionsSuite`, `PklDashboardBehaviourSuite`,
  the goldens, the CI smoke suites.
- `RenderCacheContentionSuite`: one render a frame across viewers and tabs.
- `LiveStreamSuite` and `ResumeSuite` where they assert what a client gets.
- Nothing inside a range sent whole is also morphed or planned.
- Benches within error: `resumeSignals`, `resumeSignalsFanout`, `ownerStep`, `viewerPull`,
  `tabFlip`, `selectChange`.

**Intended behaviour changes**, so they are not mistaken for straying:
- A reconnect after a stretch nobody watched resumes instead of repainting (`BeforeGap` goes).
- A reconnect whose session was reaped repaints, even while another viewer kept the slug
  recording (step 1: the resume needs the session's position and stamps).
- Every opening carries `_haDown` (step 1).
- A member that left and came back between two pulls sends its changed nodes, not itself whole;
  so does a pick's case flipped away and back (A → B → A), which a host held and decided both
  plans as nothing (agreed 2026-12-02: `LiveStreamSuite`'s superseded flip sends nothing).
- A transform mapping two inputs to one output may resend its signal.

**Rewritten or deleted**, since they assert mechanism:
- `FragmentLogSuite`, `SharedPassSuite`, the `Server.Recorded` assertions (#759), `Coverage` and
  `Watched`.
- `ResumeSuite` cases asserting a gap's repaint or the log's contents ("a hidden case logs
  nothing").
- `ReconnectSuite`'s and `KeptSuite`'s `Kept`, backlog and keepalive-frame cases.
- `TestServer`'s `served` and `record` (they wait on the recorder and `covered`).
- The `publish*` benches, which measure the recorder that goes.

**Added**, each holding a principle:
- An attribute nothing reads wakes no session (6).
- A narrowed CEL read's value is unchanged by any change outside its fields (6).
- `OracleSuite` steps that change a screen while a hidden change lands, reconnect after nobody
  watched, and take a member out and back: each converges without a repaint (2, 3).
- `OracleSuite` with the caches off ends at the same pages (8).

## Steps

1, 2 and 9 stand on today's design; the rest build on what comes before them.

### 1. One cursor: the send number (replaces `Kept`, #756)

**Why.** A reconnect's cursor is `(version, batch)`, and a frame lost in flight resumes over a
snapshot of `holds` kept per batch (`Kept`, ~390 B an entry, up to 256), beside a backlog for a
session with no stream and a keepalive that moves the version. The store version cannot be the
cursor: a choice moves none, and pulls are sent out of version order. The send number can.

**Shape.**
- **The number travels with what it covers.** Every batch that changes `holds` (the document,
  an opening, a pull, a repaint, a choice) takes the next send number and ends with a frame
  carrying it, on the session's stream, in step order (as #743 does). The client's cursor moves
  only on that frame. A choice's POST stays `204` or its refusal: its ack is its batch on the
  stream (the closing number and the commit signal). Putting the number in the POST's response
  would give the client a number whose frames travel on another channel, so it is not done.
- **One stamp per hold entry**: the newest send that touched any of its facts (bytes, a signal,
  a host's list), taken by `Held.merge` as the max. Forgetting an entry only costs a resend, so
  a whole entry going when one of its facts was newer is safe; a stamp per fact would save
  bytes on a rare path and is not done. Facts that build on each other are written by one
  send (a fill's claims and its host's list, a place's subtree and the list), and a removal
  (a leave, a fill dropping a subtree) always changes its host's list, so the host's stamp
  covers what was removed.
- **A reconnect echoing `n`** forgets every entry stamped after `n` and owes those places again
  (forgotten nodes morph, forgotten hosts fill), together with what the log names after
  `position`. The forgotten places are candidates of their own (`Patches.resume`'s
  `forgotten`): the log, read from after the position, does not name what a lost batch changed.
  `position` is not rolled back and nothing is snapshotted, so any `n` the session sent works;
  one it never sent repaints.
- **Carried choices seed only an unpainted session** (one minted for a forgotten `conn`). A live
  session's choices are all of them: a choice cleared while down is an absent key the page still
  carries, and adopting it reopened a closed popup (OracleSuite: Press, Drop, Back).
- **An opening restates the session-wide signals**: the committed variable values and
  `_haDown`. That also covers a banner frame lost in flight, which today is not resent.
- **The client's cursor shrinks** to the head and style hashes and the send number, beside the
  `conn` it already names. `logId` and `version` go: the server knows the session's painter and
  position, and an unknown `conn` (a restart, a reap) repaints.
- **The keepalive is a comment**, only to keep the stream open.
- A session with no stream sends nothing and owes it on attach.

Deleted: `Kept`, `SessionState.kept`, the backlog and its void rule, `told`'s version half, the
keepalive's version frame, the `logId` and `version` cursor signals, and the log's id.

**Gate.** `AckedResumeSuite`; `ReconnectSuite`'s lost-in-flight cases resume; `OracleSuite`
with lost frames; `ownerStep`, `resumeFlipOne` within error.

### 2. One index: source key → derivations

**Why.** Six indexes and four kinds of dirty mark, one per derivation kind, all keyed by entity
id: `componentsFor`, `members.binding`, `containersBinding`/`containerComponentsFor`,
`picks.dirtied`, `gatesReading`, and `VarGraph.readersOf`/`picksDecidedBy` for variables.

**Shape.** A `SourceKey` (an entity, a variable; fields and fetches come in 3 and 8) and one map
from it to derivations, each with its kind and scope, built at index time. Today's callers read
it. Byte-identical.

**Gate.** Every test unchanged; `publish*` and `VarWriteBench` within error.

### 3. Field keys

**Why.** A change to an attribute nothing reads (`linkquality`, `last_seen`) logs the entity's
components and wakes every session showing them (~23 µs each, #759's numbers), which then send
nothing only because they hold the signals.

**Shape.** A key per field (the state, or one attribute) for the reads the build knows: `Part.State`
and `Part.Attr`. A whole-entity read keys the entity, meaning any field. The store's change says
which fields moved, comparing only fields some index reads.

**Gate.** The new "an attribute nothing reads wakes no session" test; a bench of an unread
attribute's frame.

### 4. Narrow CEL reads to fields

**Why.** A whole-entity CEL slot counts as reading every field. On the overetasje floor there are
159, each reading one attribute by a fixed key.

**Shape.** A build step walks each CEL step's syntax tree (as `Cel.identifiers` does) for
`value.state`, `value.attr.k`, `value.attr[?'k']`, `value.attr['k']` and `'k' in value.attr`. When every use of `value` is one of those,
the read narrows to those fields; anything else (`value` passed whole, a computed key) stays
whole. Opt-in by construction: narrowable CEL narrows, nothing else changes.

**Gate.** The narrowing property test; the build's timing on the house dashboards.

### 5. The source log, read by each session

**Why.** The recorder decides "shown" for every session at write time and logs only that. Its
gaps are covered by `skipped`/`seeded`/`BeforeGap`, `Coverage.Swept`, the A → B → A rule and a
plan per distinct viewer values.

**Shape.**
- **The log is part of the store's state**: key → version and version → keys, latest wins (a
  key moving leaves its old version's bucket), so it is bounded by the keys and `since` costs
  what changed. It is written in the same `Ref.modify` as the values, so a snapshot always
  carries a log complete up to its own version: the doorbell's `covered` and the "ring after
  the write" ordering rule go.
- **Per dashboard, one fiber on the store's frames**: the frame's changed keys looked up once in
  the index (step 2). The same lookup rings the doorbell when any derivation reads a key, and
  marks the decisions those keys dirty as it advances the decision cache. The index itself is
  static; nothing in it changes per frame. A session reading a version the cache has not
  reached decides afresh, as an older version does today (a cache miss, principle 8). A stable
  set the last version held is made at the new one from the changed entities alone
  (`MemberGraph.keepWarm`, upkeep only); an ordered or limited set, or one reading a fetch or a
  variable, waits dirty for its reader.
- **A session**: keys since `position` → index → derivations → on its screen
  (`Renderer.owedBy`) → the `owe` and `patches` it runs today. A reconnect adds only the places
  its echoed send forgot; the screen sweep goes, since the log names every change since the
  position.
- **The log starts with the process.** A renderer swap (a dashboard edit, or a failed dashboard
  becoming ready) repaints every session, since `holds` is in the old renderer's numbering.

Deleted: `FragmentLog`, `Patches.plan`/`record`, `recordFrame`'s screens and plans, `Coverage`
(and the reconnect's screen sweep), `Watched`, the again rule for a logged root (a forgotten
key keeps it), `Server.Recorded`, the doorbell's `covered`, `RepaintReason.OtherLog` and
`BeforeGap`. The `publish*` benches price the dashboard step and the first reader's set
decisions; `publishHouse` is a house frame (one read entity among unread ones).

**Gate.** The must-hold list and the added `OracleSuite` steps; the rewritten suites;
`resumeSignals`, `resumeSignalsFanout`, `viewerPull`, `ownerStep` within error; a bench of the
per-dashboard step on a house frame.

### 6. A choice is a source

**Why.** A write has a path of its own: `VarGraph.readersOf`, `picksDecidedBy`,
`Patches.written`.

**Shape.** A write is a change to the session's variable key. It is never in the shared log: the
session's owner runs it straight through the session's path (index → derivations → screen →
patch), unpaced, and its batch takes a send number like any other: `Server.commitVars` runs
`Patches.resume` for `SourceKey.Var`, the session's position untouched. Deleted:
`Patches.written`, `Server.reached` and `Server.Reach`; `readersOf` and `picksDecidedBy` stay
only for the write's "nothing you are shown reads it" refusal.

**Gate.** `tabFlip`, `selectChange`, `ViewerDecisionsSuite`, `OracleSuite`.

### 7. Held signals go

**Why.** After 3 and 4, a signal reruns only when a field it reads moved; the held copy only
stops a repeat.

**Shape.** Every relevant signal on screen is sent; `Held` keeps `shows` and the byte values
(morphs are large; dropping those is a measurement of its own).

**Gate.** The caches-off `OracleSuite`; `resumeSignalsFanout`; the bytes a house frame sends.

### 8. A fetch is a source

**Why.** A fetch is a source in the value model (ADR 0031), but in the runtime a moved answer
wakes no node (architecture §8). It is the first source besides HA's and the variables, and the
proof of principle 1.

**Shape.** To design in a round of its own first: a fetch key (its request), the answer cache's
"is different" on a refetch trigger (a key it reads, its bucket rolling), into the source log
when shared, into the session's path when a variable chooses it.

**Gate.** `SinceStartBarSuite`'s unmoved bar is not resent again: until a fetch answer is a source,
step 7 lets its cached answer repeat, because the signal reads the entity its window names.

### 9. Send pacing

A minimum gap per session after each pull (`pull *> outlet.drained *> IO.sleep(gap)`) folds
whatever lands in it into the next pull. A choice is not paced. Configurable per session later;
where the value comes from is to decide.

**Order:** 1, 2, then 5 and 6 on one branch, then 3, 4, 7, then 8 and 9. 5 and 6 rewrite the
same suites (the session path, `Patches.written`), so they are rewritten once. 3 comes after 5 so
field keys go into the source log directly rather than into the recorder that 5 deletes. 3 and 4
come before 7 (principle 6). 1, 2 and 9 touch no suite another step rewrites.

## Docs this plan rewrites

Each step changes the docs its code changes; this is where they stray from the principles today.

| Doc | Says today | Against |
|---|---|---|
| architecture §1, §2 | the recorder plans against watched screens; no session → `skipped` | 2, 3 |
| architecture §1a | "one versioned cache", "a version decides each thing once" so the pre-read and walk agree | 8 |
| architecture §1a | "work happens only where a dirty mark meets something shown": right, but "shown" must be the reading session's, at read time | 3 |
| architecture §2 (log, reconnect), §3, §4 | places by `Ix`, arriving roots, `Coverage.Logged` ("a miss is a recorder bug"), `Swept` | 2, 3 |
| architecture scopes table, §5 | per slug: recorder, `FragmentLog`, `Decided`; "per connection/client/tab" | 2 |
| architecture §8 | a moved fetch answer wakes no node | 1 |
| ADR 0011, change ledger | place → version per renderer, three kinds of place | 2 |
| ADR 0011, rejected | "an entity-level cursor + re-render on resume", for departing members a predicate cannot see; `Held.shows` answers that now, so the rejection is rewritten, not left to be cited against this | 2 |
| ADR 0011, cursor | `told`, `Kept`, the backlog | 9 |
| ADR 0012 | "the publisher records what moved"; "already has these bytes?" as the per-session question | 6, 8 |
| ADR 0033 | "a write is its trigger, as a state change is an entity's": right; the runtime follows in 6 | 4 |
| ADR 0031 | "a fetch is a source", in the value model only | 1 |
| terminology | Decisions "ask rather than decide again"; the changelog; the doorbell's `covered`; holds | 2, 8, 9 |

The last step adds the principles as a section of `docs/architecture-rendering-pipeline.md`
beside §0, points ADRs 0011, 0012, 0031 and 0033 at it, adds the vocabulary to
`docs/terminology.md`, and deletes this plan.
