# ADR 0033 — A node variable: declared by a node, read by name, chosen per viewer

A node **declares** a named value, a descendant's fetch **reads** it by name, and a viewer's
choice **writes** it for that viewer's session. Resolution is up the ancestor chain, at build time.
Issue [#209](https://github.com/perok/functional-home-assistant/issues/209); it replaces the
`settable` draft of [#210](https://github.com/perok/functional-home-assistant/issues/210).
On the live path a variable is the session's own source, and a result reading one is kept per
value of it: the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (5, 9).

Two users: a chart's window — `c.history.chooser` declares `window`, and every
`c.history.chart(s).fromChooser()` beneath it reads it, so pressing `7d` redraws them all — and a tab
bar's open tab, which `c.tabs` declares as `tab` and its panel's choice is picked by.
A slider with main controls — `c.entitySlider(l)` on a light that has colour temperature or colour —
declares `control` the same way, valued by the control's name: its head is a choice, one head
per control, and the pill's switch is a `c.select` of it. A group's rows with main controls declare
their own, which shadows the head's. A slider that is `.fromChooser()` declares none and is a
choice picked by the nearest `control` above it — a group head's or `c.controlChooser`'s — so one
press switches them all; that is the ancestor lookup doing what it is for, not a mechanism of its
own.

## Context

The window is a per-viewer choice the SERVER must know before it renders: the first HTML is
complete (architecture §0), so a chart cannot be a hole filled after load. The value has to reach
`fetchesForPage` before the walk starts.

The property worth keeping is the one architecture §6's barrier leans on: `FetchSnapshot` is total
over the fetches a render reads, which is only expressible while that set is **known before the
walk**. A reference matched by string convention in the browser, or buried in a CEL string, could
not be enumerated there. A declared reference can.

## Decision

### The rules, in one place

1. A node declares variables: a name and the value it holds before anyone chooses. A declaration
   may also OPEN elsewhere: an initial transform over one entity's state, run once as a session
   opens.
2. A read resolves by name to the nearest node above it declaring that name, once, at build time.
3. A node that declares nothing is transparent.
4. A nested declaration of the same name shadows the outer one, for its own subtree only, unless
   the outer one is `notShadowed()`: then the nested one is a build error.
5. A node sees its own declarations.
6. The page starts with an empty scope. A case of a choice — a tab panel, an `If` branch, a popup
   — starts with the scope of the one node whose choice it is a case of; a popup's is the page's.
7. A candidate set's members read the scope at the set. A node inside a clause declares for its
   member alone: each member's copy is its own declarer.
8. A read with no declarer is a build error naming the node and the variable.
9. A value is per viewer, kept on the session and addressed by declarer and name, so a write to
   an inner declaration cannot move a reader of an outer one.
10. Only a viewer's choice writes a value — a press of a declared choice, a `v.` link, or what a
    reconnect carries — and every reader must accept it, or the write is refused.

Rules 2–6 are lexical scoping, as in Scheme, ML or Pkl itself: where a node stands in the tree
decides, never where it is shown. Rule 6 is what keeps that true for popups: one can be opened from
many places, so it inherits from the page whose case it is, never from its opener, which would be
dynamic scoping.

**Declaration.** `LayoutNode.Component.vars: List[Declaration]`, one per name:
`Declaration(name, default, inUrl, initialTransform, inHistory)` — the value it holds before anyone chooses,
whether a choice is mirrored into the URL and pushed as a history entry (ADR 0005), and where a
session opens it instead. In Pkl
a node amends `vars { window.defaultingTo("24h") }`, or `vars { v.startingEmpty() }` for one that
holds **no value** until a viewer chooses: `{}` on the wire (`varMod.noValue`), since a `null`
property is dropped (ADR 0006), and `None` in Scala. A reading of it is then `null` (ADR 0035), a
`match` over it takes its otherwise or shows nothing, which `validate` does not refuse, and
`valueIs` holds for nothing; the viewer's environment omits it, its committed signal is `''` and
the URL names nothing, which no value a viewer can choose spells. A clear returns to it. A `varMod.Declaration` holds the `Variable`
it declares (hidden, so not on the wire); a reader holds only the `Variable`, written without
knowing which node above declares it. The decoder is derived, and `Component.defaults` is the
name → default view most readers want. Nothing else: no type, no list of allowed values (below).

**Initial transform.** `Declaration.initialTransform` (`withInitialTransform(e, cel)` in Pkl): CEL
over one whole entity as `value` (`InitialTransform(entityId, transform)`). It is compiled at
validate through the same scope as every CEL, by one key (`InitialTransform.celKey`), into the
compiled tree (`Ready.Dashboard.initials`), and only looked up after. The page route runs it as it mints the session, and a result every
reader takes (`Renderer.refusals`) becomes `SessionState.initialValues`, under the viewer's
choices and over the default. A light's slider
opens its `control` on brightness, and with `.opensOn(…)` on the head for the mode the light is in
(`.opensOn(List(l.colourTemp, l.colour))`: the first listed axis the light is on wins, and
brightness is always in use, so nothing after it is tried). A workspace sets that order for every
slider at once with `defaults.light.opensOn` (control names, ADR 0015), and `.opensOn(…)`
overrides it on one. It names its
entity rather than reading the declarer's subject, because a slider's declaring node has none (its
head does). A result no reader takes (the light unavailable, no mode yet) is dropped, and the
declared value stands, as for a stale link. It is read **once**: an open page never
follows the entity, because a head moving under the viewer's finger is worse than a stale one (a
ZHA group reports a false `xy` 59 ms after a temperature command,
`docs/issue-zha-group-colour-mode.md`), and following would need state changes to re-decide
picks over a variable, a path only a write has. An initial value is not a choice: no `v.` param, so a refresh
decides it afresh, and the mirror compares to the session's `__initialValue` signal rather than the
default in the shared node bytes; the shell seeds that signal only where a mirror reads it. Its entity is watched (ADR 0030), since it decides what the page shows.

**Reference.** A fetch reads a variable by choosing: `Choice[A]` is the model's one choice,
`Fixed(value)` or `Chosen(by, cases, otherwise)`, with `Case(is, value)`. `by` is an expression, a
variable's value as `p.history.chosen(v, table)` writes it, and the value is the case whose `is`
equals what `by` reads, else `otherwise`, else none. A value is a string, since it lives in a URL
and a signal, so it picks a typed value (a history window, ADR 0031) rather than being one.

- **No case is no value**, with no special case: the fetch asks nothing and its slot reads null,
  shown through the slot's own null handling (its `default`). With no `otherwise`, a viewer's value
  no case takes is refused at the write (`Renderer.refusals`), and a declared one fails the build.
- **`A` is data the build checks whole** and that never depends on the key, so only `by` is an
  expression and `A` needs no `ValueType`. `Choice` is data and deciding is the compile's: `by`
  needs the evaluator, so `Ready.Dashboard.choices` holds each `by`'s run, found by its `inputKey`,
  beside `Choice.table`, each case's value by key.
- **Keys are typed by `by`'s type**, checked in `validate`: text, a bool or a whole number, never a
  real, `dyn` or a list, and each case's `is` that type, once. On the wire `cases` is a list of
  `{"is": <scalar>, "value": …}`, since a JSON object's keys are strings and decoding them by
  another field's type would derive in the decoder: `{"kind": "Chosen", "by": <value>, "cases":
  […], "otherwise": …}`; anything else is the value written down.
- **A set's member is a `Choice[LayoutNode]`** (ADR 0003): the node alone, or chosen by a guard
  read for its candidate, `by` a condition (case `true`) or `IndexOfTrue` over a chain of them (case
  `i` the clause), and no `otherwise`. `Ready` holds each member's `by` compiled beside its nodes by
  case index (`MemberChoice`), decided per candidate by `MemberGraph`.
- **`by` may read state**, so an entity can pick a window, decided per version. Those entities join
  the node's reads: they wake it and its render key carries them, as any entity read does. It may
  not read a fetch, whose answer would need the window first. A decision's window is written down,
  since what a decision reads is fixed at build.

`FetchTemplate` is the authored fetch, its choice unmade; `SlotAsk` is a slot's ask as the TREE
states it; `SlotRead` is that ask resolved for one render, and is still what every cache keys on.

**Resolution** is one walk at validate time carrying a scope stack. A reference resolves to the nearest
declaring ancestor; a container that declares nothing is transparent; a nested declaration of the
same name shadows. No declarer is a **build error** naming the node and the variable. The walk
yields the declared edge and its inverse, `VarGraph.readersOf` — the exact set a write re-renders.

- **A case starts with its choice's scope.** A tab panel or an `If` branch is a case of exactly
  one node's choice, a node below it, so it starts with that node's scope (`Dashboard.varScopes`,
  which the renderer and validation read). A popup is a case of the page node's `popups`, so it
  sees the page's variables and not its opener's, which would let one content resolve differently
  per opener. A chooser above a tab bar reaches the charts in its panels, and a
  nested bar's own declaration shadows the outer one. A write still re-renders only the readers
  this viewer is shown, so a hidden panel's chart is fetched at the new value when it opens.
- **A candidate set's members read the scope at the set.** The candidates, each member's id
  (`LayoutNode.memberSegment`: set id plus entity id) and every id below a member are fixed at
  build time, so each is an ordinary reader: `Dashboard.varScopes` walks every member's clauses
  from the set's scope, a set's reads are resolved per viewer for its present members in the
  clause each is in, and a write re-renders the readers this viewer is shown and swaps the panels
  it selects, a member's included. A set fill or a member's placement asks the member's whole
  subtree's reads, in that clause. What a variable's value is checked against is every clause's,
  since what a node may read does not depend on what it reads now.
- **A declaration inside a clause is each member's own** (#556). Its declarer is a node below the
  member, so its id is static too, and every clause of a candidate gives it the same one: their
  scopes merge, and a choice survives the member moving to another clause. A write moves only that
  member's readers. A member that leaves keeps its choice in the session under that id and shows
  it when it comes back; its URL entry leaves with it, since `data-fh-url` releases a parameter
  when its element leaves the page.

**Naming the declarer.** A choice names only the variable: the server resolves its declarer at
the pressing node, as a read of it is resolved, and the renderer spells the pending ask and a
highlight's signals from the same lookup (`VarGraph.keyAt`). Pkl spells no signal name, so there
is one resolver, `Dashboard.varScopes`.

**One typed value on each side, never a bare name.** A component holds a variable as a
`varMod.Variable`: its `ref` for a chosen window's `by`, `declarer` for a node below, its signals and URL
param spelled from the declarer's own template (`own`) or from below it (`below`), the `selects`
activation of a panel, `defaultingTo(value)` for the node's `vars`, and `choose(value)` for a
declared choice (`choose(null)` clears it). So a component writes the name once, and a misspelt signal cannot exist. The server's half
is `VarKey(declarer, name)`, which owns the same spellings where the server commits, seeds,
adopts a reconnect's values and reads a link, and `VarGraph`, beside `PickGraph` and
`MemberGraph`, owns scopes (set members included), a viewer's environment, readers and the panels
a write selects. `VarSignalNamesSuite` reads a real page's names and holds the two halves equal.

**The value is per session, addressed to the DECLARER** — `Map[(NodeId, String), String]`. Keying
by declarer is what makes a shadow safe from the write side: choosing on an outer panel cannot
move a chart that declares its own. The declared value fills everything not chosen, so the
environment is total over declarations and no reader handles a missing one. It travels INSIDE
`FetchSnapshot`, so the answers and the values they were fetched for are one value, and a lookup
against a different environment is not representable.

**It arrives three ways and passes one check.** A press of a declared choice while the page is
live (`CallDecl.SetVar`, through the call route, below), and `v.<declarer>.<name>` on the page URL, which survives a refresh and is
recorded on the session because a pull has no request to read it off again. The third is a
reconnect: the SSE GET carries the committed values (not their pending asks) and the page's URL
query (`_query`, which `datastar.ts` keeps current), and a session this process forgot (a restart,
a reap) adopts them, where it would otherwise reset every bar to its declared value. A variable the
URL names is taken from the URL: after Back the URL leads its committed value, whose commit may
have been lost with the stream, and the session that made it forgotten. Each is adopted on its own, so one stale value costs only its own variable. A live
session's own choices win over them, since a commit can be lost with its stream. They are read by exact signal name per declaration (`Server.carriedVars`), never by
parsing `_var_<declarer>__<name>`: a declarer's id can itself contain `__` (`s_<sid>__c`). All go through
`Renderer.refusals`: every declared reader must still take it — a fetch with no `otherwise` must
find a case for it, a panel a case. A dashboard edit can refuse what the old dashboard took (a
removed tab), so a session's values are checked again the first time they meet a new renderer,
at whichever of the swap repaint, a reconnect, a pull or a press comes first
(`Renderer.recheck`, `SessionState.checkedBy`); a refused one falls back to its declaration. ADR 0023's bound on the read side holds by
construction: a fetch's entity is written down, so no value can move a chart to the lock on a
`Public` dashboard. A refused write is ADR 0024's 200 of
signals; a refused URL value or carry is dropped with a warning, each on its own
(`Renderer.adopt`), leaving the declared values. Each check runs over the viewer's initial values,
as `SessionState.values` lays them: a choice taken only because another variable opened elsewhere
is taken. A link is not refused whole: it outlives the
layout it was copied from, and a card inserted above can move an id onto a node that cannot take
the value. A choice naming no declaration is
inert, not an error — a stale link after a rename — and an old `ui.<id>` link, a tab's or the
popup's, is not read at all.

**A write re-renders the readers this viewer is shown, then commits** (ADR 0025): the press writes
`_var_<declarer>__<name>__pending`, the server commits `_var_<declarer>__<name>` after the repaints,
and agreement ends the ask; a refusal clears that ask itself. **A clear** drops the viewer's
choice: the variable holds what it opened at again (its initial transform's result, else its
declared value), the commit carries that value, and the URL mirror drops the parameter, as it
does at that value. A clear writes no ask, since `pending || committed` cannot hold "nothing". The committed values are seeded by the document's shell and ride the
opening frame again, both total over declarations at this viewer's values, so a stale control is
corrected and a control never shows the declared value over a linked choice.

**A declaration needs nothing from its card's template.** The shell seeds every pending ask beside
its committed value and clears them all in one effect, since both are the page's for its whole
life. The renderer puts the URL mirror on the declarer's `.fh-cell`, one keyed
`data-fh-url:<name>` per variable, so a param lives as long as what it chooses for (ADR 0005).
Any node can declare, and a control choosing from below it needs no host.

**The control is a node per value.** A `c.chooser(c.select(v))` declares `v` at the select's first
option and puts the select above the cards beneath it; `c.history.chooser` is one over the windows,
`c.controlChooser` one over the main controls. Each option is a `tab` node whose tap is
`Variable.choose`: a declared call of the `SetVar` kind (ADR 0023), posted by `tapMod.post` as a
service call is, the pending ask (`{{{tap.pending}}}`) written first. Its name and value are typed
as plain tokens, since they are spelled into signal names, the URL and a JS string; a choice's
value is a `VarValue`, refused at decode otherwise, and `validate` refuses one placed where
nothing at or above declares its variable. A button per node is what lets each have its own busy signal (ADR 0019). One generic
chooser rather than a card per variable: a card per variable copied the same regions and template.
Neither a shipped chooser nor its reader's `.fromChooser()` takes the variable's name, so the pair
cannot drift.

**A tab bar is a variable.** `c.tabs` declares `tab`, the open tab's index (`"0"`), and its
panel is a `nodeMod.match` over it: a case per tab, keyed by its index, picked by the variable's
value as seen from the bar. Its buttons are `choose(i)` on that variable, so a tab press is a
variable write whose reader is the pick (`VarGraph.panelsSelectedBy`): the write swaps the panel
this viewer is shown and commits after it, and a value no case of every panel it decides takes is
refused like an unparseable window. A `c.select` over a variable keys its cases by its options'
values, so its cycle and its dropdown's label are right in the first HTML for a value like `7d`;
an If over a variable (`c.iff(v.valueIs("30d"))`, ADR 0007) is one case at its value and the
otherwise at every other, so it takes any value. `validate` requires the
variable in scope at the bar and its declared value to be a case's (or the choice to have an
otherwise), and distinct keys per choice: a host is filled by a choice the server knows, a
variable or a condition (ADR 0007). Several bars, and a bar
nested in another's panel, are kept apart by being different declarers. Every path that renders
a panel takes the bar's case from the viewer's values, which the render's `Shared` carries
(`Shared.viewing`, read by `PickGraph.decideByVariable`): a lookup, kept nowhere. A stale
`ui.<id>` param cannot pick a tab.

**A highlight is `v.valueIs(x)` in a bool signal slot**, the one variable read a signal may
hold: `cellClassWhen("fh-chosen", v.valueIs(choice))` on the tab and select buttons. The
variable's committed `_var_<declarer>__<name>` and its pending ask are signals every page already
has (the server writes the commit for every declaration whoever reads it, the shell seeds both),
so the renderer binds the slot to them, `String(($<pending> || $<committed>)) === 'x'`, and the
slot has no signal of its own, no frame and no seed. It reads the ask while one is out, instant
on a press with the spinner until the commit (ADRs 0019, 0025): a patch carrying the class could
arrive after a second press and light two tabs. The document form writes the class for the
viewer, so a page's raw HTML lights the open tab without scripts; the patch form leaves it to the
binding, so patches are the same for every viewer. It is not a reader a write re-renders and not
in the render key. Any other variable read in a signal is refused: a plain `v.value` could bind
the same way and is left until a card needs it.

### A variable is a source

`Value.Var(name)` reads the viewer's value, beside `Literal`, `Entity`, `Fetch`, `Present`, `List`
and `Cel` (ADR 0035): text, resolved up the ancestors as every reference is (rule 2), so a read
with no declarer is a build error naming the slot (rule 8). On the wire `{"kind": "Var", "name":
…}`. In Pkl `v.value` is the reading, and `v.valueIs(x)` the bool reading `value == x`
(`varMod.ValueIs`, a `slotMod.Expr`). The declaration says where the value lives; a write is its
trigger, as a state change is an entity's: it re-renders the variable's readers for that viewer
(`VarGraph.readersOf`, a node's slots' reads beside its fetches'). A slot takes any value, so
only a fetch or a panel refuses one.

**An expression is decided where its most local source lives.** One reading only entities,
fetches and literals is decided once per state version, for every viewer; one reading a variable
is decided per viewer, as that viewer's bytes render. So a read stands only where bytes are
rendered per viewer, a leaf's value slot, and `validate` refuses one:

- in a call's service, target or data, which the server evaluates once for the press (`callErrors`);
- in any signal slot, `cellClassWhen` and `cellStyle` included: a display signal is named by what
  it reads, so every viewer shares it;
- in a structural card's own slots, which are never re-rendered for a viewer.

A choice (a pick) is not a decision there: it is decided per viewer whenever it reads a variable.
Over the plain variable (`c.iff(v.valueIs(x))`, a match on `v.value`) that is a lookup of the
viewer's value. Computing over a variable, alone or with state (`c.iff(v.valueIs(x))` with an
`elif` over a light, or a `match` through steps), it is a viewer pick: `by` read once at the
viewer's values and its case looked up, kept per values in the version's `Shared`
(`PickGraph.decideByViewer`, `Shared.branchAt`) and carried by the dirty rule of the entities
it reads; one reading no entity is never dirtied. A write re-plans each pick reading the key at
the writer's host (the pick's nodes slot, under the variable's key in the index), and a state change moving a viewer pick's case
for some viewers is planned as a flip by those sessions alone (ADR 0007).

A candidate set whose guards or order read a variable is decided per viewer the same way: its
level is `Viewer` at the set's node, so the variable is read as the nodes at or above the set
declare it (`Validate.setErrors` refuses one nothing there declares), and its members and their
order are kept per values (`Shared.setAt`, `MemberGraph.decided`). Everything below such a set is
on the page only as a viewer's `Shared` has it, so each session plans the set's host at its own
values when it pulls, and a write re-plans it for its writer alone. The
guard and order mix variables and state freely, in one condition (`q.any`/`q.all` over `valueIs`
and a comparison).

A slot's `valueWhile` reading a variable is decided per viewer the same way (ADR 0034): its level
is `Viewer` at the slot's node (`Shared.holdsAt`, `Renderer.gateHolds`), kept per values beside the
version's gates, and the slot is the viewer's own like any slot reading one, so a signal slot, an
undeclared variable and a structural card's own slot refuse it as they do any read
(`Validate.slotVarErrors`). A write re-renders the gated node for its writer (it reads the
variable, `Ready.Component.variables`) and the pre-read asks its fetches only for the viewers it
holds for. What stays refused in a decision is a fetch whose window a variable chooses
(`decisionFetchErrors`): a decision asks its fetches every version, whoever is viewing. To lift
it, the decision's fetches would resolve at the viewer's values (the memo's key already carries
them) and `Server.decisionAnswers` would answer with the viewer's env; reopen when a card needs a
decision over a chosen window.

## Why not

**A list of allowed values on the declaration.** Built twice and removed. It bought a generic
refusal at the write — redundant, since the write already asks every reader, and the reader is
the authority a list could only copy — and a control derivable from the declaration, which is real
and belongs in **Pkl**, where one function emits the declaration and its buttons from one list. On
the wire it is a second place for "what is legal" to live, and five buttons against a four-value
list is a dead button the field introduced. It was also a half type system: a `List[String]`
cannot say "a number in a range" or "an entity id".

**Totality in the build.** The first cut enumerated each variable's values so the build's parsed
request map would hold whatever a viewer later picked, which forced every author to list values
they might not have. A value is untrusted input per session; the build checks the DECLARED
values and every option a reader lists, which it does decide, and the write refuses a key no
reader has.

**Doing it in the browser.** A client signal and a POST for a patched chart: no declaration, no
render-key change. It fails on the first paint — the default wins on every refresh, or the page
ships a hole — and it is the second mechanism #210's draft was rejected for.

**Making the window a choice over nodes.** Zero new machinery, since tab bars ship. But a control over
three charts is twelve surfaces with each chart written four times, and one window cannot steer
charts outside its panel.

**Letting the author name a tab bar's variable.** It would let a button elsewhere in a panel switch
tabs, which the declarer token makes possible. Fixed, as the chooser's `window` is, the
declaration and its writers cannot drift; naming it can come when a control needs it.

**A tab's label as the value.** It would survive reordering the tabs, but a label can carry a
space or a `'`, and the value travels in a route segment and a JS string.

