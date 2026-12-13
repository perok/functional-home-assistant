# Plan: changes as events

The live path (plan-live-sources, #760–#769) logs what changed in each source, and each session
looks up what reads it. What the server works out from the sources stayed outside that log: who is
in a set and in which order, which case a pick shows, whether a value while (`valueWhile`) holds.
Those are kept in tables per version that are copied forward on every frame, and each session works
out its own moves by comparing the new list with its own copy of the page (`shows`).

This plan makes those results sources too. Each holds its current value and logs its own changes,
numbered by its owner, so a session replays changes instead of working them out again, and nothing
is copied per frame.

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
   listed it as an accepted cost ("a change costs a key filter and the decision cache's upkeep")
   instead of checking a kept decision against the numbers the log already has.
4. **Declared reads fell back to "whole".** Principle 6 said reads are exact, but a set read each
   candidate whole, so the store compared and logged every attribute of every candidate. Nothing
   tested principle 6 until `FieldKeysSuite` ("the store watches no field no value declares",
   3037ba96). **A principle gets its property test in the first step that relies on it.**
5. **Results were shared across sessions by variable value** ("two tablets sorting by name share
   one order"). A cache across sessions became a structure pruned by the live sessions' values on
   every frame (`Shared.Live`). What reads a session's variable belongs to that session.

## The direction

```
SOURCES        HA, variables, fetches                   ─► logged by key, numbered by owner
DERIVED        sets, picks, values while                ─► sources too: a current value,
                                                            their own changes logged
SESSION        replays both from its number             ─► patches
```

A derived structure is caught up from the log by its first reader; nothing is worked out for what
nobody shows.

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
- **A pick and a value while hold one value: the latest.** Each has its current value and the
  number it changed at. A session that is behind needs no history, only the latest, sent as a fill,
  which is safe to repeat. A set is the same per member: each member key's latest number, and its
  current place sent.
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
- **A kept decision is dropped by its owner when its log dirties it.** The dashboard's are carried
  from snapshot to snapshot by the step, less what each frame dirties, so a reader finds one or
  makes it, and nothing is checked when read. A session's are held by its owner, less what its own
  log or the store's names since the numbers it holds. A shared one in a published snapshot is
  made by its first reader once, the same answer for every reader of that snapshot, and the next
  snapshot carries it.
- **A member moves as today: leave, then place (a).** The member is removed and its HTML inserted
  at its new place, in the patch form, so it carries no seed and no client script is involved.
  Sent as a pair, remove before place, it ends the same however often it is applied.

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
- **Repeat:** a send applied twice ends as applied once, for every kind of change, a move included.
- **Dropped by its owner:** a kept decision is reused exactly when none of its keys changed after
  it was made, under both owners (property over random change sequences).
- **Goes with the session:** after a session's linger ends nothing keyed by it remains anywhere.
- **Exact reads:** `FieldKeysSuite`'s watched-within-declared, extended to every derived source.
- **A move keeps signals:** a smoke test moves a member whose signal changed after the first paint
  and finds the current value.
- **One snapshot a pull:** a pull reads the snapshot its step published, never a newer store
  state, and holds nothing older than its own.

## Steps

Each step: the tests above that it relies on; its touched benches `-f 2 -wi 3 -i 5 -w 2s -r 2s
-prof gc` before and after on one machine, a bench worse beyond 5% time or 1% allocation run again
twice, base and new alternating, and a regression only when worse in both, with the numbers in the
commit message; and the architecture doc, terminology and ADRs in the same commit. Step 6 runs the
whole sweep at `-f 3`. Each stage ends with the next one's start instructions.

1. **Decisions checked at read.** One cache; each decision with its number and its keys. Removes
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
3. **Picks and values while as keys.** Current value and number, logged on change by its owner:
   a shared one in the snapshot's log, a session's in the session log. A session reaching one
   fills its host. Made again to an equal value, a decision keeps its old number
   (Salsa's backdating), so nothing that reads it is owed. Benches: `publishClauseSwitch*`,
   `popupOpen`, `popupClose`, `FetchBench`.
4. **Moves safe to repeat (a).** A moved member stays leave + place, sent as one pair, remove
   first, so a send of it repeats safely; the Repeat test for every kind of change and the signals
   smoke test. Benches: `publishSetOrdered*`, `publishManySets`.
5. **Sets log their member keys.** Entered, left and moved members logged in the one log; a
   session sends the current place of each member key after its number; a lost send fills the
   hosts the log names after `n`. `shows` and
   per-session planning go. Benches: `publishSet*`, `publishManySets`, `resumeMembers`,
   `resumeEveryMember`, `SessionStepBench`.
6. **Sweep and docs.** The whole-plan bench sweep against #769's last commit, with accepted
   regressions listed; the plan deleted.

Step 2 comes before every structure that logs, because the owner is where a structure's changes are
logged and how long it lives. Picks (3) come before sets (5): they log one value each, so they try
the owners' logging, backdating and fills on the simplest structure before the set, which pays
the most (`shows` and per-session planning go). Step 4 comes before 5 so that every send a set's
log drives is safe to repeat.

## Open

- **A fetch provider logs only a change**, comparing its new answer with the one it holds, instead
  of logging every bucket roll. For `history` the window slides at every roll (its start moves, and
  the last reading is held up to now), so a comparison would nearly always say "changed"; it would
  matter for a provider whose data is pushed.
- **(c) as an opt-in** for clients that can take it: how a client says so, and which hosts
  qualify.

## Docs this plan rewrites

- `docs/architecture-rendering-pipeline.md`: §0a principles 2, 5, 7, 9 and 11 and the table of
  directions not taken; §3 (the source index gains derived sources); §4b (the member graph).
- `docs/terminology.md`: Decisions, Dirty, Key and held list, Planner, Pick (viewer pick).
- ADR 0011 (one numbering per owner and the cursor pair; statement 4's exception; moves (b) and
  (c)), ADR 0003 (how a set reaches a page),
  ADR 0012 (`shows`).
