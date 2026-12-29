# ADR 0034 — Inputs and conditions: named inputs, and the slots that read them

A node **declares** named inputs; its slots' CEL **reads** them by name, as typed variables. An
input is a literal, a **tally** (a static candidate list and which of it is present, counted
live), a **condition** (what `c.iff` takes), a fetch or an entity. Every yes/no input on a card — a
button's `active`, a `disabled`, a `cellClassWhen` — takes a condition directly, and any node can
set a live CSS custom property from a reading. The floor button this was built for:

```pkl
local lit = q.from(hass.lights(floor.all)).where(q.eq(q.stateProp, "on"))

c.button(floor.floor_name, c.tap.lights.off(floor))
  .secondary(c.expr(#"string(on) + ' / ' + string(total) + ' on'"#))
  .active(lit.any())
  .disabled(lit.none())
  .inputs(new Mapping { ["on"] = lit.count(); ["total"] = hass.lights(floor.all).length })
  .cellStyle("--fh-fill", c.expr("string(on * 100 / total) + '%'"))
```

## Context

A slot read ONE entity, and a card woke only for the entities its slots named. "3 of 5 lights on"
had no spelling: the count existed only inside a comparison for `c.iff`. A yes/no input could read
only one entity, so "disabled while no light on this floor is on" had none either.

## Decision

### One machinery: a slot reads inputs, a node names them

A **slot** is where a result lands; an **input** is a named value its CEL reads. `inputs` is the
node-level declaration, and the build binds each slot to the inputs its CEL reads — by the
identifiers each expression PARSES to, so a word in a string literal is not a read. Nothing gains a
second evaluator.

**An input is a typed CEL variable**: a literal by its spelling, a tally an `int`, a condition a
`bool`, a fetch its provider's answer, an entity the struct `fh.Entity`. Its type is what it
compiles to, so a typo, an unknown name or `count + ' on'` fails the BUILD. Inputs cannot form a
cycle: a node's inputs do not see each other. A CEL may carry inputs of its own, which shadow the
node's, so a helper can hand out a finished reading that brings its inputs, at any depth.

**Node-local names, shared by content.** Nothing below the node sees its names — inheritance is a
node variable's job (ADR 0033), a viewer's choice rather than a computed value. Sharing comes from
content: two nodes counting the same lights under different names count the same thing, and a
value has no subject, so every read in it names its entity.

### A fetch is a value read on demand

A fetch input (`p.history.of(e, w)`) adds no wake: the slot is read when its own entity changes or
its card is drawn, and the answer is whatever the provider's cache holds. The answer is read before
the CEL runs, as a fetch slot's is, and a site that reads no snapshot refuses one at build. The
cost is rows, not calls: a countdown's day of history is 15–30 ms.

A decision (a set's guard and order, a `valueWhile`, a call's set) may read one too, at a window
written down, so its answer is the same for every viewer and the decision is the step's. **The store
holds the answer**, put there by the first page to ask and replaced at each roll (ADR 0031), so the
step decides without waiting. Where none is held, the step leaves the decision unmade and each page
that shows it works it out for itself: only a decision a walk reaches asks for its fetches; one whose answers are missing reads as not
shown, and the walk runs again once a batch has answered, so a hidden branch's fetch is never asked.
Resuming a blocked walk instead (Haxl-style) needs a second description of what is shown; reopen if
a walk's cost ever shows beside its fetches.

### A slot's type, and what fills one

A slot carries a **type** that names its hole: `text` (`{{x}}`), `textRaw` (`{{{x}}}`), `bool` (a
section) or `number`. The card sets it where it binds the slot, and the build checks every place a
template puts the slot, so escaping is removed only where a card wrote `textRaw`. A text, number,
bool or `dyn` value becomes text only where it meets its slot; between steps nothing converts. JSON,
a series, a list or an entity fit no slot except through a step that makes text.

**A bool slot refuses a reading that is not a bool**, because a template reads it by truthiness and
the string `"false"` is ON. What fills one is a `Boolean` the build knows, a bool reading, or a
condition — decided directly by the one evaluator (ADR 0035), a comparison naming no entity reading
the card's subject. A condition the build has settled (`pred.settled`) counts as the `Boolean` it
is, leaving no live slot at all; it stays a condition to its author, so `.and` follows it in any home.

### `valueWhile`: a slot's value only while a condition holds

A slot's `valueWhile` is a boolean input: while it does not hold, the value is `""`, the transform
does not run and **its fetches are not asked** — the slot-sized case of what a branch not shown
already gets. It is decided once per state snapshot, keyed by content so two slots gated alike
share one, or per viewer when it reads a variable, by its owner as a pick is (ADR
0007): the step the dashboard's, a session's owner the viewer's, each keeping one
that came out equal. The slot reads it, not the keys only it reads, so a gate that came out the same moves
nothing. `""` is the empty value because a `null` in a
signals frame deletes the signal (ADR 0017); what it means is the card's to say.

### A live custom property on any node

`.cellStyle(name, reading)` sets a custom property (`--…` only, since a plain property would fight
the theme's utilities) on the node's root — `cellClassWhen`'s twin, both cell slots (ADR 0008). A plain
text instead of a reading is a fixed value: written in `style` in both forms, with no signal.

### What is shared with `c.iff`, and what is not

The entities a value reads join the node's live set and the dashboard's watched and readable sets
(ADRs 0030, 0023); evaluation is the one evaluator's. What fires differs on purpose: a flipped
`c.iff` swaps its case, a moved value patches a slot. The server computes the whole expression and
sends it as its slot is carried — usually one signal entry.

## Rejected

- **Implicit names from the count** (`.reading("… count … total …")`) — fuses WHICH set with WHAT
  text, so two texts over one set cannot share.
- **A condition read through a derived value** — a CEL call doing nothing at five times the
  allocation of deciding it directly.
- **Sending the count and composing the text in the browser** — one expression in two languages,
  and nothing for a browser without JS.
- **Slots reading slots** — a dependency graph with an order and cycles; inputs are flat.
- **Resolving input names up the ancestors** — a node's expression would depend on its placement.
- **Show/hide through a class** — hiding is structure, `c.iff`'s.
- **"When it changes, do X" triggers** — an automation, and automations belong in HA.
- **Live cell classes as the card's own slots under reserved names**, or one signal holding a
  cell's whole class string — meaning parsed out of names, and a binding that clobbers the theme's
  classes.

## Consequences

- A slot can reach entities other than its own: through inputs, or a fast read that names one.
- Inputs are node-local; a card hands each part the inputs its slots name.
- Not built: a `names` value (the present members' names), a simple-tier shape over inputs (a
  percent of two counts needs a rule for `total = 0`), a per-tick cache of tallies, and string
  interpolation (CEL has none).
