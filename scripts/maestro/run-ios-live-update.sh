#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAESTRO_WORKSPACE_CONFIG="$ROOT_DIR/.maestro/config.yaml"
IOS_DRIVER_USED_BY_FLOW=0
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
SCENARIO_SEQUENCE=(deferred always at-install on-launch manual-zip manual-zip-config-guards manual-manifest)
EDGE_CASE_RETRIES="${CAPGO_MAESTRO_EDGE_CASE_RETRIES:-2}"

# shellcheck source=scripts/maestro/edge-cases.sh
source "$ROOT_DIR/scripts/maestro/edge-cases.sh"
# shellcheck source=scripts/maestro/maestro-cli-pass.sh
source "$ROOT_DIR/scripts/maestro/maestro-cli-pass.sh"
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

if [[ -n "${CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH:-}" ]]; then
  DERIVED_DATA_PATH="$CAPGO_MAESTRO_IOS_DERIVED_DATA_PATH"
else
  DERIVED_DATA_PATH="$(mktemp -d "${TMPDIR:-/tmp}/capgo-maestro-ios-derived-data.XXXXXX")"
fi

WAIT_FOR_BOOT="${CAPGO_MAESTRO_IOS_WAIT_FOR_BOOT:-0}"
if [[ "$WAIT_FOR_BOOT" == "1" ]]; then
  SIMULATOR_ID=""
else
  SIMULATOR_ID="${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-$(default_simulator_id)}"
fi
APP_PATH="${CAPGO_MAESTRO_IOS_APP_PATH:-$DERIVED_DATA_PATH/Build/Products/Debug-iphonesimulator/App.app}"

maestro_runtime_js() {
  if command -v bun >/dev/null 2>&1 && [[ "${CAPGO_MAESTRO_PREFER_BUN_JS:-0}" == "1" ]]; then
    bun "$@"
    return
  fi
  node "$@"
}

# Maestro lists every Android device before each iOS run (avdmanager list avd, adb start-server,
# emulator -list-avds) whenever it can reach an Android SDK. On macOS CI runners that cold probe
# took 30-90 s of every iOS job, so iOS runs hide the Android SDK from Maestro.
# Every variable Maestro 2.4.0 reads an Android SDK location from. All are unset for Maestro.
IOS_MAESTRO_ANDROID_SDK_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID)
# The ones that name an SDK install root, whose tree is also removed from PATH. ANDROID_SDK_HOME
# names the parent of .android and can be $HOME, which holds Maestro itself (~/.maestro/bin).
IOS_MAESTRO_ANDROID_SDK_ROOT_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK ANDROID)

ios_maestro_path() {
  local entry=""
  local filtered=""
  local sdk_var=""
  local sdk_dir=""
  local hidden=0
  local -a entries=()
  local -a kept=()

  # The extra ':' keeps a trailing empty field, which read would otherwise drop. Empty fields
  # (the working directory) are kept like any other entry.
  IFS=':' read -r -a entries <<< "$PATH:"
  for entry in "${entries[@]}"; do
    hidden=0
    for sdk_var in "${IOS_MAESTRO_ANDROID_SDK_ROOT_VARS[@]}"; do
      sdk_dir="${!sdk_var:-}"
      if [[ -n "$sdk_dir" && ( "$entry" == "${sdk_dir%/}" || "$entry" == "${sdk_dir%/}/"* ) ]]; then
        hidden=1
        break
      fi
    done
    if ((hidden)) || [[ "$entry" == */platform-tools || "$entry" == */platform-tools/ ]]; then
      continue
    fi
    kept+=("$entry")
  done
  filtered="$(IFS=':'; printf '%s' "${kept[*]}")"
  printf '%s\n' "$filtered"
}

