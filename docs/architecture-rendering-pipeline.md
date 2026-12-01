# fh-datastar-view — the rendering pipeline

How a Home Assistant state change becomes bytes in a browser: what runs **once per slug** (shared,
whatever the viewer count) and what runs **once per connection** (because only that connection knows
what its viewer has selected).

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

## 1. End to end

```mermaid
flowchart TB
  HA["Home Assistant · WebSocket<br/>subscribe_entities entity_ids<br/>ONLY what the dashboards read"]

  subgraph GLOBAL["GLOBAL — exactly one per process, for ALL dashboards"]
    direction TB
    PUMP["HaFeed.pump<br/>ONE HA WebSocket, one subscribe_entities<br/>re-opened when the wanted set moves<br/>one HA frame = one fs2 chunk"]
    STORE["StateStore.update<br/>ONE store for every dashboard<br/>ONE Ref.modify per frame<br/>version++ only if content really moved<br/>each moved entity stamped with it"]
    CH["frames topic · Frame(changes, state)<br/>a subscriber starts from the current state<br/>unbounded — the feed must never backpressure"]
  end

  subgraph SHARED["PER SLUG — one recorder fiber each, however many viewers"]
    direction TB
    SYNC["Renderer.advance<br/>the next version's Shared: the last one's<br/>decisions minus what the frame DIRTIES<br/>a value folded over the stream, before the gate:<br/>it tracks the stream, not who is watching"]
    PLAN["Patches.plan, in one decide run<br/>WHAT this frame touches:<br/>staticIds (members included) · sets · flips<br/>a dirty decision is made only if shown"]
    REC["Patches.record<br/>writes the CHANGELOG and nothing else<br/>NO RENDERING, no content, no patches<br/>membership and flips from the two Shareds"]
    BELL["doorbell · SignallingRef of (covered version, rings)<br/>rings only when the frame logged anything or a swap<br/>discrete coalesces: rings landing while a<br/>session renders collapse into one pull"]
  end

  subgraph CLIENT["PER CLIENT — one SSE stream per browser tab"]
    direction TB
    OPEN["openingPatches<br/>resume ▸ repaint ▸ reload<br/>narrowest that is still correct"]
    BEAT["keepAlive · every 25s<br/>a comment, or the CURSOR when position moved<br/>since this stream last said so"]
    PULL["Server.pull<br/>Patches.resume from position + 1<br/>ALL RENDERING HAPPENS HERE, in the PATCH form:<br/>a signal slot's value is NOT in these bytes<br/>against THIS session's holds, popups and values"]
    SIGS["Patches.signalFrame<br/>ONE datastar-patch-signals for the batch<br/>the candidates' signal slots, diffed<br/>against this session's record, their CEL<br/>reading the batch's pre-read fetches<br/>— the CURSOR merges into it when no<br/>element patch separates them"]
    APPL["Patches.applied<br/>forget the hosts it re-supplied,<br/>claim what its bytes placed<br/>AND what the frame set"]
    MERGE["the session's owner: one step at a time<br/>(opening, pulls, writes, repaints, keepAlive)<br/>into the stream's Outlet IN STEP ORDER<br/>▸ merged with haDown"]
    SSE["SSE bytes to the browser<br/>Datastar morphs the DOM<br/>…and re-evaluates the bound elements"]
  end

  subgraph FETCHES["GLOBAL — the fetch side, one for every dashboard"]
    direction TB
    QS["FetchSnapshot.resolve<br/>every fetch a render reads, resolved BEFORE the walk<br/>at THIS viewer's node-variable values<br/>a moved version does not wake a node yet (§8)"]
    RES["FetchResolver · stage cache<br/>(question, stage, version) → SVG or JSON<br/>one drawing per version, for every viewer"]
    HIST["History · series cache<br/>(identity, entity, window, bucket)<br/>one fetch per bucket, single-flight,<br/>a failure remembered 30 s"]
    CHART["ChartRenderer<br/>ECharts SSR in a GraalJS isolate<br/>one context behind a Mutex (ADR 0032)"]
  end

  GATE["AuthGate — a route (or route GROUP) declares its Requirement (ADR 0023)<br/>one rule per dashboard; the CALLER picks the refusal (orLogIn on a page, plain elsewhere)<br/>handleStream also cuts a running stream when the rule stops holding<br/>a call is admitted by its declared id, and only on a node that places it"]
  VAR["node variable (ADR 0033)<br/>a declared SetVar call, POST call/&lt;slug&gt;/&lt;callId&gt;?node= · or v. on the page URL<br/>· or Back/Forward, POST history/&lt;slug&gt; + the page query (ADR 0005)<br/>ONE check, Renderer.refusals: every reader parses,<br/>and reads only an entity this dashboard shows<br/>a tab press and a popup's open are one: each moves the pick it decides<br/>a popup's close is Back<br/>a conn this process has forgotten is REFUSED, said so; only the stream rebuilds it; Back on one, or on a page an edit replaced, reloads at its URL (ADR 0024)<br/>re-renders the readers this viewer is shown, commits LAST"]
  SESS["Sessions registry<br/>conn maps to slug + one SessionState its owner moves:<br/>holds (what this DOM has: byte-slot values, signals,<br/>each host's shown roots in order),<br/>position, told, kept (holds after each recent batch), vars (this viewer's choices),<br/>initialValues (where the document opened a variable)<br/>+ a backlog for a client with no stream"]
  LOG[("FragmentLog per slug — the CHANGELOG<br/>Ix -&gt; version: a node, a host, an arriving key, each at its clause's place<br/>where to look, never what a client has")]

  HA --> PUMP --> STORE --> CH --> SYNC --> PLAN --> REC --> BELL
  BELL --> PULL --> SIGS --> APPL --> MERGE --> SSE
  OPEN --> MERGE
  BEAT --> MERGE
  REC -.->|writes| LOG
  PULL <-.->|since position| LOG
  OPEN <-.->|since cursor| LOG
  APPL <-.->|holds| SESS
  GATE --> OPEN
  GATE -.->|untilRevoked: a logout or an HA revocation sends _reload,<br/>then the merge ends the stream — a goodbye, not a cut| SSE
  SESS -->|a write's frames, or the backlog on attach| MERGE
  SESS -.->|watching: each session's values, worth recording| PLAN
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
  class SYNC,PLAN,REC,BELL shared
  class OPEN,PULL,SIGS,APPL,MERGE,SSE,BEAT client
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

**Nothing is pushed.** A frame is recorded once per slug; every byte is produced by the session that
will receive it, from the same `Patches.resume` a reconnect runs. A live tick is a resume from
`position + 1` — one mechanism, not two — which is why there is no audience tag on a patch and no
per-client filter at the wire edge: a patch exists only because the session that will send it asked
for it, against its own values and its own record of its own DOM.

The recorder is **one fiber per slug** (`Server.publisherFor`), re-armed by `switchMap` on every
renderer swap. A swap installs a fresh log, stamped with the new renderer, before the renderer
itself (`LiveSlug.install`), so cursors issued against the old renderer cannot be resumed and the
old recorder, still running a moment longer, finds a log that is not its own and leaves it alone.

**Three scopes, not two.** Getting these confused is the easiest mistake to make here:

| Scope | One per | What lives there |
|---|---|---|
| Global | process | the HA WebSocket, `HaFeed`, **the `StateStore`**, the `frames` topic, the `Sessions` registry, the `AuthSessions` registry (a different fact — `Sessions` is keyed by `conn` and is a TAB, `AuthSessions` is keyed by a cookie and is a PERSON), and the fetch side: `FetchResolver` with its stage cache, `History` with its series cache, the one `ChartRenderer` |
| Per slug | dashboard | the recorder fiber, the `RendererState` (in a `SignallingRef`: `Ready(renderer)` or `Failed(message)`, hot-swapped on edit) **and, when ready, the renderer and the member graph inside it**, the recorder's `Shared` (held in its fold, reset per renderer) and the renderer's `Decided` (the two newest versions' `Shared`, which every viewer reads), the `FragmentLog`, the doorbell, the `RenderCache` |
| Per connection | browser tab | the `Session` — normally created by the DOCUMENT and adopted by the stream, but MINTED by a stream that names a `conn` this process does not have (a tap naming one is refused, ADR 0024), empty (slug, and a `SessionState`: `holds` (keyed by `Ix`; a set or pick host's entry also lists the `Ix` of each root it shows, in the order sent, which a pull plans the host against)/`position`/`told` — what THIS client's DOM has, how far it has been served, and the newest cursor put on its wire, `(version, batch)`, which is the most it can echo back — `kept`, what `holds` was after each recent batch, by number, for a batch lost in flight to resume over (ADR 0011), and that viewer's node-variable choices, `vars`, over where its document opened them, `initialValues`), the SSE stream and its `Outlet`. ONE OWNER fiber per session moves the state: a pull, a selection write, the opening, a repaint and the keepalive are each a step (`Session.run`), run one at a time, and a step's frames reach the outlet in the order the steps ran — returned to separate branches of a merge, a pull made after a write could reach the client before it. A step that raises keeps nothing and sends nothing. The owner lives on the server's supervisor and ends when the session is reaped (a supervisor holds a fiber until it completes, and an owner waiting on its inbox never does); a step asked of it after that is refused (`Session.ended`). The recorder's `Sessions.watching` reads the last state a step left, except that a step `reveal`s the values it moves to before it reads the store |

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
| **Index** | renderer | the validated tree | everything the tree alone decides: ids, parents and each node's fetching slots with the `valueWhile` each waits for (`Renderer`'s `Index`, one for the body and one per popup, a choice's every case included, each node with the container holding it; `Component.fetching`), which nodes an entity wakes, every member a candidate can be in each clause with its nodes and fetches (`MemberGraph`, `Member.fetching`), the sets inside each clause (`MemberGraph.setsIn`), each choice's pick and its cases' node ids (`PickGraph`), node variables and their readers (`VarGraph`), and each node's plan, built on first paint and kept (`nodePlans`) |
| **Decisions** | state version | the entity states, and the answers to the fetches a decision reads | what they decide, in that version's `Shared`: which members a set holds and in which clause (`MemberGraph.membersOf`, `memberAt`; a set reading a variable, at the viewer's values), which case a pick over state shows, its `by` read once (`PickGraph.decideByState`), and whether each `valueWhile` holds. Each is carried from the version before unless the frame between DIRTIED it (an edge in the index, read off the expression that decides it), or made on demand by the first reader that reaches it; every viewer of one version shares them. What reads a variable is the exception: it is made at the viewer's values (`Shared.viewing`) and kept per values (`Shared.branchAt` for a pick, `Shared.setAt` for a set's members and order and `Shared.holdsAt` for a `valueWhile`, at the values in scope at the set's or slot's node; `ByValues`), so viewers on equal values share one, a dirtying drops every value's at once, and a carry drops the values no live session holds. A pick has one of three levels, found once per renderer from what its `by` reads: state alone (`PickGraph.statePicks`, `decideByState`, shared), computing over a variable, alone or with state (`viewerPicks`, `decideByViewer`, kept per values through the same dirty rule as a state pick, so a viewer pick reading no entity is never dirtied), or the plain variable (`varPicks`, not kept: a lookup of the viewer's value, `decideByVariable`). Beside them, a node's signal values (`Shared.signals`), made by the first session's signal frame and never carried; a node reading a fetch is left out, since its answer is the viewer's (ten clients' signal tick: 341 to 213 µs, `RenderBench.resumeSignalsFanout`). A viewer's own part of a send is its `Viewing`: its slot answers (§6), beside the values its `Shared` is viewed at |

Three rules keep the layers apart, and building on them is how new work stays cheap:

- **Nothing after the index walks the tree.** A new static fact (what a node asks, what a slot
  is gated on) belongs in the index, keyed by node id, so a render pays for the nodes it reaches
  and not for the dashboard.
- **The recorder and the readers share one versioned cache.** The recorder folds the frames into
  a chain of `Shared`, each the last one's decisions minus what its frame dirtied
  (`Renderer.advance`); a reader takes its version's from `Decided` and fills in what it reaches.
  A reader reuses only a decision made at its own version, or carried to it; one it makes after
  the next version exists is offered on to it unless that frame dirtied it. `Decided` keeps the
  last two, and a late fill finds its successor there (the kept version carried from its own):
  no version refers to another, or a dead version promoted to the old generation would keep
  every later one alive through young collections.
- **Work happens only where a dirty mark meets something shown.** A dirty decision is made again
  only when a walk reaches it: a viewer's, a press, the debug route, or the recorder's for what
  some session shows. One nobody shows stays dirty and costs nothing. A plain tick dirties no
  decision and ends as a `touched` entry; a removal (`StateChange.Removed`) is a change like any
  other, so a decision that read the entity goes dirty.
- **A version decides each thing once**, and the pre-read, the walk, the render key and the
  paint agree because they ask the same `Shared`. A decision derived twice could come out
  differently between the pre-read and the walk, which is a fetch the walk needs and was not
  asked (§6). A new per-update decision joins `Shared`, with its dirty edges; it does not get a
  record of its own.
- **A decision that reads a fetch is made in rounds** (`Renderer.decide`): a walk that reaches
  one it lacks the answers for notes them, reads it as not shown, and walks again once they are
  answered in one batch. Siblings share a round, so the rounds are the nesting depth of such
  decisions, and a hidden one's fetch is never asked. Outside a run, such a decision raises.

`Decided` keeps the two newest versions: the recorder asks of a frame's "before" and "after" in
one run. An older version decides afresh, so a session behind its peers (§5) is correct and only unshared. A
viewer's open popup and a selected tab are its values of a variable, which its `Shared` is viewed
at; the case is a lookup of it.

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
  minify every inline CSS/JS piece  // build/Minifier: content-addressed on disk,
                                   // so only an unseen piece starts an engine,
                                   // closed after the batch (#153)
  per slug: one RendererState in a SignallingRef
      Ready(renderer) when it built, Failed(message) when it did not
      // hot-swapped on edit; a failed dashboard is watched, serves an
      // error page, and rebuilds live when the source is fixed
  per slug: one FragmentLog with a fresh id and its renderer's stamp, in a Ref,
      reaching no cursor until the recorder's first frame seeds it, and one doorbell
create ONE Sessions registry, and ONE LiveSite holding all of the above
  // plus, per slug, what it evaluated to and whether the entrypoint owns it
recorders follow the registry     // sharedPatchPublishers reconciles toAdd/
                                   // toCancel against LiveSite.changes
  // a recorder STARTS IMMEDIATELY, and runs whether or not a browser connects
```

