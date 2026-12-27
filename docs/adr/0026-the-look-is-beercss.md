# ADR 0026 — The look is BeerCSS: an MD3 framework that styles semantic HTML

- **Status:** Accepted
- **Date:** 2026-07-08
- **Scope:** `lib/theme.pkl`, `lib/theme-beer.pkl`, `runtime/http/AssetCache.scala`
- **Owns:** the choice of CSS framework and what that choice constrains.
  ADR 0020 owns how CSS is *layered* (base / component / theme); ADR 0008 owns
  the `fh-` layout contract. Neither depends on this one being BeerCSS.

## Context

The dashboard needed a Home Assistant-like look — neutral background, white
cards, 12px radius, HA blue — on a frontend that is **backend-rendered, has no
build step, and is not an SPA**: Mustache templates emit final HTML strings and
Datastar morphs them into place. The placeholder Pico theme did not get there.

The field of maintained Material Design 3 implementations that survive those
constraints is small:

| Option | Verdict |
|---|---|
| **BeerCSS 5** | **Chosen.** The only maintained MD3 implementation that is plain CSS over *semantic elements* — it styles `<article>` as a card, `<button>`, `<dialog>`, `<i>` natively, which is what the templates already emit. ~14 KB brotli, MIT, active, no build step, JS optional (not loaded here). |
| Material Web (`@material/web`) | Web Components, and **in maintenance mode** (Google moved the team to its internal Wiz framework). Dead end. |
| MDUI 2/3 | Web Components + shadow DOM, ~85 KB gz. Client-side rendering fights the model: the backend owns the HTML. Rejected. |
| MDC-web / Materialize | MD2, deprecated or stale. Rejected. |
| Tailwind `@apply` | Full control, but hand-maintains every component's CSS *and* adds a toolchain. Rejected; its lasting ideas — a semantic class contract, a static assets route — landed here and in ADR 0020 without it. |


## The decision

`lib/theme-beer.pkl` is the default and only shipped theme, wired by
`entry.pkl`, loading a **pinned** BeerCSS from CDN — never `@latest`, because
the version is part of the visual contract and rides the wire snapshots.
`theme.pkl` stays the contract (`open class Theme`), and a new look is a sibling
module exporting a `theme: Theme` (the theme-author notes in `theme.pkl`'s module doc).

**Its palettes are its own** (`lib/theme-beer-palettes.pkl`, picked with `theme { palette = "dusk" }`).
What one holds is the MD3 role set BeerCSS paints with, so a palette means nothing to a theme on
another framework, and the setting is on `BeerTheme`, not on the `Theme` contract. Every palette but
HA's derives its HA tokens from its roles, so the two cannot disagree.

Three properties of the framework are load-bearing for everything downstream,
and each is a trap if forgotten.

### 1. Colours follow the device, in CSS

`beer.min.css` puts light values on `:root, body.light` and dark values **only** on `body.dark`, a
class its script adds. This theme's palette is therefore emitted **on `body`**, light and
then dark under `prefers-color-scheme`, and sets every colour BeerCSS keeps under `body.dark`, so
nobody needs to add that class. A new version that keeps another variable there needs it in the
palettes too.

The consequence to know here: **colour mode is device-driven only.**

### 2. BeerCSS's script is not loaded

It would write over what the server sends: a slider's fill and its wrapper's whole inline `style`, which
a morph wipes and the script then writes again. The slider card paints its own fill, from the server and
during a drag (`components/base/slider.pkl`), dialogs and tabs are ours, and colours are CSS (above).
Measured with 5.0.4: the browser suites pass and the pictures are byte for byte the same with and without
it, and a page loads 18.7 KB (5.9 KB gzipped) less.

### 3. The icon set is MDI, not the Material Symbols BeerCSS bundles

Home Assistant's own entity `icon` attribute is an MDI name, so MDI is the only
set that can render the icon an author actually chose. The theme loads
`@mdi/font` and restates the `font-family` on the card selector, because
BeerCSS styles a bare `<i>` as Material Symbols and would otherwise win the
cascade. Its cost (~394 KB of woff2 for a few dozen used glyphs) and the
build-time SVG-inlining path that should replace it are on the `mdiCdn` doc
comment in `theme-beer.pkl`. Until then it is the theme's one
`deferredStylesheets` entry — nothing about the page's layout depends on a
glyph, so it must not hold up the first paint.

## Consequences

- **The DOM is BeerCSS-flavoured on purpose**, and the rules keyed on framework
  class names live in the cards that emit them — ADR 0020 has that argument and
  the `--fh-*` colour seam that keeps a card from naming a framework role.
- **Offline works from a warm cache.** `AssetCache` fetches every theme
  stylesheet and script (and the relative `url(...)` refs inside a cached
  stylesheet) once at startup, serves them from `/assets/:name`, and rewrites
  the page URLs; any fetch failure falls back to the original URL. Local
  controls keep working when the internet does not, which is the case that
  matters.
- **BeerCSS reaches a card only through the theme's class rules.** A card emits
  `fh-` classes alone, and theme-beer's `classes` adds BeerCSS's beside them
  (`fh-tabs` -> `fh-tabs tabs`; ADR
  0020). The slider takes nothing from it: its track is the card's own. One leak is left: BeerCSS also matches class SUBSTRINGS
  (`[class*=-round]` sets `border-radius !important`; also `margin`, `-text`,
  `-padding`, `-width`, `divider`, `blur`, `ripple`), so a new `fh-` name must
  contain none of them unless it means BeerCSS's.
- **Tabs run on BeerCSS's native `.tabs > a` markup** (ADR 0006's `TabButton`),
  which means its indicator rules own the geometry: a `.tabs>a{inline-size:auto}`
  override to make labels hug their text was tried and reverted — it detaches
  the active underline, because the anchor stops being its containing block.
- **Nothing calls `ui(...)` or `material-dynamic-colors`.** Behaviour
  is Datastar's and the backend's; BeerCSS is paint only.

Per-component markup and class names are upstream documentation — the `beercss`
skill points at the context7 source and carries the project-specific caveats
this ADR does not repeat.
