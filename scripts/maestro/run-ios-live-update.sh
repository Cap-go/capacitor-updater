#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAESTRO_WORKSPACE_CONFIG="$ROOT_DIR/.maestro/config.yaml"
# Only CI bootstrap guarantees a fresh driver. A local simulator may retain an earlier session.
WAIT_FOR_BOOT="${CAPGO_MAESTRO_IOS_WAIT_FOR_BOOT:-0}"
IOS_DRIVER_USED_BY_FLOW=1
if [[ "$WAIT_FOR_BOOT" == "1" || "${CAPGO_MAESTRO_IOS_BOOTSTRAPPED:-0}" == "1" ]]; then
  IOS_DRIVER_USED_BY_FLOW=0
fi
IOS_LIVE_DRIVER_READY=0
# shellcheck source=scripts/maestro/start-fake-server.sh
source "$ROOT_DIR/scripts/maestro/start-fake-server.sh"
EXAMPLE_DIR="$ROOT_DIR/example-app"
ARTIFACT_DIR="$ROOT_DIR/.maestro-artifacts"
RESULTS_DIR="${CAPGO_MAESTRO_RESULTS_DIR:-$ROOT_DIR/maestro-results-ios-live-update}"
HOST_SERVER_PORT="${CAPGO_MAESTRO_PORT:-3192}"
HOST_SERVER_URL="${CAPGO_MAESTRO_HOST_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
APP_ID="app.capgo.updater"
SCENARIO_SELECTION="${1:-all}"
SERVER_PID=""
SKIP_BUILD="${CAPGO_MAESTRO_SKIP_BUILD:-0}"
SKIP_BUNDLE_BUILD="${CAPGO_MAESTRO_SKIP_BUNDLE_BUILD:-0}"
CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE="${CAPGO_MAESTRO_CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE:-0}"
ASSUME_CLEAN_INSTALL="${CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL:-0}"
SIMULATOR_BOOT_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOT_TIMEOUT_SECONDS:-180}"
MAESTRO_TIMEOUT_SECONDS="${CAPGO_MAESTRO_TIMEOUT_SECONDS:-600}"
# Per wait step in edge-case-wait-summary.yaml; defaults match the old 180s cap.
export CAPGO_MAESTRO_SUMMARY_WAIT_MS="${CAPGO_MAESTRO_SUMMARY_WAIT_MS:-120000}"
export MAESTRO_CLI_NO_ANALYTICS="${MAESTRO_CLI_NO_ANALYTICS:-1}"
export MAESTRO_DRIVER_STARTUP_TIMEOUT="${MAESTRO_DRIVER_STARTUP_TIMEOUT:-600000}"
MAESTRO_TEST_RETRIES="${CAPGO_MAESTRO_TEST_RETRIES:-3}"
FLOW_RETRY_PATTERN="iOS driver not ready in time|IOSDriverTimeoutException|Failed to connect to /127\\.0\\.0\\.1:[0-9]+|Connection refused|Broken pipe|No visible element found|Request for viewHierarchy failed, because of unknown reason|XCTestDriver request failed\\. Status code: 500, path: viewHierarchy|Application .* is not running|Detected app crash|App crashed or stopped|failed to terminate dev\\.mobile\\.maestro-driver-iosUITests\\.xctrunner|found nothing to terminate|Assertion is false: \"@capgo/capacitor-updater\" is visible|Assertion is false: \".*Harness: ready.*\" is visible|Marker: download:success|Marker: download-store:success"
DEBUG_LOG_FAILURE_PATTERN="fail|Fail|failure|Failure|error|Error|Exception|CommandFailed|Assertion is false|crash|Crash"
SCENARIO_SEQUENCE=(deferred always legacy-true at-install on-launch manual-zip manual-zip-config-guards manual-manifest)
EDGE_CASE_RETRIES="${CAPGO_MAESTRO_EDGE_CASE_RETRIES:-2}"

# shellcheck source=scripts/maestro/edge-cases.sh
source "$ROOT_DIR/scripts/maestro/edge-cases.sh"
# shellcheck source=scripts/maestro/maestro-cli-pass.sh
source "$ROOT_DIR/scripts/maestro/maestro-cli-pass.sh"
# shellcheck source=scripts/maestro/ios-example-container.sh
source "$ROOT_DIR/scripts/maestro/ios-example-container.sh"
SCENARIO_SEQUENCE+=("${EDGE_CASE_IDS[@]}")
APP_MARKETING_VERSION=""
readonly ASSERT_AUTO_UPDATE_ENABLED='Auto update enabled: true'
readonly ASSERT_AUTO_UPDATE_AVAILABLE='Auto update available: true'
readonly ASSERT_SOURCE_BUILTIN='Current bundle source: builtin'
readonly ASSERT_SOURCE_DOWNLOADED='Current bundle source: downloaded'

default_simulator_id() {
  "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh"
}

detect_host_ipv4() {
  local default_interface=""
  local host_ip=""

  default_interface="$(
    route -n get default 2>/dev/null |
      sed -n 's/^[[:space:]]*interface: //p' |
      head -n 1
  )"

  if [[ -n "$default_interface" ]]; then
    host_ip="$(ipconfig getifaddr "$default_interface" 2>/dev/null || true)"
  fi

  if [[ -z "$host_ip" ]]; then
    host_ip="$(
      ifconfig 2>/dev/null |
        awk '
          /^[a-z0-9]+: / { iface = $1; sub(/:$/, "", iface) }
          iface !~ /^(lo|bridge|utun|awdl)/ && /inet / && $2 != "127.0.0.1" { print $2; exit }
        '
    )"
  fi

  if [[ -n "$host_ip" ]]; then
    printf '%s\n' "$host_ip"
    return 0
  fi

  return 1
}

if [[ -n "${CAPGO_MAESTRO_DEVICE_BASE_URL:-}" ]]; then
  DEVICE_SERVER_URL="$CAPGO_MAESTRO_DEVICE_BASE_URL"
elif [[ -n "${CAPGO_MAESTRO_DEVICE_HOST_IP:-}" ]]; then
  DEVICE_SERVER_URL="http://${CAPGO_MAESTRO_DEVICE_HOST_IP}:${HOST_SERVER_PORT}"
else
  DETECTED_HOST_IP="$(detect_host_ipv4 || true)"
  if [[ -n "$DETECTED_HOST_IP" ]]; then
    DEVICE_SERVER_URL="http://${DETECTED_HOST_IP}:${HOST_SERVER_PORT}"
  else
    DEVICE_SERVER_URL="$HOST_SERVER_URL"
  fi
