#!/usr/bin/env bash
# Load each dashboard like a browser tab and hold its SSE stream open, so the
# server has the clients it has in a house. Streams are written to
# target/memory/clients/ and left running; `pkill -f sse/dashboard` stops them.
#
#   scripts/memory/clients.sh <port> <slug...>
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
OUT=${FH_MEM_DIR:-$ROOT/target/memory}
: "${SECRET:?set SECRET (an HA access token)}"

port=${1:?usage: clients.sh <port> <slug...>}
shift
dir=$OUT/clients
mkdir -p "$dir"
for slug in "$@"; do
  page=$(curl -s -H "Authorization: Bearer $SECRET" "http://127.0.0.1:$port/d/$slug")
  url=$(printf '%s' "$page" |
    grep -o "sse/dashboard/$slug/patch?[^']*" | head -1 | sed 's/&amp;/\&/g')
  if [ -z "$url" ]; then
    echo "no sse url for '$slug' — is the dashboard serving?" >&2
    continue
  fi
  nohup curl -s -N -H "Authorization: Bearer $SECRET" -H 'Datastar-Request: true' \
    "http://127.0.0.1:$port/$url" >"$dir/$slug-$port.sse" 2>&1 &
  echo "$slug: $(printf '%s' "$page" | wc -c) bytes page, sse open"
done
