# The editor's grammars

The editor colours Pkl, and the CEL in a string given to `c.expr` and its like, with
[tree-sitter](https://tree-sitter.github.io) in the browser (`../highlight.ts`).

| File | From | Licence |
|---|---|---|
| `pkl.wasm`, `pkl.scm` | [apple/tree-sitter-pkl](https://github.com/apple/tree-sitter-pkl), its npm package | Apache-2.0, © Apple Inc. and the Pkl project authors |
| `cel.wasm`, `cel.scm` | [bufbuild/tree-sitter-cel](https://github.com/bufbuild/tree-sitter-cel) | Apache-2.0, © Buf Technologies |

All four are committed as `build.sh` writes them, so building the frontend needs no wasm compiler.
To take a newer grammar, change its version in `build.sh`, run it and commit what it wrote; CI runs
it again and fails if the bytes differ. `highlight.ts` adds its own few patterns, so the `.scm`
files stay as they came.
