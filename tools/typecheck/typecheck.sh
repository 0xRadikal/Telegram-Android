#!/usr/bin/env bash
# Type-checks changed Java files of the fork against the exact javac classpath of a CI build (ci/export-classpath.gradle,
# artifact javac-classpath-*). javac reads the sources given here instead of the build's copies of those classes.
# Usage: tools/typecheck/typecheck.sh <classpath dir (holds telegram-classes.jar, jars/)> <fork dir> [base commit]
# After an error javac would stop before it looks for variables that lambdas may not use, missing returns and so on: it goes on here.
#   base commit: the build's commit; every .java changed since it (and every new .java) is checked. Default HEAD.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
CPD="${1:?classpath dir}"; FORK="${2:?fork dir}"; BASE="${3:-HEAD}"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
cd "$FORK"
mapfile -t FILES < <( { git diff --name-only "$BASE" -- 'TMessagesProj/src/main/java/*.java'; git ls-files --others --exclude-standard -- 'TMessagesProj/src/main/java/*.java'; } | sort -u | while read -r f; do [ -f "$f" ] && echo "$FORK/$f"; done )
[ "${#FILES[@]}" -gt 0 ] || { echo "no changed .java files since $BASE"; exit 0; }
printf 'checking %d files:\n' "${#FILES[@]}"; printf '  %s\n' "${FILES[@]#$FORK/}"
java "$HERE/GenR.java" "$CPD/jars/3-R.jar" "$FORK/TMessagesProj/src/main/res/values/strings.xml" "$WORK/gen"
nice -n 10 javac -J-Xmx700m -proc:none -encoding UTF-8 -source 17 -target 17 -Xmaxerrs 200 -nowarn -XDshould-stop.ifError=FLOW \
  -d "$WORK/out" -cp "$CPD/telegram-classes.jar:$CPD/jars/*" "$WORK/gen/org/telegram/messenger/R.java" "${FILES[@]}"
echo "typecheck OK"
