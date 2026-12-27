#!/usr/bin/env bash
# Only the bootstrap caller can accept Booting, because it waits for bootstatus next.
set -euo pipefail

simulator_id="${1:-${CAPGO_MAESTRO_IOS_SIMULATOR_ID:-}}"
if [[ -z "$simulator_id" ]]; then
  exit 1
fi

xcrun simctl list devices -j 2>/dev/null |
  SIMULATOR_ID="$simulator_id" python3 -c "
import json, os, sys
target = os.environ.get('SIMULATOR_ID', '')
states = ('Booted', 'Booting') if sys.argv[1] == '--allow-booting' else ('Booted',)
payload = json.load(sys.stdin)
for devices in payload.get('devices', {}).values():
  for device in devices:
    if device.get('udid') == target and device.get('state') in states:
      sys.exit(0)
sys.exit(1)
" "${2:-}"
