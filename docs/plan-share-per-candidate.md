# Plan: share per-candidate values between sets and aggregates (#787)

A set and an aggregate over the same candidates each run their own per-candidate expressions: a
member's guard (`MemberGraph.memberOf`), an aggregate's `Value.Present.when` (`Aggregate.Ids.is`),
and the order terms a set's `orderBy` and a `first()` read (`Evaluator.Keys`). The issue's design
(agreed 2026-12-17) shares them per expression and candidate.

## What step 0 measured (2026-12-19)

`SharedTermsBench` holds a two-clause set, a count, an any and a `first()` over one `where` and
ordering. JFR CPU share on main:

| bench | set guard runs | aggregate `is` runs | `first()` rescan |
|---|---|---|---|
| `SharedTermsBench.toggled` | 3.8% | ~6% | 19.6% |
| `SharedTermsBench.dimmed` | 3.7% | ~1% | 14.2% |
| `AggregateBench.toggled` | – | – | 33.6% |

Sharing a guard saves its second run, at most about 4% here: under the gate. The cost the profile
found is different: a `first()` held only its leader, so every change that touched one of its
candidates re-read the order keys of every present candidate (`Leader.of` → `Keys.into`).

## Decided

**A `first()` holds its present candidates in order, as a set does.** `Aggregate.Ordered` holds
the places present under its `Ids` in order, each with its order key, and is folded like a set's
members: a touched candidate is taken out and put back where a full sort would put it, through the
one `SetChanges.insertAt` both use. `Leader` reads its head. When the leader drops, the next is
already in place, so there is no rescan case. Nothing about it is specific to a domain or a kind of
candidate.

**Terms stay a later, measured step.** A term is any per-candidate expression a set or an aggregate
reads: a guard's operand (Pkl's `foldAll` flattens a set's `where` into each clause's `PAnd`, so
sharing is per conjunct, not per whole guard) or an order term. It would be held once per
candidate and read by every set and aggregate. A CEL expression is one term: its reads are known
from the build, so nothing looks inside it. What terms could still save once `first()` folds is a
touched candidate's expressions run twice, the 4% kind above. If the re-measure confirms that, this
ends as "no" in `docs/experiments.md`, with the design recorded there for an aggregate kind that
needs per-candidate values to reopen.

## Steps

1. **`first()` folds its order.** `Aggregate.Ordered` and `InOrder`; `SetChanges.insertAt` shared
   with `MemberGraph`; `AggregatePropertySuite` checks each held order against a full sort, for the
   step and a session (mutation-checked: a moved key left in place, a flipped tie-break). Perf gate:
   `AggregateBench.*`, `SharedTermsBench.*`, `RenderBench.publishSet*`, `BulkFoldBench`.
2. **Re-measure terms.** JFR `SharedTermsBench` and `RenderBench.publishSetOrdered` again. Under
   the gate: write the experiments entry, close #787 as "no" for terms.
3. **Docs, then delete this plan.**
