#!/usr/bin/env bash
# Random runs of the real classes (fuzz/Fuzz.java says what they do and which rules must hold).
# Usage: tools/rotation-sim/fuzz.sh <path to the fork's ProxyRotationController.java> <first seed> [<last seed>]
# One seed alone prints its whole log. All clocks are the simulated one here: a copy of the sources is changed for that.
set -euo pipefail
# Every run loads its classes anew. Without limits ten thousand of them, next to other work, froze a server with 4 GB.
JAVA_MEM="${JAVA_MEM:--Xmx400m -XX:MaxMetaspaceSize=300m}"
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="${ROOT:-$(cd "$HERE/../.." && pwd)}"
PRC="${1:?path to the fork\'s ProxyRotationController.java}"; FROM="${2:?first seed}"; TO="${3:-$FROM}"
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/src" "$OUT/classes"
cp -r "$HERE/src/." "$OUT/src/"; cp "$HERE"/fuzz/*.java "$OUT/src/"
cp "$ROOT"/core/src/main/java/org/telegram/utils/proxy/lists/*.java "$ROOT"/android/TMessagesProj/src/main/java/org/telegram/messenger/*.java "$ROOT"/android/TMessagesProj/src/main/java/org/telegram/utils/proxy/*.java "$OUT/"
cp "$PRC" "$OUT/ProxyRotationController.java"
find "$OUT" -name '*.java' ! -name AndroidUtilities.java -exec sed -i 's/System\.currentTimeMillis()/org.telegram.messenger.AndroidUtilities.wall()/g; s/System\.nanoTime()/org.telegram.messenger.AndroidUtilities.nanos()/g; s/Thread\.sleep(/org.telegram.messenger.AndroidUtilities.sleep(/g' {} +
javac -nowarn -encoding UTF-8 -d "$OUT/classes" $(find "$OUT" -name '*.java') > "$OUT/javac.txt" 2>&1 || { grep -v '^Note' "$OUT/javac.txt" >&2; exit 1; }
if [ "$FROM" = "$TO" ]; then java $JAVA_MEM --add-opens java.base/java.net=ALL-UNNAMED -cp "$OUT/classes" FuzzRunner "$OUT/classes" "$FROM" "$TO"
else SIM_QUIET=1 java $JAVA_MEM --add-opens java.base/java.net=ALL-UNNAMED -cp "$OUT/classes" FuzzRunner "$OUT/classes" "$FROM" "$TO"; fi
