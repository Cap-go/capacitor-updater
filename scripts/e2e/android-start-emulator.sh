#!/usr/bin/env bash
# Creates an API 30 AOSP emulator and starts it headless in the background, so CI overlaps the
# boot with the app build. scripts/e2e/run.mjs waits for sys.boot_completed before installing.
set -euo pipefail

: "${ANDROID_HOME:?ANDROID_HOME must be set}"
image="system-images;android-30;default;x86_64"
sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
avdmanager="$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager"

rm -rf "$ANDROID_HOME/.temp"
export ANDROID_AVD_HOME="${RUNNER_TEMP:-/tmp}/capgo-e2e-avd"
mkdir -p "$ANDROID_AVD_HOME"
if [[ ! -f "$ANDROID_HOME/system-images/android-30/default/x86_64/system.img" ]]; then
  (yes || true) | "$sdkmanager" --install "$image" >/dev/null
fi
if [[ ! -x "$ANDROID_HOME/emulator/emulator" ]]; then
  (yes || true) | "$sdkmanager" --install emulator >/dev/null
fi

echo no | "$avdmanager" create avd --force -n capgo-e2e -k "$image" -d pixel_7 >/dev/null
# A larger heap and fixed RAM keep the WebView from being killed while the runner builds.
cat >> "$ANDROID_AVD_HOME/capgo-e2e.avd/config.ini" <<'CONFIG'
hw.ramSize=3072
vm.heapSize=512
disk.dataPartition.size=4G
hw.keyboard=yes
CONFIG

nohup "$ANDROID_HOME/emulator/emulator" -avd capgo-e2e -no-window -gpu swiftshader_indirect -no-snapshot \
  -noaudio -no-boot-anim -camera-back none -camera-front none -no-metrics -accel on \
  >"${RUNNER_TEMP:-/tmp}/emulator.log" 2>&1 &
echo "Emulator starting (pid $!)"
