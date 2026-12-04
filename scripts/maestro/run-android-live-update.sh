#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck source=scripts/maestro/disable-device-animations.sh
source "$ROOT_DIR/scripts/maestro/disable-device-animations.sh"
MAESTRO_WORKSPACE_CONFIG="$ROOT_DIR/.maestro/config.yaml"
ARTIFACT_DIR="$ROOT_DIR/.maestro-artifacts"
HOST_SERVER_PORT="${CAPGO_MAESTRO_PORT:-3192}"
HOST_TLS_PORT="${CAPGO_MAESTRO_TLS_PORT:-3193}"
HOST_SERVER_URL="${CAPGO_MAESTRO_HOST_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
DEVICE_SERVER_URL="${CAPGO_MAESTRO_DEVICE_BASE_URL:-http://127.0.0.1:${HOST_SERVER_PORT}}"
export CAPGO_MAESTRO_DEVICE_HTTPS_BASE="${CAPGO_MAESTRO_DEVICE_HTTPS_BASE:-https://10.0.2.2:${HOST_TLS_PORT}}"
APP_ID="app.capgo.updater"
APP_ACTIVITY="${CAPGO_MAESTRO_ANDROID_ACTIVITY:-app.capgo.updater/.MainActivity}"
APP_READY_TITLE="@capgo/capacitor-updater"
APP_READY_ACTION="Run notifyAppReady"
BUILTIN_BUNDLE_SOURCE_LABEL="Current bundle source: builtin"
APK_PATH="$ROOT_DIR/example-app/android/app/build/outputs/apk/debug/app-debug.apk"
SCENARIO_SELECTION="${1:-all}"
ACTIVE_SCENARIO_ID=""
SERVER_PID=""
SKIP_BUILD="${CAPGO_MAESTRO_SKIP_BUILD:-0}"
SKIP_BUNDLE_BUILD="${CAPGO_MAESTRO_SKIP_BUNDLE_BUILD:-0}"
FLOW_RETRY_PATTERN="TcpForwarder.waitFor|allocateForwarder|TimeoutException|Android driver did not start up in time|UNAVAILABLE: io exception|UNAVAILABLE: Network closed|DEADLINE_EXCEEDED|waiting_for_connection|device offline|device .* not found|host:transport:emulator|Connection refused|Broken pipe|Failure calling service package|Can.t find service: package|Can.t find service: settings|Cannot access system provider: 'settings'|No service published for: input|UiAutomation not connected|INTERNAL: UiAutomation|No visible element found: id: quick-action|Could not find a visible element matching selector: id: quick-action"
MAESTRO_CLI_NO_ANALYTICS="${MAESTRO_CLI_NO_ANALYTICS:-1}"
MAESTRO_DRIVER_STARTUP_TIMEOUT_VALUE="${MAESTRO_DRIVER_STARTUP_TIMEOUT:-300000}"
MAESTRO_FLOW_TIMEOUT_SECONDS="${MAESTRO_FLOW_TIMEOUT_SECONDS:-600}"
MAESTRO_FLOW_RETRIES="${CAPGO_MAESTRO_FLOW_RETRIES:-3}"
MAESTRO_JAVA_TOOL_OPTIONS="${CAPGO_MAESTRO_JAVA_TOOL_OPTIONS:--Djava.net.preferIPv4Stack=true}"
APP_BACKGROUND_SETTLE_SECONDS="${CAPGO_MAESTRO_BACKGROUND_SETTLE_SECONDS:-3}"
APP_LAUNCH_RETRIES="${CAPGO_MAESTRO_APP_LAUNCH_RETRIES:-3}"
APP_START_TIMEOUT_SECONDS="${CAPGO_MAESTRO_APP_START_TIMEOUT_SECONDS:-20}"
APP_UI_TIMEOUT_SECONDS="${CAPGO_MAESTRO_APP_UI_TIMEOUT_SECONDS:-180}"
UI_STATE_TIMEOUT_SECONDS="${CAPGO_MAESTRO_UI_STATE_TIMEOUT_SECONDS:-420}"
DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS="${CAPGO_MAESTRO_DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS:-300}"
DIRECT_UPDATE_BACKGROUND_SETTLE_SECONDS="${CAPGO_MAESTRO_DIRECT_UPDATE_BACKGROUND_SETTLE_SECONDS:-10}"
ADB_COMMAND_TIMEOUT_SECONDS="${CAPGO_MAESTRO_ADB_COMMAND_TIMEOUT_SECONDS:-20}"
ADB_INSTALL_TIMEOUT_SECONDS="${CAPGO_MAESTRO_ADB_INSTALL_TIMEOUT_SECONDS:-180}"
TIMEOUT_CMD="$(command -v gtimeout || command -v timeout || true)"
# Every run_adb_command timeout goes through remaining_operation_seconds, which clamps with Bash integer
# arithmetic, so a fractional value would bypass the deadline.
for adb_timeout_var in ADB_COMMAND_TIMEOUT_SECONDS ADB_INSTALL_TIMEOUT_SECONDS APP_START_TIMEOUT_SECONDS; do
  if [[ ! "${!adb_timeout_var}" =~ ^[1-9][0-9]*$ ]]; then
    echo "CAPGO_MAESTRO_${adb_timeout_var} must be a positive whole number of seconds, got '${!adb_timeout_var}'." >&2
    exit 1
  fi
done
SCENARIO_SEQUENCE=(deferred always at-install on-launch manual-zip manual-zip-config-guards manual-manifest)
EDGE_CASE_RETRIES="${CAPGO_MAESTRO_EDGE_CASE_RETRIES:-2}"
EDGE_CASE_UI_TIMEOUT_SECONDS="${CAPGO_MAESTRO_EDGE_CASE_UI_TIMEOUT_SECONDS:-150}"

# shellcheck source=scripts/maestro/edge-cases.sh
source "$ROOT_DIR/scripts/maestro/edge-cases.sh"
SCENARIO_SEQUENCE+=("${EDGE_CASE_IDS[@]}")

if [[ -n "${JAVA_TOOL_OPTIONS:-}" ]]; then
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} ${MAESTRO_JAVA_TOOL_OPTIONS}"
else
  export JAVA_TOOL_OPTIONS="${MAESTRO_JAVA_TOOL_OPTIONS}"
fi

cleanup() {
  restore_android_animation_settings
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    kill "$SERVER_PID" >/dev/null 2>&1 || true
  fi
  stop_stale_fake_server
  return 0
}

write_maestro_success_marker() {
  if [[ -n "${CAPGO_MAESTRO_SUCCESS_MARKER:-}" ]]; then
    mkdir -p "$(dirname "${CAPGO_MAESTRO_SUCCESS_MARKER}")"
    : > "${CAPGO_MAESTRO_SUCCESS_MARKER}"
  fi
  return 0
}

# Descendants inherit android_recovery_deadline through Bash function scope, including command substitutions.
# Zero means the caller is using its ordinary per-operation limits rather than a shared recovery deadline.
# SECONDS counts whole seconds, so up to one more second may already have passed: allow one second less than the
# counter shows, so a command can never end after the deadline.
remaining_operation_seconds() {
  local requested="$1"
  if ((${android_recovery_deadline:-0} > 0)); then
    local remaining=$((android_recovery_deadline - SECONDS - 1))
    if ((remaining <= 0)); then return 1; fi
    if ((requested > remaining)); then requested="$remaining"; fi
  fi
  echo "$requested"
}

# Preserve the caller's absolute boundary when starting a nested observation window.
operation_deadline() {
  local deadline=$((SECONDS + $1))
  local inherited_deadline="${android_recovery_deadline:-0}"
  if ((inherited_deadline > 0 && inherited_deadline < deadline)); then
    deadline="$inherited_deadline"
  fi
  echo "$deadline"
}

