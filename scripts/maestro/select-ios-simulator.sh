#!/usr/bin/env bash

set -euo pipefail

preferred_names=(
  'Capgo Maestro iPhone'
  'iPhone SE (3rd generation)'
  'iPhone SE (2nd generation)'
  'iPhone 16e'
  'iPhone 15'
  'iPhone 14'
  'iPhone 17e'
  'iPhone 17'
  'iPhone 16'
  'iPhone 13'
  'iPhone 12'
)

selection_started="$SECONDS"
available_devices="$(xcrun simctl list devices available)"
# Listed only when a device has to be created.
available_device_types=""
device_line_regex='^[[:space:]]*(.*)[[:space:]]\(([0-9A-F-]{36})\)[[:space:]]\([^)]*\)[[:space:]]*$'

find_existing_device() {
  local preferred_name="$1"
  local line=""
  local name=""
  local simulator_id=""

  while IFS= read -r line; do
    if [[ "$line" =~ $device_line_regex ]]; then
      name="${BASH_REMATCH[1]}"
      simulator_id="${BASH_REMATCH[2]}"
      if [[ "$name" == "$preferred_name" ]]; then
        printf '%s\n' "$simulator_id"
        return 0
      fi
    fi
  done <<<"$available_devices"
}

find_first_iphone() {
  local line=""
  local name=""
  local simulator_id=""

  while IFS= read -r line; do
    if [[ "$line" =~ $device_line_regex ]]; then
      name="${BASH_REMATCH[1]}"
      simulator_id="${BASH_REMATCH[2]}"
      if [[ "$name" == iPhone* ]]; then
        printf '%s\n' "$simulator_id"
        return 0
      fi
    fi
  done <<<"$available_devices"
}

latest_ios_runtime() {
  xcrun simctl list runtimes available |
    sed -nE 's/^iOS .* - (com\.apple\.CoreSimulator\.SimRuntime\.iOS-[0-9-]+)$/\1/p' |
    tail -n 1
}

device_type_identifier_for_name() {
  local device_name="$1"
  local line=""
  local name=""
  local identifier=""

  while IFS= read -r line; do
    line="${line#"${line%%[![:space:]]*}"}"
    identifier="${line##* (}"
    identifier="${identifier%)}"
    name="${line% ($identifier)}"
    if [[ "$name" == "$device_name" && "$identifier" == com.apple.CoreSimulator.SimDeviceType.* ]]; then
      printf '%s\n' "$identifier"
      return 0
    fi
  done <<<"$available_device_types"
}

create_lightweight_device() {
  local runtime_id=""
  local device_name=""
  local device_type=""
  local simulator_id=""
  local create_error_log=""

  runtime_id="$(latest_ios_runtime)"
  if [[ -z "$runtime_id" ]]; then
    return 1
  fi

  available_device_types="$(xcrun simctl list devicetypes)"
  create_error_log="$(mktemp "${TMPDIR:-/tmp}/capgo-simctl-create.XXXXXX")"

  for device_name in "${preferred_names[@]:1}"; do
    device_type="$(device_type_identifier_for_name "$device_name")"
    if [[ -n "$device_type" ]] &&
      simulator_id="$(xcrun simctl create "Capgo Maestro iPhone" "$device_type" "$runtime_id" 2>"$create_error_log")" &&
      [[ -n "$simulator_id" ]]; then
      rm -f "$create_error_log"
      printf '%s\n' "$simulator_id"
      return 0
    fi

    if [[ -s "$create_error_log" ]]; then
      cat "$create_error_log" >&2
      : >"$create_error_log"
    fi
  done

  rm -f "$create_error_log"
  return 1
}

device_state() {
  local simulator_id="$1"
  local line=""

  while IFS= read -r line; do
    if [[ "$line" == *"($simulator_id) ("* ]]; then
      line="${line##*"($simulator_id) ("}"
      printf '%s\n' "${line%%)*}"
      return 0
    fi
  done < <(xcrun simctl list devices)
}

# In the GitHub iOS Maestro jobs the workflow boots the simulator itself
# (CAPGO_MAESTRO_IOS_SKIP_BOOT=1) right after this script, and that boot blocks until the
# device reports Booted, which took up to 2 minutes on slow runners before the artifact
# download could start. Starting the boot here, detached from the step's output, lets the
# download and Maestro setup run while the simulator boots; the workflow's own
# "simctl boot ... || true" then returns at once and "Wait for iOS simulator boot" waits.
start_early_boot() {
  local simulator_id="$1"
  local boot_log=""
  local state=""

  if [[ "${GITHUB_ACTIONS:-}" != "true" || "${CAPGO_MAESTRO_IOS_SKIP_BOOT:-0}" != "1" ||
    "${CAPGO_MAESTRO_IOS_EARLY_BOOT:-1}" != "1" ]]; then
    return 0
  fi

  state="$(device_state "$simulator_id")"
  if [[ "$state" != "Shutdown" ]]; then
    echo "Simulator $simulator_id is ${state:-in an unknown state}, not starting an early boot." >&2
    return 0
  fi

  boot_log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/capgo-simctl-early-boot.log"
  nohup xcrun simctl boot "$simulator_id" >"$boot_log" 2>&1 </dev/null &

  # Return once CoreSimulator has taken the boot request, so the workflow's boot finds the
  # device busy instead of starting a second, blocking boot.
  for _ in $(seq 1 60); do
    state="$(device_state "$simulator_id")"
    if [[ "$state" != "Shutdown" ]]; then
      break
    fi
    sleep 0.25
  done
  echo "Started early boot of $simulator_id in the background (state ${state:-unknown}, log $boot_log)." >&2
}

select_simulator() {
  local preferred_name=""
  local simulator_id=""

  for preferred_name in "${preferred_names[@]}"; do
    simulator_id="$(find_existing_device "$preferred_name")"
    if [[ -n "$simulator_id" ]]; then
      printf '%s\n' "$simulator_id"
      return 0
    fi
  done

  if simulator_id="$(create_lightweight_device)"; then
    printf '%s\n' "$simulator_id"
    return 0
  fi

  simulator_id="$(find_first_iphone)"
  if [[ -n "$simulator_id" ]]; then
    printf '%s\n' "$simulator_id"
    return 0
  fi

  return 1
}

if ! simulator_id="$(select_simulator)"; then
  echo "No available iPhone simulator found." >&2
  exit 1
fi

echo "Selected iOS simulator $simulator_id in $((SECONDS - selection_started))s." >&2
start_early_boot "$simulator_id"
printf '%s\n' "$simulator_id"
