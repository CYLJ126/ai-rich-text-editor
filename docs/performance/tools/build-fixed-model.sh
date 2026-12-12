#!/bin/sh
set -eu
repo=$(git rev-parse --show-toplevel)
private="$repo/docs/performance/.local"
jar="${ARTE_PERF_JAR:-$repo/backend/arte-app/target/arte-app-boot.jar}"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT HUP INT TERM
mkdir -p "$private/fixed-model"
unzip -q "$jar" 'BOOT-INF/lib/*' 'BOOT-INF/classes/*' -d "$temp"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -proc:none --release 21 -cp "$temp/BOOT-INF/lib/*:$temp/BOOT-INF/classes" \
  -d "$private/fixed-model" "$repo/docs/performance/fixtures/FixedModel.java" "$repo/docs/performance/fixtures/LocalHttpModel.java"
