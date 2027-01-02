#!/usr/bin/env bash
# Takes `Pkls.scala` to the newest release of pkls that has been out for three
# days, its sums with it; prints the version where that changed it. Needs `gh`.
set -euo pipefail
cd "$(dirname "$0")"
repo=radiosilence/pkls
now=$(sed -n 's/.*val Version = "\(.*\)"/\1/p' Pkls.scala)
new=$(gh api "repos/$repo/releases" --jq \
  '[.[] | select(.draft or .prerelease | not) | select(.published_at | fromdate < now - 3 * 86400)][0].tag_name // empty')
new=${new#v}
[[ $new =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "no release to take: '$new'" >&2; exit 1; }
# Somebody may have taken a newer one by hand.
[[ $(printf '%s\n' "$now" "$new" | sort -V | tail -1) != "$now" ]] || exit 0

sums=$(gh release download "v$new" --repo "$repo" --pattern SHA256SUMS --output -)
sed -i "s/val Version = \"$now\"/val Version = \"$new\"/" Pkls.scala
for target in $(grep -oE '"[a-z0-9_]+-(unknown-linux-musl|apple-darwin)"' Pkls.scala | tr -d '"'); do
  sum=$(printf '%s\n' "$sums" | sed -nE "s/^([0-9a-f]{64}) [ *](.*\/)?pkls-$target\.tar\.gz$/\1/p")
  [[ -n $sum ]] || { echo "no sum for $target in v$new" >&2; exit 1; }
  sed -i -E "/\"$target\"/{n;s/\"[0-9a-f]{64}\"/\"$sum\"/;}" Pkls.scala
done
echo "$new"