### Membership moves while it runs

The slug set is not fixed at boot, and the registry write IS the recorder's
lifecycle — there is no second path that could disagree:

```mermaid
flowchart LR
  EDIT["a *.pkl changed<br/>(the entrypoint, an import,<br/>or a file APPEARING —<br/>the dir is watched too)"] --> RE
  DUMP["dump swapped in<br/>DumpRefresh"] --> RE
  RE["ServerApp.reloadSite<br/>re-evaluate the ONE entrypoint;<br/>validate only a slug that decodes<br/>unlike what it serves"] --> DIFF{"LiveSite.applySite<br/>per slug, vs the content<br/>recorded beside it"}
  DIFF -->|unchanged| NOOP["do nothing<br/>— a write would rotate the log<br/>and repaint every viewer"]
  DIFF -->|new or changed| INS["install<br/>origin = FromSite(content)"]
  DIFF -->|"gone, and the site's<br/>to reclaim"| RM["remove"]
  INS --> REG[("LiveSite<br/>SignallingRef of<br/>slug -> LiveSlug + Origin")]
  RM --> REG
  PUSH["POST /system/push/:slug<br/>no source at all"] --> PSH["installPushed<br/>origin = Pushed"]
  PSH --> REG
  REG -->|discrete| RECON["sharedPatchPublishers<br/>toAdd / toCancel"]
  RECON -->|toAdd| START["start that slug's recorder"]
  RECON -->|toCancel| STOP["cancel it"]
  REG -->|discrete| NARROW["ServerApp.narrowFeed<br/>union of watchedEntities"]
  NARROW --> RESUB["HaFeed re-subscribes<br/>switchMap, new entity_ids"]

  classDef ok fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef store fill:#fef3c7,stroke:#b45309,color:#0f172a
  class NOOP,START,STOP ok
  class REG store
```

Four properties worth stating, because each is silent when broken:

- **Installing a slug IS starting its recorder**, and removing one IS stopping
  it. A removed slug cannot leave a fiber diffing every state batch forever.
- **Removal only ever reclaims a slug the ENTRYPOINT dropped**: every live slug
  records its `Origin`, so a pushed one (ADR 0010) cannot be in the removal set —
  it is not the entrypoint's to drop, and no second copy of the membership has to
  be kept in step to know that.
