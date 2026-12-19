# Plan: navigating by repaint (#732, navigation part)

Going to another dashboard repaints the page over the stream it already has, instead of loading
a new document. The page never goes blank: the root is replaced in place, with a view transition
where the browser has one; the shell's state (banners, a pending toast) carries over; no new
document means no boot (no bundle parse, no Datastar init); and the stream and its connection
stay open. It is best effort: whatever cannot be done in place reloads, as today. The page load
stays: it is the first load, a refresh, a new tab, a page with no JS, and every fallback.

**No other behaviour changes.** A page that never navigates behaves exactly as today: the same
opening, resume, repaint, reload, linger and taps.

The site frame and the path variable in #732 (and #794's static frame) are not part of this.

## Decided

- **One stream per page for its whole life; a session per dashboard.** The SSE stream is the
  page's (server to page, one way); what goes the other way is a POST, as every tap is today. A
  session still shows one dashboard for its whole life, so no render path re-reads a slug that can
  change (ADR 0002's objection). A navigation moves the page's stream from one session to the next:
  1. The navigate intent POSTs the target (with the page's `conn`). The server checks access to
     it (ADR 0023) as for any request naming a dashboard.
  2. It creates the target's session, moves the stream's outlet to it and retires the old one,
     whose frames end there.
  3. The new session's opening runs on that stream: a replace of the root, the head's patchable
     part (tokens, inline CSS, `<title>`) when the `styleHash` differs, the card-script set, and
     signals for the new `conn`, the cursor, the committed choices and the page's path. A head
     whose unpatchable part (`headHash`) differs is answered with a reload at the target's URL,
     as an edit is today (`Server.swapAnswer`).

  A refusal answers as any refused action does (ADR 0024), and the page falls back to a page load
  of the target.
- **The stream splits into the page's part and the session's.** The page's: the outlet, the
  keepalive, HA health. The session's, swapped as one: the pull on each change, access
  revocation, the renderer-change reload, the tenure. Today `sseStream` builds both once, from
  the slug in its URL.
- **Only navigation intents navigate by repaint.** `c.view.navigate(slug)` is the one intent and
  names its target (`page`, `core/tap.pkl`). Its click becomes the repaint navigation and its
  `href` stays, so a new tab, middle-click and no-JS still load the page. No other `<a>` is
  touched: nothing intercepts links in general.
- **The build decides per intent.** Each intent names its target, so the build knows whether the
  target's unpatchable head matches this dashboard's (the same theme) and renders the link as a
  repaint or as a plain page load, with no round trip to find out. An intent can force a page
  load. The opening's head check stays as the safety net for a target edited since the page was
  built.
- **A navigation replaces the root, it does not morph it.** Datastar's `mode replace` on the page
  root: a morph matches by id, and node ids are not slug-prefixed, so dashboard B's `n12` would
  inherit dashboard A's `n12`'s focus, input value or scroll. A fresh tree is what a page load
  gives. A dashboard edit keeps the morph, which keeps that state on purpose. The replace asks
  for `useViewTransition`; a browser without `document.startViewTransition` (iPadOS 15's Safari)
  swaps instantly, never blank.
- **Not gated on a measurement.** The value is the transition and the page staying up, not only
  speed; a slow device that does worse is what the deferred opt-out is for.
- **Every page with JS navigates by repaint.** The per-device opt-out back to page loads is
  deferred: its design (a `localStorage` flag read only by the shell) is in #732, and a comment at
  the interception point names it.
- **Built to be removable.** It adds to the page load and replaces none of it. The stream split
  and card scripts stand on their own; navigation itself is the navigate intent's click and one
  POST route. Removing the click leaves every link a plain page load, and nothing else may depend
  on a page having navigated in place.

## Card scripts: installed, never a reason to reload

A card's `script` is in `headHash` today, so two dashboards with different cards (one has a
slider, one does not) would reload on every navigation between them, and an edit to a card's
script reloads every open page. Running a script again is no fix: the slider's adds its document
listeners twice and commits every gesture twice. The rule for card scripts becomes:

- **A card script is a setup that returns its undo.** The server wraps it as
  `install("<card>", "<version>", () => { … })`. The slider returns a function removing its five
  listeners; the wheel `() => delete window.fhWheel`.
- **Keyed by card name, with a version** (a hash of the text) that says whether the code changed.
- **Every opening states the set the page should run** — a page load, a navigation, an edit.
  Same name and version: nothing runs. A new version: the old undo, then the new setup. A name
  outside the set: undone. So after a navigation the page runs exactly what a fresh load of the
  target would, and an edited script swaps in without a reload or a second copy.
- **A script belongs to one card.** Two cards with the same script text is a build error; a card
  that wants another's behaviour reuses that card. (`cardScripts` dedups by text today; nothing
  shares one.)
- Card scripts leave `headHash`. What is left there is the theme's: linked stylesheets, theme
  scripts, `theme-color`.

`core/node.pkl`'s `script` doc and `writing-components.md` carry the rule for authors.

## The URL, updated in one place

Today two things write the URL: the mirror (`data-fh-url`, `replaceState`, and `pushState` for
`.inHistory()` variables, ADR 0005) and the browser on a page load. A navigation adds a third, so
it has to own the change whole:

1. **The URL follows the server's commit**, as ADR 0005's history variables do: the navigated
   opening carries the page's path, and the page pushes `/d/<slug>` when it lands, marked as its
   own entry (`fhPushed`). A refused navigation leaves no entry. A new dashboard starts at its
   declared values, so the pushed URL has no query until its mirrors write one.
2. **The leaving page's mirrors let go without writing.** A mirror that leaves the document drops
   its param (`release` → `setParam(key, "")`). During the replace that would run against the NEW
   URL, and node ids are not slug-prefixed, so dashboard A's `v.<id>.<name>` can be dashboard B's
   too: the old page's release would erase the new page's param. The navigation empties the
   mirror registry first, so releases from the leaving DOM count against nothing.
3. **The new page's mirrors write as they mount**, with `replaceState`, as on any page.
4. **Back and Forward are one request with no slug in it.** The page posts its path and query, as
   it posts its query today (ADR 0005). The same dashboard restores as today; another dashboard
   is a navigation on the same stream, to that URL's query, so a popup open there reopens.

## What the server needs

- **A stream whose slug comes from its session.** The stream URL stops naming the slug, or stops
  being trusted for it: a retry after a navigation carries the new `conn` (`Server.connOf` reads
  the live signal first), and the session it names decides the dashboard. A session the server
  no longer has (a restart) takes its slug from the page's path, carried as `_query` carries the
  query today.
- **The navigated opening**: never a resume across dashboards (the page's cursor is the old
  renderer's), a replace of the root, the card-script set, or a reload by head.
- **Slug-free body attributes.** What the body bakes with the slug (`data-init`, the Back post,
  `fhScroll(slug)`) moves to the path or to the opening frame, so after a replace no attribute
  names the old dashboard.

## Steps

1. **The stream split.** The page's part and the session's part of `sseStream`, the slug from the
   session, slug-free body attributes. No behaviour changes: the existing suites stay green
   unchanged, and a test moves a stream from one session to another and checks the old one sends
   nothing after the move and a retry adopts the new one.
2. **Card scripts installed.** The registry in the shell, the server's wrapping, the set in every
   opening, the one-card-per-script build check, card scripts out of `headHash`; the slider and
   wheel scripts return their undo. Tests: an edit to a card's script swaps it without a reload
   and leaves one copy running; a script shared by two cards fails the build.
3. **Navigation.** The POST route, the navigated opening, the URL pushed on commit, the mirror
   registry emptied, the one Back request; the build's per-intent decision and the override;
   scroll restored per slug after the replace. Smoke test: navigate, Back, Forward, a popup on
   the target, a target with another theme (a reload), a refused target (a page load), a slider
   dragged after navigating to it.
4. **Docs:** ADR 0002 ("Navigation is a real page load" becomes "navigation repaints; a page load
   is the fallback"), ADR 0005 (the URL's third writer), ADR 0011 (the navigated opening), ADR
   0020 or a new one for the card-script rule (ask first), `architecture-rendering-pipeline.md`
   ("A browser opens a dashboard"), `writing-components.md` (the script rule),
   `writing-dashboards.md` (the override). Then delete this plan; the Later items become issues.

## Later

- **Per-cell setup for cards that keep state (D).** An optional `connect` on a card, run per cell
  as it enters the page and undone as it leaves, through one Datastar attribute of our own
  (`data-fh-card="<card>"`) the renderer puts on that card's cells. State is the function's
  locals: kept across a morph that keeps the cell, new when the cell is replaced, reset by an
  edit. It reuses the install registry and the opening's set; a card without `connect` sees no
  difference.
- **`localStorage` as a fourth carrier** beside ADR 0005's URL, `_` signals and
  `sessionStorage`: per device, survives a reload, never in a link, never sent. Waiting on it: the
  per-device opt-out (#732) and D's state where a device should remember it. It needs a rule for
  what may go there: not a choice a viewer should be able to share (a node variable), never an
  entity's value.
