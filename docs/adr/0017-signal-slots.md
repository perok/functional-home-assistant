# 0017 — Signal slots: a value that changes without re-rendering its card

The rule that the output kind picks the patch, and that a signal reruns only when a field it reads
changed, is the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (6, 7); this ADR owns
the signal slot itself.

## Context

Every value that can move cost its whole card: a thermometer ticking from `21.4` to `21.5`
re-rendered its node and morphed the entire card across the wire, the bytes dominated by markup
that had not changed. Going below the node needs a finer unit, and Datastar has one: a signal, and
an element bound to it.

## Decision

**A slot opts in — its `signal`, a binding kind — and its value then travels as a Datastar signal
instead of as bytes inside the node's element.** A change costs one entry in one
`datastar-patch-signals` frame for the whole batch, not a re-rendered card.

**A display signal is named by WHAT IT READS**: `_e.<domain>.<object_id>.<transform>`, so one
entity shown on three cards is one signal and one frame entry (issue #134). The slot name cannot
serve: two cards naming one transform differently would stop sharing. Dots are path separators,
so a frame carries nested JSON and a partial patch leaves an entity's siblings alone.

**A two-way binding is the exception** (`_<nodeId>__<slot>`): an input writes it back, so sharing it
would let one card's drag drive another's readout (ADR 0025). A node variable's highlight has no
signal of its own: it binds to the variable's pending and committed signals (ADR 0033).

**A signal is one viewer's where what it reads is** (`ValueExpr.perViewer`), like anything else worked
out from a read: its value is worked out for each session, and its name also says whose variable it
reads, since two choosers on one page hold a value each. The rest are worked out once a version for
every viewer, but for a card that reads a fetch: an answer has a version of its own, so two viewers at
one version of the store may hold different ones.

Signals are `_`-prefixed, so Datastar keeps them off every request body — or this would only move
the cost from the server's frames to the client's requests.

### Two render forms, which is the whole design

| form | value inline | binding | seed | rendered by |
|---|---|---|---|---|
| **document** | yes | yes | yes | a page load |
| **patch** | no | yes | no | everything on the stream: a morph, a placed member, a fill, a repaint |

- **The slots decide what a change sends.** A key only signal slots read sends those signals, and
  the node's HTML is neither worked out nor compared; a key a byte slot reads makes a morph. That
  silence *is* the feature, which is why the tests assert what is **not** on the wire: a broken
  implementation still updates the card, because the morph it should have replaced is still sent.
  On a first paint signal slots are a straight cost (about 2×); the saving is on the live path.
- **A page load seeds its own signals; a send brings them.** The document form's `data-signals` makes
  a first paint correct with no frame. HTML on the stream has no seed, because a morph re-applies one
  only where its text changed, so a seeded element could keep an old value; the values it reads come in
  the same send, ahead of it.
- **What a control keeps starts with the control** (`slotMod.keeps`: `data-init`, which a morph leaves
  alone and a new element runs). A signal the browser alone writes, a drag's position, is no server's to
  correct, and it outlives its element: seeded only where missing, a slider back in a popup, a tab, a set
  or on a page stood where it was left. So the build refuses `__ifmissing` in a card. The core's own, a
  tap's error and its late spinner (`tap.ts`), start the same way.
- **A JS-less browser gets the value**, inline, and nothing else.

The **binding** is in both forms: a morph that dropped it would leave the element inert for good.

### A section around a signal slot tests whether the slot is set, never its value

In the patch form the missing value is a FALSE section, so `{{#value}}…{{/value}}` collapses on the
first patch and deletes the binding inside it, unrecoverably. This bit: a tile's glyph vanished on
the first tap. The guard is the slot's `has` view, true in both forms whenever the node sets the
slot, and `validate` refuses a binding inside a section on its own slot.

### The renderer owns the binding; the card places it

A slot's views — `bind`, `has`, `jsValue`, `signal` — are spelled with Mustache's namespacing
(`{{{value.bind}}}`) and read off the compiled template, so every rule is a question about the
tree, never a search of the text. `bind` is the whole attribute, placed on the element whose text it
IS (a `data-text` replaces that element's content). The seed is node-level, one `data-signals` on
the node's root, written only in the document form; one place escapes values for JS-inside-HTML.
**A signal never descends into children**: every child is a node with its own root and seed.

### Six binding kinds, because a value does not always land in text

| kind | attribute | for |
|---|---|---|
| `Text` | `data-text` | a reading, a label, a state |
| `Style(property)` | `data-style:<prop>` | a track fill, a colour, custom properties included |
| `Attr(name)` | `data-attr:<name>` | one attribute — a String fills it, a BOOLEAN sets or removes it |
| `Class(name)` | `data-class:<name>` | one class, present while truthy |
| `Bind` | `data-bind` | **two-way** on a form control |
| `Handler` | none | a value nothing paints — an event handler reads it |

A two-way control also says `data-preserve-attr="value checked"`: a patch carries neither, and a morph
would empty the control for it, and write that to the signal.

The kind is a renderer-side enumeration rather than an attribute the card writes, which keeps a
plain form (no bindings, no seeds) reachable behind one predicate (issue #133). It is checked
against the slot's type, and every kind reads the signal **bare**: the value carries its own unit
(`39.37%`), so its shape is decided once, in the reading.

An empty style takes the property away (`||'revert-layer'`, which leaves it to the stylesheet): on an
empty value Datastar puts back the inline style it first saw, here what the first HTML was drawn with.

### Which runtime evaluates a state-dependent value

A function whose result the **DOM** consumes is a server-side transform. One whose result only an
**event** consumes is read from a signal at click time, so its static bytes stay static. That is
the `Handler` kind: for each call field a node sees, the build adds a handler slot holding the
field's value, and the press posts it as `seen` for the server to compare (ADR 0023). **The signal
carries the RESULT, not the state**: compiling the domain table into JavaScript would be a second
spelling of one lookup, and nothing would keep the two honest. It forces one thing on a card: the
call's URL is assembled in the template (`tapMod.post`), where a signal name and `{{id}}` can be
spliced.

A card's handler reads a slot through `jsValue` — a signal's name or a quoted literal, so the card
cannot tell the tiers apart (the mistake that made a live icon special once) — and writes one
through `assign`, which must sit inside the slot's `ifSignal` section or it writes `$ = …`. Three
`validate` rules catch the silent failures: a handler slot must be read; a value read as `jsValue`
must not be live yet non-signal; `signal`/`assign` must sit inside `ifSignal`.

### A slot value is `String | Boolean | Double`, and the boolean is load-bearing

`disabled=""` is how HTML spells ON, so while `""` was the only falsy value a slot could produce,
`attr:` could set a boolean attribute and never clear it. A real `false` clears it, through
Datastar's own branch. A `number` slot is a `Double` for the same reason at the other end: a range
input's `data-bind` keeps a number only if the signal already holds one.

**Both ends carry it, and they fail independently**: the frame and the seed send an unquoted JSON
boolean, and the document form hands Mustache a real `Boolean`, because the string `"false"` is
truthy in a section — which would disable the control exactly in the form a browser without JS
gets, with every signal assertion still green.

**Rejected: a `flag:` kind** emitting `data-attr:x="!!$sig"` — a second place a value's shape is
decided, existing only because the type was too narrow. **Rejected: a nullable value** — `null`
in a signals frame DELETES the signal and orphans every binding on it. So no value is `""`: a CEL
`null` stringifies to it, and what `""` means is the card's to say.

A boolean `disabled` is for a control unavailable **because of the entity's state**; an action in
flight is guarded instead (ADR 0019), since a disabled button loses focus and fires no events.

### What the model cannot yet say (issue #133)

A signal slot on STRUCTURE is legal — a signal needs no patch — but in the plain form its value is
inline bytes in a node never patched, so it is right at first paint and frozen after. Underneath is
that **the model cannot tell a display signal from an interaction one**: display signals should
live on the smallest patchable leaf, interaction signals anywhere. Not acted on: a capability
surface designed against no client is what #133 exists to avoid.

### The slider is the shape that justifies the kinds

| slot | kind | why |
|---|---|---|
| `state` | `text` | the readout |
| `value` | `attr:value` | the server's position, read by the adopt and rollback handlers; the input binds the client-owned `_<id>__slide` (ADR 0025) |
| `fillColor` | `style:--fh-fill-colour` | a light's colour, on the track's `.fh-slider-fill` |

**The fill is no slot.** The document writes the position on `.fh-slider-fill` as `--fh-value`, beside
the range, and the stylesheet works out how far it reaches, and a hue or a kelvin marker's colour. The
page then follows `_<id>__slide`, which is the server's position at rest and the finger in a drag, so
neither a drag nor a refusal paints anything of its own but the readout. A position below the range is
no marker: a lamp that is off, or in another colour mode.

### Signal values are sent, never compared

A pull
sends a signal, as computed now and compared with nothing, when a key the pull got names one of
that signal's own reads; and every signal of what that pull places, fills or repaints, since
patch-form bytes carry no seed. A repeat is rare and cheaper than a per-session record that would stop it (ADR 0012).
A frame lost in flight is owed again by the logs (ADR 0011).

## Consequences

- A node is a candidate because a field it reads moved; each of its signals reading a moved field
  is sent, and its HTML only where a byte slot reads one.
- **One frame per batch, sent first** (`Send`): a signal set before the element binding it is the value
  that element paints with. The receipt, the cursor and what a choice commits, comes last: in the same
  frame when no HTML is sent, else in its own after it, which echoing-as-ack requires.
- **A departing node's signal is neither sent nor cleared**: signals outlive their elements, and a
  returning one is sent the server's again and starts its own. Bounded by the dashboard.

## Left out

- **A `?signals=false` switch.** The page already runs Datastar everywhere; the real need is a
  client that implements patches but no expression evaluator, which is issue #133. It is why the
  plain form stays reachable.
- **A no-JS mode.** It cannot be detected server-side, and the document already carries every
  value inline; seeds and bindings are inert attributes to a browser without Datastar.