# Maestro also lists physical iPhones with `xcrun devicectl list devices` before it picks the
# simulator. On hosted macOS runners each call took 15-60 s, and warming devicectl up first did
# not help. These runs only target a simulator, so Maestro gets an xcrun that answers that one
# query with no devices and forwards every other call to the real xcrun.
IOS_MAESTRO_BIN_DIR="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-maestro-bin.XXXXXX")"
write_ios_maestro_xcrun() {
  local bin_dir="$1"

  cat >"$bin_dir/xcrun" <<'XCRUN'
#!/bin/sh
if [ "$#" -eq 5 ] && [ "$1" = devicectl ] && [ "$2" = --json-output ] && [ "$4" = list ] && [ "$5" = devices ]; then
  printf '{"result":{"devices":[]}}\n' >"$3"
  exit 0
fi
exec /usr/bin/xcrun "$@"
XCRUN
  chmod +x "$bin_dir/xcrun"
}
write_ios_maestro_xcrun "$IOS_MAESTRO_BIN_DIR"

IOS_MAESTRO_ENV=(env)
for ios_maestro_sdk_var in "${IOS_MAESTRO_ANDROID_SDK_VARS[@]}"; do
  IOS_MAESTRO_ENV+=(-u "$ios_maestro_sdk_var")
done
IOS_MAESTRO_ENV+=("PATH=$IOS_MAESTRO_BIN_DIR:$(ios_maestro_path)")
# Maestro probes the Android SDK on every run, even with `-p ios`: it starts avdmanager several
# times through ANDROID_HOME and friends, which costs tens of seconds per call on CI runners.
# These iOS-only scripts never need the Android SDK, so hide it. This runs only after
# ios_maestro_path has read the SDK roots to drop their directories from Maestro's PATH.
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID

# Prints how long Maestro spent before selecting the device and before the first flow step.
report_maestro_startup() {
  local debug_log="$1"

  [[ -f "$debug_log" ]] || return 0
  awk '
    function seconds(stamp, parts) {
      split(stamp, parts, ":")
      return parts[1] * 3600 + parts[2] * 60 + parts[3]
    }
    # Seconds since the first line, across one midnight.
    function since_start(stamp, elapsed) {
      elapsed = seconds(stamp) - start
      return elapsed < 0 ? elapsed + 86400 : elapsed
    }
    NR == 1 { start = seconds($1); has_start = 1 }
    !has_selected && /Selected device/ { selected = since_start($1); has_selected = 1 }
    !has_flow && /Running flow/ { flow = since_start($1); has_flow = 1 }
    END {
      if (has_start && has_selected) {
        printf "Maestro startup: device selection %.0fs", selected
        if (has_flow) printf ", first flow step %.0fs", flow
        printf "\n"
      }
    }
  ' "$debug_log" || true
}

XCTEST_RUNNER_LOG_DIR="${CAPGO_MAESTRO_XCTEST_RUNNER_LOG_DIR:-$HOME/Library/Logs/maestro/xctest_runner_logs}"

# Copies the XCTest driver logs of the flow attempt into its debug dir: the logs Maestro wrote after
# the marker file or, when the attempt started no driver and its driver log is unchanged (a driver
# warmed up or left by an earlier attempt, reused with --no-reinstall-driver), the latest driver log.
keep_xctest_runner_logs() {
  local marker="$1"
  local debug_dir="$2"
  local runner_log=""
  local runner_logs=""

  [[ -d "$XCTEST_RUNNER_LOG_DIR" && -f "$marker" ]] || return 0
  # Diagnostics only: a find error (such as an unreadable subdirectory) must not fail the flow.
  runner_logs="$(find "$XCTEST_RUNNER_LOG_DIR" -type f -name 'xctest_runner_*.log' -newer "$marker" 2>/dev/null | sort || true)"
  if [[ -z "$runner_logs" ]]; then
    # Log names start with the driver start time, so the last one is the driver in use.
    runner_logs="$(find "$XCTEST_RUNNER_LOG_DIR" -type f -name 'xctest_runner_*.log' 2>/dev/null | sort | tail -n 1 || true)"
  fi
  [[ -n "$runner_logs" ]] || return 0
  mkdir -p "$debug_dir"
  while IFS= read -r runner_log; do
    cp "$runner_log" "$debug_dir/" || true
    report_xctest_runner_startup "$runner_log"
  done <<< "$runner_logs"
  return 0
}

