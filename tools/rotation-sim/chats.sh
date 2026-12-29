#!/usr/bin/env bash
# The pages of the list of chats where connections are cut (chats/SimChats.java says how; REVIEW R236): the app's ChatPages and PageSize.
# Usage: tools/rotation-sim/chats.sh [<seeds per line, default 40> [<bytes of a chat, default 480>]]
#        tools/rotation-sim/chats.sh 1 <bytes of a chat> one <KB> <seed> [tgnet]: the whole course of one of them
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="${ROOT:-$(cd "$HERE/../.." && pwd)}"
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
javac -nowarn -encoding UTF-8 -d "$OUT" -sourcepath "$HERE/chats:$HERE/src:$ROOT/core/src/main/java:$ROOT/android/TMessagesProj/src/main/java" \
  "$HERE"/chats/*.java "$ROOT/android/TMessagesProj/src/main/java/org/telegram/utils/network/ChatPages.java" 2>&1 | grep -v '^Note' >&2 || true
SIM_QUIET=1 java -Xmx300m -cp "$OUT" org.telegram.messenger.SimChats "${1:-40}" "${2:-480}" "${@:3}"
