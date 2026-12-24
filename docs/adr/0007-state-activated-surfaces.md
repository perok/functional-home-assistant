# ADR 0007 — If/else: a pick over state, not a node kind

- **Status:** Accepted
- **Date:** 2026-07-10
- **Scope:** the dashboard model's choices, `PickGraph`, `core/choice.pkl`, `components/base/iff.pkl`

## Context

Dashboards need conditional sections — "the alarm card while armed, a quiet placeholder otherwise":
a **static, author-composed subtree** gated on live state. The hidden branch must be **not rendered
and not live** (its entities' churn produces no render and no patch); the choice is **server truth**,
the same for every viewer, unlike a tab; and a candidate set does not fit, being a per-entity
comprehension rather than a gate around an authored subtree.

## The decision: reuse the tabs machinery literally

A tab group already has the shape an if/else needs: **one stable host element, N alternative
subtrees as the cases of one pick, exactly one rendered in, the others neither rendered nor
streamed.** So an if/else is a choice whose case is picked by a **condition** instead of a viewer's
value:

- **No new node kind.** An `If` is an ordinary card whose root hosts the branch (collapsing when no
  branch holds). Each branch is a node of the tree, and the index records the case holding every
  node, so hidden-branch silence is **structural**, not a guard bolted onto the patch loop.
- **One pick decides a choice**: its `by` is read once and its case looked up; else the
  `otherwise`; neither shows nothing. A chain `iff(p).elif(q)` is "the index of the first condition
  that holds", so the first to hold wins. A popup is such a case too (ADR 0002): there is no second
  kind of conditional subtree.

**The condition is SUBJECT-FREE**, which is why there is no quantifier: an `If` supplies no subject,
so every read in its condition names its own entity and a count carries its own candidates, and
`validate` refuses one that does not. Deciding it is a handful of lookups, and what a pick reads is
exactly known, so a change outside it cannot move the selection. A quantifier over the WHOLE state
map is rejected: `any`, `none` and `all` are comparisons on a count over a NAMED set, which says what
an author meant (ADR 0003).

### Who decides a pick

A pick over state alone is the dashboard's: the slug's step works it out for each frame that
dirties it, before it publishes that frame's snapshot, for every viewer; a pick over the plain
variable is a lookup of the viewer's value; a pick reading a variable and anything else is a
**viewer pick**, worked out by its session's owner at its values, so a state change moving its case
is a flip for exactly the viewers whose case it moves. The split is about who decides, never how a
case is sent: a case is a container like any other (ADR 0012).

**A pick's owner logs it when its case changes**, under the pick's own key (`SourceKey.Pick`): the
step in its snapshot's derived log, at the frame's number, and a session's owner in the session's
own log. A case that comes out equal logs nothing. So a session fills a pick's host exactly when
the pick's key is logged after the numbers its page has, however many frames it was away, and needs
nothing recorded of what it was sent. A pick that went A, B, A while a session was away fills A
again: only the latest matters, and a fill is safe to repeat. Rejected: the first reader working
out a pick and keeping it in the snapshot. A reader still on an older snapshot could make a case
the step never carried, and a later equal case would then log nothing that session ever saw.

A state change dirties a pick through the decision index, and only the pick's key reaches its host,
so a frame touching no condition costs a lookup however many `If`s the page holds, and one that
leaves every case where it was sends nothing. When a session pulls:

1. **Flips**: the host of each pick whose key is logged after the session's numbers, while the
   pick is shown, is filled. A fill is an inner patch of the host — what a tab switch and a popup
   open send too — never a morph of the node, which would weld host to content.
2. **Liveness**: a container contributes what reads a changed entity only if it is visible on this
   session's screen, through the **visibility chain**: every pick above a node holding the case it
   sits in. Inactive branches are never consulted — that IS the no-updates guarantee.

**The crossing edge** — a pick over state whose case holds a pick over a variable (tabs inside an
`If`): its branch is one HTML per selection. The log records only the entity the flip's `by` reads;
each session decides the case and fills the host with its own values, so the branch arrives whole
with that viewer's panel inside it. The trap that bit: a flip rendered with no viewer hands every
viewer the default tab, and only a test of two clients on different tabs across a flip sees it.

### Authoring

A choice fills a nodes slot (`nodeMod.iff(cond)…`, `nodeMod.match(v.value, cases)`); each case is a
node with the id a fixed node would have at its index, hosted at the card's root — a choice is its
card's whole template. The condition comes from `query.pkl`, which is what makes it name its
entities:

```pkl
c.iff(q.entity(dump.e_alarm).stateIs("armed_away"))          // one entity
  .then(c.title("⚠ Alarm armed"))
  .`else`(c.title("All quiet"))

c.iff(q.from(hass.lights(dump.areas.stue.all))                // a named set
        .where(q.eq(q.stateProp, "on")).any())
  .then(c.title("Someone is up"))

c.iff(p).then(a).elif(q).then(b).`else`(x)                     // first to hold wins
```

`iff` also takes a node variable at one value (`c.iff(window.valueIs("30d"))`): then the branch is
each viewer's own and no flip is involved; a chain may mix one `elif` of each kind, which makes it a
viewer pick. A match over a variable (tabs, a select's label, a slider's main controls) has one case
per value, and `validate` refuses a declared value no case takes. `iff` accepts a `Boolean` too, for
a count the build settles. `else` is reserved in Pkl and backticked everywhere (ADR 0006).

## Rejected

- **A dedicated `If` node kind** — duplicates the pick as a second mechanism and needs an
  ancestor-guard map to silence hidden children.
- **Riding the per-viewer selection machinery** (a condition as a synthetic click) — turns a global
  flip into a walk over every session's open set.
- **A per-subtree `condition` beside a default-open flag** — representable nonsense, and members
  that could disagree with their siblings where one `by` read decides all.

## Consequences

- An inactive branch costs nothing: no render, no patch. A flip is a fill of the pick's host.
- The pick is the single "conditionally shown subtree" primitive, decided by a viewer's values or by
  state; new conditional UI picks one, not a new mechanism.
