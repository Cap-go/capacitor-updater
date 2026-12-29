#!/usr/bin/env bash
# Exercise the real recovery decisions without an emulator. Bash 4.3+ is needed for namerefs.
set -euo pipefail

runner="$(dirname "${BASH_SOURCE[0]}")/run-android-live-update.sh"
# Load only functions, leaving the runner's device setup and entry point untouched.
# shellcheck source=/dev/null
source <(sed -nE '/^(hierarchy_contains_all_fragments|wait_for_activated_or_queued_ui_state|resume_and_wait_for_activated_fragments|wait_for_edge_queued_recovery|wait_for_edge_recovery_with_wait_seconds|control_server|run_edge_case_once)\(\) \{/,/^}/p' "$runner")

export EDGE_CASE_UI_TIMEOUT_SECONDS=5
export EDGE_CASE_RECOVERY_WAIT_SECONDS=5
export EDGE_CASE_RECOVERY_CYCLES=5
edge_case_app_scenario() { echo edge-deferred; }
load_scenario_config() { printf 'builtin\t1.0\tv1\n'; }
HOST_SERVER_URL=http://fixture.invalid
curl() { return "$curl_status"; }
apply_edge_case_fault() { fault_applied=1; }
prepare_scenario() { :; }
configure_server_routing() { :; }
launch_android_app() { :; }
wait_for_edge_case_fault_hit() { :; }
wait_for_example_app_ui() { :; }
assert_edge_case_failure_contained() { :; }
set_server_fault() { :; }
scroll_page_to_top() { :; }
tap_android_anr_wait_button_if_present() { :; }
background_and_resume_app() { resumes=$((resumes + 1)); }
assert_edge_case_recovered() { checked=1; }
write_maestro_success_marker() { marked=1; }

dump_ui_hierarchy() {
  echo 'Build label: builtin | Scenario: edge-deferred | Direct update mode: false | Current bundle source: builtin | Current bundle version: 1.0 | Next bundle version: v1 | Last completed download: v1'
}

wait_for_ui_state_with_timeout() {
  local description="$1"
  if [[ "$description" == *"builtin bundle keeps running"* ]]; then
    return 0
  fi
  [[ "$description" == *"resume from queued"* && "$*" == *"Current bundle source: downloaded"* &&
     "$*" == *"Current bundle version: v1"* && "$resumes" -ge 2 && "$activate" == 1 ]]
}

# Conditional invocation disables errexit. A failed reset must still stop
# the attempt before applying a fault or reinstalling the app.
curl_status=22 fault_applied=0 marked=0
if run_edge_case_once edge-corrupt-bundle; then
  echo 'Edge case continued after a failed reset' >&2
  exit 1
fi
[[ "$fault_applied" == 0 && "$marked" == 0 ]]

curl_status=0
for activate in 0 1; do
  resumes=0 checked=0 marked=0
  result=0
  run_edge_case_once edge-corrupt-bundle || result=$?
  [[ "$result" == "$((1 - activate))" && "$checked" == "$activate" && "$marked" == "$activate" ]]
  [[ "$activate" == 0 || "$resumes" == 2 ]]
done
echo 'Android corrupt bundle recovery passed: queued alone fails, activation after resume succeeds.'
