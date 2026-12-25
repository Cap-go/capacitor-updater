#!/usr/bin/env python3

import importlib.util
import io
import json
import subprocess
import unittest
from unittest import mock

MODULE_PATH = __file__.replace("test-select-ios-test-destination.py", "select_ios_test_destination.py")
spec = importlib.util.spec_from_file_location("select_ios_test_destination", MODULE_PATH)
module = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(module)


class SelectIosTestDestinationTests(unittest.TestCase):
    def test_prefers_listed_device_on_newest_runtime(self) -> None:
        payload = {
            "devices": {
                "com.apple.CoreSimulator.SimRuntime.iOS-18-5": [
                    {
                        "name": "iPhone SE (3rd generation)",
                        "udid": "old-se",
                        "isAvailable": True,
                    }
                ],
                "com.apple.CoreSimulator.SimRuntime.iOS-26-2": [
                    {
                        "name": "iPhone 16e",
                        "udid": "new-16e",
                        "isAvailable": True,
                    },
                    {
                        "name": "iPhone SE (3rd generation)",
                        "udid": "new-se",
                        "isAvailable": True,
                    },
                ],
            }
        }

        stdout = io.StringIO()
        with mock.patch.object(
            subprocess,
            "check_output",
            return_value=json.dumps(payload),
        ):
            with mock.patch("sys.stdout", stdout), mock.patch("sys.stderr"):
                result = module.main()
        self.assertEqual(result, 0)
        self.assertEqual(stdout.getvalue(), "id=new-16e")

    def test_prints_id_destination(self) -> None:
        payload = {
            "devices": {
                "com.apple.CoreSimulator.SimRuntime.iOS-18-5": [
                    {
                        "name": "iPhone SE (3rd generation)",
                        "udid": "abc-123",
                        "isAvailable": True,
                    }
                ]
            }
        }

        stdout = io.StringIO()
        with mock.patch.object(
            subprocess,
            "check_output",
            return_value=json.dumps(payload),
        ):
            with mock.patch("sys.stdout", stdout), mock.patch("sys.stderr"):
                result = module.main()
        self.assertEqual(result, 0)
        self.assertEqual(stdout.getvalue(), "id=abc-123")


if __name__ == "__main__":
    unittest.main()