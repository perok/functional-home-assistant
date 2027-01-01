# Plan: admin pages, and the editor as a card

- **Status:** in flight; steps 1 to 4 are built.
- **Touches:** ADR 0002 (sites), 0023 (access), 0031 (fetches), 0033 (variables), 0037 (the editor).

## What it is for

- A bar of the author's own can have links that only admins see.
- The editor is a card on an island with `access = c.access.admin`, in the author's site or not.
- `/admin/edit` is always there: a plain page the add-on brings, also when `site.pkl` is broken.
- The editor's questions to the server go through the fetch model, as the test of whether that is
  flexible enough for advanced cards.

## What it is held to

1. **An island's `access` protects; an `iff` only shows.** A press is admitted by its island
   (`LiveSite.permissionFor`), so what acts for admins lives on an island for admins. An acting card in
   an `iff` on an open island is hidden and can still be pressed: the authors' guide says so, and
   nothing checks it.
2. **The editor's own principles stand** (ADR 0037). The text is in the browser's editor and the server
   answers with changes of it.
3. **`/edit` works after every step.**

## Steps, a PR each

### 1. Showing by role: built

`c.viewer.isAdmin` (ADR 0023). There is no card for a menu: it is a bar of the author's own, with
`c.iff` round what is for admins, as the authors' guide shows.

### 2. Fetches a page asks of its own: built

A provider is shared, as history is, or has an instance per session (ADR 0031, decision 6), and a
question's parameter may be what the page posts, set as a variable's value (ADR 0033). The draft is the
first of the second kind, asked with `p.draft.card(picked)`: what can be done to the card standing at
`<file>:<line>:<column>`. A pick made while another is asked about takes its place, as a variable has one
value.

Step 5 adds `p.draft.build` beside it.

### 3. The editor is a card

**The element, built:** `<fh-editor>` holds the editor's markup, CSS and script in a shadow root, where
neither a morph nor a theme's CSS reaches. A page has one editor, whichever element shows it, so the text
and its undo stay while the page shows another; what it holds open to the server does not.

**The card, built:** `c.admin.editor`, with that element. It loads the rest itself, when it is on a page: what a
card names as a client module every page of the site loads, once it is there. The preview stays an iframe
on the draft.

### 4. The built-in site: built

`dashboards/admin_site.pkl`, evaluated at build time and served by `AdminPages` for admins (ADR 0037).
`/edit` and `/admin/edit` redirect to its page, `/admin/d/edit`. `edit/file/…`, which `fh` uses, stays.

### 5. The editor's answers come on the page's stream

**The draft and what does not compile, built:** `p.draft.build`, which the editor's card shows, in place of
the two streams the editor held open itself. The draft is the page's own, opened through `DraftRoutes`
(ADR 0037).

**A browser with no connection left, built:** the banner did not show it, and does, on every page; a press
that waits is said in a toast (ADR 0011).

**A save of a file changed elsewhere, built:** it is refused once (ADR 0037).

**Left, for the maintainer to decide.** None of these holds a connection: each is a short request.

1. *What can be done to the picked card, and the changes themselves* (move, add, set, option). An answer is
   of one exact text, and the change it gives fits no other. As a request, the text goes with the question.
   As `p.draft.card` the browser sends the text to the draft, posts the pick, and waits for the stream to
   say an answer it then has to match to its text: three steps for one. **Proposed: they stay requests.**
   Then nothing in the add-on asks `p.draft.card`; it is there for an author's card, or goes.
2. *The cards there are to add.* The list is 110 kB of JSON for the library alone, some 160 kB as an
   attribute, in every page with the editor and again at each reconnect that repaints. **Proposed: the page
   is told that the list moved, and the editor asks for it.** An open *Add…* then follows a change of the
   home, which today takes a reload unless the editor's own button made it.
3. *The workspace's files.* A file made by another program is listed only after a reload. Telling of it takes
   a watch on the directory, since a file nothing imports starts no build. **Proposed: read the list again
   where an open file is read again**, as the window gets focus.

## Settled elsewhere

- "Fetch" is to be renamed, later.
- `/admin` is the built-in site's. An author's pages are under `/d/…`, so no dashboard loses its address.

## Not in this plan

Several sites of the author's own (#917), more admin pages, and pushed fetch providers (#774).