# The attempt whose Maestro run is in progress, so a cancellation can still keep its runner logs.
ACTIVE_FLOW_RESULTS_DIR=""

# The background job running the active attempt's Maestro pipeline (run_flow waits on it, so a
# cancellation signal is handled at once instead of after Maestro exits).
MAESTRO_JOB_PID=""
# Set while the Maestro job is being started and its PID is not recorded yet.
MAESTRO_JOB_LAUNCHING=0
PENDING_STOP_SIGNAL=""

# Waits (at most about 1 s) until a process is stopped, or gone: kill returns before a signal sent to
# another process takes effect.
wait_until_stopped() {
  local pid="$1"
  local tries=0
  local state=""
  while [[ $tries -lt 50 ]]; do
    state="$(ps -o stat= -p "$pid" 2>/dev/null || true)"
    if [[ -z "$state" || "$state" == *T* ]]; then
      return 0
    fi
    sleep 0.02
    tries=$((tries + 1))
  done
  return 0
}

# Sends TERM to a process and all its descendants, deepest first.
# Each process is frozen, and seen stopped, before its children are listed, so it cannot start one
# (such as Maestro, from the Python launcher) that the listing misses; it then gets TERM and resumes
# to act on it.
kill_process_tree() {
  local pid="$1"
  local child=""
  kill -STOP "$pid" 2>/dev/null || true
  wait_until_stopped "$pid"
  for child in $(pgrep -P "$pid" 2>/dev/null); do
    kill_process_tree "$child"
  done
  kill -TERM "$pid" 2>/dev/null || true
  kill -CONT "$pid" 2>/dev/null || true
}

# INT/TERM handler of run_flow (the runner cancels with INT, then TERM): keeps the active attempt's
# XCTest driver logs, stops its Maestro job, then ends the script with the same signal.
stop_flow_on_signal() {
  local signal="$1"
  if [[ "$MAESTRO_JOB_LAUNCHING" == 1 && -z "$MAESTRO_JOB_PID" ]]; then
    # The job is starting but its PID is not known yet: track_maestro_job finishes this stop.
    PENDING_STOP_SIGNAL="$signal"
    return 0
  fi
  if [[ -n "$ACTIVE_FLOW_RESULTS_DIR" ]]; then
    keep_xctest_runner_logs "$ACTIVE_FLOW_RESULTS_DIR/.maestro-started" "$ACTIVE_FLOW_RESULTS_DIR/debug"
  fi
  if [[ -n "$MAESTRO_JOB_PID" ]]; then
    kill_process_tree "$MAESTRO_JOB_PID"
  fi
  trap - INT TERM
  kill -"$signal" "$$"
}

# Records the Maestro job just started in the background, then finishes a stop that arrived while it
# was starting, so a signal at any point after the launch stops the job.
track_maestro_job() {
  MAESTRO_JOB_PID="$1"
  MAESTRO_JOB_LAUNCHING=0
  if [[ -n "$PENDING_STOP_SIGNAL" ]]; then
    stop_flow_on_signal "$PENDING_STOP_SIGNAL"
  fi
}

