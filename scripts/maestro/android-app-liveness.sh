#!/usr/bin/env bash
# Detects that the example app process died while a Maestro wait was watching its UI.
# Sourced by run-android-live-update.sh, which provides APP_ID, ADB_COMMAND_TIMEOUT_SECONDS, run_adb_command and
# sleep_with_deadline.
# A process that crashed while applying a direct update leaves the launcher on screen; polling the UI for
# the rest of the settle window then only burns the step budget, so callers relaunch as soon as this says so.

# Printed by the device shell after pidof, with pidof's exit status.
PIDOF_STATUS_MARKER="capgo-pidof-status:"

# 0 when the app process is gone on two checks one second apart (a cold start briefly has no pid), else 1.
android_app_exited() {
  local check=1
  local pid=""
  local pid_status=""
  local output=""
  local state=""

  # adb itself failing says nothing about the app: leave device recovery to the relaunch path.
  state="$(run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" get-state 2>/dev/null | tr -d '\r' || true)"
  if [[ "$state" != "device" ]]; then
    return 1
  fi

  for check in 1 2; do
    # The device shell prints pidof's own status after it, so a status read here comes from a query
    # that ran. adb also exits 1 when it cannot open the shell at all; that says nothing about the app.
    # A query that failed (timed out or dropped after printing) says nothing either, even with a status.
    if ! output="$(run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" shell "pidof $APP_ID; echo $PIDOF_STATUS_MARKER\$?" 2>/dev/null)"; then
      return 1
    fi
    output="${output//$'\r'/}"
    pid_status="$(sed -n "s/^${PIDOF_STATUS_MARKER}//p" <<<"$output")"
    pid="$(grep -v "^${PIDOF_STATUS_MARKER}" <<<"$output" || true)"
    if [[ -n "${pid//[[:space:]]/}" ]]; then
      return 1
    fi
    # Only pidof itself reporting no match (status 1) reads as no process. No status (the shell did not
    # run, timed out or dropped) or any other status says nothing about the app.
    if [[ "$pid_status" != "1" ]]; then
      return 1
    fi
    # No pid output can also mean adb dropped mid-check: only an online device confirms the app is gone.
    state="$(run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" get-state 2>/dev/null | tr -d '\r' || true)"
    if [[ "$state" != "device" ]]; then
      return 1
    fi
    # The recheck stays inside the caller's deadline; running out of time leaves the answer unknown.
    if [[ $check -eq 1 ]] && ! sleep_with_deadline "${CAPGO_MAESTRO_APP_EXIT_RECHECK_SECONDS:-1}"; then
      return 1
    fi
  done

  return 0
}

# Prints the device crash buffer so the native or Java crash behind the exit ends up in the job log.
print_android_app_crash_log() {
  local description="$1"

  echo "${APP_ID} is no longer running while waiting for: ${description}. Android crash buffer:" >&2
  run_adb_command "$ADB_COMMAND_TIMEOUT_SECONDS" logcat -b crash -d -t 300 2>/dev/null | tr -d '\r' >&2 || true
  return 0
}