- **An unchanged dashboard is not re-installed.** The watcher fires on anything
  in the workspace; writing a `Ready` state anyway emits on the slug's
  `SignallingRef` and rotates its log identity, which repaints every open
  browser. The comparison is per slug, so one author's edit repaints one
  dashboard, and validates one: a slug that decodes equal to what it serves
  gets the served `Validated` back (`LiveSite.serving`, `DashboardBuild.decode`).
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
    changed error message the page must show. Non-HTML consumers see
    a failed slug as absent, exactly like an unknown one
  evaluate each variable's start from the store (once; never followed), under the
    `v.` choices: the render and its selections read both
  render the WHOLE page from the current snapshot
  mint conn; create Session{slug, vars, initialValues, holds, position} and its owner
  holds = the byte-slot values of every node this render painted   // what THIS client's DOM has
          + every seeded signal, structure's included (no values: it has no bytes
          of its own), so the first frame after a load sends only what moved
  told  = (this version, the next batch number) — the page renders a cursor into
          itself, so the document is the first announcement, and a reconnect is
          measured against it
  register it, and schedule a reap if no stream adopts it within AdoptionWindow
  embed in the page as Datastar signals: the cursor under `_cursor` (logId,
    storeVersion, batch, headHash, styleHash), conn, and haDown READ FROM `healthy` — not a hardcoded false,
    or a page loaded while HA is unreachable renders as healthy until the
    stream corrects it
  ...and conn again on the data-init URL, which is what the connect reads
  close the body with fhScroll(slug): re-apply this tab's saved scroll offset
    // LAST, so the body's full height is already laid out and the offset
    // lands before the first paint. A page holding a streaming fetch is not
    // bfcache-eligible, so crossing dashboards (a document load, ADR 0002)
    // has no browser mechanism to fall back on

GET /sse/dashboard/:slug/patch
  an UNKNOWN slug is a 404, decided on the stream's own single lookup:
    // not in the route — a route-side `renderers.get` and the stream's read
    // could disagree (a slug removed between them) and answer a 200 empty-body
    // SSE instead. Nothing is registered by the time the gate says no
    // (registration is bracketed to the stream body, which never runs).
  announce `conn` ONLY if this URL named none (a bookmarked SSE endpoint):
    the document seeds it, so echoing it back says nothing
  retire the session `?prev=` names, if any, unless a stream is HOLDING it
    // this tab's previous document, from sessionStorage. A reload mints a
    // fresh conn, so without this its predecessor sits in the registry for a
    // whole linger window, its values widening what every frame records.
    // Retiring is all that is wanted: the old holds describes a DOM that no
    // longer exists. The not-Held guard is for a DUPLICATED tab, which
    // inherits sessionStorage and would otherwise evict a live viewer
  adopt the session that URL's conn names (epoch++); mint one under the same id
    if it is gone — a reap, a bookmark, a restart: costs suppression, not correctness
  opening patches, narrowest that is still correct (`Opening.of`, a pure value):
      resume   if the cursor's logId matches, nothing structural moved, AND the
               cursor's batch is `told`'s, or one whose `holds` the session
               still keeps (`Kept`), which the resume then runs over — a client
               that never acknowledged what we claimed has `holds` we cannot
               answer from, but the batch it did apply left some we can
      repaint  if it does not, with its `RepaintReason` (logged at debug)
                                   // claims what it painted, same as the document:
                                   // one morph of the root, the open popup
                                   // a case of `popups` (Patches.repaint),
                                   // plus their signal values as a frame: a
                                   // seed whose text did not change is not
                                   // re-applied (ADR 0017)
      reload   if the document itself is stale, or the slug failed
    ...then position = WHAT THIS CONNECTION CAN PROVE IT SENT: the doorbell's
      covered version (read BEFORE the log) for a resume, since a resume can only answer
      for versions the changelog describes; the snapshot's version for a
      repaint, which painted all of it
  then stream: the outlet (pulls, writes, reloads, keepAlive — one step at a
    time, in step order; a pull waits for the outlet to drain, so versions
    landing while a slow client reads coalesce) ▸ merged with haDown
    // PULLS have no window to nest around: the doorbell hands a new watcher
    // its current value, and the pull USES it, so a frame recorded before this
    // stream existed still wakes it.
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

on disconnect
  release the session into a LINGER (Tenure.Lingering), but only if this stream
    still OWNS it — a displaced stream must not put the live one out to pasture
  it stays registered and recorded for, so a client back inside LingerWindow
    resumes against its own holds instead of paying for a repaint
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
StateStore.update(frame)                    // one Ref.modify for the whole frame
  version++ ONLY if some entity's content really moved
  publish Frame(changes, state) on `frames`  // a change is Moved or Removed;
                                             // only when something changed

every slug's recorder wakes                  // its stream began with the state
                                             // current when it subscribed: that
                                             // first frame records nothing, it
                                             // SEEDS the log (complete from the
                                             // version after it) and rings
  sessions.watching(slug)                     // each session's values, and
                                              // values revealed since its last step
  advance -> the next Shared: the previous one's decisions minus those the
      frame's changes DIRTY (an index lookup per change, no cascade: a decision
      reads states and answers, never another decision), on the frame's own
      states. BEFORE the gate: the chain tracks the state stream, so a frame
      nobody records still moves it and the next recorded frame diffs from
      where the stream really is. The values the watched sessions hold ride
      along: values none holds are dropped from what a decision kept per values.
      It makes nothing; a frame costs its CHANGES,
      not the size of the house
    NO SESSIONS -> record nothing at all, just mark the gap (log.skipped) and
      stop. A dashboard with no browser on it is the normal state of a home
      instance. Safe only because a document registers its session BEFORE
      reading the snapshot it renders from, which makes any version skipped
      one that document already contains
    visible = the cases on each watched viewer's screen: those its values pick
              (PickGraph.onScreen, one viewer at a time)
  plan    -> in ONE decide run over "before" and "after" (the previous and the
             next Shared): a decision shown in either is made there, dirty or
             never made; one nobody shows is not reached, so its fetch is not
             asked
             staticIds (members included — they are in the reverse index),
             sets (which to ask about PRESENCE/ORDER: those a change dirties,
             under a shown root, a nested one only under an owner present on
             both sides), kept where their keys moved. A stable set looks only
             at the changed entities, so a frame that ticks one member costs
             that member
             flips
  record  -> the changelog, and nothing else:
      static         -> node -> version    // members are in here: they are in
                                           // the reverse index like any node
      sets, flips    -> the host -> version, and each arriving key's root
                        (a member's clause root, a pick's case)
  move the doorbell's covered version         // AFTER the log is written, or a
                                              // session could set its position
                                              // past changes it never saw
  and ring it only if the frame logged anything   // the house's other entities
                                                  // wake no session

each connection wakes and PULLS
  a log another renderer stamped, or one that does not reach `position`
    (its seed is above it) -> repaint, as a swap does
  resume(log, holds, snapshot, position + 1, open, its own ui-state)
      -> send the candidates whose byte-slot values are not what it holds,
         rendered IN THE PATCH FORM
      -> and ONE datastar-patch-signals frame for the signal slots whose value
         is not what this client's record holds. A node whose only movement was
         a signal slot therefore emits no element patch at all — that silence is
         the feature (ADR 0017), which is why the frame is collected from the
         CANDIDATES rather than from the patches. A fill's subtree signals ride
         it whatever is held: the fill morphs onto what the page has, and the
         morph re-applies a seed only where its text changed
      -> per host among the candidates: its keys decided now (a set's members,
         a pick's case by state or by this viewer's variable), planned against
         the list held (Patches.planHost) — every leave, then each host's fill
         or places, back to front; a key held and decided goes again whole when
         its root was logged and it has no rendering of its own (A -> B -> A).
         Nothing inside a range sent whole or leaving is morphed or planned too
  applied  -> a fill drops what was under its host and sets its list, a place
              inserts into the list, a leave drops the key's subtree; then claim
              what they placed and what the frame set (merged per node, never
              replaced: a morph says nothing about the signals bound inside it,
              and a frame says nothing about the bytes)
  position = the version it woke for                // ALWAYS, even when it was
                                                    // owed nothing
  write bytes — but ONLY if there were any: a frame this client was owed
    nothing for is silence on the wire, cursor included. The keepalive carries
    the cursor forward instead, so `position` may run ahead of what the client
    holds by up to one interval. Safe, and bounded to a few nodes re-sent —
    the argument is on Session.position
