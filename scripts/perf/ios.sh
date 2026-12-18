#!/usr/bin/env bash
set -euo pipefail

scratch=$(mktemp -d "${TMPDIR:-/tmp}/capgo-bench.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
for revision in "$BASE_SHA" "$HEAD_SHA"; do
  echo "iOS benchmark $revision"
  dir="$scratch/$revision"
  mkdir -p "$dir/ios/Tests/CapacitorUpdaterPluginTests"
  git archive "$revision" Package.swift ios/Sources ios/Tests scripts/test-ios.sh | tar -xf - -C "$dir"
  tests="$dir/ios/Tests/CapacitorUpdaterPluginTests"
  cp ios/Tests/CapacitorUpdaterPluginTests/{InstallPerfTests,TestZipWriter}.swift "$tests/"
  # Expose the fixture to InstallPerfTests without importing tests that depend on newer plugin APIs.
  sed 's/^private final class LoopbackHTTPServer {/final class LoopbackHTTPServer {/' "$tests/NetworkTransportTests.swift" > "$dir/transport.swift"
  mv "$dir/transport.swift" "$tests/NetworkTransportTests.swift"
  (cd "$dir" && CAPGO_IOS_RUN_PERF=1 CAPGO_IOS_DERIVED_DATA="$dir/dd" bash scripts/test-ios.sh -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testColdManifestInstall -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testWarmManifestInstall -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testNativeFileOperations)
done
