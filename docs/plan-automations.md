# Plan: automations that reconcile (#584)

The roadmap for #584. The house is in the state the Pkl says it should be in: a rule says what
lights, switches and covers should look like given what is happening, fh makes it so after every
change and after every restart, and steps back when a person takes over.

**State:** rewritten 2026-12-24 after the module split, reviewed again 2026-12-25. Nothing is built.
Step 1 needs none of the questions at the end answered.

The first version (`46f91601`) holds the long form of what is only named here: the prior art, the
unified variables, and a full worked example with its JSON.

## The model

- **A rule** says what its targets should be, as a value over the house's state. It is pure: no
  steps, no history, no "then". It runs again whenever something it reads changes.
- **The reconciler** compares what the rules want with what the house reports, and makes the calls
  that close the gap. It acts on what is, not on what changed, so a restart needs no special case: it
  works everything out again and finds little to do.
- **A hold** is a person's change. It keeps the rules off that target until it is released.
- **An event** (a button press) changes one of fh's own values, and rules read that value. Every
  effect on the house goes through a rule.

What fh already has carries most of this. A rule's values are the dashboard's `ValueExpr`, run by the
one `Evaluator` (ADR 0035), so a rule and a card cannot disagree about a condition.

## Decided (2026-10-17)

1. **fh runs the engine itself.** Rules are not compiled into HA automations.
2. **Every running fh is a device in HA**, through MQTT discovery. An instance only creates, changes
   or deletes entities of its own.
3. **An instance's identity** is the app's, or for a dev server an id kept in the workspace's `.fh/`.
4. **Rules are a dry run unless the instance is started with a flag.** A dry run logs what it would
   call and calls nothing: an app option, or a command-line flag on a dev server.
5. **Declared values live at the top level and in dashboards, merged at the top.** One key declared
   twice with different settings is a build error.
6. **An entity that already has the id we would use is adopted, not taken over**: read and called,
   never changed or deleted, with a warning.
7. **Removal waits.** An entity whose declaration went is orphaned, deleted after X days, and kept
   when it is declared again before that.
8. **The engine's storage is SQLite.**
9. **Competing rules are settled by priority.** While a rule's condition is true it holds a slot at
   its priority; the highest wins; with none, fh leaves the target alone.

What changed is *when* they are needed. The first version had 2, 3, 5, 6, 7 and 8 in place before the
first rule ran. None of them is needed to turn on a light, so they now come with the step that uses
them.

## What the review changed

**Whose change was it: by value, not by `context`.** The first version said that a change whose
`context` fh did not make came from a person. HA does not support that:

- An entity keeps the context of the call that changed it for **5 seconds**
  (`CONTEXT_RECENT_TIME_SECONDS`, `helpers/entity.py`, 2026.12.3). After that its reports carry a new
  anonymous one. A lamp ending a 10 s fade, or a Zigbee bulb reporting late, looks exactly like
  somebody at the wall switch.
- A press on a physical switch has an anonymous context too, so "no user" does not mean "not a
  person".

So the reconciler remembers, per target, what it last commanded and when that settles (the fade, and
some seconds):

| Observed | Means |
|---|---|
| what was commanded, within the target's tolerance | nothing to do |
| something else, before it settles | wait |
| settled, and still what it was before the command | the call was lost: try again, a few times, then let go and log |
| settled somewhere else | the device's own answer (a clamp, a rounding): that is now what it is expected to be |
| a move away from what is expected, later, while the rules want the same | somebody else changed it: a hold |
| a change with a `user_id` that is not ours, at any time | a person: a hold at once, unless it is what the rules want |
| `unavailable` | nothing is known; command again when it is back |

The settle time starts again while the value still moves towards the command, so a slow lamp is not
taken for a person. The price of the fourth row: a wall switch or dimmer used during fh's own fade is
taken for the device's answer. fh then leaves the light there, as a hold would, until the rules want
something else.

