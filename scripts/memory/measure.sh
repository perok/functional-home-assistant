#!/usr/bin/env bash
# One memory snapshot of a running add-on, appended to target/memory/measure-<pid>.txt.
#
#   scripts/memory/measure.sh <pid> <label> [gc]
#
# With "gc" a full collection runs first, so the heap's `used` is the live set
# rather than a mix of live data and a build's garbage. Without it, the reading
# is what a set of SSE clients actually costs.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
OUT=${FH_MEM_DIR:-$ROOT/target/memory}
pid=${1:?usage: measure.sh <pid> <label> [gc]}
label=${2:?usage: measure.sh <pid> <label> [gc]}
mode=${3:-}

file=$OUT/measure-$pid.txt

# The server alone understates the add-on once an evaluation worker is a child
# of it: this sums RSS over the whole tree.
tree_mb() {
  python3 - "$1" <<'PY'
import os, re, sys
pid = int(sys.argv[1])
kids = {}
for d in os.listdir("/proc"):
    if not d.isdigit():
        continue
    try:
        data = open(f"/proc/{d}/stat", "rb").read().decode(errors="ignore")
    except OSError:
        continue
    ppid = int(data.rsplit(")", 1)[1].split()[1])
    kids.setdefault(ppid, []).append(int(d))
total, stack, seen = 0, [pid], set()
while stack:
    p = stack.pop()
    if p in seen:
        continue
    seen.add(p)
    try:
        status = open(f"/proc/{p}/status").read()
        total += int(re.search(r"^VmRSS:\s*(\d+)", status, re.M).group(1))
    except (OSError, AttributeError):
        pass
    stack.extend(kids.get(p, []))
print(total // 1024)
PY
}
[ "$mode" = gc ] && jcmd "$pid" GC.run >/dev/null

status=$(grep -E '^(VmRSS|RssAnon|RssFile|RssShmem|Threads)' /proc/"$pid"/status |
  tr -s ' ' | tr '\n' ' ')
heap=$(jcmd "$pid" GC.heap_info | tr -s ' ')
nmt=$(jcmd "$pid" VM.native_memory summary scale=MB)

{
  echo "=== $(date -u +%T) $label"
  echo "$status"
  echo "$heap"
  echo "$nmt"
} >>"$file"

# `used` of the young + old generation, in MB: the live set when mode=gc.
used_kb=$(printf '%s' "$heap" | python3 -c '
import re, sys
ns = re.findall(r"used (\d+)K", sys.stdin.read())[:2]
print(sum(map(int, ns)))')
nmt_mb() {
  printf '%s\n' "$nmt" | grep -E "^-? *$1 \(" | head -1 |
    grep -oE 'committed=[0-9]+MB' | head -1 | tr -dc 0-9
}
echo "$label | tree=$(tree_mb "$pid")MB | $status| nmt total=$(printf '%s\n' "$nmt" |
  grep -oE 'Total: reserved=[0-9]+MB, committed=[0-9]+MB' |
  grep -oE 'committed=[0-9]+' | tr -dc 0-9)MB" \
  "heap=$(nmt_mb 'Java Heap')MB class=$(nmt_mb Class)MB thread=$(nmt_mb Thread)MB" \
  "code=$(nmt_mb Code)MB gc=$(nmt_mb GC)MB compiler=$(nmt_mb Compiler)MB" \
  "internal=$(nmt_mb Internal)MB other=$(nmt_mb Other)MB symbol=$(nmt_mb Symbol)MB" \
  "arena=$(nmt_mb 'Arena Chunk')MB | heap used(young+old)=$((used_kb / 1024))MB"
