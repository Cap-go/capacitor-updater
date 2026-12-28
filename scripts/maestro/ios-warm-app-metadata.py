"""Read stock app metadata after CoreSimulator has mounted the runtime."""

import json
import os
from pathlib import Path
import subprocess


def warm_apps(runtimes, version):
    identifier = "com.apple.CoreSimulator.SimRuntime.iOS-" + version.replace(".", "-")
    for runtime in runtimes:
        if not isinstance(runtime, dict) or runtime.get("identifier") != identifier or not runtime.get("isAvailable"):
            continue
        root = runtime.get("runtimeRoot")
        if isinstance(root, str) and Path(root).is_absolute():
            return read_metadata(Path(root))
    return 0


def read_metadata(root):
    count = 0
    for info in (root / "Applications").glob("*.app/Info.plist"):
        try:
            with info.open("rb") as stream:
                stream.read(65536)
            count += 1
        except OSError:
            continue
    return count


if __name__ == "__main__":
    version = os.environ.get("CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME")
    if version and os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        output = subprocess.check_output(["xcrun", "simctl", "list", "runtimes", "--json"])
        warmed = warm_apps(json.loads(output)["runtimes"], version)
        print(f"[bootstrap] read metadata for {warmed} stock apps before boot")
