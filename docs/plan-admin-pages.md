# Plan: admin pages, and the editor as a card

- **Status:** in flight; steps 1 to 5 are built, step 6 is being built.
- **Touches:** ADR 0002 (sites), 0019 and 0024 (presses), 0023 (access), 0031 (fetches), 0033 (variables), 0037 (the editor).

## What it is for

- A bar of the author's own can have links that only admins see.
- The editor is a card on an island with `access = c.access.admin`, in the author's site or not.
- `/d/admin/edit` is always there: a plain page the add-on brings, also when `site.pkl` is broken.
- The editor's questions to the server go through the fetch model, as the test of whether that is
  flexible enough for advanced cards.

## What it is held to

1. **An island's `access` protects; an `iff` only shows.** A press is admitted by its island
   (`LiveSite.permissionFor`), so what acts for admins lives on an island for admins. An acting card in
   an `iff` on an open island is hidden and can still be pressed: the authors' guide says so, and
   nothing checks it.
2. **The editor's own principles stand** (ADR 0037). The text is in the browser's editor and the server
   answers with changes of it.
3. **The editor works after every step.**

## Steps, a PR each

### 1. Showing by role: built

`c.viewer.isAdmin` (ADR 0023). There is no card for a menu: it is a bar of the author's own, with
`c.iff` round what is for admins, as the authors' guide shows.

### 2. Fetches a page asks of its own: built

A provider is shared, as history is, or has an instance per session (ADR 0031, decision 6), and a
question's parameter may be what the page posts, set as a variable's value (ADR 0033). The draft is the
first of the second kind, asked with `p.editor.card(picked)`: what can be done to the card standing at
`{file, line, column}`. A pick made while another is asked about takes its place, as a variable has one
value.

Step 5 adds `p.editor.build` beside it.

### 3. The editor is a card

**The element, built:** `<fh-editor>` holds the editor's markup, CSS and script in a shadow root, where
neither a morph nor a theme's CSS reaches. A page has one editor, whichever element shows it, so the text
and its undo stay while the page shows another; what it holds open to the server does not.

**The card, built:** `c.admin.editor`, with that element. It loads the rest itself, when it is on a page: what a
card names as a client module every page of the site loads, once it is there. The preview stays an iframe
on the draft.

### 4. The built-in site: built

`dashboards/admin_site.pkl`, evaluated at build time and served by `AdminPages` for admins (ADR 0037).
Its page is `/d/admin/edit`, under a key no other site can use, and nothing leads there but links.
`edit/file/…`, which `fh` uses, stays.

### 5. The editor's answers come on the page's stream

**The draft and what does not compile, built:** `p.editor.build`, which the editor's card shows, in place of
the two streams the editor held open itself. The draft is the page's own, opened through `DraftRoutes`
(ADR 0037).

**A browser with no connection left, built:** the banner did not show it, and does, on every page; a press
that waits is said in a toast (ADR 0011).

**A save of a file changed elsewhere, built:** it is refused once (ADR 0037).

**Left: what the editor still asks by requests of its own.** They become fetches and commands of the
`editor` provider, on the page's stream or as a press, so what is said of a slow or lost connection is said
of these too.

### 6. A provider has fetches and commands

- **A fetch** gets something, as today: the server keeps its answer current while a card shows it, and asks
  again whenever it needs to.
- **A command** runs once, at a press, and is never repeated by the server. It is a third kind of
  `CallDecl` beside `Service` and `SetVar`, so `.then(…)`, the busy state and a refusal are a tap's.
- **A command has an output**, given in the answer to that press, to the card that pressed. Moving a card
  changes nothing on the server: it gives back a change of the text, to be done once to the text that was
  sent (ADR 0037). As a fetch, its answer would move with the text it changed, and be done again.
- **Input and output are typed.** A picked card is one value, `{file, line, column}`, in place of the text
  `file:line:column` and the rules `Validate` and `Renderer` have for it. The build knows what an answer is;
  today it takes every one for a history series, and refuses the draft by a rule of its own. An output that
  can come late says what it is of, in a field like any other.
- **Checked three times:** Pkl offers only what a provider has; the build holds name, input and output to
  what the provider declares; the press checks who presses and what is posted.

**One instance answers both, and owns its state**, so a fetch sees what a command wrote. `FetchResolver`,
which finds the instance and keeps the drawn charts, becomes `Providers`.

| Provider | Instances | State | Fetches | Commands |
|---|---|---|---|---|
| `history` | one, shared | cached series, when each is due | `of` | none |
| `editor` | one per session that uses it | unsaved text, last build, card list | `card`, `build`, `files`, `cards` | `write`, `pick`, `find`, `look`, `move`, `add`, `set`, `option`, `save` |

The `draft` provider becomes `editor`, `p.editor`, since it has the files and saving too: what the card
`c.admin.editor` talks to. A draft is the site with what is unsaved, which the provider holds.

An instance per session closes by its own clock, as now (ADR 0031, decision 6); a command counts as use.

**Outside the providers:** Home Assistant's live state, a viewer's variables, and the held answers, which are
copies of what a provider said, for deciding without waiting. Home Assistant's services stay `Service`: their
targets are expanded by Home Assistant, and they run as the person. The list of providers stays closed, in
the add-on's code.

A PR each:

1. *The shape*, and the name `editor`, with today's three fetches moved over: built. Nothing an author sees changes.
2. *Picking and changing a card*: `move`, `add`, `set`, `option`, the first commands: built. With `write`,
   `pick`, `find` and `look`, so a pick is two short presses where it was five or six requests, and the fetch
   `build` says which text is built, so no press waits for one.
3. *The card list, the files and saving.* The list is asked for while *Add…* is open. The
   files are given again when one changes on the disk; what is unsaved is not replaced, and the refused save
   is for that. This plan is deleted here.

## Settled elsewhere

- `admin` is the built-in site's key, for good: the add-on always brings it.

## Not in this plan

Whether Home Assistant's live state should be a provider too, to be looked at later.

Several sites of the author's own (#917), more admin pages, and pushed fetch providers (#774).
