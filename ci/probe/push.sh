#!/usr/bin/env bash
# Puts ci/probe on the fork's temporary branch proxy-lists-probe, which runs proxy-lists-probe.yml.
# Usage: ci/probe/push.sh <clone of the fork> "<commit message>"      (GIT_ASKPASS gives the token)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; F="${1:?clone of the fork}"; MSG="${2:?commit message}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/tree/.github/workflows" "$W/tree/ci"
cp "$ROOT/ci/probe/proxy-lists-probe.yml" "$W/tree/.github/workflows/"; cp -r "$ROOT/ci/probe" "$W/tree/ci/"
cd "$F"; export GIT_INDEX_FILE="$W/index"
git --work-tree="$W/tree" add --sparse -A -f .
C="$(git -c user.name=0xRadikal -c user.email=64886141+0xRadikal@users.noreply.github.com commit-tree "$(git write-tree)" -m "$MSG")"
GIT_TERMINAL_PROMPT=0 git push -q --force origin "$C:refs/heads/proxy-lists-probe"
echo "$C"
