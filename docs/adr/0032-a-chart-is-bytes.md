# ADR 0032 — A chart is drawn once, by the browser or by the server

A chart's card carries its readings, and the browser draws them with ApexCharts, with a tooltip and
zooming. One its author marks `.static()` carries instead an SVG a pure function on the server drew.
Neither sends anything of the other's: they are two cards (`historyChart`, `staticChart`), and the
server draws nothing for the first. The server runs no JavaScript.

## Decision 1 — the server's drawing

`ChartSvg.draw` draws one kind of chart: a step line over time. Its rules:

- **Steps, not slopes.** A state holds until it changes; a slope claims values nobody measured.
- **The value axis fits the data** and never starts at zero for its own sake: indoors, 21.4–21.6 °C
  would be a flat line at the top. A flat series sits in the middle of its axis.
- **A value that is not finite breaks the line.**
- **The value labels start at the card's edge**, their gutter no wider than the longest, and the unit
  sits above them, so neither pushes the plot in. The browser's drawing keeps to the same.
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

## Decision 2 — the browser's chart is an element with a shadow root

`<fh-chart>` (`src/js/chart.ts`) has the readings as an attribute, so they come in the same patch as
the card, and an empty SVG of the chart's proportions as its content.

- **The empty SVG holds the size**, before the chart is drawn and under it after: it sizes the card,
  and in a popup the card is what sizes the dialog, so drawing moves nothing.
- **A chart is drawn in the first frame it is in**, on a reload too: a page that opens showing one
  loads the library from its head, ahead of the module that defines the element (`cardDef.jsModules`,
  ADR 0020), and holds the paint for both (`blocking="render"`). Each half is needed: an `import()`
  once the element exists is too late even from cache, and without the hold 12 of 15 reloads at a
  quarter of the CPU speed painted the empty box between the two scripts, against 0 of 30 with it.
  The price is a first paint some 50 ms later at a phone's speed, with the chart in it, and on a
  first visit a page that waits for the library to download. Firefox ignores the hold, and may show
  the empty box for a frame. Tried and dropped: the server's drawing for that moment (every chart
  drawn, cached and sent twice; ApexCharts' own hydration redraws too), and the last drawing kept in
  the tab.
- **Drawn before its font is there, a chart is drawn again when it is**: it is laid out once, by its
  labels' size.
- **A failed fetch is `{"error": …}` in the readings**, and the element says so in the chart's place,
  as it does when the library cannot be loaded. Without JavaScript the box stays empty.
- **A morph is why it needs a shadow root.** A chart keeps its state in a JS object tied to an
  element, and a morph that replaces that element kills it silently. `data-ignore-morph` is not the
  fix: it refuses every element inside as a patch target, for ever. The pinned Datastar morph walks
  light-DOM children only, so it sees one tag with attributes, and an attribute changing is the
  update.
- **Only a dashboard with a browser's chart loads the library** (some 200 KB gzipped with zooming, a
  file of its own named by its content), after the page has loaded where the chart is in a popup not
  open yet. The element is in the page's own module and imports the library if it must, so a chart
  arriving by a repaint needs nothing more.
- **HA reduces the readings, not we.** A statistics window answers one value a period: at most 719
  points for the presets. HA's history command reduces nothing, so where a window falls back to raw
  rows and there are more rows than periods, the provider averages them per period as HA would. A raw
  window is every reading, as its author asked; the browser thins what it draws, and again from all
  of them over what is zoomed to.
- **Zooming is asked for** (`.zoomable()`): over averages it shows nothing new. It is kept while the
  window moves on with time, and dropped when another window is chosen.
- **An author sets what both can do**: size, line, fill and unit. ApexCharts' own options are not
  passed through, or `.static()` would lose them without a word.

## Consequences

- **A chart is an ordinary leaf card**: it patches, caches, resumes and survives a morph.
- **The server's drawing is a transform stage**, whose job is ADR 0031's; this ADR owns how it is made.
- **The two may label an axis differently**: each picks its own ticks, and the browser's times are in
  the viewer's zone where the server's are in its own.
- **ApexCharts' licence is not open source.** It may ship inside a free project whose own licence is
  OSI-approved, as this one's is; an organisation at $2M or more a year needs a licence of its own
  (`home-addon/DOCS.md`). A paid component could not bundle it on these terms.
- **Open: the server's drawing does not truly resize.** It is drawn at a fixed size and scaled by the
  browser, labels included, because it is drawn before any layout exists.

## A gauge is neither

`c.gauge` (`components/base/gauge.pkl`) is SVG in the card's own template. ApexCharts has a gauge, but
it would bring the library to pages with no chart and draw in a shadow root, where a card's `middle`
cannot go. The two numbers are signals written as CSS variables, and CSS does the arithmetic, so a
change is a few bytes and the first paint needs no script. A reading that is no number makes the CSS
invalid; each part's `stroke-width` then falls back to 0, so that part is gone rather than wrong.
