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
sources; the per-dashboard step ~1.3 µs a frame against the recorder's 4.5), CI green. Stage 4 built
and CI green: step 3 (`live-sources-fields`, draft #764, field keys: an attribute nothing reads
wakes no session); step 4 (`live-sources-cel`, draft #765, a CEL over `value` keys the fields it
names: 182 of the house's 204 whole-entity CEL reads); steps 7 and 10 (`live-sources-signals`, draft
#766, held signals go, and one numbering with the cursor a number in it). Stage 5
built (`live-sources-slots`, draft #767, step 11: a key reaches the slots that read it, a set's
nodes slot reads what its guard reads, the decision cache keeps its own stale table; `viewerPull`
-10%, `publish` -49%, resume benches within error), CI green; first on the branch, a forgotten session takes
its URL variables from the page's URL, and Back with no session repaints there instead of reloading.
Stage 6 built and CI green (`live-sources-fetch`, draft #768): step 8 (a fetch's key is its declaration, a request
starts its ticks; benches within error, `pagePrepass` +3%) and step 12 (a forgotten session resumes
from the shared log, a marker per renderer install). Stage 7 (`live-sources-pacing`): step 9 built
(send pacing, the gap 0 until measured); the sweep, the docs section, Later and this plan's
deletion follow.

The long-term aim is a core that is generic over sources: HA state, a session's variables, fetch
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
| 4 | 3, 4, 7, 10 | `live-sources-fields` (#764), `-cel` (#765), `-signals` (7 and 10, #766) | built |
| 5 | 11, slots and scopes in the index | `live-sources-slots` (#767), after a design round with the maintainer | built |
| 6 | 8, fetch as a source; then 12 | `live-sources-fetch`, after a design round with the maintainer | built |
| 7 | 9, pacing; then the whole-plan bench sweep, the docs section, Later filed as issues, and this plan deleted | `live-sources-pacing` | the lead |

- **Built steps are not rewritten.** A new step may redo what an earlier one built. The earlier
  step's text stays as built and names the step that redoes it; the principles, the diagram and
  the sources table always say where we are going.
- **Differing from the diagram or a principle is a stop.** Each stage checks the code and its own
  design against them, at its start and before it ends. If they agree, nothing is reported. If
  something differs, or a workaround has lost its reason, the lead stops and discusses it with the
  maintainer before building on. What the steps still to come will change is not a difference.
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
  It also prices the decision cache's upkeep for a change nothing reads: every dashboard still
  carries its decisions (who is in a set, which case shows) over to the new state, 0.45 µs and
  1.4 kB a frame (`publishUnreadAttr`, step 3). Correctness does not need it. To investigate then:
  one cache instead of one per version, a decision kept until a key it reads changes. Two readings
  of a set's changes as entries in the log, raised with the maintainer on 2026-12-05 and to revisit
  with them there, since reading 2 may have been misunderstood:
  1. **A key per set, no values**: logged when its members or their order moved, so a change that
     leaves the list alone stops at the set, and the pull reaches its host by that key alone.
     Decided at write time it is hidden work (3) and cannot hold a set a variable orders; decided by
     its first reader it is the decision kept above. The pull still plans against `shows`.
  2. **The steps themselves** ("X entered at 3", "Y left"), replayed from the session's number
     instead of planned against `shows`: one history for a set every session shares, against one
     `shows` per session. Against it, as read so far: the steps kept in order and trimmed, a session
     behind the trim filled, a variable-ordered set's steps in each session's own log, and a replay
     after a partial send placing a member twice (11). The direction table and the candidate set
     table rule it out today; revisiting it may change both.
- **Tools:** Metals MCP first for Scala lookups, compiles and single suites; sbt for whole-module
  runs and benches.

## The direction, and what it is not

Chosen (2026-12-02): **a log of what changed, which each session looks up**, where **only what
reads a change reruns, and a result is shared when everything it reads is shared**. The others
weighed, so that no part of one slips back in:

| direction | why not |
|---|---|
| a log of touched places, filtered by watched screens (the design before stage 3) | incomplete for every screen nobody watched; most special cases covered for that |
| a log of computed outputs | tied to one renderer's numbering, and computes what nobody shows. Its per-node stamps were carried into step 1 by mistake; step 10 removes them |
| the whole page morphed on every change | hundreds of kB a change; kept for repaints |
| each session re-rendering on its own | the same work once per session, and every reconnect a full render |

## Principles

A change that breaks one of these is going astray. They move into the architecture doc as a
section of its own when the last step lands (§ Docs), and the ADRs point to it.

**Two layers, in this order.**
- **Correctness:** what changed (each source's own "is different"), what reads it (the index), the
  logs and the cursor, and what a session's page shows. It is right with every cache off.
- **Performance:** the caches. They decide how often something is worked out, never what a page
  ends up showing.

1. **Sources drive everything.** A source gives keys, a scope (shared, or one session's), its
   current value, and reports only real changes: it owns its "is different". It knows which of its
   keys are read and nothing else about a dashboard: the store is told by each dashboard (`watch`),
   a fetch provider learns them from the requests it answers (step 8). Adding a source touches the
   source and the index, nothing in the core. The core asks for a key's scope, never
   its kind: a node variable is one session's today, and a global one would be a shared source.
2. **The logs are on the source side and blind to screens.** A source key → the number it last
   changed at, latest wins, no values (they stay in the source). Nothing about a node or a screen
   is in them. **Scope picks the log:** a shared source writes the shared log, one per process; a
   session's source writes that session's own log, which goes with the session. **One numbering:**
   every change takes the next number from one counter, whichever log it lands in. Nothing is
   pruned and nothing has a time limit: a log is bounded by its keys. Per dashboard, a change
   costs a key filter and the decision cache's upkeep, nothing more.
3. **"Shown" is asked when a session reads, for that session.** Keys since its position, from both
   logs → index → derivations → those on its own screen (a `TreeIndex` range check). Nothing
   decides visibility for sessions at write time. Hidden work is never done; becoming shown sends
   the subtree whole.
4. **One path for every source.** A state change, a variable change and a fetch answer go the same
   way: key → index → derivations → screen → patch.
5. **Scope comes from what a derivation reads**, per derivation (ADR 0033's "decided where its
   most local source lives", made general): a set, a pick, a gate or a slot reading only shared
   sources has one result for every session; one reading a session's source has one result per
   value of it, shared by sessions on equal values (two tablets sorting by name share one order);
   a plain variable is a lookup. Known at build, never from who is watching.
6. **Relevance is exact before anything reruns.** A derivation reruns only when a key it reads
   changed: the state, or one attribute. A change nothing on a screen reads wakes nobody and sends
   nothing. A repeated value is acceptable only where a transform maps two inputs to one output, or
   where a source's "is different" is coarser than its value (a fetch's key, logged without
   fetching when a bucket asked under it rolls, which reruns the readers of its other windows too,
   step 8).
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
9. **A session keeps its own sources, its cursor, and what its page shows.**
   - Its variables' values (the URL's `v.` params mirror them) and its own log.
   - Its cursor, in the one numbering: `position`, the last number it processed, and `sent`, the
     last it put on the wire. They differ when a processed change sent nothing. The page
     remembers the number that came last and echoes it on a reconnect.
   - Each host's shown roots, in order (`shows`), which host steps are planned against. No entry
     is stamped. The byte values it was sent are a cache (8).

   The session is dropped two minutes after its stream ends (`LingerWindow`). That bounds the
   session, not the log. A page that comes back later repaints, until step 12.
10. **The first paint is complete** (architecture §0). Unchanged; restated because a log redesign
    is where a hole-then-patch would get in.
11. **A send is one update.** A pull's patches, read at one snapshot, go out as several events and
    end with its number, so a page echoing `n` has every send up to `n` whole, and maybe part of a
    later one. What the logs name after `n` is sent again, so every part of a send must end the
    same however often it is applied: a signal, a morph, a fill and a leave do. Placing a member
    does not, so after a lost send a host is filled and a card's HTML goes uncompared: what the
    session remembers says what was sent, not what arrived (ADR 0011, statement 4).

## Architecture (target)

```
SOURCES            each names its keys and their scope: shared, or one session's
HA                 sends only the entities some dashboard reads
  ▼
STORE (one)        did a field some dashboard reads change?  no ─► log nothing
  ▼ yes            every change takes the next number from ONE counter
SHARED LOG (one)   source key ─► number      latest wins · no values · no time limit
  ▼                fetch answers (step 8) and a clock write here too
DASHBOARD          index: key ─► the slots that read it, and where their cards sit
  ▼                nothing ─► stop           something ─► ring its sessions (coalescing)
SESSION (one tab)  own log: the session's source key ─► number      the same counter
                   (node variables today; a change to one starts here, unpaced)
                   1. both logs since the last number processed
                   2. index ─► what reads those keys, on MY screen
                   3. work it out, at one snapshot; its scope is what it reads
                        reads only shared sources  ─► one result for every session
                        reads a session's source   ─► one result per value of it
                   4. patch by kind: signal · morph · host steps · newly shown whole
  ▼                the send ends with its number
BROWSER            applies it, remembers the number, echoes it on a reconnect
```

**A reconnect** echoing `e`:

| | sent |
|---|---|
| `e` is the last number sent | a normal pull: nothing was lost |
| `e` is older | the same pull from `e`: what both logs name after it, at its current value, by the kind of slot (7). What the session remembers of the page is not trusted, so HTML goes uncompared and a list whole |
| the dashboard was edited after `e`, or the session is gone | a repaint, or a reload when the head moved |

**A candidate set** has three parts, none of them in a log (which only says that lamp 3 changed):

| | where |
|---|---|
| the rule: who qualifies, the order, the limit | the dashboard, fixed at build |
| the result: who is in now, in order | worked out from the sources and cached (performance) |
| what this page was last sent, in order | the session's `shows` (correctness) |

An order the viewer picks is a node variable. Adds, removes and moves are worked out from the last
two, never logged: logged steps would all have to be kept, in order, and replayed when outdated.

## Sources: where each lives

| source | key | scope | "is different" | log |
|---|---|---|---|---|
| HA entity | a field (the state, or one attribute); the entity when it appeared, left, or is read whole | shared | the store compares content (`sameContent`), then only the fields some renderer reads | shared |
| HA health | — | shared | a `healthy` flip | none: its own signal, restated on every opening (step 1) |
| node variable | the variable (`VarKey`) | the session's | a write that changes the value | the session's own (step 10) |
| global variable (not planned) | the variable | shared | the same | shared |
| dashboard edit | the dashboard | shared | a new renderer | shared, as a repaint marker (step 12); until then the session knows what painted its page |
| fetch answer | the fetch as the dashboard declares it, resolved at compile: a variable it reads stays open, named by its declaration; one key however many cards, sessions or dashboards read it | shared, also when a variable picks the window (the variable is the slot's read) | a bucket of a window asked under it rolling, logged without fetching (step 8); a provider watching its data is later | shared (step 8) |
| clock, calendar, … (later) | e.g. the minute | shared | a tick | shared |

All are numbered by the one counter, and reach the same index and the same patching.

## Vocabulary

- **source**, as the value model already uses it (`Value.Entity`, `Var`, `Fetch`), now also the
  runtime thing that changes and is logged. **Source key**, **source log**.
- **open** and **closed** source keys: a key holding a variable reference, resolved at compile to
  its declaration with the value left free, is open; a reader's values close it into what the
  source is asked (a fetch's `FetchRequest`). A key with no reference (an entity's) is closed
  already. Generic over sources: a later source with parameters follows it.
- **derivation**: anything computed from sources: a slot's value, a decision, a render, a
  host's keys. Not "cell" (ADR 0008: a card's root element) and not "input" (a node's CEL
  inputs).
- **variable**: a node variable (`docs/terminology.md`), the source. A **choice** is only the value
  a viewer picked for one, and a tap is one of the ways to pick it. Steps 1 to 6 say "choice" for
  the source.
- **session**: the server's record of one tab. **Viewer values**: the variable values a derivation
  is kept per. The runtime docs stop saying "per connection", "per client" and "per tab".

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
  recording (step 1), until step 12.
- Every opening carries `_haDown` (step 1).
- A variable change also sends the HA changes waiting for that session (step 10).
- A member that left and came back between two pulls sends its changed nodes, not itself whole;
  so does a pick's case flipped away and back (A → B → A), which a host held and decided both
  plans as nothing (agreed 2026-12-02: `LiveStreamSuite`'s superseded flip sends nothing).
- A transform mapping two inputs to one output may resend its signal.
- A chart on an open page moves when its bucket rolls, with no HA change, and a tick that moved
  nothing for it (a bucket that rolled over unchanged data, or another window's of the same fetch)
  re-renders it and may resend a signal reading it (step 8).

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
- With no HA change in between, a variable change lost in flight is sent again, one that arrived is
  not, and a lost repaint repaints (9, step 10).

## Steps

1, 2 and 9 stand on today's design; the rest build on what comes before them.

### 1. One cursor: the send number (replaces `Kept`, #756)

*Built as below. Step 10 redoes the cursor and removes the stamps.*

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

*Built as below. Step 10 redoes what a reconnect reads.*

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

*Built as below. Step 10 gives the variable a log entry and a number.*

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

**Shape.** A signal on screen is sent when a key of the pull names a field it reads
(`NodePlan.signalReads`), and is compared with nothing. A card's HTML goes the same way: it is worked
out when a key names a field its HTML slots read (`liveFieldsAsBytes`), so a change only its signals
read never reaches it. `Held` keeps `shows` and the byte values, which then only stop a morph that
came out the same. The caches-off run uses
`Renderer(caches = false)`, the one runtime parameter allowed to exist for a test.

**Gate.** The caches-off `OracleSuite`; `resumeSignalsFanout`; the bytes a house frame sends.

### 8. A fetch is a source

**Why.** A fetch is a source in the value model (ADR 0031), but in the runtime a moved answer
wakes no node (architecture §8). It is the first source besides HA's and the variables, and the
proof of principle 1.

**Shape.** Decided with the maintainer (2026-12-05 and 2026-12-06):
- **A moved answer goes through the log** like any change, never by a wake of its own (ADR 0031
  rejects its earlier predicate shape).
- **The key is the fetch as the dashboard declares it** (`SourceKey.Fetch`), worked out at compile.
  A variable reference in it is resolved by the scoping rules (ADR 0033) to its declaration: the
  dashboard, the declaring node and the name. The value stays free, so the key is open; a reader's
  values close it into the request it asks (`FetchRequest`). Equal declarations are one key however
  many cards, sessions or dashboards read them, and a fetch reading no variable is the same key in
  every dashboard. The answer cache stays keyed by the request, so equal requests share one answer.
- **The key is shared, in the shared log**, also when a variable picks the window: the variable is
  the slot's own read (its `Var` key, in the session's log), not the key's. A tick for one window
  reruns the readers of the key's other windows too; their answer has not moved, so they send nothing.
- **A request starts the ticks.** `FetchResolver`'s history arm hands the provider the key with each
  request. The provider ticks a key when the bucket of any window asked under it rolls: it logs the
  key without fetching, every key due at that instant in one `StateStore.changed(keys)` (the next
  number, a frame like any other). A tick forgets the key's requests; the readers it dirtied ask
  again, so a window still read keeps ticking and one nobody asks for stops. A dashboard edit, a
  variable switch and a closed dashboard need no telling: a window nobody reads any more ticks at
  most once more. Before any request there is nothing to tick.
- **The provider is told nothing about dashboards.** The store keeps its `watch`; one watch for
  every source is Later.
- **Providers are global**: one cats-effect `Resource` each for the whole server
  (`Server.historyFetches` already lifts `History` to one), owning its answer cache, shared by every
  dashboard, and one ticking fiber, cancelled at shutdown. A new provider adds an arm to
  `FetchResolver`, as today, and nothing in the core.
- When exactly a tick fires is the provider's detail: it only bounds how stale a chart gets. A
  session renders the chart only if it shows it, and one whose bucket did not move hits the caches.
- **It redoes two parts of 11:** a slot reading a fetch is reached by the fetch's key, no longer by
  every key of its card (`SlotReads`' unkeyed slots go); and the decision cache's stale table takes
  the fetch keys a decision reads, so a decision over a fetch is no longer carried as made
  (architecture §8's first question goes).
- `docs/terminology.md` gets the open and closed source key, and a fetch's key as one.
- The entity triggers a fetch has today (`updateOnEntityChange()`) stay: they name its nodes already.
- Not built now: a provider watching its own data (a push arriving). It would log the same key.

**Gate.** A signal reading a fetch is no longer sent whenever its card is reached, only for its own
inputs or its fetch's tick (`SignalSlotSuite`). `SinceStartBarSuite`'s bar whole still repeats on a
countdown tick: its peak reads the countdown's state as well as the fetch (principle 6). A chart
shown on an open page moves when its bucket rolls, with no HA change (`ChartTickSuite`).
On a fake clock: a chart whose window a variable picks ticks at its viewer's window; a switch ticks
the new window at once and the old one stops after one more tick; a key nobody asks for stops
ticking. A decision over a fetch is decided afresh after its key's tick. `FetchBench` and the
`RenderBench` set within error.

### 9. Send pacing

*Built as below.*

Decided with the maintainer on 2026-12-06. A minimum gap per session after each doorbell pull that
sent something (`Server.paced`: pull, then `outlet.drained`, then `IO.sleep(gap)` only when the
pull sent frames) folds whatever lands in it into the next pull. A variable change is not paced,
and takes whatever was waiting with it. The gap is an in-code parameter, `SessionWindows.gap`,
0 (off) until a value is chosen from measurement; a per-session value from the page is Later.

### 10. One numbering, and the cursor is a number in it (redoes 1 and 6)

*Built as below.*

**Why.** The cursor is a send number, which says nothing about what changed, so what a lost send
carried is remembered by a stamp on every node. The stamps stood in for a log that kept only what
watched screens showed. Since step 5 the log names every change and can answer a reconnect itself.

**Shape.**
- **One counter, the store's version.** An HA batch takes the next number as today; a variable
  change and a repaint take one too. It is taken in the store's own `Ref.modify`, which returns a
  snapshot complete up to it, and **the send is rendered from that snapshot**: from a state read
  earlier, an HA change landing between the two would be counted as sent and never be. The counter
  starts from the clock, so a number from before a restart is older than any of this process's.
  Taking a number publishes no frame, so it wakes no other session, and the decision cache finds its
  tables by the entities (`Decided.at`), which a variable change leaves alone. A press of what is
  already chosen is no change and takes none.
- **The session's own log** is a `SourceLog` on `SessionState`.
- **One path.** A variable change writes the own log and then is an ordinary pull over both logs,
  so it lands behind the HA changes already waiting and sends them along (`Server.changed`, which an
  opening runs too); the commit signal still rides last.
- **The cursor.** A send ends with the number of the snapshot it read. `sent` is the last one on
  the wire, `position` the last processed.
- **A reconnect** as in the table under Architecture. When `e` is older than `sent`, the session
  drops its `holds` entries for what both logs name after `e` and then pulls as usual, so those
  parts go whole. `shows` cannot be trusted there: it says what was sent, not what arrived.
- **Every repaint takes a number**, an edit's and an opening's, and an older echo repaints. In a
  quiet house an edit changes no HA state, so without one a lost repaint would leave the page
  echoing the newest number, as if it had arrived. Whether an edit owes a repaint stays the
  session's own check of what painted its page (`Painter`, `Server.swapAnswer`).
- **`StateStore.watch` takes a number when it owes keys** (an edit that reads new fields). Logged at
  the current number, they would be missed by a session that a variable change had just moved
  there.

Deleted: `Held.sent`, `Held.upTo`, `Held.Stamp`, `Patches.resume`'s `forgotten`, and the `Send`
counter.

**Gate.** The must-hold list, `OracleSuite`'s lost frames above all; the added tests; `tabFlip`,
`selectChange`, `ownerStep`, `resumeFlipOne`, `resumeSignals` within error. ADR 0011, ADR 0017, the
architecture doc and terminology change in the same commit as the code, not before.

### 11. Slots and scopes in the index

**Why.** The path is one, but it still knows its kinds. The index keeps nine lists per key, one per
kind of reader (`Readers`), and stops at the card: the pull then asks each card again which of its
signals and whether its HTML a key reads (`NodePlan.signalReads`, `liveFieldsAsBytes`), matching
keys to entity reads by hand (`Patches.byEntity`, `named`, `touches`). `SourceKey.Var` is matched on
to mean "this session's". A set member's card is found by entity, not by field, and a card whose
HTML reads a variable is compared on every pull. A new kind of slot, a fetch key (8) or a global
variable would touch the core (principles 1 and 5). The gain is that, not speed.

**Shape.** Decided with the maintainer on 2026-12-05.
- **An entry is a slot.** Key → the slots that read it, each with where its card sits:
  `Reader(at, out)`, the card in `at` (`Place.Tree(container, card)`, `Member(set, clause,
  candidate, card)`, `Members(set, clause, at)`) and the slot's output in `out` (`Html`,
  `Signal(slot)`, `Nodes(gid)`). Every live read the server follows is a slot's: a value or cell slot, a
  node's inputs through the slots bound to them, `dependsOn` and `valueWhile` inside a slot's
  expression (a fetch slot's own included), a fetch's window and the variable choosing it, a set's or
  a pick's nodes slot on its host card, a tap's `seen`. Not in it: a slot bound to a variable's own
  pending or committed signal (`chosenSignal`), and a read made once at render (`onRender`, `once`).
  The slot's own kind picks the patch (7): a signal slot goes in the signal frame; a slot in the HTML
  morphs its card, once however many of its slots the pull's keys read (in card order within a key,
  distinct across keys), unless the HTML equals what `Held` has; a nodes slot plans its host against
  `shows`. A member placed this pull still sends all its signals, since its patch form carries none.
- **Until 8, a slot reading a fetch** is reached by every key that reaches its card, as today: a
  moved answer has no key of its own yet.
- **A set's nodes slot reads what the set reads**: each candidate's fields its guard and order read
  (`presenceReads`), the entity for a candidate appearing or leaving, and under a `limit` every
  member's; no longer each candidate whole, so an attribute nothing reads (`linkquality`) no longer
  plans the host (6). A pick's nodes slot reads its `by`.
- **Where a card sits** (`Place`): in the tree, static or in a case, shown as its container is; or
  in a set's members: the set, the clause, the card's place in a member (with the member's own case
  when the card is in one), and which members: every member (a key every member's card reads alike:
  one entry whatever the set's size), or one candidate (a key some candidates' cards read: one entry
  each). A member entry is checked against the members present when the pull reads, so an
  every-member entry of a top-level set costs the present members, never the candidates; a nested
  set costs its outer candidates, as `readingSets` does today.
- **The decision cache keeps its own table** of which cached results a key makes stale (today
  `dirtiedSets`, `dirtiedMembers`, the picks and the gates in `Readers`, and `PickGraph.marked` and
  `markedGates`), built from what each result reads, widened as today: a limited set's every member,
  a pick per viewer reading no entity always carried. The step reads it and the pull never does.
  `Renderer(caches = false)` also stops the carry, so every version decides afresh and the
  caches-off `OracleSuite` covers decisions too. The one known difference until 8: a decision over
  a fetch is carried as made (architecture §8). Checking a result on use instead is the whole-plan
  sweep's question.
- **Scope is the source's.** Each source names its keys' scope (`SourceKey` answers it). The pull's
  entries carry none: a session's own log only holds its own keys. What each source is told is read
  (`SourceIndex.watched` for the store) is the index's keys, by source. The decisions keep their own
  split into picks over state and per viewer for now (Later: scope per derivation).

Deleted: `Readers`; `SourceIndex.variables`, `variable`, `entity`, `entityOrNull` and `all`;
`owedBy`'s `Var` branch and `entityKey`; `NodePlan.signalReads` and `signalReadsOf`;
`liveFieldsAsBytes` (`Ready` and `BoundSlot`); `Patches.bytesNamed`, `byEntity`, `named` and
`touches`; `MemberGraph.binding`, `readingSets`, `Member.byEntity`, `Presence.binding` and
`GroupMembers.binding`; `VarGraph.readersByVariable`. `readersOf` and `picksDecidedBy` become index
lookups for the write's refusal.

**Intended behaviour changes:** a fetch slot's own `valueWhile` or `dependsOn` wakes its card (today
only a step mark); a candidate's unread attribute plans no host; a card whose HTML reads a variable
is matched by key instead of compared on every pull. Each gets a test.

**Gate.** The must-hold list, goldens unmoved, the caches-off `OracleSuite` with the carry off;
`publish*`, `resumeSignals`, `resumeSignalsFanout`, `viewerPull` within error; a bench of a key every
member of a large set reads. Only a source and the index match on a key's kind.

### 12. Resume after the session is gone

**Why.** The shared log has no time limit, so a page back after more than two minutes (a phone
waking) could be sent only what changed. Today it repaints, because its session is gone.

**Shape.** Decided with the maintainer on 2026-12-06. A session minted for a forgotten `conn`
resumes from the echoed number with empty `holds`, so what the logs name after it goes whole and a
host is filled the first time a pull touches it (`planHost` with no list). It repaints when the echo
is before the serving renderer's marker or past the head; a number from before a restart is before
every marker. It needs fetches in the log first (8): a page's request is either still followed by
the provider or its key was logged after the page's number. And the counter started from the clock
(10). Built:
- **the marker**: `SourceKey.Dashboard(slug)`, logged by the dashboard's step after each renderer
  install and kept beside that renderer (`LiveSlug.marked`), so an opening between the swap and the
  marker repaints. A page load reads the store before the renderer, so a page the old renderer
  painted never echoes a number after the new one's marker.
- **every variable value from the page**: the committed values and `_query` as before, and the
  initial values the URL mirror compares to (`Server.carriedInitials`), each through `adopt`.
- A variable the session took otherwise than the page's committed signal shows (the URL's after a
  Back, a refused value's default) is logged in its own log before the resume reads, since no
  shared key names it.

**Gate.** `OracleSuite` with reconnects after the session is dropped (its property generates
`Forget`; two tests pin resume and the repaint under a new renderer); `OpeningSuite`; `VarStartSuite`
for the initial values. `ResumeSuite`'s forgotten echo resumes now.

**Order:** 1, 2, then 5 and 6 on one branch, then 3, 4, 7, 10, then 11, 8, 12 and 9. 5 and 6 rewrite
the same suites (the session path, `Patches.written`), so they are rewritten once. 3 comes after 5
so field keys go into the source log directly rather than into the recorder that 5 deletes. 3 and 4
come before 7 (principle 6). 10 shares 7's branch, since it removes 7's stamp. 11 comes before 8, so
a fetch does not add a tenth list. 1, 2 and 9 touch no suite another step rewrites.

## Later

Follow-ups outside this plan's steps. The last stage files each as an issue when it deletes the plan.

- **Scope per derivation.** Scope should be the one way a result is known to be per viewer.
  `PickGraph` still works it out per kind of decision, from variable names (picks over state, per
  viewer and over a variable; `set`/`setAt`, `holds`/`holdsAt`). Rebuilt on resolved keys, each
  decision would take its scope from its keys, as step 11's sources name theirs.
- **A card sent whole carries its own values.** A placed member is sent in the patch form, with no
  signal values in it, and leans on the batch's signal frame for them (`Patches.signalFrame`'s
  every-signal rule for a placed node); a fill sends its seeds there too. The maintainer expects a
  card sent whole to hold its values, as the document form does with its seed (raised 2026-12-05).
  Against it: `RenderCache` keeps one copy of a card a frame for every viewer, reused for a morph
  and a place because it carries no signal values, and Datastar re-applies a seed on a morph only
  where its text changed.
- **One guard over many candidates.** A set's `where` is one expression in Pkl, but the wire
  carries it once per candidate, and the runtime holds, compiles and decides it once per candidate:
  a thousand candidates, a thousand copies. Equal guards can be found when the wire is parsed into
  the compiled model (`Dashboard.validated` into `Ready`, not in the decoder), so the runtime keeps
  one guard over the candidates that share it; grouping it on the wire can wait. A key such a guard
  reads would then make one result stale, not one per candidate, as step 11's every-member entry
  does for cards. #708 measured sharing the compile as no gain (`docs/experiments.md`); the
  maintainer wants that revisited against a large set (2026-12-05).
- **One watch for every source.** Only the store is told, by each dashboard, which of its keys it
  reads (`StateStore.watch`); a fetch provider learns its keys from the requests it answers (step
  8). A source that must stop without time passing, such as a provider waiting on pushes, needs
  telling: the core would keep what each dashboard reads and give every source what was added,
  what was removed and the whole set, delivered in order (one `AtomicCell`), and the store's own
  list per dashboard would go.
- **A cap per fetch key.** A variable that may hold any string gives one key any number of requests.
  The history cache drops a series once its bucket ends, so what is unbounded is the distinct
  values asked within one bucket; a cap per key bounds the requests its ticks follow and the
  answers cached.
- **Smarter ticks and clearing.** A tick logs without fetching, so a bucket that rolled over
  unchanged data reruns its readers; it could fetch and compare first. And a drawn chart stays in
  `FetchResolver`'s cache until the same request and style comes at a newer version, so an edit
  that changes a chart's size leaves the old drawing until a restart.

- **A send gap per session, and its default.** Step 9's gap is one in-code value, 0. A page could
  ask for its own (a kiosk tablet's bookmarked URL slower than a phone's), clamped to a server
  floor so a page can only slow itself; the default wants a measurement of how many pulls a busy
  house's frames fold at a few gaps, on the Pi.

## Docs this plan rewrites

Each step changes the docs its code changes; this is where they stray from the principles today.

| Doc | Says today | Against |
|---|---|---|
| architecture §1a | "one versioned cache", "a version decides each thing once" so the pre-read and walk agree | 8 |
| architecture scopes table, §5; ADR 0012 | "per connection", "per client" for the session | vocabulary |
| terminology | Decisions "ask rather than decide again" | 8 |

The last step adds the principles as a section of `docs/architecture-rendering-pipeline.md`
beside §0, points ADRs 0011, 0012, 0017, 0031 and 0033 at it, adds the vocabulary to
`docs/terminology.md`, and deletes this plan.
