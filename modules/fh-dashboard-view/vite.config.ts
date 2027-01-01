import { resolve } from "node:path"
import { defineConfig, type Plugin } from "vite"

// Entries that are loaded as CLASSIC scripts — `shell` inlined into every
// dashboard page, `overlay` as a plain <script src>, `sw` as the service
// worker. None may contain an import or an export or the browser refuses the
// whole file, and for the shell that is silent and total: every page loses the
// tab selection, the session handoff and the scroll position.
const classic = new Set(["shell", "sw", "overlay"])

/**
 * Fail the BUILD if a classic entry is not self-contained.
 *
 * Rollup never duplicates code: the moment two entries import one module it
 * hoists that module into a shared chunk which both then `import`. There is no
 * option to opt out per entry — self-contained output means a separate build
 * (vitejs/vite#12203) — so the property cannot be configured, only checked.
 *
 * Checked here, off rollup's own chunk metadata, rather than by pattern-
 * matching the emitted text: `imports`/`exports` is what rollup actually wrote,
 * and this fails at `npm run build` naming the entry, instead of at whatever
 * reads the artifact later.
 */
function assertSelfContained(): Plugin {
  return {
    name: "fh-assert-self-contained",
    generateBundle(_options, bundle) {
      for (const chunk of Object.values(bundle)) {
        if (chunk.type !== "chunk" || !chunk.isEntry) continue
        if (!classic.has(chunk.name)) continue
        const bad = [
          ...chunk.imports.map((i) => `imports "${i}"`),
          ...chunk.dynamicImports.map((i) => `dynamically imports "${i}"`),
          ...chunk.exports.map((e) => `exports "${e}"`),
          // Not in the metadata: a run-time `import()` gets Vite's preload
          // helper, which reads `import.meta` — a syntax error in a classic
          // script, so the whole file fails to run.
          ...(chunk.code.includes("import.meta") ? ["uses import.meta"] : []),
        ]
        if (bad.length > 0) {
          this.error(
            `"${chunk.name}" is loaded as a classic script but ${bad.join(", ")}. ` +
              `Rollup split a shared module into a chunk, which makes this file a real ES module ` +
              `and the browser will refuse to run any of it. Keep the classic entries (${[...classic].join(", ")}) ` +
              `importing nothing, or give this one its own build.`,
          )
        }
      }
    },
  }
}

/**
 * `import()` without Vite's preload helper: no chunk here imports another or
 * has CSS, so there is nothing to preload, and the one module `datastar` and
 * `editor` would share is a second file for every dashboard page to load. Each
 * importer gets a copy of its own, which comes to nothing.
 */
function importsWithoutPreload(): Plugin {
  const own = "\0fh/import?"
  return {
    name: "fh-imports-without-preload",
    enforce: "pre",
    resolveId: (id, importer) => (id === "\0vite/preload-helper.js" ? own + importer : null),
    load: (id) => (id.startsWith(own) ? "export const __vitePreload = (load) => load()" : null),
  }
}

