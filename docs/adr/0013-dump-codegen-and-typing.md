# ADR 0013 — How the entity dump is generated and typed

- **Status:** Accepted
- **Date:** 2026-08-06
- **Scope:** the build phase (`RegistryDump`, `PklDump`, `lib/hass.pkl`), `ha-api`

This ADR owns **how the dump is generated and what its types mean**; ADR 0010 owns how it is
packaged and delivered.

## Context

The dump is why a dashboard can say `dump.entities.light_kitchen` instead of `"light.kitchen"`:
every entity, area, floor, device and user of the live house is a named, typed, dot-completing Pkl
value, and a typo is an eval error. Two properties make it worth designing:

- **The types must say what an entity can DO**, not just what it is called: a light with colour
  temperature and one without are different things to author against, knowable at generation time.
- **The dump is content-addressed** (ADR 0010): every dashboard is re-evaluated when its hash moves.
  What it carries is therefore a question about rebuild frequency, not taste.

## Decision

Three stages, each owning one thing:

| Stage | Owns |
|---|---|
| fetch + join (`RegistryDump`) | WHERE the data comes from, and WHAT is carried |
| render (`PklDump`) | HOW it is typed, and generation-time validation |
| schema (`lib/hass.pkl` + the vendored `lib/hass/`) | what the types MEAN |

**The generator emits data; the schema draws conclusions.** The dump carries `colourModes` and
`supported_features`; `hass.pkl` derives `supportsColour`, `supportsBrightness`, … from them
against the vendored constants, so "what counts as a colour mode" lives in one place.

### Where the data comes from

The `subscribe_entities` snapshot is the **spine**, LEFT-joined to the entity, device, area and
floor registries: the registry also lists every disabled entity, which no dashboard can render,
and a few entities have state but no registry row. The join is pure, so it is tested with no HA.

The registries, not a Jinja template through `/api/template`: that endpoint truncates at 262,144
characters (the house already rendered 87% of it), cannot reach `entity_category`, and has no
whole-device grouping.

### What is carried, and what deliberately is not

Attributes are filtered to a list of **capability attributes**, widenable per home
(`FH_DUMP_ATTRIBUTES`). The binding reason is the content version, not staleness or size: **a
volatile attribute in the dump re-hashes the package on every change**, turning a dimmed light into
a rebuild of every dashboard. Live values are read at runtime. The list was checked against live
`subscribe_entities` deltas, and **must be re-checked before it is widened** — a wrong entry is
silent: dashboards keep working and rebuild forever (`entity_picture` carries a rotating token;
`color_mode` is a live value).

**An attribute that is always there but whose value moves is carried by name alone**
(`RegistryDump.isLive`): `icon`, `min`/`max` outside the domains where they are settings, and a
media player's `supported_features` (a Chromecast's change with the app it plays). The
entity's own class declares it as a `hass.Live`, a reading, so "does this entity have X" is still
whether X is there, and a card shows the current value without a rebuild. Not a value kept outside
the content hash: Pkl could branch on it, and that branch would go stale in silence. In a day on the
reference home 20 of 279 icons moved, 357 times in all, and none came or went, an unavailable
entity's included.

Beside them each entity carries three registry facts — `platform`, `translation_key`,
`original_name` — which say what part it plays on its device, and links back to its device.
**A card starts from the sensor the author picks, never from a device**: no registry fact tells one
countdown worth a card from another on the same device. What the sensor cannot say alone (the
parts beside it) is found in Pkl at build by names in the workspace's defaults (ADR 0015), ranked
by shared words, and **a tie chooses none** rather than guessing.

### House-wide namespaces, declared rather than emitted

The dump answers `entities` and one namespace per selector (`lights`, `scenes`, …, `generic`),
each naming its members by object id and answering `all`, like `floors` and `areas`. They exist
because a candidate set needs candidates at build time (ADR 0003) and the starter dashboard names no
entity, so it renders on any house.

