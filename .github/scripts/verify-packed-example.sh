#!/usr/bin/env bash
set -euo pipefail

platform="${1:-}"
case "$platform" in
  android | ios | web) ;;
  *)
    echo "Usage: $0 <android|ios|web>"
    exit 1
    ;;
esac

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp_root="${RUNNER_TEMP:-$(mktemp -d)}"
pack_dir="$tmp_root/plugin-package"
test_app="$tmp_root/plugin-example-app"
skip_package_build="${CAPGO_VERIFY_PACKED_SKIP_BUILD:-0}"

cd "$repo_root"

if [[ "$skip_package_build" != "1" ]]; then
  bun run build
fi

rm -rf "$pack_dir" "$test_app"
mkdir -p "$pack_dir" "$test_app"
if [[ "$platform" == android && "${GITHUB_ACTIONS:-}" == true ]]; then
  # The preceding stripped build leaves its sync settings in the CI checkout.
  git restore --source=HEAD --worktree -- android/gradle.properties
fi
bun pm pack --destination "$pack_dir" --quiet

shopt -s nullglob
packed_packages=("$pack_dir"/*.tgz)
shopt -u nullglob
if [[ "${#packed_packages[@]}" -ne 1 ]]; then
  echo "Expected exactly one package tarball, found ${#packed_packages[@]}"
  exit 1
fi

plugin_name="$(bun -e 'console.log(require("./package.json").name)')"
cp -R example-app/. "$test_app/"
cd "$test_app"
bun remove "$plugin_name"
bun add "${packed_packages[0]}"
bun run build

case "$platform" in
  android)
    if [[ ! -d android ]]; then
      bunx cap add android
    fi
    bunx cap sync android
    cd android
    ./gradlew build test
    if [[ "${CAPGO_VERIFY_PACKED_RELEASE_ANDROID:-0}" == "1" ]]; then
      ./gradlew assembleRelease
    fi
    ;;
  ios)
    if [[ ! -d ios ]]; then
      bunx cap add ios
    fi
    bunx cap sync ios
    if [[ -d ios/App/App.xcworkspace ]]; then
      xcodebuild \
        -workspace ios/App/App.xcworkspace \
        -scheme App \
        -destination generic/platform=iOS \
        -derivedDataPath "$tmp_root/plugin-example-derived-data" \
        CODE_SIGNING_ALLOWED=NO
    else
      xcodebuild \
        -project ios/App/App.xcodeproj \
        -scheme App \
        -destination generic/platform=iOS \
        -clonedSourcePackagesDirPath "$tmp_root/plugin-example-swiftpm" \
        -derivedDataPath "$tmp_root/plugin-example-derived-data" \
        CODE_SIGNING_ALLOWED=NO
    fi
    ;;
  web)
    ;;
esac
