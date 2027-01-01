# Plan: cards added and moved in `/edit` without writing Pkl

From a card in the preview, an author adds one after or inside it, moves it or removes it, and picks
what it is and what it shows from lists. The Pkl text stays the only source: each step is an edit of
the text in the editor, so undo, the unsaved mark and the errors under a line work as for typing.

**State:** stage 1 is built, and of stage 2 moving a card in its list and removing it. Each stage is useful on its own.

## What it offers

- One card at a time. From the one picked, *Around it* picks the container it is in: that is how
  stacking works.
- **Add after, Add inside, Move, Remove**, only where the text is a card written as an element of a
  list. In a loop or a function one edit changes every copy, so there it says so and offers *go to
  line*. Of the 127 places that make a card in the maintainer's site, 105 are plain elements, 14 are
  a single property (`card = …`) and 7 are in a loop or a function.
- Existing cards' options (`.icon(…)`, `.columns(…)`) are left to the text.

## The draft

Built, and described where it stays: ADR 0037 (*A draft*), `docs/terminology.md`, and
`docs/writing-dashboards.md` for authors. In short, each open editor page has a small site of its own,
of the page it previews: the served islands, but for those made from a file that differs from what
the served site was built from. A step of the later stages is an edit of the text followed by the same
post as leaving the text.

### What a step costs

The maintainer's site, evaluation only, on a development machine:

| Built | First | After |
|---|---|---|
| A page in a file of its own, its evaluator kept | 0.4–0.9 s | 0.05–0.13 s |
| The whole site | 2.2 s | 0.8–1.4 s |

A Pi 4 is 6 to 14 times slower, going by its own log: a whole site takes 7.6 to 20 s there. So a page
in a file of its own should take well under 2 s a step, and one written inside `site.pkl` 8 s or more.
**The first is a sum, not a measurement**: the log has a line for each draft (`unsaved text: …
evaluated in … ms`), so a release with this in it tells.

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

The text is the server's to write, as a move is (ADR 0037, *Who knows what*). It uses the names the file
has: its own alias for `components.pkl` and the dump, with the import added where it is missing.

## Editing the text

The server makes each edit, by Pkl's own parser, from the text as sent and the item the card is in it
(`CardEdits`). `pkl:syntax` is the same parser from inside Pkl, and writes text only through the
formatter, which would rewrite 362 of the 710 lines of the maintainer's site.

Tried on a copy of the maintainer's site: a card added after each of 104 cards parses, builds and
shows all 104. Removing by cutting the element alone broke 20 of 104, so the space or `;` around it
goes too. A comment just above an element goes with it. Each of the 120 moves up or down those files
allow was tried too: all build, and the move back gives the text there was.

A card is found by the draft's own places, once it has what is typed.

## Stages

Each is a pull request on the one before, and works without the next.

1. **The draft** (built). The preview shows unsaved text once the author leaves it, and a tap can pick
   a card instead of pressing it.
2. **Move and Remove.** Text edits only. Moving up and down in its list is built (ADR 0037, *Moving and
   removing a card is an edit of the text*), and so is removing; moving to another container is not.
3. **Add**, from the library's cards, with the inputs above.
4. **Add, from the author's own files.**

On completion: `docs/writing-dashboards.md` says what the editor offers, and this file goes.