# Bound both the command and every lifecycle sleep by the same inherited deadline.
run_with_timeout() {
  local timeout_seconds
  timeout_seconds="$(remaining_operation_seconds "$1")" || return 124
  shift
  if ((timeout_seconds <= 0)); then return 124; fi
  if ((${android_recovery_deadline:-0} > 0)); then
    # A child ignoring TERM must not keep the recovery running past its deadline.
    "$TIMEOUT_CMD" --foreground --signal=KILL "${timeout_seconds}s" "$@"
    return $?
  fi
  "$TIMEOUT_CMD" --foreground "${timeout_seconds}s" "$@"
}

# Sleep within the inherited recovery deadline, including fractional settle durations.
sleep_with_deadline() {
  local requested_sleep_seconds="$1"
  if ((${android_recovery_deadline:-0} > 0)); then
    run_with_timeout 600 sleep "$requested_sleep_seconds" || return 1
  else
    sleep "$requested_sleep_seconds" || return 1
  fi
  remaining_operation_seconds 0 >/dev/null
}

run_adb_command() {
  local timeout_seconds="$1"
  shift
  run_with_timeout "$timeout_seconds" adb "$@"
}

stop_stale_fake_server() {
  local pids
  pids="$(lsof -ti "tcp:$HOST_SERVER_PORT" 2>/dev/null || true)"

  if [[ -n "$pids" ]]; then
    echo "$pids" | xargs kill >/dev/null 2>&1 || true
    sleep 1
  fi

  return 0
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

assert_prebuilt_maestro_assets() {
  if [[ ! -d "$ROOT_DIR/dist" || ! -d "$ARTIFACT_DIR/bundles" || ! -d "$ARTIFACT_DIR/manifest" ]]; then
    echo "Prebuilt dist/ and .maestro-artifacts/ assets are required when CAPGO_MAESTRO_SKIP_BUILD=1 or CAPGO_MAESTRO_SKIP_BUNDLE_BUILD=1." >&2
    exit 1
  fi

  if [[ "$SCENARIO_SELECTION" == website-good || "$SCENARIO_SELECTION" == website-fail ]]; then
    if [[ ! -f "$ARTIFACT_DIR/website/tls/ca.pem" || ! -d "$ARTIFACT_DIR/website/sites/good" ]]; then
      echo "Website Maestro scenarios require .maestro-artifacts/website TLS and site fixtures." >&2
      exit 1
    fi
  fi

  if [[ "$SKIP_BUILD" == "1" && ! -f "$APK_PATH" ]]; then
    echo "CAPGO_MAESTRO_SKIP_BUILD=1 requires a prebuilt Android APK at $APK_PATH." >&2
    exit 1
  fi

  return 0
}

reset_adb_forwarding() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" forward --remove-all >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" reverse --remove-all >/dev/null 2>&1 || true
  configure_server_routing
  return 0
}

# Restore server routing without restarting any caller-supplied recovery budget.
configure_server_routing() {
  local attempt=1
  local max_attempts=3

  case "$DEVICE_SERVER_URL" in
    http://127.0.0.1:*|http://localhost:*|https://127.0.0.1:*|https://localhost:*)
      ;;
    *)
      return 0
      ;;
  esac

  while [[ $attempt -le $max_attempts ]]; do
    remaining_operation_seconds 0 >/dev/null || return 1
    if run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" reverse "tcp:${HOST_SERVER_PORT}" "tcp:${HOST_SERVER_PORT}" >/dev/null 2>&1 \
      && run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" reverse "tcp:${HOST_TLS_PORT}" "tcp:${HOST_TLS_PORT}" >/dev/null 2>&1; then
      return 0
    fi

    if [[ $attempt -lt $max_attempts ]]; then
      echo "adb reverse tcp:${HOST_SERVER_PORT} failed (attempt ${attempt}/${max_attempts}); retrying." >&2
      ensure_android_device || true
      sleep_with_deadline 2 || return 1
    fi

    attempt=$((attempt + 1))
  done

  echo "Failed to establish adb reverse tcp:${HOST_SERVER_PORT} for ${DEVICE_SERVER_URL}." >&2
  return 1
}

clear_device_logs() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" logcat -c >/dev/null 2>&1 || true
  return 0
}

dump_ui_hierarchy() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" exec-out uiautomator dump /dev/tty 2>/dev/null | tr -d '\r' | tr '\n' ' ' || true
  return 0
}

# Dismiss the Android ANR dialog within the caller's command and sleep budget.
tap_android_anr_wait_button_if_present() {
  local hierarchy="$1"
  local wait_button_pattern='text="Wait".*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"'
  local x=""
  local y=""

  if [[ "$hierarchy" =~ $wait_button_pattern ]]; then
    x=$(((BASH_REMATCH[1] + BASH_REMATCH[3]) / 2))
    y=$(((BASH_REMATCH[2] + BASH_REMATCH[4]) / 2))
    echo "Detected Android ANR dialog; tapping Wait." >&2
    run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input tap "$x" "$y" >/dev/null 2>&1 || true
    sleep_with_deadline 1 || return 1
    return 0
  fi

  return 1
}

get_device_screen_size() {
  local size_line=""

  size_line="$(
    {
      run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell wm size 2>/dev/null || true
    } | tr -d '\r' | sed -n 's/.*Physical size: \([0-9]\+\)x\([0-9]\+\).*/\1 \2/p' | tail -n 1
  )"

  if [[ -z "$size_line" ]]; then
    echo "1080 2400"
    return 0
  fi

  echo "$size_line"
  return 0
}

# Scroll the state panel within any active observation deadline.
scroll_page_down() {
  local width=""
  local height=""
  local x=""
  local start_y=""
  local end_y=""

  read -r width height <<<"$(get_device_screen_size)"
  x=$((width / 2))
  start_y=$(((height * 4) / 5))
  end_y=$((height / 5))
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input swipe "$x" "$start_y" "$x" "$end_y" 300 >/dev/null 2>&1 || true
  sleep_with_deadline 1 || return 1
  return 0
}

# Return to the panel top without extending the active observation deadline.
scroll_page_to_top() {
  local width=""
  local height=""
  local x=""
  local start_y=""
  local end_y=""
  local attempt

  read -r width height <<<"$(get_device_screen_size)"
  x=$((width / 2))
  start_y=$((height / 4))
  end_y=$(((height * 4) / 5))

  for attempt in 1 2 3 4; do
    run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input swipe "$x" "$start_y" "$x" "$end_y" 250 >/dev/null 2>&1 || true
    sleep_with_deadline 1 || return 1
  done

  return 0
}

