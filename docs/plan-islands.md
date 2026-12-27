# Plan: a page is a chain of islands (#907)

A page is what one path names, from the outside in: `/d/upstairs/bedroom` is the site's island, then
`upstairs`, then `bedroom`. An **island** is one of them: a tree of cards compiled on its own, with
its own access rule and its own edits. What is called a dashboard today is an island, and so is the
site's frame.

**An island's hole is a choice whose cases are compiled on their own, and the path is where that
choice is written.** Everything below follows from it: a hole has a default as a variable has one,
going somewhere is choosing, and only what is chosen is rendered.

## Decided with the maintainer

- Every island on the path must let the viewer in (as built, ADR 0023).
- No page is compiled as a page. An island is compiled once, wherever it is shown.
- "Island" replaces "dashboard" in what an author writes. A **page** is the whole chain, a
  **session** stays the tab's. "Dashboard" stays the word for the product, and in `/d/`.
- An island is written where it is used, and the flat list is made from that.

## What an author writes

```pkl
amends "@fh-dashboard/site.pkl"

default = "upstairs"
frame { nav = floors }
islands {
  ["upstairs"] {
    card = (c.column) { children {
      c.title("Upstairs")
      (c.islands) {
        default = "bedroom"                       // none: /d/upstairs shows nothing here
        islands {
          ["bedroom"] { card = … }                // /d/upstairs/bedroom
          ["office"] = import("office.pkl")
        }
      }
    } }
  }
  ["energy"] { card = … }
}
```

`c.islands` is a card like any other, so it goes anywhere a card does, and `site.pkl` has the same
two properties, because the site's frame holds one too. A tap goes to
`c.view.navigate("upstairs/office")`.

**What stays as it is.** The renderer, the decision and render caches, the change log and what a pull
works out for one part: no rewrite of any of them. A state change, a pull and a navigation should cost
what they cost today, and each step below says what is measured to show it.

**Two limits, both build errors:** an island has at most one `c.islands`, since the path has one
place for what is inside it; and it stands where it is always shown, not under a tab, an If, a set or
a popup, since the path says what is shown and nothing may hide it.

## How the flat list is made: in Pkl

`site.pkl` walks from the frame's `c.islands` to the ones they hold, as `components/popup.pkl` already
collects popups from the taps that open them, and writes every island once with, beside them, which
sits in which:

```json
{ "islands": { "upstairs": {…}, "bedroom": {…}, "office": {…}, "energy": {…} },
  "inside": { "site": { "default": "upstairs", "islands": { "upstairs": "upstairs", "energy": "energy" } },
              "upstairs": { "default": "bedroom", "islands": { "bedroom": "bedroom", "office": "office" } } } }
```

Not in the backend, because the JSON would then hold an island once per place, and an island that can
reach itself would never finish evaluating. In Pkl the walk stops at a name it has. The server checks
what is left: the names exist, and no island is inside itself.

An island's **name** is its key, and is unique in the site. The same island under two keys of one name
is one island. Two different ones under one name (a bathroom on each floor) is a build error that says
to give one a `name`; the key, and so the URL, stays.

`inside` is the site's, not the island's: with the frame's own list in the frame, adding an island
would repaint every open page.

## Ids

An island that holds others starts every id with its name (`upstairs_c_0`), as the frame does
(`site_`). One that holds none keeps the ids it has: it is always the last of a page, so there is
never a second one, and no `v.` link to a dashboard of today moves.

A name alone does not keep them apart: under one named `c`, a derived `c_0` would be its own, and `up`
with an id `stairs_c` meets `up_stairs` with `c`. So the build refuses, for the islands of one page, an
id that starts with the name of another one that holds some, and a holder's name that is no id token
or is `site`. Both say to set another `name`.

## The runtime

What there is carries over: one session per tab with a part per island, one queue, one stream, and the
comparison of two pages from the outside in. Four things change.

1. **One pull per page.** Today each part pulls at its own doorbell, so a value two of them show can
   arrive in two sends. A page's doorbells become one, and a pull waits until every part's step has
   reached the same version, then sends what they all owe as one.
2. **The hole is a card's root.** `c.islands` is a card whose whole template is the hole, so its root
   has an id, and a landing replaces that element with the new islands in it, rendered by the walk that
   renders it on a page load. Today a landing replaces one page's root by the other through the id they
   share, which two islands no longer do. It is also what makes going up work: the hole gets the
   default, or nothing. A repaint of one island stays a morph at its own root, so focus and a drag
   survive it.
3. **A page is named by its path**, not by a slug: `site.pageOf(path)`, the stream's URL, the gate, a
   navigation. The site's paths are one pure value (`SitePaths`): a path to its islands, defaults
   filled in, and the pages an island is part of, which is what admits its calls. An open page follows
   it: one whose path now names other islands reloads, since moving an island changes none of them.
4. **The path is a variable** any island can read (`page_path`, defaults filled in), in place of
   `dashboard_slug`, and only the session sets it. A link is lit when the page is at it or inside it.

**A navigation compares two chains that may differ in length.** Today it pairs their parts off, always
paints the last, and keeps the variables under one prefix; it has to keep every part up to the first
that differs, commit the path even when nothing is painted (going up to what the default shows), and
keep a list of prefixes.

**Access.** An island that sets no rule asks nothing more than those around it. Only a page where none
sets one takes the site's, or a public island would ask for a login because of its default.

**Themes.** A page wears the theme of the first island under the site. One further in that sets its own
is a build error, and so is an island that would be worn in two: one compiled island per name is what
the registry, the caches and the steps are keyed by.

**Popups.** One opened in an inner island must also block the cards beside the hole, at every level
around it. Those cells carry `data-preserve-attr="inert"`, as the frame's bars do.

**Pushes.** `fh push` of one island puts it among the site's own. One that holds others is refused
unless the site is pushed.

## Steps

Each is a branch, stacked, green at its end with its docs and ADRs.

1. **One pull per page.** Measured: a pull on a page of two parts, before and after.
2. **`c.islands` as the card in the frame's `<main>`**, and landing through it. Still one island under
   the site. Measured: the bytes of a navigation.
3. **Chains of any length on the server**: `SitePaths`, paths in the URL, access, navigation,
   `page_path`. Fixtures build the chains.
4. **`c.islands` in any island**: the walk in Pkl, `islands` in `site.pkl`, ids, popups. The oracle
   gets a site three islands deep. Measured: evaluating the house's site, and `HouseBench`. The guide
   and the terminology follow, and this plan is deleted.

## Not in it

- **An island outside the path** (a weather panel shown on every page, compiled on its own). A page
  would be a tree and not a chain. A Pkl function gives the same panel today, compiled into each.
- **A plain variable on the path** (`/d/rooms/<value>` within one island).
- **A plain frame for a viewer who is refused an outer island** (ADR 0023).
