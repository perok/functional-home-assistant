# 0006 — Pkl as the dashboard authoring language (typed dashboards)

- **Status:** Accepted; Pkl is the only evaluated authoring language.
- **Date:** 2026-07-03
- **Scope:** the build phase and the Pkl library

## Context

An untyped configuration language (jsonnet) gave no editor completion, no checking, and a component
library shared by copying files. [Pkl](https://pkl-lang.org) offers what it structurally cannot:

- **compile-time checking** — typed card classes and constrained types, so "a slider on a sensor"
  is a build error pointing at both the contract and the dashboard line;
- **editor support** — an official LSP with completion over the classes AND over a *generated
  typed dump* (`dump.entities.<key>` completes as a `LightEntity`);
- **a real package system**, the sharing story for the component library;
- **a tiny integration surface** — pkl-core evaluates a module in-process, into the same JSON the
  server already decodes.

## Decision

**Pkl is the authoring language. It does composition only**: it emits Mustache templates and
static node parameters, never a live value (phase discipline, ADR 0001).

1. **One seam.** The build evaluates a `.pkl` entry to JSON; everything downstream (decode,
   validate, render, serve) is source-agnostic.
2. **JSON rendering is the server's**, exactly as `pkl eval -f json` does, so the JSON the server
   decodes is the JSON the CLI prints; an entry needs no `output` block — it just *is* its data.
3. **One entrypoint, `site.pkl`, holds every island** (ADR 0021); the library lives under `lib/`
   and its layout is ADR 0015's.
4. **The home is a typed dump**, generated (ADR 0013) and delivered as a package (ADR 0010).
5. **The wire is a contract with two declarations**: Pkl components emit
   `{kind: "Component", card, slots}` nodes under a `{cards, card, theme, …}` top level. Every
   discriminator is the Scala case name, verbatim, and a string-literal type in Pkl, so Pkl refuses
   a misspelling and a suite holds the two declarations to each other. A slot is a bare literal
   (typed by its spelling: `2.0` and `2` differ) or a reading object.
6. **Cards are classes with call-style factories.** Hidden typed properties are the authoring
   surface and the class derives the slots. Entity-first factories make the common case a call —
   `c.entityCard(e)` — with options as a parenthesized amend or as fluent builder methods that
   amend `this`; both emit **byte-identical** nodes. `|>` is for **additions** (a mixin such as
   `tappable`), never construction. Where a factory is needed as a value (a render position), it
   exists twice across Pkl's separate method and property namespaces, the property delegating.
7. **A card class owns its template, and the template is the card's list of inputs.** The build
   reads the names off the compiled template and holds every node to them: a name outside every
   section must be set, and every slot set must be named. **A slot is named once, as a handle**
   (`slotMod.slot("label")`) that the template places and the node fills, so a misspelt name is a
   Pkl error at its line; the handle also says how the template reads the value (`bool`,
   `cssClass`). **A dashboard's `cards` is the cards its tree uses**, found by walking the nodes —
   no registration, so a component developer's own class registers by being used, and a page ships
   only the CSS and scripts it needs.

   **Scala writes no body markup of its own.** Every element under `#root` — the page frame, a
   set's root, a popup, the connection banners, a failed fetch's label — is a Pkl template; Scala
   fills values. What stays in Scala is the document around them: the page shell, the error page,
   and the head parts a patch targets. A card wanting new markup adds a template.
8. **Candidate sets are query chains**, `q.from(xs).where(…).render(…)` (ADR 0003), over wire
   classes the query module owns with no card library. A render is a lambda over the entity; a
   sentinel "member" entity was rejected — a forgotten one silently emits a placeholder.
9. **Entries amend `entry.pkl`**, which carries the card registry and declares the one
   required field, `card`; the theme is `site.pkl`'s. A forgotten `card` is named by the island's key, or, in a file of
   its own, by what to set; neither has the author's line, since nothing there is wrong to point at.

**Deliberate API shape**: Pkl has no untyped union dispatch, so a row's class slot is authored
`cssClass` (`class` is reserved) though the wire key stays `"class"`.

## Tradeoffs recorded

- **Import watching is precise**: pkl-core's own import analysis, file-filtered under the
  workspace, falling back to every `*.pkl` when analysis fails.
- **A fresh evaluator per evaluation** (~0.5 s cold). Fine at current scale; an on-disk evaluation
  cache (ADR 0010) answers an unchanged restart.
- **Generated code is safe by construction**: identifiers backticked where Pkl's lexer requires,
  strings escaped backslash first (which also neutralises `\(` interpolation).
- **Where a card was written is read out of Pkl's internals** (`CardPlaces`), for the editor's *go to
  line* and its moves. Pkl keeps the source of every member for its error messages and offers it to nobody: its
  `Evaluator` returns values without it, `pkl:reflect` has it for classes only, and a parser knows
  the text but not which of it made a card. So one private method is called by reflection, on the
  evaluation that has just made the JSON; a Pkl that changes it costs the click its answer and
  nothing else, and `CardPlacesSuite` is what tells.

## Pkl authoring gotchas (spike- and implementation-verified)

- **`omitNullProperties` drops a null MAPPING ENTRY, not only a null property**: `["k"] = null` is
  "no such key" on the wire. Where absent and value-less must differ (a variable declared without a
  value), null cannot say it; a bare-string-or-object form can (`"24h"` vs `{}`).
- **Reserved words** that bite as a name: `override`, `class` (hence `cssClass`), `read` (the resource
  reader), `case`, `out`, `is`, `var`, `open`, `switch`, `import`, `when`, `else` (backticked at the
  declaration, in an amend body and at every call site). The error points at the DEFINITION, so a
  library's `function read` reports in whichever module imports it. Rename a method, whose callers
  would need the backticks too; a wire field has no choice (`` `var` `` in `core/variable.pkl`).
- Module properties referenced from class bodies must be `const`, and **`const` is transitive**:
  everything they call is `const` too.
- `String.replaceAll` takes a String literally; a pattern is a `Regex("…")`.
- Raw strings (`#"…"#`) do not interpolate; multi-line strings DEDENT by the closing delimiter's
  indentation, so an embedded language's exact bytes are asserted in tests.
- Amending a null-defaulted `Listing` is an error; assign `= new Listing {…}`.
- A doc comment in an entry (no `module` clause) attaches to the first import, which Pkl rejects.
- **Nested code cannot see an inherited module property**: in a module that amends another, a name
  in nested `{ … }` resolves only through what the file declares or imports, so
  `card = (c.grid) { children { c.title("x") } }` fails with "Cannot find property `c`" when `c`
  comes from the parent, and pkl-lsp shows nothing (deliberate:
  [pkl#909](https://github.com/apple/pkl/issues/909)). It is why the shared `defaults` live in an
  imported workspace `components.pkl` (ADR 0015).
- A class is named through a module import, never a value (`new c.Column` with `c` a property
  fails).
- Alias an import whose name collides with a property being defined (`tokens = tokens.light`
  self-recurses).
- **A bare identifier inside a `new {}` amend binds to the object's OWN member**, not the enclosing
  parameter: a same-named parameter self-recurses to a `StackOverflowError`, and so does
  `new { agg = this.agg }`, whose `this` is the new object.
- **Late binding is the mechanism cards rest on**: amending a `hidden` property works out anew
  everything computed from it, which is how a card's `slots` follow its inputs.
- **Methods and properties are two namespaces**: `function slider(e)` and a property `slider` stand
  side by side, and a call picks the method.
- **A class is closed unless it is `open` or `abstract`**, and has no type parameters. A method may
  (`function firstOr<T>(xs: List<T>, d: T): T`, checked only where it is called as `firstOr<Int>(…)`), and
  `this` is a type. What a container needs is said by an abstract supertype, and the caller's
  lambda names the class it gets: `(e: LightEntity) -> …`.
- **A typealias may not be cyclic**, through a class that holds it or with its union written out. The
  one position that closes the loop takes `Any`.
- **A required property is checked when it is read**, so a missing one is reported at the class and not at
  the author's line.
- Objects built apart are equal by what they hold, and `Map`, `distinct` and `groupBy` go by it; two equal
  keys in a `Mapping` are an error.
- `getProperty(name)`, `getPropertyOrNull` and `hasProperty` read a property by its name.
- **`pkl test`**: an `examples` block writes typed objects as untyped `new { … }`, which it then cannot
  read back, so capture `new JsonRenderer {}.renderValue(x)`. `///` is an error inside `facts`.
- Lambdas are invoked with `.apply(x)`; `Listing` → `List` with `.toList()`.
- `reflect.Property.defaultValue` returns the **evaluated** class-level default, so a reflected
  default like `cardDef` must be self-contained.
- **No object `local` in a method that amends `this`**: the second call in a chain reads the first
  one's, so `.end(a).end(b)` held `a` twice. The parameter, or a `let` round the amend, is right.
- **Amending any parent that is not a `new` expression needs outer parens** — a call result
  `(c.entityCard(e)) { … }`, a qualified read `(c.row) { … }`. `|>` binds looser than call and
  amend.
- **A typed-object amend body accepts only properties**: no bare elements, no `["key"]` entries, so
  comma-free children go through a Listing property (`children { … }`).
- **A Mapping `default` enables amend-into-existence**: `tabs { ["Lights"] { … } }` instantiates and
  amends the default, with no `new`; `Mapping.keys` keeps insertion order.
- **Methods are not first-class values**: pass a factory as a value through `.apply` or the
  method-plus-delegate pattern above.
- **Function-valued module properties cannot be exported**; mark them `hidden`.
- A fluent method building `new X { … this … }` needs `let (l = this)` first: `this` inside the
  body is the new object. A self-amending builder needs it only when its body reads the receiver.
- **No default method parameters.** Since 0.33 a bare `new { … }` takes its parent from the
  parameter's type.
- `and`/`or`/`not` are legal method names (the operators are `&&`/`||`/`!`).

## Verification

`PklBuildSuite` carries the full-pipeline decode/validate coverage and the wire-format snapshots
(regenerated with `sbt dashboardSnapshotsUpdate`); what a dashboard renders is `RenderGoldenSuite`'s.