fi

export CAPGO_MAESTRO_DEVICE_BASE_URL="$DEVICE_SERVER_URL"

if [[ "$WAIT_FOR_BOOT" == "1" ]]; then
  SIMULATOR_ID=""
else
  SIMULATOR_ID="${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-$(default_simulator_id)}"
fi

if [[ -n "${CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH:-}" ]]; then
  DERIVED_DATA_PATH="$CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH"
else
  DERIVED_DATA_PATH="$(mktemp -d "${TMPDIR:-/tmp}/capgo-maestro-ios-derived-data.XXXXXX")"
fi

APP_PATH="${CAPGO_MAESTRO_IOS_APP_PATH:-$DERIVED_DATA_PATH/Build/Products/Debug-iphonesimulator/App.app}"

maestro_runtime_js() {
  if command -v bun >/dev/null 2>&1 && [[ "${CAPGO_MAESTRO_PREFER_BUN_JS:-0}" == "1" ]]; then
    bun "$@"
    return
  fi
  node "$@"
}

IOS_MAESTRO_BIN_DIR=""
cleanup() {
  if [[ -n "$IOS_MAESTRO_BIN_DIR" && -f "$IOS_MAESTRO_BIN_DIR/driver-started" ]]; then
    run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests.xctrunner
  fi
  if [[ -n "$IOS_MAESTRO_BIN_DIR" ]]; then
    rm -rf "$IOS_MAESTRO_BIN_DIR"
  fi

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

# shellcheck source=scripts/maestro/ios-driver-timeout.sh
source "$ROOT_DIR/scripts/maestro/ios-driver-timeout.sh"
# shellcheck source=scripts/maestro/ios-maestro-env.sh
source "$ROOT_DIR/scripts/maestro/ios-maestro-env.sh"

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

debug_log_has_retryable_failure() {
  local debug_log="$1"

  awk -v failure_pattern="$DEBUG_LOG_FAILURE_PATTERN" -v retry_pattern="$FLOW_RETRY_PATTERN" '
    $0 ~ failure_pattern && $0 ~ retry_pattern {
      found = 1
      exit
    }
    END {
      exit found ? 0 : 1
    }
  ' "$debug_log"
}

flow_has_retryable_failure() {
  local output_file="$1"
  local debug_log="$2"

  if grep -Eq "$FLOW_RETRY_PATTERN" "$output_file"; then
    return 0
  fi

  if [[ -f "$debug_log" ]] && debug_log_has_retryable_failure "$debug_log"; then
    return 0
  fi

  return 1
}

resolve_path() {
  python3 - "$1" <<'PY'
import os
import sys

print(os.path.realpath(sys.argv[1]))
PY
  return $?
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

listening_pid_for_port() {
  lsof -nP -tiTCP:"$HOST_SERVER_PORT" -sTCP:LISTEN 2>/dev/null | head -n 1
}

is_supported_scenario() {
  local scenario_id="$1"

  case "$scenario_id" in
    deferred|always|legacy-true|at-install|on-launch|manual-zip|manual-zip-config-guards|manual-manifest)
      return 0
      ;;
  esac

  if is_edge_case "$scenario_id"; then
    return 0
  fi

  return 1
}

ensure_server_port_available() {
  local existing_pid=""
  local existing_command=""

  existing_pid="$(listening_pid_for_port || true)"
  if [[ -z "$existing_pid" ]]; then
    return 0
  fi

  existing_command="$(ps -p "$existing_pid" -o command= 2>/dev/null || true)"
  if [[ "$existing_command" == *"fake-capgo-server.mjs"* ]]; then
    echo "Stopping stale fake Capgo server on port $HOST_SERVER_PORT (pid $existing_pid)." >&2
    kill "$existing_pid" >/dev/null 2>&1 || true

    for _ in $(seq 1 10); do
      if [[ -z "$(listening_pid_for_port || true)" ]]; then
        return 0
      fi
      sleep 1
    done
  fi

  existing_pid="$(listening_pid_for_port || true)"
  if [[ -n "$existing_pid" ]]; then
    existing_command="$(ps -p "$existing_pid" -o command= 2>/dev/null || true)"
    echo "Port $HOST_SERVER_PORT is already in use by pid $existing_pid: $existing_command" >&2
    return 1
  fi

  return 0
}

start_fake_server() {
  ensure_server_port_available

  start_fake_capgo_server "$RESULTS_DIR/fake-capgo-server-ios.log"

  sleep 1
  if ! kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    echo "Fake Capgo server exited immediately." >&2
    sed -n '1,200p' "$RESULTS_DIR/fake-capgo-server-ios.log" >&2 || true
    return 1
  fi

  if wait_for_server; then
    return 0
  fi

  sed -n '1,200p' "$RESULTS_DIR/fake-capgo-server-ios.log" >&2 || true
  return 1
}

assert_prebuilt_maestro_assets() {
  if [[ -d "$ROOT_DIR/dist" && -d "$ARTIFACT_DIR/bundles" && -d "$ARTIFACT_DIR/manifest" ]]; then
    return 0
  fi

  echo "Prebuilt dist/ and .maestro-artifacts/ assets are required when CAPGO_MAESTRO_SKIP_BUILD=1 or CAPGO_MAESTRO_SKIP_BUNDLE_BUILD=1." >&2
  exit 1
}

ios_simulator_is_booted() {
  bash "$ROOT_DIR/scripts/maestro/ios-simulator-booted.sh" "$SIMULATOR_ID"
}

boot_simulator() {
  local status=0

  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true

  local boot_wait_seconds="$SIMULATOR_BOOT_TIMEOUT_SECONDS"
  if [[ "${CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL:-0}" == "1" ]]; then
    boot_wait_seconds="${CAPGO_MAESTRO_IOS_BOOT_WAIT_SECONDS:-90}"
    if ios_simulator_is_booted; then
      "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$SIMULATOR_ID"
      return 0
    fi
  fi

  if run_with_timeout "$boot_wait_seconds" xcrun simctl bootstatus "$SIMULATOR_ID" -b; then
    "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$SIMULATOR_ID"
    return 0
  else
    status=$?
  fi

  if [[ $status -eq 124 ]]; then
    echo "Simulator failed to boot within ${SIMULATOR_BOOT_TIMEOUT_SECONDS} seconds." >&2
  fi
  return "$status"
}

reinstall_example_app() {
  local started="$SECONDS"

  if [[ ! -d "$APP_PATH" ]]; then
    echo "Expected simulator app at $APP_PATH" >&2
    return 1
  fi

  if [[ "$ASSUME_CLEAN_INSTALL" == "1" ]]; then
    echo "Installing iOS app without pre-uninstall on clean simulator."
  else
    run_cleanup_command 20 xcrun simctl uninstall "$SIMULATOR_ID" "$APP_ID"
  fi

  if (( $# )); then
    local install_timeout="$1"
    run_ios_cancellable "$install_timeout" startup xcrun simctl install "$SIMULATOR_ID" "$APP_PATH" || return $?
  else
    xcrun simctl install "$SIMULATOR_ID" "$APP_PATH" || return $?
  fi
  echo "Installed iOS app in $((SECONDS - started))s."
  ASSUME_CLEAN_INSTALL=0
}

reset_ios_maestro_driver() {
  IOS_LIVE_DRIVER_READY=0
  IOS_DRIVER_USED_BY_FLOW=0
  run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests.xctrunner
  run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests
  run_cleanup_command 5 pkill -f 'maestro-driver-iosUITests'
  terminate_maestro_xcodebuild
}

control_server() {
  local action="$1"
  local scenario="$2"
  curl --silent --show-error --fail -X POST "$HOST_SERVER_URL/api/control/$action?scenario=$scenario" >/dev/null
}

assert_server_debug_state() {
  local scenario="$1"
  local assertion_script="$2"
  local server_state=""

  server_state="$(curl --silent --show-error --fail "$HOST_SERVER_URL/api/control/state?scenario=$scenario")"
  node --eval "$assertion_script" "$server_state" "$scenario"
}

load_scenario_config() {
  local scenario_id="$1"
  local builtin_version=""

  builtin_version="$(read_app_marketing_version)" || return $?

  maestro_runtime_js "$ROOT_DIR/scripts/maestro/load-scenario-labels.mjs" "$scenario_id" "$builtin_version"
}

clear_swiftpm_capacitor_artifact_cache() {
  if [[ "$CLEAR_SWIFTPM_CAPACITOR_ARTIFACT_CACHE" != "1" ]]; then
    return 0
  fi

  rm -rf "$HOME/Library/Caches/org.swift.swiftpm/artifacts"/https___github_com_ionic_team_capacitor_swift_pm_releases_download_8_0_0_*
  return 0
}

read_app_marketing_version() {
  local bundled_version=""

  if [[ -n "$APP_MARKETING_VERSION" ]]; then
    printf '%s\n' "$APP_MARKETING_VERSION"
    return 0
  fi

  if [[ "$SKIP_BUILD" == "1" && -f "$APP_PATH/Info.plist" ]]; then
    bundled_version="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP_PATH/Info.plist" 2>/dev/null || true)"
    if [[ -n "$bundled_version" ]]; then
      APP_MARKETING_VERSION="$bundled_version"
      printf '%s\n' "$APP_MARKETING_VERSION"
      return 0
    fi
  fi

  set_ios_example_container "$EXAMPLE_DIR"
  APP_MARKETING_VERSION="$(
    xcodebuild \
      "${IOS_EXAMPLE_CONTAINER[@]}" \
      -scheme App \
      -configuration Debug \
      -showBuildSettings 2>/dev/null |
      sed -n 's/^[[:space:]]*MARKETING_VERSION = //p' |
      head -n 1
  )"

  if [[ -z "$APP_MARKETING_VERSION" ]]; then
    echo "Unable to determine example-app iOS MARKETING_VERSION." >&2
    return 1
  fi

  printf '%s\n' "$APP_MARKETING_VERSION"
  return 0
}

# In CI the bootstrap may still be starting the Maestro driver when this script begins: the app install
# and fault setup do not need it, so wait for it only right before the first app launch or Maestro
# command.
await_ios_bootstrap_driver() {
  if [[ "${CAPGO_MAESTRO_IOS_DRIVER_PENDING:-0}" == "1" ]]; then
    "$ROOT_DIR/scripts/maestro/ios-ci-bootstrap.sh" wait "${CAPGO_MAESTRO_IOS_DRIVER_WAIT_SECONDS:-300}" || return 1
    CAPGO_MAESTRO_IOS_DRIVER_PENDING=0
  fi
}

start_live_driver() {
  local flow_seconds="$1"
  # Use the same private xcrun wrapper for driver setup and the Maestro CLI.
  PATH="$IOS_MAESTRO_BIN_DIR:$PATH" CAPGO_DRIVER_LOG_DIR="$RESULTS_DIR" run_ios_driver_startup "$flow_seconds" bash \
    "$ROOT_DIR/scripts/maestro/start-ios-smoke-driver.sh" "$SIMULATOR_ID" "$IOS_MAESTRO_BIN_DIR" \
    "$CAPGO_MAESTRO_LIVE_DRIVER_DIR" || return $?
  IOS_LIVE_DRIVER_READY=1
}

wait_for_direct_webview() {
  local scenario="$1" after="$2" poll state
  local url="$HOST_SERVER_URL/api/control/state?scenario=$scenario&waitForAppliedBundle=1&readyAfterMs=$after"
  # Give the first WebView the CPU during the example app's 20s ready
  # window. The server long-polls for up to 5s. Missing telemetry must
  # still reach the real UI assertion, never stand in for it.
  local end=$((SECONDS + 20))
  for ((poll=0; poll<4; poll++)); do
    local remaining=$((end - SECONDS))
    (( remaining > 0 )) || break
    state=$(curl -fsS --max-time "$remaining" "$url") || break
    if jq -e --argjson after "$after" '.debug.readyLaunchMs > $after and .debug.lastReadyVersion == .activeRelease' <<<"$state" >/dev/null; then
      break
    fi
  done
  return 0
}

run_flow() {
  local label="$1"
  local flow_path="$2"
  shift 2
  local flow_results_root="$RESULTS_DIR/$label"
  local flow_results_dir=""
  local -a maestro_args=()
  local attempt=1
  local env_arg=""
  local output_file=""
  local status=0

  while [[ $# -gt 0 ]]; do
    env_arg="$1"
    maestro_args+=("-e" "$env_arg")
    shift
  done

  mkdir -p "$flow_results_root"
  await_ios_bootstrap_driver || return 1
  local -a flow_env=("${IOS_MAESTRO_ENV[@]}")
  local flow_timeout
  if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" ]]; then
    flow_env+=("USE_XCODE_TEST_RUNNER=1")
    # The cold WebView must acknowledge the direct update while the JVM
    # starts. Yield CPU in the CLI only, leaving XCTest and the app alone.
    if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "$label" == *-first-release ]]; then
      # Darwin background policy also yields disk I/O while WebKit loads
      # the downloaded resources. Keep nice as the portable fallback.
      if [[ -x /usr/sbin/taskpolicy ]]; then
        flow_env+=(/usr/sbin/taskpolicy -b)
      else
        flow_env+=(nice -n 10)
      fi
    fi
  fi
  while [[ $attempt -le $MAESTRO_TEST_RETRIES ]]; do
    flow_timeout=$MAESTRO_TIMEOUT_SECONDS
    if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" && "${IOS_LIVE_DRIVER_READY:-0}" != 1 ]]; then
      local driver_start=$SECONDS
      start_live_driver "$flow_timeout" || return $?
      flow_timeout=$((flow_timeout - (SECONDS - driver_start)))
      (( flow_timeout > 0 )) || return 124
    fi
    if [[ "${install_after_driver:-0}" == 1 ]]; then
      local install_start=$SECONDS
      reinstall_example_app "$flow_timeout" || return $?
      install_after_driver=0
      flow_timeout=$((flow_timeout - (SECONDS - install_start)))
      (( flow_timeout > 0 )) || return 124
      # Both installs can leave WebKit competing with first-boot services.
      # Recheck before starting the updater's non-repeatable launch window.
      if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]; then
        local check_start=$SECONDS
        run_ios_cancellable "$flow_timeout" startup env CAPGO_IOS_RUNNER_ENVIRONMENT=github-hosted python3 -u \
          "$ROOT_DIR/scripts/maestro/ios-simulator-ready.py" --before-launch "$SIMULATOR_ID" || return $?
        flow_timeout=$((flow_timeout - (SECONDS - check_start)))
        (( flow_timeout > 0 )) || return 124
      fi
    fi
    # Fresh direct-update installs need no privacy grants. Start the update
    # after XCTest is ready and charge prelaunch to the same budget.
    local launch_ms=0
    if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" && "$label" == *-first-release ]]; then
      local launch_start=$SECONDS
      launch_ms=$(python3 -c 'import time; print(time.time_ns() // 1000000)') || return 1
      launch_example_app "$flow_timeout" || return $?
      if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted ]] && (( flow_timeout - (SECONDS - launch_start) > 20 )); then
        wait_for_direct_webview "${label%-first-release}" "$launch_ms"
      fi
      flow_timeout=$((flow_timeout - (SECONDS - launch_start)))
      (( flow_timeout > 0 )) || return 124
    fi
    # Keep earlier failures even when a retry or an outer edge-case attempt is cancelled.
    flow_results_dir="$(mktemp -d "$flow_results_root/attempt-${attempt}.XXXXXX")"
    output_file="$flow_results_dir/console.log"

    echo "Running iOS Maestro flow: ${label} (attempt ${attempt}/${MAESTRO_TEST_RETRIES})"

    IOS_DRIVER_USED_BY_FLOW=1
    set +e
    local -a test_args=(--config "$MAESTRO_WORKSPACE_CONFIG" -p ios --device "$SIMULATOR_ID" --no-reinstall-driver)
    if ((${#maestro_args[@]} > 0)); then
      test_args+=("${maestro_args[@]}")
    fi
    if [[ "$label" == *-first-release ]]; then
      test_args+=(-e "PRELAUNCH_MS=$launch_ms")
    fi
    test_args+=("$flow_path" --format junit --output "$flow_results_dir/junit.xml"
      --debug-output "$flow_results_dir/debug" --flatten-debug-output --test-output-dir "$flow_results_dir/artifacts")
    run_with_timeout "$flow_timeout" "${flow_env[@]}" maestro test "${test_args[@]}" 2>&1 | tee "$output_file"
    status=${PIPESTATUS[0]}
    set -e

    if [[ $status -eq 0 ]]; then
      return 0
    fi

    if [[ "$label" != edge-kill-download-recovery && $status -eq 124 ]] && maestro_cli_reported_pass "$output_file"; then
      echo "Maestro flow passed but CLI teardown exceeded ${flow_timeout}s; resetting iOS driver." >&2
      reset_ios_maestro_driver
      return 0
    fi

    if [[ $status -eq 124 ]]; then
      echo "Maestro flow timed out after ${flow_timeout} seconds: ${flow_path}" >&2
    fi

    if [[ $attempt -lt $MAESTRO_TEST_RETRIES ]] && {
      [[ $status -eq 124 ]] || flow_has_retryable_failure "$output_file" "$flow_results_dir/debug/maestro.log"
    }; then
      echo "Retrying iOS Maestro flow after simulator/XCTest instability: ${flow_path}" >&2
      run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID"
      reset_ios_maestro_driver
      boot_simulator
      reinstall_example_app
      sleep 5
      attempt=$((attempt + 1))
      continue
    fi

    return "$status"
  done

  return 1
}

regex_escape_for_maestro() {
  python3 - "$1" <<'PY'
import re
import sys

print(re.escape(sys.argv[1]))
PY
}

regex_contains_for_maestro() {
  printf '.*%s.*' "$(regex_escape_for_maestro "$1")"
}

run_core_assert() {
  local label="$1"
  local build_label="$2"
  local scenario_line="$3"
  local direct_update_line="$4"
  local auto_update_enabled_line="$5"
  local auto_update_available_line="$6"
  local notify_ready_line="$7"
  local current_source_line="$8"
  local current_version_line="$9"
  local summary_pattern=""
  summary_pattern="$(edge_summary_pattern \
    "$build_label" \
    "$scenario_line" \
    "$direct_update_line" \
    "$auto_update_enabled_line" \
    "$auto_update_available_line" \
    "$notify_ready_line" \
    "$current_source_line" \
    "$current_version_line")" || return 1

  run_flow \
    "$label" \
    "$ROOT_DIR/.maestro/ios/assert-live-update-summary.yaml" \
    "HOST_SERVER_URL=$HOST_SERVER_URL" \
    "SCENARIO_ID=$scenario_id" \
    "SUMMARY_PATTERN=$summary_pattern"
}

run_on_launch_assert() {
  local builtin_label="$1"
  local builtin_version="$2"
  local first_release="$3"
  local applied_pattern=""
  local queued_pattern=""

  applied_pattern="$(edge_summary_pattern \
    "Build label: $first_release" \
    'Scenario: on-launch' \
    'Direct update mode: onLaunch' \
    "$ASSERT_AUTO_UPDATE_ENABLED" \
    "$ASSERT_AUTO_UPDATE_AVAILABLE" \
    "Notify app ready: ok ($first_release)" \
    "$ASSERT_SOURCE_DOWNLOADED" \
    "Current bundle version: $first_release" \
    'Next bundle version: none')" || return 1
  queued_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    'Scenario: on-launch' \
    'Direct update mode: onLaunch' \
    "$ASSERT_AUTO_UPDATE_ENABLED" \
    "$ASSERT_AUTO_UPDATE_AVAILABLE" \
    "Notify app ready: ok ($builtin_version)" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Current bundle version: $builtin_version" \
    "Next bundle version: $first_release" \
    "Last completed download: $first_release")" || return 1

  run_flow \
    'on-launch-first-release' \
    "$ROOT_DIR/.maestro/ios/live-update-on-launch.yaml" \
    "APPLIED_PATTERN=$applied_pattern" \
    "HOST_SERVER_URL=$HOST_SERVER_URL" \
    "QUEUED_PATTERN=$queued_pattern"
}

run_download_assert() {
  local label="$1"
  local build_label="$2"
  local scenario_line="$3"
  local direct_update_line="$4"
  local auto_update_enabled_line="$5"
  local auto_update_available_line="$6"
  local notify_ready_line="$7"
  local current_source_line="$8"
  local current_version_line="$9"
  local next_version_line="${10}"
  local last_download_line="${11}"

  run_flow \
    "$label" \
    "$ROOT_DIR/.maestro/ios/assert-live-update-download.yaml" \
    "BUILD_LABEL=$(regex_contains_for_maestro "$build_label")" \
    "SCENARIO_LINE=$(regex_contains_for_maestro "$scenario_line")" \
    "DIRECT_UPDATE_LINE=$(regex_contains_for_maestro "$direct_update_line")" \
    "AUTO_UPDATE_ENABLED_LINE=$(regex_contains_for_maestro "$auto_update_enabled_line")" \
    "AUTO_UPDATE_AVAILABLE_LINE=$(regex_contains_for_maestro "$auto_update_available_line")" \
    "NOTIFY_READY_LINE=$(regex_contains_for_maestro "$notify_ready_line")" \
    "CURRENT_SOURCE_LINE=$(regex_contains_for_maestro "$current_source_line")" \
    "CURRENT_VERSION_LINE=$(regex_contains_for_maestro "$current_version_line")" \
    "NEXT_VERSION_LINE=$(regex_contains_for_maestro "$next_version_line")" \
    "LAST_DOWNLOAD_LINE=$(regex_contains_for_maestro "$last_download_line")"
}

run_combined_deferred_flow() {
  local scenario_id="$1"
  local builtin_label="$2"
  local builtin_version="$3"
  local first_release="$4"

  run_flow \
    "${scenario_id}-flow" \
    "$ROOT_DIR/.maestro/ios/live-update-deferred.yaml" \
    "HOST_SERVER_URL=$HOST_SERVER_URL" \
    "SCENARIO_ID=$scenario_id" \
    "BUILTIN_BUILD_LABEL=$(regex_contains_for_maestro "Build label: $builtin_label")" \
    "FIRST_BUILD_LABEL=$(regex_contains_for_maestro "Build label: $first_release")" \
    "SCENARIO_LINE=$(regex_contains_for_maestro 'Scenario: deferred')" \
    "DIRECT_UPDATE_LINE=$(regex_contains_for_maestro 'Direct update mode: false')" \
    "AUTO_UPDATE_ENABLED_LINE=$(regex_contains_for_maestro "$ASSERT_AUTO_UPDATE_ENABLED")" \
    "AUTO_UPDATE_AVAILABLE_LINE=$(regex_contains_for_maestro "$ASSERT_AUTO_UPDATE_AVAILABLE")" \
    "BUILTIN_NOTIFY_READY_LINE=$(regex_contains_for_maestro "Notify app ready: ok ($builtin_version)")" \
    "FIRST_NOTIFY_READY_LINE=$(regex_contains_for_maestro "Notify app ready: ok ($first_release)")" \
    "BUILTIN_SOURCE_LINE=$(regex_contains_for_maestro "$ASSERT_SOURCE_BUILTIN")" \
    "DOWNLOADED_SOURCE_LINE=$(regex_contains_for_maestro "$ASSERT_SOURCE_DOWNLOADED")" \
    "BUILTIN_VERSION_LINE=$(regex_contains_for_maestro "Current bundle version: $builtin_version")" \
    "FIRST_CURRENT_VERSION_LINE=$(regex_contains_for_maestro "Current bundle version: $first_release")" \
    "FIRST_NEXT_VERSION_LINE=$(regex_contains_for_maestro "Next bundle version: $first_release")" \
    "FIRST_LAST_DOWNLOAD_LINE=$(regex_contains_for_maestro "Last completed download: $first_release")"
}

build_and_install_scenario() {
  local scenario_id="$1"

  if [[ "$SKIP_BUILD" != "1" ]]; then
    bun "$ROOT_DIR/scripts/maestro/prepare-ios-scenario.mjs" "$scenario_id"
    clear_swiftpm_capacitor_artifact_cache

    set_ios_example_container "$EXAMPLE_DIR"
    xcodebuild \
      "${IOS_EXAMPLE_CONTAINER[@]}" \
      -scheme App \
      -configuration Debug \
      -destination "id=$SIMULATOR_ID" \
      -derivedDataPath "$DERIVED_DATA_PATH" \
      build
  fi

  reinstall_example_app
}

launch_example_app() {
  # The app's first launch must not race the driver prewarm: while the XCUITest runner was still
  # starting, the app's update check and stats reached the fake server about a minute late, the
  # plugin reported timeout_error, and edge-kill-download never saw the bundle download start.
  await_ios_bootstrap_driver || return 1
  # A blocked launch can otherwise consume the entire recovery window.
  local started_at=$SECONDS
  # Install can return before the device resolves the bundle ID. Poll only
  # registration, then launch once under the same deadline, even on failure.
  echo "Waiting for $APP_ID registration on $SIMULATOR_ID"
  local limit=90 remaining_seconds="${1:-90}"
  if (( remaining_seconds < limit )); then limit=$remaining_seconds; fi
  run_ios_cancellable "$limit" startup bash -ec '
    until app=$(xcrun simctl get_app_container "$1" "$2" app 2>/dev/null) &&
      [[ -n "$app" && -f "$app/Info.plist" ]]; do
      sleep 0.5
    done
    echo "Registered $2 after ${SECONDS}s, launching on $1"
    exec xcrun simctl launch "$1" "$2"
  ' edge-launch "$SIMULATOR_ID" "$APP_ID" || return $?
  echo "Launched $APP_ID in $((SECONDS - started_at))s"
}

# Simulator apps are host processes under the device's data directory.
example_app_pids() {
  pgrep -f "Devices/${SIMULATOR_ID}/data/Containers/Bundle/Application/[^ ]*/App\.app/App" || true
}

# SIGKILL, like the OS killing the app. simctl terminate can hang while the Maestro driver is
# attached and leave the app running, which would turn the next cold launch into a resume.
kill_example_app() {
  local pids=""

  echo "Killing ${APP_ID} on the simulator"
  pids="$(example_app_pids)"
  if [[ -n "$pids" ]]; then
    # shellcheck disable=SC2086
    kill -9 $pids >/dev/null 2>&1 || true
  else
    run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" "$APP_ID"
  fi

  for _ in $(seq 1 20); do
    if [[ -z "$(example_app_pids)" ]]; then
      return 0
    fi
    sleep 0.5
  done

  echo "${APP_ID} is still running after the kill." >&2
  return 1
}

# Builds a Maestro regex over the pinned E2E summary line; fragments must follow its field order.
edge_summary_pattern() {
  # Start one interpreter per summary, not one per field on a busy simulator host.
  python3 - "$@" <<'PYTHON'
import re
import sys

print(".*Harness: ready.*" + "".join(re.escape(field) + ".*" for field in sys.argv[1:]))
PYTHON
}

run_edge_case_once() {
  local edge_case_id="$1"
  local app_scenario=""
  local scenario_config=""
  local builtin_label=""
  local builtin_version=""
  local first_release=""
  local direct_update_line=""

  app_scenario="$(edge_case_app_scenario "$edge_case_id")" || return 1
  scenario_config="$(load_scenario_config "$app_scenario")" || return 1
  IFS=$'\t' read -r builtin_label builtin_version first_release _ <<<"$scenario_config"

  if [[ "$app_scenario" == "edge-direct" ]]; then
    direct_update_line='Direct update mode: always'
  else
    direct_update_line='Direct update mode: false'
  fi

  control_server reset "$app_scenario" || return 1
  apply_edge_case_fault "$edge_case_id" "$app_scenario" || return 1
  # On a fresh hosted simulator let XCTest take the first foreground
  # launch before installing another bundle into LaunchServices.
  local defer_install=0
  if [[ "${ASSUME_CLEAN_INSTALL:-0}" == 1 && -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" ]]; then
    defer_install=1
  else
    reinstall_example_app || return 1
  fi
  # Replace a used session before the first launch. Resetting after the
  # kill-download relaunch can crash the app during recovery.
  if [[ "$IOS_DRIVER_USED_BY_FLOW" == 1 ]]; then
    reset_ios_maestro_driver || return 1
  fi
  # Registration alone does not establish foreground readiness. Start
  # XCTest before launching the app and reuse it across the app kill.
  local recovery_timeout="$MAESTRO_TIMEOUT_SECONDS"
  if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" && "$IOS_LIVE_DRIVER_READY" == 0 ]]; then
    await_ios_bootstrap_driver || return 1
    local driver_start=$SECONDS
    start_live_driver "$recovery_timeout" || return $?
    recovery_timeout=$((recovery_timeout - (SECONDS - driver_start)))
    (( recovery_timeout > 0 )) || return 124
  fi
  if (( defer_install )); then
    local install_start=$SECONDS
    reinstall_example_app "$recovery_timeout" || return $?
    recovery_timeout=$((recovery_timeout - (SECONDS - install_start)))
    (( recovery_timeout > 0 )) || return 124
  fi
  launch_example_app || return 1
  wait_for_edge_case_fault_hit "$edge_case_id" "$app_scenario" || return 1
  assert_edge_case_failure_contained "$edge_case_id" "$app_scenario" || return 1

  if [[ "$edge_case_id" == "edge-kill-download" ]]; then
    kill_example_app || return 1
    wait_for_server_condition "$app_scenario" 'server saw the killed download disconnect' 'downloads.aborted >= 1' 60 || return 1
    set_server_fault "$app_scenario" bundle none || return 1
  elif [[ "$edge_case_id" == "edge-network-drop" ]]; then
    # Restore the bundle endpoint before the recovery flow so the deferred download can finish
    # inside the Maestro flow timeout (same timing as the Android edge-network-drop path).
    set_server_fault "$app_scenario" bundle none || return 1
  elif [[ "$edge_case_id" == "edge-offline-check" ]]; then
    # Match Android: bring the update endpoint back before recovery, while the Maestro flow still
    # proves the builtin state from the failed check.
    set_server_fault "$app_scenario" update none || return 1
  elif [[ "$edge_case_id" == "edge-corrupt-bundle" ]]; then
    set_server_fault "$app_scenario" bundle none || return 1
    set_server_fault "$app_scenario" update none || return 1
  fi

  local builtin_pattern=""
  builtin_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    "Scenario: $app_scenario" \
    "$direct_update_line" \
    "Notify app ready: ok ($builtin_version)" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Current bundle version: $builtin_version")" || return 1

  if [[ "$edge_case_id" != "edge-kill-download" ]]; then
    # The failed update must leave the builtin bundle running with nothing queued.
    builtin_pattern="${builtin_pattern}$(regex_escape_for_maestro 'Next bundle version: none').*"
  fi

  local applied_pattern=""
  applied_pattern="$(edge_summary_pattern \
    "Build label: $first_release" \
    "Scenario: $app_scenario" \
    "$direct_update_line" \
    "Notify app ready: ok ($first_release)" \
    "$ASSERT_SOURCE_DOWNLOADED" \
    "Current bundle version: $first_release")" || return 1

  local downloaded_pattern=""
  downloaded_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    "Scenario: $app_scenario" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Next bundle version: $first_release")" || return 1

  if [[ "$app_scenario" == "edge-direct" ]]; then
    MAESTRO_TIMEOUT_SECONDS="$recovery_timeout" run_flow "${edge_case_id}-recovery" "$ROOT_DIR/.maestro/ios/edge-case-recover-direct.yaml" \
      "CAPGO_MAESTRO_SUMMARY_WAIT_MS=$CAPGO_MAESTRO_SUMMARY_WAIT_MS" \
      "HOST_SERVER_URL=$HOST_SERVER_URL" \
      "SCENARIO_ID=$app_scenario" \
      "BUILTIN_PATTERN=$builtin_pattern" \
      "DOWNLOADED_PATTERN=$downloaded_pattern" \
      "APPLIED_PATTERN=$applied_pattern" || return 1
  else
    MAESTRO_TIMEOUT_SECONDS="$recovery_timeout" run_flow "${edge_case_id}-recovery" "$ROOT_DIR/.maestro/ios/edge-case-recover-deferred.yaml" \
      "CAPGO_MAESTRO_SUMMARY_WAIT_MS=$CAPGO_MAESTRO_SUMMARY_WAIT_MS" \
      "HOST_SERVER_URL=$HOST_SERVER_URL" \
      "EDGE_CASE_ID=$edge_case_id" \
      "SCENARIO_ID=$app_scenario" \
      "BUILTIN_PATTERN=$builtin_pattern" \
      "DOWNLOADED_PATTERN=$downloaded_pattern" \
      "APPLIED_PATTERN=$applied_pattern" || return 1
  fi

  assert_edge_case_recovered "$edge_case_id" "$app_scenario" || return 1
  return 0
}

run_edge_case() {
  local edge_case_id="$1"
  local attempt=1
  local previous_retries="$MAESTRO_TEST_RETRIES"

  # A case cannot resume midway, so flow-level retries (which reinstall the app) are disabled and
  # every retry restarts the whole case from a clean install and fresh server state.
  MAESTRO_TEST_RETRIES=1

  while [[ $attempt -le $EDGE_CASE_RETRIES ]]; do
    echo "Running iOS edge case: ${edge_case_id} (attempt ${attempt}/${EDGE_CASE_RETRIES})"

    if run_edge_case_once "$edge_case_id"; then
      MAESTRO_TEST_RETRIES="$previous_retries"
      return 0
    fi

    if [[ $attempt -lt $EDGE_CASE_RETRIES ]]; then
      echo "iOS edge case ${edge_case_id} failed; retrying from a clean install." >&2
      kill_example_app || true
      reset_ios_maestro_driver
      boot_simulator || true
      sleep 5
    fi

    attempt=$((attempt + 1))
  done

  MAESTRO_TEST_RETRIES="$previous_retries"
  echo "iOS edge case ${edge_case_id} failed after ${EDGE_CASE_RETRIES} attempts." >&2
  return 1
}

run_scenario() {
  local scenario_id="$1"
  local scenario_config=""
  local builtin_label=""
  local builtin_version=""
  local first_release=""
  local second_release=""

  if ! is_supported_scenario "$scenario_id"; then
    echo "Unknown Maestro scenario selection: $scenario_id" >&2
    return 1
  fi

  if is_edge_case "$scenario_id"; then
    echo "=== Running iOS Maestro edge case: $scenario_id ==="
    # Each attempt reinstalls the app itself, so only build here.
    if [[ "$SKIP_BUILD" != "1" ]]; then
      build_and_install_scenario "$(edge_case_app_scenario "$scenario_id")"
    fi
    run_edge_case "$scenario_id"
    echo "=== Completed iOS Maestro edge case: $scenario_id ==="
    if [[ -n "${CI:-}" && "$SKIP_BUILD" != "1" ]]; then
      reset_ios_maestro_driver
    fi
    return 0
  fi

  scenario_config="$(load_scenario_config "$scenario_id")" || return $?
  IFS=$'\t' read -r builtin_label builtin_version first_release second_release _ <<<"$scenario_config"
  echo "=== Running iOS Maestro scenario: $scenario_id ==="

  control_server reset "$scenario_id"
  # Give XCTest the first install on a fresh hosted simulator. The direct
  # flow owns both installs so their elapsed time comes out of one budget.
  local install_after_driver
  case "$scenario_id" in
    always|legacy-true|on-launch|at-install)
      if [[ "$SKIP_BUILD" == 1 && "$ASSUME_CLEAN_INSTALL" == 1 && -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" ]]; then
        install_after_driver=1
      else
        install_after_driver=0
      fi
      ;;
    *) install_after_driver=0 ;;
  esac
  if [[ "$install_after_driver" == 0 ]]; then
    build_and_install_scenario "$scenario_id"
  fi

  case "$scenario_id" in
    deferred)
      run_combined_deferred_flow "$scenario_id" "$builtin_label" "$builtin_version" "$first_release"
      ;;
    always)
      run_core_assert \
        "${scenario_id}-first-release" \
        "Build label: $first_release" \
        'Scenario: always' \
        'Direct update mode: always' \
        "$ASSERT_AUTO_UPDATE_ENABLED" \
        "$ASSERT_AUTO_UPDATE_AVAILABLE" \
        "Notify app ready: ok ($first_release)" \
        "$ASSERT_SOURCE_DOWNLOADED" \
        "Current bundle version: $first_release"
      ;;
    legacy-true)
      run_core_assert \
        "${scenario_id}-first-release" \
        "Build label: $first_release" \
        'Scenario: legacy-true' \
        'Direct update mode: true' \
        "$ASSERT_AUTO_UPDATE_ENABLED" \
        "$ASSERT_AUTO_UPDATE_AVAILABLE" \
        "Notify app ready: ok ($first_release)" \
        "$ASSERT_SOURCE_DOWNLOADED" \
        "Current bundle version: $first_release"
      ;;
    at-install)
      run_core_assert \
        "${scenario_id}-first-release" \
        "Build label: $first_release" \
        'Scenario: at-install' \
        'Direct update mode: atInstall' \
        "$ASSERT_AUTO_UPDATE_ENABLED" \
        "$ASSERT_AUTO_UPDATE_AVAILABLE" \
        "Notify app ready: ok ($first_release)" \
        "$ASSERT_SOURCE_DOWNLOADED" \
        "Current bundle version: $first_release"
      ;;
    on-launch)
      run_on_launch_assert "$builtin_label" "$builtin_version" "$first_release"
      ;;
    manual-zip)
      run_flow "${scenario_id}-flow" "$ROOT_DIR/.maestro/ios/manual-zip-flow.yaml"
      ;;
    manual-zip-config-guards)
      run_flow "${scenario_id}-flow" "$ROOT_DIR/.maestro/ios/manual-zip-config-guards-flow.yaml"
      ;;
    manual-manifest)
      run_flow "${scenario_id}-flow" "$ROOT_DIR/.maestro/ios/manual-manifest-flow.yaml"
      assert_server_debug_state manual-manifest '
