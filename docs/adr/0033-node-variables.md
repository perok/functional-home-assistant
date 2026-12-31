# ADR 0033 — A node variable: declared by a node, read by name, chosen per viewer

A node **declares** a named value, a descendant **reads** it by name, and a viewer's choice
**writes** it for that viewer's session. Resolution is up the ancestor chain, at build time
(issue [#209](https://github.com/perok/functional-home-assistant/issues/209)). On the live path a
variable is the session's own source: the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (5, 9).

Its users: a chart's window (`c.history.chooser` declares `window`; every
`c.history.chart(s).fromChooser()` beneath it reads it, so pressing `7d` redraws them all), a tab
bar's open tab (`tab`), the page's open popup (`popups`, ADR 0002), and a light slider's main control
(`control`) — a group's rows that are `.fromChooser()` declare none and follow the nearest one above.

## Context

The window is a per-viewer choice the SERVER must know before it renders: the first HTML is
complete (architecture §0), so a chart cannot be a hole filled after load. The property worth
keeping is that what a render reads is **known before the walk** — which a reference matched by
string convention in the browser, or buried in a CEL string, could not be.

## Decision

### The rules, in one place

1. A node declares variables: a name and the value it holds before anyone chooses. A declaration may
   also OPEN elsewhere: an initial transform over one entity's state, run once as a session opens.
2. A read resolves by name to the nearest node above it declaring that name, once, at build time.
3. A node that declares nothing is transparent.
4. A nested declaration of the same name shadows the outer one for its own subtree, unless the outer
   one is `notShadowed()`: then the nested one is a build error.
5. A node sees its own declarations.
6. The site starts with an empty scope, and an island with that of the `c.islands` it stands in, so it
   sees what the islands around it declare there. A case of a choice — a tab panel, an `If` branch, a popup —
   starts with the scope of the node whose choice it is a case of; a popup's is its island's page card.
7. A candidate set's members read the scope at the set. A node inside a clause declares for its
   member alone: each member's copy is its own declarer.
8. A read with no declarer is a build error naming the node and the variable. So is an island in two places
   that reads a variable declared differently around each.
9. A value is per viewer, kept on the session and addressed by declarer and name, so a write to an
   inner declaration cannot move a reader of an outer one.
10. Two variables are the page's, and no node declares them: `page_path` (ADR 0002) and `viewer_role`
    (ADR 0023). The session sets them.
11. Only a viewer's choice writes any other value — a press of a declared choice, a `v.` link, or what a
    reconnect carries — and every reader in the island that declares it must accept it, or the write is
    refused. An island inside never refuses one.

Rules 2–6 are lexical scoping: where a node stands decides, never where it is shown. Rule 6 keeps
that true for popups, which open from many places and inherit from the page, never their opener. Letting one
see more is #896.

### Across islands

An island is compiled on its own (ADR 0002), and still reads the variables around it. `PlacedIslands` hands
it the declarations in scope at its place (`Dashboard.around`), only those it reads, so an edit of one
rebuilds the islands reading it and no other.

- **The island that declares a variable holds its value**, alone: it checks a value, writes the URL param and
  commits the signal. The parts inside get the value laid over their own (`PagePart.within`), as `page_path`
  is, so no two of them can disagree, and one opened by a navigation has it at once.
- **A choice is one step of the session**, over every part of the page from the outside in, wherever it was
  pressed. The commit goes last, after what each part repaints (ADR 0025).
- **An island inside has to do with any value**, since it can be edited or swapped without the island around it:
  with no case for one it shows its fallback, or nothing, and a fetch with no window for it has no answer.
  So the site never depends on what stands in it.
- **`notShadowed()` is a rule within one island**: every page card declares `popups`, each island its own.

### Declaration

A declaration holds a name, a value before anyone chooses (or **no value**, `{}` on the wire,
since a Pkl `null` property is dropped), whether a choice is mirrored into the URL and pushed as a
history entry (ADR 0005), and an optional initial transform. **No type and no list of allowed
values**: every reader in its island is the authority on what it takes (see Why not).

**An initial transform** is CEL over one entity, run as the session opens; a result every reader
takes becomes that session's starting value, under the viewer's choices and over the default. A
light's slider opens on the head for the mode the light is in. It is read **once**: an open page
never follows the entity, because a head moving under the viewer's finger is worse than a stale one
(a ZHA group reports a false colour mode 59 ms after a temperature command). It is not a choice: no
URL param, so a refresh decides it afresh.

### A reference is a choice over typed cases

A fetch reads a variable by choosing: `Choice[A]` is `Fixed(value)` or `Chosen(by, cases,
otherwise)`. `by` is an expression; the value is the case whose key equals what it reads, else
`otherwise`, else none. A variable's value is a string (it lives in a URL and a signal), so it
PICKS a typed value — a history window — rather than being one. With no `otherwise`, a value no case
takes is refused at the write, and a declared one fails the build. Keys are typed by `by`, and `by`
may read state too (an entity picking a window), but never a fetch.

**Or a fetch takes the value as it is**, where what may be asked cannot be listed: `p.draft.card(v)` asks
about the card that stands where `v` says (ADR 0031). Its reader says at the write whether a value is
one, as a missing case does. Such a value is chosen by a **posted** text (`v.choosePosted(p)`), what the
card's script says at the press, so the declared call names the key and not the value. No pending ask is
written for one, as only the server has read it by then: the press's own busy signal shows the wait.

### A value is per session, addressed to the declarer

Keying by declarer is what makes a shadow safe from the write side. The declared value fills
everything not chosen, so the environment is total and no reader handles a missing one. It travels
inside the fetch snapshot, so answers and the values they were fetched for are one value.

**It arrives three ways and passes one check**: a press of a declared choice; `v.<declarer>.<name>`
on the page URL; and a reconnect's committed values and URL query, which a forgotten session adopts
(a history variable is taken from the URL — after Back, the URL leads). Each is checked
against every reader in the declarer's island; a refused press answers with a refusal (ADR 0024), a refused URL
value or carry is dropped alone, and a session's values are checked again the first time they meet
a new renderer. A choice naming no declaration is inert, not an error — a stale link.

**A write re-renders the readers this viewer is shown, then commits** (ADR 0025): the press writes
the pending ask, the server commits after the repaints, and agreement ends the ask. A clear returns
the variable to what it opened at.

### The control, the tab bar, the highlight

**A control is a node per value**: `c.chooser(c.select(v), new { … })` declares `v` and puts a `tab` node per
option above its readers, each a declared `SetVar` call (ADR 0023), so each has its own busy signal
(ADR 0019). Neither a shipped chooser nor its reader's `.fromChooser()` takes the variable's name,
so the pair cannot drift.

**A tab bar is a variable**: `c.tabs` declares `tab`, and its panel is a match over it, a case per
tab keyed by index. A tab press is a variable write whose reader is the pick; every path that
renders a panel takes its case from the viewer's values.

**A highlight is `v.valueIs(x)` in a bool signal slot** (a link's, whether `page_path` is at or inside
where it goes: `ValueExpr.varTest` names the two), bound to the variable's own pending and
committed signals, which every page already has — so the slot needs no signal, frame or seed of its
own, reads the ask while one is out, and is written for the viewer in the document form.

### A variable is a source

`Value.Var(name)` reads the viewer's value, beside entity, fetch and literal sources (ADR 0035).
**An expression is decided where its most local source lives**: one reading only entities, fetches
and literals is decided once per state version for every viewer; one reading a variable is decided
per viewer. So a variable read stands only where bytes render per viewer — `validate` refuses one
in a call (evaluated once, for the press), in any signal slot (shared by name), and on structure, and a
fetch that asks by one with it.

A pick, a set's guard or order, and a slot's `valueWhile` may read a variable: each is then decided
at the viewer's values, kept in that session's decisions, and what changed logged in its own log; a write
moves it for its writer alone. A decision may not read a fetch whose window a variable chooses,
since a decision asks its fetches every version, whoever is viewing.

## Why not

- **A list of allowed values on the declaration** — built twice and removed: the readers are the
  authority a list could only copy, and a derived control belongs in Pkl, from one list.
- **Totality in the build** — forced authors to enumerate values; a value is untrusted input, checked
  at the write.
- **Doing it in the browser** — the default wins on every refresh, or the page ships a hole.
- **The window as a choice over nodes** — a control over three charts becomes twelve surfaces.
- **Letting the author name a tab bar's variable**, **a tab's label as its value**, **translating old
  `ui.<id>` links** — each a second thing to keep in step for little.
- **Resolving by node id** — authors do not know ids (ADR 0022).
- **A popup whose entity a variable chooses** — everything about a popup relies on its entity being
  known at build; a popup per entity costs nothing while closed.
- **CEL reading variables by name** — opaque to the build; a CEL reads one through a named input.
- **Ordering the walk** — a value is ambient session state, in hand before the walk.
- **Settings in maps beside `vars`** — a setting belongs to the declaration, never a read site.

## Consequences

- **"Opens" means when the document loaded.** A wall tablet keeps the head it opened on; a
  reconnect keeps it too.
- **The render key carries what a node read**, through its slots' values, and stays one entry per
  node: viewers on one value share a render, a viewer on another replaces it.
- **A write is an update, not a first paint**, so a new chart may land after the press; the pending
  ask keeps the press instant (ADR 0025).
- "vars" already means two other things here; prose and types say *node variable*.

## Future work

- **A type, if a variable ever needs one, must be a real one** (`ValueType`), not string enums.
- **A global namespace or a root reference** past a nearer declaration would be Pkl sugar over the
  root's id — never a second resolution rule.