# Retry launch/readiness within the inherited recovery budget, retaining ordinary limits otherwise.
wait_for_example_app_ui() {
  local attempt=1
  local hierarchy=""
  local deadline=0

  while (( attempt <= APP_LAUNCH_RETRIES )); do
    remaining_operation_seconds 0 >/dev/null || return 1
    hierarchy="$(dump_ui_hierarchy)"
    remaining_operation_seconds 0 >/dev/null || return 1
    if [[ "$hierarchy" == *"$APP_READY_TITLE"* || "$hierarchy" == *"$APP_READY_ACTION"* ]]; then
      return 0
    fi

    if ! launch_android_app; then
      hierarchy="$(dump_ui_hierarchy)"
      remaining_operation_seconds 0 >/dev/null || return 1
      if [[ "$hierarchy" == *"$APP_READY_TITLE"* || "$hierarchy" == *"$APP_READY_ACTION"* ]]; then
        return 0
      fi

      echo "Android app launch attempt ${attempt} failed before the UI became visible." >&2
      wait_for_package_manager || true
      sleep_with_deadline 2 || return 1
      ((attempt += 1))
      continue
    fi

    local ui_wait_seconds
    ui_wait_seconds="$(remaining_operation_seconds "$APP_UI_TIMEOUT_SECONDS")" || return 1
    deadline=$((SECONDS + ui_wait_seconds))

    while (( SECONDS < deadline )); do
      hierarchy="$(dump_ui_hierarchy)"
      remaining_operation_seconds 0 >/dev/null || return 1
      if tap_android_anr_wait_button_if_present "$hierarchy"; then
        sleep_with_deadline 2 || return 1
        continue
      fi
      if [[ "$hierarchy" == *"$APP_READY_TITLE"* || "$hierarchy" == *"$APP_READY_ACTION"* ]]; then
        return 0
      fi
      sleep_with_deadline 5 || return 1
    done

    echo "Example app UI did not appear on Android launch attempt ${attempt}; restarting the app." >&2
    run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
    wait_for_package_manager || true
    sleep_with_deadline 2 || return 1
    ((attempt += 1))
  done

  echo "Example app UI never became visible on Android after ${APP_LAUNCH_RETRIES} attempts." >&2
  return 1
}
# Scan only until the deadline; a timely snapshot remains valid if processing finishes later.
wait_for_ui_state_with_timeout() {
  local description="$1"
  local scan_deadline
  scan_deadline="$(operation_deadline "$2")"
  shift 2
  local -a fragments=("$@")
  # The opt-in timeout dump runs under the caller's deadline, not the expired scan window.
  local caller_deadline="${android_recovery_deadline:-0}"
  local android_recovery_deadline="$scan_deadline"
  local hierarchy=""
  local observed_at=0
  local fragment=""
  local found_fragments=""
  local matched=0
  local swipe_count=0

  echo "Waiting for UI state: ${description}"

  if ((SECONDS < scan_deadline)); then
    # Read the current viewport first: a short window may not leave time for the scroll settles.
    hierarchy="$(dump_ui_hierarchy)"
    observed_at=$SECONDS
    if ((observed_at < android_recovery_deadline)); then
      tap_android_anr_wait_button_if_present "$hierarchy" || true
      if hierarchy_contains_all_fragments "$hierarchy" "${fragments[@]}"; then
        echo "Verified UI state: ${description}"
        return 0
      fi
    fi
  fi

  while ((SECONDS < android_recovery_deadline)); do
    # A scroll that hits the deadline ends the scan here, so the timeout report still runs under set -e.
    scroll_page_to_top || break
    found_fragments=""

    for swipe_count in 0 1 2 3 4 5; do
      if ((SECONDS >= android_recovery_deadline)); then break; fi
      hierarchy="$(dump_ui_hierarchy)"
      observed_at=$SECONDS
      if ((observed_at >= android_recovery_deadline)); then break; fi
      tap_android_anr_wait_button_if_present "$hierarchy" || true

      for fragment in "${fragments[@]}"; do
        if [[ "$hierarchy" == *"$fragment"* ]] && ! printf '%s' "$found_fragments" | grep -Fqx "$fragment"; then
          found_fragments="${found_fragments}${fragment}"$'\n'
        fi
      done

      matched=1
      for fragment in "${fragments[@]}"; do
        if ! printf '%s' "$found_fragments" | grep -Fqx "$fragment"; then
          matched=0
          break
        fi
      done

      if [[ $matched -eq 1 ]] && ((observed_at < android_recovery_deadline)); then
        echo "Verified UI state: ${description}"
        return 0
      fi

      if ((SECONDS >= android_recovery_deadline)); then break; fi
      scroll_page_down || break 2
    done

    if ((SECONDS >= android_recovery_deadline)); then break; fi
    sleep_with_deadline 2 || break
  done

  echo "Timed out waiting for UI state: ${description}" >&2
  printf 'Last captured UI hierarchy:\n%s\n' "$hierarchy" >&2
  if [[ "${CAPGO_MAESTRO_SKIP_UI_HIERARCHY_DUMP_ON_TIMEOUT:-1}" != "1" ]]; then
    # Zero restores ordinary ADB limits; an expired recovery deadline still skips the dump.
    android_recovery_deadline="$caller_deadline"
    dump_ui_hierarchy >&2 || true
  fi
  return 1
}

hierarchy_contains_all_fragments() {
  local hierarchy="$1"
  shift
  local fragment
  for fragment in "$@"; do
    if [[ "$hierarchy" != *"$fragment"* ]]; then
      return 1
    fi
  done
  return 0
}

# Returns 0 when activated fragments match, 2 when queued fragments match, 1 on timeout.
# As with the plain state wait, the snapshot must be observed before the deadline.
wait_for_activated_or_queued_ui_state() {
  local description="$1"
  local scan_deadline
  scan_deadline="$(operation_deadline "$2")"
  local activated_fragments_name="$3[@]"
  local queued_fragments_name="$4[@]"
  local -a expected_activated_fragments=("${!activated_fragments_name}")
  local -a expected_queued_fragments=("${!queued_fragments_name}")
  local android_recovery_deadline="$scan_deadline"
  local hierarchy=""
  local observed_at=0
  local swipe_count=0

  echo "Waiting for activated or queued UI state: ${description}"

  ((SECONDS < scan_deadline)) || return 1
  # Read the current viewport first: a short window may not leave time for the scroll settles.
  hierarchy="$(dump_ui_hierarchy)"
  observed_at=$SECONDS
  if ((observed_at < android_recovery_deadline)); then
    tap_android_anr_wait_button_if_present "$hierarchy" || true
    if hierarchy_contains_all_fragments "$hierarchy" "${expected_activated_fragments[@]}"; then
      echo "Verified activated UI state: ${description}"
      return 0
    fi
    if hierarchy_contains_all_fragments "$hierarchy" "${expected_queued_fragments[@]}"; then
      echo "Verified queued UI state: ${description}"
      return 2
    fi
  fi

  while ((SECONDS < android_recovery_deadline)); do
    # A scroll that hits the deadline ends the scan here, so the timeout report still runs under set -e.
    scroll_page_to_top || break

    for swipe_count in 0 1 2 3 4 5; do
      if ((SECONDS >= android_recovery_deadline)); then break; fi
      hierarchy="$(dump_ui_hierarchy)"
      observed_at=$SECONDS
      if ((observed_at >= android_recovery_deadline)); then break; fi
      tap_android_anr_wait_button_if_present "$hierarchy" || true

      if ((observed_at < android_recovery_deadline)) && hierarchy_contains_all_fragments "$hierarchy" "${expected_activated_fragments[@]}"; then
        echo "Verified activated UI state: ${description}"
        return 0
      fi
      if ((observed_at < android_recovery_deadline)) && hierarchy_contains_all_fragments "$hierarchy" "${expected_queued_fragments[@]}"; then
        echo "Verified queued UI state: ${description}"
        return 2
      fi

      if ((SECONDS >= android_recovery_deadline)); then break; fi
      scroll_page_down || break 2
    done

    if ((SECONDS >= android_recovery_deadline)); then break; fi
    sleep_with_deadline 2 || break
  done

  echo "Timed out waiting for activated or queued UI state: ${description}" >&2
  return 1
}

wait_for_ui_state() {
  local description="$1"
  shift

  wait_for_ui_state_with_timeout "$description" "$UI_STATE_TIMEOUT_SECONDS" "$@"
}

wait_for_direct_update_ui_state() {
  local description="$1"
  shift
  local -a fragments=("$@")

  if wait_for_ui_state_with_timeout "$description" "$DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS" "${fragments[@]}"; then
    return 0
  fi

  echo "Direct update UI did not settle for ${description}; force-stopping and relaunching once." >&2
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
  relaunch_android_app
  wait_for_ui_state_with_timeout "$description" "$DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS" "${fragments[@]}"
  return 0
}

