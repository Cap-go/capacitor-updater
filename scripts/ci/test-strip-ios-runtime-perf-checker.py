#!/usr/bin/env python3
"""Checks that strip-ios-runtime-perf-checker.py removes only the injected checker."""

import os
import plistlib
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "strip-ios-runtime-perf-checker.py")


def xctestrun(environment, testing_environment=None):
    target = {"BlueprintName": "CapacitorUpdaterPluginTests", "EnvironmentVariables": environment}
    if testing_environment is not None:
        target["TestingEnvironmentVariables"] = testing_environment
    return {
        "__xctestrun_metadata__": {"FormatVersion": 2},
        "TestConfigurations": [{"Name": "Test Scheme Action", "TestTargets": [target]}],
    }


class StripRuntimePerfCheckerTests(unittest.TestCase):
    def run_script(self, plist, output_name="out.ci.xctestrun"):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        directory = workspace.name
        source = os.path.join(directory, "in.xctestrun")
        with open(source, "wb") as handle:
            plistlib.dump(plist, handle)
        target = os.path.join(directory, output_name)
        result = subprocess.run([sys.executable, "-I", SCRIPT, source, target], capture_output=True, text=True)
        output = None
        if result.returncode == 0:
            with open(target, "rb") as handle:
                output = plistlib.load(handle)
        return result, output

    def target_env(self, plist, key="EnvironmentVariables"):
        return plist["TestConfigurations"][0]["TestTargets"][0][key]

    def test_removes_checker_library_and_settings_only(self):
        result, output = self.run_script(
            xctestrun(
                {
                    "DYLD_INSERT_LIBRARIES": "/usr/lib/libRPAC.dylib",
                    "PERFC_ENABLE_PROFILE_MODE": "1",
                    "PERFC_SUPPRESS_SYSTEM_REPORTS": "1",
                    "OS_ACTIVITY_DT_MODE": "YES",
                },
                {"DYLD_INSERT_LIBRARIES": "/tmp/libOther.dylib:/usr/lib/libRPAC.dylib", "PERFC_RESET_INSERT_LIBRARIES": "1"},
            )
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.target_env(output), {"OS_ACTIVITY_DT_MODE": "YES"})
        self.assertEqual(
            self.target_env(output, "TestingEnvironmentVariables"), {"DYLD_INSERT_LIBRARIES": "/tmp/libOther.dylib"}
        )
        self.assertIn("libRPAC.dylib", result.stdout)

    def test_leaves_an_xctestrun_without_the_checker_unchanged(self):
        plist = xctestrun({"DYLD_INSERT_LIBRARIES": "/tmp/libOther.dylib", "TERM": "dumb"})
        result, output = self.run_script(plist)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, plist)
        self.assertIn("nothing", result.stdout)

    def test_rejects_an_output_outside_the_input_directory(self):
        directory = tempfile.mkdtemp()
        source = os.path.join(directory, "in.xctestrun")
        with open(source, "wb") as handle:
            plistlib.dump(xctestrun({}), handle)
        other = tempfile.mkdtemp()
        try:
            result = subprocess.run(
                [sys.executable, "-I", SCRIPT, source, os.path.join(other, "out.xctestrun")], capture_output=True, text=True
            )
            self.assertEqual(result.returncode, 2)
            self.assertIn("same directory", result.stderr)
        finally:
            os.remove(source)
            os.rmdir(directory)
            os.rmdir(other)


if __name__ == "__main__":
    unittest.main()
