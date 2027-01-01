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
- **The URL mirrors it** through a small Datastar attribute of our own (the free bundle has no
  query-string plugin), which records what its param should say; `settle` (`datastar.ts`) writes it, once
  per batch and only where the URL says otherwise; the reverse direction needs no script, since the server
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

The entry is rewritten, not added to: Back should leave the dashboard, not step back through tab
clicks.

### 3. A variable can opt in to history

`.inHistory()` makes a variable part of the **view**: the values of the history variables shown. An
entry in the browser's history is a view (only a variable in the URL, since an entry is a URL). The
page's `popups` is one: with one popup at a time, the browser's history is the stack.

- **`settle` brings the entry in line with the page.** `history.state` lists the views from the
  dashboard's first entry up to this one:

  | The view the page shows | The entry |
  |---|---|
  | is this entry's | is rewritten in place, for the ordinary params |
  | is in the list | goes back to that entry, the later ones staying ahead |
  | is not in the list | gets a new one above it |
  | on an entry with no list (a load, a link) | gets the bare dashboard beneath it |

- **It runs on the server's commit, not on the tap**, so a refused choice leaves no entry, and at the
  end of a batch: its element patches bring or take a popup's own mirrors before `popups` itself is
  committed, and the step between is no view.
- **It goes back by count** (`history.go(-n)`), which every browser can, so Back means the same in each.
  A count that does nothing says nothing, so after a second the view gets an entry of its own. This
  going back is not a viewer's Back: it is not posted, or it would undo a press made meanwhile.
- **Closing a popup is a choice like any other** (ADR 0002), so where it leaves the browser's history
  is `settle`'s to say: the dashboard's own entry, unless something else in the view moved
  meanwhile. Were it `history.back()`, a popup with steps of its own would undo one and stay open.
- **Back moves the history variables only.** The page posts the entry's query with a token and the
  server reads the `v.` params of the history variables as a page load does. Every other choice stays,
  and the entry is rewritten to say so. A history variable the entry does not show has no param there
  to read, so it keeps its value: a popup reopens as it was left. With no session the stream is down
  and its reconnect takes the history variables from the URL and the rest from the committed signals;
  a post the server cannot run otherwise reloads the page at that URL (ADR 0024).
- **The URL moves first on a Back, and nothing is settled until the server answers its post**: `_back`
  echoing the post's token, in the history commit or in an opening, which answers a Back whose post or
  commit no stream carried. An opening echoes both the token its request brought and the last one the
  session committed, since a Back made while the stream was still connecting is in only one of them.
  Then `settle` runs from where the Back landed, so the URL ends at what the server committed, also
  when a press overtook it (#806).
- **A navigation in place is the URL's other writer**: it pushes the target's URL (unless Back
  already moved it) and drops what the mirrors recorded, and nothing is settled until the new page has
  landed, so the old dashboard's params neither linger nor push. The parts both are in go on
  (the site's bars), so their params stay in the URL. The new dashboard's entries start a list of their own, first the bare one, so Back from a bar's popup carried across closes it. Back across dashboards posts the navigation, carrying the target's query.

### Tiering discipline (do not blur it)

- **entity truth → the server's store.** Never mirror a value that reflects an entity.
- **ephemeral UI → `_`-prefixed signals**, this document only, never on a request.
- **must survive a reload and inform the first paint → a variable and its URL param**, only that.
- **must survive a load but must NOT be in a link → `sessionStorage`, per tab and slug**: the
  scroll offset (ADR 0002) — not shareable, not first-paint input.

A session is not a persistence tier: `conn` is minted per document, giving no continuity across a
reload.

### What Back does after a close

A close goes back to the dashboard's own entry, beneath the popup and all its steps, so Back then
leaves for whatever was before that, and Forward opens the popup again. Every way of leaving an entry was weighed, on three questions:
is it the same in every browser, is it what a viewer expects, and how much code is it.

| A close … | Same everywhere | Back after it | Cost |
|---|---|---|---|
| **goes back by count** (chosen) | yes | leaves for what was before the popup | a flag while it is under way, and a one-second timer for a browser that does not move |
| goes back by entry (the Navigation API's `traverseTo`), and adds an entry where there is none (iOS before 26.2, Firefox before 147) | no: older browsers reopen the popup | differs | no timer, but two behaviours to explain and test |
| always adds an entry | yes | reopens the popup | the least code; each open and close is two more Backs out of the dashboard, felt most on a phone |
| rewrites the popup's entry | yes | seems to do nothing: two entries in a row are the same | little |

What other tools do decided between the first and the third: SvelteKit's and Next.js's documented
modals close with a `back()`, and the usual Ionic and Bootstrap fixes take their extra entry away again,
so a closed modal is not behind Back. They go back one entry, which leaves a popup with steps of its
own open; hence a count.

## Rejected

- **Holding a Back until the server answers** (the Navigation API's `precommitHandler`), so a refused one
  never moves the URL. Not every browser can, so the path that moves first is needed anyway, and
  `settle` corrects the URL there.
- **`CloseWatcher`** and a modal `<dialog>`, which Android's Back closes with no history entry: not in
  Safari, and a popup is in the URL, so it is an entry.

## Consequences

- **One carrier, free per request**: the URL is never sent with a request, where an unprefixed
  signal or a cookie would ride every one.
- The read path is small and lives at the HTTP layer; the write path is one attribute per variable.
- The Datastar behaviours relied on (round-tripping, the absence of the paid query-string and
  persist plugins) are pinned to the vendored bundle. If a query-string plugin becomes available,
  it replaces our attribute, except for the history entries.
