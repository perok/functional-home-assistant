# Plan: changes as events

The live path (plan-live-sources, #760–#769) logs what changed in each source, and each session
looks up what reads it. What the server works out from the sources stayed outside that log: who is
in a set and in which order, which case a pick shows, whether a value while (`valueWhile`) holds.
Those are kept in tables per version that are copied forward on every frame, and each session works
out its own moves by comparing the new list with its own copy of the page (`shows`).

This plan makes those results sources too. Each holds its current value and logs its own changes
with the one counter, so a session replays changes instead of working them out again, and nothing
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
   in order, and replayed when outdated". The linger window already bounds how far behind a live
   session can be, and a session further behind is filled (step 12 of that plan).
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
SOURCES        HA, variables, fetches                   ─► logged by key, one counter
DERIVED        sets, picks, values while                ─► sources too: a current value,
                                                            their own changes logged
SESSION        replays both from its number             ─► patches
```

A derived structure is caught up from the log by its first reader; nothing is worked out for what
nobody shows.

- **A set records its changes as numbered steps.** "light.b entered before light.c at 412",
  "light.a left at 412". A session that has seen up to 405 replays 406–412. Steps are kept back to
  the oldest live session's position, which linger bounds; a session further behind has its host
  filled, as after a lost send. Goes: `shows`, and planning each host per session
  (`Patches.planHost` against the held list).
- **A pick and a value while hold one value: the latest.** Each has its current value and the
  number it changed at. A session that is behind needs no history, only the latest, sent as a fill,
  which is safe to repeat. A set needs steps because its changes are moves inside a list; a pick is
  replaced whole.
- **Scope comes from the keys a structure reads.** One reading only shared keys is shared by every
  session. One reading any key of a session (a node variable) lives in that session, fed by both
  logs, and goes when the session goes. Two tablets on the same sort each work it out once. Goes:
  per-value sharing and its pruning (`Shared.Live`), and the split by kind of decision
  (`PickGraph.decideByState`/`decideByViewer`/`decideByVariable`, `Shared.set`/`setAt`,
  `holds`/`holdsAt`). A new source (a global variable, a calendar) then needs no new kind.
- **A kept decision is checked when read.** It keeps the number it was made at and the keys it
  read; a reader reuses it when the logs name none of those keys after that number. Goes: the
  per-version tables and their carry (`Decided`).
- **A member moves by reference.** A script patch (Datastar `append` to `body`) calls one
  `fhMove(host, key, before)` in `shell.ts`. Datastar's own morph moves the same way
  (`moveBefore`, else `insertBefore`), so the DOM operation is no different. It sends a line
  instead of the member's HTML, and it ends the same however often it is applied, so a lost send no
  longer needs a fill for a moved member (ADR 0011 statement 4 loses its exception).
- **A move keeps the member's signals.** Datastar's MutationObserver treats a move as a removal
  plus an addition: it cleans up and re-applies every `data-*` on the element and its children, so
  the plain `data-signals` seed the first paint wrote (`Datastar.signalsAttr`) resets the member's
  signals to their paint-time values. Today a moved member is sent as new HTML in the patch form
  (no seed), and a fill carries every signal value in its frame, so nothing stays reset. With the
  script move one of: the move's send carries the member's current signals, or the seed becomes
  `__ifmissing` (which reopens ADR 0017's "re-seeding is correct"). This also settles "a card sent
  whole carries its own signal values", which was Later in plan-live-sources.

Unchanged: the sources, their keys and the two logs; the cursor and its number; a lost send
(statement 4: a page echoing `n` has every send up to `n`); the first paint (§0).

## Tests: how to tell we are on course

Each lands in the step that first relies on it.

- **Caches off equals caches on** (the oracle, `Renderer(caches = false)`), as today.
- **Replay:** for every number `n` the kept steps reach back to, the list at `n` with the steps
  after `n` applied is the current list; older than the oldest kept step is a fill.
- **Repeat:** a send applied twice ends as applied once, for every kind of step, a move included.
- **Checked at read:** a kept decision is reused exactly when none of its keys changed after its
  number (property over random change sequences).
- **Goes with the session:** after a session's linger ends nothing keyed by it remains anywhere.
- **Exact reads:** `FieldKeysSuite`'s watched-within-declared, extended to every derived source.
- **A move keeps signals:** a smoke test moves a member whose signal changed after the first paint
  and finds the current value.

## Steps

Each step: the tests above that it relies on, its benches `-f 3 -wi 3 -i 5 -w 2s -r 2s -prof gc`
before and after on one machine with the numbers in the commit message, and the architecture doc,
terminology and ADRs in the same commit. Each stage ends with the next one's start instructions.

1. **Decisions checked at read.** One cache; each decision with its number and its keys. Removes
   `Decided`'s per-version tables and carry. Benches: `publishUnreadAttr`, `publishSet*`,
   `publishClauseSwitch*`, `tabFlip`, `selectChange`.
2. **Scope from the keys read.** Structures that read a session's variable move into the session;
   per-value sharing, `Shared.Live` and the per-kind decide functions go. Benches: `VarWriteBench`,
   `selectChange`, `tabFlip`, `resumeMembers`, `resumeEveryMember`.
3. **Picks and values while as keys.** Current value and number, logged on change; a session
   reaching one fills its host. Made again to an equal value, a decision keeps its old number
   (Salsa's backdating), so nothing that reads it is owed. Benches: `publishClauseSwitch*`,
   `popupOpen`, `popupClose`, `FetchBench`.
4. **Move by script, with the signals fix.** `fhMove` in `shell.ts`; `planHost` emits a move in
   place of leave + place; the signals choice above, decided by a spike against the pinned bundle.
   Benches: `publishSetOrdered*`, `publishManySets`; bytes of a reordering frame.
5. **Sets as numbered steps.** The set's step log, replay from the session's number, trimming at
   the oldest live session's position, a fill for anything older. An entering step places the
   member, or moves it there when it is already present, so a replay ends the same. `shows` and
   per-session planning go. Benches: `publishSet*`, `publishManySets`, `resumeMembers`,
   `resumeEveryMember`, `SessionStepBench`.
6. **Sweep and docs.** The whole-plan bench sweep against #769's last commit, with accepted
   regressions listed; the plan deleted.

Steps 1 and 2 come first because they remove the per-version and per-value structures that 3 and 5
would otherwise be built on. Step 4 comes before 5 so that every step a set logs is safe to repeat.

## Open

- **A fetch provider logs only a change**, comparing its new answer with the one it holds, instead
  of logging every bucket roll. For `history` the window slides at every roll (its start moves, and
  the last reading is held up to now), so a comparison would nearly always say "changed"; it would
  matter for a provider whose data is pushed.
- **iPadOS 15 has no `moveBefore`.** The fallback `insertBefore` resets focus and running
  animations on the moved member; a drag in progress is cut by the observer's cleanup either way.

## Docs this plan rewrites

- `docs/architecture-rendering-pipeline.md`: §0a principles 2, 5, 7, 9 and 11 and the table of
  directions not taken; §3 (the source index gains derived sources); §4b (the member graph).
- `docs/terminology.md`: Decisions, Dirty, Key and held list, Planner, Pick (viewer pick).
- ADR 0011 (statement 4's exception), ADR 0003 (how a set reaches a page), ADR 0012 (`shows`),
  ADR 0017 (the seed, if `__ifmissing`).
