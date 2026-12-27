# Plan: the site is the root island

On #913. An author writes the whole site as one tree of cards, the build checks links, and a variable
is seen by the islands inside the one that declares it. Agreed with the maintainer on 2026-12-26.

## What an author writes

```pkl
// places.pkl: names every file can use
import "components.pkl" as c

const period = c.variable("period")
const office = c.view.navigate("upstairs/office")
```

```pkl
// site.pkl
card = (c.frame) {
  vars { places.period.defaultingTo("day") }
  header = c.title("Home")
  main = (c.islands) {
    default = "upstairs"
    islands { ["upstairs"] = import("upstairs.pkl"); ["energy"] = import("energy.pkl") }
  }
  nav = (c.row) {
    children {
      c.button("Upstairs", c.view.navigate("upstairs"))
      c.button("Energy", c.view.navigate("energy"))
    }
  }
}
```

An island inside another is written the same way, with a `c.islands` somewhere in its card.

## Decided

- **`site.pkl` is an island**, the root one: a `card`, with `theme` and `access`. It extends `entry.pkl`; its
  `frame`, `islands` and `default` go. Another card than `c.frame` works; it only lacks the landmarks and the
  fixed bars.
- **`c.frame` is an ordinary card** with `header`, `main` and `nav`. `c.islands` knows nothing of `<main>`.
- **The header and the footer are cards, not islands.** No island without a key, so a page stays a chain.
- **`access` is as now**: the site's is the default, and an island can set its own. The frame's own rule goes.
- **A tab bar is buttons that `navigate`**, each with the whole path. It is a real link, and lights while the
  page is there or further in, by `page_path`. Only a link changes the path, so no combination can be wrong.
- **A variable is seen by what is inside**: an island sees what is in scope at the `c.islands` it stands in,
  from the site and every island around it. A nearer declaration wins, as in one tree.
- **An island is one island.** Where it stands in several places, a variable it reads must be the same
  declaration in each; else the build asks for a copy with another `name`.
- **A choice is one event in the page's queue**, taken by each island that sees the variable, from the
  outside in, and sent together.
- **The declaring island decides what a value may be**, as now, by its own readers. An island inside never
  refuses one: where it has no case for it, it shows its fallback, or nothing there.
- **Only the site sets a theme.** A page with another look than the rest would be another site.
- **A link to no page is refused in the compile phase.** An edit with one is not swapped in; a boot shows the
  error on the pages of the island that has it.

## How

**1. The site as the root island** is built: ADRs 0002, 0018, 0021 and 0023 have it.

**2. Links are checked** in `PlacedIslands`, which asks each island what it owes where it stands: on every
decode of the site, also of an island that has not changed, since removing a page breaks a link elsewhere.
Each link is held to `SitePaths.at`. An anchor's path is on the wire (`tap.pkl`'s `navPath` slot); a card
that is not an anchor has it only inside its click script, so `tapRoute` declares it there too.

**3. Variables seen down through the islands.**
- *Compile*: `PlacedIslands` hands an island the scope of its place, so an edit of a
  declaration rebuilds what sees it. `Dashboard.varScopes` starts from that scope, where it starts from
  `page_path` alone today. Every page root declares `popups`, which so stays each island's own;
  `notShadowed()` stays a rule within one island.
- *Who holds a value*: the part that declares the variable, alone. The parts inside get it laid over their
  own, as `page_path` is today (`PagePart.values`), so two islands cannot disagree, and one opened by a
  navigation has it at once. The declaring part alone writes the URL parameter and commits the signal.
- *A value is checked* by the declaring island's renderer alone (`Renderer.refusals`), for a press, a URL and
  a reconnect. A fetch inside with no window for it has no answer, where a write today is refused so that
  this cannot happen.
- *A choice* is one step of the session over every part that sees the variable (`PageActions.inSession`
  already runs one over several, for Back); `choose` passes one part today. A part where nothing reads it is
  no error, as long as some part does.

## Steps

Each a branch, stacked, green at its end, with its docs and ADRs (0002, 0021, 0033, the guides).

1. The site as the root island. Built.
2. Links checked.
3. Variables seen down through the islands. The property tests get one read on every part. Then the ideas
   below move to an issue, and this plan is deleted.

`HouseBench` before and after 3; no difference expected. Step 1 made none: a page 719–821 µs before and
733 µs after, a repaint 1459–1481 µs and 1433 µs.

## Later ideas, not in this plan

- **The path as a variable**: `vars { floor.fromPath() }` in the site and `by = floor` on a `c.islands`, so an
  island can use the current key for more than a link: the floor's name in the header, or something shown on
  one floor only. An ordinary variable that the path fills and only a link changes.
- **Choosing such a variable** as a way to navigate, with what is inside opening at its default.
- **Remembering the last place** (#798): `/d/upstairs` leading on to the room last seen there.
- **Links made of variables**, and a typed way to name a page in place of its path.
- **A tab bar that builds itself** from the islands and their titles.
- **An island always on the page**, without a key: a page is then a tree and not a chain.
- **Values checked at the build**: a warning where a tap sets a value an island inside has no case for.
- **Rules on a variable's values**, so one meant for a URL holds only what fits there.
- **Several sites** beside each other, each with its own theme and islands.
