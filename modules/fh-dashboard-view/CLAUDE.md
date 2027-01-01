# fh-dashboard-view — the dashboard

Authors write a dashboard in Pkl. The server evaluates it once to JSON, renders it as HTML, and keeps
that live with [Datastar](https://data-star.dev): SSE patches down, action POSTs up.

This file says how to work here and where things are. It does not repeat decisions:

| To know | Read |
|---|---|
| why something is as it is | its ADR, [`docs/adr/`](../../docs/adr/README.md) |
| how a state change becomes bytes, and which file does what | [`docs/architecture-rendering-pipeline.md`](../../docs/architecture-rendering-pipeline.md); its §7 is the map of the runtime's code |
| what a word means | [`docs/terminology.md`](../../docs/terminology.md) |
| what an author can write | [`docs/writing-dashboards.md`](../../docs/writing-dashboards.md), [`docs/writing-components.md`](../../docs/writing-components.md), and the `///` comments in `lib/` |

The first two are current state and move in the same commit as the code.

## The two phases

- **Build**: `site.pkl`, the one entrypoint, is evaluated in-process by pkl-core against a typed dump of
  the home, to `{cards, card}` for each island: the cards it uses (Mustache templates) and a tree of
  nodes. It is decoded, checked and compiled once (`Dashboard.Validated`; the passes are in
  `docs/terminology.md`). The server does this at start and on each edit, never on the live path.
  `sbt dashboardBuild` does it alone and writes `dashboard.json`, for looking at.
- **Runtime**: a store of the entities' states fed by HA's WebSocket, one step per island that decides what
  changed, and a session per browser tab that renders what it is owed.

**Pkl does composition only** (ADR 0001, 0006): it writes templates and static parameters, never a live
value, and an author never writes a node id. A new card is one Pkl class with no change in Scala, and
Scala writes no body markup of its own.

**The HTML we send should be as usable as possible without JavaScript** (ADR 0024).

## Workflow

1. **Read the ADRs of the area first.** For Pkl, ADR 0006: its list of gotchas is what the language was
   seen to do. For `fh/view/runtime`, the architecture doc.
2. **Test with `sbt testFull`.** No live HA is needed: the suites build fake dumps and run the real
   library through the whole pipeline. Only `sbt dashboardBuild` needs one.
3. **A refactor keeps the JSON.** `PklBuildSuite` compares the evaluated JSON of the starter and the
   test dashboards (`testkit/FixtureEntries`, one concern each) byte for byte, and
   `RenderGoldenSuite` what they render. Where the change is *meant* to move them:

   ```bash
   sbt dashboardSnapshotsUpdate      # both; then read the diff before committing it
   sbt 'dashboardGoldensVs <rev>'    # before that, for a change meant to move only node ids
   ```

   Never set `FH_UPDATE_SNAPSHOTS` by hand: it sticks to the long-lived sbt server, and every later run
   is green while it rewrites files. `sbt 'eval sys.props.get("FH_UPDATE_SNAPSHOTS")'` should say
   `None`. For the same reason no `-D` or env var on the `sbt` command line reaches a test; an sbt
   `Command` that sets and clears `sys.props` does (`build.sbt`).
4. **Pictures have a gate of their own** (`dashboardVisualSnapshotsUpdate`). A new card needs an example
   in `FixtureEntries`: `GallerySuite` pictures every card there, and fails for one that is in no
   picture (ADR 0009). A picture of text needs a font of the page's own, since a system's is another
   machine's.
5. **The library has a suite in Pkl** (`src/test/pkl/*.test.pkl`), which sbt runs on the pinned pkl-core:

   ```bash
   sbt 'fh-dashboard-view/testOnly *PklLibraryTestSuite'                          # about 2 s
   pkl test --overwrite modules/fh-dashboard-view/src/test/pkl/*.test.pkl         # accept new examples
   ```

   The glob is `*.test.pkl`: the other files there are fixtures, and fail as tests. They are outside
   `lib/` because any byte in it, a comment's too, moves the package's hash.
6. **A suite takes the least that has the behaviour** (ADR 0009, §0): a function, `TestRenderer`, a
   `LiveSite`, `TestDashboard`. What needs the whole add-on or a browser is in `fh-server`.
7. **How it looks is the user's to confirm**, in a browser (`sbt 'dashboardServe <workspace>'`).

## Browser tests (`smoke`)

Look Playwright up in context7 (`/websites/playwright_dev`) before writing one, and note that most
examples are the TypeScript runner's. What it will not tell you:

- **A retrying assertion is no synchronization.** `assertThat(x).containsText(…)` passes the instant it
  holds, so a click followed by an assertion of what was there already asserts nothing. Wait for the
  request the click makes (`waitForResponse`, or `waitForRequest` where the answer is aborted).
- **Callbacks run only while the thread is inside a Playwright call.** A `page.onRequestFailed`
  collector polled from an `IO` never fills.
- **A wait the page makes itself is moved with `page.clock()`**, not slept through: a machine under load is
  slower than any margin.
- **Every action POST is sent once** (ADR 0024). One that cannot be sent ends as `retries-failed`, not
  `error`. Only the stream retries.
- **Service workers stay blocked** in `SmokeSuite`, or one takes over every page mid-test.
  `OfflineSmokeSuite` is the one that runs it.

## Where things are

Four modules share the `fh.view.*` packages: `fh-ha` (the store, the value language, fetches, history,
calls), `fh-pkl` (the dump and the evaluation), this one, and `fh-server` (`ServerApp`, login, the editor,
the jar). Paths without a module are under this one's `src/main/`.

| What | Where | Before changing it |
|---|---|---|
| the wire model, and its checks | `scala/…/model/Dashboard.scala`, `Validate.scala`; what an expression reads, `fh-ha`'s `model/ValueExpr.scala` | ADR 0034, 0035. `WireShapeSuite` holds the Pkl and the Scala declaration to each other, by name |
| the compiled model the runtime reads | `scala/…/model/Ready.scala` | the architecture doc, §1a |
| the live runtime | `scala/…/runtime/`: `decide/`, `render/`, `session/`, `http/`, layers in that order: none names a later one (`LayersSuite`) | the architecture doc |
| what a provider is asked, does and serves | `fh-ha`'s `fetch/Provider.scala`; `lib/providers/` | ADR 0031. A new one is a Scala object, its Pkl module and a line in `ShippedProviders.listed` |
| evaluation | `fh-pkl`'s `PklBuild.scala`, behind `SourceEval.scala` | ADR 0006 |
| the dump, and how it is typed | `fh-pkl`'s `RegistryDump.scala`, `PklDump.scala`; `lib/hass.pkl`, `lib/internal/dump-base.pkl` | ADR 0013, which has the recipe for a domain. An attribute added to the dump can rebuild every dashboard at each change |
| packages, pins, the workspace's seeding | `fh-pkl`'s `LibPackage.scala`, `DumpPackage.scala`; `scala/…/build/AddonBootstrap.scala`, `DumpRefresh.scala`; `resources/dashboards/*_default.pkl` | ADR 0010, 0021 |
| CSS and JS of cards and themes, minified | `scala/…/build/Minifier.scala` | `modules/minify-wasm/README.md` |
| the laptop's CLI | `scripts/fh.sc` | ADR 0010. Its suite is not sbt's: `cd scripts && SCALA_TEST_MODE=true scala-cli test .` |
| the editor | `fh-server`'s `runtime/editor/`, `src/js/editor/`, `lib/components/admin.pkl` | ADR 0037 |
| the browser's own code | `src/js/`, bundled by `vite.config.ts` | that file's comments. All TypeScript but the vendored Datastar. `shell.ts`, `overlay.ts` and `sw.ts` are classic scripts: they import types and CSS as text (`?inline`), or the build fails |

The library, `resources/dashboards/lib/`, has three tiers by audience (**ADR 0015 before adding a module,
a default or a re-export**):

- **`core/`** and **`providers.pkl`**: what someone writing a card imports.
- **`components.pkl`** over **`components/`**: what someone writing a dashboard imports as `c`. The
  facade declares no card. `components/base/` knows nothing of HA, and an HA card is a thin subclass of one.
- **`query.pkl`** (candidate sets, ADR 0003), **`recipes.pkl`**, **`theme*.pkl`** (ADR 0020, 0026, the
  `beercss` skill), and **`site.pkl`** and **`entry.pkl`**, which a workspace amends (ADR 0002, 0021).

What a tap means for each domain is a row in `lib/hass/actions.pkl` (ADR 0016), and our own icons are in
`lib/hass/icons.pkl` (ADR 0013). Nothing in Scala knows an HA domain.

## Rules that are easy to break

Each is an ADR's, and a passing suite does not always say so.

- **A card that holds nodes is never patched** (ADR 0012). Markup of its own that moves is a node in one of
  its slots, and a live value on it has to be a signal.
- **A signal's value must not be in the patch's HTML as well** (ADR 0017). Breaking this still looks right,
  since the morph updates the card, so `SignalSlotSuite` asserts what is *not* sent.
- **A boolean slot stays a boolean at both ends**: `"false"` is true to Mustache, and `""` sets an
  attribute (ADR 0017).
- **A refusal is a 200 with signals, never a 4xx** (ADR 0024): the bundle reads a body only on 200.
- **The server works a call out itself at the press** (ADR 0023). The page names a declared call and says
  what it saw; it sends no service, no target and no user.
- **What was asked for is not what is shown** (ADR 0025): a press writes the pending signal, and only the
  server commits.
- **Shared or per viewer follows from what is read** (`ValueExpr.perViewer`), and is never asked of a
  provider's name or a role.
- **Datastar**: attributes take a colon (`data-on:click`). The `datastar` skill has what the docs get wrong
  about the vendored bundle.

## Pkl: try it, do not guess

Pkl (pkl-core **0.33.0**) is unlike what it looks like, and a wrong guess compiles into an error about
something else. A spike takes two minutes: a scratch directory with an `entry.pkl`, and

```scala
//> using dep org.pkl-lang:pkl-core:0.33.0
import org.pkl.core.*
@main def run(): Unit =
  val ev = EvaluatorBuilder.preconfigured().build()
  try ev.evaluate(ModuleSource.path(java.nio.file.Path.of("entry.pkl")))
       .getProperties.forEach((k, v) => println(s"$k = $v"))
  finally ev.close()
```

The traps are listed in ADR 0006, "Pkl authoring gotchas". The four that bite most:

- **Never name a parameter or local after the property it sets.** `new Thing { items = items }` reads the
  object's own member and recurses until the stack ends, with a trace that looks like a cycle in your data.
  `this.items` is no way out, since `this` is the new object too. Rename it, or capture the
  receiver first: `let (l = this) new Thing { items = l.items }`.
- **Amending anything but a `new` needs parentheses round it**: `(c.entityCard(e)) { … }`, `(c.row) { … }`.
- **Nested code does not see a name that comes from the amended module.** Import it, or write `module.x`.
- **What a class body calls in its module has to be `const`**, and so does all that calls.

A change to the library's shape has to be one the editor can follow: `docs/pkl-editor-support.md`, held by
`PklEditorSupportSuite`.
