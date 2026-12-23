# fh-datastar-view — the rendering pipeline

How a Home Assistant state change becomes bytes in a browser: what runs **once per slug** (shared,
whatever the viewer count) and what runs **once per session** (because only that session knows what
its viewer has selected). The rules every update follows are §0a.

> **This is a current-state document, and it is the map we plan changes against.**
>
> It describes the pipeline as the code is today — not a proposal, not a history. Keep it true:
>
> - Change the pipeline, change this file **in the same commit**. A diagram that lags the code is
>   worse than no diagram, because it is trusted.
> - An **ADR that alters this pipeline must update this file too** — the ADR owns the *decision and
>   its rationale*, this file owns *the shape of the thing*. They are not alternatives to each other.
>   ADRs [0011](adr/0011-the-live-connection.md) and
>   [0012](adr/0012-each-session-renders-what-it-is-owed.md) are the two that most often will;
>   [0003](adr/0003-candidate-sets.md) (candidate sets) and
>   [0007](adr/0007-state-activated-surfaces.md) (if/else) own two of the three node
>   kinds below.
> - When proposing work here, say which box moves. "Render outside the critical section" is a
>   statement about §1; "prune at pull time" is a statement about §6.
> - Everything here is current state. Work in flight lives in a `plan-*.md` and moves into this file
>   as it lands; a plan is deleted once its decisions are in the ADRs and its shape is here.

---

## 0. The rule everything else is arranged around

**The first HTML a browser gets is COMPLETE. Only updates are deferred.**

It has always been so and was never written down, which is why it is first here: every mechanism
below either serves it or is bounded by it, and a change that breaks it will look locally
reasonable.

What it forbids is a **hole that fills in later** — an element rendered empty on the document path
because its input had not arrived, with a patch behind it. That is not a slower page, it is a
different product, and no input gets to introduce one. Waiting is the permitted response to a slow
input; shipping without it is not.

Two things already enforce it, and they are the shape a new render input should copy:

- **`HaFeed` will not hand out a value until the store is populated** — "a HaFeed value MEANS the
  store is populated", so the wait has no expression in the API because it cannot be skipped. A
  boot that never fills raises `FHError.internal` after 60 s rather than serving a dashboard of
  blank cards. The invariant is carried by the TYPE, not by a caller remembering to check.
- **Every render input is resolved BEFORE the walk** — today that is the `Map[String, EntityState]`
  snapshot. It reads as a performance choice and is not one: see §6a, where the walk's writes ARE
  the response body, so once it starts the status line and `<head>` are gone. **Resolving first is
  what keeps a failure expressible** — it raises while an error response is still possible, where a
  lazily-resolved input could only truncate a page already on the wire.
  Fetch answers hold the same line with a narrower failure: a read that fails or times out is its
  chart's error label, never the page's, so they need no error status and are resolved WHILE the
  head is written (§6a) — the walk itself still starts with every answer in hand.

**Streaming is not deferral.** §6a streams the document as it is walked, so the browser has the
`<head>` before the body is finished. That is one complete document arriving progressively, not a
document completed later — and it is the distinction most likely to be blurred by someone reading
§6a and concluding that holes-then-patches is in the spirit of the thing. It is not.

A corollary worth stating because a bound will eventually be wanted: **a timeout on a render input
is an error, not a fallback.** "Wait N and render what arrived" ships an incomplete first paint.
Ember's own idle timeout cannot serve as that bound either — it fires against a response already
streaming, so it truncates. The bound belongs on the pre-walk resolution, where `SeedTimeout` above
is the pattern.

---

## 0a. The live path's principles

§0 governs the first paint; these govern every update after it. The live path is **a log of what
changed, which each session looks up**: only what reads a change reruns, and a result is shared when
everything it reads is shared. A change that breaks one of these is going astray, even when it
passes the suites.

**Two layers, in this order.**
- **Correctness:** what changed (each source's own "is different"), what reads it (the source
  index, §3), the logs and the cursor, and what a session's page shows. It is right with every
  cache off (`Renderer(caches = false)`, which the oracle runs).
- **Performance:** the caches. They decide how often something is worked out, never what a page
  ends up showing.

1. **Sources drive everything.** A source gives keys, a scope (shared, or one session's), its
   current value, and reports only real changes: it owns its "is different". It knows which of its
   keys are read and nothing else about a dashboard (the store is told by each dashboard,
   `StateStore.watch`; a fetch provider learns its keys from the requests it answers, and is asked again at a roll only while a page shows a reader, ADR 0031). Adding a
   source touches the source and the index, nothing in the core. The core asks a key for its scope,
   never its kind.
2. **The logs are on the source side and blind to screens.** A source key → the number it last
   changed at, latest wins, no values. **Scope picks the log:** a shared source writes the store's
   log, one per process; a session's source writes that session's own, which goes with it. **Each
   owner numbers its own log:** the store its version, a session its own counter; a cursor carries
   both, and each log is read after its own number. Nothing is pruned and nothing has a time limit: a log is bounded by its keys.
   Per dashboard, a change costs a key filter. **Each owner works out the aggregates (what a `count()`,
   `present()` or `first()` reads of a whole set), sets, picks and
   `valueWhile`s its inputs dirty and logs only what changed**, under the thing's own key
   (`SourceKey.Member` for a member that entered, left, moved or switched clause, `SourceKey.Set`
   for a set more than half of whose shown members did, `SourceKey.Pick`, `SourceKey.Gate`, `SourceKey.Aggregate`): the step the dashboard's before it publishes the snapshot, in the snapshot's
   **derived log** at the frame's number; a session's owner its own at each pull before it reads
   its keys (`Renderer.deriveSession`), in the session's log at its counter. A set's or a pick's host and a
   slot under a `valueWhile` read that key, never the keys only the set, the pick or the
   `valueWhile` reads, so one that came out equal reaches nothing. A slot over an aggregate reads the
   aggregate's key in the same way.
3. **"Shown" is asked when a session reads, for that session.** Keys since its position, from both
   logs → index → derivations → those on its own screen. Nothing decides visibility at write time.
   Hidden rendering is never done; the step does work out the dashboard's aggregates, sets, picks and
   `valueWhile`s whether shown or not, since that is what says one changed. Becoming shown sends the subtree whole.
4. **One path for every source.** A state change, a variable change and a fetch's tick go the same
   way: key → index → derivations → screen → patch.
5. **Scope comes from what a derivation reads**, known at build, never from who is watching: one
   reading only shared sources has one result for every session; one reading a session's source is
   that session's, made and held by its owner; a plain variable is a lookup.
6. **Relevance is exact before anything reruns.** A derivation reruns only when a key it reads
   changed: the state, or one attribute. A change nothing on a screen reads wakes nobody and sends
   nothing. A repeated value is acceptable only where a transform maps two inputs to one output, or
   where a source's "is different" is coarser than its value (a fetch's key ticks when a bucket
   rolls, which reruns its readers whether or not the answer moved).
7. **The output kind picks the patch.** A signal value → a signal patch; a node's render → a morph;
   a pick's host → a fill (reached by the pick's key, or over a plain variable by the variable's);
   a slot under a `valueWhile` → as its own kind, reached by the `valueWhile`'s key too; a set's
   host → a leave and a place per member key, or a fill by the set's; newly shown → whole, signals included. Nothing is patched inside a range the same send sends whole. Morphs never nest: a morph
   is a node's own html, and structure is never a morph target (§4a).
8. **Caches are performance only.** `RenderCache`, the signal memo,
   the fetch caches: keyed by what they read, a memo rather than single-flight unless measured
   otherwise (ADR 0012). A send is consistent because it reads ONE snapshot (the store's version
   and its answers), not because a memo decided once. A set's members, a pick's case and
   a `valueWhile`'s value are their owner's state, not a cache: with caches off every snapshot works
   out each afresh, still logging only what differs from the one before.
9. **A session keeps its own sources and its cursor, and no record of what it sent**: its variables' values
   (mirrored by the URL's `v.` params) and its own log; `position`, the last store number it
   processed, `own`, its own counter, and `sent`, the last pair it put on the wire. A page back after its
   session was dropped resumes from the numbers it echoes (ADR 0011).
10. **The first paint is complete** (§0).
11. **A send is one update.** A pull's patches, read at one snapshot, end with its number, so a page
    echoing `n` has every send up to `n` whole, and maybe part of a later one. What the logs name
    after `n` is sent again, so every part of a send must end the same however often it is applied:
    a signal, a morph, a fill and a leave do; placing a member does not, so after a lost send a host
    is filled (ADR 0011).

**Directions not taken**, so that no part of one slips back in:

| direction | why not |
|---|---|
| a log of touched places, filtered by watched screens | incomplete for every screen nobody watched, and most of the special cases existed to cover that |
| a log of rendered outputs (bytes, patches) | tied to one renderer's numbering, and renders what nobody shows; a derived value with its own number, as a pick's, is a source (2), not this |
| the whole page morphed on every change | hundreds of kB a change; kept for repaints |
| each session re-rendering on its own | the same work once per session, and every reconnect a full render |

---

## 1. End to end

```mermaid
flowchart TB
  HA["Home Assistant · WebSocket<br/>subscribe_entities entity_ids<br/>ONLY what the dashboards read"]

  subgraph GLOBAL["GLOBAL — exactly one per process, for ALL dashboards"]
    direction TB
    PUMP["HaFeed.pump<br/>ONE HA WebSocket, one subscribe_entities<br/>re-opened when the wanted set moves<br/>one HA frame = one fs2 chunk"]
    STORE["StateStore.update<br/>ONE store for every dashboard<br/>ONE Ref.modify per frame: the values AND the source log<br/>the next number (version) only if content really moved<br/>each moved WATCHED field's key logged at it"]
    CH["frames topic · Frame(changes, state, keys)<br/>a subscriber starts from the current state<br/>unbounded — the feed must never backpressure"]
  end

  subgraph SHARED["PER SLUG — one step fiber each, however many viewers"]
    direction TB
    SYNC["Renderer.step, each changed key looked up ONCE<br/>in the source index: the next version's Shared,<br/>the last one's decisions minus what the frame DIRTIES,<br/>a stable set it held kept warm from the changed entities<br/>NO screens, no plan, no rendering"]
    BELL["doorbell · SignallingRef of a ring count<br/>rings when the frame changed a key this dashboard reads, or a swap<br/>discrete coalesces: rings landing while a<br/>session renders collapse into one pull"]
  end

  subgraph CLIENT["PER SESSION — one browser tab, one SSE stream"]
    direction TB
    OPEN["openingPatches<br/>resume ▸ repaint ▸ reload<br/>narrowest that is still correct"]
    BEAT["keepAlive · every 25s<br/>a comment, for intermediaries alone"]
    PULL["Server.pull<br/>both logs' keys after position (the store's, its own) ▸ source index ▸<br/>what is on THIS session's screen (Renderer.owedBy) ▸ Patches.resume<br/>ALL RENDERING HAPPENS HERE, in the PATCH form:<br/>a signal slot's value is NOT in these bytes<br/>at THIS session's values"]
    SIGS["Patches.signalFrame<br/>ONE datastar-patch-signals for the batch<br/>the candidates' signals a pull key names,<br/>compared with nothing, their CEL<br/>reading the batch's pre-read fetches<br/>— the send's NUMBER merges into it when no<br/>element patch separates them"]
    MERGE["the session's owner: one step at a time<br/>(opening, pulls, writes, repaints)<br/>into the stream's Outlet IN STEP ORDER,<br/>or nowhere with no stream attached<br/>▸ merged with haDown and keepAlive"]
    SSE["SSE bytes to the browser<br/>Datastar morphs the DOM<br/>…and re-evaluates the bound elements"]
  end

  subgraph FETCHES["GLOBAL — the fetch side, one for every dashboard"]
    direction TB
    QS["FetchSnapshot.resolve<br/>every fetch a render reads, resolved BEFORE the walk<br/>at THIS viewer's node-variable values<br/>each read carrying its fetch's key (§6)"]
    RES["FetchResolver · stage cache<br/>(question, stage, version) → SVG or JSON<br/>one drawing per version, for every viewer"]
    HIST["History · series cache<br/>(identity, entity, window, bucket)<br/>one fetch per bucket, single-flight,<br/>a failure remembered 30 s<br/>ticks: names a key when a bucket asked<br/>under it rolls (Server.rolled)"]
    CHART["ChartRenderer<br/>ECharts SSR in a GraalJS isolate<br/>one context behind a Mutex (ADR 0032)"]
  end

  GATE["AuthGate — a route (or route GROUP) declares its Requirement (ADR 0023)<br/>one rule per dashboard; the CALLER picks the refusal (orLogIn on a page, plain elsewhere)<br/>handleStream also cuts a running stream when the rule stops holding<br/>a call is admitted by its declared id, and only on a node that places it"]
  VAR["node variable (ADR 0033)<br/>a declared SetVar call, POST call/&lt;slug&gt;/&lt;callId&gt;?node= · or v. on the page URL<br/>· or Back/Forward, POST history/&lt;slug&gt; + the page query (ADR 0005)<br/>ONE check, Renderer.refusals: every reader parses,<br/>and reads only an entity this dashboard shows<br/>a tab press and a popup's open are one: each moves the pick it decides<br/>a popup's close is Back<br/>a conn this process has forgotten is REFUSED, said so; only the stream rebuilds it; Back on one, or on a page an edit replaced, reloads at its URL (ADR 0024)<br/>the variable is the session's own source: logged in its own log at the next number,<br/>then an unpaced pull, the HA changes waiting included; commits LAST"]
  SESS["Sessions registry<br/>conn maps to slug + one SessionState its owner moves:<br/>its own log (its variables' changes),<br/>position (last number processed), sent (last put on the wire),<br/>vars (this viewer's choices),<br/>initialValues (where the document opened a variable)"]
  LOG[("SOURCE LOG, in the store's state — one per process<br/>source key -&gt; the version it last changed at, latest wins<br/>no values, no dashboard, no screen")]

  HA --> PUMP --> STORE --> CH --> SYNC --> BELL
  BELL --> PULL --> SIGS --> MERGE --> SSE
  OPEN --> MERGE
  BEAT --> SSE
  STORE -.->|writes, in the same Ref.modify| LOG
  PULL <-.->|keys since position| LOG
  OPEN <-.->|keys since position, or since the number the page reached| LOG
  PULL <-.->|position, log, values| SESS
  GATE --> OPEN
  GATE -.->|untilRevoked: a logout or an HA revocation sends _reload,<br/>then the merge ends the stream — a goodbye, not a cut| SSE
  SESS -->|a write's frames| MERGE
  GATE --> VAR
  VAR -->|vars · morphs, then the commit| SESS
  PULL -.->|the reads it will render| QS
  OPEN -.->|and the document's| QS
  QS --> RES
  RES -->|answer| HIST
  RES -->|stage: chart| CHART
  HIST -.->|history_during_period · statistics_during_period| HA

  classDef global fill:#e0f2fe,stroke:#0369a1,color:#0f172a
  classDef shared fill:#dbeafe,stroke:#1d4ed8,color:#0f172a
  classDef client fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef store fill:#fef3c7,stroke:#b45309,color:#0f172a
  classDef ext fill:#ede9fe,stroke:#6d28d9,color:#0f172a
  class PUMP,STORE,CH global
  class SYNC,BELL shared
  class OPEN,PULL,SIGS,MERGE,SSE,BEAT client
  class LOG,SESS store
  class HA,ACT ext
  classDef gate fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  class GATE,VAR gate
  classDef fetch fill:#ccfbf1,stroke:#0f766e,color:#0f172a
  class QS,RES,HIST,CHART fetch
```

**A route declares its own requirement; a route group declares one for all of it.** Only a PAGE
load redirects to login — a human is waiting there — and everything that page then opens answers
401 instead, because a refusal on one of those means the session died. That is one requirement
with a caller-chosen `onInvalid`, not two. Admission is not one-time:
a page has finished long before anything could change, but an SSE stream runs for hours, so the
two SSE routes go through `handleStream`, which wraps the body in one `interruptWhen` over the
same `Access.permits` the door used. A call POST names its dashboard and a call that dashboard
declares, by id; the server then runs its own evaluation of that call — live membership varies,
the candidate LIST does not. See ADR 0023.

**Nothing is pushed.** A change is logged once, in the store, as a source key; every byte is
produced by the session that will receive it, from the same `Patches.resume` a reconnect runs. A
live tick reads the keys after its `position` — one mechanism, not two — which is why there is no
audience tag on a patch and no per-session filter at the wire edge: a patch exists only because the
session that will send it asked for it, against its own values and its own record of its own DOM.
**"Shown" is asked when a session reads, for that session**: the source log knows nothing of a
dashboard or a screen, so nothing decides visibility for sessions at write time, a change on
nobody's screen costs a key lookup, and becoming shown sends the subtree whole.

The step is **one fiber per slug** (`Server.stepFor`), re-armed by `switchMap` on every renderer
swap, its fold restarting with the new renderer's decisions. The source log starts with the process
and knows no renderer: a session painted under the old renderer is repainted rather than resumed,
because the log names no change of markup (`Server.swapAnswer`).

**Three scopes, not two.** Getting these confused is the easiest mistake to make here:

| Scope | One per | What lives there |
|---|---|---|
| Global | process | the HA WebSocket, `HaFeed`, **the `StateStore`** and its source log, the `frames` topic, the `Sessions` registry, the `AuthSessions` registry (a different fact — `Sessions` is keyed by `conn` and is a TAB, `AuthSessions` is keyed by a cookie and is a PERSON), and the fetch side: `FetchResolver` with its stage cache, `History` with its series cache and its one ticking fiber, the one `ChartRenderer` |
| Per slug | dashboard | the step fiber, the `RendererState` (in a `SignallingRef`: `Ready(renderer)` or `Failed(message)`, hot-swapped on edit) **and, when ready, the renderer, its source index and the member graph inside it**, the step's `Shared` (held in its fold, reset per renderer, and published as the slug's `LiveSlug.published`, which every pull reads) and the renderer's `Decided` (the dashboard's decision tables and how each key dirties them), the doorbell, the `RenderCache` |
| Per session | browser tab | the `Session` — normally created by the DOCUMENT and adopted by the stream, but MINTED by a stream that names a `conn` this process does not have (a tap naming one is refused, ADR 0024), empty and unpainted, so its opening repaints (slug, and a `SessionState`: `position`/`sent`/`log` — the last number it processed, the last put on its wire, which is the most it can echo back (ADR 0011), and its own sources' changes — the painter, at which number the page was painted under which renderer, and that viewer's node-variable choices, `vars`, over where its document opened them, `initialValues`), the SSE stream and its `Outlet`. ONE OWNER fiber per session moves the state: a pull, a selection write, the opening and a repaint are each a step (`Session.run`), run one at a time, and a step's frames reach the outlet in the order the steps ran — returned to separate branches of a merge, a pull made after a write could reach the client before it. A step with no stream attached sends nothing; the next opening owes what it changed. A step that raises keeps nothing and sends nothing. The owner lives on the server's supervisor and ends when the session is reaped (a supervisor holds a fiber until it completes, and an owner waiting on its inbox never does); a step asked of it after that is refused (`Session.ended`). A fetch's roll reads the last state a step left (`Session.state`) to ask whether the page shows a reader of it (`Renderer.showsReader`, ADR 0031) |

