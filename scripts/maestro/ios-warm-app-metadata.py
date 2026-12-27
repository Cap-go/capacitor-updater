"""Read stock app metadata during asset staging, ahead of LaunchServices migration."""

import os
from pathlib import Path
import plistlib
import sys


def warm_apps(volumes, version, ready):
    for root in volumes.glob("iOS_*/Library/Developer/CoreSimulator/Profiles/Runtimes/*.simruntime/Contents/Resources/RuntimeRoot"):
        if ready.exists():
            break
        try:
            with (root / "System/Library/CoreServices/SystemVersion.plist").open("rb") as stream:
                if plistlib.load(stream).get("ProductVersion") != version:
                    continue
        except (OSError, ValueError, plistlib.InvalidFileException):
            continue
        return read_metadata(root, ready)
    return 0


def read_metadata(root, ready):
    count = 0
    for info in (root / "Applications").glob("*.app/Info.plist"):
        if ready.exists():
            break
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
        warmed = warm_apps(Path("/Library/Developer/CoreSimulator/Volumes"), version, Path(sys.argv[1]))
        print(f"[bootstrap] read metadata for {warmed} stock apps before boot")
