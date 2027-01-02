# ADR 0015 — Library structure: a core kit, the shipped components, and a facade

- **Status:** Accepted
- **Date:** 2026-08-14
- **Scope:** `modules/fh-dashboard-view/src/main/resources/dashboards/lib`
- **Refines:** ADR 0006, which chose Pkl and put the library under `lib/`. That one owns the
  language; this one owns the shape of what is written in it.

## Context

One `components.pkl` holding the card contract, the shipped cards, the plumbing and the query AST
cost twice. **Discovery**: `c.` offered names an author must never touch, and a name you have to
know to skip costs something. **Layering**: the query language imported the card library to reach a
wire shape neither owns.

## The decision

Three tiers, by AUDIENCE rather than by kind:

```
core/        the kit a COMPONENT author extends: node, slot, text, icon, tap, choice,
             layout (Row / Column / Grid), group, page, variable, predicate, simple,
             access, badge, shell, css
providers/   what a component READS beyond state (one namespace per provider: p.history)
components/  what a DASHBOARD author writes against, behind the components.pkl facade;
  base/      the same cards knowing no HA
recipes.pkl  whole opinionated sections
hass.pkl + hass/  the domain schema and HA's vendored facts
internal/    generator ↔ generated dump
```

**`components.pkl` is a facade**: it declares no cards and re-exports the everyday names. A
dashboard's card registry reads its nodes, not the facade (ADR 0006): reflection sees only what a
module DECLARES. **A new card is its class and its lines in the facade.** The library keeps no list
of its cards: a rule for all of them is a fact over every class in `lib/`, read by glob
(`src/test/pkl/library-cards.pkl`), so a new card is held to it unlisted. `entry.pkl` and `site.pkl`
stay at the package root, the only modules an author names without having gone looking.

### Base components, and the HA layer on top

`components/base/` holds cards that know nothing about Home Assistant: they take strings, taps and
READINGS, and never import a `hass` module (a suite enforces it). **An HA component is a THIN
subclass of a base one**: it holds `entity` and assigns the base's inputs from it, declaring no
card, template or slot of its own — exactly the base card an author could have built by hand. A
subclass rather than a function, because a Pkl function has no default arguments and its result
forgets the entity, so every later builder would name it again. A card with no single subject (a
progress bar over a part and a whole) is plain functions over the base card.

**What each role can count on.** A dashboard author's and a card author's lists open their guides.
Ours: a home's setup is never something the library has to know; a base card knows no Home
Assistant and the entity's only fills it in; and the HTML inside a card can change without breaking a
dashboard. **The line between a card author and us is the wire**: a card is made of slots, readings,
conditions, variables, sets, taps and providers, and only a new kind of one of those needs Scala.

A recipe that is a familiar card with more in its places is a subclass of that card, not a card of its own,
so a page showing it beside other tiles carries one tile card.

**An option has one name on every card**, base and entity alike, as a property and as the method of
that name: `label`, `value`, `secondary`, `icon`, `active`, `disabled`, `tapAction`; null leaves the
piece out. **What a method sets has the method's name**, so `c.select(x).style("cycle")` and
`(c.select(x)) { style = "cycle" }` are one option, and who knows one form knows the other. A method with
no property of its name is one that sets none or several (`.columns(6)` is a class of the cell's, a chart's
`.size(w, h)` two numbers), and a yes that a method only says is its name all the same: `.zoomable()`,
`zoomable = true`. Facts in `components.test.pkl` hold every class to both, and list the exceptions. An entity card fills them in from
its entity, so a base card needs no names of its own for the same things.

Shared inputs keep one meaning across tiers: `secondary` is HA's name for the line below a card's
main text, a literal or a reading everywhere; `disabled` is a boolean input on every pressable
card, ORed with the tap's own refusal in shared helpers, so a card that places them honours it with
nothing of its own; `subject` is the base's one concession, an optional entity id an entity-less
reading falls back to.

**The slider is the one split that was not mechanical**: the base takes a track, and the HA layer
builds its position, fill and value from one attribute, which the base cannot (a transform does
not compose). Its drag commits through a call with a key and no value (ADR 0016). What makes a
slider about an entity — its axes, fills and the values it has names for — stays HA.

### Parts, and named places

Between using a card and writing a template, an author composes, two ways:

