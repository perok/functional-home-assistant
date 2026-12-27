# Plan: the Pkl authoring setup, for the three who use it

A review of the library on 2026-12-27 (about 110 small sites built over a made-up house, a few
looked at in a browser) found the structure sound and the gaps below, for a dashboard author, for
someone writing their own cards, and for us. Showing and switching things is easy; setting a
number, showing a live text or building a card out of parts is not.

**State:** the unused demo modules are deleted. Step 1 is ready to build. Steps 2 to 7 say what is
still to decide; a step is built only once its open points are settled.

Each step is its own pull request, stacked in this order.

## 1. Bugs, wrong comments, the guides

- **`.fullWidth()` and `.columns(n)` do nothing on a title or a label in a grid.** `.fh-text`'s
  `flex` (`core/text.pkl`) beats `.fh-cols-*`'s `flex-basis` (`core/css.pkl`), since both classes
  sit on one element. The starter site's headings land beside its cards. Test: in a browser, every
  card takes the width it is given in a grid.
- **A complete custom `hass.Axis` is refused**, since `components/slider.pkl` checks the entity's
  domain against its own table even when an axis is given.
- **The guide's colour example changes light mode only.** It must set `tokens` and `tokensDark`.
- **`theme-beer.pkl`'s header advises amending `md3Light`**, which has no effect.
- **Wrong comments:** `components/lock.pkl` (a lock's card opens more-info), `core/node.pkl` (a
  line about layout nodes on `SubjectButton`), `query.pkl` (nested sets work), `hass.pkl` (`jammed`
  has its icon), `lib/PklProject` (`./lib`), ADR 0006 (`ref`, `replaceAll`, where the theme sits).
- **`writing-dashboards.md`** never shows the imports for `q` and `hass`. It gains them, and says
  that your own cards are `import "mine.pkl" as my`: adding them to `c` would need `extends`, which
  ends editor completion through it (ADR 0015).
- **Card packages** are no longer suggested in the workspace's `PklProject`: a package must be
  built against exactly the library the instance runs, and two library versions in one site are
  ordered by their hashes. The guide says to copy the file. Real library versions reopen this.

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

**To decide:** nothing known.

## 3. Live text and icons

`c.title`, `c.label` and an entity card's icon take only fixed values. Each takes a reading too,
as an entity card's label does. Step 6 builds on this.

**To decide:** nothing known.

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

**To decide:** a boot. The rule that a new dump replaces the last one only if no page that builds
today breaks (`DumpRefresh`) holds while the server runs, but a boot skips it: `prepareDumps` pins
whatever Home Assistant has at that moment, and the stored site JSON (`SiteEvalCache`) is keyed on
that dump, so a dump that came up short also misses the stored JSON. Proposed, with what exists:

1. A boot serves the last pinned dump, whose site JSON is stored, so nothing is evaluated.
2. Once Home Assistant reports `RUNNING`, the new dump goes through `DumpRefresh` as any other.
3. Only a first boot, with no dump to serve, waits for Home Assistant.

A refresh waits for `RUNNING` always, not only at boot, so a Home Assistant restart is covered too.
To check when building: an add-on upgrade brings a new library, which the last dump is packaged
against again.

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
- **A card inside a card drops its own surface**, so every shipped card is a part too and none needs
  a second version. Today only buttons (`base/button.pkl`) and a slider's member rows do this, each
  with rules of its own; one rule in `core/css.pkl` replaces them. Tried in a browser, light and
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

**To decide:** the names of the places (#644).

## 7. Our side

- `components/select.pkl`: six classes for three styles over two targets, with fields copied by
  hand between them.
- `core/choice.pkl` imports `layout.pkl`, a layer above it.
- `c.examples` moves out of the public library.
- A new card is registered in six places; see which can be derived.

**To decide:** each when it is reached. Only the `c.examples` move changes what an author can write.
