# ADR 0001 — Entity card + per-slot value transforms

- **Status:** Accepted
- **Date:** 2026-06-22
- **Scope:** the dashboard model and the renderer
- **Engine:** the transform language is CEL, owned by ADR 0027; the value language around it is ADR
  0035. This ADR owns the model a transform plugs into.

## Context

The dashboard renders a tree of **cards** — shared Mustache templates — whose slots are filled with
live Home Assistant state. Two needs drove this design: a richer read-only **entity card** (a state
or a chosen attribute, a unit, a secondary line, a tap), and **per-instance value transforms** —
round, scale, append a unit, map `on` → `Open` — chosen per card instance, not per shared card.

The governing constraint is **phase discipline**: the Pkl entry evaluates at build time and does
pure composition; it never sees a live value, which exists only at runtime in the renderer. So a
transform is authored as **data** the server interprets per live value.

## Why an expression on the data path

Transforms in the template engine (helpers) are rejected: the template is **shared and
instance-agnostic** while a transform is **per instance**, so helpers could vary only by
proliferating card variants, and a transform arriving as data would still need an interpreter.
Mustache stays logic-less. And the language is a standard expression language rather than a bespoke
pipe DSL, so conditionals, strings and rounding come with a spec instead of being added per case.

## The design

**A slot's value IS a reading and its steps**: a source — by default the card's entity's state —
and steps run on it in order. A CEL step reads `value`, what came before it; on the whole entity
that is its state, its attributes (numbers stay numeric) and its identity. A common shape is a
simple step that skips the engine (ADR 0028), and a hardcoded value is a **literal** slot — no
entity, no expression.

**A transform reads one entity**: there is no hidden cross-entity lookup; a slot that needs another
entity names it, or reads it as a named input (ADR 0034).

**`entity_id` is the magical slot.** The card's subject is the slot *named* `entity_id`, always a
literal, and Pkl names it on every reading that names no entity, so a card binds its entity once.

**Unavailability is an explicit per-slot bypass**: a text slot's own read of the state may show
`unavailable`/`unknown` *instead of* running a transform that would error on it. It is off by
default — a read reads as is — and set by the builders that display a state as text (ADR 0035).

**Failure is contained**: a transform that fails on a real value renders its error **on its card** —
never a silent blank, never a crashed render; a transform that does not compile fails the build.

**Service actions are data, not a Scala domain table**: the renderer never knows an HA domain. The
service is resolved per entity at build time from a vendored table that may say *no action*
(ADR 0016), and a slider's whole configuration comes from one table of domain → service, key, range
and position as build-time literals. A slot that reads only identity is read once and memoized
(ADR 0004).

## Consequences

- Authors get a standard, documented expression language, and templates stay pure and shared.
- Expressions are compiled once, at validate, and never parsed on the hot path; a compile error
  fails the build naming the node, the slot and the source line.