# Prints when Maestro's XCTest driver reached each startup step, counted from the xcodebuild start
# (the log file name), so a driver that is not ready in time shows where it stopped.
report_xctest_runner_startup() {
  local runner_log="$1"
  python3 - "$runner_log" <<'PY' || true
import datetime
import pathlib
import re
import sys

path = pathlib.Path(sys.argv[1])
name = re.match(r"xctest_runner_(\d{4}-\d{2}-\d{2}_\d{6})\.log$", path.name)
if not name:
    sys.exit(0)
start = datetime.datetime.strptime(name.group(1), "%Y-%m-%d_%H%M%S")
steps = [
    # xcodebuild can prefix this line ("--- xcodebuild: WARNING:2026-...Runner[...] Running tests...").
    ("runner launched", re.compile(r"(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\.\d+\S* \S*Runner\[\d+:\d+\].*Running tests\.\.\.")),
    ("test suite started", re.compile(r"^Test Suite 'Selected tests' started at (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})")),
    ("driver server started", re.compile(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\.\d+\S* .*\[FlyingFox\] starting server")),
]
found = {}
for line in path.read_text(errors="replace").splitlines():
    for label, pattern in steps:
        match = pattern.search(line)
        if label not in found and match:
            found[label] = datetime.datetime.strptime(match.group(1), "%Y-%m-%d %H:%M:%S")
parts = []
for label, _ in steps:
    if label in found:
        parts.append(f"{label} {(found[label] - start).total_seconds():.0f}s")
    else:
        parts.append(f"{label} not seen")
        break
print(f"Maestro iOS driver ({path.name}): " + ", ".join(parts))
PY
}

cleanup() {
  if [[ -f "$IOS_MAESTRO_BIN_DIR/driver-started" ]]; then
    run_cleanup_command 10 xcrun simctl terminate "$SIMULATOR_ID" dev.mobile.maestro-driver-iosUITests.xctrunner
  fi
  rm -rf "$IOS_MAESTRO_BIN_DIR"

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
# A cancelled CI job sends INT/TERM: exit so the EXIT trap still saves the logs.
trap 'exit 130' INT TERM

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

status = completed.returncode
sys.exit(128 - status if status < 0 else status)
PY
  return $?
}

# shellcheck source=scripts/maestro/ios-driver-timeout.sh
source "$ROOT_DIR/scripts/maestro/ios-driver-timeout.sh"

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
    deferred|always|at-install|on-launch|manual-zip|manual-zip-config-guards|manual-manifest)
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

  xcrun simctl install "$SIMULATOR_ID" "$APP_PATH" || return $?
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
  # Control calls are instant on a healthy fake server: bound them so a hung server fails the step instead of the job.
  if ! curl --silent --show-error --fail --connect-timeout 5 --max-time 15 \
    -X POST "$HOST_SERVER_URL/api/control/$action?scenario=$scenario" >/dev/null; then
    echo "Fake server control request failed or timed out: $action ($scenario)" >&2
    return 1
  fi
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

  APP_MARKETING_VERSION="$(
    xcodebuild \
      -project "$EXAMPLE_DIR/ios/App/App.xcodeproj" \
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
  run_ios_driver_startup "$flow_seconds" bash \
    "$ROOT_DIR/scripts/maestro/start-ios-live-driver.sh" "$SIMULATOR_ID" "$IOS_MAESTRO_BIN_DIR" \
    "$CAPGO_MAESTRO_LIVE_DRIVER_DIR" || return $?
  IOS_LIVE_DRIVER_READY=1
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
  fi
  while [[ $attempt -le $MAESTRO_TEST_RETRIES ]]; do
    flow_timeout=$MAESTRO_TIMEOUT_SECONDS
    if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" && "${IOS_LIVE_DRIVER_READY:-0}" != 1 ]]; then
      local driver_start=$SECONDS
      start_live_driver "$flow_timeout" || return $?
      flow_timeout=$((flow_timeout - (SECONDS - driver_start)))
      (( flow_timeout > 0 )) || return 124
    fi
    # Keep earlier failures even when a retry or an outer edge-case attempt is cancelled.
    flow_results_dir="$(mktemp -d "$flow_results_root/attempt-${attempt}.XXXXXX")"
    output_file="$flow_results_dir/console.log"

    echo "Running iOS Maestro flow: ${label} (attempt ${attempt}/${MAESTRO_TEST_RETRIES})"
    touch "$flow_results_dir/.maestro-started"
    ACTIVE_FLOW_RESULTS_DIR="$flow_results_dir"
    IOS_DRIVER_USED_BY_FLOW=1
    # The startup guard must only see release offers made during this attempt, not before a reinstall.
    if [[ -n "${release_offers_scenario:-}" ]]; then
      control_server clear-release-offers "$release_offers_scenario" || return 1
    fi

    set +e
    # A background job, so INT/TERM run the handler while Maestro still runs. The handlers are only
    # installed for this Maestro attempt: during retry setup (boot, reinstall), a signal ends the
    # script as before instead of waiting for a foreground command to finish.
    trap 'stop_flow_on_signal INT' INT
    trap 'stop_flow_on_signal TERM' TERM
    MAESTRO_JOB_LAUNCHING=1
    (
      if ((${#maestro_args[@]} > 0)); then
        run_with_timeout "$flow_timeout" \
          "${flow_env[@]}" maestro test \
            --config "$MAESTRO_WORKSPACE_CONFIG" \
            -p ios \
            --device "$SIMULATOR_ID" \
            --no-reinstall-driver \
            "${maestro_args[@]}" \
            "$flow_path" \
            --format junit \
            --output "$flow_results_dir/junit.xml" \
            --debug-output "$flow_results_dir/debug" \
            --flatten-debug-output \
            --test-output-dir "$flow_results_dir/artifacts" 2>&1 | tee "$output_file"
      else
        run_with_timeout "$flow_timeout" \
          "${flow_env[@]}" maestro test \
            --config "$MAESTRO_WORKSPACE_CONFIG" \
            -p ios \
            --device "$SIMULATOR_ID" \
            --no-reinstall-driver \
            "$flow_path" \
            --format junit \
            --output "$flow_results_dir/junit.xml" \
            --debug-output "$flow_results_dir/debug" \
            --flatten-debug-output \
            --test-output-dir "$flow_results_dir/artifacts" 2>&1 | tee "$output_file"
      fi
      exit "${PIPESTATUS[0]}"
    ) &
    track_maestro_job "$!"
    wait "$MAESTRO_JOB_PID"
    status=$?
    MAESTRO_JOB_PID=""
    set -e
    # The handlers stay until this attempt's runner logs are kept: a signal here still keeps them.
    report_maestro_startup "$flow_results_dir/debug/maestro.log"
    keep_xctest_runner_logs "$flow_results_dir/.maestro-started" "$flow_results_dir/debug"
    trap - INT TERM
    ACTIVE_FLOW_RESULTS_DIR=""

    if [[ $status -eq 0 ]]; then
      return 0
    fi

    local guard_failure='The update check succeeded \([0-9]+ release offers\), but nothing was applied or queued|Reading the fake server state failed with HTTP [0-9]+|assert-update-check-failed\.js.*FAILED'
    if grep -Eiq "$guard_failure" "$output_file" || {
      [[ -f "$flow_results_dir/debug/maestro.log" ]] && grep -Eiq "$guard_failure" "$flow_results_dir/debug/maestro.log"
    }; then
      echo "Startup guard failed; preserving this attempt." >&2
      return 1
    fi

    if [[ $status -eq 124 ]] && maestro_cli_reported_pass "$output_file"; then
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
    "$current_version_line")"

  run_flow \
    "$label" \
    "$ROOT_DIR/.maestro/ios/assert-live-update-summary.yaml" \
    "SUMMARY_PATTERN=$summary_pattern"
}

# Assert instant-mode activation, including queued fallback and one completed-check retry.
run_startup_update_assert() {
  local scenario_id="$1"
  local direct_update_mode="$2"
  local builtin_label="$3"
  local builtin_version="$4"
  local first_release="$5"
  local applied_pattern=""
  local queued_pattern=""
  local failed_check_pattern=""

  applied_pattern="$(edge_summary_pattern \
    "Build label: $first_release" \
    "Scenario: $scenario_id" \
    "Direct update mode: $direct_update_mode" \
    "$ASSERT_AUTO_UPDATE_ENABLED" \
    "$ASSERT_AUTO_UPDATE_AVAILABLE" \
    "Notify app ready: ok ($first_release)" \
    "$ASSERT_SOURCE_DOWNLOADED" \
    "Current bundle version: $first_release" \
    'Next bundle version: none')"
  queued_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    "Scenario: $scenario_id" \
    "Direct update mode: $direct_update_mode" \
    "$ASSERT_AUTO_UPDATE_ENABLED" \
    "$ASSERT_AUTO_UPDATE_AVAILABLE" \
    "Notify app ready: ok ($builtin_version)" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Current bundle version: $builtin_version" \
    "Next bundle version: $first_release" \
    "Last completed download: $first_release")"
  failed_check_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    "Scenario: $scenario_id" \
    "Direct update mode: $direct_update_mode" \
    "$ASSERT_AUTO_UPDATE_ENABLED" \
    "$ASSERT_AUTO_UPDATE_AVAILABLE" \
    "Notify app ready: ok ($builtin_version)" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Current bundle version: $builtin_version" \
    'Next bundle version: none' \
    'Last completed download: none' \
    "No need update event: $builtin_version")"

  # Scoped to this run_flow invocation: each attempt starts with no recorded release offers.
  release_offers_scenario="$scenario_id" run_flow \
    "${scenario_id}-first-release" \
    "$ROOT_DIR/.maestro/ios/live-update-startup.yaml" \
    "APPLIED_PATTERN=$applied_pattern" \
    "QUEUED_PATTERN=$queued_pattern" \
    "FAILED_CHECK_PATTERN=$failed_check_pattern" \
    "HOST_SERVER_URL=$HOST_SERVER_URL" \
    "SCENARIO_ID=$scenario_id"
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

    xcodebuild \
      -project "$EXAMPLE_DIR/ios/App/App.xcodeproj" \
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
  run_driver_with_timeout 90 bash -ec '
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
  local pattern='.*Harness: ready'
  local fragment

  for fragment in "$@"; do
    pattern="${pattern}.*$(regex_escape_for_maestro "$fragment")"
  done

  printf '%s.*' "$pattern"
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
  reinstall_example_app || return 1
  # Replace a used session before the first launch. Resetting after the
  # kill-download relaunch can crash the app during recovery.
  if [[ "$IOS_DRIVER_USED_BY_FLOW" == 1 ]]; then
    reset_ios_maestro_driver || return 1
  fi
  # Registration and UI queries can succeed while the first foreground launch
  # still stalls. Start the actual recovery XCTest session first and charge
  # its startup to this edge flow only.
  local recovery_timeout="$MAESTRO_TIMEOUT_SECONDS"
  if [[ -n "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" && "$IOS_LIVE_DRIVER_READY" == 0 ]]; then
    await_ios_bootstrap_driver || return 1
    local driver_start=$SECONDS
    start_live_driver "$recovery_timeout" || return $?
    recovery_timeout=$((recovery_timeout - (SECONDS - driver_start)))
    (( recovery_timeout > 0 )) || return 124
  fi
  launch_example_app || return 1

  wait_for_edge_case_fault_hit "$edge_case_id" "$app_scenario" || return 1
  assert_edge_case_failure_contained "$edge_case_id" "$app_scenario" || return 1

  if [[ "$edge_case_id" == "edge-network-drop" ]]; then
    # Wait for the inline Range-resume retries to exhaust and report failure before clearing the
    # fault, so recovery cannot race the dropped attempt and queue the next bundle early.
    wait_for_server_condition "$app_scenario" 'the dropped download failed before recovery' '(stats.download_fail ?? 0) >= 1' 30 || return 1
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
    "Current bundle version: $builtin_version")"

  if [[ "$edge_case_id" == "edge-kill-download" ]]; then
    # Kill the app while the bundle is still streaming, then bring the network back.
    kill_example_app || return 1
    wait_for_server_condition "$app_scenario" 'server saw the killed download disconnect' 'downloads.aborted >= 1' 60 || return 1
    set_server_fault "$app_scenario" bundle none || return 1
    launch_example_app || return 1
  else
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
    "Current bundle version: $first_release")"

  local downloaded_pattern=""
  downloaded_pattern="$(edge_summary_pattern \
    "Build label: $builtin_label" \
    "Scenario: $app_scenario" \
    "$ASSERT_SOURCE_BUILTIN" \
    "Next bundle version: $first_release")"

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
  build_and_install_scenario "$scenario_id"

  case "$scenario_id" in
    deferred)
      run_combined_deferred_flow "$scenario_id" "$builtin_label" "$builtin_version" "$first_release"
      ;;
    always)
      run_startup_update_assert "$scenario_id" always "$builtin_label" "$builtin_version" "$first_release"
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
      run_startup_update_assert "$scenario_id" onLaunch "$builtin_label" "$builtin_version" "$first_release"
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
