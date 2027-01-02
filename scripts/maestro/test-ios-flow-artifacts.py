import io
import zipfile
import os
import pathlib
import signal
import subprocess
import tempfile
import time
import unittest

RUNNER = pathlib.Path(__file__).with_name('run-ios-live-update.sh').read_text()
SELECT_SIMULATOR = pathlib.Path(__file__).with_name('select-ios-simulator.sh')
SIMULATOR_ID = '9A69A419-485F-4D52-958E-41462990C38C'


def runner_function(name):
    # Execute the checked-in function with fake device commands, without starting a simulator.
    start = RUNNER.index(f'{name}() {{\n')
    end = RUNNER.index('\n}\n', start) + 3
    return RUNNER[start:end]


# Fake xcrun for select-ios-simulator.sh: one iPhone 16e whose state lives in a file; boot flips it
# to Booting at once and then holds on like a slow runner's boot; a busy device refuses a second boot.
FAKE_SIMCTL = r'''#!/bin/sh
echo "$*" >> "$FAKE_SIMCTL_DIR/calls"
state="$(cat "$FAKE_SIMCTL_DIR/state")"
case "$*" in
  "simctl list devices"|"simctl list devices available")
    echo "== Devices =="
    echo "-- iOS 26.5 --"
    echo "    iPhone 16e (9A69A419-485F-4D52-958E-41462990C38C) ($state) "
    ;;
  "simctl list devicetypes") echo "iPhone 16e (com.apple.CoreSimulator.SimDeviceType.iPhone-16e)" ;;
  "simctl boot "*)
    if [ "$state" != Shutdown ]; then
      echo "Unable to boot device in current state: $state" >&2
      exit 149
    fi
    echo Booting > "$FAKE_SIMCTL_DIR/state"
    sleep "${FAKE_BOOT_SECONDS:-0}"
    echo Booted > "$FAKE_SIMCTL_DIR/state"
    ;;
  *) exit 2 ;;
esac
'''


FLOW_FIXTURE = r'''
MAESTRO_TEST_RETRIES=2
MAESTRO_TIMEOUT_SECONDS=10
IOS_MAESTRO_ENV=(env)
MAESTRO_WORKSPACE_CONFIG=fake-config
SIMULATOR_ID=fake-device
APP_ID=fake-app
XCTEST_RUNNER_LOG_DIR="$ARTIFACT_DIR/xctest-runner-logs"
run_with_timeout() {
  local report='' debug=''
  shift
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --output) report="$2"; shift ;;
      --debug-output) debug="$2"; shift ;;
    esac
    shift
  done
  mkdir -p "$debug"
  printf 'attempt %s\n' "$attempt" > "$debug/maestro.log"
  mkdir -p "$XCTEST_RUNNER_LOG_DIR"
  command sleep 0.05  # file times are coarse: write the runner log after the attempt's start marker
  printf 'runner attempt %s\n' "$attempt" > "$XCTEST_RUNNER_LOG_DIR/xctest_runner_2026-11-29_19093${attempt}.log"
  echo "output attempt $attempt"
  if [[ "$attempt" == 2 && "$TEST_END" == cancel* ]]; then
    if [[ "$TEST_END" == cancel-int ]]; then kill -INT "$$"; else kill -TERM "$$"; fi
    # A Maestro run that keeps going after the signal: the handler must not wait for it.
    if [[ "$TEST_END" == cancel-hang ]]; then command sleep 30; fi
    return 143
  fi
  printf '<testsuite name="attempt-%s"/>\n' "$attempt" > "$report"
  if [[ "$attempt" == 1 ]]; then
    printf 'failed hierarchy\n' > "$debug/commands.json"
    printf 'failed screenshot\n' > "$debug/failure.png"
    if [[ "$TEST_END" == *-timeout ]]; then echo "1/1 Flow Passed"; fi
    if [[ "$TEST_END" == pass-timeout ]]; then return 124; fi
    if [[ "$TEST_END" == guard-timeout ]]; then
      echo 'The update check succeeded (1 release offers), but nothing was applied or queued' >> "$debug/maestro.log"
      return 124
    fi
    return 7
  fi
  [[ "$TEST_END" == pass ]] || return 9
}
flow_has_retryable_failure() { return 0; }
run_cleanup_command() { :; }
reset_ios_maestro_driver() { :; }
boot_simulator() {
  # A cancellation during retry setup: the foreground command must not delay the stop.
  if [[ "$TEST_END" == cancel-boot ]]; then ( command sleep 0.2; kill -TERM "$$" ) & command sleep 3 >/dev/null 2>&1; fi
}
reinstall_example_app() { :; }
sleep() { :; }
'''


JOB_STATE = 'ACTIVE_FLOW_RESULTS_DIR=""\nMAESTRO_JOB_PID=""\nMAESTRO_JOB_LAUNCHING=0\nPENDING_STOP_SIGNAL=""\n'


class IOSFlowArtifactTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name)
        self.results = self.root / 'results'
        self.results.mkdir()
        self.artifacts = self.root / 'assets'
        self.artifacts.mkdir()

    def test_boot_only_leaves_xctest_startup_to_the_flow(self):
        self.check_bootstrap('normal')

    def test_live_boot_excludes_jobs_before_waiting(self):
        self.check_bootstrap('cold')

    def test_live_boot_accepts_selected_device_already_booted(self):
        self.check_bootstrap('selected')

    def test_live_boot_waits_for_selected_booting_device(self):
        self.check_bootstrap('booting')

    def test_live_boot_rejects_selected_shutdown_device(self):
        self.check_bootstrap('shutdown')

    def test_live_boot_rejects_another_booted_device(self):
        self.check_bootstrap('other')

    def test_live_boot_blocks_unresponsive_ui(self):
        self.check_bootstrap('ui-failure')

    def test_live_boot_rejects_unknown_appearance(self):
        self.check_bootstrap('ui-unknown')

    def test_live_boot_blocks_unresponsive_preferences(self):
        self.check_bootstrap('preferences-failure')

    def test_boot_and_readiness_probes_share_one_deadline(self):
        self.check_bootstrap('shared-deadline')

    def check_bootstrap(self, mode):
        booted = SIMULATOR_ID if mode != 'other' else '11111111-2222-3333-4444-555555555555'
        state_name = {'booting': 'Booting', 'shutdown': 'Shutdown'}.get(mode, 'Booted')
        tools = self.root / '.maestro' / 'bin'
        tools.mkdir(parents=True)
        (tools / 'bash').symlink_to('/bin/bash')
        for name, body in {
            'xcrun': f"""echo "$*" >> "$HOME/calls"
case "{mode}:$2" in
  selected:boot|other:boot|booting:boot|shutdown:boot) exit 19 ;;
  ui-failure:ui|preferences-failure:spawn) exit 17 ;;
  # Each stage fits in two seconds, but together they exceed the budget.
  shared-deadline:bootstatus) sleep 0.7 ;;
  shared-deadline:ui) sleep 1.5; touch "$HOME/ui-complete"; echo light ;;
  ui-unknown:ui) echo unknown ;;
  selected:ui) echo dark ;;
  *:ui) echo light ;;
esac
if [ "$*" = "simctl list devices -j" ]; then
  echo '{{"devices":{{"iOS":[{{"udid":"{booted}","state":"{state_name}"}}]}}}}'
fi
if [ "$*" = "simctl list devices available" ]; then
  echo "-- iOS 18.5 --"
  echo "    iPhone SE (3rd generation) ({SIMULATOR_ID}) (Shutdown)"
  echo "-- iOS 26.2 --"
  echo "    iPhone 16e (11111111-2222-3333-4444-555555555555) (Shutdown)"
fi""",
            'maestro': 'touch "$HOME/driver"; exit 1',
        }.items():
            tool = tools / name
            tool.write_text(f'#!/bin/sh\n{body}\n')
            tool.chmod(0o755)
        env = {'PATH': f'{tools}:{os.environ["PATH"]}', 'HOME': str(self.root),
               'CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR': str(self.root / 'state'),
               'CAPGO_MAESTRO_IOS_KEEP_DAEMONS': '1' if mode == 'normal' else '0', 'CAPGO_MAESTRO_IOS_PREWARM_DRIVER': '0'}
        if mode == 'shared-deadline':
            env['CAPGO_MAESTRO_IOS_BOOTSTRAP_BOOT_SECONDS'] = '2'
        if mode != 'normal':
            env['CAPGO_MAESTRO_IOS_CHECK_UI'] = '1'
        script = pathlib.Path(__file__).with_name('ios-ci-bootstrap.sh')
        for command in ('start', 'maestro-ready', 'wait'):
            result = subprocess.run(['bash', str(script), command], env=env,
                                    capture_output=True, text=True, timeout=10)
            if command == 'wait' and mode in ('other', 'shutdown', 'ui-failure', 'ui-unknown',
                                               'preferences-failure', 'shared-deadline'):
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual((self.root / 'state' / 'status').read_text().strip(), 'failed:simulator boot')
                calls = (self.root / 'calls').read_text()
                if mode in ('other', 'shutdown'):
                    self.assertNotIn('simctl bootstatus', calls)
                elif mode == 'preferences-failure':
                    self.assertIn(f'simctl spawn {SIMULATOR_ID} defaults domains', calls)
                    self.assertNotIn('simctl ui', calls)
                else:
                    self.assertIn(f'simctl ui {SIMULATOR_ID} appearance', calls)
                if mode == 'shared-deadline':
                    self.assertIn('Timed out after 2s: bash', result.stdout)
                    self.assertFalse((self.root / 'ui-complete').exists())
                self.assertFalse((self.root / 'driver').exists())
                return
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertNotIn('bootout', calls)
        boots = [line for line in calls.splitlines() if line.startswith('simctl boot')]
        if mode == 'normal':
            self.assertNotIn('simctl ui', calls)
            self.assertEqual(boots, [f'simctl bootstatus {SIMULATOR_ID} -b'])
        else:
            probe = f'simctl spawn {SIMULATOR_ID} defaults domains'
            self.assertLess(calls.index('simctl bootstatus'), calls.index(probe))
            self.assertLess(calls.index(probe), calls.index(f'simctl ui {SIMULATOR_ID} appearance'))
            boot, ready = boots
            self.assertTrue(boot.startswith(f'simctl boot {SIMULATOR_ID} '))
            expected_jobs = (
                'healthd', 'healthappd', 'healthrecordsd', 'fitnessintelligenced', 'fitnesscoachingd',
                'finhealthd', 'apsd', 'icloudmailagent', 'photoanalysisd', 'mediaanalysisd', 'suggestd',
                'spotlightknowledged', 'spotlightknowledged.updater', 'knowledgeconstructiond',
                'siriknowledged', 'triald', 'parsecd',
            )
            self.assertCountEqual(boot.split()[3:], [f'--disabledJob=com.apple.{job}' for job in expected_jobs])
            self.assertEqual(ready, f'simctl bootstatus {SIMULATOR_ID}')
        self.assertIn('deferring Maestro startup', result.stdout)
        self.assertEqual((self.root / 'state' / 'simulator-id').read_text().strip(), SIMULATOR_ID)
        self.assertFalse((self.root / 'driver').exists())
        for status, expected in [('ok', SIMULATOR_ID), ('failed:simulator boot', '')]:
            (self.root / 'state' / 'status').write_text(status)
            result = subprocess.run(['bash', str(script), 'wait-boot-id'], env=env,
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode == 0, bool(expected), result.stderr)
            self.assertEqual(result.stdout.strip(), expected)

    def test_server_precedes_boot_wait_and_failed_boot_blocks_scenario(self):
        helper = self.root / 'scripts/maestro/ios-ci-bootstrap.sh'
        helper.parent.mkdir(parents=True)
        helper.write_text("""#!/bin/bash
[[ "$1" == wait-boot-id && -f "$RESULTS_DIR/server" ]] || exit 2
[[ "$TEST_END" == pass ]] || exit 7
echo selected-device
""")
        helper.chmod(0o755)
        script = f'''ROOT_DIR="{self.root}"
WAIT_FOR_BOOT=1
start_fake_server() {{ touch "$RESULTS_DIR/server"; }}
run_selected_scenarios() {{ echo "$SIMULATOR_ID:$CAPGO_MAESTRO_IOS_DRIVER_PENDING"; }}
''' + RUNNER[RUNNER.rindex('\nstart_fake_server\n'):]
        result = self.run_shell(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'selected-device:1')
        result = self.run_shell(script, 'fail')
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertEqual(result.stdout, '')

    def test_edge_launch_waits_for_bootstrap_and_propagates_timeout(self):
        for boot, expected in [(1, 1), (0, 124)]:
            result = self.run_shell(
                FLOW_FIXTURE + runner_function('launch_example_app') + r'''
await_ios_bootstrap_driver() { return "$TEST_END"; }
xcrun() { echo unbounded >&2; }
run_driver_with_timeout() { echo "$1 $2 ${@: -2}" >&2; return 124; }
launch_example_app
''', ending=str(boot))
            self.assertEqual(result.returncode, expected, result.stderr)
            self.assertEqual(result.stderr.strip(), '' if boot else '90 bash fake-device fake-app')

    def test_edge_install_propagates_simctl_failure(self):
        result = self.run_shell(FLOW_FIXTURE + runner_function('reinstall_example_app') + r'''
APP_PATH="$RESULTS_DIR"
ASSUME_CLEAN_INSTALL=1
xcrun() { return 19; }
reinstall_example_app || exit $?
echo unexpected
''')
        self.assertEqual(result.returncode, 19, result.stdout)
        self.assertNotIn('Installed iOS app', result.stdout)

    def test_deferred_drop_stays_active_until_maestro_observes_builtin(self):
        result = self.run_shell(FLOW_FIXTURE + runner_function('run_edge_case_once') + r'''
ROOT_DIR=/fake
HOST_SERVER_URL=http://localhost
ASSERT_SOURCE_BUILTIN=builtin
ASSERT_SOURCE_DOWNLOADED=downloaded
CAPGO_MAESTRO_SUMMARY_WAIT_MS=100
IOS_DRIVER_USED_BY_FLOW=0
edge_case_app_scenario() { echo edge-deferred; }
load_scenario_config() { printf 'builtin\t1\t2\n'; }
control_server() { :; }
apply_edge_case_fault() { echo drop; }
reinstall_example_app() { :; }
launch_example_app() { :; }
wait_for_edge_case_fault_hit() { echo dropped; }
assert_edge_case_failure_contained() { :; }
set_server_fault() { echo premature-clear; }
edge_summary_pattern() { echo summary; }
regex_escape_for_maestro() { echo "$1"; }
run_flow() { echo "$*" | grep -q 'BUILTIN_PATTERN=summaryNext bundle version: none' && echo flow; }
assert_edge_case_recovered() { echo recovered; }
run_edge_case_once edge-network-drop || exit $?
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ['drop', 'dropped', 'flow', 'recovered'])

    def test_edge_install_failure_stops_before_launch(self):
        result = self.run_shell(
            FLOW_FIXTURE + runner_function('reinstall_example_app') + runner_function('run_edge_case_once') + r'''
APP_PATH="$RESULTS_DIR"
ASSUME_CLEAN_INSTALL=1
edge_case_app_scenario() { echo edge-deferred; }
load_scenario_config() { printf 'builtin\t1\t2\n'; }
control_server() { :; }
apply_edge_case_fault() { :; }
xcrun() { echo "$*" >> "$RESULTS_DIR/calls"; return 19; }
launch_example_app() { echo launch >> "$RESULTS_DIR/calls"; return 1; }
run_edge_case_once edge-network-drop || exit $?
''')
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual((self.results / 'calls').read_text().splitlines(),
                         [f'simctl install fake-device {self.results}'])
        self.assertNotIn('Installed iOS app', result.stdout)

    def test_edge_launch_requires_registration_and_never_relaunches(self):
        tool = self.root / 'xcrun'
        tool.write_text('''#!/bin/sh
echo "$*" >> "$RESULTS_DIR/calls"
case "$2" in
  get_app_container)
    if [ ! -f "$RESULTS_DIR/lookup" ]; then touch "$RESULTS_DIR/lookup"; exit 1; fi
    echo "$RESULTS_DIR" ;;
  launch) exit "$TEST_END" ;;
  *) exit 20 ;;
