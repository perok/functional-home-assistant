# Plan: the site is one card tree, and its path can be read

On #913. An author writes the whole site as one tree of cards, links are checked at the build, and a
part of the path can be a variable. Agreed with the maintainer in discussion on 2026-12-26; what is
still a proposal says so.

## What an author writes

```pkl
// places.pkl: names every file can use
import "components.pkl" as c

const floor = c.variable("floor")
const room = c.variable("room")
const office = c.view.navigate("upstairs/office")
```

```pkl
// site.pkl
card = (c.frame) {
  vars { places.floor.fromPath(); places.room.fromPath() }
  header = c.title("Home")
  main = (c.islands) {
    by = places.floor
    default = "upstairs"
    islands { ["upstairs"] = import("upstairs.pkl"); ["energy"] = import("energy.pkl") }
  }
  nav = c.select(places.floor).options(List("upstairs", "energy")).style("buttons")
}
```

```pkl
// upstairs.pkl, somewhere in its card
(c.islands) { by = places.room; default = "bedroom"; islands { … } }
```

Without a variable, `vars` and `by` are left out: links work and light up as they do now.

## Decided

- **`site.pkl` is written as an island is**: a `card`, with `theme` and `access`. Its `frame`, `islands`
  and `default` go. Another card than `c.frame` works; it only lacks the landmarks and the fixed bars.
- **`c.frame` is an ordinary card** with `header`, `main` and `nav`. `c.islands` knows nothing of `<main>`.
- **The header and the footer are cards, not islands.** No island without a key, so a page stays a chain.
- **A variable islands share is declared in `site.pkl`**, in the ordinary `vars`. What is in scope at the
  site's `c.islands` is in scope in every island: the same rule as inside one tree, past the hole. Only
  the site's, since every page has the site outermost, so an island has one set to compile against. A
  variable declared in any other island stays in that island.
- **The path is the value.** `fromPath()` declares a variable the path fills: the key shown at the
  `c.islands` whose `by` it is, and no value where none is on the page. It is never held beside the path,
  so no combination of them can be wrong.
- **Choosing one goes there**, and what is inside opens at its default. A leftover from the place left is
  never kept. Remembering it is for #798.
- **Links are paths**, `c.view.navigate("upstairs/office")`, spelled once in a shared file. No syntax for a
  link made of variables.

## Refused at the build

- a `navigate` to a path no page has, on any island and the site
- `by` with a variable not declared `fromPath()` in the site, or one used by two places of one page
- a `fromPath()` variable declared elsewhere than in the site, or declared again below it
- choosing a key the place does not have
- choosing a path variable in an island where its place is not sure to be on the page: only the island
  that holds the place, and those inside it, can. Elsewhere, `navigate`
- an ordinary shared variable: a value a tap sets that some reader in the site does not take. A session
  checks one island's readers (`Renderer.refusals`), and the next island opened may have others

## How

**1. The site as a tree.** `site.pkl` gets `card`; its page root is made as an entry's is, and the wire
keeps its shape: the site's own tree where `frame` is, `outermost` read from its `c.islands`, `inside` and
the flat `islands` as now. `FrameCard` becomes `c.frame`, `main` a nodes slot of it. The server still
compiles the site under `_site`, prefixes its ids and holds a copy per theme worn: none of that goes away.
New: a site with no `c.islands` is one page at `/`, so a `SitePaths.Place` can have no islands.

In Pkl: the card that places `c.islands` by itself today (`base/frame.pkl`) stops doing so, and the site's
is found by the walk an entry uses (`entry.pkl`'s `inner`). The site is a module beside `entry`, sharing its
functions and not its class: its `theme` is never null and it has no `title` or `name`.

**2. Links are checked.** The site's decode has every island and `SitePaths`, so it holds each link to
`SitePaths.at`. An anchor's path is on the wire (`tap.pkl`'s `navPath` slot); a card that is not an anchor
has it only inside its click script, so `tapRoute` declares it there too. An island pushed alone is held to
the site it joins. Independent of the other steps.

**3. Ordinary variables from the site.**
- *Compile*: `Dashboard.varScopes` starts every tree from a page scope, which holds `page_path` alone. The
  site's declarations join it, handed over with the theme and the rule (`Site.Defaults`), so popups and an
  island pushed alone have them too, and an edit of them rebuilds what reads them.
- *Values*: `PagePart.values` lays `page_path` over a part's own, and the site's values are laid the same
  way. The site's part, always the first, holds them, writes their URL parameter and commits their signal.
  Other parts only read, so nothing is sent twice.
- *A choice* is one step of the session that moves every part reading it, as a navigation moves `page_path`
  on the parts it keeps (`SessionSteps.navigate`, `commitVars`). A step today changes one part; this is the
  new piece at run time. Back, a reload and a reconnect restore the site's part first, then the others.
- *The check across islands* runs when the site is put together, after each island has compiled: the values
  a tap or the declaration can set, against what each island's readers take (`Renderer.refusals`' rule,
  asked of the compiled island and not of a session). It names both the tap and the reader. An island that
  fails it is refused, as one that does not compile is. An island pushed alone is held to the others live.

**4. Variables filled by the path.**
- *Value*: the wire's hole names its variable (`by`), and the value is the path's key at that hole. The keys,
  the defaults and `SitePaths` stay as they are; there is no second kind of path.
- *A choice* is a navigation: the page's path as far as the hole, then the key, and `SitePaths.at` fills in
  the defaults below. `PageActions.choose` has to turn off to `Server.swap` before it enters the session's
  step: `swap` runs a step of its own, and one inside another waits forever. Where `swap` refuses (a theme
  with other scripts), the page is told to load the address.
- *The pressed option* lights at once by its pending ask, which the landing clears, as it clears a link's.
- `page_path` stays for lighting a `navigate`, inside the library. The guides stop naming it.

## Open, with a proposal

1. **`access` on the site.** Today the site's rule counts only where no island sets one, and the frame's
   own is asked of everybody. With one tree there is one `access`. Proposal: it stays the default, so a
   public wall tablet is still possible in a site that asks for a login, and the frame's own rule goes.
2. **An option of `c.select(floor)` as a real link.** A choice is a post, so it has no address to open in a
   new tab. Step 4 computes that address on the server anyway. Proposal: write it as the option's `href` in
   step 4, since a bottom bar is the first thing people will build with this.

## Steps

Each a branch, stacked, green at its end, with its docs and ADRs (0002, 0021, 0033, the guides). Lines are
of main code, a guess from the islands work; tests and fixtures come on top.

1. The site as a tree, `c.frame` (300–500). The existing suites, with their sites rewritten, are the check:
   what a page renders stays the same but for ids. First, the examples above are run on the pinned Pkl.
2. Links checked (100–200).
3. Ordinary variables from the site (300–500). The property tests get one read on every part.
4. Variables filled by the path (250–400), with one in the property tests. Then this plan is deleted.

Stopping after any step leaves something whole: after 2, a site is one tree with checked links, and links
light up as they do now.

`HouseBench` before and after 1, 3 and 4; no difference expected, since a part's values are the one thing on
the hot path that changes.

## Not in this plan

Remembering the last place (#798), islands always on the page without a key, links made of variables,
rules on a variable's values, a bar that builds itself from the islands.
