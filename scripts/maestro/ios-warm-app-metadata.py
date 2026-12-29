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


def warm_file(path):
    try:
        with path.open("rb") as stream:
            stream.read(65536)
        return True
    except OSError:
        return False


def read_metadata(root):
    count = 0
    # LaunchServices also registers bundled extensions. Keep the main apps
    # first so an expensive PlugIns scan cannot displace their reads.
    apps = root / "Applications"
    for info in chain(apps.glob("*.app/Info.plist"), apps.glob("*.app/PlugIns/*.appex/Info.plist")):
        count += warm_file(info)

    # These plugins dominated first boot. Some runtimes omit standalone
    # binaries. Keep app metadata ahead of these optional reads.
    folder = root / "System/Library/DataClassMigrators"
    warmed = 0
    # Later migration samples still showed FaceTime, Preferences and
    # HAENDataMigrator after CoreLocation. Keep the same supervisor cap.
    for name in ("00LaunchServicesMigrator", "CoreLocationMigrator", "FaceTimeMigrator",
                 "PreferencesMigrator", "HAENDataMigrator"):
        bundle = folder / f"{name}.migrator"
        if bundle.is_dir():
            warmed += warm_file(bundle / "Info.plist")
            warmed += warm_file(bundle / name)
    print(f"[bootstrap] read {warmed} migration files before boot")

    # Standalone system extensions are outside Applications. Only use
    # what remains of the same two-second budget for their manifests.
    library = root / "System/Library"
    directories = (library / "ExtensionKit/Extensions", library / "PlugIns")
    extensions = sum(warm_file(info) for directory in directories for info in directory.glob("*.appex/Info.plist"))
    print(f"[bootstrap] read {extensions} system extension manifests before boot")
    return count


if __name__ == "__main__":
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        output = subprocess.check_output(["xcrun", "simctl", "list", "--json"])
        warmed = warm_apps(json.loads(output), sys.argv[1])
        print(f"[bootstrap] read metadata for {warmed} stock apps and extensions before boot")
