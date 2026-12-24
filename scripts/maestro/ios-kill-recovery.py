"""Overlap Maestro JVM startup with XCTest after a verified download disconnect.

Both children stay in the recovery supervisor's group. It owns the overall
deadline and reaps the group on every exit, including a failed startup.
"""

import os
from pathlib import Path
import subprocess
import sys
import time


def check_exit(status):
    if status:
        sys.exit(128 - status if status < 0 else status)


def main():
    device, work, prepared, attempt = sys.argv[1:5]
    marker = Path(attempt) / "launch-requested"
    deadline = time.monotonic() + int(os.environ["MAESTRO_DRIVER_STARTUP_TIMEOUT"]) / 1000
    driver = subprocess.Popen(
        ["bash", str(Path(__file__).with_name("start-ios-smoke-driver.sh")), device, work, prepared],
        env={**os.environ, "CAPGO_DRIVER_LAUNCH_MARKER": str(marker)},
    )
    # Never attach to a pre-existing listener. The launcher checks the port
    # and registers the runner first. Maestro waits for XCTest on port 7001.
    command = ["maestro", "test", *sys.argv[5:]]
    flow = None
    while driver.poll() is None:
        if time.monotonic() >= deadline:
            sys.exit("XCTest startup exceeded the recovery driver budget")
        if flow is None and marker.exists():
            flow = subprocess.Popen(command)
        if flow is not None:
            check_exit(flow.poll())
        time.sleep(0.1)
    check_exit(driver.returncode)
    if flow is None:
        flow = subprocess.Popen(command)
    check_exit(flow.wait())


if __name__ == "__main__":
    main()
