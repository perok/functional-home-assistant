# ADR 0037 — The editor: the text is the source, and the server knows Pkl

- **Status:** Accepted
- **Date:** 2026-12-30
- **Scope:** the editor: `fh.view.runtime.editor`, `src/js/editor`, and of `fh-pkl`
  `fh.view.build.edit`, `CardPlaces`, `PklDraft` and `PklLspProject`
- **See also:** ADR [0010](0010-live-pkl-schema-endpoint.md) (the workspace it edits and the packages
  that resolves), ADR [0023](0023-dashboard-access.md) (all of it is an admin's).

## Context

An author writes the site's Pkl in the browser, on the server that runs it, with a preview beside the
text. They should see what they write before it is anyone else's, and do some of it from the preview.

## Decision

### Who knows what

The editor does more to the text than take what is typed. Each thing it can do is held to this:

1. **The text is the only source.** What is done to a card is one change of the text in the editor, so
   undo, the unsaved mark and the draft work as for typing. Nothing about a card is kept elsewhere.
2. **The server knows Pkl and the browser does not.** The evaluation says where a card is written
   (`CardPlaces`), and Pkl's own parser what can be done to it there (`CardEdits`). The browser has the
   text, the cursor, undo and the colours. Its tree-sitter grammar is for the colours alone: it is
   another reading of the language, and refuses text that Pkl takes.
3. **An answer is a change of one text.** The text goes with the question. What comes back is what to
   put where, and it is done only to the text that was sent.
4. **A rule takes a text and a place in it, and no evaluation.** So one can press on without waiting
   for the preview, and a rule is tested with neither a browser nor a site.
5. **What cannot be done says why**, by how the card is written and not by what the home makes of it
   today. A rule that counted the cards a loop makes would change its answer with the home.
6. **Only what has to change is touched.** Nothing is formatted: Pkl's formatter would rewrite half the
   lines of a site that was never formatted.
7. **Pkl's internals are read in one place**, `CardPlaces`, which answers nothing where Pkl is not as it
   was.

### The editor is a card

`c.admin.editor` is a leaf holding `<fh-editor>`, on a page of the author's or the add-on's own.

- **It is in a shadow root**, with its own markup and CSS: a morph does not look there, and a theme's
  rules do not reach it. What the page would hand down (font, colour) is set inside, since a page's rule
  for the element wins over the element's own.
- **Its script comes as any card's does**, by `jsModules` (ADR 0020), so a site without one has none
  of it. That file is the element alone, 1.4 kB, and it loads the editor (some 600 kB) where one is shown. Were the
  editor itself the module, every page of the site would load it, for viewers who may not open it too.
- **A page has one editor, whichever element shows it.** What is written, its undo and the open file stay
  while the page shows another; the streams, the language server and with them the draft do not, and are
  made anew with the text as it is.
- **It is not shown in its own preview**, which would hold another preview.
- **The preview's page is taken away before the next is asked for.** The draft then has the next page's
  islands, and the page before would reload itself over the one coming.

### What it asks the server, it asks as any card does

Through the provider `editor` (ADR 0031), so what a page does about a slow or lost connection covers the
editor too, and nothing of its own takes one of the browser's six connections.

- **Two fetches say what moves**: `build`, which text is built and why one is not, and `files`, the files,
  the pages and when each file was last saved, so one saved by another program is taken over as it is.
- **Commands do the rest**, one at a time, since a second press of an element ends the first's request. So
  **none waits for what takes long**: `write` gives back the number of the text, `cards` how often the cards
  were looked up, and `build` says when a higher one is there. A fetch of the cards would have put the whole
  list in the page, and in every answer to compare.
- **The preview and the language server are served by it** (`Provider.serves`, ADR 0031), being pages and a
  socket: `/provider/<id>/d/<page>` and `/provider/<id>/lsp`.
  There is one process per socket, since two editors can have different text for one file.
- **Not through it**: the home's refresh, which `fh` and the log's hint use as well (`POST /system/dump/refresh`). `POST /edit/files` is
  `fh`'s: all the files of a push at once, since each written by itself is a change the site is evaluated for.

### The add-on's own page for it

`/d/admin/edit` is a page of a site the add-on brings (`AdminSite`, `dashboards/admin_site.pkl`), whose one
page is the editor. It is there whatever `site.pkl` says, so a broken site is mended on it.

- **It is under the site's own addresses**, and `admin` is a key no workspace's site can use: it is
  refused at the build, or the page that mends a site would be the one a site could hide. A dashboard links
  to it as to any page, and the build knows which there are (`SitePaths.beside`). Going there is a page
  load, since it wears another theme.
- **It is evaluated when the add-on is built**, to JSON in the jar. It reads nothing of a home or a
  workspace, so there is nothing to evaluate it anew for, and Pkl is seconds on a Pi.
- **It is a second `LiveSite` and `Server` over the same home** (`Server.beside`), for admins alone, so nothing
  of the workspace's, its bars, theme or a script that throws, is on it. As the two share their addresses,
  `AdminPages` tells by the request which one it is for: by the path, by the file, or by the page that posts it.
  As one `LiveSite`, every list of islands, reload and setting would have to leave it out.
- **It is compiled at the first request**, since most starts of the add-on see none.
- **It has no bar and loads nothing from another host**, theme and icon font included.
- **The way out is the editor's own *Home***, a plain link to `/`: an installed app has no address bar, and
  no bar of the workspace's is there. `/` is whatever the site's start page is, so it names no page
  of a workspace, and while there is none it shows why.
- **It is not there before the add-on has reached Home Assistant once**: no port is open until then. When
  Home Assistant goes away later, it stays.

### A draft: unsaved text, in no page of the site

The editor's preview shows the site with what is typed and not saved (`Draft`). It is a **site of its
own**, one per open editor page: a second `LiveSite` and `Server` over the same home, mounted under
`/provider/<id>/` the way ingress mounts the real one, for an admin only, and gone some
minutes after the page is closed or shows no editor. The editor links to it, so it can be watched on
another device meanwhile; the service worker keeps no copy of it. The alternative was a third kind of entry in the
served site, beside the evaluated and the pushed; every list of pages, link, access rule and reload would
then have had to know to leave it out.

- **It holds the islands of the pages open on it**, or one viewer would take away what another looks at; each
  is one more to build as the text changes. Each is the served one, unless a file it is
  made from differs from what the served site was built from, which a reload hands over with the site
  (`SourceEval.Result.sources`): the disk is ahead of it while one runs. So saving shows what is there already
  and undoing is the served site again, with no case for either.
- **What is built is the island's own file**, when neither `site.pkl` nor what it imports outside the
  islands' files has changed (`PklBuild.importsByFile`, `CardPlaces.fileOf`). Otherwise the whole
  staged site is, which takes ten times as long. That includes an island that holds others: which
  stand where is the site's to say.
- **The evaluator is kept between steps** (`PklDraft`), which makes a page three to six times as fast.
  Pkl keeps modules by URI for an evaluator's life, so each step is a copy of the sources in a new
  directory. It holds some 60 MB and 4 more a step, so there is one in the process, for ten steps; it
  is let go of after two idle minutes and before any whole site is evaluated.
- **Only the newest text is built**, one at a time, and nothing of it is written to the evaluation
  cache. Text that does not build leaves the last that did, with the error under its line.
- **The preview says while the newest text is being built**, over the page that is behind, whatever changed the
  text: typing, a form, a move or *Undo*. It goes by the number of the text and not by the command that made
  the edit, which has ended long before: that one only works out the text. The page under it still takes a
  tap, and one that is quick, as most are but on a Pi, says nothing.
- **It is the page's own provider's** (`p.editor`, `EditorProvider`, ADR 0031), and the editor's card shows
  that provider's answer: which draft it is, and why neither the site nor the unsaved text is built. So
  the editor is told on the page's stream and opens none itself: a browser has six connections for a
  server over plain HTTP, and with streams of its own an editor and a few tabs take them all, which
  leaves the next question waiting for ever.
- **What is unsaved is the browser's to keep.** Told of another draft than before, as after those
  minutes or a restart, it sends its text again.
- **A save says which text it replaces** and is refused where the file is another by then, with the text
  that is there, so the next save is over that one. `fh push --write` replaces whatever is there.
- **Its presses act on the home**, as a preview's always did. `PklProject` is the one file not
  drafted: a new pin has to be resolved first.

### Moving and removing a card is an edit of the text

In the preview a card is picked, and ↑ and ↓ exchange it with the item next to it in the text
(`CardEdits`).

- **Which item of which list a card is** (`CardPlaces.Item`) is the evaluation's to say: a card given a
  name first is moved where it is placed, not where it is made. One that stands in several lists is
  said to stand in none.
- **In a loop or a function it cannot be moved**: one edit is of every card made there.
- **A move is of whole items**, a loop or a condition among them, with the comments right above and
  after them; what stands between them stays. So moving back gives the text there was.
- **Removing takes what is about the card alone**: those comments, and the blank line or the `;` that set
  it apart. A comment on a line it shares is left.
- **A card is put after another, or last inside one that holds cards** (the command `move`), as two
  changes of one text. What holds cards is told by how it is written: a `new { … }` of items given to the
  function that makes the card, or a `children { … }`. It takes the indentation of where it comes, but
  for a text of several lines (`"""`), whose own is part of it.
- **Within one file.** A name a card uses is one of its file's.
- **What is asked of the server is a command** of the editor's provider (`EditorCommands`, ADR 0031), pressed as
  any card presses: the element sends an event, the card's template posts it, and the answer is an attribute
  the element reads.
- **A tap is on the preview as it was.** An id is by place, so where the text was ahead of the preview, the
  card is looked up again once that is built, and must be written the same. By the time it is asked for,
  a newer text may be built, so `pick` says which one was tapped, and the draft keeps the last few.

### A card is added from what the site can make

*Add…* lists the functions that return a card, asks for what the chosen one takes, and writes the call
after the picked card or last inside it (`NewCard`, the command `add`).

- **The list is read off the types**, with `pkl:reflect` (`catalogue.pkl`, `CardCatalogue`): the
  library's `components.pkl`, and each of the author's files that amends nothing, with what is unsaved. So
  a new builder is offered without being listed anywhere, and an author's function is where it says that it
  returns a card or a list of them. `pkl:syntax` has the text and not the types.
- **An argument's type says how it is asked for**: an entity of the classes it takes, an area, a floor, a
  text, a page of the site (`PagePath`, an alias of `String`), a number, one of a union's texts, or a tap. A
  function that takes anything else, and a card that is amended and not called (`c.tabs`), are listed as
  the text's: leaving them out said there is no such card. A container is made empty, and filled by
  *Add inside it*.
- **A module the library gives a name is looked into**, so `c.domain.climate.thermostat` is one of the list.
- **A tap is a call as a card is**: a function that returns a `TapAction`, chosen from a list and given what
  it takes, so a new one is offered without the editor knowing it. Of an author's file every one that can be
  asked for is listed; of the library, those with a title, since some are another's short form
  (`c.tap.default` is `c.tap`). An argument that is a narrower tap (`Press`) lists those that return one. A tap given to a
  tap (`c.tap.confirmPopup`) is one that takes none, or the form would nest without end.
- **The call is written as the file would**: by its own names for the library and the dump, with an
  import where one is missing, which is the workspace's `components.pkl` if there is one. A function
  that returns several is written with `...`.
- **The list is kept, and shown while a new one is made** (`CardCatalogue.Kept`). It is made anew when
  what it depends on has changed: the library, the dump, or a file of the author's that amends nothing.
  Those are compared, with no evaluation, at the command `cards`: when the editor opens, when *Add…* does and after the dump is
  refreshed, so an edit of a page never makes one. The status bar says while one is made. What is picked
  from the old one meanwhile may be gone; the text then does not compile, and says where. A list with
  unsaved functions is its own draft's, and not written to disk.

### What a card is given is changed in a form

The editor's place shows the *Text* or the picked card's *Form*. The form has a field for each argument of the call that
makes it, the same as *Add…* has, and for each option it is given; each change is an edit of that argument alone
(`CardCall`, the command `set`).

- **What a card is called is an annotation on its function**, `@editor.InEditor { title = … }`, which an author's
  own takes as well. It is in `core/editor.pkl` and not in `c`, which is for who writes a dashboard. Pkl refuses a misspelled one, where a convention inside a doc comment would be
  passed over in silence. An argument can have none, so a field is called what the argument is.
- **An icon is a text with proposals**, found by name or alias, and shown as it is written (`mdi:fan`). One of
  another set is taken too, so typing is a choice here, where it is none for an entity; the field then says that
  only `mdi:` is drawn. Names and glyphs are `@mdi/svg`'s and
  `@mdi/font`'s, files of ours that are fetched once an icon's field is used. Home Assistant serves
  a list as well, undocumented, and of its own version and not our font's.
- **The call is read from the text, and what it takes from the list of cards**, so a function is known
  to both or has no form.
- **The form shows what it could have written itself**: `dump.entities.x`, a plain text, a
  number, `true` or `false`, and a tap's function called with those. Anything else is shown as its text, and cannot be changed there. Guessing at `stue` or `"a" + b`
  would replace what the author meant with what it is today.
- **An entity can always be swapped for another.** `dump.lights.kitchen` is the same one by another name
  (`PklDump.entityOf`). Where a name of the author's stands, or a part of one (`l.colourTemp`), the field shows that text, and
  nothing is replaced before another is picked. That one is written `dump.entities.x`.
- **An option is written as a call** (`.icon(…)`, the command `option`), which needs no parentheses round the card. One set in
  the card's braces is changed there and not moved: both say the same, and the form is not there to
  restyle a text. Taking the last one out of the braces takes them too.
- **What can be called on a card is read off its class** (`optionsOf` in `catalogue.pkl`): the methods
  that return the card itself and take what can be asked for. So an author's own class has its own,
  and one that takes a condition or a list is the text's, with completion.
- **One of many, as an entity, is found by typing** a part of its name or id, in the field itself. Typing is no
  choice: what was chosen stays until another is picked, so a text half written never reaches the file.
- **A card with no form says so in the form's place**: one in a loop or a function, as for moving it,
  or one made by no function of the list.
- **A button is off where the card cannot have it done, and never because the server is at work.** Each change
  takes the server a few hundredths of a second, and what was off for that long only flickered, some
  buttons and not others. What is pressed meanwhile waits its turn, and is done to the text as it is then.
  *Text* waits too, for the changes and not for the preview: typed in before them, the text has them refused.
  Until a card just tapped is looked up it is not known what it can have done, so they are off, and look it
  only where that takes long.
- **What is done to a card is over the text, and nothing to press is over the preview**, which is for looking and
  pointing: a panel there pushed the page down under the pointer. A pick leaves *Text* or *Form* as it
  was chosen, and brings the text to the card's line. Under the preview is a bar for what is done there:
  where a card is to go, and on a narrow page, where the text is another pane, what was picked.

### The editor runs a language server beside itself

The editor's completion comes from a language server run as a **subprocess** of the server against
the on-disk workspace, one per page. There are two, and `docs/pkl-editor-support.md` records what
they answer:

- **pkls**, the default: a port of Apple's to Rust. On a workspace of 13 files, all open, it takes
  18 MB where pkl-lsp takes 307, and marks a first mistake after 0.2 s where that takes 1.3. It is
  young and one person's, so its version and checksum are pinned (`project/Pkls.scala`).
- **pkl-lsp**, Apple's own, for as long as pkls has not earned being the only one: the add-on's
  `language_server` option goes back to it. It is a jar and never embedded: it would exit the server
  when an editor tab closes (`exit` calls `exitProcess`), and it clashes with other dependencies.

The build stages both, and with neither the editor still serves, with no completion. The image has no
`pkl` CLI, which both ask about the project, so the build writes down what it would say, and pkls is
told to ask at the start of every session. It gets none of the server's environment, where Home
Assistant's token is.

**A deleted file is moved to `.fh/deleted`**, which nothing reads, since a phone is an easy place to
press the wrong thing and a workspace has no history of its own. `site.pkl` and `PklProject` cannot go.

**On a touch screen the editor never takes the focus by itself**: it would bring up the keyboard over what
the author came to read. While the editor is shown the keyboard makes the page smaller, so Save and the
panes' names stay above it.

**Where a name is written is shown in the same editor**, the library's files and the dump as well: F12, Ctrl
or Cmd and a click, or the button *Definition*, since a phone has neither; and the links in a hint. The language server answers with an address, and
the page shows the file if it is one of the workspace's or of its two packages (`EditorFiles`).

- **The library's are read from the package the lockfile names**, not from the add-on's own copy: a workspace
  may pin another version, whose lines are others, and the dump is in no jar. They are named as an
  import names them, `@fh-dashboard/components.pkl`, and no other package is read.
- **They cannot be changed**, by typing or by what a language server answers (a rename), and a save of one is refused by the
  server too. The bar says *Read-only*.
- **One gone to is listed under the workspace's own**, and every file opens where it was left, so the list is
  the way back.

The page waits a minute for a first answer, since pkl-lsp is a JVM that takes seconds to start on a
Pi. The server pings the socket, which Ember otherwise closes after a quiet
minute, and a page that loses it opens another. The status bar says which of these it is in.

**A proxy that lets no WebSocket through is told apart from a lost one**, since only the author can mend it,
and nginx is one until it is configured. A browser says nothing of why a socket failed, but a plain request
to the same address comes through, and is answered 426. The server tells its log as well, once for each
editor page: what comes then still has the socket's key, and no `Upgrade`. Behind ingress neither can be
seen, as Home Assistant takes the browser's socket before it asks the add-on for one.

Colours are the browser's own work, with tree-sitter and the grammars of Pkl and CEL as wasm
(`src/js/editor/grammars`): they are there before a language server is, and CEL inside a string has its own,
which no Pkl tool gives. pkl-lsp's semantic tokens mark only the names in doc comments, and a grammar
for CodeMirror's own parser would be ours to keep. The CEL strings are found by the name of what they are passed to (`expr`,
`exprOf`, `cel`, `celReading`), listed in `highlight.ts`.

## Alternatives rejected

- **The editor's rules in the browser, on tree-sitter's tree** — no request for each press, but a rule
  about types needs the server anyway, and the grammar is not Pkl's: it is wrong on an empty `//` that
  ends a container.