esac
''')
        tool.chmod(0o755)
        (self.results / 'Info.plist').touch()
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        for status in (0, 7):
            (self.results / 'calls').write_text('')
            (self.results / 'lookup').unlink(missing_ok=True)
            result = self.run_shell(FLOW_FIXTURE + helper + runner_function('launch_example_app') + r'''
export PATH="$(dirname "$RESULTS_DIR"):$PATH"
await_ios_bootstrap_driver() { :; }
launch_example_app || exit $?
''', ending=str(status))
            self.assertEqual(result.returncode, status, result.stderr)
            self.assertEqual((self.results / 'calls').read_text().splitlines(), [
                'simctl get_app_container fake-device fake-app app',
                'simctl get_app_container fake-device fake-app app',
                'simctl launch fake-device fake-app',
            ])

    def run_driver_helper(self, command):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        return self.run_shell(helper + '\nrun_driver_with_timeout ' + command)

    def test_signalled_child_cannot_leave_a_nested_launch(self):
        result = self.run_driver_helper("""5 bash -c '(sleep 1; echo late-launch) & echo starting; kill -KILL "$$"'""")
        self.assertEqual(result.returncode, 128 + signal.SIGKILL, result.stderr)
        self.assertEqual(result.stdout.strip(), 'starting')
        self.assertNotIn('Timed out', result.stderr)

    def test_child_signal_exit_status(self):
        for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGKILL):
            with self.subTest(signal=sig):
                result = self.run_driver_helper(f"""5 bash -c 'kill -{sig.name[3:]} "$$"'""")
                self.assertEqual(result.returncode, 128 + sig, result.stderr)
        self.assertEqual(self.run_driver_helper("5 bash -c 'exit 7'").returncode, 7)

    def test_live_interrupt_stops_nested_launch(self):
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            with self.subTest(signal=sig):
                result = self.run_driver_helper(
                    f"""5 bash -c '(sleep 1; echo late-launch) & echo starting; kill -{sig.name[3:]} "$PPID"; wait'"""
                )
                self.assertEqual(result.returncode, 128 + sig, result.stderr)
                self.assertEqual(result.stdout.strip(), 'starting')

    def test_live_timeout_stops_nested_launch(self):
        # A surviving child keeps the output pipe open and emits a late launch marker.
        result = self.run_driver_helper("""1 bash -c '(echo starting; sleep 3; echo late-launch) & wait'
""")
        self.assertEqual(result.returncode, 124, result.stderr)
        self.assertEqual(result.stdout.strip(), 'starting')

    def test_prebuilt_live_driver(self):
        runner = 'maestro-driver-iosUITests-Runner'
        lib = self.root / '.maestro/lib'
        lib.mkdir(parents=True)
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w') as bundle:
            bundle.writestr(f'{runner}.app/Info.plist', 'fixture')
        with zipfile.ZipFile(lib / 'maestro-ios-driver.jar', 'w') as jar:
            jar.writestr(f'driver-iPhoneSimulator/Debug-iphonesimulator/{runner}.zip', archive.getvalue())
        for name, body in {
            'nc': 'exit "$FREE"',
            'curl': 'echo "$*" >> "$HOME/calls"',
            'xcrun': '''echo "$* port=${SIMCTL_CHILD_PORT:-}" >> "$HOME/calls"
