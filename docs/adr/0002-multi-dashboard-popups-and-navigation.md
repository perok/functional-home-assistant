# ADR 0002 — Multiple dashboards, popups, and navigation

- **Status:** Accepted
- **Date:** 2026-06-23
- **Scope:** the dashboard routes, the page card, `components/popup.pkl`

## Context

Three needs arose together: **several dashboards**, each addressable by a slug; **popups** opened by
clicking ordinary components, live only while open; and **cards that navigate** to another
dashboard. Constraints: a popup or a navigation is just another action on a normal click; one SSE
stream per dashboard; phase discipline; one mechanism for popups *and* tabs; a closed popup costs
no render and no push.

## The design

### Dashboards: slug = the entrypoint's key

Every dashboard is a key in the workspace's one entrypoint, `site.pkl`, and that key is its slug
(ADR 0021), served at `/d/:slug`; `/` serves the site's `default`. A document shows exactly one
dashboard for its whole life, so node ids are unique within a dashboard and not slug-prefixed.

### Popups: a variable on the page

A popup is a library layer on ordinary nodes slots; nothing in the core, on the wire or in Scala
says "popup":

- **The page declares `popups`**, a node variable holding the id of the open popup (ADR 0033),
  in history (ADR 0005), `notShadowed()` so nothing below can hide it.
- **A popup is a node with an id**: `c.view.popup("help", body)`; the library derives its own
  (`moreinfo_<domain>_<object id>`). The tap is a choice of that id.
- **`entry.pkl` collects every popup a tap can open** into one match over the variable, a case per
  id; equal content under one id is one case, different content a Pkl error.
- **The dialog is a card**, and **a close is a choice of none**, which changes nothing else (`closePopup`): the
  ✕ is the last button of the popup's header, a section title, a pill with that
  tap; Escape and a tap on the backdrop are the root's own, posting the same call. It goes to the
  dashboard also from a popup opened in another; Back is the way to the first (ADR 0005).
- **Only the open popup can be reached.** `data-fh-modal` on its root (`src/js/modal.ts`) makes the rest
  of the page card `inert` and holds the focus while the element is on the page; closing gives the focus
  back to what opened it. By presence, not by the variable's value, so a name no popup has cannot lock
  the page. A repaint keeps `inert` because the frame carries `data-preserve-attr`. The dialog is
  named by its title, else its entity, else its id.

So a popup is decided as any pick over a variable is: a case no viewer shows costs nothing, opening
one is a variable write that fills one host (ADR 0012), a refresh renders it in
the first HTML, and its content starts with the page's scope. **One popup is on screen at a time**;
a popup may open another, and Back returns to the first.

A tab panel and an if/else branch are cases of a choice the same way (ADRs 0007, 0033): the first
paint renders the picked case, so the selected panel is in the initial HTML with no flash.

### One session per document, over the one SSE stream

The page names its `conn`; Datastar sends it on the SSE GET and in every action, correlating a POST
to its stream. The page has one session for its life. Which dashboard it shows is part of the
session's state (`SessionState.slug`), with everything known of that dashboard: the viewer's
variables, the numbers, what painted it. Live rendering is ADR 0012's.

### One click slot, whole Datastar expressions

A component's click target is a declared call (`@post` of `sse/call/<slug>/<callId>`, ADR 0023) or a
single slot holding a whole Datastar expression, so a popup or a navigation on any card needs no new
template. Every route names its dashboard, so a call is bounded by what that dashboard declares.

**Going somewhere is not an expression at all**: a navigating tap carries an `href`, and a card whose
root can be an `<a>` renders one — middle-click, open-in-new-tab and a click before Datastar has
loaded all work. A root that cannot (a tile's `<article>`) places the same click with no `href`. A
link to the dashboard already open is marked current from a slot read once per renderer.

### Navigation repaints; a page load is the fallback

Going to another dashboard **is one step of the page's session** (`POST sse/navigate`,
`Server.swap`), which starts its state over on the target and repaints the page in place: the old root replaced by the
target's, together with the head elements that changed, in one Datastar event under its view
transition (`Patches.landing`). So the screen never goes blank and never shows the new styles on
the old page, and the old page stays live until that event arrives. The transition starts then,
not at the click, and Datastar does not wait for it: a later frame can apply while the old page is
still in. So whatever needs the new page is in that event too, `fhLanded` (the scroll) included; the
seeded signals follow it, which is fine because the new root carries its values inline. The fade is
120 ms (`core/css.pkl`), not the browser's 250, because the page takes no taps until it ends. **Nothing known
of the old dashboard is worth keeping**: the target opens exactly as a page load of it would, entity
state re-seeded, its popup and tab restored from the URL. Only the session's own numbering goes on,
so nothing the page echoes from before can pass for a number of the new painting.