// One build, six entries. The output tree mirrors the CLASSPATH, because
// sbt's NpmPlugin copies it straight into managed resources: `fh/shell.js` is
// read and inlined by `Server`, `editor/*.js` are served by `EditorRoutes` next
// to the hand-written index.html and overlay.css that stay in
// src/main/resources.
//
//   shell    inlined into every dashboard page by `PageShell.page`. Must work as a
//            CLASSIC script: it defines helpers that a mid-body <script> and
//            Datastar's first effect both call, so a deferred module is too
//            late.
//   editor   `<fh-editor>`, for a page with the editor's card (`ClientModule`).
//            Where one is shown it imports the editor itself, `app`: its markup
//            and CSS, CodeMirror and lsp-client are bundled in, which is the
//            point: one file, one @codemirror/state instance, no CDN, no import
//            map.
//   overlay  a classic <script src> injected into a dashboard under ?edit=1.
//   datastar <script type="module"> on every dashboard page: the vendored
//            Datastar bundle plus our own attributes, so the page has one
//            Datastar instance and nothing hands it around. Also `<fh-chart>`.
//   apex     the chart library, which a page showing a chart loads as a module
//            script and any other chart imports (`ClientModule`).
//   sw       the service worker, served at the fixed root URL `sw.js` — see the
//            `entryFileNames` override below. CLASSIC script, import-free.
//
// NOT `build.lib`, and that is the whole trick. Lib mode looks like the right
// tool for "bundle these entries" and costs two things here:
//
//   - it refuses multiple entries whenever a format is `iife`/`umd`
//     ("Multiple entry points are not supported when output formats include
//     \"umd\" or \"iife\""), which is what pushed an earlier version of this
//     file into three separate `vite build --mode …` runs;
//   - `isEsLibBuild = config.build.lib && format === "es"` HARD-FORCES
//     `minifyWhitespace: false`, ignoring an explicit override, to keep the
//     pure annotations a downstream bundler would tree-shake on. We are not a
//     library and nothing downstream re-bundles this, so that trade is pure
//     cost: it shipped `app.js` at 654 kB where this emits 424 kB.
//
// `rollupOptions.input` has neither problem: one build, many entries, real
// minification.
//
// The two classic scripts are safe as `es` output because they import nothing,
// so rollup emits no import/export statement in them — enforced by the
// `assertSelfContained` plugin above, which fails the build rather than letting
// it ship.
export default defineConfig({
  // A chunk is found from the module importing it, not from `/`: behind Home
  // Assistant's ingress the add-on is not at the root.
  base: "./",
  plugins: [assertSelfContained(), importsWithoutPreload()],
  build: {
    // Below Vite's default (Safari/iOS 16.4) for wall tablets that cannot
    // update: iPadOS 15 is the last for the iPad Air 2 and iPad mini 4. It
    // lowers SYNTAX only, Datastar's included; the newest API Datastar calls
    // (`moveBefore`, view transitions, `Object.hasOwn`) it feature-detects.
    // The theme's CSS and its CDN scripts are not covered by this.
    target: ["chrome87", "edge88", "firefox78", "safari15", "ios15"],
    outDir: "target/frontend",
    emptyOutDir: true,
    // Hashed filenames + a manifest, so nothing has to hardcode an output
    // name and the bundles can be served immutable. `FrontendAssets` reads it.
    manifest: "web/manifest.json",
    // The chart library is 590 kB, fetched only where a chart is.
    chunkSizeWarningLimit: 700,
    // No preload polyfill: these are independent entries, not an app
    // shell, and one of them is inlined as a classic script.
    modulePreload: false,
    rollupOptions: {
      // The tree-sitter engine's, for code a grammar would have to ask for.
      checks: { eval: false },
      input: {
        shell: resolve(import.meta.dirname, "src/js/shell.ts"),
        datastar: resolve(import.meta.dirname, "src/js/datastar.ts"),
        apex: resolve(import.meta.dirname, "src/js/chart/apex.ts"),
        editor: resolve(import.meta.dirname, "src/js/editor/element.ts"),
        overlay: resolve(import.meta.dirname, "src/js/editor/overlay.ts"),
        sw: resolve(import.meta.dirname, "src/js/sw.ts"),
      },
      output: {
        // The service worker is the ONE entry with a FIXED, un-hashed name at
        // the output ROOT: the browser fetches SW updates at the URL it
        // registered, so a content-hashed `sw.js` would strand every install
        // on its first version. It must not live under `web/` either — that
        // tree is served `immutable`, which would fight the `no-cache` an SW
        // needs — and the root position gives it scope `/` by default.
        // Everything else keeps the content-hashed `web/` name, which is what
        // makes serving those `immutable` honest.
        entryFileNames: (chunk) =>
          chunk.name === "sw" ? "sw.js" : "web/[name]-[hash].js",
        // What entries share, if anything; `assertSelfContained` keeps the classic entries free of any.
        chunkFileNames: "web/[name]-[hash].js",
        assetFileNames: "web/[name]-[hash][extname]",
      },
    },
  },
})
