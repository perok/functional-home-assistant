# ADR 0027 — Transforms are CEL: the engine swap and what it kept

- **Status:** Accepted
- **Date:** 2026-08-29 (decision and Phase-0 gate pinned first, in the
  since-deleted `docs/plan-simple-transforms.md` — its decisions live here and
  in ADR 0028; this ADR lands after the swap, per the repo routine)
- **Scope:** `runtime/Cel.scala`, `runtime/Renderer.scala` (`Planned`),
  `runtime/StateStore.scala` (null-attr rule), the Pkl library's transform strings,
  `modules/benchmarks` (engine cells)
- **Owns:** the choice of transform ENGINE and its value semantics. ADR 0001
  owns the slot/transform model itself; ADR 0016 owns which taps stay live;
  ADR 0017 owns signal slots. Those are untouched: the change is strictly
  inside the transform step — same dispatch shape, same wire facts.

## Context

Every per-slot value transform was a dashjoin JSONata expression. That cost
~5.9 kB per evaluation of the shipped shapes (bench: `RenderBench.jsonata`)
against ~1.8 kB for cel-java's planner runtime on the same shapes — and JSONata
brought a second value model to keep an intuition about: falsy `""`,
null-on-missing-key, HALF_EVEN rounding, a 15-significant-digit `$string`.

Phase 0 pinned the divergence map first: a golden divergence gate swept both
engines over the benchmark fixture plus a hostile margin, asserting the SET of
byte differences — so the swap's output delta was known before anything rode
on it. The gate and the JSONata reference it ran were deleted once the swap
had settled; what they found is under Consequences.

## The decision

**cel-java 0.14.0 is the transform engine** — compile once at build/validate
(`Cel.parse`), eval-many per live value (`Cel.run`: planner
runtime, one activation per eval, `str`/`num` as the only registered helpers).
Dashjoin is gone from the build, benchmarks included.

- **CEL-native semantics, no compatibility shims.** CEL reads `value`, the
  value before its step; a whole entity is the struct `fh.Entity`, so its
  attributes are `value.attr`. A raw `value.attr['k']` on an absent key throws —
  it is not a null check — so every read is guarded. `value.attr[?'k']` (CEL's
  optionals, enabled on both builders) is what the shipped strings use, with
  `.orValue(d)` for the default and `.optMap(v, …)` where the value is
  transformed on the way out; `'k' in value.attr` is the older spelling of the
  same test and still works. A step reading `value` only as `value.state`,
  `value.attr.k`, `has(value.attr.k)`, `value.attr[?'k']`, `value.attr['k']`
  or `'k' in value.attr` wakes only when those fields move; any other use of `value` wakes it on any field of the
  entity (`Cel.valueFields`). Concat is `+`, rounding is `math.round`
  (half-away), `double(v)` is explicit where JSONata coerced. A plain state or
  attribute read bypasses the engine, as the simple tier does (ADR 0028).
- **The library re-authored, not translated at runtime.** The shipped strings
  are ours (`slider.pkl`, `control.pkl`, `core/tap.pkl`, `core/slot.pkl`,
  more-info, demo boards, fixtures); `$dashboardSlug`
  became the `dashboard_slug` binding. Validation stays the ONE gate — a
  transform that does not compile fails the build — and during the swap it
  caught exactly its defect class: a re-authored `fillExpr` splice had dropped
  a paren, and the library refused to build.
- **`time_zone` is the process's zone, not one fetched from HA.** Under the
  add-on that is HA's own: core pushes its `time_zone` to Supervisor, which
  sets `TZ` on every add-on container (`supervisor/docker/app.py`). Asking HA
  (`get_config`) would thread a value through server, renderer and transforms
  for the same answer; a laptop's `dashboardServe` shows its own zone, which
  is the one its viewer is in. `slotMod.CLOCK_TIME_EXPR` is the one reader.
- **Two stringifier decisions, both measured:** the `str()` helper adopts the
  pre-existing 10-digit `numToString` (strips `.0`, `[a, b]` lists, HALF_UP)
  rather than CEL-native `string()` — this normalised most of Phase 0's
  fill/fillColor margins away; and a JSON `null` attribute is dropped at the
  activation boundary (`toJavaObject`), the same "null is absent" rule
  `jsonToString` already applied to state, so slot defaults keep working.

## Consequences

