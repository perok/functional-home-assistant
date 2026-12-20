# Plan: a header and a footer outside `<main>` (#794)

The bottom bar moves 8 px between a page that scrolls and one that does not. It sits inside the
dashboard's card, so inside the theme's `<main>`, which BeerCSS pads `.5rem` top and bottom: a
short page's `fillScreen()` column ends inside that padding, a long page's `stick("bottom")` pins
the bar over it. The same holds for a `stick("top")` header.

The fix is the frame's, not a card's: the page places a header and a footer as siblings of
`<main>`, so `<main>` keeps its padding and the bars never sit in it.

## The shape

```html
<div id="root">             <!-- the page card: a column at least the screen's height -->
  <header id="h">…</header>  <!-- only when the dashboard sets one; sticky top:0 -->
  <main>…dashboard…</main>   <!-- the theme's; grows, keeps its padding -->
  <nav id="f" aria-label="…">…</nav>  <!-- only when set; sticky bottom:0 -->
  <div id="popups">…</div>
</div>
```

## Steps

1. **Pkl surface.** `entry.pkl` gains `header: c.Node? = null` and `footer: c.Node? = null`.
   `core/page.pkl` gains two nodes slots, `header` and `footer`, each holding the author's node
   in the page card's own element (`<header>`, `<nav aria-label>`) when set, nothing when null.
   The header's ids default to `h`, the footer's to `f`, as the body's to `c`, so no id moves
   when one is added.
2. **The chrome places them.** A theme's `chrome` places `{{{header}}}` and `{{{footer}}}` bare,
   as it does `{{{popups}}}`; both default chromes (`theme.pkl`, `theme-beer.pkl`) do. The build
   refuses a chrome missing either, with the existing message extended.
3. **The frame's CSS** (`core/css.pkl`, beside the layout CSS): `#root` a flex column of at
   least `100dvh`; `main` grows; the header `position:sticky; top:0`, the footer `bottom:0`, both
   on `--fh-page`, above the content and below the popup dialog.
4. **Delete what this replaces**: `fillScreen()` and `.fh-fill-screen`, and
   `--fh-chrome-block` with it. `.stick(edge)` stays: a card that sticks inside the content is
   still a card's choice.
5. **Tests.** The property is "the bar's bottom edge is the screen's, whether the page scrolls
   or not": `smoke-layout-fill` becomes a dashboard with a `header` and `footer`, measured at a
   short and a long body, both edges compared to the viewport (the case that measured 792 vs
   800). Pkl facts: the page template's refusal, the header/footer ids, nothing emitted when
   null.
6. **Docs, same commit as the code**: ADR 0002 ("The page is a card, and the theme owns its
   frame"), ADR 0008's `fillScreen()`, `docs/terminology.md` (chrome), `theme.pkl`'s point 6,
   `docs/writing-dashboards.md`'s bottom-bar section (`footer = …` instead of a sticky row),
   `modules/fh-datastar-view/CLAUDE.md`'s layout line.
7. RenderBench before and after (the page template changes).

## Not in this plan

- **A site-wide header or footer.** Each dashboard is still its own page, so a bar on every
  page is set per dashboard (or once through `dashboards { default { footer = … } }`). With #732
  the frame survives navigation and the bar is not redrawn on a floor switch; that is where a
  site-level one belongs.

## Open questions

- **Q1 — footer element.** `<nav aria-label>` (a bar of page links is a navigation landmark) or
  `<footer>` (any closing content)? Recommended: `<nav>`, and the property named `nav`, so the
  name says what it is for; its label a `navLabel: String = "Pages"`.
- **Q2 — delete `fillScreen()`?** Its one use is the case this replaces. Recommended: delete.
- **Q3 — required holes.** Refuse a chrome without `{{{header}}}`/`{{{footer}}}` (a theme that
  forgot them silently drops a dashboard's bar), or refuse only when a dashboard sets one?
  Recommended: always required, as `{{{popups}}}` is.
