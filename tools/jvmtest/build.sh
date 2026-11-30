#!/bin/sh
# Compiles the app's pure-Kotlin DSP + the test harness into a runnable jar.
set -e
cd "$(dirname "$0")"
KC=${KOTLINC:-/home/claude/tools/kotlinc/bin/kotlinc}
$KC ../../app/src/main/java/com/sonarsense/dsp/*.kt *.kt -include-runtime -d harness.jar 2>&1 | grep -v "^warning" || true
