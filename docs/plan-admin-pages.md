# Plan: admin pages, and the editor as a card

- **Status:** in flight, nothing built.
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
3. **Today's `/edit` works until the last step.**

## Steps, a PR each

### 1. Showing by role: built

`c.viewer.isAdmin` (ADR 0023). There is no card for a menu: it is a bar of the author's own, with
`c.iff` round what is for admins, as the authors' guide shows.

### 2. Fetches with parameters the page posts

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

### 3. The editor is a card

`c.admin.editor`, with CodeMirror as a client module as `apex` is for a chart, in an element morphs
leave alone. The preview stays an iframe on the draft.

Its script and style come the way a card's do, and nothing of it is loaded by a page without the card.

Every answer comes on the page's one stream, in place of `edit/build` and `edit/draft`. Those two stay
open in a hidden tab and count against the six connections a browser has for a server over plain HTTP:
with a few tabs open, a pick waited for ever. A question is a short request of its own, as a tap is,
and the language server keeps its socket.

**The draft is held by the page's session.** A session has an end (it is reaped two minutes after its
stream is gone, `LingerWindow`) and nothing to hang on it yet. It gets that: something opened for a
session, once per key, and closed when the session ends, however it does. The draft is the first.

The draft's fetches need nothing of the kind. An answer is held while a session shows a card that reads
it, and a session counts until it is reaped (ADR 0031), so they end within it. A fetch cannot hold the
draft itself: its answers are shared by everyone who asks the same, and are let go of when nobody shows
them, which going to another page and back would do to unsaved text.

### 4. The built-in site

An `admin/site.pkl` in the sources, evaluated at build time to JSON in the jar, read with `Site.decode`
and served for admins as a second site over the same home, as a draft is (`Server.drafting`). `edit` is
its first page and it has no bar. `/edit` redirects to `/admin/edit`, and `edit/file/…`, which `fh`
uses, stays.

## To find out first

- Step 2: how a posted parameter is named in a slot, and what a second question does to one in flight.
- Step 3: whether CodeMirror and its language server's socket live through a page swap.
- Step 4: whether the page is served while Home Assistant is down, and before a first dump.

- Step 3: whether the page's connection banner shows when the browser has no connection left for the
  stream, or for a question. Where it does not, that is mended in the banner, for every page.

## Settled elsewhere

- "Fetch" is to be renamed, later.
- `/admin` is the built-in site's. An author's pages are under `/d/…`, so no dashboard loses its address.

## Not in this plan

Several sites of the author's own (#917), more admin pages, and pushed fetch providers (#774).
