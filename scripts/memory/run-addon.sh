#!/usr/bin/env bash
# Boot the add-on's own java line (home-addon/run.sh) against a COPY of a real
# workspace, so a scenario can edit files without touching the original.
#
#   FH_MEM_WORKSPACE=<dashboards dir> SERVER=<ha url> SECRET=<token> \
#     scripts/memory/run-addon.sh <tag> [extra JVM flags...]
#
# Everything lands under target/memory/<tag>/ (gitignored): the workspace copy,
# out.log, and the shared pkl / Graal caches beside it. `exec java`, so the pid
# the caller backgrounds is the JVM's.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
OUT=${FH_MEM_DIR:-$ROOT/target/memory}
TAG=${1:?usage: run-addon.sh <tag> [extra JVM flags...]}
shift

: "${FH_MEM_WORKSPACE:?set FH_MEM_WORKSPACE to a dashboards directory to copy}"
: "${SERVER:?set SERVER (the Home Assistant url)}"
: "${SECRET:?set SECRET (an HA access token)}"

JAR=${FH_MEM_JAR:-$ROOT/target/addon/fh-dashboard.jar}
LSP=${FH_MEM_PKL_LSP_JAR:-$ROOT/target/addon/pkl-lsp.jar}
arch=$(uname -m)
case "$arch" in
  x86_64 | amd64) arch=amd64 ;;
  aarch64 | arm64) arch=arm64 ;;
esac
ISOLATE=${FH_MEM_ISOLATE_JAR:-$ROOT/target/addon/js-isolate-$arch.jar}
# One collector flag, overridable: passing a second one as an extra arg is a
# JVM startup error ("Multiple garbage collectors selected").
GC=${FH_MEM_GC:--XX:+UseSerialGC}
MAX_HEAP=${FH_MEM_MAX_HEAP:-512M}
MIN_HEAP=${FH_MEM_MIN_HEAP:-64M}
for f in "$JAR" "$ISOLATE" "$LSP"; do
  [ -f "$f" ] || {
    echo "missing $f — run 'sbt fh-datastar-view/assembly' first" >&2
    exit 1
  }
done

W=$OUT/$TAG
rm -rf "$W"
mkdir -p "$W"
cp -R "$FH_MEM_WORKSPACE" "$W/ws"

# The add-on's exports, minus the image: a local copy of the workspace, a cache
# in target/, and HA reached directly rather than through the supervisor.
export HOST=127.0.0.1 PORT=${PORT:-8090}
export DASHBOARDS_DIR=$W/ws
export FH_ASSETS_DIR=$W/assets
export FH_PKL_CACHE_DIR=$OUT/pkl-cache
export FH_INSTANCE_URL="http://127.0.0.1:$PORT"
export PKL_LSP_JAR=$LSP
unset SERVER_WS

cd "$W"
# -XX:ActiveProcessorCount=4 and the 512M/64M Serial heap are the Pi's, not this
# machine's: the point is to measure the shape the add-on ships. The heap sizes
# and the collector are FH_MEM_MAX_HEAP / FH_MEM_MIN_HEAP / FH_MEM_GC, since one
# of the questions is what happens when the cap comes down.
exec java "-Xms$MIN_HEAP" "-Xmx$MAX_HEAP" "$GC" -XX:ActiveProcessorCount=4 \
  -XX:+ExitOnOutOfMemoryError --enable-native-access=ALL-UNNAMED \
  "-Dpolyglot.engine.userResourceCache=$OUT/graal-cache" \
  -XX:NativeMemoryTracking=summary "$@" \
  -cp "$JAR:$ISOLATE" fh.view.runtime.ServerApp >"$W/out.log" 2>&1
