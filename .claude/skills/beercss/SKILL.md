---
name: beercss
description: BeerCSS (Material Design 3 CSS framework) reference for the fh-datastar-view theme — consumption model, verified facts, JS caveats, and how it must coexist with Datastar SSE morphing. Use when writing or reviewing the BeerCSS theme, its token bridge, or BeerCSS classes in card templates.
---

# BeerCSS (Material Design 3)

Pinned version: **4.x** (4.0.23 as of 2026-06-29; re-verify before bumping).
CDN: `https://cdn.jsdelivr.net/npm/beercss@<version>/dist/cdn/beer.min.css`.
MIT. ~14 KB brotli. Implements **MD3 / M3 Expressive**.

## Docs — use context7, don't guess

For per-component markup and classes (cards, dialogs, tabs, sliders, buttons,
helpers, settings), use the **context7 MCP tool** (`resolve-library-id` →
`/beercss/beercss`, then `query-docs`) instead of web search or fetching raw
GitHub markdown. It tracks the same upstream docs directly and needs no local
mirror. The beercss.com site is JS-rendered — WebFetch gets nothing useful
from it.

What context7 can't tell you: the JS/runtime gotchas below are spike-verified
against this project's actual DOM behavior (slider fill repaint, Datastar
morph survival, `.button` box-sizing) — no doc source has them. **Verify
empirically before relying on a NEW behavior** the same way — a scratch
`.html` file with the pinned CDN link and the exact markup our Mustache
templates emit, checked in a browser (or `curl` the `beer.min.css` and grep
the selector). Blog posts are mostly v3; class names changed across majors.

## Consumption model (three ingredients)

1. **Settings** — global: `<body class="light|dark">` (no class = follows
   device `prefers-color-scheme`), CSS custom properties (`--primary`,
   `--on-primary`, `--primary-container`, `--surface`, `--surface-container*`,
   `--on-surface`, `--on-surface-variant`, `--outline`, `--outline-variant`,
   `--error`, `--background`, `--size`, `--font`, `--font-icon`, `--speed1..4`).
   Theming without JS = just define these variables in CSS.
2. **Elements** — BeerCSS styles **semantic HTML directly**: `<article>` is a
   card, `<button>` a filled MD3 button, `<dialog>` a dialog, `<nav>` a bar,
   `<i>icon_name</i>` a Material Symbols icon. This is why it fits our
   templates: they already emit `article`/`button`/`dialog`. GOTCHA: `<header>`
   is styled as a 4rem app-bar grid (`display:grid;min-block-size:4rem`) —
   inside a card template it can swallow inline label text (bit the slider
   card); use a `.row` div (`.max` = flex-grow spacer) for label lines
   instead. Tab bars are `.tabs > a` anchors (the `TabButton` card).
3. **Helpers** — modifier classes: `round`/`no-round`/`border`/`fill`,
   `padding`/`margin`/`space` (+ `tiny-|small-|medium-|large-` prefixes),
   `elevate`, `left-|center-|right-align`, `primary|secondary|tertiary|error`
   (+ `-container`/`-text`/`-border` variants), `responsive`, `s`/`m`/`l`
   breakpoint prefixes, `active`.

## JavaScript: beer.min.js ships for VISUALS only

`beer.min.js` IS in the theme's `scripts` (`theme-beer.pkl`) — needed for the
slider's live track-fill during a drag and the auto light/dark `<body>` class.
It binds via delegated listeners + a MutationObserver, so its bindings survive
Datastar SSE morphs (spike-verified); the slider fill is ALSO backend-baked
into the template (`--_start`/`--_end` inline style) so every morph is correct
without JS.

Two traps in that repaint, both bitten:

- It assigns **`style.cssText`**, so it REPLACES the `.slider` wrapper's whole
  inline style. Nothing else may live there — the fill colour goes on the inner
  `<span>`'s own `style` (`--fh-fill-colour`, painted by
  `.fh-slider-body>.fh-slider.fh-slider>span:not([class])`, which outranks
  `.slider.max>span{background:currentcolor}` and
  `.slider>input:disabled~span:not([class]){background:var(--outline)}` — at
  equal class count the latter greyed every disabled row's fill).
- It computes the percentage **unrounded**. A rounded server value therefore
  twitches into place one frame after load (`39%` → `39.37…%`), so the baked
  `fill` transform must not `$round`.

`.button`/`button` is `inline-flex` + **`box-sizing:content-box`**, so it sizes
to its label and a plain `inline-size:100%` overflows by its 2rem of padding.
The button card makes a labelled button (`.fh-press`) fill its layout cell with
`inline-size:100%;box-sizing:border-box` — without it a row of nav buttons is
short pills left-aligned in equal cells, spaced by leftover cell rather than by
the gap. It also overrides BeerCSS's primary fill: a labelled button rests on
the card surface (`--fh-surface`) and takes the accent only while `fh-active`.
BeerCSS's hover/focus state layer is a `currentColor` overlay on `::after`, so
it works on any background. `.chip` is the opposite primitive and is already
`border-box`, content-sized and pill-shaped. It is what the `pill` card renders,
on the same surface, paired with an `fh-hug` cell.

`.slider.max` is `position:absolute;inset:0` — the whole card IS the slider, so
anything drawn over it (`.slider-head`) needs `pointer-events:none` or it
becomes a dead strip. It also ships `touch-action:none` + `cursor:grab`; the
slider card overrides both (`pan-y` so a slider card still scrolls, `ew-resize`
because the control only moves sideways), and its `cardDef.script`
(`sliderTouchScript` in `components/base/slider.pkl`) decides when a touch is a
drag rather than a scroll.

Dashboard BEHAVIOR stays with Datastar/backend: dialogs are transient
`<dialog open>` fragments patched into `#popups`, tab switching is our surface
swap + `data-class` active toggling, theming is our token system. Nothing uses
`ui(...)` or `material-dynamic-colors` at runtime — don't reach for them.

## Project conventions (fh-datastar-view)

- `lib/theme-beer.pkl` is the DEFAULT (and only shipped) theme — wired in
  `entry.pkl`; contract class + theme-author guide in `theme.pkl`, and the
  choice itself is ADR 0026. Contract classes (`.card`, `.popup`,
  `.tabbar`, `.fh-row`…) stay on the markup — BeerCSS element styling applies
  *underneath* them.
- LAYOUT does not use BeerCSS's `grid`/`s* m* l*` classes: the dashboard's
  grid is the theme-agnostic `fh-` contract (`.fh-grid`/`.fh-cell`/
  `.fh-cols-*`, `theme.pkl`'s `layoutCss` — ADR 0007), which theme-beer
  interpolates into its `styles`. BeerCSS helpers are still fine ON cards
  (via `cellClass`/card templates), but cell sizing rides on `fh-cols-*`.
- The color variable names are BeerCSS's MD3 roles — **SETTINGS.md via
  context7 is the authoritative list**. The palettes are
  `theme-beer-palettes.pkl`, picked by `theme { palette = "dusk" }` and
  amendable as `BeerTheme`'s `hidden md3Light`/`md3Dark` (styles recompute
  late-bound); HA-named tokens (the shared `tokens.pkl`, or the palette's own
  roles under those names) win last via the
  re-pointing layer. Nothing uses `material-dynamic-colors` at runtime.
- Pin the CDN version in the stylesheet URL; never `@latest` (wire snapshots +
  visual stability).
