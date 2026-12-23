# Plan: charts and minifying without a JavaScript engine

The add-on ships GraalJS for two jobs: drawing a chart with ECharts, and minifying inline CSS and
JS with csso and terser. Neither needs it. Charts become a plain SVG drawn in Scala, with ApexCharts
taking over in browsers that can run it; minifying becomes a small WebAssembly module that runs as
ordinary Java classes. The engine then leaves the add-on: a 73 MB jar per architecture, its 159 MB
unpacked library, and the glibc requirement that comes with it.

**State:** planned 2026-12-23. Nothing built.

## What was measured

Dev machine, 4 cores, `-Xmx512M`, SerialGC. **Not on a Pi.** Memory is peak RSS above a bare JVM.

Minifying nine real pieces (34 KB) from a cold start:

| | time | memory |
|---|---|---|
| terser + csso, GraalJS isolate (today) | 830–930 ms | 340–375 MB |
| terser + csso, on QuickJS compiled to wasm | ~9.2 s | 398 MB |
| esbuild's wasm build | 1.1 s, then ~0.3 s a piece | 554 MB |
| oxc + lightningcss as wasm, GraalWasm isolate | ~0.5 s | ~275 MB |
| **the same wasm as Java classes (Endive), method splitting on** | **0.5–0.6 s** | **~95–125 MB** |

Output: 25,198 bytes today, 24,721 with oxc + lightningcss (6,262 and 6,141 gzipped).

A chart of 2,000 points: ECharts takes 0.9–1.7 s to the first one, then ~30 ms, at ~445 MB. A rough
drawing in plain JVM code took 28 ms, then 0.6 ms. It was a sketch and has not been compared with
ECharts by eye.

**Rejected:** running our present tools in wasm (ten times slower, no memory saved); esbuild
(heavier than today); GraalWasm (a native library per architecture for no gain); Endive compiling at
run time (~7.8 s, ~630 MB).

## Step 1. The server draws a step line itself

We draw one kind of chart: a single step line over time. ADR 0032 rejected drawing our own because of
axes, gaps and text widths; that holds for a chart library, not for one line that is also only the
simple version once step 3 lands.

- A pure function from `Series` and `ChartStyle` to an SVG string, in place of `ChartRenderer` and
  `ChartOption`. No context, mutex or lazy resource.
- It keeps what the tests hold today: a time axis, a break where a value is missing, a y axis that
  does not start at zero, the unit, every colour a CSS variable, no script.
- Time labels need a time zone. Check what ECharts uses today, and keep it or say why not.
- `echarts` leaves `package.json` and `build.sbt`.

**Test.** `ChartSuite`'s properties on the new drawing; a property test that every point is inside
the plot and ticks are evenly spaced. The two drawings side by side, for the user to look at, before
ECharts goes.

**Docs.** ADR 0032 rewritten, the architecture doc's `CHART` box and its one-context open question.

## Step 2. The minifier is a wasm module compiled to classes

- **Rust module** (`oxc` for JS, `lightningcss` for CSS): `alloc`, `css`, `js`; text in, text or an
  error out. Target `wasm32-wasip1`: `wasm32-unknown-unknown` pulls in browser bindings.
- **Endive** turns it into Java classes at build time. **Method splitting must be on**: without it
  two lightningcss functions, `Property::parse` and the nested-rule `parse_block`, were left to the
  interpreter, and every stylesheet goes through them. The build fails if any function is left over.
- `Minifier` keeps its interface, its content-addressed store and its error naming the card. The
  store's key becomes the module's hash.
- The GraalJS isolate leaves `build.sbt`, the `Dockerfile`, `run.sh` and CI. The test-only
  `FakePage` keeps in-heap GraalJS as a test dependency. Pkl keeps its own Truffle.

**Check before the switch.** Behaviour, not size: lightningcss may merge or rewrite rules, and
ADR 0020's layers rely on order (csso runs with restructuring off for this). The visual suite runs on
the new output, as do the shipped scripts' browser tests, including a body with a bare `return`.

**Measure.** `scripts/memory` before and after, and on the Pi once released.

**Open: where the wasm is built.** Recommended: the Rust source and the built `.wasm` (~5 MB) both
committed, with CI rebuilding it and failing on a difference, so `sbt compile` needs no Rust. That
needs a reproducible build, not yet checked. Otherwise CI builds and publishes it.

## Step 3. ApexCharts in the browser

- The first HTML holds step 1's SVG. A custom element around it loads ApexCharts, only on a page with
  a chart, and draws in a **shadow root**: a page update replaces ordinary elements and would
  silently kill the chart (ADR 0032).
- Its data is the `history` provider's `json` answer, the shape ADR 0031 already offers to people
  bringing their own chart library. This is its first real user in the library, so what is awkward
  there is a finding for that ADR.
- Without JavaScript, or if the library fails to load, the SVG stays.

**First, a spike in a real browser:** the chart survives an update of its card, of its parent and a
navigation; it is destroyed when it leaves; theme colours reach it, light and dark; the size of a
line-only build (the full file is 289 KB gzipped, the core 175 KB).

**Open, for the spike to answer:**
- How points reach the element: an attribute, or a signal that is never sent back.
- How the server knows a page has taken over, so it stops sending SVGs to it. The first version may
  send both.
- Which options an author gets, and whether the server's simple chart ignores the rest.

**Blocked on a licence for this repo.** ApexCharts may be bundled by a free open-source project only
if the whole project has an OSI-approved licence, and this one has none. Its licence file, or a link,
ships with it, and the README says users in organisations at $2M or more a year need their own.

## Order

Steps 1 and 2 stand alone and either can go first; the engine leaves the add-on with whichever lands
last. Step 3 needs step 1. Each is its own PR.