wait_for_at_install_direct_update_ui_state() {
  local description="$1"
  shift
  local -a fragments=("$@")
  local attempt=1
  local max_attempts="${CAPGO_MAESTRO_SPLIT_RETRIES:-2}"
  local target_version=""
  local fragment=""

  for fragment in "${fragments[@]}"; do
    if [[ "$fragment" == Current\ bundle\ version:\ * ]]; then
      target_version="${fragment#Current bundle version: }"
      break
    fi
  done

  while [[ $attempt -le $max_attempts ]]; do
    if wait_for_ui_state_with_timeout "$description" "$DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS" "${fragments[@]}"; then
      return 0
    fi

    if [[ $attempt -lt $max_attempts ]]; then
      if [[ -n "$target_version" ]]; then
        if ! wait_for_ui_state_with_timeout \
          "atInstall finished preparing ${target_version} before the extra background cycle" \
          "$DIRECT_UPDATE_SETTLE_TIMEOUT_SECONDS" \
          'Direct update mode: atInstall' \
          'Current bundle source: downloaded' \
          "Next bundle version: ${target_version}" \
          "Last completed download: ${target_version}"; then
          echo "atInstall never exposed ${target_version} as the pending next bundle before the extra background cycle." >&2
        fi
      fi

      echo "atInstall UI did not settle for ${description}; driving one extra background cycle without force-stopping the current bundle." >&2
      background_and_resume_app "$DIRECT_UPDATE_BACKGROUND_SETTLE_SECONDS"
    fi

    attempt=$((attempt + 1))
  done

  return 1
}

# Routing recovery shares the same device-discovery deadline as the lifecycle transition.
ensure_android_device() {
  local state=""
  local state_output=""

  for _ in $(seq 1 30); do
    remaining_operation_seconds 0 >/dev/null || return 1
    state_output="$(
      {
        run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" get-state 2>&1 || true
      } | tr -d '\r' | awk 'NF { last = $0 } END { print last }'
    )"
    state="$state_output"
    if [[ "$state" == "device" ]] && run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" devices | awk 'NR > 1 && $2 == "device" { found = 1 } END { exit(found ? 0 : 1) }'; then
      remaining_operation_seconds 0 >/dev/null || return 1
      return 0
    fi

    if [[ "$state_output" == *"Unable to connect to adb daemon"* || "$state_output" == *"cannot connect to daemon"* ]]; then
      echo "ADB daemon unavailable while waiting for Android device; restarting adb." >&2
      restart_adb_server
    fi

    sleep_with_deadline 2 || return 1
  done

  echo "No Android emulator/device became available for Maestro." >&2
  return 1
}