- **The output delta was measured, not assumed.** On the shipped bytes: 15 divergence rows in four classes — empty-string presence (2: JSONata
  found `""` falsy, `in` finds it present), fill digit rendering (11:
  JSONata's ~15-significant-digit `$string` vs the shared numToString), error
  wording (1), and one half-away step on an exactly-representable `.5`
  unreachable on integer attributes. `percent` and `attrLines` agree
  byte-for-byte across the whole sweep, and so does `fillColor`. With the
  reference gone, `StepsSuite` and the wire snapshots are what pin the CEL
  output from here.
- **Wire bytes moved once, deliberately.** Transform strings, display-signal
  path segments (`transformSegment` hashes everything but `state`), the wire
  snapshots and the seeds all changed in the swap commit and stabilise there.
- **A CEL null result arrives as `dev.cel.common.values.NullValue`,** not Java
  null and not protobuf's — guarded by class name in `Cel`, so a null result
  still renders `""` and hands the slot's `default` its turn.
- **Per-eval cost, re-measured on the shipped bytes** (JMH, `-f 2 -wi 5 -i 5
  -prof gc`, 200 leaves × 6 shapes = 1200 evals/op; allocation figures are
  exact, CPU carries the bench's usual ±20-30%):

  | Cells | CPU/eval | Allocation/eval |
  |---|---|---|
  | `RenderBench.cel` (shipped engine) | **1.4 µs** | **~0.9 kB** |
  | JSONata, same shapes (measured before removal) | 2.9 µs | ~6.3 kB |
  | `RenderBench.direct` (no engine) | 0.024 µs | ~45 B |
  | `celComplex` / `jsonataComplex` (ceiling) | 1.4 / 7.4 µs | ~1.6 / ~15.6 kB |

  So the swap bought **7x memory / 2.2x CPU** on the shipped shapes and
  **9.5x memory / 5.3x CPU** on the hostile ceiling. The JSONata gap is mostly
  MEMORY — dashjoin burns 7x the allocations for 2.2x the time.
- **The per-eval activation is a resolver, not a map.** `Cel.run` hands the
  planner a `CelVariableResolver` that produces each binding on demand, so the
  five-entry `HashMap` build is gone and an expression that reads no attribute
  never forces `EntityState.javaAttributes` at all. Measured before/after:
  `cel` 2 154 237 → 1 056 636 B/op (allocation halved, ~1.8 kB → ~0.9 kB per
  eval), `celComplex` 512 002 → 328 002 B/op, with CPU following (1.6 →
  1.4 µs/eval). The resolver is one small object per eval; values are the
  entity's own cached references, unboxed.
- **`attr` is CEL's own map type.** cel-java 0.14.0 converts a plain
  `java.util.Map` on every read of `attr`, walking every attribute, and passes
  its own `CelValue`s through; so `javaAttributes` is our own `CelValue` map
  (`EntityState.LazyAttrs`, shaped as cel-java's `MutableMapValue`, which
  copies what it wraps), converting each attribute when first read and keeping
  it. The fallback is the plain map, and `TransformsSuite` pins that CEL reads
  both the same. Measured against the plain map: `page` 726 → 589 µs,
  `pageLightAttributes` (a Hue bulb's attributes on every light) 922 → 631 µs;
  against converting every attribute once per state, a signal tick on Hue
  bulbs (`resumeSignalsLight`) 219 → 133 kB and 80 → 60 µs, at +19 ns on a
  fresh state's first read (`conditionAttr`). Upstream `main` stops the walk
  for a select chain (`attr.x`) but not for a bare `attr` (`'k' in attr`).
- **The fast tier beside it is a closed catalog (`Step.Simple`).** The
  shapes the library bakes that CAN be read as data — the raw `state` read,
  the guarded attribute read, the fallback-to-id name, the unit suffix, a
  literal prefix/suffix, the state match, the slider's range percent and fill —
  are evaluated without the engine. Measured through the production dispatch
  (`RenderBench.simple`, 1200 evals/op) at the recognition stage: 1001 µs /
  968.9 kB against the engine-only `cel` cell's 1592 µs / 1074.2 kB — -37%
  CPU, -10% allocation on the mixed workload, with pure reads at ~61 B against
  ~895 B per engine eval. **The tier's SELECTION has since moved from
  recognition to explicit opt-in — the slot's own field, no spelling to
  match, no engine fallback: ADR 0028 owns that decision and the definition
  suite that pins each shape to its idiomatic CEL.**
- **cel-java's compile-time optimizers are declined: no CPU gain.**
  `ConstantFoldingOptimizer` + `SubexpressionOptimizer`, wired via
  `CelOptimizerFactory` between compile and `createProgram`, measured on cel
  0.15 over the shipped shapes (`RenderBench`, B/op with escape analysis off,
  µs with it on, the optimized run first): every time inside the error bars
  (`cel` 710 ± 62 µs against 656 ± 53 without, `celComplex` 106 against 110,
  `page` 446 against 435). Allocation fell only where a subtree repeats:
  `celComplex`, whose map-literal lookup appears twice, 195,200 → 168,000
  B/op, and `cel` 1.7%; the conditions, `page` and `tickRender` were
  byte-identical. The shipped shapes read each attribute once, and the sharing
  that exists is authored as `cel.bind`. On cel 0.14 the same pairing cost
  1–2% more allocation. Worth asking again if a shipped shape repeats a
  subtree on a hot path.
- **The standard macros are `has`, `all`, `exists`, `map` (with and without a
  filter) and `filter`**, beside the extensions' two-variable comprehensions
  and `cel.bind`. A macro expands at parse, so an expression that does not use
  one costs what it did, and none can write a loop the comprehensions could
  not already. `identifiers` parses with the same environment, so a name read
  only inside a macro's body binds its input.
