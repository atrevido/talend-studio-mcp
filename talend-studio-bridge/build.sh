#!/bin/sh
set -e
STUDIO=${STUDIO:-/Applications/TalendStudio-8/studio}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/build/classes"

JAVAC=${JAVAC:-}
if [ -z "$JAVAC" ]; then
  for candidate in "$STUDIO"/../zulu*/Contents/Home/bin/javac "$JAVA_HOME/bin/javac"; do
    if [ -x "$candidate" ]; then JAVAC="$candidate"; break; fi
  done
fi
if [ -z "$JAVAC" ]; then
  echo "no javac 21 found: set JAVAC or JAVA_HOME" >&2
  exit 1
fi
JAR="$(dirname "$JAVAC")/jar"
VERSION=$(sed -n 's/^Bundle-Version: //p' "$HERE/META-INF/MANIFEST.MF" | tr -d '\r')
OUTJAR="$HERE/build/dev.talend.mcp_$VERSION.jar"

rm -rf "$HERE/build"
mkdir -p "$OUT"

CP=$(ls "$STUDIO"/plugins/*.jar | tr '\n' ':')
"$JAVAC" -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT" $(find "$HERE/src" -name '*.java')

mkdir -p "$HERE/build/jar"
cp -R "$OUT/." "$HERE/build/jar/"
(cd "$HERE/build/jar" && "$JAR" cfm "$OUTJAR" "$HERE/META-INF/MANIFEST.MF" .)

echo "built $OUTJAR"
