# Plan: a popup is part of the view

A popup is a piece of the dashboard that happens to be drawn over the rest. Today it is special:
closing it is a step back in the browser's history, opening a second forgets the first but for that
history, and it stands in one fixed place where it cannot see the dashboard's variables. This plan
removes the first two and settles the direction for the third, which is left for later.

**State:** agreed 2026-12-24, nothing built. Stacked on #887.

## What is wrong today

- **The page behind an open popup can be used from a keyboard.** Tried in a browser: opening a popup
  leaves the focus on the button that opened it, Tab goes on to the buttons behind the
  popup, and the dialog has no name for a screen reader.
- **✕ can fail to close.** With an `.inHistory()` tab inside a popup, ✕ undoes the tab change and
  leaves the popup open. Tried in a browser: a second press closes it.
- **A popup cannot steer the dashboard.** The build refuses it ("reads the variable 'tab', which no
  ancestor declares"), since a popup starts with the page's scope (ADR 0033, rule 6). Left for later.
- **If it could, closing would undo it.** Back restores the entry's whole URL, ordinary choices
  included (ADR 0005).

## The rules

1. **Closing is a choice.** ✕, Escape and a tap outside change the variable that shows the popup and
   nothing else.
2. **A popup sees the variables where it stands**, as any node does. Left for later; nothing built
   before then may rely on a popup being unable to change the dashboard.
3. **Back moves only variables marked `.inHistory()`.** Every other choice keeps its value, and the
   URL of the entry Back lands on is rewritten to say so.
4. **A choice that returns to a view the viewer came from goes back to its entry**; any other adds
   one. A view here is the values of the history variables that are shown.
5. **None of this names popups.** Tabs and choosers follow the same rules.
6. **An author decides how long a choice lives**, with the same settings for every variable.
7. **An author decides whether a popup opens over the one already open or in its place.**
8. **Only the popup on top can be reached**, by pointer, keyboard or screen reader.

What rules 3 and 4 give, on a phone:

| The viewer | Back then |
|---|---|
| opens a popup, closes it | leaves the dashboard |
| opens it, changes an ordinary filter, closes it | leaves the dashboard; the filter stayed changed until then |
| opens it, changes a dashboard tab that is `.inHistory()`, closes it | reopens the popup: the closed view is a new one |
| opens it, steps through its own `.inHistory()` tabs, closes it | leaves the dashboard |

The two middle rows need a popup that sees the dashboard's variables. The third is on purpose: that
entry's URL names the popup, and a URL shows the same whether Back or a refresh leads to it.

## Focus

As the W3C's [modal dialog pattern](https://www.w3.org/WAI/ARIA/apg/patterns/dialog-modal/) has it:

- Everything behind the popup is `inert`, from the first paint when a page opens on one.
- Opening moves the focus into the popup, and closing returns it to what opened it, if that is still
  there.
- The dialog is marked modal and named by its title.

`showModal()` gives most of this, but only from a script, so a popup in the first paint would flash.

## Layers

By default a popup opens **over** the one its opener is in, and ✕ closes only the top one, which
shows the one beneath again. **Only the top one is drawn**: stacked dialogs are
[a known trouble](https://www.nngroup.com/articles/bottom-sheet/), and one drawn popup is a choice of
one case, as today. The one beneath keeps its choices but loses its scroll position and any text half
typed. `.replacesOpen()` on a popup opts out: what was open is closed and not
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

So links made today still work, and a page load draws the top popup in the first paint. An id the
dashboard no longer has is dropped from the list alone.

The choice is over the last name in the list. A press changes the list rather than setting a fixed
value, so the server works out the new one.

## How long a choice lives

This is every variable's, wherever it stands. Two separate facts, each a setting on the declaration:

**When the node declaring it leaves the view** (a tab switch, a closed popup, a member leaving its
set):

| Setting | The choice |
|---|---|
| kept (default, as today) | is there when the node comes back |
| `.forgottenWhenHidden()` | is gone; the node comes back at its declared value |

**On a full page load**, in place of today's `inUrl`:

| Setting | A refresh | A link | Another browser tab |
|---|---|---|---|
| in the link (default, as today) | keeps it | carries it | its own |
| for this browser tab, `.keptInTab()` (new) | keeps it | no | its own |
| in this browser, `.keptInBrowser()` (new) | keeps it | no | starts at the last value chosen |
| for this page, `.notInUrl()` as today | forgets it | no | its own |

- **Any node can set either for everything declared below it**; a declaration's own setting wins.
- **The library's popup uses these and has none of its own.** An author changes them as on any node:
  - *Being open* is in the link and forgotten when hidden. One covered by another is not hidden: it is
    still in the list.
  - *What is declared inside it* is kept for the browser tab: the link says which popup is open, not
    the state of every control in it, and a refresh shows what the viewer was looking at.
- **`.inHistory()` still needs the link**, since an entry is a URL. It implies it, inside a popup too.
- **The tab's are in `sessionStorage`, the browser's in `localStorage`**, keyed by dashboard, node and
  name; one mechanism, two stores. The browser's is the last known value and nothing more: another
  open tab does not follow it. Clearing a choice removes it.
- **Order when a page opens**: the link, then the stored value, then an initial transform, then
  the declared value. A stored value passes the check a link's does, and one no reader takes is
  dropped and removed.

**The catch**: the server sees neither store when it draws the first page (ADR 0005). The
values go with the stream's first request, so what is showing at load is drawn at the declared value
and corrected a moment later. For a popup that is a refresh with it
open, after a change in it; one closed at load never shows this. If it proves annoying, the popup's
setting becomes `.notInUrl()`. A cookie would reach the first paint, but is limited to some 4 KB for all values and rides on every request, which rules it out for
a value per light.

## Steps

Each is a PR on the one before, green on its own, docs included.

1. **Focus** (rule 8). Independent of the rest.
2. **Back moves history variables only** (rule 3). `SessionSteps.fromHistory`, and `datastar.ts`: a
   held Back lands by the history values, then the entry's URL is rewritten.
3. **Returning to a view goes back to its entry** (rule 4). The page's entries remember the history
   values they were made with, so the mirror can find the nearest equal one below. An entry made by
   something else (an embedded page) must not be counted past: jump by entry where the browser has
   the Navigation API, else add an entry.
4. **Layers, and closing as a choice** (rules 1 and 7). Together, or ✕ on a second popup would drop to
   the dashboard in between. Fixes the ✕ bug.
5. **How long a choice lives** (rule 6), for every variable. Step 4 builds the popup on the behaviour of
   today; this step gives it its two settings.
6. **Finish**: ADRs 0002, 0005 and 0033 say what is true by then (each step updates what it changes),
   the terminology and both guides too; what is left for later becomes an issue; this file deleted.

`OracleSuite` covers 2–4: it already presses, goes Back, drops and reconnects, and compares each page
with a fresh render. It gains closing and a second layer. Rules 3 and 4 are tested on tabs and
choosers of the dashboard as well as in a popup, and each row of the table above that can be reached
is a browser test. Step 4 changes how a page is decided, so it gets the render benches before and
after.

The fix in #887 stays: the browser's own Back is still held until the server answers.

## Left for later

### A popup anywhere in the node graph

The agreed direction, built when a dashboard needs it. Two ways to give it a place:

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
renderer and the largest unknown, so it starts with a spike.

A popup is then shown while it is in the list **and** its place is shown; when its place goes away, the
"leaves the view" setting decides whether it closes (the library's choice) or shows again later.

**A smaller step that may do**: let an author declare variables on the page, above both the dashboard
and its popups (ADR 0033 lists it as future work). They then share those, with no change to where
anything is drawn.

### Popups shown by a state (#861)

A placed popup with a condition fits rules 1–5, but who may close it is open there. Designed after
the above.
