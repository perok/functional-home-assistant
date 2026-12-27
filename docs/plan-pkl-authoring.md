# Plan: the Pkl authoring setup, for the three who use it

A review of the library on 2026-12-27 (about 110 small sites built over a made-up house, a few
looked at in a browser) found the structure sound and the gaps below, for a dashboard author, for
someone writing their own cards, and for us. Showing and switching things is easy; setting a
number, showing a live text or building a card out of parts is not.

**State:** the unused demo modules are deleted. Built: step 1, the boot that serves the last dump
(ADR 0010), and step 3.

**Order**, changed so that what step 2 adds is made of finished pieces and has its final names:

1. steps 1 and 3
2. step 6's parts: `c.card`, `c.icon`, the rule for a card in a card, and the places
3. step 4's one vocabulary: the same option under the same name on every card
4. step 2, then #804
5. the rest: step 4's checked names, step 5, step 7

Each is its own pull request, stacked in this order, and is built only once its open points are
settled.

## What each role can count on

Decided. The first two columns open their guides, the third goes into ADR 0015, each promise in the
pull request that makes it true. Each is backed by a few small tasks kept as tests ("a speaker card
with volume and source, without CEL").

| | Dashboard author | Card author | Us |
|---|---|---|---|
| **Has to know** | card names, their own entities, `{ }` | plus HTML and CSS, and slots for values | plus how a value reaches the page |
| **Never has to know** | HTML, CSS, CEL for common things, ids | Scala, how updates are sent, another card's HTML | a home's setup |
| **Can add** | pages, popups, functions that return cards | new cards, with their own HTML, CSS and script | new kinds of what travels to the server |
| **Can combine** | any card in any row, column, tab, popup, set or place | theirs goes wherever ours do, and holds ours | a base card knows no Home Assistant; the entity's only fills it in |
| **Can change** | text, icon, tap, places and size, on every card where they make sense | everything in their own card | the HTML inside a card, breaking no dashboard |
| **When it is not enough** | `c.card` with parts, then a card of their own | a request to us | a new kind on the wire |
| **When it is wrong** | the editor shows it, or the build names their line | the build names the card and the slot | a test fails |

**The line between a card author and us is the wire.** A card is made of what the server already
knows: value and nodes slots, readings and their steps, conditions, variables, sets, taps and
providers. A new kind of any of those needs Scala, so it is ours; a new card never does.

## 1. Bugs, wrong comments, the guides

Built.

## 2. Setting a value: numbers and selects

`c.entitySlider` knows light, cover and fan. The dump already carries `min`, `max` and `step`.

- `hass.Axis` takes decimals and a step; `number`, `input_number`, a climate's target and a media
  player's volume each get an axis, so the card itself does not grow a branch.
- `input_select` as #574 has it (that branch predates the module rename and conflicts), and a media
  player's sources.
- A minus and plus control for any axis. #804's climate card has one written out for climate.

Overlaps #329: that issue has one row per Home Assistant domain. Helpers (`input_select`,
`input_number`) are outside its table but have the same gap. After this step, giving a domain a
control means describing its values.

#804 is finished on top of this step: its card stays, its own minus and plus go. Its open questions
(tint, gauge, the smallest step) stay its own.

**To decide:** a thin slider. Proposed: a part, the track alone, shown under an entity card's text;
`c.entitySlider` stays the thick one. The drag moves out of the slider card so both use it. And the
look of the minus and plus.

## 3. Live text and icons

Built.

## 4. Silent mistakes, and one way to write things

**Decided:** Pkl refuses a name that is neither in the library nor in the dump, by its types. The
server, after the build, only warns, since services and attributes come and go: a service named with
`c.tap.service(…)`, or an attribute of a kind that lists none, which Home Assistant does not have now.

Tried against pkl-lsp and a real home's service list (643 services in 98 domains) on 2026-12-27:

| Mistake | How it is refused | Flagged while typing |
|---|---|---|
| A misspelled service | services are names in the dump, `dump.services.light.turn_on` | yes, and completed |
| A service as a bare string | `c.tap.call` takes a `hass.Service`; `c.tap.service("my_thing/do")` makes one | yes |
| A service on the wrong kind of entity | the service carries the domains it acts on | at build |
| `c.tap.toggle(sensor)` | the argument is a union of the kinds that toggle | yes |
| The same for a kind with no class yet (`weather`) | `hass/actions.pkl` has no row for it | at build |
| A set with no `.render(…)` | only what `render` returns has `build` | yes |
| A misspelled theme token | the key is a union of the tokens we read, and completed | yes |
| A misspelled attribute, `.value("brigtness")` | the check a query already makes, for the domains that list theirs | at build |

- **Not a union of service names.** `c.tap.call` is the library's, which cannot see a home's dump,
  so a union could only hold the services we ship a list of. A misspelling would also print the
  whole union: 16 KB for this home, where a missing name in the dump prints "Did you mean".
- **The fields a service takes are not checked:** Home Assistant's own list is not complete.
- **Cost:** 93 KB on a dump of 1.4 MB, no difference seen in evaluation time on the dev machine; to
  be measured on the Pi. A service added or removed makes a new dump, checked as any other is.
