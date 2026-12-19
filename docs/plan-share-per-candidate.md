# Plan: share per-candidate values between sets and aggregates (#787)

A set and an aggregate over the same candidates each run their own guard per candidate: a member's
`Ready.MemberChoice.guard` (`MemberGraph.memberOf`), an aggregate's `Value.Present.when`
(`Evaluator.present`, `Aggregate.Ids.is`). A list both shown and counted runs the same condition
twice for each change it reads. The design (agreed 2026-12-17, issue #787) shares at the level of
one expression's value for one candidate, not at the level of a set.

## What the wire gives us

`query.pkl` writes both from the same `where` residuals, but not as the same expression:

- a count's guard for a candidate is `foldAll(where)`: `w`, or `PAnd(w1, w2)`;
- a set's member guard is `conjoin(where, clause)` per clause, and `foldAll` flattens a nested
  `PAnd`, so a two-clause set sends `FirstTrue[PAnd(w1, w2, c1), PAnd(w1, w2, c2)]`. A
  render-only set sends `foldAll(where)`, the count's exact expression.

So the count's whole guard is not a subexpression of a `caseOf` set's. What both share is the
**conjuncts**: `w1` and `w2` each appear once in the count and once per clause in the set. The
unit of sharing is therefore a **term**: an operand of a guard's `and`/`or`/`not`/index-of-true
structure, run for a candidate. Sharing terms covers the render-only case too (a lone `w` is a
term), and it also covers the repeat inside one `caseOf` chain, where `w1` runs again for each
clause that does not hold. No Pkl or wire change is needed.

## Design

**Build.** `Evaluator.Scope` numbers each distinct term by structure (its `inputKey`), as it
numbers aggregates today. A guard compiles to its `and`/`or`/`not`/index-of-true structure over
term numbers. A member guard and an aggregate's `is` both read a term through
`Evaluator.Lookup`, and run it themselves only where nothing holds it (a press, as today for
aggregates).

**Runtime.** Each term's values, one per candidate, are held once by the term's owner:

- the step, for a term reading only shared sources;
- a session, for a term reading a variable (as `Shared.aggregate` decides scope today).

A key that touches a candidate reruns that candidate's terms. A term whose value differs logs
`SourceKey.Term(n, place)`, one change event. Sets and aggregates are indexed under the term keys
of the terms they read, not under the entity fields those terms read. Each folds the candidate a
term key names, as the fold does today for a touched candidate. A term reading a fetch reruns
every candidate on the fetch key, as `wholeAggregates` does. A `limit` or a clause without `else`
changes only how a set folds the event.

A term is Kleene (true, false, unknown), so it is held as two bit sets over the candidates' places.

**Out of scope.** Order terms: the `Keys` a set's `orderBy` and a `first()` read. They are
per-candidate values too, but they are not booleans and the issue does not ask for them. Revisit
once terms land.

## Steps

0. **Measure first (gate).** Add an `AggregateBench` case `shownAndCounted`: a `caseOf` set and a
   `count()` over the same `where`. On main, JFR the CPU share of guard runs in `toggled` and
   `dimmed` and in `publishSet*`. If guard runs are a small share (under about 5%), stop, record it
   in `docs/experiments.md`, and close #787 as "no".
1. **Terms at build.** Number terms in `Scope`; compile member guards and aggregate guards over
   them. At runtime everything still runs each term itself, through an empty lookup. This step
   changes no behavior; its proof is the suites, the goldens and `dashboardGoldensVs`.
2. **The step holds terms.** Add `TermGraph`, shaped like `AggregateGraph`: `staleByKey`, the
   candidates a key touches, `derive`, and logging only what differs. Aggregates fold from term
   keys. The session owner does the same for terms that read a variable.
3. **Sets fold from term keys.** `MemberGraph`'s index moves from entity fields to term keys, for
   guards; order fields stay as they are.
4. **Docs, then delete this plan.** Architecture doc §1a, §3, §4b, §6 (an aggregate is held by
   content), §7; terminology (**Term**, a fifth decided thing under **Decisions**); ADR 0003 if
   its fold description moves.

**Perf gate, per step:** `AggregateBench.*`, `RenderBench.publishSet*`, `SessionStepBench`,
`BulkFoldBench`, plus the new `shownAndCounted`. A miss is diagnosed and, unless the fix is easy,
written up as a question. Never fall back unasked.

**Tests:** a property that, for random states and keys, a set's members and an aggregate's ids
folded from term keys equal those worked out afresh, with one fixture where a set and a count share
terms. Mutation-check it: dropping a term's log entry must fail it.

## Open

- **Q1: Where the fifth kind sits.** Architecture doc §8 says to ask again about one generic decide
  path "when a fifth kind arrives", and terms are that fifth kind. My pick: build `TermGraph` on
  its own, as the other four are, and reopen §8 after step 3 with the five side by side.
- **Q2: A term's key per candidate, or per term.** `SourceKey.Term(n, place)` is one log entry per
  changed (term, candidate). This is bounded by terms × candidates, as `SourceKey.Member` is by
  members, and a reader's lookup is one get. The alternative is one key per term, carrying the
  changed places in the derived value. My pick: per candidate.
