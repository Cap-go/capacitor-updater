#!/usr/bin/env bash
set -euo pipefail

repo_root="$PWD"
scratch=$(mktemp -d "${TMPDIR:-/tmp}/capgo-bench.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
for revision in "$BASE_SHA" "$HEAD_SHA"; do
  echo "iOS benchmark $revision"
  dir="$scratch/$revision"
  mkdir -p "$dir/ios/Tests/CapacitorUpdaterPluginTests"
  git archive "$revision" Package.swift ios/Sources ios/Tests scripts/test-ios.sh | tar -xf - -C "$dir"
  tests="$dir/ios/Tests/CapacitorUpdaterPluginTests"
  if git cat-file -e "$revision:core/Cargo.toml" 2>/dev/null; then
    rev_commit="$(git rev-parse --verify "$revision^{commit}")"
    head_commit="$(git rev-parse --verify "$HEAD_SHA^{commit}")"
    mkdir -p "$dir/ios/Frameworks"
    if [[ "$rev_commit" == "$head_commit" && -d "$repo_root/ios/Frameworks/CapgoUpdaterCore.xcframework" ]]; then
      cp -R "$repo_root/ios/Frameworks/CapgoUpdaterCore.xcframework" "$dir/ios/Frameworks/CapgoUpdaterCore.xcframework"
    else
      archive_paths=(core scripts/build-core.sh)
      if git cat-file -e "$revision:core-c" 2>/dev/null; then
        archive_paths+=(core-c)
      fi
      git archive "$revision" "${archive_paths[@]}" | tar -xf - -C "$dir"
      (cd "$dir" && CAPGO_CORE_IOS_SIMULATOR_ONLY=1 bash scripts/build-core.sh ios)
    fi
    cp "$repo_root/scripts/perf/CoreInstallPerfTests.swift" "$tests/InstallPerfTests.swift"
  else
    # Expose the fixture to InstallPerfTests without importing tests that depend on newer plugin APIs.
    if [[ -f "$tests/NetworkTransportTests.swift" ]]; then
      sed 's/^private final class LoopbackHTTPServer {/final class LoopbackHTTPServer {/' "$tests/NetworkTransportTests.swift" > "$dir/transport.swift"
      mv "$dir/transport.swift" "$tests/NetworkTransportTests.swift"
    fi
  fi
  (
    cd "$dir"
    CAPGO_IOS_RUN_PERF=1 \
      CAPGO_IOS_TEST_ACTION="${CAPGO_IOS_TEST_ACTION:-test}" \
      CAPGO_IOS_DERIVED_DATA="$dir/dd" \
      bash scripts/test-ios.sh \
        -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testColdManifestInstall \
        -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testWarmManifestInstall \
        -only-testing:CapacitorUpdaterPluginTests/InstallPerfTests/testNativeFileOperations
  )
done