case "$2" in
  install) test -f "$4/Info.plist" ;;
  get_app_container)
    if [ ! -f "$HOME/registered" ]; then touch "$HOME/registered"; exit 2; fi
    echo "$HOME/prepared/maestro-driver-iosUITests-Runner.app" ;;
  launch) test -f "$HOME/registered" || exit 8; exit "$LAUNCH" ;;
  *) exit 9 ;;
esac''',
        }.items():
            tool = self.root / name
            tool.write_text('#!/bin/sh\n' + body + '\n')
            tool.chmod(0o755)
        script = pathlib.Path(__file__).with_name('start-ios-live-driver.sh')
        calls = self.root / 'calls'
        prepared = self.root / 'prepared'
        prepared.mkdir()
        subprocess.run(['bash', str(script), '--extract', str(prepared)],
                       env={'HOME': str(self.root), 'PATH': f'{self.root}:/usr/bin:/bin'},
                       check=True, timeout=5)
        self.assertFalse(calls.exists())
        # Launch must use the already extracted app.
        (lib / 'maestro-ios-driver.jar').unlink()
        for free, launch, expected in [('0', '0', 1), ('1', '7', 7), ('1', '0', 0)]:
            work = self.root / f'work-{free}-{launch}'
            work.mkdir()
            calls.write_text('')
            (self.root / 'registered').unlink(missing_ok=True)
            result = subprocess.run(['bash', str(script), 'selected', str(work), str(prepared)],
                                    env={'HOME': str(self.root), 'PATH': f'{self.root}:/usr/bin:/bin',
                                         'FREE': free, 'LAUNCH': launch},
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, expected, result.stderr)
            log = calls.read_text()
            if free == '0':
                self.assertEqual(log, '')
                continue
            self.assertIn(f'simctl install selected {prepared}/{runner}.app', log)
            lookup = 'simctl get_app_container selected dev.mobile.maestro-driver-iosUITests.xctrunner app'
            self.assertEqual(log.count(lookup), 2)
            self.assertLess(log.rindex(lookup), log.index('simctl launch selected'))
            self.assertEqual(log.count('simctl launch selected dev.mobile.maestro-driver-iosUITests.xctrunner port=7001'), 1)
            self.assertEqual('http://127.0.0.1:7001/status' in log, expected == 0)

    def run_shell(self, script, ending='pass'):
        return subprocess.run(
            ['bash', '-c', 'set -euo pipefail\n' + script],
            env={**os.environ, 'RESULTS_DIR': str(self.results),
                 'ARTIFACT_DIR': str(self.artifacts), 'TEST_END': ending},
            capture_output=True, text=True, timeout=10,
        )

    def test_driver_startup_uses_shorter_deadline(self):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        result = self.run_shell(helper + r'''
