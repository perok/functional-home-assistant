# ADR 0012 — Each session renders what it is owed

- **Status:** Accepted
- **Date:** 2026-08-04
- **Scope:** the SSE runtime
- **Principles:** "shown" asked when a session reads, scope from what a derivation reads, and
  caches as performance only are the architecture doc's
  [§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (3, 5, 8); this ADR
  owns why each session renders for itself.

## Context

Rendering once per slug for everyone and again per viewer for what differs (a tab, a popup) is a
cost model, and it buys a duplicated pipeline: two selection passes, two caches, and a class of bug
where a fragment reached one and not the other. Addressing one shared render to its audience with a
tag instead needs a second vocabulary (deferred renders, memoised verdicts, per-variant log
entries) for what one sentence says.

## The decision

**The store logs what changed; each session renders what it is owed.** A change is logged once, as
a source key, with nothing planned, rendered or pushed. Each session wakes on a doorbell, reads the
keys after its own position, asks what they reach on its own screen, and patches against its own
record and its own values. A live tick, a variable's change and a reconnect are the same operation
(ADR 0011). No patch carries an audience tag: it exists because the session that sends it asked.

**"Does this client already have these bytes?" is a per-session question.** A session's `holds`
records, per node, the byte-slot values its bytes were rendered from — seeded by the document that
created the session and written only where bytes are SENT to this client. For a node's bytes that
record is a cache: it only saves a morph that would change nothing. What a set's host shows is
not a cache: it keeps the keys it holds, in order, and a pull plans the host against that list — a
fill where none is held, else leaves and places. A pick's host needs no such list: the pick keeps
the numbers its case last changed at, so a pull fills the host when those are after its own (ADR
0007); only a pick reading a fetch is still planned against the list.

**N viewers still cost one render, via a cache rather than a shared pass.** The render cache is per
slug, one entry per node, keyed by the renderer and the node's byte-slot values. Sessions woken by
one ring render each node once between them. It is a memo, not single-flight: sessions rarely miss
together, and a race costs a render, never wrong bytes.

**The key is the values.** A node's patch form is a function of its renderer, its id and the
resolved values of its byte slots; everything else it reads is fixed per renderer, and a fetch or a
variable reaches the bytes only through a slot. So one value answers both questions: a session
compares its `holds` before rendering anything, and the cache is keyed by the same map. Compared as
values, not text, since a section reads `false` and `"false"` differently.

**`holds` never outlives its renderer.** A session's record is stamped with the renderer that
painted it, and every step compares the stamp first: under another renderer it answers as a swap —
a reload when the unpatchable head moved, else a repaint — and never diffs, so values held under
one template are never taken for another's bytes.

**No selection is in a key.** A choice fills a nodes slot, which makes its host structure, and
structure is never a patch target and so never cached; the live part is a leaf beside it whose
bytes mention no selection. A node showing a viewer's choice is just a node: the session renders it
with its own values.

**A fragment is a node's OWN html, never the composed html** (ADR 0008). Structure is not a patch
target; what it holds is addressable in its own right. Structure may still carry SIGNAL slots,
which never become bytes in the element (ADR 0017).

**Visibility is a chain, asked when a session pulls.** A client sees a node when every pick above it
holds the case it sits in, whether a viewer's value or state decides that pick. A host is planned
the same way whoever chose its case: a flip's key is the entity its `by` reads, in the shared log; a
tab press's is the variable, in the session's own log, because one client switching a tab says
nothing about anyone else's DOM. A popup is such a variable (ADR 0002).

## The no-JS path costs nothing

A selection is visible without scripts in the case the page shows and in a cell class lit by a
node variable, written for the viewer in the document form; a tab click is a link and the answer a
fresh document. The renderer already takes the viewer's values, so this needs no key and no branch.

## What it costs

This is a **correctness** design, not a performance one. A slug nobody watches looks up the changed
keys and renders nothing; a slug with N viewers costs one lookup and N pulls whose renders are
shared. The pull's cost is *proportional to viewers* — a clear win for a household, whose idle case
dominates, and a loss at fifty simultaneous tabs, which is worth stating rather than discovering.
Memory: the log is bounded by the house's keys, `holds` is per session, the render cache one entry
per node. The complexity moved from shared-state reasoning, where a wrong answer is silent and hits
everyone, to per-session bookkeeping, which fails one client at a time and visibly.

**If viewer count ever matters**, the unit of sharing is the class of sessions that would receive
the same bytes (same position, same values), and the class is the tunable: memoise a pull per
class, hoist what does not depend on a session into the dashboard step, or keep one baseline
`holds` with per-session divergence.

## A session is a tab, never a user

A session owns a record of what ONE DOM contains, and a user has many tabs, so `conn` is never the
user's id: one identity for two tabs either throws one out or shares a record that describes two
DOMs. Who the user is lives in a separate registry (ADR 0023).

## Rejected

- **A hollow host plus a per-session fill** — two DOM updates for one change, and a render "for
  nobody" leaking a blank tab index into live markup.
- **Baking whatever the connected clients agree on** — bytes that depend on the audience.
- **A tag on every patch, and a variant dimension in the log** — machinery for a question each
  session answers itself.
- **Keying the render cache by `(node, values)` in full** — unbounded; one entry per node, replaced.
- **Entity and fetch versions as the key, with a digest of the bytes in `holds`** — needed a value
  pre-check, an order against stragglers and a hash of every send; the values answer all three and
  measured cheaper (`page` −17% B/op, `resumeMembers` −41%).
- **Keeping N generations per node** — N−1 of them stale values nobody asks for.
- **Rotating the cache on a swap** instead of naming the renderer in each entry — leaves a window
  where a pull from the old renderer writes into the new map. A swap also empties it.

## The rule is the card's shape

A card is a LEAF (no regions — its whole template is what a patch renders) or STRUCTURE (regions),
and the card alone answers which. Every hole is filled by a NODE with an id and a patch of its own,
so a patch at one node cannot reach another's content, and a live BYTES slot on structure is a
build error.