- **Tokens:** a whole Home Assistant theme can no longer be pasted in as it is. What we do not read
  had no effect; a variable of one's own goes in `styles`.

Beside it: `.and`, `.or` and `.not` on every condition, `gte` and `lte`, the same option under the
same name on every card, errors without the library's own frames, and `.render(c.entityCard)`, which
builds but which the editor marks as a type error.

## 5. Taps

Nothing is broken; three things cannot be written, or only by hand.

- **A link out:** `c.view.navigate("https://…")` is refused as an unknown page. It gets a verb of
  its own, so a misspelled page is still refused.
- **A service without a target**, as a restart: `c.tap.call` demands one. With step 4 the service
  itself says whether it takes one; about half do not.
- **A confirmation** is a popup written by hand, as the lock's latch does it
  (`components/lock.pkl`). `.confirm("Open the door?")` on a tap would build that popup.

**To decide:** whether two actions on one tap are wanted, or are a Home Assistant script's job.

## 6. Your own card, between composing and writing a template

| | What the author writes | Today |
|---|---|---|
| a | a function that returns existing cards | works |
| b | a card built from parts, on a plain surface | no surface, no live text or icon |
| c | parts added at a named place in a shipped card | a tile's `features`, a title's ends, a slider's `buttons` |
| d | a shipped card with another look: its class extended | `EntityCard`, `Button` and the base cards only |
| e | a template of one's own | works |

**Decided:** b and c are made good, d stays with the cards that allow it now. A part or a place is a
promise we can keep while the template inside changes; an extended class depends on that template.

**A part** is a node that shows or does one thing, takes strings, readings and taps rather than an
entity, and draws no surface of its own.

| Part | State |
|---|---|
| heading `c.title`, text `c.label` | exist; live in step 3 |
| icon in its seat `c.icon` | new, over `core/badge.pkl`'s `seat`, which the tile, switch and slider use |
| bar `c.bar`, button and pill, select | exist |
| minus and plus | step 2, made of the others |
| the bare switch, an image | when a card needs one |

```pkl
(c.card) { children {
  (c.title("Heating")) { end = List(c.tap.toggle(heater)) }
  c.label(c.exprOf(heater, "string(value.attr.temperature) + ' °C'"))
  c.select(heater.hvacModes!!)
  c.entitySlider(lamp)
} }
```

- **`c.card` is `c.column` with a surface**, written the same way.
- **The surface is ours, not BeerCSS's.** Today it comes from the theme's styling of `<article>`, and
  `.fh-card` has no rule of its own, so under another theme a card has none. `core/css.pkl` gets one
  from the `--fh-*` colours, which a theme can paint over.
- **A card inside a card drops its own surface**, so every shipped card is a part too and none needs
  a second version. Today only buttons (`base/button.pkl`) and a slider's member rows do this, each
  with rules of its own. One rule in `core/css.pkl` drops the surface; what a button or a member row
  looks like on a card stays its own. Tried in a browser, light and
  dark, with a slider, a switch, an entity card, a select and buttons.

**Where they live.** No new folder:

```
core/              markup for whoever writes a template: badge.seat, text.run
components/base/   parts and cards that know no Home Assistant: text, bar, button, + icon, + card
components/        the same, filled from an entity: c.bar.percent(e), c.entityCard(e)
components.pkl     all of them flat under `c`
```

A part is a node around the same `core/` markup a shipped card uses, so the two cannot drift. The
shipped cards are not rebuilt out of parts: each part is a node of its own, and a tile is on a page
too often for that. "Part" goes into `docs/terminology.md`, and the guide gets a page of them.

c is #644. Also in this step: a theme guide, and an error for two versions of one card that says to
give one its own name.

**Decided: the places are `start`, `end` and `bottom`** (#644), the same on every card that has them,
as `c.title` has the first two: `end` is beside the text, `bottom` under it at full width. Each takes
any card, and a tap where a button fits, and writing in one adds to what the card put there. There is
no middle: that is the card's own label, value and second line, or a `c.card`. A tile's `features`
becomes `bottom` and a slider's `buttons` becomes `end`, wherever the slider draws it: on its row, or
on the pill over its track.

Each place is a `Listing`, so `end { x }` adds, after what the card has, and `end = new Listing { x }`
replaces, both plain Pkl and both tried on a card that fills its own. Today's are partly `List`s, which
cannot be added to, set by builders that replace (`.features(xs)`, `.buttons(xs)`, a title's
`.end(xs)`); those builders go, so nothing replaces by accident. A card in the library that adds to a
place does it the same way, so a lock keeps its buttons when an author adds a row. A slider's `end`
starts with its own switch between controls: `end { x }` keeps it, and a slider without it replaces.
`c.its` items work in a place of a card with an entity, as in `buttons` now.

## 7. Our side

- `components/select.pkl`: six classes for three styles over two targets, with fields copied by
  hand between them.
- `core/choice.pkl` imports `layout.pkl`, a layer above it.
- `c.examples` moves out of the public library.
- A new card is registered in six places; see which can be derived.

**To decide:** each when it is reached. Only the `c.examples` move changes what an author can write.
