#!/usr/bin/env bash
# Starts booting the iPhone simulator that scripts/test-ios.sh will use, without waiting for it.
# CoreSimulatorService start-up and the simulator boot then overlap with the remaining job set-up
# (artifact download, caches, Bun) instead of eating into the 5 minute iOS test job cap.
set -euo pipefail

SIMULATOR_ID=$(xcrun simctl list devices available | awk -F '[()]' '/iPhone/{print $2; exit}')
if [[ -z "${SIMULATOR_ID:-}" ]]; then
  echo "No available iPhone simulator found; scripts/test-ios.sh will report it." >&2
  exit 0
fi

echo "Pre-booting simulator ${SIMULATOR_ID}"
if [[ -n "${GITHUB_ENV:-}" ]]; then
  echo "CAPGO_IOS_SIMULATOR_ID=${SIMULATOR_ID}" >> "$GITHUB_ENV"
fi
# xcodebuild waits for a simulator that is still booting, so a failed or slow boot here only loses the head start.
nohup xcrun simctl boot "$SIMULATOR_ID" > /dev/null 2>&1 &
