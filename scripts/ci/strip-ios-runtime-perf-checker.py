#!/usr/bin/env python3
"""Write a copy of an .xctestrun without Xcode's injected Thread Performance Checker.

xcodebuild generates the SwiftPM scheme's .xctestrun with the runtime performance checker
(DYLD_INSERT_LIBRARIES=/usr/lib/libRPAC.dylib plus PERFC_* settings). The checker never fails a
test; it only prints diagnostics. On 3-core CI runners, each diagnostic it captured stalled the
whole test process for 10-20s while it took and symbolicated a backtrace, so unrelated XCTest
waits (3-5s) timed out at random. CI runs the copy; local runs keep the checker.

Usage: strip-ios-runtime-perf-checker.py <input.xctestrun> <output.xctestrun>
The output must sit next to the input: __TESTROOT__ resolves to the .xctestrun directory.
"""

import os
import plistlib
import sys

CHECKER_LIBRARY = "libRPAC.dylib"
ENV_KEYS = ("EnvironmentVariables", "TestingEnvironmentVariables")


def strip_environment(env):
    removed = []
    for key in [k for k in env if k.startswith("PERFC_")]:
        removed.append(key)
        del env[key]
    inserted = env.get("DYLD_INSERT_LIBRARIES")
    if isinstance(inserted, str):
        kept = [lib for lib in inserted.split(":") if lib and os.path.basename(lib) != CHECKER_LIBRARY]
        if len(kept) != len([lib for lib in inserted.split(":") if lib]):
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


def main(argv):
    if len(argv) != 3:
        print(__doc__.strip().splitlines()[-2], file=sys.stderr)
        return 2
    source, target = argv[1], argv[2]
    if os.path.dirname(os.path.abspath(source)) != os.path.dirname(os.path.abspath(target)):
        print("The output .xctestrun must be in the same directory as the input", file=sys.stderr)
        return 2
    with open(source, "rb") as handle:
        plist = plistlib.load(handle)
    removed = []
    walk(plist, removed)
    with open(target, "wb") as handle:
        plistlib.dump(plist, handle, fmt=plistlib.FMT_XML)
    summary = ", ".join(sorted(set(removed))) if removed else "nothing (checker not injected)"
    print(f"Runtime performance checker removed from the CI xctestrun: {summary}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
