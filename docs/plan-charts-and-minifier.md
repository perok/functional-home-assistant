# Plan: charts and minifying without a JavaScript engine

The add-on shipped GraalJS for two jobs: drawing a chart with ECharts, and minifying inline CSS and
JS with csso and terser. Neither needs it. Charts are a plain SVG drawn in Scala, with ApexCharts to
take over in browsers that can run it; minifying is a small WebAssembly module that runs as
ordinary Java classes. The engine has left the add-on, and with it a 73 MB jar per architecture and
its 159 MB unpacked library.

**State:** steps 1 (ADR 0032) and 2 (`modules/minify-wasm`) are built. Step 3 is not.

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
drawing in plain JVM code took 28 ms, then 0.6 ms.

**Rejected:** running our present tools in wasm (ten times slower, no memory saved); esbuild
(heavier than today); GraalWasm (a native library per architecture for no gain); Endive compiling at
run time (~7.8 s, ~630 MB).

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

**Licence.** ApexCharts may be bundled by a free open-source project whose whole licence is
OSI-approved, which this one's is (Apache-2.0). Its licence file, or a link, ships with it, and the README says users in organisations at $2M or more a year need their own.
