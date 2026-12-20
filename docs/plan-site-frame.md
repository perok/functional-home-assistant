# Plan: a header and a nav outside `<main>`, the frame the page's own (#794)

The bottom bar moves 8 px between a page that scrolls and one that does not. It sits inside the
dashboard's card, so inside the theme's `<main>`, which BeerCSS pads `.5rem` top and bottom: a
short page's `fillScreen()` column ends inside that padding, a long page's `stick("bottom")` pins
the bar over it. The same holds for a `stick("top")` header.

The fix is the frame's, not a card's: the page places a header and a nav as siblings of
`<main>`, so `<main>` keeps its padding and the bars never sit in it. And the frame is the page's,
not the theme's: all a theme took from `chrome` was a class on `<main>`, which `theme.classes`
already reaches.

## The shape

```html
<div id="root">                                      <!-- a column at least the screen's height -->
  <header class="fh-frame-top">…</header>            <!-- sticky top:0; hidden when empty -->
  <main class="fh-main">…dashboard…</main>           <!-- grows; the theme's padding -->
  <nav class="fh-frame-bottom" aria-label="…">…</nav><!-- sticky bottom:0; hidden when empty -->
  <div id="popups">…</div>
</div>
```

The page scrolls, not `<main>`: the phone's address bar still collapses, and the per-dashboard
scroll restore (`shell.ts`) keeps reading the window.

## Steps

1. **The page owns the frame.** `core/page.pkl`'s template is the shape above, fixed. It gains
   two nodes slots, `header` and `nav`, holding the author's node when set and nothing when
   null; their ids default to `h` and `n`, as the body's to `c`. `Theme.chrome` is deleted, and
   with it the page's two refusals (a missing hole, a claimed id). `theme-beer.pkl` maps
   `["fh-main"] = "fh-main responsive"`, so its page is what it was.
2. **Pkl surface.** `entry.pkl` gains `header: c.Node? = null`, `nav: c.Node? = null` and
   `navLabel: String = "Pages"`.
3. **The frame's CSS** (`core/css.pkl`): `#root` a flex column of at least `100dvh`;
   `.fh-main` grows and is a column box for the dashboard's card, so `.grow()` on that card
   fills what the bars leave; the bars sticky on `--fh-page`, above the content and below the
   popup dialog; an empty bar hidden. The plain theme's body margin goes, or the bars sit 8 px
   off the edge: `.fh-main` takes the padding instead.
4. **Fill and stick.** `fillScreen()`, `.fh-fill-screen` and `--fh-chrome-block` are deleted:
   screen-high inside a frame with bars is taller than the screen. `.grow()` is the fill along
   the container's direction; new `.stretch()` is the fill across it (a row's card as tall as
   the row; a column's cells already are). `.stick(edge)` stays, for a card inside the content;
   under a frame header a `stick("top")` card sticks beneath it, a documented limit.
5. **Tests.** The property is "the bar's edge is the screen's, whether the page scrolls or
   not": `smoke-layout-fill` becomes a dashboard with a `header` and a `nav`, measured at a short
   and a long body against the viewport (the case that measured 792 vs 800). Pkl facts: the
   header and nav ids, nothing in either when null, `.stretch()`'s class. The chrome facts in
   `page.test.pkl` and `PklBuildSuite` go with `chrome`.
6. **Docs, same commit as the code**: ADR 0002 ("The page is a card, and the theme owns its
   frame"), ADR 0008's fill and stick, `docs/terminology.md` (chrome keeps one sense, the
   browser's), `theme.pkl`'s point 6, `docs/writing-dashboards.md`'s bottom-bar section
   (`nav = …`), `docs/writing-components.md`'s builder list, `modules/fh-datastar-view/CLAUDE.md`.
7. RenderBench before and after (the page template changes).

## Not in this plan

- **A site-wide header or nav.** Each dashboard is still its own page, so a bar on every page is
  set per dashboard (or once through `dashboards { default { nav = … } }`). With #732 the frame
  survives navigation and the bar is not redrawn on a floor switch; that is where a site-level
  one belongs.
- **A generic landmark builder** (`.landmark("nav", …)` on any card): wait for a second case.