const state = JSON.parse(process.argv[1]);
const scenarioId = process.argv[2];
const failures = [];
const debug = state.debug ?? {};
const requestCounts = debug.requestCounts ?? {};
const updateRequestUrl = debug.lastUpdateRequest?.url ?? "";

function expect(condition, message) {
  if (!condition) {
    failures.push(message);
  }
}

expect(state.activeRelease === "manual-manifest-v2", "fake server did not advance to the second manifest release");
expect(updateRequestUrl.includes("/api/updates/manual-manifest"), "missing manifest update request");
expect((requestCounts.update ?? 0) >= 2, "expected repeated manifest update checks");
expect((requestCounts.manifestFile ?? 0) >= 2, "expected manifest file downloads");
expect((requestCounts.stats ?? 0) >= 1, "expected manifest stats traffic");

if (failures.length) {
  console.error(`Server assertions failed for ${scenarioId}:`);
  for (const failure of failures) {
    console.error(`- ${failure}`);
  }
  process.exit(1);
}
'
      ;;
  esac

  echo "=== Completed iOS Maestro scenario: $scenario_id ==="
  if [[ -n "${CI:-}" && "$SKIP_BUILD" != "1" ]]; then
    reset_ios_maestro_driver
  fi
  return 0
}

run_selected_scenarios() {
  local scenario_id

  if [[ "$SCENARIO_SELECTION" == "all" ]]; then
    for scenario_id in "${SCENARIO_SEQUENCE[@]}"; do
      run_scenario "$scenario_id"
    done
    return 0
  fi

  run_scenario "$SCENARIO_SELECTION"
  return 0
}

