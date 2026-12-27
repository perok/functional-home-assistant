# Plan: the Pkl authoring setup, for the three who use it

A review of the library on 2026-12-27 (about 110 small sites built over a made-up house, a few
looked at in a browser) found the structure sound and the gaps below, for a dashboard author, for
someone writing their own cards, and for us. Showing and switching things is easy; setting a
number, showing a live text or building a card out of parts is not.

**State:** the unused demo modules are deleted. Built: step 1, the boot that serves the last dump
(ADR 0010), step 3, and step 6, whose decisions are in ADR 0015 and in the two guides.

**Order**, changed so that what step 2 adds is made of finished pieces and has its final names:

1. steps 1, 3 and 6: built
2. step 8: nothing outside a theme knows the theme
3. step 4's one vocabulary: the same option under the same name on every card
4. step 2, then #804
5. the rest: step 4's checked names, step 5, step 7

Each is its own pull request, stacked in this order, and is built only once its open points are
settled.

## What each role can count on

Decided. The first two columns open their guides and the third is in ADR 0015, each promise added in
the pull request that makes it true. Each is backed by a few small tasks kept as tests
(`PklBuildSuite`); "a speaker card with volume and source, without CEL" comes with step 2.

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

Built, but for the parts that wait: minus and plus (step 2), and the bare switch and an image (when a
card needs one).

## 7. Our side

- `components/select.pkl`: six classes for three styles over two targets, with fields copied by
  hand between them.
- `core/choice.pkl` imports `layout.pkl`, a layer above it.
- `c.examples` moves out of the public library.
- A new card is registered in six places; see which can be derived.

**To decide:** each when it is reached. Only the `c.examples` move changes what an author can write.

## 8. Nothing outside a theme knows the theme

Decided: **nothing we ship outside a theme knows which theme is used.** What a card needs from one
is a general rule in `theme.pkl`, written without naming a framework:

1. **Works bare.** Every card is usable with `new Theme {}`.
2. **Cards to theme.** A theme relies on the documented `fh-` classes and `--fh-*` variables only,
   never on a card's tags or nesting.
3. **Theme to cards.** A theme may restyle bare tags, and undoes in its own `styles` what that
   breaks in a card.
4. **Tags are chosen for meaning.** A `nav` or a `header` where it is one, whatever a framework does
   to it; `theme-beer.pkl` carries the undo rules.
5. **Scripts.** A theme's script may decorate, and never writes a value, a state or a class the
   server sends.

What breaks them today: the slider's track is BeerCSS's markup, down to a `<span>` that must have no
class; its fill is unrounded because `beer.min.js` recomputes it; `block-size:auto` and
`position:static` in cards answer BeerCSS's own rules; tabs, tiles and the slider's label line avoid
`nav` and `header` because BeerCSS lays those out; some 15 comments name it.

**The slider's track is no exception to rule 2.** A browser has no common way to colour the filled
part of a range input, so a slider needs an element for it. That element gets an `fh-` class and our
own CSS, and a theme restyles it as it does anything else.

Two tests hold it: no framework is named outside the theme files and `site.pkl`, and the test
dashboards work in a browser under `new Theme {}`.

**BeerCSS is at 4.0.23, the newest is 5.0.4** (2026-12-24). Tried on 2026-12-27 with the browser suites:

- Every behaviour test passes. All 15 pictures move by 0.5 to 2 %: letter spacing went from 0.0313 to
  0.0125 rem, so text is slightly narrower.
- It stopped padding every parent of a class containing `margin`, and stopped resetting `padding` on
  every element.
- Without `beer.min.js` the same tests pass and the 16 pictures are byte for byte the same: the slider
  paints its own drag, and the palettes set every colour that depends on the script's `dark` class.
  That is 18.7 KB (5.9 KB gzipped) less to load, and rule 5 holds without an effort. Not covered by a
  test: a real touch screen, where the script also takes the focus off a slider after a drag.
- It can now be loaded piece by piece. The whole stylesheet is 88 KB, 17 KB gzipped.

**To decide:** whether the upgrade, without the script, goes in first, so the undo rules are written
once and against 5.0.4.
