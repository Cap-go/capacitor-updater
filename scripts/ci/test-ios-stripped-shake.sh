#!/usr/bin/env bash
set -euo pipefail

# The simulator shards enable all features. Exercise the checked-in defaults
# once in the standalone macOS wiring job without booting another simulator.
if [[ "${GITHUB_JOB:-}" == check_wiring && "${RUNNER_OS:-}" == macOS ]]; then
  xcodebuild test -scheme CapgoCapacitorUpdater \
    -destination "platform=macOS,variant=Mac Catalyst,arch=$(uname -m)" \
    -derivedDataPath "$RUNNER_TEMP/ios-stripped-shake" \
    -only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testStrippedBuildDisabledFeatureCompatibilityStubs
fi
