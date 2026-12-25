# ADR 0005 — Node-scoped UI state and the URL mirror

- **Status:** Accepted
- **Date:** 2026-06-30
- **Scope:** the URL mirror (`data-fh-url`), the page shell, node variables' persistence

## Context

Interactive state attached to a node — the open tab, the open popup, a chart's window — has to
survive a reload, a link and a reconnect. The questions are *naming discipline* and *persistence*:
where that state lives so that each of them finds it.

| moment | what the server has |
|---|---|
| first-paint GET (and a refresh) | the URL, cookies — **no signals** |
| the FIRST SSE connect | still no signals: `data-init` fires before Datastar merges the page's seeds |
| an SSE re-connect | signals (Datastar re-sends the store on every retry) |
| an action POST | its payload |

So signals cannot inform the first paint or the first connect, and the first connect is the trap:
it once repainted the body from the DEFAULT selection over a correct first paint, and the mirror
wrote the default back into the URL — a deep link visibly rewrote itself. The page shell therefore
forwards its restore state on the first connect's URL; signals win wherever both name a fact.

## Decisions

### 1. Node-scoped state is a named concept, and it is the node variable

The read-write twin of slots: a named, node-scoped value mutated by interaction. **Declared state is
a node variable** (ADR 0033): declared on the node, namespaced by its id, seeded by the page,
committed by the server, mirrored as `v.<id>.<name>`. It holds a viewer's CHOICE only — an entity's
value stays on the server, and mid-gesture state in a `_`-prefixed signal — so it is not a general
node-state bucket. The backend holds no authoring signal-name literals; framework names (`conn`,
the variables' signals) are protocol.

### 2. Signals are the live carrier; the URL is their mirror

- **The signal is the truth, and only the server writes it** (ADR 0025): a tap writes a separate
  pending signal, and the committed one moves when the write that serves the tap moves it. So the
  URL mirrors a value no client ever asserted on its own.
- **The URL mirrors it** by `history.replaceState` from a small Datastar attribute of our own (the
  free bundle has no query-string plugin); the reverse direction needs no script, since the server
  reads its own GET's query and bakes the value into the first paint.
- **A variable at its declared value has no param** — a URL names only what a viewer changed.
- **A variable can stay out of the URL** (`.notInUrl()`): the setting is its declaration's, never a
  read site's.
- **A param lives as long as the element that mirrors it**: when the last mirror of a param leaves
  the document, the param goes (closing a popup takes its inner mirrors with it). Only the URL
  forgets; the session still holds the value.

**The URL earns the job because it is the only carrier that is per document**: a cookie is per
origin, so two tabs would overwrite each other's selection; the URL is also shareable and
deep-linkable. `Referer` would work and is strippable, failing silently.

`replaceState` for view state: Back should leave the dashboard, not step back through tab clicks.

### 3. A variable can opt in to history

`.inHistory()` makes each choice a history entry (only in the URL, since an entry is a URL). The
page's `popups` is one: with one popup at a time, the browser's history is the stack.

- **Closing a popup is going back**: the ✕, Escape, the backdrop and `c.view.closePopup` are all
  `history.back()`.
- **An entry is pushed on the server's commit, not on the tap**, so a refused choice leaves none;
  a value the URL already names is not pushed, which tells a commit from a Back with no flag.
- **A page loaded with a history value set** (a shared link) gets a dashboard entry inserted
  beneath it, so a close never leaves the dashboard.
- **Back returns the whole previous URL**: the shell posts the entry's query once, and the server
  reads every `v.` param as a page load does. With no session the stream is down and its reconnect
  takes the URL's values; a post the server cannot run otherwise reloads the page at that URL
  (ADR 0024).
- **Back waits for the server, as a tap does** (a *held Back*): where the browser can hold a
  traversal (the Navigation API's `precommitHandler`), the URL stays until the server answers the
  post. The answer is `_back` echoing the post's token, in the history commit or in an
  opening, which answers a Back whose post or commit no stream carried: it echoes both the token its
  request brought and the last one the session committed, since a Back made while the stream was
  still connecting is in only one of them. The Back lands if the
  page then shows what the entry names, and is cancelled if not, as when a press overtook it
  while the stream was down. So the URL only ever moves to what the server committed: the browser
  is no longer a second writer that can leave it behind (#806). A browser without the API moves
  the URL first and posts after; there a press that overtakes a Back while the stream is down
  still leaves the URL behind the page, which a comparison of URL and committed values on each
  opening would fix if it ever matters.
- **A navigation in place is the URL's third writer**: it pushes the target's URL (unless Back
  already moved it) and resets the mirror, so the old dashboard's params neither linger nor
  push; Back across dashboards posts the navigation, carrying the target's query.
- **The mirror marks the entries it made**, not by key: marking by key erased a second history
  variable's param, and a link naming two pushed one entry each.

### Tiering discipline (do not blur it)

- **entity truth → the server's store.** Never mirror a value that reflects an entity.
- **ephemeral UI → `_`-prefixed signals**, this document only, never on a request.
- **must survive a reload and inform the first paint → a variable and its URL param**, only that.
- **must survive a load but must NOT be in a link → `sessionStorage`, per tab and slug**: the
  scroll offset (ADR 0002) — not shareable, not first-paint input.

A session is not a persistence tier: `conn` is minted per document, giving no continuity across a
reload.

## Consequences

- **One carrier, free per request**: the URL is never sent with a request, where an unprefixed
  signal or a cookie would ride every one.
- The read path is small and lives at the HTTP layer; the write path is one attribute per variable.
- The Datastar behaviours relied on (round-tripping, the absence of the paid query-string and
  persist plugins) are pinned to the vendored bundle. If a query-string plugin becomes available,
  it replaces our attribute, except for the history entries.
