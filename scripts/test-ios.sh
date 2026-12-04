#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SIMULATOR_ID=$(xcrun simctl list devices available | awk -F '[()]' '/iPhone/{print $2; exit}')

if [[ -z "${SIMULATOR_ID:-}" ]]; then
  echo "No available iPhone simulator found. Please install one via Xcode." >&2
  exit 1
fi

# CAPGO_IOS_TEST_ACTION lets CI split the work: build-for-testing once, then
# test-without-building per shard. Defaults to a plain "test" for local runs.
ACTION="${CAPGO_IOS_TEST_ACTION:-test}"
case "$ACTION" in
  test | build-for-testing | test-without-building) ;;
  *)
    echo "Unsupported CAPGO_IOS_TEST_ACTION: $ACTION" >&2
    exit 1
    ;;
esac

# A shared build artifact can run directly without resolving the package or compiling on each shard.
BUILD_SELECTION=(-scheme CapgoCapacitorUpdater)
if [[ -n "${CAPGO_IOS_XCTESTRUN:-}" ]]; then
  if [[ "$ACTION" != "test-without-building" ]]; then
    echo "CAPGO_IOS_XCTESTRUN requires CAPGO_IOS_TEST_ACTION=test-without-building" >&2
    exit 1
  fi
  if [[ ! -f "$CAPGO_IOS_XCTESTRUN" ]]; then
    echo "iOS test configuration not found: $CAPGO_IOS_XCTESTRUN" >&2
    exit 1
  fi
  XCTESTRUN_PATH="$CAPGO_IOS_XCTESTRUN"
  # CI runs a copy without Xcode's injected Thread Performance Checker: each diagnostic it captured
  # stalled the test process for 10-20s on CI runners and timed out unrelated XCTest waits. The
  # checker never fails a test. Set CAPGO_IOS_KEEP_PERF_CHECKER=1 to keep it.
  if [[ -n "${CI:-}" && "${CAPGO_IOS_KEEP_PERF_CHECKER:-0}" != "1" ]]; then
    # The script finds the .xctestrun under $CAPGO_IOS_DERIVED_DATA/Build/Products itself and prints the copy.
    XCTESTRUN_PATH="$(python3 -I "$ROOT_DIR/scripts/ci/strip-ios-runtime-perf-checker.py")"
    if [[ "$(cd "$(dirname "$XCTESTRUN_PATH")" && pwd -P)/$(basename "$XCTESTRUN_PATH")" != \
      "$(cd "$(dirname "$CAPGO_IOS_XCTESTRUN")" && pwd -P)/$(basename "${CAPGO_IOS_XCTESTRUN%.xctestrun}").ci.xctestrun" ]]; then
      echo "The CI xctestrun copy ($XCTESTRUN_PATH) does not match CAPGO_IOS_XCTESTRUN ($CAPGO_IOS_XCTESTRUN)" >&2
      exit 1
    fi
  fi
  BUILD_SELECTION=(-xctestrun "$XCTESTRUN_PATH")
fi

EXTRA_ARGS=()
# A stable DerivedData path lets CI cache the compiled test bundle between runs.
if [[ -n "${CAPGO_IOS_DERIVED_DATA:-}" ]]; then
  EXTRA_ARGS+=(-derivedDataPath "$CAPGO_IOS_DERIVED_DATA")
fi
# Post-test diagnostics collection only adds idle time in CI, so skip it.
if [[ "$ACTION" != "build-for-testing" && -n "${CI:-}" ]]; then
  EXTRA_ARGS+=(-collect-test-diagnostics never)
fi

# Parallel testing clones the simulator once per worker, and on 3-core CI
# runners the clone and boot cost (about 70s) outweighs the test time it saves
# for small shards. CI keeps CAPGO_IOS_PARALLEL_TESTING at 0 so shards run
# serially and stay under the 5 minute job cap.
if [[ "$ACTION" != "build-for-testing" && -n "${CI:-}" && "${CAPGO_IOS_PARALLEL_TESTING:-0}" != "1" ]]; then
  EXTRA_ARGS+=(-parallel-testing-enabled NO)
fi

# InstallPerfTests is a timing benchmark (about 80s on CI runners), not a
# correctness gate, and it pushes the native test shard past its 5 minute cap.
# CI skips it by default; set CAPGO_IOS_RUN_PERF=1 to run it anyway.
if [[ "$ACTION" != "build-for-testing" && -n "${CI:-}" && "${CAPGO_IOS_RUN_PERF:-0}" != "1" ]]; then
  EXTRA_ARGS+=(-skip-testing:CapacitorUpdaterPluginTests/InstallPerfTests)
fi

# On CI, boot the simulator and wait until it reports boot finished (data migration included) before
# xcodebuild starts the tests. Otherwise xcodebuild boots it and starts the shard right away, so the
# tests share the 3-core runner with the simulator's first-boot work. The wait is bounded.
wait_for_simulator_boot() {
  local started=$SECONDS
  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true
  xcrun simctl bootstatus "$SIMULATOR_ID" -b >/dev/null 2>&1 &
  local status_pid=$!
  local limit="${CAPGO_IOS_BOOT_WAIT_SECONDS:-180}"
  while kill -0 "$status_pid" 2>/dev/null; do
    if (( SECONDS - started >= limit )); then
      kill "$status_pid" 2>/dev/null || true
      echo "Simulator $SIMULATOR_ID did not finish booting within ${limit}s; xcodebuild will continue the boot" >&2
      return 0
    fi
    sleep 1
  done
  wait "$status_pid" || echo "simctl bootstatus failed for $SIMULATOR_ID; xcodebuild will continue the boot" >&2
  echo "Simulator $SIMULATOR_ID booted in $((SECONDS - started))s (load average: $(sysctl -n vm.loadavg))"
}

# bootstatus returns while the simulator's first-boot services still saturate the runner (load average
# about 300 on 3 cores in CI logs), which stalled the test process and timed out unrelated XCTest waits.
# Wait, bounded, until the CPU is mostly idle for two consecutive samples before starting the tests.
cpu_idle_percent() {
  # The first top sample covers the time since boot; the second covers the last second.
  top -l 2 -s 1 -n 0 2>/dev/null | awk '/CPU usage/ { idle = $(NF - 1) } END { sub(/%/, "", idle); printf "%d", idle + 0 }'
}

wait_for_runner_to_settle() {
  local started=$SECONDS
  local limit="${CAPGO_IOS_SETTLE_SECONDS:-45}"
  local threshold="${CAPGO_IOS_SETTLE_IDLE_PERCENT:-60}"
  local calm=0 idle=0
  while (( SECONDS - started < limit )); do
    idle="$(cpu_idle_percent)"
    if (( idle >= threshold )); then
      calm=$((calm + 1))
      if (( calm >= 2 )); then
        echo "Runner settled in $((SECONDS - started))s (CPU idle ${idle}%, load average: $(sysctl -n vm.loadavg))"
        return 0
      fi
    else
      calm=0
    fi
  done
  echo "Runner still busy after ${limit}s (CPU idle ${idle}%, load average: $(sysctl -n vm.loadavg)); starting the tests anyway"
}

if [[ "$ACTION" != "build-for-testing" && -n "${CI:-}" ]]; then
  wait_for_simulator_boot
  wait_for_runner_to_settle
fi

xcodebuild "$ACTION" \
  "${BUILD_SELECTION[@]}" \
  -destination "id=${SIMULATOR_ID}" \
  ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"} \
  "$@"
