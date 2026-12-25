"""Sample simulator readiness inside the bootstrap supervisor's boot deadline."""

from concurrent.futures import ThreadPoolExecutor
import os
import subprocess
import sys
import time
import uuid

MAX_LATENCY = 3
REDUCE_MOTION = ("com.apple.Accessibility", "ReduceMotionEnabled")
INVALID_DEVICE = "expected one simulator UUID"


def sample(*args):
    # A late response cannot count. Reap the stale client before sampling
    # again, staying in the supervisor's process group for cancellation.
    start = time.monotonic()
    try:
        result = subprocess.run(
            ["xcrun", "simctl", *args], check=True, stdout=subprocess.PIPE,
            text=True, timeout=MAX_LATENCY,
        )
    except subprocess.TimeoutExpired:
        print(f"[bootstrap] {args[0]} probe exceeded {MAX_LATENCY}s")
        return None
    elapsed = time.monotonic() - start
    print(f"[bootstrap] {args[0]} probe took {elapsed:.2f}s")
    return result.stdout.strip() if elapsed < MAX_LATENCY else None


def enable_reduce_motion(device):
    try:
        subprocess.run(["xcrun", "simctl", "spawn", device, "defaults", "write",
                        *REDUCE_MOTION, "-bool", "true"], check=True, timeout=MAX_LATENCY)
    except subprocess.TimeoutExpired:
        sys.exit("[bootstrap] Reduce Motion write timed out")


def responsive_appearance(device):
    appearance = sample("ui", device, "appearance")
    if appearance is None:
        return False
    if appearance not in ("light", "dark"):
        sys.exit(f"[bootstrap] invalid UI appearance: {appearance!r}")
    return True


def responsive_preferences(device, started, hosted):
    read = sample("spawn", device, "defaults", "read", *REDUCE_MOTION)
    # Count the entire hosted round, including the first write.
    elapsed = time.monotonic() - started
    if hosted and elapsed >= MAX_LATENCY:
        print(f"[bootstrap] readiness round took {elapsed:.2f}s, resetting streak")
        return False
    return read is not None


def ready_to_write(device, started):
    # Only the two independent, read-only preflight probes overlap.
    # Join both before mutating preferences and propagate either failure.
    with ThreadPoolExecutor(max_workers=1) as worker:
        appearance = worker.submit(responsive_appearance, device)
        read = sample("spawn", device, "defaults", "read", "-g")
        ui_ready = appearance.result()
    if not ui_ready and read is None:
        # Killing both clients does not cancel queued work in CoreSimulator.
        # Let it drain for one probe interval inside the same boot deadline.
        print("[bootstrap] both probes stalled, pausing before the next sample")
        time.sleep(MAX_LATENCY)
        return False
    return ui_ready and read is not None and time.monotonic() - started < MAX_LATENCY / 2


def wait_for_ui(device):
    required = 2 if os.environ.get("CAPGO_MAESTRO_IOS_KEEP_DAEMONS") == "0" else 1
    configured = False
    responsive = 0
    while responsive < required:
        started = time.monotonic()
        if not configured and required > 1:
            if not ready_to_write(device, started):
                continue
        elif not responsive_appearance(device):
            responsive = 0
            continue
        if not configured:
            # Write once, only after the UI responds. Never repeat a mutation.
            enable_reduce_motion(device)
            configured = True
        if responsive_preferences(device, started, required > 1):
            responsive += 1
        else:
            responsive = 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(INVALID_DEVICE)
    try:
        device_id = uuid.UUID(sys.argv[1])
    except ValueError:
        sys.exit(INVALID_DEVICE)
    # UUID accepts alternative spellings. Only admit the hyphenated simctl
    # format and build both command paths from the parsed identifier.
    device = str(device_id).upper()
    if sys.argv[1].upper() != device:
        sys.exit(INVALID_DEVICE)
    wait_for_ui(device)