- **A card of parts.** `c.card` is a column with a surface, and a card inside a card draws none
  (`core/css.pkl`'s `.fh-card .fh-card`), so every shipped card is a part and none has a second
  version. A control (a button, a slider) steps to `--fh-surface-alt` there, in its own CSS. The
  surface is the base's, from `--fh-*`, so it is there under any theme.
- **A place in a shipped card**: `start`, `end` and `bottom`, the same three on every card that has
  them. No middle: that is the card's own text, or a `c.card`. A place is typed `Listing<Placed?>`
  (`base/button.pkl`: a tap, a card, a `c.its` item), a hidden property the card turns into a nodes
  slot. **Its method adds**, `.end(x)` or `.end(new { a; b })`, where an option's sets: a card's own
  things in a place stay, as they do with `end { x }`, and a second call adds more. Replacing them is
  `end = new Listing { x }` alone, since it is rare and says what it does.

**This is the rule for every card there is or will be**, so that what an author learnt on one holds on
the next:

- **What a card can hold more of is a place**, never a flag on it, a second version of it, or a
  template of its own. `c.toggle(l)` is an entity card with a switch in its `end`, so it has a second
  line, a `bottom` and every other option an entity card has.
- **A card that is a row about one thing has `end` and `bottom`**, and takes `c.its` items in both; a
  heading has `start` and `end`.
- **The control a card is built round is also a part, alone**: `c.entitySwitch`, `c.thinSlider`,
  `c.stepper`. A part has no places; the card it stands in does.
- **What stands in a place is pressed by itself.** Filling one never makes the card tappable, nor
  changes what a tap on it does: that is the card's own `tapAction`. A card made for the control in it
  has none until it is given one (`c.toggle`), so a near miss does nothing.
- **`c.card` takes a tap too, on itself**, opt-in: `.tapAction(…)`, the name it has on every card, and
  not on the node base, where a row or a grid would get one that nothing shows. Its cards are inside
  what is pressed, so the click asks which pressable element is nearest and leaves alone any but the
  card (`base/card.pkl`).
- **What is behind a card is no place but a builder on every node**: `.tint(…)` and
  `.background(…)`. A picture lies under a coat of the card's surface, not under text in a colour
  picked for it, so the theme's own colours hold on it in light and dark, and nothing reads the
  picture.

Both are promises that hold while a template changes. Extending a card's class depends on that
template, so it stays with the classes already open.

A part is a node round the `core/` markup the shipped cards use (`badge.seat`), so the two look the
same; the shipped cards are not rebuilt out of parts, since each part is a node and a tile is on a
page too often for that.

**A container is a call**, `c.column(new { a; b })`, the only shape that takes bare elements: a typed
object's body takes properties alone (ADR 0006). It is a method beside the amendable
`hidden column`, whose `(c.column) { children { … } }` gives the same object.

### Grouped where grouping reads better

`c.tap.*` (what a click does, in HA or on this screen), `c.its.*`, a domain's
cards (`c.domain.light.*`, where the next modelled domain goes), `c.recipes.*` and `c.defaults`.
**A domain is never a name of `c` itself:** `select`, `button` and `image` are domains and cards both,
and a word there means the card.
The everyday cards stay flat — `c.entityCard`, `c.entitySlider`, `c.button` — because a namespace
in front of the names an author wants first buys nothing.

Whether a tap reaches HA is no reason for a namespace of its own: both kinds go to the same places, and
an author who wants a button to open a page looks for it among the taps.

**What a dashboard reads live is split the same way:**

- **`c.` has the reads and yes/no questions written daily**: `c.state`, `c.attr`, `c.expr`, `c.exprOf`,
  `c.isOn`. Another entity's are on the entity: `door.state`, `door.attrs.x`.
- **`c.value.*` has what works a value out without CEL** (`percent`, `duration`, `matchOf`, `valueWhen`).
  It is `core/simple.pkl`, named here for what an author gets, not for the tier it runs on (ADR 0028).
- **`q.*` is about sets** (ADR 0003): `q.stateProp.eq("on")` asks about whichever member it is
  tried on, so only a set's `where`, `caseOf` and `orderBy` take it.
- **What follows from a reading is a method on it**: `.withUnit()`, `.suffix(" W")`, `.gte(90)`,
  `.isIn(…)`, `.and(…)`.
  It only adds a step as the dashboard is built, so it costs what writing the step by hand does.

### `c.its`: what the card's own entity offers

A card's place takes a button in two forms. A BUILDING BLOCK names its target
(`c.tap.toggle(l)`, `c.tap.colourWheel(l.colour)`) and works anywhere. A `c.its` item names none
and means "this card's own entity":

```pkl
(c.entitySlider(light)) { end { c.its.toggle; c.its.colourWheel } }
```

- **Named for the relation, not the component**, so one namespace serves every card with a
  place.
- **One the entity cannot do shows nothing**, so one list serves a loop over mixed lights; the cost
  is the editor check a building block gives on a single named light, which is why both exist.
- An item is neither a tap nor a node, and a card about no entity refuses it at the build.

**Two are readings**, `c.its.percent` and `c.its.level`: what a slider sets, which only it can work out,
since its control and range follow its switch. The slider recognises them in its `value` and lets a
drag move them; anywhere else reading one fails the build, saying what to write.

### A text is a text

A String handed to `.value`, `.secondary` or `.label` is shown as it stands, on every card, and what is
read is a reading: `c.state`, `c.attr("x")`, `e.attrs.x`, `c.expr(…)`. A String that named an attribute
in one place and was text in the next had to be looked up per card. **No card refuses a text that looks
like an attribute's name**: any text may be meant.

### How a `c.its` item resolves

Each item resolves against a `Holder` — the card's subject and whatever else the card knows — to a
building block, or to nothing. **Adding an item**: a class in `its.pkl` whose `resolve` returns an
existing building block, and a `const` for it; something no card hands yet is a field on `Holder`,
defaulted empty. **Adding a card that takes them**: its base
card has a place, and the HA subclass resolves it (`itsMod.resolved`) before the base sees it. The control names are each domain's
(`hass.LightControl`), so `.options(List("colour"))` is checked in the editor.

### Your components: the workspace's `components.pkl` and `defaults`

A dashboard author reaches the facade through their own workspace's `components.pkl` (seeded with
the starter site, then theirs: ADR 0010), which amends the library's and sets `defaults`; every
file imports that one as `c`:

