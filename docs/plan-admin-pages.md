# Plan: admin pages, and the editor as a card

- **Status:** in flight; steps 1 and 2 are built, and of step 3 the element.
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

Step 5 adds the draft's other questions beside it, each as the card that needs it is written:

| Question | Parameter | Moves when |
|---|---|---|
| the workspace's files | none | a file comes or goes |
| why the site, or the unsaved text, does not compile | none | a build ends |
| the cards there are to add | none | the library, the dump or the author's functions change |

Move, add, set and option are asked the same way, and answer with a change of the text. Save is the one
write, so it is a call; it says which text it replaces, and is refused where the file is another by then.

### 3. The editor is a card

**The element, built:** `<fh-editor>` holds the editor's markup, CSS and script in a shadow root, where
neither a morph nor a theme's CSS reaches. A page has one editor, whichever element shows it, so the text
and its undo stay while the page shows another; what it holds open to the server does not.

**The card:** `c.admin.editor`, with that element. It loads the rest itself, when it is on a page: what a
card names as a client module every page of the site loads, once it is there. The preview stays an iframe
on the draft.

### 4. The built-in site

An `admin/site.pkl` in the sources, evaluated at build time to JSON in the jar, read with `Site.decode`
and served for admins as a second site over the same home, as a draft is (`Server.drafting`). `edit` is
its first page and it has no bar. `/edit` redirects to `/admin/edit`, and `edit/file/…`, which `fh`
uses, stays.

Before step 5, so that the editor is always on a page of the runtime's, and its questions have one way to
the server and not two.

### 5. The editor's answers come on the page's stream

In place of `edit/build` and `edit/draft`. Those two stay
open in a hidden tab and count against the six connections a browser has for a server over plain HTTP:
with a few tabs open, a pick waited for ever. A question is a short request of its own, as a tap is,
and the language server keeps its socket.

**The draft is the page's own**, the one step 2's provider opens. Nothing outside it can hold it, so:

- the provider opens it through `DraftRoutes`, for the preview's iframe and the language server to find
  it by its id, and for the unsaved text to be written to it as today;
- an answer says which draft it is of. Where it is another than the page had, as after two minutes with
  the editor on no page, the browser sends its unsaved text again.

## To find out first

- Step 4: whether the page is served while Home Assistant is down, and before a first dump.

- Step 5: whether the page's connection banner shows when the browser has no connection left for the
  stream, or for a question. Where it does not, that is mended in the banner, for every page.

## Settled elsewhere

- "Fetch" is to be renamed, later.
- `/admin` is the built-in site's. An author's pages are under `/d/…`, so no dashboard loses its address.

## Not in this plan

Several sites of the author's own (#917), more admin pages, and pushed fetch providers (#774).
