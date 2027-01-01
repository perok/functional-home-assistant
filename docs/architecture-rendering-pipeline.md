# fh-dashboard-view — the rendering pipeline

How a Home Assistant state change becomes bytes in a browser: what runs **once per slug** (shared,
whatever the viewer count) and what runs **once per session** (because only that session knows what
its viewer has selected).

> **A current-state document, and the map we plan changes against.** Change the pipeline, change
> this file **in the same commit**: a diagram that lags the code is trusted all the same. An ADR
> owns a *decision and its reasons*, this file the *shape of the thing*, so a reason is a link
> here, not a paragraph. A proposal says which box moves. Work in flight lives in a `plan-*.md`.

| Section | |
|---|---|
| [§0](#0-the-rule-everything-else-is-arranged-around), [§0a](#0a-the-live-paths-principles) | the rules: the first paint, and every update after it |
| [§1](#1-end-to-end), [§1a](#1a-three-layers-build-index-decisions) | the whole path in one picture; when each piece of work is done |
| [§2](#2-what-happens-in-order) | boot, a page opening, a press, a change, a reconnect, in order |
| [§3](#3-how-a-key-reaches-a-session--the-source-index) | from a changed key to a screen |
| [§4](#4-what-a-patch-may-target) | cards, regions, picks, and a set's members |
| [§5](#5-what-each-scope-renders), [§6](#6-the-pull-path), [§6a](#6a-the-document-path) | the two render paths: a pull, a page |
| [§7](#7-where-each-box-lives) | the code behind each box |
| [§8](#8-known-open-questions) | what is not settled |

---

## 0. The rule everything else is arranged around

**The first HTML a browser gets is COMPLETE. Only updates are deferred.**

What it forbids is a **hole that fills in later**: an element rendered empty in the document
because its input had not arrived, with a patch behind it. Waiting is the permitted response to a
slow input; shipping without it is not. Two things enforce it, and a new render input copies them:

- **`HaFeed` hands out no value until the store is populated.** A boot that never fills raises
  after 60 s rather than serving blank cards. The type carries it, not a caller remembering.
- **Every render input is resolved BEFORE the walk.** The walk's writes ARE the response body
  (§6a), so once it starts no error status can be sent. A fetch that fails or times out is its
  chart's error label, never the page's, so fetches are answered WHILE the head is written; the
  walk still starts with every answer in hand.

**Streaming is not deferral**: §6a sends one complete document progressively. And **a timeout on a
render input is an error, not a fallback**: "wait N and render what arrived" ships an incomplete
first paint.

---

## 0a. The live path's principles

§0 governs the first paint; these govern every update after it. The live path is **a log of what
changed, which each session looks up**: only what reads a change reruns, and a result is shared when
everything it reads is shared. A change that breaks one of these is going astray, even when it
passes the suites.

**Two layers, in this order.**
- **Correctness:** what changed (each source's own "is different"), what reads it (the source
  index, §3), the logs and the cursor, and what a session's page shows. It must hold
  whatever the caches keep or drop.
- **Performance:** the caches. They decide how often something is worked out, never what a page
  ends up showing.

1. **Sources drive everything.** A source gives keys, a scope (shared, or one session's), its
   current value, and reports only real changes: it owns its "is different". It knows which of its
   keys are read and nothing else about a dashboard (the store is told by each dashboard,
   `StateStore.watch`; the fetches' keys come from the requests answered (`Rolls`), and a provider is asked again at a roll only while a page shows a reader, ADR 0031). Adding a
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
   that session's, made and held by its owner; a plain variable is a lookup. A session's source is a
   variable, a fetch that asks by one, or a fetch only the session's provider answers
   (`ValueExpr.perViewer`).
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
8. **Caches are performance only.** The signal memo and
   the fetch caches: keyed by what they read, a memo rather than single-flight unless measured
   otherwise (ADR 0012). A send is consistent because it reads ONE snapshot (the store's version
   and its answers), not because a memo decided once. A set's members, a pick's case and
   a `valueWhile`'s value are their owner's state, not a cache.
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
12. **Every send has one shape** (`Send`): the signals its HTML reads, the HTML, the receipt (the
    number and what a choice commits). A pull, a fill, a repaint and a navigation differ in what they
    hold, never in how they are sent.
13. **A value travels once per send**, as a signal. Only a page load has values in its HTML, since a
    browser without JS reads that one.
14. **What a control keeps starts with the control** (`slotMod.keeps`, ADR 0017), so no send has to
    know that a drag or a spinner left something behind.
15. **An id means one thing on a page.** Every island's start with its name, and islands share only the
    hole they stand in, so the signals of a page on its way cannot reach the one it replaces.
16. **What only an edit can change is a file**, named by its content and kept by the browser, never part
    of the stream: the styles and scripts of every card on the site (`SiteFiles`, ADR 0020). A send names
    them only to a page that has others.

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
    PULL["SessionSteps.pull<br/>both logs' keys after position (the store's, its own) ▸ source index ▸<br/>what is on THIS session's screen (Renderer.owedBy) ▸ Patches.resume<br/>ALL RENDERING HAPPENS HERE, in the PATCH form:<br/>a signal slot's value is NOT in these bytes<br/>at THIS session's values"]
    SIGS["Send: signals ▸ HTML ▸ receipt<br/>ONE datastar-patch-signals for the batch<br/>the candidates' signals a pull key names,<br/>compared with nothing, their CEL<br/>reading the batch's pre-read fetches<br/>— the receipt (the send's NUMBER, a choice's commit)<br/>merges into it when there is no HTML between"]
    MERGE["the session's owner: one step at a time<br/>(opening, pulls, writes, repaints, haDown)<br/>into the stream's Outlet IN STEP ORDER,<br/>or nowhere with no stream attached<br/>▸ merged with keepAlive"]
    SSE["SSE bytes to the browser<br/>Datastar morphs the DOM<br/>…and re-evaluates the bound elements"]
  end

  subgraph FETCHES["GLOBAL — the fetch side, one for every dashboard"]
    direction TB
    QS["FetchSnapshot.resolve<br/>every fetch a render reads, resolved BEFORE the walk<br/>at THIS viewer's node-variable values<br/>each read carrying its fetch's key (§6)"]
    RES["Providers · stage cache<br/>(question, stage, version) → SVG or JSON<br/>one drawing per version, for every viewer<br/>Rolls: names a key once the answer<br/>it asked holds no more (Snapshots.rolled)"]
    HIST["History · series cache<br/>(identity, entity, window, bucket)<br/>one fetch per bucket, single-flight,<br/>a failure remembered 30 s<br/>an answer holds until its bucket rolls"]
    CHART["ChartSvg.draw<br/>a pure function, series to SVG (ADR 0032)"]
  end

  GATE["AuthGate — a route (or route GROUP) declares its Requirement (ADR 0023)<br/>one rule per dashboard; the CALLER picks the refusal (orLogIn on a page, plain elsewhere)<br/>handleStream also cuts a running stream when the rule stops holding<br/>a call is admitted by its declared id, and only on a node that places it"]
  VAR["node variable (ADR 0033)<br/>a declared SetVar call, POST call/&lt;slug&gt;/&lt;callId&gt;?node= · or v. on the page URL<br/>· or Back/Forward, POST history/&lt;slug&gt; + the page query (ADR 0005)<br/>ONE check, Renderer.refusals: every reader parses,<br/>and reads only an entity this dashboard shows<br/>a tab press and a popup's open are one: each moves the pick it decides<br/>a popup's close is Back<br/>a conn this process has forgotten is REFUSED, said so; only the stream rebuilds it; Back on one, or on a page an edit replaced, reloads at its URL (ADR 0024)<br/>the variable is the session's own source: logged in its own log at the next number,<br/>then an unpaced pull, the HA changes waiting included; commits LAST"]
  SESS["Sessions registry<br/>conn maps to one SessionState its owner moves, a PagePart per part of the page,<br/>the root then each island on the path:<br/>its own log (its variables' changes),<br/>position (last number processed), sent (last put on the wire),<br/>vars (this viewer's choices),<br/>initialValues (where the document opened a variable)"]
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
  class HA ext
  classDef gate fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  class GATE,VAR gate
  classDef fetch fill:#ccfbf1,stroke:#0f766e,color:#0f172a
  class QS,RES,HIST,CHART fetch
```

**A route declares its own requirement; a route group declares one for all of it** (ADR 0023). Only
a page load redirects to login; what that page then opens answers 401. The SSE routes go through
`handleStream`, which ends a running stream when the rule stops holding.

**Nothing is pushed.** A change is logged once, as a source key; every byte is produced by the
session that will receive it. So no patch carries an audience tag and nothing is filtered at the
wire: a patch exists because the session that sends it asked for it (ADR 0012).

**Three scopes, not two.** Getting these confused is the easiest mistake to make here:

| Scope | One per | What lives there |
|---|---|---|
| Global | process | the HA WebSocket, `HaFeed`, **the `StateStore`** and its source log, the `frames` topic, `Sessions` (by `conn`: a TAB), `AuthSessions` (by cookie: a PERSON), and the fetch side: `Providers`, its `Rolls` and their one ticking fiber, and `History` |
| Per slug | island, the site's own (the root) among them | the step fiber, the `RendererState` (`Ready(renderer)` or `Failed(message)`, swapped on edit) with the renderer's source index and member graph inside it, the step's newest `Shared` (`LiveSlug.published`), the doorbell |
| Per session | browser tab | the `Session` and its `SessionState`, whose `PagePart`s, one per part of the page (the root, then each island on the path; ADR 0002), each hold: `position` (the last store number processed), `sent` (the last pair put on the wire), its own log and counter, `vars` (the viewer's choices) over `initialValues`, the painter (which renderer painted the page, at which number). Beside it, not in it: a fetch provider of its own (`SessionProvider`, ADR 0031), which its parts only carry |

**A page is several of the per-slug scope, and one pull.** Its path says which (`SitePaths.at`: the
root, then an island in the hole of the one before it). Any part's doorbell wakes it (`Server`). It
waits until every part's step has published the same version (`Snapshots.together`), then sends what
they all owe as one send, which ends with the numbers of the parts in it (`_cursor.p0`,
`_cursor.p1`, …): a value two parts show moves in both at once. A
reconnect asks each part, outermost first, whether it can go on (`Opening.ofPage`); the first that
cannot repaints with everything inside it, into the hole it stands in (`SessionSteps.holeOf`,
`Patches.repaint`). A change only one island reads rings no other bell. Since a page waits for every
part, a step that raises may not just end: its island starts over with a fresh renderer, a swap as an
edit makes, and one that cannot start is `Failed` (`Snapshots.stepFor`).

There is exactly ONE store and ONE upstream subscription. Dashboards are views over one shared
state, never separate feeds.

**One owner fiber moves a session's state.** A pull, a write, the opening and a repaint are each a
step (`Session.run`), run one at a time, and a step's frames reach the outlet in the order the steps
ran. A step with no stream attached sends nothing, and the next opening owes what it changed; one
that raises keeps nothing. The owner ends when the session is reaped, and a step asked of it after
that is refused.

---

## 1a. Three layers: build, index, decisions

The scopes say WHO shares a piece of work; the layers say WHEN it is done, as a compiler's do:
whatever can be known earlier is done earlier, once, and later layers only look it up.

| Layer | Once per | What it produces |
|---|---|---|
| **Build** | evaluation | `Dashboard.Validated`, through the passes in `docs/terminology.md`: decoded, checked, CEL and templates compiled, and the tree walked into the compiled one (`Ready.Dashboard`), every slot, guard and order beside its run. Everything below reads only that tree |
| **Index** | renderer | everything the tree alone decides: ids, parents and containers (`TreeIndex`), which slots read a key (`SourceIndex`, §3), every member a candidate can be (`MemberGraph`), each choice's pick and cases (`PickGraph`), node variables and their scopes (`VarGraph`), and each node's plan, built on first paint and kept |
| **Decisions** | state version | in that version's `Shared`: which members a set holds and in which clause, which case a pick shows, whether each `valueWhile` holds, what each aggregate reads |

**Who owns a decision comes from the build** (`Scope`): one reading only shared sources is the
step's, one result for every viewer; one reading a node variable is the SESSION's, made at its values
and held in its `SessionDecisions`. A pick over the plain variable is neither, just a lookup. Nothing
outside a session keeps that session's decisions.

The rules that keep the layers apart, and new work cheap:

- **Nothing after the index walks the tree.** A new static fact belongs in the index, by node id,
  so a render pays for the nodes it reaches and not for the dashboard.
- **The owner works out the dirty decisions; readers only read.** Each snapshot holds what the one
  before held, less what its frame dirties, looked up in `Decided`'s table (§3). Aggregates, sets,
  picks and `valueWhile`s go through one cycle, for the step and a session's owner alike: dropped
  when dirty, worked out again, and kept as they were where nothing changed, their key logged
  otherwise (`Decided.Dense.settle`). A reader never checks a decision.
- **So the index must name every key a decision reads**: one it misses is kept stale. The oracle
  cannot see that, as its live and fresh pages read the same decisions;
  `DecisionNumbersPropertySuite` and `KeptDecisionsPropertySuite` compare with deciding afresh.
- **Work happens only where a dirty mark meets something shown**, "shown" asked by the reading
  session. The step works out the dashboard's dirty decisions shown or not, since that is what says
  one changed, but renders nothing.
- **A send reads one snapshot**, the one its slug's step published last, never a newer store state:
  read at two versions, the walk could need a fetch the pre-read did not ask. A new per-update
  decision joins `Shared` with its dirty edges; it does not get a record of its own.
- **A decision that reads a fetch is the step's while the store holds the answer.** With one missing
  the step leaves it unmade, and each page makes it for itself in **rounds** (`Renderer.decide`): a
  walk that lacks answers notes them, reads the decision as not shown, and walks again once one
  batch has answered (ADR 0034).

The step publishes a snapshot before it rings the doorbell, so a pull it wakes reads it. Every
decision is numbered at build, and a snapshot holds them in 64-wide chunks shared with the one before
(`Decided.Chunks`), so carrying them costs only what changed.

---

## 2. What happens, in order

### Boot — once per process

```
open ONE WebSocket, subscribe_entities      // unfiltered: nothing is built yet, and its
                                            // opening frame fills the store the boot waits for
create ONE StateStore
evaluate the ONE entrypoint, site.pkl       // slug -> dashboard (ADR 0021), decoded per slug: a
                                            // broken dashboard registers as Failed, never
                                            // stops the boot
  minify every authored CSS/JS piece         // content-addressed on disk; only an unseen piece
                                            // runs the minifier (modules/minify-wasm)
  compile each distinct theme once, and each slug in the theme it wears
create the Sessions registry and the LiveSite holding every slug
start one step per slug (dashboardSteps)    // it runs whether or not a browser connects
```

### Membership moves while it runs

The registry write IS the step's lifecycle; there is no second path that could disagree:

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

- **Installing a slug IS starting its step**, and removing one IS stopping it.
- **Removal only reclaims a slug the ENTRYPOINT dropped**: each records its `Origin`, so a pushed one
  (ADR 0010) is never in the removal set.
- **An unchanged dashboard is not re-installed.** The watcher fires on anything in the workspace, and
  an install repaints every open browser. The comparison is per slug, so an edit repaints and
  validates one dashboard.
- **The registry decides what HA is asked for**: the union of the slugs' `watchedEntities` (ADR
  0030), an open draft's included. The store holds the dashboards' entities, not the house's.
- **A draft is all of this again, in small** (ADR 0037): a `LiveSite` of one page's islands with a
  `Server`, steps and sessions of its own, beside the served one. Shared are the store, which knows
  its steps by the draft's name, and the fetches, whose ticks only the served one takes; its sessions
  have no draft of their own. It follows the
  served site through `LiveSite.moves`.

### A browser opens a dashboard

```
GET /d/<path>                                 // /d/upstairs/bedroom; / is the site's default
  which islands it names, outermost first, the defaults filled in (SitePaths.at; ADR 0002)
  one of them Failed serves its error page, whose recover stream reloads it on a fix (ADR 0018);
    only a boot makes one, since an edit that does not compile changes nothing served
  read each variable's start from the store, once, under the URL's `v.` choices (ADR 0033)
  render the WHOLE page from the current snapshot (§6a)
  mint conn; create the Session, position = sent = the snapshot's version
    // the page carries that number, so the document counts as the first send
  register it, reaped if no stream adopts it within AdoptionWindow
  the page carries as signals: the cursor, conn, and haDown READ FROM `healthy`

GET /sse/dashboard/<path>/patch
  the page is the one the browser says it is at (`_path`), else the URL's
  an open page refused (404, 401) is told to reload, or the bundle would retry for days
  retire the session `?prev=` names, unless a stream HOLDS it (a duplicated tab)
  adopt the session `conn` names, or mint one under the same id if it is gone:
    only a minted one takes the choices the reconnect carries
  answer with the narrowest opening that is correct (`Opening.ofPage`, ADR 0011):
      resume   the logs name everything after the number the page echoes
      repaint  another renderer painted it, or the number is not one of its own
      reload   the document's unpatchable head moved, or the slug failed
    each ends with the cursor, and what else happened after the number the page echoes: the
      variables that moved, haDown. Nothing, on a page just loaded
  then stream the outlet and the keepalive; haDown changing is a step of the session
    one step at a time; a pull waits for the outlet to drain, then the send gap
```

A session's whole life is one value (`Tenure`):

```
Fresh ──(a stream adopts)──▸ Held(1) ──(that stream ends)──▸ Lingering(1)
  │                             ▲                                │
  │                             └────(a reconnect adopts)─────────┤
  └──(AdoptionWindow passes)──▸ Reaped ◂──(LingerWindow passes)───┘
```

A session knows who is looking (`SessionState.viewer`). The stream follows it (`AuthGate.viewers`), from
its opening on, and a change is a step that repaints the page (`SessionSteps.seenBy`).

Every transition names the tenure it expects to replace, so a reaper cannot race a stream: both
decide on the same ref. A later stream displaces an earlier one by taking the next epoch.

### Going to another page

`POST /sse/navigate`, when both pages share a `reloadHash`; anything else is a page load (ADR
0002). The page keeps its stream, `conn` and session; the navigation is one step of that session
(`Server.swap`, `SessionSteps.navigate`). The two pages are compared from the outside in, and the
parts up to the first that differs stay: they keep their state, and `page_path`, a variable the
session sets (`Dashboard.PathKey`), changes as any variable does. The rest starts over on the
target and opens as a page load would, never resumed (`Opening.ofNavigation`). It is one `Send`: the
page's `_path` and the values its HTML reads, with what the change of `page_path` reaches in the parts that
stay; the landing (the title, and what else of the head differs from the one the page was last sent
(`SessionState.head`), with the hole of the last part that stays with what is now in
it, replaced by id, in one event; where no part stays, the root); the receipt, which commits the new
part's variables and `page_path`, and restates nothing the stream has told the page already
(`PageWire.landingSignals`). A page with nothing left to paint (up to where only a default stood, or
the default's own path) lands without HTML. The browser takes `_path` for its address at the receipt
(`datastar.ts`, `arrive`), and holds what arrives while the view transition is putting the landing in
(`shell.ts`). The same step points the stream at the target's doorbells and access (`PageStream.serving`).

- The step first checks that the stream still holds the session: with the stream gone, or the session
  taken by a reconnect, it does nothing and the page loads the target.
- What was asked on the page left finds another one: a Back names the path it was asked at and does
  nothing where the page has moved on, a press on an island no longer shown is refused.
- A landing lost with its stream leaves the session ahead of its page. The reconnect names the
  page's `_path`, and the opening starts the session over there (`SessionState.startingOn`). Where the
  path arrived and its receipt did not, the committed `page_path` differs from it and the cursor's
  numbers are not taken (`PageWire.cursorAt`): a repaint.

### A press and its feedback

```
click          guarded: a second press while the first is in flight does nothing (ADR 0019)
POST /sse/call/<slug>/<callId>?node=<id>   {conn, posted, seen}
  the id is looked up among the calls the dashboard declares (ADR 0023)
    a SetVar  -> this viewer's choice (`PageActions.choose`), committed last (ADR 0025, 0033)
    a Service -> checked against the call on the node as it stands NOW; `posted` decoded by its
                 declared type; `seen` compared with the server's own values; then HA is called
    a Command -> done by the page's own provider (`PageActions.run`), outside the session's steps; its
                 output is in the answer, as `_<node>__output` (ADR 0031)
    a Sequence -> every step checked so first, then each run once the one before it is done; a
                 refused one ends it (`PageActions.inTurn`, ADR 0019)
answer: 204, and the new state arrives over the stream
        or 200 with signals: a command's output, or when it is refused: the control's error, the ask cleared, a toast
        (ADR 0024; the bundle reads a body only on exactly 200)
        or, 10 s into a call, 200 with a toast saying HA is still working; if the call then fails within
        5 min, the page is told over its stream, outside the session's numbering (ADR 0019)
```

An ask also ends on a response the page cannot read (`PageShell.PendingSweep`, one rule in the shell)
and on a connect whose opening commits its variable, having moved since. `shell.ts` re-dispatches the
persistent stream's fetch events as `fh-stream`, so an action's fetch cannot move the connection
banner, nor the stream's an action's toast. Back and Forward are `POST /sse/history` with the
entry's query and a token its answer echoes; they move the history variables only (ADR 0005).

### A state change arrives — once, globally

```
StateStore.update(frame)                    // ONE Ref.modify for the whole frame
  version++ only if some entity's content moved
  each moved field some renderer reads: its key -> this version, in the SAME modify, so a
    snapshot's log is complete up to its own version
  publish Frame(changes, state, keys)

every slug's step wakes (Renderer.step)
  a frame whose keys nothing here reads wakes nobody
  the next Shared: the last one's decisions less what the keys dirty, those worked out again, and
    each that differs logged in the snapshot's derived log at the frame's number
  publish it, then ring the doorbell if something reads a changed key

each session wakes and PULLS (SessionSteps.pull, one owner step for every part of its page)
  keys = what the store's, the derived and its own log name after its position
  its own dirtied decisions, where shown, worked out the same way
  what the keys reach on ITS screen (Renderer.owedBy) -> patches (Patches.resume)
  position = the snapshot's version, always; bytes, ending with that number, only if there are any
```

**A node variable's change is the same path, started by the session** (`SessionSteps.commitVars`): the
variable is logged in the session's own log, the pull runs at once, taking any waiting HA changes
with it, and the commit signals go last. Every part of the page takes it in that one step, outermost
first (`SessionSteps.choose`), and one that does not read it does nothing. No other session wakes.

### The logs

Two, each numbered by its owner: the store's, for what every session shares, and each session's own.
Key → the number it last changed at, latest wins: no value, no dashboard, no screen, so a log is
bounded by its keys and nothing is pruned (ADR 0011). What it takes to keep that true:

- **Only what some renderer reads is compared and logged** (`StoreState.watched`). A step registers
  its reads BEFORE it subscribes to the frames, and a watch that widens logs whatever it adds: a
  superset is always safe, a subset for one moment loses a change for good.
- **A renderer's installation is logged too**, as a marker per dashboard, so a page echoing a number
  from before it was painted by another renderer and repaints.
- **Store numbers start from the clock**, so one from before a restart is older than any of this
  process's.

### Reconnect

The same call as a live pull, from the number the page echoes. If that is what the session last
sent, nothing was lost. If it is older, what the logs name after it is sent again, and a set's host
is filled rather than placed into, since a place is not safe to repeat. The rest is ADR 0011's.

---

## 3. How a key reaches a session — the source index

The source index (`SourceIndex`, one per renderer, static) maps each source key to the slots that
read it. A key is a **field** (`SourceKey.Field`: an entity's state or one attribute) wherever the
build knows which one a derivation reads, and the **entity** where it does not: over-approximating is
always correct, under-approximating never is. CEL over a whole entity is narrowed to the fields it
uses where every use names one (`Cel.valueFields`). `FieldKeysSuite` checks every slot, pick and guard
against what it declares.

A slot's output (`Out`) picks its patch (§0a, 7): `Html` morphs the card, `Signal` goes in the signal
frame, `Nodes` fills a set's or a pick's host, `Member` places or leaves one member of it. Where the
card sits (`Place`) decides whether the session shows it:

| `Place` | the card | on this screen when |
|---|---|---|
| `Tree(container, card)` | a static card, or one in a case | its container is shown |
| `Member(set, clause, candidate, card)` | the card in one candidate's member | the member is present in `clause`, its set is shown, and a card in a case below the member has that case shown (`MemberGraph.reach`) |
| `Members(set, clause, at)` | the card at `at` in every member | the same, for each member present: one entry, whatever the set's size |

**A slot reads a decision by its key, not by the keys only the decision reads**: a set's
(`SourceKey.Set`, and `Member` per candidate), a pick's, a `valueWhile`'s (`Gate`) or an aggregate's.
So a decision that came out equal reaches nothing. What a decision itself reads is in a second table
of the same shape (`Decided`), which the step and a session's owner use to drop what a key dirties;
a pull never does.

Every live read the server follows belongs to a slot. Not among them: a slot bound to a variable's
own signals (`chosenSignal`), which the browser follows, and a read made once at render.

---

## 4. What a patch may target

A **card** is a template with named **regions**, the holes something else fills. The card alone
decides a node's kind:

```mermaid
flowchart LR
  CARD{"CardDef.regions<br/>empty?"}
  CARD -->|yes| LEAF["LEAF<br/>its template IS its patch fragment"]
  CARD -->|no| STRUCT["STRUCTURE<br/>its element contains what it holds"]

  LEAF --> L1["a patch target · elementId = the node's .fh-cell"]
  LEAF --> L3["its byte slots' values decide its HTML"]

  STRUCT --> S1["not a patch target — a patch would carry<br/>its regions' bytes back with it<br/>(only one that has raised is sent whole)"]
  STRUCT --> S3["a live BYTES slot on it is a BUILD ERROR;<br/>a SIGNAL slot is fine — it never becomes bytes here"]

  classDef leaf fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef struct fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  classDef q fill:#fef3c7,stroke:#b45309,color:#0f172a
  class LEAF,L1,L3 leaf
  class STRUCT,S1,S3 struct
  class CARD q
```

**A region is filled by NODES, and that is what makes the guarantee structural**: every hole holds
nodes with ids and patches of their own, so no patch reaches through one. A card that wants its own
markup to move puts that markup in a region as a node. A slider's head is a leaf beside the rows for
this reason: the master's state moves `c_0_head_0` and reaches no row.

| Fill | Filled by | Rendered |
|---|---|---|
| fixed nodes | the node's own nodes in that slot | with the parent, in one pass |
| a choice (`Fill.Nodes(Chosen)`) | the case its PICK shows, hosted at the node's root | only the picked case |
| a set (`Fill.Set`) | the members `MemberGraph` decides, hosted at the card's root | each member a node of its own |

**Ids carry the region**: a child's segment is its index, prefixed by the region's name unless it is
the default one (`c_0_0`, `c_0_head_0`). `validate` rejects an all-digit region name, so the two
cannot be confused. `TreeIndex` is the one walk that mints ids.

### Picks

A pick is a host showing at most one case. Its owner logs the pick's key when the case changes, and
a pull fills the host when that key is logged after its numbers (ADR 0007). A tab and an open popup
are picks over a variable: the variable's own key reaches the host.

What may be hidden is a CONTAINER: a pick's case, a popup among them, never the page's root. Every
node is in the innermost one holding it, and is shown while every case up its chain is picked.
**`PickGraph` decides, `Renderer` paints**: `PickGraph.visibleNode` is the one test of shown, for a
pull, a write and a page open alike. A session's open set is worked out at each step from its values
and the state, and nothing spelled as a container is kept on it, so only `VarKey`s cross a renderer
swap (`Renderer.recheck` checks those).

### A set's members ARE nodes

**`MemberGraph` decides presence and order, `Renderer` paints.** The candidates are a static list;
the runtime decides who is present, in which clause, and in what order (ADR 0003). It holds no
state: decisions live in a version's `Shared`.

A member is an ordinary node, stored under the id its entity derives, with `entity_id` on it as a
literal slot. So nothing recovers an entity from an id, and the card rule holds inside a set: a leaf
member is a patch target, one holding regions is structure, patched through its leaves.

- **Ids are key-derived, never positional**, or an arrival would rename every node below it.
- **Every clause of a candidate mints the same ids below it**, so a lookup by id goes through the
  member's current clause (`MemberGraph.nodeAt`), a render key names the clause, and a pick inside a
  clause carries it in its id (`<host>_k<clause>`).
- **A clause switch re-materialises**: the member leaves and is placed, since the card would
  otherwise go on rendering from the wrong clause.
- **Sets nest**, a set inside a member being an ordinary container. The inner members patch
  themselves and never wake the outer one, so `Member.entitiesOf` stops AT a nested set.
- **Every set a pull fills or places into must be in `MemberGraph.sources`**, nested ones included.
  One left out gave correct ids, correct HTML and zero patches.
- **Its id is spelled in ONE function**, `LayoutNode.innerSetId`; a second spelling fails as
  silently. `SetSuite` checks that every group in the markup is one the graph registered.

**A set is folded, not rebuilt** (`MemberGraph.next`). Its owner holds every present member in order,
past a limit's cut too. The touched candidates are taken out and put back where a full sort would
put them, and only what moved is logged; when more than half of what is shown did, the set's own key
is, and its host is filled. Aggregates fold the same way (`AggregateGraph.next`). A session folds
from the keys logged since it last held the decision.

**A pull may be many changes behind**, so it asks whether its page may hold a logged member
(`GroupMembers.heldAt`). That answers yes when unsure: a leave of what is not there only warns, a
member left standing would be wrong.

**Decisions are kept off the renderer on purpose.** `stepFor` and a session's painter key on the
renderer's IDENTITY, so a membership change that made a new renderer would repaint every browser.

---

## 5. What each scope renders

| | Per slug (the step) | Per session (the pull) |
|---|---|---|
| Runs on | one step fiber per slug | the session's owner |
| Sees | the frame's keys and the source index | one session's values and its own screen |
| Renders | **nothing** | everything: opening paint, live pulls, resume |
| Writes | the snapshot's decisions, and a ring | that session's state |
| Cost of N viewers | ×1 | ×N |

Viewers share the snapshot and what it decides, never HTML: each session renders what it is owed. Ten
viewers of a tick that moves twenty cards' HTML cost about 0.3 ms between them, and a tick that moves
only signals renders none (ADR 0012).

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

**The log stores keys and versions, never HTML or values**, so a pull renders from the current
snapshot. That is what makes the doorbell's coalescing free: versions landing while a session
renders collapse into one pull, which reads the keys after its `position` rather than the ring it
woke for. A slow client gets one frame with the newest value, not a backlog. The send gap
(`SessionWindows.gap`, 0 today) widens the same fold; a variable's change is not held by it.

**A signal slot's value stays out of the HTML** (ADR 0017), so a key only signal slots read works
out no HTML and sends one `datastar-patch-signals` frame for the batch. Only a page load is in the
DOCUMENT form, the value inline plus a seed on the node's root. **Everything on the stream is one
`Send`**: the signals, then the HTML in the PATCH form, then the receipt. The signals go FIRST: the
HTML carries no value, and a binding whose first read finds nothing is dropped for good
(`KNOWN-ISSUES.md`; `DatastarMorphContractSuite`).

**A display signal is named by what it READS** (`_e.<domain>.<object_id>.<transform>`), so one entity
on three cards is one signal. A two-way binding is the exception and is named by its node, or one
card's drag would drive another's readout (ADR 0025).

**Rendering reads compiled slots.** The build compiles each slot into one closure
(`Ready.Slot.run`); the renderer plans each once per node (`Planned`): `Constant` for a value that
never moves, else `Live`. The plan is shared between sessions, so nothing of a viewer's may be on it.

**A card whose value raises is sent as its error, and the rest of the send goes on**
(`Renderer.cannotShow`, ADR 0012). Three places catch: the walk, before the node's first byte; a
morph; and a node's signals. The renderer remembers each such node (`Renderer.failed`), and a pull
that reaches one, or anything inside it, sends it whole, asking the fetches a page would.

**Neither the render nor the wire is shared.** An `SseFrame` is encoded where it is built, but
`Patches.resume` runs per session, so a tick costs an encode per session (§8).

### The second kind of input: a fetch

A node may read a **fetch**: a provider answering with data, `history` for everyone and `editor` for the
session that asks. It reaches a render as state does, as a snapshot resolved BEFORE the walk
(`FetchSnapshot`), because a render is a synchronous string build and answering a fetch is `IO`. The provider fetches; what the
answer becomes is the slot's step (ADR 0031). A fetch can also be an input of a state slot's CEL, or
be read by a decision (ADR 0034, §1a).

```
which fetches   Renderer.fetchesForPage / readsForPull: walked over the INDEX, only what will show,
                a slot's only while its `valueWhile` holds, a chosen input at the viewer's values
the answers     FetchSnapshot.resolve -> Providers.answer -> the provider's instance, the session's own or the shared
                one call per question, one stage (a drawing, its JSON) per (question, stage, version)
the walk        reads them, with the viewer's values beside them in the same snapshot
```

- **`FetchSnapshot` is total over what a render reads**: there is no default to fall back on, so a
  path that reads a fetch cannot be handed nothing. Deciding the set is code that is not the walk,
  so the two could drift; `FetchDriftSuite` renders a chart in every position against exactly the
  decided set.
- **The values ride inside it**, so a read resolved for one viewer cannot be looked up in answers
  fetched for another.
- **A moved answer is its key's change** (`SourceKey.Fetch`), and takes the path every source takes.
  An answer starts the ticks: it says how long it holds (`Holds`), `Rolls` remembers the first end for each key, and one fiber
  hands the keys due to `Snapshots.rolled`. A key no decision reads is logged at once; one a decision
  reads is fetched first, if an open page shows a reader of it, and logged with its answer. A
  session's own provider hands its keys to that page alone (`PageActions.rolled`): a step of it, logged
  in its own log.
- **The version is the caching policy, and the provider's.** A bucket works as one because the past
  is immutable. The answer cache is history's own; a drawing is a function of an answer, so it is
  kept by version with no expiry.
- **A fetch and a drawing run on fibers of their own** (`SharedCache`), so a page abandoned halfway
  cancels only itself. Each is bounded, and a failure is remembered briefly instead of retried by
  every render. It is its chart's error (a label, or `error` in the JSON), never the page's.
- **A chart is no candidate on a state tick**: a fetch slot has no entity to contribute, by its
  shape (`SlotShape`), or a sensor moving every second would fetch its own history every second.

**Why resolving first is legal**, which nothing else states. Gathering what a render needs and
awaiting it is the wrong shape when one input can depend on another. It works here for three
reasons that have to stay true:

- the fetches are found before the render, from the index;
- a set's candidates are static and its conditions read a snapshot already in hand, or go in rounds
  (§1a);
- nothing lets a node's input depend on a value produced DURING the walk. **Anything that lets one
  node read another's computed value must declare the edge**, or this stops being correct, silently.

### A node variable, from press to paint

A node declares it, a descendant reads it, a viewer's choice is kept per session, by declarer (ADR
0033), in the part of the island that declares it. It arrives as a press of a declared `SetVar`, as `v.<declarer>.<name>` on a URL (a page load,
or Back), or in what a reconnect carries, and passes one check, `Renderer.refusals`: every reader
in the declaring island must be able to take it, and read only what the dashboard already shows. The BUILD checks only
what the dashboard declares; a viewer's value is untrusted, and the write is where it is stopped.

`PagePart.values` is what everything reads: a choice, over the value the document opened at, over
the declared one. What the parts around it hold, of the variables it reads, goes over those
(`PagePart.within`): each step takes the parts outermost first, so a part always sees the new value. A write reaches the readers this viewer is shown and the picks it decides, as any
key does, and then commits as `_var_<declarer>__<name>`, which the URL mirror follows (ADR 0005).
The committed signals are seeded by the page's shell, total over the declarations, and an opening
commits those that moved after the number the page echoes, or all of them where it cannot tell.

---

## 6a. The document path

A page open shares nothing with §6 and consults no cache. The walk runs on a blocking thread whose
writes ARE the response body, so the browser has the `<head>` before the body is rendered, and no
copy of the page exists on this machine.

```
Pages.renderPage     fs2.io.readOutputStream(8 kB) -> the response body
  IO.blocking          BufferedWriter(8 kB) over OutputStreamWriter -> Sink.Streaming
    PageShell.pageInto    head (links only) + banners         // the page's fetches were started before the
                                                // response and are awaited after this flush
      Renderer.renderPageInto  the root's page card, an open popup walked in as its case;
                               in its hole (`Renderer.inHole`), the next part's the same way
    PageShell.pageInto    scripts, the initial values, fhScroll
```

- **`Sink` IS the writer the whole document goes through**: a region is a writer hole, and so are the
  two holes on a card's root (`{{{cellClasses}}}`, `{{{cell}}}`, ADR 0008). The walk keeps nothing of
  what it wrote; `SinkStreamingSuite` holds that the peak is one node.
- **The `BufferedWriter` is not decoration**: the walk writes thousands of small pieces, and the
  encoder under it buffers bytes, not calls. It saves about 730 kB of garbage a page.
- **`readOutputStream` is a pipe with two blocking sides**, so a suite that fetches a document runs on
  the real clock, never under `TestControl` (ADR 0009).
- **Each node's signal seed is precomputed as text around value holes** (`Datastar.SignalSeed`);
  building it as JSON per node was half of a page's allocation.

**Two memory targets, and a change should say which it is for**: the peak held per open page, which
streaming settled, and the garbage per page, which is the walk itself (transforms, contexts, slot
resolution) and drives GC on a Pi. Measure the walk (`RenderBench.pageWalkStream`), not a page open
through fs2, whose error is wider than the differences; and compare two arms run back to back, since
allocation drifts about 2.6 % between runs.

---

## 7. Where each box lives

Paths are under `src/main/scala/fh/view/` of `modules/fh-dashboard-view`, or of `modules/fh-ha` for
what knows no dashboard: `runtime/homeassistant/`, `fetch/`, `history/`, `telemetry/` (but
`Diagnostics`), `model/{ValueExpr,Reading,CallDecl,IdKind,Ids,VarValue}`,
`runtime/decide/{Cel,Evaluator,Steps,SourceKey,SourceLog,VarKey}` and `FHError`. `modules/fh-pkl`
holds the part of `build/` that takes a home and a `.pkl` entry to JSON: the dump
(`RegistryDump`, `PklDump`, `DumpPackage`, `DumpDiff`, `HassVocabulary`), the packages and pins
(`LibPackage`, `PackageRef`, `Pins`, `PklCache`, `SystemPkl`) and the evaluation (`PklBuild`,
`SourceEval`, `SiteEvalCache`, `BuildError`, `CardPlaces`, `CardEdits`, `CardCall`, `CardCatalogue`, `NewCard`, `PklDraft`, `PklLspProject`).
`modules/fh-server` is the add-on around the dashboard: `runtime/ServerApp`, the editor in
`runtime/editor/` (`EditorProvider`, which serves the preview, `Preview`, and the language server at the address `runtime/Mounts` (in `fh-dashboard-view`) gives it, `EditorRoutes`, `Draft`, `LspBridge`, `LanguageServer`), the add-on's own site beside the workspace's
(`build/AdminSite`; `runtime/AdminPages`, which site a request is for; `Server.beside`; ADR 0037),
`auth/{AuthRoutes,HaOAuth,LoginTickets,BearerUsers,UserCalls}`, and the suites of that wiring
(`TestServer`); those of the dashboard's own server are beside it, on `TestDashboard`.

| Box | Code |
|---|---|
| a route's own auth rule | `auth/AuthGate.scala` · `Requirement` (`FromSite`, a page or one island, `model/Access.scala` · `Shown`; `FromAccess`, with `Requirement.Admin = FromAccess(Access.Admin)` — a public route is simply not wrapped), `accessFor`, `saySo`/`orLogIn`, `handleRequirement`, `loginRedirect`, `safeNext`; declared at each route in `runtime/http/Server.scala`, and once for all of `runtime/http/AdminRoutes.scala` |
| one rule over a whole surface | `auth/AuthGate.scala` · `require`; used by `runtime/editor/EditorRoutes.scala` and `runtime/http/AdminRoutes.scala` (both admin); `runtime/Mounts.scala` asks each provider's own |
| a stream that stops being allowed | `auth/AuthGate.scala` · `handleStream`; `auth/AuthSessions.scala` · `watch` |
| what an action may touch | `model/Permission.scala` · `callOf` (the calls the dashboard declares, ADR 0023); `runtime/http/PageActions.scala` · `tapCall`, `placedAt` (the node places the call now), `actionRefused` |
| the slug inside an action URL | `runtime/render/Renderer.scala` · `buildPlan` over `Dashboard.structuralVars` (`{{dashboardSlug}}`); `build/DashboardBuild.scala` · `decode`'s `slug`, applied before validation |
| which islands there are, and which stands in which | `lib/components/islands.pkl` · `every`, `holeOf` (the walk), `lib/site.pkl` (the wire); `model/SitePaths.scala` · `from`, which refuses a circle; `build/PlacedIslands.scala`, what one owes the site (ids apart on its pages, links to pages there are) |
| what keeps two islands' ids apart | `model/Dashboard.scala` · `withOwnIds`, `idPrefix` |
| what an open popup blocks | `src/js/modal.ts`; the cells beside a hole, `runtime/render/Renderer.scala` · `besideHole` |
| which islands a path shows | `model/SitePaths.scala` · `at`, `all`; `model/PagePath.scala`; what of it is served, `runtime/session/LiveSite.scala` · `Served`; what an island reads of it, `model/Dashboard.scala` · `PathKey` (`page_path`), beside who is looking, `ViewerKey` (read by an access rule as a condition, `model/Access.scala` in `fh-ha` · `admits`), both set by `runtime/session/Sessions.scala` · `PagePart.values` |
| who a request is | `auth/AuthGate.scala` · `Identity`, `of` (ingress ▸ cookie ▸ bearer), `bearerUser`; `auth/Ingress.scala` · `userIdOf`, `IngressUsers.cached`; `auth/BearerUsers.scala` · `cached`; `auth/AuthSessions.scala` · `cookieOf` |
| logged-in people, and cutting a live stream | `auth/AuthSessions.scala` · `AuthSessions` (a `SignallingRef`), `watch`, `SessionStore` (`.fh/sessions.json`) |
| the login flow | `auth/HaOAuth.scala` · `authorizeUri`, `exchange`, `refresh`, `revoke`; `auth/AuthRoutes.scala` |
| HA disowning a session | `runtime/ServerApp.scala` · `revalidateOnce` (one sweep) and `revalidateSessions` (immediate, then every 5 min); `auth/AuthSessions.scala` · `stale`, `renew`, `remove` |
| which rule a dashboard carries | `model/Access.scala` · `Access.permits`; `build/Site.scala` · `decode` folds the site default; `model/Dashboard.scala` · `Validated.access`; `runtime/session/LiveSite.scala` · `LiveSite.admits`, `permissionFor`, `rulesOf` |
| feed → store | `runtime/homeassistant/HaFeed.scala` · `pump`, `runConnection` |
| store + frames topic | `runtime/homeassistant/StateStore.scala` · `update`, `frames`, `Frame`, `StateChange` (`Moved`, `Removed`) |
| the source logs, each numbered by its owner | `runtime/decide/SourceLog.scala` · `written`, `since`; the store's in `runtime/homeassistant/StateStore.scala` · `StoreState.log`, a session's in `runtime/session/Sessions.scala` · `SessionState.log`, `own`, `ownEvent`; the pair a cursor carries, `Reached` |
| the source index | `runtime/decide/SourceKey.scala` · `SourceKey`, `Field`; `runtime/decide/SourceIndex.scala` · `Readers`, `SourceIndex`; built in `runtime/render/Renderer.scala` · `sourceIndex`; the reads it is built from, `model/ValueExpr.scala` · `fields`, `model/Dashboard.scala` · `BoundSlot.liveFields` |
| what the store logs | `runtime/homeassistant/StateStore.scala` · `StoreState.watched`, `Watched`, `StateStore.moved`, `watch`, `unwatch`; registered by `runtime/session/Snapshots.scala` · `stepFor` |
| per-slug step | `runtime/session/Snapshots.scala` · `stepFor`; `runtime/http/Server.scala` · `dashboardSteps`; `runtime/render/Renderer.scala` · `step`, `reads`; `runtime/decide/MemberGraph.scala` · `derive` |
| per-slug live state | `runtime/session/LiveSite.scala` · `RendererState` (`Ready`/`Failed`) in `LiveSlug.renderer`; `runtime/ServerApp.scala` · `reloadSite` sets every slug's state on re-eval |
| which slugs exist, where each came from, and which is `/` | `runtime/session/LiveSite.scala` · `LiveSite` (`applySite`/`hold`/`installPushed`/`defaultPath`), the pure `planSite`, `Origin`; `model/SitePaths.scala` · `of`; `runtime/ServerApp.scala` · `reloadSite` evaluates and reports |
| the doorbell | `runtime/session/LiveSite.scala` · `LiveSlug.doorbell` |
| a page's parts, and its one head | `runtime/session/LiveSite.scala` · `pageOf`, `LivePage`; `runtime/render/PageHead.scala` |
| a session's pull | `runtime/session/SessionSteps.scala` · `pull`, `owed`, `changed`; `runtime/render/Renderer.scala` · `owedBy` (keys → what is on this screen); `runtime/render/Patches.scala` · `resume`; `runtime/decide/MemberGraph.scala` · `steps` |
| how far a client has come | `runtime/session/Sessions.scala` · `PagePart.position` / `sent` |
| what a reconnect lost | `runtime/session/Opening.scala` · `of`; `runtime/render/Patches.scala` · `resume`'s `lost` |
| the two render forms | `runtime/render/Renderer.scala` · `resolvePlanned` (once per paint), `patchOf` (a leaf's patch form from its `ByteValues`); `runtime/render/NodePaint.scala` · `SlotForm`, `NodePlan`, `NodeContext`, `CellPaint` (the card root's holes); `runtime/render/Templates.scala` · `run` |
| a signal's name, and a node's inputs | `runtime/render/Renderer.scala` · `signalName`, `isSignalSlot`, `signalsOf` |
| what one send holds, and its order | `runtime/render/Send.scala` · `Send`; the signals owed, `runtime/render/Patches.scala` · `signalsOwed`; `runtime/render/Datastar.scala` · `signalsJson`, `signalsAttr`, `binding` |
| what the page and the server tell each other | `runtime/http/PageWire.scala` (signal names, the cursor, what a request carries) |
| SSE stream | `runtime/http/Server.scala` · `sseStream` (the merged per-session `Stream[IO, SseFrame]`), served by `Ok(...)` through `SseFrame.frameStreamEncoder` |
| the wire bytes | `runtime/render/Datastar.scala` · `SseFrame` (encoded at construction), `SseFrame.frameStreamEncoder` (frames → entity body, `text/event-stream`); `runtime/render/Send.scala` · `frames` (merge adjacent morphs, then render) |
| opening paint | `runtime/session/SessionSteps.scala` · `openingPatches` |
| sessions + session actions | `runtime/session/Sessions.scala`; `runtime/http/PageActions.scala` · `withSession`, `inSession`; `runtime/session/SessionSteps.scala` · `fromHistory`, `choose` (one choice over all the parts), `commitVars` (a variable's change, into the session's own log and then a pull) |
| a document establishes a session | `runtime/http/Pages.scala` · `pageResponse`; `runtime/http/Server.scala` · `adoptOrMint`; `runtime/session/Sessions.scala` · `Session.adopt` |
| a session's lifetime | `runtime/session/Sessions.scala` · `Tenure`, `Session.release`/`relinquish`/`supersede`, `Sessions.reapAfter`; `runtime/http/Server.scala` · `retire`, `AdoptionWindow`, `LingerWindow` |
| a tab handing over its session | `src/js/shell.ts` · `fhConn` (`sessionStorage`); `runtime/http/PageWire.scala` · `prevConnOf`; `runtime/http/Server.scala` · `retire` |
| the theme's links and theme-color, swapped in place | `src/js/shell.ts` · `fhHead` (links marked `data-fh-head` after the `fh-sheets` meta, the site's own last; a new sheet added before the old ones go); `runtime/http/PageShell.scala` · `headCall`, in every `patchHash` patch |
| the site's one stylesheet and one script | `runtime/render/SiteFiles.scala` (every served island's cards, a pair per theme, the last versions kept); `runtime/session/LiveSite.scala` · `filesFor`, `file`; served at `/assets/site-<hash>.css` and `.js` |
| a navigation's head, only what changed | `runtime/http/PageShell.scala` · `head` over `SessionState.head`; its elements ride in the landing (`runtime/render/Patches.scala` · `landing`); `runtime/render/PageHead.scala` |
| a card's or a theme's script, run once per page | `src/js/shell.ts` · `fhScripts` (each setup returns its undo), called by the site's script file; `runtime/render/SiteFiles.scala` · `scriptSet` |
| scroll across a document load | `src/js/shell.ts` · `fhScroll` (`sessionStorage`, keyed by the page's path), inlined via `runtime/http/PageShell.scala` · `ShellScript` |
| the colour a phone paints its own chrome | `runtime/render/Renderer.scala` · `themeColorTags`; `resources/pwa/manifest.webmanifest` for a cold launch |
| a press vibrating the phone | `src/js/shell.ts` · `haptic`, on every `datastar-fetch` `started` but the stream's and Back's, and in `fhNavigate`; `fhPressed` for a tap the browser runs alone; `fhDragged` as a slider's drag starts |
| a tap made before Datastar has run | `src/js/shell.ts` · `early`, made again on `datastar-ready` |
| a document on its way out | `src/js/shell.ts` · the `pagehide` listener → `fh-leaving`; `lib/core/css.pkl` hides `.fh-offline` under it, so the page being left cannot show an outage |
| the last copy of a page, while the server cannot be reached (ADR 0014) | `src/js/sw.ts` · `page`, `store`, `revived`; `src/js/shell.ts` · `fhReload`, which tells it of an ordered one; `lib/core/shell.pkl` · `stored`, `storedAt` for the banner |
| a stylesheet the first paint does not need | `model/Dashboard.scala` · `Theme.deferredStylesheets`; `runtime/http/PageShell.scala` · `pageInto`'s `rel=preload` + `<noscript>` pair |
| the actual rendering | `runtime/render/Renderer.scala` · `renderHost` |
| the document render | `runtime/render/Renderer.scala` · `renderPageInto`, `renderBodyTraced`, `tracedInto`; `runtime/render/Sink.scala` (`Streaming` for a page, `Buffer` for a patch); `runtime/http/Pages.scala` · `renderPage`; `runtime/http/PageShell.scala` · `pageInto` |
| what a page open COST | `telemetry/Telemetry.scala` (no-op unless an OTLP endpoint is configured), `telemetry/Logging.scala`, `telemetry/Meters.scala`; `runtime/http/Pages.scala` · the `dashboard.page.walk` span, `runtime/http/Server.scala` · `dashboard.stream.open`. The walk outlives the handler, so its span starts inside the body and is re-parented: one wrapped round `renderPage` would miss the render |
| what a patch's HTML is rendered from | `runtime/render/Renderer.scala` · `renderPatch`, `valuesOf`, `pickedCase` |
| what a count, a `present()` or a `first()` reads | `runtime/decide/AggregateGraph.scala` · `derive`; `runtime/decide/Evaluator.scala` · `Aggregate`, `Lookup.aggregate`; a session's, `runtime/decide/Shared.scala` · `aggregate` |
| the member graph | `runtime/decide/MemberGraph.scala` · `Member`, `reach`, `readersByKey`, `derive`, `membersOf`, `setsIn`, `setContainer`; what a set logs and what a pull does with it, `runtime/decide/SetChanges.scala` |
| what a snapshot decides, once | `runtime/decide/Shared.scala` · `Shared`, `Shared.viewing` (a session's step: `Viewer`, over its `SessionDecisions`), `Kept`, `Changes`, `Scope`, `Decided` (`Dense`, `Version`, `held`), `Viewing`; `runtime/render/Renderer.scala` · `decide`, `advance`, `viewer`, `owns`, `gateHolds`; `runtime/session/Snapshots.scala` · `snapshot` |
| what a render reads before its walk | `runtime/render/Renderer.scala` · `fetchesForPage`, `readsForPull`, `presentAt`, `setAsks`; `model/Dashboard.scala` · `Component.fetching`, `Fetching` |
| what a provider is asked, by whom and for how long | `fetch/Provider.scala`, what is declared; `history/HistoryProvider.scala`, the shared one; `fetch/Instance.scala` · `shared`, `whileShown`; `runtime/http/Server.scala` · `fetchesFor`; `runtime/session/Snapshots.scala` · `answerFor`, `shows`; the editor's, `runtime/editor/EditorProvider.scala`, and what it does at a press, `runtime/editor/EditorCommands.scala` |
| which branch is showing, and to whom | `runtime/decide/PickGraph.scala` · `cases`, `decide`, `chosen`, `visibleNode`, `visibleContainer`, `shownCases`, `pageRoot` |
| node variables: who sees which, and what a write reaches | `runtime/decide/VarGraph.scala` · `VarGraph` (`env`, `readersOf`, `panelsSelectedBy`, `committed`, `initialTransforms`); those of the islands around: `build/PlacedIslands.scala` · `seeing`, `model/Dashboard.scala` · `around`, `scopeInside`; `runtime/decide/VarKey.scala` · `VarKey` (every wire spelling); `runtime/session/SessionSteps.scala` · `setVar`, `adoptCarriedVars`; `runtime/render/Renderer.scala` · `refusals`, `initialValuesFor`; `lib/core/variable.pkl` · `Variable` (the template half), `Declaration` |
| evaluating any reading: a slot, a guard, an activation condition, an order term, a CEL input | `runtime/decide/Evaluator.scala` · `compile`, `holds`, `inputs`, `Keys` (an ordering's keys, read once per member per sort); `runtime/decide/Steps.scala` (each simple step); the language is ADR 0035 |

## 8. Known open questions

Live list: delete an entry when it is answered, and say where the answer landed. What was measured
and declined is in [`experiments.md`](experiments.md).

- **What an extra client on a tick costs.** 70 µs and 117 kB each, against 262 µs for the first
  (`resumeSignalsFanout` against `resumeSignals`), and most of it is unprofiled: the log read and the
  narrowing to a screen. Encoding the frame is about 5 % of it, so sharing the encoded frame is not
  the target ([`experiments.md`](experiments.md), "A tick's signal frame, built once for every
  session").

- **Should the walk resolve fetches itself, asynchronously?** Possible, and not needed: the walk
  reaches every chart within ~1 ms, so what serialises is drawing (above) and HA's recorder. If
  built, do it in our `Sink`, not with mustache.java's `Callable` support: a region writes its
  children straight into the sink, which latched output would bypass. A fetch hole hands the sink a
  deferred segment, evaluated in order.

- **A bulk move in an ordered set is not the fewest moves.** When many touched members cross few that
  stood still, each touched one moves: 64 of 200 lights dropping below one sends 64 leaves and 64
  places (`BulkFoldBench`'s `cross`). The more-than-half rule caps it at a fill. The fix, when
  wanted: run `longestRun` over the stretch of the list the moved ones crossed, untouched included,
  and log the untouched ones it moves.

- **Ordering across sessions is assumed, not tested.** Nothing depends on sessions agreeing on a
  position; no suite says so.

- **One generic decide path for the four decision kinds?** Sets, picks, gates and aggregates share
  `Dense`, `Kept` and `mine` already. A generic method needs about seven parameters, more than it
  removes. Worth asking again when a fifth kind arrives.

- **A morph-only client profile**
  ([#133](https://github.com/perok/functional-home-assistant/issues/133)): ADR 0017's plain form is
  reachable behind one predicate, and nothing exposes it.
