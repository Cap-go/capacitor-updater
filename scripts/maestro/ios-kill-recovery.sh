#!/usr/bin/env bash
# Both children stay in the recovery supervisor's group. It owns the overall
# deadline and stops the group on every exit, including a failed startup.
set -euo pipefail

[[ $# == 11 ]] || exit 2
[[ "$5" == CAPGO_MAESTRO_SUMMARY_WAIT_MS=* && "$6" == HOST_SERVER_URL=* &&
   "$7" == EDGE_CASE_ID=edge-kill-download && "$8" == SCENARIO_ID=edge-deferred &&
   "$9" == BUILTIN_PATTERN=* && "${10}" == DOWNLOADED_PATTERN=* && "${11}" == APPLIED_PATTERN=* ]] || exit 2
settings=("$5" "$6" "$7" "$8" "$9" "${10}" "${11}")
device="$1"
work="$2"
prepared="$3"
attempt="$4"
[[ "$device" =~ ^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$ ]] || exit 2
[[ "$work" == /* && "$prepared" == /* && "$attempt" == /* ]] || exit 2
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
marker="$attempt/launch-requested"
[[ ! -e "$marker" ]] || exit 2

run_recovery() {
  maestro test --config "$root/.maestro/config.yaml" -p ios --device "$device" --no-reinstall-driver \
    -e "${settings[0]}" -e "${settings[1]}" -e "${settings[2]}" -e "${settings[3]}" \
    -e "${settings[4]}" -e "${settings[5]}" -e "${settings[6]}" "$root/.maestro/ios/edge-case-recover-deferred.yaml" \
    --format junit --output "$attempt/junit.xml" --debug-output "$attempt/debug" \
    --flatten-debug-output --test-output-dir "$attempt/artifacts"
}

# Accept padded milliseconds without letting Bash interpret them as octal.
[[ "$MAESTRO_DRIVER_STARTUP_TIMEOUT" =~ ^0*([1-9][0-9]*)$ ]] || exit 2
export MAESTRO_DRIVER_STARTUP_TIMEOUT="${BASH_REMATCH[1]}"
# Bound the decimal string before arithmetic so even very large overrides
# cannot overflow. The outer supervisor still enforces the shorter flow budget.
if (( ${#MAESTRO_DRIVER_STARTUP_TIMEOUT} > 6 || MAESTRO_DRIVER_STARTUP_TIMEOUT > 600000 )); then
  export MAESTRO_DRIVER_STARTUP_TIMEOUT=600000
fi
# A single timer avoids rounding the launch budget to a wall-clock second.
# The recovery supervisor also owns this child if either command fails.
printf -v duration '%d.%03d' "$((MAESTRO_DRIVER_STARTUP_TIMEOUT / 1000))" "$((MAESTRO_DRIVER_STARTUP_TIMEOUT % 1000))"
sleep "$duration" &
timer=$!
CAPGO_DRIVER_LAUNCH_MARKER="$marker" bash "$(dirname "${BASH_SOURCE[0]}")/start-ios-smoke-driver.sh" \
  "$device" "$work" "$prepared" &
driver=$!
flow=""
while kill -0 "$driver" 2>/dev/null; do
  if ! kill -0 "$timer" 2>/dev/null; then
    echo "XCTest startup exceeded the recovery driver budget" >&2
    exit 124
  fi
  # The launcher checks the port and registration before signaling. Maestro
  # can initialize the JVM while waiting for the XCTest listener.
  if [[ -z "$flow" && -f "$marker" ]]; then
    run_recovery &
    flow=$!
  fi
  if [[ -n "$flow" && "$flow" != finished ]] && ! kill -0 "$flow" 2>/dev/null; then
    wait "$flow" || exit $?
    flow=finished
  fi
  sleep 0.25
done
wait "$driver"
kill -0 "$timer" 2>/dev/null || exit 124
kill "$timer" 2>/dev/null || true
wait "$timer" 2>/dev/null || true
if [[ -z "$flow" ]]; then
  run_recovery
elif [[ "$flow" != finished ]]; then
  wait "$flow"
fi
