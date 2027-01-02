#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

select_test_simulator() (
  # Avoid the Xcode first-launch shim on cold stripped-upgrade and compiled shard runners.
  # Scope the discovery wrapper and its environment to this subshell.
  if [[ "${GITHUB_ACTIONS:-}" == true && ( "${CAPGO_IOS_STRIPPED:-0}" == 1 || -n "${CAPGO_IOS_XCTESTRUN:-}" ) &&
        "$(command -v xcrun)" == /usr/bin/xcrun ]]; then
    # shellcheck source=scripts/maestro/ios-maestro-env.sh
    source "$ROOT_DIR/scripts/maestro/ios-maestro-env.sh"
    trap 'rm -rf "$IOS_MAESTRO_BIN_DIR"' EXIT
    export PATH="$IOS_MAESTRO_BIN_DIR:$PATH"
  fi
  if [[ "${CAPGO_IOS_STRIPPED:-0}" == 1 && -n "${CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME:-}" ]]; then
    CAPGO_MAESTRO_IOS_FIRST_IPHONE=1 bash "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh"
  elif [[ "${GITHUB_ACTIONS:-}" == true && -n "${CAPGO_IOS_XCTESTRUN:-}" ]]; then
    # Keep the first available iPhone runtime, but reduce framebuffer work
    # during boot and test finalization on the compiled test shards.
    CAPGO_MAESTRO_IOS_FIRST_IPHONE=1 CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME='' \
      bash "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh"
  else
    xcrun simctl list devices available | awk -F '[()]' '/iPhone/ && !found {print $2; found=1}'
  fi
)

discovery_start="$SECONDS"
SIMULATOR_ID=$(select_test_simulator)
echo "iOS simulator discovery took $((SECONDS - discovery_start))s"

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

# CI shards can run the producer's compiled tests without resolving SwiftPM again.
BUILD_SELECTION=(-scheme CapgoCapacitorUpdater)
if [[ -n "${CAPGO_IOS_XCTESTRUN:-}" ]]; then
  if [[ "$ACTION" != "test-without-building" || ! -f "$CAPGO_IOS_XCTESTRUN" ]]; then
    echo "CAPGO_IOS_XCTESTRUN requires test-without-building and an existing manifest" >&2
    exit 1
  fi
  BUILD_SELECTION=(-xctestrun "$CAPGO_IOS_XCTESTRUN")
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

# Local runs exercise all feature tests by default. CI configures its own build
# before sharding. Preserve the developer's exact manifest and podspec.
if [[ "$ACTION" == "test" ]]; then
  backup="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-features.XXXXXX")"
  restore_features() {
    for file in Package.swift CapgoCapacitorUpdater.podspec; do
      if [[ -f "$backup/$file" ]]; then
        mv -f "$backup/$file" "$file"
      fi
    done
    rmdir "$backup"
  }
  if ! cp -p Package.swift CapgoCapacitorUpdater.podspec "$backup/"; then
    rm -rf "$backup"
    exit 1
  fi
  trap restore_features EXIT
  config='{"plugins":{"CapacitorUpdater":{"allowPreview":true,"allowModifyUrl":true,"allowModifyAppId":true,"autoSplashscreen":true,"publicKey":"-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----"}}}'
  if [[ "${CAPGO_IOS_STRIPPED:-0}" == "1" ]]; then
    config='{"plugins":{"CapacitorUpdater":{"stripShakeMenu":true}}}'
  fi
  CAPACITOR_PLATFORM_NAME=ios CAPACITOR_CONFIG="$config" node scripts/configure-dependencies.mjs
fi

# A shard that selects a listed class also runs its companion classes.
for arg in "$@"; do
  while read -r listed companion; do
    if [[ "$arg" == "-only-testing:CapacitorUpdaterPluginTests/$listed" ]]; then
      EXTRA_ARGS+=("-only-testing:CapacitorUpdaterPluginTests/$companion")
    fi
  done < <(grep -v '^#' scripts/ci/ios-companion-test-classes.txt)
done

xcodebuild "$ACTION" \
  "${BUILD_SELECTION[@]}" \
  -destination "id=${SIMULATOR_ID}" \
  ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"} \
  "$@"
