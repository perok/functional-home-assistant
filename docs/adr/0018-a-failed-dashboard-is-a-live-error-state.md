# 0018 — A failed dashboard is a live error state

## Context

A dashboard whose Pkl source is broken — a bad edit, a removed entity, a stale import — must not take
the server down: the server exists to *fix* the sources. Skipping it serves stale HTML with no fix
path and no hint that the edit was seen, and choosing the default among *built* dashboards silently
bounces the root to whatever did build. `sbt dashboardBuild` stays eagerly failing on purpose: that
is a person at a terminal wanting an error; the runtime is a person at a browser who needs the
server alive.

## Decision

**A failed dashboard is a live error state, not a skipped entry.** Every dashboard the site names is
registered, watched and served; what differs is what serving means. Each slug's state is `Ready` or
`Failed(message)`, and the rendering machinery never sees `Failed`: it collapses at a handful of
seams, so everything else keeps taking a concrete renderer.

- **Boot tolerates any failure, including all of them**, so a workspace that has never built still
  boots — to the editor and an error page. An entrypoint that will not evaluate at all registers one
  failed slug, `dashboard`, which is also what `/` resolves to.
- **The error page is the fix path**: a self-contained document naming the slug and the escaped
  error, linking the editor to the entrypoint. Non-HTML consumers see a failed slug as absent. A
  connected page is told to reload across either direction of `Ready` ⇄ `Failed`: the error page has
  no root to patch.
- **Recovery is a dedicated stream, not a meta-refresh.** The error page subscribes to its slug's
  state with no session and no cursor, and reloads when the slug recovers or its error CHANGES —
  never on a poll, and never for an unchanged failure, so it cannot loop. Its first element is an
  inert marker that a test can await as proof the stream subscribed. Known limitation: a re-break
  while the stream is down is missed until the next state change, since closing it would need the
  page to report what it showed.
- **Repair is live**: every source edit re-evaluates the site and sets every slug's state.
- **A failure of the ENTRYPOINT is site-wide, and membership survives it** (ADR 0021): every slug the
  site owns takes the message, and the slug set stands until the file says what the dashboards are
  again.
- **The default is chosen from membership, never from build status**: the site's `default` wins
  whenever it names a registered dashboard, even a failed one, whose error page at the root is the
  point. Resolved per request, so deleting it falls back rather than 404ing.

## Rejected

- **Skipping the broken entry** — invisible, unrecoverable without a restart, and the root silently
  moves.
- **Serving the previous renderer on a broken edit** — the dashboard looks fine and is stale, with
  no pointer to the break.
- **Retry/backoff of the build** — the edit is the repair loop.
- **Minting a failed slug's entry on its first successful build** — a mutable registry and a
  parallel slug→error structure, where one entry per slug repaired by a single write suffices.
- **The message stored beside the state** — a side table kept in step is the drift this removes.
- **Recovery over the shared patch stream** — drags the session machinery along for a connection
  that uses none of it.
- **A hand-rolled `EventSource` on the error page** — the Datastar convention the live page uses
  deletes the script.