validate_results_dir() {
  local resolved_results_dir=""
  local resolved_default_results_dir=""
  local resolved_artifact_dir=""
  local resolved_root_dir=""
  local resolved_home_dir=""
  local resolved_example_dir=""

  if [[ -z "$RESULTS_DIR" ]]; then
    echo "Refusing to delete unsafe Maestro results directory: $RESULTS_DIR" >&2
    exit 1
  fi

  resolved_results_dir="$(resolve_path "$RESULTS_DIR")"
  resolved_default_results_dir="$(resolve_path "$ROOT_DIR/maestro-results-ios-live-update")"
  resolved_artifact_dir="$(resolve_path "$ARTIFACT_DIR")"
  resolved_root_dir="$(resolve_path "$ROOT_DIR")"
  resolved_home_dir="$(resolve_path "$HOME")"
  resolved_example_dir="$(resolve_path "$EXAMPLE_DIR")"

  case "$resolved_results_dir" in
    "/"|"$resolved_home_dir"|"$resolved_root_dir"|"$resolved_artifact_dir"|"$resolved_example_dir")
      echo "Refusing to delete unsafe Maestro results directory: $RESULTS_DIR" >&2
      exit 1
      ;;
  esac

  case "$resolved_results_dir" in
    "$resolved_default_results_dir"|"$resolved_default_results_dir"/*|"$resolved_artifact_dir"/*)
      RESULTS_DIR="$resolved_results_dir"
      return 0
      ;;
  esac

  echo "Refusing to delete Maestro results outside allowed paths: $RESULTS_DIR" >&2
  exit 1
}

if ! command -v maestro >/dev/null 2>&1; then
  echo "Maestro CLI is required. Install it with https://maestro.mobile.dev/getting-started/installing-maestro." >&2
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

if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required to communicate with the fake Capgo server." >&2
  exit 1
fi

if ! command -v lsof >/dev/null 2>&1; then
  echo "lsof is required to detect stale fake Capgo server processes." >&2
  exit 1
fi

if [[ "$SCENARIO_SELECTION" != "all" ]] && ! is_supported_scenario "$SCENARIO_SELECTION"; then
  echo "Unknown Maestro scenario selection: $SCENARIO_SELECTION" >&2
  exit 1
fi

if [[ "$WAIT_FOR_BOOT" != "1" && -z "${SIMULATOR_ID:-}" ]]; then
  echo "No available iPhone simulator found. Please install one via Xcode." >&2
  exit 1
fi

mkdir -p "$ARTIFACT_DIR"
validate_results_dir
rm -rf -- "$RESULTS_DIR"
mkdir -p "$RESULTS_DIR"

echo "Using iOS device server URL: $DEVICE_SERVER_URL"

if [[ "$WAIT_FOR_BOOT" == "1" || "${CAPGO_MAESTRO_IOS_BOOTSTRAPPED:-0}" == "1" ]]; then
  # The CI bootstrap owns simulator startup and animation settings.
  :
elif [[ "${CAPGO_MAESTRO_IOS_SKIP_BOOT:-0}" == "1" ]]; then
  xcrun simctl boot "$SIMULATOR_ID" >/dev/null 2>&1 || true
  "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$SIMULATOR_ID"
else
  boot_simulator
fi

cd "$ROOT_DIR"

if [[ "$SKIP_BUILD" == "1" || "$SKIP_BUNDLE_BUILD" == "1" ]]; then
  assert_prebuilt_maestro_assets
else
  if ! command -v bun >/dev/null 2>&1; then
    echo "bun is required to build Maestro web assets locally." >&2
    exit 1
  fi
  if [[ ! -d node_modules ]]; then
    bun install
  fi

  bun "$ROOT_DIR/scripts/maestro/build-bundles.mjs" "$SCENARIO_SELECTION"
fi

# Prepare the server and assets while CoreSimulator starts. Only installation needs the device.
start_fake_server
if [[ "$WAIT_FOR_BOOT" == "1" ]]; then
  SIMULATOR_ID="$("$ROOT_DIR/scripts/maestro/ios-ci-bootstrap.sh" wait-boot-id 300)"
  [[ -n "$SIMULATOR_ID" ]] || exit 1
  CAPGO_MAESTRO_IOS_DRIVER_PENDING=1
fi

run_selected_scenarios
