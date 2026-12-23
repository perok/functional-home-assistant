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
             group, page, variable, predicate, simple, access, badge, shell, css
providers/   what a component READS beyond state (one namespace per provider: p.history)
layout.pkl   Row / Column / Grid
components/  what a DASHBOARD author writes against, behind the components.pkl facade;
  base/      the same cards knowing no HA
recipes.pkl  whole opinionated sections
hass.pkl + hass/  the domain schema and HA's vendored facts
internal/    generator ↔ generated dump
```

**`components.pkl` is a facade**: it declares no cards and re-exports the everyday names. A
dashboard's card registry reads its nodes, not the facade (ADR 0006): reflection sees only what a
module DECLARES. `entry.pkl` and `site.pkl` stay at the package root, the only modules an author
names without having gone looking.

### Base components, and the HA layer on top

`components/base/` holds cards that know nothing about Home Assistant: they take strings, taps and
READINGS, and never import a `hass` module (a suite enforces it). **An HA component is a THIN
subclass of a base one**: it holds `entity` and assigns the base's inputs from it, declaring no
card, template or slot of its own — exactly the base card an author could have built by hand. A
subclass rather than a function, because a Pkl function has no default arguments and its result
forgets the entity, so every later builder would name it again. A card with no single subject (a
progress bar over a part and a whole) is plain functions over the base card.

A recipe that is a familiar card with features is a subclass of that card, not a card of its own,
so a page showing it beside other tiles carries one tile card.

Shared inputs keep one meaning across tiers: `secondary` is HA's name for the line below a card's
main text, a literal or a reading everywhere; `disabled` is a boolean input on every pressable
card, ORed with the tap's own refusal in shared helpers, so a card that places them honours it with
nothing of its own; `subject` is the base's one concession, an optional entity id an entity-less
reading falls back to.

**The slider is the one split that was not mechanical**: the base takes a track, and the HA layer
builds its position, fill and readout from one attribute, which the base cannot (a transform does
not compose). Its drag commits through a call with a key and no value (ADR 0016). What makes a
slider about an entity — its axes, fills and readout names — stays HA.

### Grouped where grouping reads better

`c.tap.*` (what a click does in HA), `c.view.*` (what a click only shows), `c.its.*`, a domain's
controls (`c.light.*`, the shape the next modelled domain follows), `c.recipes.*` and `c.defaults`.
The everyday cards stay flat — `c.entityCard`, `c.entitySlider`, `c.button` — because a namespace
in front of the names an author wants first buys nothing.

### `c.its`: what the card's own entity offers

A component that holds a list of buttons takes them in two forms. A BUILDING BLOCK names its target
(`c.tap.toggle(l)`, `c.view.colourWheel(l.colour)`) and works anywhere. A `c.its` item names none
and means "this card's own entity":

```pkl
c.entitySlider(light).buttons(List(c.its.toggle, c.its.mainControl, c.its.colourWheel))
```

- **Named for the relation, not the component**, so one namespace serves every card that grows a
  buttons list.
- **One the entity cannot do shows nothing**, so one list serves a loop over mixed lights; the cost
  is the editor check a building block gives on a single named light, which is why both exist.
- An item is neither a tap nor a node, so a card not about an entity refuses it by type.

Each item resolves against a `Holder` — the card's subject and whatever else the card knows — to a
building block, or to nothing. **Adding an item**: a class in `its.pkl` whose `resolve` returns an
existing building block, and a `const` for it; something no card hands yet is a field on `Holder`,
defaulted empty. **Adding a card that takes them**: type its base card's list to accept them, and
resolve each in the HA subclass before the base sees it. The control names are each domain's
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
