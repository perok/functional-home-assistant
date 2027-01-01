# ADR 0016 — What a tap does: per-entity defaults, and more-info as the floor

- **Status:** Accepted
- **Date:** 2026-08-14
- **Scope:** `lib/hass/actions.pkl`, `lib/core/tap.pkl`, `lib/components/`
- **Refines:** ADR 0001, which made a service action a value rather than a Scala domain table. That
  still holds; this decides *which* value, and when there should be none.

## Context

A default click that looks the domain up in a table, with `homeassistant/toggle` as the
else-branch, is wrong for most of a house: on a live instance of 1069 entities, **143 could
actually be toggled**, and the other 87% would render as tappable over a call HA rejects. `lock` is
in that dead set: HA locks have `lock`/`unlock`/`open` and no `toggle`.

## The decision

**A tap is decided per entity, at build time, from a vendored table — and the table is allowed to
say *nothing*.** `hass/actions.pkl` maps a domain to a call, a state-picked call, or **absent**;
a card's default tap is the table's answer, else more-info. Every card calls it `tapAction`, after
HA's own `tap_action`.

**A tap names what it acts on.** A tap is a declared call (ADR 0023) — a service on a target (an
entity, an area, a floor, a set), or this viewer's choice of a node variable — or a plain click
(navigate, close). Its route, its refusal and a state-picked service all read the TARGET, never the
card it sits on, so a card may show one entity and act on another, or act while showing none
(`c.button("Kjøkken", c.tap.toggle(kitchen))`), and the server can allow exactly the calls a
dashboard declares. A button ABOUT an entity is one layer up (`c.entityButton(e)`), a thin layer
over the same card (ADR 0015).

The verbs are HA's, in namespaces that already say "tap": `c.tap.toggle(e)`, `c.tap.default(e)`,
`c.tap.call(service, target)` (`dump.services.light.turn_on`, ADR 0013), `c.tap.activate(x)` for the domains a tap fires (scene, script,
button), typed per domain where a typed verb is wanted (`c.tap.lights.off(scope)`), and
`c.view.moreInfo(e)` / `c.view.navigate(slug)` for what only changes the screen.

**A service that takes no target is `c.tap.run(service)`**, a call whose target has no key. It is a
verb of its own so that leaving a target out by mistake cannot act on more than was meant: a set
that is empty at the press sends nothing, where a call that names none is sent.

**A link out is `c.view.link(address)`**, apart from `navigate` so that a misspelled page is still
refused. It opens a new tab, since a wall tablet's dashboard has no Back button to return by, and
takes only an address with a known scheme, as it is written into script.

### 1. The table says whether, not just which

The table is HA's own model, vendored and checked against a live `/api/services`. **A domain that is
absent has no sensible tap** — the half a lookup-with-fallback cannot express. Some absences are
deliberate: `update` (flashing firmware on a stray tap), `alarm_control_panel`, and the domains
whose value must be *chosen* (`number`, `select`, `text`, `date`). Each opens more-info, which is the
right answer.

**A domain can have a service and still not act on a card's tap.** A lock's card opens more-info:
a stray tap on a wall tablet must not unlock the front door (HA's own tile never locks or unlocks on
a tap). What acts instead are two fixed presses, Lock and Unlock — fixed rather than state-picked,
so a second press while a slow lock catches up repeats the first instead of undoing it.

Adding a domain is a table row; nothing in Scala knows an HA domain.

### 2. State-dependent actions stay a value

A lock needs `unlock` when locked and `lock` when not, so its service is a match over the target's
state, data rather than an expression string. A server-side intent route resolving domain and state
in Scala was rejected: domain knowledge in two places to serve four domains (`lock`, `vacuum`,
`lawn_mower`, `timer`). Revisit if the list outgrows a two-way match.

**You act on what you saw, or not at all.** The server runs the call's declaration again at the
press; where the service reads live state, the page posts the service it last showed (`seen`) and
the server refuses the press when its own answer differs, naming both (ADR 0023). Resolving on the
server at the press ALONE is the version that breaks it: pixels stale, command fresh — the one
combination where a tap does the *opposite* of what was asked, silently. With `seen`, a double tap
on a lock reading "locked" cannot unlock and then re-lock. The markup is the same in both states, so
the card's bytes do not move across a lock/unlock (ADR 0017's handler signal).

Caveat: an `unavailable` lock does not match its special state and offers "lock".

### 3. More-info is the floor

Where the domain has no action, a card's default tap opens **more-info**, so **nothing renders as
clickable-but-dead**: a card either does what its domain implies, or shows everything it knows.
`tapAction = null` is the explicit opt-out.

**A card renders disabled only where the press would be refused**, from two facts that ride the
CALL, not the card: the call's own states (a lock read as `unlocking`; a verb's own list, like the
latch's), and **unavailable**, for any service tap in any domain — one rule, since HA rejects a call
on a dead entity whatever its domain. On the call, every card that sends it refuses alike; a list on
a card once guarded the button opening a confirmation and left the button inside it unguarded.
Unavailability applies to service taps only: more-info is exactly what to open on a dead entity.

The regress this creates is real and silent: more-info's body holds the entity's card, whose default
tap is that same popup. Laziness does not save it, so the body pins its card's tap to the table's
answer, and a Pkl fact holds that line.

### 4. A pressable card with nothing to press is a build error

A blanket-toggle default is the trap: in the amend form a bare button posted `homeassistant/toggle`
with an *empty* entity id. A `c.button` or `c.pill` knows no entity, so it takes a tap or fails the
build; a card about an entity derives one and fails where its domain has none. `c.tap.call(…)` is
the explicit escape hatch for a domain this library does not know. An entity is checked at build
against the kinds the service acts on, a set's candidates each, and a set with no candidates is an
error.

## Consequences

- **Every tap route is a build-time literal except four domains** (ADR 0003's promise).
- **The table can be wrong in exactly one safe direction**: a service HA adds is a missing row →
  more-info. HA does not rename services, for the same reason it does not renumber feature bits;
  re-check `/api/services` when syncing to a newer HA.
- **Deriving the table from the instance** is the obvious follow-up: `/api/services` is per-instance
  truth, so custom integrations would work, but it needs the churn analysis the dump's attributes
  got before it can enter the dump (ADR 0013).
