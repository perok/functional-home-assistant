# ADR 0011 — The live connection: resume, health, and what may never be dropped

- **Status:** Accepted
- **Date:** 2026-07-27
- **Scope:** `modules/fh-datastar-view` (the SSE runtime) and `modules/ha-api`
  (the HA WebSocket transport)
- **Principles:** one numbering, a session's cursor and "a send is one update" are the
  architecture doc's
  [§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (2, 9, 11); this
  ADR owns how a connection keeps them.

## Context

Two connections carry the dashboard, and they fail differently:

- **browser ↔ server**, one SSE stream per open page, pushing HTML fragments;
- **server ↔ Home Assistant**, one WebSocket, feeding `StateStore`.

Every SSE *(re)connect* used to push the dashboard's whole body as one
`datastar-patch-elements`. That cost lands on the case that happens most, because
Datastar's `openWhenHidden` defaults to `false` for GET and its handler aborts the
fetch on `visibilitychange`: **backgrounding a phone tab closes the stream and
returning reopens it**. Every glance at the dashboard was a full-body render,
transfer and morph, even when nothing had changed in the meantime.

Re-diffing after a reconnect cannot help, and the reason was the whole design at the
time. The live path narrowed work twice — a reverse index picked the nodes an entity
touches, then a cache suppressed byte-identical re-renders — but that cache was a
**broadcast log, not a per-client mirror**: one render per slug, diffed against one
cache shared by everyone viewing it. Changes a backgrounded phone missed were still
absorbed by it — they *were* broadcast, to whoever was listening. So from the cache's
point of view that DOM was already current, and what this client had missed existed
nowhere on the server.

Everything here is about supplying that missing information, and about the two
connections' health being observable without either end guessing.

**What has since changed.** The rendering pass is no longer shared: each session pulls
what it is owed and renders it (ADR 0012), so the server keeps a per-client record —
`SessionState`: `holds`, what this client's DOM contains, and `position`, how far the
session has read the logs. A resume is computed from that record and the one number
the client echoes, the last it applied. Losing the session costs a repaint, never
correctness: a reconnect naming a `conn` this process does not have repaints.

Be honest about the size of the win: on a fast LAN it is invisible. It is a
mobile/slow-link optimisation plus a DOM-stability improvement, not a bug fix.

## The design

Four statements everything below rests on. The first is structural and belongs
to ADR 0008; the other three are this ADR's.

> **1. A node's patch carries its own rendering and never the contents of a
> *region*.** A region is filled by other nodes, each addressable on its own.

> **2. Every change to a source goes through a log, and a page is sent what its logs
> name.** A live change, a variable's change and a reconnect are one pull from the
> number the page reached. (A fetch's answer is in no log yet, ADR 0031.)

> **3. The log records WHEN each source last changed, never WHAT it was** nor who was
> shown it. Content is always rendered now.

> **4. A send is one update.** It ends with its number, so a page that echoes `n` has every
> send up to `n` whole. Whatever came after is sent again, so every part of a send must end
> the same however often it is applied.

(1) is what makes a container patchable at all: a tabs host can tick its header
without touching the panel, because the fragment structurally cannot contain it.
(2) is the safety property: a change no log names is sent to nobody. (3) is what lets
one log answer every page, whatever it shows and however long it was away. (4) is what lets a
send be several Datastar events, which cannot be grouped, and still be lost safely midway.

The standing constraint over all three: **a complete update is a fallback, never
a design choice.** Deltas first; wholesale re-send only where the delta genuinely
cannot be computed, and then at the smallest granularity that works — fill one
group, not the body.

### The cursor: a number, and two hashes

The client carries three values, beside the `conn` that names its session:

| value | question it answers | on mismatch |
|---|---|---|
| `headHash` | does the browser's UNPATCHABLE `<head>` still match? | full page **reload** |
| `styleHash` | and the patchable rest of it (theme CSS, `<title>`)? | two **head patches** |
| `send` | up to which change is this DOM current? | what changed after it is **sent again**; a number from before the painting, or never sent, **repaints** |

Everything else is the server's: the session knows which renderer painted its `holds`
and how far it has read the logs (`position`). A `conn` it does not know (a reap) is
resumed from the shared log alone: a session minted for it takes the page's values, and
what the logs name after its echo is sent whole, a host filled the first time a pull
touches it, since nothing says what the page shows. It repaints when the echo is before the
serving renderer's **marker**, `SourceKey.Dashboard(slug)`, which the dashboard's step logs
each time a renderer is installed (nothing else says what painted the page), or past the
head. A number from before a restart is before every marker of this process. A page load
reads the store before the renderer, so its number is never after the marker of a renderer
that did not paint it.

**One numbering orders every change**, and the cursor is a number in it. An HA frame that
changed anything, a viewer's variable and a repaint each take the next number from one
counter, the store's version. A session's own is taken by `StateStore.next`, in the store's
own `Ref.modify`, which returns the snapshot complete up to it, and the send is rendered
from that snapshot: rendered from one read earlier, an HA change landing in between would be
counted as sent and never be. Taking it publishes no frame, so no other session wakes. The
numbers start from the clock, so one from before a restart is older than any of this
process's.

Every send ends with the number of the snapshot it was rendered from, in a frame on the
session's stream, in step order. The client's cursor moves only on that frame, so a client
echoing `n` holds everything that changed up to `n`. A variable's POST stays `204` or its
refusal; its ack is its send on the stream. Putting the number in the POST's response
would hand the client a number whose frames travel on another channel.

They live nested under `_cursor`, and the prefix is load-bearing rather than cosmetic:
Datastar's default request filter is `exclude: /(^|\.)_/`, so nesting them there keeps
them off every request the page makes and the SSE GET asks for them back with an explicit
`filterSignals` include. Before that they were top-level signals, which meant every
action POST carried a cursor for a server that never looks at one.

Two things about that, both silent when wrong and both read off the pinned bundle rather
than the docs. `include` and `exclude` are **ANDed**, so an include alone does not defeat
the default — the SSE options neutralise the exclude with `(?!)`, which makes that include
the WHOLE of what a reconnect can tell the server. And nested signals **merge** rather than
replace (`Nt` keeps an existing object and recurses per key), which is what lets a live
batch patch `{_cursor:{send}}` without wiping the hashes.

`Server.cursorOf` reads all three as ONE decode, so a store that arrives short a field is
a `Left` rather than an absence — `cursorAnomaly` reports it instead of falling silently
back to the document's frozen query params, which serves correct output forever at a cost
nothing reveals.

They ride the channel that already works: Datastar serialises the signals the include
names into a `datastar` query param on the SSE GET. So the server pushes the cursor
alongside each patch batch and it comes back on the next connect for free — no SSE `id:`,
no `last-event-id` handling. A page reload correctly reads as a first connect (its body is
server-rendered fresh, under a new `conn`), and two tabs carry independent cursors.

`headHash` decides *does the browser need a reload*; whether a session's `holds` can be
read at all is the painter's question: a session painted under another renderer repaints.

**The store version is a clock and nothing more:** it orders the source logs and is what
`position` counts. Batch granularity is structural, not hopeful — a coalesced HA frame
arrives as one fs2 chunk and is applied in one `ref.modify`, so one number covers one HA
event-loop tick.

*Not* HA's `last_updated`, which was the first design and is wrong three ways:
removals have no timestamp (an `r` frame is a bare list of ids, so stamping with the
server clock puts two clocks in one ordering and skew silently drops deletions);
`StateStore.merge` can inherit a stale timestamp when a delta carries neither `lu`
nor `lc`, making a real change invisible to a timestamp cursor; and it overloads a
field that exists for the recency guard (`EntityState.stale`), which answers a
different question from "has this client seen it".

### The change ledger

The store keeps one log for the process, beside the values it describes (`SourceLog`, in
`StoreState`, written in the same `Ref.modify`):

```scala
case class SourceLog(
  at:        Map[SourceKey, Long],                 // key -> the version it last changed at
  byVersion: TreeMap[Long, List[SourceKey]]        // and back, so `since` costs what changed
)
def since(v: Long): Iterator[SourceKey]            // the keys changed at >= v
```

A key is a **source**: a field of an HA entity, or the entity (a fetch joins it in the
live-sources plan's later steps). A session's variable is a source too, but its own: it is logged
in the session's own log (`SessionState.log`), which goes with the session, at a number of the same
counter (ADR 0033). A log holds nothing about a dashboard, a node or a screen, and no
value: "what changed", never "what it was" or "who was shown it".

A pull reads the keys after its `position`, from both logs, and asks the renderer's source index what they
reach on ITS screen (`Renderer.owedBy`): the static nodes reading one in a container shown,
the present members' nodes binding one, the sets whose decision one dirties, the hosts of the
picks one decides. The slots that read a key pick the patch, from the CURRENT snapshot: a signal
slot's value is sent as a signal, a byte slot's node is morphed unless its values came out as the
client holds them (ADR 0017). For every host among them it decides the keys
now and plans them against the held list (`Patches.planHost`): a fill when no list is held or
no key can be kept, else a leave per key gone and a place per key arriving or moved, back to
front so each anchor is on the page. The moves are everything outside a longest increasing run
of held positions, searched per session. A host whose keys did not move plans nothing.

**There is no content in the log at all** — not the bytes, not what they were made from, and
not what a host shows. What a given client HOLDS is that client's own record
(`Session.holds`, ADR 0012), each host's keys in the order sent included (`Held.shows`),
which is the only place that question can be answered exactly.

**What is a patch target.** A fragment is a node's **own** html — never the composed html
that includes its children. For a LEAF the own html is the whole rendering — a leaf holds no
regions, so there is nothing else it could be. Two shapes have no own html and are therefore
**never morph targets**:

- **structure** (`Column`/`Row`/`Grid`/`If`/`Tabs`/`Slider` — any card declaring a region),
  whose element contains what it holds;
- a **candidate set root**, a card whose one region is the set, which composes its members and
  whose members are keyed individually.

Excluding them loses nothing, because what they hold is addressable in its own right. It is
also not a separate rule: `validate` rejects a live BYTES slot on structure *because it has
no patch target*. Rendering structure by id would render its whole subtree, hosts included,
so its bytes would depend on which member each descendant host has selected.

**A node whose own html differs between viewers needs no special treatment.** Since the
session renders what it is owed, it renders for its own viewer (its values, the open popup
among them, through `Shared.viewing`) and records what it sent in its own `holds` — no variant
key, no second entry, nothing shared to disagree about. The rule that makes it safe is
statement (1): a node's own rendering contains no region's contents, its own or a child's.

**The log records WHEN, never WHAT.** Content is always rendered now. The log cannot go stale
against a renderer, because it stores nothing a renderer swap could invalidate. The snapshot a
pull renders from is by definition at least as fresh as anything the log could have kept, so
a client that missed five ticks gets the fifth and not the first. And **a path unsure of what
it put in a client's DOM can simply drop that client's `holds` entry**, because an absent
entry there reads as "unknown, send it". The worst outcome of dropping is a redundant
re-send; the worst outcome of a wrong entry is a suppressed change, which is silent and
permanent. A host's list follows the same rule: one the session cannot vouch for is absent,
and the planner fills that host the next time it looks at it.

**The log and `holds` answer different questions.** The log says *this source changed at
V*; `holds` says *these are the values this client's bytes were rendered from* (ADR 0012). A
consequence worth stating because it looks like an optimisation and is not: a source whose
content did not change must NOT be logged (the store compares content, `sameContent`), or
`since` would over-report and every pull would recompute nodes that never changed.

**Everything after `position`, whoever reconnects.** A position is the version of the last
snapshot this session read, whose log is complete up to it, so V is complete. A send the client
did not finish applying is lost whole (below), so a document and a reconnect resume alike.

**The log starts with the process and is complete from there.** Absence means "unchanged
since the process started", which every page served by this process already shows. Nothing
about who was watching enters it, so a session that no stream carried for a while resumes like
any other: there is no gap to detect. A renderer swap repaints because `holds` is in the old
renderer's numbering (`Server.swapAnswer`), not because of anything in the log.

**Two levels of collapse.** Per key (latest-wins, so a thousand alternating ticks leave one
entry). And across the tree: nothing inside a range a plan sends whole — a fill's host, a
placed key, a key leaving — is morphed or planned as well (`TreeIndex.contains`, the fill's
host itself excluded). A range is every clause of a key's id, since the client may hold
either.

**A key that left and came back between two pulls** is held and decided both, so its host
plans nothing for it; what changed inside it meanwhile is owed through its own source keys,
which name its nodes as they name any other.

**Nothing needs pruning.** The log is keyed by source and a key moving leaves its old
version's bucket, so it is bounded by the house, not by elapsed time.

**Nothing in the log reads a clock.** A version orders everything and is the only clock
any correctness argument rests on. The only thing wall time still decides anywhere in the
runtime is how long a session lingers after its stream ends — and that decides how cheap a
reconnect is, never what is correct.

**Who is shown what is asked when a session reads, for that session.** No step decides
visibility for sessions when a change lands: each dashboard's step only carries its decision
cache and rings the doorbell when a key it reads changed (`Renderer.step`), and a change on
nobody's screen costs each woken session a lookup and sends nothing.

### How long a tab may be away, and what each step out costs

One wall clock decides what a returning client is answered with.

| Away for | What is still true | The answer it gets |
|---|---|---|
| **< `LingerWindow` (2 min)** | its session survives (`holds`, `sent`, `position`, its own log) | targeted resume — what both logs name after its position, or after its echo when a send was lost |
| **beyond that, same renderer** | session reaped; a fresh one is minted with empty `holds`, taking the page's committed and initial values and its URL | resume from the shared log: what it names after the echo, whole; every variable is logged in its own log first, so what each decides is sent again (the page's DOM can be ahead of the values it echoes: a fill landed, its commit did not) |
| **past an edit or a restart** | the echo is before the marker | body repaint |

All are correct; each is more expensive than the one before. A reaped session's resume
compares nothing, so it sends a card whole where a live one would compare, and each host
once.

**Why 2 minutes and not 10.** A lingering session costs its `holds` and keeps its values in
every decision cache kept per values (`Sessions.watching`), per absent viewer per slug; it
is what makes the cheap return possible. So the question is *how long is it worth keeping a
viewer's record after it has left*, and 2 minutes answers it for what the constant was sized for: a wifi handover,
a lid, a phone waking. Ten minutes pays five times the retention, per absent viewer per
slug, to widen a band whose only failure is one body render over an already-open stream —
the same work every page load does, and morphed rather than reloaded, so scroll and open
dialogs survive it. A deliberate multi-minute absence is precisely the case where a
repaint is the right answer.

Raise it if a real deployment shows returns clustering in the 2–10 minute band and the
repaint being felt. It is a plain constant, not a policy, and nothing about correctness
moves with it.

**Cost:** a pull reads the keys after its position off the snapshot it took, so it never
serialises against the store, and looks each up once in the source index. Planning is per
session: each host a key reaches on its screen decides its keys (shared per version for a set
or a state pick) and compares them with the held list.

### Structural changes: a key leaves, a key is placed

Every structural patch names its host and a key, so one value gives the bytes and the change
to `holds` (ADR 0012): `Fill` (inner, everything under the host, and its list), `Place`
(before the next decided key, or append) and `Leave` (remove, by the key's id, which every
clause of a member shares).

- A `remove` is **idempotent** — Datastar resolves selectors with
  `querySelectorAll`, so removing an absent id matches nothing.
- An `insert` is **position-dependent**: `before` a neighbour that may itself be gone.
  The planner sends every leave first and places back to front, so each anchor is a key the
  client keeps or one placed a moment ago; a move is a leave and a place, so it needs no
  patch kind of its own.

A clause switch is another key: the member's new clause root leaves the old one's place and
is placed whole. A fill of nothing is a `remove` of the host's children, since an empty
`Inner` is not a well-formed patch.

Two removals that look like exceptions and are not: an entity vanishing from HA
triggers a registry re-evaluation and therefore a renderer swap, which repaints every
session; and a popup close is a variable write, its `remove` sent to that session
alone.

### The head splits in two

What a patch genuinely cannot repair is `<head>`, so the hash is scoped to exactly
that — 12 hex of SHA-256 over the DECODED model (blind to key order and formatting),
excluding `<base href>` because that is per-REQUEST (the ingress prefix), not
per-dashboard. Not over the Pkl source, which is simultaneously too sensitive (a
comment in a theme) and not sensitive enough (a change reaching the theme through an
import would need the whole import graph hashed). A hash rather than a counter
because a counter does not survive a restart, and an add-on restart on an HA update
must not refresh every browser when the theme is byte-identical.

- **`styleHash`** — theme tokens, `tokensDark`, inline `styles`, `title`: exactly
  what `Renderer.themeStyleTag` + the `<title>` render, so a mismatch is repaired by
  `Server.headPatches` — two element patches, no reload.
- **`headHash`** — `<link>`ed stylesheets (the deferred ones too — deferring changes
  when a sheet applies, not that the head names it), the theme's scripts (module
  `src`s and inline bodies), and the `<meta name="theme-color">` pair. None can be
  patched honestly: a `<link>` can be added but not un-applied, a script cannot be
  un-run, and a `<meta>` is markup rather than CSS — which is why exactly those two token VALUES sit
  here while every other token patches with `styleHash`.

`headPatches` is orthogonal to the resume/repaint decision, prepended to whichever
outcome applies, so a re-themed dashboard costs a client its stylesheet rather than
its scroll position and its open popup. Crossing to another dashboard needs none of
this — it is a page load (ADR 0002).

**A connection claims the snapshot it read.** The source log is written in the same update
as the values, so a snapshot's log is complete up to its own version: a resume that read the
keys after its position off that snapshot, and a repaint that painted all of it, both claim
the snapshot's version. A log written apart from the values would let a snapshot name a
version its log does not yet reach, and a position claimed past it skips that change for good.

`Opening.of`, a pure function `Server.openingPatches` runs, picks in this order:
**unpatchable head differs**, or the slug failed ⇒ full page reload and nothing else (the
page is about to re-render itself); **the echoed number is between the painting's and the
last sent** ⇒ resume; **anything else** ⇒ body repaint, naming its `RepaintReason`. The repaint
is the default and every doubt falls back to it — no cursor (an unparseable one reads as
none), a session that painted nothing (an unknown `conn`), `holds` painted under another
renderer, or a number before the painting or past any the session sent. A
repaint is always correct and merely expensive; a wrong resume is silently stale forever.

**...and a session may only be resumed against a record the client has ACKNOWLEDGED.**
`holds` records what was *sent*, which is not the same claim as what was *applied*. A
stream that breaks mid-batch, or a tab frozen while its socket keeps filling, leaves a
session claiming bytes that DOM never received — and because a resume answers from
`holds`, every later one then computes "nothing owed". The tab is stale until its user
reloads, and nothing reports it. This shipped, and the report was "a backgrounded tab
never catches up".

The number is the ack, and it needs no new channel: it is server-set, but it rides
**last** in its send, so a client echoing it demonstrably applied everything in front of
it.

**A send of several events is lost safely (statement 4).** Signals, morphs and list changes are
separate events, and a stream that breaks between two leaves the first applied. The page still
echoes the older number, so all of it is sent again, which is safe because nothing sent again can
double: a signal, a morph, a fill and a leave end the same however often they are applied. Only
placing a member does not, and after a lost send no member is placed: its host is filled.

**What changed after the echo is sent again.** Whatever a lost send carried, some key
after the echo caused, and the logs keep the newest number of every key, so they name it. The
keys both logs name after the echo are read as a pull's are, under the session's CURRENT
values, with nothing of `holds` trusted for what they reach (`Patches.resume`'s `lost`): a signal a
key names is sent, as ever; a node whose HTML one can have moved is morphed uncompared; a host one
decides is filled, since its list says what was sent and not what arrived. A variable's
change lost in flight is so a filled panel, and the opening's signals restate its commit.
Nothing is snapshotted or stamped per send, so any number since the painting resumes; one
before it describes a DOM the painting replaced, and one past `sent` was never sent: both
repaint. That is why **every repaint takes a number of its own**: an edit in a quiet house
changes no HA state, and at an unchanged number a lost repaint would look applied.

**A session with no stream sends nothing.** A step that runs while no stream is attached
(a Back while down) updates `holds` and `sent`, but its frames go nowhere: its number
never reaches the page, so the next opening sends what changed after the echo. There is no backlog to
deliver ahead of the opening, and no order between the two to reason about. OracleSuite's
taps found the case that order broke (Press, Drop, Back) when there was one.

A pull owing nothing sends nothing, its number included.

Two properties make this cheap rather than ruinous, and both are load-bearing:

- **It cannot fire on an ordinary tab switch.** A visibility refetch closes the stream;
  while it is closed nothing is sent, so `sent` stands still and the returning client's echo
  is it. It resumes with what the logs name after its position.
- **The yardstick is `sent`, never `position`.** A pull that owes this client
  nothing advances the position silently and sends no number, so the echo legitimately
  trails the position on any dashboard where an unrendered entity ticks — which is every
  real one. Gating on `position` would repaint almost every reconnect.

An ack is only ever available at reconnect: Datastar serialises signals into a request,
and the SSE GET is the only request that carries them (action POSTs send none). That is
sufficient, because for the DOM to fall behind what we claimed, bytes must have gone
unapplied — which means the stream broke, which means Datastar reconnects and we are
asked. A frozen tab whose socket was never closed lost nothing: its buffered bytes are
still there when it thaws. Loss implies a break implies an ack.

A continuous ack was rejected: a POST per batch per client doubles the request count and
still cannot see the failure, because a client that stops applying also stops acking, so
the server observes only silence — and reading silence needs a timeout, which is the beat
heuristic this ADR retired. An ack channel only reports on clients that are fine.

The reload is a **signal** (`_reload`, turned into `window.location.reload()` by one
`data-effect`), not a patched `<script>`: it reuses the channel already carrying the
cursor and keeps client behaviour in the page shell where the rest of it lives.

**The resume rule: one rule, one candidate set, one snapshot.** The candidates are what
the keys after the session's position reach on its screen, or after the echo when a send was
lost. Nothing sweeps the screen: the log names every change since the
position, and a tab press or a popup renders what arrives itself. A set whose guard or order
reads a viewer's variable is decided at the pulling session's values; `OracleSuite` covers a
guard and an order with `viewer-decisions`, in its property and in directed tests. What each
candidate is sent follows from its slots, as in any pull; a missing `holds` entry counts as
"send", and after a lost send none of `holds` is trusted for them (above). This is the same call a live
tick makes, and a choice too (its key is the session's own), so there is one path to be right
about rather than several that must agree.

That subsumes what used to be three branches. There is no per-session repaint
step: a tab panel is a host a choice decides, planned like any other. And a resumed popup
needs no branch either: its nodes are reconciled on their own ids and the dialog is never
disturbed.

A REPAINT is the one path that has to name the popup. It is not a candidate set: it
replaces `holds` with what it painted, and a repaint that left the popup out left the
dialog showing what it held before the disconnect, with its nodes missing from
`holds`, until some later pull re-sent them. So a repaint morphs the page card's root
(`selector #root`) with the open popup baked into its `popups` node, the walk a page
load makes (`Patches.repaint`): one morph, so the open dialog is reconciled, not
replaced. A popup sent as a second patch would be emptied by the first. A swap's repaint
takes the popup and every tab from the session's variables, rather than from the
request, which is what the stream connected with: a tab clicked or a popup opened since
would otherwise snap back on every edit.

**Why one scalar position is enough despite per-client visibility.** A client may be sent nothing at
all for a change inside a tab it is not looking at, and still have its position advanced past that
change. That is sound because of an invariant every reveal path holds:

> **Every reveal is an unconditional complete fill.** A host swap renders the arriving case
> whole and inner-patches the host; a flip's placement inserts the whole branch. Neither consults a
> version, and nothing incremental ever depends on what a client missed while a subtree was hidden.

So "I have everything through V" needs to be true only of what the client can SEE; anything it
later reveals arrives in full. If a reveal ever became incremental — "send only what changed in
this tab since you last looked" — one position would stop being sufficient and this design would
need one per subtree.

**A popup this dashboard cannot serve needs no branch.** A value no popup has —
renamed, removed, or another dashboard's — is refused where a load or Back reads it
(ADR 0033), and one a session held across a rebuild matches no case, so the `popups`
pick shows nothing and the repaint's morph empties the host like any node it holds.

### The first connect carries no view state

`data-init` fires from `<body>` before Datastar has merged the descendants'
`data-signals`, so that one request carries only what the shell seeds (`conn`, the
committed values) and no cursor. A read of those alone would repaint the body the
document holds, so `Server.Restore` puts the cursor (the number the document was rendered at) on
the `data-init` URL as ordinary query params; every later request carries live signals,
which win wherever both name the same fact. The view state needs neither: a tab's and the popup's are
node variables the page GET recorded on the session (ADR 0033). See ADR 0005 for where
per-connection state lives.

### Nothing may be dropped from a stream that carries a cursor

The number rides the same SSE stream as the patches, and that makes the queueing
policy a correctness question rather than a capacity one. Drop a patch while keeping a
later number and the client claims a send it never applied, so nothing re-sends it. Stale forever, with nothing
observable at the time of the mistake.

**The asymmetry is the whole rule, and it is easy to read backwards.** Dropping a PATCH
while keeping a later number is fatal. Dropping a NUMBER while keeping the patches is
safe: the client echoes an older number, and what changed after it is sent again — bytes, never
staleness. That is also why a stream that breaks mid-batch is safe: the number rides last.

Each dashboard step's subscription, `StateStore.frames`, is subscribed **unbounded** for
the same reason, and for a second one as well: `Topic.publish1` sends to each
subscriber's channel in turn and blocks on a full one, so a bounded subscription there
would let one stalled step stop `HaFeed.pump` and with it the store.

The patch side no longer has a topic to reason about. Nothing is pushed: the step rings a
per-slug `SignallingRef` and each session pulls (ADR 0012), so a slow client
holds up only itself. Coalescing is the RIGHT behaviour there rather than a loss —
`.discrete` collapses versions that land while a session is rendering into one pull, and
that pull is computed against the current snapshot, which is what a slow client should
get.

**The tab hands its session over, it does not reuse it.** A reload is a complete
re-render, so the fresh document's paint is the authoritative statement about that
DOM and the previous session's `holds` describes something that no longer exists —
there is nothing in it worth adopting. What the old id is good for is retirement:
`sessionStorage` (per TAB, and surviving a reload, where a cookie would be
per-browser and make two tabs fight over one session) carries it onto the next
connect as `?prev=`, and the server drops that session unless a stream is still
holding it. Without it a superseded session waits out its adoption window holding
an old `position`, and its values widen what every frame records for as long
as it lingers.

Never reusing the id is what keeps the rest simple: two tabs can never land on one
session, so `holds` always describes exactly one DOM and the displacement rule keeps
its narrow job (a reconnect racing its predecessor's teardown). The not-Held guard
covers the one case the browser creates on its own — a DUPLICATED tab inherits
`sessionStorage`, so the predecessor it names may be very much alive.

What is bounded is the **connection**, not the queue: ember gives every socket write
an idle timeout (60s by default), so a peer that stops reading is torn down and its
subscriptions released with it. A dedicated stall watchdog was tried and removed —
it duplicated that, buying 30s versus 60s of queue growth for a Ref, a Deferred, a
timer and a parameter.

**`{retry:'always'}` on the `data-init` `@get`.** Verified against the pinned v1.0.4
bundle rather than the docs: after the SSE body is consumed it retries only on
`retry === "always"`, so under the default `auto` a 200 whose body simply ends is
"finished" and the client sits there forever. This stream is never supposed to end,
so any end is a reason to reconnect — a property worth having outright rather than
re-derived per kind of end. It also stops a non-200 (a slug since deleted) leaving a
frozen page with no indication: the retries run out and the "connection lost" banner
appears.

**There is no subscription to nest around any more.** The old ordering rule —
subscribe, then read the snapshot, so a change landing between the two is queued rather
than published to nobody — is gone with the topic: a `SignallingRef` hands a new watcher
its current value, so a frame recorded before this stream existed still wakes it. Erring
the other way remains safe anyway: a change caught by both the opening paint and a pull
arrives twice, and a patch is an idempotent morph.

### Keepalives, and the two health concepts

The two connections are **two facts**, and neither end may infer the other's:

1. **server ↔ HA** is server-owned, so the server PUSHES it as the `haDown` signal
   (from `HaFeed.healthy`, which is `connection.isDefined`). The banner renders
   `data-show` off it; no client-side inference.
2. **browser ↔ server** only the browser can observe, so it stays client-side, bound
   directly to Datastar's `datastar-fetch` lifecycle event (`error`/`retrying`/
   `retries-failed`). Transport takes priority, since a dead transport also freezes
   `haDown`.

Both banners ship hidden by an INLINE `display:none` — Datastar is a deferred module,
so the markup paints before `data-show` first runs — and the state assignment is
debounced 600ms, because navigating away aborts the stream and paints "Reconnecting…"
on the outgoing page for an instant.

**The SSE keepalive is a comment, not a signal.** `ServerSentEvent(comment = …)`
renders `: keepalive`, which any conforming parser skips, so it never reaches
Datastar's message handler, never touches the signal store, and never appears as an
event in devtools. Health needs no repeating anyway — the opening restates it with
the cursor and the committed choices, and every transition is pushed. Nor does the
cursor: it moves only with a batch. The comment exists for INTERMEDIARIES, which is the
normal case rather than
the exception (ingress is nginx; the remote path adds a hop), and it is the *cheap*
option: letting an idle connection be reaped costs a handshake plus a GET carrying
every signal plus the opening patches, perhaps 1–2 KB once a minute, against ~2 KB an
hour for the comment.

> **FUTURE:** a direct LAN connection needs no keepalive and we could tell — the
> ingress hop announces itself (`X-Ingress-Path`, already read for `<base href>`) and
> a reverse proxy conventionally sets `X-Forwarded-*`, so it could be sent only to
> connections that arrived through a hop. Not done because the win is ~2 KB/hour and
> a wrong guess is a connection that silently drops once a minute — the failure
> nobody reports, because it still works.

**The HA keepalive is activity-driven.** The WS transport pings only after
`pingInterval` of silence, expressed as a `switchMap` over a `lastActivity` signal:
every received frame cancels the pending sleep and starts it over, so a busy
connection is never pinged and a dead socket — which produces no activity — has
nothing left to trigger it. Traffic arriving mid-ping cancels it, which is right:
that traffic is the liveness the ping was asking for.

**Reconnect is rate-limited, not backed off.** `HaFeed.superviseLoop` is
`repeatEval(runConnection.attempt).meteredStartImmediately(ReconnectDelay)`. The wait
is unconditional, which is the whole reason it cannot spin: a retry policy has to be
told which endings count, and the ending that reconnected instantly was the one
nobody thought to name — a peer that accepts, auths and closes politely, over and
over (measured at 91,070 connect cycles in two seconds before the fix). `fixedRate`
dampens missed ticks, so a connection that outlived the period reconnects at once
while a flapping one is held to one attempt per period: no lifetime to measure,
nothing to reset. Flat rather than escalating because this is one WebSocket to one
local instance where a failed attempt is a refused TCP connect — and escalation gets
the main case backwards, since an HA restart takes about as long as the delay needs to
reach its cap, leaving the dashboard dark for that long *after* the instance is ready.

**Connectivity is logged off the connection signal, not the end reason.** A boolean
alternates, so `changes` cannot swallow a real transition; keyed on the reason it
can, because that stream emits one element per connection END and two ends with the
same cause an hour apart are consecutive elements.

## No RESUME on the HA → server side

`subscribe_entities` has no "since" parameter, so a reconnect always reopens with the
full state of the subscribed set — and that is already free, because `StateStore`
publishes only entities whose content actually changed (`EntityState.sameContent`), and
`EntityState.stale` drops a re-sent state carrying the timestamp we already hold. The
reconnect gap is lossless BY CONSTRUCTION rather than repaired after the fact, and that
is recorded at the three places which guarantee it: `HaFeed.runConnection`,
`StateStore`'s `Ingest.Remove`, and `ServerApp.watchRegistryEvents`. Re-deriving is
strictly stronger than replaying, since it also covers changes no event was ever seen
for. So the browser↔server resume has no HA↔server counterpart to build, and should not
grow one.

What the upstream subscription DOES carry is a scope: it asks for the entities the
registered dashboards can be woken by, not the whole house, and rotates when that set
moves. That is ADR 0030, and it is orthogonal to this one — narrowing changes which
entities arrive, never whether a gap in them can be recovered.

## Still to prove in a browser

The mechanism is verified end to end against a live Home Assistant: a disconnect and
reconnect resumes, and changes made during the gap are synced back — which is the
silent-staleness failure the design exists to avoid. Three narrower properties are
covered at the unit level only. All three fail *visibly* rather than silently, which
is why they are hardening rather than gates:

1. **A member LEAVING a dynamic group across a disconnect is corrected by a `remove`
   patch, not a group morph** — that saving is the point. The trap: membership can
   change from a pure content change (an attribute crossing a predicate) with nothing
   added or removed anywhere, so testing only entity add/remove would miss it. Both
   paths need it — per-entity churn on an established group AND the wholesale path —
   because they plan the host differently. Rejoins are covered by the resume suites.
2. **A parent and a child changing at different versions resume in the right order.**
   The silent failure is a stale container reverting a fresh child; only ordering
   prevents it. Unit-covered by the resume suites.
3. **A reconnect the server cannot resume repaints** — a number before the marker, or one
   it never sent; a forgotten session resumes (`OracleSuite`). Unit-covered via `Opening.of`; what a browser adds is that the repaint restores a correct
   DOM from an arbitrarily stale one.

## Deferred

~~**The per-viewer render memo.**~~ **Landed**, and as one mechanism rather than the two
this section anticipated. Every session renders for itself, and `RenderCache` (per slug,
a memo, one entry per node, keyed by the renderer plus the byte-slot
values it was rendered from)
is what keeps N sessions woken by one ring from rendering the same node N times. It is
deliberately NOT keyed on the store version — a global counter, so one humidity sensor
would invalidate every node on every dashboard — which is the one warning from the
original note that survived into the implementation. See ADR 0012.

**A pull owing nothing sends nothing**, cursor included. A quiet night is comments.

That cost a test seam, worth recording because the same trap is waiting for the next
person: the live test harness used the cursor as its "the batch reached me" marker,
precisely because every connection once got one whether or not it got patches. A client
owed nothing waits forever on that. The replacement is strictly better — gate on the
SERVER having served the frame (every held session's position reaching the store
version, `TestServer.change`), then wait for arrival — because it no longer infers
completion from a wire artefact.

**`data-signals__ifmissing`** — **adopted**, after the spike that explained why it
had failed. The modifier behaves as documented; the constraint is one Datastar
does not spell out:

> `__ifmissing` initialises a signal only if nothing has REFERENCED it yet. A
> read creates the signal (as `""`), after which the seed correctly declines.

Seeding from the panel could never work, because the tabs BAR reads its
selection signals for its highlight and renders first — the signal stayed `""` and the URL mirror
faithfully wrote empty, which is how a deep link lost its selection. Seeding
from the BAR works: a parent's seed reaches its children's readers. Both halves
are pinned by `DatastarMorphContractSuite`.

It costs one prerequisite. A structural node bakes the viewer's selected panel, so
every path that renders one has to know the viewer. Every render path therefore takes
the viewer: its values, the popup among them, which the render's `Shared` carries
(`Shared.viewing`) and a tab's case is looked up from, which is also what makes any variant
machinery unnecessary (ADR 0012).

What it buys: a re-render can no longer overwrite the tab a client actually
chose, which closes the race between a tab click and a patch already in flight.

## Rejected along the way (still guarding the design)

- **A server-side mirror of each client's DOM that must survive.** A session does keep a
  record of what its client holds, and a resume is computed from it and the echoed send.
  What stays rejected is a record the design could not lose: one that would have to be
  durable, reconciled, and correct across a server restart. Losing a session costs a
  resume that compares nothing, or across a restart or an edit a repaint, so the record is
  in memory, dies with the linger, and costs nothing to be wrong about beyond bytes.
- ~~**Persisting the session id across the reconnect.**~~ **Adopted**, once there was
  something worth carrying. The original rejection was about a per-session *cache* whose
  grace window/reaper/cap were most of the work — and it was written when a `Session`
  held only a slug, an open set and a control queue. Now it holds `holds` and `position`,
  so a reconnect inside the linger window is told what moved instead of being repainted,
  and the grace window/reaper the rejection worried about is one `Tenure` value with
  guarded transitions (ADR 0012).
- **Keeping `holds` as each recent batch left it** (`Kept`, up to 256 per session, ~390 B
  an entry), beside a backlog for a session with no stream and a keepalive that moved the
  version. The logs answer the same question with nothing kept per send, and have no cap past
  which a reconnect repaints.
- **A send number of its own as the cursor, and a stamp per `holds` entry** naming the send that
  last touched it. The number said nothing about what changed, so what a lost send carried had to
  be remembered on every node. The stamps stood in for a log that kept only what watched screens
  showed; the source log names every change and answers it alone.
- **A whole send as one event**, so that none of it applies unless all does. Datastar's events have
  one kind and one mode each, so it needs an event of our own. It works, and buys little: the
  number is last already, and the server would still not know which list an older page shows, so
  that list is filled either way. The spike and its numbers are in `docs/experiments.md`.
- **A per-dashboard changelog of places, recorded against the screens being watched.** It
  logged what each frame touched for the union of the watched viewers' screens, so every
  gap in it needed a rule of its own (a stretch nobody watched, a log not yet seeded, a
  value revealed mid-write, a plan per distinct values, a key that left and came back).
  Replaced by the source log: what changed is logged once, blind to screens, and each
  session asks what it reaches on its own. The departing member that once argued for a
  place log is answered by `Held.shows`: a pull plans each host against the list its
  session holds, so a key gone from the decision leaves whatever the predicate says now.
- **Marking a group structural for EVERY membership change** rather than only for
  arrivals. Simpler, and briefly the design — rejected because it re-transmits a whole
  group when one member leaves, the exact cost this exists to remove, on the exact
  link that motivates it. This is the one place the design carries two mechanisms
  where one would do, so the burden is on the arrival case to stay narrow.
- **Tombstoning at every prune site.** Most prune sites are cache invalidations whose
  subtree is being re-supplied by an ancestor morph in the same operation, so a
  tombstone there deletes a live element. Worth keeping on file because "prune the
  cache" and "the element is gone" look like the same event and are not.
- **Exponential backoff on reconnect**, and **a bounded or dropping subscription**,
  and **a stall watchdog** — see the two connection sections above for why each was
  removed rather than tuned.

## Consequences

- Datastar specifics relied upon (signal round-tripping on GET, `_` exclusion, the
  `retry` mode's post-body semantics, `ifmissing`, `datastar-fetch` detail types,
  patching elements inside `<head>` by id) are pinned to **v1.0.4** and were read off
  the bundle rather than the docs. Re-verify on upgrade.
- The source log reaches every position this process handed out, so a reaped session
  resumes too; an edit or a restart repaints.
- The server holds per-client state — `holds`, `position`, `sent`, its own log, the
  viewer's values — for as long as a session lives, which is its stream plus a linger.
  Losing it costs bytes, never correctness (see the rejection above), and none of it
  survives a restart.
- Scaling viewers costs one pull each per frame; the renders behind those pulls are
  shared through the per-slug render cache, so N viewers of one dashboard still cost one
  render of each changed node.
