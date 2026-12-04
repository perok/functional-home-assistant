# 0017 — Signal slots: a value that changes without re-rendering its card

## Context

Every value that can move cost its whole card. A thermometer ticking from `21.4` to `21.5`
re-rendered its node, re-hashed it, found the digest moved, and morphed the entire
`<article class="fh-card fh-entity">…</article>` across the wire. The bytes were dominated by markup that
had not changed, and the client did a DOM diff to discover that.

The pipeline was already as narrow as a *node* can make it — ADR 0012's per-session pull, suppressed
against that session's own `holds`. Getting narrower means going below the node, and Datastar
already has the mechanism: a signal, and an element bound to it.

## Decision

**A slot opts in — `TemplateSlot.signal`, a `SignalBind` — and its value then travels as a Datastar signal
instead of as bytes inside the node's element.** A change to it costs one
`datastar-patch-signals` frame for the whole batch rather than a re-rendered card each.

**A display signal is named by WHAT IT READS**: `_e.<domain>.<object_id>.<transform>`, so one
entity shown on three cards is one signal and one frame entry (issue #134). The transform is one
path segment — `state`, `attr_<name>`, or `t<hash>` for a computed expression — because the slot
NAME cannot serve: two cards naming one transform differently would stop sharing, and one name over
two transforms would collide. A `cssClass` slot's reading keys apart (`BoundSlot.valueKey`, always a
hashed segment): its value is the theme's swap of what it reads (ADR 0020), so it must not share a
signal with a text slot reading the same thing.

**A node variable's highlight has no signal of its own.** A bool slot holding `v.valueIs(x)` is
bound to the variable's pending and committed signals at its declarer, which every page already
has, as `String(($<pending> || $<committed>)) === 'x'` (ADR 0033): a viewer's value never reaches
a signal every viewer shares, so no frame or seed carries it. Any other variable read in a signal
is refused.

Dots are path separators, not characters: the bundle rewrites `$_e.light.taklys.state` to
`$['_e']['light']['taklys']['state']`, and `datastar-patch-signals` applies `mergePatch`, which
recurses only where a value is an object. So a frame carries a nested structure and never a flat
dotted key, and a partial patch leaves an entity's siblings alone.

**A two-way binding is the exception and stays `_<nodeId>__<slotName>`.** `SignalBind.Bind` is
interaction state, not an entity value — the input writes it back on every drag — so sharing it by
`(entity, transform)` would let one card's gesture drive another card's readout, which is the
confusion ADR 0025 separated `_<id>__slide` out to avoid.

`_`-prefixed deliberately: Datastar's default request filter drops underscore-prefixed signals from
every request body, so a dashboard's worth of live values never joins an action POST or an SSE
reconnect. That is not decoration — it is the reason this does not simply move the cost from the
server's frames to the client's requests.

### Two render forms, which is the whole design

| form | value inline | binding | seed | rendered by |
|---|---|---|---|---|
| **document** | yes | yes | yes | page load, body repaint, host fill, insert-from-fill |
| **patch** | no | yes | no | `renderPatch` — the per-node morph path, painted from the byte-slot values alone |

```html
<!-- document -->
<div class="fh-cell" id="c_1" data-signals="{_c_1__value: '21.4'}">
  <span class="state" data-text="$_c_1__value">21.4</span>
</div>

<!-- patch -->
<div class="fh-cell" id="c_1">
  <span class="state" data-text="$_c_1__value"></span>
</div>
```

Each form is load-bearing:

