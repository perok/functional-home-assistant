# ADR 0003 — Candidate sets: static membership, live presence and order

- **Status:** Accepted
- **Date:** 2026-06-24
- **Scope:** the dashboard model, the runtime's member graph, `lib/query.pkl`

## Context

Most of a dashboard is static: each card is composed at build time against a concrete entity. Some
sections are live sets — which members show, and the card per member, depend on runtime state:
"every light that is on", "every battery under 20%", a mixed set where a light gets a slider and
anything else a read-only card. Phase discipline (ADR 0001) means such a set is authored as **data**
the renderer evaluates against live state. The question is *which* data.

## The design: candidates at build time, presence and order at runtime

**The candidates are decided at BUILD time; the runtime decides only presence and order.** A set
fills a card's nodes slot and carries:

- `candidates` — entity ids in render order, or area or floor ids (one kind per set; an area has no
  state, so its terms name every entity they read);
- `members` — per candidate, a choice of its node (ADR 0033): the node alone, or a case per
  clause, `when₁ → n₁, when₂ → n₂`, the first `when` that holds rendering. **No case holding means
  the member is not rendered** — so there is no separate presence field, and omitting the fallback
  is how "only while on" is written;
- `orderBy` / `limit` — present only when they need live state.

A case carries a COMPLETE node, so nothing is shared between cases or members and rendering one
needs no lookup. A set nested in a member is an ordinary child. **A set is a card's whole template**
(`.build()` is a `group`), so a `ul` of `li` members is valid HTML.

### Why the candidates are not a query

A runtime query over every entity in the house was the first design and is rejected:

- **A match has no registry facts**: the dump gives an author a typed entity with its area, device,
  category and capabilities; a match is a bare state. Two entity lifecycles, the live one silently
  weaker, and every build-time fact (a slider's service and range) computed per member at runtime.
- **A frame would cost the house**; a set has an index from entity to the candidates whose presence
  it can decide.
- **Registry filtering needs no runtime support**, and **no member can go stale when an entity
  leaves HA**: that is a registry change, which rebuilds the renderer.

### The runtime's remaining job

- **Presence** — per candidate, the first clause whose guard holds; none means absent, and so does
  an entity HA does not know. Absent means **absent from the DOM**, not present-and-hidden. A
  `where` lands as one guard per candidate; a guard reading a node variable is decided at each
  viewer's values (ADR 0033).
- **Order** — `orderBy` is a list of terms compared only among the PRESENT members; a term that
  reads only registry facts sorts at build, so the runtime compares nothing. A value compares as a
  number when both sides are numbers, else as text; NO value (`unknown`, `unavailable`, an
  unreported attribute) sorts last in either direction.
- **Aggregates** — a `count()`, `any()`, `present()` or `first()` reads the present ids of its own
  candidate list and guards, or their leader, held once per distinct one by its owner and logged
  when the answer differs. A `first()` holds its present ids in order, folded as a set's are, and
  reads its head. It is not tied to a rendered set over the same candidates, whose members
  also depend on its clauses; a list both shown and counted runs its guards twice (#787).
- **`limit`** — at most this many present members, after ordering; every candidate still ships.

A member appearing, disappearing or moving is a leave and a place; there is no separate visibility
path and no fourth node kind. **Ordering by a continuously live key is the trap to design against**:
it reorders the DOM whenever a member crosses a neighbour. The stable tiebreak is candidate order,
and only the members that crossed are moved, so one light overtaking
three costs one move.

**Membership is maintained, not rescanned**: only a changed entity can move a candidate, so a frame
costs O(changes) per set. Its owner (the slug's step, or the session where a guard or the order reads
a variable) holds every present member in order, past a limit's cut too, and puts each
changed one where a full sort would. A key every candidate reads (an order term naming another
entity, a fetch, a variable a guard or the order reads) is folded over every candidate.

**The owner logs which members changed**, each under its own key with the latest number only, so the
log is bounded by the candidates and a session any number of frames behind reads each once: it takes
the member out and places it before its current successor. More than half of what a set shows
changing logs the set's key, and its host is filled. Nothing is rendered when the change lands, and N
viewers share each render. Rejected: each session comparing the set with its own list of what it
shows, which worked out the same move once per session on every pull, and needed the list trusted
after a lost send; and logging ordered steps, which must all be kept and replayed.

Three silent failures were real bugs, worth naming:

- **A clause switch whose arriving card binds nothing live** has no index edge to name it; the
  member's clause root is a key of its own, so the switch is a leave and a place.
- **Every set a pull plans, nested ones included, must be found from the member graph**: a nested
  set selected from anywhere that left it out moved its members and emitted zero patches.
- **A nested set lives inside its host's container, for the members AND for the container**: a
  nested set read as top-level patched every viewer whether or not they were shown its case. A
  two-viewer test (one shown, one not, one frame) states the property; a unit assertion on one
  placement was blind to the second leak.

## Authoring

`lib/query.pkl` is the only thing that builds a set:

```pkl
q.from(hass.lights(dump.areas.stue.all))
  .where(q.eq(q.stateProp, "on"))
  .caseOf(q.eq(q.prop("domain"), "light"), c.entitySlider)
  .`else`((e) -> c.entityCard(e))
  .build()
```

**One `where`; the build splits it mechanically.** A term touching only registry facts selects
candidates and disappears; a live term becomes a per-member guard. The author never names the seam.
`q.prop(name)` resolves against the candidates: a name any of them reports live (ADR 0013's
`volatileAttrs`) is a live attribute; otherwise a registry fact if all carry it, a live attribute
if none do, and a build error if only some (unless `q.optional`). A capability group or helper is
the schema's, never a fact — without both rules, the schema's names were silently reserved against
HA's. `q.attr(name)` forces a live read of a name that is a registry fact.

**The fold drops a branch whose guard cannot hold BEFORE applying its render lambda** — load-bearing,
silent when broken: it is what keeps a media player from ever reaching `c.entitySlider`.

**Plain Pkl stays the first answer.** A `for` over a typed dump list renders a fixed set; a query
earns its place only for what static composition cannot do — filtering on live state, ordering by a
live value, counting, limiting.

**A set can name its leader without rendering anything**: `….orderBy(…).first().eq(s)` is a
condition, so a fixed row of pills can light the scene activated last without moving a pill under
the finger that pressed it.

**A set can be what a call acts on** (`c.tap.lights.off(lit)`): the server sends the candidates
present at the press, so a label counting the set and the press agree on the rule (ADR 0023).

## Settled, so they are not re-opened

- **Cross-set interleaving is not a limitation**: concatenate the sources into one set and dispatch
  by case.
- **Unsatisfiable conjunctions are out of scope** (`state == on AND state == off` folds to nothing).
- **The wire is linear in candidates, and that is the trade**: ~1 KB per candidate on a real entity
  card, so an unscoped set over a thousand-entity house is ~1.8 MB of build output and ~900 ms of
  eval — never client bytes. Scoped sets are cheap; issue #108 tracks the unbounded case.

## Consequences

- One card library serves every rendering; a new card type needs no counterpart.
- Nothing the client or the frame loop does is linear in candidates.
- Every entity a dashboard can show has ONE typed, build-time identity — the property this design
  exists for.
