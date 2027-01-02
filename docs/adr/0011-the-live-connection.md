# ADR 0011 — The live connection: resume, health, and what may never be dropped

- **Status:** Accepted
- **Date:** 2026-07-27
- **Scope:** the SSE runtime and the HA WebSocket transport
- **Principles:** a numbering per owner, a session's cursor and "a send is one update" are the
  architecture doc's [§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles)
  (2, 9, 11); this ADR owns how a connection keeps them.

## Context

Two connections carry the dashboard and fail differently: **browser ↔ server**, one SSE stream per
open page, and **server ↔ Home Assistant**, one WebSocket feeding the store.

A reconnect is the common case, not the rare one: Datastar closes a GET stream when a tab is
hidden, so **backgrounding a phone tab closes the stream and returning reopens it**. Answering
every reconnect with the whole body makes every glance a full render, transfer and morph. So a
reconnect is answered with what changed after the last send the page applied, and each
connection's health is observable without either end guessing.

On a fast LAN the saving is invisible: it is a slow-link optimisation and a DOM-stability one
(scroll and an open dialog survive), not a bug fix.

## The design

Four statements everything below rests on. The first is ADR 0008's; the other three are this ADR's.

> **1. A node's patch carries its own rendering and never the contents of a *region*.**

> **2. Every change to a source goes through a log, and a page is sent what its logs name.** A
> live change, a variable's change, a fetch's tick and a reconnect are one pull from the number
> the page reached.

> **3. The log records WHEN each source last changed, never WHAT it was** nor who was shown it.
> Content is always rendered now.

> **4. A send is one update.** It ends with its number, so a page that echoes `n` has every send
> up to `n` whole. Whatever came after is sent again, so every part of a send must end the same
> however often it is applied.

(1) makes a container patchable at all; (2) is the safety property — a change no log names is
sent to nobody; (3) lets one log answer every page however long it was away; (4) lets a send be
several Datastar events, which cannot be grouped, and still be lost safely midway.

Over all four: **a complete update is a fallback, never a design choice.** Deltas first; a
wholesale re-send only where the delta cannot be computed, and then at the smallest granularity
that works — fill one host, not the body.

### The cursor: two numbers, and two hashes