They are **declared in `internal/dump-base.pkl`, which the generated module `extends`**, not
properties the generator remembers to emit: `site.pkl` queries them having never seen this home, so
a missing one would fail on somebody's first boot. A home without switches answers `List()` from
the base. `extends`, not `amends`, because an amending module may not declare classes.

Only `allWithHidden` is generated; `all` is derived in the base by the same selector functions an
author calls (`hass.lights(scope)`), and **`all` leaves out the entities hidden in HA**, which stay
reachable by name. A domain comes out of any scope through one selector, so adding a domain is one
function, not a list on every scope.

### Services are names too

`dump.services.<domain>.<service>` is every service HA has, from `get_services`, each a
`hass.Service` that says whether it takes a target and the kinds of entity it acts on. `c.tap.call`
takes one, so a misspelled service is flagged while it is typed.

- **Not a union of names in the library:** the library cannot see a home, so it could hold only a
  list we ship, and a misspelling would print all of it.
- **What it takes is typed from HA's own description:** a service whose fields HA lists has a class
  for them, set as `(dump.services.light.turn_on) { data { brightness_pct = 50 } }`, so a misspelled
  field or a wrong option is flagged while it is typed. Nested in `data`, as HA's YAML has it,
  because fields are called `name` and `target` too.
  - **Only what HA's selector says about the type:** a number, a yes/no, one of a list, a text. The
    rest pick a thing in HA's form (an entity, an icon, an object) and take any value.
  - **A range is a note and not a rule,** but for a percentage: it is the slider's in HA's form, and
    the service may take more (`transition` ends at 300 seconds there, and at 6553 in the service).
  - **A required field left out is HA's to refuse:** the note says it is required, and the press
    shows HA's answer.
  - **`.with(key, value)` is for what HA does not list,** as `script.turn_on`'s `variables`: checked
    by nobody before the press.
- **`c.tap.call("a/b", x)`** names one the dump lacks. Any text of that shape is taken, so the guides
  write `dump.services` for every other. Services come and go, so the server only warns about one HA
  does not have ("Names only the server can check", below).

### The live-attribute schema, derived and never observed

`volatileAttrs` names (never values) the live attributes an entity can report, so `q.prop` on a
misspelt attribute is an error instead of a card that never updates. It is **derived in `hass.pkl`
from capability attributes**, never observed: an unavailable light reports 2 attributes where an
available one reports 12, so an observed schema would re-hash the package whenever a bulb left the
mesh. (Measured: a light's colour modes predict its reported set exactly; a colour-TEMP light
reports the colour representations too.) An unmodelled domain's schema is empty, and its names are checked by the
server.

### `e.attrs`: the documented attributes, typed

`heater.attrs.current_temperature` reads one attribute live, from a class per kind of entity in
`hass/attributes.pkl`: offered as you type, and a misspelt one is an error in the editor. The names are
HA's documentation (`HassAttributes`, which `HassVocabularySuite` holds the classes to), never what an
entity reports now, so the dump's hash does not move with state.

- **Declared by the domain's class in `hass.pkl`**, and for a kind with no class of its own on the
  generated entity, so a new domain is offered without a class.
- **A light offers all a light can have**, and reading one its colour modes rule out fails the build,
  naming the ones it has.
- **What the dump carries is not among them** (`max_temp`): it is a value on the entity itself.
- `e.live("x")` and `c.attr("x")` read any name, for what an integration adds.

**Where an attribute's unit is, is HA's to say, so it is a table beside those classes**, by attribute
name: another attribute (`temperature_unit`), a fixed one (`%`), a share of a range (`brightness`), else
`unit_of_measurement`. `Reading.withUnit()` looks there, so `c.attr("x")` and `e.attrs.x` get the same.
Only when asked: a reading in an expression or an icon wants the bare value.

### `e.reading`: what an entity shows by itself

HA's tile card shows a heater as `heat · 21.6 °C`, a light as its brightness and an update as how far the
install is. `e.reading` is that as one reading (`hass/readings.pkl`), which an entity card's `value` starts
from and any card can show.

- **In the library and not in the dump**, as it is the same in every home and says nothing of this one.
- **HA's rule for leaving out**: an attribute that is missing, or a level at 0, is not shown, and the state
  stands alone.
