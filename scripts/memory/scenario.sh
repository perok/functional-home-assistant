#!/usr/bin/env bash
# The controlled scenario: a boot with no site-eval or minifier cache (the Pi's
# first boot after a release), N SSE clients, then K edits of the entry file.
# Readings: boot, after the clients, peak RSS during each build, each edit, and
# settled 30 s after the last one — with and without a full GC before the reading.
#
#   FH_MEM_WORKSPACE=<dir> FH_MEM_SLUGS="a b c" SERVER=… SECRET=… \
#     scripts/memory/scenario.sh <tag> [extra JVM flags...]
#
# Set NOGC=1 to skip the forced GCs, FH_MEM_EDITS (default 5), FH_MEM_KEEP=1 to
# leave the server running. Output: target/memory/<tag>/out.log and
# target/memory/measure-<pid>.txt.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
OUT=${FH_MEM_DIR:-$ROOT/target/memory}
TAG=${1:?usage: scenario.sh <tag> [extra JVM flags...]}
shift
EDITS=${FH_MEM_EDITS:-5}
# Seconds after the last edit before the settled reading. Longer than a
# worker's idle timeout when the point is to see it exit.
SETTLE=${FH_MEM_SETTLE:-30}
ENTRY=${FH_MEM_ENTRY:-site.pkl}
SLUGS=${FH_MEM_SLUGS:-default}
PORT=${PORT:-8090}
GC=${NOGC:+none}

W=$OUT/$TAG
mkdir -p "$OUT"

# The first boot after a release: both caches miss, so the build really runs.
rm -rf "$OUT/pkl-cache/fh-site-eval" "$OUT/pkl-cache/fh-minified"

PORT=$PORT "$HERE/run-addon.sh" "$TAG" "$@" &
PID=$!
echo "booting $TAG (pid $PID)…"
for _ in $(seq 1 90); do
  grep -q "Dashboards serving" "$W/out.log" 2>/dev/null && break
  kill -0 "$PID" 2>/dev/null || {
    echo "server died — $W/out.log:" >&2
    tail -20 "$W/out.log" >&2
    exit 1
  }
  sleep 2
done
grep -q "Dashboards serving" "$W/out.log" || {
  echo "no 'Dashboards serving' after 180s" >&2
  exit 1
}

"$HERE/measure.sh" "$PID" "$TAG boot" "$GC"
sleep 5
# shellcheck disable=SC2086
PORT=$PORT "$HERE/clients.sh" "$PORT" $SLUGS >/dev/null
sleep 10
"$HERE/measure.sh" "$PID" "$TAG clients" "$GC"

# The peak inside a build, not just the settled figure: RSS sampled every 200 ms
# while the reload runs. A build's transient is what sizes the heap.
sample_peak() {
  local pid=$1 out=$2 max=0 rss
  while kill -0 "$pid" 2>/dev/null; do
    rss=$(sed -n 's/^VmRSS:[[:space:]]*\([0-9]*\).*/\1/p' "/proc/$pid/status" 2>/dev/null)
    [ -n "$rss" ] || return 0
    if [ -n "$rss" ] && [ "$rss" -gt "$max" ]; then
      max=$rss
      echo $((max / 1024)) >"$out"
    fi
    sleep 0.2
  done
}
peak_file=$OUT/peak-$PID.txt

for i in $(seq 1 "$EDITS"); do
  before=$(grep -c "evaluated in" "$W/out.log" || true)
  echo "// edit $i" >>"$W/ws/$ENTRY"
  sample_peak "$PID" "$peak_file" &
  sampler=$!
  for _ in $(seq 1 120); do
    [ "$(grep -c "evaluated in" "$W/out.log" || true)" -gt "$before" ] && break
    sleep 1
  done
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  took=$(grep "evaluated in" "$W/out.log" | tail -1 | grep -oE 'in [0-9]+ ms' || true)
  peak=$(cat "$peak_file" 2>/dev/null || echo 0)
  sleep 8
  "$HERE/measure.sh" "$PID" "$TAG edit$i (${took:-?}, peak RSS ${peak}MB)" "$GC"
done

sleep "$SETTLE"
"$HERE/measure.sh" "$PID" "$TAG settled" "$GC"
"$HERE/measure.sh" "$PID" "$TAG settled-then-gc" gc
jcmd "$PID" GC.class_histogram >"$OUT/histo-$TAG.txt"

if [ "${FH_MEM_KEEP:-}" = 1 ]; then
  echo "server left running: pid $PID, log $W/out.log"
else
  kill "$PID" 2>/dev/null || true
  echo "pid $PID, log $W/out.log, readings $OUT/measure-$PID.txt"
fi
