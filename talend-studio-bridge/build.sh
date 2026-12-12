#!/bin/sh
set -e
STUDIO=${STUDIO:-/Applications/TalendStudio-8/studio}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/build/classes"

JAVAC=${JAVAC:-${JAVA_HOME:+$JAVA_HOME/bin/javac}}
if [ -z "$JAVAC" ] || [ ! -x "$JAVAC" ]; then
  echo "set JAVAC to a Java 21 compiler path or JAVA_HOME to a Java 21 JDK" >&2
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