load_scenario_config() {
  local scenario_id="$1"

  bun --eval "
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { exampleAppDir, getScenario, resolveAppScenarioId } from '${ROOT_DIR}/scripts/maestro/scenarios.mjs';

const scenario = getScenario(resolveAppScenarioId(process.argv[1]));
const buildGradle = readFileSync(path.join(exampleAppDir, 'android', 'app', 'build.gradle'), 'utf8');
const versionLine = buildGradle
  .split(/\\r?\\n/)
  .find((line) => /^\\s*versionName\\s*=/.test(line));
const versionMatches = versionLine ? [...versionLine.matchAll(/['\\\"]([^'\\\"]+)['\\\"]/g)] : [];
const builtinVersion = versionMatches.at(-1)?.[1];

if (!builtinVersion) {
  throw new Error('Unable to determine example-app Android versionName');
}

console.log([scenario.builtinLabel, builtinVersion, ...scenario.releases.map((release) => release.version)].join('\t'));
" "$scenario_id"

  return 0
}

recover_scenario_for_flow_retry() {
  local flow_file="$1"

  case "${ACTIVE_SCENARIO_ID}:${flow_file}" in
    manual-zip:manual-zip-flow.yaml|manual-zip-config-guards:manual-zip-config-guards-flow.yaml|manual-manifest:manual-manifest-flow.yaml)
      echo "Resetting ${ACTIVE_SCENARIO_ID} before retrying ${flow_file} after driver failure." >&2
      control_server reset "$ACTIVE_SCENARIO_ID"
      prepare_scenario "$ACTIVE_SCENARIO_ID"
      wait_for_example_app_ui
      ;;
    *)
      restart_adb_server
      prepare_device_for_maestro
      reset_adb_forwarding
      ;;
  esac

  return 0
}

run_flow_once() {
  local previous_retries="$MAESTRO_FLOW_RETRIES"
  local status=0

  MAESTRO_FLOW_RETRIES=1
  run_flow "$@" || status=$?
  MAESTRO_FLOW_RETRIES="$previous_retries"
  return "$status"
}

run_split_manual_scenario() {
  local scenario_id="$1"
  local runner="$2"
  local attempt=1
  local max_attempts="${CAPGO_MAESTRO_SPLIT_RETRIES:-2}"

  while [[ $attempt -le $max_attempts ]]; do
    echo "Running split Maestro scenario: ${scenario_id} (attempt ${attempt}/${max_attempts})"
    control_server reset "$scenario_id"
    if ! prepare_scenario "$scenario_id" || ! wait_for_example_app_ui; then
      if [[ $attempt -lt $max_attempts ]]; then
        echo "Retrying split Maestro scenario ${scenario_id} from a clean install after launch failure." >&2
        restart_adb_server
        prepare_device_for_maestro || true
        reset_adb_forwarding || true
        sleep 5
        attempt=$((attempt + 1))
        continue
      fi

      return 1
    fi

    if "$runner"; then
      return 0
    fi

    if [[ $attempt -lt $max_attempts ]]; then
      echo "Retrying split Maestro scenario ${scenario_id} from a clean install after driver failure." >&2
      restart_adb_server
      prepare_device_for_maestro || true
      reset_adb_forwarding || true
      sleep 5
    fi

    attempt=$((attempt + 1))
  done

  return 1
}

run_manual_zip_split_once() {
  run_flow_once manual-zip-v1-flow.yaml || return 1

  return 0
}

run_manual_manifest_split_once() {
  run_flow_once manual-manifest-v1-flow.yaml || return 1

  return 0
}

force_kill_app() {
  echo "Force-killing ${APP_ID}"
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
  return 0
}

# Force-stop and relaunch while retaining any caller-supplied absolute deadline.
cold_launch_app() {
  local android_recovery_deadline="${1:-${android_recovery_deadline:-0}}"
  remaining_operation_seconds 0 >/dev/null || return 1
  force_kill_app
  sleep_with_deadline 1 || return 1
  relaunch_android_app "$android_recovery_deadline"
}
# Recovery can need several lifecycle cycles on Android: a dropped download is retried by
# WorkManager with backoff (30s+ on emulators), a download killed with the app resumes in a
# worker nobody observes anymore, and only a later foreground check starts a fresh one. Each
# cycle waits for the target state, then backgrounds and resumes (deferred: re-check or apply)
# or cold launches (direct update).
EDGE_CASE_RECOVERY_CYCLES="${CAPGO_MAESTRO_EDGE_CASE_RECOVERY_CYCLES:-5}"
EDGE_CASE_RECOVERY_WAIT_SECONDS="${CAPGO_MAESTRO_EDGE_CASE_RECOVERY_WAIT_SECONDS:-45}"

wait_for_edge_recovery() {
  wait_for_edge_recovery_with_wait_seconds "$EDGE_CASE_RECOVERY_WAIT_SECONDS" "$@"
}

wait_for_edge_recovery_with_wait_seconds() {
  local recovery_wait_seconds="$1"
  local description="$2"
  local cycle_mode="$3"
  shift 3
  local cycle=1

  while [[ $cycle -le $EDGE_CASE_RECOVERY_CYCLES ]]; do
    if wait_for_ui_state_with_timeout "$description (cycle ${cycle}/${EDGE_CASE_RECOVERY_CYCLES})" \
      "$recovery_wait_seconds" "$@"; then
      return 0
    fi

    if [[ "$cycle_mode" == "cold-launch" ]]; then
      cold_launch_app
    else
      background_and_resume_app
    fi

    cycle=$((cycle + 1))
  done

  wait_for_ui_state_with_timeout "$description (final)" "$recovery_wait_seconds" "$@"
}

# Deferred recovery can finish the download while the UI still shows the builtin bundle as
# current with the release queued as next. The generic recovery loop only looks for "current:
# downloaded", so it backgrounds without seeing the queued state and the final wait times out.
# Retry lifecycle delivery while the release stays queued, bounded by the caller's absolute deadline.
wait_for_edge_queued_recovery() {
  local android_recovery_deadline="$1"
  shift
  local recovery_wait_seconds="$1"
  local description="$2"
  local cycle_mode="$3"
  local builtin_label="$4"
  local builtin_version="$5"
  local first_release="$6"
  local app_scenario="$7"
  local direct_update_line="$8"
  shift 8
  local -a activated_fragments=("$@")
  local -a queued_fragments=(
    "Build label: $builtin_label"
    "Scenario: $app_scenario"
    "$direct_update_line"
    "$BUILTIN_BUNDLE_SOURCE_LABEL"
    "Current bundle version: $builtin_version"
    "Next bundle version: $first_release"
    "Last completed download: $first_release"
  )
  local cycle=1
  local wait_budget=0
  local poll_result=0

  recovery_wait_budget_seconds() {
    local requested="$1"
    local budget=$((android_recovery_deadline - SECONDS))
    if ((budget <= 0)); then
      return 1
    fi
    if ((requested > budget)); then
      echo "$budget"
    else
      echo "$requested"
    fi
  }

  try_finish_queued_or_activated() {
    local label="$1"
    local requested_wait="$2"

    wait_budget="$(recovery_wait_budget_seconds "$requested_wait")" || return 1
    poll_result=0
    wait_for_activated_or_queued_ui_state "$label" "$wait_budget" activated_fragments queued_fragments || poll_result=$?
    if [[ $poll_result -eq 0 ]]; then
      return 0
    fi
    if [[ $poll_result -eq 2 ]]; then
      recovery_wait_budget_seconds 0 >/dev/null || return 1
      background_and_resume_app "$APP_BACKGROUND_SETTLE_SECONDS" "$android_recovery_deadline" || return 1
      wait_budget="$(recovery_wait_budget_seconds "$requested_wait")" || return 1
      wait_for_ui_state_with_timeout \
        "${label}: deferred release applies after resume from queued" \
        "$wait_budget" \
        "${activated_fragments[@]}"
      return $?
    fi
    return 1
  }

  while [[ $cycle -le $EDGE_CASE_RECOVERY_CYCLES ]]; do
    if try_finish_queued_or_activated \
      "${description} (cycle ${cycle}/${EDGE_CASE_RECOVERY_CYCLES})" \
      "$recovery_wait_seconds"; then
      return 0
    fi

    recovery_wait_budget_seconds 0 >/dev/null || return 1
    if [[ "$cycle_mode" == "cold-launch" ]]; then
      cold_launch_app "$android_recovery_deadline" || return 1
    else
      background_and_resume_app "$APP_BACKGROUND_SETTLE_SECONDS" "$android_recovery_deadline" || return 1
    fi

    cycle=$((cycle + 1))
  done

  if try_finish_queued_or_activated "${description} (final)" "$recovery_wait_seconds"; then
    return 0
  fi

  # WorkManager can finish a retry after the last cycle: one more background and resume before giving up.
  if try_finish_queued_or_activated "${description} (late retry)" "$recovery_wait_seconds"; then
    return 0
  fi

  return 1
}

# run_edge_case_once runs inside an if, where set -e is off, so every step must fail explicitly.
run_edge_case_once() {
  local edge_case_id="$1"
  local app_scenario=""
  local builtin_label=""
  local builtin_version=""
  local first_release=""
  local direct_update_line=""
  local cycle_mode="background"
  local network_drop_recovery_deadline=0

  app_scenario="$(edge_case_app_scenario "$edge_case_id")" || return 1
  IFS=$'\t' read -r builtin_label builtin_version first_release _ <<<"$(load_scenario_config "$app_scenario")"

  if [[ "$app_scenario" == "edge-direct" ]]; then
    direct_update_line='Direct update mode: always'
    cycle_mode="cold-launch"
  else
    direct_update_line='Direct update mode: false'
  fi

  control_server reset "$app_scenario" || return 1
  apply_edge_case_fault "$edge_case_id" "$app_scenario" || return 1
  prepare_scenario "$app_scenario" || return 1
  configure_server_routing || return 1
  launch_android_app || return 1

  wait_for_edge_case_fault_hit "$edge_case_id" "$app_scenario" || return 1

  case "$edge_case_id" in
    edge-kill-download)
      # Kill the app while the bundle is still streaming, then bring the network back.
      force_kill_app
      wait_for_server_condition "$app_scenario" 'server saw the killed download disconnect' 'downloads.aborted >= 1' 60 || return 1
      set_server_fault "$app_scenario" bundle none || return 1
      relaunch_android_app
      wait_for_example_app_ui || return 1
      ;;
    edge-network-drop)
      # Bring the network back right away: WorkManager keeps retrying the dropped download in
      # the background and must resume it with a Range request once the server answers.
      set_server_fault "$app_scenario" bundle none || return 1
      wait_for_example_app_ui || return 1
      wait_for_ui_state_with_timeout \
        "${edge_case_id}: builtin bundle keeps running while the download is retried" \
        "$EDGE_CASE_UI_TIMEOUT_SECONDS" \
        "Build label: $builtin_label" \
        "Scenario: $app_scenario" \
        "$direct_update_line" \
        "$BUILTIN_BUNDLE_SOURCE_LABEL" \
        "Current bundle version: $builtin_version" || return 1
      # Deferred updates activate on a background transition after the resumed download queues.
      # Queueing and activation share the existing recovery budget; neither phase restarts the clock.
      network_drop_recovery_deadline=$((SECONDS + ${CAPGO_MAESTRO_EDGE_NETWORK_DROP_RECOVERY_WAIT_SECONDS:-90}))
      android_recovery_deadline="$network_drop_recovery_deadline" wait_for_ui_state_with_timeout \
        "${edge_case_id}: the resumed download is queued while builtin keeps running" \
        "$((network_drop_recovery_deadline - SECONDS))" \
        "Build label: $builtin_label" \
        "Scenario: $app_scenario" \
        "$BUILTIN_BUNDLE_SOURCE_LABEL" \
        "Current bundle version: $builtin_version" \
        "Next bundle version: $first_release" \
        "Last completed download: $first_release" || return 1
      background_and_resume_app "$APP_BACKGROUND_SETTLE_SECONDS" "$network_drop_recovery_deadline" || return 1
      ;;
    *)
      # The failed update must leave the builtin bundle running and usable.
      wait_for_example_app_ui || return 1
      wait_for_ui_state_with_timeout \
        "${edge_case_id}: builtin bundle keeps running after the failure" \
        "$EDGE_CASE_UI_TIMEOUT_SECONDS" \
        "Build label: $builtin_label" \
        "Scenario: $app_scenario" \
        "$direct_update_line" \
        "$BUILTIN_BUNDLE_SOURCE_LABEL" \
        "Current bundle version: $builtin_version" \
        'Next bundle version: none' || return 1
      assert_edge_case_failure_contained "$edge_case_id" "$app_scenario" || return 1
      if [[ "$edge_case_id" == "edge-offline-check" ]]; then
        # Confirm the interrupted check completed before recovery can emit unrelated error stats.
        wait_for_server_condition "$app_scenario" \
          'the interrupted update check reported its failure before recovery' \
          '(stats.update_check_error ?? 0) >= 1' 30 || return 1
      fi
      set_server_fault "$app_scenario" bundle none || return 1
      set_server_fault "$app_scenario" update none || return 1

      if [[ "$cycle_mode" == "cold-launch" ]]; then
        cold_launch_app
      else
        background_and_resume_app
      fi
      ;;
  esac

  local recovery_cycle_mode="$cycle_mode"
  local recovery_wait_seconds="$EDGE_CASE_RECOVERY_WAIT_SECONDS"
  local previous_recovery_cycles="$EDGE_CASE_RECOVERY_CYCLES"
  if [[ "$edge_case_id" == "edge-kill-download" ]]; then
    recovery_cycle_mode="cold-launch"
    recovery_wait_seconds="${CAPGO_MAESTRO_EDGE_KILL_RECOVERY_WAIT_SECONDS:-90}"
    background_and_resume_app
  elif [[ "$edge_case_id" == "edge-network-drop" ]]; then
    if ((SECONDS >= network_drop_recovery_deadline)); then
      echo "${edge_case_id}: recovery budget exhausted before activation" >&2
      return 1
    fi
  elif [[ "$edge_case_id" == "edge-offline-check" ]]; then
    recovery_wait_seconds="${CAPGO_MAESTRO_EDGE_OFFLINE_RECOVERY_WAIT_SECONDS:-20}"
    EDGE_CASE_RECOVERY_CYCLES="${CAPGO_MAESTRO_EDGE_OFFLINE_RECOVERY_CYCLES:-2}"
  elif [[ "$edge_case_id" == "edge-corrupt-bundle" ]]; then
    # Worst case is (cycles + 1) * wait = 240s, well inside the 9 minute step timeout
    # so the success marker is always written before the step deadline.
    recovery_wait_seconds="${CAPGO_MAESTRO_EDGE_CORRUPT_RECOVERY_WAIT_SECONDS:-60}"
    EDGE_CASE_RECOVERY_CYCLES="${CAPGO_MAESTRO_EDGE_CORRUPT_RECOVERY_CYCLES:-3}"
  fi

  local -a recovery_fragments=(
    "Build label: $first_release"
    "Scenario: $app_scenario"
    "$direct_update_line"
    'Current bundle source: downloaded'
    "Current bundle version: $first_release"
  )
  if [[ "$edge_case_id" == "edge-kill-download" || "$edge_case_id" == "edge-network-drop" || "$edge_case_id" == "edge-offline-check" ]]; then
    recovery_fragments+=("Notify app ready: ok ($first_release)")
  fi

  if [[ "$edge_case_id" == "edge-network-drop" ]]; then
    wait_for_edge_queued_recovery \
      "$network_drop_recovery_deadline" \
      "$EDGE_CASE_RECOVERY_WAIT_SECONDS" \
      "${edge_case_id}: the queued release applies after background" \
      "$recovery_cycle_mode" \
      "$builtin_label" \
      "$builtin_version" \
      "$first_release" \
      "$app_scenario" \
      "$direct_update_line" \
      "${recovery_fragments[@]}" || return 1
  elif [[ "$edge_case_id" == "edge-offline-check" ]]; then
    if ! wait_for_edge_queued_recovery \
      "$((SECONDS + recovery_wait_seconds * (EDGE_CASE_RECOVERY_CYCLES + 2)))" \
      "$recovery_wait_seconds" \
      "${edge_case_id}: the release applies once the network is back" \
      "$recovery_cycle_mode" \
      "$builtin_label" \
      "$builtin_version" \
      "$first_release" \
      "$app_scenario" \
      "$direct_update_line" \
      "${recovery_fragments[@]}"; then
      EDGE_CASE_RECOVERY_CYCLES="$previous_recovery_cycles"
      return 1
    fi
  elif ! wait_for_edge_recovery_with_wait_seconds \
    "$recovery_wait_seconds" \
    "${edge_case_id}: the release applies once the network is back" \
    "$recovery_cycle_mode" \
    "${recovery_fragments[@]}"; then
    EDGE_CASE_RECOVERY_CYCLES="$previous_recovery_cycles"
    return 1
  fi
  EDGE_CASE_RECOVERY_CYCLES="$previous_recovery_cycles"

  assert_edge_case_recovered "$edge_case_id" "$app_scenario" || return 1

  if [[ "$edge_case_id" == "edge-network-drop" ]]; then
    wait_for_server_condition "$app_scenario" 'the dropped download resumed with a Range request' 'downloads.ranged >= 1' 5 || return 1
  fi

  write_maestro_success_marker
  return 0
}

