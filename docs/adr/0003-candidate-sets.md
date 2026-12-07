# ADR 0003 — Candidate sets: static membership, live presence and order

- **Status:** Accepted
- **Date:** 2026-06-24 (consolidated 2026-07-04; rewritten 2026-08-12 when
  query-driven groups were retired)
- **Scope:** `modules/fh-datastar-view` (the Datastar dashboard)

## Context

Most of a dashboard is **static**: each card is composed at build time against a
concrete entity from the dump, so the set of cards is fixed. But some sections
are inherently **live sets** — which members show, and the card chosen per
member, depend on runtime state:

- "every light that is currently **on**";
- "every `device_class: battery` sensor under **20%**";
- a mixed set where the **card differs per entity** (a light gets a slider,
  anything else a read-only card).

Phase discipline (ADR 0001) means this cannot be a build-time comprehension over
live state. It is authored as **data** the renderer evaluates against live
`EntityState`.

The question this ADR answers is *which* data. It first answered it with a
runtime query, and that turned out to be the wrong half to make dynamic.

## The design: `Fill.Set`

**The candidates are decided at BUILD time; the runtime decides only presence
and order.** A set is what fills a card's nodes slot (`Fill.Set`; ADR 0007's
fills), and carries:

- `candidates` — entity ids, in render order, or area or floor ids (`of`, one kind
  per set). An area or a floor has no state, so its guards and order terms name
  every entity they read, and only those wake it;
- `members` — per candidate, a `Choice` of its node (ADR 0034);
- `orderBy` / `limit` — present only when they need live state.

A member is the node alone, or a choice of it by what `by` reads for that
candidate. Written as clauses, `when₁ → n₁, when₂ → n₂`, it is `by` = the
position of the first `when` that holds (`IndexOfTrue` over the list of them,
ADR 0035) with one case per clause; a lone guard is `by = when` with the one case
`true`. A `when` is a condition (ADR 0004) whose unnamed reads read the member,
and a clause with none always holds. **No case holding means the member is not
rendered** — which is why there is no separate presence field, and why omitting
the fallback is how "only while on" is written. The case's position is the
clause that rendered, which a nested set's id carries.

A case carries a COMPLETE node — card, cell, slots, children, inline. Nothing
is shared between cases or members, so a case cannot be wrong about which
member it belongs to, and rendering one needs no lookup or merge. A set nested
inside a member's node is an ordinary child with an ordinary id, so "a tile per
room, each holding that room's lights" needs no new concept.

**A set is a card's whole template**, and its root is that card's root,
written by the library like any card root (ADR 0008): `.build()` is a `group`
(`core/group.pkl`), a card whose template is its one nodes slot, with `fh-group`
among its classes. The members are placed straight into it, so a `ul` of `li`
members is valid HTML.

The derivation that produced this shape — including the compressed wire format
that was built, measured at ~2.5×, and reverted — lived in
`docs/plan-dynamics-one-entity-lifecycle.md` until its decisions landed here and
in ADRs 0004/0007/0013. It is in git history; the part still worth acting on is
issue #108.

### Why the candidates stopped being a query

The original design was `LayoutNode.Dynamic(query, cases)`: a predicate
evaluated against every entity in the house, each match rendered through the
first matching case, with the matched entity injected as a literal `entity_id`
slot per match. It worked, and it had one structural problem that nothing local
could fix.

**A materialised member had no registry facts.** The generated dump gives an
author a typed entity carrying `friendly_name`, `area_id`, `floor_id`,
`device_id`, `entity_category` and its capability attributes. A query match gave
the runtime an `EntityState` — id, state, attributes — and nothing else. So the
same dashboard had two entity lifecycles, and the dynamic one was silently the
weaker: it could not filter on area, could not bake a label, could not know a
light's colour modes.

The cost was visible on the wire. A `slider` in a clause carried four
`reactive: false` transforms (`action`, `key`, `min`, `max`) whose only job was
to look its domain up in a table: a build-time fact, computed at runtime, per
member, because the entity was unknown at build time. Over static candidates
all four are literals.

Three more things fell out of the same change:

- **A frame costs the changed entities, not the house.** Membership was a
  full-map scan per affected group; a set has a reverse index from entity to the
  candidates whose presence it can decide (itself, plus every candidate whose
  guards NAME it).
- **Registry filtering needs no runtime support.** "Lights in the living room"
  is a build-time selection of candidates, so the runtime predicate never had to
  learn about `area_id` — the requirement disappeared rather than being met.
- **Ghost members are impossible.** An entity vanishing is a registry change,
  which already rebuilds every entry. The old open item below is closed by
  construction.

### The runtime's remaining job

- **Presence** — per candidate, the first clause whose guard holds; none means
  absent, and so does an entity HA does not know (no guard runs over it, as in
  `.present()`). Absent means **absent from the DOM**, not present-and-hidden: a hidden
  wrapper ships the bytes anyway and still costs layout and morph work.
  A `where` lands as one guard per candidate, on the wire and in the compile,
  and each candidate runs its own, even one that reads no member and so answers
  every candidate alike. Sharing equal guards' compile, and running a
  member-free one once per decision, both saved nothing measurable
  (`docs/experiments.md`). A guard reading a node variable (`mode.valueIs(x)`,
  alone or beside state in one `q.any`/`q.all`) is the exception to "once per
  version": the set is decided at each viewer's values, kept per values in the
  version's `Shared`, and what is below it is on the page only for the viewers
  it shows (ADR 0033).
