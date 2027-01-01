# ADR 0014 — The dashboard as an installable local app

- **Status:** Accepted — built, with the last page shown while offline
- **Date:** 2026-08-13
- **Scope:** the server's static routes, the frontend build

## Context

Installing the dashboard gives a standalone window and a home-screen entry. On the local network
there is no "deployment": one server serves the whole app, and "install" is a client-side
affordance. What shapes the design:

- The page is **server-rendered per request** with live state baked in; there is no static
  `index.html` to precache. The document **carries its own resume anchor** (the cursor on its SSE
  URL), so a cached document would be healed by its stream (ADR 0011).
- The static bundles are already served `immutable`.
- The live stream and every action must never be intercepted by a service worker.
- **Service workers register only on secure contexts** — HTTPS or `localhost`. The direct port is
  plain HTTP, so installability works over the HA ingress (HTTPS) or `localhost`, and every caching
  idea inherits that limit.

## Decision

Installability is a small, explicitly allowed surface: a manifest, icons and a service worker
served at **fixed root-level URLs** with `Cache-Control: no-cache`, plus two lines in the page
head. Nothing in the rendering pipeline changes.

- **The service worker is a build output at a fixed name.** The browser checks for SW updates at
  the registered URL, so a content-hashed name would strand every install on its first version;
  and it must not live under the `immutable` tree. Its scope at the root is what
  keeping pages needs.
- **It caches the immutable trees**, cache-first (a rebuilt bundle is a new URL, so a hit is never
  stale), keeps the last copy of each page (below), and passes everything else through — the SSE
  stream above all.
- **Every PWA file is `no-cache`, never `immutable`**: fixed names, so `immutable` would strand
  every client on the first deployed version. The routes are an allowlist by name.
- **Registration is guarded by `isSecureContext` and silent on failure**: re-registering on every
  load is the update check, and nothing a page does can uninstall a live worker.
- **The manifest's colours follow the dashboard served at `/`.** `background_color` has no
  per-page equivalent (it paints before any document exists), and an installed app on Chrome takes
  its status bar from the manifest's `theme_color`, ignoring the page's meta, so the manifest is the
  only channel there. Both are emitted for dark mode too (`color_scheme_dark`), and the bare values
  are **pinned to the dark palette** while Chrome ignores the override: on Chrome base-dark costs a
  light-mode phone a dark bar, base-light a dark-mode phone a white stripe. It is a trade at
  Safari's expense (WebKit does implement it); flip it when Chrome ships, which a test makes go red
  on purpose. An installed app picks up manifest changes days later.

## Alternatives rejected

- **Installing from a public HTTPS origin and rerouting to the LAN** — a worker's scope is its own
  origin, and HTTPS-to-HTTP fetches are blocked as mixed content. A private CA or an internal-domain
  certificate is the workable route (issue #98).
- **Workbox or a PWA plugin** — a tiny hand-rolled worker needs nothing they offer.
- **A committed static `sw.js`** — the worker is built exactly like the page shell, and caching
  HTML would need build knowledge in it.
- **Precaching the bundles at install** — the HTTP cache already serves repeat loads; measure first.

## The last page, while the server cannot be reached

The worker (`sw.ts`) keeps one copy of each page, to have something to look at while the server does
not answer. It needs a secure context, as the worker does. What the rest follows from:

1. **The server comes first.** A copy is shown only when the server cannot be reached, never to make a
   load faster: every page load asks the network first.
2. **A copy costs the server nothing.** It is a page the browser loaded anyway. The worker makes no
   request in order to have one.
3. **A copy never passes for the live page.** The banner is up from the start and says how old it is.
4. **Offline is for looking.** A tap fails at once and says so; nothing is queued for later.
5. **Coming back is the reconnect every page has.** A copy has no recovery of its own, and nothing
   watches for the network.
6. **An address shows only its own page.** Where that has no copy, the browser is sent to one that has.
7. **A copy goes with the login.** It holds the home's state.

How each is kept:

- **Cannot be reached** is a load that fails, a proxy's 502 or 504 with nothing behind it, or no
  answer for three seconds. Not 503, which is also our own answer and true. Only a page load is timed.
- **A page a navigation brought has no copy**: it came on the stream, and one would take a second
  render. So a copy is as old as the last page load.
- **The banner does not wait for a failed connect**: a server that never answers at all fails nothing.
  The age is `_storedAt`.
- **A copy gets a `conn` of its own**, or two pages opened from one copy would share a session. The
  server knows no such id, so the opening mints an unpainted session and repaints. Datastar retries a
  first connect that fails like a dropped one.
- **The way to another copy is a redirect**, `no-store`, to the page stored last: its history and its
  stream go by its own address. The page first asked for is not swapped in later.
- **A reload the server orders waits for the server**, however long. It is ordered when the document's
  head is out of date, and a slow server would otherwise be answered for by that same document, in a
  loop. `fhReload` tells the worker, which cannot count on hearing it before the load.
- **Logging out, or a load that ends at the login, deletes every copy.**
- **Old static files go by age**, 90 days. "No copy names it" would lose files named only inside
  others: a stylesheet's fonts, the chart's chunk.

Out of scope throughout: push notifications, background sync, share targets.
