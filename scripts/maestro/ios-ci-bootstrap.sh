#!/usr/bin/env bash
# Hosted jobs stage Maestro and the app before boot. Run boot in the background
# so the foreground can prepare the test server, then start XCTest in the flow.
#
#   ios-ci-bootstrap.sh start            Start the background bootstrap (it also picks the simulator).
#                                        Set CAPGO_MAESTRO_IOS_PREWARM_DRIVER=0 for boot only.
#   ios-ci-bootstrap.sh maestro-ready    Signal that Maestro and any required app assets are staged.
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
# After selection, hosted setup has at most half the 10-minute job for
# Maestro setup, driver extraction, artifact download and app extraction.
# Boot no longer overlaps setup. Leave time for boot and tests.
ASSET_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_ASSET_SECONDS:-${CAPGO_MAESTRO_IOS_BOOTSTRAP_INSTALL_SECONDS:-300}}"
# Maestro comes from the cached setup-maestro step; this only bounds the background wait for it.
INSTALL_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_INSTALL_SECONDS:-300}"
DRIVER_TIMEOUT_SECONDS="${CAPGO_MAESTRO_IOS_BOOTSTRAP_DRIVER_SECONDS:-300}"

# shellcheck source=scripts/maestro/ios-driver-timeout.sh
source "$ROOT_DIR/scripts/maestro/ios-driver-timeout.sh"

# Trim unrelated indexing for this simulator boot only. Keep WidgetKit,
# Siri, Health and Fitness services available to stock extensions that still
# launch on first boot even when their backing services are disabled.
TRIMMED_SIMULATOR_DAEMONS=(
  com.apple.photoanalysisd
  com.apple.mediaanalysisd
  com.apple.spotlightknowledged
  com.apple.spotlightknowledged.updater
  # The test app does not use device search, Tips or iCloud Mail.
  com.apple.searchd
  com.apple.corespotlightd
  com.apple.parsecd
  com.apple.tipsd
  com.apple.icloudmailagent
  # Apple Media Services engagement is unrelated to updater flows.
  com.apple.amsengagementd
)

