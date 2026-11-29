#!/usr/bin/env bash
# Checks android-app-liveness.sh against a scripted adb: the direct update wait must only cut its settle window
# short when the app process is really gone.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APP_ID="app.capgo.updater"
ADB_COMMAND_TIMEOUT_SECONDS=5
export CAPGO_MAESTRO_APP_EXIT_RECHECK_SECONDS=0
# shellcheck source=scripts/maestro/android-app-liveness.sh
source "$ROOT_DIR/scripts/maestro/android-app-liveness.sh"

ADB_STATE="device"
PIDOF_RESULTS=()
# The helper reads adb through command substitution, so the call count lives in a file, not a variable.
PIDOF_CALLS_FILE="$(mktemp)"
trap 'rm -f "$PIDOF_CALLS_FILE"' EXIT

pidof_calls() {
  wc -l <"$PIDOF_CALLS_FILE" | tr -d ' '
}

run_adb_command() {
  shift
  case "$1" in
    get-state)
      if [[ "$ADB_STATE" != "device" ]]; then
        echo "error: device offline" >&2
        return 1
      fi
      printf 'device\r\n'
      ;;
    shell)
      local call
      call="$(pidof_calls)"
      echo "$*" >>"$PIDOF_CALLS_FILE"
      local result="${PIDOF_RESULTS[$call]:-}"
      if [[ -z "$result" ]]; then
        return 1
      fi
      printf '%s\r\n' "$result"
      ;;
    logcat)
      printf -- '--------- beginning of crash\r\nF libc    : Fatal signal 11 (SIGSEGV) in tid 4242 (Chrome_InProcGp)\r\n'
      ;;
  esac
}

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

reset_case() {
  ADB_STATE="device"
  : >"$PIDOF_CALLS_FILE"
  PIDOF_RESULTS=("$@")
}

reset_case "4242"
if android_app_exited; then fail "a running app was reported as exited"; fi

reset_case "" ""
android_app_exited || fail "an app with no pid on both checks was not reported as exited"
[[ "$(pidof_calls)" -eq 2 ]] || fail "expected 2 pidof checks, got $(pidof_calls)"

reset_case "" "4242"
if android_app_exited; then fail "a cold start without a pid yet was reported as exited"; fi

reset_case "" ""
ADB_STATE="offline"
if android_app_exited; then fail "an offline device was reported as an exited app"; fi
[[ "$(pidof_calls)" -eq 0 ]] || fail "pidof ran on an offline device"

crash_log="$(print_android_app_crash_log "always direct update applies on first launch" 2>&1)"
[[ "$crash_log" == *"no longer running while waiting for: always direct update applies on first launch"* ]] ||
  fail "crash log does not name the wait"
[[ "$crash_log" == *"Fatal signal 11"* ]] || fail "crash buffer was not printed"
[[ "$crash_log" != *$'\r'* ]] || fail "crash log keeps carriage returns"

echo "Android app liveness checks passed."
