#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../android"
./gradlew clean build test

# Exercise the default sync configuration without changing the caller's settings.
backup="$(mktemp "${TMPDIR:-/tmp}/capgo-gradle.XXXXXX")"
cp -p gradle.properties "$backup"
trap 'mv -f "$backup" gradle.properties' EXIT
CAPACITOR_PLATFORM_NAME=android CAPACITOR_CONFIG='{}' node ../scripts/configure-dependencies.mjs
grep -qx 'capgoUpdater\.shakeMenu\.include=false' gradle.properties
./gradlew testDebugUnitTest --tests ee.forgr.capacitor_updater.CapacitorUpdaterUnitTest.shakeSettersRespectCompiledGestureSupport
