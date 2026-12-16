#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAESTRO_WORKSPACE_CONFIG="$ROOT_DIR/.maestro/config.yaml"
EXAMPLE_DIR="$ROOT_DIR/example-app"
ARTIFACT_DIR="$ROOT_DIR/.maestro-artifacts/ios-native-reset"
RESULTS_DIR="$ROOT_DIR/maestro-results-ios/native-reset"
ASSERT_FLOW="$ROOT_DIR/.maestro/assert-state.yaml"
LAUNCH_FLOW="$ROOT_DIR/.maestro/helpers/relaunch-app.yaml"
SCENARIO_ID="native-reset"
LIVE_BUNDLE_VERSION="native-reset-live"
HOST_SERVER_PORT="${CAPGO_MAESTRO_PORT:-3192}"
HOST_SERVER_URL="${CAPGO_MAESTRO_HOST_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
DEVICE_SERVER_URL="${CAPGO_MAESTRO_DEVICE_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
SIMULATOR_BOOT_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOT_TIMEOUT_SECONDS:-180}"
MAESTRO_TIMEOUT_SECONDS="${CAPGO_MAESTRO_TIMEOUT_SECONDS:-600}"
LIVE_UPDATE_MAX_ATTEMPTS="${CAPGO_MAESTRO_NATIVE_RESET_LIVE_ATTEMPTS:-3}"
LIVE_UPDATE_REQUEST_TIMEOUT_SECONDS="${CAPGO_MAESTRO_NATIVE_RESET_REQUEST_TIMEOUT_SECONDS:-120}"
APP_ID="app.capgo.updater"
DERIVED_DATA_V1="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-native-reset-v1.XXXXXX")"
DERIVED_DATA_V2="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-native-reset-v2.XXXXXX")"
SERVER_PID=""

default_simulator_id() {
  "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh"
}

cleanup() {
  local status=$?

  if [[ -f "$ARTIFACT_DIR/fake-capgo-server.log" ]]; then
    mkdir -p "$RESULTS_DIR"
    cp "$ARTIFACT_DIR/fake-capgo-server.log" "$RESULTS_DIR/fake-capgo-server.log" 2>/dev/null || true
    echo "iOS native reset fake Capgo server log:"
    cat "$ARTIFACT_DIR/fake-capgo-server.log"
  fi

  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    kill "$SERVER_PID" >/dev/null 2>&1 || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi

  rm -rf "$DERIVED_DATA_V1" "$DERIVED_DATA_V2"
  return "$status"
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
}

wait_for_server() {
  for _ in $(seq 1 30); do
    if curl --silent --fail "$HOST_SERVER_URL/health" >/dev/null; then
      return 0
    fi
    sleep 1
  done

  echo "Fake Capgo server did not start in time for iOS native reset." >&2
  return 1
}

start_server() {
  mkdir -p "$ARTIFACT_DIR"
  export CAPGO_MAESTRO_DEVICE_BASE_URL="$DEVICE_SERVER_URL"
  export CAPGO_MAESTRO_HOST_BASE_URL="$HOST_SERVER_URL"
  export CAPGO_MAESTRO_PORT="$HOST_SERVER_PORT"
  bun "$ROOT_DIR/scripts/maestro/fake-capgo-server.mjs" >"$ARTIFACT_DIR/fake-capgo-server.log" 2>&1 &
  SERVER_PID=$!
  wait_for_server
}

control_server() {
  local action="$1"
  curl --silent --show-error --fail -X POST "$HOST_SERVER_URL/api/control/$action?scenario=$SCENARIO_ID" >/dev/null
}

