# 0018 — An edit is served once it compiles; a boot without a version shows the error

## Context

A site whose Pkl source is broken — a bad edit, a removed entity, a stale import — must not take
the server down: the server exists to *fix* the sources. While somebody edits, the pages of
everybody else in the house are open, and a half-finished save is the normal state of a file.
`sbt dashboardBuild` stays eagerly failing on purpose: that is a person at a terminal wanting an
error.

## Decision

**An edit is taken whole or not at all.** The site is one entrypoint (ADR 0021), so it compiles or
it does not: one that does not evaluate, or holds one dashboard that does not compile, changes
nothing that is served, membership, theme and access included (`LiveSite.applySite`, `hold`). One
broken dashboard therefore holds back edits to the others until it is fixed, and what is open is
always one version of the site.

- **It is said, since what is served looks right and is not the site on disk**: the log has the whole
  error, and an open page of an admin a toast with its first line, again on each stream it opens
  while the edit is held. Only an admin's: the message quotes the source, and nobody else can act.
- **The editor shows it under the line at fault**, a broken boot's too (`LiveSite.problem`). The place is
  read out of the message (`BuildError`), so the log, the page and the editor have one text. These are
  not pkl-lsp's marks: it checks types as they are written, and evaluates nothing.
- **The fix is the next save**: every source edit evaluates the site again, and the files the held
  edit imports are watched, since the fix may be in one of them.

**A boot has no version to keep**, so there each dashboard stands alone: each slug's state is
`Ready` or `Failed(message)`, and the rendering machinery never sees `Failed`: it collapses at a
handful of seams, so everything else keeps taking a concrete renderer. The same goes for reloads
until something of the site has compiled.

- **Boot tolerates any failure, including all of them**, so a workspace that has never built still
  boots — to the editor and an error page. An entrypoint that will not evaluate at all
  registers one failed slug, `dashboard`, which is also what `/` resolves to. A root island that does
  not compile is a failed slug like another, and every page shows it. The last version is not kept on disk,
  so a restart with a broken site shows the error pages.
- **The error page is the fix path**: a self-contained document naming the slug and the escaped
  error, linking the editor to the entrypoint. Non-HTML consumers see a failed slug as absent. A
  held edit replaces the message on a page that has no version either.
- **Recovery is a dedicated stream, not a meta-refresh.** The error page subscribes to its slug's
  state with no session and no cursor, and reloads when the slug recovers or its error CHANGES —
  never on a poll, and never for an unchanged failure, so it cannot loop. Its first element is an
  inert marker that a test can await as proof the stream subscribed. Known limitation: a re-break
  while the stream is down is missed until the next state change, since closing it would need the
  page to report what it showed.
- **The default is chosen from membership, never from build status**: the site's `default` wins
  whenever it names a registered dashboard, even a failed one, whose error page at the root is the
  point. Resolved per request, so deleting it falls back rather than 404ing.

## Rejected

- **Skipping the broken entry at boot** — invisible, unrecoverable without a restart, and the root
  silently moves.
- **A broken edit replacing the dashboard with its error page** — the previous rule: every save in
  the middle of an edit took the dashboard from whoever was using it. Its reason, that a page kept
  as it was looks fine and is stale, is what the toast answers.
- **Taking the dashboards that compile and keeping the others** — two versions of the site open at
  once: a link to a dashboard that is not there, a theme on half the pages.
- **Retry/backoff of the build** — the edit is the repair loop.
- **Minting a failed slug's entry on its first successful build** — a mutable registry and a
  parallel slug→error structure, where one entry per slug repaired by a single write suffices.
- **The message stored beside the state** — a side table kept in step is the drift this removes.
- **Recovery over the shared patch stream** — drags the session machinery along for a connection
  that uses none of it.
- **A hand-rolled `EventSource` on the error page** — the Datastar convention the live page uses
  deletes the script.
