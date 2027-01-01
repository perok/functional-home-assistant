# ADR 0024 — A tap is a request the server can answer; the DOM should stand on its own

- **Status:** Accepted
- **Date:** 2026-08-22
- **Scope:** the session routes, `lib/core/tap.pkl`

## Context

A session outlives its stream by the linger window and is then forgotten, so a page left idle — a
phone with the screen off, a laptop asleep — looks perfectly alive while the server has forgotten
it. A tap on such a page that answers `204` does nothing at all, and 204 is a *success* status, so
not even the shell's toast fires: "I have to tap twice, or tap once and refresh".

## The decision

**1. Every session route names its dashboard**, like an action does: a choice is a declared call
(ADR 0023) whose payload carries the page's `conn`, and Back posts the page's query. So the access
gate checks a session route the way it checks every other.

**2. Only the stream makes a session; a tap on an unknown `conn` is refused.** A tap carries only
its `conn`, never the viewer's choices or what the DOM shows, so a session minted from a tap would
render against declared values and leave the wrong renders standing. The page's stream rebuilds the
session from what IT carries (its `conn`, its committed choices, its URL), and a tap racing a wake
is told to repeat — silence was the bug. A `conn` held for another dashboard is refused too, and a
tap on a page a dashboard edit has replaced is refused after the repaint, since the old page may
have meant something else by the same control.

Back is the exception: the browser has already moved the URL. With no session, the history post
answers nothing and the reconnect's new session takes every variable from the URL; a history post
the server cannot run for any other reason reloads the page at its URL, carrying the reason over the
reload to toast it.

**3. A tap that cannot be served says so — as page state, not as a status.** Every refusal answers
**200 carrying `datastar-patch-signals`**: HA rejecting the call, an undeclared call, a stale `seen`,
a mistyped posted value, a choice no reader takes, an unknown or foreign `conn`, a replaced page.
One function answers all of them, so "an action reports its refusal" is a rule, not a habit.

The request WAS served; the OPERATION failed, which is a fact about the page, so it travels as page
state — Datastar's own argument ("[I'm a teapot](https://data-star.dev/essays/im_a_teapot)"), and
the pinned bundle leaves no alternative: it parses a body only on 200, so a 4xx could never carry
HA's message. The refusal paints the pressed control's error, clears a choice's pending ask (the
server's own lookup of the declaration), and toasts HA's words. A failure after the press was
answered takes the stream instead (ADR 0019). A status remains for what is not an
answer — an auth redirect, a gone route, a proxy — which the client's own error handlers cover.

A value no reader takes is LOUD on a tap and SILENT on a restore, deliberately: a stale bookmark
should land on the page without it, while a tap is a request a person made a moment ago. A call over
a set that finds nothing present is a success with no call: "all off" with everything off is the
state the press asked for.

**A press is sent once.** Every action POST is sent with no retries; only the stream retries. The
default backoff held a control busy across a server restart and would have posted a value the
control had since let go of. A press that cannot be sent ends at once, with the control's error,
the toast, and a pending ask swept.

**A tap made before Datastar has run is kept.** The page is painted complete before its module
loads, so the inlined shell holds the last such tap and makes it again on `datastar-ready`
(`shell.ts`). Links are let through: they work without a handler.

## The standing principle

**The HTML we send should be as usable as possible without JavaScript.** Signals and SSE are how the
page stays *live*; they should not be the only way it *works*. Best effort, and a direction to hold
while designing: a hack is not worth it, and where only one would do, that is a question to raise.

- Prefer a real `<a href>` where a tap goes somewhere.
- Prefer state the URL can carry over state only a signal knows (ADR 0005).
- Prefer a round trip that returns markup over one that returns nothing and leaves the client to
  assume.
- Keep the document form of a node self-sufficient (ADR 0017).
- Draw what a page opens with from its HTML and CSS: the server writes the number, the stylesheet
  does the arithmetic, and a script only moves it after that: the gauge, the slider's fill, the
  progress bar. `GallerySuite` holds the test dashboards to it, each card looking the same with
  JavaScript off, but for a chart, whose box is empty (ADR 0032), and the example card whose point is
  to work its numbers out in the browser.

Its next instalment is ADR 0025: a pending signal the client writes and a committed one only the
server writes, so the URL never disagrees with the screen.

## Consequences

- A session has two creators, the document and a stream naming an unknown `conn`; a tap creates
  none, so a session's numbers only ever describe what THIS client was sent.
- A dashboard renamed by `fh push --slug` keeps working, since the slug is bound at render.
- Not built: a success answer ("Turned off 3 lights"), which would need a neutral look and a signal
  of its own; meanwhile the label says what a press will do and the state change shows what it did.
