#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# CI test shards pick a simulator with scripts/ci/select-ios-test-destination.sh
# and pass it in CAPGO_IOS_TEST_DESTINATION. Without it (local runs and the CI
# build-for-testing step), fall back to the first available iPhone from simctl.
destination="${CAPGO_IOS_TEST_DESTINATION:-}"
if [[ -z "$destination" ]]; then
  simulator_id=$(xcrun simctl list devices available | awk -F '[()]' '/iPhone/{print $2; exit}')
  if [[ -z "$simulator_id" ]]; then
    echo "No available iPhone simulator found. Please install one via Xcode." >&2
    exit 1
  fi
  destination="id=$simulator_id"
fi
echo "iOS test destination after ${SECONDS}s: $destination"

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

# Local crypto contract commands need CAPGO_UPDATER_ENCRYPTION compiled in while keeping the repo default stripped.
ENCRYPTION_BACKUP_DIR=""
restore_encryption_config() {
  if [[ -n "$ENCRYPTION_BACKUP_DIR" && -d "$ENCRYPTION_BACKUP_DIR" ]]; then
    cp "$ENCRYPTION_BACKUP_DIR/Package.swift" "$ROOT_DIR/Package.swift"
    cp "$ENCRYPTION_BACKUP_DIR/CapgoCapacitorUpdater.podspec" "$ROOT_DIR/CapgoCapacitorUpdater.podspec"
    cp "$ENCRYPTION_BACKUP_DIR/gradle.properties" "$ROOT_DIR/android/gradle.properties"
    rm -rf "$ENCRYPTION_BACKUP_DIR"
  fi
}
if [[ "${CAPGO_IOS_ENABLE_ENCRYPTION:-0}" == "1" && "$ACTION" != "test-without-building" && -z "${CAPGO_IOS_XCTESTRUN:-}" ]]; then
  ENCRYPTION_BACKUP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-enc.XXXXXX")"
  trap restore_encryption_config EXIT
  cp "$ROOT_DIR/Package.swift" "$ENCRYPTION_BACKUP_DIR/Package.swift"
  cp "$ROOT_DIR/CapgoCapacitorUpdater.podspec" "$ENCRYPTION_BACKUP_DIR/CapgoCapacitorUpdater.podspec"
  cp "$ROOT_DIR/android/gradle.properties" "$ENCRYPTION_BACKUP_DIR/gradle.properties"
  CAPACITOR_CONFIG='{"plugins":{"CapacitorUpdater":{"publicKey":"-----BEGIN PUBLIC KEY-----\nCONTRACT_TEST\n-----END PUBLIC KEY-----"}}}' \
    node "$ROOT_DIR/scripts/configure-dependencies.mjs"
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

# Diagnostic only: the simulator's first boot keeps CI runners saturated for minutes (load average
# 300-500 on 3 cores), longer than a 5 minute shard can wait out, so log the load the tests start under.
if [[ "$ACTION" != "build-for-testing" && -n "${CI:-}" ]]; then
  echo "Load average before xcodebuild: $(sysctl -n vm.loadavg)"
  ps -Ao pcpu=,comm= | sort -rn | head -8 | sed 's/^/Top CPU before xcodebuild: /' || true
fi

xcodebuild "$ACTION" \
  "${BUILD_SELECTION[@]}" \
  -destination "$destination" \
  ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"} \
  "$@"
