#!/usr/bin/env python3
"""Checks that strip-ios-runtime-perf-checker.py removes only the injected checker, from the right file."""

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
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.workspace = os.path.realpath(workspace.name)
        self.derived_data = os.path.join(self.workspace, ".ci-ios-test-dd")
        self.products = os.path.join(self.derived_data, "Build", "Products")
        os.makedirs(self.products)

    def write_xctestrun(self, plist, name="Tests_iphonesimulator-arm64.xctestrun"):
        path = os.path.join(self.products, name)
        with open(path, "wb") as handle:
            plistlib.dump(plist, handle)
        return path

    def run_script(self, derived_data=None):
        env = {
            "PATH": os.environ.get("PATH", ""),
            "GITHUB_WORKSPACE": self.workspace,
            "CAPGO_IOS_DERIVED_DATA": derived_data if derived_data is not None else self.derived_data,
        }
        return subprocess.run([sys.executable, "-I", SCRIPT], capture_output=True, text=True, env=env)

    @staticmethod
    def target_env(plist, key="EnvironmentVariables"):
        return plist["TestConfigurations"][0]["TestTargets"][0][key]

    def test_removes_checker_library_and_settings_only(self):
        source = self.write_xctestrun(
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
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        target = result.stdout.strip()
        self.assertEqual(target, source[: -len(".xctestrun")] + ".ci.xctestrun")
        with open(target, "rb") as handle:
            output = plistlib.load(handle)
        self.assertEqual(self.target_env(output), {"OS_ACTIVITY_DT_MODE": "YES"})
        self.assertEqual(
            self.target_env(output, "TestingEnvironmentVariables"), {"DYLD_INSERT_LIBRARIES": "/tmp/libOther.dylib"}
        )
        self.assertIn("libRPAC.dylib", result.stderr)

    def test_leaves_an_xctestrun_without_the_checker_unchanged(self):
        plist = xctestrun({"DYLD_INSERT_LIBRARIES": "/tmp/libOther.dylib", "TERM": "dumb"})
        self.write_xctestrun(plist)
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        with open(result.stdout.strip(), "rb") as handle:
            self.assertEqual(plistlib.load(handle), plist)
        self.assertIn("nothing", result.stderr)

    def test_rerun_ignores_its_own_previous_copy(self):
        self.write_xctestrun(xctestrun({"PERFC_ENABLE_PROFILE_MODE": "1"}))
        self.assertEqual(self.run_script().returncode, 0)
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_rejects_derived_data_outside_the_workspace(self):
        outside = tempfile.TemporaryDirectory()
        self.addCleanup(outside.cleanup)
        os.makedirs(os.path.join(outside.name, "Build", "Products"))
        result = self.run_script(derived_data=outside.name)
        self.assertEqual(result.returncode, 2)
        self.assertIn("outside", result.stderr)

    def test_rejects_traversal_out_of_the_workspace(self):
        result = self.run_script(derived_data=os.path.join(self.workspace, "..", ".."))
        self.assertEqual(result.returncode, 2)
        self.assertIn("outside", result.stderr)

    def test_rejects_a_symlinked_xctestrun_that_leaves_the_products_folder(self):
        outside = tempfile.TemporaryDirectory()
        self.addCleanup(outside.cleanup)
        real = os.path.join(outside.name, "Escape.xctestrun")
        with open(real, "wb") as handle:
            plistlib.dump(xctestrun({}), handle)
        os.symlink(real, os.path.join(self.products, "Escape.xctestrun"))
        result = self.run_script()
        self.assertEqual(result.returncode, 2)
        self.assertIn("outside", result.stderr)

    def test_requires_exactly_one_xctestrun(self):
        result = self.run_script()
        self.assertEqual(result.returncode, 2)
        self.assertIn("exactly one", result.stderr)
        self.write_xctestrun(xctestrun({}), "A.xctestrun")
        self.write_xctestrun(xctestrun({}), "B.xctestrun")
        result = self.run_script()
        self.assertEqual(result.returncode, 2)
        self.assertIn("found 2", result.stderr)


if __name__ == "__main__":
    unittest.main()
