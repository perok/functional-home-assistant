# 0021 — One entrypoint: islands are data

## Context

A dashboard was a FILE: the server evaluated every top-level `*.pkl` and took its name as the slug,
so the set of dashboards was implicit in a directory listing. Three costs followed: **nowhere to put
anything that spans dashboards** (the default slug lived in an add-on option, invisible to the
dashboards; access rules would have needed the same); **membership frozen at boot**; and **no
ordinary modules** — a helper file beside the dashboards became a (broken) dashboard.

## The decision

**One entrypoint, `site.pkl`, which names every island there is**, amending the library's
`site.pkl`:

```pkl
amends "@fh-dashboard/site.pkl"
import "components.pkl" as c   // the workspace's components, with its defaults

default = "home"

islands {
  ["home"] { title = "Home"; card = (c.grid) { children { … } } }
  ["kitchen"] = import("kitchen.pkl")   // a module amending entry.pkl
}
```

A file is an island only because a key points at it; the key is its part of the URL (ADR 0002). Two
authoring forms, one type: amend a key into existence, or assign an imported module (the CALL form,
`import("x.pkl")`). The file is named `site.pkl` because it is the site — naming it after one of the
things it contains would also have collided with existing workspaces' files.

The three costs are paid at once: site-wide settings have a home (`default`, the `frame` every
page is shown in, and the `access` rule of ADR 0023); membership is ordinary data the reload re-reads;
any other file is a module. What every CARD starts from is not a site setting: that is the workspace's `components.pkl` (ADR 0015),
since an island's file importing `site.pkl` back would hit Pkl's nested-scope rule (ADR 0006).
Islands being data also makes them generable — a `for` over the floors gives one per floor.

### An island is written where it is used, and listed once

An island can hold others in a `c.islands` card (ADR 0002). `site.pkl` walks from its own `islands` to
the ones those hold, as `components/popup.pkl` collects popups from the taps that open them
(`components/islands.pkl`), and writes each once, by name, with what stands in which beside them:

```json
{ "islands": { "upstairs": {…}, "bedroom": {…}, "energy": {…} },
  "outermost": { "default": "upstairs", "islands": { "upstairs": "upstairs", "energy": "energy" } },
  "inside": { "upstairs": { "default": "bedroom", "islands": { "bedroom": "bedroom" } } } }
```

- **In Pkl, not in the server.** The nested JSON would hold an island once per place it stands in, and
  one that leads back to itself would never finish. In Pkl that is a reference: the walk stops at a
  name it has, and the server refuses the site (`SitePaths.from`).
- **What stands where is the site's, not the island's.** An island holding the list would change with
  every one added to it, and the frame's would repaint every open page.
- **An island's name is its key**, one per site. The same island in several places is one; two that
  differ under one name are a Pkl error asking for a `name` on one of them, and the keys stay.
- **What an island owes where it stands is checked per island** (`PlacedIslands`): that no id of it
  reads as one of another on its page, and that the pages it is on wear one theme. So a boot loses the
  one at fault, not the site, as with any other rule the server checks.

### Membership is live, and it had to be

With one file, the keys change on an ordinary edit, so the reload must handle a slug that did not
exist and one that no longer does. The registry is a signal of slug → live state that drives each
slug's step: installing a slug IS starting its step, removing one IS stopping it, so there is one
start path. **A pushed slug is never reclaimed by a reload**: each slug records where it came from,
the entrypoint or a push, and the registry applies an evaluated site from that record — which also
makes an unchanged island cost nothing.

### An edit is one change of the site

One entrypoint compiles or it does not, so an edit is served whole or not at all (ADR 0018). A
boot, with no version to fall back on, takes what it can:

- **One island fails to decode or validate** → only the pages it is on show the error. The site is
  decoded per island for this, and so that the message can name every one at fault.
- **The entrypoint will not evaluate, or its frame does not compile** → nothing else can be served:
  the failure goes under `dashboard`, which `/` resolves to. Evaluating is one run for the whole site,
  so a mistake Pkl itself finds is here, in whichever island it is: a missing `card`, a type error.

The default is resolved per REQUEST against live membership, so deleting the default
island does not make `/` a 404. The add-on's `default_dashboard` option is gone: two ways to name
the default is the parallel-mechanism smell.

### The site's theme is worn, not copied

`site.pkl`'s `theme` is on the wire once. An island's `theme` defaults to null and wears the
site's; one it sets replaces the site's whole, so sharing part of one is an explicit module both
import. **A page wears one theme, the outermost island's**: one inside another takes it, and is
refused where it sets its own or stands under two. An island decodes with the theme its author set,
or none; the site's decodes once, and compiling gives it to every island without one. Each distinct
theme is compiled once (`CompiledTheme`: minified, its page tags built) and the islands wearing it
hold that one, one rebuilt by a reload or pushed alone included (`DashboardBuild.compiler`). A theme
that does not minify fails the islands wearing it; an island's own validation needs no theme, which
only swaps class names. `access` has the same precedence, and the instance keeps both
(`Site.Defaults`), so an island pushed alone takes them from the site it joins and follows them
when they change (`LiveSite.settle`). It keeps the place it had, or joins the site's own; one that
holds others is refused, since only the site says what stands in it. No theme is
ever made up: a site without one is refused, and so is an island that sets none pushed before
`site.pkl` has evaluated once. The site's `frame` (ADR 0002) is on the wire once too, compiled in
each theme an outermost island wears and kept with the two others; before a site has evaluated, a
pushed island is a page without one. `css` stays per island: it is the
library's, and the same bytes for each.

## Alternatives rejected

- **Free-standing files beside the entrypoint** (a naming convention, or "any file the
  entrypoint does not import") — keeps two answers to "what is served", and a helper module one
  careless filename from being served.
- **The site's theme laid under each island in Pkl**, so an island's `theme { … }` amends it
  — the wire then repeats the whole theme per island (~29 KB each), and the amend is an implicit
  layer a reader cannot see.

## Consequences

- **Upgrading is a non-event**: an existing workspace keeps its files as ordinary modules and gets a
  starter `site.pkl`; serving an old file is one key. The boot log names the files it found.
- `sbt dashboardBuild` takes no argument: the artifact is the whole site.
- A dump refresh validates the entrypoint, with the same "already broken does not veto" rule one
  level up.
