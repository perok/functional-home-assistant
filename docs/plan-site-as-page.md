# Plan: the site is the page (#732)

A site declares one frame (header, nav, `<main>`), and a dashboard is what `<main>` shows. Going to
another dashboard changes `<main>` and leaves the bars alone: they are not sent again, they stay
live, and a popup or a drag in them survives.

**State:** proposed 2026-12-23, nothing built. The questions at the end need an answer first.
Branch `site-as-page-plan`, on `stream-unbuffered` (#842).

## What it buys, and what it does not

- **One frame for the site.** Today a workspace wraps each dashboard itself
  (`docs/writing-dashboards.md`, `withFloors`), and every dashboard carries, renders and sends its
  own copy of the bars.
- **The bars outlive a navigation.**
- **Nesting becomes possible** (`/d/<floor>/<room>`): the same split, once more.
- **Not speed.** A navigation is 30–50 ms at the server, and most of the rest is sending and
  applying the dashboard's own HTML, which this does not shrink.

If only the first point matters, a smaller change gives it: `site.pkl` gets a `frame`, and the build
composes it into every dashboard. The runtime does not change, and a navigation still replaces the
whole page. See question 1.

## The shape

**A page is a list of parts, outermost first.** A part is one renderer and one session on it. Today
every page is one part. With this there are normally two: the site's frame, then the dashboard.

```
page (conn, tenure, outlet, HA health)
 ├─ part 1: the frame       own renderer, step, doorbell, session, access, calls
 └─ part 2: the dashboard   the same, all its own; rendered into part 1's <main>
```

**One rule for every change of page.** Compare the new list with the old one, keep the parts that
are the same from the outside in, and replace everything from the first that differs. It covers:

- another dashboard: the frame stays, `<main>` is replaced;
- a dashboard with another theme, or one with its own `c.frame`: everything is replaced, as today;
- an edit to a dashboard: its part repaints. An edit to the frame: the whole page does;
- a reconnect: the outermost part that cannot resume repaints, with everything inside it.

### Why not one renderer for the whole site

It is the other option #732 names. It loses what the per-dashboard split gives:

- one dashboard that does not build would take the others with it (ADR 0018, ADR 0021);
- any edit would swap the renderer, and so repaint every open page;
- access and the declared calls are per dashboard (ADR 0023), and would have to be checked per
  region inside one renderer;
- every id would need a dashboard's prefix, which moves every `v.` link and stored scroll offset.

With parts each of these stays as it is.

## What the issue asked to settle

**Ids.** A dashboard keeps `root`, `c` and `popups`, so no link or golden of a dashboard's own nodes
moves. The frame's ids all get the prefix `site_`, added where ids are minted (`Dashboard.scala`,
`authoredId`), an author's own ids and a popup's included. A dashboard id starting with `site_` is a
build error. Two dashboards are never in the document together, since the new one replaces the old.

**Popups.** Each part collects and hosts its own, so two dashboards sharing a popup id never meet.
The dashboard's `popups` element is then inside `<main>`. Its backdrop is `position:fixed` with
`z-index:100` against the bars' 5, which works as long as no theme makes `<main>` a stacking
context; a smoke test holds that. A popup opened from a bar is the frame's, at `v.site_root.popups`.

**#796's session swap or a region swap.** One stays: replacing a part. The page's `conn` now lives as
long as the page, so what goes is the new `conn` per navigation, and with it registering and
unregistering sessions mid-stream (`Server.swappedTo`, `Sessions.bindStream`/`unbindStream`).
A press left over from the old dashboard is refused by its slug: every call names one, and
`WrongSlugMessage` already exists.

**The slug as a variable.** The frame part declares `path`, read like any variable, so a nav button
is lit by `path.valueIs(…)` as a tab is, in the first HTML too. Its signals are the `_path` and
`_path__pending` the page already has. It is **written** by `POST sse/navigate`, not by a declared
`SetVar`: a variable's values are checked against readers known at build, while the dashboards
change at run time, and the answer also depends on access and the target's scripts. The
`dashboard_slug == '…'` reading behind `fh-current-dashboard` goes for links in the frame. A link
inside a dashboard keeps it, since there it is a constant.

**Access.** The frame has its own rule, `frame { access = … }`, else the site's. A viewer it refuses
gets the library's plain frame, with no bars, around a dashboard they may see. So a public
dashboard never shows a header reading the house to someone not logged in. A call from a bar is
checked against the frame's own declared calls, at `sse/call/_site/<id>`; `_site` is refused as a
dashboard's key, so it is never a page.

**Themes.** Class names are swapped for the theme's at compile, so the frame is compiled once per
distinct theme in use, usually one. Two dashboards share a frame part when they wear one theme.

**The head** (styles, scripts, title) is worked out from the whole list, each card's CSS and script
once. The title is the innermost part's. `patchHash` is that head's hash.

**The cursor.** Each part keeps its own numbers, because each has its own step and snapshot. So the
page echoes a number per part, and each send names the part it is for. `Opening.of` is asked per
part.

**A dashboard that failed to build** keeps today's error page, a document of its own, reached by a
page load. A frame that failed to build is treated as `site.pkl` failing to evaluate: every
dashboard using it shows the error.