```

### The log

```
keyed by id: the version it last moved at        // no content: what a CLIENT
                                                 // holds is the session's answer
  a node whose bytes moved, a host whose decided keys moved, an arriving key's root
  a later write overwrites — latest wins, and a version never goes backwards
  bounded by the index: nothing is pruned, and a key leaving logs nothing
completeFrom: the whole log going incomplete — see the gap above — and, on a
  fresh log, "nothing yet": it reaches no cursor until its recorder's first frame
  seeds it
stamp: the renderer whose recorder writes it; it is written, rung for and read
  only under that renderer, so a swap installs it before the renderer
absence means "unchanged since the log began", which the client's page already shows
```

### Reconnect

Same call as a live pull; only the cursor differs.

```
client sends back its stored signals: logId, version, headHash, styleHash
  head moved -> reload
  no cursor, different logId or a log the serving renderer did not stamp,
    version ahead of the store, a cursor from before a stretch this slug did not
    record (or before the log's seed), one behind `told` whose batch is no longer
    kept, or `holds` painted
    under another renderer -> full repaint (`Opening.of`, one `RepaintReason` each)
  otherwise since(version):
      nodes   whose logged version >= cursor   -> sent, rendered NOW, if their byte-slot
                                                  values are not what this client holds
      hosts   logged at >= cursor              -> keys decided now, planned against the
                                                  held list (Patches.planHost): a fill,
                                                  or leaves then places back to front
      ...AND, on a reconnect, every node and host on this client's screen —
              nothing recorded against a screen nobody was viewing, so the
              cursor cannot name it and only re-rendering can tell
```

A live pull takes the log alone (`Patches.Coverage.Logged`). That is a claim about the recorder,
not a shortcut: a live session is watched from before its page renders, every frame since is
recorded against its screen, values a write in flight reveals included, and a press renders what
arrives itself. So the log names everything a watched viewer is owed, and a
node it misses is a recorder bug. Sweeping the screen on every pull would hide that bug and was
~86% of `RenderBench.viewerPull`'s allocation; without it a miss shows, and `OracleSuite` is what
looks. Only a reconnect sweeps (`Coverage.Swept`): its screen may be one no frame was recorded
against. The sweep is every node of the page's own container and of each case the viewer's
values show; the page's container is no pick's case, so `PickGraph.chosen` does not hold it.

`Logged` carries the evidence, a `Patches.Watched` minted only by `Watched.of` from the session's
`position` and `painter`: the log reaches the position, and the session was painted under the
renderer that numbers the log, which is the test an opening resumes on too
(`FragmentLog.cannotResume`). The resume starts from that position, so the evidence cannot be
paired with another cursor; where the mint refuses, the pull repaints (`Server.owed`).

A client's cursor gets `>=` where a session's `position` gets `+ 1`, and the difference is who is
claiming: a client can hold version V having seen only part of it, where a position is what this
server itself last sent.

---

## 3. Inside `Patches.record` — three kinds of id

Nothing here renders. Everything it needs is state: a flip's selection is `decideByState`,
`plan` found the flips from the changed entities (`PickGraph.affectedStateGroups`, and for a
viewer pick `affectedViewerGroups`, per distinct values among the watched viewers, given as
`PickGraph.Seen`: the values and the containers on screen for them) and kept a
container's nodes only where `PickGraph.visibleContainer` says it is shown, so a hidden branch is never
asked, and membership arrives already decided — `MemberGraph.deltas` makes each affected set's
"after" decision (from the changed entities alone for a stable set) and answers which sets show
other keys than before.

A set whose guards or order read a variable (`MemberGraph.readsViewer`) is decided at each
viewer's values, so what is under it is on the page only for those whose `Shared` holds it, and
`Server.recordFrame` makes one plan per distinct live values, each as that viewer
(`Shared.viewing`) with the screens of its sessions, and logs the union: the set's host when its
keys moved for some values, and each arriving member's root. A frame with no such set keeps its
single plan.

```mermaid
flowchart TB
  REQ["DiffRequest from Patches.plan"]

  REQ --> STAT["STATIC IDS<br/>ordinary bound components,<br/>a ticking MEMBER's nodes included"]
  REQ --> DYN["SETS<br/>whose keys moved, for some viewer's values:<br/>an arrival, a departure, a reorder, a clause switch"]
  REQ --> FLIP["FLIPS<br/>a state pick whose case moved,<br/>a viewer pick whose case moved<br/>for some watched viewer"]

  STAT --> STATW["touched: node -&gt; version"]
  DYN --> DYNW["touched: the set's host,<br/>and each ARRIVING member's root<br/>(a clause switch arrives too)"]
  FLIP --> FLIPW["touched: the pick's host,<br/>and the arriving case's root"]

  STATW --> OUT["the CHANGELOG: where to look.<br/>Each session plans and renders for itself,<br/>in Patches.resume"]
  DYNW --> OUT
  FLIPW --> OUT

  classDef write fill:#dbeafe,stroke:#1d4ed8,color:#0f172a
  class STATW,DYNW,FLIPW write
```

**There is no fourth kind.** A node whose markup reads its own viewer's selection is not one: its
version moves like any other node's, and the render that reads a selection happens where the viewer
is. Nothing here classifies a node by whether it varies, because `record` never renders.

**Nothing is logged on a departure.** What a client shows is its session's `holds`, so a pull finds
a key gone by comparing the decided keys with the held list; the leaving key's own entries stay in
the log, read only where visible and outside a range the plan sends whole. And the root of an
arriving key is logged so a pull can tell a key that left and came back while the viewer was away
(A → B → A) from one that never moved: held and decided both, its root logged, it is sent whole
unless it is a leaf, whose morph says the same.

---

## 4. Why a flip is logged as a host and a key

A flip is server truth — the branch every viewer must move to — but *which* branch a given viewer
has shown, and what belongs inside it, depends on selections below it. So the recorder does the
part that is identical for everyone (the host moved, and which case arrived) and each session plans
the host against its own list and fills it for its own selection when it pulls. A branch no
connected viewer reaches is never rendered at all.

A viewer pick (a choice reading a variable and state) is not the same for everyone, so the recorder
decides it per distinct values among the watched viewers, `prev` against `next`, each by that
values' own screen. It logs the host and each viewer's arriving case when it moved for any, and
nothing when it moved for none; the viewers it did not move are planned against their unchanged
case at their pull and sent nothing. Its flip cuts no one's visibility, since it moved the case for
only some.

That is the same mechanism as a set's, not a second path — which is the point. A pick is a host
showing at most one key: a switch has nothing to keep, so the plan is one fill; a pick showing
nothing has its key leave.

**And the fill CLAIMS what it put there** (`Renderer.HostContent.claims`): a fill drops everything
the session held below the host and establishes what the walk rendered, each inner host's list
included, so the next tick that makes a node in it a candidate is suppressed against the right
bytes. A set's members are separate renders, so each part is itself a claimable node; a pick's
case is ONE walk whose part is a composed subtree under a root with no rendering of its own, so it
claims the walk's per-node values (`Traced.claims`) — which cost nothing, the walk having produced
them already.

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
  LEAF --> L2["a log key · its byte-slot values in every session's holds"]
  LEAF --> L3["cacheable · byteSlotValues is Some"]

  STRUCT --> S1["NEVER a patch target — a patch would carry<br/>its regions' bytes back with it"]
  STRUCT --> S2["never a log key, never cached"]
  STRUCT --> S3["a live BYTES slot on it is a BUILD ERROR;<br/>a SIGNAL slot is fine — it never becomes bytes here"]
  STRUCT --> S4["its seeded signals, no values, in a page load's holds"]

  classDef leaf fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef struct fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  classDef q fill:#fef3c7,stroke:#b45309,color:#0f172a
  class LEAF,L1,L2,L3 leaf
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
container's members. `MemberGraph` holds no state: it decides members into a version's `Shared`,
which carries them to the next version unless a change dirties them (§1a).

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
would wake the tile on every bulb inside it), and every set the recorder decides is in
`MemberGraph.sources`, a nested one under its owner and clause. The second was a real bug, a
nested set left out of what the recorder asked: correct ids, correct HTML, zero patches.

The id scheme itself is ONE function, `LayoutNode.innerSetId`, and one walk calls it: `TreeIndex`,
whose ids `MemberGraph.sources` registers a container under and the render walk paints. A
second spelling of it is the same silent failure again: the recorder maintains a container the
browser does not have. `SetSuite` pins the property rather than the spelling — every group the
markup shows is one the graph registered, two levels deep.

**A set with a live `orderBy` or a `limit` is not INCREMENTAL.** One entity moving can reorder its
neighbours, or push a different member past the cut, so `deltas` rebuilds that container's
member list instead of patching one place in it (`MemberSource.stable`). The cost is O(candidates)
for a container the frame actually touched — bounded and static, where the query group it replaces
rescanned the whole house. Everything downstream is unchanged: a rebuild still reports arrivals,
departures and now MOVES, and a member that merely ticked still comes through the reverse index.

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
viewer (`renderMemberTraced`), with its leaves' claims; a pick first shown that way takes its
case from the viewer's values (`PickGraph.decideByVariable`, or `decideByViewer` for one
computing over them), and a pick over state the branch its state picks. So an `If` on live state inside a clause flips only while its member
is present in that clause, before and after the frame (`PickGraph.groupShown`); the frame
finds it from the changed entities, not by walking every group (ADR 0007).

Three properties hold it up, and each fails silently if broken:

- **A member is selected like any other node.** `Patches.plan` adds the nodes inside members that
  bind the entity (`MemberGraph.binding`: a static entity-to-sets index, then each shown set's
  decision in `Shared`; a nested set only while its owner is present) to `componentsFor`'s static nodes, so a member's node re-renders because something it binds moved — the group's query is asked
  about MEMBERSHIP alone. Two consequences: a case slot naming a second entity ticks (it never
  did, silently), and a member's container must be placed through the index or a member inside a
  case reaches clients who are not shown it. A switch to a card binding nothing live has
  no edge to name it, but needs none: the member's clause root is another key, so `deltas`
  reports the set's keys as moved and the recorder logs the arriving root.
- **Ids are key-derived, never positional.** A positional id renames every node below an arrival,
  which is exactly what a per-member delta exists to avoid. Position is the ORDER (the group's
  member list, which is also what an insert anchor reads); the key is the IDENTITY, the member's
  entity. A CANDIDATE SET
  has no arrivals — its candidates are static — so the invariant is not load-bearing there; keyed
  ids stay anyway, because `c_light_taklys` is readable in a patch log and `c_3_7` is not.
- **A reader reads its own version's decisions, never a newer one's.** A page, pull or resume
  reads membership from the `Shared` of the version it renders (`membersOf`, `memberAt`, §1a),
  and the recorder's "before" is the previous version's `Shared`. A reader that took the
  recorder's latest instead would pair a store ahead of the recorder with members behind it: a
  page rendered between a store bump and that frame shows the old members while claiming the new
  version, and the recorder then logs the arrival at that same version, which the client skips
  (`ResumeSuite`). A reader ahead of the recorder starts its version empty, and the carry later
  goes beneath what it filled, never over it.
- **A case switch re-materialises.** The node is state-derived, so a frame moving the matched entity
  across a case boundary REPLACES it. Marking it changed is not enough: the card would render
  happily, from the wrong branch, for as long as the entity stayed a member.

The recorder's `Shared` is kept off the renderer on purpose (the renderer's `Decided` only lends
readers the newest two, and its identity never moves). Three things key on renderer IDENTITY —
`install` rotates the changelog and `publisherFor` re-arms on a renderer emission, every session's step compares the
generation that painted its `holds` with `eq` and repaints on a mismatch (`Server.swapAnswer`),
and `RenderCache` compares renderer generations with `eq` and empties on a swap — so a membership
change that produced a new renderer
would rotate the log, repaint every browser and flush the cache on exactly the case the graph
exists to make cheap. It lives in the recorder's `evalMapAccumulate` for one renderer arm instead,
so a swap starts it empty along with the fresh log, and nothing needs invalidating.

What a reader pays for deriving: a member lookup evaluates that one candidate's clauses (the whole
set only under a `limit`, where presence depends on neighbours), and a set evaluates its
candidates once per version, however many readers and viewers ask, and not at all at a version
whose frame left it clean (`Shared`). Every `Member` a candidate can be — one per clause — is built with the graph, so a
lookup allocates nothing and picks an instance; without that, `resumeMembers` cost 15% more
allocation than reading a shared index did. The renderer's node plans lean on the same fact: an id
keeps one plan per node it shows, matched by identity, so a clause switch picks a plan rather than
building one (`RenderBench.memberClauseFlip`), and the plans an id holds are bounded by its clauses.

---

## 5. What each scope renders

| | Per slug (the recorder) | Per client (the pull) |
|---|---|---|
| Runs on | one recorder fiber per slug | that connection's own SSE fiber |
| Sees | the full entity snapshot + the cases on each watched viewer's screen (`Sessions.watching`: its values) | one session's values |
| Renders | **nothing** | everything: opening paint, live pulls, resume |
| Writes | the changelog (`id -> version`: nodes, hosts, arriving keys) | that session's `holds` (byte-slot values, signals, and each host's shown roots) and `position` |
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

The same call serves a live tick and a reconnect. What differs is only where the cursor came from.

```mermaid
flowchart LR
  RC["a pull: the doorbell rang,<br/>or a client reconnected with a cursor"] --> Q{"a CLIENT cursor?<br/>same logId · not ahead of<br/>the store · same head hash ·<br/>NOT BEHIND what we announced"}
  Q -->|no| REPAINT["full body repaint, and the open popup,<br/>from the current snapshot<br/>— and it CLAIMS what it painted"]
  Q -->|yes, or a session's own position| SINCE["FragmentLog.since v"]
  SINCE --> N["nodes whose version is at least v<br/>RENDERED NOW from the current<br/>snapshot, never from the log —<br/>their fetches answered first (§6, a fetch)"]
  SINCE --> M["hosts logged: keys decided now,<br/>planned against the held list:<br/>a fill, or leaves then places"]
  Q -->|yes, a reconnect| OPENN["…AND every node on this client's<br/>screen — the cursor cannot name<br/>what nothing recorded while nobody looked"]
  N --> HOLD{"are its byte-slot values<br/>what the client holds?<br/>(a signal slot's value<br/>is not among them)"}
  OPENN --> HOLD
  HOLD -->|yes| SIG{"did a SIGNAL SLOT move?"}
  HOLD -->|no| SEND["Morph, establishing its values"]
  SEND --> SIG
  SIG -->|no| DROP["send nothing"]
  SIG -->|yes| FRAME["one datastar-patch-signals frame<br/>for the whole batch — no element patch"]

  classDef ok fill:#dcfce7,stroke:#15803d,color:#0f172a
  classDef bad fill:#fee2e2,stroke:#b91c1c,color:#0f172a
  class N,M,OPENN,SEND,DROP,FRAME ok
  class REPAINT bad
```

The log stores **versions and structure, never HTML** — a pull renders from the current snapshot,
which is by construction at least as fresh as anything the log could have held. That is why a
missing entry is always safe: it reads as "unknown, send it", costing bytes and never staleness.

**It is also what makes the doorbell's coalescing free.** Versions landing while a session renders
collapse into one pull (`SignallingRef.discrete`), and nothing has to choose "the latest" of the
skipped ones: the pull selects candidates from `position + 1` rather than from the version it woke
for, so no candidate is dropped, and it renders them from the current snapshot, so no intermediate
value exists to be served by mistake. A slow client gets one frame with the newest value, not a
backlog — and that falls out of the two rules above rather than being a rule of its own.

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
and its answers live in the run, not in `Shared`, since the resolver caches them. As for a
slot's, an answer that moves wakes nothing; the decision is made again when what it depends on
changes: its entities, and those a fetch names with `updateOnEntityChange()` (`dependsOn`). A value's fetch
is a `SlotAsk` with the `json` stage among the node's `fetches`, so the page's pre-read and
the render key carry it already; the patch step's
`readsForPull(touchedIds, …)` already pre-reads the fetches of the nodes whose signals it updates,
and `signalFrame` now hands that snapshot to `signalsFor`. So a countdown tick re-reads its bar's
whole from the cache and sends it only if it moved.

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
(`Renderer.withheld`) all go through one `gateHolds`, over the gate `Ready.Slot.gate` builds. A gate reading a variable is decided at the viewer's values at the slot's node (`Shared.holdsAt`, kept per values like a viewer pick's case), so the pre-read, which is handed the viewer's env, asks a viewer's fetches only where the gate holds for it. `readsAt`, which bounds a viewer's variable value, keeps every
ask of every clause: what a node may read does not depend on what it reads now.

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
are the third (`POST /sse/history/:slug` with the page's query string, `Server.fromHistory`): every
variable in the URL is read again as the document's params are, one kept out of it left alone,
and what moved goes through the press's own commit (`Server.reached`, `Server.commitVars`).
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
Each reader is re-rendered against a snapshot resolved with the new values, suppressed where the bytes did not
move, and then the value is COMMITTED as `_var_<declarer>__<name>` — ADR 0025's pair, so a control
shows the press immediately from its own pending signal and the ask ends only when the server
agrees. A refused value ends the ask instead (ADR 0024's 200 of signals, naming the ask of the
declaration it resolved), leaving
the display on a value that never moved. The committed signals are seeded by the document's shell,
ahead of the body, and ride the opening frame again — both TOTAL over the build's declarations at
this viewer's values (`VarGraph.committed`), so a stale control is corrected and a control never
seeds the declared value over a linked choice. The committed values also ride the SSE GET
(`Server.SseInclude`), so a session this process forgot (a restart, a reap) adopts them through
`Renderer.refusals` instead of resetting the bar (`Server.carriedVars`). The control
mirrors the committed value into the `v.` param with `data-fh-url`, so
the URL follows what the server did rather than what was pressed.

**A tab bar's panel is a reader too, and so is the open popup.** `c.tabs` declares `tab`, and its
panel is a choice picked by it; the page declares `popups`, and its `popups` group is a choice
picked by that (ADR 0002). `VarGraph.panelsSelectedBy` is that edge, so a tab press or a popup's
open is a
variable write that plans the panel's host against what this session holds, as a pull plans
any host (`Patches.written`, then the same `Patches.patches`; nothing is sent again, since no
log is read), before it commits, with the session's new values revealed to the recorder first
(`Session.reveal`). Every path that renders a panel takes the bar's case from the viewer's
values: the render's `Shared` is viewed at `renderer.vars.env(values)` (`Shared.viewing`) at each
entry (the page, an action, a minted session, a connect after adopting the carried values, a
renderer swap, a pull), and `PickGraph.decideByVariable` looks the case up with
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
so a recorder that is down costs a render its error label rather than a fresh wait; the first
render after that window waits on the retry.

One thing is still missing, and it is deliberate. **Nothing wakes a node because a fetch's
version moved**: the recorder watches entity state, and a bucket rolling is not a state change, so
a chart on an open page goes stale until something else that node reads happens to move. The key
is correct — a render at the new bucket gets new bytes — but nothing asks for that render. The
shape of the fix is decided and unbuilt (ADR 0031, open questions): the provider says which
questions moved, and the recorder records a frame at a version the store mints for it.

**All of this section is the PATCH path.** The document path is a different shape and is described
in §6a: it consults no cache, shares nothing, and streams straight to the client.

**The render is shared per slug; the WIRE is not.** A batch's events are `SseFrame`s — the SSE text
written into the frame's chunk by `Datastar`'s one frame writer, a fragment in hand collapsed and
encoded whole as a piece of it, a repaint's folded as the walk writes it (`Sink.Folding`), and a
signals frame's JSON printed from its sorted paths with no `Json` built — served by `SseFrame.frameStreamEncoder` instead of http4s's
`ServerSentEvent.encoder`. That moves the encode from the socket to where the event is built, which
makes the process-wide constants (keepalive, recover marker, reload patch) encode once instead of
once per emission per connection — but it shares nothing on the live path, because `Patches.resume`
runs per session: what a client is owed depends on its own `holds`, permissions and selections, so a
value tick still costs one encode per client, exactly as the http4s encoder did — and the frames
are byte-identical, so that is duplicated work: measured at 10x in both time and allocation for ten
clients. It is NOT the `RenderCache` that would fix it, though that is the obvious guess: the cache
is keyed per node, and the common tick is signals-only and has no node. See "Known open questions".

**A session compares the PATCH FORM's inputs**, its byte-slot values, and that is what puts a moving
value on the cheap side of it. A signal slot's value is not in those bytes at all (ADR 0017) — the
element carries only its binding, or for a `handler` slot not even that — so the node's byte-slot
values stand still while the value moves, the morph is suppressed, and one `datastar-patch-signals` frame carries the values for the whole batch. The
wholesale renders (page, repaint, fill, the document a JS-less browser gets) use the DOCUMENT form
instead: value inline, plus a `data-signals` seed on the node's root (its `.fh-cell`), so an element
arriving that way is correct before any frame reaches it. That seed is why a fill can introduce an
entity nothing on the page was reading and still be right — there is no frame coming for it. The
root also carries the node's cell slots (`Cell`, ADR 0008): its classes, static or live
(`LayoutNode.cellClassWhen`), and live custom properties (`LayoutNode.cellStyle`). They are ordinary
slots keyed by a `CellKey` instead of a name, so no template sees them, and their binding is their
key's (`class:<name>`, `style:--…`): the renderer places the bindings on the root in both forms,
and a live class or `style="--x:…"` itself only in the document form, like any signal value. A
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
paint level in `DatastarMorphContractSuite` — the other order paints a blank first.

The second question — *does this client already have these bytes?* — is answered by the **session's
own `holds`**, and only ever by that. It is seeded by the document that created the session (and by
a repaint, which paints the same thing), and updated wherever bytes are sent to this client:
`Patches.applied` for a pull or a variable write. Never from what another
client was told.

**`holds` is trusted only as far as the client has ACKNOWLEDGED.** It records what was *sent*, and
a stream that broke mid-batch — or a tab frozen while its socket kept filling — leaves it claiming
bytes that DOM never got, after which every resume computes "nothing owed" and the tab is stale
until its user reloads. So every batch that moves what `holds` claims (the document, an opening
or a pull that sent patches, a repaint, a choice that sent patches) takes a number from one
process-wide counter and carries it LAST, in its own trailing signal frame, and `Session.told` keeps
the pair last put on the wire, `(version, batch)`. A reconnect's batch behind `told`'s means
`holds` is unproven; what the client did apply is the `holds` that batch left, which the session
keeps by number (`SessionState.kept`, a `Kept`: written by the owner after every step, when a new
number replaces `told`'s; for the linger from that replacement, at most 256, dropped when the
painter moves because an `Ix` is one renderer's). The reconnect resumes from the cursor's version
over those holds, under the session's current values, and repaints only when its batch is no longer
kept. A number, not the version, because a choice moves no version. This does NOT fire on an ordinary tab switch (a closed stream sends nothing, so `told`
cannot move), nor for a lost keepalive (it moves the version alone), and the yardstick is `told`
rather than `position` precisely because a pull owing this client nothing advances the position
while announcing nothing — see ADR 0011.

**Hosts are filtered by visibility too.** A plan for a host inside a case this client is not
shown would patch ids its DOM lacks — a silent no-op, so it only ever cost bytes, but it is one
client's worth of another client's tab on every frame. `PickGraph.visibleNode` on the host is
the test, and a pick in a member's clause counts only while the member is in that clause.

How long a returning tab still gets the cheap answer is three nested windows —
`LingerWindow` (2 min, its own session survives), then the changelog's reach while another viewer
holds the slug, then nothing, because an unwatched slug records nothing. ADR 0011 has the table and
why the window is not longer. **Nothing in the log reads a clock** — a version orders everything, and the only
thing wall time still decides is how long a session lingers.

---

## 6a. The document path — streamed to the client as it is walked

A page open is the other half of the system and it shares nothing with §6. It consults no
`RenderCache` (by construction — see the open question on issue #130) and it holds no per-client
record to diff against. What it does do is **write the document at the client**: the walk runs on a
blocking thread whose writes are the response body, so the browser has the `<head>` before the body
has finished rendering, and no copy of the page exists on this machine.

```
Server.renderPage    fs2.io.readOutputStream(8 kB) -> the response body
  IO.blocking          BufferedWriter(8 kB)          -> collapses the CALLS
                         OutputStreamWriter(os, UTF-8) -> Sink.Streaming
    Server.pageInto      head + banners        -> the wire
      Renderer.renderPageInto  the page card (chrome its template) -> the wire,
                               a restored popup walked into `popups` as its case
                               own = per-node byte-slot values, off the paint
    Server.pageInto      scripts + closing tags -> the wire
  onFinalize(Succeeded)  session.holds.set(own)
```

The page's fetch answers are started before the response and awaited inside `bodyInto`, after the
head has been flushed, so a cold chart's fetch overlaps the browser fetching stylesheets.

The walk is push-based — `Renderer.executeInto` takes a `Writer`, a region is a `Writer => Unit` in
`writerHoles`, written at its `{{{name}}}`, and `Sink` IS the writer the whole document goes
through, shell included. The card's root is in its template (`core/node.pkl` writes it, ADR 0008),
and its two holes are writer holes too: `{{{cellClasses}}}` inside its `class`, `{{{cell}}}` after
it (style, id, seed, bindings, URL mirror). `NodeContext.writeHole` answers them on every run, so
no map is built for them; the renderer wraps nothing, a set's root included. Three things follow, and all are load-bearing:

- **A page records values, not bytes.** What a session holds for a node is the byte-slot values
  its paint resolved anyway, so the walk writes straight through and never re-reads what it wrote
  or renders a node a second time in patch form. The peak a page render holds is the writer's
  buffer, not the document.

- **The `BufferedWriter` is not decoration.** The walk writes in thousands of small pieces and each
  is a `synchronized` call into `OutputStreamWriter`'s `StreamEncoder`, which buffers the ENCODE at
  8 kB but not the CALL. Collapsing those calls is worth 729 kB of churn per page open, and no
  time (`pageWalkStreamUnbuffered` against `pageWalkStream`).
- **`holds` is committed in the stream's finalizer, on success only** — the render has not happened
  when the response is built, so what the page painted is only known once the last byte is out. An
  abandoned or truncated page leaves `holds` empty, which reads as "unknown, send it", and the
  first tick repaints. `told` deliberately does not move with it (ADR 0011).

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
| what an action may touch | `model/Dashboard.scala` · `referencedEntities`; `runtime/Renderer.scala` · `references`; `runtime/Server.scala` · `actionResponse` |
| the slug inside an action URL | `runtime/Cel.scala` · the `dashboard_slug` binding; `runtime/Renderer.scala` · `structuralVars` (`{{dashboardSlug}}`, the template copy); `build/DashboardBuild.scala` · `decode`'s `slug`, applied before validation |
| who a request is | `auth/AuthGate.scala` · `Identity`, `of` (ingress ▸ cookie ▸ bearer), `bearerUser`; `auth/Ingress.scala` · `userIdOf`, `IngressUsers.cached`; `auth/BearerUsers.scala` · `cached`; `auth/AuthSessions.scala` · `cookieOf` |
| logged-in people, and cutting a live stream | `auth/AuthSessions.scala` · `AuthSessions` (a `SignallingRef`), `watch`, `SessionStore` (`.fh/sessions.json`) |
| the login flow | `auth/HaOAuth.scala` · `authorizeUri`, `exchange`, `refresh`, `revoke`; `auth/AuthRoutes.scala` |
| HA disowning a session | `runtime/ServerApp.scala` · `revalidateOnce` (one sweep) and `revalidateSessions` (immediate, then every 5 min); `auth/AuthSessions.scala` · `stale`, `renew`, `remove` |
| which rule a dashboard carries | `model/Access.scala` · `Access.permits`; `build/Site.scala` · `decode` folds the site default; `model/Dashboard.scala` · `Validated.access`; `runtime/Server.scala` · `LiveSite.permissionFor` |
| feed → store | `runtime/HaFeed.scala` · `pump`, `runConnection` |
| store + frames topic | `runtime/StateStore.scala` · `update`, `frames`, `Frame`, `StateChange` (`Moved`, `Removed`) |
| per-slug recorder | `runtime/Server.scala` · `publisherFor`, `recordFrame`, `sharedPatchPublishers` |
| per-slug live state | `runtime/Server.scala` · `RendererState` (`Ready`/`Failed`) in `LiveSlug.renderer`; `runtime/ServerApp.scala` · `reloadSite` sets every slug's state on re-eval |
| which slugs exist, where each came from, and which is `/` | `runtime/Server.scala` · `LiveSite` (`applySite`/`failSite`/`installPushed`/`defaultSlug`), the pure `planSite`, `Origin`, `defaultSlugFor`; `runtime/ServerApp.scala` · `reloadSite` evaluates and reports |
| what a frame touches | `runtime/Patches.scala` · `plan` |
| what a frame writes | `runtime/Patches.scala` · `record` |
| the doorbell | `runtime/Server.scala` · `LiveSlug.doorbell` |
| the log (the changelog) | `runtime/FragmentLog.scala` · `touched`, `since`; the planner `runtime/Patches.scala` · `planHost` |
| a stretch nobody watched | `runtime/FragmentLog.scala` · `skipped`, `reaches`; `runtime/Server.scala` · `recordFrame`'s gate, `openingPatches`' cursor filter |
| a session's pull | `runtime/Server.scala` · `pull`; `runtime/Patches.scala` · `resume`, `applied`, `encode` |
| what a client holds | `runtime/Sessions.scala` · `Session.holds` (a `Held`: byte-slot values, signals) / `position` |
| the two render forms | `runtime/Renderer.scala` · `SlotForm`, `Resolved` (`resolvePlanned`, once per paint), `Templates.run` (per form), `Traced.own` (the byte-slot values, only for a node with a rendering of its own), `patchOf` (a leaf's patch form, written directly from its `ByteValues`, which `renderPatch` and `renderNodeById` both go through; the root's holes, `cellInto`/`cellClassesInto`, are shared with the walk) |
| a signal's name, and a node's inputs | `runtime/Renderer.scala` · `signalName`, `isSignalSlot`, `signalsFor` |
| the signals frame | `runtime/Patches.scala` · `signalFrame`, `Patch.Signals`; `runtime/Datastar.scala` · `signalsJson`, `signalsAttr`, `textBinding` |
| SSE stream | `runtime/Server.scala` · `sseStream` (the merged per-connection `Stream[IO, SseFrame]`), served by `Ok(...)` through `SseFrame.frameStreamEncoder` |
| the wire bytes | `runtime/Datastar.scala` · `SseFrame` (encoded at construction), `SseFrame.frameStreamEncoder` (frames → entity body, `text/event-stream`); `runtime/Patches.scala` · `encode` (merge adjacent, then render) |
| opening paint | `runtime/Server.scala` · `openingPatches` |
| sessions + session actions | `runtime/Sessions.scala`; `runtime/Server.scala` · `withSession`, `inSession`, `fromHistory`; `runtime/Patches.scala` · `written` (a variable write's hosts) |
| a document establishes a session | `runtime/Server.scala` · `pageResponse`, `adoptOrMint`; `runtime/Sessions.scala` · `Session.adopt` |
| a session's lifetime | `runtime/Sessions.scala` · `Tenure`, `Session.release`/`relinquish`/`supersede`; `runtime/Server.scala` · `reapAfter`, `retire`, `AdoptionWindow`, `LingerWindow` |
| a tab handing over its session | `src/js/shell.ts` · `fhConn` (`sessionStorage`); `runtime/Server.scala` · `PrevConnParam`, `prevConnOf`, `retire` |
| scroll across a document load | `src/js/shell.ts` · `fhScroll` (`sessionStorage`, keyed by slug), inlined via `runtime/Server.scala` · `ShellScript` |
| the colour a phone paints its own chrome | `runtime/Renderer.scala` · `themeColorTags` (the theme's background token, one `<meta>` per scheme, folded into `headFingerprint` because a style patch cannot rewrite a meta); `resources/pwa/manifest.webmanifest` for a cold launch |
| a document on its way out | `src/js/shell.ts` · the `pagehide` listener → `fh-leaving`; `lib/core/css.pkl` hides `.fh-offline` under it, so an aborted stream cannot paint an outage on the page being left |
| a stylesheet the first paint does not need | `model/Dashboard.scala` · `Theme.deferredStylesheets` (the icon font); `runtime/Server.scala` · `page`'s `rel=preload` + `<noscript>` pair. In `headFingerprint` like any other `<link>`, and prefetched by `AssetCache` like any other theme URL |
| the actual rendering | `runtime/Renderer.scala` · `renderNodeById`, `renderHost` |
| the document render | `runtime/Renderer.scala` · `renderPageInto`, `renderBodyTraced`, `tracedInto`; `runtime/Sink.scala` · the `Writer` the whole document goes through — `Streaming` for a page, `Buffer` for a patch; `runtime/Server.scala` · `renderPage`, `pageInto` (the shell, around a writer hole). Streamed to the client as it is walked — §6a |
| what a page open COST | `telemetry/Telemetry.scala` · the three providers, no-op together unless an OTLP endpoint is configured; `telemetry/Logging.scala` · the loggers every file takes, each line carrying the span it was written inside; `telemetry/Meters.scala` · the `fh.*` instruments; `runtime/Server.scala` · the `dashboard.page` / `.store` / `.walk` spans. Because the document is walked as the body is pulled, the walk outlives the handler — so its span is started inside the body and re-parented with `childOrContinue`, and a span that merely wrapped `renderPage` would time the setup and miss the render (issue #75) |
| what keys a render | `runtime/Renderer.scala` · `byteSlotValues`, `pickedCase` |
| the member graph | `runtime/MemberGraph.scala` · `Member`, `binding`, `deltas`, `dirtied`, `membersOf`, `setsIn`, `setContainer` |
| what a version decides, once | `runtime/Shared.scala` · `Shared` (members, state branches, `valueWhile`s; carried + fills; signal values, fills only), `Shared.viewing` (the viewer's values), `branchAt` / `ByValues` (a decision per values), `Shared.Run` (one decide run's answers and needs), `Decided` (the two newest versions, `advance`), `Viewing`; `runtime/Renderer.scala` · `decide`, `advance`, `gateHolds`, `withheld` |
| what a render reads before its walk | `runtime/Renderer.scala` · `fetchesForPage`, `readsForPull`, `presentAt`, `setAsks`; `model/Dashboard.scala` · `Component.fetching`, `Fetching` |
| which branch is showing, and to whom | `runtime/PickGraph.scala` · `cases`, `decideByVariable` (a lookup in the viewer's values) / `decideByViewer` (per values) / `decideByState` (per version), `affectedStateGroups` / `affectedViewerGroups` (the flips), `chosen` (the cases a viewer's values pick; its open set), `visibleNode`, `visibleContainer` (the one test of shown, by `Ix`: a tick, a flip and page open), `onScreen`, `shownCases`, `pageRoot` |
| node variables: who sees which, and what a write reaches | `runtime/VarGraph.scala` · `VarGraph` (`env`, `readersOf`, `panelsSelectedBy`, `committed`, `initialTransforms`), `VarKey` (every wire spelling); `runtime/Server.scala` · `setVar`, `adoptCarriedVars`; `runtime/Renderer.scala` · `refusals`, `initialValuesFor`; `lib/core/variable.pkl` · `Variable` (the template half), `Declaration` |
| evaluating any reading: a slot, a guard, an activation condition, an order term, a CEL input | `runtime/Evaluator.scala` · `compile`, `holds`, `inputs`, `Keys` (an ordering's keys, read once per member per sort, used by `MemberGraph`) · `runtime/Steps.scala` · what each simple step makes of its value (`formatWith`, `kleene`); the language is ADR 0035 |
| the render cache | `runtime/RenderCache.scala`; entered from `Patches.cached` (morphs, placements). STRUCTURE is never cached — a card holding regions has its children in its own bytes, so it has no sound key — and that is decidable from the CARD (`CardDef.isStructure`) |
| what a cache entry is keyed by | the node's `Ix` (one per clause of a member) -> renderer generation + the byte-slot values it was rendered from (`ByteValues`, from `Renderer.byteSlotValues`: each byte slot's value). The renderer is in the key because a dashboard edit changes the MARKUP while the values stay put; a swap empties the cache (`LiveSlug.install`), and an entry holds the generation rather than the renderer so a straggler cannot keep a replaced dashboard alive |

## 8. Known open questions

Live list — delete an entry when it is answered, and say where the answer landed.

- **A decision nothing marks dirty is never revisited by the recorder.** A decision over a fetch
  whose answer moves with no entity change (and no `updateOnEntityChange()`) is carried as made,
  so a viewer's page can disagree with a fresh decision until a page load. Accepted until fetches
  push dirty marks of their own (a fetch store that detects a change, or a `staleAfter`).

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
  against the current snapshot from that session's own cursor — but that is an invariant worth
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
  byte-slot values moved past what its session holds**, so bytes a walk installed at the values it
  painted are not what that tick wants; a signal-only tick asks the cache nothing at all. So the
  cheap half — install after the walk, no `IO` anywhere near it — would share only between page
  loads at one set of values, and the fix is the effectful walk, reading the cache during it.
  Measured under the earlier version key (ADR 0012), so whoever picks #130 up should re-measure.

  What it wins, so the work can be judged: a body render is 17 µs a node — 5.7 ms for a 200-card
  page whose HTML is 257 kB, 0.2 ms for the shipped starter. Ten coincident loads of the big one
  cost 57 ms of CPU while shipping 2.5 MB, so the render is ~2 % of the work it feeds. Real, and
  not urgent. The swap's repaint is N × the same body render and fires on a manual dashboard edit.

- ~~**The document does not stream, and the server's target is a Raspberry Pi 4.**~~ *Closed by
  §6a.* The walk writes through a `Sink` straight to the response body; the peak a page open holds
  is one node, not the document, and `holds` is committed in the stream's finalizer on success.
  Churn fell 672 kB (19%), not the ~10% the entry projected.

- **A session's backlog is an unbounded `Vector[SseFrame]`, and the bound is incidental.** Nothing
  in the type stops it growing; what stops it in practice is that only a variable write (a tap,
  Back) runs while no stream is attached — a pull or a keepalive is a stream's own. So a
  session whose stream has dropped accumulates one write's frames per tap the client still manages
  to POST (the fetch works when the SSE does not), for as long as the linger lasts, and the reaper
  drops the backlog with the session. That is small, and it is a property of today's call sites
  rather than of the type.

  Worth bounding anyway if anything else ever runs with no stream attached, and the answer is not "drop the oldest" —
  a patch is a delta, so a dropped one leaves the DOM permanently wrong. Dropping the SESSION and
  letting it repaint from `holds` is the recovery that already exists.

- **What an extra client on a tick actually costs, and where it goes.** `resumeSignalsFanout`
  minus `resumeSignals` over nine: **70 µs and 117 kB** per further client, against 262 µs for the
  first — so the `RenderCache` removes about three quarters of it and is earning its place. A
  session whose `holds` already has a node's byte-slot values skips it before the cache (ADR 0012):
  one client's tick 163,317 -> 127,477 B/op, ten clients' 972,138 -> 866,842, escape analysis off.
  On a byte tick the cache is a memo (ADR 0012): ten clients' `resumeMorphsFanout` 1,055,833 B/op,
  no cache 1,628,427.
  What remains is
  unprofiled: the changelog read, the visibility narrowing, the values compare, the signal diff
  against `Held.signals`.

  Encoding the frame is **~5% of that time and ~9% of those bytes**. Sharing it across clients
  measures 10x in isolation (`wireCommon` vs `wireCommonShared`) and that number should not be
  quoted at tick level — it is what PR #265 aimed at, attaching the memo to `Addressed`, which is
  per-session, so it shared nothing. If it is ever done it is **not** the `RenderCache`: that is
  keyed per NODE, and the common tick is signals-only and has no node. Frames are also not
  unconditionally identical (`Held.signals` is per-client, different tabs see different cases),
  so it must be a lookup, never an assumption. Low priority; the other 95% is the target.

- ~~**A signals tick costs MORE than a bytes tick.**~~ *Closed.* The suppressed morph was still
  RENDERED — rendering it is how we discover the bytes did not move — because the `RenderCache`
  key then held a per-entity version and the shipped `EntityCard`'s name reads
  `friendly_name` as BYTES, which re-admitted the entity to the key on every brightness tick.
  Comparing the resolved byte-slot values (`Renderer.byteSlotValues`) instead of rendering fixed
  it: as a branch of the cache, `resumeSignals` 262 µs / 442 kB -> **102 µs / 151 kB**, landing on
  `resumeSignalsPure`'s 106 µs. The comparison now runs in each session against its own `holds`
  (ADR 0012), so a signals tick reaches no cache at all.

- **A morph-only client profile** —
  [issue #133](https://github.com/perok/functional-home-assistant/issues/133). ADR 0017 keeps the
  PLAIN form (no binding, no seed — today's pre-signal bytes) reachable behind one predicate for a
  device that implements `datastar-patch-elements` but not an expression evaluator. Nothing exposes
  it yet: such a client is equally defeated by `data-on:click` on every tappable card and
  `data-effect` on the URL mirror.

---

## 9. Two findings worth keeping at hand

The reshaping this file describes — the recorder, the doorbell, the per-session pull, the session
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