run_edge_case() {
  local edge_case_id="$1"
  local attempt=1

  while [[ $attempt -le $EDGE_CASE_RETRIES ]]; do
    echo "Running edge case: ${edge_case_id} (attempt ${attempt}/${EDGE_CASE_RETRIES})"

    # A case cannot resume midway: every retry restarts from a clean install and fresh server state.
    if run_edge_case_once "$edge_case_id"; then
      return 0
    fi

    if [[ $attempt -lt $EDGE_CASE_RETRIES ]]; then
      echo "Edge case ${edge_case_id} failed; retrying from a clean install." >&2
      restart_adb_server
      prepare_device_for_maestro || true
      reset_adb_forwarding || true
      sleep 5
    fi

    attempt=$((attempt + 1))
  done

  echo "Edge case ${edge_case_id} failed after ${EDGE_CASE_RETRIES} attempts." >&2
  return 1
}

run_scenario() {
  local scenario_id="$1"
  local builtin_label=""
  local builtin_version=""
  local first_release=""
  local second_release=""

  ACTIVE_SCENARIO_ID="$scenario_id"

  if is_edge_case "$scenario_id"; then
    echo "=== Running Maestro edge case: $scenario_id ==="
    run_edge_case "$scenario_id"
    echo "=== Completed Maestro edge case: $scenario_id ==="
    write_maestro_success_marker
    return 0
  fi

  IFS=$'\t' read -r builtin_label builtin_version first_release second_release _ <<<"$(load_scenario_config "$scenario_id")"
  echo "=== Running Maestro scenario: $scenario_id ==="

  case "$scenario_id" in
    deferred)
      control_server reset deferred
      prepare_scenario deferred
      run_flow deferred-download.yaml
      wait_for_example_app_ui
      wait_for_ui_state \
        "deferred release downloads while builtin bundle stays active" \
        "Build label: $builtin_label" \
        'Scenario: deferred' \
        'Direct update mode: false' \
        "$BUILTIN_BUNDLE_SOURCE_LABEL" \
        "Current bundle version: $builtin_version" \
        "Next bundle version: $first_release" \
        "Last completed download: $first_release"
      background_and_resume_app
      wait_for_ui_state \
        "deferred release applies after the app backgrounds and resumes" \
        "Build label: $first_release" \
        'Scenario: deferred' \
        'Direct update mode: false' \
        'Current bundle source: downloaded' \
        "Current bundle version: $first_release"
      ;;
    always)
      control_server reset always
      prepare_scenario always
      run_flow initial-direct-update.yaml
      wait_for_direct_update_ui_state \
        "always direct update applies on first launch" \
        "Build label: $first_release" \
        'Scenario: always' \
        'Direct update mode: always' \
        'Current bundle source: downloaded' \
        "Current bundle version: $first_release"
      control_server advance always
      background_and_resume_app
      wait_for_direct_update_ui_state \
        "always direct update applies a newer release after resume" \
        "Build label: $second_release" \
        'Scenario: always' \
        'Direct update mode: always' \
        'Current bundle source: downloaded' \
        "Current bundle version: $second_release"
      ;;
    at-install)
      control_server reset at-install
      prepare_scenario at-install
      run_flow initial-direct-update.yaml
      wait_for_direct_update_ui_state \
        "atInstall applies the first downloaded release on first launch" \
        "Build label: $first_release" \
        'Scenario: at-install' \
        'Direct update mode: atInstall' \
        'Current bundle source: downloaded' \
        "Current bundle version: $first_release"
      control_server advance at-install
      background_and_resume_app
      wait_for_ui_state \
        "atInstall downloads the next release on resume before applying it" \
        "Build label: $first_release" \
        'Scenario: at-install' \
        'Direct update mode: atInstall' \
        'Current bundle source: downloaded' \
        "Current bundle version: $first_release" \
        "Next bundle version: $second_release" \
        "Last completed download: $second_release"
      background_and_resume_app "$DIRECT_UPDATE_BACKGROUND_SETTLE_SECONDS"
      wait_for_at_install_direct_update_ui_state \
        "atInstall applies the downloaded release after the next background cycle" \
        "Build label: $second_release" \
        'Scenario: at-install' \
        'Direct update mode: atInstall' \
        'Current bundle source: downloaded' \
        "Current bundle version: $second_release"
      ;;
    on-launch)
      control_server reset on-launch
      prepare_scenario on-launch
      run_flow initial-direct-update.yaml
      wait_for_direct_update_ui_state \
        "onLaunch applies the first downloaded release on first launch" \
        "Build label: $first_release" \
        'Scenario: on-launch' \
        'Direct update mode: onLaunch' \
        'Current bundle source: downloaded' \
        "Current bundle version: $first_release"
      control_server advance on-launch
      run_flow kill-then-direct-update.yaml
      wait_for_direct_update_ui_state \
        "onLaunch applies the next release after a cold relaunch" \
        "Build label: $second_release" \
        'Scenario: on-launch' \
        'Direct update mode: onLaunch' \
        'Current bundle source: downloaded' \
        "Current bundle version: $second_release"
      ;;
    manual-zip)
      run_split_manual_scenario manual-zip run_manual_zip_split_once
      ;;
    manual-zip-config-guards)
      control_server reset manual-zip-config-guards
      prepare_scenario manual-zip-config-guards
      wait_for_example_app_ui
      run_flow manual-zip-config-guards-flow.yaml
      wait_for_example_app_ui
      wait_for_ui_state \
        "manual zip config guards reject setBundleError while leaving the downloaded bundle intact" \
        'Build label: manual-zip-config-guards-builtin' \
        'Last completed download: manual-zip-config-guards-v1' \
        'Action marker: bundle:expected-rejection'
      ;;
    manual-manifest)
      run_split_manual_scenario manual-manifest run_manual_manifest_split_once
      assert_server_debug_state_with_retry manual-manifest '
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

