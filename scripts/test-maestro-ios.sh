#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MAESTRO_WORKSPACE_CONFIG="$ROOT_DIR/.maestro/config.yaml"
# shellcheck source=scripts/maestro/start-fake-server.sh
source "$ROOT_DIR/scripts/maestro/start-fake-server.sh"
# shellcheck source=scripts/maestro/maestro-cli-pass.sh
source "$ROOT_DIR/scripts/maestro/maestro-cli-pass.sh"
source "$ROOT_DIR/scripts/maestro/runner-attempt-cleanup.sh"
EXAMPLE_DIR="$ROOT_DIR/example-app"
RESULTS_DIR="${CAPGO_MAESTRO_RESULTS_DIR:-$ROOT_DIR/maestro-results-ios}"
SERVER_LOG_PATH="$RESULTS_DIR/fake-capgo-server-ios-smoke.log"
SKIP_BUILD="${CAPGO_MAESTRO_SKIP_BUILD:-0}"
SKIP_BUNDLE_BUILD="${CAPGO_MAESTRO_SKIP_BUNDLE_BUILD:-0}"
RUN_NATIVE_RESET="${CAPGO_MAESTRO_RUN_NATIVE_RESET:-0}"
CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE="${CAPGO_MAESTRO_CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE:-0}"
ASSUME_CLEAN_INSTALL="${CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL:-0}"
SCENARIO_ID="${CAPGO_MAESTRO_SMOKE_SCENARIO:-manual-zip}"
FLOW_PATH="$ROOT_DIR/.maestro/ios/example-app-smoke.yaml"
if [[ "$SCENARIO_ID" == "manual-zip-config-guards" ]]; then
  FLOW_PATH="$ROOT_DIR/.maestro/ios/example-app-smoke-config-guards.yaml"
elif [[ "$SCENARIO_ID" == "manual-zip-no-persist" ]]; then
  FLOW_PATH="$ROOT_DIR/.maestro/ios/example-app-smoke-no-persist.yaml"
fi
ARTIFACT_DIR="$ROOT_DIR/.maestro-artifacts"
HOST_SERVER_PORT="${CAPGO_MAESTRO_PORT:-3192}"
HOST_SERVER_URL="${CAPGO_MAESTRO_HOST_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
DEVICE_SERVER_URL="${CAPGO_MAESTRO_DEVICE_BASE_URL:-${HOST_SERVER_URL}}"
SIMULATOR_BOOT_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOT_TIMEOUT_SECONDS:-300}"
MAESTRO_TIMEOUT_SECONDS="${CAPGO_MAESTRO_TIMEOUT_SECONDS:-600}"
NATIVE_RESET_TIMEOUT_SECONDS="${CAPGO_MAESTRO_NATIVE_RESET_TIMEOUT_SECONDS:-600}"
APP_ID="app.capgo.updater"
SERVER_PID=""
export MAESTRO_DRIVER_STARTUP_TIMEOUT="${MAESTRO_DRIVER_STARTUP_TIMEOUT:-600000}"
export MAESTRO_CLI_NO_ANALYTICS="${MAESTRO_CLI_NO_ANALYTICS:-1}"
# Maestro probes the Android SDK on every run, even with `-p ios`: it starts avdmanager several
# times through ANDROID_HOME and friends, which costs tens of seconds per call on CI runners.
# These iOS-only scripts never need the Android SDK, so hide it.
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID
MAESTRO_TEST_RETRIES="${CAPGO_MAESTRO_TEST_RETRIES:-3}"
FLOW_RETRY_PATTERN="iOS driver not ready in time|Failed to connect to /127\\.0\\.0\\.1:[0-9]+|Connection refused|Broken pipe|Request for viewHierarchy failed, because of unknown reason|XCTestDriver request failed\\. Status code: 500, path: viewHierarchy|Application .* is not running|Detected app crash|App crashed or stopped|smoke-sequence:success.*is visible|failed to terminate dev\\.mobile\\.maestro-driver-iosUITests\\.xctrunner|found nothing to terminate|Assertion is false: \"@capgo/capacitor-updater\" is visible|Assertion is false: \".*Harness: ready.*\" is visible|Assertion is false: \".*persisted:success.*\" is visible"
export CAPGO_MAESTRO_DEVICE_BASE_URL="$DEVICE_SERVER_URL"

default_simulator_id() {
  "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh"
}

