# Plan: navigating by repaint (#732, navigation part)

Going to another dashboard repaints the page over a new stream instead of loading a new document.
The page never goes blank: the root is replaced in place, with a view transition where the
browser has one; the shell's state (banners, a pending toast) carries over; and no new document
means no boot: no bundle parse, no Datastar init. Over HA's ingress the new stream shares the open
HTTP/2 connection. The page load stays: it is the first load, a refresh, a new tab, a page with no
JS, and every case below that falls back.

The site frame and the path variable in #732 (and #794's static frame) are not part of this.

## Decided

- **A navigation is a new session on the new slug, opened by the page's one stream.** It is not
  a slug that changes on a live session, which ADR 0002 rejected: every render path would re-read
  it. The page mints a fresh `conn`, retires the old one with `?prev=` as a reload does (ADR
  0011), and re-points its stream at `sse/dashboard/<slug>/patch`. The opening answers from what
  exists today: a repaint of the root, with the head's patchable part (tokens, inline CSS,
  `<title>`) patched when the `styleHash` differs, as a dashboard edit does
  (`Server.swapAnswer`); or a reload when the head's unpatchable part (`headHash`) differs.

  Access (ADR 0023) is checked by the stream route as for any connect. A refusal falls back to a
  page load, which shows what a page load shows.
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
- **Built to be removable.** It adds to the page load and replaces none of it: the navigate
  intent's click, one opening case, slug-free body attributes. Removing the click leaves every
  link a plain page load, and nothing else may depend on a page having navigated in place.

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

1. **The click pushes the new entry**: `/d/<slug>` with no query (a new dashboard starts at its
   declared values). The entry is marked as a navigation's, as the mirror marks its own
   (`fhPushed`).
2. **The leaving page's mirrors let go without writing.** A mirror that leaves the document drops
   its param (`release` → `setParam(key, "")`). During the repaint that would run against the NEW
   URL, and node ids are not slug-prefixed, so dashboard A's `v.<id>.<name>` can be dashboard B's
   too: the old page's release would erase the new page's param. The navigation empties the
   mirror registry before the push, so releases from the leaving DOM count against nothing.
3. **The new page's mirrors write as they mount**, with `replaceState`, as on any page.
4. **Back and Forward**: `popstate` to an entry of the same dashboard is today's history post
   (ADR 0005). To an entry of another dashboard it is a navigation to that URL, with its query,
   so a popup open there reopens. The history post's URL stops naming the slug in the body's
   attributes (`sse/history/<slug>`) and takes it from the path.

`_query`, which a minted session reads its variables from, is set from the pushed URL before the
stream opens, so the opening sees the new page's query, not the old one's.

## What the server needs

- **An opening case for a page that comes from another dashboard.** The page's cursor belongs to
  the old renderer. Today an unknown `conn` echoing a number the new slug's marker allows would
  RESUME from it, onto a DOM showing another dashboard. The stream says it navigated (a
  `from=<slug>` param, or the cursor sent without its `send`), and the opening then compares
  heads: replace with head patches and the card-script set, or reload. Never resume.
- **Slug-free body attributes.** What the body bakes with the slug (`data-init`, the history
  post, `fhScroll(slug)`) moves to the path or to the opening frame, so a repaint of the root
  leaves no attribute naming the old dashboard.

## Steps

1. **Card scripts installed.** The registry in the shell, the server's wrapping, the set in every
   opening, the one-card-per-script build check, card scripts out of `headHash`; the slider and
   wheel scripts return their undo. Tests: an edit to a card's script swaps it without a reload
   and leaves one copy running; a script shared by two cards fails the build.
2. **Server: the navigated opening** (never resume across slugs, replace mode, the card-script
   set) and slug-free body attributes. Tests: a connect from another dashboard's page replaces or
   reloads by head, never resumes.
3. **The navigate intent.** The build's per-intent decision and the override; the click pushes
   the URL, empties the mirror registry and re-points the stream; Back/Forward across dashboards;
   scroll restored per slug after the repaint. Smoke test: navigate, Back, Forward, a popup on
   the target, a target with another theme (a page load), a slider dragged after navigating to
   it.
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
