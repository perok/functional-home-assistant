# ADR 0028 — The simple tier is opted into, not recognized

- **Status:** Accepted
- **Date:** 2026-08-30
- **Scope:** the value model's steps, `core/simple.pkl`
- **Refines:** ADR 0027 (transforms are CEL).

## Context

A fast tier chosen by RECOGNISING canonical CEL spellings (anchored regexes over strings the library
itself spliced, with an engine fallback) hides the choice: a cosmetic re-spell silently moves a slot
between tiers, every value has two implementations on the hook, and each shape costs a regex.

## The decision

1. **The tier is each step's FORM, not a spelling.** A reading is a source and its steps; a step is
   `Cel` (the engine) or one of the simple cases, each an object whose `kind` names it. The form IS
   the selection, so there is no recognition at all.

   **A condition is the tier's bool half**: a read and `Compare`, `Not`, `AllOf`/`AnyOf` over a
   list, `Count`/`First` over ids, decided with no CEL by the one evaluator (ADR 0035). CEL is
   allowed there too, but only an author writes it. **The library writes no CEL the author did
   not**, except where it means to (the clock, the slider's composed readouts, a colour wheel's
   hue, what an entity shows by itself where that joins its state and an attribute, an entity's
   own icon as a class).
2. **A shape joins the catalog when it is a STATIC LOOKUP and TOTAL** — decided at build, and
   defined over every value a live entity can produce: `Prefix`, `Suffix`, `WithUnit`, `Number`,
   `Round`, `Element` (of a list, by position), `Percent`, `Fill`, `Duration`, `Match`, `Count`. **Totality is the load-bearing half**: CEL's
   `double(state)` ERRORS on `unknown`, and an error renders as its own message on a wall panel,
   months later. Speed is the narrower half: what evaluates at volume is a whole-dashboard render,
   evenly across shapes. Anything failing either half — arithmetic over two reads, a composed
   string — is CEL, explicitly, which keeps this from growing into a micro-language.

   `Duration` is the clearest case: a remaining-time sensor ticks once a minute, so it is no hot
   path, but `unknown` is exactly what an appliance between programmes reports, and the honest
   rendering is empty, not `0s`. HA fixes no unit for `duration`, so a card inlining CEL would be
   right for one integration by luck. `Match` is a lookup (a map plus a required `otherwise`) whose
   values may be booleans — the shape that turns a boolean attribute off (ADR 0017). `otherwise` is
   required because HA ADDS states, so an unmatched one must degrade rather than blank a card.

   Every read is of the slot's entity unless it names another, and a step's operand is a value too.
3. **`kind` names the step, and the wire decodes straight into the runtime type**, which keeps an
   **exhaustive match** in the evaluator (a new step cannot quietly skip its tests), **no map lookup**
   per evaluation, and **a malformed step a build failure** naming the dashboard. In Pkl each step is
   a class of its own requiring exactly the fields it reads. Rejected: a string `params` map parsed
   after decoding (a decoder only decodes), and one class holding every step's fields optionally.
4. **Each step is defined on its own terms and must be total.** Where a step has an idiomatic CEL
   spelling, a suite evaluates that spelling through the engine and asserts **byte-equality over a
   hostile sweep**, so a step and the CEL an author would write never disagree.
5. **No engine fallback: the opted-in tier owns its values.** Where CEL would error on a mistyped
   value, the step renders its absent form; each divergence is documented and pinned.
6. **Naming keys on the structure**: signal names and the once-cache hash the source and steps,
   injectively (free text length-prefixed), since a collision is two values sharing one signal.
7. **Authoring is a namespace** (`core/simple.pkl`); the components opt in where a catalog shape
   fits. The slider's composed readouts stay CEL, a splice surface no atomic shape covers.
8. **Validate stays the one gate**: a simple step is checked structurally, a CEL step must compile,
   and every step's type is checked in order.

## Consequences

- The wire carries the structure, not a CEL string, for an opted-in slot.
- Rendered bytes are the engine's for every well-typed value; a mistyped value renders the absent
  form instead of the engine's error text — diagnosis traded for tier ownership.
- A shape beyond the catalog cannot sneak in; growth is a catalog decision made here.
- Re-spelling any CEL in the library can move neither a tier nor a signal name.