| value | question it answers | on mismatch |
|---|---|---|
| `reloadHash` | does the browser's UNPATCHABLE `<head>` still match? | full page **reload** |
| `patchHash` | and the patchable rest of it (the links, the site's stylesheet and script among them, `<title>`, the banners, the modules)? | **head patches** |
| `send`, `own` | up to which shared change, and which of its session's own, is this DOM current? | what changed after them is **sent again**; a pair from before the painting, or never sent, **repaints** |

The hashes are the page's, of its one head. The numbers are a **part's**, a part being one
dashboard the page shows, under its place in the session's list (`_cursor.p0.send`): each part is
rendered from its own dashboard's snapshot, so one number could not say how far both are. A part
is resumed by its own (`Opening.ofPage`); one that cannot be repaints with everything in it, and
leaves the one around it alone. A page has one part today.

**Each owner numbers its own log.** The store numbers the shared sources' changes: an HA frame
takes the next version in the update that writes the values and the log, and a send is rendered
from the snapshot its slug's step published, which its number names — rendered from an earlier read, a change landing in between
would be counted as sent and never be. A session numbers its own events with its own counter: a
choice, a repaint, HA going away or coming back, the opening of a session the server had forgotten.
A send ends with both,
`send` and `own`, so a page echoing them has every shared change up to the one and every own
change up to the other, and a resume reads each log after its own number. The two never meet: the
renderer's marker is a store event, compared with `send` alone. Store numbers start from the clock,
so one from before a restart is older than any of this process's; a session made for a page the
server forgot starts its counter at the page's `own`.

Every send ends with its number, as the last frame on the session's stream; the client's cursor
moves only on that frame. A POST's response never carries it: that would hand the client a
number whose frames travel on another channel. The cursor rides as `_`-prefixed signals, which
Datastar keeps off every request but the SSE GET, which asks for them explicitly.

The version is a clock and nothing more. Not HA's `last_updated`: a removal has no timestamp, a
merged delta can inherit a stale one, and that field answers a different question (the store's
recency guard).

### The change ledger

The store keeps one log for the process, written in the same update as the values: a **source
key** (a field of an HA entity, the entity, a fetch) → the number it last changed at, latest wins.
A session's variables are a source too, logged in the session's own log, which goes with it. A log
holds nothing about a dashboard, a node or a screen, and no value.

A pull reads the keys after its `position` from both logs and asks the index what they reach on
ITS screen; the slots that read a key pick the patch from the current snapshot. What was
sent is not recorded (ADR 0012).

Consequences that hold by construction:

- **The log cannot go stale against a renderer**: it stores nothing a swap could invalidate. A
  client that missed five ticks gets the fifth, not the first.
- **A source whose content did not change must not be logged**, or every pull recomputes nodes
  that never moved.
- **Nothing needs pruning, and nothing reads a clock.** The log is bounded by the house's keys.
  The one thing wall time decides is how long a session lingers — how cheap a reconnect is, never
  what is correct.
- **"Shown" is asked when a session reads, for that session.** A change on nobody's screen costs
  each woken session a lookup and sends nothing.

### What a returning tab is answered with

| Away for | What is still true | The answer |
|---|---|---|
| **< linger (2 min)** | its session (`sent`, `position`, its own log) | what both logs name after its position, or after its echo when a send was lost |
| **beyond that, same renderer** | a fresh session takes the page's values and URL | what the logs name after the echo, whole; every variable is sent again, and every answer of a provider of its own (ADR 0031), which is a new one |
| **past an edit or a restart** | the echo is before the renderer's marker | body repaint |

All are correct; each costs more than the one before. **Two minutes, not ten**: a lingering
session costs its state per absent viewer, and two minutes covers what the constant was sized
for — a wifi handover, a lid, a phone waking. A deliberate absence is where a repaint is right.

### Structural changes: a key leaves, a key is placed

Every structural patch names its host and a key: `Fill` (everything under the host), `Place`
(before the next decided key, or append) and `Leave`. A `remove` is idempotent; an insert is
position-dependent, so a send puts every leave first and places back to front, each anchor a
key the client keeps or one placed a moment ago. A move is a leave and a place.

### The head splits in two

The reload hash covers what no patch can undo: the theme's module `scripts`, which have run.
Everything else the head holds patches: `<title>`, the banners, and through `fhHead` the theme-color,
the linked stylesheets and the site's script. A new sheet is added and the old ones removed only once
it has loaded, so a page is never shown unstyled. The site's stylesheet and script are files named by
their content (ADR 0020), so an edit is another name; the script is one `fhScripts` call, each setup of
it returning its undo. An edit reaches an open page with the first send that needs it: the swap of an
island it shows, a navigation, a reconnect. Both hash the decoded model, not the Pkl source, and a hash
rather than a counter so a restart with an identical theme refreshes no browser.

### A session is resumed only against what the client ACKNOWLEDGED

A session's position says what was *sent*, not what was *applied*. A stream that breaks mid-batch
leaves it past bytes the DOM never received, and a resume from it computes "nothing owed" — a tab
stale until reloaded, reported as "a backgrounded tab never catches up". The send number is the
ack: it rides **last**, so a client echoing it demonstrably applied everything before it.

An ack is only available at a reconnect, and that suffices: for the DOM to fall behind, bytes
must have gone unapplied, which means the stream broke, which means Datastar reconnects and we are
asked. A continuous ack is rejected: a POST per batch per client, and a client that stops applying
also stops acking, so the server sees only silence.

The yardstick is `sent`, never `position`: a pull owing nothing advances the position and sends
no number, so the echo legitimately trails it.

**A send lost midway is safe (statement 4).** What the logs name after the echo is sent again
as it is now. A signal, a morph, a fill and a leave end the same
however often applied; placing a member does not, so after a lost send no member is placed — its
host is filled. **Every repaint takes an own number of its own**, or a lost repaint in a quiet
house would look applied.

**The opening's signals follow the same rule as its HTML**: what happened after the echo, and
nothing else. The session's log names the variables that moved since, and each is committed with its
ask ended; whether HA is down is told where it changed, or was told at a number the page does not
echo. So a page just loaded is sent its cursor alone, and one whose session is forgotten everything.
This holds only while every event that tells the page something takes a number and the page is given
it: a choice that moves no HTML has its number on its commit, and HA's health is a step of the
session like any other. A choice of what is chosen already moves nothing and takes none, since the
page ends that ask itself (ADR 0025).

**The cursor is sent on every connect, the page's own number or not.** Datastar reports a request
once, as it starts, and nothing when a retry succeeds, so the first patch is what takes
"Reconnecting…" down, at once: only putting it up waits, so that a blip is not seen. The document's cursor is also on a URL, not in a signal the next reconnect
would carry (below).

So a connect that has told nothing for five seconds is not being answered, and the banner says
"Reconnecting…". Nothing else would: a browser has six connections for a server over plain HTTP, and a
request that waits for one neither fails nor ends. A press that waits so, past the time the server
answers any call in (ADR 0019), is said in a toast, since the stream may be well meanwhile (`shell.ts`).

A session with no stream sends nothing: its frames go nowhere, and the next opening sends what
changed after the echo. There is no backlog, and no order between the two to reason about.

### One rule for a resume

A resume is the same call a live tick makes: the keys after the position (or the echo) reach
what they reach on this screen. A repaint is the one path that names the popup: it morphs the page
root with the open popup baked in, so the dialog is reconciled, not replaced.

**One scalar position is enough despite per-session visibility**, because **every reveal is an
unconditional complete fill**: a host swap renders the arriving case whole. A client needs to be
current only on what it can SEE; if a reveal ever became incremental, one position would stop
being enough.

### The first connect carries no view state

`data-init` fires before Datastar has merged the page's signal seeds, so the first SSE request
carries no cursor; the page therefore puts the cursor on the `data-init` URL as query params, and
every later request's live signals win. View state needs neither: it is the session's (ADR 0033).

### Nothing may be dropped from a stream that carries a cursor

Dropping a PATCH while keeping a later number is fatal: the client claims a send it never applied,
and nothing re-sends it. Dropping a NUMBER while keeping the patches is safe: the client echoes an
older number and is sent the rest again. Hence the store's frames are subscribed unbounded (a full
bounded channel would also stall the store), and a slow session holds up only itself: it pulls,
and pulls coalesce onto the step's newest snapshot.