There is exactly ONE store and ONE upstream subscription for every dashboard — `HaFeed.resource`
creates the store, `Server.fromFeed` takes `feed.store`. Dashboards are views over one shared state,
never separate feeds.

---

## 1a. Three layers: build, index, decisions

The scopes above say WHO shares a piece of work. The layers say WHEN it is done, and they are
arranged as a compiler's are: whatever can be known earlier is done earlier, once, and later
layers only look it up.

| Layer | Once per | Input | What it produces |
|---|---|---|---|
| **Build** | evaluation | the dashboard's JSON | `Dashboard.Validated`, through the build passes (`docs/terminology.md`): decoded, checked, CEL and card templates compiled (`Validated.templates`, the same tree the checks read), fetches parsed, and the tree walked into the compiled one (`Validated.ready`, `Ready.Compile`): every slot, guard, state condition and order beside its run. Everything below reads only that tree |
| **Index** | renderer | the validated tree | everything the tree alone decides: ids, parents and each node's fetching slots with the `valueWhile` each waits for (`Renderer`'s `Index`, one for the body and one per popup, a choice's every case included, each node with the container holding it; `Component.fetching`), one source index, `SourceIndex` (`Readers` per source key, an entity, a variable or a fetch: the static nodes binding it by container, the `valueWhile`s, the sets, member decisions and picks it dirties, the sets whose members read it, and a variable's readers and hosts a write moves; built from the tree, `MemberGraph`, `PickGraph` and `VarGraph`, which narrow what it says by presence and visibility), every member a candidate can be in each clause with its nodes and fetches (`MemberGraph`, `Member.fetching`), the sets inside each clause (`MemberGraph.setsIn`), each choice's pick and its cases' node ids (`PickGraph`), node variables and their scopes (`VarGraph`), and each node's plan, built on first paint and kept (`nodePlans`) |
| **Decisions** | state version | the entity states, and the answers to the fetches a decision reads | what they decide, in that version's `Shared`: which members a set holds and in which clause (`MemberGraph.membersOf`, `memberAt`; a set reading a variable, at the viewer's values), which case a pick shows, its `by` read once (`Shared.Picked`), and whether each `valueWhile` holds (`Shared.Gated`), each logged by its owner when it changes, a set by its members' keys. The dashboard's are the step's: it works out each its frame dirties before it publishes, every one on a snapshot carrying nothing, and logs only what came out different (`AggregateGraph.derive`, then `MemberGraph.derive`, `PickGraph.derive`, `Renderer.deriveGates`, which may read one); a reader only reads them. One reading a fetch is worked out from the answer the store holds, and left unmade where none is held (§1a). `validate` refuses a pick chosen by a fetch. The step carries a decision into the next snapshot unless that frame DIRTIED it (an edge in the index, read off the expression that decides it). Each has a scope from the build (`Scope`): what reads a variable is the SESSION's, made at its values at the set's, pick's or slot's node and held in its `SessionState` (`SessionDecisions`) by its owner, which reaches it through a `Viewer` (`Shared.viewing`, made by `Renderer.viewer` at each step and its `result` kept). Its owner drops it when the store's log or the session's own names a key it reads since the numbers it holds (`Decided.held`; a variable's key is its declarer and name; the source index holds each variable's key, declarer and name, for the picks, sets and gates reading it). So a decision lives exactly as long as its owner: nothing outside a session keeps its, and two sessions on equal values each make their own. A pick has one of three levels, found once per renderer from what its `by` reads: state alone (`PickGraph.statePicks`, the dashboard's), computing over a variable, alone or with state (`viewerPicks`, the session's), or the plain variable (`varPicks`, not kept: a lookup of the viewer's value), all through one `PickGraph.decide`. Beside them, a node's signal values (`Shared.signals`), made by the first session's signal frame and kept for that version alone; a node reading a fetch is left out, since its answer is the viewer's (ten clients' signal tick: 341 to 213 µs, `RenderBench.resumeSignalsFanout`). A viewer's own part of a send is its `Viewing`: its slot answers (§6), beside the values its `Shared` is viewed at |

Three rules keep the layers apart, and building on them is how new work stays cheap:

- **Nothing after the index walks the tree.** A new static fact (what a node asks, what a slot
  is gated on) belongs in the index, keyed by node id, so a render pays for the nodes it reaches
  and not for the dashboard.
- **The step carries the dashboard's decisions and works out the dirty ones; readers only
  read.** Each snapshot holds what the one before held or the step wrote there, less what
  its frame dirties, looked up in `Decided`'s table of what each key makes stale (§3)
  (`Decided.advance`). Every decision is asked for by a number the build gave it, dense in its
  kind, so a lookup is two array reads: a snapshot has an array per kind (`Decided.Chunks`) of
  64-wide chunks, shared with the one before until the step drops or writes something in one, which
  copies that chunk alone. Plain arrays: only the step writes, before it publishes. What a frame
  dirties is a 64-bit mask per chunk (`Shared.Numbers`). Sets, picks, `valueWhile`s and aggregates
  go through one cycle, for the step and for a session's owner alike: dropped when dirty, worked
  out again, settled against the one before (`Decided.Dense.settle`), which keeps that one where
  nothing changed and logs the key otherwise; a set logs the members its fold moved
  (`MemberGraph.next`, `SetChanges.folded`). A reader never checks a decision: what it finds holds at its snapshot. A
  change nothing reads costs the step one key lookup (`RenderBench.publishUnreadAttr`). It
  is the dependency-driven invalidation of an incremental build, done eagerly by the one writer,
  so readers only look up. So the index must name every key a decision reads: one it misses is
  kept stale, which `DecisionNumbersPropertySuite` checks on every test dashboard. With
  `Renderer(caches = false)` every decision is kept for its own snapshot alone: the caches-off
  oracle decides every snapshot afresh.
  A set is folded from the candidates the frame touched (`MemberGraph.derive`, §4b).
- **Work happens only where a dirty mark meets something shown**, "shown" asked by the reading
  session for its own screen. The step works out each dirty decision of the dashboard's, shown or not,
  since that is what says one changed, but renders nothing; a session's is made again only when its
  owner reaches it shown. One of a session's nobody shows stays dirty and costs nothing. A removal (`StateChange.Removed`) is a change like any other, so a decision that read
  the entity goes dirty.
- **A send reads one snapshot**, the one its slug's step published last (`LiveSlug.published`),
  never a newer store state, and the pre-read, the walk, the render key and the paint agree
  because of that (§0a, 8): read at two versions, a decision could differ between the pre-read
  and the walk, which is a fetch the walk needs and was not asked (§6). That `Shared` decides each
  thing once per snapshot is what makes it cheap, and the
  caches-off oracle, deciding afresh, ends at the same pages. A new per-update decision joins
  `Shared`, with its dirty edges; it does not get a record of its own.
- **A decision that reads a fetch is the step's while the store holds its answers**
  (`StoreState.answers`), like any other. With one missing (nobody has asked yet, the recorder
  failed, or it was dropped) the step leaves it unmade and logs its key when dirtied, and each page
  makes it for itself, keeping nothing, in **rounds** (`Renderer.decide`): a walk that reaches
  one it lacks the answers for notes them, reads it as not shown, and walks again once they are
  answered in one batch. Siblings share a round, so the rounds are the nesting depth of such
  decisions, and a hidden one's fetch is never asked. Outside a run, such a decision raises.

The step publishes each snapshot before it rings the doorbell, so a pull it wakes reads it; a
reader before the step's first snapshot (a start, a swap) waits for it, and one whose renderer
was swapped out reads the store's newest, which the swap repaints anyway. A snapshot holds
nothing of the one before it, so an old one goes once nothing reads it. A viewer's open popup
and a selected tab are its values of a variable, which its `Shared` is viewed at; the case is a
lookup of it.

---

## 2. The setup, in pseudo-code

The same thing as §1, in words, because the diagram cannot show ordering and lifetime.

### Boot — once per process

```
open ONE WebSocket to Home Assistant, subscribe_entities
  the opening frame IS the subscribed set in full, so there is no separate seeding step
  UNFILTERED at boot — nothing is built yet, so nothing knows which entities matter,
  and it is this frame that fills the store the boot waits for
create ONE StateStore              // for every dashboard, not one each
evaluate the ONE entrypoint        // site.pkl -> slug -> dashboard (ADR 0021);
                                   // decoded PER SLUG, and neither a broken
                                   // dashboard nor a broken entrypoint crashes
                                   // the boot — both register
  minify every inline CSS/JS piece  // build/Minifier, the themes' and the slugs' in
                                   // one batch; content-addressed on disk, so only
                                   // an unseen piece starts an engine, closed
                                   // after it (#153)
  compile each distinct theme once // CompiledTheme, held by every slug wearing it
  compile each slug in the theme it wears  // its own, else the site's (ADR 0021)
  per slug: one RendererState in a SignallingRef
      Ready(renderer) when it built, Failed(message) when it did not
      // hot-swapped on edit; a failed dashboard is watched, serves an
      // error page, and rebuilds live when the source is fixed
  per slug: one doorbell
create ONE Sessions registry, and ONE LiveSite holding all of the above
  // plus, per slug, what it evaluated to and whether the entrypoint owns it
dashboard steps follow the registry // dashboardSteps reconciles toAdd/
                                   // toCancel against LiveSite.changes
  // a step STARTS IMMEDIATELY, and runs whether or not a browser connects
```

### Membership moves while it runs

The slug set is not fixed at boot, and the registry write IS the step's
lifecycle — there is no second path that could disagree:

```mermaid
flowchart LR
  EDIT["a *.pkl changed<br/>(the entrypoint, an import,<br/>or a file APPEARING —<br/>the dir is watched too)"] --> RE
  DUMP["dump swapped in<br/>DumpRefresh"] --> RE
  RE["ServerApp.reloadSite<br/>re-evaluate the ONE entrypoint;<br/>validate only a slug that decodes<br/>unlike what it serves"] --> DIFF{"LiveSite.applySite<br/>per slug, vs the content<br/>recorded beside it"}
  DIFF -->|unchanged| NOOP["do nothing<br/>— a write would swap the renderer<br/>and repaint every viewer"]
  DIFF -->|new or changed| INS["install<br/>origin = FromSite(content)"]
  DIFF -->|"gone, and the site's<br/>to reclaim"| RM["remove"]
  INS --> REG[("LiveSite<br/>SignallingRef of<br/>slug -> LiveSlug + Origin")]
  RM --> REG
  PUSH["POST /system/push/:slug<br/>no source at all"] --> PSH["installPushed<br/>origin = Pushed"]
  PSH --> REG
  REG -->|discrete| RECON["dashboardSteps<br/>toAdd / toCancel"]
  RECON -->|toAdd| START["start that slug's step"]
  RECON -->|toCancel| STOP["cancel it"]
  REG -->|discrete| NARROW["ServerApp.narrowFeed<br/>union of watchedEntities"]
  NARROW --> RESUB["HaFeed re-subscribes<br/>switchMap, new entity_ids"]

  classDef ok fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef store fill:#fef3c7,stroke:#b45309,color:#0f172a
  class NOOP,START,STOP ok
  class REG store
```

Four properties worth stating, because each is silent when broken:

- **Installing a slug IS starting its step**, and removing one IS stopping
  it. A removed slug cannot leave a fiber diffing every state batch forever.
- **Removal only ever reclaims a slug the ENTRYPOINT dropped**: every live slug
  records its `Origin`, so a pushed one (ADR 0010) cannot be in the removal set —
  it is not the entrypoint's to drop, and no second copy of the membership has to
  be kept in step to know that.
- **An unchanged dashboard is not re-installed.** The watcher fires on anything
  in the workspace; writing a `Ready` state anyway emits on the slug's
  `SignallingRef` and installs a new renderer, which repaints
  every open browser. The comparison is per slug, so one author's edit repaints one
  dashboard, and validates one: a slug that decodes equal to what it serves, in
  the same theme, gets the served `Validated` back, neither compiled nor
  minified again (`LiveSite.serving`, `DashboardBuild.reused`).
- **The registry also decides what HA is asked for.** The upstream
  `subscribe_entities` carries the union of the registered slugs'
  `watchedEntities` (ADR 0030), so installing, removing or rebuilding a
  dashboard rotates the subscription. An entity no dashboard reads never reaches
  the process at all — which is why the store's contents are the dashboards'
  entities, not the house's.

### A browser opens a dashboard

