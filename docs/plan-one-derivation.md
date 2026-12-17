# Plan: one derivation for both owners

Follow-up inside #776. Agreed 2026-12-17.

## Principle

A derived thing (a set, an aggregate) is worked out by **one function** from three inputs: what
its owner held, the keys logged since that was made, and the snapshot. The dashboard's step and a
session call the same function. They differ only in where they keep the result and when they call
it: the step before it publishes, for every derivation the frame dirties; a session when its page
shows the derivation. Nothing is worked out over every candidate except a first derivation, or a
key that every candidate reads (a variable, a fetch, an order term naming another entity, a
snapshot with no list of keys).

The change events are the point: an owner that reads them must not boil them down to "dirty" and
rebuild.

## Today

- The step folds a set from the candidates the frame's keys touched (`MemberGraph.derive`,
  `touchedBy`), and an aggregate likewise (`AggregateGraph.derive`).
- A session reads the keys since its numbers at a pull (`Decided.held`), keeps only which numbers
  they dirty (`Shared.Dirty`), and drops those. Read later, a set folds every candidate
  (`MemberGraph.Source.foldedWhole` via `Shared.set`), an aggregate is worked out whole
  (`Shared.aggregate`).

## Change

1. **The function.** `MemberGraph.next(n, was, keys, whole, states, lookup, to)`: no `was` ->
   worked out and the set's key logged; `whole` -> `foldedWhole`; else `folded` over the
   candidates `keys` touch (`touchedBy`, now over every set, not only the step's).
   `AggregateGraph.next` the same for an aggregate. The step's `derive` loops call them.
2. **Whole by key.** A key every candidate reads is marked in the stale index for the sets and
   aggregates it reads (`Dirty.orders` for a set; a variable's key joins a fetch's and an order
   field's there). `whole` = the keys dirty its order, or the snapshot was not carried.
3. **What a session dropped, and since when.** When a pull drops a session's entry, `Kept`
   keeps it with the session's numbers at that point (store version, own log number); one
   dropped again before it was worked out keeps the older pair. `Viewer` gets the session's own
   log.
4. **The session calls the function.** `Shared.set` / `Shared.aggregate` work out a dropped entry
   with the keys since its pair: the store's log since its version, the session's own log since
   its number. The session-only rebuild goes.

## Tests

- `SessionFoldPropertySuite`: a session carried over random light changes and `mode` writes, read
  at some versions and not others, renders as a fresh viewer does. Mutation-checked: a session that
  never folds whole on a variable, and one that reads no keys, both fail it; a session aggregate
  reading no keys fails `AggregatePropertySuite`.
- That a tick costs the touched candidate alone is the perf gate's to show, not a test's.

## Perf gate

`viewerPull`, `tabFlip`, `selectChange`, `resumeMembers`, the `publishSet*` and aggregate benches:
time < 5%, alloc < 1% worse, or stop and ask.

## Docs

`docs/architecture-rendering-pipeline.md` (the fold paragraph, the session derivation), and
`docs/terminology.md` if "owner"/"derivation" move.