run_maestro_flow() {
  local flow_path="$1"
  shift
  local -a extra_args=("$@")
  local -a command=(
    maestro
    test
    --config
    "$MAESTRO_WORKSPACE_CONFIG"
    -p
    ios
    --device
    "$SIMULATOR_ID"
    --no-reinstall-driver
  )

  if (( ${#extra_args[@]} > 0 )); then
    command+=("${extra_args[@]}")
  fi

  command+=("$flow_path")

  if run_with_timeout "$MAESTRO_TIMEOUT_SECONDS" "${command[@]}"; then
    return 0
  else
    local status=$?
    if [[ $status -eq 124 ]]; then
      echo "iOS Maestro flow timed out after ${MAESTRO_TIMEOUT_SECONDS} seconds: ${flow_path}" >&2
    fi
    return "$status"
  fi
}

bundle_download_count() {
  python3 - "$ARTIFACT_DIR/fake-capgo-server.log" "$LIVE_BUNDLE_VERSION" <<'PY'
from pathlib import Path
import sys

log_path = Path(sys.argv[1])
bundle_version = sys.argv[2]
if not log_path.exists():
    print(0)
    raise SystemExit(0)

needle = f"[fake-capgo] bundle={bundle_version} served"
print(sum(1 for line in log_path.read_text(errors="replace").splitlines() if needle in line))
PY
}

wait_for_bundle_download() {
  local previous_count="$1"
  local current_count

  for _ in $(seq 1 "$LIVE_UPDATE_REQUEST_TIMEOUT_SECONDS"); do
    current_count="$(bundle_download_count)"
    if (( current_count > previous_count )); then
      return 0
    fi
    sleep 1
  done

  return 1
}

run_live_update_flow() {
  local attempt
  local previous_count

  for attempt in $(seq 1 "$LIVE_UPDATE_MAX_ATTEMPTS"); do
    previous_count="$(bundle_download_count)"
    echo "Launching iOS native reset live update attempt ${attempt}/${LIVE_UPDATE_MAX_ATTEMPTS}."
    xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID" >/dev/null 2>&1 || true
    xcrun simctl launch "$SIMULATOR_ID" "$APP_ID" >/dev/null

    if wait_for_bundle_download "$previous_count"; then
      echo "iOS native reset bundle download observed; continuing to native upgrade assertions."
      sleep 10
      xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID" >/dev/null 2>&1 || true
      return 0
    fi

    echo "No iOS native reset bundle download observed within ${LIVE_UPDATE_REQUEST_TIMEOUT_SECONDS}s on attempt ${attempt}." >&2
  done

  return 1
}

build_ios_app() {
  local app_label="$1"
  local auto_update="$2"
  local direct_update="$3"
  local marketing_version="$4"
  local build_version="$5"
  local derived_data_path="$6"
  local update_url="$DEVICE_SERVER_URL/api/updates/$SCENARIO_ID"

  (
    cd "$EXAMPLE_DIR"
    VITE_CAPGO_MAESTRO_BUILD=true \
      VITE_CAPGO_APP_LABEL="$app_label" \
      VITE_CAPGO_SCENARIO="$SCENARIO_ID" \
      VITE_CAPGO_DIRECT_UPDATE="$direct_update" \
      VITE_CAPGO_SERVER_URL="$update_url" \
      CAPGO_AUTO_UPDATE="$auto_update" \
      CAPGO_DIRECT_UPDATE="$direct_update" \
      CAPGO_UPDATE_URL="$update_url" \
      CAPGO_STATS_URL="$DEVICE_SERVER_URL/api/stats" \
      CAPGO_CHANNEL_URL="$DEVICE_SERVER_URL/api/channel" \
      bun run build

    VITE_CAPGO_MAESTRO_BUILD=true \
      VITE_CAPGO_APP_LABEL="$app_label" \
      VITE_CAPGO_SCENARIO="$SCENARIO_ID" \
      VITE_CAPGO_DIRECT_UPDATE="$direct_update" \
      VITE_CAPGO_SERVER_URL="$update_url" \
      CAPGO_AUTO_UPDATE="$auto_update" \
      CAPGO_DIRECT_UPDATE="$direct_update" \
      CAPGO_UPDATE_URL="$update_url" \
      CAPGO_STATS_URL="$DEVICE_SERVER_URL/api/stats" \
      CAPGO_CHANNEL_URL="$DEVICE_SERVER_URL/api/channel" \
      bunx cap sync ios
  )

  # A CocoaPods example app (v5) builds through the workspace that pod install generates.

  local -a ios_container
  if [[ -d "$EXAMPLE_DIR/ios/App/App.xcworkspace" ]]; then
    ios_container=(-workspace "$EXAMPLE_DIR/ios/App/App.xcworkspace")
  else
    ios_container=(-project "$EXAMPLE_DIR/ios/App/App.xcodeproj")
  fi
  xcodebuild \
    "${ios_container[@]}" \
    -scheme App \
    -configuration Debug \
    -destination "id=$SIMULATOR_ID" \
    -derivedDataPath "$derived_data_path" \
    MARKETING_VERSION="$marketing_version" \
    CURRENT_PROJECT_VERSION="$build_version" \
    build >/dev/null
}

install_ios_app() {
  local app_path="$1"
  local uninstall_first="${2:-0}"

  xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID" >/dev/null 2>&1 || true
  if [[ "$uninstall_first" == "1" ]]; then
    xcrun simctl uninstall "$SIMULATOR_ID" "$APP_ID" >/dev/null 2>&1 || true
  fi
  xcrun simctl install "$SIMULATOR_ID" "$app_path"
}

assert_state() {
  local expect_1="$1"
  local expect_2="$2"
  local expect_3="$3"
  local expect_4="$4"
  local expect_5="$5"

  run_maestro_flow \
    "$ASSERT_FLOW" \
    -e "EXPECT_1=$expect_1" \
    -e "EXPECT_2=$expect_2" \
    -e "EXPECT_3=$expect_3" \
    -e "EXPECT_4=$expect_4" \
    -e "EXPECT_5=$expect_5"
}

if ! command -v maestro >/dev/null 2>&1; then
  echo "maestro is required to run the iOS native reset Maestro test." >&2
  exit 1
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 is required to enforce iOS Maestro timeouts." >&2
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

SIMULATOR_ID="${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-$(default_simulator_id)}"
if [[ -z "${SIMULATOR_ID:-}" ]]; then
  echo "No available iPhone simulator found for the iOS native reset Maestro test." >&2
  exit 1
fi

if [[ ! -d "$ROOT_DIR/node_modules" ]]; then
  (cd "$ROOT_DIR" && bun install)
fi

if [[ ! -d "$EXAMPLE_DIR/node_modules" ]]; then
  (cd "$EXAMPLE_DIR" && bun install)
fi

export CAPGO_MAESTRO_DEVICE_BASE_URL="$DEVICE_SERVER_URL"
export CAPGO_MAESTRO_HOST_BASE_URL="$HOST_SERVER_URL"
export CAPGO_MAESTRO_PORT="$HOST_SERVER_PORT"
export CAPGO_APP_READY_TIMEOUT="${CAPGO_MAESTRO_APP_READY_TIMEOUT:-60000}"

mkdir -p "$ARTIFACT_DIR" "$RESULTS_DIR"
rm -rf -- "${RESULTS_DIR:?}/"*

if ! run_with_timeout "$SIMULATOR_BOOT_TIMEOUT_SECONDS" xcrun simctl bootstatus "$SIMULATOR_ID" -b >/dev/null 2>&1; then
  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true
  if ! run_with_timeout "$SIMULATOR_BOOT_TIMEOUT_SECONDS" xcrun simctl bootstatus "$SIMULATOR_ID" -b; then
    echo "iOS simulator failed to boot for the native reset Maestro test." >&2
    exit 1
  fi
fi

"$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$SIMULATOR_ID"

bun "$ROOT_DIR/scripts/maestro/build-bundles.mjs" "$SCENARIO_ID"
build_ios_app "native-reset-builtin-v1" "true" "always" "1.0.0" "1" "$DERIVED_DATA_V1"
build_ios_app "native-reset-builtin-v2" "false" "false" "2.0.0" "2" "$DERIVED_DATA_V2"
start_server
control_server reset

install_ios_app "$DERIVED_DATA_V1/Build/Products/Debug-iphonesimulator/App.app" "1"
run_live_update_flow

install_ios_app "$DERIVED_DATA_V2/Build/Products/Debug-iphonesimulator/App.app"
run_maestro_flow "$LAUNCH_FLOW"
assert_state \
  "Build label: native-reset-builtin-v2" \
  "Scenario: native-reset" \
  "Direct update mode: false" \
  "Current bundle source: builtin" \
  "Current bundle version: 2.0.0"
