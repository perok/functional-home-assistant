# ADR 0019 — An action in flight: the guard is the feature, the spinner is the afterthought

- **Status:** Accepted
- **Date:** 2026-08-17
- **Scope:** `lib/core/tap.pkl`, `src/js/tap.ts`, the theme's busy look
- **Refines:** ADR 0016, which decided *what* a tap does; this decides what happens between the
  tap and the answer.

## Context

A tap posts and the resulting state comes back over the stream, usually well under a second. Saying
nothing in that window was wrong twice: a second tap made a second call — and for a toggle, the two
taps cancel out — and a slow call looked broken rather than busy.

## Decision

**A guarded tap owns a per-element busy signal, and the guard is what matters.** `data-fh-tap` on the
tapped element (`src/js/tap.ts`) keeps it true exactly while that element's POST is in flight, and the click
expression does nothing while it is. That is the whole anti-spam mechanism; the rest is
presentation.

**The signal is per ELEMENT, never per node**: a slider has two guarded elements (the track's commit
and its button), and sharing one name would let either's completion clear the other's guard,
silently reopening the window it exists to close.

**Two statements, two timings.** "Your tap landed and this control is inert" is immediate: the
disabled look binds straight to the busy signal. "This is taking a while" is gated at 300 ms, below
which nothing appears. **The gate is a derived signal, not CSS**: delaying a class with an animation
delay cannot work, since a class changes layout the instant it lands and only opacity can be
delayed — which blinked a fast action's own icon. `data-fh-slow` copies the busy signal into a slow one after
the threshold, so a fast action never gets the class.

**What every control does alike is the page's script, what a theme or a card varies is markup.** The two
attributes name a node or a signal and hold no logic; spelled out in Datastar's own attributes, the same
was most of a button's bytes, on every button. The class bindings stay in the markup, where the
server swaps in a theme's classes (ADR 0020).

**The guard is ONE splice, and it carries its own condition.** A component sets `busy = true` on the
tap and places two splices — the click guard and the guard attributes — unconditionally; each wraps
itself in the tap's flag, so an unguarded tap emits nothing of them. Third parties write components,
and a section nobody writes is a section nobody gets wrong. Both are Pkl strings in `tap.pkl` beside
the signal names, filled per node by Mustache like any template text, so there is no second
language to read. `data-fh-tap` sits on the CONTROL, not the cell: it keys on the element that
made the fetch.

**The guard belongs to the kind of tap, never to the card**: every call is guarded, a node
variable's choice included (a tab, a select's option, a popup's close, and its open, which answers
only once the popup's fetches resolve). A navigation is not: it repaints the page or loads another.

**One press can be several calls, in order** (`tap.then(next)`, `CallDecl.Sequence`): one declaration
with one id, posted once, so one guard covers it until the last is done.

- **All of it is decided at the press**, each step's values and what it shows of live state, so a
  step is refused before any has run, and none is decided anew after another has moved the house.
- **Only a refusal stops it.** A call still running after 10 s lets the next step run, as does one
  whose connection ended before its answer (`Unanswered`): a restart ends so, and the popup that
  asked for it must still close. One that could not be sent has done nothing, and stops it.
- **A choice among steps shows once it is made**: it writes no pending ask (ADR 0025), which would
  show it while the call before it can still be refused.
- **Not a second click handler on the button**, as a popup's Yes had: that posted the close whether or
  not HA had taken the call.
- **Only what the server runs can be a step**, so not a navigation or a link.

**A rejection clears the guard and says so on the control.** The guard clears on a failed fetch too,
which made a refused action look exactly like a successful one, so the node keeps an error signal,
set on refusal and cleared by the next action: "not busy and not error" is an assertable outcome of
the thing pressed. The server is its main writer, naming the node from the tap's own query (ADR
0024); `data-fh-tap` covers a non-200 a signal patch cannot reach.

## Consequences

- **The busy look is the theme's**: the core kit emits `fh-busy-spin`, a theme swaps in its own
  classes (ADR 0020), and a theme with no rule keeps a plain ring. The reduced-motion story is
  whatever that look allows.
- **A press is answered within 10 s of each call it makes, whatever HA does** (`Server.AnswerWindow`). HA bounds no
  service call, and a script answers only when it has run to its end, so past that the control is
  released and a toast says HA is still working on it. That is not an error: nothing has failed.
- **A slow call is listened to for 5 minutes** (`Server.ListenWindow`), never cancelled. A late
  success says nothing; a late failure reaches the page that pressed over its stream, also after it
  has reconnected or navigated by repaint. Its toast names the time of the press and stays until
  tapped, since its reader has moved on. The control is marked only if this was its last press, on
  the dashboard and build it was made on. A page closed or reloaded by then leaves only the
  server's log.
- **A network dead between browser and server still has no floor**: the fetch never settles, so a
  control can sit inert until reload.
- **Verifying the outcome is out of scope**: HA's answer says the service ran, not that the entity
  reached the state the user meant.

## Alternatives rejected

- **A promotion timer in the shell** — more moving parts in the one script every page inlines.
- **One busy signal per node** — breaks the moment a card has two guarded controls.
- **Disabling the element instead of guarding the expression** — a disabled button loses focus and
  fires no events; used only for the slider's input, where busy begins on release.
