#!/usr/bin/env bash
# Hosted jobs stage Maestro and the app before boot. Run boot in the background
# so the foreground can prepare the test server, then start XCTest in the flow.
#
#   ios-ci-bootstrap.sh start            Start the background bootstrap (it also picks the simulator).
#                                        Set CAPGO_MAESTRO_IOS_PREWARM_DRIVER=0 for boot only.
#   ios-ci-bootstrap.sh maestro-ready    Tell the bootstrap that Maestro is installed.
#   ios-ci-bootstrap.sh wait [seconds]   Wait until the bootstrap finishes (default 300s).
#   ios-ci-bootstrap.sh wait-boot [secs] Wait only until the simulator has booted. The app install and
#                                        fault setup do not need the driver, so the runners call
#                                        `wait` just before their first Maestro command
#                                        (CAPGO_MAESTRO_IOS_DRIVER_PENDING=1).
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE_DIR="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}}/capgo-maestro-ios-bootstrap"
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

# On disposable Maestro runners, prevent unrelated first-boot indexing and
# health services from competing with XCTest. Post-boot launchctl calls were
# themselves starved. These exclusions apply only to this simulator boot.
TRIMMED_SIMULATOR_DAEMONS=(
  com.apple.healthd
  com.apple.healthappd
  com.apple.healthrecordsd
  com.apple.fitnessintelligenced
  com.apple.fitnesscoachingd
  com.apple.finhealthd
  com.apple.photoanalysisd
  com.apple.mediaanalysisd
  com.apple.suggestd
  com.apple.spotlightknowledged
  com.apple.spotlightknowledged.updater
  com.apple.knowledgeconstructiond
  com.apple.siriknowledged
)

