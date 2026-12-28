# Plan: the Pkl authoring setup, for the three who use it

A review of the library on 2026-12-27 (about 110 small sites built over a made-up house, a few
looked at in a browser) found the structure sound and the gaps below, for a dashboard author, for
someone writing their own cards, and for us. Showing and switching things is easy; setting a
number, showing a live text or building a card out of parts is not.

**State:** steps 1 to 9 are built. Left are the last two of the order below, each its own pull request.

**Order**, changed so that what step 2 adds is made of finished pieces and has its final names:

1. steps 1, 3, 6 and 8: built
2. step 4's one vocabulary, the same option under the same name on every card: built
3. step 2, then the climate card out of #804: built
4. step 4's checked names, then step 5: built
5. the gauge (step 9) and the rest of step 7: built
6. what a service takes, typed (step 4): built
7. one press that does two things (step 5)
8. the places, the same on every card (step 6)

Each is its own pull request, stacked in this order, and is built only once its open points are
settled.

## What each role can count on

Decided. The first two columns open their guides and the third is in ADR 0015, each promise added in
the pull request that makes it true. Each is backed by a few small tasks kept as tests
(`FixtureEntries`).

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

Built.

## 3. Live text and icons

Built.

## 4. Silent mistakes, and one way to write things

Built. The names are in ADR 0013, and `docs/pkl-editor-support.md` has what the editor flags while
typing. An attribute that Home Assistant neither documents nor reports now is a warning in the log (ADR 0013,
"Names only the server can check"). A service's fields are typed from what Home Assistant says of them (ADR
0013, "Services are names too"): 215 KB of the maintainer's 1.6 MB dump, for 643 services with 1,258
fields.

## 5. Taps

Built (ADR 0002, 0016):

- **A link out** is `c.view.link("https://…")`. `navigate` still refuses what is no page, so a
  misspelled one is told.
- **A service without a target**, as a restart, is `c.tap.run(service)`; one that must be told what
  to act on is refused there, as one that takes no target is by `c.tap.call`.
- **A confirmation** is `c.view.confirm("Open the door?", tap)`, which the lock's latch uses too. Not
  a method on the tap: a tap lives in `core/`, which knows no popup.

**Agreed, next: one press that does two things**, `.then(…)` on a tap:

```pkl
c.button("Lights off", c.tap.lights.off(floor).then(c.view.closePopup()))
c.button("Film", c.tap.activate(scene).then(view.choose("film")))
```

A tap is what one button declares, and today that is one call to Home Assistant (`Service`) or one
choice of a variable (`SetVar`); closing a popup is the choice of none for `popups`. `.then` is a third
kind, a list of the other two in order:

```json
{"kind": "Sequence", "steps": [
  {"kind": "Service", "service": …, "target": {"floor_id": […]}, "data": {}},
  {"kind": "SetVar", "variable": "popups", "value": null}
]}
```

- **One declaration, one id, one post.** The server runs the steps in order and stops at the first
  that is refused, so lights that would not go off leave the popup open with the error on the button.
- **It replaces the `fh-closes` class.** The Yes of a `c.view.confirm` closes its popup by that class
  today: a click handler on the popup posts a second request, whether or not Home Assistant took the
  first. With `.then` the Yes is `tap.then(c.view.closePopup())` and both go, the class and its half
  of the handler.
- **`c.view.confirm` becomes `c.view.confirmPopup`**, beside `closePopup`: it makes a popup.
- **Only a refusal stops it.** A call still running after 10 s (a script answers when it ends), or one
  whose connection drops (`homeassistant.restart`), lets the next step run.
- **The button is busy until the last step is done,** and a choice shows as chosen once it is made,
  not as the press starts.
- **Only what the server runs can be a step.** A `navigate` or a `link` is no call. Closing a popup is
  one; opening one is not yet, since it has to bring the popup with it.

What happens only in Home Assistant is a Home Assistant script, as now.

## 6. Your own card, between composing and writing a template

Built, but for an image, which waits for a card that needs one.

**Agreed, last: the places are the same on every card.** What a shipped card can hold more of is a
place, and never a subclass: a title, an entity card and a slider have `start`, `end` and `bottom`
unevenly today, and `c.toggle` none.

- **The switch alone**, for a place or a card of parts, as `c.thinSlider` is a slider's track.
- **`c.toggle(e)` is an entity card with that switch in its `end`**, so it has all an entity card has and
  no template of its own. Only the switch is pressed, as now: the row takes a tap when told to.
- **A slider has a `bottom`.**

## 7. Our side

Built: `components/select.pkl` is one class whose style picks its card, the containers are
`core/layout.pkl`, and the library keeps no list of its cards (ADR 0015).

**Later:** `c.examples` and `c.recipes` as a package of their own, #947.

## 8. Nothing outside a theme knows the theme

Built. The five rules are in `theme.pkl`, the reasons in ADR 0020, and BeerCSS 5.0.4 without its script
in ADR 0026.

## 9. A gauge, and a thermostat made of it

Built, as `c.gauge(of, from, to)` and `c.climate.thermostat(h)` (ADR 0032, which says why the ring is
our own SVG). There is one place, the middle: a stepper in it lays its two buttons in the ring's
opening, and what stands below is the next card in a column.

**Later:** dragging the ring; filling it from the other end while cooling, as Home Assistant does.
