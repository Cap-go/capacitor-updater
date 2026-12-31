"""Read stock app metadata after CoreSimulator has mounted the runtime."""

from concurrent.futures import ThreadPoolExecutor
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


def warm_registration(bundle):
    paths = (bundle / bundle.stem, bundle / "_CodeSignature/CodeResources")
    return sum(warm_file(path) for path in paths if path.is_file())


def warm_localized_names(bundle):
    # Avoid walking every localization or loading unrelated UI strings.
    paths = (bundle / f"{language}.lproj/InfoPlist.strings" for language in ("en", "English", "Base"))
    return sum(warm_file(path) for path in paths if path.is_file())


def read_metadata(root):
    count = 0
    # LaunchServices also registers bundled extensions. Keep the main apps
    # first so an expensive PlugIns scan cannot displace their reads.
    apps = root / "Applications"
    bundles = []
    # Overlap independent reads on cold mounts, keeping the same two-reader
    # cap as registration. Drain each phase before scanning the next one.
    with ThreadPoolExecutor(max_workers=2) as pool:
        for pattern in ("*.app/Info.plist", "*.app/PlugIns/*.appex/Info.plist"):
            manifests = list(apps.glob(pattern))
            count += sum(pool.map(warm_file, manifests))
            bundles.extend(info.parent for info in manifests)

        system_extensions = warm_system_metadata(root, pool)
        # LaunchServices registers code as well as manifests. Use only the
        # remaining budget for app and bundled extension headers and signatures.
        # Skip nonstandard executable names instead of parsing arbitrary paths.
        # Keep stock apps ahead of extensions even on cold runtime mounts.
        # Limit concurrent disk reads and join both workers before boot.
        registration = sum(pool.map(warm_registration, (p for p in bundles if p.suffix == ".app")))
        registration += sum(pool.map(warm_registration, (p for p in bundles if p.suffix == ".appex")))
        print(f"[bootstrap] read {registration} stock app registration files before boot", flush=True)
        # Reuse the discovered system bundles only after app registration,
        # within the same warmup deadline and worker limit.
        system_files = sum(pool.map(warm_registration, system_extensions))
        print(f"[bootstrap] read {system_files} system extension registration files before boot", flush=True)
        # Spend only leftover warmup time on localized registration names.
        names = sum(pool.map(warm_localized_names, bundles + system_extensions))
        print(f"[bootstrap] read {names} localized registration files before boot", flush=True)
    return count


def warm_system_metadata(root, pool):
    # These plugins dominated first boot. Some runtimes omit standalone
    # binaries. Keep app metadata ahead of these optional reads.
    folder = root / "System/Library/DataClassMigrators"
    warmed = 0
    observed = ("00LaunchServicesMigrator", "CoreLocationMigrator", "FaceTimeMigrator",
                "PreferencesMigrator", "HAENDataMigrator", "MCMDM", "MessageAccountsMigrator",
                "AddressBookLegacy", "CloudTabsMigrator", "TVMigrator", "MCProfile")
    for name in observed:
        bundle = folder / f"{name}.migrator"
        if bundle.is_dir():
            warmed += warm_file(bundle / "Info.plist")
            warmed += warm_file(bundle / name)
    print(f"[bootstrap] read {warmed} migration files before boot", flush=True)

    library = root / "System/Library"
    # LaunchServices, CoreLocation and the subsequent system app launch can
    # dominate cold boots. These files sit outside the Applications scan.
    springboard = library / "CoreServices/SpringBoard.app"
    startup = (root / "usr/libexec/lsd", library / "LaunchDaemons/com.apple.lsd.plist",
               root / "usr/libexec/locationd", library / "LaunchDaemons/com.apple.locationd.plist",
               springboard / "Info.plist", springboard / "SpringBoard", springboard / "_CodeSignature/CodeResources")
    services = sum(pool.map(warm_file, (path for path in startup if path.is_file())))
    print(f"[bootstrap] read {services} boot service files before boot", flush=True)

    # Use the remaining two-second budget for standalone system extensions.
    directories = (library / "ExtensionKit/Extensions", library / "PlugIns")
    system_extensions = []
    extensions = 0
    for directory in directories:
        manifests = list(directory.glob("*.appex/Info.plist"))
        extensions += sum(pool.map(warm_file, manifests))
        system_extensions.extend(info.parent for info in manifests)
    print(f"[bootstrap] read {extensions} system extension manifests before boot", flush=True)

    # Boot status samples only show a subset of migration plugins. Use
    # leftover time for the rest of their manifests, skipping prior reads.
    manifests = (info for info in folder.glob("*.migrator/Info.plist") if info.parent.stem not in observed)
    remaining = sum(pool.map(warm_file, manifests))
    print(f"[bootstrap] read {remaining} additional migration manifests before boot", flush=True)
    return system_extensions


if __name__ == "__main__":
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        output = subprocess.check_output(["xcrun", "simctl", "list", "--json"])
        warmed = warm_apps(json.loads(output), sys.argv[1])
        print(f"[bootstrap] read metadata for {warmed} stock apps and extensions before boot", flush=True)