- **Two differ, because the server does not tick**: an activation is a clock time (HA: "5 minutes ago"),
  and a timer shows its state (HA counts down).
- **In raw states**, not HA's translated words, as everywhere a state is shown.

### `e.haIcon`: the icons are Home Assistant's

HA's frontend draws most entities with an icon their `icon` attribute does not say: a closed door, a
battery by its charge. HA answers those tables (`frontend/get_icons`), so the dump carries them, and a
new device class or integration has its icon without a release of ours.

- **`HaIcons` picks an entity's entry by HA's own rule**: the integration's for its `translation_key`, else
  the device class's, else the domain's. Each entry in use is in the dump once, and entities name it.
- **It fits the hash rule**: an entry moves only with a version of HA or of an integration, and all its
  states are in it, so nothing of the state enters the dump.
- **Pkl makes it an icon** (`core/icon.pkl`): a literal, a lookup by state, or the first threshold a number reaches. The
  runtime knows nothing of icons.
- **Layers, first that answers:** the entity's own `icon`, read live; ours (`hass/icons.pkl`), by domain,
  for what HA keeps in its frontend's code and for any we want otherwise; HA's.

### Names only the server can check

The build knows an attribute the dump carries, a modelled domain's schema and `e.attrs`. Any other name
a dashboard reads, `c.attr("x")` and one inside a CEL included, is checked by the server against the
home, and only warned about in the log (`SiteUpkeep.warnUnknown`): after each edit and each time Home
Assistant connects, once it has started.

| The attribute is | |
|---|---|
| **documented** by Home Assistant for that kind of entity | known, whatever the entity reports now: a player that is off has no `media_title` |
| not documented, but **on the entity now** | known: integrations add their own, `battery_voltage` on a sensor |
| **neither** | a warning, as it is probably misspelled |

- **What is documented** is the names in HA's own sources, vendored in `HassAttributes`. The capability
  attributes the dump carries are the other half of the same lists, and are not repeated there.
- **An undocumented name never enters the dump.** Which ones an entity reports follows its state, so
  naming them would re-hash the package as `volatileAttrs` observed would. The server asks HA instead,
  for the entities a dashboard reads and nothing else.
- **An entity that is unavailable or gone says nothing**, as it may well have it, so the others a set
  reads decide. One of them having it is enough: a set over sensors of many makes reads what some have.
- **A warning and not an error**, since the entity may report it later. `c.attr("x")` is the way
  round `e.attrs`, and this check covers it.

### Shared classes carry identity; per-entity classes carry capability

The domain classes declare **identity and registry facts only**. Capability attributes are declared
on a class generated **per entity**, only where reported, so reading a capability an entity lacks
is `Cannot find property …` rather than a `null` an author must remember to check. **The dump
answers "does this entity have X" by whether X is there.**

**A capability whose values co-occur is ONE nullable group** on a modelled domain's class
(`colourTemp: ColourTemp?`, `colour`, `effects`): the group is the predicate, one guard covers every
value in it, and an unguarded read fails at build instead of rendering a blank. **The entity's own
class re-declares the group non-null**, so a dashboard naming one entity passes `l.colourTemp`
straight to a card, while the same value through `List<LightEntity>` must still be guarded.

**A group a slider can drive is an `Axis`**: it carries where its value is read, how it is written,
its range, step and unit and when the entity is on it now, as data — so the card holds no domain
branches, and a new axis is a class here. The one a slider on the entity ITSELF drives is
`Entity.mainAxis`: a thermostat's target, a player's volume, a number's value. **Each group holds its `owner`**, so a card takes the group alone:
`c.entitySlider(l.colourTemp)` names the entity once, fails in the editor (a nullability mismatch)
on a light without the capability, and is discovered by completion on `l.`.

`c.entitySlider(l)` switches between a light's capabilities as its **main controls** (HA's name),
switched by `c.its.mainControl` (ADR 0015); naming them by string there is a FILTER over what the
light has, so a control it lacks is skipped and one `map` over mixed lights works.

