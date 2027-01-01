# ADR 0020 — Components carry their own CSS; the theme is the paint

- **Status:** Accepted
- **Date:** 2026-08-17
- **Scope:** `lib/core/css.pkl`, the cards' `cardDef.css`, the theme contract, the class rewrite
- **Refines:** ADR 0008 (the `fh-` layout contract) and ADR 0019 (whose busy look this moves into
  the theme). ADR 0015 owns the library's tiers.

## Context

Every rule lived in one theme stylesheet holding three unrelated things: the layout contract (the
same for every theme, which a theme that forgot to include it simply lacked), each card's structure
(edited 400 lines away from the card's markup, with nothing keeping the two in step), and the actual
paint. A second theme could not exist without re-implementing every card.

## The decision

**Three layers, one owner each, concatenated in cascade order:**

| Layer | Owner | Holds |
|---|---|---|
| 1. base | `core/css.pkl`, set on every dashboard by `entry.pkl` | the layout contract, the `--fh-*` variables, the classes the runtime emits or binds |
| 2. components | each card's own `css` | the structure of the markup that card emits |
| 3. theme | the theme's styles | the palette, the `--fh-*` re-pointing, the framework's class names, any retune of 1–2 |

Later beats earlier, so a theme overrides a card and a card the base, and neither lower layer needs
to know. **The base is a dashboard property, not a theme's**, so a theme cannot omit the layout
contract, only override it.

**The colour seam is `--fh-*`.** A card's CSS may not name a framework's colour role: the base
defines one semantic variable per job (`--fh-accent`, `--fh-surface-alt`, …), defaulted to the HA
token that means the same, and a theme re-points them. Cards cannot read HA's tokens directly:
some colours they need have no HA equivalent.

**A card's surface is the base's too** (`.fh-card`), so a card has one under every theme and one rule
can take it away inside another card (ADR 0015).

**Nothing outside a theme knows which theme is used**, and every card is usable under `new Theme {}`
(`BareThemeSmokeSuite`). The five rules this takes are in `theme.pkl`, where a theme's author reads
them. Where a framework's rule breaks a card (BeerCSS pinning a button's height), the fix is a rule in that framework's theme, in its terms, not a card rule
built to outrank it: a card rule aimed at one framework is dead weight under every other, and it
hides the dependency from whoever writes the next theme. No theme's framework is named outside the
themes and `site.pkl`, which picks the default (`PklLibraryTestSuite`).

**What a card would otherwise get from a framework is the base's, in `:where()`**: a button without the
browser's border, a tab bar, a popup's frame. It weighs nothing, so any theme's own rule wins.

### A theme gets its own class names into a card's markup by declaration

The spinner forced it: its look is a framework's own classes (an SVG mask), and CSS cannot lend one
class another's rules. So **cards write only `fh-` classes, and a theme gives each `fh-` class it has
an opinion on a CONTENT**: the classes the markup carries in its place. A content that keeps the
class adds to it (`fh-tabs` → `fh-tabs tabs`); one that leaves it out replaces it.

**The server applies the rules**, once per compiled template, and on every class it emits itself (a
span, a live class) and every class a slot's value carries — the cell classes are not in templates,
so a Pkl-side rewrite would cover half the markup. Leaving a class out drops the base CSS's rules
with it, so the classes the shell and layout select on must stay in their own content, which
`theme.pkl` enforces. A theme with no rules gets plain `fh-` classes and the base's fallbacks — which
is what makes "the core kit renders under any theme" true.

**A look every card of a kind shares is a property of the theme**, `sliderFill` for one, which adds a
class through these same rules. It reaches the sliders the library builds itself (a popup's, a
recipe's) and costs no template a slot; a workspace default (ADR 0015) reaches neither a popup's nor
one built without the workspace's `c`, and is for what a card does, not how it is painted.

## Consequences

- **Each layer is written readable and served minified**, with cross-rule restructuring off, since
  merging rules would reorder the cascade the layers depend on.
- **The markup is semantic; its classes are all ours.** A tag is chosen for what it means, which is
  also what BeerCSS styles (ADR 0026), and every class a template writes or a card's CSS selects is
  an `fh-` one, checked per card; the theme puts the framework's classes beside them.
- **A card's structural rule must outrank whatever a theme puts on the same element**, through
  `fh-` selectors alone (`.fh-slider-body>.fh-slider`, not `.fh-slider`), or it goes inert with
  nothing failing. Outranking a framework's rule to undo its paint is the theme's job (above).
- **A card's CSS cannot tell a theme's state by the theme's class**: a spinning glyph also carries
  `aria-busy`, which no class rule reaches.
- **The site has one stylesheet and one script, files the browser keeps** (`SiteFiles`): the three
  layers with every served island's cards in them, linked by every page and named by their content, so
  a page asks for each once and a navigation sends none of either. An edit makes new ones, which an open
  page swaps in (ADR 0011); the versions before are served for a while, for a page written just before.
  Two costs follow. A page gets the rules of cards it does not show, some tens of kB, once. And **a name
  means one thing on the whole site**: two islands whose cards of one name bring different CSS or scripts
  fail the build, and two cards that style one class get each other's rules. A dashboard pushed alone may
  bring a newer version of a card, and then the newer is the site's. What one island sets for itself is
  a class on its root, never a rule (`textOverflow`). A file per card was considered: a card's rules
  stand between the base's and the theme's, so it would take a theme file after them, for cards that are
  a few kB each.
- **They are served without a login**, as every asset is, under a name that cannot be guessed.
- **A card's JavaScript rides with it** (`cardDef.script`), and a theme cannot switch it off: a
  card without its script is broken, not restyled. It is a setup returning its undo, keyed on the
  page by its card, so it belongs to one card (two carrying the same script fail the build). The
  page runs each once per version, undoing the old one first and one whose card left (`fhScripts`
  in `shell.ts`), of every island's cards at once, so a navigation neither starts nor stops one.
- **A card names the script files it needs** (`cardDef.jsModules`) by their address,
  `classpath:/web/apex.js`, of those the server ships; another is a build error. The address is without the
  hash in the file's name, and one slash, since after two a URL has a host. And the page loads each once: from its head where a card it opens showing needs it,
  so that card is whole in the first paint, else once the page has loaded. The split matters: most
  cards open a more-info popup, which has a chart, and its library would otherwise delay every page.
  "Needs" is the site's: what another island's cards name is loaded too, so it is there to go to.
- **What a page cannot draw with markup is a custom element** the card's template places, which is how a
  library comes in (`<fh-chart>` with ApexCharts, `<fh-editor>`):
  - *What it shows comes in by attributes*, each a slot, so a live value reaches it as it does any markup.
  - *What is done in it goes out as events*, which the template makes a press of (`data-on:…`). So it has the
    access rule, the busy state and the refusal of every press. A request of the script's own has none.
  - *What it draws is in a shadow root*, where neither a morph nor a theme's rule reaches.
  - *A library of some size is loaded by the element* where the card may not be shown, and not by every page.
- **Every theme property has a working default**, so `new Theme {}` is complete and the core kit is
  checked under it.
- A CSS or a card script change moves the patch hash (ADR 0011): a card script is
  undone and run again rather than reloaded. A theme's own scripts move the reload hash, since
  they have no undo.
