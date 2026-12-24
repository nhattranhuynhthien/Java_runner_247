#!/bin/bash
# Compile GameBridgeAgent.java to Java 8 bytecode and refresh both bridge.jar copies.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

if [ -n "${JAVA_HOME:-}" ]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

mkdir "$OUT/classes"
javac --release 8 -encoding UTF-8 -nowarn -d "$OUT/classes" scripts/GameBridgeAgent.java
jar cfm "$OUT/bridge.jar" scripts/MANIFEST.MF -C "$OUT/classes" .
cp "$OUT/bridge.jar" bridge.jar
cp "$OUT/bridge.jar" scripts/bridge.jar
echo "Built bridge.jar and scripts/bridge.jar"
