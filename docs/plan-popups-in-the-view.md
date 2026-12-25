# Plan: a popup is part of the view

A popup is a piece of the dashboard that happens to be drawn over the rest. Today it is special:
closing it is a step back in the browser's history, and it stands in one fixed place where it cannot
see the dashboard's variables. This plan removes the first and settles the direction for the second,
which is left for later.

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

1. **Closing is a choice.** ✕, Escape and a tap outside clear the variable that shows the popup and
   change nothing else.
2. **One popup is open at a time.** Opening another takes its place, and the browser's history is the
   way back to the first.
3. **Back moves only variables marked `.inHistory()`.** Every other choice keeps its value, and the
   URL of the entry Back lands on is rewritten to say so.
4. **A choice that returns to a view the viewer came from goes back to its entry**; any other adds
   one. A view here is the values of the history variables that are shown.
5. **A hidden choice is kept.** Whether ✕ or Back closed a popup, it reopens as it was left, until the
   page is loaded again.
6. **None of this names popups.** Tabs and choosers follow the same rules.
7. **Only the popup can be reached while one is open**, by pointer, keyboard or screen reader. The
   page's own messages and banners stay reachable.

Left for later, and nothing built before then may rely on the opposite: a popup sees the variables
where it stands, as any node does.

| The viewer | Back then |
|---|---|
| opens a popup, closes it | leaves the dashboard |
| opens it, changes an ordinary filter, closes it | leaves the dashboard; the filter stayed changed until then |
| opens it, changes a dashboard tab that is `.inHistory()`, closes it | reopens the popup: the closed view is a new one |
| opens it, steps through its own `.inHistory()` tabs, closes it | leaves the dashboard |
| opens it, opens another from it | returns to the first |
| opens it, opens another from it, closes that | leaves the dashboard |
| follows a link to an open popup, closes it | leaves the dashboard |
| follows a link naming a popup and an `.inHistory()` tab, closes the popup | reopens the popup, as in the third row; the tab stays |

The second and third rows need a popup that sees the dashboard's variables. The third is on purpose:
that entry's URL names the popup, and a URL shows the same whether Back or a refresh leads to it.

**Seen by a viewer**: ✕ in a second popup goes to the dashboard, where it returned to the first. So
does Cancel under "Open the door?" when the lock's more-info opened it.

## The variables inside a popup

They keep the rule every variable has (ADR 0005), and nothing looks for a popup's id in a name. A
param is in the URL while the node declaring it is on the page. Closing a popup takes its nodes away,
so their params go with them, as a closed tab panel's do. The server keeps the values until the page
is loaded again.

So `/d/home?v.popups=help&v.help.tab=2` becomes `/d/home`, and opening help again shows tab 2.
Keeping them past a load, or forgetting them sooner, is a setting for any variable: #798.

## Focus

As the W3C's [modal dialog pattern](https://www.w3.org/WAI/ARIA/apg/patterns/dialog-modal/) has it. An
attribute of our own on the popup's root (a Datastar plugin, beside `data-fh-url`) does it for as long
as the element is in the document:

- **Everything in the page card but its `popups` element is `inert`**: not the document's `<body>`,
  which also holds the toasts and banners. By the element's presence, not the variable's value, so a name with
  no popup cannot lock the page. A patch of the blocked part must not lift it: `data-preserve-attr`, which the
  vendored bundle has.
- **The focus moves into the dialog**, and on closing returns to what opened it, found again by id
  since a patch may have replaced it. One popup replacing another keeps the first opener.
- **The dialog is `aria-modal` and named** by its title. Without one: the entity's name for the
  library's own, else its id.

A page that opens on a popup blocks the rest when its script runs, not at the first paint: until then
nothing on the page answers a press anyway. `showModal()` is not used: it needs a script to open, so a
popup in the first paint would flash, and it would put the toasts and banners out of reach.

## History

`datastar.ts` writes the URL from each mirror's own effect today, so one commit can write several
times. Instead the mirrors only record what should show, and one function, run once per commit, brings
the browser's entry in line. Each entry's `history.state` lists the views from the dashboard's first
entry up to itself:

