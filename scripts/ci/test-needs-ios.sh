#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

check() {
  local expected=$1 actual
  shift
  if [[ $# -eq 0 ]]; then actual=$(bash needs-ios.sh </dev/null); else actual=$(printf '%s\0' "$@" | bash needs-ios.sh); fi
  if [[ "$actual" != "$expected" ]]; then
    echo "needs-ios: expected $expected, got $actual for: $*" >&2
    exit 1
  fi
}

check false android/src/main/java/ee/forgr/capacitor_updater/CapgoUpdater.java
check false android/build.gradle README.md BACKPORT_CONFLICT.md
check false $'android/src/a name\nwith a line break.java'

check true
check true android/gradle.properties
check true android/build.gradle ios/Sources/CapacitorUpdaterPlugin/CapgoUpdater.swift
check true ios/README.md
check true example-app/android/variables.gradle
check true Package.swift
check true package.json README.md
check true src/history.ts
check true native-contract-tests/fixture.json
check true .github/workflows/test.yml
check true scripts/ci/needs-ios.sh
check true androidx/file.java

echo "needs-ios checks passed"