- **The morph disappears.** The build knows which slots are signals and what every slot reads, so
  **the slots decide what a change sends**: a key only signal slots read sends those signals, and the
  node's HTML is neither worked out nor compared; a key a byte slot reads makes it a morph
  (`Component.liveFieldsAsBytes`, `Patches.bytesNamed`). No record of what the page holds is needed
  for that, so it is as true after a lost send (ADR 0011). A node whose HTML reads a fetch or a
  variable is the exception, since no entity key names those: its values are compared on every wake.
  That silence *is* the feature, and it is why the tests here assert
  what is **not** on the wire — a broken implementation still updates the card, because the morph it
  was meant to replace is still being sent.

  **The saving is on the wire AND on the server.** A brightness tick of twenty cards costs a session
  47.7 µs / 60.6 kB, against 53.2 µs / 67.0 kB when each card's byte-slot values were worked out to
  learn that they had not moved (`RenderBench.resumeSignalFields`). Rendering to learn it had cost
  more still.

  Worth stating plainly because the obvious reading of "the morph disappears" is that the work
  disappeared with it. On a first paint signal slots are a straight cost with no suppression to
  offset them at all (`pageSignals` against `page`, roughly 2x) — that is the case this ADR is
  not about.
- **An element seeds its own signal.** The document form's `data-signals` means a first paint or a
  host fill needs no frame to be correct. `data-signals` overwrites by default in the pinned
  bundle (`__ifmissing` is opt-in), so re-seeding on a later wholesale render is correct rather
  than a race. The exception is a body repaint (`Patches.repaint`), which also sends its signal
  values as a frame. The morph re-applies a seed only when its text changed. On a page that
  missed frames (a forgotten session, a restart), a value that moved and came back would stay
  where the frames left it.
- **A JS-less browser gets the value.** It receives the document and nothing else — no Datastar, no
  SSE, no patches ever — so the inline value is exactly and only what it needs.

The **binding** is present in both forms and absent from neither: it is what the seeded signal
feeds, and a morph that dropped it would leave the element inert for good.

### A section around a signal slot tests whether the slot is set, never its value

The patch form's missing value is not merely absent text — to Mustache it is a FALSE section. So
`{{#value}}…{{/value}}` around a signal slot renders on the document form and **collapses on every
patch**, deleting the element and the binding inside it. Nothing recovers: a binding that is no
longer in the DOM is never written to again. The guard is the slot's `has` view, which holds in
both forms whenever the node sets the slot:

```
{{#icon.has}}<i class="{{icon}}" {{{icon.bind}}}></i>{{/icon.has}}
```