`context` is then only used where it is certain. The feed drops it today (`EntitiesEvent`, a delta's
`c`), so step 3 starts by decoding it.

**A call names entities, not areas.** The first version sent an area to HA with an `exclude` for each
entity another rule holds. An entity left out of that list by a race is stomped, and the engine
needs the expanded list anyway to compare. Targets are expanded in Pkl from the dump, as `for`
loops and queries do now, and a registry change refreshes the dump and evaluates the site again.
Targets that want the same value go in one call.

A light group is expanded to its members too, and one the dump cannot expand is refused as a target:
a group reports an average of its members, which need not match what was commanded.

**No loops.** A rule may not read what it, or a rule that reads it, sets: the build follows
targets to readers and refuses a cycle. A loop through HA (a group, someone's automation) cannot be
seen there, so a target commanded more than a set number of times a minute is let go, and logged.

**The example contradicted the rule.** Its arbitration table let a manual change at 8 beat a rule
at 12. Higher wins, and a hold is a fixed level: above every ordinary rule, below the ones marked
as safety (a smoke alarm turning lights on).

**One gap:** nothing said "for five minutes". A light that goes off some time after the last motion
is the most common automation there is, and it is in step 4 now.

**Two fh on one house.** Decisions 2 and 3 keep two instances off each other's entities, not off the
same lamp, where each would take the other's change for a person's. A dev server is dry by default
(decision 4), so it takes two flags to get there. One that finds a target moving to values its own
rules never asked for, again and again, stops at the limit above and says so.

## The control dashboard

A dashboard for the automations themselves: every rule, what it wants, what holds it back, and the
means to stop it. It is written in Pkl as any other, with the cards there are, and grows with the
steps:

| From | Shows | Does |
|---|---|---|
| step 2 | each rule: its condition now, what it wants, what its targets report, the last calls and failures, targets given up on; whether this fh acts or is dry | pause everything, or one rule |
| step 3 | each hold: the target, since when, what would release it | release it; hold a target from here |
| step 4 | when a rule next changes its mind by itself | |
| step 5 | which rule has which slot, and what it beat | start and stop a sequence |

**Pause is live, and loses nothing.** The flag is read at the start, and a restart ends every hold, so
without this the only way to stop a bad rule also forgets every change people have made. Paused,
fh makes no calls and goes on observing, holds included. A pause ends when somebody ends it. It
does not survive a restart until step 8; an fh that must stay off is started without the flag.

**How a card reads it.** The engine puts its state in the `StateStore` as entities of its own
(`fh_rule.hall`, `fh_hold.light_hall`, `fh_automations.all`), so conditions, texts and lists work on
them as on HA's, and they move live. HA never sees them: a call to an `fh_` domain is answered by the
engine, before `ServiceCalls`. In step 8 the ones worth it are published to HA under the same names,
so no dashboard changes. To check in step 2: a reconnect to HA fills the store again, and must leave
these alone. The engine still knows no dashboard: `fh-server` connects the two.

**How an author gets it.** `c.automations.dashboard(rules)` in `dashboards`, admin only unless its
access is changed. The rules are in `site.pkl`, so the names come from there and not from the dump.
Its parts are cards too (`c.automations.rule(…)`, `c.automations.holds()`), so a room's page can show
"held by hand until 22:00, tap to release" beside the light it is about, which is where most people
will want it.

## Where the code goes

- `modules/fh-automation`, on `fh-ha` alone: the rules' compiled form, the reconciler, the holds. Pure
  steps over a state, with a thin shell for the feed and the calls. It knows no dashboard, and nothing
  in `fh-dashboard-view` knows it. Its packages are `fh.view.*` like the others, so `Evaluator`
  (`private[view]`) is reachable.
- `fh-server` wires it beside the dashboards, as it does everything that runs next to them.
- **In Pkl** a rule is written against the same `q`, `c.expr` and dump, so its module is in the
  library's package, and `site.pkl` gets `rules`. It goes on the wire beside `dashboards`, and a rule
  that does not build fails alone, as a dashboard does (ADR 0018).

Used as they are: `ValueExpr` and its steps, `Value.Present` for conditions over sets, `StateStore`
and `HaFeed`, `ServiceCalls.asInstance`, the typed dump. New: `Rule`, the target's record (last
command, settle time, hold), a curve step, a clock.

