# ADR 0025 — A value in flight: what was asked for is not what is showing

- **Status:** Accepted
- **Date:** 2026-08-22
- **Uses:** ADR 0005's selection signals and URL mirror, which this makes honest.

## Context

A tap that both posts and assigns its selection signal client-side is two facts: only the POST can
fail, so the signal and the DOM can disagree (the URL claiming a panel the page does not have).
And **two taps in flight race**: tap A then B, the signal ends up B while the DOM shows whichever
write the server served last.

## The decision

**Split the fact in two, and let each side own the half it can know.**

| signal | written by | means |
|---|---|---|
| committed | the SERVER only | what this client's DOM *is* showing |
| pending | the client, on tap | what it has *asked* to show |

A group is a node variable (ADR 0033): its committed signal is the variable's, and a tab bar's,
a chooser's and the page's `popups` all work this way. Anything displaying a selection reads
`pending || committed`, so a tap still feels instant; the committed signal, and therefore the URL,
is never written speculatively. **Nothing is ever rolled back, because nothing wrong was ever
committed.** A pending value is itself the in-flight flag — once you know WHAT was asked, a busy
boolean would be a second copy of the same fact.

### Clearing is where the design earns its keep

**Success clears it by CATCHING UP**: the server sends only the committed value, and pending empties
itself once the two are equal. Deriving it is what makes CONCURRENT taps correct — a server-sent
clear would wipe pending on whichever response landed first. One rule in the page does it for every
variable, by the names alone (`datastar.ts`), so nothing is sent or rendered for it.

**Failure ends it two ways, and neither is a timeout:**

- **Refused** — the server answered no, in signals on a 200 (ADR 0024), clearing that ask itself.
  It is the only one that knows which ask.
- **Unreadable** — a non-200 response, whose body Datastar drops unread (a proxy, an auth redirect,
  a gone route). A page-wide fact, so one page-wide rule clears every pending signal.

**A dead stream is not a third way.** The press is still answered, so the ask is late, not lost;
the page shows the banner, and the reconnect's opening commits every choice that moved after the
number the page echoes, each with its ask ended in the same event (ADR 0011). For a session the
server forgot that is every variable, so an ask whose commit died with it does not light a tab over a
panel the page lacks. An ask still on its way is left standing, for its own answer to end.

A deadline would only be a worse-informed guess at which of the two happened. Clearing on the
fetch merely ENDING is worse still: the POST returns once the write is queued, so the response can
beat the frame carrying it and the highlight flickers back on the happy path.

An error's BODY is not a channel: Datastar drops non-2xx frames (measured, and Datastar's own
position), so the status says something is wrong and the stream carries state.

### Selections were the anomaly, not a new category

A signal slot (ADR 0017) is already server-written on every frame, so a card bound to one
self-corrects for free. Selections were the one family the server never wrote back, which is why
they had the bug. The work was letting them join the rule the rest of the app follows, plus a
pending VALUE for what no two-way binding can express.

### Pending and `busy` never share a name

Pending wears no look of its own: a tab whose ask is out wears `busy`'s (ADR 0019) — one fact, one
look. The signals stay separate: a group's pending is shared by every anchor in its bar while a busy
signal must never be shared; they have different writers; and a pending signal rests at `''`,
which `data-attr` reads as ON, so a binding must spell `!== ''`. (Resting at `null` is not
available: assigning null deletes the signal.)

### Buttons keep `busy`

Pending clears when the committed value catches up. **A service button has none**: a call commits
an entity STATE, not a selection, and a toggle does not say which state it wants. So `busy`
(ADR 0019) stays the in-flight mechanism for service taps, and pending is the one for selections.
What would unite them is a call that implies its end state (`turn_on`, not `toggle`) committing
against the entity's own signal — a real design, and not this one.

### Only the server writes a committed signal

The server sends a signal when something it reads CHANGED, and is never told what a page wrote
into it, so **a client that writes a server-owned signal is not corrected** until the source moves,
which may be never.

### The slider: two values, not three

For a CONTINUOUS value "what I asked for" and "what I am showing" are the same number — the
finger's — so the slider needs the split without a pending state: the server's position (its
display signals, written only by the server) and `_<id>__slide`, the control's, written during the
gesture. **Two signals are forced**: `data-on-signal-patch` fires on local writes too, so one signal
cannot tell the server's write from the drag. The trap this closes: a drag that wrote the server's
own value got no correcting frame when its commit failed, and the thumb stayed where the finger
left it, indefinitely.

The control's starts at the server's whenever the slider appears (ADR 0017). Two handlers then
reconcile: when the server speaks, adopt it (confirmation and correction are one
line); when refused, adopt it again and recompute `fill` and `state` from it. A dead stream rolls
nothing back; it shows the banner.

**A stepper (`c.stepper`) is the same split with a pause.** Its presses move `_<id>__slide` and are
posted once, 600 ms after the last. While they wait, `_<id>__waiting` holds off the first handler: an
answer to an earlier post would otherwise take back the presses not sent yet.

## Open questions

- **`fill` and `state` are still drag-written server slots**, repaired by the rollback's
  recomputation; giving them client halves as `value` has is the consistent finish.
- **ADR 0017 has no way to say "this signal has no DOM home"**: the slider's committed `value` is
  read only by expressions, so it sits on an attribute where it does nothing.
- **A stale document's tap could reload instead of toasting.** Polish on the rarest path: a live
  page is repainted on a rebuild, and a page that missed it reloads on reconnect.

## Consequences

- A tab's tap assigns pending before its POST and its highlight reads both signals; a popup's open
  is the same write as a tab's.
- A slower link shows the pending highlight for longer rather than a committed one that might be
  wrong; if that reads worse, the DISPLAY rule is what to revisit.
