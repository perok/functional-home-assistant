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

### The keys an author writes are the URL

Every page is a path of keys, from the workspace's one entrypoint, `site.pkl`, inwards (ADR 0021):
`/d/<key>`, or `/d/<key>/<key>` for an island inside another (below). `/` serves the site's `default`.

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
- **A question before a tap is a popup** (`c.view.confirmPopup`). Its Yes is that tap and then the
  close, `tap.then(closePopup())` (ADR 0019), so the popup stays, with the reason, when HA refuses. Its
  id is a hash of the question and the call.
- **Only the open popup can be reached.** `data-fh-modal` on its root (`src/js/modal.ts`) makes the rest
  of the page card `inert` and holds the focus while the element is on the page; closing gives the focus
  back to what opened it. By presence, not by the variable's value, so a name no popup has cannot lock
  the page. A repaint keeps `inert` because what is blocked carries `data-preserve-attr`. The dialog is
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
session's state (`PagePart`), with everything known of that dashboard: the viewer's
variables, the numbers, what painted it. Live rendering is ADR 0012's.

### One click slot, whole Datastar expressions

A component's click target is a declared call (`@post` of `sse/call/<slug>/<callId>`, ADR 0023) or a
single slot holding a whole Datastar expression, so a popup or a navigation on any card needs no new
template. Every route names its dashboard, so a call is bounded by what that dashboard declares.

**Going somewhere is not an expression at all**: a navigating tap carries an `href`, and a card whose
root can be an `<a>` renders one — middle-click, open-in-new-tab and a click before Datastar has
loaded all work. A root that cannot (a tile's `<article>`) places the same click with no `href`. A
link to the dashboard already open is marked current, off the page's own path (below).

### Navigation repaints; a page load is the fallback

Going to another dashboard **is one step of the page's session** (`POST sse/navigate`,
`PageStreams.swap`), which starts its state over on the target and repaints the page in place. What it sends is
an ordinary send (ADR 0017): the values the new HTML reads, the page's path among them; the HTML, the old
dashboard's root replaced by the target's together with the head elements that changed, in one Datastar
event under its view transition (`Patches.landing`); the receipt. So the screen never goes blank and never
shows the new styles on the old page, and the old page stays live until that event arrives. The transition
starts then, not at the click, and Datastar does not wait for it, so the page holds what arrives behind it
until it is in (`shell.ts`). The fade is 120 ms (`core/css.pkl`), not the browser's 250, because the page
takes no taps until it ends.

**The server sends no script to run.** The browser follows two facts: `_path`, ahead of the HTML, is the
page being sent, and the receipt says it is in. At a receipt with another `_path` than the address, the
page moves the address (unless Back already did), restores the scroll and ends the press
(`datastar.ts`, `arrive`). Nor does anything around the page change in the answer: a link lights itself.
**Nothing known
of the old dashboard is worth keeping**: the target opens exactly as a page load of it would, entity
state re-seeded, its popup and tab restored from the URL. Only the session's own numbering goes on,
so nothing the page echoes from before can pass for a number of the new painting.

**What both pages share stays** (`SessionSteps.navigate`): the two are compared from the outside in,
and the parts of one name, painted by the renderer that serves them now, go on up to the first that
differs. Their elements are not sent, their popup, choices and drag survive, and their numbers go on,
so no change to a bar is lost behind the landing. What is inside the last of them is replaced: by
the islands the path goes on to, or by nothing. Where the path only spells out what a default already
showed, nothing is painted and the URL moves. A Back moves the history variables of the parts that
stay to the entry's, a tap leaves them.

**Where the page is, any island can read**: `page_path`, `upstairs/bedroom`, with the defaults
filled in. It is one variable, the page's, which the session sets and no viewer can. That is how a
link is lit: when the page is at what it goes to, or inside it. The first HTML says so for a browser
without JS, and from then on the browser reads it off the variable's own signals, as a tab bar does its
tab's (ADR 0033), so a navigation sends nothing for the links that stay.

A step runs alone, so nothing of the dashboard left is sent after the landing, and what was asked
of it (a press, a Back, a pull) and runs later finds another slug and changes nothing. A landing
can still be lost with its stream, and then the page and its session are on different dashboards.
**The page decides**: a reconnect names the `_path` it was last told, and the opening starts the session
over on that dashboard. The path comes ahead of its HTML, so a page can name one whose HTML was lost: the
numbers in its cursor count only where the last receipt it applied was that page's too
(`PageWire.cursorAt`), and otherwise the page is repainted.

