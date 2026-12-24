# Plan: a popup is part of the view

A popup is a piece of the dashboard that happens to be drawn over the rest. Today it is special in
four ways: it has one fixed place under the page, it cannot see the dashboard's variables, only one
is open at a time, and closing it is a step back in the browser's history. This plan removes all
four.

**State:** agreed 2026-12-24, nothing built. Stacked on #887.

## What is wrong today

- **✕ can fail to close.** With an `.inHistory()` tab inside a popup, ✕ undoes the tab change and
  leaves the popup open. Tried in a browser: a second press closes it.
- **A popup cannot steer the dashboard.** The build refuses it ("reads the variable 'tab', which no
  ancestor declares"), since a popup starts with the page's scope (ADR 0033, rule 6).
- **If it could, closing would undo it.** Back restores the entry's whole URL, ordinary choices
  included (ADR 0005).

## The rules

1. **Closing is a choice.** ✕, Escape and a tap outside change the variable that shows the popup and
   nothing else.
2. **A popup sees the variables where it stands**, as any node does.
3. **Back moves only variables marked `.inHistory()`.** Every other choice keeps its value, and the
   URL of the entry Back lands on is rewritten to say so.
4. **A choice that returns to a view the viewer came from goes back to its entry**; any other adds
   one. A view here is the values of the history variables that are shown.
5. **None of this names popups.** Tabs and choosers follow the same rules.
6. **An author decides how long a choice lives**, with the same settings for every variable.
7. **An author decides whether a popup opens over the one already open or in its place.**

What rules 3 and 4 give, on a phone:

| The viewer | Back then |
|---|---|
| opens a popup, closes it | leaves the dashboard |
| opens it, changes an ordinary filter, closes it | leaves the dashboard; the filter stayed changed until then |
| opens it, changes a dashboard tab that is `.inHistory()`, closes it | reopens the popup: the closed view is a new one |
| opens it, steps through its own `.inHistory()` tabs, closes it | leaves the dashboard |

## Where a popup stands

**Anywhere in the node graph.** Two ways to give it a place:

- **Written as a child** of any node. It sees that node's variables. This is also the only way for a
  popup no tap opens, such as one shown by a state (#861).
- **Carried by a tap**, as now. The library places it.

**A carried popup stands at the nearest node above all its openers.** One popup with several openers
is one node today: two cards for a light share its more-info and what was chosen in it. A copy per
opener would be simpler, but multiplies the more-info popups of a large dashboard, in the wire and in
the server's index. So it sees the variables its openers share; reading one that only some of them
see is a build error that names the opener without it.

**Where it is drawn is a separate matter, and stays the page's layer.** The node's parent decides its
scope and its lifetime: leaving with a closed tab, or with a member of a set. Its element goes in one
place at the end of the page. In its parent's element it would break in ways an author cannot see:

- `position:fixed` is relative to the nearest ancestor with a transform, a filter or layout
  containment, so one line of CSS in a card or a theme would shrink the popup to that card.
- A tap in the popup would bubble to the card that holds it.
- The browser's own top layer needs a script to open a dialog, so a popup in the first paint would
  flash, and `popover` is missing on iPadOS 15, which `components/select.pkl` supports.

Today a node is drawn where its parent's template puts it. Drawing one elsewhere is new for the
renderer, and the largest unknown here: step 5 starts with a spike.

## Layers

By default a popup opens **over** the one its opener is in, and ✕ closes only the top one, which
shows the one beneath again. `.replacesOpen()` on a popup opts out: what was open is closed and not
remembered, so ✕ shows the dashboard.

The page's variable holds the open popups in order, not one id. Opening adds one at
the end, or alone with `.replacesOpen()`; closing drops the last; opening one already in the list
closes those above it.

A variable per popup or per layer is closer to an ordinary choice, but does not hold up:

- One popup can be opened from the page and from another popup, so its layer is known only when it
  opens.
- Separate variables do not say which popup is on top.
- Two popups that open each other would nest without end.

The URL keeps its one parameter, and the value names the open popups from the bottom up. A node id has
no `.`, so that separates them:

| Open | URL |
|---|---|
| nothing | `/d/home` |
| the kitchen light | `/d/home?v.popups=moreinfo_light_kitchen` |
| help, opened over it | `/d/home?v.popups=moreinfo_light_kitchen.help` |
| help with `.replacesOpen()` | `/d/home?v.popups=help` |

So links made today still work, and a page load draws every open popup in the first paint. An id the
dashboard no longer has is dropped from the list alone.

Its cost: a choice picks one case today, and this shows several. A press also changes the list rather
than setting a fixed value, so the server works out the new one.

A popup is shown while it is in the list **and** its place is shown. What happens to it when its place
goes away is the first of the two settings below.

## How long a choice lives

This is every variable's, wherever it stands. Two separate facts, each a setting on the declaration:

**When the node declaring it leaves the view** (a tab switch, a closed popup, a member leaving its
set):

| Setting | The choice |
|---|---|
| kept (default, as today) | is there when the node comes back |
| `.forgottenWhenHidden()` | is gone; the node comes back at its declared value |

**On a full page load**, in place of today's `inUrl`:

| Setting | A refresh | A link | Another tab |
|---|---|---|---|
| in the link (default, as today) | keeps it | carries it | its own |
| for this page, `.notInUrl()` as today | forgets it | no | its own |
| in this browser, `.remembered()` (new) | keeps it | no | starts at the last value chosen |

- **Any node can set either for everything declared below it**; a declaration's own setting wins.
- **The library's popup uses these and has none of its own.** An author changes them as on any node:
  - *Being open* is in the link and forgotten when hidden: a load keeps the popup, and one whose place
    goes away closes. Set to kept, it shows again when its place does.
  - *What is declared inside it* is for this page: the link says which popup is open, not the state of
    every control in it. A refresh keeps the popup but forgets a tab in it, which it keeps today.
- **`.inHistory()` still needs the link**, since an entry is a URL. It implies it, inside a popup too.
- **"In this browser" is `localStorage`**, keyed by dashboard, node and name. It is the last known
  value and nothing more: another open tab does not follow it. Clearing a choice removes it.
- **Order when a page opens**: the link, then the browser's value, then an initial transform, then
  the declared value. The browser's value passes the check a link's does, and one no reader takes is
  dropped and removed.

**The catch**: the server does not see `localStorage` when it draws the first page (ADR 0005). The
values go with the stream's first request, so what is showing at load is drawn at the declared value
and corrected a moment later. A popup closed at load never shows this. A cookie would reach the first
paint, but is limited to some 4 KB for all values and rides on every request, which rules it out for
a value per light.

## Steps

Each is a PR on the one before, green on its own, docs included.

1. **Back moves history variables only** (rule 3). `SessionSteps.fromHistory`, and `datastar.ts`: a
   held Back lands by the history values, then the entry's URL is rewritten.
2. **Returning to a view goes back to its entry** (rule 4). The page's entries remember the history
   values they were made with, so the mirror can find the nearest equal one below. An entry made by
   something else (an embedded page) must not be counted past: jump by entry where the browser has
   the Navigation API, else add an entry.
3. **Layers, and closing as a choice** (rules 1 and 7). Together, or ✕ on a second popup would drop to
   the dashboard in between. Fixes the ✕ bug.
4. **How long a choice lives** (rule 6), for every variable. Step 3 builds the popup on the behaviour of
   today; this step gives it its two settings.
5. **A popup's place** (rule 2). The drawing spike, then the scope, then placing by common ancestor.
6. **Docs**: ADRs 0002, 0005 and 0033 rewritten where they say otherwise (one popup at a time, a close
   is going back, rule 6 of the scoping rules), the terminology, both guides; this file deleted.

`OracleSuite` covers 1–3 and 5: it already presses, goes Back, drops and reconnects, and compares each
page with a fresh render. It gains closing, a second layer, and a popup that changes the dashboard.
Each row of the table above is a browser test. Steps 3 and 5 change how a page is decided and drawn,
so they get the render benches before and after.

The fix in #887 stays: the browser's own Back is still held until the server answers.

## Left for later

#861, popups shown by a state: a placed popup with a condition fits rules 1–5, but who may close it is
open there. Designed after step 5.