`has` is answered for every slot, not only a signal one, because a card may not know its slot's
tier (`EntityCard`'s icon is a signal for some domains only).

**This bit.** `tile` wrapped its icon in `{{#icon}}` — correct while `icon` was a literal,
wrong the moment it became a signal slot. The glyph vanished on the first tap and came back only
on reload, because the tap's patch re-rendered the card in patch form and took the whole `<i>`
with it. So `Dashboard.validate` rejects a `{{{x.bind}}}` inside a section on `x` itself, as well
as a signal slot whose template places no `{{{x.bind}}}` at all.

### A slot's views are parsed once

`bind`, `has`, `jsValue` and `signal` are a slot's **views**, spelled with Mustache's own
namespacing, `x.view`. The template's compiled tree records which views of which slot it reads
(`Templates.Reads.views`), so every rule here is a question about that tree, never a search of the
template text, and an unknown view is a build error naming its spelling.
The renderer splits a view once, when mustache binds the name (`FhObjectHandler.createBinding`;
mustache.java's own lookup splits a dotted name at every call), and answers it by slot and view. A
slot name may not contain `.`.

### The renderer owns the binding; the card places it

A card gets one extra template var per signal slot, spliced raw beside the ordinary hole:

```
<span class="state fh-text"><span class="fh-text-run" {{{value.bind}}}>{{value}}</span></span>
```

It goes on the element whose text it IS, which is not always the card's outermost one: a
`data-text` patch replaces that element's whole content, so binding a wrapper would delete
whatever else the wrapper holds. (Here the wrapper is the label box of `core/text.pkl` — the
entity card's reading is clipped or scrolled like any other text — and the binding rides on the
run inside it.)

`value.bind` is the whole attribute (`data-text="$_c_1__value"`), not a signal name. Three things
follow that a template-authored `data-text` would not give:

- **The plain form stays a one-predicate seam.** `Renderer.isSignalSlot` answering `false`
  everywhere yields exactly the bytes this renderer emitted before signal slots existed — no
  binding, no seed — see "What was deliberately left out", and issue #133.
- **Multiple signal slots per node work.** The seed is **node-level**: one `data-signals` on the
  node's root (its `.fh-cell`) carrying every signal slot in the patch unit. A per-slot seed puts two
  `data-signals` on one element the moment a card has two, and the browser silently keeps one.
- **Card authors never escape anything.** `data-signals` is compiled as a JS *expression* by the
  pinned bundle, so a value needs JS-string escaping inside HTML-attribute escaping. One place
  (`Datastar.signalsAttr`), not every card.

The root's `{{{cell}}}` hole is the right home for the seed because the renderer fills it and
writes the seed in precisely the renders that should carry it: the document form, not the PATCH
form (ADR 0008).

**A signal name never descends into children.** Every child is a node of its own — its own id,
root, seed, patched on its own — a set member's children included, under ids below the member's
(#556). Descending would seed a child's signal on its parent's root and leave the child's
binding pointed at a signal nothing ever writes — silent, and permanent.

### Six binding kinds, because a value does not always land in text

`signal`'s value says **where** the value lands — the one thing the renderer cannot infer. It is a
renderer-side enumeration (`SignalBind`, an object on the wire whose `kind` names its case, built by
`slotMod.asText`, `asStyle(p)`, …) rather than an attribute the card writes, which is what keeps the
plain form reachable: a card that wrote `data-text` itself could not have it un-written.

| kind | attribute | for |
|---|---|---|
| `Text` | `data-text="$sig"` | a reading, a label, a state |
| `Style(property)` | `data-style:<prop>="$sig"` | a track fill, a colour — custom properties included |
| `Attr(name)` | `data-attr:<name>="$sig"` | one attribute — a String value fills it, a BOOLEAN sets or removes it |
| `Class(name)` | `data-class:<name>="$sig"` | one class, present while the value is truthy |
| `Bind` | `data-bind="sig"` | **two-way** on a form control: the server writes it, the user's input writes it back |
| `Handler` | none | a value nothing paints — an event handler reads it by name (see below) |

The binding is checked against the slot's type rather than implying it: a `Class` needs a bool
slot, a `Text` or `Style` refuses one (it would print `true`), an `Attr` takes either, and a
`Handler` anything.

Every kind reads the signal **bare**, with no expression around it, because the value carries
whatever it needs — a fill arrives as `39.37%`, a colour as `#ffb46b`. An expression in the
attribute would be a second place a value's shape is decided, and the reading already decides it.

### Which runtime evaluates a state-dependent value

The five kinds all spend a signal on the DOM, but a **handler** can read one too, and that decides
where a build-time-known function of state belongs:

- A function whose result the **DOM** consumes is a server-side transform. The result has to be in
  the element's bytes or in its signal, so the server is the only thing that can produce it.
- A function whose result only an **event** consumes is client-side JS over a signal. It need only
  exist at click time, so evaluating it on the server bakes a state-dependent result into bytes
  that were otherwise static.

This does not weaken "every kind reads the signal bare" above: that rule is about *bindings*, where
an expression would be a second place a value's shape is decided. A handler is not a binding — it
consumes the value rather than painting it.

`EntityCard`'s tap on a `CallByState` domain (ADR 0016) is the case this kind exists for. A lock's
service follows its state, and a live transform in the onclick would put the service in the
element's bytes, moving them on every lock/unlock and dropping the tile out of the identity cache to
repaint a URL nobody looks at. Instead the call is declared (ADR 0023) and the press confirms what
the tile showed. **The build adds the slot**: for each field of a call that the node sees, a
`Handler` slot holding that field's value expression. The card never declares it and its template
has no hole for it; it rides the node's seed and the frames like any signal slot, named by what it
reads, so equal fields on two nodes share one signal. The renderer places it in `<call>.seen`:

```
data-on:click="@post('sse/call/home/4be03a91c2d0e6f7?node=c_4',
  {payload: {posted: {}, seen: {service: $_e.lock.front.t4d7a74a1} } })"
```

Every byte constant; only the signal moves.

**The signal carries the RESULT, not the state.** The obvious design is to seed the raw state and
compile the domain table into the click expression as JS. That is one declaration too many: the
table would exist as a CEL transform *and* as a JS ternary, and nothing keeps two spellings of one
lookup honest. Carrying the answer instead leaves the match on the server, in one place, with the
parity suite (ADR 0028) already behind it — only the READ moves to the browser, and the press sends
that answer back for the server to compare with its own. So there is no second expression language,
no escaping regime, and no drift to prevent.

That is what `SignalBind.Handler` is: a signal with no binding at all, because nothing paints it.
Everything else about it is an ordinary signal slot — one name per `(entity, transform)`, value
withheld from the patch form, seeded on the root, carried in the frame.

The one thing it forces on a card: **the URL is assembled in the template, not in a transform.**
Mustache runs once and a slot's value is spliced raw, so a URL built server-side could not carry a
placeholder for the signal name or `{{dashboardSlug}}`. `tapMod.post` is that markup, placed the way
`tap.guard` already is, and `?node={{id}}` comes free with it, where a transform had to read
`el.dataset.fhNode` at click time and got nothing on an unguarded tap.

### `<slot>.jsValue` — the value as JavaScript, so the card cannot tell the tiers apart

A card composing a slot into a handler reads one view, and the renderer decides its spelling:

| slot | `service.jsValue` |
|---|---|
| signal | `$_e.lock.front.t4d7a74a1` |
| literal / identity-`once` | `'light/toggle'` (quoted through the seed's own escaper) |

So the *static* tap and the *state-dependent* one are the same template — a card branching on
which tier filled a slot is the mistake `liveIcon` already made once, and this is the same fix as
`has` applied to a value instead of a section. A literal needs this too: inside an attribute,
Mustache's `&#39;` decodes back to `'` before the JS runs and closes the string. It also keeps the plain form reachable: with
`signalBind` answering `None` everywhere (issue #133) the slot falls back to its quoted literal and
a state-dependent tap still works with no JS at all.

The name holds for both rows, since `$<signal>` evaluates to the value. Not `jsReference`: half
the time it is a literal, and **Reference** is already a defined term (`terminology.md`). Not
`read` either, which is a Pkl reserved word (ADR 0006).

A card's own handler READS a signal slot through `jsValue` too, never by spelling `$` before its
name, and WRITES one through the Pkl `x.assign(js)` (`$<signal> = js`): a drag painting the fill
before the commit, a refusal copying the server's value back. `{{x.signal}}`, the bare name, is
left for a signal-patch filter.

Three `validate` rules, because each failure is silent:

- A `Handler` slot must be READ — `{{{<slot>.jsValue}}}` or the bare `{{<slot>.signal}}` — where a
  painted kind must place `{{{<slot>.bind}}}`. It has no binding to place, so the existing rule
  could not have covered it.
- A slot read as `jsValue` must not be **live and non-signal**. That is the one shape with no
  answer, and refusing it is the rule rather than a gap: such a value moves in the element's bytes
  every tick, which is precisely what carrying it as a signal exists to stop.
- `{{x.signal}}` (and so `assign`) must sit inside `x.ifSignal(…)`, the section `{{#x.signal}}`:
  the name prints nothing where `x` is not a signal, and a write there would be `$ = …`. The
  name is in both render forms, so unlike `{{#x}}` the section never closes on the first patch. A
  rule on the template alone (`Templates.Reads.unguardedSignals`), checked once per card. It
  replaced settling each node's sections around each placement, at a price: a card whose author
  forgot `signal = …` now gets a write that paints nothing, where the build used to name the
  slot. A separator goes inside the section (`", " + x.assign(js)`), since a leftover `a, ` is
  broken JavaScript.

**"You send what you saw" is preserved, and is why this is safe.** The signal is patched in the
same frame as the visible state, so at click time it holds what the user is looking at: the command
is stale in exactly the way the pixels are stale, which is the property ADR 0016 wants. The
alternative of a constant URL that the **server** resolves from its own state was considered and is
wrong — it leaves the pixels stale and makes the command fresh, so a tap on a lock someone else has
since unlocked re-locks it. Self-consistent stale bytes are the property to keep, not the defect to
fix.

**The client's reading stays advisory.** `Server.actionResponse` bounds a tap by entity (ADR 0023)
and does not check the service — already true of the URL this replaces, so nothing here widens it.
A two-way test is invertible (a posted `lock/unlock` can only mean the client saw `locked`), so the
server can compare the implied observation against its own state and refuse a stale tap if that is
ever wanted.

**What it does not buy.** A handler signal is still a value the server decided, so anything the
client must compute from two moving values at click time is out of scope — that would need the
state itself, and the second declaration this avoids. Nothing wants it yet, and the shape to reach
for first is another handler signal.

### A slot value is `String | Boolean | Double`, and the boolean is load-bearing

A boolean attribute is absent or present, and the value has to be able to say which. Datastar's attr
plugin implements the DOM's own model — `l===""||l===!0 → setAttribute(a,"")`,
`l===!1||l==null → removeAttribute(a)` — and `disabled=""` **is** how HTML spells on. So an empty
string SETS, and while `""` was the only falsy value a slot could produce, `attr:` could turn a
boolean attribute on and never off again.

A real `false` is what turns it off, so a slot value can be a `Boolean`
(`Step.Match`'s arms, and any CEL expression whose result is a `bool`). The binding
stays bare, and the mechanism is the plugin's own branch rather than anything invented here.

A `number` slot's value is a `Double` for the same reason at the other end: a range input's
`data-bind` writes `+el.value`, a number, unless the signal it binds already holds a string, which
it then keeps (the pinned bundle's `tn`). So a slider's position travels unquoted in the frame and
the seed, the slide signal seeds from it, and a drag posts a number with no `Number(…)` undoing
a quote. A whole number prints without its `.0`, as JavaScript prints it.

**Both ends have to carry it, and they fail independently:**

- The **frame and the seed** send a JSON/JS boolean — `{"sig": false}`, `{sig: false}`, unquoted.
  `"false"` would be a truthy string in every binding that reads it.
- The **document form** paints the value inline, and the card places it as a Mustache SECTION
  (`{{#off}}disabled{{/off}}`), never as an attribute value — `disabled="false"` is *present*,
  because a boolean attribute ignores its value. mustache.java drives that section off
  `java.lang.Boolean`, and the **string `"false"` is truthy there**. So `paint` carries the real
  Boolean too: stringifying on the way to the template would disable the control in exactly the
  case that must not, in the form a browser without JS gets, with every signal-level assertion
  still green.

**Rejected: a `flag:` kind emitting `data-attr:x="!!$sig"`.** It shipped briefly. It works, but it
puts a second decision about a value's shape into the attribute — the thing the bare-read rule
exists to prevent — and it exists only because the value type was too narrow. Fixing the type
deleted the kind.

**Rejected: making the value nullable instead.** Built in full and reverted. **`null` in a signals
frame DELETES the signal** and orphans every binding on it (the store proxy is
`if (a == null) delete r[o]`; pinned by `DatastarMorphContractSuite`); reading the name afterwards
re-creates it as `""`, which nothing is watching. A boolean has no such problem — only `null` is
special to the store. So **no value is `""`**: a CEL `null` stringifies to it, and so does a slot
whose `valueWhile` does not hold (ADR 0034). What `""` means is the card's to say.

Worth knowing why `false` is safe where it looks like it might not be: a display signal is keyed by
`(entity, transform)` and **shared across binding kinds** (`Renderer.signalName` — only `bind` is
node-scoped), so one value can be read as `data-text` on another card. A boolean-producing transform
is a *different* transform string, so it gets its own signal; it can only be shared with a card
reading the same boolean transform, where `true`/`false` is the honest rendering.

A boolean `disabled` is for a control unavailable **because of the entity's state** — the lock is
already moving, the device is offline. There a real `disabled` is the right answer: it leaves the
tab order and stops the click in the browser, where a dimming class needs a JS guard to mean
anything.

It is **not** the answer for an action in flight. ADR 0019 settled that deliberately: a disabled
button loses focus and fires no events at all, which is worse for a card than an inert one, so
`busy` guards the expression instead. The two cases differ in duration and in who is waiting — a
state the entity is in, against a request the user just made — and that is why they get different
mechanisms rather than one.

`bind` is the odd one out twice over: it takes the signal's *name* rather than a `$`-read, and its
card is **not plain-form-capable** — an interactive control needs a client signal whatever this
setting says. That is not a new limitation; the slider hard-coded `data-signals` + `data-bind` +
`data-on:change` long before any of this.

### The second way a card stops being plain-form-capable: a signal slot on STRUCTURE

A signal slot on a card that holds regions is legal (see the structure rule in
`Dashboard.validate`, which forbids only a live slot carrying BYTES there — a signal needs no patch,
so nothing about structure is in its way). In the **plain** form it has no delivery mechanism at
all: that form emits no binding and no seed, so the value is inline bytes, and inline bytes change
only by patching the node — which structure never is. The card is right at first paint and frozen
after.

Worth naming because it is the same failure the signals form had until `signalsFor` stopped gating
on `hasOwnRendering`: seeded once, then still. Fixing it for one profile re-created it for the other,
and only one of the two has a client today.

Concretely this costs nothing yet — `sliderHead` is the only structural card carrying signal slots,
and the slider was already excluded by the `bind` rule above. What it costs is the *guarantee*: "a
live value lives on a patchable node" used to be true by construction, and was silently doing issue
[#133](https://github.com/perok/functional-home-assistant/issues/133)'s work for it. It is now a
property a card can lose without saying so.

The sharper question underneath it is that **the model cannot tell a display signal from an
interaction one**, and #133 needs exactly that split. The slider's five are not one kind of thing:
`busy_change` (a client indicator) and `value` (server-written, feeding adopt/rollback, with no DOM
home of its own) are machinery a morph-only client should never receive; `state`, `fill` and
`fillColor` are the pixels such a client exists to render. With the distinction named, the rule
becomes exact — display signals must live on a patchable node, interaction signals may live
anywhere and the plain form omits them — and without it, no rule about where signal slots may sit
can be.

And the constraint that makes it more than bookkeeping is **granularity**. A morph carries the whole
of the node it targets, so a display value falling back to a morph should sit on the smallest leaf
that contains it. On structure there is no target at all, so the fallback would have to climb to
some patchable ancestor — not a coarse morph but an unbounded one. `sliderText` is the shape that
gets this right (a rename repaints a `<strong>`); the head's own signals are the shape that does
not.

Deliberately not acted on here: a capability surface designed against no client is what #133 exists
to avoid. Recorded on the issue too.

For the one thing a canned attribute cannot cover — a card composing the signal into an expression
of its own, as the slider's action URL does — the renderer also answers `<slot>.signal`, the bare
name. Not a binding, so it does not compromise the plain form; a card that uses it is simply
relying on a signal existing.

### The slider is the shape that justifies all four

`tile` has one moving value. The slider has **four**, and they are the reason the kinds are
not optional: getting any one of them wrong re-renders the card and the other three buy nothing.

| slot | kind | why |
|---|---|---|
| `state` | `text` | the readout |
| `value` | `bind` | the range input's position — replaces a hand-rolled `data-signals="{ _val_<id>: … }"`, so there is one signal where there were two |
| `fill` | `style:--fh-fill` | the track fill, on the track's `<span>`; the transform emits its own `%` |
| `fillColor` | `style:background` | moves with a light's colour, on the same `<span>` |

**Both bind the `<span>`, not the wrapper.** `beer.min.js` repaints the slider fill on `input` by
rewriting the wrapper's whole `style.cssText`, and Datastar's style plugin keeps a
`MutationObserver` on the `style` attribute and re-applies its property when anything else writes
there. With the fill on the wrapper, as BeerCSS's `--_end`, every move of a drag was answered by the
server's last value snapping back. On the span, which BeerCSS never writes, the two never meet:
theme-beer points the span's `--_end` at the card's `--fh-fill` (ADR 0020).

The span's fill is the server's signal alone, so the drag gets its own paint: `data-on:input` on the
range input writes `$…__fill` (and, where the readout is a percent, `$…__state`) from
`evt.target.value`. It reads the event rather than the bound signal because `data-bind` listens for
`input` on the same element and the earlier-registered listener wins.

This is **optimistic**: the server's next value overwrites it, and a call HA rejects leaves the fill
where the thumb is. That is the drift `data-bind` already has on the thumb, kept consistent with it,
not a new one. `UiSmokeSuite`'s two mid-drag tests hold the mouse DOWN across the assertion, which
is the only window in which any of this is observable.

### Signal values are not held

`Session.holds` is `Map[Ix, Held]`, where `Held` carries a node's byte-slot values and a host's
shown list, and no signal values. A pull sends a candidate node's signal, as
computed now and with no comparison against what the client has, when a key the pull got names
one of that signal's own reads (a field key: that field's or the whole entity's; an entity key:
any field). Each signal's reads are fixed in the node's plan. Two are sent without a key naming
them: every signal of a member placed in this pull (its patch-form bytes carry no seed), and one
whose slot reads a fetch, which moves without a key. So a repeat is rare and cheaper to send than the per-session map and the per-signal compare
that would stop it; a signal reading its entity whole, or a transform mapping two inputs to one
output, may resend its value.

A signal frame lost in flight is owed again by the logs: a reconnect reads the keys from the number
the page did reach (ADR 0011), and they name the signals the frame carried.

What a fill or a repaint seeds still reaches the client as a frame entry: the morph re-applies a
seed only where its text changed, so a value that moved and came back would otherwise stay where
the missed frames left it. The walk returns those seeds beside its claims (`Traced.seeds`,
`HostContent.seeds`, `Addressed.seeds`); nothing keeps them.

A signal name is not node-scoped, so one value can reach the frame from two nodes: the frame is a
map keyed by name, so duplicates collapse.

`values` is optional because a patch can establish one half alone: a patch-form morph carries bytes
and says nothing about the signal values bound inside them, and a `Patch.Signals` frame is the mirror
image. So `Held` doubles as the delta a patch reports and the record a session keeps, with
`Held.merge` as the single rule for combining them — `applied` merges per node rather than
replacing, or each patch would forget the half it was silent about.

### `holds` means one thing for a session's whole life

The document renders document-form; the patch path renders patch-form. What `holds` records is the
patch form's inputs, its byte-slot values, which leave the signal slots out, so a page load and a
morph record the same thing for the same state.

So `Renderer.Traced` carries both: `html` (document form, to the browser) and per-node `own` (what
seeds `holds`), as `Painted(values, signals)` — a product, because a node has bytes *and* signals
and one render establishes both.

The cost is a second `tpl.execute` on the same compiled template, and only that. It is paid exactly
where there is an `own` to fingerprint — a node with its own rendering whose slots carry a signal —
because nothing else ever reads a patch form. Structure therefore renders once, and cannot do
otherwise: `Traced` has no `patch` field for it to render into.

Two things this deliberately does NOT do, both measured rather than assumed
(`benchmarks/RenderBench`, `pageSignals` against `page`):

- **It does not resolve the slots twice.** The forms differ in one step — a signal slot's value is
  withheld — so `resolveTemplate` runs once and `executeResolved` runs per form. Resolving per form
  meant re-running every transform and re-deriving every signal name to arrive at the same
  map and blank two entries in it, and that duplication, not the `execute`, was most of what a
  signal slot cost a first paint.
- **It does not re-derive the seed.** The `data-signals` values come off that same `Resolved`, so
  the seeded value and the painted value are one computation rather than two that agree.

Together those took the signal-slot premium on a 200-leaf page from ~2.5x a signal-free render to
~1.5x.

## Consequences

- A frame is not diffed against what this viewer holds, as bytes are: a node is a candidate
  because a field it reads moved, and each of its signals that reads a moved field is sent.
- **One frame per batch**, merged across every node it touched — not one per node. It goes **first**:
  a signal set before the element binding it is simply the value that element paints with when it
  arrives, and Datastar re-evaluates a binding on morph either way. That ordering is what makes a
  member *insert* correct, since its bytes are patch-form and carry no seed.
- **The cursor merges into it when nothing separates them.** `Patches.encode` merges adjacent
  `Patch.Signals` the way it merges adjacent morphs, and the cursor rides as a patch rather than an
  appended event — so a value tick is ONE `datastar-patch-signals` on the wire instead of a frame
  followed by a cursor frame. *Adjacent* is the whole rule, and it is what keeps the cursor honest:
  put an element patch between them and they stay two events, which echoing-as-ack requires
  (ADR 0011).
- **A departing node's signal is not sent, and not cleared.** A `Gone` is not a candidate, so
  nothing is emitted for a value that has left the DOM. Safe rather than merely cheap, because
  signals outlive the elements bound to them: if the member returns with the same value, its
  re-inserted (patch-form, seedless) element reads a store that is still correct. What leaks is one
  entry per departed member on each side, bounded by the dashboard — a set's candidates are static
  (ADR 0003).
- **One entity shown in N places is ONE signal**, because a name is scoped to the value rather than
  to the node showing it ([issue #134](https://github.com/perok/functional-home-assistant/issues/134)).
  The readability this was once thought to cost did not materialise: no name is minted, so the
  binding spells the entity out — `$_e.light.taklys.state` reads better in a frame log than
  `_c_16__fill`, not worse.
- **No `RenderCache` change at all**, and that is a consequence of what was left out (below): the
  cache only ever holds patch-form bytes, so there is one form per node and its key does not grow.
- `Dashboard.validate` rejects the two otherwise-silent mistakes: `signal` on a constant `literal`
  (nothing to patch), and a card declaring a signal slot whose template never places
  `{{{<slot>.bind}}}` (the patch form withholds the value and nothing puts it back).
- Applied to `EntityCard`'s `value` and, where the domain has a state glyph, its `icon`; to the
  `tapDisabled` reading of a service tap on an entity, as a `handler` signal; to the `service` of a
  `CallByState` tap, as a `handler` signal; to all four of the slider's moving slots; and to a
  LIVE `secondary` on every card that places one (tile, button, `sliderText`), which
  `slotMod.secondary` decides once — a literal, or a reading read once or on render, stays
  bytes. `label` stays a registry fact and never moves.

## What was deliberately left out

**A `?signals=false` switch.** It was designed and dropped. The rationale that motivated it —
"environments wanting minimal JS work" — does not survive contact with the page: the client is
already running Datastar, with `data-on`, `data-show`, `data-effect` and `data-init` evaluating in
the connection banner before a card renders. A few `data-text` bindings are noise against that.

The rationale that *does* hold is **protocol capability** — a device that implements
`datastar-patch-elements` but not an expression evaluator — and that is
[issue #133](https://github.com/perok/functional-home-assistant/issues/133), not this ADR. What
belongs here is the consequence for the design: it is why the PLAIN form stays reachable behind one
predicate (`Renderer.signalBind` answering `None`), and therefore why `SignalBind` is a
renderer-side enumeration rather than an attribute a card writes.

Leaving the switch out is also what keeps this change small, non-obviously: it was the only thing
that would have made the render key grow, because a plain-form viewer needs a different form out of
the same cache call.

**No-JS is a separate question and needs no mode.** It cannot be detected server-side, and the
document already carries every value inline in both forms. Suppressing the seed or binding for it
would buy nothing: they are unknown attributes to a browser with no Datastar — invisible, inert,
costing bytes and nothing else. A `?nojs` param that drops the stream and adds a meta-refresh is a
coherent feature; it is not this one.

**Moving the document walk onto the `RenderCache`** —
[issue #130](https://github.com/perok/functional-home-assistant/issues/130). Neither a page load
nor a repaint is cached today, so two simultaneous loaders each render the whole page and the first
live tick is cold. It composes with this design rather than fighting it: the walk would want the
patch form, and the patch form is the only thing the cache holds.
