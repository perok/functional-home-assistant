import { resolve } from "node:path"
import { defineConfig } from "vite"

// The model-based oracle's page (`src/test/js/oracle`), a TEST resource: the
// served shell and Datastar on a linkedom document, as one script a bare
// V8 context runs (`JsHost`). Unminified, so a stack trace names the source.
export default defineConfig({
  // No layout here for a chart to draw in, nor for the editor, so `<fh-chart>`
  // and `<fh-editor>` stay elements nobody defined, empty boxes: their modules
  // are swapped for one this page has loaded already.
  resolve: {
    alias: Object.fromEntries(
      ["./chart", "./editor/element"].map((m) => [m, resolve(import.meta.dirname, "src/test/js/oracle/pre.js")]),
    ),
  },
  build: {
    target: "es2022",
    outDir: "target/frontend-test",
    emptyOutDir: true,
    minify: false,
    lib: {
      entry: resolve(import.meta.dirname, "src/test/js/oracle/page.js"),
      formats: ["iife"],
      name: "fhOraclePage",
      fileName: () => "fh/oracle-page.js",
    },
  },
})
