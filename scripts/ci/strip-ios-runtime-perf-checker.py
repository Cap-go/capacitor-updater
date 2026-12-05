#!/usr/bin/env python3
"""Write a copy of the CI .xctestrun without Xcode's injected Thread Performance Checker.

xcodebuild generates the SwiftPM scheme's .xctestrun with the runtime performance checker
(DYLD_INSERT_LIBRARIES=/usr/lib/libRPAC.dylib plus PERFC_* settings). The checker never fails a
test; it only prints diagnostics. On 3-core CI runners, each diagnostic it captured stalled the
whole test process for 10-20s while it took and symbolicated a backtrace, so unrelated XCTest
waits (3-5s) timed out at random. CI runs the copy; local runs keep the checker.

The script takes no path arguments. It reads the single .xctestrun from the Build/Products folder
of CAPGO_IOS_DERIVED_DATA, which must resolve inside GITHUB_WORKSPACE (or the current directory
when GITHUB_WORKSPACE is unset), writes `<name>.ci.xctestrun` next to it (__TESTROOT__ resolves to
the .xctestrun directory) and prints the path of the copy.
"""

import os
import plistlib
import sys

CHECKER_LIBRARY = "libRPAC.dylib"
ENV_KEYS = ("EnvironmentVariables", "TestingEnvironmentVariables")
SUFFIX = ".xctestrun"
CI_SUFFIX = ".ci.xctestrun"


class SetupError(Exception):
    pass


def contained(path, base):
    """Resolves `path` and returns it only when it stays inside the already resolved `base`."""
    resolved = os.path.realpath(path)
    if resolved != base and not resolved.startswith(base + os.sep):
        raise SetupError(f"{path} resolves outside {base}")
    return resolved


def products_directory():
    workspace = os.path.realpath(os.environ.get("GITHUB_WORKSPACE") or os.getcwd())
    derived_data = os.environ.get("CAPGO_IOS_DERIVED_DATA")
    if not derived_data:
        raise SetupError("CAPGO_IOS_DERIVED_DATA is not set")
    return contained(os.path.join(derived_data, "Build", "Products"), workspace)


def source_xctestrun(products):
    names = [
        name
        for name in os.listdir(products)
        if name.endswith(SUFFIX) and not name.endswith(CI_SUFFIX)
    ]
    if len(names) != 1:
        raise SetupError(f"Expected exactly one {SUFFIX} in {products}, found {len(names)}")
    return contained(os.path.join(products, names[0]), products)


def strip_environment(env):
    removed = []
    for key in [k for k in env if k.startswith("PERFC_")]:
        removed.append(key)
        del env[key]
    inserted = env.get("DYLD_INSERT_LIBRARIES")
    if isinstance(inserted, str):
        libraries = [lib for lib in inserted.split(":") if lib]
        kept = [lib for lib in libraries if os.path.basename(lib) != CHECKER_LIBRARY]
        if len(kept) != len(libraries):
            removed.append(f"DYLD_INSERT_LIBRARIES:{CHECKER_LIBRARY}")
            if kept:
                env["DYLD_INSERT_LIBRARIES"] = ":".join(kept)
            else:
                del env["DYLD_INSERT_LIBRARIES"]
    return removed


def walk(node, removed):
    if isinstance(node, dict):
        for key, value in node.items():
            if key in ENV_KEYS and isinstance(value, dict):
                removed.extend(strip_environment(value))
            else:
                walk(value, removed)
    elif isinstance(node, list):
        for item in node:
            walk(item, removed)


def main():
    try:
        products = products_directory()
        source = source_xctestrun(products)
        target = contained(source[: -len(SUFFIX)] + CI_SUFFIX, products)
    except (SetupError, OSError) as error:
        print(f"Cannot prepare the CI xctestrun: {error}", file=sys.stderr)
        return 2
    with open(source, "rb") as handle:
        plist = plistlib.load(handle)
    removed = []
    walk(plist, removed)
    with open(target, "wb") as handle:
        plistlib.dump(plist, handle, fmt=plistlib.FMT_XML)
    summary = ", ".join(sorted(set(removed))) if removed else "nothing (checker not injected)"
    print(f"Runtime performance checker removed from the CI xctestrun: {summary}", file=sys.stderr)
    print(target)
    return 0


if __name__ == "__main__":
    sys.exit(main())
