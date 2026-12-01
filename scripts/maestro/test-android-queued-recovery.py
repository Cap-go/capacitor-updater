import os
import pathlib
import subprocess
import unittest


SOURCE = (pathlib.Path(__file__).parent / 'run-android-live-update.sh').read_text()


def shell_function(name):
    """Read a complete top-level function from the checked-in runner."""
    start = SOURCE.index(f'{name}() {{')
    end = SOURCE.index('\n}\n', start) + 3
    return SOURCE[start:end]


# Execute the real recovery and scenario functions. Device/transport boundaries use a
# simulated clock and queued/active state so a lost HOME delivery needs no emulator.
HARNESS = r'''
set -euo pipefail
EDGE_CASE_UI_TIMEOUT_SECONDS=150
EDGE_CASE_RECOVERY_WAIT_SECONDS=45
EDGE_CASE_RECOVERY_CYCLES=5
BUILTIN_BUNDLE_SOURCE_LABEL='Current bundle source: builtin'
unset SECONDS
SECONDS=0
backgrounds=0
resets=0
successes=0
activation_at=-1
edge_case_app_scenario() { echo edge-deferred; }
load_scenario_config() { printf 'builtin\t2.0.0\t2.1.0\t2.2.0\n'; }
control_server() { resets=$((resets + 1)); }
apply_edge_case_fault() { :; }
prepare_scenario() { :; }
configure_server_routing() { :; }
launch_android_app() { :; }
wait_for_edge_case_fault_hit() { :; }
set_server_fault() { :; }
wait_for_example_app_ui() { :; }
assert_edge_case_recovered() { ((activation_at >= 0 && SECONDS >= activation_at)); }
assert_edge_case_failure_contained() { :; }
wait_for_server_condition() { :; }
write_maestro_success_marker() { successes=$((successes + 1)); }
background_and_resume_app() {
  backgrounds=$((backgrounds + 1))
  SECONDS=$((SECONDS + 3))
  if ((backgrounds > LOST_TRANSITIONS && activation_at < 0)); then
    activation_at=$((SECONDS + ACTIVATION_DELAY))
  fi
  return 0
}
scroll_page_to_top() { :; }
scroll_page_down() { :; }
tap_android_anr_wait_button_if_present() { return 1; }
sleep() { SECONDS=$((SECONDS + $1)); }
dump_ui_hierarchy() {
  if ((activation_at >= 0 && SECONDS >= activation_at)); then
    echo 'Build label: 2.1.0 | Scenario: edge-deferred | Direct update mode: false | Current bundle source: downloaded | Current bundle version: 2.1.0 | Notify app ready: ok (2.1.0)'
  else
    echo 'Build label: builtin | Scenario: edge-deferred | Direct update mode: false | Current bundle source: builtin | Current bundle version: 2.0.0 | Next bundle version: 2.1.0 | Last completed download: 2.1.0'
  fi
}
wait_for_ui_state_with_timeout() {
  case "$1" in
    *'is queued'*)
      SECONDS=$((SECONDS + QUEUE_DELAY))
      ;;
    *'deferred release applies'*)
      local needed=$((activation_at - SECONDS))
      if ((activation_at >= 0 && needed <= $2)); then
        if ((needed > 0)); then SECONDS=$((SECONDS + needed)); fi
        return 0
      fi
      SECONDS=$((SECONDS + $2))
      return 1
      ;;
  esac
  return 0
}
'''