expect(state.activeRelease === "manual-manifest-v1", "fake server did not serve the first manifest release");
expect(updateRequestUrl.includes("/api/updates/manual-manifest"), "missing manifest update request");
expect((requestCounts.update ?? 0) >= 1, "expected a manifest update check");
expect((requestCounts.manifestFile ?? 0) >= 1, "expected a manifest file download");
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
    website-good)
      control_server reset website-good
      prepare_scenario website-good
      run_flow website-mode-good.yaml
      ;;
    website-fail)
      control_server reset website-fail
      prepare_scenario website-fail
      run_flow website-mode-fail.yaml
      wait_for_website_asset_failure
      # Flow retries could reset the device state left by the failed crawl, so the relaunch check runs once.
      run_flow_once website-mode-fail-relaunch.yaml
      ;;
    *)
      echo "Unknown Maestro scenario selection: $scenario_id" >&2
      return 1
      ;;
  esac

  echo "=== Completed Maestro scenario: $scenario_id ==="
  write_maestro_success_marker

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

wait_for_android_boot() {
  local boot_completed=""

  for _ in $(seq 1 30); do
    boot_completed="$(
      {
        run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell getprop sys.boot_completed 2>/dev/null || true
      } | tr -d '\r'
    )"
    if [[ "$boot_completed" == "1" ]]; then
      return 0
    fi
    sleep 1
  done

  echo "Android emulator did not finish booting in time for Maestro." >&2
  return 1
}

unlock_android_device() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell wm dismiss-keyguard >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input keyevent 82 >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell settings put global stay_on_while_plugged_in 3 >/dev/null 2>&1 || true
  return 0
}

restart_adb_server() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" kill-server >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" start-server >/dev/null 2>&1 || true
  return 0
}

reset_maestro_driver_packages() {
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell am force-stop dev.mobile.maestro >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell am force-stop dev.mobile.maestro.test >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" uninstall dev.mobile.maestro >/dev/null 2>&1 || true
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" uninstall dev.mobile.maestro.test >/dev/null 2>&1 || true
  return 0
}

prepare_device_for_maestro() {
  ensure_android_device
  wait_for_android_boot
  wait_for_package_manager
  unlock_android_device
  disable_android_emulator_animations
  configure_server_routing
  return 0
}

# Wait for Android services using the remaining shared budget when recovery supplies one.
wait_for_package_manager() {
  local settings_output=""

  for _ in $(seq 1 30); do
    remaining_operation_seconds 0 >/dev/null || return 1
    settings_output="$(
      {
        run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell settings get global adb_enabled 2>&1 || true
      } | tr -d '\r' | awk 'NF { last = $0 } END { print last }'
    )"

    if run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell cmd package list packages >/dev/null 2>&1 &&
      run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell pm path android >/dev/null 2>&1 &&
      run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell sm list-volumes all >/dev/null 2>&1 &&
      [[ "$settings_output" =~ ^(0|1|null)$ ]]; then
      return 0
    fi
    sleep_with_deadline 2 || return 1
  done

  echo "Android package manager and settings provider did not become ready in time for APK installation." >&2
  if [[ -n "$settings_output" ]]; then
    echo "Last settings readiness output: $settings_output" >&2
  fi
  return 1
}

# Try the activity and fallback launcher with the inherited command budget.
launch_android_app() {
  if run_adb_command "$APP_START_TIMEOUT_SECONDS" shell am start -n "$APP_ACTIVITY" >/dev/null 2>&1; then
    return 0
  fi

  echo "Android activity launch did not finish within ${APP_START_TIMEOUT_SECONDS}s; retrying with monkey." >&2
  if run_adb_command "$APP_START_TIMEOUT_SECONDS" shell monkey -p "$APP_ID" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; then
    return 0
  fi

  echo "Android app relaunch failed after the primary activity start timed out." >&2
  return 1
}

# Once the app is ready, reserve time for the caller to verify the active release.
settle_after_ready() {
  if ((android_recovery_deadline > 0 && android_recovery_deadline - SECONDS <= 3)); then
    remaining_operation_seconds 0 >/dev/null
    return
  fi
  sleep_with_deadline 2
}

# Relaunch and wait for readiness; shared-deadline recovery never re-enters unbounded device preparation.
relaunch_android_app() {
  local android_recovery_deadline="${1:-${android_recovery_deadline:-0}}"
  remaining_operation_seconds 0 >/dev/null || return 1
  if ! configure_server_routing; then
    # Bounded recovery only re-checks a release the app already downloaded, so it may continue without routing.
    # An ordinary relaunch may need the host server (the next release), so a routing failure stops it.
    if ((android_recovery_deadline <= 0)); then return 1; fi
    echo "Continuing deadline-bound recovery without adb reverse." >&2
  fi
  remaining_operation_seconds 0 >/dev/null || return 1

  if launch_android_app && wait_for_example_app_ui; then
    settle_after_ready
    return
  fi

  remaining_operation_seconds 0 >/dev/null || return 1
  if ((android_recovery_deadline > 0)); then
    # The device was already running this scenario. Retry its launch without an unbounded boot/preparation path.
    wait_for_package_manager || return 1
    launch_android_app || return 1
    wait_for_example_app_ui || return 1
    settle_after_ready
    return
  fi
  echo "Android relaunch failed; re-preparing the device before retrying." >&2
  prepare_device_for_maestro
  launch_android_app || true
  wait_for_example_app_ui || true
  sleep_with_deadline 2 || return 1
  return 0
}

# Deliver a background transition and relaunch, optionally under one absolute deadline.
background_and_resume_app() {
  local settle_seconds="${1:-$APP_BACKGROUND_SETTLE_SECONDS}"
  local android_recovery_deadline="${2:-${android_recovery_deadline:-0}}"
  remaining_operation_seconds 0 >/dev/null || return 1

  echo "Backgrounding ${APP_ID} and waiting ${settle_seconds}s for Android lifecycle delivery"
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
  sleep_with_deadline "$settle_seconds" || return 1
  relaunch_android_app "$android_recovery_deadline"
}

