# ADR 0030 — Subscribe to what we read

The upstream `subscribe_entities` carries the entities the registered dashboards can actually be
woken by, not the whole house.

## Context

With no arguments, `subscribe_entities` sends every state change in the house — 1070 entities on
the dev instance, where a dashboard reads a few dozen — across the wire, through the parse and into
the store, to be found irrelevant one layer up. Filtering HA-side removes the bytes, the parse and
the ingest; a local pre-filter would remove only the last. HA supports an `entity_ids` filter
(undocumented in the WebSocket reference, plain in its source), gating both the opening snapshot and
every later event.

## The decision

The feed holds a signal of the entities wanted — the union over every registered dashboard's
**watched** entities — and re-subscribes when it changes. Below it, the store compares and logs only
the FIELDS some renderer reads (architecture §3).

**The watched set is not the readable set.** What a dashboard may READ (ADR 0023's bound, the
question a viewer's value is held to) walks what is **rendered**. What it must WATCH also walks what
**decides**: a member's guard naming an entity the member does not render, a choice's `by` over
state, the guards of a set a call acts on. Subscribing only to the readable set leaves a dashboard
that paints correctly and then **never reacts** — invisible to any rendering test, because the
first paint is right. The two must not be merged in either direction.

Three constraints the protocol imposes:

- **An empty `entity_ids` means EVERY entity, not none**, so wanting nothing opens no subscription.
- **"Unknown" is the boot value**: no dashboard exists before the first frame lands, and the
  unfiltered opening frame is what fills the store the boot waits for; narrowing takes over once the
  registry exists and never returns to "unknown".
- **An absent filter is omitted, never sent as `null`**, which HA rejects for the whole
  subscription.

**Rotation switches streams rather than overlapping them.** An overlap duplicates events (which the
store absorbs); the gap a switch leaves is not lossy either, for the same reason a reconnect is not
(ADR 0011): a subscription opens with the full state of its set. A subscription that ends on its
own (the socket died) must end the run, or the feed stays dark instead of reconnecting.

**The dump stays unfiltered**: it is what an author writes the NEXT dashboard against, so it offers
every entity, including those nothing references yet. Nothing else iterates the store expecting the
house.

## Consequences

- A house whose dashboards read fifty of a thousand entities stops paying for the other 950 at
  every layer from the socket up.
- The subscription is **derived state**: a reload, a push or a dump refresh re-derives the union and
  rotates it.
- Entities that leave the set keep their last value in the store — harmless, since nothing reads
  them; whether to prune on narrowing is not decided.
- Tested against a fake HA that applies the filter, so a wrong set fails here; a mid-connection
  re-subscribe with a different set against a real HA is still to watch.
