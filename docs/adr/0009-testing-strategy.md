# ADR 0009 — How we test: as narrow as the claim, over a fake HA, then browser smoke

- **Status:** Accepted
- **Date:** 2026-07-14
- **Scope:** the test trees of `fh-dashboard-view` and `fh-server`

## Context

The runtime's job is one behaviour: *a live Home Assistant changes, and the browser sees it*. Two
failure modes shaped how it is tested: **live-HA leakage** (a test that talks to the real instance
needs the network, drifts, and never runs the same twice) and **reach-in unit tests**
(hand-assembled internals that pin real invariants but read as machinery, their scaffolding copied
per suite).

## Decision

One shared testkit, no live HA anywhere in the test tree, and each test over the least that has the
behaviour it is about.

### 0. A test is as narrow as what it asserts

A test takes only the parts its claim is about. A failure then names what broke, and nothing it does not
mention can fail it or hide a fault from it: the draft's suites, taken off the whole server, showed at
once that a preview could hang. The reason is quality and not time; a whole server costs some 0.1 s.

| The claim is about | Take |
|---|---|
| a decision, a rule, an edit of a text | the function |
| what a node or a page renders to | a `Renderer` (`TestRenderer`) |
| what a site serves, or a draft of it shows | a `LiveSite` |
| what one group of routes answers | those routes as an `HttpApp`, over stubs of what they call |
| what a page is, what a session is sent, what a press does | `TestDashboard`: the `Server` over a `StateStore` and a `LiveSite` |
| the feed, a reload, login, the editor, the order of the routes | `TestServer`: that inside `ServerApp` |
| what only a browser does | `smoke` |

**The parts taken are production's own**, put together as production does, never a hand-assembled copy of
their insides; what is left out is what is around them. `TestDashboard` is in `fh-dashboard-view`, where
`ServerApp` cannot be reached, so a suite there cannot grow broader unseen. Each piece of wiring has a
few suites that go through it (`DashboardBehaviourSuite` is the whole loop), since no narrow one would
notice it wrong.

### 1. Functional tests own the world and assert at the boundary

A functional test **builds the world declaratively, drives it through the real parts, and asserts
only what an outside observer could see** — response HTML, streamed SSE, recorded service calls.

Its spine is **`FakeHomeAssistant`**, a real `HomeAssistantApi` implementing only what the runtime
touches and failing loudly on anything else. It records service calls but never invents their
consequences: a round-trip test posts the action, asserts the call, then emits the resulting state
itself — baking "turn_on ⇒ on" into the fake would encode HA semantics we do not own. The helpers of
`TestDashboard`, which `TestServer` inherits, return once the SERVER has served a frame to every held
session (a client owed nothing receives nothing, so waiting on bytes alone would hang).

### 2. The fixture and the dashboard derive from one source

One `FixtureEntity` list is both the dump a dashboard is built against and the state HA serves, so
the two cannot drift. A dashboard under test is *built*: through the real Pkl pipeline (Tier A), or
hand-built from shared builders for a test about one render path (Tier B). **A shape the library
builds comes from Tier A, never a hand copy**: hand copies drifted from what the library writes and
kept testing hosts it no longer made. `Scene` seeds the entities a dashboard references, so placing
a card brings its entity.

### 3. Smoke tests cover only what a browser can see

Playwright, in-JVM, against the same in-process server: Datastar wiring the DOM, an SSE frame
actually morphing it, signal-driven UI. One suite per concern, plus component visual snapshots.
State is driven only through the fake; never `sleep`. **Known gap**: every smoke drives ONE page and
never a reconnect, so the browser half is checked in its steady state by one observer; the
server-side contract is pinned where the failure lives, and two pages would be added when a bug
needs them.

**Visual snapshots compare nearly exactly, against CI's own render.** Two measured slacks only (a
channel step, a 0.1 % edge budget), because a ratio budget lets a large snapshot absorb the very
regression it exists for. A baseline is CI's image: a dev machine rasterises differently, so a
local run says nothing, and a browser bump is one deliberate rebaseline from CI's artifact.

**Every card the library ships is in a picture.** `GallerySuite` takes one of each card on the test
dashboards (`FixtureEntries`), so an example is pictured by being written, and it fails by name for
a card no picture shows. One page more is taken in the dark and one in no theme. The price is that a
deliberate change to a shared look moves many pictures at once; the alternative, a list of cards
somebody keeps, had left the toggle, the gauge, the stepper and the thermostat without one.

### 4. A test that names a byte on the wire is not a test you may edit

> Changing a test that names a TYPE is refactoring. Changing a test that names a BYTE on the wire is
> a behaviour change wearing a refactor's clothes.

A diff in a suite asserting on emitted SSE (the stream suites, the Datastar contract suite, the
functional suites) is a design question — say what moved and why it is correct — not a test to
update. The wire-format snapshots are the same rule for the authoring wire.

### 5. Real time by default, simulated per suite, and the real clock is a bug detector

A suite runs on the real runtime unless it is ABOUT time (a pace, an expiry), where `TestControl`
makes the wait free and exact; such a test cannot boot a server or fetch a document (the streamed
page body's pipe parks the only thread, and the test HANGS). The real clock
found two production bugs simulated time had hidden, which is the reason to keep it:

- **A suite failure that runs its FULL timeout is "the event never arrived", not "slow".** Raising
  the guard hides it.
- **A barrier must wait on a BYTE, or on the CONSEQUENCE** — not on session state set in the
  request handler before the body has run a step, and not on a sleep.
- **Races appear at CI's core count**: `-XX:ActiveProcessorCount=2` in `.jvmopts` reproduces them
  (a `-D` or `SBT_OPTS` on the command line never reaches the long-lived server's test JVM).
- **Suites run concurrently** (sbt's default), so a 22-core box and CI reproduce different things.
  pkl-core's process-wide Truffle ASTs race under concurrent evaluation (#226), so every path that
  reaches Truffle takes one process-wide claim.

Do not trust a single green `testFull`.

## Consequences

- **No test touches live HA**; `sbt testFull` is hermetic (browser install
  aside).
- **Behaviour reads top to bottom**: a scene, a trigger, an observable outcome.
- **One fixture, no drift**, and the wire-format snapshots remain the authoring contract's guard.
