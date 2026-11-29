# Plan: automations that reconcile (#584)

The roadmap for #584, from #583 to rules that third-party authors can publish. **Not started.**
Work begins after #574, #575, #585 and #586 are merged. Each milestone is its own branch and PR,
and this file is kept current as decisions move.

## The ambition

The house is in the state the Pkl says it should be in. A rule says what lights, switches and
covers should look like given what is happening. fh makes it so after every change and after every
restart, and steps back when a person takes over. Behaviour like "these lights follow the sun", "a
relative light group" or "what a Hue dimmer does" is a Pkl package anyone can publish and reuse.

React is the model:
- the house's state is the DOM;
- a rule is a component's render;
- an event handler is a reducer;
- fh is the reconciler.

## Inspiration, by part

| Part | Borrowed from | Left behind |
|---|---|---|
| Desired state, reconcile on change and at start, drift | Kubernetes controllers, React | The component tree; the house is a flat map of targets, not a DOM |
| A rule is a pure render; an event handler is a reducer | React | Hooks, JSX, a virtual DOM |
| Priority array, relinquish, relinquish default, manual operator, minimum on/off | BACnet | Device/object discovery, networking, its alarm model |
| One envelope for declared resources, plan/apply, orphan after X days, `moved` (future) | Terraform | Its provider graph; the dependency graph here is the rules' free variables |
| Transition duration, interrupt from the current value, per-property, inherited default | CSS transitions | Easing curves; HA's `transition` is linear, so easing is a sequence |
| A package's priority band | CSS cascade layers, subsumption | — |
| Field-level ownership (per attribute) | Kubernetes server-side apply | — |

## Decided (in chat, 2026-10-17)

1. **fh runs the engine itself.** Rules are not compiled into HA automations. `Conditions.scala`
   stays the one interpreter of a condition, so a rule and a dashboard cannot disagree about one.
2. **Every running fh instance is a device in HA, registered through MQTT discovery.**
   - Its entities belong to that device: declared values, computed values, rules, overrides and
     status.
   - An instance only ever creates, changes or deletes entities on its own device. That replaces
     #584's label-based ownership, under which two instances would delete each other's helpers.
   - HA has no API that creates a device on its own. The alternatives were rejected:
     - HA's mobile-app registration takes sensors only, and HA cannot send it a command.
     - A Python custom integration is one more thing to ship and keep in step with HA.
   - HA's storage helpers are not rejected. Declared values HA can store itself may live there
     instead of on the device, owned through the instance id in their entity id (Q6, explored in
     M3).
3. **An instance's identity:**
   - Running as an HA app (formerly add-on), the instance is the app.
   - A dev server generates an id once and keeps it in the workspace's `.fh/`.
   - The device identifier derives from it, so a dev server is a device of its own.
4. **Rules are a dry run unless the instance is started with a flag that says otherwise.**
   - A dry run logs what the reconciler would call, and calls nothing.
   - The flag is an app option in the app, and a command-line flag on a dev server.
   - Two instances acting on the same lights is then a choice somebody made explicitly.
5. **Declared values live at the top level and in dashboards, merged at the top.** The same key
   declared twice with different settings is a build error.
6. **An entity that already has the id we would use, but is not on our device, is adopted, not
   taken over.**
   Dashboards and rules may read and call it, fh never changes or deletes it, and a warning is
   logged.
7. **Removal waits.** A declaration that disappears marks its entity orphaned, with the date.
   - It is deleted after X days, an X set in site.pkl.
   - Declaring it again within X days cancels the delete and keeps the value.
   - Pending deletes show as a sensor on the device and in the log.
   - A renamed id is not a build error. Without a `moved` declaration (Q12) it orphans and is
     deleted after X days, like any removal.
8. **The engine's storage is SQLite**: under `/data` in the app and `.fh/` in dev. It holds
   overrides, orphan dates, the declared values that live on the device, and virtual-entity state
   (ratios, remembered on/off and brightness).
9. **The Scala codegen modules are ignored for now**: `home`, `home-codegen`, `fh-codegen-plugin`
   and `fh-api`. This work neither moves nor deletes them.
10. **Modules split by job** (M1).
11. **Competing rules are settled by priority**, as BACnet's priority array settles them (see
    Model and Prior art). A package's "follow the sun" and your own "movie mode" can therefore
    both target the living room, and the higher priority wins while its condition is true.

## Two reconcilers

- **Infra** plans and applies declared resources: HA helpers, the entities on fh's device, rule
  enable switches and status, availability. It is idempotent, repairs drift, and orphans a
  resource that was removed (decision 7). Terraform is the model.
- **State** reconciles rules against HA: desired state, priority arrays, dispatch. It runs on
  every change and at start (M4). React is the model.

They share the store, the dry-run flag and the instance identity, but not the cadence or the
failure mode: a failed create is a resource that did not appear; a failed call is a target that did
not reach its value.

A declared resource has one envelope whether it becomes an HA helper or an entity on fh's device:

```json
{ "kind": "Toggle", "id": "guests", "instance": "fh_<instance>",
  "spec": { "name": "Guests", "initial": false } }

{ "kind": "Rule", "id": "stue.lights", "instance": "fh_<instance>",
  "spec": { "priority": 20,
            "target": { "area_id": ["stue"] },
            "exclude": { "entity_id": ["light.desk"] },
            "value": { "...": "..." } } }
```

`instance` is the fh instance that created the resource; adoption, availability and the
ownership guard key on it. `owner`, where a resource has one, is the declaring scope (below).

A rule is a resource with two entities: `switch.fh_<instance>_rule_<id>` (enabled; off relinquishes
every slot) and `sensor.fh_<instance>_rule_<id>` (outcome, priority, targets, winning value, last
dispatch, settle deadline). The id is an address: explicit, stable, never inferred from position.
A dashboard or a graph view is then a fold over the declared rules.

## Commands back from HA

Not every entity needs one. A value only fh changes, like a computed "night" or the instance's
status, is a sensor. A command back is needed where something other than fh changes a value:

- HA's UI and app, voice assistants (`google_assistant` is set up here), and HA's own automations
  switching a declared value such as "guests";
- a virtual entity people operate like the real thing: a relative light group is a light;
- the override switches (M5);
- a rule's enable switch, so HA can turn a rule off without editing Pkl.

fh's own dashboards do not need the round trip, since a tap on a declared value can go straight
to the engine. MQTT carries commands back for every entity kind above, which is part of why it
was picked.

## Model

- **Inputs:**
  - HA states;
  - the values on fh's own device;
  - the clock and the sun, from HA's configured location;
  - events. A button press is an event, not a state.
