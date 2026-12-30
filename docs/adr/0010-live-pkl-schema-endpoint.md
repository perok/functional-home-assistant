# ADR 0010 — The live Pkl schema endpoint + the `@fh-dashboard` / `@fh-home` aliases

- **Status:** Accepted
- **Date:** 2026-07-15
- **Scope:** the build phase, the workspace bootstrap, the `fh` script
- **See also:** ADR [0006](0006-pkl-authoring-track.md) (Pkl as the authoring language), ADR
  [0013](0013-dump-codegen-and-typing.md) (what the dump contains and how it is typed).

## Context

A dashboard entry pulls in two fh-owned Pkl artifacts with opposite lifecycles:

- **the library** (`@fh-dashboard`: the `hass.pkl` schema, the cards, the themes) — versioned,
  shipped with the add-on, one day publishable;
- **the dump** (`@fh-home`: THIS home's typed entities, areas, floors) — per home, regenerated as
  the home changes, never publishable.

Four kinds of author consume them, and they must all resolve the same names the same way. The
invariant the whole design hangs on:

> **Evaluation always runs against a fully-local project.** A running instance is something you
> **sync from** and **push to** — never something you **import from**.

### Use cases

| | evaluates on | `@fh-dashboard` from | `@fh-home` from |
|---|---|---|---|
| **End user, `/edit`** | the HA server | the bundled lib | the server's own dump, at startup |
| **End user, local editor** | their laptop | the instance (`/system/pkl/packages/`) | `fh pull` re-pins from the instance |
| **Repo developer** | laptop, local server | the repo's `lib/`, seeded on start | the server's dump, from a dev HA |
| **Component developer** | their laptop | the lib package + their own cards | `fh pull` |

## Decision

### Both aliases are cache packages, everywhere

The workspace's `PklProject` binds `@fh-dashboard` and `@fh-home` to **packages in the local
package cache** — one resolution mode for the server, `BuildApp`, the tests and a laptop, with no
path-form. An entry reads:

```pkl
amends "@fh-dashboard/entry.pkl"
import "components.pkl" as c            // the workspace's: amends @fh-dashboard/components.pkl
import "@fh-home/dump.pkl" as dump
```

Resolution runs **in-process** on pkl-core, with no CLI. The network is touched only for a remote
dependency not yet cached (a third-party card package), through the manifest's own
`evaluatorSettings.http.rewrites`, so one manifest serves the server and the `pkl` CLI alike. A
module imports its OWN package's modules relatively and another package's by alias; so publishing
the library later flips only its pin.

### The dump vs checksums — resolved by content-derived versions

A package version is checksum-pinned, and pkl's cache is keyed by `name@version` and wins over the
network at every layer: changed bytes under an unchanged version are **silently stale** (spiked —
even a full re-resolve re-pins the old checksum from the cache; a bumped pin then fails outright
until the entry is evicted). That is exactly right for a library and exactly wrong for a file
rewritten on every start.

So **the version is derived from the content**: `fh-home@1.0.0-g<hash-of-zip>`, built
deterministically. Each version's bytes never change, so checksums stay honest; a changed home
mints a new cache entry; an unchanged one re-derives the same version. `fh pull` just rewrites the
pin (`uri` + `checksums` together). The library is versioned the same way (`<base>-g<hash>`), so no
cache anywhere can hold stale bytes under a current name.

### The load-bearing constraint: module identity

**Pkl identifies a module by the artifact an import RESOLVES to.** Two files with byte-identical
`hass.pkl` give two incompatible sets of classes — `Expected value of type "hass#Entity", but got
type "hass#LightEntity"` — while several URIs onto ONE file are harmless. Entries pass `dump.*`
entities into the cards, so the dump and the library must reach the same `hass` artifact: the dump
package declares `@fh-dashboard` as its dependency and imports `@fh-dashboard/hass.pkl`, which lands
on the same cached artifact the cards import relatively. A test probe must never stage a second
copy of the schema.

### Track A — `/system/pkl/*`, a serving surface only

The server never imports from itself. The routes exist for external consumers, and are admin-only
(ADR 0023): `.fh/base.pkl` reads the token `fh login` saved and declares it as an `http.headers`
entry for the instance's URL, so the pkl CLI, and pkl-lsp which runs it, send it unasked.

- **`/system/pkl/packages/<name>@<version>[.zip]`** serves pkl's own remote-package protocol
  straight from the cache the instance evaluates from, for every version it holds (so an older pin
  still resolves); `/system/pkl/packages` is the discovery index a pull pins from. Only immutable,
  versioned artifacts go through it.
- **`/system/pkl/dump.pkl`** is the current dump as text, for humans: `no-cache` + `ETag`, because
  per-home data under an unchanging URL must never be reused stale.
- **`/system/pkl/{base.pkl,PklProject,gitignore}`** serve the scaffold byte for byte, so a laptop
  workspace is identical to the add-on's by construction.

Its client is the **`fh` script** (`scripts/fh.sc`, scala-cli, installed by one curl from GitHub
and self-updating by sha256): `init` writes the scaffold and this machine's instance URL, `pull`
re-pins `@fh-home`, `push` evaluates locally and sends the result (`--watch` re-sends only the
entries a change reaches, by the same import analysis the server watches with). The laptop side is
only fetch-and-write, which is why it is a script and not a jar. One pkl CLI trap it works around:
the CLI applies a project's `http.rewrites` only when run FROM the project directory, and an IDE
syncing a project from elsewhere ignores them, so `fh init-lsp-fix` writes the rewrite to the
user-level `~/.pkl/settings.pkl`, with a header that reads the token from the workspace instead of
copying it (the settings evaluator reads files from pkl 0.33).

### Push: a result, or a source

A component developer's cards exist only on their laptop, so the instance cannot evaluate their
entry. They evaluate locally and push the **result** (`POST /system/push/:slug`): the wire model is
self-contained, so it needs nothing on the server, is validated exactly as an evaluated entry is,
and is ephemeral. `fh push --write` is the persistent counterpart: it sends the **source** — the
entry and its whole local import set — through the editor's own file route, so the instance owns
and re-derives it, and a file that does not build locally is never written.

### A draft: unsaved text, for its author alone

`/edit`'s preview shows the site with what is typed and not saved (`Draft`). It is a **site of its
own**, one per open editor page: a second `LiveSite` and `Server` over the same home, mounted under
`/edit/draft/<id>/` the way ingress mounts the real one, for an admin only, and gone when the page's
stream ends. The alternative was a third kind of entry in the served site, beside the evaluated and the
pushed; every list of pages, link, access rule and reload would then have had to know to leave it out.

- **It holds the islands of the page being looked at.** Each is the served one, unless a file it is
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
- **Its presses act on the home**, as a preview's always did. `PklProject` is the one file not
  drafted: a new pin has to be resolved first.

### Who knows what

`/edit` does more to the text than take what is typed. Each thing it can do is held to this:

1. **The text is the only source.** What is done to a card is one change of the text in the editor, so
   undo, the unsaved mark and the draft work as for typing. Nothing about a card is kept elsewhere.
2. **The server knows Pkl and the browser does not.** The evaluation says where a card is written
   (`CardPlaces`), and Pkl's own parser what can be done to it there (`CardMoves`). The browser has the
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

### Moving a card is an edit of the text

In the preview a card is picked, and ↑ and ↓ exchange it with the item next to it in the text
(`CardMoves`, `POST /edit/moves`).

- **Which item of which list a card is** (`CardPlaces.Item`) is the evaluation's to say: a card given a
  name first is moved where it is placed, not where it is made. One that stands in several lists is
  said to stand in none.
- **In a loop or a function it cannot be moved**: one edit is of every card made there.
- **A move is of whole items**, a loop or a condition among them, with the comments right above and
  after them; what stands between them stays. So moving back gives the text there was.

### `/edit` runs a language server beside itself

The editor's completion comes from a language server run as a **subprocess** of the server against
the on-disk workspace, one per page. There are two, and `docs/pkl-editor-support.md` records what
they answer:

- **pkls**, the default: a port of Apple's to Rust. On a workspace of 13 files, all open, it takes
  18 MB where pkl-lsp takes 307, and marks a first mistake after 0.2 s where that takes 1.3. It is
  young and one person's, so its version and checksum are pinned (`project/Pkls.scala`).
- **pkl-lsp**, Apple's own, for as long as pkls has not earned being the only one: the add-on's
  `language_server` option goes back to it. It is a jar and never embedded: it would exit the server
  when an editor tab closes (`exit` calls `exitProcess`), and it clashes with other dependencies.

The build stages both, and with neither `/edit` still serves, with no completion. The image has no
`pkl` CLI, which both ask about the project, so the build writes down what it would say, and pkls is
told to ask at the start of every session. It gets none of the server's environment, where Home
Assistant's token is.

The page waits a minute for a first answer, since pkl-lsp is a JVM that takes seconds to start on a
Pi. The server pings the socket, which Ember otherwise closes after a quiet
minute, and a page that loses it opens another. The status bar says which of these it is in.

Colours are the browser's own work, with tree-sitter and the grammars of Pkl and CEL as wasm
(`src/js/editor/grammars`): they are there before a language server is, and CEL inside a string has its own,
which no Pkl tool gives. pkl-lsp's semantic tokens mark only the names in doc comments, and a grammar
for CodeMirror's own parser would be ours to keep. The CEL strings are found by the name of what they are passed to (`expr`,
`exprOf`, `cel`, `celReading`), listed in `highlight.ts`.

