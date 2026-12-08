# ADR 0032 — A chart is bytes, and the JavaScript that makes them runs here

Apache ECharts runs in a GraalJS context inside our own JVM and emits an SVG string into the card.
No chart JavaScript reaches the browser.

## Context

A chart is the first card whose value is markup rather than an escaped scalar, and the first that
needs a drawing engine. Three answers were possible; the chosen one takes the good half of each: we
do not write a chart library, and the browser gets bytes.

## Why not a chart library in the browser

**The morph is the obstacle.** A canvas chart keeps its state in a JS object tied to an element, and
a morph that replaces that element severs it **silently** — a dead chart. `data-ignore-morph` is not
the fix: it refuses every element inside the marked subtree as a patch target, forever, so it also
kills every live update beneath. A custom element with a shadow root does work (below), at the cost
of a ~350 KB asset on every phone, a lifecycle to get wrong, a failure class nowhere else in this
codebase, and ADR 0024's "the DOM should be usable without JS".

## Why not hand-rolled SVG

It obliges us to write value and time scaling, nice-number ticks across 1 h → 30 d, step-after
paths (HA state is a step function), gaps as breaks, downsampling and a responsive `viewBox` — a
small chart library with a permanent maintenance surface. And **text cannot be measured without a
text engine**, so axis margins would be guessed; ECharts offers an escape hatch for that.

## Decision

ECharts has a zero-dependency server-side mode that needs no DOM, only a JavaScript engine, and
**we already ship one** (GraalJS). Measured, the compiled engine makes a warm render ~30 ms and flat
from 2,000 to 5,000 points, because downsampling caps what is drawn (~19 KB of SVG).

Risks checked before relying on it: **Pkl and JS coexist in one JVM**; Truffle is backwards
compatible in the direction we need — pkl-core runs on a NEWER `truffle-api` than it was built
against, never an older one, so GraalJS and pkl-core move together; zrender needs `setTimeout` to
exist, and with animation off a no-op suffices.

### Which JavaScript: Oracle's polyglot isolate

Under the add-on's own flags, the **isolate** is both faster and **smaller** than interpreting in
the JVM heap: the guest heap and ECharts' AST live in the isolate's native heap (2× faster, ~170 MB
less). **Oracle's over the community isolate** is memory too: it stays flat as a series grows where
the community build grows several-fold. **A GraalVM JDK base image is rejected**, not deferred: 5×
the RSS for the same speed, and its one argument, Pkl, does not hold (Pkl's interpreter does not
compile on any JDK). The community isolate stays a drop-in if the licence is ever unwanted.

Facts about running it that look wrong and are not:

- **The host runs Truffle's fallback runtime, deliberately**: guest code compiles inside the
  isolate, so the host's "supports compilation: false" is not a health check.
- **`spawnIsolate` belongs on the engine builder, not the context builder**, where it is silently
  ineffective; it needs GraalJS 25.3 or later.
- **A native library and jars of different versions run silently** with the wrong GraalJS; a suite
  compares the two and fails.
- **The image carries no in-heap JavaScript**, so a broken isolate shows every chart's error rather
  than falling back.

### The runtime shape

**One context for the process, serialised.** Evaluating ECharts costs ~300 ms per context, so a pool
would pay it per member, while one context absorbs the traffic: a page with eight cold charts is a
quarter-second of drawing, and every viewer after the first in a bucket pays nothing. It is built
**lazily**, so an instance with no chart pays neither ECharts nor the isolate's heap. The minifier,
GraalJS's other user, does not share it: it starts an engine only for unseen pieces and closes it.

### What this gives up, and what it does not

Interaction: hover, tooltips and a draggable axis. Not theme: inline SVG inherits the page's custom
properties, so every colour in a chart is one (`--fh-chart-line`, … falling back to base tokens) — the
bytes are shared by every viewer and survive a light/dark switch, so a literal colour is wrong on
the other palette, and a suite fails on one.

## Consequences

- **A chart is an ordinary leaf card**: it patches, caches, resumes and survives a morph, and works
  with JS off.
- **The drawing is a transform stage**, whose job is ADR 0031's; this ADR owns how it is made.
- **Open: a chart does not truly resize.** It is drawn at a fixed size and scaled by the browser,
  labels included, because the server draws before any layout exists and the first HTML must be
  complete. Candidates: several widths with a container query, the width reported as a bucketed
  variable, a stretching plot with HTML labels, or browser drawing with this as the no-JS fallback.
- **Open: the first chart's cost on a Pi**, and whether ECharts' own text estimate suffices. The
  isolate's heap is native, invisible to JVM gauges; the process's RSS split in `/system/diagnostics`
  sees it (ADR 0036).

## The client-side option, if interaction is ever wanted

**A shadow root is the fix, and it is free**: the pinned Datastar morph walks light-DOM children
only, so a custom element holding its chart in a shadow root presents one tag with attributes, and
attribute changes are the update path. The data would ride an attribute or a `_`-prefixed signal
(never on a request). It costs a ~350 KB build and an entry, `dispose` on disconnect, theme colours
passed in (a shadow root does not inherit page CSS), and a smoke test around a live chart. If only
hover is wanted, ECharts' small client can hydrate the server-rendered output instead.