A rule may not read a node variable (`Value.Var`) or a posted value (`Value.Posted`), which belong
to a viewer and a press. The build refuses both.

## Steps

Each is a branch that is green at its end, and useful in the house by itself.

**1. Rules, dry.** `rules` in `site.pkl`, checked and compiled as cards are. The engine reads the live
feed and logs what it would do, once per change of mind. Two rules naming one target is a build error
for now.

```pkl
rules {
  ["hall"] {
    targets = List(dump.lights.hall)
    set = c.iff(q.entity(dump.binary_sensors.hall_motion).stateIs("on"))
      .then(light.on.brightness(40))
      .`else`(light.off)
  }
}
```

The spelling is not settled: `c.iff` builds nodes today, and a value that branches (`q.iff`, or a
`Match` over a condition) is this step's one addition to the value language.

A rule can also say nothing: with no `else` it has no opinion while the condition is false, and fh
leaves the target as it is.

*Done when* a day's log of dry rules beside the house's real automations shows the same decisions.
*Tests:* the reconciler is a pure step, so a property over random rules and states: with nothing
else moving, applying what it asks for leaves nothing more to ask for. The existing evaluator needs
none.

**2. Rules act, and can be stopped.** The flag, and the control dashboard with its pause. Calls
grouped by value, one in flight per target, a failure tried again with a growing pause; each try
counts towards the limit on commands. Tolerances, since a light told 40 % reports 102 of 255, and a
colour temperature sent in kelvin is rounded to the lamp's own unit. The settle time and the limit
on commands. After a restart of HA, look at whether a light first reports what it was before the
restart, which must not be taken for the device's answer. A curve step (`curve(-6, 10, 45, 100)`)
over any number, so a light that follows `sun.sun`'s `elevation` works here, with no clock.
*Done when* fh restarted in the evening puts back a hall light that went off while it was down, and
one room follows the sun without `adaptive_lighting`, and pausing from a phone stops every call at once.

**3. Holds.** The table above. A hold ends when the rule it beat changes its mind through its
condition, or after a time, whichever is first. Every rule has the time, since a condition can stay
true all evening as easily as a curve never ends (question 2). A log line says which target is held,
from when, and what would release it, and the control dashboard shows and releases it. Kept in
memory: a restart of fh ends every hold. An edit of `site.pkl` does not: a hold is its target's, not
a rule's, so it stays while any rule still names the target, and ends when none does or when the
rule it beat is gone or wants something else.
*Done when* a light turned off by hand, at the wall and in HA's app, stays off until then, and a slow
fade is never taken for a person.

**4. Time.** `forAtLeast(5.min)` on a condition, from the state's `last_changed`, which HA sends and
keeps, so it survives a restart of fh. (`EntityState` holds only `lastUpdated` today.) Time of day. The engine wakes itself at the next moment some rule could change its mind,
and otherwise only when the feed moves.
*Done when* the hall light goes off five minutes after the last motion, a restart in between
included.

**5. Priorities and sequences.** Two rules may name one target. A slot per attribute, so one rule can hold the
colour while another holds the brightness, and `off` in a slot clears every attribute below it. Named
levels for packages, the hold's fixed one, safety above it.
*Done when* "movie" and "follow the sun" both name the living room, and leaving "movie" puts the
right brightness and colour back at once.

A **sequence** is a list of settings, each on its targets, and the time between them: lights that
spread outward from the door, a slow wake-up. It fills a slot at its priority, and what it wants
follows from when it started, so it is a value over time like any rule and needs step 4's clock. An
effect is then a Pkl function that returns one. Steps that call something once instead of setting a
state wait until something needs them.
*Done when* the lights of a room come on one after the other from a list, and a rule takes over after
the last.