### The add-on workspace

The library never enters the user's directory: it **versions independently of the runtime** and is
resolved from a persistent package cache that survives image upgrades. By default the cache is
pkl's own (`$XDG_CACHE_HOME/pkl` or `~/.cache/pkl`), so the server, `fh`, the CLI and pkl-lsp share
one; the add-on overrides it to `/data`, since its default lives in an image layer. An unusable
cache dir aborts the boot naming it.

**The per-reader values come from the reader, never from the directory.** One workspace is used
from several machines, which agree on everything it contains and disagree on exactly two things:
where this machine's cache is, and which instance to resolve packages from. Those come from the
process's environment first (`FH_PKL_CACHE_DIR`, `FH_INSTANCE_URL`), then a reader-owned
`.fh/machine.json`; the instance writes neither.

The bootstrap, idempotent on every start:

1. **Seed the cache** with the bundled library under its content-derived version.
2. **Write the machine-owned files**: `.fh/base.pkl`, static and byte-identical everywhere (it
   reads the pins and the reader's values), and `.fh/pins.json`, the two pins, rewritten as they move
   (a real change backed up, the newest 50 kept).
3. **Write the user's files once**: `PklProject` (amends `base.pkl`, no pin of its own, so it
   tracks the bundled library until the user adds one to freeze it), `.gitignore`, and with the
   starter site its `components.pkl`. Nothing the user authored is moved or overwritten.

