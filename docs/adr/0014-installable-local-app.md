# ADR 0014 — The dashboard as an installable local app

- **Status:** Accepted — installability built; HTML caching deferred, as an offline view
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
  and it must not live under the `immutable` tree. Its scope at the root is what HTML caching would
  need.
- **It caches only the immutable trees**, cache-first (a rebuilt bundle is a new URL, so a hit is
  never stale), and passes everything else through — the SSE stream above all.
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

## Deferred: HTML caching, for an offline view

Caching the page is a design for showing the last page when the server cannot be reached, not for
faster navigation: on a LAN the network answers first, and a cached copy still pays the page's
boot (#907). The stream heals a cached copy as it heals any page: resume, repaint or reload.

- **Network-first with a short timeout**, never cache-first: when the server orders a reload
  because the head changed, a cache-first worker would hand back the same head and loop forever.
- **A cache hit carries a fresh `conn`.** The server mints it into the HTML, so a replayed copy
  would put two documents on one session; under a fresh one the opening mints an unpainted session
  and repaints.
- **Needs HTTPS on the intranet**, without which none of this reaches a LAN device.

Out of scope throughout: push notifications, background sync, share targets.
