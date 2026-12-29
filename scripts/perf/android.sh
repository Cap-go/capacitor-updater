#!/usr/bin/env bash
set -euo pipefail

repo_root="$PWD"
# Compile a standalone benchmark APK with each revision's production sources and the same instrumentation.
scratch=$(mktemp -d "${TMPDIR:-/tmp}/capgo-bench.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
ln -s "$repo_root/node_modules" "$scratch/node_modules"
revisions=("$BASE_SHA" "$HEAD_SHA")
# During the parallel ZIP rollout, time the last ordered release on the same emulator.
ordered=0d3164cca9d965f2f739b82e444cea10c21f9071
# The merge checkout only includes its parents. Never silently omit the baseline.
if ! git cat-file -e "$ordered^{commit}" 2>/dev/null; then
  git fetch --no-tags --depth=1 origin "$ordered"
fi
if [[ "$(git rev-parse --verify "$BASE_SHA^{commit}")" != "$ordered" ]]; then
  revisions=("$ordered" "${revisions[@]}")
fi
for revision in "${revisions[@]}"; do
  echo "Android benchmark $revision"
  dir="$scratch/$revision"
  mkdir -p "$dir/android/src/androidTest/java"
  git archive "$revision" android/src/main android/src/shakeMenuStub android/gradle android/gradlew android/gradle.properties android/settings.gradle android/build.gradle android/consumer-rules.pro android/proguard-rules.pro | tar -xf - -C "$dir"
  ln -s "$scratch/node_modules" "$dir/node_modules"
  if git cat-file -e "$revision:core/Cargo.toml" 2>/dev/null; then
    rev_commit="$(git rev-parse --verify "$revision^{commit}")"
    head_commit="$(git rev-parse --verify "$HEAD_SHA^{commit}")"
    rm -rf "$dir/android/src/main/jniLibs"
    if [[ "$rev_commit" == "$head_commit" && -d "$repo_root/android/src/main/jniLibs" ]]; then
      cp -R "$repo_root/android/src/main/jniLibs" "$dir/android/src/main/jniLibs"
    else
      archive_paths=(core scripts/build-core.sh)
      if git cat-file -e "$revision:core-c" 2>/dev/null; then
        archive_paths+=(core-c)
      fi
      git archive "$revision" "${archive_paths[@]}" | tar -xf - -C "$dir"
      (cd "$dir" && CAPGO_CORE_ANDROID_ABIS=x86_64 bash scripts/build-core.sh android)
    fi
    mkdir -p "$dir/android/src/androidTest/java/ee/forgr/capacitor_updater"
    cp "$repo_root/scripts/perf/CoreInstallBenchmark.java" "$dir/android/src/androidTest/java/ee/forgr/capacitor_updater/CoreInstallBenchmark.java"
  else
    cp "$repo_root/scripts/perf/NativeInstallBenchmark.java" "$dir/android/src/androidTest/java/"
    # The ordered release predates ParallelZip. Keep the timed fixtures identical across revisions.
    if git cat-file -e "$revision:android/src/androidTest/java/ee/forgr/capacitor_updater/StoredZipTest.java" 2>/dev/null; then
      git show "$revision:android/src/androidTest/java/ee/forgr/capacitor_updater/StoredZipTest.java" > "$dir/android/src/androidTest/java/StoredZipTest.java"
    fi
  fi
  (cd "$dir/android" && ./gradlew assembleDebugAndroidTest)
  if [[ "${BUILD_ONLY:-0}" == 1 ]]; then continue; fi
  if ! (cd "$dir/android" && ./gradlew connectedDebugAndroidTest); then
    # The scratch directory is removed on exit, so surface the failing instrumentation case in CI.
    find "$dir/android/build/outputs/androidTest-results" -name 'TEST-*.xml' -exec \
      sed -n '/<failure/,/<\/failure>/p; /<error /,/<\/error>/p' {} \;
    exit 1
  fi
  grep -hE 'CapgoBench.*(run=|STORED ordered parity)' "$dir"/android/build/outputs/androidTest-results/connected/debug/*/logcat* || adb logcat -d -s CapgoBench:I
done
