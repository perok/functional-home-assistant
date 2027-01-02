# Writing dashboards

This guide is for people who write dashboards in Pkl. To add a new kind of
card, see [Writing your own components](writing-components.md).

What you can count on:

- You need card names, your own entities and `{ }`. No HTML or CSS.
- Any card goes in any row, column, tab, popup, set or place, and a function of
  your own that returns cards is as good as one of ours.
- When no card shows what you want, put parts on a [`c.card`](#a-card-of-your-own-from-parts).
  After that comes a card with HTML of its own.

Your dashboards live in one folder. With the add-on that is
`<ha config>/fh-dashboards/`:

```
fh-dashboards/
  site.pkl        # every page you serve: edit me
  components.pkl  # the cards your files import as `c`, with your defaults
  PklProject      # binds the @fh-dashboard and @fh-home names your files import
  .fh/         # written by the server on every start: don't edit
```

The card library (`@fh-dashboard`) and your entities (`@fh-home`) are
packages, not files here. The library comes with the add-on, so an upgrade
brings the new one without touching your files.

## Islands and pages

- **`site.pkl` is the one entrypoint.** Its `card` is what is on every page, and
  a `c.islands` in it is where your **islands** go. An island is
  a card with everything in it, under a key, and the key is its address:
  `["kitchen"]` is at `/d/kitchen`. Any other `*.pkl` beside `site.pkl` is an
  ordinary module — it becomes an island only when a key points at it:

  ```pkl
  card = (c.frame) {
    main = (c.islands) {
      default = "home"                             // what `/` shows
      islands {
        ["home"] { title = "Home"; card = ... }    // inline
        ["kitchen"] = import("kitchen.pkl")        // its own file
      }
    }
  }
  ```

  Being data, they can also be generated — a `for` over your floors gives you
  an island per floor.
  With no `default`, `/` shows the island keyed `dashboard`, else the first.

  `c.frame` puts bars at the screen's edges, if you want some (below). Any other
  card works too, and a site with a single page needs no islands:
  `card = c.grid(new { ... })`.
- **An island can hold islands of its own.** Put a `c.islands` among its cards,
  and what the address names next is shown there:

  ```pkl
  ["upstairs"] {
    card = c.column(new {
      c.title("Upstairs")                        // on all the pages below
      (c.islands) {
        default = "bedroom"
        islands {
          ["bedroom"] { card = ... }             // /d/upstairs/bedroom
          ["office"] = import("office.pkl")      // /d/upstairs/office
        }
      }
    })
  }
  ```

  A **page** is what one address shows, all its islands together. Going from the
  bedroom to the office changes only the room: what is around it stays as it is,
  the open tab included. `/d/upstairs` shows the `default`, or nothing in that
  place without one. The browser tab has the title of the innermost island.

  An island has one `c.islands` at most, and not inside a tab, an If, a set or a
  popup, where it could be hidden. The same island can stand in several places.
  Two different ones under one key, a `bathroom` on each floor, need a name to
  tell them apart: `["bathroom"] { name = "bathroom_up"; card = ... }`. The
  address stays `/d/upstairs/bathroom`.
- **`theme { palette = "dusk" }` in `site.pkl` recolours every page**, in
  light and dark. The palettes are `"fjord"` (grey-green teal, the default),
  `"ha"` (Home Assistant's blue), `"dusk"` (dusty blue), `"sage"` (muted green)
  and `"clay"` (terracotta); all but `"ha"` sit on warm greys. Single colours go
  by Home Assistant's names, on top of any palette:

  ```pkl
  theme {
    palette = "dusk"
    tokens { ["primary-color"] = "#7d5260" }       // light
    tokensDark { ["primary-color"] = "#efb8c8" }   // dark
  }
  ```

  Set both: a palette has its own colour for the dark, and keeps it otherwise.
  The names are the ones that change something, offered as you type; any other
  is refused.

  Only `site.pkl` sets a theme; every island wears it. The palettes belong to
  the default one. A theme of your own, `theme =
  import("theme-mine.pkl").theme`, replaces it and them
  ([writing one](writing-components.md#a-theme-of-your-own)).

  A slider's fill is a tint of the light's colour, so its label stays readable
  on a warm white lamp and on a deep blue one, and ends in a line of the colour
  itself, a thicker one for a group. `theme { sliderFill = "solid" }` fills it with the whole colour
  instead, the label outlined so it still reads.
- **A press vibrates the phone where it can**: a button, a tab, a link, a
  slider as a drag starts and again as it lets go. Nothing to set. In the
  Home Assistant app it is the app's own haptic, on iPhone too, and each
  person's "Vibrate" setting in their HA profile decides. In a browser only
  Android vibrates.
- **Pills and round icon buttons are larger on a touch screen**, 44 pixels
  against 32 under a mouse, so a finger hits them. The card they sit in keeps
  its height. A theme sets both sizes through `--fh-pill-size`.
- **With no connection the last page is still there.** Loading a page, or opening
  the installed app, shows the copy the device kept, with "Reconnecting to the
  dashboard… Showing 18:04." across it, and live values once the server answers.
  A page this device never opened shows the last one it did. It needs an HTTPS
  address. A theme with its own `offlineBanners` can show the age too: `stored`
  and `storedAt` in `@fh-dashboard/core/shell.pkl`.
- **`c.tap.navigate("kitchen")` goes to another page**, and
  `c.tap.navigate("upstairs/office")` to one further in. Put it on a
  button or a pill. The page changes in place: it never goes blank, and Back
  and Forward move between them the same way. A new tab loads the page as any
  link does.
  Its button is lit while that page is the one open; `.unlit()` after it
  leaves that out. Give the whole address, also from inside `upstairs`. One that is no page is an error, so
  removing an island tells you which buttons still lead to it.

  For a bar of them at the bottom of every page, give the `c.frame` in
  `site.pkl` a `nav`: the bar stays at the screen's bottom edge whether the
  page scrolls or not. Give each button an icon and `.vertical()`,
  which puts the icon above a smaller label, so four fit across a phone. The
  buttons share the bar's width equally; `.maxWidth("7rem")` on each stops
  them growing past that on a wide screen, and `.justify("center")` on the row
  centres the group:

  ```pkl
  card = (c.frame) {
    nav = c.row(new {
      c.button("Home", c.tap.navigate("home")).icon("mdi:home").vertical().maxWidth("7rem")
      c.button("Upstairs", c.tap.navigate("upstairs")).icon("mdi:home-floor-2").vertical().maxWidth("7rem")
    }).justify("center")

    main = (c.islands) {
      islands {
        for (path, dash in import*("*.dashboard.pkl")) {
          [path.replaceAll(".dashboard.pkl", "")] = dash
        }
      }
    }
  }
  ```

  The button of the page you are on is lit, and so is one to an island around
  it: at `/d/upstairs/office`, the one to `upstairs`. A pressed one lights the moment it
  is pressed, its icon spinning if the page takes a while. The bars stay as
  they are while the page between them changes: a popup opened from a bar stays
  open. `header` is the same at the top of the screen, and
  `navLabel = "Floors"` is what a screen reader calls the bar (`"Pages"` by
  default). The bars take any card: live ones, a popup's button, a choice.
  Whoever may open a page sees the bars, a public one's visitors too, so put
  nothing private in them then. To let an island fill
  the height the bars leave, end its card with `.grow()`;
  `.justify("end")` on a column then puts its cards at the bottom.

  The label is `.75rem`; `(c.button(…).vertical()) { verticalFontSize = ".875rem" }` changes it.
- **`c.tap.link("https://…")` opens a web page, or another app** (`mailto:`, `tel:`,
  `homeassistant://`), in a new tab.
- **`access` says who may open a page**, on the site for all of them and on an
  island for itself and what is inside it: `access = c.access.admin`,
  `c.access.users(…)`, `c.access.public`. Every island on the address that sets
  one must let the person in. The site's counts where none of them does.
- **`c.iff(c.access.admin)` shows a card to Home Assistant admins only**, and
  `c.iff(c.access.users(…))` to the people you name. `c.menu` is a button with a
  list under it, and a menu in a bar can have a link the rest do not see:

  ```pkl
  header = c.title("Our house").end(c.menu(new {
    c.button("Home", c.tap.navigate("home")).icon("mdi:home")
    c.iff(c.access.admin).then(c.button("Edit", c.tap.navigate("admin/edit")).icon("mdi:pencil"))
  }))
  ```

  A press in the list, or beside it, closes it. `.icon("mdi:dots-vertical")`
  changes the button, and `(c.menu(…)) { name = "Meny" }` what a screen reader
  calls it.

  `c.iff` hides and does not protect. What only an admin may open or press goes on an
  island with `access = c.access.admin`: a switch hidden on a
  page others may open can still be worked by someone who knows how.
- **`admin/edit` is the editor**, a page of the add-on's own, for admins. It is there
  while your site does not compile too, at `/d/admin/edit`. *Home* in its corner
  leads back to your start page. No island among your site's own can have the
  key `admin`.
- **Every edit hot-reloads**, including adding or removing an island:
  connected browsers repaint, no restart needed.
- **The editor can stand on a page of yours too**, with your bars around it:

  ```pkl
  amends "@fh-dashboard/entry.pkl"
  import "components.pkl" as c

  access = c.access.admin
  card = c.admin.editor
  ```

  It fills what the page has left. What you have written and not saved is still there when you go to
  another page and back, but not after a reload.
- **The editor previews what you have not saved**, once you click outside the text
  or, on a phone, go to another pane. Only you see it until you save. Its buttons
  do work your home. Text that does not compile leaves the preview as it was,
  with the error under its line. A page written inside `site.pkl` takes longer
  to show than one in a file of its own.
- **The editor takes over what another program saves** to the file you have open,
  when you come back to its window or pick a card. Unsaved text in the editor
  stays, and the first save then only says that the file was changed elsewhere.
  Save again to replace what the other program wrote.
- **The editor finds a card's line**: point at a card in its preview and press *go
  to line*. A card made in a loop, a list of entities or a function of yours
  leads to the line that has the loop, the list or the call; one the library
  makes, such as a popup's button, to the card around it.
- **The editor formats a file** as Pkl files are written, with *Format* or Shift+Alt+F. Undo takes
  it back.
- **The editor's form says what an option is for**, from the comment (`///`) over its function and
  the property it sets, and for a choice over its `typealias`. Cards of your own are told of the same way.
- **The editor's file list says which files are not used**, those that `site.pkl` does
  not read, and the ✕ on a file deletes it. It is kept in `.fh/deleted` in your
  dashboards' folder, so you can take it back.
- **The editor goes to where a name is written**: put the cursor on `c.entityCard` or
  `dump.entities.light_kitchen` and press F12 or *Definition*, or hold Ctrl (Cmd on a
  Mac) and click it. The links in the hint over a name go there too. That opens the library's own files too, and the list of what your home has.
  Those are for reading, and are listed under *Library* below your own.
- **The editor moves and removes a card**: press *Pick a card* and tap one in the preview.
  The text goes to its line, and what can be done to it is above the text; on a phone,
  press *Edit* under the preview to get there. ↑ and ↓ move it past the card before or after it in the text, with the comments
  right above it. *Around it* picks the row or column it is in. Nothing is saved
  until you save, and *Undo* takes a change back. A loop, a `when` and
  a `...` are passed as one. A card can be moved where it is written as an item
  of a list; where a loop or a function of yours makes it, the editor says so.
  *Remove* takes it out of the text, with the comments about it. *Move to…*
  takes it further: tap another card, and under the preview put it *After it*, or *Inside it* where
  that is a row, a column or another that holds cards. It stays in its file.
- **Change what a card shows without writing it**: press *Form* above the text, and
  pick a card. The form takes the text's place, and has a field for each thing the card is given, such as its entity or its name, and
  a change goes into the text at once. Below are the options you have set, whether as
  `.icon(…)` or in braces, each with a ✕ that takes it out, and *Add an option…* with those
  the card has. What you wrote in another way, as `title` or
  `"a" + b`, is shown and left to the text, and so are the options that take a condition, as
  `.disabled(…)`. An entity can be swapped for another however you wrote it: its field shows
  `stue` or `l.colourTemp` until you pick one. An icon is found by any part of its name or by
  what it shows (`beef`). Only `mdi:` icons are drawn, not those of a pack you added to Home
  Assistant, such as `hue:`. *Text* goes back, to the line.
  Where a card has no form, such as one in a loop, it says so there.
  A card that stands alone in a place, `.end(card)`, is picked as the card it is
  in; in a `new { … }` it is picked itself.
- **Add a card without writing it**: pick one in the preview, press *Add…*, choose
  a card and what it shows, and press *Add after it* or *Add inside it*. A row or a
  column is added empty; it is then the one picked, so add into it with *Add
  inside it*. Your own functions are listed too, if they say that they return a card
  or a list of cards: `function sections(f: hass.Floor): List<c.LayoutNode>`.
  Last come those you can only write in the text, such as `c.iff` and `c.tabs`. The list
  is there at once; after a change of your home, the library or those functions
  the status bar says *Refreshing cards…* until the new one is.
- An edit that does not compile changes nothing: every page stays as it was
  until the whole site compiles again, one broken island holding back edits to
  the others too. If you are an admin, your open pages say so, the editor shows why
  under the line at fault, and the add-on's log has the whole error.
- After a restart there is no earlier version to show, so an island that does
  not compile serves an error page naming the problem, and recovers when you fix it.
  Where Pkl itself stops at the mistake, a missing `card` or a wrong type, no page
  can be served until it is fixed, and `/` shows the error.
- A card that hits an error while the page is open says "Could not show this
  card". Press it to read the error. The rest of the page goes on, and the card
  comes back when it can be shown again.

## Your components

Every file imports the cards as `c`:

```pkl
import "components.pkl" as c
```

`components.pkl` is yours: the library's cards with your `defaults`, which every
card starts from. Set one there and it applies to every dashboard that imports
the file:

```pkl
amends "@fh-dashboard/components.pkl"

defaults {
  light { opensOn = List("colourTemp", "colour") }
}
```

Completion inside `defaults { }` lists what you can set. One card still
overrides a default with its own builder, e.g. `.opensOn(List())`.

`import "@fh-dashboard/components.pkl" as c` works too, and gets the library's
defaults instead of yours. A new workspace starts with `components.pkl`; an
older one does not, so create it with the lines above when you want
defaults.

Cards of your own go in a file beside it, `import "mycards.pkl" as my`, and are
used as `my.banner("Hello")` ([writing components](writing-components.md)).
`components.pkl` itself cannot hold them. To use a card somebody else wrote,
copy its file here and import it the same way.

The guide below uses two more names. Import them in a file that uses them:

```pkl
import "@fh-dashboard/query.pkl" as q      // sets, and conditions on their members
import "@fh-dashboard/hass.pkl"            // picks by kind: hass.lights(dump.areas.stue.all)
```

## Your entities

`import "@fh-home/dump.pkl" as dump` gives typed references to everything in
your Home Assistant: `dump.entities.<name>`, `dump.lights.<name>`,
`dump.areas.<name>`, `dump.floors.<name>`. It is generated from your live
entity registry, so there is no file to edit.

It also refreshes while running. When the registry changes (a device, entity,
area or floor is added, renamed or removed, or an integration is set up), the
dump is rebuilt, every dashboard that builds today is checked against it, and
only then is it swapped in. If the new dump *would* break a dashboard, the swap
is skipped and a warning is logged; fix the dashboard and refresh again from
the editor.

After a restart your pages start from the last dump, and what changed in the
meantime comes in the same way once Home Assistant itself has started.

A few things an entity reports change all the time: its own icon (a phone's
battery), and `min` and `max` on a sensor, where they are readings rather than
settings. Those are live. You can put one in a card,
`c.entityCard(e).secondary(e.min)`, and it follows Home Assistant, but you
cannot compare it in Pkl.

## Rows, columns and grids

```pkl
card = c.column(new {
  c.title("Kitchen")
  c.row(new {
    c.entityButton(dump.lights.tak)
    c.entityButton(dump.lights.benk)
  }).justify("center")
  for (l in hass.lights(dump.areas.kjokken.all)) { c.entitySlider(l) }
})
```

`c.row` puts cards side by side, `c.column` under each other, and `c.grid` on
12 columns, a card taking 4 of them unless `.columns(n)` or `.fullWidth()` says
otherwise. One card per line, no commas, and `for` and `when` work inside. What
changes the container comes after it: `.justify("center")`, `.grow()`.

To set something with no builder, amend the container in parentheses:
`(c.column(new { … })) { id = "lights" }`. The longer form,
`(c.column) { id = "lights"; children { … } }`, means the same.

## Adding to a card

Cards have named places for more:

| Place | Where | On |
|---|---|---|
| `start` | before the text | a title |
| `end` | beside the text | a title, an entity card, a slider |
| `bottom` | under the text, the card's full width | an entity card, a slider |

```pkl
c.entityCard(dump.entities.printer)
  .end(c.tap.toggle(dump.switches.printer))
  .bottom(c.bar.percent(dump.entities.sensor_printer_progress))
```

- Several go in a `new { … }`: `.end(new { c.its.toggle; c.stepper(heater) })`.
- In a card's braces a place is written `end { … }`, which does the same:
  `(c.title("Stue")) { align = "center"; end { c.tap.toggle(lamp) } }`.
- A place takes any card, and a tap, which shows as a round button.
- `c.its.toggle`, `c.its.colourWheel` and `c.its.mainControl` mean the card's own
  entity, so one line serves a whole list of lights. What the entity cannot do
  shows nothing.
- **`.end(x)` and `end { x }` add** to what the card has there already, and
  **`end = new Listing { x }`**, in braces, **replaces it**. A light's slider has the switch
  between brightness and colour in its `end`: the first two keep it, the last
  leaves it out, and `bottom { c.its.mainControl.style("buttons") }` then puts it
  under the slider instead. `c.domain.lock.controls(l)` has its buttons in its `bottom`.
- What is in a place is pressed by itself, and does not change what a tap on the
  card does. `c.toggle(l)` is an entity card with a switch in its `end`, where
  only the switch is pressed; `c.toggle(l).tapAction(c.tap.moreInfo(l))` gives
  the rest of the card a tap as well.

## A card of your own, from parts

`c.card` is a column on a card's surface. Put any cards on it:

```pkl
c.card(new {
  c.title("Heating")
    .start(c.icon("mdi:radiator").active(c.isOn(heater)))
    .end(c.tap.toggle(heater))
  c.label(c.exprOf(heater, "string(value.attr.temperature) + ' °C'"))
  c.entitySlider(lamp)
  c.entityCard(dump.sensors.stue_temp)
})
```

`.tapAction(…)` gives the whole card a tap, `c.tap.navigate("kitchen")` say. A
press on something in it that has a tap of its own, a button, a slider, an entity
card, does only that one's; `c.entityCard(e).tapAction(null)` leaves the press to
the card.

A card on another card draws no surface of its own, so all of them fit. A slider
and a button take a darker shade, so they still show. The small ones that are
made for this:

| Part | Shows |
|---|---|
| `c.title("…")` | a heading, with `start` and `end` |
| `c.label("…")` | a line of text |
| `c.icon("mdi:fan")` | an icon in its round seat; `.active(…)` lights it |
| `c.image("https://…/plan.svg")` | a picture from a link |
| `c.bar.percent(e)` | a progress bar |
| `c.button("…", tap)`, `c.pill(tap)` | something to press |
| `c.select(…)` | one of several values |
| `c.entitySwitch(e)` | an on/off switch alone, for an `end` |
| `c.thinSlider(e)` | a slider's track alone, for a `bottom` |
| `c.stepper(e)` | a minus and a plus around the number, for an `end` or a `bottom` |

Texts and icons can be read live ([below](#text-and-icons-that-follow-home-assistant)).
To use the same card for several rooms, make it a function:

```pkl
local function room(a) = c.card(new {
  c.title(a.area_name)
  for (l in hass.lights(a.all)) { c.entitySlider(l) }
})
```

## Showing whichever entities match

For a fixed list, spread it into a card's children. Every entity always
shows:

```pkl
c.column(new { ...dump.lights.all.map((l) -> c.entitySlider(l)) })
```

When which ones show should follow their state, use a set instead. This is
the default dashboard's: a slider for each light that is on, a plain card for
each one that is off:

```pkl
q.from(dump.lights.all)
  .caseOf(q.stateProp.eq("on"), c.entitySlider)
  .`else`(c.entityCard)
  .build()
```

- `q.from(list)` names the candidates. They are fixed when the dashboard
  builds; what follows Home Assistant live is which of them show, and in what
  order.
- `.where(…)` keeps only the ones matching. A condition on registry data, such
  as `q.prop("device_class")`, is settled when the dashboard builds; one on
  state is followed live. In a set, `c.state` is each member's own:
  `.where(c.state.isIn(List("open", "opening")))`. A condition can also be CEL,
  `.where(c.expr("value.state.startsWith('open')"))`, and `.orderBy(…)` and
  `c.iff(…)` take one too. It must be a yes/no: the build refuses one that gives
  text. The others are cheaper, so reach for CEL when they cannot say it.
- `.render(card)` gives every member the same card. `.caseOf(condition, card)`
  picks a card per member, the first match winning, and `` .`else`(card) ``
  takes the rest. A member matching no case is not shown, so `.caseOf(…)` with
  no `else` shows only the matching ones.
- The card can hold a `c.iff(…)` on another entity, which switches part of
  each member's card where a case switches all of it, so two independent
  conditions do not need four cases:

  ```pkl
  .render((t) -> c.column(new {
    c.entityCard(t)
    c.iff(dump.entities.binary_sensor_vindu.state.eq("on")).then(c.title("Window open"))
  }))
  ```
- `.orderBy(q.asc(q.prop("friendly_name")))` orders them and `.limit(n)` caps
  how many show.
- `.build()` ends the chain, once `.render(…)` or `.caseOf(…)` has said what the
  members look like. The result is a card like any other (a `group`
  holding the members), so `.fullWidth()` and `.cellClassWhen(…)` and the rest
  apply. Your own card whose whole template is one slot takes the chain
  without `.build()`: `members.of(q.from(…).render(…))`
  ([writing components](writing-components.md)).

When a member changes, only its own card is redrawn.

Any two conditions combine with `.and(…)`, `.or(…)` and `.not()`, whatever they
are about: `c.iff(lit.any().and(door.state.eq("on")))`, or
`.where(q.stateProp.eq("on").and(q.prop("area_id").eq("stue")))`. Compare a
number with `gt`, `gte`, `lt` and `lte`: `lit.count().gte(3)`. In a set,
`q.eq(q.stateProp, "on")` is another way to write `q.stateProp.eq("on")`.

## What every card takes

The same thing has the same name on every card that has it, as a method or in
the braces: `.icon("mdi:fan")` is `icon = "mdi:fan"`.

| | |
|---|---|
| `label` | its main text; an entity's own name if you set none |
| `value` | what it reads out: unless you say otherwise what Home Assistant's own card does, the entity's `reading` (`heat · 21.6 °C`, a light's `70 %`, a door's `closed`). Text, or [read live](#showing-an-attribute). On a slider, `c.its.level` is the number it sets, with its unit, and `c.its.percent` that as a percentage |
| `secondary` | a smaller line below the label, as text or read live |
| `icon` | an MDI name; if you set none, the one Home Assistant shows for the entity, which may follow its state (a door, a battery) |
| `active` | whether it is lit |
| `disabled` | whether it can be pressed |
| `tapAction` | what a press does |

`.value(null)` and `.icon(null)` leave that piece out. A slider holds the rows of
a group in `members`:

```pkl
(c.entitySlider(dump.lights.stue)) {
  members {
    for (l in dump.entities.light_stue.members) { c.entitySlider(l).value(c.its.percent).icon(null) }
  }
}
```

### Showing an attribute

An entity's `attrs` are the attributes Home Assistant documents for its kind,
offered as you type and kept up to date. They go wherever a card takes text, a
title included:

```pkl
local tv = dump.entities.media_player_tv
local heater = dump.climates.bath

c.entityCard(tv).secondary(tv.attrs.media_title)
c.entityCard(heater).value(heater.attrs.current_temperature.withUnit())   // 21.6 °C
```

- **`.withUnit()`** adds the unit, wherever Home Assistant keeps it for that
  attribute. A light's brightness and a player's volume become a percentage.
- **`.suffix(" W")`** and **`.prefix("~")`** add a text of your own to anything
  read: `c.attr("power").suffix(" W")`.
- **`c.attr("…")`** reads an attribute of the card's own entity by name: for one an
  integration adds itself, or in a set, where the entity has no name. Another
  entity's is `tv.live("…")`.
- **`reading`** is what the entity shows by itself, for another card to show too:
  `c.entityCard(lock).secondary(door.reading)`.
- **`c.state`** is the state of the card's own entity, `c.state.withUnit()` with its
  unit. Another entity's is `door.state`.
- **A text is the text itself**: `.value("media_title")` shows the words
  *media_title*, and so do `.secondary` and `.label`.

An attribute the entity does not have right now shows as nothing. To work with
the value, use `c.expr`, where it is `value.attr.media_title`.

A name misspelled after `attrs.` is flagged as you type, and so is one your light
cannot have when the dashboard is built. In `c.attr("…")` the card stays empty and
the add-on's log names it:
*a dashboard reads the attribute 'media_titel', which Home Assistant does not
document and none of these has now: media_player.tv*. An attribute Home Assistant
documents is never reported, even while the entity lacks it, and neither is one
your integration adds, as long as the entity has it.

## Text and icons that follow Home Assistant

A title, a label and a card's or a button's icon take fixed text or something
read live. `c.exprOf` names the entity it reads; on a card, `c.expr` reads the
card's own:

```pkl
c.title(c.exprOf(dump.entities.sensor_ute, "'Outside ' + value.state + ' °C'"))
(c.label(c.exprOf(dump.entities.vacuum_robot, "value.state"))) { tone = "dim" }
c.entityCard(dump.entities.fan_bad)
  .icon(c.expr("value.state == 'on' ? 'mdi:fan' : 'mdi:fan-off'"))
```

An icon read this way gives a name, as you would write it yourself: `mdi:fan`.

For one of several values, `c.value.valueWhen` takes the first whose condition
holds, else the last one given:

```pkl
local outside = dump.sensors.ute

c.entityCard(outside).icon(c.value.valueWhen(new {
  [c.state.gte(25)] = "mdi:weather-sunny-alert"
  [c.state.lt(0)] = "mdi:snowflake"
}, "mdi:thermometer"))
```

A condition is `eq`, `ne`, `gt`, `gte`, `lt`, `lte` or `isIn(List("open", "opening"))`
on something read (`c.state`, `door.state`, `heater.attrs.current_temperature`), before any `.withUnit()` or
`.suffix(…)`, or any other the dashboard has: `lit.any()`. Join two with `.and(…)`
and `.or(…)`. `c.iff(outside.live("humidity").gt(60))` takes one too.

## How far along something is

`c.progress(sensor)` shows how far along a washer, a printer, a car's charge or
a vacuum's run is, from its countdown or its percentage: the time left, what it
is doing, and a bar. The rest it finds beside that sensor on its device, by
their names in Home Assistant, and the device's name is the label.

```pkl
c.progress(dump.entities.sensor_washer_time_to_end)
c.progress(dump.entities.sensor_printer_print_progress).label("Printer")
// a car charging and climatising: one card each
c.progress(dump.entities.sensor_car_charging_time_left)
c.progress(dump.entities.sensor_car_remaining_climatisation_time)
```

- Give it the countdown (a sensor in minutes, hours or seconds) or the
  percentage. Any other sensor fails the build.
- The bar is a percentage, else the time left out of the programme's length,
  else the time left out of where it started, read from Home Assistant's
  history.
- When two sensors beside it could be the same part and nothing tells them
  apart, neither is picked; name that one by hand. The one sharing words with
  the sensor you gave wins, so a car's charging countdown finds "Charging
  state".
- Name a part by hand with `.percent(…)`, `.total(…)` or `.status(…)`.
- The bar and the time left show only while it runs: while the time left is
  above 0, or, from a percentage, while it is between 0 and 100. In between
  the card shows its name and status, and no history is read. A battery put on
  with `.percent(…)` always shows.
- To hide the whole card in between, wrap it in a `c.iff` on the same rule:
  `local p = c.progress(s)` and then `c.iff(p.running).then(p)`.

When nothing is found the card simply leaves that part out. If your
integration calls a part something the library does not know, teach the name
once in `components.pkl`; a name matches a sensor when all its words are in
the sensor's name:

```pkl
defaults {
  progress {
    status { "programme" }
    ignore { "service" }
  }
}
```

The sections are `total`, `percent`, `phase`, `status` and `ignore`, and yours
add to the shipped names. A name cannot make a total out of a sensor that is
not a duration. `idleStates { "off"; "idle" }` lists the status words that mean
it is not running, whatever the numbers say, for an appliance that shows its
programme's length before it starts.

A number that is no share of anything, on a ring from one end of its range to the
other, is `c.gauge(…)`:

```pkl
c.gauge(dump.entities.sensor_co2, 400, 2000)
  .colour(c.expr("num(value.state) > 1000.0 ? 'var(--fh-error)' : 'var(--fh-accent)'"))
```

The entity's value and name stand in the ring; set `middle` for cards of your
own there, and `.mark(…)` for a second number on the ring. It has no surface, so
put it in a `c.card(…)` for one.

## What a button can act on

A tap names its own target. `c.tap.lights.on/off/toggle` are the light
shortcuts, and `c.tap.call(service, target)` runs any service your Home Assistant
has. The dump names them all, so they are offered as you type, and a misspelled
one or a light service on a switch is refused when the dashboard builds:

```pkl
c.button("Living room off", c.tap.call(dump.services.light.turn_off, dump.areas.stue))
```

What goes with the call stands in the service's `data`, by the names Home Assistant
uses:

```pkl
c.button("Evening", c.tap.call(
  (dump.services.light.turn_on) { data { brightness_pct = 30; transition = 5 } }, lamp))
```

The fields and their options are offered as you type, and a misspelled one is
refused. A field can hold further fields:

```pkl
c.tap.run((dump.services.notify.mobile_app_phone) { data {
  message = "The door is open"
  data { tag = "door"; actions { new { action = "CLOSE"; title = "Close it" } } }
} })
```

For a field Home Assistant does not list, add `.with("name", value)` to the call.
Nothing checks that name.

Where a name is also a word of Pkl's, write it in backticks:
`` dump.services.`switch`.turn_on ``. A service the dump does not have yet is
named, `c.tap.call("my_thing/do", l)`: nothing checks that name as you type, but the log
warns when Home Assistant has no such service.

A service that acts on nothing named is run: `c.tap.run(dump.services.homeassistant.restart)`.

To be asked first, put the tap in a `c.tap.confirmPopup`. The button looks like
the tap's own would, and opens a question with that tap and a Cancel:

```pkl
c.button("Restart", c.tap.confirmPopup("Restart Home Assistant?", c.tap.run(dump.services.homeassistant.restart)))
```

One press can do several things, in order, with `.then`:

```pkl
c.button("All off", c.tap.lights.off(dump.areas.stue).then(c.tap.closePopup()))
c.button("Film", c.tap.activate(dump.scenes.film).then(view.choose("film")))
```

The next one starts when Home Assistant has done the one before it. If Home
Assistant refuses it, the rest are left out and you are told why. A slow one, as
a long script, is not waited for past 10 seconds. The button looks like its first
tap, and is busy until all are done. Going to a page or a link cannot be one of
them.

The target can be:

- **an entity**: `c.tap.lights.off(dump.lights.taklys)`
- **an area or a floor**: `c.tap.lights.off(dump.areas.stue)`. HA works out
  what is in it when you press, so a light added to the room later is
  included.
- **a set** from `q.from(…).where(…)`. The press acts on the members the set
  holds at that moment, in one call. A button that turns off only the lights
  that are on:

  ```pkl
  local lit = q.from(hass.lights(dump.areas.stue.all)).where(q.stateProp.eq("on"))
  c.button("Stue av", c.tap.lights.off(lit))
  ```

  If the set is empty when you press, nothing is called and the press still
  counts as done. Every possible member must be in the service's domain, so a
  `light/*` service cannot take a switch; use a `homeassistant/*` service to
  mix domains. A set that could never hold anything fails the build.

A room's lights off, lit while any is on, else on, in the section title's `end`:

```pkl
local lit = q.from(hass.lights(dump.areas.stue.all)).where(q.stateProp.eq("on"))
c.title("Stue").end(
  c.iff(lit.any())
    .then(c.pill(c.tap.lights.off(dump.areas.stue)).active(true))
    .`else`(c.pill(c.tap.lights.on(dump.areas.stue)))
)
```

The text sits at the left. `align = "center"` or `"right"` in the same braces
moves it, in a popup's title too; a centred one stays centred whatever sits
beside it. `divider = true` draws a line across the free space, up to the
buttons or the edge, on both sides of a centred text.

`.exclude(x)` leaves something out of the target, and takes the same kinds: an
entity, an area, a floor or a set. Turn off the whole loft except the bedroom:

```pkl
c.tap.lights.off(dump.floors.loft).exclude(dump.areas.soverom)
```

An excluded area or floor is worked out by Home Assistant at every press, so a
light added to the bedroom later stays on. An excluded **set** leaves out the
members it holds at the press, so a condition can decide: keep the kitchen
light on while the sun is down.

```pkl
c.tap.lights.off(dump.floors.loft)
  .exclude(q.from(List(dump.lights.kjokken)).where((e) -> dump.entities.sun_sun.state.eq("below_horizon")))
```

A set can hold areas or floors as well, one kind per set, so a room is left out
only while a condition holds, and Home Assistant still works out which lights
are in it at the press. A room has no state of its own, so the condition names
the entity it reads:

```pkl
local bedroomAtNight = q.from(List(dump.areas.soverom))
  .where((a) -> dump.entities.sun_sun.state.eq("below_horizon"))

c.tap.lights.off(dump.floors.loft).exclude(bedroomAtNight)
```

The same set can be a call's target (`c.tap.lights.off(bedroomAtNight)`), be
counted, or render a card per room while its condition holds.

Exclusions need Home Assistant 2026.11 or later; on an older one the press is
refused, with Home Assistant's message. Something to leave out needs something
to leave it out of: an `exclude` alone is not a target.

The server only runs the calls a dashboard declares, and only for someone who
can view that dashboard. A set can only ever reach the entities you listed
when you built it.

## Setting a number

`c.entitySlider(…)` sets whatever about an entity is a number. It takes the
range, the step and the unit from Home Assistant:

```pkl
c.entitySlider(dump.entities.input_number_guests) // a number, or a helper
c.entitySlider(dump.climates.bad)                 // the temperature it is set to
c.entitySlider(dump.entities.media_player_stue)   // the volume
c.entitySlider(dump.entities.cover_markise)       // how far open; a fan's speed too
```

`.min(…)` and `.max(…)` narrow the range. For another number of the same entity,
say which in `axis`: the attribute it is read from, the service that sets it and
that service's field.

```pkl
(c.entitySlider(dump.entities.cover_markise)) {
  axis {
    attr = "current_tilt_position"
    service = "cover/set_cover_tilt_position"
    key = "tilt_position"
  }
}
```

A thermostat's steps are never finer than half a degree. One that can only be
given a range to stay within has no single temperature to set, so a slider on
it is an error when the dashboard builds.

Two smaller controls set the same numbers, inside another card:

```pkl
c.entityCard(heater).end(c.stepper(heater))                       // − 21.5° +
c.entityCard(dump.entities.media_player_stue).bottom(new {
  c.thinSlider(dump.entities.media_player_stue)
  c.select(dump.entities.media_player_stue.sources).style("dropdown")
})
```

`c.stepper` is as wide as it needs to be in an `end`, and the card's width in a
`bottom`. Quick presses add up and are sent once, a moment after the last.
`.pressStep(5)` changes how much one press adds.

For a heater, `c.domain.climate.controls(h)` is the whole card: the room's temperature
and what the heater is doing, with the target and the mode under them. It turns
bluer the colder the room is and more orange the warmer, and is plain when the
heater is off:

```pkl
for (h in hass.climates(dump.floors.underetasje.all)) { c.domain.climate.controls(h) }
```

`c.domain.climate.thermostat(h)` is the same heater as a ring: filled to the target,
orange while heating and blue while cooling, with the room's temperature marked
on it, the target between a minus and a plus, and the mode below.

Any card can have a colour of its own that way: `.tint(…)` takes a CSS colour or
a reading of one, and `c.domain.climate.tint(h)` is the heater card's.

## Pictures

```pkl
c.image("https://example.org/plan.svg").label("The ground floor")
c.image("https://example.org/stua.jpg").ratio("16/9")

c.card(new { c.title("Stua"); c.entitySlider(lamp) }).background("https://example.org/stua.jpg")
```

`c.image` is as wide as its place. `.label(…)` says what it shows, for who
cannot see it and where it does not load. `.ratio(…)` crops it to a shape, and
keeps its place on the page while it loads.

`.background(…)` works on every card. The picture fills the card behind a coat
of the card's own colour (its `.tint(…)`, if it has one), light in a light theme
and dark in a dark one, so the text on it stays readable over any picture.
`.cellStyle("--fh-coat", "60%")` thins the coat from its 80 %, for a picture that
is calm where the text is.

The address is any link your browser can open, to a photo or an SVG. When you
open the dashboard over `https`, the picture must be `https` too. Home
Assistant's own pictures (a camera, album art) are behind its login, so a link to
one does not work yet.

## Choosing one of several values

`c.select(…)` shows a set of values and sets the one you press. Point it at
what has the values:

```pkl
c.select(dump.entities.select_robot_mode)        // a select entity
c.select(dump.entities.input_select_husmodus)    // a helper
c.select(dump.entities.media_player_stue.sources) // what a player plays from
c.select(dump.lights.stue.effects)               // a light's effects
c.select(dump.climates.bad.hvacModes)            // a climate's HVAC modes
c.select(dump.climates.bad.presets)              // its presets
c.select(dump.fans.vifte.presets)                // a fan's presets
```

Only what the entity actually has can be chosen: a climate that reports no
presets has no `presets`, so asking for them is an error in the editor, before
anything runs. `.options(List("eco", "comfort"))` shows a subset, in your
order, and `.style("dropdown")` or `.style("cycle")` changes the look from a
row of buttons.

## Choices each viewer makes

Some controls change what one viewer sees, not anything in Home Assistant: a
tab bar, the time window over a chart, which control a light's slider shows.
Each is a *variable*:

- **It is the viewer's own.** Two people on one dashboard each choose for
  themselves, and the choice is kept in the page's address, so a refresh or a
  bookmark keeps it.
- **Some cards come with one:** `(c.tabs) { tabs { … } }`, and a light's
  `c.entitySlider`, which switches between brightness, colour temperature and
  colour as far as the light has them. It opens on brightness;
  `c.entitySlider(l).opensOn(List(l.colourTemp, l.colour))` opens on the one
  the light is in. To make every slider do that, set it once in your
  `components.pkl`: `defaults { light { opensOn = List("colourTemp", "colour") } }`.
  `.opensOn(List())` puts one slider back on brightness.
- **A chooser** is a bar of buttons over the cards beneath it. Two come
  ready-made, each with the cards that follow it:

  ```pkl
  c.history.chooser(new { c.history.chart(s).fromChooser() })

  c.controlChooser(new {
    q.from(dump.lights.all).render((l) -> c.entitySlider(l).fromChooser()).build()
  })
  ```

  Press `7d` and every chart redraws at a week; press colour and every light
  shows its colour, or its brightness, greyed, if it has none.
  `.defaultingTo("7d")` picks where a chooser starts.

  A chart on an open page moves on by itself: over an hour, every minute; over a
  week of hourly averages, every hour.

  On its own, `c.history.chart(s)` draws the last 24 hours. `.window(…)` picks
  another window, from the providers (`import "@fh-dashboard/providers.pkl" as
  p`), or handed them with no import: `.window((p) -> p.history.raw(1.h))`.
  `p.history.raw(1.h)` is every recorded reading, and
  `p.history.statistics(7.d, "hour")` is HA's hourly averages, much quicker to
  load over a day or more. Only a sensor with a state class has averages; add
  `.orRaw()` to draw its readings when it has none, or the chart stays empty.
  Use averages for anything longer than a few hours: a busy sensor can record
  tens of thousands of readings a day, and `raw` sends every one to the browser.

  Point at a chart, or touch it, to read a value. `.zoomable()` also lets a
  viewer drag across it to zoom in, with a button to go back; it shows more
  detail over `raw` readings, but only enlarges averages. `.line("red")` and
  `.fill("…")` set this chart's colours in place of the theme's, and
  `.size(720, 200)` its proportions.

  The browser draws a chart, so the first one after a page load appears a
  moment after the rest. `.static()` makes a chart a plain picture the server
  draws, there from the start: it still follows time and a chooser, but there
  is no value to point at and nothing to zoom. A page with only such charts
  loads no chart library, which suits small charts and slow wall tablets.
- **A light group** works the same way: `c.entitySlider(group)` has its own
  switch, and rows that are `.fromChooser()` follow it instead of having one
  each.
- **Your own** is a chooser over a `c.select`, read by the cards below it. It
  starts on the first option:

  ```pkl
  local view = c.variable("view")

  c.chooser(c.select(view).options(List("simple", "detail")), new {
    c.iff(view.valueIs("detail")).then(c.history.chart(dump.sensors.ute)).`else`(c.title("Ute"))
  })
  ```

  To put the select somewhere other than above its cards, declare the
  variable on any card around both, `vars { view.defaultingTo("simple") }`,
  and place `c.select(view)` where you want it.
  `c.iff(view.valueIs(…))` shows its `then` at that value and its `else` at
  any other; with no `else` it shows nothing there.
  `c.iff(p).then(a).elif(q).then(b).`else`(x)` shows the first branch whose
  condition holds. A chain may mix `view.valueIs(…)` with conditions over live
  state, each viewer getting the first branch that holds for their own value:
  `c.iff(view.valueIs("detail")).then(a).elif(e.state.eq("on")).then(b)`.
  With no `else`, a viewer for whom none holds sees nothing there.
- **A set can follow the choice too.** A `where` or `orderBy` may read
  `view.valueIs(…)`, alone or with a condition on state:
  `.where(q.any(List(view.valueIs("all"), q.stateProp.eq("on"))))` shows
  every light to a viewer on `all` and only the lit ones to the rest, and a key
  built the same way gives each viewer their own order. Others on the page are
  not moved when one viewer changes their choice.
- **Any button can choose:** `c.button("Detail", view.choose("detail"))`, on a
  card at or below the one that declares `view`. `view.choose(null)` forgets
  the viewer's choice, so the variable is back where it started and leaves the
  address.
- **Islands inside see it too.** A choice declared around a `c.islands` can be read
  and made in the islands shown there, so one select in the header can steer the
  charts on every page, and it keeps its value as you go between them. Put
  the variable in a file they share, say `places.pkl`:

  ```pkl
  // places.pkl
  import "components.pkl" as c
  const period = c.variable("period")
  ```

  ```pkl
  // site.pkl
  import "places.pkl"

  card = (c.frame) {
    vars { places.period.defaultingTo("24h") }
    header = c.select(places.period).options(List("24h", "7d"))
    main = (c.islands) { islands { ["energy"] = import("energy.pkl") } }
  }
  ```

  ```pkl
  // energy.pkl
  import "places.pkl"

  card = c.history.chart(dump.sensors.power).window((p) -> p.history.chosen(places.period, p.history.presets))
  ```

  An island placed where nothing around it declares the variable is an error. So
  is one that stands in two places where different cards declare it: declare it
  around both, or give a copy of the island another `name`. At a value an island
  has no case for, it shows its `else`, or nothing. A choice declared in an
  island itself is forgotten when the viewer goes to another one.
- **The nearest declaration wins.** A card that declares the same name lower
  down makes a separate choice for its own part of the page.
- **In a set, each member chooses for itself.** A variable declared in the
  card a set renders is that member's own: every light in
  `q.from(dump.lights.all).render(c.entitySlider)` switches its own control.
  A member that leaves the set and comes back, or changes card, still shows
  what was chosen for it.
- **The address names a card by its place on the page.** To keep bookmarks
  working when you add cards above it, give the card that holds the choice, or
  one around it, an id: `(c.column) { id = "lights" … }`.
- **A choice can stay out of the address**, for one a reload may forget, such
  as each light's control in a long list: `view.defaultingTo("simple").notInUrl()`.
  A link that names it still works.
- **A choice can be a step for Back**, `view.defaultingTo("simple").inHistory()`:
  each choice is a browser history entry, so Back returns to the previous one and
  then leaves the dashboard. Choosing one the viewer came from goes back to it
  rather than adding a step. Back leaves every other choice as it is. A choice
  kept out of the address cannot be in history; the build says so.
- **A choice can start empty**, `vars { view.startingEmpty() }`: until a viewer
  chooses, `view.value` reads nothing and a `match` over it shows its otherwise,
  or nothing.
- **A choice can keep its name for everything inside**, `view.defaultingTo("simple").notShadowed()`:
  a card inside that declares `view` again fails the build, so every card in it
  reads this one.

## Popups

A popup is a dialog over the page, opened by a tap:

```pkl
c.button("Help", c.tap.popup("help", c.column(new {
  c.title("How this board works")
  c.button("Close", c.tap.closePopup())
})))
```

- **Its header holds the close button**, after a title if you give it one:
  `(c.tap.popup("help", body)) { title = "How this board works" }`. The
  title can be a section title with buttons of its own:
  `title = c.title("Etasjer").end(…)`. A screen reader announces
  the popup by its title, so give one of your own a title.
- **The id is the popup's name.** Any number of buttons may open `"help"`
  with the same body; two different bodies under one id are a build error
  that names it. A button inside a popup can open another.
- **An entity's details are one too:** `c.tap.moreInfo(e)`, which is what a
  sensor's card, among others, opens when tapped. A number, a
  thermostat, a media player and a choice can be set from there.
- **It is a choice like a tab's** (above): the open popup is kept in the
  address, as `?v.upstairs_root.popups=help` on the island `upstairs`, so a
  link or a bookmark opens it, and each open
  is a step for Back.
- **Closing it goes to the dashboard**, also from a popup opened in another:
  the ✕, Escape, a tap beside it and `c.tap.closePopup()`. Back returns to the
  first popup instead. Either way it reopens as it was left. After a close, Back
  leaves for what was before the popup, and Forward opens it again.
- **`popups` is taken.** The page declares that variable, so a card of yours
  cannot declare one by that name; the build says so.
