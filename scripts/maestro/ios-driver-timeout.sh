#!/usr/bin/env bash
# Supervise the simulator command and its descendants as a single process group.
run_driver_with_timeout() {
  local timeout_seconds="$1"
  shift

  python3 - "$timeout_seconds" "$@" <<'PY'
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
process = subprocess.Popen(sys.argv[2:], start_new_session=True)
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
if cancelled or status is None or status < 0:
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()
if cancelled:
    sys.exit(128 + cancelled)
if status is None:
    print(f"Timed out after {sys.argv[1]}s: {sys.argv[2]}", file=sys.stderr)
    sys.exit(124)
sys.exit(128 - status if status < 0 else status)
PY
  return $?
}