### A reload hands the session over, never reuses it

A reload's document is the authoritative statement about its DOM, so the old session has nothing
worth adopting; the tab passes the old id (`sessionStorage`, per tab) as `?prev=` and the server
retires it. Never reusing an id keeps "one session, one DOM" true. The connection, not a queue, is
what is bounded: a peer that stops reading times out.

The editor's preview (ADR 0037) is a page in the editor's tab, so it has the same `sessionStorage`. It
keeps its id under a key of its own: under one, the preview writes last, and the editor's reload would
retire the preview's session and leave its own to linger with its draft.

A navigation hands nothing over: the page keeps its session, whose state starts over on the target
(ADR 0002) and opens as a page load would, never resumed, since the page's cursor is the old
renderer's. The parts both pages are in, the root at least, are not opened at all: they go on as they were.

The SSE request retries **always**: under the default, a 200 whose body ends is "finished" and the
page would sit there forever.

### Two health facts, observed where they can be

1. **server ↔ HA** is the server's, pushed as a signal in a numbered send; no client inference.
2. **browser ↔ server** only the browser can observe, from Datastar's fetch lifecycle. Transport
   wins, since a dead transport also freezes the other.

The SSE keepalive is a comment, for intermediaries (ingress, a proxy) — cheaper than letting an idle
connection be reaped. The HA keepalive pings only after silence. **HA reconnect is rate-limited,
not backed off**: a fixed minimum period cannot spin (a peer that accepts and closes politely once
reconnected 91,070 times in two seconds), and escalation would keep the dashboard dark after an HA
restart that has already finished.

