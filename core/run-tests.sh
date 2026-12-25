#!/usr/bin/env bash
# Builds the pure-Java core and runs its JUnit 4 tests. Needs only a JDK (17+). Nothing here touches Android.
# The jars (JUnit 4.13.2 = the version Telegram-Android uses, Hamcrest 1.3) are downloaded once from Maven Central
# and checked against Maven Central's published SHA-1 before use.
set -euo pipefail
cd "$(dirname "$0")"

LIB=.lib
mkdir -p "$LIB"
fetch() { # path sha1
  local f="$LIB/$(basename "$1")"
  if [ ! -f "$f" ]; then curl -sfL --max-time 120 "https://repo1.maven.org/maven2/$1" -o "$f"; fi
  local got; got=$(sha1sum "$f" | cut -c1-40)
  if [ "$got" != "$2" ]; then echo "checksum mismatch for $f: $got" >&2; rm -f "$f"; exit 2; fi
}
fetch junit/junit/4.13.2/junit-4.13.2.jar 8ac9e16d933b6fb43bc7f576336b8f4d7eb5ba12
fetch org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar 42a25dc3219429f0e5d060061f71acb49bf010a0
CP="$LIB/junit-4.13.2.jar:$LIB/hamcrest-core-1.3.jar"

# Android API guard: the code ships in an app with minSdk 23. Refuse APIs that need a newer API level
# or are not on Android at all (the build is JDK-based, so this check stands in for Android lint).
# Comment lines (starting with * or //) are ignored, so documentation may name the APIs it avoids.
GUARD=$(grep -rnE 'java\.util\.Base64|java\.time\.|\.stream\(|Optional<|String\.join\(|\.forEach\(|getOrDefault\(|computeIfAbsent\(|putIfAbsent\(|removeIf\(|\brecord\b|import android\.' src/main/java \
        | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(\*|//|/\*)' || true)
if [ -n "$GUARD" ]; then
  echo "$GUARD"; echo "API guard: the lines above use APIs not allowed in this package" >&2; exit 3
fi

rm -rf build && mkdir -p build/main build/test
javac -encoding UTF-8 -Xlint:all -Werror --release 17 -d build/main $(find src/main/java -name '*.java')
javac -encoding UTF-8 -Xlint:all,-serial --release 17 -cp "build/main:$CP" -d build/test $(find src/test/java -name '*.java')
TESTS=$(cd src/test/java && find . -name '*Test.java' | sed 's|^\./||; s|\.java$||; s|/|.|g' | sort)
EXAMPLES="${EXAMPLES_DIR:-$(cd .. && pwd)/examples}"
if [ ! -f "$EXAMPLES/curated-fast.example.txt" ]; then echo "examples not found at $EXAMPLES (set EXAMPLES_DIR)" >&2; exit 4; fi
java -Dexamples.dir="$EXAMPLES" -cp "build/main:build/test:$CP" org.junit.runner.JUnitCore $TESTS
