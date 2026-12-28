"""Read stock app metadata after CoreSimulator has mounted the runtime."""

from itertools import chain
import json
import os
from pathlib import Path
import subprocess
import sys


def warm_apps(inventory, selected):
    devices = inventory["devices"]
    for runtime in inventory["runtimes"]:
        if not isinstance(runtime, dict) or not runtime.get("isAvailable"):
            continue
        identifier = runtime.get("identifier")
        if not isinstance(identifier, str) or not identifier.startswith("com.apple.CoreSimulator.SimRuntime.iOS-"):
            continue
        if not any(device.get("udid") == selected for device in devices.get(identifier, [])):
            continue
        root = runtime.get("runtimeRoot")
        if isinstance(root, str) and Path(root).is_absolute():
            return read_metadata(Path(root))
    return 0


def read_metadata(root):
    count = 0
    # LaunchServices also registers bundled extensions. Keep the main apps
    # first so an expensive PlugIns scan cannot displace their reads.
    apps = root / "Applications"
    for info in chain(apps.glob("*.app/Info.plist"), apps.glob("*.app/PlugIns/*.appex/Info.plist")):
        try:
            with info.open("rb") as stream:
                stream.read(65536)
            count += 1
        except OSError:
            continue
    return count


if __name__ == "__main__":
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        output = subprocess.check_output(["xcrun", "simctl", "list", "--json"])
        warmed = warm_apps(json.loads(output), sys.argv[1])
        print(f"[bootstrap] read metadata for {warmed} stock apps and extensions before boot")
