#!/usr/bin/env bash
# Hosted smoke and live update jobs. Mirror Maestro 2.4.0's prebuilt simulator runner path
# without spawning xcodebuild test-without-building on a first-boot simulator.
set -euo pipefail

device="${1:?simulator ID or --extract required}"
work="${2:?private scratch directory required}"
runner=maestro-driver-iosUITests-Runner
bundle=dev.mobile.maestro-driver-iosUITests.xctrunner
jar="$HOME/.maestro/lib/maestro-ios-driver.jar"
port=7001

# Unpack before first-boot services saturate the host.
if [[ "$device" == "--extract" ]]; then
  unzip -p "$jar" "driver-iPhoneSimulator/Debug-iphonesimulator/$runner.zip" > "$work/runner.zip"
  unzip -q "$work/runner.zip" -d "$work"
  app="$work/$runner.app"
  [[ -f "$app/Info.plist" ]]
  # The pinned simulator runner embeds Intel slices in XCTest and its
  # frameworks. Avoid copying them through a busy first-boot installd.
  if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${RUNNER_OS:-}" == macOS && "${RUNNER_ARCH:-}" == ARM64 ]]; then
    plugin="$app/PlugIns/maestro-driver-iosUITests.xctest"
    for target in "$plugin" "$app"; do
      codesign --verify --deep --strict "$target"
      codesign -dv "$target" 2>&1 | grep -Fx 'Signature=adhoc'
    done
    while IFS= read -r -d '' binary; do
      if [[ "$(lipo -archs "$binary")" == *x86_64* ]]; then
        lipo "$binary" -thin arm64 -output "$binary"
      fi
    done < <(find "$app" -type f -perm -111 -print0)
    # Both resource seals cover nested files. Refresh inside out without
    # changing the bundle identifiers or the simulator entitlements.
    for target in "$plugin" "$app"; do
      codesign --force --sign - --preserve-metadata=identifier,entitlements,flags "$target"
      codesign --verify --deep --strict "$target"
    done
  fi
  echo "Extracted Maestro XCTest runner in ${SECONDS}s"
  exit 0
fi

prepared="${3:?extracted runner directory required}"
if [[ -n "${CAPGO_DRIVER_LOG_DIR:-}" ]]; then
  log="$(mktemp "$CAPGO_DRIVER_LOG_DIR/driver-startup.XXXXXX")"
  # Write directly so even a supervisor timeout leaves the diagnostics on
  # disk. Replay synchronously before the process group is reaped. A child
  # holding stdout open must not delay exit while a logger waits for EOF.
  exec 3>&1 >>"$log" 2>&1
  trap 'status=$?; cat "$log" >&3 || true; exit "$status"' EXIT
fi
if nc -z 127.0.0.1 "$port"; then
  echo "Refusing to attach to an existing listener on port $port" >&2
  exit 1
fi

