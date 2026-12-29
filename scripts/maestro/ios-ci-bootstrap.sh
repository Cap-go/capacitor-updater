#!/usr/bin/env bash
# Boots the iOS simulator and starts the Maestro XCTest driver in the background, so CI overlaps
# that work with the Maestro cache restore and the artifact download. The flows then reuse the
# running driver (`--no-reinstall-driver`) instead of paying a cold driver start inside the
# 10 minute job cap.
#
#   ios-ci-bootstrap.sh start            Start the background bootstrap (it also picks the simulator).
#   ios-ci-bootstrap.sh maestro-ready    Tell the bootstrap that Maestro is installed.
#   ios-ci-bootstrap.sh wait [seconds]   Wait until the bootstrap finishes (default 300s).
#   ios-ci-bootstrap.sh wait-boot [secs] Wait only until the simulator has booted. The app install and
#                                        fault setup do not need the driver, so the runners call
#                                        `wait` just before their first Maestro command
#                                        (CAPGO_MAESTRO_IOS_DRIVER_PENDING=1).
set -Eeuo pipefail

# Maestro probes the Android SDK on every run, even with `-p ios`: it starts avdmanager several
# times through ANDROID_HOME and friends, which costs tens of seconds per call on CI runners.
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE_DIR="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}/capgo-maestro-ios-bootstrap}"
STATUS_FILE="$STATE_DIR/status"
STAGE_FILE="$STATE_DIR/stage"
PID_FILE="$STATE_DIR/pid"
LOG_FILE="$STATE_DIR/bootstrap.log"
MAESTRO_READY_FILE="$STATE_DIR/maestro-ready"
SIMULATOR_ID_FILE="$STATE_DIR/simulator-id"
PREWARM_FLOW="$ROOT_DIR/.maestro/ios/prewarm-driver.yaml"
MAESTRO_BIN_DIR="$HOME/.maestro/bin"
BOOT_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_BOOT_SECONDS:-240}"
# Maestro comes from the cached setup-maestro step; this only bounds the background wait for it.
INSTALL_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_INSTALL_SECONDS:-300}"
DRIVER_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DRIVER_SECONDS:-300}"

# shellcheck source=scripts/maestro/ios-driver-timeout.sh
source "$ROOT_DIR/scripts/maestro/ios-driver-timeout.sh"

# On disposable live-update and edge runners, prevent unrelated first-boot indexing and
# health services from competing with XCTest. Post-boot launchctl calls were
# themselves starved. These exclusions apply only to this simulator boot.
TRIMMED_SIMULATOR_DAEMONS=(
  com.apple.healthd
  com.apple.healthappd
  com.apple.healthrecordsd
  com.apple.fitnessintelligenced
  com.apple.fitnesscoachingd
  com.apple.finhealthd
  com.apple.apsd
  com.apple.icloudmailagent
  com.apple.photoanalysisd
  com.apple.mediaanalysisd
  com.apple.suggestd
  com.apple.spotlightknowledged
  com.apple.spotlightknowledged.updater
  com.apple.knowledgeconstructiond
  com.apple.siriknowledged
  com.apple.triald
  com.apple.parsecd
)

