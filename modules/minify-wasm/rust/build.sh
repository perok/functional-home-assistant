#!/bin/sh
# Builds ../minify.wasm. Needs rustup; `rust-toolchain.toml` picks
# the compiler. CI runs this and fails if the committed file differs.
set -eu
cd "$(dirname "$0")"
# Panic messages carry source paths, which differ per machine.
home="${CARGO_HOME:-$HOME/.cargo}"
export RUSTFLAGS="--remap-path-prefix=$home=/cargo --remap-path-prefix=$PWD=/minify"
cargo build --release --locked --target wasm32-wasip1
cp target/wasm32-wasip1/release/minify.wasm ../minify.wasm