A step runs alone, so nothing of the dashboard left is sent after the landing, and what was asked
of it (a press, a Back, a pull) and runs later finds another slug and changes nothing. A landing
can still be lost with its stream, and then the page and its session are on different dashboards.
**The page decides**: its path moves in the landing's own event, a reconnect names it, and the
opening starts the session over on that dashboard.

It is decided per click, on the page: a target whose theme loads the same module `scripts` (`reloadHash`,
listed in `_nav`) is repainted, and its head patch carries only what differs from the page's (the
site's theme is the same, so usually the css and the title). Its stylesheets are not fetched
before the post: a new one is added beside the old ones, which go once it loads, so the first
visit to a dashboard with sheets of its own may paint in the old ones for a moment, and later
visits find them cached;
anything else — a theme with other module scripts, a dashboard not served, a refusal, a new tab, a
modifier click, no JS — is a document load of `d/<slug>`. A navigate's `.pageLoad()` always
loads. Back and Forward across dashboards take the same route, carrying the target's query, so a
popup reopens.

**A press shows at once, as a tab's does** (ADR 0025): the click sets the page's ask,
`_path__pending`, to the path it goes to, and a link to a dashboard is lit as the current one while
the ask names it, the renderer's own answer otherwise, so the pressed button lights and the old
one goes dark before any answer. Past 300 ms its glyph spins, as a slow tap's does. The landing
clears the ask; a failed navigation is a page load, which starts clean.

**The scroll offset does not re-derive**, so it is carried: a page holding a streaming fetch is not
back/forward-cache eligible. The shell saves `scrollY` to `sessionStorage`, per tab and per slug,
on `pagehide` and when a navigation leaves, and re-applies it as the last thing in `<body>`, or
when a navigation lands — never in the URL, so a shared link does not land mid-page.

### Tabs are pure composition

A tab group is one `tabs` card whose panel is a match over its variable; **no tabs logic in the
backend** — the runtime reads only structural fills and variables, never a card name.

### The page is a card, and the frame is a card in it

Every dashboard hangs from the **page card** (`core/page.pkl`), which `entry.pkl` builds with two
nodes slots: `body` and `popups`. The body is a **frame card** (`c.frame`): a column at least the
screen's height, a `<header>`, the dashboard's card in `<main>` and a labelled `<nav>`. The bars
are siblings of `<main>`, sticky at the screen's edges, so the theme's padding on `<main>` never
moves them, whether the page scrolls or not (#794). A dashboard writes `card = c.frame(…).nav(…)`
for bars; `entry.pkl` puts a plain frame round any other card, so every page has one `<main>`, and
refuses a frame below the top, which would be a second. Its ids are fixed (`frame`, the card `c`,
the bars `h` and `n`), so adding one moves no id.

The bars are a card's, not the page's: the page knows a body and popups, and a dashboard without
bars carries none on the wire. Nor are they the theme's: a theme reaches the frame only through
`classes` (`fh-main`, `fh-frame-top`, `fh-frame-bottom`). All a theme-written frame ever added was a
container class on `<main>`, and a frame a theme could rewrite was one a theme could break by
dropping a hole. Because the popup host is a node, a restored popup is flash-free. The backend
holds **zero** frame HTML: the document shell around the page (head, Datastar, per-request wiring)
is all that is Scala's.

The page scrolls, not `<main>`: a scrolling `<main>` would let an in-content `.stick("top")` stick
below the header, but it stops a phone's address bar collapsing and moves the per-dashboard scroll
restore off the window. So a `.stick("top")` card sticks at the screen's top, behind a header:
what should stay below the header is placed in it, and the header grows to hold it.

## Rejected

- **A new session per dashboard, handed the page's stream** — built first. It needed a lock against
  the stream's teardown, a detach and a wait before the new session's first frame, a new `conn` the
  page had to receive before anything else, and two registry entries moved mid-stream. The session's
  queue already orders all of it.
- **A dedicated host layout node** — presentation back in Scala; the host belongs in a template.
- **Rendering every tab panel and showing the active one** — hidden panels would receive patches.
- **Stacked popups** — unused; one slot showing one case is what makes a popup an ordinary pick,
  and history stacks them instead.
- **A popup registry with its own runtime path** — a second mechanism beside the pick, with its own
  patching, scope rule and URL parameter.
- **`showModal()`** — needs a script to open, so a popup in the first paint would flash, and it blocks
  the whole document, toasts and connection banners included.
- **A theme-composed popup host component** — inverts the layering (theme → components).

## Consequences

- Open and close are variable writes on the one stream; closed popups are free. A dashboard change
  is a new session on the same stream, or, where the head differs, a new document.
- Repainting is an addition to the page load, never a replacement: nothing may depend on a page
  having navigated in place, so removing the navigate's click leaves every link a plain load. A
  per-device opt-out back to page loads is deferred (#732).
- There is ONE render pipeline: each session renders what it is owed, never a second pass.
- A bar of links between dashboards is a frame card's `nav` (#794), drawn by each dashboard's page;
  one the swap leaves in place is #732.