class AndroidQueuedRecoveryTests(unittest.TestCase):
    def run_case(self, lost=1, activation=25, queue=10, budget=90, scenario='edge-network-drop'):
        """Drive the real scenario through simulated lifecycle delivery and activation."""
        script = '\n'.join([
            HARNESS,
            shell_function('hierarchy_contains_all_fragments'),
            shell_function('wait_for_activated_or_queued_ui_state'),
            shell_function('wait_for_edge_queued_recovery'),
            shell_function('run_edge_case_once'),
            'result=0',
            'run_edge_case_once "$SCENARIO" || result=$?',
            'echo "TRACE $result $SECONDS $backgrounds $resets $successes"',
        ])
        env = {
            **os.environ,
            'LOST_TRANSITIONS': str(lost),
            'ACTIVATION_DELAY': str(activation),
            'QUEUE_DELAY': str(queue),
            'CAPGO_MAESTRO_EDGE_NETWORK_DROP_RECOVERY_WAIT_SECONDS': str(budget),
            'SCENARIO': scenario,
        }
        run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)
        trace = next(line for line in run.stdout.splitlines() if line.startswith('TRACE '))
        return [int(value) for value in trace.split()[1:]]

    def test_lost_home_retries_transition_without_reinstalling(self):
        result, elapsed, backgrounds, resets, successes = self.run_case()
        self.assertEqual((result, backgrounds, resets, successes), (0, 2, 1, 1))
        self.assertLessEqual(elapsed, 90)

    def test_active_bundle_does_not_repeat_transition(self):
        self.assertEqual(self.run_case(lost=0, activation=0), [0, 13, 1, 1, 1])

    def test_repeated_lost_home_exhausts_shared_budget(self):
        result, elapsed, backgrounds, resets, successes = self.run_case(lost=100)
        self.assertNotEqual(result, 0)
        self.assertEqual((elapsed, resets, successes), (90, 1, 0))
        self.assertGreater(backgrounds, 1)

    def test_slow_queue_does_not_restart_activation_budget(self):
        result, elapsed, _, resets, successes = self.run_case(queue=80)
        self.assertNotEqual(result, 0)
        self.assertEqual((elapsed, resets, successes), (90, 1, 0))

    def test_custom_budget_is_shared(self):
        result, elapsed, backgrounds, resets, successes = self.run_case(budget=45)
        self.assertEqual((result, backgrounds, resets, successes), (0, 2, 1, 1))
        self.assertLessEqual(elapsed, 45)

    def test_offline_recovery_retains_lifecycle_retries(self):
        result, _, backgrounds, resets, successes = self.run_case(scenario='edge-offline-check')
        self.assertEqual((result, resets, successes), (0, 1, 1))
        self.assertGreater(backgrounds, 1)

    def run_scan_case(self, name, scroll, processing):
        """Run either real scanner with controlled scrolling and snapshot-processing time."""
        fixtures = r'''
scroll_page_to_top() { SECONDS=$((SECONDS + SCROLL_DELAY)); }
tap_android_anr_wait_button_if_present() { SECONDS=$((SECONDS + PROCESSING_DELAY)); return 1; }
dump_ui_hierarchy() { echo 'active target'; }
activated=('active target')
queued=('queued target')
result=0
if [[ "$SCAN_FUNCTION" == wait_for_activated_or_queued_ui_state ]]; then
  wait_for_activated_or_queued_ui_state scan 90 activated queued || result=$?
else
  wait_for_ui_state_with_timeout scan 90 'active target' || result=$?
fi
echo "TRACE $result"
'''
        script = '\n'.join([
            HARNESS,
            shell_function('hierarchy_contains_all_fragments'),
            shell_function(name),
            fixtures,
        ])
        env = {**os.environ, 'SCROLL_DELAY': str(scroll), 'PROCESSING_DELAY': str(processing), 'SCAN_FUNCTION': name}
        run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)
        trace = next(line for line in run.stdout.splitlines() if line.startswith('TRACE '))
        return int(trace.split()[1])

    def test_scans_reject_state_first_observed_after_deadline(self):
        """A slow scroll cannot make a late matching snapshot count as success."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, scroll=91, processing=0), 1)

    def test_scans_accept_timely_observation_despite_later_processing(self):
        """Processing after the deadline must not discard an observation captured in time."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, scroll=89, processing=3), 0)


if __name__ == '__main__':
    unittest.main()