boot_simulator() (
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
  exec_ios_supervisor "$BOOT_TIMEOUT_SECONDS" boot bash -ec '
    booted_check=$1
    readiness_check=$2
    boot_budget=$3
    shift 3
    if (( $# == 1 )); then
      xcrun simctl bootstatus "$1" -b >/dev/null
    else
      xcrun simctl boot "$@" || {
        status=$?
        bash "$booted_check" "$1" --allow-booting || exit "$status"
        echo "[bootstrap] selected simulator booting or booted, keeping its current services" >&2
      }
      # Do not restart a stopped device without the exclusions.
      if [[ "${CAPGO_IOS_RUNNER_ENVIRONMENT:-}" == github-hosted ]]; then
        python3 -u "$readiness_check" --boot-status "$1"
      else
        xcrun simctl bootstatus "$1" >/dev/null
      fi
    fi
    if [[ "${CAPGO_MAESTRO_IOS_CHECK_UI:-0}" == 1 ]]; then
      echo "[bootstrap] checking UI service after ${SECONDS}s"
      if [[ "${CAPGO_IOS_RUNNER_ENVIRONMENT:-}" == github-hosted ]]; then
        [[ "$boot_budget" =~ ^[0-9]+$ ]] || exit 2
        export CAPGO_IOS_BOOT_REMAINING_SECONDS=$((10#$boot_budget - SECONDS))
      fi
      exec python3 -u "$readiness_check" "$1"
    fi
  ' boot "$ROOT_DIR/scripts/maestro/ios-simulator-booted.sh" "$ROOT_DIR/scripts/maestro/ios-simulator-ready.py" "$BOOT_TIMEOUT_SECONDS" "$@"
)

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

wait_for_maestro_assets() {
  local limit="$1" waited=0
  until [[ -f "$MAESTRO_READY_FILE" ]]; do
    if ((waited >= limit)); then
      echo "$CURRENT_STAGE did not signal maestro-ready within ${limit}s."
      return 1
    fi
    sleep 1
    waited=$((waited + 1))
  done
}

# Resolve once before boot load peaks. Child wrappers and Python probes
# otherwise repeat xcode-select independently, including during UI stalls.
cache_bootstrap_developer_dir() {
  local selected=""
  [[ -z "${DEVELOPER_DIR:-}" ]] || return 0
  selected="$(run_with_timeout 3 /usr/bin/xcode-select -p)" || return 0
  if [[ -n "$selected" ]]; then
    export DEVELOPER_DIR="$selected"
  fi
}

select_for_bootstrap() {
  local warm_pid="" selection_status=0
  # Assets can finish before discovery returns. Overlap the bounded read
  # with discovery, keeping its output out of the selected UUID.
  if [[ "${CAPGO_MAESTRO_IOS_WAIT_FOR_ASSETS:-0}" == 1 && ! -f "$MAESTRO_READY_FILE" &&
        "${CAPGO_IOS_RUNNER_ENVIRONMENT:-}" == github-hosted ]]; then
    exec_ios_supervisor 2 command python3 "$ROOT_DIR/scripts/maestro/ios-warm-app-metadata.py" "$MAESTRO_READY_FILE" >&2 &
    warm_pid=$!
  fi
  "$ROOT_DIR/scripts/maestro/select-ios-simulator.sh" || selection_status=$?
  if [[ -n "$warm_pid" ]]; then
    wait "$warm_pid" || echo "[bootstrap] optional metadata read incomplete" >&2
  fi
  return "$selection_status"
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

  # Hosted images already have CoreSimulator installed. Avoid Xcode's
  # first-launch shim on the initial list, boot and bootstatus calls too.
  # Preserve custom xcrun tools and keep the wrapper local to bootstrap.
  if [[ "${GITHUB_ACTIONS:-}" == true && "$(command -v xcrun)" == /usr/bin/xcrun ]]; then
    # shellcheck source=scripts/maestro/ios-maestro-env.sh
    source "$ROOT_DIR/scripts/maestro/ios-maestro-env.sh"
    cache_bootstrap_developer_dir
    export PATH="$IOS_MAESTRO_BIN_DIR:$PATH"
  fi

  local selection_started="$SECONDS"
  stage_started "simulator select"
  simulator_id="$(select_for_bootstrap)"
  echo "$simulator_id" > "$SIMULATOR_ID_FILE.tmp"
  mv "$SIMULATOR_ID_FILE.tmp" "$SIMULATOR_ID_FILE"
  echo "Selected iOS simulator: $simulator_id"
  stage_done

  local selection_seconds=$((SECONDS - selection_started))
  # Hosted jobs overlap CoreSimulator discovery with cache and app extraction.
  # Only start first-boot services once the foreground has staged all assets.
  if [[ "${CAPGO_MAESTRO_IOS_WAIT_FOR_ASSETS:-0}" == 1 ]]; then
    stage_started "asset preparation"
    if [[ ! "$ASSET_TIMEOUT_SECONDS" =~ ^[1-9][0-9]{0,2}$ ]] || (( ASSET_TIMEOUT_SECONDS > 300 )); then
      echo "Asset preparation requires a budget of 1 to 300 seconds."
      return 1
    fi
    wait_for_maestro_assets "$ASSET_TIMEOUT_SECONDS"
    stage_done
  fi

  # Once assets are ready the foreground waits 300s, including any
  # remaining selection time. Keep that overlap out of the optional pause.
  export CAPGO_IOS_SELECTION_SECONDS="$selection_seconds"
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
  if [[ "${CAPGO_MAESTRO_IOS_WAIT_FOR_ASSETS:-0}" != 1 ]]; then
    wait_for_maestro_assets "$INSTALL_TIMEOUT_SECONDS"
  fi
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
  if [[ -z "$IOS_MAESTRO_BIN_DIR" ]]; then
    # shellcheck source=scripts/maestro/ios-maestro-env.sh
    source "$ROOT_DIR/scripts/maestro/ios-maestro-env.sh"
  fi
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
  # Setup Maestro publishes its bin directory after checking the cached install.

  nohup bash "${BASH_SOURCE[0]}" run > "$LOG_FILE" 2>&1 < /dev/null &
  echo "$!" > "$PID_FILE"
  echo "Started iOS Maestro bootstrap in the background (pid $!, log $LOG_FILE)."
}

# Avoid forking cat on every poll while CoreSimulator is under load.
bootstrap_alive() {
  local pid=""
  IFS= read -r pid 2>/dev/null < "$PID_FILE" || [[ -n "$pid" ]] || return 1
  [[ "$pid" =~ ^[1-9][0-9]*$ ]] && kill -0 "$pid" 2>/dev/null
}

wait_for_bootstrap() {
  local max_seconds="${1:-300}"
  local started="$SECONDS"
  local status="" stage=""

  local reported_driver_wait=0

  until [[ -f "$STATUS_FILE" ]]; do
    if ! bootstrap_alive && [[ ! -f "$STATUS_FILE" ]]; then
      cat "$LOG_FILE" >&2 || true
      echo "iOS Maestro bootstrap exited without a status." >&2
      return 1
    fi
    if ((SECONDS - started >= max_seconds)); then
      stage=""
      IFS= read -r stage 2>/dev/null < "$STAGE_FILE" || true
      if [[ "$stage" != "maestro driver" ]]; then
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
    stage=""
    IFS= read -r stage 2>/dev/null < "$STAGE_FILE" || true
    if [[ "$stage" == "maestro install" || "$stage" == "maestro driver" ]]; then
      break
    fi
    if ! bootstrap_alive && [[ ! -f "$STATUS_FILE" ]]; then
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