It is decided per click, on the page: a target listed in `_nav` is repainted, and its head patch
carries only what differs from the head the page was last sent, which is the title: the styles, the
scripts and the banners are the site's (ADR 0020), so more goes only where an edit came between. What is listed shares the page's module `scripts` (`reloadHash`), which only an edit of the
site's theme since the page loaded can change. A stylesheet such an edit adds goes in beside the old
ones, which go once it loads;
anything else — other module scripts, a dashboard not served, a refusal, a new tab, a
modifier click, no JS — is a document load of `d/<path>`. Back and Forward across dashboards take the same route, carrying the target's query, so a
popup reopens.

**A navigate is a link, and nothing else**: `<a href="d/<path>">`, with no handler of its own. One
listener on the document (`fhFollow`, `PageShell.followCall`) takes over a plain click on any such link,
so one in a card somebody wrote repaints too, and the browser follows every other. Only a card whose
root cannot be an `<a>`, since it holds controls, calls the same code from its own click. The browser's
Navigation API would catch these clicks as well, but the tablets on people's walls are too old for it.

**A press shows at once, as a tab's does** (ADR 0025): the click sets `page_path`'s ask to the path it
goes to, so the pressed button lights and the old one goes dark before any answer. Past 300 ms its glyph
spins, as a slow tap's does. The receipt commits the path, which ends the ask; a failed navigation is a page
load, which starts clean. A press on the link to the very page shown does nothing.

**The scroll offset does not re-derive**, so it is carried: a page holding a streaming fetch is not
back/forward-cache eligible. The shell saves `scrollY` to `sessionStorage`, per tab and per page,
on `pagehide` and at a navigating press, and re-applies it as the last thing in `<body>`, or
when a navigation lands — never in the URL, so a shared link does not land mid-page.

### Tabs are pure composition

A tab group is one `tabs` card whose panel is a match over its variable; **no tabs logic in the
backend** — the runtime reads only structural fills and variables, never a card name.

### A page is a chain of islands

What the decisions below follow from, and what a later idea is held to:

1. **An island is a card that is self-contained**: it and all in it can be swapped without touching what is
   around it. So it is built, served, failing and let into on its own, once, wherever it stands, and an edit
   repaints it and nothing around it. The site is the outermost one. All else, the bars and a tab bar too, is an
   ordinary card.
2. **The URL says what a page shows.** One key per level, outermost first, so a page is a chain. Only a link
   changes it, and a link names the whole path.
3. **An island lives while it is shown.** For each viewer, going to one opens it as a page load does, and leaving
   it ends it: its choices, its open popup and what it was sent go with it. The islands around it live on. So what
   should outlast an island is declared around it, or is in the URL. An edit is no new life: it repaints the
   island where it stands, with its choices. The server keeps each island compiled and following Home Assistant
   shown or not, once for everyone, and renders nothing of it until somebody goes there.
4. **What is outside is seen inside, never the other way.** An island reads the variables around it and knows
   nothing of what stands in it but the hole.
5. **One owner per fact.** The island that declares a variable holds its value and decides what it may be;
   those inside read it, and show their fallback where they have no case for it (ADR 0033).
6. **What a whole page shares is the site's**: the theme, and the access rule where no island sets one.
7. **Access only narrows on the way in.** Every island on the path that sets a rule has to let the viewer in.
8. **A page changes as one.** One session with one queue, so what a change moves arrives together, whichever
   islands show it.
9. **A mistake is told at the build, at its line where Pkl can**, and nothing is swapped in until the whole
   site compiles. A boot, which has nothing earlier to show, serves the islands that do.

The site is an **island**, the root, and an island can hold others: its `c.islands` shows one of them,
and the path names one per level. `/d/upstairs/bedroom` is the root, `upstairs` in it and `bedroom` in
that. They are the **parts** of one page, outermost first, each compiled on its own: renderer, step,
doorbell, state, calls and access rule. The root is on every page, so no key names it; it goes under
the name `_site`. One renderer for the whole site was the
alternative: any edit would then repaint every open page, one island that does not compile would take
the others with it at a boot (ADR 0018), and access and calls (ADR 0023) would need checking per
region. No page is compiled as a page either: an island is compiled once, wherever it is shown.

- **An island's hole is a choice whose cases are compiled on their own, and the path is where that
  choice is written.** So a hole can have a default, going somewhere is choosing, and only what is
  chosen is rendered. A path that stops early is written out by the defaults (`SitePaths.at`); a hole
  with none is empty there.
