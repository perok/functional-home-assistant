#!/bin/sh
# Builds pkl.wasm and cel.wasm and fetches their highlight queries. Needs node,
# npm and git; tree-sitter fetches the wasm compiler itself. CI runs this and
# fails if a committed file differs.
set -eu
cd "$(dirname "$0")"
here="$PWD"
PKL=0.22.0
CEL=fd2e8efaa07e71e46dcc1d5c4c85556a742d8c36
CLI=0.27.3

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
npm init -y >/dev/null
npm install --no-save --ignore-scripts "tree-sitter-cli@$CLI" "@apple/tree-sitter-pkl@$PKL" >/dev/null
# The CLI's own install step, which fetches its binary.
(cd node_modules/tree-sitter-cli && node install.js)
git init -q cel
git -C cel fetch -q --depth 1 https://github.com/bufbuild/tree-sitter-cel "$CEL"
git -C cel checkout -q FETCH_HEAD

build() {
  node_modules/.bin/tree-sitter build --wasm -o "$here/$1.wasm" "$2"
  chmod 644 "$here/$1.wasm"
  cp "$2/queries/highlights.scm" "$here/$1.scm"
}
build pkl node_modules/@apple/tree-sitter-pkl
build cel cel