- **A rule** maps inputs to desired states for its targets: "hall light: on, 40 %".
  - A target is an entity, an area, a floor or a set — the shape a tap already takes. The engine
    expands an area or floor to its entities for the priority array and the diff, but sends the
    area or floor in the call and lets HA expand it there, with `exclude` for the entities a
    higher slot owns. The expansion is refreshed when the registry changes.
  - It is pure, declared in Pkl, and evaluated at runtime with the predicates and CEL that
    dashboards already use (#583's tally included).
  - Its triggers are the entities its condition and its values read (ADR 0030's rule again), plus
    the clock when it reads time. For a value with a branch, both branches count, whether or not
    they run now.
  - Priorities settle conflicts *between* rules. Within one rule, the value is composed with
    ordinary code — `if`, `let`, function application — over those inputs. Branching inside one
    behaviour is not a priority.
- **An event handler** changes only fh's own values, like a reducer. A dimmer press steps a
  "scene" value, and a rule turns that value into light states. Every effect on the house
  therefore goes through a rule and the reconciler.
- **The reconciler** compares desired with actual states and makes the calls that close the gap.
  At start it recomputes every rule and applies the result, which is what surviving a restart
  means.
- **Priorities.** Every target has a priority array: one slot per priority level.
  - While its condition is true, a rule writes its desired value into its slot. When the
    condition goes false, it relinquishes the slot (empties it).
  - The target's desired value is the one in the highest-priority slot that isn't empty.
  - When every slot is empty, fh leaves the target alone (BACnet's "relinquish default"; Q3).
  - Writing "off" and relinquishing are different: "off" is a value that can beat a lower slot;
    relinquishing is having no opinion and letting the lower slot through.
  - Two rules at the same priority on the same target is a build error. In BACnet the last write
    wins there, which is exactly the fight this design avoids.
  - The arrays are kept in the store, so they survive a restart.
  - **Bands and levels.** A band is a named, non-overlapping range of numeric levels per
    attribute, not a priority of its own. The array compares numbers: a rule in a higher band
    beats every rule in a lower one only while the ranges do not overlap. Within a band, rules
    take distinct levels; the highest active one wins, and two rules at the same number on the
    same target is a build error. BACnet has no bands: 16 fixed levels, and two writers at one
    level silently overwrite each other. A site plan that assigns meanings to the free levels is
    the closest thing to a band, and it is convention, not protocol. A separate array per
    attribute is BACnet's per-property priority array.
- **The target record.** A priority array is not enough to make a call: each target also carries
  its transition defaults (per attribute), a deadband per attribute, the last command, and when
  the current fade settles. Minimum on/off is not a guard outside the array: the target writes
  the new value into its own slot at the min-on/off level (BACnet's 6), so lower levels are held
  off and life-safety still wins.
- **Overrides are a priority level** (BACnet's "manual operator").
  - Every call fh makes returns HA's `context`. A change whose context the engine did not make
    came from a person or from something else. That includes a press on an fh dashboard (a call
    over a set, #583, among them): it goes out from the same process, but it is a person's change.
  - Such a change writes the value it set into the manual slot. Rules above that level still win
    (a smoke alarm turning lights on); rules below it wait.
  - A person's change is implicit when its `context` is not the engine's, and explicit when it is
    an override switch on the device. Both write the manual slot.
  - The manual slot is relinquished when the rule it beat next re-acquires its slot (its condition
    goes false and true again), after a timeout, when someone flips the override switch, or — for
    a rule whose condition never changes — when its desired value moves by a configured delta.
    The policy is explicit per target: a sun-following rule changes its value every tick, so
    "when the value changes" would undo a manual change at once.
  - Adaptive Lighting's "manual control" works this way.
  - A press on a target that a rule holds above the manual level is undone at once. The button
    should say so beforehand rather than flicker; how is left for M5.

## Backend impact

The rule model is mostly a new use of machinery that already exists. Only the target record and
the dispatcher are new runtime state; the value language is already general.

**Reused.**

- `ValueExpr` is already a general value language: `ValueType` (text, bool, int, real, dyn,
  entity, lists, series), sources (`Literal`, `Entity`, `Fetch`, `Present`, `List`, `Cel`, `Var`,
  `Posted`) and steps (`Count`, `AllOf`, `AnyOf`, `IndexOfTrue`, `Compare`, `Not`, `First`,
  `Match`, `Check`, CEL). A rule's value is a `ValueExpr`; there is no second interpreter.
- Dependencies already exist: `ValueExpr.parts`, `partEntities`, `entities`, `entityReads` and
  `dependsOn`. A rule index is `entities` grouped by rule id.
- `CallDecl.Service` is already the output shape: `service`, `target`, `data` and `exclude` are
  `ValueExpr`s, so `brightness`, `color_temp_kelvin` and `transition` are data keys. `CallId.of`
  already gives a canonical declaration hash.
- `core/tap.pkl`'s `Target` and `CallDecl.Service.target`/`exclude` already carry `entity_id`,
  `area_id` and `floor_id`; `hass.Area` and `hass.Floor` already expand through the dump. A rule
  target is the same shape.
- `Dashboard.calls`, `decisionExprs` and `watchedEntities` are the indexing pattern to copy; the
  engine's index is the same walk keyed by rule id.
- `Entity.members` already links a group or scene to its entities (`RegistryDump.MemberAttributes`
  reads `entity_id` and `group_entities`); a virtual entity reuses it.
- Set conditions reuse `Value.Present` with `Tally`, `Count`, `AllOf` and `AnyOf`.
- Observed state reuses `StateStore`, `EntityState` and `HaFeed`; dispatch reuses `ServiceCalls`
  (`asInstance`, the machine identity).
- `HomeAssistantApi.trigger` (`subscribe_trigger`) with `TriggerData.device` and the existing
  `DeviceTrigger` type already subscribes to a device trigger; `rawEvents` covers integration
  events and `event` covers `state_changed`. The trigger layer is a subscription per declared
  binding, not an HA automation.
- `Validate`'s checks for variables and posted values are the template for rejecting per-viewer
  and per-press reads in a rule.

**New.**

- `Rule`: a declared resource whose value is a `ValueExpr` and whose output is
  `CallDecl.Service`-shaped.
- `DesiredState`: a normalised target plus attributes, which reconcile diffs. A call is not a
  state.
- `Step.Choose`: a live `if` over values. `Step.IndexOfTrue` gives an index without branches;
  `Step.Match` maps to a `Lit`, not a `ValueExpr`.
- `Step.Lerp`, a `Step.Simple`: a curve, total over numbers like the rest of that tier, so
  unparseable yields no value and the slot's `default` applies. CEL is the no-new-code fallback.
- `Transition`: a modelled record; the wire is `CallDecl.Service.data`'s `transition`.
- `TargetRecord`: priority array, per-attribute deadband, minimum on/off, last command, settle
  deadline.
- `TargetExpansion`: the entity ids an area or floor currently names, from the dump, refreshed on
  a registry change. `TargetRecord`s are per expanded entity; the call target stays the area.
- `Dispatcher` and `Fade`.
- `TriggerBinding`: a declared device trigger (or event entity) and the reducer it feeds. The
  engine opens one `subscribe_trigger` per binding and re-subscribes when it changes.
- `TargetRecord.step(delta)`: a relative write into the manual slot, clamped, for dim up/down.
- A ramp: a bounded sequence started on long press and stopped on release (Q15).
- `Override` release policy; detection reuses the `context` tracking of ADR 0023.
- The resource envelope, the synthetic `declared` universe, the rule id, the enable switch and
  status sensor (reusing `hass.Entity`, adoption/orphans and MQTT discovery).
- An `entity -> Rule` index, built from `ValueExpr.entities` and `dependsOn`, not `MemberGraph`.

**Not reused.**

- `MemberGraph`: it decides set presence and order for the DOM; a rule index is a flat
  `Map[entity, Set[RuleId]]`.
- `Ready`, `RenderCache`, `Patches` and `Sessions`: rules have no DOM and no viewers.
- `Value.Var` and `Value.Posted`: per-viewer and per-press, so a rule rejects them at build.
- `CallDecl.SetVar`.
- `CallId` as the dispatcher key: it hashes a declaration; the dispatcher keys on
  `(entity, attribute)`.

**M1 moves the value language, not only the condition half.** `ValueExpr`, `Value`, `Step`, `Lit`,
`ValueType`, `Part`, `CallDecl` and `CallId` live in `fh.view.model`; `Evaluator`, `Steps` and
`Cel` live in `fh.view.runtime`. `fh-automation` cannot evaluate a rule without them.

- `fh-domain` (wire): `ValueExpr`, `Value`, `Step`, `Lit`, `ValueType`, `Part`, `CallDecl`,
  `CallId`, and later `Rule` and `Resource`.
- `fh-ha` (evaluation): `Evaluator`, `Steps`, `Cel`, beside `EntityState` and `StateStore`.
- `fh-dashboard` keeps `Dashboard`, `LayoutNode`, `Ready`, `MemberGraph` and `Patches`.

The alternative is a second value interpreter in the engine, which breaks decision 1.

**Cautions.**

- `DesiredState` normalises: `brightness` and `brightness_pct` are one state; `transition` is not
  part of it. Reconcile diffs state; dispatch carries the transition.
- `Choose` unifies its branch types (mixed to `Dyn`, or a build error) and `parts` lists both
  branches, or the trigger set misses one.
- `Lerp` is total like the rest of `Step.Simple`; a curve must not put an error on a wall panel.
- An area or floor call must carry `exclude` for every entity whose winning slot differs — a
  higher-priority rule or a manual override. Without it the area call stomps the per-entity
  priority array. HA's `context` is per call, not per entity, so the engine still recognises the
  changes it caused, including members outside the build-time expansion.
- `CallId` identifies a declaration across renders; it is not the target key.

## Reference behaviours

Each of these already runs in this HA through a third-party integration. A milestone is done when
fh can replace it.

| Behaviour | Today | Milestone |
|---|---|---|
| Light follows the time of day and the sun | `adaptive_lighting` | M6 |
| A Hue dimmer's buttons drive a set of lights | ZHA, RWL021/RWL022 | M7 |
| A relative light group | `relative_light_group` | M8 |

**Beyond these: sequences**, the building block for effects. Nothing here provides one today
apart from HA's own scripts. A sequence is an ordered list of steps with a wait between them, and
something that starts it: a press, an event, or a declared value changing.

```pkl
sequence {
  startsWhen = q.entity(v.scene).stateIs("evening")
  steps {
    step(hall, lights.on { brightness = 60; transition = 2.s })
    wait(300.ms)
    step(q.from(hass.lights(stue.all)), lights.on { brightness = 40; transition = 2.s })
  }
}
```

- A step's target is anything a tap can target: an entity, an area, a floor or a set (M0).
- **A state step** ("these lights at 60 %") is a desired state. The sequence writes it into its
  own priority slot from that step's time on. A restart part-way through recomputes from the
  stored start time which steps have been reached, as with any rule, and a light a person touches
  takes the manual level.
- **An action step** is a call with no state to compare, such as a notification. It fires once,
  and the store records that it fired so a restart does not fire it again. Build it only when a
  sequence needs one; state steps cover lights.
- Effects are Pkl functions that produce sequences, and they ship as packages (M9). A light
  spreading outward from one spot is one ring of lights per step with an equal wait. The rings
  are the author's, since HA records no positions.
- Its end, and starting it again while it runs, are Q10.
- Until the engine exists, an HA script with `delay` steps does this, and a tap can run it.

## Milestones

**M0: a call over a set.** #583, PR #586. It is the condition shape that rules reuse.

**M1: restructure, with no change in behaviour.**
- `fh-ha`: the live mirror of HA, which is `HaFeed`, `StateStore` and `ServiceCalls` from
  `fh-datastar-view`. It sits on `ha-api` and `fh-domain` (the wire format), which keep their
  names because the codegen modules depend on them (decision 9).
- `fh-pkl`: building Pkl. The dump, the packages, the site, and the vocabulary both sides share
  (`hass`, `query`, predicates).
- `fh-dashboard`: today's `fh-datastar-view` minus the parts above. Datastar is an implementation
  detail and leaves the name.
- `fh-automation`: the engine, the device and the storage. Empty until M2.
- `fh-app`: the running process. The wiring, HTTP, auth and the editor.
- The condition interpreter becomes shared, since the engine needs it as it is:
  - `Predicate` (with `Tally`, `Count` and `First`) moves out of `model/Dashboard.scala`.
  - `Conditions` (with #583's `presentOf`) loses its `private[runtime]`.
  - `MemberGraph.precedes` and `compareOn`, which a `First` orders by, come out of `MemberGraph`.
  - `EntityState` and `StateStore.jsonToString` go to `fh-ha`.
  - On the Pkl side, `predicate.pkl` and `query.pkl` (`q.EntitySet`) join the shared vocabulary.
    `tap.pkl`'s call target and the `__call` value that carries a set stay with the dashboard.
  - The value language moves too, since a rule is a `ValueExpr`: `ValueExpr`, `Value`, `Step`,
    `Lit`, `ValueType`, `Part`, `CallDecl` and `CallId` to `fh-domain`; `Evaluator`, `Steps` and
    `Cel` to `fh-ha` (see Backend impact).
- `benchmarks` follows `fh-dashboard`.
- Rename the `@fh-dashboard/` Pkl package once, here, since doing so breaks every workspace's
  imports (Q5).
- Update the architecture doc's "where each box lives", and the CLAUDE.md files.

Done when the suite passes, changed only by package names.

**M2: the instance as a device.**
- An MQTT connection. Credentials come from the Supervisor in the app and from `.env` in dev.
- Discovery with `availability`, so the device's entities are unavailable while fh is down.
- The instance's identity (decision 3).
- The device shows fh's version, links to fh's editor, and has a status sensor.

Done when the app and a dev server appear as two devices, and stopping either one marks its
entities unavailable.

**M3: declared resources.**
- One resource envelope (kind, id, owner, spec) for values and, from M4, rules.
- Starts with a spike on HA's storage helpers (Q6), which decides where each kind lives.
- First kinds: toggle, choice, number, text and, if helpers win, schedule.
- Declared at the top level and per dashboard (decision 5), with typed handles in Pkl:
  `q.entity(v.guests).stateIs("on")`, `c.select(v.mode)`. Options are known at build.
- The build's entity universe is the dump plus a synthetic `declared` section, so
  `q.entity(v.guests)` resolves before the helper exists. ADR 0013 still keeps fh's device
  entities out of the dump; `declared` comes from the declarations, not the registry.
- A helper that is missing at runtime reads `unknown`, not `false`.
- Entities on fh's device stay out of the dump. Under `watch_registry` that also stops a loop:
  sync, registry change, dump refresh, rebuild, sync.
- The dump gains each device's triggers (`device_automation/trigger/list`, the existing
  `DeviceTrigger` shape) and an `event` entity's `event_types`, so a trigger can be named at
  build. The Pkl dump comes from `RegistryDump`/`PklDump`, not the ignored Scala codegen
  (decision 9).
- Adoption (decision 6), and orphans deleted after X days (decision 7).

Done when a declared toggle keeps its value across an HA restart and an fh restart, and removing
it deletes it only after X days.

**M4: engine v1, rules over state.**
- Rules over HA states and declared values.
- Rule resources on fh's device: an enable switch and a status sensor (M2's machinery).
- Target expansion: an area or floor to its entity ids from the dump, refreshed on a registry
  change. An area or floor call carries `exclude` for the entities whose winning slot differs.
- Reconcile on every change and at start.
- Tracking of fh's own writes through `context`.
- Priorities, with overrides as the manual level arriving in M5.
- An output path that is a keyed dispatcher, not a queue: coalesce per (entity, attribute set),
  dedupe against the last command rather than the HA mirror, per-attribute deadband, per-entity
  and global rate limits, and a settle window per target.
- A transition record per target: duration, delay, per-attribute defaults, linear only. A new
  desired value interrupts from where the fade is; easing is a sequence, not a rule attribute.
- `off` and relinquish are distinct wire states.
- A dry run unless started with the flag (decision 4).
- The SQLite store.
- The reconcile model's ADR.

Done when "while guests and evening, the hall light is on" turns the light back on after fh
restarts in the middle of the evening.

**M5: overrides,** the manual priority level described in the Model.
- An explicit release policy per target: at the next condition edge, after a timeout, on the
  override switch, or on a meaningful value delta for an always-true rule.
- Implicit (a `context` the engine did not make) and explicit (an override switch) writes both
  reach the manual slot.
- A relative step (`current ± delta`) writes the manual slot, clamped; the release policy returns
  control to the rule.

Done when turning the hall light off by hand keeps it off until the condition next changes, the
timeout expires, or the switch is flipped.

**M6: the clock and the sun.**
- Time and the sun's position become inputs.
- Time windows become computed values on fh's device, such as #584's "night"
  (`binary_sensor.fh_night`). A fixed weekly window can instead be an HA schedule helper (Q6),
  which keeps working while fh is down.
- The sun's elevation is a computed value on fh's device too (`sensor.fh_sun_elevation`), so a
  rule reads it like any entity and the reverse index needs no special case.
- The engine wakes on the clock, not only on changes from HA. Dashboards need no clock of their
  own: they read "night" like any entity, and its state change re-renders them. HA's own
  automations can use it too. There is no `q.clock`.
- Sequences (Reference behaviours), since a step's time is the clock's.

Done when Adaptive Lighting's behaviour for one room is an fh rule — the reference case is a room
that shows a usage level when occupied and a low ambient level when empty, never fully off — and a
light spreading outward from one spot is a sequence written in Pkl.

**M7: events.** Button presses and other HA events feed reducers.
- Trigger sources: a device trigger via `subscribe_trigger` (`HomeAssistantApi.trigger`,
  `TriggerData.device`), an `event` entity via `state_changed`, or `rawEvents` for an integration
  event with no trigger descriptor. The engine opens one subscription per declared binding; no HA
  automation is generated as a bridge.
- The dump carries each device's triggers, so a package names
  `device.trigger("remote_button_short_press", "turn_on")` at build time.
- Relative control: a dim press reads the observed brightness and writes `current ± step` into
  the manual slot (M5), clamped. A long press starts a bounded ramp; a release stops it.

Done when a Hue dimmer's on/off/dim/scene behaviour is a set of fh rules and one `hueDimmer`
package configures a panel from its device and target.

**M8: virtual entities.** Entities on fh's device whose commands the engine carries out: a light
that fans out to its members and keeps their relative brightness.
- A virtual entity is a normal HA entity: an `entity_id`, a device, and through it an area/floor,
  so it can be targeted by entity, device, area, floor or label.
- The link to its members is `Entity.members`, which the dump already fills from a group's
  `entity_id`/`group_entities` and a scene's `entity_id`. A virtual entity publishes the same
  attribute; `MemberAttributes` gains `members`, and `members` nests.
- The fan-out is rules over a declared value: the command writes `groupLevel`/`groupOn`, and one
  rule per member derives its brightness from the level and its ratio. The entity is the surface
  plus the derived state (average/median/max/min) and remember/restore.
- The relative light group is the reference: the resource holds the ratios and the remembered
  on/off and brightness, its command writes the level, and the member rules fan out. Ratios are
  captured from the members at command time, so they are state on the resource, not fixed config.
- `groupLevel`/`groupOn` are declared values (M3). Ratios and remembered sets are resource state
  in the store, not node variables: a node variable is per-viewer (URL/signals) and not durable,
  so the group would differ per browser and forget on refresh.
- Rules target the members by default; the entity is a view. A virtual-target resolver (rules
  targeting the entity) is opt-in.
- Location targeting needs the entity to be in the room: the instance is one device, so give a
  virtual entity its own device (owned by the instance) or set its registry area, or area/floor
  targeting will not reach it.

Done when it replaces one `relative_light_group`.

**M9: packages for other authors.**
- Reusable Pkl modules that produce rules and values.
- Per device model ("every RWL022 does this") or per behaviour ("these lights follow the sun").
- Published the way the authoring library is today.

Done when M6–M8's behaviours are packages a workspace imports.

## Proposed: one variable concept (not decided)

Node variables and declared values are the same idea at different scope and lifetime. This
proposal unifies them. It is here to read, not decided, and it would change M3, M5 and M8 if
taken.

Nothing in the engine knows about a light group, a Hue dimmer or a presence light. Those are
libraries: Pkl functions that declare variables, rules, virtual entities and trigger bindings.
The relative group is one such library, not a special case.

| Axis | Node variable today | Declared value today | Unified |
|---|---|---|---|
| Owner | node | site | site, rule, dashboard, entity or library |
| Backing | browser | HA helper or fh device | browser, store, helper or device |
| Lifetime | URL/signals, page | store (HA helper or device) | `ephemeral` / `durable` |
| Type | token string | toggle, choice, number, text | a typed object, structured included |
| Written by | a tap (`SetVar`) | HA, voice, rules, dashboard | the same, gated by ownership |
| Read by rules | no (per viewer) | yes | only a shared backing |

A `Variable[T]` carries an owner, a backing, a lifetime and a type. The backing decides who
shares it: `browser` is per viewer; `store`, `helper` and `device` are shared. `helper` and
`device` are exported to HA; `store` is not. There is no separate audience or exposure field:
they follow from the backing.

Two refinements:

- **Store is not durability.** A `store` variable can be durable or ephemeral; `helper` and
  `device` are durable, `browser` is not. Lifetime is its own axis.
- **Writes are arbitrated.** If a rule and a person can both write a shared variable, the same
  priority array as a target applies; otherwise it is BACnet's silent last-write-wins. This is
  what makes "a rule sets the level, a person overrides, the rule resumes" fall out of M5.

Structured state is a variable too: `map<EntityId, Number>` for ratios, `list<EntityId>` for
remembered members. The store serializes JSON, so a structured variable is no more special than
a number; only `browser` variables stay scalar, because they live in a URL. There is no
privileged resource record.

### Ownership and lifecycle

A variable has an owner and a local id. The owner is a discriminated type, so the backend derives
the key `(owner.kind, owner.name, id)` rather than parsing a dotted string:

```json
{ "kind": "site" }
{ "kind": "rule",      "name": "stueLevel" }
{ "kind": "dashboard", "name": "automations" }
{ "kind": "entity",    "name": "stue" }        // a virtual entity
{ "kind": "library",   "name": "stue" }        // a scope with no entity of its own
```

The top-level `variables` block is owned by the site. A virtual entity, a library instance and a
rule own their own variables, so two relative groups do not collide:

```pkl
variables { night = shared.toggle {} }           // site/night

virtual {
  stue = light {
    level = shared.number { min = 1, max = 100 } // entity/stue/level
  }
}
```

```json
{ "kind": "Variable", "instance": "fh_abc123",
  "owner": { "kind": "entity", "name": "stue" },
  "id": "groupLevel",
  "spec": { "backing": { "kind": "store", "durable": true },
            "type": { "kind": "number", "min": 1, "max": 100, "step": 1 } } }
```

A reference uses the same pair, never a dotted string:

```json
{ "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" }
```

- Inside a scope, Pkl names resolve unqualified (`v.level`); outside, qualified (`v.stue.level`).
  A library function takes the owner as a parameter and declares everything under it.
- The owner is also the orphan grouping key. When a declaration disappears, the infra loop
  orphans everything it owns — the variable, its HA helper or device entity, the virtual light,
  the rule's status sensor — with a date, and deletes it after X days (decision 7). An HA object
  that already has the derived id but is not ours is adopted, never deleted (decision 6).
- Renaming the owner or the id is a migration (`moved`), not a rebuild: the store key and the HA
  entity id both derive from the pair.

The worked example below uses `stue.` names in Pkl for readability; the wire carries the owner
pair.

The dashboard gains a generated **Variables** page (name, owner, backing, type, value, last
writer) and a **State** page (a virtual entity's ratios, remembered sets, last command, settle).
Both use the existing controls; a person's write carries a `context` the engine did not make, so
it lands in the manual slot.

If taken, M3's declared values become the `store`/`helper`/`device` backings, node variables the
`browser` backing, M5 covers writes to shared variables, and M8's ratios and remembered sets
become structured variables rather than a resource record.

Proposed open questions:

- Do shared variables go in the priority array, or stay simple values?
- Do structured records get a dashboard write path, or read-only?
- Which types are in v1: token, number, bool, choice, text — and is a map/list ever a variable?
- Does a `browser` variable ever become durable, or is durability `store`-only?

## Proposed: end state (Pkl and wire)

Illustrative, not final syntax. Five resource kinds cover every use case: **variables**,
**rules**, **virtual entities**, **trigger bindings** and **sequences**. A library is a Pkl
function that returns some of them; the engine knows none of the use cases by name.

### Pkl

```pkl
// Variables: owner, backing, lifetime, type.
variables {
  groupOn    = shared.toggle {}
  groupLevel = shared.number { min = 1; max = 100 }
  ratios     = shared.map(String, Number) {}      // light id -> ratio
  remembered = shared.list(String) {}
  window     = viewer.choice { options = List("24h", "7d", "30d") }
}

// A rule: a value over inputs. Priorities settle conflicts between rules.
rules {
  stue = rule {
    target   = area(dump.areas.stue)               // sent to HA as area_id
    priority = band("comfort").at(2)
    value    = v.light {
      brightness = v.if_(q.entity(occupancy))
        .then(v.curve(20, 100, v.sunElevation))
        .`else`(v.curve(2, 8, v.sunElevation))
      colorTemp  = v.curve(2200, 5500, v.sunElevation)
      transition = 4.s
    }
  }
}

// A virtual entity: an entity surface over variables; commands write them.
virtual {
  stue = light {
    name    = "Stue"
    members = hass.lights(dump.areas.stue.all)
    on      = v.groupOn
    level   = v.groupLevel
    state   = v.average(members)                   // what the entity reports
  }
}

// Trigger bindings: an edge writes a variable or starts a sequence.
on(device.trigger("remote_button_short_press", "turn_on")) { set(v.groupOn, true) }
on(device.trigger("remote_button_short_press", "dim_up"))  { step(v.groupLevel, +10) }
on(device.trigger("remote_button_long_press", "dim_up"))   { ramp(v.groupLevel, +1, 200.ms) }

// Sequences: ordered steps with waits; a state step holds a slot, then relinquishes.
sequence {
  startsWhen = q.entity(v.scene).stateIs("evening")
  steps {
    step(hall, v.light.on { brightness = 60; transition = 2.s })
    wait(300.ms)
    step(area(stue), v.light.on { brightness = 40; transition = 2.s })
  }
}

// A library is a function returning resources. The group is one.
local function relativeLightGroup(members: List<hass.Entity>, opts: GroupOptions) =
  new {
    variables { ...as above... }
    virtual   { stue = light { ...as above... } }
    rules     { for (m in members) rule {
                  target = m
                  value  = v.light { brightness = v.groupLevel * v.ratios[m.entity_id] }
                } }
  }
```

### Wire

Every resource is the same envelope; `kind` names it and `spec` carries the body.

```json
{ "kind": "Variable", "instance": "fh_abc123",
  "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel",
  "spec": { "backing": { "kind": "store", "durable": true },
            "type": { "kind": "number", "min": 1, "max": 100 } } }

{ "kind": "Rule", "id": "stue", "instance": "fh_abc123",
  "spec": { "priority": 12,
            "target": { "area_id": ["stue"] },
            "value": { "source": { "kind": "Choose", "by": { "...": "..." } },
                       "steps": [] } } }

{ "kind": "VirtualLight", "id": "stue", "instance": "fh_abc123",
  "spec": { "members": ["light.stue_1", "light.stue_2"],
            "on": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupOn" },
            "level": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" },
            "state": { "kind": "Average", "of": "members" } } }

{ "kind": "TriggerBinding", "id": "stue.dim_up", "instance": "fh_abc123",
  "spec": { "trigger": { "platform": "device", "domain": "zha",
                         "type": "remote_button_short_press", "subtype": "dim_up",
                         "device_id": "..." },
            "reducer": { "op": "step", "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" }, "by": 10 } } }

{ "kind": "Sequence", "id": "evening", "instance": "fh_abc123",
  "spec": { "startsWhen": { "...": "..." },
            "steps": [ { "kind": "State", "target": { "entity_id": ["light.hall"] } },
                       { "kind": "Wait", "ms": 300 } ] } }
```

A write to a variable, which the priority array arbitrates:

```json
{ "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" }, "op": "set", "value": 42 }
{ "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" }, "op": "step", "by": 10 }
{ "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "ratios" }, "op": "set", "value": { "light.stue_1": 0.8, "light.stue_2": 0.4 } }
```

The expression body is the dashboard's `ValueExpr` (`source` + `steps`): `Entity`, `Present`,
`List`, `Cel`, `Literal`, `Var`, `Choose`, `Lerp`, `Clamp`, `Compare`, `AllOf`, `AnyOf`, `Count`,
`First`, `Check`. One interpreter, the same one that decides a dashboard condition.

### Worked example: sun × relative group × Hue dimmer

One room, one group, one dimmer. The comfort rule writes the group level; the group is a view
that fans the level out by ratio; the dimmer writes the same variables through a library.

```pkl
variables {
  groupOn    = shared.toggle { initial = true }
  groupLevel = shared.number { min = 1; max = 100 }
  ratios     = shared.map(String, Number) {
    ["light.stue_tak"]   = 1.0
    ["light.stue_vegg"]  = 0.6
    ["light.stue_lampe"] = 0.3
  }
  remembered = shared.list(String) {}
  scene      = shared.choice { options = List("day", "evening", "night"); initial = "day" }
}

// Comfort: sun + occupancy decide the group level. A rule may target a variable.
rules {
  stueLevel = rule {
    target   = v.groupLevel
    priority = band("comfort").at(2)
    value    = v.if_(q.entity(dump.entities.binary_sensor_stue_occupancy))
      .then(v.curve(20, 100, v.sunElevation))     // usage
      .`else`(v.curve(2, 8, v.sunElevation))      // ambient, never off
  }
}

// Group: a view over the level. One rule per member, ratio × level.
rules {
  for (m in hass.lights(dump.areas.stue.all)) {
    rule {
      target   = m
      priority = band("group").at(1)
      value    = v.light {
        on         = q.entity(v.groupOn).stateIs("on")
        brightness = v.clamp(1, 100, v.groupLevel * v.ratios[m.entity_id])
        transition = 3.s
      }
    }
  }
}

// Surface: the entity HA sees, over the same variables.
virtual {
  stue = light {
    name     = "Stue"
    members  = hass.lights(dump.areas.stue.all)
    on       = v.groupOn
    level    = v.groupLevel
    state    = v.average(members)
    remember = v.remembered
  }
}

// The library: one binding per trigger type; the site supplies the reducers.
local function hueDimmer(device: hass.Device, o: DimmerOptions) =
  new {
    on(device.trigger("remote_button_short_press", "turn_on"))  { o.on }
    on(device.trigger("remote_button_short_press", "turn_off")) { o.off }
    on(device.trigger("remote_button_short_press", "dim_up"))   { o.dimUp }
    on(device.trigger("remote_button_short_press", "dim_down")) { o.dimDown }
    on(device.trigger("remote_button_double_press", "turn_on")) { o.double }
    on(device.trigger("remote_button_long_press", "dim_up"))    { o.hold }
    on(device.trigger("remote_button_long_release", "dim_up"))  { o.release }
  }

// The site: the same library, bound to this room's variables.
hueDimmer(dump.devices.hue_dimmer_switch_stue, (hueDimmer.Options) {
  on      = set(v.groupOn, true)
  off     = set(v.groupOn, false)
  dimUp   = step(v.groupLevel, +10)
  dimDown = step(v.groupLevel, -10)
  double  = set(v.scene, "evening")
  hold    = ramp(v.groupLevel, +1, 200.ms)
  release = stop(v.groupLevel)
})
```

The arbitration at a dim press, on the variable and then on a member:

```
groupLevel       band 12  stueLevel (comfort)   42
groupLevel       band  8  manual (dim_up)       52   ← desired
light.stue_tak   band 10  movie mode            10
light.stue_tak   band 20  group fan-out         52   ← without movie
```

Wire, the same resources:

```json
{ "kind": "Variable", "instance": "fh_abc123",
  "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel",
  "spec": { "backing": { "kind": "store", "durable": true },
            "type": { "kind": "number", "min": 1, "max": 100 } } }

{ "kind": "Rule", "id": "stueLevel", "instance": "fh_abc123",
  "spec": {
    "priority": 12,
    "target": { "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" } },
    "value": {
      "kind": "Choose",
      "by": { "kind": "Compare", "entity": "binary_sensor.stue_occupancy",
              "op": "eq", "to": "on" },
      "then": { "source": { "kind": "Entity", "of": "sensor.fh_sun_elevation" },
                "steps": [ { "kind": "Lerp", "from": [-6, 45], "to": [20, 100],
                             "clamp": true } ] },
      "else": { "source": { "kind": "Entity", "of": "sensor.fh_sun_elevation" },
                "steps": [ { "kind": "Lerp", "from": [-6, 45], "to": [2, 8],
                             "clamp": true } ] }
    }
  } }

{ "kind": "Rule", "id": "stue.ceiling", "instance": "fh_abc123",
  "spec": {
    "priority": 20,
    "target": { "entity_id": ["light.stue_tak"] },
    "value": { "on": { "kind": "Compare", "of": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupOn" }, "op": "eq", "to": "on" },
               "attrs": { "brightness": { "kind": "Clamp", "min": 1, "max": 100,
                 "of": { "kind": "Multiply",
                         "left": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" },
                         "right": { "kind": "Lookup",
                                    "map": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "ratios" },
                                    "key": "light.stue_tak" } } } } },
    "transition": 3
  } }

{ "kind": "VirtualLight", "id": "stue", "instance": "fh_abc123",
  "spec": { "members": ["light.stue_tak", "light.stue_vegg", "light.stue_lampe"],
            "on": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupOn" },
            "level": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" },
            "state": { "kind": "Average", "of": "members" },
            "remember": { "kind": "Var", "owner": { "kind": "entity", "name": "stue" }, "id": "remembered" } } }

{ "kind": "TriggerBinding", "id": "stue.on", "instance": "fh_abc123",
  "spec": { "trigger": { "platform": "device", "domain": "zha",
                         "type": "remote_button_short_press", "subtype": "turn_on",
                         "device_id": "..." },
            "reducer": { "op": "set", "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupOn" }, "value": true } } }

{ "kind": "TriggerBinding", "id": "stue.dim_up", "instance": "fh_abc123",
  "spec": { "trigger": { "platform": "device", "domain": "zha",
                         "type": "remote_button_short_press", "subtype": "dim_up",
                         "device_id": "..." },
            "reducer": { "op": "step", "variable": { "owner": { "kind": "entity", "name": "stue" }, "id": "groupLevel" }, "by": 10 } } }
```

A dim press is a write to `groupLevel`; the priority array decides, the fan-out rules read the
winner, and the release policy returns to the comfort rule at the next occupancy edge. The
same shape covers a Hue dimmer (trigger bindings over variables), a relative group (a library
over a level and ratios) and a presence light (a rule over occupancy and the sun).

### What the engine does with it

- **Infra**: plan/apply the envelopes: variables (HA helper or fh device), virtual entities
  (MQTT discovery), rule entities (enable switch + status sensor), dashboards. Orphans after X
  days; `moved` for renames.
- **State**: evaluate rules, write priority slots, diff, dispatch (area/floor + `exclude`,
  transitions, settle).
- **Triggers**: one `subscribe_trigger` per binding; a reducer writes a variable or starts a
  sequence.
- **Variables**: `store` + `durable` in SQLite; `store` + `ephemeral` computed; `browser` in
  URL/signals.

### End state in one line

A site is a set of resources: typed variables, pure rules over them and HA state, virtual
entities that surface variables, trigger bindings that write variables, and sequences for time.
Libraries are Pkl functions over those; the relative group, the Hue dimmer and the presence light
are three of them.

## Open questions (recommendation first)

1. **The MQTT client.** All three wrap into the same fs2 interface, and our traffic (a few
   messages a minute) makes their speed irrelevant. What separates them is maintenance and what
   they add to the jar and the Pi's memory.
   - `net.sigusr::fs2-mqtt` 1.0.1 runs on our own fs2 sockets and IO runtime, so it needs no wrapper
     and adds no threads. Its last release was January 2024, and it speaks only MQTT 3.1.1, which is
     a frozen protocol and enough for HA's discovery.
   - `com.hivemq:hivemq-mqtt-client` 1.4.1 (October 2026) is maintained and speaks MQTT 5. Its
     async API returns `CompletableFuture`s and reactive-streams publishers, which convert to fs2
     directly. It brings Netty, RxJava and JCTools, with their own threads.
   - Eclipse Paho (`org.eclipse.paho.client.mqttv3` / `mqttv5.client` 1.2.5) is small and has no
     dependencies, and its async client is callback-based. Its last release was July 2020, with
     about 400 open issues, and reconnecting is where those bugs are.

   Spike fs2-mqtt in M2, and fall back to HiveMQ behind the same interface. Paho is last, for its
   maintenance.
2. **SQLite access.** Use `com.armanbilge::porcupine` (0.0.2, July 2026), a Skunk-style library on
   cats-effect 3.7 and fs2 3.13. On the JVM it delegates to `sqlite-jdbc`; pin that driver
   ourselves to a current version (`3.53.4.0`), since porcupine brings in `3.46.1.3`. It is at 0.0.x,
   so doobie over the same driver is the fallback. Bundling:
   - `sqlite-jdbc` carries SQLite's native library for every platform inside its jar, and extracts
     the matching one at start. Nothing needs installing.
   - The app's image is Debian (`hassio-addons/debian-base`, glibc), and its jlink already
     includes `java.sql`.
   - The fat jar is built once for both arches, so it keeps the Linux x86_64 and aarch64 natives.
     An assembly rule can drop the others (Windows, Mac, FreeBSD, Android, musl) to save size.
3. **What one priority array covers, and what an empty one means.**
   - Per attribute: a "follow the sun" package then owns `color_temp` at a low priority while
     movie mode owns `brightness` above it. That is what Kubernetes' field ownership does.
     Attributes are coupled, though: a brightness implies "on", and "off" drops every other
     attribute. Recommendation: one array for on/off plus one per attribute, with "off" winning
     only from a slot at least as high as the attribute slots it clears.
     A two-level behaviour (ambient below, usage above) must own brightness and colour together,
     or the handover leaves one attribute on the old rule.
   - Empty: fh does nothing, rather than applying a default value. A rule that wants a fallback
     declares it at the lowest priority.
4. **Dev instances.** They get their own copies of the declared values, with entity ids carrying
   a prefix the build knows (`switch.fh_dev_guests`). Dashboards on a dev server show the dev
   device's toggles.
5. **The name that replaces `@fh-dashboard/`.** `@fh/`.
6. **Where a declared value lives: an HA storage helper, or fh's device.** Split by job:
   - **HA storage helpers for values HA can hold itself:** toggle, choice, number, text, datetime,
     counter, timer and schedule.
     - They keep working while fh is down. HA stores and backs them up, and its UI, voice and
       automations change them through HA's own services.
     - fh's existing taps and `c.select` already drive them (#574 is `c.select` over
       `input_select`), so a dashboard needs no new path.
     - Ownership is the instance id in the entity id (`input_boolean.fh_<instance>_guests`), plus
       a label per instance for HA's UI. The id is pinned by creating with that slug as the name
       and then setting the real name.
     - Costs: these are the WebSocket commands HA's own frontend uses, not a documented API.
       They can't be attached to fh's device. A starting value is a service call after the create,
       not `initial`, which HA re-applies at every restart.
   - **fh's device for what only fh can provide:** computed values (a window by the sun), the
     engine's status, override switches, rules, and virtual entities. Its values live in fh's
     store, published retained over MQTT so HA shows them after its own restart, and the store
     wins when the two disagree.

   That is two mechanisms, but each has one job, and the split follows "can HA hold this
   without fh". The M3 spike checks:
   - that a create survives an HA restart (collections save after a 10-second delay);
   - `schedule/create`'s config (weekday blocks that can't cross midnight);
   - whether `options.collection.hash` in the registry detects an edit made in HA's UI.
7. **The app's identity.** Confirm in M2 what the Supervisor exposes (the slug, the container's
   hostname), and that it is stable across updates.
8. **Rights.**
   - The MQTT user decides what fh may publish.
   - The engine's calls go out under the machine token (ADR 0023), since no person is behind them.
   - Check that the app's Supervisor token can read the device registry.
9. **Tracking.** #584 is the roadmap epic. Each milestone gets its own issue when it starts.
10. **A sequence's end, and starting it again.**
    - After the last step the sequence relinquishes its slots, and the rules below it take over.
      A sequence is a way into a state. Holding that state is a rule's job, such as the rule for
      `scene = evening`. The alternative, holding the last step until the trigger turns off, makes
      every sequence a second kind of rule.
    - Starting it while it runs restarts it from the first step, rather than queueing a second
      run or ignoring the start.
    - A sequence's slot shares the priority array with rules, so a sequence that should beat
      "follow the sun" sits above it.
11. **Does a dry run apply the infra loop?** Recommendation: yes. Helpers and rule entities are
    created so dashboards and HA can see them; the state loop only logs. The alternative makes a
    dry run invisible in HA, which defeats the point of looking at it.
12. **Renamed ids.** Terraform's `moved` block is the right shape:
    `moved { from = "stue.lights"; to = "livingRoom.lights" }`. Future work, not v1. Without a
    `moved`, a renamed id is not a build error: the old resource is orphaned and deleted after X
    days (decision 7), and the log says so. A strict "fail if renamed" mode can come later, opt-in.
13. **The release default for an always-true rule.** A sun curve has no condition edge, so
    `atNextEdge` never fires. Recommendation: `after` or `onMeaningfulChange(delta)`, chosen per
    target rather than globally.
14. **When an area or floor expansion refreshes.** Recommendation: at start and on a registry
    change (`watch_registry`), not on every call. An entity that joins the area between refreshes
    is still covered by HA's call-time expansion; the next refresh gives it a `TargetRecord` and
    corrects any drift.
15. **Long-press ramping.** A bounded sequence started on long press and stopped on release is
    the simplest fit; Q10 needs "a sequence can be stopped/relinquished", not only restarted. The
    alternative is a dedicated ramp operation in the event handler.
16. **A relative step's base.** Read the observed brightness, or the rule's desired value, when a
    dim press arrives? Recommendation: observed, clamped to the target's range.
17. **Virtual entities and location.** An instance is one device, so a virtual entity on it
    inherits the instance's area. Recommendation: give it its own device (owned by the instance)
    or set its registry area; otherwise area/floor targeting does not reach it.
18. **Is a virtual entity a rule target?** Recommendation: no by default; rules target its
    members and the entity is a view over a declared value. A virtual-target resolver is opt-in.
19. **Virtual-entity state before the store.** If M8 lands before the SQLite store, an in-memory
    v1 can hold the ratios and remembered sets, with persistence as the follow-up. The target is
    the store: remember/restore must survive a restart.

## Prior art, and the words to borrow

These problems are old. Each source below has names worth reusing, so this project doesn't coin
its own. The words go into `docs/terminology.md` when they land.

- **BACnet** (ASHRAE 135), building automation. Writable points have a 16-level **priority
  array**; a writer **relinquishes** its slot; when all are empty the point falls back to its
  **relinquish default**. Level 8 is **manual operator** and level 1 is manual life safety. Some
  objects also have a **minimum on/off time**, an anti-flapping guard worth keeping for heating
  and fans. This is the closest match: our priorities, overrides and empty-array case are all in
  it. In this repo the word "relinquish" is already a session method (`Session.relinquish`), so the
  terminology entry has to keep the two apart.
- **Kubernetes controllers.** **Desired state** versus **observed state**, a **reconcile loop**,
  **drift**, **level-triggered** (act on what is, not on what changed, which is why a restart
  just works), and in server-side apply, **field managers** owning individual fields. That last
  one is the per-attribute question in Q3.
- **React.** **Reconciliation**, and **controlled versus uncontrolled** components, which is the
  override question in another form.
- **Terraform.** **Resources**, **plan/apply**, **state**, **drift**, **orphans**, and the
  **`moved`** block for a rename. The infra loop is this; the state loop is not.
- **CSS transitions.** **Duration**, **delay**, **interrupting from the current computed value**,
  **per-property** transitions, an inherited default, **`transitionend`**, `none`, and
  `prefers-reduced-motion`. Easing is the part that does not map: HA's `transition` is linear, so
  easing is a sequence.
- **Production rule systems** (OPS5, CLIPS, Drools). The rules whose conditions are true at once
  form the **conflict set**, and **conflict resolution** picks among them, Drools mainly by
  **salience** (priority). Same problem, but they pick which rule fires, not which value a target
  gets.
- **Subsumption architecture** (Brooks, 1986), robotics. Behaviours in layers, where a higher
  layer **suppresses** a lower one's output. It's the same arbitration as a priority array, and
  where "behaviour" as a word for a reusable rule set (M9) comes from.
- **Feature interaction** (telephony, from the 1990s). Features correct on their own that
  misbehave together, such as call forwarding and call screening. It's the name for what M9
  packages will do to each other.
- **Smart-home rule conflicts.** HomeGuard (Chi et al.) calls it **cross-app interference** and
  detects it when an app is installed, which is our build error. The 2023 survey by Huang et al.
  gives a taxonomy of **direct** conflicts (two rules on one device) and **indirect** ones (via
  the environment: a heater rule against a window rule). Priorities settle direct conflicts only.
- **CSS cascade layers.** The authoring side of the same idea: `@layer` order beats specificity,
  so a package's styles sit in a lower layer than the page's. M9's packages could declare their
  priority band the same way.

## Facts from the spike (live HA 2026.10.1, 2026-10-17)

- The entity and device registries record `created_at`, `modified_at` and `labels`.
- This HA has `mqtt` set up. It runs `adaptive_lighting`, `relative_light_group`, and ZHA with Hue
  RWL021/RWL022 dimmers.
- Storage helpers, where Q6's spike starts from:
  - `input_boolean/create` derives the id from the name and appends `_2` on a collision.
  - Creating with the wanted slug as the name, then `update` with the real name, keeps the id.
    The registry's `unique_id` equals the helper's own id.
  - A registry rename (`new_entity_id`) also works, and survives later updates.
  - `update` replaces the whole config.
  - A label is a second call, so create and label together are not atomic.
  - After an update, the registry entry carries `options.collection.hash`.
  - Deleting a helper removes its registry entry too.

## ADRs and docs this touches

- New ADR: automations reconcile (the Model section), in M4.
- New ADR: declared resources (the infra loop), in M3.
- New ADR: transitions and the dispatcher output path, in M4.
- New ADR: the value language is shared with the engine, in M1.
- ADR 0013 (dump): entities on fh's device are left out of the dump; the build's `declared`
  section is synthetic (M3).
- ADR 0015 (library structure): the package rename (M1).
- ADR 0021 (one entrypoint): declared values in the site (M3).
- ADR 0023 (access): who an engine call is attributed to (M4).
- ADR 0030 (subscribe to what we read): rules subscribe the same way (M4).
- `docs/architecture-rendering-pipeline.md`: section 7 (M1), and a sibling doc for the engine.
- `docs/terminology.md`: rule, reconcile, desired state, priority array, relinquish, override,
  declared resource, rule id, dispatcher, settle, instance device and sequence, each when it
  lands.
- The CLAUDE.md files: modules and build commands (M1).
