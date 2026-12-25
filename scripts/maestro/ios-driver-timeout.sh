#!/usr/bin/env bash
# Supervise the simulator command and its descendants as a single process group.
# Ordinary calls run in a subshell. During startup the parent needs the
# supervisor PID itself so it can forward a signal before EXIT cleanup.
run_with_timeout() (
  local timeout_seconds="$1"
  shift
  exec_ios_supervisor "$timeout_seconds" command "$@"
)

run_ios_driver_startup() {
  # Strip decimal padding and bound the string before Bash arithmetic.
  [[ "$MAESTRO_DRIVER_STARTUP_TIMEOUT" =~ ^0*([1-9][0-9]*)$ ]] || return 2
  local milliseconds="${BASH_REMATCH[1]}"
  if (( ${#milliseconds} > 6 || milliseconds > 600000 )); then milliseconds=600000; fi
  local flow_seconds="$1" startup_seconds=$((milliseconds / 1000))
  local -x MAESTRO_DRIVER_STARTUP_TIMEOUT="$milliseconds"
  shift
  if (( flow_seconds < startup_seconds )); then startup_seconds=$flow_seconds; fi
  (( startup_seconds > 0 )) || return 124

  run_ios_cancellable "$startup_seconds" startup "$@"
}

run_ios_cancellable() {
  # These scripts have only an EXIT handler outside the Maestro attempt.
  # Record signals even in the window before $! can be captured.
  local cancelled=0 status=0 supervisor=""
  trap 'cancel_ios_startup 130' INT
  trap 'cancel_ios_startup 143' TERM
  trap 'cancel_ios_startup 129' HUP
  exec_ios_supervisor "$@" &
  supervisor=$!
  if (( cancelled )); then cancel_ios_startup "$cancelled"; fi
  wait "$supervisor" || status=$?
  trap - INT TERM HUP
  return "$status"
}

# Uses the startup function's local state. Reap the supervisor before EXIT
# removes the driver marker or tries to terminate the simulator runner.
cancel_ios_startup() {
  cancelled=$1
  [[ -n "$supervisor" ]] || return 0
  trap '' INT TERM HUP
  # Background jobs may inherit SIGINT ignored. Forward cancellation via TERM.
  kill -TERM "$supervisor" 2>/dev/null || true
  wait "$supervisor" 2>/dev/null || true
  exit "$cancelled"
}

exec_ios_supervisor() {
  local timeout_seconds="$1"
  shift

  exec python3 - "$timeout_seconds" "$@" <<'PY'
import os
import signal
import subprocess
import sys
import time

# Record cancellation even during Popen, before the group ID is available.
cancelled = 0


def cancel(signum, _frame):
    global cancelled
    cancelled = signum


for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
    signal.signal(sig, cancel)

# A stalled simulator launch must not outlive its helper and race EXIT cleanup.
cleanup_group = sys.argv[2] in ("startup", "boot")
process = subprocess.Popen(sys.argv[3:], start_new_session=True)
deadline = time.monotonic() + int(sys.argv[1])
while not cancelled:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        break
    try:
        process.wait(timeout=min(remaining, 0.1))
        break
    except subprocess.TimeoutExpired:
        continue

# Preserve the original outcome before cleanup can change the child's status.
status = process.returncode
# XCTest runs in the simulator. No host-side launch helper should survive
# startup, even when the status endpoint answered ahead of the launch client.
# Timed-out readiness probes can also leave children after a successful boot.
if cleanup_group or cancelled or status is None or status < 0:
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()
if cancelled:
    sys.exit(128 + cancelled)
if status is None:
    print(f"Timed out after {sys.argv[1]}s: {sys.argv[3]}", file=sys.stderr)
    sys.exit(124)
sys.exit(128 - status if status < 0 else status)
PY
}
