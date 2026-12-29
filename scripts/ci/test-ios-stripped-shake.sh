#!/usr/bin/env bash
set -euo pipefail

# The simulator shards enable all features. Exercise the checked-in defaults
# once in the standalone macOS wiring job without booting another simulator.
if [[ "${GITHUB_JOB:-}" != check_wiring || "${RUNNER_OS:-}" != macOS ]]; then
  echo "Skipping stripped shake test: runs only in the macOS check_wiring job."
  exit 0
fi

# Capacitor 8 and older ship prebuilt Swift packages without a Mac Catalyst slice.
capacitor_major="$(node -p "require('./package.json').peerDependencies['@capacitor/core'].match(/\d+/)[0]")"
if ((capacitor_major < 9)); then
  echo "Skipping stripped shake test: Capacitor $capacitor_major has no Mac Catalyst support."
  exit 0
fi

test_name=testStrippedBuildDisabledFeatureCompatibilityStubs
log="$RUNNER_TEMP/ios-stripped-shake.log"
xcodebuild test -scheme CapgoCapacitorUpdater \
  -destination "platform=macOS,variant=Mac Catalyst,arch=$(uname -m)" \
  -derivedDataPath "$RUNNER_TEMP/ios-stripped-shake" \
  -only-testing:"CapacitorUpdaterPluginTests/CapacitorUpdaterTests/$test_name" 2>&1 | tee "$log"

# xcodebuild succeeds even when -only-testing matches nothing.
if ! grep -Fq "Test Case '-[CapacitorUpdaterPluginTests.CapacitorUpdaterTests $test_name]' passed" "$log" ||
  ! grep -Eq 'Executed 1 test, with 0 failures' "$log"; then
  echo "error: expected $test_name to run and pass exactly once." >&2
  exit 1
fi