- **Order** — `orderBy` is a lexicographic list of `SortTerm`s, each a value read
  per member (`by`, a `ValueExpr`): a property, or a condition's truth, true
  first under `asc`. They are compared only among the PRESENT members, and a
  condition that reads a registry fact sorts at build time by the same rule. An
  ordering that folded entirely to registry facts leaves
  `candidates` pre-sorted and `orderBy` empty, so the runtime compares nothing.
  A value compares numerically when both sides are numbers and as a string
  otherwise (an HA timestamp is UTC ISO, so it sorts as one); NO value —
  `unknown`, `unavailable`, an unreported attribute — sorts last in either
  direction, since as a string it would outrank every timestamp under `desc`.
- **`limit`** — at most this many present members, after ordering. Every
  candidate still ships, because which are cut depends on live values.

A member appearing, disappearing or moving is the same leave-and-place patch
pair. There is no separate visibility path, and no fourth node kind.

**Ordering by a continuously live key is the trap to design against.** It
reorders the DOM whenever any present member crosses a neighbour. The stable
tiebreak is candidate order (the sort is stable over it), `Patches.planHost`
keeps a longest increasing subsequence so one light overtaking three costs one
move. A set carrying a live ordering or a limit is DECIDED whole again, since one
entity moving can reorder its neighbours or push a different member past the
cut; what is sent is still the leaves and places.

### Membership is maintained, not rescanned

Only a CHANGED entity can have moved a candidate's presence, so a frame costs
O(changes) per set. The graph holds the member ORDER, so "the successor of this
arrival" — what an `insert before` needs — is a lookup rather than a sort. A set decided per viewer's values keeps one such
order per distinct values among the live viewers.

The frame boundary is still where the question is asked, because two entities
can move in opposite directions in one tick and each single-entity view of that
reports a change the frame did not make: a set is decided whole at one version
(`MemberGraph.membersOf`) and planned against the list the session holds
(`architecture-rendering-pipeline.md` §4b).

**What a membership change costs.** The store logs the entity that changed,
nothing more. Each session whose screen holds the set plans its host against
the list it holds: a leave per member gone, a place per member arriving or moved,
and a whole-host fill only where nothing can be kept (everything arrived, or the
session holds no list for it). Nothing is rendered when the change lands; each
session renders what it is owed when it pulls (ADR 0012),
through the per-slug render cache, so N viewers of one set cost one render of
each changed leaf member. A member holding nodes (a slider) arrives rendered
per viewer instead, since what its picks show is each viewer's own;
after that its leaves patch through the cache like any others. A set inside a case no session is shown is decided
by nobody, and one inside an inactive state branch (ADR 0007) is structurally
silent.

Three silent failure modes are worth naming, because all three were real bugs:

- **A clause switch whose arriving card binds nothing live** contributes no
  reverse-index edge, so nothing would name it while its bytes moved. A key is
  a member's clause root (an `Ix`, ADR 0011), which exists whatever the card
  renders, so a switch is one key leaving and another arriving, which the set's
  host plans: the change dirtied the set, so a pull plans its host.
- **Every set a pull plans is in `MemberGraph.sources`, a nested one
  under its owner and clause.** Selected from anywhere that left a nested set
  out, the inner set synced, its members moved, and nothing planned it:
  correct ids, correct HTML, zero patches.
- **Where a nested set LIVES is its host's container in the dashboard's
  `TreeIndex` — for the members AND for the container.** That container decides
  which clients a patch may reach: a patch goes only to a viewer who has it
  shown. Two distinct leaks were found one after the other when a nested set
  read as the main page and went to every connected client whether or not they
  were shown its case: the member's, which the reverse index selects, and the
  container's, which a host fill and a departing member's `remove` both name
  directly. Each member's nodes are nodes of the index, so both are placed by
  it whether or not the member is present — a departed member's `remove` is
  scoped like a present one's. A nested set's is its own host's, which may be
  a case inside the member owning it.
  Worth noting how they were found, because it generalises: a unit assertion
  on one placement pinned the first and was blind to the second; the
  two-viewer test in `SetMembershipSuite` — one tab open, one not, one frame —
  is what states the actual property and caught the rest.

One cost remains: **a re-rendered card re-evaluates its slots**, though the
identity slots are memoized (ADR 0004).

## Authoring

`lib/query.pkl` is the only thing that builds a set:

```pkl
q.from(hass.lights(dump.areas.stue.all))
  .where(q.eq(q.stateProp, "on"))
  .caseOf(q.eq(q.prop("domain"), "light"), c.entitySlider)
  .`else`((e) -> c.entityCard(e))
  .build()
```