default_app_path() {
  if [[ -n "${DERIVED_DATA_PATH:-}" ]]; then
    printf '%s\n' "$DERIVED_DATA_PATH/Build/Products/Debug-iphonesimulator/App.app"
    return 0
  fi

  ls -td "$HOME"/Library/Developer/Xcode/DerivedData/*/Build/Products/Debug-iphonesimulator/App.app 2>/dev/null | head -n 1 || true
}

if [[ -n "${CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH:-}" ]]; then
  DERIVED_DATA_PATH="$CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH"
elif [[ "$SKIP_BUILD" != "1" ]]; then
  DERIVED_DATA_PATH="$(mktemp -d "${TMPDIR:-/tmp}/capgo-maestro-ios-derived-data.XXXXXX")"
else
  DERIVED_DATA_PATH=""
fi

SIMULATOR_ID="${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-$(default_simulator_id)}"
APP_PATH="${CAPGO_MAESTRO_IOS_APP_PATH:-$(default_app_path)}"

maestro_runtime_js() {
  if command -v bun >/dev/null 2>&1 && [[ "${CAPGO_MAESTRO_PREFER_BUN_JS:-0}" == "1" ]]; then
    bun "$@"
    return
  fi
  node "$@"
}

# Release runner-owned resources on exit while retaining attempt reports and
# caller-supplied build products for later inspection or reuse.
cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    kill "$SERVER_PID" >/dev/null 2>&1 || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi

  if [[ -z "${CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH:-}" && -d "$DERIVED_DATA_PATH" ]]; then
    rm -rf "$DERIVED_DATA_PATH"
  fi

  return 0
}

trap cleanup EXIT

run_with_timeout() {
  local timeout_seconds="$1"
  shift

  python3 - "$timeout_seconds" "$@" <<'PY'
import subprocess
import sys

timeout_seconds = int(sys.argv[1])
command = sys.argv[2:]

try:
    completed = subprocess.run(command, timeout=timeout_seconds)
except subprocess.TimeoutExpired:
    sys.exit(124)

sys.exit(completed.returncode)
PY
  return $?
}

run_cleanup_command() {
  local timeout_seconds="$1"
  shift

  set +e
  run_with_timeout "$timeout_seconds" "$@" >/dev/null 2>&1
  local status=$?
  set -e

  if [[ $status -eq 124 ]]; then
    echo "Timed out after ${timeout_seconds}s while cleaning up: $*" >&2
  fi

  return 0
}
maestro_xcodebuild_pids() {
  local driver_pattern="maestro-driver-iosUITests"

  ps ax -o pid= -o command= |
    awk -v driver="$driver_pattern" '
      $0 ~ /xcodebuild/ && index($0, driver) > 0 && $0 !~ /awk/ {
        print $1
      }
    '
}

terminate_maestro_xcodebuild() {
  local pid=""

  while IFS= read -r pid; do
    [[ -z "$pid" ]] && continue
    run_cleanup_command 5 kill "$pid"
  done < <(maestro_xcodebuild_pids)
}

install_example_app() {
  local started="$SECONDS"

  if [[ "$ASSUME_CLEAN_INSTALL" == "1" ]]; then
    echo "Installing iOS app without pre-uninstall on clean simulator."
  else
    run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID"
    run_cleanup_command 20 xcrun simctl uninstall "$SIMULATOR_ID" "$APP_ID"
  fi

  xcrun simctl install "$SIMULATOR_ID" "$APP_PATH"
  echo "Installed iOS app in $((SECONDS - started))s."
  ASSUME_CLEAN_INSTALL=0
}

# In CI the bootstrap may still be starting the Maestro driver when this script begins: the app install
# and fault setup do not need it, so wait for it only right before the first Maestro command.
await_ios_bootstrap_driver() {
  if [[ "${CAPGO_MAESTRO_IOS_DRIVER_PENDING:-0}" == "1" ]]; then
    "$ROOT_DIR/scripts/maestro/ios-ci-bootstrap.sh" wait "${CAPGO_MAESTRO_IOS_DRIVER_WAIT_SECONDS:-300}" || return 1
    CAPGO_MAESTRO_IOS_DRIVER_PENDING=0
  fi
}

reset_ios_maestro_driver() {
  run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests.xctrunner
  run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests
  run_cleanup_command 5 pkill -f 'maestro-driver-iosUITests'
  terminate_maestro_xcodebuild
}

wait_for_server() {
  for _ in $(seq 1 30); do
    if curl --silent --fail "$HOST_SERVER_URL/health" >/dev/null; then
      return 0
    fi
    sleep 1
  done

  echo "Fake Capgo server did not start in time." >&2
  return 1
}

assert_fake_server_process_alive() {
  if [[ -z "$SERVER_PID" ]] || ! kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    echo "Fake Capgo server process exited before readiness completed." >&2
    wait "$SERVER_PID" 2>/dev/null || true
    return 1
  fi

  return 0
}

start_fake_server() {
  mkdir -p "$RESULTS_DIR"
  start_fake_capgo_server "$SERVER_LOG_PATH"

  wait_for_server
  sleep 1
  assert_fake_server_process_alive
}

assert_prebuilt_maestro_assets() {
  if [[ -d "$ROOT_DIR/dist" && -d "$ARTIFACT_DIR/bundles" && -d "$ARTIFACT_DIR/manifest" ]]; then
    return 0
  fi

  echo "Prebuilt dist/ and .maestro-artifacts/ assets are required when CAPGO_MAESTRO_SKIP_BUILD=1 or CAPGO_MAESTRO_SKIP_BUNDLE_BUILD=1." >&2
  exit 1
}

reset_fake_server() {
  curl --silent --show-error --fail -X POST "$HOST_SERVER_URL/api/control/reset?scenario=$SCENARIO_ID" >/dev/null
}

read_smoke_server_state() {
  curl --silent --show-error --fail "$HOST_SERVER_URL/api/control/state?scenario=$SCENARIO_ID"
}

server_request_count() {
  local server_state="$1"
  local request_kind="$2"

  maestro_runtime_js "$ROOT_DIR/scripts/maestro/smoke-server-request-count.mjs" "$server_state" "$request_kind"
}

wait_for_queued_boot_verification() {
  local before_state=""
  local before_channel_count="0"
  local server_state=""
  local max_attempts="${CAPGO_MAESTRO_BOOT_VERIFY_ATTEMPTS:-60}"
  local sleep_seconds="${CAPGO_MAESTRO_BOOT_VERIFY_SLEEP_SECONDS:-2}"

  before_state="$(read_smoke_server_state)"
  before_channel_count="$(server_request_count "$before_state" channel)"

  echo "Running queued iOS boot verification with simctl relaunch."
  xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID" >/dev/null 2>&1 || true
  xcrun simctl launch "$SIMULATOR_ID" "$APP_ID" >/dev/null

  for _ in $(seq 1 "$max_attempts"); do
    server_state="$(read_smoke_server_state)"
    if maestro_runtime_js "$ROOT_DIR/scripts/maestro/smoke-boot-verification.mjs" \
      "$server_state" "$SCENARIO_ID" "$before_channel_count" "$APP_ID"; then
      return 0
    fi
    sleep "$sleep_seconds"
  done

  echo "Queued iOS boot verification did not hit the fake server after relaunch." >&2
  return 1
}

# Check observed traffic after relaunch against each scenario's persistence and
# config-guard contract, failing on missing requests or leaked runtime overrides.
assert_smoke_server_state() {
  local server_state=""

  server_state="$(read_smoke_server_state)"

  maestro_runtime_js "$ROOT_DIR/scripts/maestro/smoke-server-assert.mjs" "$server_state" "$SCENARIO_ID"

  case "$SCENARIO_ID" in
    manual-zip-no-persist)
      if ! grep -Eq "/api/channel\\?scenario=${SCENARIO_ID}.*app_id=app\\.capgo\\.updater\\.e2e" \
        "$SERVER_LOG_PATH"; then
        echo "Smoke server assertions failed:" >&2
        echo "- missing runtime app ID override in channel request log" >&2
        exit 1
      fi
      ;;
    manual-zip-config-guards)
      if grep -Eq "/api/channel\\?scenario=${SCENARIO_ID}.*app_id=app\\.capgo\\.updater\\.e2e" \
        "$SERVER_LOG_PATH"; then
        echo "Smoke server assertions failed:" >&2
        echo "- guarded config unexpectedly accepted the runtime app ID override" >&2
        exit 1
      fi
      ;;
  esac
}
if ! command -v maestro >/dev/null 2>&1; then
  echo "maestro is required to run iOS Maestro tests." >&2
  exit 1
fi

if ! command -v node >/dev/null 2>&1; then
  echo "node is required to run the test helpers and Capacitor CLI commands." >&2
  exit 1
fi

if [[ "$SKIP_BUILD" != "1" ]] && ! node -e "process.exit(Number(process.versions.node.split('.')[0]) >= 22 ? 0 : 1)"; then
  echo "Node.js >=22 is required because Capacitor CLI no longer supports older versions." >&2
  exit 1
fi

if ! command -v xcodebuild >/dev/null 2>&1; then
  echo "xcodebuild is required to build the iOS example app." >&2
  exit 1
fi

if ! command -v xcrun >/dev/null 2>&1; then
  echo "xcrun is required to manage the iOS simulator." >&2
  exit 1
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 is required to enforce iOS Maestro timeouts." >&2
  exit 1
fi

if [[ -z "${SIMULATOR_ID:-}" ]]; then
  echo "No available iPhone simulator found. Please install one via Xcode." >&2
  exit 1
fi

if [[ -z "${APP_PATH:-}" ]]; then
  echo "Unable to locate a built iOS example app. Set CAPGO_MAESTRO_IOS_APP_PATH or run without CAPGO_MAESTRO_SKIP_BUILD=1." >&2
  exit 1
fi

cd "$ROOT_DIR"

# Clear only what this runner wrote: a caller may stage files here, such as the app
# bundle used with CAPGO_MAESTRO_SKIP_BUILD=1, even in a folder named attempt-*. Never
# delete the app this run installs, even from a folder an earlier run used.
mkdir -p "$ARTIFACT_DIR" "$RESULTS_DIR"
if [[ -d "$APP_PATH" ]]; then
  APP_PATH="$(canonical_path "$APP_PATH")"
fi
clear_runner_attempt_dirs "$RESULTS_DIR" "$APP_PATH"
rm -f "$SERVER_LOG_PATH" "$RESULTS_DIR/runner-metadata.txt"
printf 'scenario=%s\n' "$SCENARIO_ID" >"$RESULTS_DIR/runner-metadata.txt"

# scripts/maestro/ios-ci-bootstrap.sh already booted this simulator; every extra simctl call
# is slow on a runner the first boot saturates, so do not boot it again.
simulator_already_bootstrapped() {
  [[ "${CAPGO_MAESTRO_IOS_BOOTSTRAPPED:-0}" == "1" && "${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-}" == "$SIMULATOR_ID" ]]
}

if ! simulator_already_bootstrapped; then
  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true
fi

if [[ "$SKIP_BUILD" != "1" ]]; then
  if [[ ! -d node_modules ]]; then
    bun install
  fi

  if [[ "$SKIP_BUNDLE_BUILD" == "1" ]]; then
    assert_prebuilt_maestro_assets
  else
    bun "$ROOT_DIR/scripts/maestro/build-bundles.mjs" "$SCENARIO_ID"
  fi
  start_fake_server
  reset_fake_server
  bun "$ROOT_DIR/scripts/maestro/prepare-ios-scenario.mjs" "$SCENARIO_ID"
  if [[ "$CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE" == "1" ]]; then
    rm -rf "$HOME/Library/Caches/org.swift.swiftpm/artifacts"/https___github_com_ionic_team_capacitor_swift_pm_releases_download_8_0_0_*
  fi
  xcodebuild \
    -project "$EXAMPLE_DIR/ios/App/App.xcodeproj" \
    -scheme App \
    -configuration Debug \
    -destination "id=$SIMULATOR_ID" \
    -derivedDataPath "$DERIVED_DATA_PATH" \
    build
else
  assert_prebuilt_maestro_assets
  start_fake_server
  reset_fake_server
fi

if [[ ! -d "$APP_PATH" ]]; then
  echo "Expected simulator app at $APP_PATH" >&2
  exit 1
fi

ios_simulator_is_booted() {
  bash "$ROOT_DIR/scripts/maestro/ios-simulator-booted.sh" "$SIMULATOR_ID"
}

if ! simulator_already_bootstrapped; then
  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true
fi
if [[ "${CAPGO_MAESTRO_IOS_SKIP_BOOT:-0}" != "1" ]] && ! simulator_already_bootstrapped; then
  if run_with_timeout "$SIMULATOR_BOOT_TIMEOUT_SECONDS" xcrun simctl bootstatus "$SIMULATOR_ID" -b; then
    :
  else
    status=$?
    if [[ $status -eq 124 ]]; then
      echo "Simulator failed to boot within ${SIMULATOR_BOOT_TIMEOUT_SECONDS} seconds." >&2
    fi
    exit "$status"
  fi
fi

"$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$SIMULATOR_ID"

install_example_app
await_ios_bootstrap_driver

attempt=1
while (( attempt <= MAESTRO_TEST_RETRIES )); do
  attempt_results_dir="$(mktemp -d "$RESULTS_DIR/attempt-$attempt.XXXXXX")"
  mark_runner_attempt_dir "$attempt_results_dir"
  output_file="$attempt_results_dir/console.log"

  echo "Running iOS Maestro smoke flow (attempt ${attempt}/${MAESTRO_TEST_RETRIES})"

  set +e
  run_with_timeout "$MAESTRO_TIMEOUT_SECONDS" maestro test \
    --config "$MAESTRO_WORKSPACE_CONFIG" \
    -p ios \
    --device "$SIMULATOR_ID" \
    --no-reinstall-driver \
    "$FLOW_PATH" \
    --format junit \
    --output "$attempt_results_dir/junit.xml" \
    --debug-output "$attempt_results_dir/debug" \
    --flatten-debug-output \
    --test-output-dir "$attempt_results_dir/artifacts" 2>&1 | tee "$output_file"
  status=${PIPESTATUS[0]}
  set -e

  if [[ $status -eq 0 ]]; then
    break
  fi

  if [[ $status -eq 124 ]] && maestro_cli_reported_pass "$output_file"; then
    echo "Maestro flow passed but CLI teardown exceeded ${MAESTRO_TIMEOUT_SECONDS}s; resetting iOS driver." >&2
    reset_ios_maestro_driver
    break
  fi

  if [[ $status -eq 124 ]]; then
    echo "Maestro test timed out after ${MAESTRO_TIMEOUT_SECONDS} seconds." >&2
  fi

  if (( attempt < MAESTRO_TEST_RETRIES )) && { [[ $status -eq 124 ]] || grep -Eq "$FLOW_RETRY_PATTERN" "$output_file"; }; then
    echo "Retrying iOS Maestro smoke flow after simulator/XCTest instability." >&2
    run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID"
    reset_ios_maestro_driver
    run_with_timeout "$SIMULATOR_BOOT_TIMEOUT_SECONDS" xcrun simctl bootstatus "$SIMULATOR_ID" -b || true
    reset_fake_server
    if [[ "${CAPGO_MAESTRO_IOS_REINSTALL_ON_RETRY:-0}" == "1" ]]; then
      install_example_app
    else
      echo "Reusing installed iOS app for retry."
    fi
    attempt=$((attempt + 1))
    continue
  fi

  exit "$status"
done

case "$SCENARIO_ID" in
  manual-zip | manual-zip-config-guards | manual-zip-no-persist)
    wait_for_queued_boot_verification
    ;;
  *)
    ;;
esac

assert_smoke_server_state

if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" >/dev/null 2>&1; then
  kill "$SERVER_PID" >/dev/null 2>&1 || true
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
fi

if [[ "$RUN_NATIVE_RESET" == "1" && "$SKIP_BUILD" != "1" ]]; then
  if run_with_timeout "$NATIVE_RESET_TIMEOUT_SECONDS" "$ROOT_DIR/scripts/maestro/run-ios-native-update-reset.sh"; then
    :
  else
    status=$?
    if [[ $status -eq 124 ]]; then
      echo "iOS native reset flow timed out after ${NATIVE_RESET_TIMEOUT_SECONDS} seconds." >&2
    fi
    exit "$status"
  fi
elif [[ "$RUN_NATIVE_RESET" == "1" ]]; then
  echo "Skipping iOS native reset Maestro flow because CAPGO_MAESTRO_SKIP_BUILD=1." >&2
else
  echo "Skipping iOS native reset Maestro flow because CAPGO_MAESTRO_RUN_NATIVE_RESET is not enabled." >&2
fi

if [[ -n "${CI:-}" && "$SKIP_BUILD" != "1" && "${CAPGO_MAESTRO_SKIP_POST_DRIVER_RESET:-0}" != "1" ]]; then
  reset_ios_maestro_driver
fi