```
GET /d/:slug
  a Failed slug serves the error page: a self-contained HTML document (no
    renderer, no theme, no cursor) naming the slug and the build error, with an
    editor link straight to the source — the fix path. Its only script is the
    Datastar module; `data-init` opens the dedicated `sse/dashboard/<slug>/recover`
    stream, whose `_reload` signal the page's `data-effect` turns into
    `window.location.reload()`. Opening under `Failed` sends the inert
    `recover-open` comment (dropped by the browser before Datastar), not a
    reload (no reload loop); under an already-`Ready` slug it sends an
    immediate reload (the fix landed between render and connect). Recovery
    reloads exactly when the slug does — a fix, or a re-broken edit whose
    changed error message the page must show — or when the slug leaves the
    site: a boot whose site would not evaluate serves only the `dashboard`
    placeholder, and the repair removes it. Non-HTML consumers see
    a failed slug as absent, exactly like an unknown one
  evaluate each variable's start from the store (once; never followed), under the
    `v.` choices: the render and its selections read both
  render the WHOLE page from the current snapshot
  mint conn; create Session{slug, vars, initialValues, position} and its owner
  sent  = position = the snapshot's version, which also names the painting — the
          page renders it into itself, so the document is the first send, and a
          reconnect echoing it holds everything the page painted
  register it, and schedule a reap if no stream adopts it within AdoptionWindow
  embed in the page as Datastar signals: the cursor under `_cursor` (reloadHash,
    patchHash, send), conn, and haDown READ FROM `healthy` — not a hardcoded false,
    or a page loaded while HA is unreachable renders as healthy until the
    stream corrects it
  ...and conn again on the data-init URL, which is what the connect reads
  close the body with fhScroll(slug): re-apply this tab's saved scroll offset
    // LAST, so the body's full height is already laid out and the offset
    // lands before the first paint. A page holding a streaming fetch is not
    // bfcache-eligible, so crossing dashboards by a page load has no browser
    // mechanism to fall back on; one in place saves and restores the same key
    // (`fhLeave`, `fhLanded`)

GET /sse/dashboard/:slug/patch
  the dashboard is the one of the session `conn` names, else the URL's
    // a stream that swapped sessions retries at the URL it was opened with (below)
  an UNKNOWN slug is a 404, decided on the stream's own single lookup:
    // not in the route — a route-side `renderers.get` and the stream's read
    // could disagree (a slug removed between them) and answer a 200 empty-body
    // SSE instead. Nothing is registered by the time the gate says no
    // (registration is bracketed to the stream body, which never runs).
    // A request naming a `conn` is an open page's: it gets `_reload` instead of
    // a 404 or 401, or it would retry for days (`refusedStream`)
  announce `conn` ONLY if this URL named none (a bookmarked SSE endpoint):
    the document seeds it, so echoing it back says nothing
  retire the session `?prev=` names, if any, unless a stream is HOLDING it
    // this tab's previous document, from sessionStorage. A reload mints a
    // fresh conn, so without this its predecessor sits in the registry for a
    // whole linger window, its decisions and log kept with it.
    // Retiring is all that is wanted: the old session describes a DOM that no
    // longer exists. The not-Held guard is for a DUPLICATED tab, which
    // inherits sessionStorage and would otherwise evict a live viewer
  adopt the session that URL's conn names (epoch++); mint one under the same id
    if it is gone — a reap, a bookmark, a restart: it painted nothing, so it
    resumes from the shared log or repaints (below); costs bytes, not
    correctness. Only such a session adopts the choices the reconnect carries
    (a variable the URL names from the URL's query, `_query`; the rest
    committed) and where the page opened each one a URL mirror compares to
    (`Server.carriedInitials`): a live one's own are all of them
  opening patches, narrowest that is still correct (`Opening.of`, a pure value):
      resume   if the session was painted under the serving renderer and the
               echoed number `e` is in the painting's..`sent`: an ordinary pull
               when `e` is `sent`, else the same pull from `e`, filling
               sets' hosts (§2, Reconnect). However long no stream was attached, the
               logs name it all. A session that painted nothing resumes too, from
               `e`, when `e` is at or after the serving
               renderer's marker (`LiveSlug.marked`) and not past the head; it
               becomes that renderer's painting at `e`, every variable logged
               in its own log first so what each decides is sent again (no
               log names its choices, and a fill can land without its commit)
      repaint  if it does not, with its `RepaintReason` (logged at debug)
                                   // one morph of the root, the open popup
                                   // a case of `popups` (Patches.repaint),
                                   // plus their signal values as a frame: a
                                   // seed whose text did not change is not
                                   // re-applied (ADR 0017)
      reload   if the document itself is stale, or the slug failed
    ...either ends with the cursor, haDown and the committed choices, so a banner
      frame lost in flight is restated too
    ...then position = sent = the number of the snapshot it read: that snapshot's
      log is complete up to it, and a repaint painted all of it. A repaint TAKES
      that number, or a lost one would look applied in a quiet house
  then stream: the outlet (pulls, writes, reloads — one step at a time, in
    step order; a pull waits for the outlet to drain, and then the send gap if
    it sent something (Server.paced), so versions landing while a slow client
    reads, or within the gap, coalesce; a variable change is not paced)
    ▸ merged with haDown and the keepalive comment
    // PULLS have no window to nest around: the doorbell hands a new watcher
    // its current value, so it pulls once at once, and the pull reads the
    // store, so a frame logged before this stream existed is in it.
    //
    // RELOADS are the branch where that does not follow. They are merged after
    // the opening block, so they subscribe once the cursor is already out, and
    // `renderer.discrete` gives a late subscriber only the CURRENT value —
    // which says nothing about whether it moved. So the comparison is seeded
    // with the renderer the HANDLER read, and the first pair asks "is what is
    // current still what I served you". Reading it off the subscription
    // instead cannot tell "unchanged" from "changed while nobody was looking",
    // and the second leaves a client on a dashboard that no longer exists.
    // Its repaint takes the popup and the tabs from the session's
    // variables, not the stream's request: that is what it CONNECTED with,
    // and would reopen a popup closed since.
  the whole response, AFTER untilRevoked wraps it, is interruptWhen'd on this
    stream's tenure: a later stream displaces it by taking the next epoch
    // NEVER on the stream handed to untilRevoked. fs2 interruption is scoped,
    // so interrupting a branch of that merge ends the branch without the merge
    // learning it completed, and the other branch is AuthGate's Stream.never —
    // the response body then never ends and the displaced client hangs.

POST /sse/navigate {conn, path, query, back}   (a navigate intent's click,
                                               or Back to another dashboard)
  the page decides first: only a path in `_nav` (same reloadHash, computed at the
    page load and each navigation) is posted; anything else is a page load.
    `fhNavigate` posts and the old page stays live; the landing's one event
    (`Patches.landing`: the changed head elements and the new root, replaced
    by id, `useViewTransition`) is where Datastar's view transition starts.
    Nothing is fetched first: a target's new sheets arrive with `fhHead` and
    are added beside the old ones, which go once they load, so a first visit
    may paint in the old sheets for a moment. A click it takes sets the ask
    `_path__pending` (ADR 0002), which lights the target's links and, past
    300 ms, spins their glyph as a slow tap's does. One navigation at a time: a click
    during one is dropped, a Back loads. No
    `fhLanded` by `LostMs` is a page load
  Server.swap: the page stream serving conn swaps to a NEW session for the path's slug
    refused (no stream serves conn, not served, no access, another reloadHash):
      not 204, and the page loads the target instead
  the stream is the page's (`PageStream`) and serves one session at a time:
    its outlet and keepalive stay; what is the session's — the pull, health,
    access revocation, the tenure it holds — is `Serving`, swapped as one
  the new session is minted and registered; the old one is detached, and a
    step queued behind the detach is awaited, so nothing it ran before lands
    after the new session's frames
  on the same stream, in order: the new conn; `fhLeave` (scroll saved, the URL
    mirrors let go, the target's URL pushed unless Back moved it); the head's
    scripts (`fhHead`: the sheets flipped on, the old ones removed, the
    theme-color; the script set), each only if it differs; the LANDING, one
    event under a view transition (`Patches.landing`): the changed style
    elements, the title, the banners (`#fh-banners`) if they differ, the var
    shell (`#fh-vars`), whose `data-init` is `fhLanded` (scroll, and the
    navigation's end), and the root, all REPLACED by id (a morph would carry
    one dashboard's node state into the other's node of the same id; every
    root is `core/page.pkl`'s `root`); the signals (committed, `_path`, the
    ask cleared, `_nav`, initial values). Datastar does not wait for the
    transition and would apply a frame behind the landing to the old page, so
    `shell.ts` holds those until `fhLanded` (`behind`, a workaround)
  the new session opens at a page load's initial values and the query Back
    carried (`Navigation.openingRequest`; the navigation's pure parts are `Navigation.scala`), never resumed: the page's cursor is the old
    renderer's
  a retry from here on adopts the new session; one the server forgot opens the
    dashboard at `_path`
  the old session is released and reaped at once: no page shows it any more

on disconnect
  release what the stream carries into a LINGER (Tenure.Lingering), but only if
    this stream still OWNS it — a displaced stream must not put the live one out
    to pasture
  under the swap lock (`PageStream.swapping`), so it releases the session the
    stream serves once a swap is whole, and a swap still waiting finds the
    stream unbound and swaps nothing
  it stays registered, so a client back inside LingerWindow
    resumes from its own position instead of paying for a repaint
  after the window, the reaper drops it — but only from exactly the tenure it
    expected, so a reconnect that lands while the reaper sleeps simply wins
```

A session's whole life is one value (`Tenure`), walked in order:

```
Fresh ──(a stream adopts)──▸ Held(1) ──(that stream ends)──▸ Lingering(1)
  │                             ▲                                │
  │                             └────(a reconnect adopts)─────────┤
  └──(AdoptionWindow passes)──▸ Reaped ◂──(LingerWindow passes)───┘
```

Every transition names the tenure it expects to replace, which is what makes
the reaper unable to race a stream: both decide on the same ref, so the loser
sees the winner's answer rather than acting on a stale read. `Held` is also the
only state that counts as a live stream (`Sessions.liveStreams`, the readiness
seam tests wait on) — a lingering session is registered and has nobody to send
to.

### An action POST and its feedback

The CQRS split (action POST is no-content; the result arrives later over the
stream, ADR 0005) leaves a click visibly answerless, so the card layer adds
client-only feedback around the `@post` — see `docs/adr/0019-an-action-in-flight.md`:

- **Busy, per node — one splice the card places, not four.** A card declares
  `busy = true` on the tap and splices `tapMod.guardClick` into its click
  expression and `tapMod.guard` beside it. Both carry their own `{{#busy}}`
  section, so the card places them unconditionally and an unguarded tap emits
  nothing. What lands is `data-indicator="_<id>__busy"`
  (the value form — the pinned bundle splits attribute KEYS on `__`, so the
  keyed form would arm a differently-named signal), `data-fh-node`, the refusal
  handler, `data-class:fh-disabled="$<id>__busy"`, and a click wrapped in
  `$<id>__busy ? '' : …` (a second click while in flight is a no-op). The
  indicator clears in a `finally` on success AND error. The signal is
  `_`-prefixed client-only state: it never joins a request and is per-node, so
  one card spinning never disables its sibling. A node re-render (the state
  change that is the whole point of the action) replaces the element and resets
  the signal — that is the NORMAL clear. The busy LOOK is TWO timings (ADR
  0019). `fh-disabled` (dim) and `fh-loading` (`cursor:progress`) bind straight
  to the signal and are IMMEDIATE — they answer the tap. The spinner
  (`fh-busy-spin`, or what the theme's class rule puts in its place — BeerCSS's `.shape.loading-indicator`,
  a self-morphing SVG mask around any `i.mdi` glyph the element carries; ADR
  0020) binds to `_<id>__busy_slow`, which a
  `data-on-signal-patch__delay.300ms` handler on the same element copies from
  the busy signal after the threshold — so a fast action never adds the class at
  all. The gate is that signal, NOT CSS: a class carries layout as well as
  paint, so `animation-delay` cannot defer it. `busyVisual = false` on a
  tap/slider drops every class binding but never the guard.
- **The slider's value commit is the second guarded element.** A slider commits
  on release (`data-on:change` → the value POST), so its range input carries the
  same pieces under its own `_<id>__busy_change` signal (never sharing the power
  button's name — the indicator counter is per-element but writes a named
  signal, so a shared name would let one element's `finished` clear the other's
  busy). While the signal is set the input is also `disabled` — safe because
  busy can only become true on release — so a drag back on is frozen at the
  browser and a programmatic `change` is swallowed by the guard. The busy class
  rides the `.fh-slider` track wrapper (and the head badge, whose icon spins
  during the commit).
- **A press is the server's own evaluation of a declared call** (ADR 0023).
  `POST /sse/call/<slug>/<callId>?node=<id>`, its body
  `{conn, posted, seen}`, which `tapMod.post` spells:
  `Server.tapCall` looks the id up in `Dashboard.calls`, by its kind. A
  `SetVar` is a choice of a node variable (`Server.choose`, below), which
  reads only `conn`. A service call is checked against the call
  on the node as it stands now (`Renderer.componentAt`, so a set member is its
  current clause); the server decodes `posted` as each `Posted` source
  types it, runs every field through `decided` (a fetch answered first,
  `Renderer.press`), refuses a `seen` that is not exactly the node's seen
  fields at their values now, and calls HA. A seen field is a `Handler` slot
  the build added to the node (`Ready.seenSlot`, ADR 0017), so it rides the
  seed and the signal frames as every signal slot does, and the press reads
  it from the page.
- **A refusal is signals on a 200, not a status** (ADR 0024). Every refused
  action — HA rejecting the call, a call this dashboard does not declare or the
  node does not place, a `seen` the server now disagrees with, a posted value of
  the wrong type, a `conn` on another slug — goes through `Server.actionRefused`
  and answers 200 with a `datastar-patch-signals` body: `_<node>__error` on the
  control that was pressed, `_<group>__pending` cleared, `_toast` carrying HA's
  own message. The two ids ride in the action's query string, read off
  `data-fh-node` at click time. The bundle parses a response body only on
  exactly 200 (`if (M !== 200) { … return }`), which is why a 4xx could never
  have carried any of this.
- **Nothing can be read, so no ask is outstanding — one rule, in the shell.**
  `Server.PendingSweep` clears every `*__pending` signal on a non-200 response,
  via `@setAll('', {include:/__pending$/})`. It is a page-wide fact, so it
  neither knows nor needs which group asked; a refusal the server SENDS is
  different and names its own group. A dead stream clears nothing and only
  shows the banner: the reconnect's opening block (`openingSignals`) restates
  the committed choices and empties every declared variable's pending signal. Busy signals
  are not swept — the bundle dispatches `finished` in a `finally` and the
  indicator clears on a counter, so a busy state cannot outlive its fetch.
- **Failure toast, in the shell.** `<body>`'s signal-patch handler calls
  `window.fhToast` when `_toast` is written, showing a themed `fh-toast`.
  `shell.ts` also keeps a `datastar-fetch:error` listener for what a signal
  patch cannot reach — a response that is not 200 at all, whose detail carries
  only `status` — filtered to elements under a `[data-on\:click]` (the
  escaped-colon selector; the persistent stream's errors arrive with `el` =
  `<body>` and are already the `_sse`/haDown banners' job).
- **Connection banner, the same split the other way.** `shell.ts` also
  re-dispatches the `datastar-fetch` events whose element IS `<body>` as
  `fh-stream`, and the banner's debounced `data-on` binds that. The filter
  cannot live in the banner's own handler: a debounce keeps only the last event
  of its window, so an action's fetch would displace the stream event it
  followed. Both directions have bitten — a rejected click raising
  "Reconnecting…" on a live connection, and a stream frame landing during a
  failing tap putting the banner away again.
- **The feedback layer never blocks the patch path.** A call that WORKS answers
  `NoContent` and the state change flows back over the persistent stream; a
  rejected one answers signals and never touches the stream.

### A state change arrives — once, globally

```
StateStore.update(frame)                    // ONE Ref.modify for the whole frame
  version++ ONLY if some entity's content really moved
  the source log: each moved FIELD's key -> this version, latest wins (a key
    leaves its old version's bucket), in the SAME modify as the values, so a
    snapshot always carries a log complete up to its own version. A field is the
    state or one attribute (`Field`); a Replace is diffed whole, a Merge over the
    attributes its delta names; an entity appearing or leaving is its `Entity` key.
    Only fields some live index reads are compared (`StoreState.watched`, below):
    a change nothing reads is still stored, versioned and published, and writes no key
  publish Frame(changes, state, keys) on `frames`  // a change is Moved or Removed;
                                             // `keys` are what the log was given

every slug's step wakes (Renderer.step)     // its stream began with the state
                                            // current when it subscribed: that
                                            // first frame seeds its fold
  each key the frame logged looked up ONCE in the source index (`frame.keys`);
      a frame whose keys nothing here reads wakes nobody
  the next Shared: the previous one's decisions minus those the frame's keys
      DIRTY (no cascade: a decision reads states and answers, never another
      decision). A session's decisions are not the step's: its owner keeps
      them (`SessionDecisions`). Each set,
      then each pick and `valueWhile`, of the dashboard's the frame dirties is
      worked out (`Renderer.derive`, each kind through
      `Decided.Dense.derive`), and what differs from the snapshot before is
      logged under its key in the snapshot's derived log at the frame's
      number, in one write
  ring the doorbell IF some derivation reads a changed key   // the house's
                                                             // other entities
                                                             // wake no session
  NOTHING about a screen, a session or a plan: the step decides no visibility

each connection wakes and PULLS (Server.pull, one owner step)
  read the store: ONE snapshot, its values and its logs
  keys = the store log's and the derived log's after `position`, the session
    log's after `own`
                                                // none this dashboard reads -> done
  the owner first works out its own sets, picks and `valueWhile`s the logs dirtied,
    where shown (Renderer.deriveSession, PickGraph.chosen): one that differs
    from the one it dropped, or that it never held, adds its key, logged in
    the session's log at its next number once the pull is done
  what the keys reach (Renderer.owedBy), for THIS session's screen, at its
  values: each slot reading a key whose card is on its screen
      a static card in a container on its screen
      a member's card while the member is present (MemberGraph.reach)
      a set's or a pick's nodes slot on its host
  resume(keys, snapshot, its values)
      -> send each card a key reached a slot in the HTML of, rendered IN
         THE PATCH FORM, compared with nothing
      -> and ONE datastar-patch-signals frame for the signal slots a key
         reached, compared with nothing. A node whose only movement was
         a signal slot therefore works out no HTML and emits no element patch at
         all — that silence is the feature (ADR 0017), which is why the frame is collected from the
         CANDIDATES rather than from the patches. A fill's subtree signals ride
         it too: the fill morphs onto what the page has, and the
         morph re-applies a seed only where its text changed
      -> per host a key names: a pick's, or a set's by its own key, is
         filled; for each member key (MemberGraph.steps), a member the page
         may hold leaves, and one shown now is placed before its current
         successor — every leave, then each host's fill or places, back to
         front. Nothing inside a range sent whole or leaving is morphed or
         placed too
  position = the snapshot's version                // ALWAYS, even when it was
                                                   // owed nothing
  write bytes — but ONLY if there were any, that number last (`sent`): a pull
    this client was owed nothing for is silence on the wire

a node variable changes — the same path, started by the session (Server.commitVars)
  take the session's next own number (`SessionState.ownEvent`): no store number and
    no frame, so no other session wakes
  log the variable in the session's OWN log at it
  the pull above, from the store's current snapshot: it lands behind the HA changes
    already waiting and sends them too
  the commit signals last, with both numbers
```

A member that left and came back between two pulls is logged, and the log says only that it
changed last, so it leaves and is placed as it is now. A pick that went there and back is filled the
same way. Becoming shown is a host's fill or place, which sends the subtree whole.

### The logs

Two logs, each numbered by its owner: the store's, for the sources every session shares, at the
store's version, and each session's own, for its variables, at its own counter, gone with it.

```
source key -> the number it last changed at                  // no content, no
                                                             // dashboard, no screen
  a key is a field of an entity (its state, or one attribute), or the entity
    itself when it appeared or left; or, in a session's own log, a variable
  what is logged is what some renderer reads: `StoreState.watched`, per entity,
    every field or a set of them, the union of each slug's renderer's reads
    (`Renderer.watched`, from the index). A step registers its renderer's reads
    (`StateStore.watch`) BEFORE it subscribes to the frames, replacing the slug's
    old ones, and drops them when the slug fails or goes (`unwatch`). A renderer
    is `Ready` before its step gets there, so a watch that widens writes the
    `Entity` key of whatever it adds at a number of its own, which every session
    reads, and rings the doorbell: a superset is always safe, a subset for one
    moment loses a change for good
  a later change overwrites — latest wins; a key moving leaves its old bucket,
  so a log is bounded by its keys and `since(v)` costs what changed
  the numbers start from the clock, so one from before a restart is older than any
    of this process's
  it knows no renderer, beyond one MARKER per dashboard, `SourceKey.Dashboard(slug)`,
    which the dashboard's step logs when a renderer is installed (`stepFor`, after the
    swap, beside the renderer in `LiveSlug.marked`): a page echoing a number before it
    was painted by another. A live session painted under another one repaints by its
    painter (`Server.swapAnswer`); a forgotten one by the marker. A page load reads the
    store before the renderer, so its number never claims a later renderer's marker
absence means "unchanged since the process started", which the client's page
  already shows
```

### Reconnect

Same call as a live pull; only where it reads from, and whether a set is placed into or filled, differs.

```
client sends back its stored signals: reloadHash, patchHash, send, beside conn
  head moved -> reload
  no cursor, a page painted under another renderer, an echoed number before the
    painting or past `sent`, or a session that painted nothing (an unknown conn: a
    restart, a reap) whose echo is before the marker or past the head -> full repaint
    (`Opening.of`, one `RepaintReason` each)
  a session that painted nothing, echoing a number the marker allows -> the pull
                        below from the echo, a set's host filled, and a variable the session took
                        otherwise than the page's committed signal is logged in its
                        own log first, so its readers go too
  the echo is `sent` -> an ordinary pull: nothing was lost
  the echo is older  -> the keys both logs name after it, as a pull's, with a
                        set's host filled rather than placed into
```

What a lost send carried, some key after the echo caused, so the logs name it, and it goes again
at its current value. A place is not safe to repeat, so a set's
host is filled there too. A change made while no stream was attached is the same case: its number never
reached the page. However long no stream was attached, the logs name every key that changed
meanwhile, so a reconnect resumes; nothing about who was watching enters them.

---

## 3. How a key reaches a session — the source index

Nothing here renders, and nothing here is per frame. The source index (`SourceIndex`, one per
renderer) maps each source key to the slots that read it (`Readers`, each a `Reader(at, out)`),
built from each card's slots (`SlotReads`) and the graphs at index time.
A key is a **field** (`SourceKey.Field`: an entity's state or one attribute) wherever the build
knows the field a derivation reads (`Part.State`, `Part.Attr`; `ValueExpr.fields`, `liveFields`),
and the **entity** (`SourceKey.Entity`) where it does not (a whole read, a CEL input that is a whole
entity, `dependsOn`, a candidate's own reads, a set's presence): over-approximating is always
correct, under-approximating never is. A whole entity handed to CEL as `value` is narrowed at
build (`ValueExpr.sourceReads`, `Cel.valueFields`): when every use of `value` in the first CEL
step is `value.state`, `value.attr.k`, `has(value.attr.k)`, `value.attr[?'k']`, `value.attr['k']`
or `'k' in value.attr`, the read keys exactly those fields (`entity_id` and `domain` name
nothing); any other use (`value` passed whole, `value.attr` alone, a computed key) leaves it whole. A CEL's named
whole-entity inputs are not narrowed. A `present()` or count input reads, per candidate, the
fields its guard and a `first()`'s order terms read of it (`ValueExpr.fields`), or its state where
they name none, so a candidate that appears or leaves is still heard. Those fields dirty the
aggregate; a slot is indexed under the aggregate's own key instead (`ValueExpr.readsBy`,
`Ready.Slot.moved`), and not under a fetch only the aggregate reads (`Ready.Slot.movedByFetch`). One
reading a fetch at a viewer's window is held by nobody: the slot is reached by the fields and works it out itself. `FieldKeysSuite` holds every
slot, pick and guard to it: a field outside what it declares never moves its value. A lookup is one map get: `Field(id, f)` answers `f`'s readers
joined with `id`'s whole readers, and `Entity(id)` every reader of `id`, both joined once when the
index is built.

A slot's output (`Out`) picks its patch (§0a, 7): `Html`, a slot in its card's
HTML, morphs the card once however many of its slots the keys reach; `Signal(slot)` goes in the signal frame, named from the card's plan at the pull
(a member's names are its candidate's); `Nodes(gid)` fills that set's
or pick's host, and `Member(gid, n)` places or leaves one member of it. Where the card sits (`Place`) decides whether the session shows it:

| `Place` | the card | on this screen when |
|---|---|---|
| `Tree(container, card)` | a static card, or one in a case | its container is shown |
| `Member(set, clause, candidate, card)` | the card in one candidate's member | the member is present in `clause`, its set is shown (a nested set's owner present), and a card in a case below the member has that case shown (`MemberGraph.reach`) |
| `Members(set, clause, at)` | the card at `at` in every member (`Member.ordered`) | the same, for each member present: one entry for a key every candidate's card reads alike, whatever the set's size |

Every live read the server follows belongs to a slot: a value or cell slot, the inputs bound to
it, `dependsOn` and `valueWhile` inside it, a fetch's window and the variable choosing it, a tap's
`seen`. Not a slot bound to a variable's own signals (`chosenSignal`), which the browser follows,
nor a read made once at render. A fetch the slot reads is its own key (§6, a fetch). A
variable key is looked up like any other; the session's own log holds only its own. A set's
host reads only its owner's keys (`SourceKey.Set`, and `SourceKey.Member` per candidate); its
decision reads (`MemberSource.movedReads`), per candidate, what its
guard reads of it and of what it names and what the order's terms read of it, or its state where
none reads it (an entity key, a candidate appearing or leaving, reaches every read); the order's
reads of other entities move the whole ordering. So an attribute nothing reads dirties no set and
logs no key. A set of areas or floors reads what its guards name.

The decision cache keeps its own table of the same shape (`Decided`, a `KeyIndex[Shared.Dirty]`):
per key (a fetch's included), the aggregates, sets, picks and
`valueWhile`s it makes stale, and the sets whose order as a whole it moves, built from what each
decision reads (a viewer pick reading no entity is always reused).
The step reads it for every frame, to drop what the frame dirties and work it out again (§1a), and a session's owner for what its own log names; the pull never does. A session asks the pull's index at its
own pull, for its own screen (`Renderer.owedBy`), so the index stays static and the visibility a
pull uses is the reading session's alone.

---

## 4. Why a flip is a host's fill

A flip is server truth — the branch every viewer must move to — but *which* branch a given viewer
has shown, and what belongs inside it, depends on selections below it. So a pick's
owner logs its key when its case changes, and a pull fills the pick's host when that key is logged
after its numbers: a viewer whose case did not move is sent nothing. A branch no
connected viewer reaches is never rendered at all.

A viewer pick (a choice reading a variable and state) is the same: decided at the pulling
session's values, kept in its own decisions (`SessionDecisions`).

That is the same mechanism as a set's, not a second path — which is the point. A pick is a host
showing at most one key: a switch has nothing to keep, so the plan is one fill; a pick showing
nothing has its key leave.

---

## 4a. Cards, nodes and regions — what a patch may target

Everything above says "a node's patch". This is what decides which nodes have one.

A **card** is a template with named **regions** — its nodes slots, the holes something else fills
(`CardDef.regions` on the wire, which the Pkl card's `slots` list builds). The card alone decides
the node's kind, and that is the whole rule:

```mermaid
flowchart LR
  CARD{"CardDef.regions<br/>empty?"}
  CARD -->|yes| LEAF["LEAF<br/>its template IS its patch fragment"]
  CARD -->|no| STRUCT["STRUCTURE<br/>its element contains what it holds"]

  LEAF --> L1["a patch target · elementId = the node's .fh-cell"]
  LEAF --> L3["cacheable · byteSlotValues is Some"]

  STRUCT --> S1["NEVER a patch target — a patch would carry<br/>its regions' bytes back with it"]
  STRUCT --> S2["never cached"]
  STRUCT --> S3["a live BYTES slot on it is a BUILD ERROR;<br/>a SIGNAL slot is fine — it never becomes bytes here"]
  STRUCT --> S4["its seeded signals are held by nothing: a fill or repaint sends them"]

  classDef leaf fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef struct fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  classDef q fill:#fef3c7,stroke:#b45309,color:#0f172a
  class LEAF,L1,L3 leaf
  class STRUCT,S1,S2,S3,S4 struct
  class CARD q
```

**A region is filled by NODES, and that is what makes the guarantee structural.** There is no hole a
patch could reach through, because every hole holds nodes with ids and patches of their own. A card
that wants its own markup to move puts that markup in a region as a node — a slider's head is a leaf
card beside the rows for exactly this reason.

A node's fill decides how a region is filled:

| Fill | Filled by | Element id | Rendered |
|---|---|---|---|
| fixed nodes | the node's own nodes in that slot | none — they arrive nested | with the parent, in one pass |
| a choice (`Fill.Nodes(Chosen)`) | the case its PICK shows, a node at the id a fixed node at its index would have, the otherwise after the cases (`Dashboard.picks`); per viewer over a variable, per version over state | the node's root: the choice is its card's whole template, and one beside other content sits in a `group` | only the picked case, lazily |
| a set (`Fill.Set`) | the members `MemberGraph` decides (§4b) | the card's root | each member a node of its own |

Laid over one slider and one tabs card:

```mermaid
flowchart TB
  subgraph SL["node c_0 · card &quot;slider&quot; · STRUCTURE"]
    direction TB
    SH["region head → c_0_head_0<br/>card &quot;sliderHead&quot; · LEAF<br/>◀ a brightness tick patches THIS"]
    SM["region children → c_0_0, c_0_1 …<br/>card &quot;slider&quot; each · member rows"]
  end

  subgraph TB2["node c_1 · card &quot;tabs&quot; · STRUCTURE"]
    direction TB
    BAR["region children → c_1_0, c_1_1<br/>card &quot;tab&quot; · LEAF each"]
    PANEL["region panel → c_1_panel_0<br/>card group · A CHOICE, its whole template<br/>◀ a tab switch is one Inner into its root"]
  end

  SURF[("the pick at c_1_panel_0<br/>cases c_1_panel_0_0, c_1_panel_0_1 …<br/>one shown at a time")]
  SURF -.->|fillHost| PANEL

  classDef struct fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  classDef leaf fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef store fill:#fef3c7,stroke:#b45309,color:#0f172a
  class SH,SM,BAR leaf
  class PANEL struct
  class SURF store
```

Note what the slider buys by being two regions: the master's state moves `c_0_head_0` and reaches no
row, because the rows are not inside the head's element. Nothing checks that at render time — the
rows are simply somewhere else.

**Ids carry the region.** A child's id segment is its index within its region, prefixed by the
region name unless it is the default one (`LayoutNode.segment`): `c_0_0` in the default region,
`c_0_head_0` in `head`. A region name can never look like an index — `validate` rejects an all-digit
one — so the two shapes cannot be confused.

## 4b. The member graph — a member container's members ARE nodes

The dashboard's graph has two halves. The **static** half (`Renderer.allIndexed`) is computed once
from the `Dashboard`: every authored node, keyed by its location-derived id. The **live** half is a
container's members. `MemberGraph` holds no state: it decides members through a version's
`Shared`, and a later version reuses them unless a change dirties them (§1a).

**One kind of container feeds it**: a card whose nodes slot holds a `Fill.Set` (its compiled node's `Content.Live(slot, LiveFill.Set(…))`), via `MemberGraph.MemberSource`. The set is its card's whole template, so its root is that card's root (`core/group.pkl`'s `group` for `.build()`), written by the library and walked like any structure card's, its one hole filled with the members.

The two halves are two files, and the seam between them is one sentence: **`MemberGraph` decides
presence and order, `Renderer` paints.** `MemberGraph` reaches back into the renderer for nothing —
it is constructed from the sets of the nodes in the static index plus the dashboard's `TreeIndex`, and
answers membership questions with no template, no mustache context and no document walk. The
painting stayed behind: a member is walked by the same `tracedInto` as the static tree, from the
set's case and from `renderMemberTraced`.

**`PickGraph` is the same split, for the other decision.** Which case of a pick is
shown, which tab a viewer is on, and which clients a patch at a given node may reach: selection and
visibility, decided there and painted here. What may be hidden is a CONTAINER: a pick's case, a
popup among them; the page's root never is. Every node is in the innermost one holding it, which
the `TreeIndex` records, members' nodes included. A node is shown while every case up its chain is
picked.

**A container is a node, so inside a renderer it is its `Ix`**: a viewer's open set is a `BitSet`
(`PickGraph.chosen`: the cases its values pick, computed each step from the values and the
state), and `PickGraph`, `MemberGraph` and the renderer's per-container maps (static nodes, the
entity reverse index) are keyed by it; the page's root is `PickGraph.pageRoot`, always shown and
never in an open set. Nothing spelled as a container is kept on a session, so only `VarKey`s
cross a renderer swap, which `Renderer.recheck` checks.

Both are `private[runtime] val`s on the renderer, reached as `renderer.members.…` and
`renderer.picks.…`. Deliberately NOT re-`export`ed: a delegating wrapper reads as though the
renderer decided these things, which is what the split exists to stop, so the call site names the
half it is asking.

| | |
|---|---|
| candidates | a STATIC list, decided at build time |
| what the runtime decides | presence and ORDER — it never invents a member |
| a member's node | the COMPLETE node of the case that holds (`Choice`, ADR 0033), `entity_id` already on it; a case is a clause, and its index is the clause |
| woken by | a change to a candidate, **or to an entity a guard names** |
| placement | the authored candidate order |

`MemberSource` was a trait over two implementations until query-driven groups
(`LayoutNode.Dynamic`) were deleted, and every difference between them followed from one thing: a
query group's members were invented at runtime, so it could not say who its candidates were, could
not place them by anything but entity id, and had to rescan the whole state map to find them. ADR
0003 has the rest; sets are authored through `@fh-dashboard/query.pkl`.

**Sets NEST.** A set inside a member — "a tile per room" — is an ordinary container with an ordinary
id, because a set's candidates are static and so the whole tree of them is enumerated at renderer
construction (`MemberGraph.sources`), before any state arrives. Its id says where it hangs:
`<member>_<clause>_<child path>`, every segment static. The inner members are graph nodes like any
other, so a bulb patches its own element and its tile is never re-rendered — which is the point of
nesting rather than composing bytes.

Two rules hold that up, both silent if broken: `Member.entitiesOf` stops AT a nested set (descending
would wake the tile on every bulb inside it), and every set a pull fills or places into is in
`MemberGraph.sources`, a nested one under its owner and clause. The second was a real bug, a
nested set left out of what was asked: correct ids, correct HTML, zero patches.

The id scheme itself is ONE function, `LayoutNode.innerSetId`, and one walk calls it: `TreeIndex`,
whose ids `MemberGraph.sources` registers a container under and the render walk paints. A
second spelling of it is the same silent failure again: a pull targets a container the browser
does not have. `SetSuite` pins the property rather than the spelling — every group the
markup shows is one the graph registered, two levels deep.

**A set is folded, not rebuilt.** Its owner holds every present member in order, a limited set's past
its cut too, each with its order key (`GroupMembers.all`, `orderKeys`). A frame's touched candidates
are taken out and put back where a full sort would put them (`insertAt`), so the rest keep their
order, and whatever moved is among the touched, crossed the cut, or is outside the longest run of
those put back between the same two of the rest (`SetChanges.folded`). Where every candidate is
touched (a key moving its order as a whole, an order term reading another entity, a fetch, a
variable, or caches off) the same fold runs over every candidate, and once any moved, every member
is taken out, so what stays is the whole set's longest run (`MemberGraph.Source.foldedWhole`). More
than half of what it shows changing logs the set's key instead, a fill then costing less than the
places.

**Both owners fold the same way** (`MemberGraph.next`, `AggregateGraph.next`): from what the owner
held and the keys logged since. The step's keys are its frame's. A session's are read when its
page shows the decision: a pull that drops one keeps it with where it held (`Kept.Dropped`, the
store's version and the session's own number), and the keys are the store's log and the session's
own after that. Which keys move every candidate is the stale index's to say, for both kinds and
both owners (`Dirty.wholeSets`, `Dirty.wholeAggregates`; a session asks `Decided.movesEvery`).

A pull may be any number of changes behind, so it asks whether its page may hold a logged member
(`GroupMembers.heldAt`, from the member's last entry and exit, `Seen`). It is exact for a member that
changed at most twice and else answers yes: a leave of what is not there only warns, a member left
standing would be wrong.

A member is a real `LayoutNode.Component` — a card, its slots including the entity as a literal
`entity_id` slot, its cell — stored under the id its entity derives. That literal slot is the
whole trick: set ONCE, at membership time, it is all it takes for a member to stop being special.
The render cache keys it under its clause's `Ix` and its `byteSlotValues`,
`renderPatch` renders it from those values, `elementId` patches it. There is no reverse `childId -> entityId` lookup,
because nothing needs to recover an entity from an id — the node carries its own binding, as every
other node does.

**A member's children are nodes too.** Every compiled node carries its id, given once by
`TreeIndex`, the one walk that mints them, so no render builds one. Below a member they are the ids
the static tree would have (`LayoutNode.childId` from the member's id; a nested set's is
`innerSetId`, which names the clause), and every `Member` indexes its subtree under them
(`Member.nodes`). So the card rule holds
inside a set: a member that is a leaf is its own patch target, and one holding regions is
structure, patched through its leaves, with choices of its own (a slider's main controls).
Lookups by id go through the member's current clause (`MemberGraph.nodeAt`), since every clause
of a candidate mints the same ids below it; a render key names the clause for the same reason, and
so does a pick: a choice inside a clause carries it (`Dashboard.Pick.within`), its
id is `<host>_k<clause>` (`Dashboard.pickId`, the compiled node's `group`), so two slider clauses keep
their own heads, and a write swaps only the pick of the member's current clause
(`PickGraph.groupShown`). A member holding nodes has no one element to send, so its arrival and a
clause switch (a different node, or the same node in another clause) place it whole, rendered per
viewer (`renderMemberTraced`); a pick first shown that way takes its
case from the viewer's values (`PickGraph.decide`: a lookup, or the session's decision for one
computing over them), and a pick over state the branch its state picks. So an `If` on live state inside a clause flips only while its member
is present in that clause, before and after the frame (`PickGraph.groupShown`); the frame
finds it from the changed entities, not by walking every group (ADR 0007).

Three properties hold it up, and each fails silently if broken:

- **A member is selected like any other node.** A pull (`Renderer.owedBy`) reaches the cards inside members whose
  slots read a key (the source index's member entries, checked by `MemberGraph.reach` against each
  shown set's decision in `Shared`; a nested set only while its owner is present), as it reaches the static cards, so a member's node re-renders because something it binds moved — the group's query is asked
  about MEMBERSHIP alone. Two consequences: a case slot naming a second entity ticks (it never
  did, silently), and a member's container must be placed through the index or a member inside a
  case reaches clients who are not shown it. A switch to a card binding nothing live has
  no edge to name it, but needs none: a switch logs the member's key, so it leaves and
  is placed in its new clause.
- **Ids are key-derived, never positional.** A positional id renames every node below an arrival,
  which is exactly what a per-member delta exists to avoid. Position is the ORDER (the group's
  member list, which is also what an insert anchor reads); the key is the IDENTITY, the member's
  entity. A CANDIDATE SET
  has no arrivals — its candidates are static — so the invariant is not load-bearing there; keyed
  ids stay anyway, because `c_light_taklys` is readable in a patch log and `c_3_7` is not.
- **A reader reads its own version's decisions, never a newer one's.** A page, pull or resume
  reads membership from the `Shared` of the version it renders (`membersOf`, `memberAt`, §1a).
  A reader that took the step's latest instead would pair a store ahead of the step with
  members behind it: a page claiming the new version while showing the old members. A reader of a snapshot no step made
  works a set out without keeping it: only the step writes one.
- **A case switch re-materialises.** The node is state-derived, so a frame moving the matched entity
  across a case boundary REPLACES it. Marking it changed is not enough: the card would render
  happily, from the wrong branch, for as long as the entity stayed a member.

The step's `Shared` is kept off the renderer on purpose (the renderer's `Decided` holds only
decisions, and its identity never moves). Three things key on renderer IDENTITY —
`stepFor` re-arms on a renderer emission, every session's step compares the
generation that painted its page with `eq` and repaints on a mismatch (`Server.swapAnswer`),
and `RenderCache` compares renderer generations with `eq` and empties on a swap — so a membership
change that produced a new renderer
would repaint every browser and flush the cache on exactly the case the graph exists to make
cheap. It lives in the step's `evalMapAccumulate` for one renderer arm instead, so a swap starts
it empty, and nothing needs invalidating.

What a reader pays for deriving: a member lookup evaluates that one candidate's clauses (the whole
set only under a `limit`, where presence depends on neighbours), and a set evaluates its
candidates once per snapshot, however many readers and viewers ask, and not at all at a snapshot
that carried it (`Decided`). Every `Member` a candidate can be — one per clause — is built with the graph, so a
lookup allocates nothing and picks an instance; without that, `resumeMembers` cost 15% more
allocation than reading a shared index did. The renderer's node plans lean on the same fact: an id
keeps one plan per node it shows, matched by identity, so a clause switch picks a plan rather than
building one (`RenderBench.memberClauseFlip`), and the plans an id holds are bounded by its clauses.

---

## 5. What each scope renders

| | Per slug (the step) | Per session (the pull) |
|---|---|---|
| Runs on | one step fiber per slug | that session's own SSE fiber |
| Sees | the frame's changed keys and the source index; the values sessions hold, for the cache only | one session's values and its own screen |
| Renders | **nothing** | everything: opening paint, live pulls, resume |
| Writes | the decision cache, and a ring | that session's `position` and `sent` |
| Cost of N viewers | ×1 | ×1 per node, via the per-slug render cache |

The last row is about the PULL path, and only the pull path. **A document render and a body repaint
go through no cache at all** — `Patches.cached` is the `RenderCache`'s only entry point, and the page
walk renders directly, into the response for a page and into its frame's bytes for a repaint
(`Datastar.patchWritten`) — so two viewers loading the same dashboard simultaneously each render the
whole page. That is
[issue #130](https://github.com/perok/functional-home-assistant/issues/130): measured, deferred, and
worth ~5.7 ms on a 200-card page. Nothing here relies on it.

Each session renders for itself; what makes the pull ×1 is that every pull goes through one
`RenderCache` keyed by the byte-slot values the render is made from (`Renderer.byteSlotValues`, ADR
0012), so the first session to miss renders and installs and the rest hit. A miss paints from
those same values (`Renderer.renderPatch`) rather than resolving the node again. It is a memo, not single-flight (ADR 0012): sessions that miss
at the same moment each render. `RenderCacheContentionSuite` holds the number as a cost contract: a 2
there means a key is varying per viewer where it should not, a pull is rendering outside the cache,
or sessions have started missing together.

**A viewer's SELECTION is not in the key, and does not need to be.** A node whose bytes could depend
on which tab is showing would be a node holding regions — and structure is never a patch target, so
it is never rendered per frame and never cached. What renders on a tick is the LEAF beside it, whose
bytes mention no selection at all. So viewers on different tabs are owed the same bytes for every
node either of them is sent, and share one render. `RenderCacheContentionSuite` holds that at 1.0
renders a frame at any mix of viewers and tabs; a 2.0 would mean cost had started following the
selection again.

**A node variable a slot reads is in the key through that slot's value** (ADR 0033): viewers on one
value share one render and a viewer on another replaces the entry in place. The cache still keeps one
entry per node, however many values are posted, and two values over one node alternate, each
rendering. The suite holds both: 1.0 a frame for viewers on one value, and one entry after fifty.

**Sessions at different store versions need no rule.** Sessions pull on their own fibers and read
the store when they get there, so they do not all render from one snapshot. Bytes are a function of
their key, so a straggler's install costs the next session on newer values a render, never wrong
bytes.

---

## 6. The pull path

The same call serves a live tick, a variable's change and a reconnect.

```mermaid
flowchart LR
  RC["a pull: the doorbell rang,<br/>a variable changed,<br/>or a client reconnected echoing a number"] --> Q{"a session painted under this renderer,<br/>same reload hash, the echoed number<br/>since its painting?"}
  Q -->|no| REPAINT["full body repaint, and the open popup,<br/>from the current snapshot<br/>— and it CLAIMS what it painted"]
  Q -->|yes, or a live pull| SINCE["both logs' keys after position<br/>(after the echo, if a send was lost),<br/>through the source index,<br/>to what is on THIS screen (Renderer.owedBy)"]
  SINCE --> N["nodes reading a key:<br/>RENDERED NOW from the current<br/>snapshot, never from the log —<br/>their fetches answered first (§6, a fetch)"]
  SINCE --> M["hosts a key names:<br/>a pick's or a set's own key, a fill;<br/>a member's, a leave then a place"]
  N --> BYTES{"does a key name a read<br/>of its byte slots?"}
  BYTES -->|"no: only its signals moved"| SIG
  BYTES -->|yes| SEND["Morph, compared with nothing"]
  SEND --> SIG{"does it have signal slots?"}
  SIG -->|no| DROP["send nothing"]
  SIG -->|yes| FRAME["one datastar-patch-signals frame<br/>for the whole batch: the candidates' signals a pull key<br/>names, as computed now (not diffed) — no element patch"]

  classDef ok fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef bad fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  class N,M,SEND,DROP,FRAME ok
  class REPAINT bad
```

The log stores **source keys and versions, never HTML or values** — a pull renders from the
current snapshot, which is by construction at least as fresh as anything the log could have
held.

**It is also what makes the doorbell's coalescing free.** Versions landing while a session renders
collapse into one pull (`SignallingRef.discrete`), and nothing has to choose "the latest" of the
skipped ones: the pull reads the keys after its `position` rather than the ring it woke for, so
no candidate is dropped, and it renders them from the current snapshot, so no intermediate
value exists to be served by mistake. A slow client gets one frame with the newest value, not a
backlog — and that falls out of the two rules above rather than being a rule of its own.
The send gap (`SessionWindows.gap`, 0 until a value is measured) widens the same fold on
purpose: after a pull that sent something the session waits the gap before its next doorbell
pull. A variable change runs outside that loop, unpaced, and takes what was waiting with it.

"Rendered now" goes through the slug's `RenderCache` (`Patches.cached`), which is what keeps N
sessions woken by one ring of the doorbell from rendering the same node N times. It changes no
answer — a hit yields the bytes the render would have — only who pays for it. The key is the
node's byte-slot values; a signal slot is left out, because its value is not in the patch form and
so cannot move these bytes (ADR 0012).

Compile builds one program per distinct CEL source, typed names and type of `value`, the first
time the walk asks for it (`Evaluator.Scope`). The build compiles each slot into one closure
(`Ready.Slot.run`, through `Evaluator.compile`, the one evaluator every reading runs on, ADR
0035), with each CEL program looked up and each literal
operand read up front, so a paint walks no step list and looks nothing up. The renderer plans each
slot once per node (`Planned`): a value that never moves is `Planned.Constant`, folded with its JS
spelling (a literal, a literal through the theme's swap, or a `once` read through the identity
cache, which is every click transform), and anything else `Planned.Live`, which runs that closure.

A slot may also read the NODE's inputs — a literal, or a tally of candidates counted
live. `LayoutNode.Component.bound` binds each slot, once per node, to exactly the inputs its CELs
read (`BoundSlot`), each CEL keeping its own beside them, so no box downstream knows they exist: a tally's candidates and the
entities their residuals read join the node's live entities, so a counted light wakes a page node
through the ordinary reverse index, they join the watched set the upstream subscription asks for, and the count is
the same compiled reading a state condition's `Count` is (`Evaluator`). Only what fires differs: a flipped condition swaps a case,
a moved count patches a slot. The slot's `valueKey` carries the inputs, so the whole evaluated
expression goes out as one display signal per distinct (subject, expression, inputs), and a
tick that leaves the count alone sends nothing.

### The second kind of input: a fetch

A node may also read a **fetch** — a named PROVIDER answering with DATA, parameterised
(`docs/terminology.md`, "History"). `history` is the one provider that exists: one entity's recorded
past over a window. It reaches a render the same way state does, as a snapshot resolved BEFORE the
walk (`fh.view.fetch.FetchSnapshot`), because a render is a synchronous string build and answering a
fetch is `IO` over a socket and a JavaScript engine.

**A provider fetches; what its answer BECOMES is the slot's step.** That split is the whole of the
second kind of input. A provider answers `Answer(version, json)` and has no opinion about
presentation; a fetch slot's one step, a `Step.Chart` stage, turns that into what the card puts in
its hole, SVG. With no step it is the provider's JSON (an ask whose `stage` is `None`),
which is the contract a third party reads against.
It is BYTES, never a signal, like every fetch slot: a component that wants the data client-side
lifts it into a `_` signal itself, `data-signals:_hist_{{id}}="{{readings}}"`, and Datastar
re-applies that attribute when a re-fetch morphs it — `c.examples.historyReadings` is the worked example,
and `WindowChooserSmokeSuite` holds the re-run.

**A fetch can also be a CEL input** of a state slot, as an input (ADR 0034), at any
depth: an input's own input, a list item, a guard or an order term inside the slot. The slot
keeps its entity, its wake and its signal, and its CEL reads the answer by name. That costs the
pipeline one argument, not a box. A decision outside a render (a set's clause and order, a choice
over state, a `valueWhile`, a press on a set) reads one too, and is made in rounds (§1a,
`Renderer.decide`): each decision's reads come off its compiled expression (`SlotAsk.decision`,
at no variable's window, which the build refuses there; a decision reading a variable otherwise
is made at the viewer's values), only a decision the walk reaches asks,
and its answers live in the run. The server then puts them in the store (`StateStore.asked`), logged
under their keys, so the step makes the decision from there on. As for a
slot's, a moved answer is its fetch's key (below), which the decision cache's table holds beside
the entities: the decision is made again when the key ticks, its entities change, or one a fetch
names with `updateOnEntityChange()` (`dependsOn`) does. A value's fetch
is a `SlotAsk` with the `json` stage among the node's `fetches`, so the page's pre-read and
the render key carry it already; the patch step's
`readsForPull(touchedIds, …)` already pre-reads the fetches of the nodes whose signals it updates,
and `signalFrame` now hands that snapshot to `signalsFor`. So a countdown tick re-reads its bar's
whole from the cache, and resends it unmoved, since the peak reads the countdown as well.

**A moved answer is a change to the fetch's key** (ADR 0031), and goes the way every source's
change goes: a number, the shared log, the index, each session's pull for its own screen. The key
(`SourceKey.Fetch(FetchKey)`) is the fetch as the dashboard declares it, worked out at compile
(`Ready.Dashboard.fetchKey`): a window written down is closed, its key its one request; a chosen
one is open, the declaration's content with each variable its `by` reads resolved to its
dashboard, declarer and name. A reader's values close it into a `SlotRead`, which carries the key;
`FetchSnapshot` holds answers by request and stage alone. A slot is indexed under the keys of the
fetches it reads, a set's and a pick's host under those of the fetches deciding them, and the
decision cache's table takes them too. **A request starts the ticks**: `FetchSnapshot.resolve`
hands each request's keys to `FetchResolver.answer`, history keeps each key's first roll, and one
fiber for the server's life (`FetchResolver.ticks`, started in `Server.withSite`) sleeps to the
earliest, hands every key due then to `Server.rolled` and forgets their requests. A key no decision
reads is logged at once (a frame with no entity moved, at a number of its own) and the readers it
dirtied ask again; a window nobody asks for stops after at most one more tick. A key a decision
reads is fetched first, if an open page shows a reader of it (`Renderer.showsReader`: the key's
readers and those of what it decides, through `owedBy`, for each session's last state), and logged
with its answer in one frame; shown by none, or failed, its answer is dropped in that frame. So the
step logs only what the answer changed, and nothing shown goes stale for want of a pull to ask. The
provider is told nothing about dashboards.

**The pre-read follows what will render.** `fetchesForPage` and `readsForPull` walk the index,
not the tree: the body and the cases shown, and for each set
only its present members, in the clause each is in, and the sets inside that clause the same way
(`Renderer.setAsks`). A pull target asks its own; a member target asks its whole subtree, since a
member is placed whole.

**A slot's `valueWhile` comes first, once per snapshot** (ADR 0034). A slot's evaluation is:
decide `valueWhile` over live state; if it does not hold, the value is `""` and nothing else
runs; otherwise read the fetches and run the transform. The order reaches back into the
pre-read: each fetching slot carries its `valueWhile` (`Fetching.Gate`), and the pre-read asks
its fetches only where the version's `Shared` says it holds. So a slot whose `valueWhile` does
not hold asks for no history, and the pre-read, the render key (`Renderer.asked`) and the paint
(`Renderer.withheld`) all go through one `gateHolds`, over the gate `Ready.Slot.gate` builds. A gate reading a variable is decided at the viewer's values at the slot's node (`Shared.gate` in the session's scope, kept in its decisions like a viewer pick's case), so the pre-read, whose `Shared` views for the session, asks a viewer's fetches only where the gate holds for it. `readsAt`, which bounds a viewer's variable value, keeps every
ask of every clause: what a node may read does not depend on what it reads now.

**An aggregate is held by content** (`Evaluator.Aggregate`, numbered as the build compiles it, each
after those its guards read): the ids present under one candidate list and its guards, and, for a
`first()`, their leader. The step folds into the ids only the candidates a frame touched
(`AggregateGraph`); one reading a variable is a session's, at each node reading it, folded the same
way from the keys since it held, where its page shows it (`Shared.aggregate`). Every run reads the one held through its
`Evaluator.Lookup`, and scans the candidates where none is in hand (a press, a fetch's). A pick, a set
or a `valueWhile` over one is still dirtied by the entities under it, reads the held answer, and
logs nothing when it comes out equal.

**A slot reads its `valueWhile`, not the keys only that reads** (`SlotReads`): it is indexed under
the gate's key (`SourceKey.Gate`), which its owner logs only when the gate changes, so a gate that
came out the same reaches nothing. The keys only the gate reads dirty it (the decision index); a
variable it reads still counts the card as its reader for a write's check (`SlotReads.viaGate`,
`VarGraph.readersOf`). One reading a fetch is the step's, dirtied by the fetch's key and worked out
from the held answer. A slot whose `valueWhile` alone reads a fetch is pre-read for it all the same
(`Component.fetching`).

Both halves are closed sums matched, not registries — there is no plugin story here, and a
name→instance map would say only what somebody remembered to wire up. Both decode PURE, so
a bad fetch or stage fails the build with nothing wired: each is typed as the wire is decoded
(`Step.Chart` carries a `ChartStyle`, `FetchTemplate` its window), and `Dashboard.validate`
checks what spans fields (a window's period against its span, a chosen window's declared key). Only `FetchResolver` holds the
running machinery.

**The hole follows the slot's type, not the shape.** A chart makes raw text, which only a
`textRaw` slot takes, placed `{{{chart}}}` — written `{{chart}}` the page would show `&lt;svg …` as
text — and `json` reaches a text slot only through `jsonText`, escaped, because its value is an
attribute payload. One rule over every slot (ADR 0034) rather than a property of fetch slots.

**The version is also the caching policy**, which is what keeps the pipeline out of it. It means
something only per question — the same version is the same data, and it never goes back — and
WHEN it moves is the provider's call:

- a stable number — history returns its bucket, and a bucket works as a version because the past is
  immutable — means every viewer inside it shares one answer;
- a number that moves every call (a timestamp) never matches, so that provider's node never
  serves from cache and is asked every render. Uncached by construction, with no opt-out flag; the
  failure mode is cost, and it is visible.

Bucket expiry is a property of append-only-past data, not of fetches — a forecast changes in the
future, a camera still changes continuously — so an ANSWER is cached inside its provider, never
here, and so is the clock: history reads its own, since a pushed provider would have no use for one.

**Two caches, at two levels, with two owners.** `FetchSnapshot.resolve` deduplicates a CALL per
fetch and a STAGED value per `(fetch, stage)`, so two cards charting one sensor over one window at
different sizes cost one fetch and two drawings — which the keys say rather than a provider
arranging it privately. The answer cache is the provider's, and history's expires by the bucket
rolling, because a series has a shelf life. A staged value has none: it is a function of an
answer, and a version names one, so `FetchResolver` keys every stage's output — a drawing and a
`json` answer alike, for any provider — by `(question, stage, version)` and replaces in place, and
eviction is that replacement.

**The render cache still keys a chart node, and earns it.** A chart node's bytes splice its SVG,
so without the node cache every session whose values moved renders it again: ~2 µs per kB of SVG
as measured when each render also hashed its bytes (`FetchBench.pullChart`: 26 against 13 µs at
5 kB, 48 against 19 at 15 kB), a hash the values key has since removed. A session that already
holds the values renders nothing (ADR 0012), and a warm hit costs the answer lookups and nothing
more, since an answer is cached encoded.

Three boxes move, and no others:

- **The chart slot's value is the answer**, so the render key (its byte-slot values, §5) carries
  it: two viewers on different windows hold different values, and neither is ever served the
  other's span. A `SlotRead` is a fetch paired with the stage applied to it, because the two
  deduplicate at different levels.
- **`SlotShape`**, which is what a slot IS: `State` or `Fetch`, told apart by its source
  (`Value.Fetch` or another). Every site that CLASSIFIES slots matches on
  it, so the combinations that would be wrong — a fetch that is `live`, `once`, or a signal — are
  not rejected by rules, they are unreachable.
- **`Ready.Component.fetches`**, derived from the slots beside `liveEntities` and `liveEntitiesAsBytes`,
  and separate for the same reason those two are: what makes a node a candidate and what makes its
  bytes stale are different questions.

What does NOT move is candidate selection, and that falls out rather than being arranged: both
entity lists are built from STATE slots, so a fetch slot has no entity to contribute and **a chart is
not a candidate on a state tick**. Without that, a sensor moving every second would re-fetch its own
history every second.

**The slot's type decides the hole**, not the shape: a chart's slot is `textRaw`, a `json`
one is text through `jsonText`, and `Dashboard.validate` refuses a value that does not fit its
slot's type and a slot placed in a hole its type does not name.

**WHY resolving first is legal, which nothing else states.** A pre-walk barrier — gather what the
render implies, fire it, await, then walk — is the wrong shape when dependencies are DYNAMIC: a
request knowable only after an earlier node resolves means the barrier stalls what could have
proceeded, and then has to gather again. It works here because that case does not arise, and it
does not arise for three reasons that have to stay true:

- the tree is walked for its fetches before the render (`fetchesForPage`, `readsForPull`);
- a candidate set carries a STATIC candidate list, and its conditions evaluate against the state
  snapshot already in hand, so which members render is computable before the walk;
- nothing lets a node's input depend on a value produced DURING the walk.

**A fetch's window may be CHOSEN, and it resolves PER VIEWER.** A node declares node variables
(`Component.vars`); a fetch's window is written down or chosen from its cases by what `by`
reads (`Choice.Fixed`/`Choice.Chosen`, ADR 0033); a node holds a static `SlotAsk`, and
`fetchesForPage` resolves each one, `by` run over the state and the values in scope at that node
(`Renderer.readOf`), into the `SlotRead` everything keys on, or into nothing where no case takes
it, and then the slot reads null. Because `by` may read state, the renderer resolves an ask and
`FetchSnapshot` only answers the reads it resolved.

**The values ride inside `FetchSnapshot`**, beside the answers they were fetched for, and that pairing
is load-bearing: a read resolved against one viewer's values cannot be looked up in a snapshot
fetched for another's, because the resolution happens from the snapshot's own values. They are
NOT on a `NodePlan` — a plan is memoised per node and reused across sessions, so a
chosen window held there would be served to the next viewer; the plan carries the node's id and
the values come from the render.

**A leaf's value slot may read a variable too** (`Value.Var`, ADR 0033), from the same values: a
run reads them through its `Evaluator.Lookup`, which for a slot is the node's
`FetchSnapshot.varsAt` and for a decision none at all, so a decision that reached one would throw
rather than pick a viewer. Such a node's bytes are that viewer's value's, which its render key
carries through the slot's value (§5), and `VarGraph.readersOf` counts it among the readers a write
re-renders.

A choice is addressed to the node that DECLARED the variable, which is what keeps a shadow
independent from the write side. It arrives two ways, both narrowed to real declarations before
they are recorded on the session (a pull has no request to read either off again): as a
`v.<declarer>.<name>` query param on the document (`Server.varChoicesOf` — the carrier that
survives a refresh), and as a press of a declared `SetVar` call while the page is live
(`POST /sse/call/:slug/:callId?node=`, `Server.choose`), whose declarer the server resolves at the
pressed node (`VarGraph.keyAt`), as a read is resolved. Its value is the declaration's, or none:
a clear drops the viewer's choice, so the variable holds what it opened at again. Back and Forward
are the third (`POST /sse/history` with the page's query string, gated on its session's dashboard, `Server.fromHistory`): every
variable in the URL is read again as the document's params are, one kept out of it left alone,
and what moved goes through the press's own commit (`Server.commitVars`). Where the browser can
hold a traversal, the post goes before the URL moves, with a token the commit echoes as `_back`
beside every URL value, and a reconnect's opening echoes the token the stream carried; the page
lets the Back land only if it then shows the entry (a held Back, `datastar.ts`, ADR 0005).
A choice matching no declaration is inert rather than an error. A choice that does match
one passes the same check either way (`Renderer.refusals`): every declared reader must still parse
what it would then ask, and read only an entity the dashboard names or a fetch of it names at its
declared values — ADR 0023's read bound, so a variable fed to `entity` cannot
chart a lock the dashboard never showed. A refused write is ADR 0024's 200 of signals; a refused
URL value is dropped with a warning (`Renderer.adopt`, as a reconnect's carry is), so the page
opens on the declared value rather than dying mid-walk or refusing a link that outlived its layout.

**A declaration may OPEN elsewhere, once.** `Declaration.initialTransform` gives a variable a CEL
expression over one entity's state, compiled with the slots' transforms. The page route runs it
from the store as it mints the session (`Renderer.initialValuesFor`), keeps a result only where `Renderer.adopt` takes it, and records it as
`SessionState.initialValues`, a layer under the viewer's choices: everything that resolves the
viewer's values reads `SessionState.values`, a choice over an initial value over the default. Nothing
re-evaluates it afterwards, so an entity changing does not move an open page (it is not a flip,
ADR 0007), and a write's own re-render keeps it under the new choice. Every check of a choice —
a press, a link, Back, a carry, a renderer swap — runs over the initial values (`Renderer.adopt`'s
`starts`), since whether one is taken can lean on where another variable opened. An initial value is not a
choice: it puts no `v.` param on the URL, because such a variable's mirror compares the committed
value to `_var_<declarer>__<name>__initialValue`, which the shell seeds per document
(`VarGraph.mirroredInitials`, so only where a mirror reads it), not to the
default spelled into the shared node bytes. A declaration with `inUrl = false` has no mirror at
all. Its entity counts among `Dashboard.watchedEntities`, so
the store holds it.

**The write re-renders the readers this viewer is shown, and commits last.** `VarGraph.readersOf`
inverts the declared edge, which the write needs twice over: to check the value against every
reader, and to decide what to repaint — narrowed there to what `PickGraph.visibleNode` says
this session shows, the filter a pull uses, since a hidden case renders the value when it is shown.
Each reader is re-rendered against a snapshot resolved with the new values,
and then the value is COMMITTED as `_var_<declarer>__<name>` — ADR 0025's pair, so a control
shows the press immediately from its own pending signal and the ask ends only when the server
agrees. A refused value ends the ask instead (ADR 0024's 200 of signals, naming the ask of the
declaration it resolved), leaving
the display on a value that never moved. The committed signals are seeded by the document's shell,
ahead of the body, and ride the opening frame again — both TOTAL over the build's declarations at
this viewer's values (`VarGraph.committed`), so a stale control is corrected and a control never
seeds the declared value over a linked choice. The committed values also ride the SSE GET
(`Server.SseInclude`), so a session this process forgot (a restart, a reap) adopts them through
`Renderer.refusals` instead of resetting the bar (`Server.carriedVars`); a variable the URL names
it takes from the page's query, which rides beside them as `_query`, since after a Back a browser
cannot hold, the URL leads the committed value. The control
mirrors the committed value into the `v.` param with `data-fh-url`, so
the URL follows what the server did rather than what was pressed.

**A tab bar's panel is a reader too, and so is the open popup.** `c.tabs` declares `tab`, and its
panel is a choice picked by it; the page declares `popups`, and its `popups` group is a choice
picked by that (ADR 0002). `VarGraph.panelsSelectedBy` is that edge, so a tab press or a popup's
open is a
variable write that fills the panel's host, as a pull fills any pick's: the variable is a key in the session's own log, and the write is a pull over both logs
(`Server.changed`; `Renderer.owedBy`: its readers and the hosts it decides), unpaced, before it
commits. Every path that renders a panel takes the bar's case from the viewer's
values: the render's `Shared` views for the session (`Renderer.viewer`, `Shared.viewing`) at each
entry (the page, an action, a minted session, a connect after adopting the carried values, a
renderer swap, a pull), and `PickGraph.decide` looks the case up with
`PickGraph.memberAt` (`Ready.Pick.decide`: the case keyed by the value, else the otherwise, an
If over a variable's `else`); a value no case takes shows nothing. A session's values are checked against each renderer
they meet once (`Renderer.recheck`), so a value an edit refuses (a removed tab) falls back to its
declaration rather than showing nothing.

The authoring side is one component (`c.chooser(c.select(v))`, `c.history.chooser` for the window): it
declares the variable, and its bar is a `tab` node per option. A button's press names only the
variable; the renderer fills its pending ask (`{{{tap.pending}}}`) from the declaration at that node,
and binds its highlight, `cellClassWhen("fh-chosen", v.valueIs(x))`, to the same declarer's
pending and committed signals (ADR 0033). Each button is a node with its own busy guard.

Two consequences worth stating, because neither is obvious:

- **The build checks what the DASHBOARD declares — the declared values and every window in a
  reader's table — and nothing else.** A viewer's value is untrusted input arriving per session,
  so what keeps every read resolvable is the WRITE, not the build: the boundary that accepts a
  value resolves each declared reader's ask with it (`Renderer.refusals`) and refuses a key the
  table lacks, so no session ever holds a value that cannot render. That is a pick's discipline for an untrusted tab value, one input
  over. A declaration carries no list of allowed values for this reason — the reader already
  decides, and a second copy could only disagree with it.
- **No topological ordering is needed, and none is built.** A variable's value never comes from
  the walk — it is ambient, declared above and resolved before. The barrier holds because the
  value is already in hand, not because anything was sequenced.

That third one is the fragile one, and it is what issue #209 (node variables) protects: a declared
reference can be topologically ordered before the walk, where a reference matched by string
convention at evaluation time in the browser cannot. **Anything that lets one node read another's
computed value must declare the edge**, or this barrier stops being correct — and it would stop
silently, since the render would simply be missing an input nobody knew to resolve. It is also what
lets `FetchSnapshot` be total at all: with the set unknown up front, no value could carry the proof
that every input this render reads has an answer.

**EVERY render path resolves what it reads**, and `FetchSnapshot` is total over it: a path that reads a
fetch cannot be handed nothing, because there is no default argument left to hand it. What a render
owes is read off the STATIC tree — `Renderer.fetchesForPage` for a page, `readsForPull` for a pull
or a fill (the cases shown inside it included) — because a render is
a synchronous string build and the set has to be known before it starts. Deciding the set is code
that is not the walk, so the two can drift; `FetchDriftSuite` renders the fixtures and a dashboard
with a chart in every position against exactly the decided set, and fails on any miss.

A page's set is what it shows: the body, the cases its values pick (the popup, the tab panels),
and the branch each state group picks at the snapshot's states — so a flip in this render is
answered. An unselected tab is not; switching to it fetches its own (`setVar`, through the fill it plans). A pull asks for
exactly what it renders: each target's own reads (a placed member's include its whole subtree's,
at this viewer's values, and the sets above it) and what each host
it fills shows. A target is a leaf, never structure, a set member's nodes included, so a pull that moves only plain
cards asks nothing. A chart in a shown case is asked on EVERY pull its node is a target of, and a
chart's key holds its read's version; warm, that is a map lookup.

**A failed read is its chart's, not the render's.** `Staged.failed` holds the error text, and the
render fills the dashboard's `failedLabel` with it — an `error`-toned label `entry.pkl` emits from
`core/text.pkl`'s `label` beside the base CSS, compiled with the cards — in a chart's hole, and
leaves a data hole empty; the version is below any real one. The page and the live stream carry on.

**A fetch and a drawing are each computed once, on a fiber of their own** (`fetch/SharedCache`),
never on the fiber of whichever render asked first — a page abandoned mid-fetch cancels its asker,
and a computation that died with it would leave every later asker waiting. Each is bounded by
`SharedCache.Timeout`; a drawing is stopped by interrupting the JS context, since `IO.blocking`
alone ignores cancellation. A failure is logged once and REMEMBERED for `SharedCache.FailureTtl`,
so an HA recorder that is down costs a render its error label rather than a fresh wait; the first
render after that window waits on the retry.

One thing is still missing, and it is deliberate. **Nothing wakes a node because a fetch's
version moved**: the source log holds entity and field keys, and a bucket rolling is not a state change, so
a chart on an open page goes stale until something else that node reads happens to move. The key
is correct — a render at the new bucket gets new bytes — but nothing asks for that render. The
direction is decided and unbuilt (ADR 0031, open questions): each distinct fetch in the build graph
is one key, and a tick logs it when its window's bucket rolls, so it takes the path every source
takes, log and number included.

**All of this section is the PATCH path.** The document path is a different shape and is described
in §6a: it consults no cache, shares nothing, and streams straight to the client.

**The render is shared per slug; the WIRE is not.** A batch's events are `SseFrame`s — the SSE text
written into the frame's chunk by `Datastar`'s one frame writer, a fragment in hand collapsed and
encoded whole as a piece of it, a repaint's folded as the walk writes it (`Sink.Folding`), and a
signals frame's JSON printed from its sorted paths with no `Json` built — served by `SseFrame.frameStreamEncoder` instead of http4s's
`ServerSentEvent.encoder`. That moves the encode from the socket to where the event is built, which
makes the process-wide constants (keepalive, recover marker, reload patch) encode once instead of
once per emission per session — but it shares nothing on the live path, because `Patches.resume`
runs per session: what a client is owed depends on its own position, permissions and selections, so a
value tick still costs one encode per session, exactly as the http4s encoder did — and the frames
are byte-identical, so that is duplicated work: measured at 10x in both time and allocation for ten
clients. It is NOT the `RenderCache` that would fix it, though that is the obvious guess: the cache
is keyed per node, and the common tick is signals-only and has no node. See "Known open questions".

**A moving value stays off the HTML's side.** A signal slot's value is not in the patch form's bytes
at all (ADR 0017) — the element carries only its binding, or for a `handler` slot not even that — so
a key only signal slots read works out no HTML (it reaches no `Html` slot), and one
`datastar-patch-signals` frame carries the values for the whole batch. The
wholesale renders (page, repaint, fill, the document a JS-less browser gets) use the DOCUMENT form
instead: value inline, plus a `data-signals` seed on the node's root (its `.fh-cell`), so an element
arriving that way is correct before any frame reaches it. That seed is why a fill can introduce an
entity nothing on the page was reading and still be right — there is no frame coming for it. The
root also carries the node's cell slots (`Cell`, ADR 0008): its classes, static or live
(`LayoutNode.cellClassWhen`), and custom properties, fixed or live (`LayoutNode.cellStyle`). The live
ones are ordinary slots keyed by a `CellKey` instead of a name, so no template sees them, and their
binding is their key's (`class:<name>`, `style:--…`): the renderer places the bindings on the root in
both forms, and a live class or `style="--x:…"` itself only in the document form, like any signal
value. A fixed one is no slot and is written in both forms, since no binding would repaint it. A
class lit by a node variable (`v.valueIs(x)`, ADR 0033) is written there for the viewer, and its
binding reads the variable's own signals, so it has no signal, seed or frame of its own, and what
a session holds for the node is the patch form's values, the same for every viewer. Every class the renderer emits there, and every `class:`
binding, goes through the theme's class rules (`ThemeClasses`, ADR 0020); card templates went
through them once, when `Templates` compiled them. A themed value (its last step `ThemeClasses`)
goes through them where it resolves (`Renderer.classed`): a literal once, into a
`Planned.Constant`, a reading on each
resolve, so a signal frame carries the swapped value too. The page's connection banners
(`Theme.offlineBanners`, placed by `Server.pageInto`) and a failed fetch's label (`failedLabel`,
filled in `resolveSlotValue`) are Pkl templates, and take the same rewrite; Scala writes no markup
of its own for either.

**A display signal is named by what it READS**, `_e.<domain>.<object_id>.<transform>`, so one entity
on three cards is one signal and one frame entry rather than three copies equal by construction
(ADR 0017). The `<transform>` segment is the bare word `state` when the slot reads the state plain —
the shape that covers most slots — and a short hash of the value's key otherwise
(`Renderer.transformSegment` over `BoundSlot.valueKey`: the source's key, each step's, and the
named inputs'); the slot NAME is deliberately not used, so cards sharing a reading share a signal
whatever they call the hole. A themed value's key carries its `ThemeClasses` step, so it never
shares with text. Dots are PATH separators — the bundle rewrites
`$_e.light.a.state` into bracket
indexing, and `datastar-patch-signals` deep-merges — so a frame carries a nested structure and never
a flat dotted key. A two-way `SignalBind.Bind` is the exception and stays node-scoped: an input
writes it back, so sharing it would let one card's drag drive another card's readout (ADR 0025).

The frame goes FIRST in a batch, which is what makes a member insert correct: its bytes are
patch-form and carry no seed, so the frame is the only thing that gives it a value. Measured at
paint level in `DatastarMorphContractSuite` — the other order paints a blank, and since Datastar
v1.0.5 the blank is permanent: a binding whose first read throws is dropped (`KNOWN-ISSUES.md`).

Nothing is compared with what this client was sent (ADR 0012): a card whose HTML a key reached is
morphed, and where the changed input renders the same, the morph changes nothing in the DOM.

**What was sent is trusted only as far as the client has ACKNOWLEDGED.** A stream that broke
mid-batch — or a tab frozen while its socket kept filling — leaves `sent` past bytes that DOM never
got, after which every resume computes "nothing owed" and the tab is stale
until its user reloads. So every send ends with the number of the snapshot it was rendered from,
LAST, in its own trailing signal frame, and a send counts as one update: a page echoing `n` has every
send up to `n` whole. A reconnect echoing an older number than `sent` is sent
what both logs name after it again. That is safe because
every part of a send ends the same however often it is applied, except placing a member, and after a
lost send no member is placed: its host is filled. One
before its painting or past `sent` repaints. An ordinary tab switch loses nothing (a closed stream
sends nothing, so no number moves), and a pull owing this client nothing sends no number while it
advances the position — see ADR 0011.

**Hosts are filtered by visibility too.** A plan for a host inside a case this client is not
shown would patch ids its DOM lacks — a silent no-op, so it only ever cost bytes, but it is one
client's worth of another client's tab on every frame. `PickGraph.visibleNode` on the host is
the test, and a pick in a member's clause counts only while the member is in that clause.

How long a returning tab still gets the cheap answer is `LingerWindow` (2 min, its own session
survives); past it the session is reaped and the page repaints. ADR 0011 has why the window is not
longer. **Nothing in the log reads a clock** — a version orders everything, and the only
thing wall time still decides is how long a session lingers.

---

## 6a. The document path — streamed to the client as it is walked

A page open is the other half of the system and it shares nothing with §6. It consults no
`RenderCache` (by construction — see the open question on issue #130). What it does do is **write the document at the client**: the walk runs on a
blocking thread whose writes are the response body, so the browser has the `<head>` before the body
has finished rendering, and no copy of the page exists on this machine.

```
Server.renderPage    fs2.io.readOutputStream(8 kB) -> the response body
  IO.blocking          BufferedWriter(8 kB)          -> collapses the CALLS
                         OutputStreamWriter(os, UTF-8) -> Sink.Streaming
    Server.pageInto      head + banners        -> the wire
      Renderer.renderPageInto  the page card (its body the frame card) -> the wire,
                               a restored popup walked into `popups` as its case
                               answers how many nodes it painted (`fh.nodes`)
    Server.pageInto      scripts + closing tags -> the wire
```

The page's fetch answers are started before the response and awaited inside `bodyInto`, after the
head has been flushed, so a cold chart's fetch overlaps the browser fetching stylesheets.

The walk is push-based — `Renderer.renderPageInto` writes into a `Sink`, a region is a `Writer => Unit` in
`writerHoles`, written at its `{{{name}}}`, and `Sink` IS the writer the whole document goes
through, shell included. The card's root is in its template (`core/node.pkl` writes it, ADR 0008),
and its two holes are writer holes too: `{{{cellClasses}}}` inside its `class`, `{{{cell}}}` after
it (style, id, seed, bindings, URL mirror). `NodeContext.writeHole` answers them on every run, so
no map is built for them; the renderer wraps nothing, a set's root included. Three things follow, and all are load-bearing:

- **A page is written and forgotten.** The walk writes straight through and keeps nothing of what it
  wrote. The peak a page render holds is the writer's
  buffer, not the document.

- **The `BufferedWriter` is not decoration.** The walk writes in thousands of small pieces and each
  is a `synchronized` call into `OutputStreamWriter`'s `StreamEncoder`, which buffers the ENCODE at
  8 kB but not the CALL. Collapsing those calls is worth 729 kB of churn per page open, and no
  time (`pageWalkStreamUnbuffered` against `pageWalkStream`).
**`IO.blocking` on this route is deliberate, and it constrains the tests, not the server.**
`readOutputStream` is a pipe with two mutually-blocking sides — this writer, and fs2's reader —
and `TestControl` ticks one fiber on one thread, running `IO.blocking` inline on it. So under
simulated time whichever side is ticked first parks the only thread. So a suite that fetches a
document runs on the real clock, `ServerHarness`'s default; ADR 0009 §7 records what that costs
(little: the windows it exercises are 50 ms).

**Measured** (`RenderBench`, 200 leaves, the shipped card shape, `-f 1 -wi 5 -i 5 -prof gc`, one
run — read the ratios, not the absolutes):

| | us/op | B/op | |
|---|---:|---:|---|
| `pageServe` | 1,167 ±125 | 3,547,273 | buffered walk + encode |
| `pageWalkStream` | 1,305 ± 44 | 2,874,617 | streamed walk — SHIPPED |
| `pageWalkStreamUnbuffered` | 1,327 ±256 | 3,603,954 | …without the writer buffer |
| `pageStreamBuffered` | 2,318 ±904 | 3,232,255 | end to end, through fs2 |

The document is **128 kB**, so serving it costs ~15x its own size in allocation (those rows predate
the signal-seed work below; `pageServe` is 1.94 MB now). Most of what remains is the walk —
transforms, mustache contexts, slot resolution — which no sink can touch.

**The seed was half of it, and only a profiler could say so.** `-prof gc` reports how much a page
allocates, never where, and issue #237's guess — read off the code — named the slot resolution.
async-profiler over `pageSignals` put **49%** of a page open in `Datastar.nestJs` plus
`SignalId.segments`: a `groupBy.toList.sortBy.collect` per LEVEL per NODE, over a single-element
list, for a signal name four segments deep. The rows are now sorted once by path and walked by
index (`Datastar.pathsOf`), which took `pageSignals` from 3,399 kB to 2,044 kB (**−40%**). The names
are then fixed by the node's plan, so the seed itself is precomputed as literal chunks around value
holes (`Datastar.SignalSeed`): a further **−12.6%**, to 1,791 kB, and 1,275 µs to 836 µs end to end.
`page`, which carries no signal slots, stayed put. The live tick barely moved (151 kB → 148 kB): a
signals FRAME carries a few signals, where the SEED is per node.

**The per-node scratch buffer is borrowed, not allocated.** An own-rendering node's PATCH form is
rendered into a throwaway buffer purely to fingerprint it — `char[1024]` plus a `toString` per node,
for bytes nobody keeps, which the profiler put at a quarter of a page open. `Sink.scratched` lends
one buffer per THREAD to the whole walk instead (per thread because sessions render concurrently and
the walk is otherwise pure). `pageWalkStream`
**1,322 kB -> 1,113 kB, −15.8%**; time unchanged. Nested borrows fall back to allocating, which no
current path needs — instrumenting the borrow across the suite counts zero — so the guard exists to
keep "never render into a scratch while holding one" from being an unwritten precondition.

Comparing page rows across runs needs care. `gc.alloc.rate.norm` is deterministic WITHIN a run
(±200 B) but drifts ~**2.6%** between them — `page` came back anywhere from 1,295 kB to 1,329 kB in
one session with nothing on its path changing — so any claim under ~3% has to come from two arms
measured back to back.

**Compare the two WALK rows and nothing else.** `renderPageInto` is pure over a `Writer`, and ember
hands a buffered body out as a `Stream[IO, Byte]` just as it does a streamed one — so pricing the
sinks through `readOutputStream` charges one of them for machinery both pay, and buries the result
under an error wider than the gap (±904 against ±44). `pageStreamBuffered` is kept only because
issue #237's numbers are whole page opens.

So the two memory targets here are **not the same** and a change should say which it is for:

| target | what it is | what moves it |
|---|---|---|
| peak live bytes | was ~500 kB per concurrent page open, multiplying by open tabs | **streaming — done**; the peak is one node, asserted in `SinkStreamingSuite` |
| allocation churn | ~1.9 MB per page open, driving GC on a Pi 4 | the walk — transforms, contexts. Streaming was 672 kB of the old 3.5 MB (19%); the signal-seed work took another 1.6 MB (47%) across two steps |

A third target the stream also serves, and the one it is most visibly for: **time to first byte**.
The browser used to get nothing until the whole document was assembled; it now has the `<head>` —
stylesheets, module scripts, `<base href>` — while the body is still being walked, so subresource
fetches overlap the render instead of queueing behind it.

## 7. Where each box lives

Paths are under `modules/fh-datastar-view/src/main/scala/fh/view/`.

| Box | Code |
|---|---|
| a route's own auth rule | `auth/AuthGate.scala` · `Requirement` (`FromDashboard`/`FromAccess`, with `Requirement.Admin = FromAccess(Access.Admin)` — a public route is simply not wrapped), `accessFor`, `saySo`/`orLogIn`, `handleRequirement`, `loginRedirect`, `safeNext`; declared at each route in `runtime/Server.scala` |
| one rule over a whole surface | `auth/AuthGate.scala` · `require`; used by `runtime/EditorRoutes.scala` (all admin) |
| a stream that stops being allowed | `auth/AuthGate.scala` · `handleStream`; `auth/AuthSessions.scala` · `watch` |
| what an action may touch | `model/Permission.scala` · `callOf` (the calls the dashboard declares, ADR 0023); `runtime/Server.scala` · `tapCall`, `placedAt` (the node places the call now), `actionRefused` |
| the slug inside an action URL | `runtime/Cel.scala` · the `dashboard_slug` binding; `runtime/Renderer.scala` · `structuralVars` (`{{dashboardSlug}}`, the template copy); `build/DashboardBuild.scala` · `decode`'s `slug`, applied before validation |
| who a request is | `auth/AuthGate.scala` · `Identity`, `of` (ingress ▸ cookie ▸ bearer), `bearerUser`; `auth/Ingress.scala` · `userIdOf`, `IngressUsers.cached`; `auth/BearerUsers.scala` · `cached`; `auth/AuthSessions.scala` · `cookieOf` |
| logged-in people, and cutting a live stream | `auth/AuthSessions.scala` · `AuthSessions` (a `SignallingRef`), `watch`, `SessionStore` (`.fh/sessions.json`) |
| the login flow | `auth/HaOAuth.scala` · `authorizeUri`, `exchange`, `refresh`, `revoke`; `auth/AuthRoutes.scala` |
| HA disowning a session | `runtime/ServerApp.scala` · `revalidateOnce` (one sweep) and `revalidateSessions` (immediate, then every 5 min); `auth/AuthSessions.scala` · `stale`, `renew`, `remove` |
| which rule a dashboard carries | `model/Access.scala` · `Access.permits`; `build/Site.scala` · `decode` folds the site default; `model/Dashboard.scala` · `Validated.access`; `runtime/Server.scala` · `LiveSite.permissionFor` |
| feed → store | `runtime/HaFeed.scala` · `pump`, `runConnection` |
| store + frames topic | `runtime/StateStore.scala` · `update`, `frames`, `Frame`, `StateChange` (`Moved`, `Removed`) |
| the source logs, each numbered by its owner | `runtime/SourceLog.scala` · `written`, `since`; the store's in `runtime/StateStore.scala` · `StoreState.log`, a session's in `runtime/Sessions.scala` · `SessionState.log`, `own`, `ownEvent`; the pair a cursor carries, `Reached` |
| the source index | `runtime/SourceIndex.scala` · `SourceKey`, `Field`, `Readers`, `SourceIndex`; built in `runtime/Renderer.scala` · `sourceIndex`; the reads it is built from, `model/ValueExpr.scala` · `fields`, `model/Dashboard.scala` · `BoundSlot.liveFields` |
| what the store logs | `runtime/StateStore.scala` · `StoreState.watched`, `Watched`, `StateStore.moved`, `watch`, `unwatch`; registered by `runtime/Server.scala` · `stepFor` |
| per-slug step | `runtime/Server.scala` · `stepFor`, `dashboardSteps`; `runtime/Renderer.scala` · `step`, `reads`; `runtime/MemberGraph.scala` · `derive` |
| per-slug live state | `runtime/Server.scala` · `RendererState` (`Ready`/`Failed`) in `LiveSlug.renderer`; `runtime/ServerApp.scala` · `reloadSite` sets every slug's state on re-eval |
| which slugs exist, where each came from, and which is `/` | `runtime/Server.scala` · `LiveSite` (`applySite`/`failSite`/`installPushed`/`defaultSlug`), the pure `planSite`, `Origin`, `defaultSlugFor`; `runtime/ServerApp.scala` · `reloadSite` evaluates and reports |
| the doorbell | `runtime/Server.scala` · `LiveSlug.doorbell` |
| a session's pull | `runtime/Server.scala` · `pull`, `owed`, `changed`; `runtime/Renderer.scala` · `owedBy` (keys → what is on this screen); `runtime/Patches.scala` · `resume`, `encode`; `runtime/MemberGraph.scala` · `steps` |
| how far a client has come | `runtime/Sessions.scala` · `SessionState.position` / `sent` |
| what a reconnect lost | `runtime/Opening.scala` · `of`; `runtime/Patches.scala` · `resume`'s `lost` |
| the two render forms | `runtime/Renderer.scala` · `SlotForm`, `Resolved` (`resolvePlanned`, once per paint), `Templates.run` (per form), `patchOf` (a leaf's patch form, written directly from its `ByteValues`, which `renderPatch` goes through; the root's holes, `cellInto`/`cellClassesInto`, are shared with the walk) |
| a signal's name, and a node's inputs | `runtime/Renderer.scala` · `signalName`, `isSignalSlot`, `signalsFor` |
| the signals frame | `runtime/Patches.scala` · `signalFrame`, `Patch.Signals`; `runtime/Datastar.scala` · `signalsJson`, `signalsAttr`, `binding` |
| SSE stream | `runtime/Server.scala` · `sseStream` (the merged per-session `Stream[IO, SseFrame]`), served by `Ok(...)` through `SseFrame.frameStreamEncoder` |
| the wire bytes | `runtime/Datastar.scala` · `SseFrame` (encoded at construction), `SseFrame.frameStreamEncoder` (frames → entity body, `text/event-stream`); `runtime/Patches.scala` · `encode` (merge adjacent, then render) |
| opening paint | `runtime/Server.scala` · `openingPatches` |
| sessions + session actions | `runtime/Sessions.scala`; `runtime/Server.scala` · `withSession`, `inSession`, `fromHistory`; `Server.commitVars` (a variable's change, into the session's own log and then a pull) |
| a document establishes a session | `runtime/Server.scala` · `pageResponse`, `adoptOrMint`; `runtime/Sessions.scala` · `Session.adopt` |
| a session's lifetime | `runtime/Sessions.scala` · `Tenure`, `Session.release`/`relinquish`/`supersede`; `runtime/Server.scala` · `reapAfter`, `retire`, `AdoptionWindow`, `LingerWindow` |
| a tab handing over its session | `src/js/shell.ts` · `fhConn` (`sessionStorage`); `runtime/Server.scala` · `PrevConnParam`, `prevConnOf`, `retire` |
| the theme's links and theme-color, swapped in place | `src/js/shell.ts` · `fhHead` (links marked `data-fh-head` after the `fh-sheets` meta; a new sheet added before the old ones go); `runtime/Server.scala` · `headCall`, in every `patchHash` patch |
| a navigation's head, only what changed | `runtime/Server.scala` · `head` over `Navigated.leaving` (the dashboard the page leaves, when the old session last painted it): each part sent only when it differs, its elements in the landing (`Patches.landing`, `Datastar.landingWritten`); `runtime/Renderer.scala` · `styleTags`, three `<style>`s in cascade order (`fh-tokens`, `fh-css`, `fh-theme`), so two dashboards wearing the site's theme swap only their css |
| a card's or a theme's inline script, run once per page | `src/js/shell.ts` · `fhScripts` (each setup by version, its undo before the next or when it leaves the set; the theme's as `theme:<n>`, after the cards'); `runtime/Renderer.scala` · `scriptSet`, in the head and in every `patchHash` patch (`Server.headPatches`, `Datastar.script`) |
| scroll across a document load | `src/js/shell.ts` · `fhScroll` (`sessionStorage`, keyed by slug), inlined via `runtime/Server.scala` · `ShellScript` |
| the colour a phone paints its own chrome | `runtime/Renderer.scala` · `themeColorTags` (the theme's background token, one `<meta>` per scheme, folded into `reloadFingerprint` because a style patch cannot rewrite a meta); `resources/pwa/manifest.webmanifest` for a cold launch |
| a press vibrating the phone | `src/js/shell.ts` · `haptic`, best effort and in nothing the server sends: on every `datastar-fetch` `started` but the stream's and Back's, and in `fhNavigate`, under a user activation; `fhPressed` for a popup's close, a `history.back()`; `fhDragged` for a slider's drag starting (`base/slider.pkl`'s script), which has none yet (HA's `haptic` event on its frame inside HA, else `navigator.vibrate`) |
| a document on its way out | `src/js/shell.ts` · the `pagehide` listener → `fh-leaving`; `lib/core/css.pkl` hides `.fh-offline` under it, so an aborted stream cannot paint an outage on the page being left |
| a stylesheet the first paint does not need | `model/Dashboard.scala` · `Theme.deferredStylesheets` (the icon font); `runtime/Server.scala` · `page`'s `rel=preload` + `<noscript>` pair. In `reloadFingerprint` like any other `<link>`, and prefetched by `AssetCache` like any other theme URL |
| the actual rendering | `runtime/Renderer.scala` · `renderHost` |
| the document render | `runtime/Renderer.scala` · `renderPageInto`, `renderBodyTraced`, `tracedInto`; `runtime/Sink.scala` · the `Writer` the whole document goes through — `Streaming` for a page, `Buffer` for a patch; `runtime/Server.scala` · `renderPage`, `pageInto` (the shell, around a writer hole). Streamed to the client as it is walked — §6a |
| what a page open COST | `telemetry/Telemetry.scala` · the three providers, no-op together unless an OTLP endpoint is configured; `telemetry/Logging.scala` · the loggers every file takes, each line carrying the span it was written inside; `telemetry/Meters.scala` · the `fh.*` instruments; `runtime/Server.scala` · the `dashboard.page` / `.store` / `.walk` spans. Because the document is walked as the body is pulled, the walk outlives the handler — so its span is started inside the body and re-parented with `childOrContinue`, and a span that merely wrapped `renderPage` would time the setup and miss the render (issue #75) |
| what keys a render | `runtime/Renderer.scala` · `byteSlotValues`, `pickedCase` |
| what a count, a `present()` or a `first()` reads | `runtime/AggregateGraph.scala` · `derive`; `runtime/Evaluator.scala` · `Aggregate`, `Lookup.aggregate`; a session's, `runtime/Shared.scala` · `aggregate` |
| the member graph | `runtime/MemberGraph.scala` · `Member`, `reach`, `readersByKey`, `derive`, `membersOf`, `setsIn`, `setContainer`; what a set logs and what a pull does with it, `runtime/SetChanges.scala` |
| what a snapshot decides, once | `runtime/Shared.scala` · `Shared` (members, state branches, `valueWhile`s; signal values, for its snapshot only), `Shared.viewing` (a session's step: `Viewer`, over its `SessionDecisions`), `Kept` (one kind of a session's, and what it dropped), `Changes` (what an owner logs), `Scope` (whose a decision is), `Shared.Run` (one decide run's answers and needs), `Shared.Numbers` (a frame's dirties, a mask per chunk), `Decided` (the dashboard's: `Dense`, one kind by build-time number and the cycle both owners run; `Version`, one snapshot and its values, carried by `advance` less what a frame dirties; `held`, a session's decisions less what either log names), `Viewing`; `runtime/Renderer.scala` · `decide`, `advance`, `viewer`, `held`, `owns`, `gateHolds`, `withheld`; `runtime/Server.scala` · `snapshot` (the step's newest, `LiveSlug.published`) |
| what a render reads before its walk | `runtime/Renderer.scala` · `fetchesForPage`, `readsForPull`, `presentAt`, `setAsks`; `model/Dashboard.scala` · `Component.fetching`, `Fetching` |
| which branch is showing, and to whom | `runtime/PickGraph.scala` · `cases`, `decide` (in the pick's scope; a plain variable's a lookup), `chosen` (the cases a viewer's values pick; its open set), `visibleNode`, `visibleContainer` (the one test of shown, by `Ix`: a pull, a write and page open), `shownCases`, `pageRoot` |
| node variables: who sees which, and what a write reaches | `runtime/VarGraph.scala` · `VarGraph` (`env`, `readersOf`, `panelsSelectedBy`, `committed`, `initialTransforms`), `VarKey` (every wire spelling); `runtime/Server.scala` · `setVar`, `adoptCarriedVars`; `runtime/Renderer.scala` · `refusals`, `initialValuesFor`; `lib/core/variable.pkl` · `Variable` (the template half), `Declaration` |
| evaluating any reading: a slot, a guard, an activation condition, an order term, a CEL input | `runtime/Evaluator.scala` · `compile`, `holds`, `inputs`, `Keys` (an ordering's keys, read once per member per sort, used by `MemberGraph`) · `runtime/Steps.scala` · what each simple step makes of its value (`formatWith`, `kleene`); the language is ADR 0035 |
| the render cache | `runtime/RenderCache.scala`; entered from `Patches.cached` (morphs, placements). STRUCTURE is never cached — a card holding regions has its children in its own bytes, so it has no sound key — and that is decidable from the CARD (`CardDef.isStructure`) |
| what a cache entry is keyed by | the node's `Ix` (one per clause of a member) -> renderer generation + the byte-slot values it was rendered from (`ByteValues`, from `Renderer.byteSlotValues`: each byte slot's value). The renderer is in the key because a dashboard edit changes the MARKUP while the values stay put; a swap empties the cache (`LiveSlug.install`), and an entry holds the generation rather than the renderer so a straggler cannot keep a replaced dashboard alive |

## 8. Known open questions

Live list — delete an entry when it is answered, and say where the answer landed.

- **Should the walk resolve fetches itself, asynchronously?** Possible, and not needed yet: the
  pre-walk set is decided per render (§6, checked by `FetchDriftSuite`) and answered while the head
  streams (§6a). What was established, for when it is:
  - **mustache.java supports it** (0.9.14, verified in `ValueCode.handleCallable`): with an
    `ExecutorService` on the factory, a `Callable` value is submitted and the rest of the template
    is written into a `LatchedWriter` that flushes in order when it completes. Started from IO
    through a `Dispatcher` (`unsafeToCompletableFuture`), awaited by a `Callable` that `get()`s on
    a virtual thread.
  - **It collides with two synchronous-write invariants here**: a region's hole writes children
    straight into the sink (latched bytes bypass it), and the walk records each node's byte-slot
    values, a chart's answer among them, as it paints. A latch failure also surfaces late, at
    close. So if built, do it in our `Sink` instead: a fetch hole hands the sink a deferred
    segment, and the body is a segment stream evaluated with fs2's order-preserving `parEvalMap`;
    only the chart leaf's values are recorded late.
  - **Parallelism is the same either way**: the walk reaches every chart within ~1 ms (a page walk
    is ~0.9 ms for 200 cards), so discovery order barely matters. What serialises is drawing (the
    next entry) and HA's recorder. HA requests already pipeline on one connection (`ha-api`'s
    id-routed queue).
  - **Mid-stream errors**: a reset, malformed chunk or trailer does nothing useful for a browser
    loading a document (it renders what arrived; Datastar never starts). An in-band error written
    before closing works, since we own both ends. A failed read is its chart's error label anyway
    (§6), so none of this is needed today.
  - **Measured** (JMH, 200 cards + 4 charts, warm): pre-pass 54 µs, finding the reads 0.8 µs,
    an `IO` per node ~0.4 µs (within error), a pull 72–164 µs.

- **Chart drawing is serialised on one GraalJS context.** `ChartRenderer` holds one context behind
  a `Mutex`, so a cold page's distinct charts draw one after another at ~30 ms each — eight is
  ~240 ms before the body can finish, however the walk finds them. `SharedCache` only collapses
  askers of the SAME drawing. The lever is a pool of N contexts on the one shared `Engine` (the
  parsed ECharts source is shared; each context still pays ~300 ms to evaluate it and its own
  heap), and N is what needs measuring on the Pi 4 target — per-context heap against the cold-page
  time it buys. The shape, when built: a bounded `Queue[IO, Context]` borrowed per drawing
  (`Resource.make(take)(offer)`), which is the `Mutex` generalised — the `Mutex` is N = 1 — and
  keeps the interrupt-on-cancel as it is. Not worker fibers fed `(job, Deferred)`: a caller that
  gives up (the `SharedCache` timeout) would then need its cancellation carried to the worker by
  hand to interrupt the drawing, where a borrowed context is interrupted by the fiber holding it.
  Neither blocks a thread while waiting; the `Mutex` does not either.

- ~~**Is the node's HTML the right thing to cache?**~~ *Measured, and yes* (§6, "the render cache
  still keys a chart node"). What made a warm chart cost more than a plain node was history
  re-encoding its cached series on every ask, not the node cache, which is why an answer is cached
  encoded.
  A provider stating its version without answering, to let a hit skip the lookups, buys nothing
  once they are free — and when a version MOVES is ADR 0031's open question, not this one.

- **Sessions at two store versions evict each other.** A session behind its peers installs its own
  values' entry, so the next session on the newer values renders again. It costs renders, never
  wrong bytes, bounded by how long sessions stay skewed, which is one frame's fan-out. Not
  currently measurable: `TestServer.change` waits for every session before the next frame.

- **A bulk move in an ordered set is not the fewest moves.** The touched fold keeps the untouched
  members where they are, so when many touched members cross few that stood still, each touched one
  moves: `BulkFoldBench`'s `cross`, 64 of 200 lights dropping below one, sends 64 leaves and 64
  places where moving that one would do, and renders each (about half its 420 µs). The more-than-half
  rule caps it at a fill. The fix, when wanted: once two or more moved, run `longestRun` over the
  stretch of the list the moved ones crossed, untouched included — outside it every member is in
  order on both sides, so that is still the fewest overall — and log the untouched ones it moves.
  The cost is the stretch's, on a bulk move only. Not built: a scene dimming a room under a
  "brightest first" set is the case, a few milliseconds a session on a Pi.

- **One generic decide path for the four decision kinds?** `Shared` decides sets, branches, gates
  and aggregates in four methods. They share `Dense`, `Kept` and `mine` already; the rest differs
  in shape: a set has its run cache and logs its own key, a branch reads no fetches, a gate is
  keyed by `(n, at)`, an aggregate goes through its graph. A generic method needs about seven
  parameters, more than it removes. Likewise each kind numbers its decisions its own way (gates
  and aggregates one line each, sets a counter over the nested walk, picks by sorted id), and a
  shared builder would add code. Worth asking again when a fifth kind arrives.

- ~~**An entity that VANISHES leaves a ghost member.**~~ *Closed by candidate sets.* Membership was
  maintained from deltas and a removal produces no `StateChange`, so the graph kept a member whose
  element was in no DOM and offered its id as an insert anchor. Candidates now come from the dump,
  and an entity vanishing is a registry change that rebuilds the renderer — there is nothing left to
  go stale (ADR 0003).
- ~~**The fetch path violates §0 on every route but one.**~~ *Closed by making `FetchSnapshot` total.*
  `FetchSnapshot.resolve` had one caller and nine render entry points defaulted to "I have no answers",
  so a chart on a page shipped an empty hole. The DEFAULT was the mechanism — not typing anything
  got you the incomplete render, and it compiled. There is no default now, so a path that reads a
  fetch cannot be handed nothing, and removing it is what found the paths: the compiler named six,
  of which the page path and the whole pull path had never resolved anything at all.

- **Ordering across sessions is assumed, not stated.** Sessions render on their own fibers and can
  sit at different positions. Nothing in the design depends on them agreeing — each pull is computed
  against the current snapshot from that session's own position — but that is an invariant worth
  writing down and testing rather than relying on.

- ~~**Carrying the converted attribute map across a tick.**~~ *Measured, and the answer is no.*
  `EntityState.javaAttributes` is rebuilt per state change even when attributes did not move, and
  that rebuild is **3.4%** of a signals tick's allocation (`RenderBench.resumeSignals` under
  async-profiler). The fix wants an `Attributes` type owning the JSON map and its derived Java view
  so that a delta touching no attribute returns the same instance — a hand-written `equals` on the
  core state type plus ~45 call sites reading `attributes` as a bare `Map`. That is a large change
  for 3.4%, and the same profile named items worth three and six times as much. Reopen only if a
  profile puts it somewhere else.

- ~~**Fills bypass the `RenderCache` entirely.**~~ *Measured, and the answer is no*
  ([issue #224](https://github.com/perok/functional-home-assistant/issues/224), closed). They still
  do — `renderHost` takes no cache and `Patches.resume` runs per session — but the only fill several
  sessions can ever share is a state-group FLIP (a tab switch is one client's own selection, a
  fill on a missing list is per reconnect), and `RenderBench.resumeFlip` prices the whole of it at **~730 µs of CPU
  per flip at ten clients**, against 93.9 µs for one. A flip is an alarm arming; at one a minute
  that is 0.001% of a core, while `resumeSignalsFanout` spends 424 µs per TICK on the path that runs
  continuously. Reopen only if a profile of a real deployment puts a fill on it.

- **The document walk and the repaint bypass the `RenderCache` entirely** —
  [issue #130](https://github.com/perok/functional-home-assistant/issues/130), measured and
  DEFERRED, with the numbers on the issue. Neither stated obstacle stands: "what a parent EMBEDS is
  not what a patch carries" does not hold under regions (a leaf card's template IS its patch
  fragment, and structure is never cached), and the walk-is-pure-cache-is-`IO` one is only work.

  The measuring narrowed it to ONE change. **A live tick asks the cache only for a node whose
  byte slots a key reached**, so bytes a walk installed at the values it
  painted are rarely what that tick wants; a signal-only tick asks the cache nothing at all. So the
  cheap half — install after the walk, no `IO` anywhere near it — would share only between page
  loads at one set of values, and the fix is the effectful walk, reading the cache during it.
  Measured under the earlier version key (ADR 0012), so whoever picks #130 up should re-measure.

  What it wins, so the work can be judged: a body render is 17 µs a node — 5.7 ms for a 200-card
  page whose HTML is 257 kB, 0.2 ms for the shipped starter. Ten coincident loads of the big one
  cost 57 ms of CPU while shipping 2.5 MB, so the render is ~2 % of the work it feeds. Real, and
  not urgent. The swap's repaint is N × the same body render and fires on a manual dashboard edit.

- ~~**The document does not stream, and the server's target is a Raspberry Pi 4.**~~ *Closed by
  §6a.* The walk writes through a `Sink` straight to the response body; the peak a page open holds
  is one node, not the document.
  Churn fell 672 kB (19%), not the ~10% the entry projected.

- **What an extra client on a tick actually costs, and where it goes.** `resumeSignalsFanout`
  minus `resumeSignals` over nine: **70 µs and 117 kB** per further client, against 262 µs for the
  first — so the `RenderCache` removes about three quarters of it and is earning its place.
  On a byte tick the cache is a memo (ADR 0012): ten clients' `resumeMorphsFanout` 1,055,833 B/op,
  no cache 1,628,427.
  What remains is
  unprofiled: the source log read and the visibility narrowing.

  Encoding the frame is **~5% of that time and ~9% of those bytes**. Sharing it across clients
  measures 10x in isolation (`wireCommon` vs `wireCommonShared`) and that number should not be
  quoted at tick level — it is what PR #265 aimed at, attaching the memo to `Addressed`, which is
  per-session, so it shared nothing. If it is ever done it is **not** the `RenderCache`: that is
  keyed per NODE, and the common tick is signals-only and has no node. Frames are also not
  unconditionally identical (a frame is per-session: different tabs see different cases),
  so it must be a lookup, never an assumption. Low priority; the other 95% is the target.

- ~~**A signals tick costs MORE than a bytes tick.**~~ *Closed.* The suppressed morph was still
  RENDERED — rendering it is how we discover the bytes did not move — because the `RenderCache`
  key then held a per-entity version and the shipped `EntityCard`'s name reads
  `friendly_name` as BYTES, which re-admitted the entity to the key on every brightness tick.
  The store now logs the fields that moved, and a key that reaches only signal slots works out no
  HTML, so a signals tick reaches no cache at all.

- **A morph-only client profile** —
  [issue #133](https://github.com/perok/functional-home-assistant/issues/133). ADR 0017 keeps the
  PLAIN form (no binding, no seed — today's pre-signal bytes) reachable behind one predicate for a
  device that implements `datastar-patch-elements` but not an expression evaluator. Nothing exposes
  it yet: such a client is equally defeated by `data-on:click` on every tappable card and
  `data-effect` on the URL mirror.

---

## 9. Two findings worth keeping at hand

The reshaping this file describes — the source log, the doorbell, the per-session pull, the session
linger, the maintained member graph — **has landed**; its decisions live in ADRs 0011, 0012 and
0003, and the route it took is in the git history. Nothing in §1–§8 describes code that does not
exist.

Two findings from the cache work, which sit between the ADRs and so are easy to lose:

- An `if`/`else` host's branch is keyed on the RESOLVED selection rather than on what the selection
  reads. That was forced when the condition was quantified over the whole entity map; it stays
  because it is still the smaller key — a subject-free condition names its entities, but a count
  names all of its candidates, where the selection it resolves to is one number.
- The cache holds ONE entry per node, keyed by its byte-slot values: a full `(nodeId, values)` key
  would grow with every value a node ever showed, at a near-zero hit rate. No leaf's bytes mention a
  selection (a node that could is structure, never cached), so viewers on different tabs share it.
