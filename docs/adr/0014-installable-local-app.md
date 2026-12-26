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

The worker (`sw.ts`) keeps one copy of each page and shows it when the server does not answer. It is
for having something to look at, not for speed: a page load always asks the network first, and a
cached copy would still pay the page's boot. It needs a secure context, as the worker does.

- **A copy is used** when the load fails, when a proxy answers 502 or 504 with nothing behind it, or
  when nothing answered for three seconds. Not on 503, which is also our own answer and true. Only a
  page load is timed; the stream and every post pass through.
- **It is stored** as a page loads, and on a message from the page: when a navigation lands, whose
  page came on the stream so the worker saw no document, and when the page is hidden, so the copy is
  close to what was last seen. That message costs the server a page render and a session nobody
  adopts, at most once a minute per page. The files the page names are stored with it, since a page
  fetched after an edit names some no open page has asked for.
- **Another address is a redirect, never other content under it.** With no copy of a page, the
  worker redirects to the one stored last, `no-store`. Its history and its stream go by its own
  address. The page first asked for is not swapped in later.
- **A copy gets a `conn` of its own**, or two pages opened from one copy would share a session. The
  server knows no such id, so the opening mints an unpainted session and repaints.
- **Coming back is the reconnect every page has.** Datastar retries a first connect that fails like
  a dropped one. Nothing watches for the network.
- **A reload the server orders waits for the server.** It is ordered when the document's head is out
  of date, and a slow server would otherwise be answered for by that same document, in a loop.
  `fhReload` tells the worker first.
- **The banner is the only sign**, and says how old the copy is (`_storedAt`). It is up from the
  start, not from the first failed connect: a server that never answers at all fails nothing. A tap
  already answers "Could not be sent".
- **Copies go with the login**: a copy holds the home's state, so logging out, or a load that ends at
  the login, deletes them all.
- **Old static files go by age**, 90 days. "No copy names it" would lose files named only inside
  others: a stylesheet's fonts, the chart's chunk.

Out of scope throughout: push notifications, background sync, share targets.
