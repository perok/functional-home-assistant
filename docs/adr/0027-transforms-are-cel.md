# ADR 0027 — Transforms are CEL: the engine and its value semantics

- **Status:** Accepted
- **Date:** 2026-08-29
- **Scope:** the transform engine (`runtime/decide/Cel.scala`), the library's CEL strings
- **Owns:** the choice of transform ENGINE and its value semantics. ADR 0001 owns the slot model,
  ADR 0028 which slots skip the engine, ADR 0035 the value language around it.

## Context

JSONata, the engine before this, brought a second value model to keep an intuition about (falsy
`""`, null on a missing key, banker's rounding, a 15-digit stringifier) and cost about seven times
the allocation of cel-java on the shipped shapes.

## The decision

**cel-java is the transform engine** — compiled once at validate, evaluated per live value with a
small fixed set of registered helpers.

- **CEL-native semantics, no compatibility shims.** CEL reads `value`, the value before its step; a
  whole entity is the struct `fh.Entity`. A raw `value.attr['k']` on an absent key throws — it is
  not a null check — so every read is guarded, with CEL's optionals (`value.attr[?'k']`) as the
  shipped spelling. A step reading `value` only through such field reads wakes only when those
  fields move; any other use of `value` wakes on any field. Rounding is half-away; conversions are
  explicit.
- **The library is re-authored in CEL, not translated at runtime**, and validation stays the ONE
  gate: a transform that does not compile fails the build.
- **`time_zone` is the process's zone.** Under the add-on that is HA's own, which the Supervisor
  sets on every add-on container; asking HA would thread a value through the renderer for the same
  answer, and a laptop's server shows its viewer's zone.
- **Two stringifier decisions**: `str()` keeps the established number formatting (strips `.0`)
  rather than CEL's `string()`, and a JSON `null` attribute is absent at the boundary — the same
  "null is absent" rule as for state, so slot defaults keep working.

## Consequences

- **A CEL `null` result renders `""`** and hands the slot's `default` its turn (cel-java's null is
  its own class, guarded by name).
- **The activation is a resolver, not a map**: each binding is produced on demand, so an expression
  that reads no attribute never converts any (allocation halved).
- **`attr` is CEL's own map type**, converting each attribute when first read and keeping it:
  cel-java converts a plain Java map on every read of `attr`, walking every attribute. Still needed
  on cel-java 0.16.
- **cel-java's compile-time optimizers are declined**: no time gain on the shipped shapes, which
  read each attribute once (sharing is authored as `cel.bind`). Ask again if a hot shape repeats a
  subtree.
- **The standard macros** (`has`, `all`, `exists`, `map`, `filter`) and two-variable comprehensions
  are enabled; a macro expands at parse, so an expression not using one costs nothing.
