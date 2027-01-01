# fh-dashboard-view — the dashboard

A simpler HA web frontend (port of the TS prototype in `../ha-frontend`): a two-phase dashboard
where authors write Pkl and the server keeps the rendered HTML live with Datastar.

Its ADRs are in [`docs/adr/`](../../docs/adr/README.md) — they record the design decisions
(entity card + value transforms [CEL, ADR 0027], popups/tabs, dynamic groups, the slot
model) with their
rationale. The repo-wide ADR routine is in the root `CLAUDE.md`.

[`docs/architecture-rendering-pipeline.md`](../../docs/architecture-rendering-pipeline.md) is the map of the RUNTIME half —
how a state change becomes bytes, what is shared per slug vs. per connection, and the three node
kinds (static, dynamic, flip). It is current-state and must move with the code, in the
same commit; ADRs that change the pipeline update it too.

#### Workflow for changes here

1. Read the relevant ADR(s) first; for Pkl work also read ADR 0006, whose gotchas list is the
   spike-verified record of what the language actually does, before writing any Pkl. For anything in
   `fh/view/runtime` read `docs/architecture-rendering-pipeline.md` — and update it alongside the change.
2. Verify with `sbt testFull` — the suites build **fake dumps** in temp
   dirs and run the real library modules through the full pipeline, so **no live HA is
   needed** for tests. (`sbt dashboardBuild` *does* need the live instance — it fetches the
   entity dump.)

   For changes to the Pkl authoring library itself there is a pure-Pkl suite (`facts` +
   `examples`, no dump), and **`sbt` runs it** — `PklLibraryTestSuite` calls
   `Evaluator.evaluateTest`, which IS the runner the CLI calls, through the pinned `pkl-core`.
   So it needs no `pkl` on PATH, and the "CLI must match the `pkl-core` pin or you are testing
   semantics you do not ship" hazard is gone by construction.

   ```bash
   sbt 'fh-dashboard-view/testOnly *PklLibraryTestSuite'   # just the Pkl suite, ~2s
   ```

   The CLI is still the tool for **authoring `examples`**: the Scala runner never overwrites a
   baseline (a suite that rewrites what it checks against always passes), so accepting new
   example output stays a deliberate local act.

   ```bash
   pkl test --overwrite modules/fh-dashboard-view/src/test/pkl/*.test.pkl
   ```

   **A `-D` or env var on the `sbt` command line does not reach the tests here** — measured,
   both silent no-ops. The long-lived sbt server captures its environment when it STARTS, which
   is the same fact the snapshot-flag warning below records from the other side: exported before
   the server starts it sticks forever, set on a client invocation afterwards it never arrives.
   Neither is a way to tell a test something. The established answer in this repo is an sbt
   `Command` that sets and clears `sys.props` in a `try/finally` — see `dashboardSnapshotsUpdate`
   in `build.sbt`.

   **`*.test.pkl`, not `*.pkl`** — the glob both runners use. The directory also holds fixture
   modules (`site-kitchen.pkl`, `site-attic.dashboard.pkl`) which are not test modules, so the
   wider glob reports two `–– Pkl Error ––` blocks and **exits 1 on a fully passing suite**
   ("100.0% tests pass" and a red exit, together). A signal that is already noisy when nothing
   is wrong cannot tell you when something is.

   **Every `.pkl` edit is covered whenever you run the module's tests**, comment-only edits
   included — which matters because `lib/` is packaged into the content-versioned
   `@fh-dashboard`, so any byte moves the package hash.

   The tests live outside `lib/` deliberately: `LibPackage` packages that directory into the
   content-versioned `@fh-dashboard` package, so a test module inside it would move the package
   hash and re-evaluate every dashboard. They import the library by relative path for the same
   reason. CI runs them in the `parallel:` block of `cicd.yml`.
3. For refactors that must not change behavior (authoring-API changes, ergonomics work): the
   evaluated `{cards, card}` JSON is the contract. The safety net is the **wire-format
   snapshots** in `PklBuildSuite` (`src/test/resources/snapshots/`): they byte-identity-check
   the starter and the test dashboards (`testkit/FixtureEntries`, one concern each: a new
   shape joins the dashboard of its concern, or gets one), so
   `sbt 'fh-dashboard-view/testFull'` catches any drift.
   Regenerate them deliberately when the wire format is *meant* to change, with
   **`sbt dashboardSnapshotsUpdate`** — then read the JSON diff before committing it.
   What the test dashboards RENDER is the second net: `RenderGoldenSuite`'s goldens
   (`src/test/resources/goldens/`, the same command) hold each body, case and node patch, so a
   change that moves the wire wholesale can still show it sends the same bytes.
   For a change meant to move only node ids, **`sbt 'dashboardGoldensVs <rev>'`** (default `HEAD`)
   renders every golden and compares it with that revision's once ids are numbered by first
   appearance, naming the first differing line, before you regenerate.

   **Use the command; do not hand-roll the flag.** Two footguns it exists to close, both of
   which have fired: a shell `FH_UPDATE_SNAPSHOTS=1` export sticks to the long-lived sbt
   server forever, and a hand-written `; put ; testFull ; remove` chain skips its `remove`
   when the test task fails — sbt aborts the rest of the chain — leaving the server in
   regenerate mode where every later run reports green *while rewriting files*. The command
   is a `Command` with `try/finally` (`build.sbt`), so it clears either way. If you suspect
   a leak: `sbt 'eval sys.props.get("FH_UPDATE_SNAPSHOTS")'` should say `None`.

   The **visual PNG baselines have a separate gate** (`dashboardVisualSnapshotsUpdate` /
   `FH_UPDATE_VISUAL_SNAPSHOTS`) precisely so the routine wire regeneration cannot touch
   them — a local rebaseline records this machine's font rasterization, which CI does not
   share. Normally you do not run it at all: let CI fail and read its before/after artifact.
   A new card needs an example in `FixtureEntries`: `GallerySuite` pictures every card there and
   fails, naming it, for a shipped card that is in no picture (ADR 0009).
   The backend model (`Dashboard.scala`) should not need to change for
   authoring-layer work (the layout-cell fields — `Cell`, `CardDef.layoutCell`
   — were the sanctioned structural exception; see ADR 0008).
4. Visual changes cannot be verified from the terminal — ask the user to confirm in the
   browser (`sbt dashboardServe`), per ADR 0006.
5. Datastar questions (attribute syntax, SSE semantics): use the `datastar` skill — it points
   to context7 (`/websites/data-star_dev`) for general docs, plus pinned-bundle corrections and
   project conventions context7 won't have. Attributes use colon syntax (`data-on:click`, not
   `data-on-click`).
