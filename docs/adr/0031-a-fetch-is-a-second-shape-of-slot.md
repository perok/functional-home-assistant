# ADR 0031 — A fetch is a second SHAPE of slot, and what its answer becomes is the transform's

A slot whose value comes from a provider is a different SHAPE from a slot that reads state — not a
state slot with extra fields. And a provider FETCHES: how its answer becomes what the card puts in
the hole is the slot's step, not the provider's business.

A fetch is a source like any other on the live path: its key in the shared log, one path for every
source, a tick coarser than its answer — the architecture doc's
[§0a](../architecture-rendering-pipeline.md#0a-the-live-paths-principles) (1, 4, 6).

## Principles

1. **Declared apart from running.** What a provider offers is a plain value, read by the build, the tests and
   the server with nothing started.
2. **The engine knows no provider by name.** A new one is one Scala object, its Pkl module and a line in the list.
3. **A provider knows its questions and its data**, never pages or cards. A shared one never knows who asked; a
   session's own may be started for a person.
4. **All an instance holds is in its one `Resource`.** When it starts and ends is in the declaration, and its end
   takes everything with it, its address too.
5. **A fetch gets and can be asked again at any time; a command does, once, at a press.**
6. **An answer says how long it holds**, a failed one too.
7. **Every question is written down and checked at the build.** A viewer's value only picks among them.
8. **Who may ask is declared with the provider and checked in one place.**

Live state is no provider: Home Assistant pushes every entity's, and each render reads it from the
store's index (`StateStore`), where a provider is asked a question and answers later.

## Context

Every slot value was a transform over one entity's current state, free to read. History is not: it
lives in HA's recorder, takes a round trip, is parameterised by entity and window, and is
**immutable below its newest point**.

## Decision 1 — a fetch is a source; validation produces two shapes

A reading's source may be a fetch, and validation turns a slot into one of two shapes — a state
slot or a fetch slot — that every site classifying a slot matches on.

**Why a shape and not fields.** Hung beside a state slot's fields, a fetch needed four guards
against combinations that should not have been spellable: read live, a sensor re-fetched its own
history every second; read once, the first chart froze forever; carried as a signal, kilobytes of SVG
rode every request. **When a value is re-read** and **where it comes from** are two axes, and
folding them fakes one with the other. With the split the guards delete, and a chart is not woken by
a state tick because a fetch slot has no entity to contribute — a property of the type.

## Decision 2 — the provider fetches; the transform draws

A provider answers `(version, json)`; how the answer is drawn is the slot's step (`json`, `chart`).
`entity` and `window` are the question, the rest is presentation. What fell out:

- **The `json` stage is the third-party contract**: the provider's own JSON, `[x, y]` pairs, which
  is what someone using their own chart library reads.
- **One fetch per question, one drawing per (question, stage)**: two cards charting one sensor over
  one window at two sizes cost one fetch and two drawings, because the keys say so.
- **A drawn value needs no expiry**: it is a function of an answer, and a version names one. The
  ANSWER cache stays the provider's, which knows when an answer moves and says so in it
  (decision 5).
- **A slot's type names its hole** (ADR 0034): a drawing is raw text, so its slot is `textRaw`; JSON
  reaches a text slot only through a step that escapes it.

## Decision 3 — a fetch is also a CEL input

A fetch can be read by name in a STATE slot's CEL (ADR 0034): the slot keeps its entity and its
wake, and its expression gets the answer as data. One fetch, one provider and one cache serve both.
History answers every reading; the chart stage thins to what a drawing needs, so a chart and a
computation over one window are one fetch.

## Decision 4 — what history reads is the author's, typed on the wire

A window is **raw rows** over a span, or **long-term statistics** over a span at a period, picked by
the author (`p.history.raw(1.h)`, `p.history.statistics(7.d, "hour")`); the server picks nothing.

- **Statistics are worth asking for**: a power meter's day was 847 KB of raw rows in 439 ms, and
  27 KB of 5-minute statistics in 43 ms — most of a cold popup open.
- **The bucket is derived, not a knob**: the period for statistics, a fraction of the span for raw
  rows; the newest bucket is held up to now, as HA's own chart does.
- **Typed on the wire** (`HistoryProvider.Question`), with no string grammar parsed back out. The engine
  carries a question as JSON, and the provider reads it, once for each request.
- **A node variable picks a window by key** (ADR 0033): a choice over the questions the fetch lists, as
  any fetch's input can be,
  with a key no case takes refused, never hidden behind a fallback.
- A period no shorter than its span is a build error, which the provider gives: HA answers it with nothing, forever.

## Decision 5 — a moved answer is a change to the fetch's key

Only a provider knows when its answer moves, so a moved answer is a change to the fetch's key and
takes the path every source takes (ADR 0011): a number, an entry in the shared log, the slots that
read the key, each session's pull. Nothing wakes a page by a path of the provider's own, so a new
provider touches only itself and its keys.

- **The key is the fetch as the dashboard declares it.** An input written down is **closed**: its
  key is its one request. A chosen one is **open**: the declaration, with each variable it reads
  named by its declaration and its value left free; a reader's values close it into a request. Equal
  declarations are one key however many cards, sessions or dashboards read them, so a variable
  cannot multiply keys, and the requests under one are bounded by its listed inputs.
- **The key is shared**, also when a variable picks the input: the variable is the slot's own read.
- **An answer says how long it holds** (`Holds`): until an instant, as history's until its bucket rolls; while
  something has not ended, as the editor's until its next build; or always. The provider says that and no
  more: it is given no key, and has no clock to run. The engine keeps the keys (`Rolls`), one for what is
  shared and one for each instance of a session's own, which ends with it.
- **An answer starts its key's rolls, and only another continues them.** A roll tells of every key due at
  that instant and forgets their requests. A key is shared by dashboards, so what rolls knows neither pages
  nor nodes.
- **What is awaited is a version, not the next change**: an answer that moved between being read and being
  awaited has moved, and its keys roll at once.
- **An answer whose time was up before it came is asked for once more**: a history answer that took its
  bucket's last second would roll before the page that asked is there to be told.
- **A failed answer holds as long as the failure is remembered** (`SharedCache.FailureTtl`, 30 s), so its card
  asks again then. An instance that could not be opened has answered nothing, and is tried at the next ask.
- **A roll nothing decides by is logged without fetching.** A session renders a chart only if it
  shows it, and asks again as it does. Comparing answers before logging would be exact, but
  history's window slides at every roll, so nearly every roll is a real change; it would pay for a
  provider whose data is pushed.
- **A roll a decision reads is fetched first, while a page shows a reader of it.** The step works a
  set, a `valueWhile` or an aggregate out from the held answer (ADR 0034) and logs only a change, so
  no pull is left to ask again. The server asks instead, after checking each open page
  (`Decisions.showsReader`): who reads the key is known from the build, not from who asked, since a
  second reader is served by the held answer and never asks. Nothing is recorded when a node leaves
  a page, so no count can drift. The reader is what stays on the page: a card hidden by its own
  fetch condition is read by its set's host, so it can come back. A page counts until its session is
  reaped.
- **An answer nobody shows is dropped, and the drop is logged.** A reveal asks again before it
  paints, and a page that opened it just as it was dropped is reached by the log.
- **A held answer always has a roll coming**: the server asks again once it holds one, a cache hit
  unless the bucket rolled while the answer was on its way. Held with no tick left, it would stay for
  good, since nobody asks for what is held.
- **None of this names history**: the check takes a key. A provider whose data is pushed would ask
  at a push, and unsubscribe where nobody shows it; built with the first one.
- The standing cost: every open dashboard with a 1 h chart re-renders once a minute — correct,
  since the chart did change.

Rejected for the rolls: **fetching while any page is open** (a popup opened once on a wall tablet
asks for ever); **waking every page that shows it** (a pull per page per roll that mostly sends
nothing); **a list per page kept as nodes leave it** (the check at the roll needs none).

Rejected: **the provider ringing dashboards with a predicate** over its questions (a second way to
wake a page beside the log); **piggybacking the state tick** (a quiet house never ticks); **letting
the browser ask on an interval** (a server decision moved into the page, contradicting §0).

## Decision 6 — a provider is shared, or one session's

Its declaration says which (`Lives`): one instance for everyone, from server start to server stop, or one for each
session. History answers everyone alike. The editor's answers are about text one viewer has not saved
(ADR 0037), so its provider, `editor`, has an instance for each session that asks (`Instance.whileShown`), and what it
has to remember between two questions is its own. A session knows nothing of that: its parts carry what
answers them (`PagePart.fetches`), and the resolver sends each question to the shared provider or to
the session's.

A fetch says whose it is (`FetchTemplate.ofSession`), and what reads one of the session's is per viewer
for that alone, as what reads a variable is (`ValueExpr.perViewer`). Not by reading who the viewer is:
two admins have one role, and a draft each.

- **It opens at the first question and closes by a clock of its own**: every two minutes
  (`LingerWindow`), unless it was asked since the last time or a card on the page reads its answers. A
  closed tab and a page left are then one case, and neither has to say so. The next question has a new
  instance, which remembers nothing: what must outlive one is the page's to send again. It tells of its
  keys as it closes, since a page slow to draw may be about to show what it answered: that page asks
  again, and any other reads none of them.
- **Its moved answers go into the session's own log**, as a variable's change does
  (`SessionSteps.rolled`), and reach no other page.
- **A decision may not read one**, nor one that is not for everybody, since it is made once for every viewer: a
  build error. Its drawn
  answers are not kept in the stage cache either.
- **A provider says who is answered** (`Provider.access`), whatever the island's `access`; one place asks it,
  for fetches and commands both (`Providers.instance`), before anything is opened. The editor's is an
  admin's: every dashboard's text is not one island's to give away. Anyone else's card has the error its step
  says.
- A draft's own preview has no such provider, or it would open a draft of the draft.

A draft takes 10–80 ms to open and 1–3 ms to answer, in the step that asks.

### A provider has commands beside its fetches

A fetch gets something, and the server asks again whenever it needs to. A **command**
(`CallDecl.Command`, `ProviderCommand`) is done once, at a press, and never repeated. It is a kind of
declared call, so `.then(…)`, the busy state and a refusal are a tap's (ADR 0019, 0024).

- **It has an output**, in the answer to that press, for the card that pressed: the signal
  `_<node>__output`, as JSON text. Merged as an object, a second output would keep what the first had and
  it has not, and a `null` in it would be taken out.
- **The same instance does it**, so a fetch can see what a command did, and it counts as use for the
  clock. Its input is one value of any shape (`PostedJson`), which the command reads as its own type.
- **For whom its provider is for**, as the answers are.

Rejected: **a command as a fetch whose parameter is what to do**. The server asks a fetch again on its own,
so a change of a text would be given for the text it had changed, and be done twice.

### And it can serve what is no value

A preview is pages and a language server is a socket, which neither a fetch nor a command can carry. An
instance **serves** such a thing (`Provider.serves`, beside `fetches` and `commands`, nothing unless it says
so): http4s routes, mounted at one address of its own, `/provider/<id>/` (`Mounts`). What is under it is
for those routes to say, so `/d/…` is pages of a site and nothing else.

- **It ends with the instance**, being mounted as part of its `Resource`, and is for whom the
  provider is for, which `Mounts` asks for all of them.
- **What is served has that address as its base**, the way ingress mounts the whole server, so a site can be
  served there as it is.
- **The card is told the address in an answer**, and spells none itself.
- The id is random: two pages with an editor have an instance each. Whoever is an admin and has the address
  can open the editor's, while the instance lives.

Rejected: **the language server's messages as a command and a fetch**. A fetch is the newest answer, so of
two messages between two pulls one would be lost, and a second press ends the first's request.

Rejected: **the session holding the draft** for a provider to find there, since each thing a provider
remembers would become a member of the session; **closing with the session**, which going to another
page in the same tab does not end; **one shared provider keyed by session**, whose answers go as soon as
nobody shows them, which a page swapped and back would do to unsaved text.

### It is declared apart from running

A provider is a value (`Provider`): its name, whom it is for, when it lives, what it can be asked and do,
what it serves, and how one is started, which is given everything it holds as one `Resource`. `ServerApp` lists
them and starts them; the engine knows none by name, so a new one is an object, its Pkl module and a line there.

- **The build reads the providers themselves, with nothing started.** A dashboard that asks what none of them has is refused
  (`Dashboard.undeclared`), on every way in: the site, a push, a draft, `sbt dashboardBuild`.
- **The decoder does not**: a fetch on the wire is the provider's name, its own, what is asked (`input`), and, both
  written by its class in Pkl, what it gives and whether its answer is one session's. So an expression is typed
  by itself, and the build refuses a fetch that is written otherwise than declared. Passing the list to every
  decoder was rejected, and a pass over the decoded expressions, since a fetch stands at any depth of one.
- **The input is the provider's to judge**: the declaration reads it as the provider's own type and says what is
  wrong with it, at the build.
- **The names are written in Pkl too**, for who writes a card, and `ShippedProvidersSuite` holds the two to each
  other.

## Consequences

- **The Pkl core names no provider and no drawing stage**: each provider's question is typed in its own module, the chart stage beside
  the cards that draw with it.
- **A fetch says what its answer is** (`Gives`), and every reader reads it as that: history's a series, which a
  chart and an expression take, the editor's JSON, which only a slot of its own shows.
- **Decoding and validating are pure and separate from resolving**: a bad fetch or chart size fails
  wherever a dashboard is built, with no store or HA.
- **Who asked is in no question and no cache key.** A viewer's variable is a plain value before a provider is
  asked, so two people who pick one window share its answer. What answers each person otherwise has to live
  with the session, started for its logged-in user, which `start` is not given until a provider needs it.
  Never by a variable: the browser sets those, and could name somebody else. So a shared provider cannot
  give one person's answer to another. History reads as the add-on for everyone.
- **A failure is the chart's, not the page's.** A fetch or drawing that fails or times out answers
  in its own slot, in the form the slot's step says: the dashboard's error label where a drawing
  would be, `{"error": …}` where the card reads JSON. Never a signal of its own, or a card would hear
  of one read in two places, nor a message over the page, which says nothing about which card failed.
  Its version is below any real one; it is remembered briefly rather than retried by every render, and
  recovers at its key's next roll.

## Open questions

- **A pushed provider needs INTEREST** (issue #774): a subscription costs an open stream, so it must
  end when nobody reads its question. Interest is per question, derived from the sessions' reads,
  acquired on the first reader and released a linger after the last; a first answer is awaited, so
  the first paint stays complete.

How a chart is DRAWN is [ADR 0032](0032-a-chart-is-bytes.md).
