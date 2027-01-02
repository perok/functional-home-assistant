# The CSS and JS minifier

Dashboards carry inline CSS and scripts, which the server minifies before serving them
(`fh.view.build.Minifier`). This is the program that does it: Lightning CSS and Oxc, both Rust,
behind three functions in [`rust/src/lib.rs`](rust/src/lib.rs).

- `minify.wasm` is committed, so building the server needs no Rust.
- sbt compiles it to JVM classes with [Endive](https://github.com/bytecodealliance/endive)
  (`project/WasmPlugin.scala`). It runs in the server's own process, on both architectures, with no
  engine to start and no native library.

## Changing it

Install [rustup](https://rustup.rs), edit, then:

```sh
modules/minify-wasm/rust/build.sh
```

Commit `minify.wasm` with the source. CI builds it again and fails if the bytes differ, keeping its
own as an artifact of the run: for Dependabot's monthly update of the crates, commit that one. The same
source gives the same bytes in any folder; the compiler's exact version is in
`rust/rust-toolchain.toml` and every crate's in `Cargo.lock`.

## Why it is built this way

- **CSS rules are never merged or reordered.** The three CSS layers are told apart by their order
  (ADR 0020). So Lightning CSS only prints short: its `minify()` step, which merges rules, is not
  called.
- **Nothing is made newer than its author wrote it.** Left alone, Lightning CSS turns `min-width`
  into `width>=` and Oxc turns `a && a.b` into `a?.b`, which older wall tablets do not read.
- **Compiled at build time, method splitting on.** Compiling this module takes ~8 s and 630 MB,
  too much for a Pi at every start. Without splitting, two functions are over the JVM's method size
  limit and would be interpreted, and every stylesheet goes through them.
- **Not terser and csso.** They need a JavaScript engine: GraalJS cost a 73 MB jar per architecture,
  its 159 MB library, and 500 MB more at its peak (a boot that minifies: 910 MB, now 409). On an engine that is itself wasm they took nine
  seconds.
