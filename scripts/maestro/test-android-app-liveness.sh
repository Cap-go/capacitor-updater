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
STATE_CALLS_FILE="$(mktemp)"
# 1-based get-state call from which adb reports the device offline; empty keeps it online.
OFFLINE_FROM_STATE_CALL=""
trap 'rm -f "$PIDOF_CALLS_FILE" "$STATE_CALLS_FILE"' EXIT

pidof_calls() {
  wc -l <"$PIDOF_CALLS_FILE" | tr -d ' '
}

run_adb_command() {
  shift
  case "$1" in
    get-state)
      echo get-state >>"$STATE_CALLS_FILE"
      if [[ "$ADB_STATE" != "device" ]] || { [[ -n "$OFFLINE_FROM_STATE_CALL" ]] && (($(wc -l <"$STATE_CALLS_FILE") >= OFFLINE_FROM_STATE_CALL)); }; then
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
      [[ "$*" == "shell pidof $APP_ID; echo ${PIDOF_STATUS_MARKER}\$?" ]] || {
        echo "unexpected fake adb shell command: $*" >&2
        return 1
      }
      if [[ "$result" == "TIMEOUT" ]]; then
        # What run_with_timeout returns when the command runs out of time.
        return 124
      fi
      if [[ "$result" == "NOSHELL" ]]; then
        # adb could not open its connection: it exits 1 and writes the error to stderr only.
        echo "error: closed" >&2
        return 1
      fi
      if [[ "$result" == "PRINTED_THEN_TIMEOUT" ]]; then
        # The shell printed pidof's no-match status, then the adb session stalled until the timeout.
        printf '%s1\r\n' "$PIDOF_STATUS_MARKER"
        return 124
      fi
      if [[ -z "$result" ]]; then
        # pidof found no process: the shell prints its status; adb exits with the last command's (echo) status.
        printf '%s1\r\n' "$PIDOF_STATUS_MARKER"
        return 0
      fi
      printf '%s\r\n%s0\r\n' "$result" "$PIDOF_STATUS_MARKER"
      ;;
    logcat)
      printf -- '--------- beginning of crash\r\nF libc    : Fatal signal 11 (SIGSEGV) in tid 4242 (Chrome_InProcGp)\r\n'
      ;;
    *)
      echo "unexpected fake adb command: $*" >&2
      return 1
      ;;
  esac
}

# The runner's deadline-aware sleep; SLEEP_FAILS stands for a caller deadline that has run out.
SLEEP_FAILS=0
sleep_with_deadline() {
  ((SLEEP_FAILS == 0))
}

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

reset_case() {
  ADB_STATE="device"
  OFFLINE_FROM_STATE_CALL=""
  SLEEP_FAILS=0
  : >"$PIDOF_CALLS_FILE"
  : >"$STATE_CALLS_FILE"
  PIDOF_RESULTS=("$@")
}

reset_case "4242"
if android_app_exited; then fail "a running app was reported as exited"; fi

reset_case "" ""
android_app_exited || fail "an app with no pid on both checks was not reported as exited"
[[ "$(pidof_calls)" -eq 2 ]] || fail "expected 2 pidof checks, got $(pidof_calls)"

reset_case "" "4242"
if android_app_exited; then fail "a cold start without a pid yet was reported as exited"; fi

reset_case "TIMEOUT" "TIMEOUT"
if android_app_exited; then fail "pidof timing out on an online device was reported as an exited app"; fi

reset_case "" "TIMEOUT"
if android_app_exited; then fail "a pidof timeout on the second check was reported as an exited app"; fi

reset_case "NOSHELL" "NOSHELL"
if android_app_exited; then fail "adb failing to open its shell on an online device was reported as an exited app"; fi

reset_case "" "NOSHELL"
if android_app_exited; then fail "adb failing to open its shell on the second check was reported as an exited app"; fi

reset_case "PRINTED_THEN_TIMEOUT" "PRINTED_THEN_TIMEOUT"
if android_app_exited; then fail "a pidof query that printed a status and then timed out was reported as an exited app"; fi

reset_case "" "PRINTED_THEN_TIMEOUT"
if android_app_exited; then fail "a second pidof query that printed a status and then timed out was reported as an exited app"; fi

reset_case "" ""
SLEEP_FAILS=1
if android_app_exited; then fail "an app checked once before the caller deadline ran out was reported as exited"; fi
[[ "$(pidof_calls)" -eq 1 ]] || fail "pidof was checked again after the caller deadline ran out"

reset_case "" ""
ADB_STATE="offline"
if android_app_exited; then fail "an offline device was reported as an exited app"; fi
[[ "$(pidof_calls)" -eq 0 ]] || fail "pidof ran on an offline device"

reset_case "" ""
OFFLINE_FROM_STATE_CALL=2
if android_app_exited; then fail "adb dropping after the first state check was reported as an exited app"; fi

crash_log="$(print_android_app_crash_log "always direct update applies on first launch" 2>&1)"
[[ "$crash_log" == *"no longer running while waiting for: always direct update applies on first launch"* ]] ||
  fail "crash log does not name the wait"
[[ "$crash_log" == *"Fatal signal 11"* ]] || fail "crash buffer was not printed"
[[ "$crash_log" != *$'\r'* ]] || fail "crash log keeps carriage returns"

echo "Android app liveness checks passed."
