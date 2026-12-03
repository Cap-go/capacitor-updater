#!/usr/bin/env bash
# Boots the iOS simulator, installs Maestro and starts its XCTest driver in the background, so CI
# overlaps that work with the artifact download. The flows then reuse the running driver
# (`--no-reinstall-driver`) instead of paying a cold driver start inside the 10 minute job cap.
#
#   ios-ci-bootstrap.sh start            Pick the simulator and start the background bootstrap.
#   ios-ci-bootstrap.sh wait [seconds]   Wait until the bootstrap finishes (default 300s).
set -Eeuo pipefail

# Maestro probes the Android SDK on every run, even with `-p ios`: it starts avdmanager several
# times through ANDROID_HOME and friends, which costs tens of seconds per call on CI runners.
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE_DIR="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}/capgo-maestro-ios-bootstrap}"
STATUS_FILE="$STATE_DIR/status"
STAGE_FILE="$STATE_DIR/stage"
SIMULATOR_FILE="$STATE_DIR/simulator-id"
LOG_FILE="$STATE_DIR/bootstrap.log"
PREWARM_FLOW="$ROOT_DIR/.maestro/ios/prewarm-driver.yaml"
MAESTRO_BIN_DIR="$HOME/.maestro/bin"
BOOT_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_BOOT_SECONDS:-240}"
INSTALL_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_INSTALL_SECONDS:-240}"
DRIVER_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DRIVER_SECONDS:-300}"

run_with_timeout() {
  local timeout_seconds="$1"
  shift

  python3 - "$timeout_seconds" "$@" <<'PY'
import os
import signal
import subprocess
import sys

timeout = int(sys.argv[1])
process = subprocess.Popen(sys.argv[2:], start_new_session=True)
try:
    sys.exit(process.wait(timeout=timeout))
except subprocess.TimeoutExpired:
    os.killpg(process.pid, signal.SIGKILL)
    process.wait()
    print(f"Timed out after {timeout}s: {' '.join(sys.argv[2:])}", file=sys.stderr)
    sys.exit(124)
PY
}

stage_started() {
  CURRENT_STAGE="$1"
  echo "$CURRENT_STAGE" > "$STAGE_FILE"
  STAGE_STARTED_AT="$SECONDS"
  echo "[bootstrap] $CURRENT_STAGE: started"
}

stage_done() {
  echo "[bootstrap] $CURRENT_STAGE: done in $((SECONDS - STAGE_STARTED_AT))s"
}

run_bootstrap() {
  local simulator_id="$1"
  CURRENT_STAGE="setup"
  echo "$simulator_id" > "$SIMULATOR_FILE"

  # A background writer must not race the runner's step-file processing.
  unset GITHUB_PATH GITHUB_ENV
  trap 'echo "failed:$CURRENT_STAGE" > "$STATUS_FILE.tmp" && mv "$STATUS_FILE.tmp" "$STATUS_FILE"' ERR

  # The Maestro install does not need the simulator, so it runs while the simulator boots.
  local install_log="$STATE_DIR/maestro-install.log"
  local install_pid=""
  local install_started="$SECONDS"
  (
    trap - ERR
    run_with_timeout "$INSTALL_TIMEOUT_SECONDS" "$ROOT_DIR/scripts/ci/install-maestro.sh"
  ) > "$install_log" 2>&1 &
  install_pid=$!

  stage_started "simulator boot"
  xcrun simctl boot "$simulator_id" >/dev/null 2>&1 || true
  run_with_timeout "$BOOT_TIMEOUT_SECONDS" xcrun simctl bootstatus "$simulator_id" -b >/dev/null
  "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$simulator_id"
  stage_done

  stage_started "maestro install"
  if ! wait "$install_pid"; then
    cat "$install_log"
    false
  fi
  cat "$install_log"
  echo "[bootstrap] maestro install: finished $((SECONDS - install_started))s after it started in parallel"
  stage_done

  stage_started "maestro driver"
  MAESTRO_CLI_NO_ANALYTICS=1 run_with_timeout "$DRIVER_TIMEOUT_SECONDS" \
    "$MAESTRO_BIN_DIR/maestro" test \
    --config "$ROOT_DIR/.maestro/config.yaml" \
    -p ios \
    --device "$simulator_id" \
    --no-reinstall-driver \
    "$PREWARM_FLOW"
  stage_done

  echo ok > "$STATUS_FILE.tmp"
  mv "$STATUS_FILE.tmp" "$STATUS_FILE"
}

start_bootstrap() {
  local simulator_id=""

  rm -rf "$STATE_DIR"
  mkdir -p "$STATE_DIR"
  simulator_id="$("$ROOT_DIR/scripts/maestro/select-ios-simulator.sh")"
  echo "Selected iOS simulator: $simulator_id"
  if [[ -n "${GITHUB_ENV:-}" ]]; then
    echo "CAPGO_MAESTRO_IOS_SIMULATOR_ID=$simulator_id" >> "$GITHUB_ENV"
  fi
  if [[ -n "${GITHUB_PATH:-}" ]]; then
    echo "$MAESTRO_BIN_DIR" >> "$GITHUB_PATH"
  fi

  nohup bash "${BASH_SOURCE[0]}" run "$simulator_id" > "$LOG_FILE" 2>&1 < /dev/null &
  echo "Started iOS Maestro bootstrap in the background (pid $!, log $LOG_FILE)."
}

wait_for_bootstrap() {
  local max_seconds="${1:-300}"
  local started="$SECONDS"
  local status=""

  until [[ -f "$STATUS_FILE" ]]; do
    if ((SECONDS - started >= max_seconds)); then
      cat "$LOG_FILE" >&2 || true
      if [[ "$(cat "$STAGE_FILE" 2>/dev/null)" == "maestro driver" ]]; then
        # The simulator and Maestro are ready; only the driver is still starting. A new Maestro
        # CLI does not adopt a half-started driver, so stop both and let the first flow start
        # the driver itself, as it did before the prewarm existed.
        pkill -9 -f "$PREWARM_FLOW" >/dev/null 2>&1 || true
        pkill -f "xcodebuild test-without-building.*id=$(cat "$SIMULATOR_FILE")" >/dev/null 2>&1 || true
        echo "::warning::Maestro iOS driver still starting after ${max_seconds}s; the first flow will start it." >&2
        return 0
      fi
      echo "iOS Maestro bootstrap did not finish within ${max_seconds}s." >&2
      return 1
    fi
    sleep 1
  done

  status="$(cat "$STATUS_FILE")"
  cat "$LOG_FILE" || true
  echo "iOS Maestro bootstrap finished after waiting $((SECONDS - started))s: $status"
  if [[ "$status" == "ok" ]]; then
    return 0
  fi
  if [[ "$status" == "failed:maestro driver" ]]; then
    # The flows start the driver themselves when it is not running, so keep going.
    echo "::warning::Maestro iOS driver prewarm failed; the first flow will start the driver." >&2
    return 0
  fi
  return 1
}

case "${1:-}" in
  start)
    start_bootstrap
    ;;
  run)
    run_bootstrap "$2"
    ;;
  wait)
    wait_for_bootstrap "${2:-300}"
    ;;
  *)
    echo "Usage: $0 start | wait [seconds]" >&2
    exit 64
    ;;
esac
