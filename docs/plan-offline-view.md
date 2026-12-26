# Plan: the last page you saw, while there is no connection

Status: questions answered 2026-12-26, nothing built. Builds on ADR 0014, "Deferred: HTML caching, for an offline
view"; the issue is #98.

## What the user gets

Opening the installed app, or loading a page, with no way to reach the server shows the last
stored copy of that page instead of the browser's error page. The connection banner says how old it
is. When the server answers again the page repaints itself with live values.

An open page that loses its connection is not part of this: it already stays on screen under the
banner.

It needs HTTPS (or `localhost`), as every service worker does. The direct port gets nothing.

## How it works

**The worker asks the network first, always.** For a page load it waits for the server, and uses a
stored copy when:

- the request fails;
- the proxy answers 502 or 504, which is what nginx says while the add-on is down. Not 503: that is
  also our own answer (`FHError.unavailable`), and it says something true;
- nothing has answered after 3 seconds and there is a copy. Without a copy it keeps waiting.

Only a page load (`request.mode === "navigate"`) is timed or answered from a copy. The stream and
every post pass through untouched, as today, however long they take.

**Which copy:** the one for that path. If its query differs (another tab chosen), the worker
redirects to the stored address, so the address bar, `path` and the content agree. With no copy of
that path it redirects to the page stored last, and that page is then simply the open one: it is not
swapped for the page first asked for when the connection returns. The redirect is the worker's own
answer, temporary and `no-store`, so the next load of that address asks the server again.
`/edit` and `/auth` never fall back.

**What is stored:** one copy per path, the newest. Only a 200 that was not redirected and holds a
`fhConn('…')` call, which leaves out the login, the "failed to build" page (also a 200) and the
editor's preview (`?edit=1`).

**When it is stored:**

1. On every page load that reached the server, from a clone, so the load is not delayed.
2. When a navigation lands (`fhLanded`). A page reached through a link arrives on the stream, so the
   worker never sees a document for it and must fetch one.
3. When the page is hidden (`visibilitychange`), so the copy is close to what was last seen.

3 also covers the first visit ever, whose document arrived before there was a worker to store it.

2 and 3 are a message from the page to the worker, which fetches the page once more. Each costs the
server one page render, and a session nobody adopts, which the adoption window already reaps. A page
stored less than a minute ago is not fetched again.

**A copy gets a new `conn`.** The worker replaces the id everywhere the document has it (the stream's
address, `fhConn`, the signal). Under an id the server does not know, the opening mints a session that
has painted nothing, and repaints (`Server.adoptOrMint`). No server change.

**Coming back is the reconnect every page already has.** The copy opens its stream as any document
does; the bundle retries a first connect that fails like a dropped one (1 s, doubling to 30 s, and at
once when the page is shown again). The opening then repaints, or orders a reload if the head is out
of date. Nothing in the worker or the page watches for the connection. If the tests show this is not
enough by itself, the fallback to another page is dropped rather than patched.

**The age.** The document carries an empty `_storedAt` signal, which the worker fills in a copy. The
default connection banner adds "showing 18:04" while it is set. A theme with its own
`offlineBanners` can read the same signal.

**The banner is the only sign.** Controls look and behave as always; a tap with no connection already
answers "Could not be sent".

## Two traps

- **A reload loop.** The server orders a reload when a copy's head is out of date. If the server is
  slow just then, the 3 second rule would hand back the same copy, which is told to reload again.
  `fhReload` therefore tells the worker first, and that load waits for the network without a limit.
- **Private data on the device.** A copy holds the home's state. The worker deletes all copies when it
  sees `auth/logout`, and when a page load ends at the login.

## Old files in the cache

`fh-static` only grows today: every release leaves its old scripts and styles. A copy may still need
them, and some are named only inside other files (fonts in a stylesheet, the chart's chunk), so "not
in any stored page" is not a safe rule. Instead each entry records when it was stored, and entries
over 90 days old are dropped after a page load that reached the server. A file still in use is
fetched again once.

## Steps

Each ends green, in one PR:

1. **The worker:** network first, storing, the new `conn`, the fallbacks, the clean-up at logout, and
   the reload rule. `sw.ts` stays one classic script that imports nothing (`vite.config.ts` fails the
   build otherwise).
2. **The page:** `_storedAt` and the banner, and the messages on landing and on hiding.
3. **Old files:** the 90 day rule.
4. **Docs:** rewrite ADR 0014's deferred section as the decision, update the architecture document,
   `writing-dashboards.md` (the signal for a theme's own banner) and `home-addon/DOCS.md` (what is
   shown offline, that it needs HTTPS), then delete this plan.

The tests are browser tests, in a suite of their own: nothing runs the worker today. `SmokeSuite`
blocks service workers on purpose and stays that way, `ServerRoutesSuite` only checks that `/sw.js` is
served, and there is no JavaScript unit test runner to give the worker's choices tests of their own.
By stopping and starting the server rather than Playwright's offline switch, whose
effect on a worker's own requests is unverified:

- first visit ever, page hidden, stop, reload: there is a copy;
- load, stop, reload: the copy and its age are shown;
- start again: live values, and the banner is gone;
- a page never stored, after a stop: the last stored page under its own address; after a start it is
  live without a reload by hand, and the address first asked for loads its own page;
- a page reached only through a link is there after a stop;
- two tabs on the same copy do not share a session;
- a copy with an outdated head reloads once, not in a loop;
- after logout there is no copy.

To check while building: that a phone lets the worker finish its fetch after the app is hidden. If
not, the copy is as old as the last load or navigation, and still correct about its age.

## Not in this plan

- Letting the stream skip the worker (`addRoutes`: Chrome 123, Safari 27, not Firefox). Needs a
  measured cost first.
- Caching pages for speed, sending taps later, push notifications.
