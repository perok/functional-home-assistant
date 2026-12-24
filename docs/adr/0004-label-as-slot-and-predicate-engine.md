# ADR 0004 — The slot model; conditions are data; attribute memoization

- **Status:** Accepted
- **Date:** 2026-06-24
- **Scope:** the dashboard model, the renderer, the Pkl library's builders

## Context

A card's inputs split into static params and live slots, with a label baked into an opaque param,
lost overrides silently and kept hand-maintained lists in step with builder internals. **One
vocabulary — the slot** — replaced them; this ADR records that model and two decisions on the hot
path.

## The slot model

A slot is **a literal** (a hardcoded value, no entity, no expression), **a reading of the card's
subject** (the `entity_id` slot, ADR 0001: a card binds its entity once), or **a reading of another
entity** (a multi-entity card, which then tracks both).

**What a card tracks is derived, not declared**: a slot contributes its entity when it is non-literal
and read live, so adding a live slot is all it takes to make a card track an entity. **A slot read
`once` reads identity only** (a domain, an entity id), so it is resolved once per entity and
transform and memoized; live slots always re-resolve. Where the build knows the entity, a literal
beats even that — a slider's service and range are literals inside a candidate set, since every
candidate is known (ADR 0003).

**Labels are slots, everywhere**: one argument carries a plain string (a literal), an expression (a
live reading), or nothing (the entity's name, baked at build). The same convention spans every
display field.

## The library writes conditions as data, not CEL

Guards, counts, order terms and `If` conditions take any bool reading, CEL included (ADR 0035), but
the library writes them as **data** — a read, a comparison, and/or over a list, a count over ids
(the simple tier, ADR 0028). The evaluator then reads one field without building a CEL activation
and stops a list or count once its answer is settled. The reason that matters more: **a condition
is DATA the build can fold, dedupe and reason about**, which is what lets a registry term disappear
at build time; an expression string is opaque to all of that. CEL in a condition is the author's
choice, at that cost.

## Attribute conversion is memoized per state version

An evaluation that needs an entity's attributes as runtime values converts them **once per state
version** — a new state on every change, so the cache invalidates itself — and a read of one
attribute converts only that one, so a condition over a fresh state does not pay for every
attribute.

## Consequences

- One authoring vocabulary: every card input is a slot, and the subject is the `entity_id` slot.
- A read reads as is: a condition compares the state's text, so `unavailable` is a value it decides
  over, not a reason to skip it; only a state display opts into the bypass (ADR 0001).
- The cost model is explicit: foldable data for presence and conditions, CEL where a displayed value
  needs it, identity slots memoized, attribute conversion amortized per state.
