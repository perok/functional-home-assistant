# ADR 0008 — Every node is a cell: a library-written root + the `fh-` layout contract

- **Status:** Accepted
- **Date:** 2026-07-12
- **Scope:** `core/node.pkl`, `core/css.pkl`, the renderer's root holes, the wire's `cell`

## Context

Cards rendered at unaligned sizes for two structural reasons: a node got an id'd wrapper only when
it had live entities, so row items were a mix of node kinds; and the wrapper was layout-neutral, so
which sibling got which sizing depended on node type, not layout intent. There was also no grid,
nothing like Home Assistant's "sections" (12 columns, cards sized in `grid_options` columns) that HA
users already know.

## Decision

**Every node is a cell, and the library writes the cell: it is the card's own root element.**

1. **The card's root is the cell.** `core/node.pkl` writes every root from the card's `tag`,
   `classes` and `attrs` around its template, carrying `fh-cell` and two holes the renderer fills:
   the node's cell classes, and the id, seed, bindings and URL mirror. The invariants are the
   library's: the id cannot be forgotten, a node has exactly one root, every root is a layout box
   unless it opts out. Ids are tree-path strings computed before templating — no HTML parsing.
   Attributes the root writes (`id`, `class`, `style`, `data-signals`) are refused in `attrs`,
   since a browser keeps only the first of two.
2. **`layoutCell = false` is the escape hatch** for a root no container lays out (a tab anchor
   under its bar, the slider's pill): it keeps its id and its holes and loses `fh-cell`, and may
   carry no layout builders.
3. **`.fh-cell` is the real layout box**, so all row children share space uniformly and all grid
   children are grid cells.
4. **A node-level `cell`** holds the node's cell slots — layout classes, author classes, live
   classes and live custom properties (ADR 0034) — keyed by class or property, so nothing reads
   meaning out of a slot's name. A class must be a plain token (it is interpolated into markup).
5. **The `fh-` layout contract: three container behaviours**, each speaking ONE sizing language —
   the fix for a cell that spoke both and let `columns()` go silently inert in a row:
   - **`.fh-grid`** and a set's member flow are the 12-column *sizing* system: a cell spans
     `columns(n)` (default 4, HA's default card), `fullWidth()` is 12. Built on **flexbox, not CSS
     grid**, so a partial row centres while a full row fills edge to edge (the HA-sections feel),
     with a gap-cancelling span basis so spans summing to 12 fit exactly. Phones collapse to full
     width.
   - **`.fh-row`** shares the width equally; **`.fh-col`** stacks, each child filling it.

   So `columns(n)`/`fullWidth()` are grid-only; inside a row or column you do not size children.
   Whether a cell fills its share is a separate question: `hug()` shrinks it to content (a row of
   pills reads as pills), `grow()` takes what the container leaves along its direction,
   `stretch()` takes its other axis (a row's card as tall as the row), `maxWidth(size)` caps
   its share (a bar's buttons equal up to a width), `stick(edge)` keeps it on
   screen. Filling the screen is not a cell's: the frame card is a column the screen's height,
   so a dashboard's card that grows fills what its header and nav leave (ADR 0002); a
   screen-high column inside it would be taller than the screen by the bars. A container hands these to its
   children as inherited custom properties and sets all of them, or it passes its parent's on. The
   whole contract is `core/css.pkl`, which every dashboard carries ahead of its theme (ADR 0020).
6. **Authoring follows HA naming**: the builders live on the Pkl `LayoutNode` base, so every node
   shares them, and they return `this`, so they chain in any order with a card's own.

### The cell is the layout item, and for a leaf the patch target too

- **The cell is the layout box** — for every node, structure included.
- **The cell is the morph target** — for a LEAF only. A structural card's element contains the
  regions it holds, so a patch at it would carry their bytes back (ADR 0012). `validate` says the
  same from the other side: a live BYTES slot on structure is refused because there is nothing to
  patch.

A node's DOM id is its node id, and nothing maps back, so a DOM id never enters the index
or a cursor (ADR 0022). A choice's host gets a cell like anything else: denying it the layout job
because it fails the patch job is what once silently dropped `.columns(n)` on tabs.

## Rejected: an id the author places on the root

Every template carrying `id="{{id}}"` makes every template load-bearing for live patching (a
forgotten id silently kills it), needs boilerplate per template to carry layout classes, and makes
"every grid child is a cell" depend on every card's class list. The library-written root keeps what
that wanted — one element per node, so a member can be an `<li>` — without handing the id to the
author.

## Consequences

- The wire has `layoutCell` and a `cell` on every node shape; the backend model changed for a layout
  feature, the sanctioned exception to "authoring-layer work does not touch the model", because cell
  parameters are structural (the renderer fills the root's holes).
- Every node is id-addressable, which the editor overlay and per-node tooling use.
- `layoutCell = false` means only *my root is not a layout box*; whether a node is a patch target is
  the card's shape.
- A root that differs by a build-time fact (a navigating button is an `<a>`) is one card name per
  form, since a Mustache section cannot choose the root's tag.
- Rules that dissolve wrappers or space siblings now reach a card's own root; CI's visual snapshots,
  not the goldens, catch those.
