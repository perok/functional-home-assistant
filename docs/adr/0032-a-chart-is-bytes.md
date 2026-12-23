# ADR 0032 — A chart is bytes, drawn by the server in plain Scala

A pure function turns a series into an SVG string that goes into the card. No chart JavaScript
reaches the browser, and none runs here.

## Decision

`ChartSvg.draw` draws one kind of chart: a step line over time. Its rules:

- **Steps, not slopes.** A state holds until it changes; a slope claims values nobody measured.
- **The value axis fits the data** and never starts at zero for its own sake: indoors, 21.4–21.6 °C
  would be a flat line at the top. A flat series sits in the middle of its axis.
- **A value that is not finite breaks the line.**
- **Times are labelled on the wall clock of the process's zone**, the one CEL's `time_zone` names,
  so a day a clock change makes 23 or 25 hours long keeps round labels. Midnight shows its date.
- **Every colour is a CSS custom property** (`--fh-chart-line`, … falling back to base tokens). The
  bytes are shared by every viewer and survive a light/dark switch, so a literal colour is wrong on
  the other palette; a test fails on one.
- **The unit and the colours are escaped here**, because the SVG enters the page unescaped.

A drawing of 300 points, the most the stage lets through, takes about 0.2 ms and 7 KB, so nothing is
pooled, serialised or started lazily.

## Why not a chart library on the server

ECharts did this in a GraalJS isolate: hundreds of MB and about a second to the first chart, for one
line. What a library buys is what this chart does not have: other series kinds, legends, layout.
**Text cannot be measured without a text engine**, so the left gutter counts characters at a digit's
width and time labels keep a fixed distance; a page font much wider than the usual ones would crowd
them. That is the price, and it is why a second chart kind should not be added here: a chart that
needs one belongs in the browser.

## What this gives up

Interaction: hover, tooltips and a draggable axis.

## Consequences

- **A chart is an ordinary leaf card**: it patches, caches, resumes and survives a morph, and works
  with JS off.
- **The drawing is a transform stage**, whose job is ADR 0031's; this ADR owns how it is made.
- **Open: a chart does not truly resize.** It is drawn at a fixed size and scaled by the browser,
  labels included, because the server draws before any layout exists and the first HTML must be
  complete.

## A chart library in the browser

**The morph is the obstacle.** A canvas chart keeps its state in a JS object tied to an element, and
a morph that replaces that element severs it **silently**: a dead chart. `data-ignore-morph` is not
the fix: it refuses every element inside the marked subtree as a patch target, forever, so it also
kills every live update beneath.

**A shadow root is the fix**: the pinned Datastar morph walks light-DOM children only, so a custom
element holding its chart in a shadow root presents one tag with attributes, and attribute changes
are the update path. The data rides an attribute or a `_`-prefixed signal (never on a request). It
costs the library on every phone, disposal on disconnect, theme colours passed in, and a smoke test
around a live chart. The server's drawing stays as what a browser without JS shows (ADR 0024).

## The JavaScript engine that is left

The minifier (csso and terser) still runs JavaScript, in Oracle's GraalJS **polyglot isolate**. It
starts an engine only for pieces it has not seen and closes it after, because an isolate costs
hundreds of MB on a Pi. The isolate is faster and smaller than interpreting in the JVM heap;
Oracle's build uses several times less native memory than the community one, which stays a drop-in
if the licence is ever unwanted. A GraalVM JDK base image is rejected: 5× the RSS for the same speed.

Facts about running it that look wrong and are not:

- **The host runs Truffle's fallback runtime, deliberately**: guest code compiles inside the
  isolate, so the host's "supports compilation: false" is not a health check.
- **`spawnIsolate` belongs on the engine builder, not the context builder**, where it is silently
  ineffective; it needs GraalJS 25.3 or later.
- **A native library and jars of different versions run silently** with the wrong GraalJS; a suite
  compares the two and fails.
- **pkl-core and GraalJS move together**: pkl-core runs on a newer `truffle-api` than it was built
  against, never an older one.
- **The image carries no in-heap JavaScript**, so with a broken isolate inline CSS and JS are served
  as written.
