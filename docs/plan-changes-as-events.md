# Plan: changes as events

The live path (plan-live-sources, #760–#769) logs what changed in each source, and each session
looks up what reads it. What the server works out from the sources stayed outside that log: who is
in a set and in which order, which case a pick shows, whether a value while (`valueWhile`) holds.
Those are kept in tables per version that are copied forward on every frame, and each session works
out its own moves by comparing the new list with its own copy of the page (`shows`).

This plan makes those results sources too. Their owner works each one out once per change and logs
it only when it really changed, so a session replays changes instead of working them out again, and
keeps no copy of its page.

## Principles

The end state. Each step cites the ones it relies on, and each principle gets its property test in
the first step that relies on it. Their home is the architecture doc's §0a: each step rewrites
there the principles it makes true, in the same commit, and this section goes with the plan.

1. **One owner per scope, and only the owner writes.** The shared scope's owner is the dashboard's
   step, a session's is its owner, a fetch's is its provider. What an owner publishes is a value:
   nothing writes into a snapshot once it is published.
2. **Two layers, known at build.** Every derived thing has a scope from what it reads: **session**
   when it reads a session's variable or a session thing, **shared** otherwise. A shared thing
   never reads a session one, so each owner derives its layer from the layer below and its own
   inputs. The layers interleave only in the layout tree (a shared set in a session's tab). A
   session thing inside a shared set's member (a slider declaring a variable for that member alone)
   is keyed by the member and goes when the member leaves.
3. **An owner folds its inputs in order.** For each input (an HA frame, a choice, a provider's
   tick) it derives again what that input dirtied, incrementally, compares it with what it had, and
   logs only a real change, under its own number. An equal result logs nothing and keeps the
   number it had (backdating), so nothing that reads it is owed. A renderer swap starts a new
   chain: the first snapshot under a renderer derives everything afresh, and every page painted
   before it repaints (its marker).
4. **Derived results are sources.** A pick's case, a value while, a member entering, leaving or
   moving, a count: each is logged under its own key, as an entity field is. A log records when a
   key last changed, never its value; the value is in the snapshot, so a session behind by any
   amount reads each key once, at its current value.
5. **A pull only reads:** `patches = render(snapshot n, keys after its position)`. A session keeps
   its numbers, its variables and its own layer, and nothing about what its page holds.
6. **What a key becomes is known from the build.** Each slot knows what it reads and how it is
   bound, so a key reaches a morph (a slot in a card's HTML), a signal (a signal slot), a fill (a
   pick's host) or a leave and a place (a member). Nothing is compared with what was sent.
7. **Render only what a screen shows; derive whatever says what changed.** An owner derives shown
   or not.
8. **A reveal is a complete fill,** so nothing inside a host that comes into view needs the
   changes from while it was hidden.
9. **A lost send is replayed from the echo, and what a replay sends is safe to repeat** (ADR
   0011's statement 4), so no owner keeps anything per send. A replay is signals, morphs, fills
   and leaves; a place goes only on a live send, which is never repeated.
10. **An answer from outside is kept current only while a page shows a reader of it.** Principle 7
    derives shown or not because deriving is cheap; asking a provider is not.
    - **An ask starts it, and only another ask continues it.** Before a provider gets a new answer
      for a key (history at its roll, one that is pushed data at a push) the dashboards reading the
      key are asked whether an open page still shows a reader. If none does, nothing is requested.
    - **The provider knows keys, never pages or nodes.** It hands over the key; each dashboard
      answers for itself. Node numbers hold for one build of one dashboard, and dashboards share
      keys.
    - **Who reads a key comes from the build, not from who asked.** A second reader is served by
      the held answer and never asks, so a record of askers would miss it.
    - **Shown is asked when it matters, never tracked.** Nothing is recorded when a node leaves a
      page, so no count can drift. The check walks only what can hide a reader, over choices
      already made, and stops at the first page showing one.
    - **The reader is what stays on the page.** A card hidden by its own fetch condition is read
      by its set's host, so the fetch goes on and the card can come back.
    - **An answer nobody shows is dropped, not kept stale.** A reveal asks again before it paints.
    - **The check takes a source key, whatever its kind,** so a new provider adds nothing to it,
      and pruning what a host hides (Open) can use it.

## Where plan-live-sources went wrong

So that this plan does not drift back into it. Quotes are from `docs/plan-live-sources.md` as of
3037ba96.

1. **Derived results were kept out of the log.** "One path for every source" stopped at HA,
   variables and fetches. Sets and picks were memoised per version, and each session worked out
   their changes against its own copy of the page. The direction table ruled out "a log of computed
   outputs" for the faults of one implementation ("tied to one renderer's numbering, and computes
   what nobody shows"), not for the idea.
2. **Keeping a set's steps was ruled out as unbounded:** "logged steps would all have to be kept,
   in order, and replayed when outdated". Logged under each member's key, latest number only, a
   set's changes are bounded by its members, not by time, and need no order.
3. **Caches were stored per version.** Every frame copied the decision tables forward on every
   dashboard, 0.45 µs and 1.4 kB for a change nothing reads (`publishUnreadAttr`). Principle 2
   listed it as an accepted cost ("a change costs a key filter and the decision cache's upkeep").
   The owner derives only what a frame dirtied, and a snapshot shares the chunks it does not
   change (2c).
4. **Declared reads fell back to "whole".** Principle 6 said reads are exact, but a set read each
   candidate whole, so the store compared and logged every attribute of every candidate. Nothing
   tested principle 6 until `FieldKeysSuite` ("the store watches no field no value declares",
   3037ba96). **A principle gets its property test in the first step that relies on it.**
5. **Results were shared across sessions by variable value** ("two tablets sorting by name share
   one order"). A cache across sessions became a structure pruned by the live sessions' values on
   every frame (`Shared.Live`). What reads a session's variable belongs to that session.
6. **A decision made by its first reader was written into a published snapshot** (this plan's
   step 2c). Harmless for a cache, since a lost entry is worked out again the same, but not once
   a decision's number depends on the one before it: a pull still reading an older snapshot made
   a decision the step had already carried past, so the chain the next one compared with missed
   what that pull sent. Only the owner writes (principle 1).

## The direction

```
SOURCES        HA, variables, fetches                   ─► logged by key, numbered by owner
DERIVED        sets, picks, values while                ─► sources too: a current value,
                                                            their own changes logged
SESSION        replays both from its number             ─► patches
```

A derived structure is worked out by its owner for each input that dirties it; nothing is rendered
for what nobody shows.

- **A set logs its member keys.** A member that entered, left or moved (is outside the longest
  run the old and new lists keep in order) is logged under its own key in the one log, which keeps
  only the latest number per key. A session that has seen up to 405 reads the member keys logged
  after 405 and sends each one's current place in the set's current list. No ordered steps, no
  trimming, and no fill for being "too far behind": the log is bounded by the keys. Goes: `shows`,
  and planning each host per session (`Patches.planHost` against the held list).
- **A lost send fills the hosts the log names after `n`.** A page echoing `n` has every send up to
  `n` (statement 4); the hosts whose member keys were logged after `n` are filled, and a fill is a
  morph, which keeps the elements already there.
- **The step publishes a snapshot.** Each step publishes one immutable `(n, derived state)`, and a
  pull reads that rather than the store's newest. A doorbell at `n` with `n+1` arriving meanwhile
  pulls `n`; `n+1` is the next step. A session keeps only its number, and a snapshot links to no
  older one, so an old store state is collectable as soon as no pull is reading it.
- **A pick and a value while hold one value: the latest.** Each has its current value, and its
  owner logs its key only when it derives a different one. A session that
  is behind needs no history, only the latest, sent as a fill, which is safe to repeat: one that
  went A, B, A while a session was away fills A again. A set is the same per member: each member
  key's latest number, and its current place sent.
- **Scopes and owners.** The build gives every derived structure a scope from what it reads:
  **session** when it reads a session's key (a node variable) or a session-scoped structure,
  **shared** otherwise. So a shared structure never reads a session one, and work flows one way.
  Each scope has one owner that applies its events in order and holds its structures; a structure
  lives exactly as long as its owner. Both owners exist today:

  - **Shared:** the slug's step (`Server`'s `evalMapAccumulate` over the store's frames). It holds
    the shared structures and publishes them in each step's snapshot.
  - **Session:** the `Session`'s single owner, which already runs every step that reads the
    session's variables. Its structures are a value in `SessionState`, advanced from the store log
    since its position and its own log, reading the shared snapshot. A page render makes the first
    one and hands it to the session it creates.

  An owner per scope, not per structure: one frame moves dependent structures together (a pick
  inside a set member reads the member's clause, a count reads its set), which one owner gives
  without a barrier. A structure itself is a function of what it reads, held as its value and its
  number. A new source (a global variable, a calendar) is a key with a scope, not a new kind of
  decision. Two tablets on the same sort each work it out once; that per-value sharing is all that
  is lost. Goes: per-value sharing and its pruning (`ByValues`, `Shared.Live`), the split by kind
  of decision (`PickGraph.decideByState`/`decideByViewer`/`decideByVariable`,
  `Shared.set`/`setAt`, `holds`/`holdsAt`), and `Decided`'s readers at any version (its recent
  versions, its racing `keep`, the reader behind a decision's number).
- **Each owner numbers its own log.** The store numbers the shared sources' changes in the update
  that writes them (its version), and that number names the snapshot the step publishes. A session
  numbers its own events with its own counter: a choice, a repaint, the opening of a session the
  server had forgotten. A send ends with both, `(n, k)`, one more field on the `_cursor` signal: a
  page echoing `(n, k)` has every shared change up to `n` and every own change up to `k`, and a
  resume reads the store log after `n` and the session log after `k`. A repaint is an own event,
  so an echo below its `k` means it was lost. Goes: `StateStore.next`, which hands a session a
  store number today only so that one position serves both logs, and with it store numbers no
  snapshot publishes. A session made for a page the server forgot (a restart, a linger over)
  treats every own change as owed, as it does today, and starts its counter above the echoed `k`.
  The renderer's marker is a store event, compared with `n` only. Not taken: packing both into
  one number (the cursor is a JS number, exact to 2^53, and store numbers start from the clock,
  about 1.8·10^12, which leaves about 12 bits) and wrapping to 0 (every comparison is a plain `<`
  or a `since`, and 2^53 at 1,000 events a second lasts about 285,000 years).
- **The owner derives; a reader only reads.** The step derives the shared things each frame
  dirties before it publishes, from what the frame changed alone where it can (as `keepWarm`
  already keeps a stable set: 277 µs a frame on a 2,000-entity house against a 3.4 ms rescan), so
  moving that work from the first pull to the step adds only what nobody shows. A session's owner
  derives its layer the same way at each pull, from the keys both logs name since its numbers.
  The relevance check stays first: a frame the dashboard reads nothing of costs nothing.
- **`holds` goes.** A key recomputes exactly the slots that read it, and what it becomes is known
  from the build (principle 6), so nothing is compared with what a session was sent. What that
  costs: a morph equal to the page's, when a changed input renders the same (a rounded reading).
  What it removes: the byte compare per card, its record per session (~75 KB for 200 nodes,
  `docs/experiments.md`) and the rules for distrusting it after a lost send.
- **A member moves as today: leave, then place (a).** The member is removed and its HTML inserted
  at its new place, in the patch form, so it carries no seed and no client script is involved.
  It need not end the same when applied twice: a send cut midway leaves the cursor, its last
  frame, unapplied, and the resume after it fills the host rather than placing (ADR 0011's
  statement 4). If that rule ever went, the fallback is to send each place after a remove of its
  own id, at a console warning per entering member.

  Two other ways, not taken now (to ADR 0011 when this plan is deleted):

  - **(b) `fhMove`.** A script patch (Datastar `append` to `body`) calls
    `fhMove(host, key, before)` in `shell.ts`: one line instead of the member's HTML. The element
    is kept, but Datastar's MutationObserver treats a move as a removal plus an addition: it
    cleans up and re-applies every `data-*` on it and its children, so the `data-signals` seed of
    the first paint (`Datastar.signalsAttr`) resets the member's signals. It needs the move's send
    to carry the current signals, or the seed as `__ifmissing` (which reopens ADR 0017's
    "re-seeding is correct"). `moveBefore` keeps focus and animations only on newer browsers;
    iPadOS 15 falls back to `insertBefore`.
  - **(c) CSS `order` from a per-member signal.** No DOM move at all: a member's place is a signal,
    latest wins, so it is safe to repeat and needs no fill. Works only for flex or grid hosts,
    which `group.pkl` does not guarantee, and DOM order (tab order, screen readers) then differs
    from what is shown. A candidate as an opt-in for newer clients later.

Unchanged: the sources, their keys and the two logs; a lost send (statement 4: a page echoing its
cursor has every send up to it); the first paint (§0).

## Tests: how to tell we are on course

Each lands in the step that first relies on it.

- **Caches off equals caches on** (the oracle, `Renderer(caches = false)`), as today.
- **Resume:** any part of the earlier sends, then the resume from `n`, ends at the current list.
- **Repeat:** a resume after a lost send places nothing, and applied twice ends as applied once
  (the oracle's `FakeBrowser`).
- **Only the owner writes:** a published snapshot is equal before and after any number of pulls,
  pages and presses read it.
- **Equal logs nothing:** over random change sequences, under both owners, a derived thing's
  number moves exactly when its value differs from the one before, it is derived again only when
  a key it reads changed, and a session that pulls from any number ends showing the current
  value.
- **Goes with the session:** after a session's linger ends nothing keyed by it remains anywhere,
  and after a member leaves nothing of the session's layer keyed by that member remains.
- **Exact reads:** `FieldKeysSuite`'s watched-within-declared, extended to every derived source.
- **A move keeps signals:** a smoke test moves a member whose signal changed after the first paint
  and finds the current value.
- **One snapshot a pull:** a pull reads the snapshot its step published, never a newer store
  state, and holds nothing older than its own.

## Steps

Each step: the tests above that it relies on; its touched benches `-f 2 -wi 3 -i 5 -w 2s -r 2s
-prof gc` before and after on one machine, a bench worse beyond 5% time or 1% allocation run again
twice, base and new alternating, and a regression only when worse in both, with the numbers in the
commit message; and the architecture doc, terminology and ADRs in the same commit. Step 8 runs the
whole sweep at `-f 3`. Each stage ends with the next one's start instructions.

1. **Decisions checked at read** (built, then replaced by 2c; not the end state). One cache; each decision with its number and its keys. Removes
   `Decided`'s per-version tables and carry. Benches: `publishUnreadAttr`, `publishSet*`,
   `publishClauseSwitch*`, `tabFlip`, `selectChange`.
2. **Scopes and owners**, in three parts. Benches for each: `viewerPull`, `viewerPage`,
   `tabFlip`, `selectChange`, `resumeMembers`, `resumeEveryMember`, `pullPlain`, `wireTick`,
   `publish*`.
   - **2a. A session's decisions held by its owner** (built). Each derived structure's scope from
     the build; the session's held in `SessionState` by its owner, its reads including the
     variables' keys (declarer and name, resolved at build), so a choice dirties it through the
     session log as a state change does through the store's. `ByValues`, `Shared.Live` and the
     per-kind decide functions go. Tests: Goes with the session, Dropped by its owner on the
     session owner.

     Measured before building (one entry per session instead of per values, on step 1): only
     `viewerPull` moved, the one bench whose sessions shared a decision (ten sessions on two
     tabs, a set and an If reading a variable and state, both dirtied every frame): +12.9 KB a
     frame. The gate was `viewerPull` no worse than step 1; if worse, the step would stop and the
     way on be decided first. Built: 94.3 → 92.8 µs, 112.1 → 109.8 KB, since the session keeps
     its decisions across steps.
   - **2b. Each owner numbers its own log** (built). The cursor carries `(n, k)`; a session's choice,
     repaint and forgotten-session opening take its own `k`; `StateStore.next` goes. ADR 0011's
     "one numbering", the architecture doc (principle 2, the store box, the two logs, the file
     table) and terminology's Number are rewritten with it. Tests:
     the oracle and resume suites over the pair; a lost repaint is sent again; an echo from a
     forgotten session starts the new counter above it.
   - **2c. One snapshot a pull** (built). The slug's step publishes each frame's snapshot before it
     rings, and every pull, page and press reads it, never a newer store state. Each snapshot
     carries the one before's decisions, less what its frame dirties. Each decision has a number
     from the build, dense in its kind, so a snapshot keeps them in arrays of 64-wide chunks,
     shared where unchanged, and a frame's dirties are one mask per chunk. `Decided.Kept`, its
     version numbers and the two newest versions go. Tests: One snapshot a pull, Dropped by its
     owner.

     Measured against 2b: the set benches -4 to -16% time and -5 to -21% allocation,
     `resumeEveryMember` -8% / -13%, the rest equal or better, except `publishClauseSwitch` +10%
     time (7.34 against 6.68 µs/op over 8 alternating runs of 3 forks), whose cause is not the
     decision store (forcing its set rebuild inline, a lock-free chunk and sets on hash maps all
     left it or made it worse). Not taken: persistent hash maps carried with `concat`
     (`resumeEveryMember` +7–10% time over base: a miss was three probes, CHM puts and resizes
     ~15% of a cold pull); one atom of persistent maps (a path copy per new decision:
     `resumeEveryMember` +17% time); one mutable map per kind with a per-entry copy each step (set
     benches +2–6%); layered maps (a live lower layer lets readers of one snapshot disagree unless
     the step freezes it, which is this merge, and reads walk layers).

   2b before 2c: a pull that reads the step's snapshot can only be numbered by it once a
   session's own changes stop taking store numbers that no snapshot publishes.
3. **The owners derive picks and values while**, in two parts. Each has its current value; its
   owner derives it for each input that dirties it, and an equal value moves nothing (principles
   1–4): built as a number kept in the value, logged under the thing's key since 6a. A session
   reaching a pick changed after its own numbers fills its host; one over a plain variable keeps no record and fills when reached, since
   the variable is logged only when it changes. Those reading a fetch are step 4's. Tests: Only the owner writes, Equal logs nothing. Benches: `publishClauseSwitch*`,
   `popupOpen`, `popupClose`, `tabFlip`, `selectChange`, `FetchBench`.
   - **3a. Picks** (built). The step derives the shared ones before it publishes, every one on a
     snapshot carrying nothing; a reader of a snapshot no step made works one out without keeping
     it. A session's owner keeps each pick it drops as `was` and reuses its number for an equal
     case. A pull fills a pick's host when its number is after the pull's `from`; `shows` and
     `planHost` stay only for sets. An emptied case is a fill with
     nothing (`remove #host > *`), not a leave of the case's root. Tests: Only the owner writes
     (`OneSnapshotSuite`), Equal logs nothing (`DecisionNumbersPropertySuite`, both owners); the four
     tests that asserted planning against `shows` (A, B, A within one pull; an emptied branch; a
     closed popup) now assert the fill.
   - **3b. Values while** (built). A `valueWhile` is kept as a pick is (`Shared.Gated`): the
     step derives the dashboard's, a session's owner its own against the one it dropped. A slot
     reads its gate, not the keys only the gate reads, so a gate that came out the same reaches
     nothing (through a number in the value then, through the gate's key since 6a).
     Tests: Only the owner writes
     (`ValueWhileSuite`'s one-snapshot test now reads the step's record), Equal logs nothing
     (`DecisionNumbersPropertySuite`, both owners), and `GateReachSuite`.
4. **Decisions that read a fetch are the session's** (built). Providers stay lazy (ADR 0034):
   when one fetches is its own, so the step cannot derive a decision that reads a fetch without
   making its provider fetch for something nobody may show. Such a decision is each session's,
   derived by its owner where it is shown, from the answers its view already asks, and kept like
   any session decision: its number backdated against the one it dropped, a fetch's tick
   dirtying it through the store's log. Of the decisions that can read one, `validate` already
   refuses a pick chosen by a fetch, so this is the `valueWhile` (`Renderer.sharedGate`); a slot
   reaches it through the gate as in 3b. A set reading a fetch is step 6's. Test: the owner keeps
   it and a snapshot none, and a tick that leaves it equal keeps its number
   (`FetchDecisionOwnerSuite`). Benches: `FetchBench`, `viewerPull`, `resumeSignals`. 6c moves
   the ones over a fixed window to the step.
5. **What a replay sends repeats safely** (built). No code: a move stays leave + place (a), every
   leave first, and only a live send places, which is never repeated. The Repeat test in the
   oracle and the "a move keeps signals" smoke test pin it. No benches: nothing sent changed.
6. **Derived results logged by their owners**, in two parts (principles 3–5). An owner holds
   what it derives, folds its inputs in order, and logs what concretely changed under the
   thing's own key; a pull only reads keys after its numbers, never compares with a value.
   - **6a. Picks and values while** (built). A pick logs `SourceKey.Pick(n)` and a value while
     `SourceKey.Gate(n)`, by build number, only when its value differs from the one before: the
     step in the snapshot's derived log (`Shared.derived`) at the frame's number, in one write; a
     session's owner in its own log at its next number. The session's owner works out its own
     first at each pull, before reading its keys (`Renderer.deriveSession`): every pick over a
     variable (`PickGraph.chosen`, as before), and each gate its logs dirtied, at every card on
     its screen reading its key, so one the page's walk made and
     it never held is logged as changed. A dirty mark stays until a pull's run has worked it out,
     its fetch rounds included; a press's check keeps nothing it made. A pick's host and a gated slot read the thing's key, never the
     keys only it reads; a variable read through a gate alone still counts its card a reader for
     a write's check (`SlotReads.viaGate`). Goes: the number in `Shared.Picked` and
     `Shared.Gated`, `Renderer.pickChanged`, `Renderer.gateChanged`, `Out.Gated`, `Owed.gated`,
     and a viewer pick's host filled at every write of its variable. A lost send is unchanged: the
     keys after the echo are read again, both logs, and their hosts filled. Tests: Equal logs
     nothing (`DecisionNumbersPropertySuite`, `FetchDecisionOwnerSuite`
     on the logs), `SourceLogSuite` (two writes at one number keep both), and the index tests
     reaching a host or a slot through the key (`PickGraphSuite`, `ValueWhileSuite`,
     `SlotEntriesSuite`, `StateFlipIndexSuite` over the step's chain). Benches: `viewerPull`,
     `viewerPage`, `resumeSignals`, `resumeEveryMember`, `resumeEveryMemberStepped`, `popupOpen`,
     `popupClose`, `publish`, `FetchBench.pullPlain`.
   - **6b. Sets**, in two parts. **Members** (built): the step holds each shared set's ordered list
     and folds each frame's changed members into it (a limited set keeps the whole list and shows its
     first `limit`). Members nothing touched keep their relative order, so a member that moved is
     among the changed ones: no longest-run search, except where a set is worked out whole (its order
     read another entity, a session's set, caches off). Entered, left, moved and clause-switched
     member keys are logged, or the set's own key, a fill, when more than half of what it shows
     changed; a session's sets (over a variable) by its owner in its own log. A pull takes
     each logged member its page may hold out (`GroupMembers.heldAt`) and places each it shows before
     its current successor, back to front; a lost send fills the hosts the logs name after `n`. So a
     member that left and came back within one pull is sent again, and the last member leaving
     empties the host with a fill. Went: `planHost`, the per-candidate lookups and the first-reader
     memo (`Dense.once`, the member decisions). `Held.shows` decides nothing any more and stays only
     to find what a fill drops from `holds`; it went in 7. Tests:
     `SetChangesPropertySuite` (a diff run on the page shows the set now, whole and folded; a page
     at any number; held exactly up to two changes), `ResumePatchesSuite` over the step's chain,
     `DecisionFetchSuite` (a session keeps its fetch decisions and shares none).
     **Presence** (built): the ids present under each distinct candidate list and guards that a
     `count()`, `any()` or `present()` reads, and each `first()`'s leader, are an **aggregate** its
     owner holds: the step, folding the candidates a frame touched, or a session where one reads a
     variable, at each node. `SourceKey.Aggregate(n)` is logged only when the answer differs, and a
     slot reads that key. It is not tied to a rendered set (#787). Picks, gates and sets over one
     are still dirtied by its entities: they read the held answer and log nothing when equal. One
     reading a fetch stays with each value until the fetch switch makes it the step's. Tests:
     `AggregatePropertySuite`. Benches: `AggregateBench`, `publishSet*`, `resumeMembers`,
     `viewerPull`, `HouseBench`.
   - **6c. Fetch readers moved to the step** (built): gates, sets and aggregates at once (a pick over
     a fetch is refused). The store's state holds the latest answer of each fetch a decision reads: a
     first ask's, through a page's prepass, and a roll's, fetched at the roll and logged with it in
     one frame. The step derives from those; without one it leaves the thing unmade, logging its key
     when dirtied, and a page works it out unkept. A roll follows principle 10 (`Server.rolled`,
     `Renderer.showsReader`). A failed answer is never held, so it is asked for again at the next
     pull or roll. An aggregate over a viewer's window stays with each value. Tests:
     `FetchDecisionOwnerSuite` (a fetch is wanted exactly when the page drawn has a reader of it),
     `DecisionFetchServedSuite` over a real roll, `AggregatePropertySuite`.
     Benches: `FetchBench`, `viewerPull`, `resumeSignals`.
7. **`holds` goes** (built): a key's morphs and signals are sent as the build says (principle 6),
   compared with nothing. The record per session went, with the rules for distrusting it: only
   `lost` stays, to fill a set's host rather than place into it. Tests: the oracle (pages after lost
   sends, drops and forgotten sessions equal a fresh load's), `ByteSlotKeySuite`, `SignalSlotSuite`
   (a key whose change renders the same sends an equal morph).
   Benches: `wireTick`, `publish*`, `viewerPull`, `resume*`, `popup*`, the page walks.
8. **One cycle** (built). Each kind of decision (sets, picks, values while, aggregates) had its own
   copy, per owner, of: drop it when dirty, work it out again, compare with the one before, keep
   that or log the key. Now one (`Decided.Dense.settle`, `.derive`), a kind giving only how it is
   worked out and when two are the same; a session's kinds are each a `Kept`. A snapshot's table is
   one array of chunks copied on write: what it carried and what the step wrote are no longer two
   stores merged at the next step, and the atomics and the lock went with the readers that wrote.
   Tests: the decision suites as they were, the pick and gate properties as one
   (`DecisionNumbersPropertySuite`). Benches: `publish*`, `viewerPull`, `resume*`,
   `AggregateBench`.
9. **Sweep and docs.** The whole-plan bench sweep against #769's last commit, with accepted
   regressions listed (`publishClauseSwitch`'s +10% from 2c revisited here); the plan deleted.

Step 2 comes before every structure that logs, because the owner is where a structure's changes are
logged and how long it lives. Picks (3, logged in 6a) come before sets (6b): they log one value each, so they try
the owners' deriving, backdating and fills on the simplest structure before the set, which pays
the most (`shows` and per-session planning go). Step 5 comes before 6b so that the tests pinning what
a replay may send are in place before a set's log drives its sends. `holds` (7) goes last: until sets log their members, a host is
still planned against what the session shows.

## Open

- **A fetch provider logs only a change**, comparing its new answer with the one it holds, instead
  of logging every bucket roll. For `history` the window slides at every roll (its start moves, and
  the last reading is held up to now), so a comparison would nearly always say "changed"; it would
  matter for a provider whose data is pushed.
- **(c) as an opt-in** for clients that can take it: how a client says so, and which hosts
  qualify.
- **An owner idle while nobody watches.** The step could stop deriving while its dashboard has no
  session at all, lingering ones included, and the next session paints whole. Built only if idle
  deriving shows up on the Pi.
- **Pruning what a host hides.** An owner could skip a derived thing while a host above it, decided
  in the same layer or below, does not show it, and derive it whole when revealed (principle 8).
  One rule for picks and sets alike. The step can prune only under shared hosts, since a tab is a
  session's; a session's owner under any. Built only if a bench shows deriving what nobody shows
  matters.

## Docs this plan rewrites

- `docs/architecture-rendering-pipeline.md`: §0a becomes the Principles above. Of today's: 2's
  "a kept decision is checked against the log when it is read" and 3's "hidden work is never done"
  (rendering only, now) in step 3; 7's host steps against what the session shows and 9's `shows`
  in step 6; 8 (decisions are the owners' state, no longer a cache) in step 3; 9's byte values and
  11's "a card's HTML goes uncompared" in step 7; the table's "a log of computed outputs" row
  replaced by this plan's reason in step 3. 1, 4, 5, 6 and 10 stand; §3 (the source index gains derived sources); §4b (the member graph).
- `docs/terminology.md`: Decisions, Dirty, Key and held list, Planner, Pick (viewer pick).
- ADR 0011 (one numbering per owner and the cursor pair; statement 4's exception; moves (b) and
  (c)), ADR 0003 (how a set reaches a page),
  ADR 0012 (`shows`, then `holds` as a whole), ADR 0034 (decisions that read a fetch),
  ADR 0031 (decision 5: what continues a tick, and that a tick carries its answer), in 6c.