#### Shapes considered

The API is the fourth attempt. **A capability passed as a VALUE through a signature is checkable; one
named by a method, selector or self-reference is not** — and the editor is where an author finds out.

| Shape | Why not |
|---|---|
| `(c.entitySlider(l)) \|> c.withColourTemp(l.colourTemp)` — a mixin | `l` twice, free to disagree; discovery needs knowing the mixin exists |
| `c.entitySlider(l).colourTemp()` — a builder method | the capability is hidden in the body: offered on a cover too, a runtime `throw` |
| `c.light(l).colourTemp()` — a builder per domain | the same loss, and every domain re-exports the card catalogue |
| `(c.entitySlider) { entity = l; on = entity.colourTemp }` — late binding | pkl-lsp flags the VALID line too; false positives train authors to ignore squiggles |

#### The HA domain model is vendored, not guessed

Predicates derive from HA's own model copied into `lib/hass/` (`ColorMode`, the `*EntityFeature`
bits). **Vendoring the feature bits is safe**: HA's `*EntityFeature` IntFlags are append-only —
persisted in state attributes, never renumbered (checked against the live house's lights). Re-check
when syncing to a newer HA.

**A string enum is not append-only** (device classes and state classes grow), and a value a union
lacks fails every reader of the field. So the generator **drops a value its union lacks**, with a
comment in the generated source: cards branch on these values, and one with no branch is
indistinguishable from none. The generator's copy of the unions (`HassVocabulary.scala`) is held
equal to the Pkl ones by a suite.

Group members (`members`) are references to other entities' consts, so groups nest and walk
(`e.members[0].members`); a member absent from the dump is dropped rather than left dangling. The
generator states no type it cannot state faithfully (objects, mixed arrays, explicit nulls), and
backticks an identifier only where Pkl's own lexer says it must.

### Completeness is checked at GENERATION time

Pkl cannot check it: a required property is lazy, and the error blames the class, not the entity.
So **anything checkable about the whole house is `PklDump.warnings`**: a half-filled group (one
kelvin bound, a colour-temp mode with no range) is reported and **omitted rather than half-emitted**
— never fatal, since one odd integration must not stop the house's dump.

## Domain coverage

Three levels; the difference is how much a dashboard knows:

- **Modelled** — a domain class with derived predicates and HA's constants vendored, plus
  capability GROUPS where values co-occur.
- **Typed** — a domain class, so a card factory can demand the domain; capabilities still arrive on
  the per-entity class.
- **Generic** — `GenericEntity` + the per-entity class. **The fallback that keeps every unmodelled
  domain working**, which is what makes modelling incremental.

| Domain | Level | HA spec |
|---|---|---|
| `light` | **Modelled** — `colourTemp`, `colour`, `effects` groups; colour/brightness/flash/transition predicates; `ColorMode` + `LightEntityFeature` vendored | [light](https://developers.home-assistant.io/docs/core/entity/light) |
| `lock` | **Modelled** — `supportsOpen` off the feature bit; `LockState` + `LockEntityFeature` vendored | [lock](https://developers.home-assistant.io/docs/core/entity/lock) |
| `sensor` | **Modelled** — `device_class`/`state_class`/`unit_of_measurement`/`options` typed; `isNumeric`/`isInstant`/`durationSeconds` derived | [sensor](https://developers.home-assistant.io/docs/core/entity/sensor) |
| `binary_sensor` | **Modelled** — `device_class` typed, `stateWords` derived (HA's words for `on` and `off`, which an entity card shows) | [binary_sensor](https://developers.home-assistant.io/docs/core/entity/binary-sensor) |
| `climate` | **Modelled** — `target` (an `Axis`, off the feature bit), `hvacModes` and `presets` groups (`hass.Options`); `ClimateEntityFeature` not vendored yet | [climate](https://developers.home-assistant.io/docs/core/entity/climate) |
| `fan` | **Modelled** — a `presets` group; a `domainAxes` row (its `mainAxis`) drives its percentage | [fan](https://developers.home-assistant.io/docs/core/entity/fan) |
| `number`, `input_number` | **Modelled** — `NumberLike`: range, step and unit, set through `mainAxis` | [number](https://developers.home-assistant.io/docs/core/entity/number) |
| `select`, `input_select` | **Modelled** — `SelectLike`: `choices` (`hass.Options`) | [select](https://developers.home-assistant.io/docs/core/entity/select) |
| `media_player` | **Modelled** — `volume` (an `Axis`) and a `sources` group; `volume` is on every player, since its feature bits change with what it plays, so one missing at build proves nothing | [media_player](https://developers.home-assistant.io/docs/core/entity/media-player) |
| `switch` | Typed | [entity index](https://developers.home-assistant.io/docs/core/entity) |
| `scene`, `script`, `button`, `input_button` | Typed, with a selector and namespace each — the domains a tap fires (`hass.Activatable`) | [scene](https://developers.home-assistant.io/docs/core/entity/scene) |
| `cover` | Generic, with a `domainAxes` row so `c.entitySlider` drives it | [cover](https://developers.home-assistant.io/docs/core/entity/cover) |
| `vacuum`, `lawn_mower`, `water_heater`, `humidifier`, `alarm_control_panel`, `valve`, `remote`, `siren`, `camera`, `weather` | Generic — **bitmask domains**, the next candidates: each has an `*EntityFeature` to vendor as `light`'s was | [entity index](https://developers.home-assistant.io/docs/core/entity) |
| everything else (`text`, `date`, `event`, `todo`, `update`, …, helpers) | Generic — no feature bitmask; `device_class` is most of what they have | [entity index](https://developers.home-assistant.io/docs/core/entity) |

### Adding a domain

In the order the pieces depend on each other:

1. **Read the domain's spec page**: its `*EntityFeature` and its capability attributes.
2. **Carry the attributes** (`RegistryDump.CapabilityAttributes`) — *after* checking them against
   live `subscribe_entities` deltas. Skip any live value: its name is in `HassAttributes`.
3. **Vendor the constants** in `lib/hass/<domain>.pkl` (imported with an `as` alias: Pkl binds an
   import to its file name). A string union typing a dump field also goes in
   `HassVocabulary.scala`.
4. **Model the schema** in `hass.pkl`: an `open class <Domain>Entity extends Entity`, co-occurring
   values as nullable GROUP classes, yes/no capabilities DERIVED from the raw data.
5. **Select the domain**: one `function <domain>s(scope)` in `hass.pkl`, removed from `generic`'s
   complement in the same edit; a `<Domain>Namespace` and its property in `internal/dump-base.pkl`;
   a `DomainNamespaces` row in `PklDump`.
6. **Emit the data** in `PklDump`: `schemaFields`, `schemaGroups`, and the names now owned listed in
   `SchemaModelled`.
7. **Validate** in `PklDump.warnings`: what would half-populate a group? Report it and omit it.
8. **Dispatch** the domain in `PklDump.entityType`.
9. **Test**: a `PklDumpCapabilitySuite` case per group and a `PklBuildSuite` probe of the guarded
   access.

## Users

The dump carries `users`, the HA accounts a person logs in with (service accounts filtered out;
the admin role derived from group membership), so an access rule (ADR 0023) names a person as a
dashboard names an entity, with completion and a build error for a wrong name.

## Alternatives rejected

- **Capabilities as Pkl mixins.** Pkl has no multiple inheritance, and a `Mixin<T>` is a function
  that can only set what a class already declares — it creates no type and cannot carry a
  capability. The maintainers' own recipe declares every property up front, which is the
  nullable-shared-field shape this ADR rejects.
- **A flat nullable field per capability value** (`min_color_temp_kelvin: Int?`) — two nullables can
  drift, and a missed guard renders a blank instead of failing the build.
- **A parallel `hasColourTemp` beside a non-null twin** — two names for one fact.
- **Several `/api/template` calls merged in Scala**, or `/api/states` over REST — still capped, or a
  second mechanism beside the connection the app already holds.
- **A build-time snapshot of live values** — rejected on the content-hash rule, not on size.
