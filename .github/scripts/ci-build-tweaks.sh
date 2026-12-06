#!/usr/bin/env bash
# CI-only build tweaks for the fork's GitHub Actions runs (never committed into app sources):
#   1) restrict native ABIs (default arm64-v8a) so a cold build fits the runner's time budget;
#   2) route native compiles through ccache so later builds reuse objects.
# Checks every precondition BEFORE changing anything, so a wrong or repeated run fails cleanly.
set -euo pipefail
ABIS="${1:-arm64-v8a}"
LIB=TMessagesProj/build.gradle
APP=TMessagesProj_App/build.gradle
count() { grep -c -- "$1" "$2" || true; }

MIN=$(count '^        minSdk 23$' "$LIB")
ABI4=$(count 'abiFilters "armeabi-v7a", "arm64-v8a", "x86", "x86_64"' "$APP")
CMAKE=$(count "arguments '-DANDROID_STL=c++_static', '-DANDROID_PLATFORM=android-23'" "$LIB")
DONE=$(count 'CMAKE_C_COMPILER_LAUNCHER=ccache' "$LIB")

if [ "$DONE" != 0 ]; then echo "tweaks already applied to $LIB" >&2; exit 2; fi
[ "$CMAKE" = 1 ] || { echo "expected 1 cmake arguments line in $LIB, found $CMAKE (upstream changed?)" >&2; exit 1; }
if [ "$ABIS" != "all" ]; then
  [ "$MIN" = 1 ]  || { echo "expected 1 'minSdk 23' line in $LIB, found $MIN" >&2; exit 1; }
  [ "$ABI4" = 2 ] || { echo "expected 2 four-ABI abiFilters lines in $APP, found $ABI4" >&2; exit 1; }
  sed -i "s/^        minSdk 23$/        minSdk 23\n        ndk { abiFilters '$ABIS' }/" "$LIB"
  sed -i "s/abiFilters \"armeabi-v7a\", \"arm64-v8a\", \"x86\", \"x86_64\"/abiFilters \"$ABIS\"/" "$APP"
fi
sed -i "s/arguments '-DANDROID_STL=c++_static', '-DANDROID_PLATFORM=android-23'/arguments '-DANDROID_STL=c++_static', '-DANDROID_PLATFORM=android-23', '-DCMAKE_C_COMPILER_LAUNCHER=ccache', '-DCMAKE_CXX_COMPILER_LAUNCHER=ccache'/" "$LIB"
echo "CI tweaks applied (ABIs: $ABIS, ccache launcher on)"