**Translating old `ui.<id>` tab links.** Cheap, but a second spelling to keep for as long as any
link exists. An old link lands on the declared tab, which is what a stale `v.` link does.

**Resolving by node id.** Authors do not know ids — they are position-derived (ADR 0022).

**A popup whose entity a variable chooses** (one more-info node, `popups` holding an entity id).
It would be one node for every entity, but the typed bodies, the written-down reads, the signals,
the calls and the fetches all rely on the entity being known at build time, and a popup per entity
under its own id costs nothing while closed.

**Letting CEL read variables by name.** A transform is opaque to static analysis, so a reference
inside one could not be enumerated before the walk — the property this exists to keep. A CEL reads
one through a named input holding `v.value`, which the build sees.

**Ordering the walk.** #209 predicted a declared edge would need topological ordering. It does not:
a value is ambient session state, in hand before the walk, never computed by it.

**Settings beside `vars`, keyed by the same name.** A map per setting (a `starts` map, a
`notInUrl` set) next to a name → value `vars` left every reader of `vars` unchanged, but spread
one declaration over parallel maps, each needing its own "this node declares no such name" check.
A setting belongs to the declaration, never to a read site (one value, one URL param), so it sits
on the `Declaration`, and a setting for an undeclared name cannot be written.

**A declaration that extends its variable.** A `Declaration` subclassing `Variable` would let a
URL setting or an initial transform travel to a reader, which ignores it. It holds the variable
instead.

