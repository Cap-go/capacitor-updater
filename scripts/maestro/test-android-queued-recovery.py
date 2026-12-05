import os
import pathlib
import re
import subprocess
import tempfile
import unittest


SOURCE = (pathlib.Path(__file__).parent / 'run-android-live-update.sh').read_text()


def shell_function(name):
    """Read a complete top-level function from the checked-in runner."""
    declaration = re.search(rf'^{re.escape(name)}\(\) \{{$', SOURCE, re.MULTILINE)
    if declaration is None:
        raise ValueError(f'Missing shell function: {name}')
    start = declaration.start()
    end = SOURCE.index('\n}\n', start) + 3
    return SOURCE[start:end]


def budget_functions():
    """Use the production command and sleep budget primitives in every fixture."""
    return '\n'.join(shell_function(name) for name in [
        'remaining_operation_seconds', 'operation_deadline', 'run_with_timeout', 'sleep_with_deadline',
    ])


# Execute the real recovery and scenario functions. Device/transport boundaries use a
# simulated clock and queued/active state so a lost HOME delivery needs no emulator.
HARNESS = r'''
set -euo pipefail
EDGE_CASE_UI_TIMEOUT_SECONDS=150
EDGE_CASE_RECOVERY_WAIT_SECONDS=45
EDGE_CASE_RECOVERY_CYCLES=5
APP_BACKGROUND_SETTLE_SECONDS=3
BUILTIN_BUNDLE_SOURCE_LABEL='Current bundle source: builtin'
unset SECONDS
SECONDS=0
backgrounds=0
resets=0
successes=0
activation_at=-1
TIMEOUT_CMD=fixture_timeout
fixture_timeout() {
  shift
  if [[ "$1" == --signal=KILL ]]; then shift; fi
  local maximum="${1%s}"
  shift
  if [[ "$1" == sleep ]] && (($2 >= maximum)); then
    SECONDS=$((SECONDS + maximum))
    return 124
  fi
  "$@"
}
edge_case_app_scenario() { echo edge-deferred; }
load_scenario_config() { printf 'builtin\t2.0.0\t2.1.0\t2.2.0\n'; }
control_server() { resets=$((resets + 1)); }
apply_edge_case_fault() { :; }
prepare_scenario() { install_apk; }
installs=0
install_apk() { installs=$((installs + 1)); }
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
      # Like the production scanner, a queue first observed at the deadline is too late.
      if ((QUEUE_DELAY >= $2)); then
        SECONDS=$((SECONDS + $2))
        return 1
      fi
      SECONDS=$((SECONDS + QUEUE_DELAY))
      ;;
    *'deferred release applies'*)
      local needed=$((activation_at - SECONDS))
      # Like the production scanner, a state first observed at the deadline is too late.
      if ((activation_at >= 0 && needed < $2)); then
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
            budget_functions(),
            shell_function('hierarchy_contains_all_fragments'),
            shell_function('wait_for_activated_or_queued_ui_state'),
            shell_function('wait_for_edge_queued_recovery'),
            shell_function('run_edge_case_once'),
            'result=0',
            'run_edge_case_once "$SCENARIO" || result=$?',
            'echo "TRACE $result $SECONDS $backgrounds $resets $successes $installs"',
        ])
        env = {
            **os.environ,
            'LOST_TRANSITIONS': str(lost),
            'ACTIVATION_DELAY': str(activation),
            'QUEUE_DELAY': str(queue),
            'CAPGO_MAESTRO_EDGE_NETWORK_DROP_RECOVERY_WAIT_SECONDS': str(budget),
            # Pin the offline budget to the runner defaults so a developer's exported override cannot fail the fixture.
            'CAPGO_MAESTRO_EDGE_OFFLINE_RECOVERY_WAIT_SECONDS': '20',
            'CAPGO_MAESTRO_EDGE_OFFLINE_RECOVERY_CYCLES': '2',
            'SCENARIO': scenario,
        }
        run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)
        trace = next(line for line in run.stdout.splitlines() if line.startswith('TRACE '))
        *result, installs = map(int, trace.split()[1:])
        self.assertEqual(installs, 1, trace)
        return result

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

    def test_queue_observed_exactly_at_deadline_fails_without_home(self):
        result, elapsed, backgrounds, resets, successes = self.run_case(queue=90, budget=90)
        self.assertNotEqual(result, 0)
        self.assertEqual((elapsed, backgrounds, resets, successes), (90, 0, 1, 0))

    def test_queue_observed_before_deadline_proceeds_to_home(self):
        result, _, backgrounds, resets, successes = self.run_case(queue=10, budget=90)
        self.assertEqual((result, resets, successes), (0, 1, 1))
        self.assertGreater(backgrounds, 0)

    def test_activation_exactly_at_shared_deadline_fails(self):
        # The second HOME ends at second 16 and activation lands at second 41: at the deadline, not before it.
        result, elapsed, _, resets, successes = self.run_case(budget=41)
        self.assertNotEqual(result, 0)
        self.assertEqual((elapsed, resets, successes), (41, 1, 0))

    def test_activation_one_second_before_shared_deadline_passes(self):
        result, elapsed, _, resets, successes = self.run_case(budget=42)
        self.assertEqual((result, elapsed, resets, successes), (0, 41, 1, 1))

    def test_offline_recovery_retains_lifecycle_retries(self):
        result, _, backgrounds, resets, successes = self.run_case(scenario='edge-offline-check')
        self.assertEqual((result, resets, successes), (0, 1, 1))
        self.assertGreater(backgrounds, 1)

    def run_scan_case(self, name, scroll, processing, inherited=0, setup_delay=0, visible_before_scroll=False):
        """Run either real scanner with controlled scrolling and snapshot-processing time.

        By default the target only appears once the page has scrolled to the top, so the scan's
        initial viewport read misses it and the timing of the scrolled snapshot decides the result.
        """
        fixtures = r'''