# The startup supervisor reaps this one-shot scan with the launch group
# if XCTest is ready early or the job is cancelled.
if [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${GITHUB_ACTIONS:-}" == true ]]; then
  CAPGO_IOS_RUNNER_ENVIRONMENT="$RUNNER_ENVIRONMENT" python3 -u "$(dirname "$0")/ios-simulator-ready.py" --driver-scan &
fi
xcrun simctl install "$device" "$prepared/$runner.app"
echo "Installed Maestro XCTest runner after ${SECONDS}s"
wait_for_registration() {
  # On a busy first boot, install can finish before the bundle ID resolves.
  # Poll registration only. The supervisor bounds install, lookup and launch together.
  while true; do
    # A single blocked lookup can otherwise consume most of startup. The
    # alarm survives exec and keeps the client in the supervisor process group.
    # A descendant can hold a pipe open after the client exits. Unlink the
    # prior file so its descendants cannot write into the next result.
    rm -f "$work/registration.path"
    if perl -e 'alarm 3; exec "xcrun", "simctl", "get_app_container", @ARGV, "app" or die $!' \
      "$device" "$bundle" >"$work/registration.path" 2>"$work/registration.log" &&
      app="$(<"$work/registration.path")" &&
      [[ -f "$app/Info.plist" ]]; then
      break
    fi
    if (( SECONDS >= 90 )); then
      echo "Maestro XCTest runner did not register on $device" >&2
      cat "$work/registration.log" >&2
      exit 124
    fi
    sleep 0.5
  done
  echo "Resolved Maestro XCTest runner by bundle ID after ${SECONDS}s"
}

# Hosted live and smoke flows install into a fresh simulator. Launch by bundle ID
# directly: resolving the container separately costs another simulator
# round trip and still cannot establish FrontBoard readiness.
registration_pending=0
if [[ "${GITHUB_ACTIONS:-}" == true && "${CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL:-}" == 1 &&
      ( "${CAPGO_MAESTRO_LIVE_DRIVER_DIR:-}" == "$prepared" ||
        "${CAPGO_MAESTRO_SMOKE_DRIVER_DIR:-}" == "$prepared" ) ]]; then
  registration_pending=1
else
  wait_for_registration
fi

# A foreground launch can leave the host client waiting for a reply. Probe
# the actual driver concurrently, inside the existing startup process group.
launch_runner() {
  python3 -u - "$device" "$bundle" "$port" "$SECONDS" <<'PYTHON'
import http.client
import os
import signal
import subprocess
import sys

import time

device, bundle, port, elapsed = sys.argv[1:]
deadline = time.monotonic() + 90 - int(elapsed)


def driver_responded():
    # Keep polling in this process while the host is busy launching XCTest.
    # Require a complete successful response before attaching Maestro.
    connection = http.client.HTTPConnection("127.0.0.1", int(port), timeout=1)
    try:
        connection.request("GET", "/status")
        with connection.getresponse() as response:
            response.read()
            return 200 <= response.status < 300
    except (OSError, http.client.HTTPException):
        return False
    finally:
        connection.close()


client = subprocess.Popen(
    ["xcrun", "simctl", "launch", device, bundle],
    env={**os.environ, "SIMCTL_CHILD_PORT": port},
)
probing = False
try:
    while True:
        try:
            client.wait(timeout=0.5)
            if client.returncode or not probing:
                break
            # Finish the pending launch sample even if simctl returned during
            # this wait. The startup supervisor still bounds the HTTP call.
        except subprocess.TimeoutExpired:
            if not probing:
                print("simctl launch pending, checking Maestro status", flush=True)
                probing = True
        if not driver_responded():
            if client.returncode is not None:
                break
            continue
        # A successful response may race the launch client's exit.
        # Preserve a nonzero exit even when /status answered.
        if client.poll() is None:
            print("Maestro responded before simctl launch returned", flush=True)
            client.kill()
            client.wait()
            if client.returncode == -signal.SIGKILL:
                sys.exit(0)
        if client.returncode == 0:
            sys.exit(0)
        break
finally:
    if client.poll() is None:
        client.kill()
        client.wait()

status = client.returncode
if status:
    sys.exit(128 - status if status < 0 else status)

# Keep the same process after simctl exits. Avoid spawning curl and sleep
# for each status sample on a saturated host.
print("Maestro launch accepted, waiting for /status")
samples = 0
while time.monotonic() < deadline:
    if driver_responded():
        sys.exit(0)
    samples += 1
    if samples == 1 or samples % 20 == 0:
        print(f"Waiting for XCTest readiness after {samples} status probes")
    time.sleep(0.5)
print("Maestro XCTest runner did not become ready", file=sys.stderr)
sys.exit(124)
PYTHON
}

touch "$work/driver-started"
# LaunchServices can resolve the container before FrontBoard knows the app.
# Only an explicit pre-launch rejection means no runner was started. Never
# repeat an accepted request, an ambiguous failure, or a Maestro flow.
denial="SBMainWorkspace) for reason: NotFound (\"Application \"$bundle\" is unknown to FrontBoard\")"
while true; do
  if launch_runner 2>"$work/launch.log"; then
    cat "$work/launch.log" >&2
    break
  else
    status=$?
  fi
  cat "$work/launch.log" >&2
  if (( status != 1 )) || ! grep -Fq "$denial" "$work/launch.log"; then
    exit "$status"
  fi
  if (( SECONDS >= 90 )); then
    echo "FrontBoard did not register the Maestro XCTest runner on $device" >&2
    exit 124
  fi
  sleep 0.5
  if (( registration_pending )); then
    wait_for_registration
    registration_pending=0
  fi
done
echo "Prebuilt Maestro XCTest runner ready on $device after ${SECONDS}s"
