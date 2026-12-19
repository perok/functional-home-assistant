# Plan: swap a theme's stylesheets in place

Navigating by repaint (ADR 0002) reloads whenever the target's `headHash` differs, and that hash
covers the theme's stylesheets and theme-color metas. Neither needs a reload: removing a
`<link rel=stylesheet>` un-applies it, and a meta's content can be set. Only a theme script cannot
be undone. So a navigation between themes that share their scripts (every theme amending Beer)
should repaint too.

## Decided

- **`headHash` shrinks to what cannot be undone**: the theme's `scripts`, its `inlineScripts` and
  its `offlineBanners` (markup outside the root, rarely differing). The stylesheets, deferred
  stylesheets and theme-color move into `styleHash`, so a difference costs head patches, on a
  navigation, a reconnect and a live edit alike.
- **One shell function owns the theme's head**: `fhHead(sheets, deferred, colors)`. It keeps
  every link already there in place, adds what is missing in order after a `<meta name=fh-sheets>`
  anchor, removes the stale ones only once every added sheet has loaded (or failed), and sets the
  theme-color metas. Theme links and metas carry `data-fh-head`, so nothing else in `<head>` is
  touched. The server sends it from `headPatches`, before the root.
- **A navigation loads the sheets before it posts.** Each `_nav` entry carries its target's
  sheets (as served, through the asset cache). `fhNavigate` adds the missing ones with
  `media="not all"` (fetched, not applied — the `deferredStylesheets` trick) and waits for them;
  a failure or a timeout falls back to a page load. `fhHead` on landing finds them loaded, flips
  their media and removes the old ones.
- **The page owns the view transition, not the replace.** Datastar's `useViewTransition` captures
  the old screen at the next frame, after every frame that arrived in the same chunk has run, so
  the head patches (the tokens already, now the sheets) would land on the old root. Instead
  `fhNavigate`, once the sheets are loaded, starts the transition and posts from inside its
  update callback, which `fhLanded` resolves: the screen stays on the old page until the whole
  opening is in. The navigated replace is a plain `mode replace`. Without
  `startViewTransition` (iPadOS 15) the frames apply as they arrive, as today.
- **A live edit** that changes a sheet has no step before it: `fhHead` keeps the old sheets until
  the new ones load, so the page shows the edited body in the old styles for a moment rather than
  unstyled.

## Steps

1. Hashes split, `fhHead`, the head markup marked, `headPatches` sending it; an edit that changes a
   stylesheet patches instead of reloading.
2. `_nav` with sheets, the preload in `fhNavigate`; a smoke test: navigating to a dashboard whose
   theme adds a stylesheet repaints and applies it, and one with other scripts still reloads.
3. Docs: ADRs 0002 and 0011, the architecture doc, `writing-dashboards.md`; delete this plan.
