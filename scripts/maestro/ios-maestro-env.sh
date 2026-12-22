#!/usr/bin/env bash
# Source from simulator-only runners. The caller removes IOS_MAESTRO_BIN_DIR on exit.
# Maestro lists every Android device before each iOS run (avdmanager list avd, adb start-server,
# emulator -list-avds) whenever it can reach an Android SDK. On macOS CI runners that cold probe
# took 30-90 s of every iOS job, so iOS runs hide the Android SDK from Maestro.
# Every variable Maestro 2.4.0 reads an Android SDK location from. All are unset for Maestro.
IOS_MAESTRO_ANDROID_SDK_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID)
# The ones that name an SDK install root, whose tree is also removed from PATH. ANDROID_SDK_HOME
# names the parent of .android and can be $HOME, which holds Maestro itself (~/.maestro/bin).
IOS_MAESTRO_ANDROID_SDK_ROOT_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK ANDROID)

ios_maestro_path() {
  local entry=""
  local filtered=""
  local sdk_var=""
  local sdk_dir=""
  local hidden=0
  local -a entries=()
  local -a kept=()

  # The extra ':' keeps a trailing empty field, which read would otherwise drop. Empty fields
  # (the working directory) are kept like any other entry.
  IFS=':' read -r -a entries <<< "$PATH:"
  for entry in "${entries[@]}"; do
    hidden=0
    for sdk_var in "${IOS_MAESTRO_ANDROID_SDK_ROOT_VARS[@]}"; do
      sdk_dir="${!sdk_var:-}"
      if [[ -n "$sdk_dir" && ( "$entry" == "${sdk_dir%/}" || "$entry" == "${sdk_dir%/}/"* ) ]]; then
        hidden=1
        break
      fi
    done
    if ((hidden)) || [[ "$entry" == */platform-tools || "$entry" == */platform-tools/ ]]; then
      continue
    fi
    kept+=("$entry")
  done
  filtered="$(IFS=':'; printf '%s' "${kept[*]}")"
  printf '%s\n' "$filtered"
}

# Maestro also lists physical iPhones with `xcrun devicectl list devices` before it picks the
# simulator. On hosted macOS runners each call took 15-60 s, and warming devicectl up first did
# not help. These runs only target a simulator, so Maestro gets an xcrun that answers that one
# query with no devices and forwards every other call to the real xcrun.
IOS_MAESTRO_BIN_DIR="$(mktemp -d "${TMPDIR:-/tmp}/capgo-ios-maestro-bin.XXXXXX")"
write_ios_maestro_xcrun() {
  local bin_dir="$1"

  cat >"$bin_dir/xcrun" <<'XCRUN'
#!/bin/sh
if [ "$#" -eq 5 ] && [ "$1" = devicectl ] && [ "$2" = --json-output ] && [ "$4" = list ] && [ "$5" = devices ]; then
  printf '{"result":{"devices":[]}}\n' >"$3"
  exit 0
fi
exec /usr/bin/xcrun "$@"
XCRUN
  chmod +x "$bin_dir/xcrun"
}
write_ios_maestro_xcrun "$IOS_MAESTRO_BIN_DIR"

IOS_MAESTRO_ENV=(env)
for ios_maestro_sdk_var in "${IOS_MAESTRO_ANDROID_SDK_VARS[@]}"; do
  IOS_MAESTRO_ENV+=(-u "$ios_maestro_sdk_var")
done
IOS_MAESTRO_ENV+=("PATH=$IOS_MAESTRO_BIN_DIR:$(ios_maestro_path)")
# Maestro probes the Android SDK on every run, even with `-p ios`: it starts avdmanager several
# times through ANDROID_HOME and friends, which costs tens of seconds per call on CI runners.
# These iOS-only scripts never need the Android SDK, so hide it. This runs only after
# ios_maestro_path has read the SDK roots to drop their directories from Maestro's PATH.
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID

run_with_timeout() {
  local timeout_seconds="$1"
  shift

  python3 - "$timeout_seconds" "$@" <<'PY'
import os
import signal
import subprocess
import sys
import time

# Record cancellation even during Popen, before the group ID is available.
cancelled = 0


def cancel(signum, _frame):
    global cancelled
    cancelled = signum


for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
    signal.signal(sig, cancel)

# A stalled simulator launch must not outlive its helper and race EXIT cleanup.
process = subprocess.Popen(sys.argv[2:], start_new_session=True)
deadline = time.monotonic() + int(sys.argv[1])
while not cancelled:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        break
    try:
        process.wait(timeout=min(remaining, 0.1))
        break
    except subprocess.TimeoutExpired:
        continue

if cancelled or process.returncode is None:
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()
    sys.exit(128 + cancelled if cancelled else 124)
sys.exit(process.returncode)
PY
  return $?
}
