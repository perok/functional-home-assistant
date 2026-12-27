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

**To decide:** whether #804 is finished on top of this step or closed in favour of it. Its open
questions (tint, gauge) stay its own.

## 3. Live text and icons

`c.title`, `c.label` and an entity card's icon take only fixed values. Each takes a reading too,
as an entity card's label does.

**To decide:** nothing known.

## 4. Silent mistakes, and one way to write things

The rule proposed: **refuse what the library knows is wrong; warn about what only the running Home
Assistant knows.**

| Mistake | What happens |
|---|---|
| A set with no `.render(…)` | refused |
| `c.tap.toggle(sensor)` | refused; `c.tap.call("homeassistant/toggle", e)` stays for the rest |
| A token name the theme does not have | refused |
| A service Home Assistant does not have | warning |
| An attribute the entity does not report | warning |

A service or an attribute is a warning because it can be missing for a while: an integration still
starting, a light that is off. The check runs on the server after the build and stays out of the
dump, whose content decides when every dashboard is evaluated again.

Beside it: `.and`, `.or` and `.not` on every condition, `gte` and `lte`, the same option under the
same name on every card, a hint for a forgotten `.build()`, and errors without the library's own
frames.

**To decide:** the rule, and where a warning is shown: the log, `/edit`, or both.

## 5. Taps

Nothing is broken; three things cannot be written, or only by hand.

- **A link out:** `c.view.navigate("https://…")` is refused as an unknown page. It gets a verb of
  its own, so a misspelled page is still refused.
- **A service without a target**, as a restart: `c.tap.call` demands one.
- **A confirmation** is a popup written by hand, as the lock's latch does it
  (`components/lock.pkl`). `.confirm("Open the door?")` on a tap would build that popup.

**To decide:** whether two actions on one tap are wanted, or are a Home Assistant script's job.

## 6. Your own card, between composing and writing a template

| | What the author writes | Today |
|---|---|---|
| a | a function that returns existing cards | works |
| b | a card built from parts: a surface holding text, icons, bars, buttons | no surface, no live text or icon |
| c | parts added at a named place in a shipped card | a tile's `features`, a title's ends, a slider's `buttons` |
| d | a shipped card with another look: its class extended, with its own `card` name and css | `EntityCard`, `Button` and the base cards only |
| e | a template of one's own | works |

Direction proposed: make **b** and **c** good, and leave **d** to the cards that allow it now. A
part or a place is a promise we can keep while the template inside changes. An extended class
depends on that template, so each class opened is one we cannot freely change.

```pkl
c.card(List(
  c.title("Heating"),
  c.label(c.exprOf(heater, "string(value.attr.temperature) + ' °C'")),
  c.select(heater.hvacModes!!)))
```

**c** is #644, whose question is what a card's own parts do when an author adds more. Also in this
step: a theme guide, and an error for two versions of one card that says to give one its own name.

**To decide:** the direction itself, then the names of the places.

## 7. Our side

- `components/select.pkl`: six classes for three styles over two targets, with fields copied by
  hand between them.
- `core/choice.pkl` imports `layout.pkl`, a layer above it.
- `c.examples` moves out of the public library.
- A new card is registered in six places; see which can be derived.

**To decide:** each when it is reached. Only the `c.examples` move changes what an author can write.