**6. Declared values.** Toggle, choice, number and text as **HA's own helpers** (`input_boolean`, …):
HA stores them, backs them up, and its app and voice change them, also while fh is down. The
instance id is in the entity id. Adoption and orphans (decisions 6 and 7).
*Done when* a declared "guests" keeps its value over a restart of either, and is deleted X days after
its declaration went.

**7. Buttons.** A device's triggers in the dump, one `subscribe_trigger` per binding
(`HomeAssistantApi.trigger` exists), each setting a declared value. Dimming by hand steps the hold.
*Done when* a Hue dimmer works as it does today, from one function taking the device and the lights.

**8. fh as a device.** MQTT, identity, availability, and with it what HA cannot hold for us: a switch
and a status per rule, and a light that is really several. SQLite when something here must outlive a
restart and HA cannot keep it: a relative group's ratios, holds.
*Done when* one `relative_light_group` is replaced, and stopping fh marks its entities unavailable.

**9. Packages.** Behaviours, effects included, published as the library is.

An ADR for the reconciler is written in step 2, one for declared values in step 6. A guide for people
who write rules, `docs/writing-rules.md`, starts in step 2 and grows with each step.

## Questions

1. **Is the order right?** The change is that a rule acts in step 2, with no MQTT, no SQLite and no
   declared values. *Recommended: yes.* The part most likely to be wrong is telling a person from a
   slow lamp, and this gets it tried in the house before anything is built on it.
2. **How long does a hold last when the rule does not change its mind** (follow the sun, or motion
   all evening)?
   *Recommended: 2 hours, set per rule.* Too short and a dimmed lamp drifts back during a film, too
   long and the room stays off its curve into the night.
3. **fh starts, and a light is not as the rules want. Did somebody change it while fh was down, or
   did it miss a change?** *Recommended: the rules win.* It is what makes a restart need no memory;
   the price is a light somebody turned off during an update coming back on.
4. **A rule with no `else`, whose condition ends: leave the light on, or turn it off?**
   *Recommended: leave it.* "No opinion" has to be sayable for step 5, and an author who wants it off
   writes it. The price is that forgetting the `else` looks like a bug.
5. **Should the first rules be allowed to act on anything but lights?** *Recommended: lights and
   switches in step 2, covers after step 3.* A light flapping is a nuisance; a cover moving on a wrong
   guess is not.
6. **One idea of a variable** (the first version's proposal: node variables and declared values as one
   type with an owner and a place it is kept). *Recommended: not now.* It changes decision 5's flat
   names, and only step 8 has a case for it. #798 is the dashboard's half of it.
7. **What happens after a sequence's last step, and when it is started again while running?**
   *Recommended: it lets go, and starting again starts over.* Holding a state is a rule's job.
8. **Is a restart allowed to end a pause?** *Recommended: yes, until step 8 can keep it.* Not starting
   the instance with the flag is the lasting way. The price is that an add-on update in the middle of a
   pause sets the rules going again; the dashboard says since when fh has been acting.

Settled by the new order, or put off until their step: the MQTT client and the SQLite library (step
8, looked up again then), the package's name, dev instances' copies of declared values (step 6),
renamed ids (step 6), a relative step's base (step 7: what the light reports), where a virtual light
sits in the house (step 8).

## Facts from the house (HA 2026.10.1, 2026-10-17)

- `mqtt` is set up. It runs `adaptive_lighting`, `relative_light_group`, and ZHA with Hue
  RWL021/RWL022 dimmers.
- Helpers over the WebSocket: `input_boolean/create` derives the id from the name (`_2` on a
  collision), so create with the wanted slug and `update` with the real name. `update` replaces the
  whole config. A label is a second call. Deleting a helper removes its registry entry. HA saves a new
  one after 10 seconds, so step 6 checks that a create survives a restart.
- These are the commands HA's own frontend uses, not a documented API.