### The watch set, and why the library does not hot-reload

The source watcher follows the entry and its loose (non-package) imports, from pkl's own import
analysis; the cache packages are not files under the workspace. So **the library is immutable per
version**: an edit to it takes effect on a restart or `fh push`, which seed a new version. That is
the cost of one resolution mode, and the norm for a deployed add-on.

### Refreshing the dump

The dump changes when the *home* changes, so it has its own trigger — HA registry events (debounced)
and an admin-only on-demand route — feeding one **validate-then-swap**: build the new dump, evaluate
the site against it in a copy of the workspace, and move the pin only if nothing that builds today
breaks. A dashboard already broken does not veto. The automatic ones start at least 30 s after the
last one ended, reconnects included; three changes within an hour log a warning naming the entities
and properties that moved, since each change evaluates the whole site. The previous immutable version stays in the cache
as the trail.

**The home is read only once Home Assistant has started** (`RegistryDump.fetch` waits for `RUNNING`):
while it starts, whatever an integration has not set up yet is missing, and a dump taken then would
be short. **A boot waits for neither**: it serves the last pinned dump, whose evaluation is the
cached one below, and the home as it is now comes in by the same validate-then-swap, once even with
the registry watch off, tried on each connection until it succeeds. The on-demand route answers after
10 s that the refresh goes on, since a proxy cuts a longer wait. A boot waits for Home Assistant only when the last dump cannot be served:
there is none, or a library upgrade came with this start, since a dump's text is written for one
library and is not repackaged under another.

An evaluation is **cached on disk**, keyed on the content of every module it reads (workspace files
by path, packages by version) and the pkl-core version, because on a Pi one evaluation is seconds:
a restart with nothing changed evaluates nothing.

## Alternatives rejected

- **Relative file imports for entries** — works only in a checkout, and a plain-file base amended
  by an alias-imported module gives two identities.
- **Importing the library over HTTP from the instance** — a host literal in every entry, a
  self-import cycle at boot, and an HTTP module cannot resolve an `@alias` at all.
- **Pointing `@fh-home` at the instance as a fixed-version package** — wrong on checksum grounds
  (above).
- **The dump inside `@fh-dashboard`** — it would have to move out the moment the library is
  published, the worst time to first exercise the identity constraint.
- **The dump as a plain file beside the entries** — a relative path in every entry, and a top-level
  file scanned as a dashboard.
- **A package member importing its own package by alias** — the alias belongs to the consumer.

- **The editor's rules in the browser, on tree-sitter's tree** — no request for each press, but a rule
  about types needs the server anyway, and the grammar is not Pkl's: it is wrong on an empty `//` that
  ends a container.

## Open follow-ups

- **A wire-format compatibility stamp**, so a runtime refuses output from a newer library with a
  clear error. Deferred until the library and the add-on actually ship separately; its shape wants a
  design discussion.
- **A canonical host** for the `/system/pkl` routes, unified with whatever remote access settles on
  (issue #98).
- **`fh` script:** a pushed slug that shadows a real entry is replaced by the next source reload
  (decided: the file is the authority; the follow-up is telling the author); Windows is untested;
  `push` renders with the laptop's pkl version.
- **Checksums in the manifest** are adopted for `@fh-home` (the script writes `uri` + `checksums`
  together) and not for `@fh-dashboard`: a user's pin override would inherit a stale checksum from
  the base it amends.
- **Publishing the library** is a GitHub release behind `pkg.pkl-lang.org`
  (`package://github.com/…` does not work); an air-gapped install mirrors it through
  `http.rewrites`, which may target plain `http://` and still verify checksums.