boot_simulator() {
  local simulator_id="$1" label
  # Keep boot and all readiness probes under one supervisor. A completed
  # bootstatus and a registered app alone do not prove UI services respond.
  # Leave the first foreground launch to XCTest. Opening Settings here
  # can stall a healthy boot before the real driver even starts.
  set -- "$simulator_id"
  if [[ "${CAPGO_MAESTRO_IOS_KEEP_DAEMONS:-1}" == 0 ]]; then
    for label in "${TRIMMED_SIMULATOR_DAEMONS[@]}"; do
      set -- "$@" "--disabledJob=$label"
    done
    echo "[bootstrap] excluding ${#TRIMMED_SIMULATOR_DAEMONS[@]} simulator jobs at boot"
  fi
  run_with_timeout "$BOOT_TIMEOUT_SECONDS" bash -ec '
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
      # Exercise the preference service with the setting this flow needs.
      # Listing all domains can stall while first-boot services populate them.
      xcrun simctl spawn "$1" defaults write com.apple.Accessibility ReduceMotionEnabled -bool true
      # A quick UI query does not exercise guest process startup. Measure
      # that separately with a read-only command under the same boot deadline.
      while true; do
        probe_start=$SECONDS
        xcrun simctl spawn "$1" defaults read com.apple.Accessibility ReduceMotionEnabled >/dev/null
        latency=$((SECONDS - probe_start))
        echo "[bootstrap] simulator process responded after ${SECONDS}s (read took ${latency}s)"
        if (( latency < 3 )); then break; fi
      done
      echo "[bootstrap] checking UI appearance after ${SECONDS}s"
      # A valid appearance can still take tens of seconds during first boot.
      # Require a responsive sample before launching XCTest. Each slow sample
      # is itself the polling interval and consumes the same boot deadline.
      while true; do
        probe_start=$SECONDS
        appearance=$(xcrun simctl ui "$1" appearance)
        latency=$((SECONDS - probe_start))
        case "$appearance" in
          light|dark) ;;
          *) echo "[bootstrap] invalid UI appearance: ${appearance:-empty}" >&2; exit 1 ;;
        esac
        echo "[bootstrap] simulator UI responded after ${SECONDS}s ($appearance, query took ${latency}s)"
        if (( latency < 3 )); then break; fi
      done
      if [[ "${CAPGO_MAESTRO_IOS_KEEP_DAEMONS:-1}" == 0 ]]; then
        # Short simctl probes can pass while first-boot workers saturate the host.
        # Ignore the since-boot average. Require at least 5% idle in each of
        # two live seconds before handing off to install and XCTest.
        while true; do
          samples=$(LC_ALL=C iostat -n 0 -w 1 -c 3)
          count=0
          minimum=100
          while read -r user system idle rest; do
            [[ "$user" =~ ^[0-9]+$ ]] || continue
            count=$((count + 1))
            if (( count == 1 )); then continue; fi
            if ! [[ "$idle" =~ ^[0-9]{1,3}$ ]] || (( 10#$idle > 100 )); then
              echo "[bootstrap] invalid iostat idle percentage" >&2
              exit 1
            fi
            if (( 10#$idle < minimum )); then minimum=$((10#$idle)); fi
          done <<< "$samples"
          if (( count != 3 )); then
            echo "[bootstrap] expected three iostat samples, got $count" >&2
            exit 1
          fi
          echo "[bootstrap] minimum host CPU idle after ${SECONDS}s: $minimum%"
          if (( minimum >= 5 )); then break; fi
        done
      fi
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

finish_bootstrap() {
  local status=$?
  if (( status != 0 )); then
    echo "failed:$CURRENT_STAGE" > "$STATUS_FILE.tmp" && mv "$STATUS_FILE.tmp" "$STATUS_FILE"
  fi
  if [[ -n "$IOS_MAESTRO_BIN_DIR" ]]; then
    rm -rf "$IOS_MAESTRO_BIN_DIR"
  fi
}

run_bootstrap() {
  local simulator_id=""
  CURRENT_STAGE="setup"

  # A background writer must not race the runner's step-file processing.
  unset GITHUB_PATH GITHUB_ENV
  # Bash 3.2 can exit without invoking ERR on a failed subshell function.
  # Publish failures once from the bootstrap process, including that case.
  IOS_MAESTRO_BIN_DIR=""
  trap finish_bootstrap EXIT

  stage_started "simulator select"
  simulator_id="$("$ROOT_DIR/scripts/maestro/select-ios-simulator.sh")"
  echo "$simulator_id" > "$SIMULATOR_ID_FILE.tmp"
  mv "$SIMULATOR_ID_FILE.tmp" "$SIMULATOR_ID_FILE"
  echo "Selected iOS simulator: $simulator_id"
  stage_done

  stage_started "simulator boot"
  boot_simulator "$simulator_id"
  stage_done

  # The foreground signals the prepared installation after start resets the state directory.
  stage_started "maestro install"
  # Publish readiness before collecting diagnostics. A process listing on a saturated
  # runner can block the app install even after bootstatus succeeds.
  echo "[bootstrap] load after boot: $(sysctl -n vm.loadavg 2>/dev/null || echo unavailable)"
  # Without the preference probe, keep the optional animation setup.
  if [[ "${CAPGO_MAESTRO_IOS_CHECK_UI:-0}" != 1 ]]; then
    "$ROOT_DIR/scripts/maestro/disable-device-animations.sh" ios "$simulator_id"
  fi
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

  # Live-update and edge jobs each run a single flow. A separate driver prewarm can
  # block that flow for minutes and leave a stale XCTest session if startup fails.
  if [[ "${CAPGO_MAESTRO_IOS_PREWARM_DRIVER:-1}" == "0" ]]; then
    echo "[bootstrap] deferring Maestro startup to the test flow"
    echo ok > "$STATUS_FILE.tmp"
    mv "$STATUS_FILE.tmp" "$STATUS_FILE"
    return 0
  fi

  stage_started "maestro driver"
  # shellcheck source=scripts/maestro/ios-maestro-env.sh
  source "$ROOT_DIR/scripts/maestro/ios-maestro-env.sh"
  MAESTRO_CLI_NO_ANALYTICS=1 run_with_timeout "$DRIVER_TIMEOUT_SECONDS" \
    "${IOS_MAESTRO_ENV[@]}" "$MAESTRO_BIN_DIR/maestro" test \
    --config "$ROOT_DIR/.maestro/config.yaml" \
    -p ios \
    --device "$simulator_id" \
    --no-reinstall-driver \
    --debug-output "$STATE_DIR/prewarm-debug" \
    --flatten-debug-output \
    "$PREWARM_FLOW"
  rm -rf "$IOS_MAESTRO_BIN_DIR"
  IOS_MAESTRO_BIN_DIR=""
  stage_done
  # Where the driver start spent its time (device discovery, XCTest runner start, first command).
  grep -hE 'Selected device|Install XCUITest runner|Running flow' "$STATE_DIR/prewarm-debug/maestro.log" 2>/dev/null |
    cut -c1-160 | sed 's/^/[bootstrap] prewarm: /' || true

  echo ok > "$STATUS_FILE.tmp"
  mv "$STATUS_FILE.tmp" "$STATUS_FILE"
}

start_bootstrap() {
  mkdir -p "$STATE_DIR"
  # Never recursively delete a caller-supplied directory. Only reset our coordination files.
  rm -f "$STATUS_FILE" "$STATUS_FILE.tmp" "$STAGE_FILE" "$PID_FILE" "$LOG_FILE" \
    "$MAESTRO_READY_FILE" "$SIMULATOR_ID_FILE" "$SIMULATOR_ID_FILE.tmp"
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
  echo "iOS simulator booted after waiting $((SECONDS - started))s; remaining setup continues in the background."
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
