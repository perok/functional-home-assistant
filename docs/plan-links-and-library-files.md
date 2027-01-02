# Plan: library files in the editor, plain links, and one namespace for taps

Agreed with the maintainer 2027-01-02. Three draft PRs, stacked in this order. The last one deletes this
file, once the ADRs and the guides say what it says.

## 1. Library files in the editor, read-only (`open-library-files`)

Go to definition works inside the file shown only: the editor's LSP client asks the page to show another file
(`Workspace.displayFile`), and ours has no answer. The language server has one. Tried with pkls on a
real workspace, it names real files: `…/pkls/fh-dashboard@<version>-<hash>/components.pkl`, the same for
`fh-home@…/dump.pkl`, the workspace's own as they are, and it goes on from inside a library file.
Apple's pkl-lsp names the same files as `pkl-lsp://jar/<zip>!/…`.

- **The workspace's own files** open at the place.
- **Files of the two packages the workspace is pinned to**, `@fh-dashboard` and `@fh-home`, open in the same
  editor, not editable: no save, no forms, no draft. The server reads them from those two packages and
  nothing else, for admins as the rest of the editor. Not from the jar's resources: a workspace can pin
  another version, whose lines differ, and the dump is in no jar.
- **A file gone to gets an entry** at the bottom of the file list, under "Library (read-only)".
- **Each file remembers where one was in it**, so the file list is the way back. No Back button.
- **Ways to ask**: F12 (the client's own key), Ctrl/Cmd+click, and a button, since a phone has neither.
- Check: `dump.pkl` is 34,000 lines and 1.7 MB on the maintainer's home, and has to open quickly.

## 2. Links are plain links (`plain-links`)

- **One script for the page**, not a copy on each link: a click on `<a href="d/…">` is taken over when its path is
  in `_nav`, what the server said can be swapped in place. The browser follows every other. By a click listener and
  not the Navigation API, which older tablets lack (Safari 26.2, Firefox 147).
- **A card whose root cannot be an `<a>`** (`c.card` with a tap, a tile) keeps a click of its own.
- **`pageLoad()` goes.** Nothing but two tests uses it, and `_nav` knows when a load is needed.
- **`href` is worked out from `page`**, which only a navigate has. They were two spellings of one path, set apart.
- **Not lighting up on the page it leads to is an option**, which the maintainer's empty home pill takes
  in place of `page = null` and `pageLoad()`.
- **`navigate("kitchen")` stays the way to write it**: `d/` is added, and the build checks the page. A path written
  with a leading `/` leaves the add-on under HA's ingress. `link("https://…")` is for other addresses.

## 3. `c.view` becomes `c.tap` (`one-tap-namespace`)

`c.view.x` is `c.tap.x` for every verb: `navigate`, `link`, `popup`, `closePopup`, `confirmPopup`, `moreInfo`,
`colourWheel`. All are taps, HA has them all as a `tap_action`, and `c.tap(e)` opened details already. No alias is
left behind (pre-v1). The maintainer's `dashboard-local-dev-server` moves with it; the workspace on the HA
box needs the same rename at the release that has it.

Beside it: a list of other names in the library that are as odd, for the maintainer to decide on. Nothing of
it is built here.
