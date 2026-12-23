# ADR 0032 — A chart is bytes first, and the browser draws it again

A pure function turns a series into an SVG string that goes into the card, so the first HTML is
complete. Where the browser can run it, ApexCharts then draws the same readings over that SVG, for
what a picture cannot do: a tooltip, and zooming. The server runs no JavaScript.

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

`<fh-chart>` (`src/js/chart.ts`) holds the SVG as its content and the readings as an attribute.

- **A morph is why it needs a shadow root.** A chart keeps its state in a JS object tied to an
  element, and a morph that replaces that element kills it silently. `data-ignore-morph` is not the
  fix: it refuses every element inside as a patch target, for ever. The pinned Datastar morph walks
  light-DOM children only, so it sees one tag with attributes, and an attribute changing is the
  update.
- **The SVG stays until the library has loaded**, and for good without JavaScript, when it cannot be
  fetched, or when there are no readings; a failed fetch's label is content too. It is hidden, not
  removed, once the chart over it is drawn: it is what sizes the card, and in a popup the card is what
  sizes the dialog, so a chart that took its place resized the popup in front of the reader.
- **Both are sent, whatever the browser has.** 300 readings and their SVG are under 2 KB each compressed, so knowing
  which pages have taken over is not worth its state.
- **Only a page with a chart loads the library** (180 KB gzipped, a file of its own named by its
  content), and only one that can zoom loads zooming (17 KB more). The element is in the page's own
  module, so a chart arriving by a repaint or in a popup needs nothing more.
- **HA reduces the readings, not we.** A statistics window answers one value a period: at most 719
  points for the presets. HA's history command reduces nothing, so where a window falls back to raw
  rows and there are more rows than periods, the provider averages them per period as HA would. A raw
  window is every reading, as its author asked; the browser thins what it draws, and again from all
  of them over what is zoomed to.
- **Zooming is asked for** (`.zoomable()`): over averages it shows nothing new. It is kept while the
  window moves on with time, and dropped when another window is chosen.
- **An author can keep the SVG** (`.static()`): the readings are left out of the page, which is the
  "no readings" case above, so the element needs no second rule and the library is not loaded.
- **An author sets what both drawings can do**: size, line, fill and unit. ApexCharts' own options
  are not passed through, or the first HTML would differ from what replaces it.

## Consequences

- **A chart is an ordinary leaf card**: it patches, caches, resumes and survives a morph.
- **The drawing is a transform stage**, whose job is ADR 0031's; this ADR owns how it is made.
- **The two may label an axis differently**: each picks its own ticks, and the browser's times are in
  the viewer's zone where the server's are in its own.
- **ApexCharts' licence is not open source.** It may ship inside a free project whose own licence is
  OSI-approved, as this one's is; an organisation at $2M or more a year needs a licence of its own
  (`home-addon/DOCS.md`). A paid component could not bundle it on these terms.
- **Open: the server's drawing does not truly resize.** It is drawn at a fixed size and scaled by the
  browser, labels included, because it is drawn before any layout exists.