6. Browser-test questions (the `smoke` suites): read context7 (`/websites/playwright_dev`)
   before writing one — the Java binding is the minority dialect, most examples are the TS
   test-runner's, and the difference bites. Four things it will not tell you, each of which
   has already cost a debugging session here:

   - **A retrying assertion is not a synchronization point.** `assertThat(x).containsText(…)`
     passes the instant it holds, so a test that clicks and then asserts an UNCHANGED state
     asserts nothing — it is answered by a page that has not acted yet. Wait for the request
     the click makes (`waitForResponse`, or `waitForRequest` when the response is aborted
     away), then assert.
   - **Playwright's Java client dispatches event callbacks only while the calling thread is
     inside one of its calls.** A `page.onRequestFailed` collector polled from a plain `IO`
     never fills, and the test hangs to its timeout rather than failing.
   - **Every action POST is sent once** (`retryMaxCount: 0`, ADR 0024): a call, a choice (a
     popup's open included), the popstate handler's. One that cannot be sent ends as `retries-failed`, not
     `error`. Only the stream retries.
   - **Service workers are blocked in `SmokeSuite`'s contexts** and should stay blocked:
     `fhRegisterSw` runs on localhost, which is a secure context, so otherwise a worker claims
     every smoke page mid-test. `OfflineSmokeSuite` is the one that runs it, in contexts of its own.
7. Formatting (Scala only; there is no formatter for the Pkl sources) is handled by the
   `PreToolUse` hook in `.claude/settings.json`, which runs the standalone `scalafmt` CLI
   before every `git add`. `project.git = true` in `.scalafmt.conf` covers every tracked
   source in one pass, so nothing reaches CI's `scalafmt --test` unformatted.

#### Key files

What knows no dashboard is in `modules/fh-ha`, in the same packages: the store and feed, the value
language and its evaluator, fetches, history, service calls, telemetry. Building the dump and
evaluating Pkl to JSON is `modules/fh-pkl`; the Pkl library, the workspace's scaffold
(`AddonBootstrap`) and what the JSON means stay here. The add-on around it is `modules/fh-server`:
`ServerApp`, login, the editor, the jar, and the suites of that wiring (`TestServer`), the browser ones
included; a suite of what a page or a session gets is here, on `TestDashboard` (ADR 0009, §0). The architecture doc's §7 lists all three.

| File | Role |
|---|---|
| `fh/view/model/Dashboard.scala` | Wire model `{cards, card}`, `LayoutNode`, a component's `slots` one map of `Slot`, a value or a nodes slot by `kind` (`Fill`: fixed nodes or a `Fill.Set`); `validate`'s rules are `model/Validate.scala`; what a slot or a condition reads is `model/ValueExpr.scala` (`ValueExpr`, `Value`, `Step`), run by the one evaluator `runtime/decide/Evaluator.scala`; `validated` walks the wire model into the compiled one the runtime reads, `model/Ready.scala`, every expression beside its run; the language's rules are ADR 0035 |
| `fh/view/build/SourceEval.scala` | The authoring-language seam: `.pkl` → `PklBuild` (Pkl is the only evaluated language) |
| `fh/view/build/PklBuild.scala` / `PklDump.scala` | Pkl evaluation (pkl-core 0.33.0) + typed dump generation — rendered to text and packaged, never written as a loose file. **Touching how the dump is TYPED** — capability classes, a modelled domain's value groups, the codegen `warnings` pass, adding a domain — **read ADR 0013 first**: it owns that design, the per-domain coverage table and the add-a-domain recipe |
| `fh/view/build/LibPackage.scala` / `AddonBootstrap.scala` | The server boot path: `@fh-dashboard` packaged into a persistent cache, then the workspace seeded — on EVERY start, add-on and local `sbt dashboardServe` alike (repo resources as the bundled lib, pkl's own `~/.cache/pkl`, and whichever workspace dir the run was given). **Touching seeding, module resolution or the workspace scaffold — read ADR 0010 first**: it owns the write-once rule for user files, package-form as the ONE resolution mode, and why the two per-reader values (`FH_PKL_CACHE_DIR`, `FH_INSTANCE_URL`) come from the reader's ENVIRONMENT — the instance writes no `.fh/machine.json` at all — so one workspace serves an HA device, a laptop and a dev container at once |
| `fh/view/build/DumpPackage.scala` | The dump as a content-versioned package (`fh-home@1.0.0-g<hash>`; the lib is versioned the same way, base from `lib/PklProject`), the ONLY form it takes anywhere: `seedFromText` builds + seeds it into the cache and rewrites `.fh/pins.json` on every dump render (server startup + `DumpRefresh`). Consumed by the instance's own eval AND by laptops, via `/system/pkl/packages`. **ADR 0010** owns the packaging and pinning design |
| `scripts/fh.sc` (repo root) | The laptop CLI: `login` (the admin token every other command sends), `init`, `pull`, `push` (`--slug`, `--write`, `--watch`), `init-lsp-fix`, `update`. Typelevel toolkit + decline + in-process pkl-core, installed by curl from GitHub raw (`update` sha256-compares against the repo copy); needs only scala-cli. Its own suite is `scripts/fh.test.scala` (weaver), run with `cd scripts && SCALA_TEST_MODE=true scala-cli test .` — the script gates its dispatcher behind that variable — and it is a CI step. **What each command does and why is ADR 0010** (`push --write` sending SOURCE, the `Analyzer.importGraph` watch set, the pkl-CLI bug behind `init-lsp-fix`); that pushing `site.pkl` installs every dashboard it names is ADR 0021 |
| `fh/view/build/RegistryDump.scala` | **The** dump — there is no second path. Built from the WS registries joined onto the `subscribe_entities` snapshot, which is the SPINE (a LEFT join from states; the registry also lists disabled entities no dashboard can render). Also owns the shared `transform`/`entityKey`/`slug` keying. `build` is pure, so `RegistryDumpSuite` tests it with no HA. Attributes are filtered to `CapabilityAttributes`, widenable via `FH_DUMP_ATTRIBUTES` (comma-separated, additive) — **before adding one, read ADR 0013**: the filter protects the dump's CONTENT HASH, not just freshness, so a volatile attribute re-evaluates every dashboard on every change |
| `fh/view/build/DumpRefresh.scala` | Runtime dump refresh, validate-then-swap: unchanged ⟺ same content-version; else re-evaluate every entry against the new dump in a temp copy of the workspace and swap the `.fh/pins.json` pin only if nothing that builds today breaks. Driven by HA registry events (`watch_registry` option) + `POST /system/dump/refresh` (the editor's button), and once after a boot, which serves the last dump (`DashboardBuild.bootDumps`). **ADR 0010** owns the pin discipline and why the previous immutable cache version is the only trail kept |
| `fh/view/build/Minifier.scala` | Every dashboard's CSS and JS (`css`, each card's `css`/`script`, the theme's `styles`/`inlineScripts`) through Lightning CSS and Oxc, a Rust module run as JVM classes (`modules/minify-wasm`), the themes' and the dashboards' in one batch (`DashboardBuild.compiler`), each distinct theme becoming one `CompiledTheme` its dashboards share; a script that does not parse fails only the dashboards that use it, naming the card. Results live in a content-addressed store beside the eval cache, so an unchanged boot runs nothing; a miss runs one instance for the batch. If the minifier itself crashes, the pieces are served as written. `TestServer.servedWorkspace` minifies too, so the browser and visual suites see what production serves |
| `fh/view/runtime/` | The live runtime. `ServerApp.scala` boots it; the rest is by folder. **`homeassistant/`**: what HA says and is asked (`HaFeed`, `StateStore`, `ServiceCalls`). **`decide/`**: what a state means, before any HTML (`Shared`, the member, pick, aggregate and variable graphs, the source index, `Evaluator` and `Cel`). **`render/`**: HTML and patches (`Renderer`, one node's plan and template context in `NodePaint`, `Patches`, `Datastar`). **`session/`**: one viewer (`Sessions`, `SessionSteps` what it is sent, `Navigation`), and the dashboards served (`LiveSite`, `Snapshots` the per-slug step). **`http/`**: `Server` holds the page streams and wires the rest, `Pages`/`PageShell` the document, `PageActions` what a page posts, `PageWire` the signal names, the routes and assets. The folders are for finding things, not layers: they import each other both ways, and `private[runtime]` spans them. The suites stay in one `runtime` package, since most cross the folders. The architecture doc's §7 maps the rest |
| `src/js/` + `package.json` + `vite.config.ts` | The frontend, bundled by **vite 8** into MANAGED resources (`project/NpmPlugin.scala`, `frontendInstall`/`frontendBundle` — a `resourceGenerators` entry, so a plain compile builds it and **node + npm are a build requirement**). ONE build, six entries, two of them client modules a card names (`modules`, ADR 0020): `chart/apex.ts` and `editor/element.ts` (`<fh-editor>`). The rest: `shell.ts` (inlined into every page by `PageShell.pageInto`), `datastar.ts` (`<fh-chart>` and the page's ONE Datastar: the vendored bundle in `src/js/vendor/datastar/` — Datastar's own advice is to host it yourself, and its v1 is not on npm — plus our attributes, e.g. `data-fh-url`; upgrading is in the `datastar` skill), `editor/app.ts` (no entry, a chunk `<fh-editor>` imports where one is shown: its markup and CSS, CodeMirror + lsp-client bundled IN — no CDN, no import map; its colours are tree-sitter's, the grammars committed as wasm, `editor/grammars/README.md`), `editor/overlay.ts`, `sw.ts`. `build.target` is set below Vite's default for wall tablets stuck on iPadOS 15; it lowers syntax only. Outputs are **content-hashed under `web/` with a `build.manifest`**; nothing spells a filename out — `FrontendAssets` reads the manifest and everything asks by ENTRY NAME (`PageShell.ShellScript`, the `editAssets` overlay tag), and `Server` serves `/web/:file` `immutable` guarded by that same manifest. Deliberately **not `build.lib`**: lib mode refuses multi-entry for `iife`/`umd`, and `isEsLibBuild` hard-forces `minifyWhitespace: false` (to keep pure annotations for a downstream bundler we do not have), which shipped `app.js` at 654 kB where `rollupOptions.input` emits 421 kB. `shell.js` and `overlay.js` are classic scripts and work as `es` output ONLY because they import nothing; rollup never duplicates code, so one shared module splits a chunk and gives both a real `import`, breaking every page silently. The `fh-assert-self-contained` vite plugin FAILS THE BUILD on that, off rollup's own `chunk.imports`/`exports`, and the document's last line calls `fhScroll` only `if(window.fhScroll)` so anything the build cannot see still names itself in the console. Nothing built is committed; all of it but the vendored Datastar is TypeScript, checked by `tsc --noEmit` as part of the build. A classic script may still `import type`: that leaves nothing in the output |
| `resources/dashboards/lib/` (the `@fh-dashboard` package) | THREE tiers by audience: **`core/`** — `node`, `css`, `slot`, `text`, `icon`, `image` (a picture's address, and one behind a card), `tap`, `page`, `choice`, `layout` (Row/Column/Grid), `predicate`, `badge` (the glyph seat a tile and a slider head share), `shell` (the page shell's connection state as Datastar conditions: what the offline banners and a drag's dead-stream rollback read), `editor` (what a card function tells the editor, `InEditor`) — is what a COMPONENT author imports, beside **`providers.pkl` + `providers/`** (what a component reads beyond state, one namespace per provider: `p.history`); and **`components.pkl` + `components/`** (`entity`, `control`, `slider`, `light`, `lock`, `moreinfo`, …, and `base/` — `button`, `onoff` (the switch alone, which `c.toggle`'s `end` holds), `tile` (whose places `end` and `bottom` hold nodes), `bar` (a progress bar, for a `bottom`), `gauge` (a ring), `stepper` (− and +), `card`, `icon` and `image` (parts), `slider`, `text`, `tabs`, `iff` (the If), `popup` (the dialog), `chart` (the SVG drawing stage) — for the cards that know nothing of HA, which an HA card is a thin subclass of: ADR 0015) are what a DASHBOARD author imports, `components.pkl` being a FACADE that declares no cards; **`recipes.pkl`** is whole opinionated sections. `internal/dump-base.pkl` is generator-facing, and `entry.pkl` stays at the root because it is what every entry amends. **Adding a module, or re-exporting through the facade — read ADR 0015 first**: it owns the tiering and the two rules a re-export cannot break, both of which exist to keep editor completion working THROUGH the module |
| `resources/dashboards/lib/{hass.pkl,hass/light.pkl,tokens.pkl}` | Pkl domain schema (`hass.pkl` stays at the package ROOT — every generated dump emits `import "@fh-dashboard/hass.pkl"`, and that URI identity is load-bearing; the vendored per-domain constants live under `hass/`) + shared HA-named design tokens. Every SCOPE answers ONE name — `all` — on `Area` (derived from the generator-filled `allWithHidden`), `Floor` (its areas') and `Device` (its entities'); `all` leaves out entities hidden in HA, which stay reachable by name and through `allWithHidden`, so `q.from(...)` takes any scope; a DOMAIN comes out of one through a selector (`hass.lights(area.all)`, `hass.locks(…)`, …), which is also what derives the house namespaces' `all`. A new modelled domain adds one selector and removes itself from `generic` — not a list on four classes. The dump's NAMESPACES answer `all` as well: `dump.entities.all` (the house), `dump.lights.all`/`dump.scenes.all`/… per selector, `dump.floors.all` (level order), `dump.areas.all`, `dump.devices.all`, `dump.users.all` — a floor is `dump.floors.<slug>`, never a top-level property (ADR 0013) |
| `resources/dashboards/lib/internal/dump-base.pkl` | The house-wide NAMESPACES as a CONTRACT (`open module`; an `open class` per namespace whose lists default to `List()`) that the generated `@fh-home/dump.pkl` **extends**, subclassing each one it has members for: `dump.entities`, and one per selector (`dump.lights`, …, `dump.scenes`, `dump.generic`), each answering `all` and naming its members by object id (`dump.scenes.kveld`). **ADR 0013** owns why they are declared here rather than emitted per home, and why `extends` and not `amends` |
| `resources/dashboards/lib/query.pkl` | The candidate-set query surface (`q.from(...).where(...).render(...)`), imported as `@fh-dashboard/query.pkl`: `where`/`orderBy`/`limit`/`caseOf`/`render`, the aggregates (`count`/`any`/`none`/`all` — these are also what an `If` condition is built from), `first().eq(e)` (whether `e` leads the live ordering — a condition, so a fixed row of pills can light the scene activated last), nested sets, and `q.prop`/`q.attr`/`q.optional` for names. `q.from` takes entities, areas or floors, one kind per set; a set of areas has no state, so its terms name the entity they read, and a call sends it under `area_id`/`floor_id` (`IdKind`). The condition and set classes live in `core/predicate.pkl`, each condition writing a bool reading (ADR 0004) — query.pkl depends on the CORE, never on the shipped cards. **Plain Pkl stays the first answer**: a `for` over a typed dump list is still the right way to render a fixed set of lights, and this earns its place only when membership must react to live state. **ADR 0003** owns the build-time/live fold and how a property name resolves |
| `resources/dashboards/lib/hass/actions.pkl` | **What a TAP means, per domain**, vendored: a `Call` (a build-time literal like `light/toggle`), a `CallByState` for the four domains whose service the live state picks, or **absent**. Adding a domain is one row, and nothing in Scala knows an HA domain. **ADR 0016** owns why absence is the load-bearing case and which absences are deliberate |
| `resources/dashboards/lib/hass/icons.pkl` | OUR icons, by domain: what HA keeps in its frontend's code, and any we want to differ. Everything else is HA's own answer (`frontend/get_icons`), which the dump carries as `e.haIcon` (`HaIcons.scala` picks the entry by HA's rule); `core/icon.pkl`'s `iconOf` reads the layers. **ADR 0013** |
| `resources/dashboards/lib/hass/light.pkl` | HA's `light` domain model VENDORED — the `ColorMode` union + `LightEntityFeature` bits. The union's generator-side copy is `HassVocabulary.scala`, like every vendored union that types a dump field, so a mode a newer HA adds is dropped rather than failing the eval. Imported by `hass.pkl` **with an `as` alias** — Pkl binds an import to its FILE name, so the alias keeps `light` from reading as a light ENTITY; a `///` doc comment on an import is also a parse error. **ADR 0013** owns why copying HA's `*EntityFeature` flags is safe, and the pattern other domains follow |
| `resources/dashboards/lib/core/css.pkl` | The base stylesheet EVERY dashboard gets whatever its theme (ADR 0020): the `fh-` layout contract, the `--fh-*` colour variables a card's CSS is written against, and the classes the runtime itself emits or binds (busy states, offline banners, toast). `entry.pkl` puts it on `Dashboard.css`, and the site's stylesheet (`SiteFiles`) has it FIRST — so a theme can override it but never drop it |
| `resources/dashboards/lib/theme.pkl` | The theme CONTRACT (`open class Theme`, and `classes`: each `fh-` class a theme names, mapped to the classes the markup carries in its place — keep it in the content to add to it — which the SERVER applies to card and cell markup, ADR 0020) and the theme-author guide; implementations are the `theme-*.pkl` siblings. A theme is now the PAINT layer only — the layout contract is `core/css.pkl`'s and each card's structure and gesture JS are its own `cardDef.css`/`cardDef.script` |
| `resources/dashboards/lib/theme-beer.pkl` | BeerCSS MD3 theme, the DEFAULT (via `site.pkl`, palette `fjord`) and only shipped implementation — read ADR 0026 + the `beercss` skill first; its module doc explains the body-specificity color bridge + the amendable `md3Light`/`md3Dark` roles. Its named palettes (`theme { palette = "dusk" }`) are `theme-beer-palettes.pkl`. Also loads **MDI** (`@mdi/font`, pinned) because HA's own entity `icon` attribute is an MDI name — off the critical path, via `Theme.deferredStylesheets` (preload + `onload` swap + `<noscript>`), since nothing about the LAYOUT depends on it; its doc carries the ~394 KB cost and the build-time SVG-inlining plan that should replace it outright |
| `resources/dashboards/lib/site.pkl` | The ENTRYPOINT base (ADR 0021) and the ROOT ISLAND: it `extends "entry.pkl"`, so a workspace's one `site.pkl`, which amends it, sets a `card` as any island does and puts the others in a `c.islands` of it, usually inside a `c.frame` (`components/base/frame.pkl`, an ordinary card). The walk in `components/islands.pkl` finds every island, itself first under `_site`, and writes them flat beside which stands in which. Only it sets a `theme`, which every island wears, and its `access` is the default for pages whose islands set none |
| `resources/dashboards/lib/entry.pkl` | ONE island — a value under a key of a `c.islands` amends it, setting only `card` (+ optional `title`/`access`/`name`); it builds the page card around it and collects every popup into it (`components/popup.pkl`). A key amends into existence, or is assigned an imported module (`import("x.pkl")` — the CALL form, the declaration form does not parse in a value position) |
| `resources/dashboards/lib/PklProject` | The `@fh-dashboard` package manifest — the shared lib, packaged into the cache by `LibPackage`. (The top-level consumer `PklProject` + `home/` are gone: workspaces are bootstrapped package-form; the repo `lib/` is bundled-lib SOURCE, not a path-form checkout.) |
| `resources/dashboards/site_default.pkl` | The seeded starter SITE — what a fresh workspace's `site.pkl` is ([[AddonBootstrap.starterSite]], read off the jar's own resources) |
| `resources/dashboards/components_default.pkl` | The seeded workspace `components.pkl` ([[AddonBootstrap.starterComponents]]): amends the facade and sets the user's `defaults` (`lib/components/defaults.pkl`). Every workspace file imports it as `c`. **Adding a default — read ADR 0015's "Your components" first**: a card carries the whole object and the facade and recipes hand it over, so a facade-only default would miss the library's own sections |
| `src/test/.../PklBuildSuite.scala` | The Pkl track's main safety net (fake dumps, full pipeline) |
| `src/test/.../WireShapeSuite.scala` | The wire shape is declared TWICE — a Pkl class in the library's modules, a Scala case class in `Dashboard.scala` — and nothing made them agree; the snapshots only noticed when a fixture happened to exercise the drifted field. This reflects over both (`pkl:reflect` vs `productElementNames`) and names the mismatch. Compares NAMES not types on purpose; a documented asymmetry is excluded with its reason (`Reading.valueWhileSlot`, which the wire nests on the template slot as `valueWhile`) |

A two-phase dashboard frontend. Authors write a dashboard as **Pkl** (ADR 0006); the server
renders HTML and keeps it live with [Datastar](https://data-star.dev) (SSE HTML-fragment patches
+ action POSTs).

- **Evaluation** (`DashboardBuild`): fetches the live entity dump (`RegistryDump`),
  seeds the typed dump as the `@fh-home` content-versioned cache package
  (`DumpPackage.seedFromText` — no loose file), then evaluates
  the entry `.pkl` **in-process via pkl-core** (`PklBuild`, through the `SourceEval` seam) into the
  `{ cards, card }` model — a shared library of named cards (Mustache templates) plus a
  **recursive layout tree** (`card` = its root) of component nodes that reference cards by name.
  Pkl does **composition only** and emits Mustache template strings + static node params; it
  never injects live values, and authors never write node ids (the backend derives stable,
  location-based ids while recursing — `LayoutNode.pathId`).
- **Build phase** (`fh.view.build`, run by `fh-server`'s `BuildApp` / `sbt dashboardBuild`): evaluates + persists the
  `dashboard.json` artifact for inspection/CI. The runtime does not need it. **No argument** —
  there is one entrypoint (ADR 0021) and the artifact is the whole site; a dashboard that fails to
  build fails the build.
- **Runtime phase** (`fh.view.runtime`, `ServerApp` / `sbt dashboardServe`): evaluates the **same
  entrypoint in memory on startup** (so pkl-core *is* on the startup path — but never on the live
  hot path), pre-compiles the Mustache templates (mustache.java — `com.github.spullara.mustache.java`,
  not jmustache; its `execute(Writer, ctx)` is what lets `Renderer` push into a caller's buffer —
  `Templates`), seeds all entity state from
  `/api/states` and keeps it live from the `state_changed` WS stream (`StateStore`, a `Ref` +
  fs2 `Topic`, full attributes; publishes only on real change). On each change it re-renders the
  affected components (`Renderer`, reverse index `entityId -> generated id`) plus the
  query-affected dynamic groups — **per-entity**: an in-place member tick morphs one
  `{gid}_{entity}` child, small membership deltas patch `remove`/`before`/`append`, and only
  a host whose whole content arrived or left at once, or a post-reload group,
  repaints wholesale — and sends a session only what the changed
  keys reach on its screen (ADR 0012; http4s ember).
- **Phase discipline**: leaf templates escape `{{slot}}` values; container templates splice their
  children unescaped at a raw hole named after the nodes slot, `{{{children}}}` (`slotMod.nodes("x")`); other raw author values (action
  URLs, ids) use `{{{...}}}`. Pkl sources live in `src/main/resources/dashboards/` (the seeded
  starter, plus `lib/*.pkl`); the dump is a cache package (never on disk in the repo) and
  `dashboard.json` is generated + gitignored.
- Interactivity uses the WS `call_service` command (added to `ha-api`'s `CommandPhase` +
  `HomeAssistantApi.callService`). `POST /sse/call/:slug/:callId?node=<id>` presses a call the
  dashboard DECLARES (`CallDecl`, one kind per call by `kind`: a `Service` — `service`, target
  keys `entity_id`/`area_id`/`floor_id`, `data` keys, each a value expression — or a `SetVar`,
  this viewer's choice of a node variable, `v.choose(x)`, or a clear, `v.choose(null)` — or a
  `Sequence` of those, `tap.then(next)`, or a `Command` of a provider, whose output is in the answer (ADR 0031);
  ADRs 0023, 0019). The id is a hash of the declaration, computed in
  Scala, and `Dashboard.calls` is the allowlist by id, so admission to one dashboard is not
  admission to the whole house. The server runs its OWN evaluation of the call at the press: HA
  expands an area or a floor, the server a set to the candidates present then. The body, which
  `tapMod.post` spells, is `{conn, posted, seen}`: `conn` for a choice, which runs in this
  viewer's session, `posted` the card's values (a drag), each read by a
  `Posted(key, type)` source and decoded as its type, and `seen` what the page last knew of the
  call's `service`/`data` fields that read live state (no fetch, no posted value), painted or
  not, each such field a `Handler` slot the build adds (`Ready.seenSlot`); a
  `seen` that differs from the server's own answer refuses the press, naming the field. A tap
  names its own target (`tap.Call.target`), never the card's. The resulting state change flows
  back over the persistent SSE stream. A module does not know its own slug, so the renderer
  supplies it, as `{{dashboardSlug}}` in a card's own template: `tapMod.post`
  assembles the URL there, the only place that can name `{{id}}` (ADR 0017).
  Where the PAGE is, an expression reads as `page_path` (`upstairs/bedroom`, ADR 0002): a
  variable the session sets, which is how a navigate's link is lit. The slug is applied in
  `DashboardBuild.decode` BEFORE validation, so a `Validated` is final and a `fh push --slug`
  rename cannot leave a compiled tap URL naming the old dashboard.
  Back/Forward's `POST /sse/history` + the page's query (ADR 0005) is gated on the dashboard of
  the session its `conn` names; a popup's close is a choice (`c.view.closePopup`), not that post. A tap under a `conn` this process has forgotten (an
  idle page outliving its session's linger, a restart) is REFUSED with a toast, never minted: a
  tap carries too little of the page to rebuild its session, and the reconnecting stream, which
  carries the viewer's choices and its cursor, rebuilds it (ADR 0024). Standing principle from the same ADR, aspirational and
  not enforced: **the DOM we send should be as usable as possible without JS** — signals for
  liveness and effects, not for the core meaning of a tap.
  A selection tap does NOT set the committed signal itself (ADR 0025): it writes a pending
  signal `_<group>__pending` — what it ASKED for; a choice's is `{{{tap.pending}}}`, which the
  renderer fills from the declaration at the pressing node — and the server commits what it actually did,
  which is what the URL mirror follows: `setVar` commits `_var_<declarer>__<name>` (a tab bar, a
  window chooser, the page's `popups`; ADR 0033). A selection display reads
  `$_<group>__pending || $<committed>`, so the press is still instant while the committed value can
  never claim a panel this DOM does not have. Pending clears by the commit catching up, by the
  server clearing it in a refusal, by a response the page cannot read, or by a connect, whose
  opening commits what moved after the number the page echoes (ADR 0011). A dead stream only shows the
  banner.
  This does NOT replace ADR 0019's `busy` for service taps — a
  service call has no committed selection to catch up to; the two mechanisms coexist deliberately.
  **A refused action answers 200 carrying `datastar-patch-signals`, never 4xx** (ADR 0024): the
  request was served and the OPERATION failed, which is page state. One helper (`actionRefused`)
  answers every refusal — HA rejecting a call, a call this dashboard does not declare, a
  `conn` on another slug — patching `_<node>__error` on the control that was pressed,
  clearing a refused choice's pending ask (the server's own lookup of its declaration), and
  setting `_toast` to HA's own message. A call still running after 10 s is answered without an
  error, and its later failure comes over the stream with `_toastAt` (ADR 0019). The node rides in the action's query string (`?node=`),
  written into the URL when the page is rendered; `data-fh-tap` is how `shell.ts` finds the
  pressed control. The bundle parses
  a response body only on exactly 200, so a 4xx could never carry any of it; the client-side
  `data-fh-tap` (`src/js/tap.ts`) sets the same signal for the genuine non-200 remainder. The other way an ask ends — a
  non-200 whose body is dropped unread — is a page-wide fact and lives as ONE rule on the shell (`PageShell.PendingSweep`, an `@setAll` over `/__pending$/`), not as a copy on
  every tab bar.
- Cards (`lib/components/`, re-exported by `lib/components.pkl` — ADR 0015): `fhgrid`/`fhrow`/`fhcol` containers, `sectionTitle`, `tile`, `switch`,
  `button`, `pill`, `slider` — each is a typed card class carrying its own `cardDef` (its Mustache
  template), and the emitted `cards` registry is the cards the tree uses, read off its nodes. `Dashboard.validate` holds
  each node to its template's names (`Templates.card`): a name outside every section must be a slot, injected var or
  nodes slot; every slot must be named, unless the server reads it itself (`Dashboard.readByRenderer`). Call-style factories / classes return layout nodes referencing a card
  by name; a new container/leaf kind is one class, no Scala change. Datastar attributes use
  **colon** syntax (`data-on:click`,
  `data-bind`, `data-signals`). A reading's `default` (`ValueExpr.default`) fills an empty result
  (e.g. brightness when a light is off).
- **Signal slots (ADR 0017)**: a slot with a `signal` carries its value as a Datastar signal
  instead of as bytes in the element, so a change to it costs one
  `datastar-patch-signals` frame for the batch rather than a re-rendered card each. The card places
  the renderer-supplied binding — `\(value.bind)` in Pkl, `{{{value.bind}}}` in the
  emitted template — beside the ordinary `{{value}}` hole. A display signal is named by WHAT IT
  READS — `_e.<domain>.<object_id>.<transform>` — so one entity on three cards is one signal and one
  frame entry (#134); dots are PATH separators, so a frame carries nested JSON and never a flat
  dotted key. A two-way `SignalBind.Bind` is the exception and keeps the node-scoped
  `_<nodeId>__<slotName>`: an input writes it back, so sharing it would let one card's drag drive
  another's readout (ADR 0025). TWO render forms: the DOCUMENT form
  (value inline + a node-level `data-signals` seed on the `.fh-cell` wrapper; what a page load
  sends, and all a JS-less browser ever gets) and the PATCH form (neither; everything on the stream,
  whose values are the signals ahead of it in the same `Send`, which is why a change that reaches no
  byte slot sends no morph).
  The slot's `signal` names the BINDING KIND (`SignalBind`, an object on the wire): `Text`
  (`data-text`), `Style(property)` (`data-style:<prop>`, custom properties included), `Attr(name)`,
  `Class(name)`, `Bind` (`data-bind`, two-way on a form control), or `Handler` (NO binding at
  all — nothing paints the value; an event handler reads it by name, which is how a lock tile's
  tap knows which service to post without the URL being in its bytes). Every painted kind reads
  the signal bare — the VALUE carries its own unit (`39.37%`, `#ffb46b`), so the transform decides
  its shape in one place. A slot value is `String | Boolean | Double` (`SlotValue`; a `number` slot's is the `Double`, unquoted in
  its signal so a range input's `data-bind` keeps it a number), and the boolean is what makes
  `attr:disabled` work: `""` SETS a boolean attribute (`disabled=""` is how HTML spells on), so
  only a real `false` removes one. It has to stay boolean at BOTH ends — unquoted in the frame and
  seed, and a boxed `Boolean` in `paint`, because a card places such a slot as a Mustache SECTION
  and the string `"false"` is TRUTHY there. ADR 0017 has the two rejected designs (`flag:`, and a
  nullable value) and why each failed.
  Customers: `tile`'s `value` (text), a live `secondary` on any card (text), and all three of
  the slider's moving slots — `state`
  (text), `value` (`attr:value`) and
  `fillColor` (`style:--fh-fill-colour`, on the track's `.fh-slider-fill`), a tint of it under text and a line of it at the
  fill's end, or the whole colour under rimmed text (`theme { sliderFill = "solid" }`). The slider's `value` is SERVER-ONLY (ADR 0025): the input is
  `data-bind`-ed to a separate client-owned `_<id>__slide`, because `data-on-signal-patch` fires on
  local writes too, so one signal cannot tell the server's write from the drag's — and while the
  drag wrote the server's slot, a FAILED commit left the thumb where the finger was, with
  no correcting frame. Two handlers reconcile: adopt on a server write, and the
  same restore on a refusal; a dead stream only shows the banner. The FILL is no slot: the document writes
  the position on that span as `--fh-value`, `_<id>__slide` moves it (a drag included), and the stylesheet
  works out the length and a hue or kelvin marker's colour (ADR 0017). A drag writes only a readout that
  follows it, from `data-on:input`. The contract is a NEGATIVE one — a broken
  implementation still updates the card, because the morph the frame was meant to replace is still
  being sent — so `SignalSlotSuite` asserts what is *not* on the wire.
- **Every node is a cell (ADR 0008)**: every card's root is an id'd `.fh-cell` the LIBRARY writes
  (`core/node.pkl`, from `CardDef.tag`/`classes`/`attrs` around the template, a `div` by default),
  the real flex/grid item and Datastar morph target; the renderer fills its two writer holes,
  `{{{cellClasses}}}` and `{{{cell}}}`, and wraps nothing. `layoutCell = false`
  is the rare opt-out from being a layout box — the tab anchors, the slider's pill and controls row — and keeps the id. `Grid` (`.fh-grid`, 12 columns, cells default to a third (4 of 12) — HA
  `grid_options` semantics) is the default container; per-node sizing rides in the wire-level
  `cell.layout` (`columns`/`fullWidth`/`hug`/`grow`/`stretch`/`stick`) and `cell.classes` via the HA-flavored builders `columns(n)`/`fullWidth()`/`hug()`/`grow()`/`stretch()`/`maxWidth(size)`/`stick(edge)`/`textOverflow(…)`/`cellClass`
  on the Pkl `LayoutNode` base (they return `this`, so any order chains; `centered(false)` is the `Grid`'s own,
  `justify(…)` a `Column`'s; `c.spacer` is an empty column that grows; the bars round every page are a `(c.frame) { header = …; main = …; nav = … }` in `site.pkl` (ADR 0002). Every container sets all three inherited
  `--fh-cell-*` properties, or its cells take the parent container's (`layout.test.pkl` checks every rule). Candidate sets flow
  their members the same way (`.fh-group`).
- Candidate sets: a `Fill.Set` fills a card's nodes slot (the card's whole template; `.build()`
  is a `group` holding it, `core/group.pkl`) and carries a STATIC candidate list (decided at build
  time from the dump) plus per-candidate `Choice`s of a node; the runtime decides only PRESENCE (the
  case whose guard holds, a chain of clauses by `IndexOfTrue`; none = not rendered) and ORDER. Authored through
  `@fh-dashboard/query.pkl`. The query-driven `LayoutNode.Dynamic` it replaced is deleted — see
  ADR 0003 for why, and `docs/adr/0003-candidate-sets.md` for the derivation.
- **Pkl authoring (ADR 0006)** — the authoring language: dashboards are [Pkl](https://pkl-lang.org),
  typed cards + editor completion. `fh.view.build.SourceEval` is the (Pkl-only) seam;
  everything downstream is source-agnostic. Pkl library modules live in `dashboards/lib/`
  (`hass.pkl` hand-written domain schema, the `core/` kit + `components/` families behind the
  `components.pkl` facade — ADR 0015, the `theme.pkl` contract +
  the `theme-beer.pkl` implementation and its `theme-beer-palettes.pkl`, `tokens.pkl`, the `site.pkl` entrypoint base + the
  `entry.pkl` dashboard scaffold). ONE top-level entrypoint, `site.pkl`, `amends
  "@fh-dashboard/site.pkl"` and is the root island: a `c.islands` in its card holds the others — the KEY is its part
  of the URL (ADR 0021), and each value is an `entry` (amended inline, or `import("x.pkl")`ed from a
  module that `amends "@fh-dashboard/entry.pkl"` and sets only `card` + optional
  `title`). Any island holds others the same way, in a `c.islands` card (`components/islands.pkl`), and a page
  is the chain of them its path names (ADR 0002). Any other top-level `*.pkl` is an ordinary module. Membership is
  live: adding or removing a key hot-reloads like any other edit. The `@fh-home` dump is a TYPED dump generated by `PklDump` from the live
  fetch and seeded as a cache package (no file on disk). Feature surface: containers (grid/row/column) + the layout-cell builders
  (`columns`/`fullWidth`/`hug`/`centered`/`cellClass`, ADR 0008), sectionTitle/entityCard/button/pill/slider,
  a slider with `members` — the SAME card, holding member rows that are ORDINARY nodes: the head and
  the members are two NODES SLOTS of it, so a master state change never repaints a row. The head is
  itself structure (#151): its label and second line are a `sliderText` leaf (the only bytes on the
  row that move — everything else is a signal or a literal), and its `end` is a pill
  each, in an `actions` nodes slot, so two of them can be in flight without disabling one another.
  `end { … }` adds taps (each a pill in its own look) and cards, a null being
  nothing (`l.colour.ifNonNull((col) -> c.view.colourWheel(col))` for a light that may lack colour); on a slider with
  main controls they sit on the pill; `c.its.*` are the ones about the slider's own entity (ADR 0015). Every slider
  carries its entity's own `iconOf` badge unless told otherwise (`icon = null` for none), and
  `icon`/`secondary`/`end` are optional pieces a plain row simply doesn't carry
  (`.value(…)` picks what a line reads out —
  `c.its.level` (the number it sets, with its unit)/`c.its.percent`, the two that need the card's resolved axis config, any
  other reading (`c.state`, `e.attrs.x.withUnit()`, `c.expr`), a String as the text it is, or `null` for nothing;
  the axis' readings and call are `components/axis.pkl`'s `AxisControl` — and defaults by shape: a head with rows under it reads out nothing;
  a light whose only colour mode is `onoff` renders the same row as a TOGGLE — full-bleed fill in the
  accent, the track itself a button, no range input — so a group member that cannot dim still
  looks like the rows beside it),
  **what happens to a label that does not fit** (`core/text.pkl`): every card that shows text places
  the same two boxes — the outer one the card's layout sizes, the inner one a marquee can move — and
  an island picks `wrap`/`clip`/`scroll` once on its entry's `textOverflow` (a class on its root; unset is the island around it, then `clip`),
  any node overriding it with `.textOverflow(…)`. The mode travels as INHERITED custom properties, so
  the nearer ancestor wins rather than stylesheet order; `scroll` moves by exactly the overflow
  (`min(0px, calc(100cqw - 100%))`, the box as a query container against the run's own width), so a
  label that fits sits still and nothing measures anything. A tab bar is deliberately outside it — it
  scrolls sideways, so a tab is reached rather than shortened,
  expr/exprOf,
  the `c.tap` namespace (`components/tap.pkl`: what a click does IN HA, verbs that each NAME their target — `toggle(e)`/`default(e)`/`activate(x)` (a scene, script, button or helper button — `hass.Activatable`)/`call(service, target)` with `.with(key, value)`, `run(service)` for one that takes no target, plus typed domain namespaces `c.tap.lights.on|off|toggle(light|area|floor)` and `c.tap.locks.lock|unlock|openLatch(l)`; no `Tap` suffix, the namespace carries it; `c.tap(e)` is the facade METHOD beside it, the same as `default(e)`) and the `c.view` namespace beside it (`components/view.pkl`: what only changes the screen — `moreInfo(e)`/`navigate`/`link`, the popup ones and `confirmPopup(question, tap)`), and `c.its` (`components/its.pkl`: buttons that name no target and mean the holding card's subject entity — `toggle`/`mainControl`/`colourWheel`; ADR 0015 has the pattern and how a new card or item joins it), **the default tap** (ADR 0016 — an entity card is clickable
  by a default derived from its OWN entity: its domain's service where it has one, more-info where
  it does not — and more-info for a `lock` too, whose Lock/Unlock buttons are what act
  (`hass/actions.pkl`'s `cardOpensMoreInfo`, `c.lock.controls`) — and `tapAction = null` to opt out entirely. Every route is a build-time literal except the
  four `CallByState` domains. `c.tap.call(dump.services.homeassistant.toggle, e)` is the explicit escape hatch,
  and a `c.button`/`c.pill` with no action, or a `c.entityButton`/`c.toggle` whose domain implies none, is a BUILD error rather than a
  post HA rejects), capability-conditional composition off the dump's groups
  (`c.entitySlider(l.colourTemp)` / `c.entitySlider(l.colour)` (the hue) / `c.select(l.effects)` — a card takes the capability GROUP, which
  carries its `owner`, so ONE argument is both the values and the subject: the entity is named once,
  capabilities are discovered by completion on `l.`, and passing a group the entity lacks is a
  nullability mismatch pkl-lsp reports BEFORE eval. `lightControls` is the `when`-per-capability
  shortcut. Do not "simplify" this into a builder method or a selector enum — both hide the choice
  from static analysis; ADR 0013 "Shapes considered" has the four attempts. The light ITSELF,
  `c.entitySlider(l)`, switches between brightness, colour temperature and colour as far as it has
  them, its MAIN CONTROLS (HA's name): a head per control, a choice picked by the node variable
  `control` the slider declares (`base/slider.pkl`'s `SliderControls`, each head chosen by the control's name), with a pill over the track's end, as any slider's buttons, holding the
  slider's buttons and its switch: `c.its.mainControl`, the default list, a `c.select` of `control` (a pill
  stepping round, or `.style("dropdown"|"buttons")`). A group's rows have their own; a row that is
  `.fromChooser()` drops its switch and reads the nearest `control` above it instead, greyed where it
  lacks one: the head's, or `c.controlChooser`'s over the sliders beneath it (`itsMod.controlSelect`
  spells that switch and the slider's own). A slider a candidate set renders per member
  declares `control` for that member alone (ADR 0033). It OPENS on
  brightness unless the workspace's `defaults.light.opensOn` says otherwise (ADR 0015); `.opensOn(List(l.colour, l.colourTemp))` opens on the head for the mode the light is
  in, tried in that order, a start read once as the page opens (ADR 0033) and never followed. Each control is a `hass.Axis` (`l.brightness`, `l.colourTemp`, `l.colour`;
  `l.axes`), which carries what the slider drives, so the card holds no light branches (ADR 0013). `c.its.mainControl.options(List(…))` narrows it — a filter over what the light has, ADR 0013 — and buttons with no switch are the plain row),
  **node variables** (issue #209 — a node DECLARES a named value (`vars { v.defaultingTo(x) }`, a `varMod.Declaration` holding the `Variable`) and a descendant reads it
  to choose a fetch's window by key (`p.history.chosen(v, table)`, whose `by` is `varMod.Variable`'s `value`), or shows it in a leaf's value slot (`v.value`, `v.valueIs(x)`) or a class (`cellClassWhen(cls, v.valueIs(x))`); a component holds each variable as
  one typed `Variable`, which spells its reads and its `choose` tap, the renderer its signals and URL param), resolving
  up the ancestor chain so a nested declaration shadows; a viewer's choice is per SESSION, keyed by declaring node, and the write
  boundary refuses a value no declared reader takes, which is why a declaration carries no list
  of allowed values. `c.chooser(c.select(v))` (`components/select.pkl`) declares `v` over the cards
  beneath it, its bar a `tab` node per option whose `choose` names the variable, resolved to the
  chooser at that node; `c.history.chooser` and `c.controlChooser` are two, read by
  `.fromChooser()` on a chart or a light slider),
  **inputs** (a node's or a slot's `inputs`: literals, a live `q.from(…).where(…).count()`,
  the ids present (`….present()`, a `list(string)`), a live condition (`….any()`, a `bool`), or a fetch (`p.history.of(e, w)` from `providers.pkl`, the answer's points read on
  demand, waking nothing — ADR 0034), or an entity (read whole, `kitchen.attr.brightness`), read BY NAME
  as typed variables in that node's own CEL — `string(lights_on) + ' on'` — beside `value`, what the step
  before gave (`value.state` on a `c.expr`), compiled at build so a typo or a type error fails it;
  bound to the slots that read them (`Component.bound`), so a counted light wakes the node through the
  ordinary reverse index; see `docs/terminology.md`), **boolean inputs** (`active`, `disabled` on
  the button/tile/slider, `cellClassWhen`: a Boolean, or any `slotMod.Expr` of a bool — a reading,
  `c.expr`, or a condition directly, `.disabled(lit.none())` — which is the bool slot's source; a `slotMod.bool` handle
  makes the build refuse a non-bool reading, since `"false"` is truthy; `disabled` ORs with the
  tap's refusal in `core/tap.pkl`'s `refused`), **a class lit by a node variable** (`.cellClassWhen(cls,
  v.valueIs(x))`, on any card: written for the viewer in the document form, and bound to the
  variable's own pending-or-committed signals, with no signal of its own — how a tab button lights
  the open tab; ADR 0033), **live cell properties** (`.cellStyle("--x",
  reading)`, `cellClassWhen`'s value twin, any tier; it cannot drive the slider fill, which the
  track's `<span>` sets on itself) — ADR 0034,
  tabs, popups (`c.view.popup(id, body)`: a node with an id, opened by choosing it for the page's
  `popups` variable, ADR 0002), more-info (`c.entityCard(e) |> c.informative`, or the `c.view.moreInfo(e)` tap:
  the popup `moreinfo_<domain>_<object id>` holding the entity's card, its domain controls, and `c.entityInfo(e)` — the id plus
  every attribute it reports, as one live text block, since a template cannot loop over attributes.
  It is what a tap on a non-actionable entity does instead of nothing — `c.informative` is now
  only needed to FORCE more-info on a card whose domain does have an action),
  candidate sets (`q.from(...).where(...).render(...)`), conditional sections (`` c.iff(cond).then(..).elif(..).then(..).`else`(..) ``, or `c.iff(v.valueIs(x))` for a per-viewer branch chosen by a node variable — choices over state
  on the tabs machinery, ADR 0007; each is a choice (`core/choice.pkl`: `nodeMod.iff`, `nodeMod.match`) filling a nodes slot as a `Chosen` fill, which one pick decides (`Dashboard.picks`, `Ready.Pick`): its `by` read once, its case looked up — tabs, a select's variable-chosen label and cycle and a slider's main controls are `nodeMod.match`es over their variable; `cond` NAMES its entities, via `e.state.eq(…)` or a
  `q.from(...)` aggregate — a comparison that names none is a validate error), three-tier slider config — see ADR 0006 for the deliberate API shape
  (`cssClass`) and Pkl gotchas before extending. `PklBuild`
  renders the evaluated module to JSON backend-side (no `output` blocks in entries) and watches the
  precise `Analyzer.importGraph` import set.

#### Pkl: verify semantics empirically, never from intuition

Pkl (pinned: pkl-core **0.33.0**) has unusual semantics; wrong guesses compile into confusing
errors. When unsure, **run a 2-minute spike** instead of reasoning from analogy: a scratch dir
with a `lib.pkl` + `entry.pkl` and a scala-cli runner —

```scala
//> using dep org.pkl-lang:pkl-core:0.33.0
import org.pkl.core.*
@main def run(): Unit =
  val ev = EvaluatorBuilder.preconfigured().build()
  try ev.evaluate(ModuleSource.path(java.nio.file.Path.of("entry.pkl")))
       .getProperties.forEach((k, v) => println(s"$k = $v"))
  finally ev.close()
```

Gotchas spiked on 0.31.1 and carried forward to the 0.33.0 pin — 0.32.x changed no evaluator
semantics, 0.33 broke none of them (the suite still pins the ones it covers) (full list: ADR 0006, "Pkl authoring
gotchas"):

- Amending ANY parent that isn't a `new` expression **requires outer parens** — method-call
  results (`(c.entityCard(e)) { ... }`), qualified reads (`(c.row) { ... }`), even bare
  in-scope names. Parens-free is a parse error.
- A typed-object amend body accepts only **properties**: bare elements ("Object of type
  `Row` cannot have an element") and `["key"]` entries (Mapping/Dynamic only) are errors.
  So there is no trailing-block call form (`row { a b }` is unreachable); comma-free
  children go through a Listing-typed property (`children { ... }`).
- A Mapping `default` enables **amend-into-existence**: `["detail"] { ... }` on an absent
  key instantiates the default and amends it (how `tabs` avoid `new`); a
  `Listing`-valued default lets that body add elements directly (no `children` key).
- **Late binding is the core mechanism**: amending a `hidden` prop re-derives everything
  computed from it (that's how card `slots` recompute). Amending a function *parameter*
  (`(n) { entity = ... }`) also works.
- Methods and properties live in **separate namespaces** — `function slider(e)` and a
  function-valued property `slider` can coexist; call syntax picks the method.
- Inside a `new {}` body, `this` rebinds to the new object — capture the outer receiver
  with `let (l = this)` when writing fluent methods on classes.
- **Never name a parameter or local after the property it initialises.** In
  `new Thing { items = items }` the RHS binds to the object's OWN member, not the parameter,
  and recurses ~10 000 deep. The trace points at the field, not the cause, so it reads like a
  cycle in your data. This is the single most frequent trap here — it hit EIGHT times in one
  session (`items`, `op`, `orderBy`, `shapes`, `entities`, `value`, `id`, `agg`). Suffix the
  parameter (`cmpOp`, `xs`, `shapeDefs`).

  **Qualifying with `this` does NOT escape it.** `new { agg = this.agg }` recurses just the same,
  because `this` inside a `new {}` body is the object being built. Capture the receiver first:
  `let (l = this) new { agg = l.agg }`. That is the same `let (l = this)` the fluent-method entry
  above calls for, and it is needed for plain field copies too, not only for method chaining.
- A module-level function called from inside a **class body** must be `const` (the error says
  so, and offers self-import as the alternative).
- Classes are **closed for extension** by default — `open class` (or `abstract class`) to
  subclass. A user-defined CLASS may not have **type parameters** (`class Box<T>` is rejected
  outright), but from 0.33 a method may: `function firstOr<T>(xs: List<T>, d: T): T`, called
  `firstOr<Int>(…)` and checked at the call; without `<…>` it is `unknown`. And `this` is a
  type (`List<this>`, the subclass when inherited). That does NOT force `Any` everywhere: a marker
  supertype (`abstract class Candidate { entity_id: String }`) states what a container requires,
  and callers recover the concrete type by annotating the lambda parameter — `(e: LightEntity) -> …`
  works, and a WRONG annotation is caught at application.
- **A typealias may not be cyclic** — "Type alias definitions must not be cyclic". An alias whose
  union mentions a class that contains the alias is rejected, and INLINING the union does not
  help, because the union still closes the loop. Keep the alias for the non-recursive positions
  and let the one or two that would close it take `Any`, with a comment saying why.
- Reserved words that bite as field, property or METHOD names: **`case`**, **`out`**, **`is`**
  (the type-test operator), **`read`** (the resource reader), **`var`**, **`open`**, **`switch`**
  (both bit in this library, as a verb and a module name), **`override`** (a parameter name,
  too), `import`, `else`,
  `when`. Backtick them or pick another name —
  `shape` rather than `case`, `valueIs` rather than `is`, `ref` rather than `read`. Backticking
  reads badly at the CALL site, so for a method prefer renaming; for a WIRE field there is no
  choice, which is why `core/variable.pkl` declares `` `var` `` and hides it behind `ref`.
  **A reserved word in a library module reports at the DEFINITION**, so the error names whichever
  module imported it rather than the one that is wrong.
- `getProperty(name)` / `getPropertyOrNull(name)` / `hasProperty(name)` let the build read a
  property BY NAME — the basis for resolving a named property against candidates.
- Structural equality holds for independently-built objects, and `Map`/`distinct`/`groupBy`
  dedupe by it — so canonicalising a term tree in Pkl is practical.
- `pkl test` gotchas: an `examples` block writes typed instances to `.pcf` as untyped
  `new { … }`, which then **fails to re-read** ("Please specify a parent explicitly"), so the
  expected file can never assert on a second run — capture `new JsonRenderer {}.renderValue(x)`
  instead, which round-trips as a String. And `///` doc comments are a parse error on entries
  inside a `facts` block; use `//`.
- Required (no-default) class properties are **lazy**: a missing value errors only when
  forced, and the trace points at the class definition, not the author's dashboard line.
- `and` / `or` / `not` are legal method names (the operators are `&&`/`||`/`!`).
- **Nested code cannot see an inherited module property**: a name the file only gets from the
  module it amends resolves at the top level and fails inside `{ … }` ("Cannot find property"),
  and pkl-lsp shows nothing. By design (apple/pkl#909). Import it, or use `module.x`.
- Function-valued properties on a *rendered* module cannot be exported — mark them `hidden`.
- `Mapping` preserves insertion order; structurally-equal duplicate keys are a build error.
- `|>` binds looser than call/amend; `Mixin<T>` values and Mixin-returning methods chain
  as pipe stages.

#### Design docs and plans

The repo-wide rule (plans are deferred, ADRs are rewritten in place, discuss before rewriting)
is in the root `CLAUDE.md`. Plans in flight are `docs/plan-*.md`; every settled decision lives
in `docs/adr/`, and
`docs/architecture-rendering-pipeline.md` is the shape of the running system.