scrolled=$VISIBLE_BEFORE_SCROLL
scroll_page_to_top() { SECONDS=$((SECONDS + SCROLL_DELAY)); scrolled=1; }
# Only the snapshot that can match spends processing time; a missed viewport read is cheap.
tap_android_anr_wait_button_if_present() { if ((scrolled)); then SECONDS=$((SECONDS + PROCESSING_DELAY)); fi; return 1; }
dump_ui_hierarchy() { if ((scrolled)); then echo 'active target'; else echo 'other screen'; fi; }
activated=('active target')
queued=('queued target')
if [[ -n "$INHERITED_DEADLINE" ]]; then
  android_recovery_deadline=$INHERITED_DEADLINE
else
  unset android_recovery_deadline
fi
# Model a scheduler pause immediately before the scanner installs its scoped deadline.
set -T
trap 'if [[ "$BASH_COMMAND" == "local android_recovery_deadline="* ]]; then SECONDS=$((SECONDS + SETUP_DELAY)); fi' DEBUG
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
            budget_functions(),
            shell_function('hierarchy_contains_all_fragments'),
            shell_function('ui_wait_app_exited'),
            shell_function(name),
            fixtures,
        ])
        env = {
            **os.environ, 'SCROLL_DELAY': str(scroll), 'PROCESSING_DELAY': str(processing), 'SCAN_FUNCTION': name,
            'INHERITED_DEADLINE': '' if inherited is None else str(inherited), 'SETUP_DELAY': str(setup_delay),
            'VISIBLE_BEFORE_SCROLL': '1' if visible_before_scroll else '0',
        }
        run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)
        trace = next(line for line in run.stdout.splitlines() if line.startswith('TRACE '))
        return int(trace.split()[1])

    def test_scans_reject_state_first_observed_after_deadline(self):
        """A slow scroll cannot make a late matching snapshot count as success."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, scroll=91, processing=0), 1)

    def test_scans_read_the_current_viewport_before_scrolling(self):
        """A target already on screen is accepted even when the scroll settles would use up the window."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, scroll=91, processing=0, visible_before_scroll=True), 0)

    def test_initial_viewport_read_still_respects_the_inherited_deadline(self):
        """The first snapshot cannot count when setup already reached the caller's deadline."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, 0, 0, 30, 30, visible_before_scroll=True), 1)

    def test_scans_without_inherited_deadline_keep_relative_window(self):
        """Ordinary callers may leave the optional deadline unset, including under Bash nounset."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, 0, 0, inherited=None), 0)

    def test_scans_accept_timely_observation_despite_later_processing(self):
        """Processing after the deadline must not discard an observation captured in time."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, scroll=89, processing=3), 0)

    def test_scanner_setup_cannot_extend_inherited_deadline(self):
        """A clock tick during setup must not permit a snapshot at the caller's deadline."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            for inherited in [30, 90]:
                with self.subTest(helper=name, inherited=inherited):
                    self.assertEqual(self.run_scan_case(name, inherited - 1, 0, inherited, 1), 1)

    def test_scanner_setup_keeps_timely_snapshot_valid_after_processing(self):
        """The inherited boundary applies to observation time, not later processing time."""
        for name in ['wait_for_ui_state_with_timeout', 'wait_for_activated_or_queued_ui_state']:
            with self.subTest(helper=name):
                self.assertEqual(self.run_scan_case(name, 88, 3, 90, 1), 0)

    def run_timeout_dump_case(self, inherited, window=10):
        """Let the real scanner time out with the opt-in dump enabled; report the budget the final dump received."""
        fixtures = r'''
scroll_page_to_top() { :; }
scroll_page_down() { :; }
tap_android_anr_wait_button_if_present() { return 1; }
dump_ui_hierarchy() {
  local remaining
  if remaining="$(remaining_operation_seconds 20)"; then echo "DUMP $remaining"; else echo 'DUMP skipped'; fi
}
if [[ -n "$INHERITED_DEADLINE" ]]; then android_recovery_deadline=$INHERITED_DEADLINE; else unset android_recovery_deadline; fi
wait_for_ui_state_with_timeout scan "$SCAN_WINDOW" 'never shown'
'''
        script = '\n'.join([
            HARNESS, budget_functions(), shell_function('hierarchy_contains_all_fragments'),
            shell_function('ui_wait_app_exited'), shell_function('wait_for_ui_state_with_timeout'), fixtures,
        ])
        env = {
            **os.environ, 'CAPGO_MAESTRO_SKIP_UI_HIERARCHY_DUMP_ON_TIMEOUT': '0',
            'SCAN_WINDOW': str(window),
            'INHERITED_DEADLINE': '' if inherited is None else str(inherited),
        }
        run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
        self.assertEqual(run.returncode, 1, run.stderr)
        self.assertIn("Timed out waiting for UI state: scan", run.stderr)
        # The scan must time out because 'never shown' is absent, not because a helper is missing.
        self.assertNotIn('command not found', run.stderr)
        return run.stderr.strip().splitlines()[-1]

    def test_zero_window_still_reports_timeout_and_dumps(self):
        self.assertEqual(self.run_timeout_dump_case(None, window=0), 'DUMP 20')

    def test_opt_in_timeout_dump_runs_after_ordinary_scan(self):
        """Without a caller deadline the diagnostic dump keeps the ordinary ADB timeout."""
        self.assertEqual(self.run_timeout_dump_case(None), 'DUMP 20')

    def test_opt_in_timeout_dump_uses_remaining_caller_budget(self):
        """The scan window ends at 10 s; a caller deadline at 100 s still leaves the dump time to run."""
        self.assertEqual(self.run_timeout_dump_case(100), 'DUMP 20')

    def test_opt_in_timeout_dump_is_capped_by_a_near_caller_deadline(self):
        """A caller deadline at 25 s leaves the dump less than the ordinary 20 s ADB timeout.

        The scan stops at 9 s (its last sleep keeps one second in hand), so the dump gets 25 - 9 - 1 = 15 s.
        """
        self.assertEqual(self.run_timeout_dump_case(25), 'DUMP 15')

    def test_opt_in_timeout_dump_skips_expired_recovery_budget(self):
        """The dump cannot extend a caller deadline that the scan already used up."""
        self.assertEqual(self.run_timeout_dump_case(5), 'DUMP skipped')

    def run_direct_scan_with_failing_scrolls(self, name, failing):
        """Call a real scanner as a plain statement under set -e while one scroll helper fails at the deadline."""
        fixtures = r'''
tap_android_anr_wait_button_if_present() { return 1; }
dump_ui_hierarchy() {
  local remaining
  if remaining="$(remaining_operation_seconds 20)"; then echo "DUMP $remaining"; else echo 'DUMP skipped'; fi
}
scroll_page_to_top() { if [[ "$FAILING" == top ]]; then SECONDS=$((SECONDS + 11)); return 1; fi; }
scroll_page_down() { if [[ "$FAILING" == down ]]; then SECONDS=$((SECONDS + 11)); return 1; fi; }
activated=('active target')
queued=('queued target')
unset android_recovery_deadline
if [[ "$SCAN_FUNCTION" == wait_for_activated_or_queued_ui_state ]]; then
  wait_for_activated_or_queued_ui_state scan 10 activated queued
else
  wait_for_ui_state_with_timeout scan 10 'never shown'
fi
echo 'UNREACHABLE'
'''
        script = '\n'.join([
            HARNESS, budget_functions(), shell_function('hierarchy_contains_all_fragments'),
            shell_function('ui_wait_app_exited'), shell_function(name), fixtures,
        ])
        env = {
            **os.environ, 'CAPGO_MAESTRO_SKIP_UI_HIERARCHY_DUMP_ON_TIMEOUT': '0', 'FAILING': failing, 'SCAN_FUNCTION': name,
        }
        return subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)

    def test_scroll_failure_at_deadline_reaches_timeout_report(self):
        """set -e must not exit on a failed scroll before the scanner reports its timeout."""
        for name, report in [
            ('wait_for_ui_state_with_timeout', 'Timed out waiting for UI state: scan'),
            ('wait_for_activated_or_queued_ui_state', 'Timed out waiting for activated or queued UI state: scan'),
        ]:
            for failing in ['top', 'down']:
                with self.subTest(helper=name, failing=failing):
                    run = self.run_direct_scan_with_failing_scrolls(name, failing)
                    self.assertEqual(run.returncode, 1, run.stderr)
                    self.assertNotIn('UNREACHABLE', run.stdout)
                    self.assertIn(report, run.stderr)
                    if name == 'wait_for_ui_state_with_timeout':
                        self.assertEqual(run.stderr.strip().splitlines()[-1], 'DUMP 20')

    def run_app_exit_scan(self, failing_down=False, caller_deadline=None):
        """Run the UI wait against the real liveness helper and a fake adb; record scrolls and adb calls.

        By default the app is already gone. With failing_down, it dies during a scroll that fails at the
        scan deadline, so only the check after the scan can report it.
        """
        fixtures = r'''
APP_ID=app.capgo.updater
ADB_COMMAND_TIMEOUT_SECONDS=5
CAPGO_MAESTRO_APP_EXIT_RECHECK_SECONDS=0
app_dead=$APP_DEAD_AT_START
adb() {
  echo "ADB $*" >&2
  case "$1" in
    get-state) printf 'device\r\n' ;;
    # The device shell runs pidof and prints its status after it, as android-app-liveness.sh asks; adb exits
    # with the status of the last command (echo), so 0.
    shell) if ((app_dead)); then printf '%s1\r\n' "$PIDOF_STATUS_MARKER"; return 0; fi
      printf '4242\r\n%s0\r\n' "$PIDOF_STATUS_MARKER" ;;
    logcat) printf 'F libc    : Fatal signal 11 (SIGSEGV)\r\n' ;;
    *) return 1 ;;
  esac
}
tap_android_anr_wait_button_if_present() { return 1; }
dump_ui_hierarchy() { echo 'launcher'; }
scroll_page_to_top() { echo 'SCROLL top'; }
scroll_page_down() {
  echo 'SCROLL down'
  if [[ "$FAILING_DOWN" == 1 ]]; then app_dead=1; SECONDS=$((SECONDS + 11)); return 1; fi
}
UI_WAIT_RETURN_ON_APP_EXIT=1
if [[ -n "$CALLER_DEADLINE" ]]; then android_recovery_deadline=$CALLER_DEADLINE; else unset android_recovery_deadline; fi
result=0
wait_for_ui_state_with_timeout scan 10 'never shown' || result=$?
echo "TRACE $result"
'''
        liveness = (pathlib.Path(__file__).parent / 'android-app-liveness.sh').read_text()
        script = '\n'.join([
            HARNESS, budget_functions(), liveness, shell_function('run_adb_command'),
            shell_function('hierarchy_contains_all_fragments'), shell_function('ui_wait_app_exited'),
            shell_function('wait_for_ui_state_with_timeout'), fixtures,
        ])
        env = {
            **os.environ, 'FAILING_DOWN': '1' if failing_down else '0', 'APP_DEAD_AT_START': '0' if failing_down else '1',
            'CALLER_DEADLINE': '' if caller_deadline is None else str(caller_deadline),
        }
        return subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)

    def test_dead_app_ends_the_ui_wait_before_any_scroll(self):
        """A launcher-only first viewport with the app gone returns 3 at once, with the crash log."""
        run = self.run_app_exit_scan()
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertIn('TRACE 3', run.stdout)
        self.assertIn('Fatal signal 11', run.stderr)
        self.assertNotIn('SCROLL', run.stdout)

    def test_dead_app_is_reported_when_a_scroll_ends_the_scan(self):
        """A scroll failing at the deadline (break 2) still checks the app through adb and logs the crash."""
        for caller_deadline in [None, 60]:
            with self.subTest(caller_deadline=caller_deadline):
                run = self.run_app_exit_scan(failing_down=True, caller_deadline=caller_deadline)
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertIn('TRACE 3', run.stdout)
                self.assertIn('Fatal signal 11', run.stderr)
                self.assertNotIn('Timed out waiting for UI state', run.stderr)

    def test_expired_caller_deadline_skips_the_final_app_check(self):
        """With no time left for the caller either, the final check runs no adb and the wait times out."""
        run = self.run_app_exit_scan(failing_down=True, caller_deadline=8)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertIn('TRACE 1', run.stdout)
        self.assertIn('Timed out waiting for UI state', run.stderr)

    def run_initial_queue_scan_case(self, budget, scroll_early):
        """Run the edge case with the real scanner and matcher; the queue only shows after the first scroll."""
        fixtures = r'''
LOST_TRANSITIONS=0
ACTIVATION_DELAY=0
android_recovery_deadline=0
SCROLLED=0
# The scroll settles $SCROLL_EARLY seconds before the recovery budget ends.
scroll_page_to_top() { SECONDS=$((CAPGO_MAESTRO_EDGE_NETWORK_DROP_RECOVERY_WAIT_SECONDS - SCROLL_EARLY)); SCROLLED=1; }
dump_ui_hierarchy() {
  if ((activation_at >= 0 && SECONDS >= activation_at)); then
    echo 'Build label: 2.1.0 | Scenario: edge-deferred | Direct update mode: false | Current bundle source: downloaded | Current bundle version: 2.1.0 | Notify app ready: ok (2.1.0)'
  elif ((SCROLLED)); then
    echo 'Build label: builtin | Scenario: edge-deferred | Direct update mode: false | Current bundle source: builtin | Current bundle version: 2.0.0 | Next bundle version: 2.1.0 | Last completed download: 2.1.0'
  else
    echo 'Build label: builtin | Scenario: edge-deferred | Direct update mode: false | Current bundle source: builtin | Current bundle version: 2.0.0'
  fi
}
wait_for_ui_state_with_timeout() {
  if [[ "$1" == *'is queued'* ]]; then
    # The relative argument was evaluated before this scheduler pause.
    SECONDS=$((SECONDS + 1))
    scan_ui_state "$@" || return 1
    queue_accepted=1
  else
    return 0
  fi
}
queue_accepted=0
result=0
run_edge_case_once edge-network-drop || result=$?
echo "TRACE $result $backgrounds $successes $queue_accepted"
'''
        scanner = shell_function('wait_for_ui_state_with_timeout').replace(
            'wait_for_ui_state_with_timeout()', 'scan_ui_state()', 1,
        )
        script = '\n'.join([
            HARNESS, budget_functions(), shell_function('hierarchy_contains_all_fragments'),
            shell_function('ui_wait_app_exited'), scanner,
            shell_function('wait_for_activated_or_queued_ui_state'), shell_function('wait_for_edge_queued_recovery'),
            shell_function('run_edge_case_once'), fixtures,
        ])
        run = subprocess.run(
            ['/bin/bash'], input=script, text=True, capture_output=True, timeout=10,
            env={
                **os.environ, 'CAPGO_MAESTRO_EDGE_NETWORK_DROP_RECOVERY_WAIT_SECONDS': str(budget),
                'SCROLL_EARLY': str(scroll_early),
            },
        )
        self.assertEqual(run.returncode, 0, run.stderr)
        return next(line for line in run.stdout.splitlines() if line.startswith('TRACE ')).split()[1:]

    def test_initial_queue_scan_inherits_absolute_deadline(self):
        """The scenario must reject a queue first observed at the deadline before attempting a lifecycle transition."""
        for budget in [30, 90]:
            with self.subTest(budget=budget):
                self.assertEqual(self.run_initial_queue_scan_case(budget, 0), ['1', '0', '0', '0'])

    def test_initial_queue_scan_accepts_a_queue_seen_just_before_the_deadline(self):
        """Check last-second queue acceptance separately from a successful background and activation with time remaining."""
        for budget in [30, 90]:
            with self.subTest(budget=budget):
                self.assertEqual(self.run_initial_queue_scan_case(budget, 1)[3], '1')
                self.assertEqual(self.run_initial_queue_scan_case(budget, 8), ['0', '1', '1', '1'])

    def run_lifecycle_case(self, deadline, home=0, start=0, ready=True, fail_start=False, cold=False,
                           routing_device_state=None):
        """Exercise the full lifecycle, relaunch, command, and UI-wait chain with simulated ADB."""
        fixtures = r'''
exec 3>"$TRACE_FILE"
ADB_COMMAND_TIMEOUT_SECONDS=20
APP_START_TIMEOUT_SECONDS=20
APP_UI_TIMEOUT_SECONDS=180
APP_LAUNCH_RETRIES=3
APP_READY_TITLE=app-ready
APP_READY_ACTION=notify-ready
APP_ID=fixture.app
APP_ACTIVITY=fixture.app/.MainActivity
HOST_SERVER_PORT=3192
DEVICE_SERVER_URL=http://127.0.0.1:3192
sleep() { printf 'SLEEP %s %s\n' "$SECONDS" "$1" >&3; SECONDS=$((SECONDS + $1)); }
prepare_device_for_maestro() { echo PREPARE >&3; return 1; }
adb() {
  case "$*" in
    'exec-out uiautomator dump /dev/tty')
      if [[ "$UI_READY" == 1 ]]; then echo app-ready; else echo waiting; fi
      ;;
    'shell settings get global adb_enabled') echo 1 ;;
    'get-state') printf '%s\n' "$DEVICE_STATE" ;;
    'devices')
      printf 'List of devices attached\n'
      if [[ "$DEVICE_STATE" == device ]]; then printf 'fixture\tdevice\n'; fi
      ;;
    'reverse '*)
      if [[ "$FAIL_REVERSE" == 1 ]]; then return 1; fi
      ;;
    'shell am start '*|'shell monkey '*)
      if [[ "$FAIL_START" == 1 ]]; then return 1; fi
      ;;
  esac
  return 0
}
fixture_timeout() {
  shift
  local hard=0
  if [[ "$1" == --signal=KILL ]]; then hard=1; shift; fi
  local maximum="${1%s}"
  shift
  printf 'CMD %s %s %s %s\n' "$SECONDS" "$maximum" "$hard" "$*" >&3
  local duration=0
  case "$*" in
    *KEYCODE_HOME) duration="$HOME_DURATION" ;;
    'adb shell am start '*|'adb shell monkey '*) duration="$START_DURATION" ;;
    'sleep '*) duration="$2" ;;
  esac
  if ((duration >= maximum)); then SECONDS=$((SECONDS + maximum)); return 124; fi
  if [[ "$1" != sleep ]]; then SECONDS=$((SECONDS + duration)); fi
  "$@"
}
result=0
if [[ "$COLD" == 1 ]]; then
  cold_launch_app "$CASE_DEADLINE" || result=$?
else
  background_and_resume_app 3 "$CASE_DEADLINE" || result=$?
fi
echo "TRACE $result $SECONDS"
'''
        functions = [
            'run_adb_command', 'dump_ui_hierarchy', 'tap_android_anr_wait_button_if_present',
            'wait_for_example_app_ui', 'wait_for_package_manager', 'launch_android_app',
            'ensure_android_device', 'restart_adb_server',
            'configure_server_routing', 'force_kill_app', 'cold_launch_app',
            'settle_after_ready', 'relaunch_android_app', 'background_and_resume_app',
        ]
        script = '\n'.join([HARNESS, budget_functions(), *(shell_function(n) for n in functions), fixtures])
        with tempfile.TemporaryDirectory() as directory:
            trace_file = pathlib.Path(directory) / 'operations.txt'
            env = {
                **os.environ, 'TRACE_FILE': str(trace_file), 'CASE_DEADLINE': str(deadline),
                'HOME_DURATION': str(home), 'START_DURATION': str(start),
                'UI_READY': str(int(ready)), 'FAIL_START': str(int(fail_start)), 'COLD': str(int(cold)),
                'FAIL_REVERSE': str(int(routing_device_state is not None)),
                'DEVICE_STATE': routing_device_state if routing_device_state is not None else 'device',
            }
            run = subprocess.run(['/bin/bash'], input=script, text=True, capture_output=True, env=env, timeout=10)
            self.assertEqual(run.returncode, 0, run.stderr)
            trace = next(line for line in run.stdout.splitlines() if line.startswith('TRACE '))
            result, elapsed = [int(value) for value in trace.split()[1:]]
            operations = trace_file.read_text().splitlines()
        if deadline:
            self.assertLessEqual(elapsed, deadline, operations)
            for operation in operations:
                if operation.startswith('CMD '):
                    _, began, cap, hard, _ = operation.split(' ', 4)
                    self.assertLessEqual(int(began) + int(cap), deadline, operation)
                    self.assertEqual(hard, '1', operation)
        self.assertNotIn('PREPARE', operations)
        return result, elapsed, operations

    def test_expiring_home_command_stops_before_sleep_or_relaunch(self):
        """A blocked HOME command gets only the final safe second and cannot start more work."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=2, home=20)
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 1)
        self.assertEqual(len(operations), 1)
        self.assertIn('KEYCODE_HOME', operations[0])

    def test_last_counter_second_starts_no_command(self):
        """With one second left on the whole-second counter, real time may already be at the deadline."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=1, home=20)
        self.assertNotEqual(result, 0)
        self.assertEqual((elapsed, operations), (0, []))

    def test_settle_sleep_is_capped_by_remaining_time(self):
        """A three-second lifecycle settle cannot consume more than the remaining safe second."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=2)
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 1)
        self.assertTrue(operations[-1].endswith('sleep 3'))
        self.assertFalse(any('am start' in line for line in operations))

    def test_relaunch_ui_wait_uses_the_same_deadline(self):
        """An absent UI cannot reset the recovery clock to the normal 180-second UI timeout."""
        result, elapsed, _ = self.run_lifecycle_case(deadline=8, ready=False)
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 7)

    def test_launch_retries_cannot_reset_deadline(self):
        """Primary activity and fallback launch attempts share the command budget."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=11, start=4, fail_start=True)
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 10)
        self.assertIn('monkey', operations[-1])

    def test_ready_relaunch_leaves_last_safe_second_for_activation_check(self):
        result, elapsed, operations = self.run_lifecycle_case(deadline=5)
        self.assertEqual((result, elapsed), (0, 3))
        self.assertFalse(any(line.endswith('sleep 2') for line in operations))

    def test_normal_lifecycle_path_is_preserved_with_sufficient_time(self):
        """Both ordinary and deadline-bound launches keep HOME, settle, routing, launch, and readiness."""
        for deadline in [0, 30]:
            with self.subTest(deadline=deadline):
                result, elapsed, operations = self.run_lifecycle_case(deadline=deadline)
                self.assertEqual((result, elapsed), (0, 5))
                for command in ['KEYCODE_HOME', 'reverse tcp:3192', 'am start', 'uiautomator dump']:
                    self.assertTrue(any(command in line for line in operations), command)

    def test_cold_launch_settle_respects_deadline(self):
        """Cold recovery cannot launch after its force-stop and settle consume the remaining time."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=2, cold=True)
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 1)
        self.assertFalse(any('am start' in line for line in operations))

    def test_failed_routing_with_unavailable_device_stops_at_deadline(self):
        """Device discovery after a failed reverse cannot start its own 60-second polling budget."""
        for state in ['offline', '']:
            with self.subTest(state=state):
                result, elapsed, operations = self.run_lifecycle_case(deadline=7, routing_device_state=state)
                self.assertNotEqual(result, 0)
                # Commands stop one counter-second early: SECONDS can lag real time by up to a second.
                self.assertEqual(elapsed, 6)
                self.assertTrue(any('get-state' in line for line in operations))
                self.assertFalse(any('am start' in line for line in operations))

    def test_daemon_restart_in_routing_recovery_keeps_deadline(self):
        """Device discovery can restart ADB without extending the original recovery budget."""
        result, elapsed, operations = self.run_lifecycle_case(
            deadline=8, routing_device_state='Unable to connect to adb daemon',
        )
        self.assertNotEqual(result, 0)
        self.assertEqual(elapsed, 7)
        for command in ['get-state', 'kill-server', 'start-server']:
            self.assertTrue(any(command in line for line in operations), command)
        self.assertFalse(any('am start' in line for line in operations))

    def test_available_device_preserves_routing_retry_behavior(self):
        """Failed reverse retries still check the device and continue the ordinary ready-app path."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=30, routing_device_state='device')
        self.assertEqual((result, elapsed), (0, 9))
        for command in ['get-state', 'devices', 'am start']:
            self.assertTrue(any(command in line for line in operations), command)

    def test_ordinary_relaunch_stops_when_routing_cannot_be_restored(self):
        """Without a recovery deadline the app may need the host server, so a routing failure must stop the relaunch."""
        result, _, operations = self.run_lifecycle_case(deadline=0, routing_device_state='device')
        self.assertNotEqual(result, 0)
        self.assertFalse(any('am start' in line for line in operations))

    def test_failed_launch_with_budget_left_cannot_enter_boot_preparation(self):
        """A quick launch failure retries readiness without entering an unrelated device-boot path."""
        result, elapsed, operations = self.run_lifecycle_case(deadline=30, fail_start=True)
        self.assertNotEqual(result, 0)
        self.assertLess(elapsed, 30)
        self.assertTrue(any('cmd package list packages' in line for line in operations))


if __name__ == '__main__':
    unittest.main()
