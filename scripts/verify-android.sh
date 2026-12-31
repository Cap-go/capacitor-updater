#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../android"
./gradlew clean build test

# Exercise the default sync configuration without changing the caller's settings.
backup="$(mktemp "${TMPDIR:-/tmp}/capgo-gradle.XXXXXX")"
cp -p gradle.properties "$backup"
trap 'mv -f "$backup" gradle.properties' EXIT
CAPACITOR_PLATFORM_NAME=android CAPACITOR_CONFIG='{}' node ../scripts/configure-dependencies.mjs
# Capacitor 5 skips sync hooks and always includes gestures.
major=$(node -p 'parseInt(require("../package.json").version, 10)')
expected=false
if (( major <= 5 )); then
  expected=true
fi
grep -Fxq "capgoUpdater.shakeMenu.include=$expected" gradle.properties
./gradlew testDebugUnitTest --tests ee.forgr.capacitor_updater.CapacitorUpdaterUnitTest.shakeSettersResolveAndReportOnlyCompiledGestures
