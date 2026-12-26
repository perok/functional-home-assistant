# 0021 — One entrypoint: dashboards are data

## Context

A dashboard was a FILE: the server evaluated every top-level `*.pkl` and took its name as the slug,
so the set of dashboards was implicit in a directory listing. Three costs followed: **nowhere to put
anything that spans dashboards** (the default slug lived in an add-on option, invisible to the
dashboards; access rules would have needed the same); **membership frozen at boot**; and **no
ordinary modules** — a helper file beside the dashboards became a (broken) dashboard.

## The decision

**One entrypoint, `site.pkl`, whose value is a map of slug → dashboard**, amending the library's
`site.pkl`:

```pkl
amends "@fh-dashboard/site.pkl"
import "components.pkl" as c   // the workspace's components, with its defaults

default = "home"

dashboards {
  ["home"] { title = "Home"; card = (c.grid) { children { … } } }
  ["kitchen"] = import("kitchen.pkl")   // a module amending entry.pkl
}
```

A file is a dashboard only because a key points at it; the key is the slug and the route. Two
authoring forms, one type: amend a key into existence, or assign an imported module (the CALL form,
`import("x.pkl")`). The file is named `site.pkl` because it is the site — naming it after one of the
things it contains would also have collided with existing workspaces' files.

The three costs are paid at once: site-wide settings have a home (`default`, the `frame` every
dashboard is shown in, and the `access` rule of ADR 0023); membership is ordinary data the reload re-reads; any other file is a module. What
every CARD starts from is not a site setting: that is the workspace's `components.pkl` (ADR 0015),
since a dashboard file importing `site.pkl` back would hit Pkl's nested-scope rule (ADR 0006).
Dashboards being data also makes them generable — a `for` over the floors gives one per floor.

### Membership is live, and it had to be

With one file, the keys change on an ordinary edit, so the reload must handle a slug that did not
exist and one that no longer does. The registry is a signal of slug → live state that drives each
slug's step: installing a slug IS starting its step, removing one IS stopping it, so there is one
start path. **A pushed slug is never reclaimed by a reload**: each slug records where it came from,
the entrypoint or a push, and the registry applies an evaluated site from that record — which also
makes an unchanged dashboard cost nothing.

### An edit is one change of the site

One entrypoint compiles or it does not, so an edit is served whole or not at all (ADR 0018). A
boot, with no version to fall back on, takes what it can:

- **One dashboard fails to decode or validate** → only that slug shows the error. The site is
  decoded per slug for this, and so that the message can name every dashboard at fault.
- **The entrypoint will not evaluate, or its frame does not compile** → the failure goes under `dashboard`, which `/` resolves to.

The default slug is resolved per REQUEST against live membership, so deleting the default
dashboard does not make `/` a 404. The add-on's `default_dashboard` option is gone: two ways to name
the default is the parallel-mechanism smell.

### The site's theme is worn, not copied

`site.pkl`'s `theme` is on the wire once. A dashboard's `theme` defaults to null and wears the
site's; one it sets replaces the site's whole, so sharing part of one is an explicit module both
import. A dashboard decodes with the theme its author set, or none; the site's decodes once, and
compiling gives it to every dashboard without one. Each distinct theme is compiled once
(`CompiledTheme`: minified, its page tags built) and the dashboards wearing it hold that one, a
dashboard rebuilt by a reload or pushed alone included (`DashboardBuild.compiler`). A theme that
does not minify fails the dashboards wearing it; a dashboard's own validation needs no theme, which
only swaps class names. `access` has the same precedence, and the instance keeps both
(`Site.Defaults`), so a dashboard pushed alone takes them from the site it joins and follows them
when they change (`LiveSite.settle`). No theme is
ever made up: a site without one is refused, and so is a dashboard that sets none pushed before
`site.pkl` has evaluated once. The site's `frame` (ADR 0002) is on the wire once too, compiled in
each theme a dashboard wears and kept with the two others; before a site has evaluated, a pushed
dashboard is a page without one. `css` stays per dashboard: it is the
library's, and the same bytes for each.

## Alternatives rejected

- **Free-standing dashboards beside the entrypoint** (a naming convention, or "any file the
  entrypoint does not import") — keeps two answers to "what is a dashboard", and a helper module one
  careless filename from being served.
- **The site's theme laid under each dashboard in Pkl**, so a dashboard's `theme { … }` amends it
  — the wire then repeats the whole theme per dashboard (~29 KB each), and the amend is an implicit
  layer a reader cannot see.

## Consequences

- **Upgrading is a non-event**: an existing workspace keeps its files as ordinary modules and gets a
  starter `site.pkl`; serving an old file is one key. The boot log names the files it found.
- `sbt dashboardBuild` takes no argument: the artifact is the whole site.
- A dump refresh validates the entrypoint, with the same "already broken does not veto" rule one
  level up.