## Consequences

- **"Opens" means when the document loaded.** A wall tablet that never reloads keeps the head it
  opened on however the light changes. A reconnect keeps it too: the SSE GET carries the committed
  value, and a session this process forgot adopts it as a choice, initial value or not.
- **One place an initial transform does nothing.** Rows that are `.fromChooser()` follow the head, which starts
  from the group entity's state, not each bulb's.
- **The render key carries what a node read, and still one entry per node.** The key is the
  node's byte-slot values (ADR 0012), so a variable a slot reads, or a fetch the variable chose,
  is in it through that slot's value; a choice fills a nodes slot, so its host is structure,
  which is never cached. Viewers on one value share a render and a viewer on another replaces the entry, in
  place: `RenderCache` keeps one entry per node however many values are posted, and two values
  over one node alternate, each re-rendering (`RenderCacheContentionSuite`). For a chart that is a
  mustache splice of SVG already drawn, since `renderNodeById` takes a `FetchSnapshot` and cannot
  fetch or draw. No per-value buckets.
- **A write is an update, not a first paint**, so a new chart may land after the press; ADR 0025's
  pending value keeps the press instant meanwhile.
- **"vars" is taken twice already** — a card's mustache context in `Renderer`, CSS custom properties
  in `theme.pkl`. The field is `vars`, but prose and types say *node variable*
  (`docs/terminology.md`).

## Future work, recorded so it is not rediscovered

- **A type, if a variable ever needs one, must be a real one** — the build's `ValueType`
  (`ValueExpr.scala`), not string enums, with one answer for where it is checked and one for how a
  control is derived.
  Until then the closed set lives in the Pkl that emits the declaration and its control.
- **An author declaring on the page, so a control need not contain its readers.** Today a bar in a
  header cannot steer charts in a sibling column. The page node `root` declares the library's
  `popups` (ADR 0002), and a variable there spells its parameter `v.<name>`, but an author has no
  way to add one. Not built: composition covers the case that exists.
- **A global namespace**, if the root declaration ever reads badly, is Pkl sugar over it — never a
  second resolution rule.
- **Naming the root's declaration from below a nearer one** (`root.popups`). Resolution is
  nearest-first, so a nested declaration hides an outer one of the same name. An author who hides
  their own variable can rename it, and a name the library declares on the author's behalf is
  declared `notShadowed()` instead (`Declaration.shadowable`, off the wire at its default), which
  `validate` holds every node below to, so nothing can hide it. A reference resolved at the root is for the day an
  author must reach past a nearer declaration they cannot rename: Pkl sugar spelling the root's
  id, like the global namespace above, not a second resolution rule.
