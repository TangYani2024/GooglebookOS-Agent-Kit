#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_MIN_SDK:-/opt/android-min-sdk}"
ANDROID_JAR="$SDK/android.jar"
D8="$SDK/bt/d8"
BUILD="$DIR/build"

rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex"

javac -source 11 -target 11 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  "$DIR/src/org/gbos/pilot/workspace/PilotWorkspaceDaemon.java"

"$D8" --min-api 30 --lib "$ANDROID_JAR" --output "$BUILD/dex" "$BUILD"/classes/org/gbos/pilot/workspace/*.class
cp "$BUILD/dex/classes.dex" "$DIR/workspace.dex"
ls -lh "$DIR/workspace.dex"