**One `where`; the build splits it mechanically.** A term is static exactly when
it touches only registry facts, and the fold happens in the Pkl combinators, so
the author never names the seam: a registry term selects candidates and
disappears, a live term becomes a per-member guard. `q.prop(name)` resolves
against the candidates. A name any of them reports live (ADR 0013's
`volatileAttrs`) is a live attribute, whatever the schema calls its own
members. Otherwise it is a registry fact if all of them carry it, a live
attribute if none do, and a build error if only some (unless wrapped in
`q.optional`, which reads missing as null). Carrying it means a property holding
a scalar or null. A capability group or a helper (`l.colourTemp`,
`l.colourModes`) is the schema's, so it never reads as a fact. Without both rules, the schema's names were silently
reserved against HA's: a helper named like an attribute turned a live read into
a build-time read of an object. `q.attr(name)` overrides that
resolution in the one direction it can be wrong: a name that IS a registry fact
but should be read live anyway, because the author wants the value as it is now
rather than as the registry recorded it.

A load-bearing consequence, silent when broken: **the fold drops a branch whose
guard cannot hold BEFORE applying its render lambda.** That is what makes
per-domain dispatch over a mixed set work at all — `c.entitySlider` takes a light, and
a media_player must never reach it.

**Plain Pkl stays the first answer.** A `for` over a typed dump list is still
the right way to render a fixed set of lights; the query language earns its
place only for what static composition cannot do — filtering on live state,
ordering by a live value, counting, limiting, presence. Which rooms exist is
registry data, so "a tile per room" is a plain `for` with a set inside; a set
nested in another set's `render` is for when the OUTER membership is live too
(HA light groups that are on).

**A set can name its leader without rendering anything.**
`q.from(scenes).orderBy(q.desc(q.stateProp)).first().eq(s)` is a condition — the
set's `Present` ids, a `First` step over its live ordering and a comparison with
`s`, the sibling of `count()`'s `Count` step — so a FIXED row of pills can light the scene
activated last (`.active(latest.eq(s))`). Rendering the set with `limit(1)`
would show the leader alone, and ordering the whole row by it would move a pill
under the finger that pressed it. It folds to a constant when the ordering is
registry-only and the first candidate's presence is settled.

**A set can be what a call acts on** (#583): `c.tap.lights.off(lit)`, or
`c.tap.call(service, set)`. The call carries the set's tally (its `Present`
source: candidates and guards), the same value
`count()` gives a label, and the server sends the candidates present at the
press. A label counting the set and the press therefore agree on the rule; only
the moment differs. ADR 0023 has why the route names the set and not its
members.

## What this replaced

`LayoutNode.Dynamic`, `DynamicCase`, the full-map membership scan, `hass.SELF` /
`DynamicEntity` / `isDynamic`, the free predicate constructors
(`domainIs`/`stateIs`/`entityIs`/`lowBattery`/…), the `caseOf` that applied a
render lambda to a placeholder entity, and the slider's runtime
domain-lookup config tier. All deleted; nothing decodes `kind: "dynamic"`.

**Closed by the rewrite:** the open item this ADR carried — a removed entity
leaving a ghost member, because membership was maintained from deltas and
`StateStore` publishes no `StateChange` for a removal. Candidates come from the
dump, an entity vanishing is a registry change, and a registry change rebuilds
the renderer. There is nothing left to go stale.

## Settled, so they are not re-opened

**Cross-set interleaving is not a limitation.** Two sets are two DOM regions, but
`from` takes any `List<hass.Entity>` — concatenate the sources into one set and
dispatch with `.cases(...)`. The only thing genuinely impossible is interleaving
two SEPARATELY AUTHORED sets in different parts of the layout, which is obvious
rather than a flaw.

**Unsatisfiable conjunctions are out of scope.** `state == on AND state == off`
folds to nothing and is not detected. An obvious authoring bug when it happens,
and the rabbit hole gets deep fast — partial orders, attribute ranges,
cross-entity terms. Not worth the machinery.

**The wire is linear in candidates, and that is the trade.** ~982 B per candidate
measured on a real entity card, so an unscoped `q.from(dump.entities.all)` over a
1069-entity house is ~1.8 MB of `dashboard.json` and ~900 ms of eval, where the
old query group expressed the same thing in ~1 KB. It costs eval time, server
memory and editor latency — never client bytes, since `dashboard.json` does not
reach the browser. Scoped sets are cheap and strictly better. Issue #108 tracks
the unbounded case, including the compressed wire format that was built,
measured at ~2.5×, and reverted.

## Consequences

- One card library serves every rendering; a new card type needs no counterpart.
- A set's wire size is linear in its candidates (~459 bytes each), which costs
  eval time and server memory — `dashboard.json` never reaches the browser.
  Nothing the client or the frame loop does is linear in candidates.
- Every entity a dashboard can show has ONE typed, build-time identity. That is
  the property this rewrite existed to get.
- Verified by `PklBuildSuite` (Pkl → wire, including the shipped starter entry),
  `query.test.pkl` (the fold, the authoring surface), `SetSuite` (presence,
  order, limit, nesting, cross-entity guards end-to-end through the real
  `Server`) and `SetMembershipSuite` (the per-member patch machinery).
