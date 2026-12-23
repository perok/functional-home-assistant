# Plan: charts and minifying without a JavaScript engine

The add-on shipped GraalJS for two jobs: drawing a chart with ECharts, and minifying inline CSS and
JS with csso and terser. Neither needs it. Charts are a plain SVG drawn in Scala, with ApexCharts to
take over in browsers that can run it; minifying is a small WebAssembly module that runs as
ordinary Java classes. The engine has left the add-on, and with it a 73 MB jar per architecture and
its 159 MB unpacked library.

**State:** steps 1 (ADR 0032) and 2 (`modules/minify-wasm`) are built. Step 3 is not; its browser spike is done.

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

**The spike** ran ApexCharts 8.10.1 in Chromium, on the real page with the real history provider and a
fake recorder, on a dev machine.

| question | answer |
|---|---|
| Does it survive an update of its card? | Yes: same element, same drawing. New readings change the `readings` attribute and redraw in place, 6–10 ms |
| A popup, a resize | Draws at the right width in both |
| Is it destroyed when it leaves? | Yes. Six more visits to the page left no extra DOM node or listener |
| Theme colours | `var(--fh-…)` works as a colour, and a switch to dark needs no redraw. The tooltip is white until our CSS in the shadow root styles it |
| The script arrives after the SVG is on screen | It takes over at the same height with no layout shift, if the SVG is measured before the shadow root hides it |
| A finger dragged up over it | The page still scrolls |
| Time to draw 300 / 2,000 / 8,640 points | 23 / 23 / 37 ms; at a sixth of the CPU 57 / 71 / 93 ms |
| Script, line and area charts with zoom | 195 KB gzipped, 160 KB with brotli; without zoom 178 / 147; the default build 286 / 229 |
| Readings sent, gzipped, 300 / 2,000 / 8,640 points | 1.5 / 9.1 / 24.6 KB; the SVG is 1.8 KB for any of them |

Not tried: Safari, Firefox, a real phone, a parent card replaced around the chart, a pinch or a
sideways drag.

**What follows from it**
- Readings reach the element as an attribute. No signal is needed.
- The server sends both the SVG and the readings. The SVG costs under 2 KB, so tracking which pages
  have taken over is not worth its state.
- **The `json` answer has to be thinned for a chart.** It is every reading, so a busy sensor would
  resend 25 KB each time its chart redraws. The chart stage already thins; the same thinning becomes
  something a `json` slot can ask for.
- The script is its own file, cached by its content hash, loaded after the page has painted.

**Open**
- Tooltip only, or zooming too? Zooming costs 17 KB, and on a phone competes with scrolling the page.
- Which ApexCharts options an author can set. Proposed: only today's (size, line, fill, unit) at
  first.

**Licence.** ApexCharts may be bundled by a free open-source project whose whole licence is
OSI-approved, which this one's is (Apache-2.0). Its licence file, or a link, ships with it, and the README says users in organisations at $2M or more a year need their own.