boot_simulator() {
  local simulator_id="$1" label
  # Keep boot and both readiness probes under one supervisor. A completed
  # bootstatus and a registered app alone do not prove UI services respond.
  set -- "$simulator_id"
  if [[ "${CAPGO_MAESTRO_IOS_KEEP_DAEMONS:-1}" == 0 ]]; then
    for label in "${TRIMMED_SIMULATOR_DAEMONS[@]}"; do
      set -- "$@" "--disabledJob=$label"
    done
    echo "[bootstrap] excluding ${#TRIMMED_SIMULATOR_DAEMONS[@]} simulator jobs at boot"
  fi
  run_driver_with_timeout "$BOOT_TIMEOUT_SECONDS" bash -ec '
    booted_check=$1
    shift
    if (( $# == 1 )); then
      xcrun simctl bootstatus "$1" -b >/dev/null
    else
      xcrun simctl boot "$@" || {
        status=$?
        bash "$booted_check" "$1" --allow-booting || exit "$status"
        echo "[bootstrap] selected simulator booting or booted, keeping its current services" >&2
      }
      # Do not restart a stopped device without the exclusions.
      xcrun simctl bootstatus "$1" >/dev/null
    fi
    if [[ "${CAPGO_MAESTRO_IOS_CHECK_UI:-0}" == 1 ]]; then
      echo "[bootstrap] checking preference service after ${SECONDS}s"
      xcrun simctl spawn "$1" defaults domains >/dev/null
      echo "[bootstrap] checking UI appearance after ${SECONDS}s"
      appearance=$(xcrun simctl ui "$1" appearance)
      case "$appearance" in
        light|dark) echo "$appearance" ;;
        *) echo "[bootstrap] invalid UI appearance: ${appearance:-empty}" >&2; exit 1 ;;
      esac
      echo "[bootstrap] simulator UI responded after ${SECONDS}s"
    fi
  ' boot "$ROOT_DIR/scripts/maestro/ios-simulator-booted.sh" "$@"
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
  local simulator_id=""
  CURRENT_STAGE="setup"

  # A background writer must not race the runner's step-file processing.
  unset GITHUB_PATH GITHUB_ENV
  # System Bash can skip ERR when a subshell function fails.
  trap 'if (( $? != 0 )); then echo "failed:$CURRENT_STAGE" > "$STATUS_FILE.tmp" && mv "$STATUS_FILE.tmp" "$STATUS_FILE"; fi' EXIT

  # Every maestro run lists physical iOS devices through devicectl (CoreDevice) before it picks the
  # simulator, and CI spent 45-54s in that phase. Start CoreDevice now, while the simulator is picked
  # and boots, and log how long that first call takes.
  (
    trap - EXIT
    set +e
    started_at="$SECONDS"
    run_driver_with_timeout 120 xcrun devicectl list devices >/dev/null 2>&1
    echo "[bootstrap] devicectl warm-up: exit $? after $((SECONDS - started_at))s"
  ) &

  # Selecting (or creating) the simulator takes 40-90s on slow runners; doing it here lets the
  # foreground Maestro cache restore start right after checkout.
  stage_started "simulator select"
  simulator_id="$("$ROOT_DIR/scripts/maestro/select-ios-simulator.sh")"
  echo "$simulator_id" > "$SIMULATOR_ID_FILE.tmp"
  mv "$SIMULATOR_ID_FILE.tmp" "$SIMULATOR_ID_FILE"
  echo "Selected iOS simulator: $simulator_id"
  stage_done

  stage_started "simulator boot"
  boot_simulator "$simulator_id"
  # Diagnostic: what keeps the runner busy right after the boot (load averages of 300-500 were logged).
  echo "[bootstrap] load after boot: $(sysctl -n vm.loadavg)"
  ps -Ao pcpu=,comm= | sort -rn | head -8 | sed 's/^/[bootstrap] top: /' || true
  stage_done

  # The foreground setup-maestro step restores Maestro from the cache while the simulator boots.
  stage_started "maestro install"
  # Reduce Motion is set here, off the boot stage that wait-boot blocks on: right after bootstatus the
  # simulator's first-boot services saturate the runner and `simctl spawn defaults write` timed out anyway.
  # The foreground install overlaps it, and it is still done before the driver and any flow start.
  "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$simulator_id"
  local waited=0
  until [[ -f "$MAESTRO_READY_FILE" ]]; do
    if ((waited >= INSTALL_TIMEOUT_SECONDS)); then
      echo "Maestro was not installed within ${INSTALL_TIMEOUT_SECONDS}s."
      false
    fi
    sleep 1
    waited=$((waited + 1))
  done
  stage_done

  # The CI matrices each run one scenario. Avoid a second Maestro process and driver handshake.
  if [[ "${CAPGO_MAESTRO_IOS_PREWARM_DRIVER:-1}" == "0" ]]; then
    echo "[bootstrap] deferring Maestro startup to the test flow"
    echo ok > "$STATUS_FILE.tmp"
    mv "$STATUS_FILE.tmp" "$STATUS_FILE"
    return 0
  fi

  stage_started "maestro driver"
  MAESTRO_CLI_NO_ANALYTICS=1 run_driver_with_timeout "$DRIVER_TIMEOUT_SECONDS" \
    "$MAESTRO_BIN_DIR/maestro" test \
    --config "$ROOT_DIR/.maestro/config.yaml" \
    -p ios \
    --device "$simulator_id" \
    --no-reinstall-driver \
    --debug-output "$STATE_DIR/prewarm-debug" \
    --flatten-debug-output \
    "$PREWARM_FLOW"
  stage_done
  # Where the driver start spent its time (device discovery, XCTest runner start, first command).
  grep -hE 'Selected device|Install XCUITest runner|Running flow' "$STATE_DIR/prewarm-debug/maestro.log" 2>/dev/null |
    cut -c1-160 | sed 's/^/[bootstrap] prewarm: /' || true

  echo ok > "$STATUS_FILE.tmp"
  mv "$STATUS_FILE.tmp" "$STATUS_FILE"
}