- **The hole is a card**, `c.islands`, so it goes where a card goes. Two limits, checked at the build:
  an island has one at most, as the path names one island per step, and it is always on the page, not
  under a tab, an If, a set or a popup: what stands in it is sent on its own, into an element that has
  to be there.
- **Which island stands in which is the site's, not theirs** (`SitePaths`): one more island in the
  root repaints no open page. A page whose path comes to name other islands, or that one is gone
  from, reloads (`LiveSite.moved`), since none of its islands changed.

- **A link names a whole path, and the build holds it to a page there is** (`PlacedIslands`): the URL
  alone says what a page shows, so no press can combine islands the site does not. Checked at every
  read of the site, also for an island left as it was, since an edit that takes a page away breaks the
  links to it elsewhere. A tap declares its path in a slot of its own (`navPath`), for a card that is
  no anchor has it only inside its click.
- **The session holds the parts and one queue** (ADR 0012). What the page receives is ordered by the
  order the steps ran in; a queue per part would need a second rule for that, and a Back is answered
  once, after every part took its variables.
- **A part is painted into the hole of the one outside it**, a card of its own (`base/islands.pkl`)
  whose one nodes slot the server fills: the author's `c.islands`.
  It writes a plain element with an id (`<node>-in`) around what it puts there, on a page load and on
  a landing alike, so a navigation replaces that element and needs nothing rendered of the part around it. A repaint morphs the same
  element, not the part's root, whose id an edit moves when it gives an island its first `c.islands`.
  From the first part that cannot go on, everything within it repaints.
- **Ids.** Every island's start with its name, the root's with `site_` (`Dashboard.withOwnIds`), so no
  two parts of a page meet, nor do their variables in the URL, nor does what a navigation sends of the
  next page reach the one still shown. An island with an id that reads as another's on its page is
  refused, `site_` included. Islands share the hole they stand in, and no names.
- **The head is worked out from the whole list** (`PageHead`), each card's CSS and script once, with
  the title of the innermost island. All of them wear the site's theme (ADR 0021): class names are
  swapped for a theme's at compile, so an island in two would be compiled twice.

Every part hangs from a **page card** (`core/page.pkl`), with the nodes slots `body` and `popups`, so
each collects and hosts its own popups. An island's popup is then inside `<main>`, and inside the
islands around it, so what an open one blocks is found level by level, from the popup up to the page
(`modal.ts`): at each, the siblings that carry `data-preserve-attr="inert"`, which is also what keeps
a repaint from lifting it. The page card and the frame card's bars carry it always; in an island that holds
others, so do the cells beside the way to its hole (`Renderer.besideHole`).

The bars round a site's pages are an ordinary card, `c.frame`, which the author makes the site's, with
the islands in its `main`: nothing in the server knows it. It is a column at least the screen's height:
a `<header>`, `<main>` and a labelled `<nav>`. The bars are siblings of `<main>`, sticky at the screen's
edges, so the theme's padding on `<main>` never moves them, whether the page scrolls or not (#794). The bars are not the theme's: a
theme reaches the frame card only through `classes` (`fh-main`, `fh-frame-top`, `fh-frame-bottom`), since
a frame a theme could rewrite was one a theme could break by dropping a hole. Because the popup host
is a node, a restored popup is flash-free. The document shell around the page (head, Datastar, per-request wiring) and the element in a hole are
all the markup that is Scala's.

The page scrolls, not `<main>`: a scrolling `<main>` would let an in-content `.stick("top")` stick
below the header, but it stops a phone's address bar collapsing and moves the per-dashboard scroll
restore off the window. So a `.stick("top")` card sticks at the screen's top, behind a header:
what should stay below the header is placed in it, and the header grows to hold it.

## Rejected

- **The site's frame as a thing of its own** (`site.pkl`'s `frame`, built and compiled beside the
  islands) — built first. It was an island in all but name, with its own wire field, its own theme
  copies and its own case at every seam, and an author learned two ways to put a card round another.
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
  per-device opt-out back to page loads is deferred (#907).
- There is ONE render pipeline: each session renders what it is owed, never a second pass.
- A bar of links between islands is the `nav` of the site's `c.frame`, and no navigation replaces it.
- A pull is the page's: it waits for the slowest of its parts' steps, so a change two of them show
  arrives in both at once. A choice reaches all its parts in one step too.
