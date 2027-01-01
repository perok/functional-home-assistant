# Terminology

Words this project uses in a specific way. Plain-English definitions, so an ADR or a code comment
that says "the flip logs the host and its arriving key" is readable without archaeology.

Home Assistant's own vocabulary (entity, domain, service, area, device) is not repeated here — only
words we coined or bent.

---

## Authoring — what a dashboard is written out of

**Card** — a kind of component, named by a string (`"slider"`, `"tile"`). In Pkl it is a
class; the backend knows it as a template plus a list of slot names it expects.

**Node** — one placed instance of a card in a dashboard's layout tree. Nodes nest.

**Slot** — one named value a card's markup needs, filled per node. Either a **literal** (a constant
baked at build time) or a value read from a **source** (an entity's state, an attribute or the whole
entity, a fetch, a condition, the candidates present, or a CEL computed from nothing) with **steps**
run on it in order (`ValueExpr`). A step is CEL (the engine tier), the fast tier's (`Prefix`,
`Percent`, `Match`, …: static and total, each pinned to its CEL spelling where it has one and held
by tests of its own otherwise), or a **stage** the renderer runs (a chart, the theme's class swap).
The tier is each step's own form; nothing infers one from expression spelling.
"Slot" is the value; the template hole it fills has the same name. In Pkl a slot is a
`slotMod.Slot`: its name, its value (a literal or a **Reading**) and how the card binds it (`signal`,
`type`). A card names each one once, as a handle (`const local label = slotMod.slot("label")`), and
places it through the handle (`\(label)`, `label.bind`, `label.ifSet(…)`). That is a **template
slot**; a **cell slot** is placed by the renderer on the node's **cell** instead, keyed by the class
or the CSS custom property it sets (`cell.classes`, `cell.styles`; ADR 0008). A class lit by a
node variable (`cellClassWhen(cls, v.valueIs(x))`) is a cell slot too, written for the viewer in
the document form and bound to the variable's own signals (ADR 0033).

**Signal slot** — a slot whose value is pushed to the browser as a Datastar signal instead of being
baked into re-rendered HTML, so it can change without the card being re-rendered at all. ADR 0017.

**View** — a way a template reaches a slot besides its value, spelled `x.view`: `bind` (a signal
slot's binding), `has` (whether the node sets it), `jsValue` (the value as JavaScript), `signal`
(the signal's name, placed only inside `x.ifSignal(…)`, a section on it). A placed call has two of
its own, `callId` and `seen`. ADR 0017.

**Display signal** vs **interaction signal** — which of the two a signal is decides how it is NAMED,
so the distinction is load-bearing rather than descriptive. A *display* signal carries an entity's
value and is named by what it READS (`_e.<domain>.<object_id>.<transform>`), so every card showing
that value shares one signal and one frame entry; one that reads a variable names its declarer too,
and is that viewer's alone. An *interaction* signal is client state with no
server truth to share — a drag position, an optimistic selection, a busy indicator — and stays
scoped to the node that owns the control (`_<nodeId>__<slotName>`). Sharing an interaction signal
would let one card's gesture drive another card's readout. ADR 0017, ADR 0025.

**Subject entity** — the entity a card is "about", carried as the magic `entity_id` slot, always a
literal. Other slots on the same node read it unless they name an entity of their own: Pkl writes
it into each of them when it builds the wire, so nothing at runtime inherits it. A base component
has none unless the HA layer gives it one (`subject`).

**Its button** — a button that names no target: the card holding it fills it in from its
**subject entity**, and shows nothing where that entity cannot do it. Written through `c.its`
(`c.its.toggle`), against a **building block** that names its target (`c.tap.toggle(l)`). `c.its.percent`
and `c.its.level` are readings of a slider's own **axis**, which the slider fills in.
ADR 0015.

**Axis** — one value of an entity a slider can drive (`hass.Axis`): where it is read and written,
its range, step (of a drag, and of a press), unit, and when the entity is on it (`inUseWhen`). `Entity.mainAxis` is the one a
slider on the entity itself drives. A light's are its `brightness`, `colourTemp`
and `colour` groups (`l.axes`); each is also a main control, named by it. ADR 0013.

**Main control** — what a light's slider shows, one at a time: brightness, colour temperature or the
hue. HA's own name (`more-info-light.ts`), switched by `c.its.mainControl` through the node variable
`control`. Not HA's colour MODES, the formats a light accepts (`hs`, `color_temp`), which the main
controls are derived from.

**Reading** — a slot's value used as an INPUT (`slotMod.Reading`, the wire's `ValueExpr`): a source
and its steps with no binding yet, which the card it is handed to binds where it belongs. It reads
its entity (a read may name another), or the node's own inputs (`c.expr("on > 2")`), or
both. CEL in it reads `value`, what came before it: `value.state` and `value.attr` on a reading of
the whole entity, as `c.expr` is. `c.isOn(l)` and `l.state.isIn(states)` are
readings. The card says WHERE a value lands, and the reading says WHAT it reads. Hand a base
component a reading that names its entity, since a base card has no subject to fall back on.
What a reading means — typed reads, `null` as the one absent value, every step strict, how a
comparison picks its meaning, where a value leaves it — is ADR 0035, the value language; one
evaluator runs every reading, slot and condition alike.

**Condition** — the yes/no thing `c.iff` takes: any `slotMod.Expr` of a bool (the wire's
`ValueExpr`). The library's are in `core/predicate.pkl` — like a **Reading** a source and its steps,
without a reading's slot fields: `q.from(xs).where(…).any()`, `e.state.eq("on")` — and a
reading of a bool is one too, CEL included (`c.exprOf(e, "value.state == 'on'")`). `.and`, `.or` and `.not()`
combine any of them, a **Term** (a query's `q.stateProp.eq(…)`, about a candidate not yet known)
included. A boolean input takes one where it takes a reading. `c.iff` also takes a node variable at a value (`v.valueIs("30d")`),
which is a bool reading but not a condition there: it is a viewer's selection, so it is not shared
and never flips. The library
writes one of the fast tier's steps (ADR 0028) — a read and `Compare`, `Not`, `AllOf`/`AnyOf` over a
`List`, `Count` over a set's **present** ids, `First` over a list of ids — and the one evaluator
decides it as it fills a slot (ADR 0035); a build refuses one that is not a bool. So a slot can read one, which is how every boolean input (`active`,
`disabled`, `cellClassWhen`) takes one directly. The same thing guards a clause, picks a case of a
choice over state, and orders a set, true first under `asc`. An unnamed read in it reads the entity it is
about: the card's subject, or in a guard or an order term the member. It can
also be an input, a `bool` an author's CEL reads by name. An aggregate the build can settle is a plain `Boolean` instead.
ADR 0034.

**Base component** vs **HA component** — `components/base/` cards know nothing of Home Assistant:
they take strings, taps and readings, and import no `hass` module. An HA component is **thin**: a
subclass that holds an `entity` and assigns the base's inputs from it, declaring no card, template
or slot of its own, so it equals the base card built by hand with the same inputs. ADR 0015.

**Slot type** / **boolean slot** / **raw slot** — what a card reads a slot's value AS
(`Slot.type`), which names the hole it is placed in: `text` by default (`{{x}}`), `textRaw` for a
slot placed unescaped (`{{{x}}}`: a click handler, a chart's SVG), or `bool` for a slot its
template reads as on/off, as a section (a `disabled` ORed into `data-attr:disabled`, where the
string `"false"` would be truthy). A boolean slot is one whose type is `bool`, a raw slot one whose
type is `textRaw`. The CARD sets the type on the handle (`slotMod.bool(name)`,
`slotMod.textRaw(name)`), because a reading has no binding of its own; a `class:` binding (a live
cell class) is a bool by kind. A value placed in a `class` attribute is text with the theme's class
swap as its last step (`slotMod.cssClass(name)`, ADR 0020). Every source and step has a type,
checked in order (`ValueType`), and the build refuses a value, a literal included, whose last step
does not produce something its slot takes — text in a boolean slot, a fetch's series in any — and
a slot placed in a hole its type does not name. Text, a number, a bool and `dyn` become text at
the slot and nowhere else (ADR 0034).

**Value while** — a slot's `valueWhile`: a boolean input deciding whether the slot has a value at
all. While it does not hold the value is `""`, and the slot's steps and fetches are not run. It
may read a node variable, and is then the viewer's own, or a fetch. The slot reads it, not its
keys: one that came out the same moves nothing.
Not a **guard**, which is a tap's (ADR 0019), and not `c.iff`, which shows or hides a region's
content, a card's own part included.
ADR 0034.

**Live cell class** — a class on a node's cell while a reading holds
(`LayoutNode.cellClassWhen`). The renderer binds it on the root itself, so it works on any card and
no template places it. A button's `active` is one (`fh-active`).

**Live cell property** — a CSS custom property on a node's cell, set from a reading
and kept live (`LayoutNode.cellStyle`) — a live cell class's value-carrying twin, read by the
card's CSS through inheritance. Only `--…` names. `cellStyle` also takes a plain text, a fixed
property that is no slot. ADR 0034.

**Input** — a named value a node's or a slot's OWN expressions read as a typed CEL
variable (`inputs` in Pkl, each a `ValueExpr` in `wireInputs` on the wire): a literal, a **tally** — a
static candidate list and which of it is present, counted live (`.count()`, an `int`), the same
thing a condition's `Count` step counts, or uncounted (`.present()`, the ids as a
`list(string)`) — a **condition**, decided live, a **fetch**, its provider's answer read on demand,
or an **entity**, read whole (`kitchen.attr.brightness`).
Not a node variable: nobody chooses it, and nothing below the node sees it. ADR 0034.

**Build passes** — what turns a dashboard's JSON into `Dashboard.Validated`, once per evaluation,
named as a compiler names them:

- **decode** (a compiler's parse): JSON → `Dashboard`. A rule about one value is part of its type
  and fails here (`ChartStyle.Size`).
- **rewrite**: the slug is applied (`DashboardBuild.decode`).
- **lower**: sugar becomes the core form. Pkl does it before emitting: a live cell class or
  property is written as a slot.
- **bind**: each name a slot's CEL reads is connected to its definition, an input, and
  so to its type (`Component.bound`, a `BoundSlot`). Not a card's **binding** of a slot, which is
  where a value lands (`x.bind` in Pkl, `{{{x.bind}}}` in the template).
- **check**: the rules across fields and nodes (`validate`).
- **compile**: CEL against the names and types binding gave it; each card's template, once, theme
  classes applied (`Templates.card`), which check reads its names off and the renderer runs; and
  every expression beside its run, in the compiled tree the runtime walks (`Ready.Compile`,
  `Validated.ready`).

Bind and compile fix CEL's **environment**, the names and their types. The values are its
**activation**, computed on every render (`Evaluator.inputs`).

**Node variable** — a named choice a node DECLARES (`Component.vars`) and its descendants READ;
ADR 0033 lists its scoping rules in one place. The word is always two words: `Renderer` already calls a card's mustache context "vars", and a theme
calls CSS custom properties the same, so a bare "vars" in prose is ambiguous three ways.

Three words go with it, and they are not interchangeable:

- **Declarer** — the node whose `vars` a reference resolved to. Resolution is by NAME up the
  ancestor chain, so a node declaring nothing is transparent and the NEAREST declarer wins. The chain goes on
  through the islands around, from the `c.islands` each stands in; the declarer's island holds the value.
- **Reference** (`v.value`, a `Choice.Chosen`'s `by` as `p.history.chosen` writes it) — a read
  of one, as opposed to a value written down (`Choice.Fixed`). The distinction is the access story rather than a convenience:
  only a declared variable is writable, so a value written down has nowhere for a write to land.
- **Shadow** — a nested declaration of a name an ancestor also declares, winning for its own
  subtree and nothing else. What "one control over three charts, except this one" is made of. A
  declaration that is `notShadowed()` (the page's `popups`) has none: one below it fails the build.
- **Variable** vs **declaration** — a variable (`varMod.Variable`) is only the name, which a
  reader holds without knowing who declares it. A declaration (`varMod.Declaration`, an entry in
  `Component.vars`) is one node owning a value for that name, and holds the variable.

A variable is also a **source** (`Value.Var`, `v.value` in Pkl): a reading of the viewer's value,
which a leaf's value slot may show. A reading is decided where its most local source lives: once
per state version for every viewer when it reads only entities, fetches and literals, per viewer
when it reads a variable (ADR 0033).

What a variable holds, highest first:

- **Choice** — what the viewer picked: a write, a `v.` URL param, a link. Not `Choice[A]`, the
  model's value picked from cases by what `by` reads (ADR 0033).
- **Initial value** — what the declaration's **initial transform** gave this session: CEL over one
  whole entity as `value` (`Declaration.initialTransform`, `withInitialTransform` in Pkl), run ONCE as the
  page opens. Not a choice (no URL param) and not a flip (it never follows the entity). A slider's
  `opensOn` is one.
- **Default** — the value it holds before anybody chooses (`defaultingTo`), or **no value**
  (`startingEmpty`): a reading of it is `null` and a `match` over it shows its otherwise or nothing.

A declaration is a NAME, its default, whether a choice is mirrored into the URL, and an optional
initial transform — that is the whole of it. **There is no "allowed values" on the wire**, deliberately: what a variable may hold
is decided by whoever READS it (a chart's provider refuses a window it cannot parse), and a list
beside the declaration would be a second, weaker copy of that, free to disagree with the control
the author actually rendered. Where a closed set of values is the point, it lives in the Pkl that
emits the declaration and its control from one list.

**Cell** — a node's cell is its card's root element, which the library writes (`CardDef.tag`,
`classes`, `attrs`; a `div` by default) and the renderer fills with the node's id: the item the
layout sizes, the grid or flex item that `columns(n)`, `hug()` and `grow()` act on, marked
`.fh-cell`. It carries the layout classes (`fh-cols-3`, `fh-hug`, `fh-grow`, `fh-stick-top`, the
wire's `cell.layout`) and the node's cell slots (`cellClass`, `cellClassWhen`, `cellStyle`). A
`layoutCell = false` card's root is no layout box: it keeps its id and loses `.fh-cell` and the
layout classes. Layout is the library's job, not each card's. ADR 0008.

**Popup** — a node with an id (`c.view.popup("help", body)`, or one the library derives:
`moreinfo_light_kitchen`), shown while the page's `popups` variable holds that id. Any number of
taps may open it, each a choice of `popups` carrying the popup's node, and `entry.pkl` collects
every one into the page card's `popups`, a match over the variable with a case per id, so a popup
is a **case** like a tab panel and a node of the tree (**pick**, below). Equal content under one id
is one popup. One is on screen at a time; a close is a choice of none. ADR 0002, 0005.

**Tap / tap action** — what a click does, as a value rather than a string: a service call on a
**target** (an entity, an area, a floor or a query set), a viewer's choice of a node variable, a
navigation. A tap names its
own target and never borrows the card's subject entity, so one card may show an entity and act on
another. ADR 0016, 0023, 0024.

**Declared call** — what a press asks, as a value the build writes down (`CallDecl`), one kind
per call: a service call (`service`, its target keys and its `data` keys, each a value expression,
every entity read named), a **choice** (`SetVar`: a node variable and the value it chooses, or none
to clear it), a **command**, or a **sequence** of those, its steps (`tap.then(next)`, ADR 0019). A node places its calls by name (`tapMod.tapCall` is `tap`). The server
evaluates the declaration itself at the press; the page only names it. ADR 0023.

**Exclusion** — what a call's `exclude` leaves out of its target: ids under the target's own keys
(entity, area, floor), or a set that leaves out the members present at the press. HA subtracts it
when the call runs, so an excluded area stays excluded as it grows. It is not a set's `where`,
which decides who is in the set; an exclusion is a second set the call subtracts. ADR 0023.

**Call id** — a declared call's name on the wire, a hash of the declaration: equal calls share
one, and an edited call gets a new one. The route admits only an id its dashboard declares.

**Posted** — a value the press supplies (a drag's position), read by a `Posted(key, type)` source
in the call and decoded as its type: the one client input that reaches HA.

**Seen** — what the page last knew of the call a node places: each `service` or `data` field that
reads live state, and reads no fetch and no posted value. The build adds a `Handler` slot for
each; the press posts their values and the server refuses one that differs from its own. A later
step's are named with its place, `2.service`.
ADR 0016, 0023.

**Guard** — the attribute on a tappable element that refuses a second click while the first is still
in flight. The point of the busy machinery; the spinner is decoration. ADR 0019.

**Busy** — per CONTROL: a request is in flight *from this element*. What the guard, the spinner and
the disabled state read. About whether you may click, not about what is shown.

**Disabled while** — the states of a call's TARGET in which a press is meaningless
(`Call.disabledWhile`, plus `unavailable` for every service call), so every card that sends the call
refuses it alike. A card's OWN reason, such as a popup opener that carries no call, is its
`disabled` reading, ORed with the call's. About the entity's state, not about a request: that is
busy. The tap carries it as the `tapDisabled` slot.

**`fh-disabled`** — the ONE "you cannot use this" LOOK, whatever the reason: a tap in flight, or a
press its entity's state makes meaningless. Classes name what the view looks like, not why.
`fh-loading` and the spinner are the in-flight look on top of it; `fh-error` is the server having
refused a press (a REFUSAL is always that after-the-fact answer, never the before-the-press state).

**Pending / committed** — per SELECTION GROUP, and a different fact from busy: **pending** is the
value this client has ASKED for, **committed** is the value the server says is in effect. A control
shows the pending one while there is one and the committed one otherwise, so an optimistic update
never has to be rolled back — nothing wrong was ever committed. Pending is client-written only, and
clears four ways: the committed value agrees, the server refused, a response came back that the
page cannot read (not 200), or the stream connects and its opening commits the variable, which moved
while it was away. A dead stream is not one: the ask waits for the reconnect. ADR 0025. A navigation is the same pair, on the
page's own variable `page_path`: a press asks for a page, and its receipt commits it (ADR 0002).

**View** — the values of the history variables (`.inHistory()`) a page shows, the open popup among
them. It is what one entry in the browser's history is for: a view chosen again goes back to its
entry. ADR 0005.

**Candidate set** — a card position that stands for "whichever entities currently match", with the
possible entities known at build time from the dump. ADR 0003.

**Clause** — inside a candidate set, one `when` branch carrying a complete node. A matched entity
gets the first clause whose condition holds; a clause with none always holds. On the wire a member
is a `Choice` of its node, and a clause is one of its cases, the clause's index the case's position:
`by` is a lone `when`, or `IndexOfTrue` over the list of them.

**Group** — a card whose template is its one nodes slot: an element (a tag, classes, a layout cell)
holding what fills it, and nothing beside it (`core/group.pkl`). A live fill, a set or a choice,
must be its card's whole template, because its card's root is its **host** (below); so a live fill
among other content goes in a group. `q.from(…).render(…).build()` is one, with `fh-group` among
its classes; a tab bar's panel, a slider's controls and a variable select's face are
`groupMod.inner` ones, with `layoutCell = false`. Not a pick (below), which decides a choice.

**Present** — a set's candidate ids whose guard holds now, a candidate with no guard always
(`Value.Present`, `pred.Tally` in Pkl). It is what a `List` of the candidates' reads filtered by
their guards would mean, kept as one source so a candidate is its id on the wire. A tally counts
it, `.present()` hands the ids to CEL, `first()` picks its leader, and a set call acts on it.
Its candidates are entities, or areas or floors (`of`, an `IdKind`); an area or a floor has no
state, so its guard names every entity it reads, and only those move it.

**Aggregate** — what a value reads of a whole candidate list: the ids **present** under it, or, for
`first()`, their leader (`Evaluator.Aggregate`). Equal ones are one, whatever each value then does
with the answer. Its owner holds it (the step, or a session where a guard or the order reads a
variable) and logs its key (`SourceKey.Aggregate`) only when the answer differs, so a light
ticking under a count wakes nothing. One reading a fetch at a viewer's window is
held by nobody: each value works it out. Not a rendered **set**, which has members, clauses and a limit of its own.

**Member** — one materialised entity inside a candidate set, or one row inside a grouped slider.
Members are addressable nodes in their own right, and so is every node below a member, under an id
below the member's. A set's member is its node's own root, placed straight into the set's card
root, so a `ul` of `li` members is valid HTML.

**Presence / order** — the two things about a set's membership that can move: whether an entity is in
it, and where it sits. Tracked separately because reordering re-sends nothing.

**Dump** — the generated Pkl file describing the live Home Assistant instance (every area, entity and
its attributes) as typed values, so `dump.entities.light_kitchen` dot-completes in an editor. Built
from a live fetch, never committed. ADR 0013.

**Defaults (`c.defaults`)** — what every card starts from: one `Defaults` object, grouped by card
family (`defaults.light.opensOn`), set in the workspace's own `components.pkl` and overridden on one
card by its builder. A card that reads one carries the whole object, handed over by `c`. Not a node
variable's **default** (below), which is per declaration and per page. ADR 0015.

**Role** — the part a sensor plays on a `c.progress` card beside the countdown or percentage the
card was given: `total`, `percent`, `phase`, `status`, or `ignore` for none. Found at build on the
given sensor's device by the names in `defaults.progress`, one sensor per role by rank; a tie at
the top chooses none. A name only narrows the shape a role requires. ADR 0013.

**Island** — a card that is self-contained: it and all in it can be swapped without touching what is
around it, so it is compiled on its own, with its own `access` and its own edits. It is what an author
writes under a key of a `c.islands`, and `site.pkl` itself, the **root island**, which is on every page
and has no key. Its **key** is its part of the URL where it stands; its **name** is what the whole site knows it by, the key unless it sets
one. An island that has a `c.islands` **holds** those in it. `Dashboard` in Scala, whose `slug` is the
name; older prose says "dashboard" for it. "Dashboard" is the product, never one of these in new
prose, and `/d/` stays. ADR 0002, 0021.

**Entry** — the Pkl module an island is (`entry.pkl`), amended in place or from a file. ADR 0021.

**Draft** — the site as it would be with one author's unsaved text (`Draft`), shown in the preview of
the editor page it was typed in and nowhere else. Not a **pushed** island, which is served to whoever
the site admits. ADR 0037.

---

## Card structure — what a card's markup holds

**Template** — the whole card's markup, holes included. There is one per card.

**Chrome** — the browser's (`ChromeColors`): the UI the *device* paints around our page, the URL
bar, an installed app's status bar and splash. Not ours, and made of one colour per scheme, which
we can only ask for (`<meta name="theme-color">`, the manifest's themeable members). ADR 0014.
What we draw around every page is the site's own card, often **the frame card**.

The vendor is a third thing again, and the reason the sentence "Chrome ignores the chrome colour
in an installed app" needs writing out rather than shortening.

**The frame card** (`c.frame`, `components/base/frame.pkl`) — bars at the screen's edges round a
site's pages: a column at least the screen's height holding a `header`, `<main>`, where the author puts
the site's `c.islands`, and a `nav`, the bars outside `<main>`'s padding. An ordinary card. Always "the
frame card": a bare *frame* is a store's or a stream's batch (below). ADR 0002.

**Part** — a card used on another card's surface (`c.card(new { … })`), where it draws none of its
own. Any card can be one; `c.icon`, `c.label` and `c.title` have no surface to begin with. ADR 0015.

**Place** — a named spot in a card an author can put more in: `start`, `end`, `bottom`. A hidden
`Listing` of cards, taps and `c.its` items, which the card shows through a nodes slot. ADR 0015.

**Nodes slot** — a slot whose value is nodes, where a value slot's is a reading or a literal. A card
module declares the handle (`const local bottomSlot = slotMod.nodes("bottom")`), its template
places it as a raw hole, `\(bottomSlot)` printing `{{{bottom}}}`, once and outside every section,
and each node fills it (`slots { bottomSlot.of(nodes) }`). The handle is a `NodesSlot`, which has
only what its kind needs, so `bottomSlot.bind` is a Pkl error at the line. A value slot and a nodes
slot share one namespace, as a template's names do, and one wire map, `slots`, each entry
carrying its `kind`.

**Fill** — what a nodes slot holds on one node: nodes written down (`Fill.Nodes` with a fixed
choice), a choice (`Fill.Nodes` with a `Chosen`, decided by a **pick**) or a set (`Fill.Set`). A
node's fills are the nodes slots it sets, and the card's own list of them is `WireCard.regions`.

**Region** — a nodes slot, in the words the runtime and the ids still use (`c_1_head_0`, the
`regions` of a wire card, which lists each nodes slot's name).

`children` is the default nodes slot (`slotMod.childrenSlot`). `Grid { children { … } }` is the
sugar for filling it, and a card whose template places `{{{children}}}` needs nothing in its
`slots` for it. Every other nodes slot is named in the card's `slots` and filled there.

**Leaf card** — a card with no nodes slot. Its template *is* what a live patch renders, so a leaf is
the only kind of node a patch ever targets.

**Structural card** — a card with a nodes slot. Its element contains what it holds, so a patch aimed at
it would carry that content back with it — which is why **structure is not a patch target** (but
where it has raised, ADR 0012). A structural card therefore has only what it holds to show: a live
slot on one is a build error *unless the value travels as a signal*, which never becomes bytes in the
element. ADR 0012, ADR 0017.

A card wanting its OWN markup to move puts that markup in a nodes slot, as a node — a slider's head is
a leaf card beside the rows for exactly this reason. So the guarantee needs no rule to police it:
every hole in a template is filled by a node with an id of its own, and a patch at one node can
never reach another's content.

**Host** — the element a choice's case or a set's members are filled through: the root of the node
whose nodes slot the live fill is, that slot being its card's whole template (`Renderer.hostId`).
The word the runtime uses, not the author's; not to be confused with a **region**, which is the
declaration.

**Pick** — deciding a nodes slot's choice: its `by` is read once and its case looked up, else the
otherwise, else nothing (`Ready.Pick`, `PickGraph`). A `by` that is a node variable (a tab bar,
a `c.select`, an If over a variable, the page's `popups`, ADR 0033) is decided per viewer, a lookup of the
viewer's value (`Shared.viewing`, `PickGraph.decide`) that nothing keeps; one that
computes over a variable, alone or with state (an If chain mixing `valueIs` and a light), is a
**viewer pick**, the session's decision, kept in its `SessionDecisions`; any
other reads state alone and is the dashboard's, worked out by the slug's step for each frame that
dirties it, before the snapshot is published (`PickGraph.derive`; `validate` refuses one chosen
by a fetch). A kept pick holds its case (`Shared.Picked`), and its owner logs the pick's key
(`SourceKey.Pick`) only when the case comes out different, so a session fills its host only when
that key is logged after the session's numbers. Each case is a node
with the id a fixed node at its index of the slot would have, the otherwise after the cases, and
the index records which case holds each node below it. Inside a candidate set's clause, a pick is
that clause's: every clause of a member shares its nodes' ids, so the clause is part of the pick's
id (`<host>_k<clause>`), not of the cases'.

**Flip** — a pick changing which case is shown because *entity state* moved, not because a user
clicked. Over state alone it is server truth, so every viewer gets it; a viewer pick flips per
values, for the viewers whose case the change moves and no others. Only a pick shown before
and after flips: one inside a set member whose arrival or clause switch places it, or below
another pick that flips, is in that placement instead. ADR 0007.

**Page** — everything one path shows, from the root island in: never one island. **Page path**
(`PagePath`) — the keys under `/d/` that name it, one per level: `upstairs/bedroom`. `page_path` in an
expression is the path of the page an island is on, defaults filled in. ADR 0002.

**Page variable** — one of the two the session sets and no node declares, the same on every island
of a page (`Dashboard.PageVars`): `page_path`, and who is looking (`Access.Viewer`), which
only an access rule reads. A rule decides what may be opened as an island's `access`, and what is shown as a
condition. ADR 0023.

**Hole** — where the next island goes in the one around it: the node of the card `islands`
(`Renderer.holeNode`), in an element the server writes. What can stand in it, and which by default, is
the site's to know (`SitePaths.Hole`). Not a template's hole, a `{{name}}` in a card's markup. ADR 0002.

---

## Runtime — how a change reaches a browser

**Node id** — a node's address, derived from its position in the tree (`c_2_0`). Not authored. ADR
0022.

**Page card** — the card a part's tree hangs from (`core/page.pkl`): the node `root`, its `body` slot
the author's card `c` (in the root island, where every id starts `site_`, often the frame card) and its
`popups` slot the popup host, the node `popups`, which holds the match over the `popups` variable
the node `root` declares. Library-written, so `root` and `popups` are not an author's ids, nor
`popups` a variable below the page. A repaint morphs it whole. ADR 0002.

**Index** — what a renderer knows from the tree alone, built once when it is created: ids,
parents, each node's fetching slots, every member a candidate can be, and the **source index**
(`SourceIndex`): one map from a source key (an entity's field, an entity, a variable, a fetch) to the slots
that read it, each with where its card sits (in the tree, in one member, or alike in every member
of a set) and what it moves (the card's HTML, a signal, a host's nodes). The decision cache keeps
its own map of the decisions a key makes stale.
The second of three layers (build, index, decisions; the pipeline doc's §1a). Not the build's
**bind** pass, which runs before any renderer exists.

**Container** — what may be hidden: the page's root, which never is, and a pick's case, a popup
among them. Every node is in the innermost one holding it, and is shown while each container up its
chain is. A container is a node of the tree **index**: inside a renderer it is that node's `Ix` and
a viewer's open set (`PickGraph.chosen`) is a `BitSet` of them, the cases its values pick; the
page's root, in no pick, is never in it, so a walk over a screen's nodes adds it itself.

**Decisions** — what one state version decides: which members a set holds and in which clause,
which branch a state group shows, whether each `valueWhile` holds, what each aggregate answers. Read through that version's
**`Shared`**, which every viewer of it shares, and carried by the slug's step from snapshot to
snapshot (`Decided`), less what each frame dirties; the step works those out again itself before it
publishes, and logs what changed; readers only read. The pre-read, the walk and the paint agree
because they read one snapshot. A decision may read a fetch; it is then made in **rounds**: a
walk that lacks its answers reads it as not shown and walks again once they are answered, unless the
store has a **held answer**. One that
reads a variable is the session's (`Scope.Session`): made at its values and held by its owner
in its `SessionDecisions`, dropped by its owner when the store's log or its own names a key it
reads; a
viewer's open popup is one such, a lookup of its `popups`.

**Published snapshot** — the snapshot a slug's step made last (`LiveSlug.published`): the store
version, its log and its decisions. Every pull, page and press reads it, never a newer store
state.

**`Shared`** — one dashboard's state version for every viewer: the entity states and the
decisions made from them, carried from the snapshot before or written by the step. `viewing(viewer)` reads
it as one session's step (a `Viewer`: its values and its decisions); a decision that reads a
variable raises with none. A decision that reads one is a pick (a **viewer pick**) or a candidate
set whose guard or order does (a **viewer set**): each is the session's, a set at the values in
scope at its own node.

**`Viewing`** — one viewer's part of one send, beside the `Shared` it was read against: its slot
fetches' answers (at its node variables).

**Dirty** — a decision a change touches, found in the index from the changed entity. Its
owner drops it and works it out again from the one it held and the keys since, one way for both
owners: the step each of the dashboard's before it publishes, a session's owner its own where its
screen shows it.

**Plain tick** — a change that moves only what a node shows (a light from 40% to 50%): it dirties
no decision, or one that comes out the same.

**Fragment** — one node's own HTML, as opposed to the composed HTML a parent embeds. What gets sent.

**Patch** — one instruction to the browser: morph these bytes over that element, remove it, insert
before it.

**Send** — all that one step puts on a page's stream (`render/Send.scala`), always in one order: the
**signals** its HTML reads, the **HTML**, the **receipt** (the number the page echoes, and what a
choice commits). A pull, a fill, a repaint and a navigation are each one.

**Morph** — Datastar replacing an element's content in place, keeping focus, scroll and any DOM
state rather than swapping the node out.

**Source** — what can change a page: an HA entity, a session's node variable, a fetch. A
**source key** (`SourceKey`) names one: a **field key** (`SourceKey.Field`: an entity's state,
or one attribute) where the build knows which field a read takes, the **entity key** where it
does not, which also means the entity appeared or left; a read of the whole entity hears every
field, except a CEL over `value` that names only fixed fields (`value.attr.k`), which keys those.
A fetch's key is the fetch as the dashboard declares it (`SourceKey.Fetch`), logged by its
provider when an answer may have moved. A dashboard's **marker** (`SourceKey.Dashboard`) is logged
each time its renderer is installed, so a page echoing an older number repaints. A key is **open** when it holds a variable reference,
resolved at compile to its declaration (dashboard, declaring node, name) with the value left free;
a reader's values **close** it into what the source is asked (a fetch's `FetchRequest`). A key
with no reference is closed already. The **source index**
(`SourceIndex`, one per renderer) maps it to the slots that read it. A **derivation** is
anything computed from sources: a slot's value, a decision, a render, a host's keys.

**Source log** — `source key -> the number it last changed at`, latest wins. Blind to dashboards
and screens, and it holds no values: it says what changed, and a session works out what that owes
its own screen when it reads. A source every session shares is logged in the **store's**, written in
the same update as the values (`StoreState.log`) for the fields some live renderer reads
(`StoreState.watched`) and no others; a session's variables, and the fetches only it is answered, in
its **own** (`PagePart.log`), which goes with it. What an owner derives is logged the same way, by its owner: the step's picks
and `valueWhile`s in each snapshot's **derived log** (`Shared.derived`), at the store's numbers,
and a session's own in its own log.

**Number** — where a change stands in its owner's log. The store numbers the shared sources'
changes (its version, an HA frame each); a session numbers its own (a choice, a repaint, HA going
away, the opening of a session the server forgot). A send ends with both (`Reached`): the number of the store snapshot
it was rendered from, and the session's own.

**Dashboard step** — the one fiber per dashboard over the store's frames (`Renderer.step`): it
carries the decision cache to the new version and rings the doorbell when the frame changed a key
the dashboard reads. It renders, plans and sends nothing.

Home Assistant has a component called the recorder — the database behind charts. Here "recorder"
means only **HA's recorder**.

**Page stream** — a page's one SSE stream, for the page's life (`PageStream`). It carries the
page's session, and follows the doorbells and the access of the islands the session shows.

**Session** — one page's server-side record: its **parts**, the last Back it answered, its HA banner. Navigating to another page **starts its state over** on the
target, but for the outermost parts both are in (`Server.swap`); the session, its `conn` and its stream stay. The runtime docs say "per session" for what is one tab's, not
"per connection" or "per client": a session outlives its stream (linger) and is resumed by the
next one.

**Part** — what a session knows of one island its page shows (`PagePart`): which, how far it has
read, the values the viewer has chosen, what painted it. A session holds a list of them, outermost
first (the root, then the island each key of the path names), and a part's **place** in it
names its numbers in the cursor (`p0`). The queue and the stream are the page's. Not the value
language's `Part`, which is what a reading takes of an entity. ADR 0002, 0012.

**Viewer values** — a part's node-variable values, the viewer's choices over the initial values
with those of the islands around it that it reads laid over (`PagePart.values`): what a derivation reading a variable is worked out and kept per, so
sessions on equal values share one result.

**Key** — one thing a host shows: the `Ix` of its root, a set member's clause root or a pick's
case, so a clause switch is another key. A host's **decided keys** are what it must show now.

**Member key** — `SourceKey.Member`: logged by a set's owner when that member entered, left, moved
or switched clause. A pull takes the member out and places it before its current successor. When
more than half of what a set shows changed, its owner logs the **set key** (`SourceKey.Set`)
instead, and the host is filled.

**Byte-slot values** — a node's resolved byte-slot values (not its signal slots'): what its patch form
is rendered from (`Renderer.valuesOf`, ADR 0012).

**Position** — the last number a session processed: the version of the last snapshot it read. It
runs ahead of **sent**, the last number it put on its wire, when a processed change sent nothing.

**Cursor** — the numbers a client echoes on reconnect, the last ones it applied of each part, beside
the reload and patch hashes of the page's one head. Older than `sent`, a send was **lost**: what both logs name after it is sent again,
with nothing the session holds trusted for it (ADR 0011).

**Doorbell** — the single wake-up signal per dashboard: a ring count, which moves when a frame
changed a key the dashboard reads or a renderer swapped. Every connected session wakes on a ring
and pulls for itself, so a frame the dashboard reads none of wakes nobody. Coalescing is free —
two rings before anyone wakes are one wake. A session's **send gap** widens that: after a pull
that sent something, it waits the gap before pulling on the next ring.

**Pull** — a session computing its own updates: the keys both source logs name after its position,
through the source index, to what is on its own screen. A live tick, a variable's change and a
reconnect are the same call.

**Resume** — the reconnect path: given a cursor, work out what this client missed.

**Repaint** — giving up on deltas and re-sending the whole page. What happens when the session is
gone, its cursor is from before the page was painted, or the dashboard itself changed.

**Linger** — the grace period a session stays alive after its stream drops, so a reconnecting tab
resumes instead of starting over.

**Traced** — a render that also hands back what every node inside it now holds, so a caller that
rendered a whole subtree can record what it placed without walking it again.

---

## Build and packaging

**Package** — the authoring library and the dump, each published into Pkl's package cache under a
content hash, so a dashboard names an exact version. ADR 0010.

**Pin** — the recorded version of each package a workspace resolves against.

**Workspace** — a laptop checkout the `fh` CLI sets up, holding the dashboards and pinned packages
but no server.

**Snapshot (wire)** — a byte-for-byte recorded copy of a dashboard's evaluated JSON, so a refactor
that should change nothing can prove it. Distinct from the **visual snapshots**, which are PNG
baselines behind their own gate.

## History — what a chart is drawn from

Separate from the log/cursor vocabulary above, which is also about "history" in the sense of what a
session has already been sent. Nothing here interacts with the **log** or **position**.

**Series** — a numeric line: every point a provider answered, in time order (what draws it thins it), carrying no
unit and no name (those belong to the entity's live state, and a copy here could disagree with the
card beside it).

**Window** — what a history fetch reads over a span: `Raw`, the recorder's rows, or `Statistics` at
one period (`p.history.raw`/`p.history.statistics`, ADR 0031). The author picks; `1h`/`24h`/`7d`/`30d` are only more-info's
**presets**. Each window derives the **cache bucket** its answers key on, and only an author adds a
window, so viewers share.

**Bucket** — two unrelated uses, so say which. A **cache bucket** is "now" floored to a window's
step (its statistics period, or a 720th of a raw span), and is what makes a series expire by time
moving rather than by a timer; history's answer holds until it rolls. A **statistics bucket** is one pre-aggregated interval in HA's own
table.

**Fetch** — a question to a **provider**: its name, which of its fetches, and what that is asked, its
**input**, written down or chosen (`FetchTemplate`; closed, a `FetchRequest`). `history`'s of one entity over
one window, or what the `editor` says of why the text is not built. It **gives** a series or JSON (`Gives`).
A fetch slot shows one; an input reads one in CEL (`p.history.of(e, w)`).
Not a **query**, which is `query.pkl`'s `q.`: it picks CANDIDATES at build time, with presence and
order decided live, and reaches no network. Two words because the two get discussed side by side.

**Held answer** — the latest answer of a fetch some decision reads, in the store's state
(`StoreState.answers`), so the step decides from it without waiting. A page's first ask puts it there,
a roll replaces it while a page shows a reader of it, and otherwise drops it (ADR 0031).

**Fetch slot** — a slot whose value comes from a fetch rather than from live state. It is the
other half of `SlotShape`, opposite a state slot, and it has no `reads` and no signal: where a value
comes from and when it is read are not separate questions for one. Its one step, if any, is a
chart. Only a component author writes a fetch slot.

**Provider** — the named thing that answers a fetch, and the read counterpart of `ServiceCalls`. It is
declared as a value, apart from what runs, an `Instance` of it. `history`'s is shared by everyone;
`editor`, for what a viewer has unsaved in the editor, has one of each **session's own** (`Lives`): opened at its first question, closed by its own clock once it is
neither asked nor shown (ADR 0031). A provider FETCHES and answers with an **answer**; it has no
opinion about presentation and no way to express one. It owns the fetch's caching: expiring by a
**bucket** rolling works for recorder data because the past is immutable, and would be wrong for a
forecast or a camera.

**Command** — what a provider does once, at a press, where a fetch is asked again whenever the server
needs to: a kind of declared call (`CallDecl.Command`), with an input the page posts and an **output**
in the answer to that press, which the card that pressed reads as a signal. ADR 0031.

**Mount** — what a provider serves that is no value, pages or a socket, at an address
that lives as long as its instance, `/provider/<id>/` (`Mounts`): the editor's preview and its language
server. ADR 0031.

**Answer** — what a provider answers with: DATA plus a **version**, travelling together so a version
with no content cannot be written, and how long it **holds** (`Holds`), after which its key rolls. The version says AS OF WHEN this content became current, must be
non-decreasing, and doubles as the caching policy — a stable one is shared by every viewer, one that
moves every call is uncached by construction.

**Stage** — a step the renderer runs itself (`Step.Stage`): a fetch's stage (`Step.FetchStage`, a
closed set: `Chart`, which draws its answer as SVG), and `ThemeClasses`, the theme's class swap. A fetch slot with no chart passes the provider's
JSON through, which is the contract a third party writing their own chart library reads against. A fetch slot's default is derived from its
shape, the same rule `reads` follows, so the wire states which tier is in play rather than leaving a
reader to infer it.

**Ask** vs **read** — the same pair (a fetch and the stage applied to it) at two different times,
and the distinction is what lets a fetch parameter be per-viewer at all.

An **ask** (`SlotAsk`) is what a node statically declares: its parameters may still be
**references** to node variables. It is a property of the TREE, so a node holds its own, and the
static input set stays enumerable before the walk.

A **read** (`SlotRead`) is the same pair with every reference resolved — what this render actually
asked for, and what the render key and both caches carry — beside the source key it was closed
from, which the engine alone reads (`Rolls`). The pair rather than the fetch alone
because the two deduplicate at different levels: two cards charting one sensor over one window at
different sizes are ONE fetch and TWO drawings, so they share a version and must not share a cache
entry.

What a stage produces carries the provider's version unchanged, because a stage is a deterministic
function of an answer and has no version of its own. The runtime type holding that pair is
`Staged`, and the collection of them for one render is a `FetchSnapshot` — the fetch counterpart
of the `Map[String, EntityState]` the state half travels as. Both were called `Fragment`/
`Fragments`, which collided with the **fragment** defined above (a node's own HTML); the names
were fixed before any of this merged.