exec_ios_supervisor() { echo "$1"; }
MAESTRO_DRIVER_STARTUP_TIMEOUT=90000
run_ios_driver_startup 10 bash
run_ios_driver_startup 420 bash
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ['10', '90'])

    def test_parent_only_cancellation_stops_startup_before_cleanup(self):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            with self.subTest(signal=sig):
                result = self.run_shell(helper + r'''
MAESTRO_DRIVER_STARTUP_TIMEOUT=5000
trap 'echo cleanup' EXIT
run_ios_driver_startup 5 bash -c 'echo installing; kill -"$1" "$2"; sleep 1; echo late-launch' _ SIGNAL "$$"
echo unexpected
'''.replace('SIGNAL', sig.name[3:]))
                self.assertEqual(result.returncode, 128 + sig, result.stderr)
                self.assertEqual(result.stdout.splitlines(), ['installing', 'cleanup'])

    def test_live_driver_exhausting_flow_budget_cannot_start_a_second_attempt(self):
        result = self.run_shell(
            FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
            + r"""
ROOT_DIR=/fixture
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_MAESTRO_BIN_DIR=/private-bin
MAESTRO_DRIVER_STARTUP_TIMEOUT=9000
run_ios_driver_startup() {
  echo "$1 $2 $4 $5 $6"
  SECONDS=$((SECONDS + MAESTRO_TIMEOUT_SECONDS))
}
run_flow live fake-flow
"""
        )
        self.assertEqual(result.returncode, 124, result.stderr)
        self.assertEqual(result.stdout.strip(), '10 bash fake-device /private-bin /prepared')
        self.assertEqual(list(self.results.rglob('attempt-*')), [])

    def test_hosted_edge_starts_driver_once_before_app_and_charges_recovery(self):
        script = (
            FLOW_FIXTURE + pathlib.Path(__file__).with_name('maestro-cli-pass.sh').read_text()
            + runner_function('report_maestro_startup') + runner_function('report_xctest_runner_startup')
            + runner_function('keep_xctest_runner_logs') + JOB_STATE
            + runner_function('wait_until_stopped') + runner_function('kill_process_tree') + runner_function('stop_flow_on_signal')
            + runner_function('track_maestro_job') + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
            + runner_function('reset_ios_maestro_driver')
            + runner_function('run_edge_case_once') + r'''
ROOT_DIR=/fake
HOST_SERVER_URL=http://localhost
ASSERT_SOURCE_BUILTIN=builtin
ASSERT_SOURCE_DOWNLOADED=downloaded
CAPGO_MAESTRO_SUMMARY_WAIT_MS=100
IOS_DRIVER_USED_BY_FLOW=0
edge_case_app_scenario() { echo edge-direct; }
load_scenario_config() { printf 'builtin\t1\t2\n'; }
control_server() { :; }
apply_edge_case_fault() { :; }
launch_example_app() { echo launch; }
wait_for_edge_case_fault_hit() { :; }
assert_edge_case_failure_contained() { :; }
assert_edge_case_recovered() { :; }
edge_summary_pattern() { echo summary; }
regex_escape_for_maestro() { echo pattern; }
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_MAESTRO_BIN_DIR=/private-bin
IOS_LIVE_DRIVER_READY=0
terminate_maestro_xcodebuild() { echo reset; }
unset SECONDS
SECONDS=0
run_ios_driver_startup() {
  echo "driver $1"
  if [[ "$TEST_END" == fail ]]; then return 7; fi
  if [[ "$TEST_END" == expire ]]; then SECONDS=10; else SECONDS=$((SECONDS + 3)); fi
}
run_with_timeout() { echo "recovery $1"; }
run_edge_case_once edge-direct-network-drop || exit $?
run_edge_case_once edge-direct-network-drop || exit $?
echo "original $MAESTRO_TIMEOUT_SECONDS"
''')
        for ending, status, expected in [('pass', 0, ['driver 10', 'launch', 'recovery 7',
                                                     'reset', 'driver 10', 'launch', 'recovery 7', 'original 10']),
                                         ('fail', 7, ['driver 10']), ('expire', 124, ['driver 10'])]:
            result = self.run_shell(script, ending=ending)
            self.assertEqual(result.returncode, status, result.stderr)
            events = [line for line in result.stdout.splitlines()
                      if line.startswith(('reset', 'driver ', 'launch', 'recovery ', 'original '))]
            self.assertEqual(events, expected)

    def test_driver_reuse_and_reset_preserve_each_flow_budget(self):
        result = self.run_shell(
            FLOW_FIXTURE + pathlib.Path(__file__).with_name('maestro-cli-pass.sh').read_text()
            + runner_function('report_maestro_startup') + runner_function('report_xctest_runner_startup')
            + runner_function('keep_xctest_runner_logs') + JOB_STATE
            + runner_function('wait_until_stopped') + runner_function('kill_process_tree') + runner_function('stop_flow_on_signal')
            + runner_function('track_maestro_job') + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
            + runner_function('reset_ios_maestro_driver')
            + r"""
ROOT_DIR=/fixture
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_MAESTRO_BIN_DIR=/private-bin
MAESTRO_DRIVER_STARTUP_TIMEOUT=9000
unset SECONDS
SECONDS=0
terminate_maestro_xcodebuild() { :; }
run_ios_driver_startup() {
  echo starting
  SECONDS=$((SECONDS + 3))
}
run_with_timeout() {
  echo "budget $1 $3"
  [[ "$attempt" == 2 ]]
}
run_flow live fake-flow
run_flow live fake-flow
echo "original $MAESTRO_TIMEOUT_SECONDS ${#IOS_MAESTRO_ENV[@]}"
"""
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.count('starting\n'), 3)
        self.assertEqual(result.stdout.count('budget 10 USE_XCODE_TEST_RUNNER=1'), 1)
        self.assertEqual(result.stdout.count('budget 7 USE_XCODE_TEST_RUNNER=1'), 3)
        self.assertIn('original 10 1', result.stdout)

    def run_flow(self, ending='pass', count=1):
        return self.run_shell(
            FLOW_FIXTURE + pathlib.Path(__file__).with_name('maestro-cli-pass.sh').read_text()
            + runner_function('report_maestro_startup') + runner_function('report_xctest_runner_startup')
            + runner_function('keep_xctest_runner_logs') + JOB_STATE
            + runner_function('wait_until_stopped') + runner_function('kill_process_tree') + runner_function('stop_flow_on_signal')
            + runner_function('track_maestro_job') + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
            + '\nrun_flow legacy-true-first-release fake-flow\n' * count,
            ending,
        )

    def runner_logs(self):
        return sorted(
            (path.parent.parent.name.split('.')[0], path.read_text())
            for path in self.results.rglob('xctest_runner_*.log')
        )

    def assert_failed_evidence(self, count=1):
        screenshots = list(self.results.rglob('failure.png'))
        self.assertEqual(len(screenshots), count)
        for screenshot in screenshots:
            debug = screenshot.parent
            self.assertEqual(screenshot.read_text(), 'failed screenshot\n')
            self.assertEqual((debug / 'commands.json').read_text(), 'failed hierarchy\n')
            self.assertIn('attempt-1', (debug.parent / 'junit.xml').read_text())
            self.assertEqual((debug.parent / 'console.log').read_text(), 'output attempt 1\n')

    def test_pass_summary_survives_teardown_timeout(self):
        result = self.run_flow('pass-timeout')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('CLI teardown exceeded', result.stderr)
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 1)

    def test_guard_rejection_survives_teardown_timeout(self):
        result = self.run_flow('guard-timeout')
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn('Startup guard failed', result.stderr)
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 1)

    def test_successful_retry_keeps_first_failure(self):
        result = self.run_flow()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_failed_evidence()
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 2)
        self.assertEqual(self.runner_logs(), [('attempt-1', 'runner attempt 1\n'), ('attempt-2', 'runner attempt 2\n')])

    def keep_runner_logs(self, marker, debug):
        return self.run_shell(
            f'XCTEST_RUNNER_LOG_DIR="{self.artifacts}"\n'
            + runner_function('report_xctest_runner_startup') + runner_function('keep_xctest_runner_logs')
            + f'keep_xctest_runner_logs "{marker}" "{debug}"\n'
        )

    def test_reused_driver_log_is_kept_when_the_attempt_started_no_driver(self):
        # A warmed driver started before the attempt, and stayed idle: its log is older than the marker.
        (self.artifacts / 'xctest_runner_2026-11-29_190000.log').write_text('older driver\n')
        (self.artifacts / 'xctest_runner_2026-11-29_190931.log').write_text('warmed driver\n')
        time.sleep(0.05)
        marker = self.results / '.maestro-started'
        marker.write_text('')
        debug = self.results / 'debug'
        result = self.keep_runner_logs(marker, debug)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(sorted(path.name for path in debug.iterdir()), ['xctest_runner_2026-11-29_190931.log'])

    def test_unreadable_runner_log_subdirectory_does_not_fail_the_flow(self):
        if os.geteuid() == 0:
            self.skipTest('root reads every directory')
        (self.artifacts / 'xctest_runner_2026-11-29_190931.log').write_text('warmed driver\n')
        locked = self.artifacts / 'locked'
        locked.mkdir()
        locked.chmod(0)
        self.addCleanup(locked.chmod, 0o700)
        time.sleep(0.05)
        marker = self.results / '.maestro-started'
        marker.write_text('')
        debug = self.results / 'debug'
        result = self.keep_runner_logs(marker, debug)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(sorted(path.name for path in debug.iterdir()), ['xctest_runner_2026-11-29_190931.log'])

    def test_only_logs_written_during_the_attempt_are_kept_when_it_started_a_driver(self):
        (self.artifacts / 'xctest_runner_2026-11-29_190000.log').write_text('earlier driver\n')
        marker = self.results / '.maestro-started'
        time.sleep(0.05)
        marker.write_text('')
        time.sleep(0.05)
        (self.artifacts / 'xctest_runner_2026-11-29_190931.log').write_text('new driver\n')
        debug = self.results / 'debug'
        result = self.keep_runner_logs(marker, debug)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(sorted(path.name for path in debug.iterdir()), ['xctest_runner_2026-11-29_190931.log'])

    def test_xctest_runner_report_shows_where_the_driver_stopped(self):
        log = self.root / 'xctest_runner_2026-11-29_190932.log'
        log.write_text(
            '2026-11-29 19:09:51.686372-0800 maestro-driver-iosUITests-Runner[1:2] [Default] Running tests...\n'
            "Test Suite 'Selected tests' started at 2026-11-29 19:10:44.947.\n"
            '2026-11-29 19:10:46.214733-0800 maestro-driver-iosUITests-Runner[1:3] [FlyingFox] starting server 127.0.0.1:7001\n'
        )
        result = self.run_shell(runner_function('report_xctest_runner_startup') + f'report_xctest_runner_startup "{log}"\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            result.stdout,
            f'Maestro iOS driver ({log.name}): runner launched 19s, test suite started 72s, driver server started 74s\n',
        )
        log.write_text('2026-11-29 19:09:51.686372-0800 maestro-driver-iosUITests-Runner[1:2] [Default] Running tests...\n')
        stopped = self.run_shell(runner_function('report_xctest_runner_startup') + f'report_xctest_runner_startup "{log}"\n')
        self.assertEqual(
            stopped.stdout,
            f'Maestro iOS driver ({log.name}): runner launched 19s, test suite started not seen\n',
        )

    def test_xctest_runner_report_reads_the_prefixed_ci_runner_line(self):
        log = self.root / 'xctest_runner_2026-11-29_202238.log'
        log.write_text(
            '--- xcodebuild: WARNING:2026-11-29 20:23:51.727326+0000 maestro-driver-iosUITests-Runner[9480:33811]'
            ' [Default] Running tests...\n'
            "Test Suite 'Selected tests' started at 2026-11-29 20:24:07.013.\n"
            '2026-11-29 20:24:35.567752+0000 maestro-driver-iosUITests-Runner[9480:34600] [FlyingFox] starting server'
            ' 127.0.0.1:7001\n'
        )
        result = self.run_shell(runner_function('report_xctest_runner_startup') + f'report_xctest_runner_startup "{log}"\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            result.stdout,
            f'Maestro iOS driver ({log.name}): runner launched 73s, test suite started 89s, driver server started 117s\n',
        )

    def select_simulator(self, state='Shutdown', **env):
        fake_bin = self.root / 'fake-bin'
        fake_bin.mkdir(exist_ok=True)
        (fake_bin / 'xcrun').write_text(FAKE_SIMCTL)
        (fake_bin / 'xcrun').chmod(0o755)
        (self.root / 'state').write_text(state + '\n')
        (self.root / 'calls').write_text('')
        clean = {k: v for k, v in os.environ.items() if k not in ('GITHUB_ACTIONS', 'CAPGO_MAESTRO_IOS_SKIP_BOOT', 'CAPGO_MAESTRO_IOS_EARLY_BOOT')}
        started = time.monotonic()
        # Same shape as the workflow step: command substitution, then the workflow's own boot.
        result = subprocess.run(
            ['bash', '-c', f'set -euo pipefail\nid="$("{SELECT_SIMULATOR}")"\nprintf "%s\\n" "$id"\n'
             'xcrun simctl boot "$id" >/dev/null 2>&1 || true\n'],
            env={**clean, 'PATH': f'{fake_bin}:{os.environ["PATH"]}', 'FAKE_SIMCTL_DIR': str(self.root),
                 'RUNNER_TEMP': str(self.root), **env},
            capture_output=True, text=True, timeout=30,
        )
        return result, time.monotonic() - started, (self.root / 'calls').read_text().splitlines()

    def test_select_simulator_only_prints_the_id_outside_ci(self):
        result, _, calls = self.select_simulator(CAPGO_MAESTRO_IOS_SKIP_BOOT='1')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, SIMULATOR_ID + '\n')
        self.assertEqual(calls, ['simctl list devices available', f'simctl boot {SIMULATOR_ID}'])

    def test_select_simulator_leaves_a_booted_device_alone(self):
        result, _, calls = self.select_simulator('Booted', GITHUB_ACTIONS='true', CAPGO_MAESTRO_IOS_SKIP_BOOT='1')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, SIMULATOR_ID + '\n')
        self.assertEqual(calls.count(f'simctl boot {SIMULATOR_ID}'), 1, calls)

    def test_keep_xctest_runner_logs_copies_only_logs_after_the_marker(self):
        logs = self.root / 'runner-logs'
        logs.mkdir()
        old = logs / 'xctest_runner_2026-11-29_080000.log'
        old.write_text('old\n')
        os.utime(old, (1, 1))
        result = self.run_shell(
            f'XCTEST_RUNNER_LOG_DIR="{logs}"\n' + runner_function('report_xctest_runner_startup')
            + runner_function('keep_xctest_runner_logs') + f'''
touch "{self.root}/marker"
printf 'new\\n' > "{logs}/xctest_runner_2026-11-29_190932.log"
touch -d '+5 seconds' "{logs}/xctest_runner_2026-11-29_190932.log" 2>/dev/null || touch -A 05 "{logs}/xctest_runner_2026-11-29_190932.log"
keep_xctest_runner_logs "{self.root}/marker" "{self.root}/debug"
keep_xctest_runner_logs "{self.root}/missing-marker" "{self.root}/debug-missing"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(sorted(p.name for p in (self.root / 'debug').iterdir()), ['xctest_runner_2026-11-29_190932.log'])
        self.assertFalse((self.root / 'debug-missing').exists())

    def test_cancelled_retry_keeps_first_failure_and_partial_log(self):
        result = self.run_flow('cancel')
        self.assertEqual(result.returncode, -signal.SIGTERM, result.stderr)
        self.assert_failed_evidence()
        logs = sorted(path.read_text() for path in self.results.rglob('maestro.log'))
        self.assertEqual(logs, ['attempt 1\n', 'attempt 2\n'])
        # The cancelled attempt keeps its driver log too.
        self.assertEqual(self.runner_logs(), [('attempt-1', 'runner attempt 1\n'), ('attempt-2', 'runner attempt 2\n')])

    def test_interrupted_retry_keeps_the_active_attempts_runner_log(self):
        result = self.run_flow('cancel-int')
        self.assertEqual(result.returncode, -signal.SIGINT, result.stderr)
        self.assertEqual(self.runner_logs(), [('attempt-1', 'runner attempt 1\n'), ('attempt-2', 'runner attempt 2\n')])

    def test_cancel_keeps_runner_log_while_maestro_still_runs(self):
        started = time.monotonic()
        result = self.run_flow('cancel-hang')
        self.assertEqual(result.returncode, -signal.SIGTERM, result.stderr)
        self.assertLess(time.monotonic() - started, 8, 'the handler waited for Maestro to exit')
        self.assertEqual(self.runner_logs(), [('attempt-1', 'runner attempt 1\n'), ('attempt-2', 'runner attempt 2\n')])

    def test_cancel_during_retry_setup_does_not_wait_for_the_foreground_command(self):
        # The flow's signal handlers cover only the Maestro attempt: during retry setup, TERM ends the
        # script at once instead of after the foreground boot command (3 s here) finishes.
        started = time.monotonic()
        result = self.run_flow('cancel-boot')
        self.assertEqual(result.returncode, -signal.SIGTERM, result.stderr)
        self.assertLess(time.monotonic() - started, 2.5, 'the stop waited for the foreground command')
        self.assert_failed_evidence()

    def test_signal_before_the_maestro_pid_is_recorded_still_stops_the_job(self):
        pid_file = self.root / 'job.pid'
        result = self.run_shell(
            JOB_STATE + runner_function('keep_xctest_runner_logs') + runner_function('wait_until_stopped') + runner_function('kill_process_tree')
            + runner_function('stop_flow_on_signal') + runner_function('track_maestro_job') + f'''
trap 'stop_flow_on_signal TERM' TERM
MAESTRO_JOB_LAUNCHING=1
command sleep 30 >/dev/null 2>&1 &
echo "$!" > "{pid_file}"
# The signal lands after the launch, before its PID is recorded.
kill -TERM "$$"
track_maestro_job "$!"
echo "not stopped"
''')
        self.assertEqual(result.returncode, -signal.SIGTERM, result.stdout + result.stderr)
        self.assertNotIn('not stopped', result.stdout)
        pid = int(pid_file.read_text())
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                break
            time.sleep(0.05)
        else:
            os.kill(pid, signal.SIGKILL)
            self.fail('the Maestro job kept running')

    def test_kill_process_tree_lists_children_only_of_a_frozen_process(self, delayed_stop=False):
        states_file = self.root / 'states'
        # A kill whose STOP takes effect only 300 ms later (built outside the f-string: no backslash in
        # its expression before Python 3.12).
        late_stop = (
            'kill() { if [[ "$1" == -STOP ]]; then ( command sleep 0.3; builtin kill -STOP "$2" ) & return 0; fi; '
            'builtin kill "$@"; }'
        ) if delayed_stop else ''
        result = self.run_shell(runner_function('wait_until_stopped') + runner_function('kill_process_tree') + f'''
# Records each listed process's state: a process that still runs could start a child the listing misses.
{late_stop}
pgrep() {{ ps -o stat= -p "$2" >> "{states_file}"; command pgrep "$@"; }}
bash -c 'command sleep 30 >/dev/null 2>&1 & wait' >/dev/null 2>&1 &
launcher="$!"
while ! command pgrep -P "$launcher" >/dev/null; do command sleep 0.05; done
child="$(command pgrep -P "$launcher")"
kill_process_tree "$launcher"
for pid in "$launcher" "$child"; do
  for _ in $(seq 100); do kill -0 "$pid" 2>/dev/null || break; command sleep 0.05; done
  if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; echo "survived $pid"; fi
done
''')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn('survived', result.stdout)
        states = [line.strip() for line in states_file.read_text().splitlines() if line.strip()]
        self.assertEqual(len(states), 2, states)
        for state in states:
            self.assertTrue(state.startswith('T'), states)

    def test_kill_process_tree_waits_for_a_stop_that_takes_effect_late(self):
        # kill returns before the stop takes effect: the listing still waits until the process is stopped.
        self.test_kill_process_tree_lists_children_only_of_a_frozen_process(delayed_stop=True)

    def test_exhausted_retries_keep_failure_status_and_reports(self):
        result = self.run_flow('fail')
        self.assertEqual(result.returncode, 9, result.stderr)
        self.assert_failed_evidence()
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 2)

    def test_outer_retry_of_same_label_keeps_all_attempts(self):
        result = self.run_flow(count=2)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_failed_evidence(count=2)
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 4)

    def test_server_log_is_available_before_cleanup(self):
        result = self.run_shell(r'''
ensure_server_port_available() { :; }
start_fake_capgo_server() { echo 'server event' > "$1"; SERVER_PID="$$"; }
wait_for_server() { return 0; }
sleep() { :; }
''' + runner_function('start_fake_server') + '\nstart_fake_server\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.results / 'fake-capgo-server-ios.log').read_text(), 'server event\n')

    def test_maestro_startup_report_reads_debug_log(self):
        log = self.root / 'maestro.log'
        log.write_text(
            '10:00:00.000 [ INFO] logSystemInfo: Debug output path\n'
            '10:01:14.000 [ INFO] runShardSuite: [shard 1] Selected device fake using port 7001\n'
            '10:02:40.000 [ INFO] runFlow:  Running flow fake-flow\n'
        )
        result = self.run_shell(runner_function('report_maestro_startup') + f'report_maestro_startup "{log}"\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'Maestro startup: device selection 74s, first flow step 160s\n')
        missing = self.run_shell(runner_function('report_maestro_startup') + 'report_maestro_startup /missing/maestro.log\n')
        self.assertEqual((missing.returncode, missing.stdout), (0, ''))

    def test_maestro_startup_report_crosses_midnight(self):
        log = self.root / 'maestro.log'
        log.write_text(
            '23:59:50.000 [ INFO] logSystemInfo: Debug output path\n'
            '00:00:00.000 [ INFO] runShardSuite: [shard 1] Selected device fake using port 7001\n'
            '00:00:10.000 [ INFO] runFlow:  Running flow fake-flow\n'
        )
        result = self.run_shell(runner_function('report_maestro_startup') + f'report_maestro_startup "{log}"\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'Maestro startup: device selection 10s, first flow step 20s\n')

    def test_maestro_startup_report_starting_at_midnight(self):
        log = self.root / 'maestro.log'
        log.write_text(
            '00:00:00.000 [ INFO] logSystemInfo: Debug output path\n'
            '00:00:05.000 [ INFO] runShardSuite: [shard 1] Selected device fake using port 7001\n'
        )
        result = self.run_shell(runner_function('report_maestro_startup') + f'report_maestro_startup "{log}"\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'Maestro startup: device selection 5s\n')

    def test_ios_maestro_path_keeps_empty_fields(self):
        result = self.run_shell(runner_function('ios_maestro_path') + r'''
IOS_MAESTRO_ANDROID_SDK_ROOT_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK ANDROID)
unset ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID
echo "[$(ANDROID_HOME=/sdk PATH=:/usr/bin:/sdk/platform-tools::/bin ios_maestro_path)]"
echo "[$(ANDROID_HOME=/sdk PATH=/usr/bin:/bin: ios_maestro_path)]"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, '[:/usr/bin::/bin]\n[/usr/bin:/bin:]\n')

    def test_ios_maestro_path_hides_android_sdk(self):
        result = self.run_shell(runner_function('ios_maestro_path') + r'''
IOS_MAESTRO_ANDROID_SDK_ROOT_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK ANDROID)
unset ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID
filtered="$(ANDROID_HOME=/sdk PATH=/sdk/platform-tools:/usr/bin:/sdk:/sdk-extra/bin:/sdk/emulator:/opt/tools/platform-tools:/bin ios_maestro_path)"
echo "$filtered"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, '/usr/bin:/sdk-extra/bin:/bin\n')

    def test_ios_maestro_path_hides_every_android_sdk_root_variable(self):
        result = self.run_shell(runner_function('ios_maestro_path') + r'''
IOS_MAESTRO_ANDROID_SDK_ROOT_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK ANDROID)
unset ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME
filtered="$(ANDROID_SDK_ROOT=/a ANDROID_SDK=/b ANDROID=/c PATH=/a/tools:/usr/bin:/b:/c/emulator:/bin ios_maestro_path)"
echo "$filtered"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, '/usr/bin:/bin\n')

    def test_ios_maestro_path_keeps_maestro_under_android_sdk_home(self):
        """ANDROID_SDK_HOME names the parent of .android, often $HOME, where Maestro installs."""
        script = (pathlib.Path(__file__).parent / 'run-ios-live-update.sh').read_text()
        arrays = ''.join(line + '\n' for line in script.splitlines() if line.startswith('IOS_MAESTRO_ANDROID_SDK_'))
        self.assertEqual(arrays.count('\n'), 2)
        result = self.run_shell(runner_function('ios_maestro_path') + arrays + r'''
unset ANDROID_SDK_ROOT ANDROID_SDK ANDROID
filtered="$(ANDROID_SDK_HOME=/home/me ANDROID_HOME=/home/me/Library/Android/sdk PATH=/home/me/.maestro/bin:/home/me/Library/Android/sdk/platform-tools:/usr/bin ios_maestro_path)"
echo "$filtered"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, '/home/me/.maestro/bin:/usr/bin\n')

    def test_android_sdk_variables_are_unset_only_after_maestro_path_is_built(self):
        # ios_maestro_path reads the SDK roots to drop their directories; unsetting them first keeps those
        # directories (for example <sdk>/emulator) in Maestro's PATH.
        lines = (pathlib.Path(__file__).parent / 'run-ios-live-update.sh').read_text().splitlines()
        path_line = lines.index('IOS_MAESTRO_ENV+=("PATH=$IOS_MAESTRO_BIN_DIR:$(ios_maestro_path)")')
        unset_lines = [i for i, line in enumerate(lines) if line.startswith('unset ANDROID_HOME')]
        self.assertEqual(len(unset_lines), 1, unset_lines)
        self.assertGreater(unset_lines[0], path_line)

    def test_ios_maestro_env_unsets_android_sdk_home(self):
        script = (pathlib.Path(__file__).parent / 'run-ios-live-update.sh').read_text()
        self.assertIn('IOS_MAESTRO_ANDROID_SDK_VARS=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK_HOME ANDROID_SDK ANDROID)', script)
        self.assertIn('IOS_MAESTRO_ENV+=(-u "$ios_maestro_sdk_var")', script)

    def test_maestro_xcrun_reports_no_physical_devices(self):
        result = self.run_shell(runner_function('write_ios_maestro_xcrun') + f'''
write_ios_maestro_xcrun "{self.root}"
"{self.root}/xcrun" devicectl --json-output "{self.root}/devices.json" list devices
cat "{self.root}/devices.json"
grep -q 'exec /usr/bin/xcrun "$@"' "{self.root}/xcrun"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, '{"result":{"devices":[]}}\n')

    def test_maestro_xcrun_forwards_other_commands(self):
        fake_bin = self.root / 'fake-usr-bin'
        result = self.run_shell(runner_function('write_ios_maestro_xcrun') + f'''
write_ios_maestro_xcrun "{self.root}"
sed 's#/usr/bin/xcrun#{fake_bin}/xcrun#' "{self.root}/xcrun" > "{self.root}/xcrun-test"
mkdir -p "{fake_bin}"
printf '#!/bin/sh\necho "real xcrun $*"\n' > "{fake_bin}/xcrun"
chmod +x "{fake_bin}/xcrun" "{self.root}/xcrun-test"
"{self.root}/xcrun-test" simctl list -j
"{self.root}/xcrun-test" devicectl device uninstall app --device x y
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'real xcrun simctl list -j\nreal xcrun devicectl device uninstall app --device x y\n')


if __name__ == '__main__':
    unittest.main()
