# Plan: theme inline scripts and banners swapped in place; navigation out of `Server`

Follow-up on #796. Today a target dashboard whose theme differs in `scripts`, `inlineScripts` or
`offlineBanners` is a page load (`reloadHash`). Only an external `scripts` URL really needs one:
an ES module that ran cannot be undone.

## 1. Theme inline scripts join the card-script set

- A theme's `inlineScripts` entry becomes what a card's `cardDef.script` is: a setup run once per
  page, which may return the function that undoes it. `fhScripts` runs it again only when its text
  changes, and undoes it when a dashboard without it is shown.
- Named `theme:<n>` in the set, so no card name can collide, and placed after every card's entry,
  which keeps today's order ("after every card's `cardDef.script`").
- Out of `reloadHash`, into `patchHash`. Emitted by `Renderer.cardScriptSet`'s caller, so the page
  head and every head patch carry the same set.
- No shipped theme has an inline script (theme-beer uses `scripts`), so the contract change
  reaches only a workspace's own theme. `theme.pkl`'s doc says the new rule.

## 2. Offline banners patched

- The banners are the theme's markup inside the page shell's signal element. Wrapped in one id'd
  element, they are patched (outer) with the head patches, so they leave `reloadHash` too.

After 1 and 2, `reloadHash` covers only the theme's `scripts`.

## 3. Navigation out of `Server.scala`

- The stream move and the navigation's pure parts (`navOf`, `headCall`, `leaveCall`, the landed
  call, `Navigated`) move to their own file; `Server` keeps the routes. A move only: no behaviour
  change, signatures as they are.

## Tests

- `ResumeSuite`'s "reloadHash tracks what a patch cannot undo, and only that": inline scripts and
  banners move to the patch side (plan-dictated).
- `StreamMoveSuite`: a target whose theme differs only by an inline script repaints, its script in
  the `fhScripts` set; one differing by `scripts` still loads.
- `CardScriptSuite`-style check that a theme script's undo runs when it leaves.
- `NavigateSmokeSuite`: the "another theme" case keeps differing by `scripts`.

## Docs

ADR 0011 (the reload hash covers only theme `scripts`), ADR 0002 (same-scripts rule), the
architecture doc, `writing-dashboards.md`, `theme.pkl`.
