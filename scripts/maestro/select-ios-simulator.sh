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

available_devices="$(xcrun simctl list devices available)"
device_line_regex='^[[:space:]]*(.*)[[:space:]]\(([0-9A-F-]{36})\)[[:space:]]\([^)]*\)[[:space:]]*$'

find_existing_device() {
  local preferred_name="$1"
  local line=""
  local name=""
  local simulator_id=""
  local runtime=""

  while IFS= read -r line; do
    if [[ "$line" =~ ^--[[:space:]](.*)[[:space:]]--$ ]]; then
      runtime="${BASH_REMATCH[1]}"
    elif [[ "$line" =~ $device_line_regex ]]; then
      name="${BASH_REMATCH[1]}"
      simulator_id="${BASH_REMATCH[2]}"
      if [[ "$name" == "$preferred_name" ]]; then
        echo "Reusing existing simulator \"$name\" ($runtime)" >&2
        printf '%s\n' "$simulator_id"
        return 0
      fi
    fi
  done <<<"$available_devices"
}

find_first_iphone() {
  local preferred_runtime="${1:-}"
  local line name runtime="" selected="" selected_name="" rank best=100
  while IFS= read -r line; do
    if [[ "$line" =~ ^--[[:space:]](.*)[[:space:]]--$ ]]; then
      [[ -z "$selected" ]] || break
      runtime="${BASH_REMATCH[1]}"
    elif [[ "$line" =~ $device_line_regex ]]; then
      name="${BASH_REMATCH[1]}"
      [[ -z "$preferred_runtime" || "$runtime" == "iOS $preferred_runtime" ]] || continue
      [[ "$name" == iPhone* ]] || continue
      # Reduce framebuffer work on
      # hosted first boot when a smaller stock phone is already installed.
      case "$name" in
        "iPhone SE (3rd generation)"|"iPhone SE (2nd generation)") rank=1 ;;
        "iPhone 16e"|"iPhone 17e"|"iPhone 13 mini"|"iPhone 12 mini") rank=2 ;;
        "iPhone 16"|"iPhone 15"|"iPhone 14"|"iPhone 13"|"iPhone 12") rank=3 ;;
        *) rank=4 ;;
      esac
      if (( rank < best )); then
        selected="${BASH_REMATCH[2]}"
        selected_name="$name"
        best=$rank
      fi
      [[ "${CAPGO_MAESTRO_IOS_FIRST_IPHONE:-0}" == 1 ]] || break
    fi
  done <<<"$available_devices"
  if [[ -n "$selected" ]]; then
    echo "Reusing existing simulator $selected_name ($runtime)" >&2
    printf '%s\n' "$selected"
  fi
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

  local available_device_types="$2"

  while IFS= read -r line; do
    line="${line#"${line%%[![:space:]]*}"}"
    identifier="${line##* (}"
    identifier="${identifier%)}"
    name="${line% ("$identifier")}"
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
  local available_device_types=""

  runtime_id="$(latest_ios_runtime)"
  if [[ -z "$runtime_id" ]]; then
    return 1
  fi

  # Fetch once before per-candidate command substitutions spawn subshells.
  available_device_types="$(xcrun simctl list devicetypes)" || return 1
  create_error_log="$(mktemp "${TMPDIR:-/tmp}/capgo-simctl-create.XXXXXX")"

  for device_name in "${preferred_names[@]:1}"; do
    device_type="$(device_type_identifier_for_name "$device_name" "$available_device_types")"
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

# Prefer the build SDK runtime when present. Search the same inventory for a fallback.
# Never create a different device between bootstrap and the smoke flow.
if [[ "${CAPGO_MAESTRO_IOS_FIRST_IPHONE:-0}" == 1 ]]; then
  simulator_id="$(find_first_iphone "${CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME:-}")"
  if [[ -z "$simulator_id" && -n "${CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME:-}" ]]; then
    echo "Preferred iOS runtime has no iPhone, using the first available iPhone runtime." >&2
    simulator_id="$(find_first_iphone)"
  fi
  if [[ -z "$simulator_id" ]]; then
    echo "No preinstalled iPhone simulator available for hosted Maestro." >&2
    exit 1
  fi
  printf '%s\n' "$simulator_id"
  exit 0
fi

for preferred_name in "${preferred_names[@]}"; do
  simulator_id="$(find_existing_device "$preferred_name")"
  if [[ -n "$simulator_id" ]]; then
    printf '%s\n' "$simulator_id"
    exit 0
  fi
done

if simulator_id="$(create_lightweight_device)"; then
  printf '%s\n' "$simulator_id"
  exit 0
fi

simulator_id="$(find_first_iphone)"
if [[ -n "$simulator_id" ]]; then
  printf '%s\n' "$simulator_id"
  exit 0
fi

echo "No available iPhone simulator found." >&2
exit 1
