# Plan: the frame is a card (#794)

The first build of #808 put `header` and `nav` slots on the page card itself, so every dashboard's
root carried the bars as a concept of the page. This moves them into an ordinary card: the page
knows a body and popups only, and the bars are a `frame` card's, like a popup's head is a popup's.

## The shape

```html
<div id="root">                                         <!-- the page: body + popups, nothing else -->
  <div class="fh-frame" id="frame">                     <!-- c.frame: a column at least the screen's height -->
    <header class="fh-frame-top">…</header>             <!-- sticky top:0; hidden when empty; node h -->
    <main class="fh-main">…the dashboard's card c…</main>
    <nav class="fh-frame-bottom" aria-label="…">…</nav> <!-- sticky bottom:0; hidden when empty; node n -->
  </div>
  <div id="popups">…</div>
</div>
```

| node | id |
|---|---|
| page | `root` |
| frame | `frame` |
| the author's card, in `<main>` | `c`, or its own |
| header / nav | `h` / `n`, or their own |
| popup host | `popups` |

So no existing id moves, whether the frame is written by the author or put in by `entry.pkl`.

## Steps

1. **The frame card** (`components/base/frame.pkl`, `c.frame(body)` on the facade):
   `.header(node)`, `.nav(node)`, a `navLabel` (default `"Pages"`). Its `cardDef.css` holds the
   frame's CSS: the column, `<main>` growing, the bars sticky and hidden when empty, `body`'s
   margin. Not a layout cell.
2. **The page is body and popups again** (`core/page.pkl`): `{{{body}}}{{{popups}}}`, the
   `.fh-frame` class, `header`/`nav`/`navLabel` gone from it and from `entry.pkl`.
3. **`entry.pkl` wraps a card that is not a frame** in a plain `c.frame(card)`, so every page has
   one `<main>`. A `c.frame` anywhere but the top of a dashboard's tree is a build error (two
   `<main>`s).
4. **Popups**: `popupMod.cases` takes the one root again, the frame, so a popup opened from a bar
   is collected; `popup.test.pkl` back to its original calls.
5. **Kept from the first build**: `Theme.chrome` deleted and `fh-main` reached through
   `classes`; `fillScreen()` and `--fh-chrome-block` deleted; `.stretch()`; theme-beer's flow
   margin override covering the nav; the browser test measuring both bars' edges on a short and a
   long page.
6. **Tests.** Frame facts: the ids, the bars empty when unset, the refusal below the top, a
   wrapped card and a written frame building the same ids. Page facts back to body and popups.
   The layout-fill fixture writes `c.frame(…).header(…).nav(…)`. Snapshots and goldens
   regenerated.
7. **Docs**: ADR 0002 ("the page is a card"), ADR 0008, `docs/terminology.md` (*frame* is the
   card), `docs/writing-dashboards.md` (a bar on every dashboard: wrap them in `site.pkl`,
   `(dash) { card = c.frame(dash.card).nav(bar) }`), `docs/writing-components.md`,
   `modules/fh-datastar-view/CLAUDE.md`, `theme.pkl`'s classes note.
8. RenderBench `page`/`pageServe` before and after.

## Not in this plan

- **The site's frame** (#732): the frame moves up to `site.pkl`, `<main>` chosen by a slug
  variable mirrored on the path; `entry.pkl` stops wrapping, and a dashboard's own frame is
  refused.