install_apk() {
  local attempt=1
  local max_attempts=6
  local output_file

  prepare_device_for_maestro
  wait_for_package_manager

  while [[ $attempt -le $max_attempts ]]; do
    output_file="$(mktemp)"
    run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" uninstall "$APP_ID" >/dev/null 2>&1 || true

    if run_adb_command "$ADB_INSTALL_TIMEOUT_SECONDS" install -r -g "$APK_PATH" >"$output_file" 2>&1; then
      rm -f "$output_file"
      return 0
    fi

    if grep -Eq "Broken pipe|Can.t find service: package|Can.t find service: settings|Cannot access system provider: 'settings' before system providers are installed!|no devices/emulators found|device offline|PackageManagerInternal\\.freeStorage|StorageManagerService\\.allocateBytes|StorageManager\\.getVolumes|java\\.lang\\.NullPointerException" "$output_file" && [[ $attempt -lt $max_attempts ]]; then
      rm -f "$output_file"
      attempt=$((attempt + 1))
      restart_adb_server
      prepare_device_for_maestro
      wait_for_package_manager
      sleep 15
      continue
    fi

    cat "$output_file" >&2
    rm -f "$output_file"
    return 1
  done

  return 1
}

control_server() {
  local action="$1"
  local scenario="$2"
  curl --silent --show-error --fail -X POST "$HOST_SERVER_URL/api/control/$action?scenario=$scenario" >/dev/null
  return 0
}

wait_for_website_asset_failure() {
  local deadline=$((SECONDS + 90))
  local server_state=""

  echo "Waiting for the fake server to serve the failing website asset"
  while ((SECONDS < deadline)); do
    server_state="$(curl --silent --show-error --fail --connect-timeout 5 --max-time 10 \
      "$HOST_SERVER_URL/api/control/state?scenario=website-fail" || true)"
    if [[ -n "$server_state" ]] && bun "$ROOT_DIR/scripts/maestro/server-condition.mjs" "$server_state" \
      'debug.websiteAssetFailures >= 1' >/dev/null 2>&1; then
      echo "Verified the website crawl requested the missing asset and received a 404"
      return 0
    fi
    sleep 1
  done

  echo "Timed out waiting for the failing website asset request" >&2
  echo "Last fake server state: ${server_state}" >&2
  return 1
}

assert_server_debug_state() {
  local scenario="$1"
  local assertion_script="$2"
  local server_state=""

  server_state="$(curl --silent --show-error --fail "$HOST_SERVER_URL/api/control/state?scenario=$scenario")"
  bun --eval "$assertion_script" "$server_state" "$scenario"
}

assert_server_debug_state_with_retry() {
  local scenario="$1"
  local assertion_script="$2"
  local attempt=1
  local max_attempts=5

  while [ "$attempt" -le "$max_attempts" ]; do
    if assert_server_debug_state "$scenario" "$assertion_script"; then
      return 0
    fi
    if [ "$attempt" -eq "$max_attempts" ]; then
      return 1
    fi
    attempt=$((attempt + 1))
    sleep 3
  done
}

run_flow() {
  local flow_file="$1"
  shift
  local -a maestro_args=()
  local attempt=1
  local max_attempts="$MAESTRO_FLOW_RETRIES"
  local command_status=0
  local output_file
  local env_arg

  while [[ $# -gt 0 ]]; do
    env_arg="$1"
    maestro_args+=("-e" "$env_arg")
    shift
  done

  while [[ $attempt -le $max_attempts ]]; do
    echo "Running Maestro flow: $flow_file (attempt $attempt/$max_attempts)"
    prepare_device_for_maestro
    reset_maestro_driver_packages
    reset_adb_forwarding
    output_file="$(mktemp)"

    set +e
    if ((${#maestro_args[@]} > 0)); then
      MAESTRO_CLI_NO_ANALYTICS="$MAESTRO_CLI_NO_ANALYTICS" \
        MAESTRO_DRIVER_STARTUP_TIMEOUT="$MAESTRO_DRIVER_STARTUP_TIMEOUT_VALUE" \
        "$TIMEOUT_CMD" --foreground "${MAESTRO_FLOW_TIMEOUT_SECONDS}s" \
        maestro test --config "$MAESTRO_WORKSPACE_CONFIG" "${maestro_args[@]}" "$ROOT_DIR/.maestro/$flow_file" 2>&1 | tee "$output_file"
    else
      MAESTRO_CLI_NO_ANALYTICS="$MAESTRO_CLI_NO_ANALYTICS" \
        MAESTRO_DRIVER_STARTUP_TIMEOUT="$MAESTRO_DRIVER_STARTUP_TIMEOUT_VALUE" \
        "$TIMEOUT_CMD" --foreground "${MAESTRO_FLOW_TIMEOUT_SECONDS}s" \
        maestro test --config "$MAESTRO_WORKSPACE_CONFIG" "$ROOT_DIR/.maestro/$flow_file" 2>&1 | tee "$output_file"
    fi
    command_status=${PIPESTATUS[0]}
    set -e

    if [[ $command_status -eq 0 ]]; then
      rm -f "$output_file"
      return 0
    fi

    if [[ $command_status -eq 124 ]] && [[ $attempt -lt $max_attempts ]]; then
      echo "Retrying $flow_file after Maestro flow timeout (${MAESTRO_FLOW_TIMEOUT_SECONDS}s)..." >&2
      rm -f "$output_file"
      attempt=$((attempt + 1))
      recover_scenario_for_flow_retry "$flow_file"
      sleep 5
      continue
    fi

    if grep -Eq "$FLOW_RETRY_PATTERN" "$output_file" && [[ $attempt -lt $max_attempts ]]; then
      echo "Retrying $flow_file after Maestro ADB forwarding timeout..." >&2
      rm -f "$output_file"
      attempt=$((attempt + 1))
      recover_scenario_for_flow_retry "$flow_file"
      sleep 5
      continue
    fi

    rm -f "$output_file"
    return 1
  done

  return 1
}

prepare_scenario() {
  local scenario="$1"

  if [[ "$SKIP_BUILD" != "1" ]]; then
    bun "$ROOT_DIR/scripts/maestro/prepare-android-scenario.mjs" "$scenario"
  fi

  install_apk
  return 0
}

mkdir -p "$ARTIFACT_DIR"
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if [[ -z "$TIMEOUT_CMD" ]]; then
  echo "GNU timeout is required to run Maestro flows. Install coreutils (gtimeout) on macOS or make sure timeout is available." >&2
  exit 1
fi

command -v maestro >/dev/null 2>&1 || {
  echo "Maestro CLI is required. Install it with https://maestro.mobile.dev/getting-started/installing-maestro." >&2
  exit 1
}

command -v adb >/dev/null 2>&1 || {
  echo "adb is required to run the Android live update test." >&2
  exit 1
}

export CAPGO_MAESTRO_DEVICE_BASE_URL="$DEVICE_SERVER_URL"

restart_adb_server
ensure_android_device

if [[ "$SKIP_BUILD" == "1" || "$SKIP_BUNDLE_BUILD" == "1" ]]; then
  assert_prebuilt_maestro_assets
else
  if [[ ! -d "$ROOT_DIR/example-app/node_modules" ]]; then
    (cd "$ROOT_DIR/example-app" && bun install)
  fi

  bun "$ROOT_DIR/scripts/maestro/build-bundles.mjs" "$SCENARIO_SELECTION"
fi
stop_stale_fake_server
# The workflow may rerun this script after a timeout; keep the first attempt's server evidence.
printf '\n=== Android scenario %s started at %s ===\n' "$SCENARIO_SELECTION" "$(date -u +%FT%TZ)" >>"$ARTIFACT_DIR/fake-capgo-server.log"
bun "$ROOT_DIR/scripts/maestro/fake-capgo-server.mjs" >>"$ARTIFACT_DIR/fake-capgo-server.log" 2>&1 &
SERVER_PID=$!
wait_for_server
run_selected_scenarios