start_bootstrap() {
  rm -rf "$STATE_DIR"
  mkdir -p "$STATE_DIR"
  if [[ -n "${GITHUB_PATH:-}" ]]; then
    echo "$MAESTRO_BIN_DIR" >> "$GITHUB_PATH"
  fi

  nohup bash "${BASH_SOURCE[0]}" run > "$LOG_FILE" 2>&1 < /dev/null &
  echo "$!" > "$PID_FILE"
  echo "Started iOS Maestro bootstrap in the background (pid $!, log $LOG_FILE)."
}

wait_for_bootstrap() {
  local max_seconds="${1:-300}"
  local started="$SECONDS"
  local status=""

  local reported_driver_wait=0

  until [[ -f "$STATUS_FILE" ]]; do
    if ! kill -0 "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null && [[ ! -f "$STATUS_FILE" ]]; then
      cat "$LOG_FILE" >&2 || true
      echo "iOS Maestro bootstrap exited without a status." >&2
      return 1
    fi
    if ((SECONDS - started >= max_seconds)); then
      if [[ "$(cat "$STAGE_FILE" 2>/dev/null)" != "maestro driver" ]]; then
        cat "$LOG_FILE" >&2 || true
        echo "iOS Maestro bootstrap did not finish within ${max_seconds}s." >&2
        return 1
      fi
      # Only the driver is still starting. Stopping it now would make the first flow pay a
      # full driver start again, so keep waiting; the bootstrap bounds this stage itself.
      if [[ "$reported_driver_wait" == "0" ]]; then
        echo "Maestro iOS driver still starting after ${max_seconds}s; waiting for it."
        reported_driver_wait=1
      fi
    fi
    sleep 1
  done

  status="$(cat "$STATUS_FILE")"
  cat "$LOG_FILE" || true
  export_simulator_id
  echo "iOS Maestro bootstrap finished after waiting $((SECONDS - started))s: $status"
  if [[ ( "$status" == "ok" || "$status" == "failed:maestro driver" ) && -n "${GITHUB_ENV:-}" ]]; then
    echo "CAPGO_MAESTRO_IOS_BOOTSTRAPPED=1" >> "$GITHUB_ENV"
  fi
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

# Later steps and scripts read the simulator the background bootstrap selected.
export_simulator_id() {
  if [[ -s "$SIMULATOR_ID_FILE" && -n "${GITHUB_ENV:-}" ]]; then
    echo "CAPGO_MAESTRO_IOS_SIMULATOR_ID=$(cat "$SIMULATOR_ID_FILE")" >> "$GITHUB_ENV"
  fi
}

wait_for_simulator_boot() {
  local max_seconds="${1:-300}"
  local started="$SECONDS"
  local stage=""

  while :; do
    if [[ -f "$STATUS_FILE" ]]; then
      # The bootstrap already finished (or failed): report it like a full wait.
      wait_for_bootstrap "$max_seconds"
      return $?
    fi
    stage="$(cat "$STAGE_FILE" 2>/dev/null || true)"
    if [[ "$stage" == "maestro install" || "$stage" == "maestro driver" ]]; then
      break
    fi
    if ! kill -0 "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null && [[ ! -f "$STATUS_FILE" ]]; then
      cat "$LOG_FILE" >&2 || true
      echo "iOS Maestro bootstrap exited without a status." >&2
      return 1
    fi
    if ((SECONDS - started >= max_seconds)); then
      cat "$LOG_FILE" >&2 || true
      echo "iOS simulator did not boot within ${max_seconds}s." >&2
      return 1
    fi
    sleep 1
  done

  cat "$LOG_FILE" || true
  export_simulator_id
  echo "iOS simulator booted after waiting $((SECONDS - started))s; bootstrap continues in the background."
  if [[ -n "${GITHUB_ENV:-}" ]]; then
    echo "CAPGO_MAESTRO_IOS_BOOTSTRAPPED=1" >> "$GITHUB_ENV"
    echo "CAPGO_MAESTRO_IOS_DRIVER_PENDING=1" >> "$GITHUB_ENV"
  fi
}

case "${1:-}" in
  start)
    start_bootstrap
    ;;
  run)
    run_bootstrap
    ;;
  maestro-ready)
    test -x "$MAESTRO_BIN_DIR/maestro"
    touch "$MAESTRO_READY_FILE"
    ;;
  wait)
    wait_for_bootstrap "${2:-300}"
    ;;
  wait-boot-id)
    # A caller in the same step needs the selected device on stdout, not in a later step.
    unset GITHUB_ENV
    wait_for_simulator_boot "${2:-300}" >&2 || exit 1
    [[ -s "$SIMULATOR_ID_FILE" ]]
    cat "$SIMULATOR_ID_FILE"
    ;;
  wait-boot)
    wait_for_simulator_boot "${2:-300}"
    ;;
  *)
    echo "Usage: $0 start | maestro-ready | wait [seconds] | wait-boot [seconds] | wait-boot-id [seconds]" >&2
    exit 64
    ;;
esac
