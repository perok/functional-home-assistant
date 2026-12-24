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

**Layers 1 and 2 assume no framework.** Where a framework's rule breaks a card (BeerCSS greying a
disabled slider's fill), the fix is a rule in that framework's theme, in its terms, not a card rule
built to outrank it: a card rule aimed at one framework is dead weight under every other, and it
hides the dependency from whoever writes the next theme. A base or card rule may still defend
generically (a `block-size:auto` against any theme's button height) and name a framework as the
example. What a card needs a theme to provide, such as drawing the slider's track, is listed for
theme authors in `theme.pkl` ("What the base leaves to you").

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

## Consequences

- **Each layer is written readable and served minified**, with cross-rule restructuring off, since
  merging rules would reorder the cascade the layers depend on.
- **The markup is framework-shaped; its classes are all ours.** Templates keep the semantic
  structure BeerCSS styles (ADR 0026), but every class a template writes or a card's CSS selects is
  an `fh-` one, checked per card; the theme puts the framework's classes beside them.
- **A card's structural rule must outrank whatever a theme puts on the same element**, through
  `fh-` selectors alone (`.fh-slider-body>.fh-slider`, not `.fh-slider`), or it goes inert with
  nothing failing. Outranking a framework's rule to undo its paint is the theme's job (above).
- **A card's CSS cannot tell a theme's state by the theme's class**: a spinning glyph also carries
  `aria-busy`, which no class rule reaches.
- **A page carries the CSS of the cards its dashboard uses, and no others.**
- **A card's JavaScript rides with it** (`cardDef.script`), and a theme cannot switch it off: a
  card without its script is broken, not restyled. It is a setup returning its undo, keyed on the
  page by its card, so it belongs to one card (two carrying the same script fail the build). The
  page runs each once per version, undoing the old one first and one whose card left (`fhScripts`
  in `shell.ts`).
- **A card names the script files it needs** (`cardDef.modules`, of those the server ships:
  `ClientModule`), and the page loads each once: from its head where a card it opens showing needs it,
  so that card is whole in the first paint, else once the page has loaded. The split matters: most
  cards open a more-info popup, which has a chart, and its library would otherwise delay every page.
- **Every theme property has a working default**, so `new Theme {}` is complete and the core kit is
  checked under it.
- A CSS or a card script change moves the patch hash (ADR 0011): a card script is
  undone and run again rather than reloaded. A theme's own scripts move the reload hash, since
  they have no undo.
