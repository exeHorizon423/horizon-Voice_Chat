#!/usr/bin/env bash
# Compile the pure-Java core and run its tests. Needs only a JDK (21 or newer). No network.
set -euo pipefail
cd "$(dirname "$0")"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
javac -Xlint:all -d "$out" $(find core/src -name '*.java')
java -cp "$out" dev.horizonvoice.core.TestMain