**A dashboard with its own `c.frame`** keeps it, and its page is one part. The issue says to refuse
it; allowing it means no workspace has to change on upgrade, and it is how one dashboard gets
another header.

**Nesting.** The server's list has no fixed length and the comparison does not care about depth.
Only two levels are built: `slugAt` still refuses a second path segment, and Pkl has no way to
declare a `<main>` inside a dashboard. Those two are the later work.

## What an author writes

```pkl
amends "@fh-dashboard/site.pkl"

frame {
  nav = floors          // a row of c.view.navigate buttons
}

dashboards {
  ["home"] { card = … } // no c.frame
}
```

`frame` defaults to the plain one, so there is one path: `entry.pkl` stops wrapping, and the server
always puts a dashboard without its own frame into the site's. A dashboard pushed alone takes the
frame from the site it joins, as it does the theme (`Site.Defaults`).

## Steps

Each is a branch that is green at its end, stacked, with its docs in the same commits.

**1. A page and its sessions are two things.** Split today's `Session`: what is the tab's (`conn`,
tenure, linger, outlet, HA health) becomes `Page`, holding a list of sessions, still always one. A
navigation keeps `conn` and replaces the session. No byte on the wire changes except that `conn` no
longer moves.
*Tests:* `PageStreamSuite`, `SessionLifecycleSuite` and the oracle hold the behaviour. New: a press
sent just before a navigation is refused, and a stream that ends mid-navigation leaves nothing held.
*Docs:* ADR 0002 (its rejection of "the body under the same session" is rewritten), ADR 0011,
architecture §1 and §2.

**2. Head and cursor from a list.** The head is worked out from a list of renderers, and the cursor
carries a number per part. Still one part, so pages stay the same apart from the cursor's shape. A
page open across the upgrade sends the old shape and is repainted.
*Tests:* `OpeningSuite`'s table gets rows for two parts: inner resumes and outer repaints, and the
reverse.

**3. The site's frame.** `frame` in `site.pkl`, on the wire once; `entry.pkl` stops wrapping; the
frame's renderer per theme, its step, access and calls; its `<main>` hole, which writes the next
part; the `site_` prefix. A page now has two parts, pulls for both, and a navigation still replaces
everything.
*Tests:* the oracle gets a site with a frame that has live cards, a popup and a variable, plus edits
to either part. Access: a public dashboard under a frame that needs login. A failed frame.
*Goldens:* only the frame's wrapper moves out of each dashboard; checked with
`dashboardGoldensVs`.
*Docs:* ADRs 0002, 0018, 0021, 0023, `terminology.md` (**part**; **frame card** changes),
`writing-dashboards.md`.

**4. A navigation keeps the frame.** The comparison above, the landing replacing only what `<main>`
holds, and `path` as the frame's variable.
*Tests:* across a navigation the bar's element is the same DOM node, a popup in the frame stays
open, and a change to a bar's entity during the landing is not lost (the `behind` hold in
`shell.ts` covers the whole page). Back and Forward move `<main>` only.
*Docs:* ADRs 0002, 0005, 0033, architecture §2.

**5. Finish.** Rewrite `withFloors` in the guide, move the workspace to `frame`, delete this plan,
close #732 and open an issue for nesting.

## Measured on the way

- Steps 1–3: `RenderBench` `page`, `pageServe`, `viewerPull`, `resumeSignalsFanout` and
  `SessionStepBench`, before and after. No row worse outside noise.
- Step 3 adds one more session per tab and one more step fiber per theme. An idle page must not
  wake more often: a change only the dashboard reads must not ring the frame's doorbell.
- Step 4: bytes of a landing before and after, on the workspace's own dashboards.

## Risks

- **Step 1 touches the code with the most past races** (teardown against swap, #801). That is why it
  comes first and alone, with nothing new for a viewer.
- **Two sessions share one outlet.** Each keeps its own order, but a value both show arrives in two
  sends, so for a moment they may differ. Accepted: both end on the latest value.
- **Back on a page with two parts** posts one query, and both parts take their own `v.` params from
  it. The held Back is answered only once both have.

## Questions

1. **All of it, or only the frame in Pkl?** The small version needs no runtime change and gives
   "write the bars once". *Recommended: all of it if you want nesting or live bars that stay;
   otherwise the small version.* Its `frame` in `site.pkl` is written the same way, but its build
   step would be thrown away by step 3.
2. **Should a dashboard with its own `c.frame` be allowed?** *Recommended: yes.* Refusing it is one
   shape fewer, but breaks every workspace that wraps its own.
3. **What should a viewer see whom the frame's access refuses?** *Recommended: a plain frame without
   bars.* Letting the frame follow the dashboard's rule instead would let a public page's visitor
   read and press whatever is in the bars.
4. **Should a failed dashboard's error show inside the frame, with the nav still there?**
   *Recommended: not in this plan.* The error page has no session, and mixing it in is a third kind
   of part.

## Out of scope

- Nesting beyond the two levels.
- The per-device opt-out of repaint navigation, and cached HTML for offline use (both on #732).
- A page load for a theme with other module scripts stays as it is.