| The view that should show | The entry |
|---|---|
| is this entry's | is rewritten in place, for the ordinary params |
| is in the list | goes back to that entry |
| is not in the list | gets a new one above it |
| on an entry with no list (a load, a link) | gets the bare dashboard beneath it |

- **Nothing is written while a Back or our own going back is under way**; it runs again when that has
  ended.
- **Our own going back is not a viewer's Back**: it is not held and not posted, or it would undo a
  press made meanwhile.
- **Every Back carries a token**, not only a held one. Without a token a Back that changes nothing gets
  no answer today, and the page would wait for one for good.
- **Only the params the mirrors recorded are touched**, and nothing is written when the URL already
  says it. Any other param in the URL stays.
- **A navigation to another dashboard** drops the record and any Back or going back under way
  (`fhUrlReset`), and nothing is written until the new page has landed; it would strip the new URL.
  The new dashboard's entry starts a list of its own.
- **It goes by entry with the Navigation API** (`traverseTo`), and by count without
  (`history.go(-n)`), where an embedded page's entries can throw the count off. Landing elsewhere, it
  goes on from there.
- **The server moves history variables only** (`SessionSteps.fromHistory`), and one whose declarer the
  entry does not show keeps its value (`declarersShown` answers that).
- **A held Back is compared by the history variables alone** (`fhBackAnswered`).
- **A forgotten session** takes its history variables from the page's URL and the rest from the
  committed signals (`PageWire.carriedVars` takes both from the URL today).

Browsers come in three kinds, and all three must give the table above:

| | Chrome | Firefox | Safari |
|---|---|---|---|
| holds a Back until the server answers | 141 | 147 | 27.3 |
| Navigation API, holds nothing | 102 | | 26.2 |
| neither | older | older | older |

A prototype of the client did, in 30,000 random runs over a simulated browser of each kind, with and
without embedded pages. In Chromium, by each of the three paths, it gave every row of the table. Real Safari
and Firefox are untested, and its server was a stand-in: moving between dashboards, a Back that gets no
answer and params of others were not in it.

## Steps

Each is a PR on the one before, green on its own, docs included.

1. **Focus** (rule 7). Independent of the rest. Browser tests: Tab stays in the popup, a toast can be
   reached, closing returns the focus, a patch of the page behind leaves it blocked.
2. **History** (rules 3–5).
   - First the oracle's browser (`src/test/js/oracle/setup.js`): a real list of entries with an index,
     Forward and `go(n)`, and the three kinds above, drawn per seed. `OracleSuite` gains Forward.
   - Browser tests for moving between dashboards: to a link with a popup open, and Back across two.
   - Then the one function, and the server's side. `VarHistorySuite` asserts that Back moves every URL
     variable; that assertion changes with rule 3.
3. **Closing as a choice** (rules 1 and 2). ✕, Escape, the backdrop and `c.view.closePopup` clear
   `popups` (`choose(null)`). Fixes the ✕ bug. In `PopupHistorySmokeSuite`, two tests
   assert the old close and change with rules 1 and 2: closing a second popup, and closing one opened
   by a link that names a tab too. The oracle gains closing, also while a Back is held, and each row of the table
   that can be reached is a browser test.
4. **Finish**: ADRs 0002, 0005 and 0033, the terminology and both guides say what is true by then
   (each step updates what it changes); what is left for later becomes an issue; this file deleted.

The fix in #887 stays: the browser's own Back is still held until the server answers.

## Not doing

- **Popups over popups.** Drawing one of several needs an ordered list in the variable, a check for it
  on every way in, presses that change a list rather than set a value, and params kept for popups that
  are not drawn. The browser's history already gives the way back.
- **Lifetime settings.** They hold for every variable and have their own issue, #798.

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

A popup is then shown while the variable names it **and** its place is shown. Whether it closes or
shows again when its place comes back is that variable's lifetime (#798).

**A smaller step that may do**: let an author declare variables on the page, above both the dashboard
and its popups (ADR 0033 lists it as future work). They then share those, with no change to where
anything is drawn.

### Popups shown by a state (#861)

A placed popup with a condition fits these rules, but who may close it is open there. Designed after
the above.
