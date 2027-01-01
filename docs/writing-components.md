# Writing your own components

This guide is for people who want to add a new kind of card to a dashboard.
For writing the dashboards themselves, see
[Writing dashboards](writing-dashboards.md).

You do not need to change any Scala. A component is a Pkl class. You write the
HTML, say which values it needs, and the server does the rest.

What you can count on:

- You need HTML and CSS, and slots for the values. Not how an update is sent, and
  not the HTML inside another card.
- Your card goes wherever ours do, and can hold ours.
- A card is made of what the server already knows: slots, readings, conditions,
  variables, sets and taps. A new kind of one of those is a request to us; a new
  card never is.

Often you need no HTML: see
[a card from parts](writing-dashboards.md#a-card-of-your-own-from-parts).

---

## The idea in one minute

A component has two halves.

**The card** is the HTML, with holes in it. It is written once and shared by
every copy of the card on the page.

**The node** is one copy of that card, with the holes filled in.

The holes are called **slots**. A slot can be a fixed piece of text, or it can
read a value from a Home Assistant entity and stay up to date.

Here is the smallest component that works:

```pkl
module mycards

import "@fh-dashboard/core/node.pkl" as nodeMod
import "@fh-dashboard/core/slot.pkl" as slotMod

const local message = slotMod.slot("message")

class Banner extends nodeMod.Node {
  card = "banner"
  cardDef = new nodeMod.CardDef {
    template = """
      <div class="banner">\(message)</div>
      """
  }
  hidden text: String
  slots {
    message.of(text)
  }
}

function banner(t: String): Banner = new Banner { text = t }
```

Four things are going on:

- `const local message = slotMod.slot("message")` names the slot, once. Every
  other place uses `message`, so a typo is a Pkl error at that line, in the
  editor too. Give it a name none of the card's own properties has: inside the
  class, a property of the same name wins.
- `card = "banner"` is the card's name. It has to be unique across every
  component module the site loads; two cards of one name fail the build, which
  says to rename one.
- `cardDef` is the shared half: the HTML, shared by every banner. `\(message)`
  writes the hole, `{{message}}`.
- `slots { message.of(text) }` is the per-copy half: what this particular
  banner says. A slot whose value is `null` is left out.

To let a dashboard set an option in a chain, add a builder that returns `this`:

```pkl
  function text(t: String): this = (this) { text = t }
```

`this` is the class it is called on, a card extending `Banner` included, so
`.columns(3)` and the card's own builders chain in any order.

The build holds the two halves to each other. A slot placed outside every
section, like `message` here, must be one the banner sets. Wrap anything
optional: `\(icon.ifSet("<i>\(icon)</i>"))` shows the icon only when this node
sets it, and `ifUnset` is the other half. `ifTrue`/`ifFalse` test a yes/no
value instead. Where one is the other's alternative, write both in one call:
`icon.ifSetElse("<i>\(icon)</i>", "<span>\(label)</span>")`, or `ifTrueElse`.
For a switch of your own card's, such as a size or a direction, declare the
slot with `slotMod.bool("flag")` instead of `slotMod.slot(…)`:
`flag.setIf(isDown)` sets it only while it holds, and the template reads it
with `flag.ifSet(…)`. Inside `class="…"`, put the separating space before a
section, never inside it: `"my-card \(flag.ifSet("my-card-down"))"`. A section
that does not show leaves a trailing space, which HTML ignores. A piece that is always there needs no section: set it as
finished text, `""` when there is nothing, as `historyReadings` sets `postfix`
to `" °C"`. And every slot you set must be placed somewhere in the template.

A value your card's own JavaScript does arithmetic on, such as a position or
a range end, is a `slotMod.number("pos")` slot. The build refuses a reading that
is not a number, and the value reaches your script as a number:
`\(pos.jsValue)` reads `180`, not `'180'`, so there is no `Number(…)` to write.
In the markup, `\(pos)` prints it as usual.

Inside a handler or any other Datastar expression (`data-on:*`, `data-effect`,
`data-text`, …), place a text slot as `\(label.jsValue)`, never `\(label)`:
the plain hole pastes the text into JavaScript, where a `'` in it breaks the
handler, so the build refuses it. A number or bool slot may sit there bare.

The `banner(...)` function at the bottom is just a friendlier way to write
`new Banner { text = "..." }`. Every shipped component has one.

### The card's outer element

Every card gets an outer element the library writes for you: it carries the
node's id (which live updates find it by) and its layout classes
(`.columns(3)`, `.hug()`). By default it is a `<div class="fh-cell">` around
your template, so the banner above is two elements. To make your own element
the outer one, say what it is instead of writing it in the template:

```pkl
cardDef = new nodeMod.CardDef {
  tag = "article"
  classes = "banner"
  attrs = #"data-on:click="$open = true""#
  template = "\(message)"
}
```

That renders `<article class="fh-cell banner" id="…" data-on:click="…">…</article>`,
and the template is only what goes inside it. `tag` is a plain element name,
`classes` the element's own classes, and `attrs` any other attributes —
except `id`, `class`, `style` and `data-signals`, which the library writes
itself; the build refuses those.

The outer element is the same for every use of a card, so a card definition
cannot branch on the node's own properties: `tag = if (href != null) "a" else
"button"` fails the build with "card 'banner' has 2 different cardDefs". When it depends on
something you know as you build the node — a link is an `<a>`, a press a
`<button>` — give each form its own card name and a definition of its own,
declared once at the top of your module, in `variants`, and pick both the name
and its definition from the same fact:

```pkl
variants = new Mapping { ["banner"] = plainDef; ["bannerLink"] = linkDef }
card = if (href != null) "bannerLink" else "banner"
cardDef = variants!![card]
```

Set `layoutCell = false` when the element must not be a layout box — a tab
inside a tab bar, which the bar lays out itself. It then has no `fh-cell`
class, and `.columns(n)`, `.fullWidth()`, `.hug()`, `.grow()`, `.stretch()` and `.stick(…)`
on such a card are a build error. `cellClass`, `cellClassWhen` and
`cellStyle` still work. A `cellClassWhen("x", …)` on a card whose `attrs`
already binds `data-class:x` is refused too: an element keeps only one of two.

## Using it

Import your module and use the card:

```pkl
import "components.pkl" as c
import "mycards.pkl" as mine

card = c.column(new {
  mine.banner("Hello")
})
```

There is nothing to register: the build finds each card on the nodes that use
it. A card class may also be written in the entry itself, as a `local class`.

The editor lists it under *Add…* too, if the function says it returns a card.
Give it a name people will know it by:

```pkl
import "@fh-dashboard/core/editor.pkl" as editor

/// A line over the whole page.
@editor.InEditor { title = "Banner" }
function banner(text: String): c.LayoutNode = …
```

The first paragraph of the comment stands beside the name. Without a title, the
function's own name is shown.

A function of yours that returns a tap is offered the same way, wherever a card
takes one. Give an argument that is a page's path the type `tapMod.PagePath`,
and the form lists the pages:

```pkl
import "@fh-dashboard/core/tap.pkl" as tapMod

@editor.InEditor { title = "Ask, then go" }
function askedGo(question: String, page: tapMod.PagePath): tapMod.TapAction = …
```

If your card should follow the workspace's `defaults` (set in its
`components.pkl`), have your function take them: `mine.banner("Hello",
c.defaults)`. Pkl has no way for a card to see them otherwise, which is also
why the shipped cards are handed them by `c`. Your own defaults are just your
function's parameters.

---

## Filling holes with live values

A fixed string is fine for a title. Most cards want a value from an entity.

```pkl
import "@fh-dashboard/core/slot.pkl" as slotMod

hidden entity: hass.Entity

slots {
  message.of(entity.state)
}
```

A reading shows the entity's state, after running its `steps` on it in order.
`new slotMod.Reading {}` names no entity, and reads the card's own. `core/simple.pkl` has
readings that need no expression engine — `simpleMod.attr("battery")`,
`simpleMod.attr("temperature").withUnit()` (the attribute with its unit),
`simpleMod.duration(60)` — and, for a yes/no slot, a condition such as
`door.state.eq("on")` fills one directly. Either may read another
entity than the card's: start from that one, `phone.state` or
`phone.live("battery")`, or name it, `simpleMod.duration(60).of(timer.entity_id)`.

For anything more, a step is a small expression (CEL) over `value`, what the
step before it gave: the state, on a plain reading. To read more of the entity,
read the whole of it, as `slotMod.celReading` does, and write `value.state` and
`value.attr`:

```pkl
steps { simpleMod.cel("value + ' °C'") }
slotMod.celReading("value.attr[?'friendly_name'].orValue('')")
slotMod.celReading("value.state == 'on' ? 'Running' : 'Idle'")
```

It is checked when the dashboard is built, names and types both, so
`value.state + 1` fails there rather than on the page. What it gives back must be
something a card can show: text, a number or a true/false. A list or a map
fails the build; `str(…)` turns one into text.

A whole-entity reading wakes the card only when a field it names moves, if it
names them by a fixed key: `value.state`, `value.attr.k`, `value.attr[?'k']`, `value.attr['k']` or
`'k' in value.attr`.
Pass `value` on whole, or read `value.attr` as a map or by a computed key, and
the card wakes on any change to the entity.

### How often should it be read?

A reading of an entity says when it is read, in its `source`:
`(entity.state) { source { reads = "once" } }`.

| `reads` | What it means | Use it for |
|---|---|---|
| not set (default) | Read every time, and a change to the entity redraws the card | A temperature, a state readout |
| `onRender` | Read every time, but changes do not redraw anything | A friendly name, a unit |
| `once` | Read one time and reused forever | Something that depends on *which* entity this is, not on its state |

The rule of thumb: if the value can change and you want to see it change,
leave `reads` out. If it can change but nobody needs to watch it, use `onRender` — it costs
nothing. Use `once` only for things that genuinely cannot move, like a service
name worked out from the entity's domain. A renamed entity will not update a
`once` value until the whole dashboard rebuilds.

### Values that change a lot

If a value changes often, redrawing the whole card each time is wasteful. Mark
the slot as a **signal** instead, and only that one value is sent:

```pkl
(temperature) {
  value = entity.state
  signal = slotMod.asText
}
```

Then place both the value and its binding in the template:

```pkl
<span \(temperature.bind)>\(temperature)</span>
```

The `\(temperature)` part is what a browser sees on first load. The
`\(temperature.bind)` part is what keeps it fresh afterwards. You need both,
and the build refuses the binding inside `temperature.ifTrue(…)`: a signal
slot's value is blank between redraws, so that section would vanish with the
binding that refills it. `ifSet` is safe.

Your card's own JavaScript can write a signal slot too, such as a drag that
paints the fill before the device answers: `fill.assign("'40%'")` is
`$<its signal> = '40%'`. Wrap every write in `fill.ifSignal(…)`, which keeps it
out of a node where `fill` is not a signal; the build refuses one outside it.
Put a separator inside that section, the opposite of the class rule above,
because a leftover `a, ` is broken JavaScript:
`"a = 1" + fill.ifSignal(", " + fill.assign(js))`.

### Reading an entity's history

An expression can also read what a sensor (`hass.SensorEntity`) has recorded,
by a name you give it:

```pkl
import "@fh-dashboard/providers.pkl" as p

peak.of((entity.state) {
  steps {
    new simpleMod.Cel {
      src = "str(math.greatest(past.map(p, p[1])))"
      inputs = new Mapping { ["past"] = p.history.of(entity, p.history.raw(7.d)) }
    }
  }
})
```

`past` is a list of `[time, value]` pairs, oldest first: time in milliseconds,
value a number. `p.history.raw(…)` is every recorded reading, and HA deletes
those after `purge_keep_days` (10 by default).
`p.history.statistics(30.d, "hour")` is HA's hourly averages instead, kept for
good, one point per hour; add `.orRaw()` to read the recorded readings of a
sensor that has no statistics, or `past` is empty. Where such a sensor has more
readings than there are hours, you get their hourly averages.

It is fetched when the slot is read — when its entity changes, or when the
card is drawn — and kept a while (a 720th of the span for readings, at least
a minute; one period for statistics), so reading it on every change costs
nothing. It does not change on its own: nothing redraws a card because
new history was written. `past.filter(p, keep)`, `past.map(p, value)` and
`past.map(p, keep, value)` filter and map it; `has(value.attr.x)` asks whether
an attribute is there.

A card of your own that takes a window the way `c.history.chart` does takes
`p.HistoryWindow` and resolves it with `p.historyWindow(w)`: either a window,
or a function handed the providers, so its users need no import.

### Showing a viewer's choice

A node variable (a tab bar's `tab`, a chooser's `window`) can be read like an
entity. `v.value` is the viewer's value as text, and `v.valueIs(x)` is a
yes/no that holds while it is `x`:

```pkl
local window = c.variable("window")

slots {
  label.of(window.value)            // "24h", then "7d" once the viewer picks it
  isWeek.of(window.valueIs("7d"))   // a bool slot
}
```

Each viewer sees their own value, and a pick redraws the card for that viewer
alone. A node above the card, or around the island it is in, must declare the
variable, or the build fails.

Any slot may read one, a signal slot and `cellStyle` included, but for a plain
value slot of a card that holds other cards: that card is never drawn again, so
the build refuses it. To show a different branch per viewer, use `c.iff(v.valueIs(x))`; to show a different set of members, or the same ones
in another order, read it in the set (below); to give a slot a value only for
some viewers, read it in its `valueWhile`.

Who is looking is read the same way: an access rule, `c.access.admin` or
`c.access.users(…)`, goes wherever `v.valueIs(x)` does, and nothing has to
declare it.

The one exception is a class: `cellClassWhen` takes `v.valueIs(x)` on any card.
It is how a tab bar lights the open tab:

```pkl
myTab.cellClassWhen("fh-chosen", v.valueIs("1"))
```

The class is in the page as it loads, so it shows before any script runs, and
it follows a press at once, before the server has answered.

### A value only while something holds

`valueWhile` on a reading says when it has a value at all. Until then the value
is `""`, the expression does not run, and its history is not read:

```pkl
peak.of((entity.state) {
  valueWhile = entity.state.gt(0)
  steps {
    new simpleMod.Cel {
      src = "…"
      inputs = new Mapping { ["past"] = p.history.of(entity, p.history.raw(24.h)) }
    }
  }
})
```

It takes what `active` and `disabled` take: `true`/`false`, a condition
(`e.state.gt(…)`, `e.attrs.x.eq(…)`, `q.from(…).any()`), or a reading that is a
`bool` (`slotMod.expr("int(value.state) > 0")`). A condition is the fast choice, and
one that names no entity reads the slot's. A reading here can read history as
above, and so can one in a set's `where` or `orderBy` or in a `c.iff`, but not
through `p.history.chosen`: a decision asks for its history on every change, not
for one viewer's window, so the build refuses a window a viewer picks.
Your template decides what `""` looks like; the progress bar hides.

It can read a node variable too, `valueWhile = mode.valueIs("detail")`: the
slot then has a value for the viewers on `detail` and `""` for the rest, and its
history is read only for the first. A slot that reads a variable is for the
viewer alone, so it is not a signal, and the variable must be declared at or
above the node.

Such a decision is kept until an entity it reads changes, and the history's own
sensor is not one of them: a `where` over `size(past) > 0` alone keeps its first
answer. Add `.updateOnEntityChange()` to the history,
`p.history.of(sensor, p.history.raw(24.h)).updateOnEntityChange()`, and it is
decided again whenever `sensor` changes. A decision inside a hidden tab or
branch reads no history until it is shown.

---

## Making a card clickable

Set a tap on your node, fold its slots in, and place the click in the template:

```pkl
import "@fh-dashboard/core/tap.pkl" as tapMod

hidden tapAction: tapMod.TapAction?

slots {
  ...tapMod.tapSlots(tapAction)
}
```

```pkl
<button \(tapMod.tappable.ifSet(tapMod.pressAttrs))>
  \(label)
</button>
```

`tappable` is set while there is a tap, so with `tapAction = null` the button
does nothing.

That is the whole thing, a `c.view.popup(…)` tap included: the popup comes
along with the tap. You do not write any signal names, and you do not need
a `tapMod.busy.ifSet(…)` section around it — it brings its own, so you
place it whether or not this particular card guards its tap.

**Do not build the click yourself.** The slots carry more than the click: the
call the tap declares, which the server runs itself at every press, and what the
card shows of it. A lock's tile shows the lock's state, so its press says which
service it showed, and the server refuses it if the lock has moved since. A card
that leaves the slots out has a button the server refuses.

`pressAttrs` also disables the control while the tap would be refused (its
entity is unavailable, say), which is for a `<button>` or other form control. On
an element that cannot be disabled, write
`\(tapMod.tappable.ifSet(tapMod.clickAttr))\(tapMod.guard)` and put
`\(tapMod.refusedNow("fh-disabled"))` in its `class`, as the tile does.

It gives you everything a working control needs:

- a second click is ignored while the first is still in flight
- the control dims while it waits
- if the action is refused, the control gets a red outline and a message
- the outline clears the next time you press it
- if Home Assistant takes longer than 10 seconds, the control is usable again
  and a message says it is still working; should the action fail after that, a
  message says so and stays until it is tapped

If the tap is not a guarded one, only the click is left and your card renders
as if none of this existed.

**One exception.** If your card has an icon and you want it to spin during a
slow action, you place that yourself, in the icon's `class` (`glyph` being your
icon's slot):

```pkl
\(tapMod.busyVisual.ifSet(glyph.ifTrue(" " + tapMod.busyShapeClass)))
```

The spinner is separate because its class name comes from the theme, and only
your template knows which element holds the icon.

### Posting a value with the press

A slider or a colour wheel sends a value only the page knows: where the drag
ended. Say what the press posts, under a name and with the page expression that
gives it, once for the card:

```pkl
const local dragged: slotMod.PostedRead =
  new { key = "drag"; type = "int"; js = "Number($\(slotMod.kept("drag")))" }
```

`drag` here is a value your card keeps in the page: your markup writes it, and the
server never sees it move. Say where it starts, on an element that comes before
anything that reads it:

```pkl
<input type="range" \(slotMod.keeps(Map("drag", "0"))) data-bind="\(slotMod.kept("drag"))">
```

It starts there every time the card appears, so a card that was in a closed popup
or on another page never shows what it was left at. Do not use Datastar's
`data-signals__ifmissing` for this: it keeps the old value, and the build refuses it.

Place the post in your template with it. `tapMod.post` writes the URL and the
body, so you never spell either:

```pkl
data-on:change="\(tapMod.refusalGuard)\(tapMod.post(tapMod.tapCall, List(dragged)))"
```

The tap says which of HA's fields the value fills, and may give it its own type:

```pkl
c.tap.call(dump.services.light.turn_on, lamp).posting("brightness", dragged)
c.tap.call(dump.services.light.turn_on, lamp).posting("hs_color", (dragged) { type = "list(real)" })
```

A card for other homes has no dump: it names the service itself,
`tapMod.call("light/turn_on", lamp)`.

The server reads the value as that type and refuses a press that posts anything
else. A value fixed at build time is not posted at all: it goes straight into the
call, in the service's `data` or as `.with("transition", 2)`.

A page can post anything, so keep the value to what the field takes. `postingChecked`
takes checks, and a value they refuse refuses the press before Home Assistant hears of
it: `.postingChecked("brightness", dragged, simpleMod.within(0, 255))`, or
`simpleMod.checkCel("value.size() == 2 && value[0] <= 360.0")` for a list.

### A press that gives something back

A provider has **commands** beside what it can be read for. The server does one once, at the press, and
what it gives back goes to the card that pressed. So far the only ones are the editor's, in
`providers/editor.pkl`, and they are an admin's alone. This asks for the text of a file:

```pkl
const local file: slotMod.PostedJson = new { key = "input"; js = "{file: 'site.pkl'}" }
const local read: slotMod.CallSlot = new {
  name = "read"
  declares = new slotMod.CommandCall { command = p.editor.`open`; input = file }
}
```

Put `read` in the card's `slots`, and press it from the template with
`tapMod.post(read, List(file))`. The answer is JSON text in the signal `tapMod.outputSig`. Set that to
`''` as you press, or a refused press leaves the answer before it. The library's own
`components/admin.pkl` is a whole card made this way.

---

## Cards that hold other cards

A container has a slot whose value is nodes, a **nodes slot**, where a
plain slot holds text. The default one is `children`, and a template that
places it needs nothing else:

```pkl
cardDef = new nodeMod.CardDef {
  template = """
    <div class="panel">\(slotMod.childrenSlot)</div>
    """
}
```

Anything the author puts in `children` is rendered and dropped in at
`{{{children}}}`. For a second place to put cards, declare a handle with
`slotMod.nodes("name")`, place it in the template, and fill it in `slots`:

```pkl
import "@fh-dashboard/components/base/button.pkl" as buttonMod

const local bottomSlot = slotMod.nodes("bottom")

class Panel extends nodeMod.Node {
  card = "panel"
  hidden bottom: Listing<buttonMod.Placed?> = new {}
  cardDef = new nodeMod.CardDef {
    template = "<div class=\"panel\">\(slotMod.childrenSlot)</div>\(bottomSlot)"
  }
  slots { bottomSlot.of(buttonMod.placed(bottom.toList())) }
}
```

`Placed` is what our own cards' places take, a card or a tap, and `placed` makes a
tap a pill. Use our names for yours, `start`, `end` and `bottom`, and keep it a
`Listing`, so an author can add to what your card puts there.

Our cards all follow the same rules, and yours fits beside them when it does too:

- When a card should be able to hold one more thing, give it a place rather than
  an option for that thing.
- What is in a place has its own tap. Keep places outside the element that has
  your card's tap, so a press on one is never also a press on the card.
- If your card is built round a control, make that control a card of its own, so
  it can stand in the `end` or `bottom` of any other.

Place each nodes slot exactly once, outside any `{{#…}}` section; the build
says so if you don't, and it names a slot a card lists but its template never
places. A nodes slot has no `.bind` or `.raw`: those belong to the plain
slots. A plain slot cannot share a nodes slot's name.

A nodes slot can hold a candidate set instead of cards you list:
`members.of(q.from(…).where(…).render(…))`, the chain as it is. The members
are placed straight into your card's root, which is why a set must be its
card's **whole** template (`template = members.toString()`; the root, a `ul`
if you set `tag = "ul"`, is the card's own, and `li` members are then valid
HTML). A set beside other content in the template is a build error. When it
sits among other content, put it in a `group` (`core/group.pkl`), a card that
is just such a slot: `groupMod.group("ul", "list", set)`. `.build()` on a set
is a `group` of its own.

When a card that holds a set is itself a member of another set, a change to
its own members re-sends that whole card. Put the inner set in a `group`
below the card's root if that card is large.

A set's `where` and `orderBy` may read a node variable, alone or mixed with state
in one condition: `.where(q.any(List(mode.valueIs("all"), q.stateProp.eq("on"))))`
keeps every member for a viewer on `all` and the lit ones for the rest, and each
viewer's list follows their own value. The variable must be declared at or above
the node holding the set. What is inside such a set depends on the viewer, so
a viewer's page holds only the members that viewer is shown.

A nodes slot can also hold a **choice**: one of several branches, picked live.
Over live state, for every viewer:

```pkl
branch.of(nodeMod.iff(c.isOn(lamp)).then(a).elif(c.isOn(fan)).then(b).`else`(x))
```

and over a node variable, for each viewer, with one key per value the viewer can
hold and `.otherwise(…)` for the rest (a key can hold several nodes as a
`Listing`, which sit in a row):

```pkl
panel.of(nodeMod.match(mode.value, new Mapping { ["heat"] = h; ["cool"] = k }).otherwise(off))
```

A chain can mix the two, one condition per branch, and each viewer gets the
first branch that holds for them (an `else` left empty shows nothing):

```pkl
branch.of(nodeMod.iff(mode.valueIs("away")).then(a).elif(c.isOn(lamp)).then(b))
```

or over an entity's state, the same for every viewer (a text reading that names
its entity, keys are the states):

```pkl
panel.of(nodeMod.match(thermostat.state, new Mapping { ["heat"] = h; ["cool"] = k }).otherwise(off))
```

Only the branch showing is rendered and kept live. A choice is patched into
your card's root, so it must be the card's whole template (`template =
"\(panel)"`); the build refuses one beside anything else. To put it among other
content, place a group holding it, which is a card of its own:
`panel.of(new Listing { groupMod.inner("div", "my-panel", nodeMod.match(…)) })`
(`core/group.pkl`; `groupMod.group` for one that is a layout cell). So a card
holds at most one choice or set; for two, give each its own group.

---

## Styling

Put your card's CSS on the card itself:

```pkl
cardDef = new nodeMod.CardDef {
  template = "..."
  css = """
    .banner { padding: 8px; background: var(--fh-surface); }
    """
}
```

Give the card's root our class for a surface, `classes = "fh-card my-banner"`, and
it looks like the others: background, corners and shadow, none of them when it
stands on another card.

Four rules keep your card working under any theme:

- Write **structure** — size, spacing, layout. Leave colours and fonts to the
  theme where you can.
- When you do need a colour, use the `--fh-*` variables, never a colour name
  from a CSS framework. Someone may be using a theme that never loaded it.
- Don't target a framework's own rules. If the default theme's framework breaks
  your card (a grey it paints, a height it pins), fix it in the theme's
  `styles`, where that framework is loaded, not in your card's CSS.
- Look at your card once under a bare theme: `theme = new themeMod.Theme {}` in
  `site.pkl`, with `import "@fh-dashboard/theme.pkl" as themeMod`. If it works
  there, it works under any.

All your cards' CSS is in one stylesheet for the whole site, whichever page they
are on. So name your classes for the card (`banner-title`, not `title`): two
cards that use one class name get each other's rules.

A theme may rename the `fh-` classes your template writes. It sees a class
written in the template text, and a class held in a slot made with
`slotMod.cssClass("size")` instead of `slotMod.slot(…)`. Use that for any slot
you place inside `class="…"`, and put a whole class name in it
(`size.of("fh-size-small")`), not a piece the template completes.

### A script for your card

When the card needs JavaScript of its own, such as a gesture, put it on the
card as `script`. Write it as the body of a setup that **returns how to undo
it**:

```pkl
cardDef = new nodeMod.CardDef {
  template = "..."
  script = """
    const down = (e) => { /* ... */ };
    document.addEventListener('pointerdown', down, true);
    return () => document.removeEventListener('pointerdown', down, true);
    """
}
```

The page runs it once, however often the card is redrawn. When you edit the
script, or the viewer moves to a dashboard without your card, the page calls
what it returned first, so the old copy stops before the new one starts and no
page needs a reload. Listen on `document` rather than on the card's own
elements: those are replaced under you as values change.

Each script belongs to one card. Two cards with the same script fail the build;
make the second one use the first card instead.

---

## A theme of your own

A theme is colours and CSS laid over every card. To change the default one, amend
it in a file of your own:

```pkl
// theme-mine.pkl
import "@fh-dashboard/theme-beer.pkl" as beer

theme = (beer.theme) {
  palette = "dusk"
  styles = super.styles + """

    .fh-card{border-radius:0}
    """
}
```

and use it in `site.pkl`: `theme = import("theme-mine.pkl").theme`. Your rules come
after everybody else's, so they win where they weigh the same.

- **Colours** are the `--fh-*` variables. Set them on `body`
  (`body{--fh-accent:#7d5260}`), where the default theme does: `--fh-surface` is a
  card, `--fh-page` what is behind it, `--fh-surface-alt` a button or a slider on
  a card, `--fh-accent` what is on. One change reaches every card.
- **Every card's surface is `.fh-card`.** Leave `.fh-card .fh-card` without one,
  or a card made of parts gets boxes in it.
- **The other `fh-` classes** a card promises to keep are listed at the top of
  `theme.pkl` in the library; so is how to start from nothing
  (`import "@fh-dashboard/theme.pkl" as themeMod`, `new themeMod.Theme {}`, which every
  card works under) or on another CSS
  framework. A class not on that list can go in an update.

## Escaping: two kinds of hole

- `\(name)` (`{{name}}`) escapes the value. Use this for anything a person
  typed or anything that came from Home Assistant.
- `name.raw` (`{{{name}}}`) does not escape. Use it only for values that are
  meant to be markup or code, such as a click expression, and
  declare that slot with `slotMod.textRaw("name")` instead of
  `slotMod.slot(…)`: the build refuses a plain slot in a raw hole, and a raw
  one in an escaped hole. A nodes slot is always placed this way.

A number or a yes/no value shows as text in either hole (`true` or `false`).
A history answer does not: give its reading the steps
`new simpleMod.JsonStage {}` then `new simpleMod.JsonTextStep {}` to place it
as JSON text, as `historyReadings` does. It is `{"points": […]}`, or
`{"error": …}` when the history could not be read.

When in doubt, use two braces.

---

## Things that will trip you up

These are real, and each one has cost somebody an afternoon.

**Keep every HTML attribute on one line.** You can break lines between tags
freely, but a line break *inside* an attribute value breaks it.

**Put parentheses around anything you amend.** This is a Pkl rule, not ours:

```pkl
(c.column) { id = "lights" }   // works
c.column { id = "lights" }     // parse error
```

**Never name a parameter after the property it sets.**

```pkl
function make(items: Listing) = new Thing { items = items }   // infinite loop
function make(xs: Listing)    = new Thing { items = xs }      // fine
```

In the first one, `items` on the right refers to the object's own `items`, not
to your parameter. Pkl recurses about ten thousand levels deep and the error
message points at the wrong place entirely.

**A name your file did not write is invisible in nested code.** A property your
file only inherits (from the module it amends) works at the top level and fails
inside `{ … }` with "Cannot find property", and the editor shows no error. Import
what you use (`import "components.pkl" as c`) rather than relying on an inherited
name.

**Some words are reserved**: `case`, `out`, `is`, `import`, `else`, `when`.
Pick another name rather than escaping them with backticks — backticks read
badly wherever the name is used.

---

## Checking your work

Put the card on a dashboard and save. The server builds it at once: a mistake
is shown in the editor, under the line at fault, and in the add-on's log, and the
page keeps its last working version until it is fixed. Then look at the page, in light and in dark, and on a
phone.

To share a card, share its file: whoever wants it copies it beside their
`site.pkl` and imports it.

Working on this repository instead? `sbt 'fh-dashboard-view/testOnly
*PklLibraryTestSuite'` runs the library's own Pkl tests in seconds.
