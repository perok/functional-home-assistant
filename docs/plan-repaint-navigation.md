# Plan: navigating by repaint (#732, navigation part)

Going to another dashboard repaints the page over a new stream instead of loading a new document.
No new document means no boot: no bundle parse, no Datastar init, no DOM built from scratch. The
page load stays: it is the first load, a refresh, a new tab, a page with no JS, and every case
below that falls back.

The site frame and the path variable in #732 (and #794's static frame) are not part of this.

## Decided

- **A navigation is a new session on the new slug, opened by the page's one stream.** It is not
  a slug that changes on a live session, which ADR 0002 rejected: every render path would re-read
  it. The page mints a fresh `conn`, retires the old one with `?prev=` as a reload does (ADR
  0011), and re-points its stream at `sse/dashboard/<slug>/patch`. The opening answers from what
  exists today:
  - a repaint of the root, with the head's patchable part (tokens, inline CSS, `<title>`) patched
    when the `styleHash` differs. This is the path a dashboard edit takes (`Server.swapAnswer`);
  - a reload when the head's unpatchable part differs (`headHash`: linked stylesheets, scripts,
    card scripts, `theme-color`), so the page loads at the new URL as today.

  Access (ADR 0023) is checked by the stream route as for any connect. A refusal falls back to a
  page load, which shows what a page load shows.
- **Built to be removable.** It adds to the page load and replaces none of it: one click handler
  in the shell, one opening case, slug-free body attributes. Deleting the handler leaves every
  link a plain page load, and nothing else may depend on a page having navigated in place.
- **The per-device opt-out is deferred.** The design for it (a `localStorage` flag read only by
  the shell, for devices where a repaint is worse than a load) is in #732. A comment at the
  interception point names it.

## The URL, updated in one place

Today two things write the URL: the mirror (`data-fh-url`, `replaceState`, and `pushState` for
`.inHistory()` variables, ADR 0005) and the browser on a page load. A navigation adds a third, so
it has to own the change whole:

1. **The click pushes the new entry**: `/d/<slug>` with no query (a new dashboard starts at its
   declared values; a link that names values keeps its own query). The entry is marked as a
   navigation's, as the mirror marks its own (`fhPushed`).
2. **The leaving page's mirrors let go without writing.** A mirror that leaves the document drops
   its param (`release` → `setParam(key, "")`). During the repaint that would run against the NEW
   URL, and node ids are not slug-prefixed (ADR 0002), so dashboard A's `v.<id>.<name>` can be
   dashboard B's too: the old page's release would erase the new page's param. The navigation
   empties the mirror registry before the push, so releases from the leaving DOM count against
   nothing.
3. **The new page's mirrors write as they mount**, with `replaceState`, as on any page.
4. **Back and Forward**: `popstate` to an entry of the same dashboard is today's history post
   (ADR 0005). To an entry of another dashboard it is a navigation to that URL, with its query,
   so a popup open there reopens. The history post's URL must stop naming the slug in the body's
   attributes (`sse/history/<slug>`) and take it from the path.

`_query`, which a minted session reads its variables from, is set from the pushed URL before the
stream opens, so the opening sees the new page's query, not the old one's.

## What the server needs

- **An opening case for a page that comes from another dashboard.** The page's cursor belongs to
  the old renderer. Today an unknown `conn` echoing a number the new slug's marker allows would
  RESUME from it, onto a DOM showing another dashboard. The stream says it navigated (a
  `from=<slug>` param, or the cursor sent without its `send`), and the opening then compares
  heads: repaint with head patches, or reload. Never resume.
- **Slug-free body attributes.** What the body bakes with the slug (`data-init`, the history
  post, `fhScroll(slug)`) moves to the path or to the opening frame, so a repaint of the root
  leaves no attribute naming the old dashboard.

## Steps

0. **Measure.** On the oldest target device (iPadOS 15), time a dashboard-to-dashboard page load
   against a full repaint over an open stream (the repaint is what a dashboard edit sends today).
   If the page load is as fast, stop here and record it in `docs/experiments.md`.
1. Server: the navigated opening (never resume across slugs), slug-free body attributes. Tests:
   a connect from another dashboard's page repaints or reloads by head, never resumes.
2. Shell: intercept a plain click on a dashboard link (no modifier keys, no `target`), push the
   URL, empty the mirror registry, re-point the stream; Back/Forward across dashboards; scroll
   restored per slug after the repaint. Smoke test: navigate, Back, Forward, a popup on the
   target, a link to a dashboard with another head (reloads).
3. Docs: ADR 0002 ("Navigation is a real page load" becomes "navigation repaints; a page load is
   the fallback"), ADR 0005 (the URL's third writer), ADR 0011 (the navigated opening),
   `architecture-rendering-pipeline.md` ("A browser opens a dashboard"), `writing-dashboards.md`
   if a reader sees a difference. Then delete this plan.

## Open

- **Q1. Who navigates by repaint?** Read as: every page with JS, the per-device opt-out back to
  page loads deferred. Or the reverse: page loads stay the default and the repaint is the opt-in.
- **Q2. Card scripts are in `headHash`.** Two dashboards with different cards usually differ
  there (a slider's gesture script), so most navigations would reload. Options: card scripts move
  to the patchable part (a script element patched in; only safe if each card's script is
  idempotent), or a page may keep scripts it does not need, so only a script the new page lacks
  reloads.
