---
name: datastar
description: Datastar reference for the fh-dashboard-view dashboard — points to context7 for general docs, plus pinned-bundle corrections and project conventions context7 doesn't have. Use when writing or reviewing Datastar attributes/templates, SSE patch logic, or signal usage.
---

# Datastar

For general Datastar docs — attribute syntax, SSE event types, philosophy ("Tao"),
patterns/howtos, anti-patterns — use the **context7 MCP tool**
(`resolve-library-id` → `/websites/data-star_dev`, then `query-docs`) instead of
web search or vendored copies. We vendor the latest v1, so the current upstream docs are the
right reference. A patch release can still break us: v1.0.5 did, twice (`KNOWN-ISSUES.md`,
below).

What context7 can't tell you — covered below instead:

## Verified against the pinned bundle — docs are prose, not the shipped code

Any docs (context7 included) describe upstream behavior, not necessarily
the vendored bundle, `modules/fh-dashboard-view/src/js/vendor/datastar/datastar.js` (its
first line names the version). Where they disagree, the bundle wins. Check it for
anything load-bearing; `grep -o` on the minified source is enough to settle most questions in
a minute. Minified names change between versions, so a quote below is only as current as the
version it names.

**Upgrading** is replacing the three files in that folder (`datastar.js` and `datastar.d.ts`
from the release tag's `bundles/`, `LICENSE.md` from its root), leaving our own
`KNOWN-ISSUES.md` there. Then:

1. Diff `library/src` between the two tags (`engine/`, `plugins/`). The release notes miss
   changes: v1.0.5's two breaks were one understated line and one absent.
2. Run `DatastarMorphContractSuite`, `*Oracle*` and the smoke suites. A contract failure
   means something we rely on moved; `KNOWN-ISSUES.md` says which failures are good news.
3. `git grep` the old version number and re-check each claim that names it.

**Bugs and traps in this bundle** (retry budget, a first read that throws, view-transition
order) are in `modules/fh-dashboard-view/src/js/vendor/datastar/KNOWN-ISSUES.md`.

**Signal filtering on an action.** Docs have shown a flat `@post('/api', {include: ...})`
form in the past. The real option is nested:

```
filterSignals: { include: /.*/, exclude: /(^|\.)_/ }
```

- Nested under **`filterSignals`**. A top-level `include`/`exclude` is silently ignored —
  no error, you just get the defaults.
- Patterns are **regexes, not globs** (`typeof e === "string" ? RegExp(...) : e`), so the
  `.` in `'user.*'` matches any character.
- **`_`-exclusion is the DEFAULT** (`/(^|\.)_/` — the name, or any path segment, starting
  with `_`). That is why this project names client-only signals `_reload`/`_sse`. Nothing
  needs to ask for it, and `exclude: '_*'` is actively harmful: as a regex that is "zero or
  more underscores", which matches everywhere and strips EVERY signal from the request.

**`null` DELETES a signal — it does not set one to null.** The store proxy is
explicit (`if (a == null) delete r[o]`), and every binding already subscribed to
that name is orphaned: reading the name afterwards re-creates it as `""`, which
nothing is watching, so those elements never update again. **Nothing is reported
anywhere and the rest of the page keeps working** — one dead signal, not a dead
page, which is what makes it hard to spot. A server-sent `{"s": null}` does the
same thing as a client-side `$s = null`.

Consequence: **no signals frame may ever carry a JSON null.**
`Datastar.signalsJson` carries the rule (a rule and not a type, because
`Patch.Signals` is deliberately `Json`-valued — the cursor rides in it as a
nested object).

**`''` is a PRESENT attribute to `data-attr`, and a falsy one to `data-style`.**
Two plugins, two readings of the same value, and only one of them is documented:

- `data-attr` treats `''` as HTML's boolean-attribute spelling and SETS the
  attribute. A `data-attr:disabled` reading a signal that rests at `''` sits
  permanently disabled. Spell the predicate — which is what Datastar's own docs
  do: `data-attr="{disabled: $foo == ''}"`.
- `data-style` treats `''` as falsy and restores the original inline style.
- `data-attr` handles **null** correctly: an expression evaluating to null
  removes the attribute, so `data-attr:aria-label="$foo"` is exactly as it looks.
  The trap is in assigning null to the signal, not in the plugin.

**`data-ignore-morph` makes a subtree PERMANENTLY unpatchable, not merely morph-skipped.**
The docs state none of this. Two independent guards, read off the bundle.

The top-level entry (`morph` in `library/src/plugins/watchers/patchElements.ts`), which runs
**before any mode branch**:

```ts
if ((isHTMLOrSVG(oldElt) && isHTMLOrSVG(newContent) &&
     oldElt.hasAttribute('data-ignore-morph') && newContent.hasAttribute('data-ignore-morph')) ||
    oldElt.parentElement?.closest('[data-ignore-morph]')) return
```

Precedence is `(A&&B&&C&&D)||E`, so:

- **Clause E is one-sided, unconditional and applies in every mode.** Any element *inside* a
  marked subtree is refused as a patch target — silently, no error. Marking a host to protect
  it from an ancestor's re-send also kills every live update to everything under it. This is
  what makes the attribute unusable as a "skip this subtree during someone else's morph"
  tool; it is a "this DOM is client-owned, server keep out" tool.
- **Clause A–D is both-sided**, and covers the element itself. A patch aimed AT a marked
  element (any mode, `Inner` included) is refused only when the ARRIVING fragment also carries
  the attribute. A server that emits it in one rendering form but not the other gets an
  ordinary morph — the subtree it meant to protect is blown away.
- `closest` starts at the parent, so clause E never catches the marked element itself.

The per-node walk has the both-sided check too, so the skip also applies while an ancestor is
being morphed:

```ts
if (oldElt.hasAttribute('data-ignore-morph') && newElt.hasAttribute('data-ignore-morph')) return oldNode
```

It returns the existing node *before* attribute reconciliation, so the element's own
attributes are preserved as well as its children.

**`data-bind` beats a co-located `data-attr:value` from the first pass.**
`data-bind` sets `.value` through the IDL before any user interaction, which
raises the browser's dirty-value flag, so the content attribute never positions
the control even once. Reasoning from the HTML spec alone gets this wrong (it
predicts "inert only after a drag"); the answer is inert at t=0.

All of these are measured in `DatastarMorphContractSuite`, which carries a CONTROL for
the silent ones — a deliberately throwing expression IS reported — because an
earlier version of that test concluded far too much from a silence it had not
shown was meaningful. **Do that:** when a spike's result is a surprise, add the
control that separates "the thing I think happened" from "my harness is lying"
before writing the conclusion down.

## Project-specific conventions (fh-dashboard-view)

- Attributes use **colon** syntax: `data-on:click`, `data-bind`, `data-signals`
  (not `data-on-click`).
- The server sends what a change reaches: a value with a `signal` as one
  `datastar-patch-signals` frame per batch, the rest as morphs, the frame FIRST (ADR 0012, 0017).
- A tap posts `sse/call/<slug>/<callId>?node=<id>`: the id of a call the dashboard declares,
  never a service or an entity. Values go in the body, `payload: {conn, posted, seen}`, and it
  is sent once (`retryMaxCount: 0`). `core/tap.pkl`'s `post` is the one place that spells it
  (ADR 0023, 0024).
- A refused action answers 200 with `datastar-patch-signals`: the bundle drops the body of
  anything else.
- **Signals are not free.** Every non-`_` signal is serialised into every action POST that sets
  no `payload`. Prefix a signal with `_` unless the server reads it from such a body.
- **The page's stream names what it sends** (`Server.SseRetry`'s `filterSignals`, from
  `Server.SseInclude`): `conn`, the resume cursor `_cursor.*`, the committed node variables. A new
  signal the reconnect must carry goes in that regex, or the server never sees it.
- **`Server.cursorOf` reads the cursor all or nothing** (`_cursor`: `reloadHash`, `patchHash`,
  and per part of the page `p0`: `send`, `own`; ADR 0011), falling back to the URL's params, which are frozen at page render.
  Drop one field and every reconnect resumes from the page's first version.
