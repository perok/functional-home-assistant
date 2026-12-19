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

An **order term** is the same kind of thing: a `SortTerm.by` that a set's `orderBy` or a
`first()` reads, run for a candidate (`Evaluator.Keys`). It is a value, not a boolean. A set and a
`first()` over the same ordering run it twice today, just as guards are run twice. So a term is
any per-candidate expression a set or an aggregate reads, whether a guard's operand or an order
term. One numbering covers both: a condition used both as a `where` and as an order term is one
term.

## Design

**Build.** `Evaluator.Scope` numbers each distinct term by structure (its `inputKey`), as it
numbers aggregates today. A guard compiles to its `and`/`or`/`not`/index-of-true structure over
term numbers; `Keys` compiles to its order terms' numbers. A member guard, an aggregate's `is` and
an ordering all read a term through `Evaluator.Lookup`. Each runs the term itself only where
nothing holds it (a press, as today for aggregates).

**Runtime.** Each term's values, one per candidate, are held once by the term's owner:

- the step, for a term reading only shared sources;
- a session, for a term reading a variable (as `Shared.aggregate` decides scope today).

A key that touches a candidate reruns that candidate's terms. A term whose value differs logs
`SourceKey.Term(n, place)`, one change event. Sets and aggregates are indexed under the term keys
of the terms they read, not under the entity fields those terms read. Each folds the candidate a
term key names, as the fold does today for a touched candidate. A term reading a fetch reruns
every candidate on the fetch key, as `wholeAggregates` does. A `limit`, or a clause without
`else`, changes only how a set folds the event.

A term's value per candidate is held as what its run answered: an `Array[Any]` over the
candidates' places, compared as `Keys` compares today. A guard's Kleene answer and an order
term's value therefore have one representation. The readers differ only in what an event does to
them:

- A guard term's event re-decides the candidate's presence and clause (in a set) or its presence
  (in an aggregate).
- An order term's event re-places the candidate in a set, whose `GroupMembers.orderKeys` become
  reads of the held terms rather than a copy, or re-checks the leader of a `first()`.

Where an order term's value parses as a number, the number is derived from the held value at read
time (`Keys.boxedNumber`), not held beside it.

## Steps

0. **Measure first (gate).** Add an `AggregateBench` case `shownAndCounted`: a `caseOf` set and a
   `count()` over the same `where`. On main, JFR the CPU share of guard runs in `toggled`,
   `dimmed` and `publishSet*`, and the share of order-key runs (`Keys.into`) in
   `publishSetOrdered`. If both are a small share (under about 5%), stop, record it in
   `docs/experiments.md`, and close #787 as "no".
1. **Terms at build.** Number terms (guard operands and order terms) in `Scope`, and compile
   guards and `Keys` over them. At runtime everything still runs each term itself, through an
   empty lookup. This step changes no behavior; its proof is the suites, the goldens and
   `dashboardGoldensVs`.
2. **The step holds terms.** Add `TermGraph`, shaped like `AggregateGraph`: `staleByKey`, the
   candidates a key touches, `derive`, and logging only what differs. Aggregates fold from term
   keys. The session owner does the same for terms that read a variable.
3. **Sets fold from guard term keys.** `MemberGraph`'s index moves from entity fields to term keys
   for guards; order fields stay as they are.
4. **Order terms.** `Keys` reads held terms. A set's `orderKeys` and a `first()`'s leader fold
   from order term keys, and `MemberGraph` drops its order fields from the index.
5. **Docs, then delete this plan.** Architecture doc §1a, §3, §4b, §6 (an aggregate is held by
   content), §7; terminology (**Term**, a fifth decided thing under **Decisions**); ADR 0003 if
   its fold description moves.

**Perf gate, per step:** `AggregateBench.*`, `RenderBench.publishSet*`, `SessionStepBench`,
`BulkFoldBench`, plus the new `shownAndCounted`. A miss is diagnosed and, unless the fix is easy,
written up as a question. Never fall back unasked.

**Tests:** a property that, for random states and keys, a set's members and order and an
aggregate's ids and leader, folded from term keys, equal those worked out afresh. One fixture has
a set and a count sharing terms, and one has a set and a `first()` sharing an order. Mutation-check
it: dropping a term's log entry must make it fail.

## Decided

- **The fifth kind** (architecture doc §8 asks about one generic decide path when it arrives):
  `TermGraph` is built on its own, as the other four are, and §8 is reopened after step 4 with the
  five side by side.
- **A term's key is per candidate**: `SourceKey.Term(n, place)`, one log entry per changed
  (term, candidate), bounded by terms × candidates as `SourceKey.Member` is by members.