```pkl
// components.pkl
amends "@fh-dashboard/components.pkl"

defaults {
  light { opensOn = List("colourTemp", "colour") }
}
```

Neither the library nor the dump can import the workspace, and Pkl has no implicit context, so a
value every card must see reaches it only by late binding on the module the workspace amends, then
by being handed over. The rules every default follows:

- **One class, grouped by card family** (`defaults.light`, `defaults.progress`), each default named
  after the builder it feeds; it takes names, never values about one entity.
- **A card that reads a default carries the whole object** and works its property out next to the
  builder that overrides it, so it can hand the object to what it builds.
- **The facade and the recipes hand it over**; one card overrides it with its builder.
- The library import, a family module called directly, and `new c.X {}` see only the library's.

Shapes not taken: the components as a property of `site.pkl` (nested code cannot see an inherited
property, ADR 0006); one facade property per default (misses every card the library builds itself);
replacing a facade function from the workspace (amends cannot redefine a method); passing defaults
down the card tree (every container would have to pass them on).

## What the editor forced

Measured against pkl-lsp over JSON-RPC (`docs/issue-report-2-pkl-lsp-extends-completion.md`); these
are the rules a re-export cannot break:

- **Every re-export carries an explicit type.** `hidden tap = tapMod` completes to nothing;
  `hidden tap: tapMod = tapMod` completes fully.
- **The facade must never use `extends`.** A module with an `extends` clause completes its own top
  level and returns stdlib-only results THROUGH its properties — which would kill every namespace.
- **A re-exported function must be a real method** (Pkl keeps methods and properties apart), beside
  a function-valued property where a render position needs the factory as a value.
- Completion carries types and arity but no parameter names, and there is no signature help: keep
  arity low and doc-comment every exported function.

pkl-intellij is a separate implementation, so the families stay directly importable, which
resolves through imports rather than through either tool's type inference.

## Consequences

- Cyclic module imports are load-bearing and legal: a node holds its tap and a tap carries the
  popup nodes it opens.
- No core module knows a popup; the popup card and its collection are components (ADR 0002).
- Shared helpers are public, so a third-party card can look like a shipped one without copying.
  Vendored tables (icons, actions) sit under `hass/`, where whoever re-syncs against a new HA
  release looks; the functions over them are the component author's.