### Nothing written waits for more

The server's sockets have `TCP_NODELAY` on (`ServerApp.listening`), which Ember leaves off. TCP otherwise
holds a small write back while an earlier one is unconfirmed (Nagle's algorithm), and the other end
confirms a lone one only after about 40 ms (delayed ACK). A page and a stream's event are both several
small writes, so the last of them waited out that time: a third of page loads from the Pi over a LAN,
and every one on a loopback connection kept open (`NoDelaySuite`). The price is a few more small packets.

It covers this server's own sends. A proxy in front has its own connection to the browser, and those we know
do the same by default: nginx (`tcp_nodelay on`), and Home Assistant's ingress, which is Python's asyncio.

## No resume on the HA side

`subscribe_entities` reopens with the full state of its set, and the store logs only content that
changed, so the reconnect gap is lossless by construction — re-deriving is strictly stronger than
replaying. Which entities it carries is ADR 0030's.

## Still to prove in a browser

Covered at the unit level, and each fails *visibly*: a member leaving a set across a disconnect
(including by a pure attribute change) is corrected by a `remove`; a parent and a child changing at
different versions resume in order; a reconnect that cannot resume repaints a correct DOM from an
arbitrarily stale one.

## Rejected

- **A server-side mirror of each DOM that must survive.** The record is in memory and dies with
  the linger; losing it costs bytes, never correctness.
- **A record of what each session was sent** (ADR 0012), alone or per recent send. The logs answer
  the same question with nothing kept.
- **One counter for both logs**, a session's change taking the store's next version. A session
  then held store numbers no store snapshot was published at, and asked the store for every
  change of its own.
- **A pull reading the store's newest state.** It could be ahead of the step's snapshot, so
  readers of one number held different decisions, and a decision had to be checked against the
  log at each read.
- **Both numbers packed into one.** The cursor travels as a JS number, exact to 2^53, and store
  numbers start from the clock (about 1.8·10^12), which leaves about 12 bits for a session's part.
- **A counter that wraps to 0.** Every comparison is a plain `<` or a `since`, and 2^53 at a
  thousand changes a second lasts about 285,000 years.
- **A send number of its own, and a stamp per node sent.** The number says nothing about what
  changed, so every node had to remember it; the source log answers alone.
- **A whole send as one event** (an event type of our own). It works and buys little: the number
  is last already, and a list is filled either way (`docs/experiments.md`).
- **A changelog of places, recorded against the screens being watched.** Every gap in it needed a
  rule of its own; a log blind to screens has none.
- **Filling a set's host on every membership change** — the exact cost this exists to remove.
- **A move as one script line** (`fhMove(host, key, before)` appended to `body`) instead of a leave
  and a place. Datastar's MutationObserver treats a move as a removal and an addition and
  re-applies every `data-*` under it, so the first paint's `data-signals` seed resets the
  member's signals: the send would have to carry the current signals, or the seed go
  `__ifmissing` (against ADR 0017's re-seeding). `moveBefore` keeps focus on newer browsers only.
- **A member's place as a CSS `order` signal**, latest wins, so it repeats safely with no DOM
  move. Only flex and grid hosts can take it, which `group.pkl` does not guarantee, and DOM order
  (tab order, screen readers) then differs from what is shown. A candidate opt-in for clients that
  can.
- **Exponential backoff, a bounded or dropping subscription, a stall watchdog.**

## Consequences

- Datastar behaviours relied upon (signal round-tripping on GET, the `_` exclusion, `retry`
  semantics, patching inside `<head>`) are pinned to the vendored bundle and re-verified on upgrade.
- The server holds per-session state for a session's life — its stream plus a linger — and none of
  it survives a restart. Losing it costs bytes, never correctness.
- N viewers cost one pull each per frame; the renders behind them are shared (ADR 0012).
