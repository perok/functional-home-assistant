# Plan: cards added and moved in `/edit` without writing Pkl

From a card in the preview, an author adds one after or inside it, moves it or removes it, and picks
what it is and what it shows from lists. The Pkl text stays the only source: each step is an edit of
the text in the editor, so undo, the unsaved mark and the errors under a line work as for typing.

**State:** nothing is built. Stage 1 is useful on its own.

## What it offers

- One card at a time. The panel for a clicked card names the containers around it, outermost first,
  and any of them can be picked: that is how stacking works.
- **Add after, Add inside, Move, Remove**, only where the text is a card written as an element of a
  list. In a loop or a function one edit changes every copy, so there it says so and offers *go to
  line*. Of the 127 places that make a card in the maintainer's site, 105 are plain elements, 14 are
  a single property (`card = …`) and 7 are in a loop or a function.
- Existing cards' options (`.icon(…)`, `.columns(…)`) are left to the text.

## The draft

A step is shown at once. Typed text is shown when the author leaves the text: a click elsewhere on the
page or, on a phone, another pane. So half-written text is not built at every pause. No other page
changes until Save.

1. The page posts the unsaved files with the name of the page it previews.
2. The server lays them over a copy of the workspace. `DumpRefresh.stageWorkspace` makes such a copy
   to try a new dump; the two share it.
3. It builds that page alone, as `POST /system/push/:slug` does with a page that was built elsewhere
   (`DashboardBuild.decode`, `PlacedIslands.alone`), in the theme of the site being served.
4. The preview shows it. A step that does not build keeps the last one that did, with the error under
   its line.

What it must hold:

- **Nobody else sees it.** A draft is not a pushed page: those are listed, linked and open to whoever
  the site admits. It is a third `Origin`, for an admin only, and in no list of paths.
- **It ends with the editor page**, by the stream that page has open (`/edit/build`). A pushed page
  is never dropped, and each costs a renderer and a step per frame.
- **Only the newest is built.** Pkl evaluates one thing at a time in this process, so a draft waits
  for a save and a save for a draft. One that has been overtaken is not started, and none is written
  to the evaluation cache.
- **Its buttons act on the home**, as the preview's do today, so a card can be tried before Save.
  While the author is picking a card, a tap only picks it: on a phone the same tap would otherwise
  switch the light too.

### What a build costs

Measured on a copy of the maintainer's site, on a development machine, evaluation only. **Not
measured on a Pi**, which stage 1 does first: if a page takes seconds there, a step is no longer
"shown at once" and the design needs another look.

| Built | First | Warm |
|---|---|---|
| The whole site | 2.2 s | 0.76 s |
| A page in a file of its own | 1.3 s | 0.2 s |
| One card | 1.1 s | 0.13 s |
| One page, asked of `site.pkl` | 2.1–2.3 s | 0.6–0.7 s |

So the page's own file is evaluated, not the card, which would lose the file's imports and names. A
page written inside `site.pkl` has no file and gains almost nothing: finding it takes `module.every`,
which walks every page. `CardPlaces` says which of the two a page is.

## What can be added

`pkl:reflect` lists it, not `pkl:syntax`: syntax has the text, reflect the types, so it knows what
returns a card and what each argument takes. It gives the doc comment too.

- **The library:** 25 functions of `c` return a card.
- **The author's own files:** a function is found when it says what it returns.
  `sections(floor): List<c.LayoutNode>` in `floor-lights.pkl` is; `bar = c.row(…)` in `nav.pkl` has no
  type, so reflect answers `UnknownType` and it is not offered.

Each argument's type picks its input:

| Type | Input |
|---|---|
| `Entity`, `SensorEntity`, … | a searchable list from the dump, of that class only |
| `Listing<LayoutNode>` | none: the container is made empty and filled with *Add inside* |
| `String`, `String\|Reading` | a text field |
| `Number` | a number field |
| `Icon` | a text field with the icon drawn beside it |
| a union of texts | a dropdown |
| `TapAction` | *toggle an entity* or *open a page* |

A builder with an argument outside the table (`iff`, `select`, `chooser`) is not offered. The first
line of its doc comment stands under each card's name, the whole of it once picked.

The text written uses the names the file has: its own alias for `components.pkl` and the dump, with
the import added where it is missing.

## Editing the text

Tree-sitter is in the page for the colours and finds the element at a card's line (`CardPlaces`).
Tried on a copy of the maintainer's site: a card added after each of 104 cards parses, builds and
shows all 104. Removing by cutting the element alone broke 20 of 104, so the space or `;` around it
goes too. A comment just above an element goes with it (23 have one); that is untried.

An element is found by its line's text after an unsaved edit, as *go to line* does; once a draft is
shown, the draft's own places are used.

## Stages

Each is a pull request on the one before, and works without the next.

1. **The draft.** The Pi measurement, then the server side above, and the preview shows unsaved text
   once the author leaves it. A tap that picks a card no longer presses it.
2. **Move and Remove**, with the containers to pick from. Text edits only.
3. **Add**, from the library's cards, with the inputs above.
4. **Add, from the author's own files.**

On completion: `docs/writing-dashboards.md` says what the editor offers, ADR 0010 how a draft is
built and who sees it, `docs/terminology.md` defines *draft*, and this file goes.
