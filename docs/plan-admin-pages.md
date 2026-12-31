# Plan: admin pages, and the editor as a card

- **Status:** in flight, nothing built. The choices under "To decide" are the maintainer's.
- **Touches:** ADR 0002 (sites), 0023 (access), 0031 (fetches), 0033 (variables), 0037 (the editor).

## What it is for

- A bar of the author's own can have a menu, with links only some viewers see.
- The editor is a card on an island with `access = c.access.admin`, in the author's site or not.
- `/admin/edit` is always there: a plain page the add-on brings, also when `site.pkl` is broken.
- The editor's questions to the server go through the fetch model, as the test of whether that is
  flexible enough for advanced cards.

## What it is held to

1. **An island's `access` protects; an `iff` only shows.** A press is admitted by its island
   (`LiveSite.permissionFor`), so what acts for admins lives on an island for admins. An acting card in
   an `iff` on an open island is hidden and can still be pressed: the authors' guide says so, and
   nothing checks it.
2. **A rule is written once.** A link's visibility is read off the island it leads to.
3. **The editor's own principles stand** (ADR 0037). The text is in the browser's editor and the server
   answers with changes of it.
4. **Today's `/edit` works until the last step.**

## Steps, a PR each

### 1. Showing by viewer

    c.iff(c.viewer.mayOpen("admin/edit")).then(c.button("Edit", c.view.navigate("admin/edit")))

A value only the session sets, as `page_path` is, read by the picks there are for each viewer. It is
decided again when a rule or the viewer's role changes.

### 2. A menu

`c.menu(new { … })`: a button that opens a list of links. It leaves out by itself a link the viewer may
not open.

### 3. Fetches with parameters the page posts

A fetch's parameters are written down or chosen among listed ones today, so a viewer cannot have it read
something else. A provider can now declare some as **posted**, typed and decoded at the boundary as a
tap's `posted` values are. The island's `access` is the gate. The answer goes to the page that asked;
a provider whose answer never moves gives one. History keeps its listed parameters.

First users, for the draft the page has open:

| Fetch | Posted | Moves when |
|---|---|---|
| the workspace's files | nothing | a file comes or goes |
| why the site, or the unsaved text, does not compile | nothing | a build ends |
| the cards there are to add | nothing | the library, the dump or the author's functions change |
| what can be done to a card | file, line, column | the text does |

Move, add, set and option are asked the same way, and answer with a change of the text. Save is the one
write, so it is a call; it says which text it replaces, and is refused where the file is another by then.

### 4. The editor is a card

`c.admin.editor`, with CodeMirror as a client module as `apex` is for a chart, in an element morphs
leave alone. The preview stays an iframe on the draft.

The page's one stream carries all of it, in place of the `edit/build` and `edit/draft` streams. Those
two stay open in a hidden tab and count against the six connections a browser has for a server over
plain HTTP: with a few tabs open, a pick waited for ever. A draft then outlives a closed stream for a
while, so that a hidden tab still has it. A request the server does not answer in some seconds says so
in the editor, and names other open tabs as the likely cause.

### 5. The built-in site

An `admin/site.pkl` in the sources, evaluated at build time to JSON in the jar, read with `Site.decode`
and served for admins as a second site over the same home, as a draft is (`Server.drafting`). `edit` is
its first page and it has no bar. `/edit` redirects to `/admin/edit`, and `edit/file/…`, which `fh`
uses, stays.

## To find out first

- Step 3: how a posted parameter is named in a slot, and what a second question does to one in flight.
- Step 4: whether CodeMirror and its language server's socket live through a page swap.
- Step 5: whether the page is served while Home Assistant is down, and before a first dump.

## To decide

- **Names:** `c.viewer.mayOpen`, `c.menu`, `c.admin.editor`. "Fetch" itself is to be renamed, later.
- **How long a draft outlives its stream.** Two minutes, as its evaluator does, is the proposal; each
  one kept holds an author's unsaved text and its page.
- **`/admin` in the author's own site:** taken by the built-in one. Pages are under `/d/…`, so no
  dashboard loses its address.

## Not in this plan

Several sites of the author's own (#917), more admin pages, and pushed fetch providers (#774).
