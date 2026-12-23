#!/usr/bin/env python3
"""Print an xcodebuild -destination for an available iPhone simulator (id=...)."""

from __future__ import annotations

import json
import re
import subprocess
import sys

PREFERRED_NAMES = (
    "iPhone 17 Pro",
    "iPhone 17",
    "iPhone 17e",
    "iPhone 16 Pro",
    "iPhone 16e",
    "iPhone 16",
    "iPhone 15 Pro",
    "iPhone 15",
    "iPhone SE (3rd generation)",
    "iPhone 14",
)


def runtime_version(runtime_id: str) -> tuple[int, int]:
    match = re.search(r"iOS-(\d+)-(\d+)", runtime_id)
    if not match:
        return (0, 0)
    return (int(match.group(1)), int(match.group(2)))


def preference_rank(device_name: str) -> int:
    for index, preferred in enumerate(PREFERRED_NAMES):
        if device_name == preferred:
            return index
    return len(PREFERRED_NAMES)


def main() -> int:
    try:
        payload = json.loads(
            subprocess.check_output(
                ["xcrun", "simctl", "list", "devices", "available", "-j"],
                text=True,
            )
        )
    except (subprocess.CalledProcessError, json.JSONDecodeError) as error:
        print(f"Failed to list iOS simulators: {error}", file=sys.stderr)
        return 1

    candidates: list[tuple[int, int, int, str, str]] = []
    for runtime_id, devices in payload.get("devices", {}).items():
        if "iOS" not in runtime_id:
            continue
        major, minor = runtime_version(runtime_id)
        for device in devices:
            if device.get("isAvailable") is False:
                continue
            name = device.get("name", "")
            udid = device.get("udid", "")
            if not name.startswith("iPhone") or not udid:
                continue
            candidates.append((preference_rank(name), -major, -minor, name, udid))

    if not candidates:
        print("No available iPhone simulator found", file=sys.stderr)
        return 1

    candidates.sort()
    _rank, _neg_major, _neg_minor, chosen_name, chosen_udid = candidates[0]
    print(f"id={chosen_udid}", end="")
    print(f" # {chosen_name}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())