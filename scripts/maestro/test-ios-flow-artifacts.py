from concurrent.futures import ThreadPoolExecutor
import errno
import http.server
import io
import threading
import os
import zipfile
import pathlib
import runpy
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

RUNNER = pathlib.Path(__file__).with_name('run-ios-live-update.sh').read_text()
ENV_SCRIPT = pathlib.Path(__file__).with_name('ios-maestro-env.sh').read_text()


def runner_function(name):
    script = ENV_SCRIPT if name in ('ios_maestro_path', 'write_ios_maestro_xcrun') else RUNNER
    # Execute the checked-in function with fake device commands, without starting a simulator.
    start = script.index(f'{name}() {{\n')
    end = script.index('\n}\n', start) + 3
    return script[start:end]


FLOW_FIXTURE = r'''
MAESTRO_TEST_RETRIES=2
MAESTRO_TIMEOUT_SECONDS=10
IOS_MAESTRO_ENV=(env)
MAESTRO_WORKSPACE_CONFIG=fake-config
SIMULATOR_ID=fake-device
APP_ID=fake-app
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
  echo "output attempt $attempt"
  if [[ "$attempt" == 2 && "$TEST_END" == cancel ]]; then
    kill -TERM "$$"
    return 143
  fi
  printf '<testsuite name="attempt-%s"/>\n' "$attempt" > "$report"
  if [[ "$attempt" == 1 ]]; then
    printf 'failed hierarchy\n' > "$debug/commands.json"
    printf 'failed screenshot\n' > "$debug/failure.png"
    return 7
  fi
  [[ "$TEST_END" == pass ]] || return 9
}
flow_has_retryable_failure() { return 0; }
run_cleanup_command() { :; }
reset_ios_maestro_driver() { :; }
boot_simulator() { :; }
reinstall_example_app() { :; }
sleep() { :; }
'''


class IOSFlowArtifactTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name)
        self.results = self.root / 'results'
        self.results.mkdir()
        self.artifacts = self.root / 'assets'
        self.artifacts.mkdir()

    def run_smoke_helper(self, command):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        return self.run_shell(helper + '\nrun_with_timeout ' + command)

    def test_signalled_child_cannot_leave_a_nested_launch(self):
        result = self.run_smoke_helper("""5 bash -c '(sleep 1; echo late-launch) & echo starting; kill -KILL "$$"'""")
        self.assertEqual(result.returncode, 128 + signal.SIGKILL, result.stderr)
        self.assertEqual(result.stdout.strip(), 'starting')
        self.assertNotIn('Timed out', result.stderr)

    def test_child_signal_exit_status(self):
        for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGKILL):
            with self.subTest(signal=sig):
                result = self.run_smoke_helper(f"""5 bash -c 'kill -{sig.name[3:]} "$$"'""")
                self.assertEqual(result.returncode, 128 + sig, result.stderr)
        self.assertEqual(self.run_smoke_helper("5 bash -c 'exit 7'").returncode, 7)

    def test_smoke_interrupt_stops_nested_launch(self):
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            with self.subTest(signal=sig):
                result = self.run_smoke_helper(
                    f"""5 bash -c '(sleep 1; echo late-launch) & echo starting; kill -{sig.name[3:]} "$PPID"; wait'"""
                )
                self.assertEqual(result.returncode, 128 + sig, result.stderr)
                self.assertEqual(result.stdout.strip(), 'starting')

    def test_smoke_timeout_stops_nested_launch(self):
        # A surviving child keeps the output pipe open and emits a late launch marker.
        result = self.run_smoke_helper("""1 bash -c '(echo starting; sleep 3; echo late-launch) & wait'
""")
        self.assertEqual(result.returncode, 124, result.stderr)
        self.assertEqual(result.stdout.strip(), 'starting')

    def test_relative_smoke_results_use_checkout_before_cleanup(self):
        smoke = (pathlib.Path(__file__).resolve().parents[1] / 'test-maestro-ios.sh').read_text()
        reset = smoke[smoke.index('RESULTS_DIR='):smoke.index('SKIP_BUILD=')]
        result = self.run_shell("""
ROOT_DIR="$RESULTS_DIR"
cd "$ARTIFACT_DIR"
CAPGO_MAESTRO_RESULTS_DIR=reports
mkdir reports "$ROOT_DIR/reports"
echo unrelated > reports/junit.xml
echo stale > "$ROOT_DIR/reports/junit.xml"
""" + reset)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.artifacts / 'reports/junit.xml').read_text().strip(), 'unrelated')
        self.assertFalse((self.results / 'reports/junit.xml').exists())

    def test_smoke_install_consumes_remaining_budget(self):
        smoke = (pathlib.Path(__file__).resolve().parents[1] / 'test-maestro-ios.sh').read_text()
        install = smoke[smoke.index('install_example_app() {'):smoke.index('\n}', smoke.index('install_example_app() {')) + 2]
        setup = smoke[smoke.index('# On hosted smoke runs'):smoke.index('\nattempt=1', smoke.index('# On hosted smoke runs'))]
        result = self.run_shell(FLOW_FIXTURE + install + """
CAPGO_MAESTRO_PREBUILT_SMOKE_DRIVER=1
CAPGO_MAESTRO_SMOKE_DRIVER_DIR=/prepared
ROOT_DIR=/fake
IOS_MAESTRO_BIN_DIR=/private
APP_PATH=/example.app
ASSUME_CLEAN_INSTALL=1
await_ios_bootstrap_driver() { :; }
run_ios_driver_startup() { SECONDS=$((SECONDS + 3)); }
run_ios_cancellable() {
  (( $1 > 0 && $1 <= 7 )) || exit 19
  shift
  [[ "$*" == "startup xcrun simctl install fake-device /example.app" ]] || exit 20
  SECONDS=$((SECONDS + 7))
}
""" + setup + '\necho unexpected-prelaunch')
        self.assertEqual(result.returncode, 124, result.stderr)
        self.assertNotIn('unexpected-prelaunch', result.stdout)

    def test_smoke_cleanup_shares_install_deadline(self):
        smoke = (pathlib.Path(__file__).resolve().parents[1] / 'test-maestro-ios.sh').read_text()
        start = smoke.index('install_example_app() {')
        install = smoke[start:smoke.index('\n}', start) + 2]
        for budget, expected in [(1, ['terminate 1']), (14, ['terminate 10', 'uninstall 4'])]:
            result = self.run_shell(FLOW_FIXTURE + install + """
# Unsetting Bash SECONDS turns it into a deterministic fixture clock.
unset SECONDS
SECONDS=0
ASSUME_CLEAN_INSTALL=0
APP_PATH=/example.app
run_cleanup_command() {
  echo "$4 $1"
  SECONDS=$((SECONDS + $1))
}
run_ios_cancellable() { exit 19; }
install_example_app "$((SECONDS + TEST_END))"
""", ending=str(budget))
            self.assertEqual(result.returncode, 124, result.stderr)
            self.assertEqual(result.stdout.splitlines(), expected)

    def test_smoke_install_order(self):
        smoke = (pathlib.Path(__file__).resolve().parents[1] / 'test-maestro-ios.sh').read_text()
        reset = smoke[smoke.index('# Fixed-path collectors'):smoke.index('SKIP_BUILD=')]
        start = smoke.index('# On hosted smoke runs')
        setup = smoke[start:smoke.index('\ndone', start) + len('\ndone')]
        for mode, expected in [('0', ['install', 'bootstrap']), ('1', ['bootstrap', 'driver', 'install', 'launch'])]:
            previous = set(self.results.glob('attempt-1.*'))
            result = self.run_shell(FLOW_FIXTURE + """
ROOT_DIR=/fake
IOS_MAESTRO_BIN_DIR=/private
CAPGO_MAESTRO_SMOKE_DRIVER_DIR="$RESULTS_DIR/debug/driver"
HOST_SERVER_URL=http://localhost
SCENARIO_ID=manual-zip
FLOW_PATH=fake-flow
MAESTRO_TEST_RETRIES=1
CAPGO_MAESTRO_PREBUILT_SMOKE_DRIVER=$TEST_END
CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL=1
mkdir -p "$RESULTS_DIR/artifacts/App.app" "$CAPGO_MAESTRO_SMOKE_DRIVER_DIR"
echo stale > "$RESULTS_DIR/junit.xml"
touch "$RESULTS_DIR/runner-metadata.txt"
""" + reset + """
[[ ! -e "$RESULTS_DIR/junit.xml" ]] || exit 9
install_example_app() { test -d "$RESULTS_DIR/artifacts/App.app" && echo install; }
await_ios_bootstrap_driver() { echo bootstrap; }
run_ios_driver_startup() { test -d "$CAPGO_MAESTRO_SMOKE_DRIVER_DIR" && echo driver; }
run_ios_cancellable() {
  [[ "$2" == startup ]] || exit 14
  local limit=$1
  shift 2
  run_with_timeout "$limit" "$@"
}
run_with_timeout() {
  if [[ "$2" == bash ]]; then
    [[ "$5" == smoke-launch && "$6" == fake-device && "$7" == fake-app ]] || exit 10
    mkdir -p "$RESULTS_DIR/tools"
    touch "$RESULTS_DIR/Info.plist"
    cat > "$RESULTS_DIR/tools/xcrun" <<'STUB'
#!/bin/sh
case "$*" in
  'simctl get_app_container fake-device fake-app app') echo "$RESULTS_DIR" ;;
  'simctl launch fake-device fake-app -isE2E true') echo launch ;;
  *) exit 13 ;;
esac
STUB
    chmod +x "$RESULTS_DIR/tools/xcrun"
    shift
    PATH="$RESULTS_DIR/tools:$PATH" "$@"
    return
  fi
  if [[ "$TEST_END" == 1 ]]; then
    [[ "$*" =~ PRELAUNCH_MS=[1-9][0-9]{12} ]] || exit 11
  else
    [[ "$*" == *" PRELAUNCH_MS=0 "* ]] || exit 12
  fi
  while (( $# )); do
    case "$1" in
      --output) echo current > "$2" ;;
      --debug-output|--test-output-dir) mkdir "$2" ;;
    esac
    shift
  done
}
""" + setup, ending=mode)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines()[:len(expected)], expected)
            self.assertTrue((self.results / 'debug/driver').is_dir())
            self.assertTrue((self.results / 'artifacts/App.app').is_dir())
            self.assertTrue((self.results / 'runner-metadata.txt').is_file())
            self.assertEqual((self.results / 'junit.xml').read_text().strip(), 'current')
            attempts = set(self.results.glob('attempt-1.*')) - previous
            self.assertEqual(len(attempts), 1)
            for attempt in attempts:
                self.assertEqual(sorted(f.name for f in attempt.iterdir()), ['artifacts', 'debug'])

    def test_prebuilt_smoke_driver(self):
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
            'curl': 'echo "$*" >> "$HOME/calls"; test -f "$HOME/started"',
            'xcrun': r'''echo "$* port=${SIMCTL_CHILD_PORT:-}" >> "$HOME/calls"
case "$2" in
  install) test -f "$4/Info.plist" && touch "$HOME/installed" ;;
  get_app_container)
    if [ ! -f "$HOME/registered" ]; then
      touch "$HOME/registered"
      if [ "$LAUNCH" = slow-lookup ]; then
        sleep 8 &
        echo "$!" > "$HOME/lookup-child"
        wait
        touch "$HOME/late-lookup"
        exit 2
      fi
      exit 2
    fi
    if [ "$LAUNCH" = slow-lookup ]; then
      kill -0 "$(cat "$HOME/lookup-child")" || exit 8
    fi
    echo "$HOME/prepared/maestro-driver-iosUITests-Runner.app" ;;
  launch)
    case "$LAUNCH" in
      fresh|fresh-smoke|fresh-delayed|fresh-error) test -f "$HOME/installed" || exit 8 ;;
      *) test -f "$HOME/registered" || exit 8 ;;
    esac
    case "$LAUNCH" in
      handoff-status-failure)
        echo "$$" > "$HOME/failing-client"
        until [ -f "$HOME/probed" ]; do sleep 0.02; done
        exit 7 ;;
      handoff|handoff-failure|handoff-unready|handoff-truncated)
        until [ -f "$HOME/probed" ]; do sleep 0.02; done
        if [ "$LAUNCH" = handoff-failure ]; then exit 7; fi
        if [ "$LAUNCH" = handoff-unready ] || [ "$LAUNCH" = handoff-truncated ]; then exit 0; fi ;;
      unavailable)
        until [ -f "$HOME/probed" ]; do sleep 0.05; done
        exit 7 ;;
      blocked)
        (sleep 2; echo leaked-launch-child) &
        echo "$$" > "$HOME/client-pid"
        echo "$4: 123" >> "$HOME/started"
        exec sleep 30 ;;
      fresh|fresh-smoke|slow-lookup) : ;;
      fresh-error) exit 7 ;;
      delayed|fresh-delayed|wrong)
        if [ ! -f "$HOME/denied" ]; then
          touch "$HOME/denied"
          bundle="$4"
          if [ "$LAUNCH" = wrong ]; then bundle=other; fi
          echo "The request was denied by service delegate (SBMainWorkspace) for reason: NotFound (\"Application \"$bundle\" is unknown to FrontBoard\")." >&2
          exit 1
        fi ;;
      *) if [ "$LAUNCH" != 0 ]; then exit "$LAUNCH"; fi ;;
    esac
    echo "$4: 123" >> "$HOME/started" ;;
  *) exit 9 ;;
esac''',
        }.items():
            tool = self.root / name
            tool.write_text('#!/bin/sh\n' + body + '\n')
            tool.chmod(0o755)
        root = self.root
        # The isolated PATH otherwise launches the macOS /usr/bin/python3
        # developer tool shim inside the five-second startup check. Use the
        # interpreter already running this suite for both supervisor and probe.
        (root / 'python3').symlink_to(sys.executable)

        class Driver(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                started = (root / 'started').exists()
                (root / 'probed').write_text(self.path)
                if (root / 'truncate').exists():
                    self.send_response_only(200)
                    self.send_header('Content-Length', '2')
                    self.end_headers()
                    self.wfile.write(b'x')
                    return
                failing = root / 'failing-client'
                if failing.exists():
                    # The probe holds the parent in getresponse(). Wait until
                    # the launch client has exited but has not been reaped.
                    pid = int(failing.read_text())
                    deadline = time.monotonic() + 0.8
                    while time.monotonic() < deadline:
                        state = subprocess.run(['ps', '-o', 'stat=', '-p', str(pid)],
                                               capture_output=True, text=True, timeout=0.5)
                        if state.stdout.strip().startswith('Z'):
                            (root / 'responded-after-exit').touch()
                            started = True
                            break
                        time.sleep(0.01)
                self.send_response_only(200 if started else 503)
                self.end_headers()

        server = http.server.HTTPServer(('127.0.0.1', 0), Driver)
        self.addCleanup(server.server_close)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        port = server.server_port
        source = pathlib.Path(__file__).with_name('start-ios-smoke-driver.sh')
        script = root / source.name
        script.write_text(source.read_text().replace('port=7001', f'port={port}'))
        calls = self.root / 'calls'
        prepared = self.root / 'prepared'
        prepared.mkdir()
        subprocess.run(['bash', str(script), '--extract', str(prepared)],
                       env={'HOME': str(self.root), 'PATH': f'{self.root}:/usr/bin:/bin'},
                       check=True, timeout=5)
        self.assertFalse(calls.exists())
        # Launch must use the already extracted app.
        (lib / 'maestro-ios-driver.jar').unlink()
        for free, launch, expected in [('0', '0', 1), ('1', '7', 7), ('1', '0', 0), ('1', 'wrong', 1), ('1', 'delayed', 0),
                                       ('1', 'fresh', 0), ('1', 'fresh-smoke', 0), ('1', 'fresh-delayed', 0), ('1', 'fresh-error', 7),
                                       ('1', 'handoff', 0), ('1', 'handoff-failure', 7), ('1', 'handoff-unready', 124),
                                       ('1', 'handoff-truncated', 124), ('1', 'handoff-status-failure', 7),
                                       ('1', 'blocked', 0), ('1', 'unavailable', 7), ('1', 'slow-lookup', 0)]:
            # Simulate the polling deadline elapsing while simctl is pending.
            limit = 0 if launch.startswith('handoff') else 90
            fixture = source.read_text()
            if launch == 'slow-lookup':
                # Leave room for install and launch within the four-second supervisor.
                self.assertIn('alarm 3;', fixture)
                fixture = fixture.replace('alarm 3;', 'alarm 1;')
            script.write_text(fixture.replace('port=7001', f'port={port}').replace(
                'time.monotonic() + 90 - int(elapsed)', f'time.monotonic() + {limit} - int(elapsed)'))
            work = self.root / f'work-{free}-{launch}'
            work.mkdir()
            calls.write_text('')
            for marker in ('truncate', 'installed', 'registered', 'denied', 'started', 'probed', 'failing-client', 'responded-after-exit'):
                (self.root / marker).unlink(missing_ok=True)
            if launch == 'handoff-truncated':
                (root / 'truncate').touch()
            supervisor = source.with_name('ios-driver-timeout.sh')
            command = 'source "$1"; MAESTRO_DRIVER_STARTUP_TIMEOUT=4000; run_ios_driver_startup 4 bash "$2" selected "$3" "$4"'
            driver_dir = 'CAPGO_MAESTRO_SMOKE_DRIVER_DIR' if launch == 'fresh-smoke' else 'CAPGO_MAESTRO_LIVE_DRIVER_DIR'
            result = subprocess.run(['bash', '-c', command, '_', str(supervisor), str(script), str(work), str(prepared)],
                                    env={'HOME': str(self.root), 'PATH': f'{self.root}:/usr/bin:/bin',
                                         'GITHUB_ACTIONS': 'true',
                                         'CAPGO_MAESTRO_IOS_ASSUME_CLEAN_INSTALL': '1' if launch.startswith('fresh') else '0',
                                         driver_dir: str(prepared),
                                         'FREE': free, 'LAUNCH': launch, 'CAPGO_DRIVER_LOG_DIR': str(work)},
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, expected, result.stderr)
            startup_log = next(work.glob('driver-startup.*')).read_text()
            self.assertEqual(result.stdout, startup_log)
            log = calls.read_text()
            if free == '0':
                self.assertIn('Refusing to attach', startup_log)
                self.assertEqual(log, '')
                continue
            self.assertIn(f'simctl install selected {prepared}/{runner}.app', log)
            lookup = 'simctl get_app_container selected dev.mobile.maestro-driver-iosUITests.xctrunner app'
            if launch.startswith('fresh'):
                self.assertLess(log.index('simctl install'), log.index('simctl launch'))
                if launch == 'fresh-delayed':
                    self.assertEqual(log.count(lookup), 2)
                    self.assertLess(log.index('simctl launch'), log.index(lookup))
                    self.assertLess(log.rindex(lookup), log.rindex('simctl launch'))
                else:
                    self.assertNotIn(lookup, log)
            else:
                self.assertEqual(log.count(lookup), 2)
                self.assertLess(log.rindex(lookup), log.index('simctl launch selected'))
            self.assertFalse((self.root / "late-lookup").exists())
            self.assertEqual(log.count(f'simctl launch selected dev.mobile.maestro-driver-iosUITests.xctrunner port={port}'),
                             2 if launch in ('delayed', 'fresh-delayed') else 1)
            if launch == 'blocked':
                self.assertIn('Maestro responded before simctl launch returned', result.stdout)
                self.assertNotIn('leaked-launch-child', result.stdout)
                self.assertEqual((root / 'probed').read_text(), '/status')
                client_pid = int((self.root / 'client-pid').read_text())
                with self.assertRaises(ProcessLookupError):
                    os.kill(client_pid, 0)
            started = self.root / 'started'
            self.assertEqual(len(started.read_text().splitlines()) if started.exists() else 0, int(expected == 0))
            if launch == 'handoff-status-failure':
                self.assertTrue((root / 'responded-after-exit').exists())
                self.assertNotIn('ready on selected', startup_log)
            if launch == 'handoff-truncated':
                self.assertIn('Maestro XCTest runner did not become ready', startup_log)
                self.assertNotIn('ready on selected', startup_log)
            if launch in ('unavailable', 'handoff-status-failure', 'handoff-truncated'):
                self.assertIn('simctl launch pending', result.stdout)
                self.assertEqual((root / 'probed').read_text(), '/status')
            self.assertNotIn(f'http://127.0.0.1:{port}/status', log)
            if expected == 0:
                self.assertEqual((root / 'probed').read_text(), '/status')
                self.assertIn('ready on selected', startup_log)

    def run_shell(self, script, ending='pass'):
        return subprocess.run(
            ['bash', '-c', 'set -euo pipefail\n' + script],
            env={**os.environ, 'RESULTS_DIR': str(self.results),
                 'ARTIFACT_DIR': str(self.artifacts), 'TEST_END': ending},
            capture_output=True, text=True, timeout=10,
        )

    def test_summary_escapes_all_fields_in_one_interpreter(self):
        result = self.run_shell(runner_function('edge_summary_pattern') + '''
python3() { echo interpreter >&2; command python3 "$@"; }
edge_summary_pattern 'Build label: a+b' 'Scenario: [edge]' 'Notify app ready: ok (1.2)'
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr.splitlines(), ['interpreter'])
        self.assertEqual(result.stdout.strip(),
                         r'.*Harness: ready.*Build\ label:\ a\+b.*Scenario:\ \[edge\].*Notify\ app\ ready:\ ok\ \(1\.2\).*')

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

    def test_driver_startup_bounds_decimal_milliseconds(self):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        for value, status, expected in [('0001080', 0, '1 1080'), ('9' * 30, 0, '600 600000'),
                                        ('600001', 0, '600 600000'), ('000', 2, ''), ('1+2', 2, '')]:
            result = self.run_shell(helper + r'''
exec_ios_supervisor() { bash -c 'echo "$1 $MAESTRO_DRIVER_STARTUP_TIMEOUT"' child "$1"; }
MAESTRO_DRIVER_STARTUP_TIMEOUT="$TEST_END"
run_ios_driver_startup 600 bash || exit $?
[[ "$MAESTRO_DRIVER_STARTUP_TIMEOUT" == "$TEST_END" ]]
''', ending=value)
            self.assertEqual(result.returncode, status, result.stderr)
            self.assertEqual(result.stdout.strip(), expected)

    def test_parent_cancellation_stops_smoke_registration(self):
        smoke = (pathlib.Path(__file__).resolve().parents[1] / 'test-maestro-ios.sh').read_text()
        start = smoke.index('    run_ios_cancellable "$launch_limit"')
        launch = smoke[start:smoke.index('    flow_seconds=', start)]
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        fake = self.root / 'xcrun'
        fake.write_text("""#!/bin/sh
if [ "$2" = get_app_container ]; then
  kill -TERM "$RUNNER_PID"
  sleep 1
  echo "$RESULTS_DIR"
else
  echo late-launch
fi
""")
        fake.chmod(0o755)
        (self.results / 'Info.plist').touch()
        result = self.run_shell(helper + """
export PATH="$(dirname "$RESULTS_DIR"):$PATH"
export RUNNER_PID=$$
SIMULATOR_ID=fake-device
APP_ID=fake-app
launch_limit=5
trap 'echo cleanup' EXIT
""" + launch)
        self.assertEqual(result.returncode, 143, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ['cleanup'])

    def test_parent_only_cancellation_stops_startup_before_cleanup(self):
        helper = pathlib.Path(__file__).with_name('ios-driver-timeout.sh').read_text()
        for command in ('run_ios_driver_startup 5', 'run_ios_cancellable 5 recovery'):
            for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
                with self.subTest(signal=sig, command=command):
                    result = self.run_shell(helper + r'''
    MAESTRO_DRIVER_STARTUP_TIMEOUT=5000
    trap 'echo cleanup' EXIT
    COMMAND bash -c 'echo installing; kill -"$1" "$2"; sleep 1; echo late-launch' _ SIGNAL "$$"
    echo unexpected
    '''.replace('SIGNAL', sig.name[3:]).replace('COMMAND', command))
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

    def test_fresh_live_install_follows_driver_and_consumes_budget(self):
        fixture = (FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver')
                   + runner_function('start_live_driver') + runner_function('reinstall_example_app')
                   + runner_function('run_flow')
                   + RUNNER[RUNNER.index('run_scenario() {'):RUNNER.index('run_selected_scenarios() {')] + r"""
unset SECONDS
SECONDS=0
ROOT_DIR=/fixture
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_MAESTRO_BIN_DIR=/private-bin
APP_PATH="$RESULTS_DIR"
ASSUME_CLEAN_INSTALL=1
SKIP_BUILD=1
ASSERT_AUTO_UPDATE_ENABLED=yes
ASSERT_AUTO_UPDATE_AVAILABLE=yes
ASSERT_SOURCE_DOWNLOADED=yes
is_supported_scenario() { return 0; }
is_edge_case() { return 1; }
load_scenario_config() { echo fixture; }
control_server() { :; }
build_and_install_scenario() { exit 21; }
run_core_assert() { run_flow "$1" fake-flow; }
run_ios_driver_startup() { echo driver; SECONDS=2; }
run_ios_cancellable() {
  if [[ "$3" == env ]]; then
    echo "check $*"
    SECONDS=$((SECONDS + 2))
    return 0
  fi
  echo "install $*"
  SECONDS=$((SECONDS + TEST_END))
  if [[ "$TEST_END" == 4 ]]; then return 19; fi
  return 0
}
launch_example_app() { echo "launch $1"; SECONDS=$((SECONDS + 1)); }
run_with_timeout() { echo "cli $1"; }
run_scenario legacy-true
""")
        for runner, launch_budget in [('self-hosted', 5), ('github-hosted', 3)]:
            for elapsed, status in [(3, 0), (4, 19), (8, 124)]:
                with self.subTest(runner=runner, elapsed=elapsed):
                    result = self.run_shell(f'RUNNER_ENVIRONMENT={runner}\n' + fixture, ending=str(elapsed))
                    self.assertEqual(result.returncode, status, result.stderr)
                    self.assertIn(f'driver\nInstalling iOS app without pre-uninstall on clean simulator.\ninstall 8 startup xcrun simctl install fake-device {self.results}', result.stdout)
                    if status:
                        self.assertNotIn('check ', result.stdout)
                        self.assertNotIn('launch ', result.stdout)
                        self.assertNotIn('cli ', result.stdout)
                    else:
                        self.assertEqual(result.stdout.count('check 5 startup env '), int(runner == 'github-hosted'))
                        self.assertIn(f'\nlaunch {launch_budget}\n', result.stdout)
                        self.assertIn(f'cli {launch_budget - 1}', result.stdout)

    def test_post_install_check_is_charged_before_launch(self):
        fixture = FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver') + runner_function('run_flow') + r"""
unset SECONDS
SECONDS=0
ROOT_DIR=/fixture
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_LIVE_DRIVER_READY=1
RUNNER_ENVIRONMENT=github-hosted
install_after_driver=1
reinstall_example_app() { echo install; SECONDS=2; }
run_ios_cancellable() {
  echo "$*"
  SECONDS=5
  return "$TEST_END"
}
launch_example_app() { echo "launch $1"; SECONDS=6; }
run_with_timeout() { echo "cli $1"; }
run_flow legacy-true-first-release fake-flow
"""
        for status in (0, 124):
            result = self.run_shell(fixture, ending=str(status))
            self.assertEqual(result.returncode, status, result.stderr)
            self.assertIn('install\n8 startup env CAPGO_IOS_RUNNER_ENVIRONMENT=github-hosted python3 -u '
                          '/fixture/scripts/maestro/ios-simulator-ready.py --before-launch fake-device', result.stdout)
            if status:
                self.assertNotIn('launch 5', result.stdout)
                self.assertNotIn('cli ', result.stdout)
            else:
                self.assertIn('launch 5', result.stdout)
                self.assertIn('cli 4', result.stdout)

    def test_direct_launch_shares_driver_and_cli_budget(self):
        fixture = (FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver')
                   + runner_function('start_live_driver') + runner_function('run_flow') + r"""
ROOT_DIR=/fixture
CAPGO_MAESTRO_LIVE_DRIVER_DIR=/prepared
IOS_MAESTRO_BIN_DIR=/private-bin
unset SECONDS
SECONDS=0
run_ios_driver_startup() { echo driver; SECONDS=2; }
launch_example_app() { echo "launch $1"; SECONDS=5; return "$launch_status"; }
run_with_timeout() { echo "cli $*"; }
run_flow on-launch-first-release fake-flow
""")
        result = self.run_shell('RUNNER_ENVIRONMENT=github-hosted\nlaunch_status=0\n' + fixture)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(result.stdout.startswith('driver\nlaunch 8\n'), result.stdout)
        self.assertRegex(result.stdout, r'cli 5 .* -e PRELAUNCH_MS=[1-9][0-9]{12} ')
        policy = '/usr/sbin/taskpolicy -b' if os.access('/usr/sbin/taskpolicy', os.X_OK) else 'nice -n 10'
        self.assertIn(f'USE_XCODE_TEST_RUNNER=1 {policy} maestro test', result.stdout)
        fallback = self.run_shell('RUNNER_ENVIRONMENT=github-hosted\nlaunch_status=0\n'
                                  + fixture.replace('-x /usr/sbin/taskpolicy', '-x /missing/taskpolicy'))
        self.assertEqual(fallback.returncode, 0, fallback.stderr)
        self.assertIn('USE_XCODE_TEST_RUNNER=1 nice -n 10 maestro test', fallback.stdout)
        hosted = self.run_shell('RUNNER_ENVIRONMENT=github-hosted\nlaunch_status=0\n'
                                + 'wait_for_direct_webview() { echo "hint $*"; SECONDS=12; }\n'
                                + fixture.replace('MAESTRO_TIMEOUT_SECONDS=10', 'MAESTRO_TIMEOUT_SECONDS=40'))
        self.assertEqual(hosted.returncode, 0, hosted.stderr)
        self.assertRegex(hosted.stdout, r'hint on-launch ([0-9]{13})\nRunning .*\ncli 28 .* -e PRELAUNCH_MS=\1 ')
        local = self.run_shell('RUNNER_ENVIRONMENT=self-hosted\nlaunch_status=0\n' + fixture)
        self.assertEqual(local.returncode, 0, local.stderr)
        self.assertIn('USE_XCODE_TEST_RUNNER=1 maestro test', local.stdout)
        result = self.run_shell('launch_status=42\n' + fixture)
        self.assertEqual(result.returncode, 42, result.stderr)
        self.assertNotIn('cli ', result.stdout)

    def test_direct_webview_hint_requires_current_launch_and_release(self):
        fixture = runner_function('wait_for_direct_webview') + r"""
HOST_SERVER_URL=http://fixture
curl() {
  echo "$*" >&2
  case "$TEST_END" in
    missing) return 7 ;;
    stale) stamp=100 ;;
    ready|wrong) stamp=101 ;;
  esac
  printf '{"debug":{"readyLaunchMs":%s,"lastReadyVersion":"v1"},"activeRelease":"%s"}' "$stamp" "$release"
}
release=v1
if [[ "$TEST_END" == wrong ]]; then release=v2; fi
wait_for_direct_webview always 100
echo continue
"""
        for mode, count in [('missing', 1), ('stale', 4), ('wrong', 4), ('ready', 1)]:
            result = self.run_shell(fixture, ending=mode)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stderr.count('scenario=always&waitForAppliedBundle=1&readyAfterMs=100'), count)
            self.assertEqual(result.stdout.strip(), 'continue')

    def test_driver_reuse_and_reset_preserve_each_flow_budget(self):
        result = self.run_shell(
            FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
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
            FLOW_FIXTURE + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
            + '\nrun_flow legacy-true-first-release fake-flow\n' * count,
            ending,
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

    def test_successful_retry_keeps_first_failure(self):
        result = self.run_flow()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_failed_evidence()
        self.assertEqual(len(list(self.results.rglob('junit.xml'))), 2)

    def test_cancelled_retry_keeps_first_failure_and_partial_log(self):
        result = self.run_flow('cancel')
        self.assertEqual(result.returncode, -signal.SIGTERM, result.stderr)
        self.assert_failed_evidence()
        logs = sorted(path.read_text() for path in self.results.rglob('maestro.log'))
        self.assertEqual(logs, ['attempt 1\n', 'attempt 2\n'])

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

    def test_edge_launch_waits_for_bootstrap_and_propagates_timeout(self):
        for boot, expected in [(1, 1), (0, 124)]:
            result = self.run_shell(
                FLOW_FIXTURE + runner_function('launch_example_app') + r'''
await_ios_bootstrap_driver() { return "$TEST_END"; }
xcrun() { echo unbounded >&2; }
run_ios_cancellable() { echo "$1 $2 $3 ${@: -2}" >&2; return 124; }
launch_example_app
''', ending=str(boot))
            self.assertEqual(result.returncode, expected, result.stderr)
            self.assertEqual(result.stderr.strip(), '' if boot else '90 startup bash fake-device fake-app')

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

    def test_hosted_edge_starts_driver_once_before_app_and_charges_recovery(self):
        script = (
            FLOW_FIXTURE + runner_function('reset_ios_maestro_driver')
            + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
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
  [[ "$PATH" == /private-bin:* ]] || return 8
  echo "driver $1"
  if [[ "$TEST_END" == fail || "$TEST_END" == kill-driver-fail ]]; then return 7; fi
  if [[ "$TEST_END" == expire ]]; then SECONDS=10; else SECONDS=$((SECONDS + 3)); fi
}
run_with_timeout() { echo "recovery $1"; }
if [[ "$TEST_END" == fresh* ]]; then
  ASSUME_CLEAN_INSTALL=1
  reinstall_example_app() {
    echo "install $1"
    if [[ "$TEST_END" == fresh-fail ]]; then return 19; fi
    if [[ "$TEST_END" == fresh-expire ]]; then SECONDS=10; else SECONDS=5; fi
  }
  run_edge_case_once edge-direct-network-drop || exit $?
  exit 0
fi
if [[ "$TEST_END" == kill* ]]; then
  edge_case_app_scenario() { echo edge-deferred; }
  wait_for_edge_case_fault_hit() { echo stalled; }
  kill_example_app() { echo killed; }
  wait_for_server_condition() { echo disconnect; [[ "$TEST_END" != kill-fail ]]; }
  set_server_fault() { echo "fault $3"; }
  run_edge_case_once edge-kill-download || exit $?
  exit 0
fi
run_edge_case_once edge-direct-network-drop || exit $?
run_edge_case_once edge-direct-network-drop || exit $?
echo "original $MAESTRO_TIMEOUT_SECONDS"
''')
        interrupted = ['driver 10', 'launch', 'stalled', 'killed', 'disconnect']
        for ending, status, expected in [('kill-fail', 1, interrupted),
                                         ('fresh', 0, ['driver 10', 'install 7', 'launch', 'recovery 5']),
                                         ('fresh-fail', 19, ['driver 10', 'install 7']),
                                         ('fresh-expire', 124, ['driver 10', 'install 7']),
                                         ('kill', 0, interrupted + ['fault none', 'recovery 7']),
                                         ('kill-driver-fail', 7, ['driver 10']),
                                         ('pass', 0, ['driver 10', 'launch', 'recovery 7',
                                                     'reset', 'driver 10', 'launch', 'recovery 7', 'original 10']),
                                         ('fail', 7, ['driver 10']), ('expire', 124, ['driver 10'])]:
            result = self.run_shell(script, ending=ending)
            self.assertEqual(result.returncode, status, result.stderr)
            events = [line for line in result.stdout.splitlines()
                      if line.startswith(('reset', 'driver ', 'install ', 'launch', 'recovery ', 'original ', 'stalled', 'killed', 'disconnect', 'fault '))]
            self.assertEqual(events, expected)

    def test_edge_recovery_reuses_prewarm_then_resets_used_driver(self):
        result = self.run_shell(
            FLOW_FIXTURE + runner_function('reset_ios_maestro_driver')
            + runner_function('await_ios_bootstrap_driver') + runner_function('start_live_driver') + runner_function('run_flow')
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
launch_example_app() { :; }
wait_for_edge_case_fault_hit() { :; }
assert_edge_case_failure_contained() { :; }
assert_edge_case_recovered() { :; }
edge_summary_pattern() { echo summary; }
regex_escape_for_maestro() { echo pattern; }
terminate_maestro_xcodebuild() { echo reset; }
run_with_timeout() { echo recovery; }
run_edge_case_once edge-direct-network-drop
run_edge_case_once edge-direct-network-drop
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        events = [line for line in result.stdout.splitlines() if line in ('reset', 'recovery')]
        self.assertEqual(events, ['recovery', 'reset', 'recovery'])

    def test_metadata_warmup_uses_available_ios_runtime_root(self):
        warm = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['warm_apps']
        runtime = self.root / 'mounted after discovery'
        for name in ('Calendar.app', 'Other.bundle'):
            info = runtime / 'Applications' / name / 'Info.plist'
            info.parent.mkdir(parents=True)
            info.write_bytes(b'fixture')
        ios = dict(identifier='com.apple.CoreSimulator.SimRuntime.iOS-18-5', isAvailable=True)
        invalid = [None, ios, dict(ios, runtimeRoot='relative'), dict(ios, runtimeRoot=str(runtime), isAvailable=False),
                   dict(ios, runtimeRoot=str(runtime), identifier='com.apple.CoreSimulator.SimRuntime.tvOS-18-5')]
        devices = {ios['identifier']: [dict(udid='selected')]}
        self.assertEqual(warm(dict(devices=devices, runtimes=invalid), 'selected'), 0)
        runtimes = invalid + [dict(ios, runtimeRoot=str(runtime))]
        preferred = 'com.apple.CoreSimulator.SimRuntime.iOS-26-2'
        devices[preferred] = [dict(udid='ipad')]
        runtimes.insert(0, dict(ios, identifier=preferred, runtimeRoot=str(self.root / 'other')))
        inventory = dict(devices=devices, runtimes=runtimes)
        self.assertEqual(warm(inventory, 'missing'), 0)
        self.assertEqual(warm(inventory, 'selected'), 1)

    def test_metadata_reads_apps_before_bundled_extensions_only(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        apps = self.root / 'Applications'
        paths = ['Maps.app/Info.plist', 'Maps.app/PlugIns/Widget.appex/Info.plist',
                 'Maps.app/PlugIns/Other.bundle/Info.plist', 'Other.bundle/PlugIns/Widget.appex/Info.plist',
                 'Calendar.app/Info.plist', 'Maps.app/Resources/Widget.appex/Info.plist']
        for name in paths:
            info = apps / name
            info.parent.mkdir(parents=True, exist_ok=True)
            info.write_bytes(b'fixture')
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 3)
            self.assertCountEqual([call.args[0] for call in opened.call_args_list[:2]], [apps / paths[0], apps / paths[4]])
            self.assertEqual(opened.call_args_list[-1].args[0], apps / paths[1])
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * 3)

    def test_stock_registration_reads_are_bounded_and_last(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        app = self.root / 'Applications/Maps.app'
        migrator = self.root / 'System/Library/DataClassMigrators/Other.migrator/Info.plist'
        widget = app / 'PlugIns/Widget.appex'
        system = self.root / 'System/Library/ExtensionKit/Extensions/People.appex'
        expected = [app / 'Info.plist', widget / 'Info.plist', system / 'Info.plist', migrator,
                    app / 'Maps', app / '_CodeSignature/CodeResources', widget / 'Widget', widget / '_CodeSignature/CodeResources',
                    system / 'People', system / '_CodeSignature/CodeResources']
        for path in [*expected, system / 'Assets.car', system.parent / 'Missing.appex/Missing', app / 'Other', app / 'Assets.car', app / 'PlugIns/Other.bundle/Other', widget / 'Assets.car']:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 2)
            self.assertEqual([call.args[0] for call in opened.call_args_list], expected)
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * len(expected))

    def test_localized_registration_uses_only_remaining_budget_and_known_bundles(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        app = self.root / 'Applications/Maps.app'
        widget = app / 'PlugIns/Widget.appex'
        system = self.root / 'System/Library/PlugIns/People.appex'
        localized = [app / 'en.lproj/InfoPlist.strings', widget / 'Base.lproj/InfoPlist.strings',
                     system / 'English.lproj/InfoPlist.strings']
        first = [app / 'Info.plist', widget / 'Info.plist', system / 'Info.plist', system / 'People']
        for path in [*first, *localized, app / 'en.lproj/Localizable.strings',
                     app / 'fr.lproj/InfoPlist.strings', system.parent / 'Missing.appex/en.lproj/InfoPlist.strings']:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 2)
            paths = [call.args[0] for call in opened.call_args_list]
            self.assertEqual(paths[:len(first)], first)
            self.assertCountEqual(paths[len(first):], localized)
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * 7)

    def test_app_manifests_overlap_and_finish_before_extension_scan(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        apps = self.root / 'Applications'
        paths = ['Maps.app', 'Calendar.app', 'Maps.app/PlugIns/Widget.appex']
        for name in paths:
            (apps / name).mkdir(parents=True)
            (apps / name / 'Info.plist').touch()
        barrier = threading.Barrier(2, timeout=2)
        completed = []

        def warm(path):
            if path.parent.suffix == '.app':
                barrier.wait()
                completed.append(path.parent.name)
            else:
                self.assertCountEqual(completed, paths[:2])
            return True

        with mock.patch.dict(read.__globals__, warm_file=warm):
            self.assertEqual(read(self.root), 3)

    def test_registration_overlaps_independent_bundles_after_manifest_reads(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))
        read = module['read_metadata']
        apps = self.root / 'Applications'
        manifests = set()
        completed = mock.Mock()
        barrier = threading.Barrier(2, action=completed, timeout=2)
        for name in ['Maps', 'Calendar']:
            folder = apps / f'{name}.app'
            folder.mkdir(parents=True)
            (folder / 'Info.plist').touch()
            (folder / name).touch()

        def warm(path):
            if path.name == 'Info.plist':
                manifests.add(path.parent.stem)
            else:
                self.assertEqual(manifests, {'Maps', 'Calendar'})
                barrier.wait()
            return True

        with mock.patch.dict(read.__globals__, warm_file=warm):
            self.assertEqual(read(self.root), 2)
        completed.assert_called_once_with()

    def test_boot_service_warmup_reads_only_known_existing_runtime_files(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        library = self.root / 'System/Library'
        springboard = library / 'CoreServices/SpringBoard.app'
        expected = [self.root / 'usr/libexec/locationd', library / 'LaunchDaemons/com.apple.locationd.plist',
                    springboard / 'Info.plist', springboard / 'SpringBoard',
                    self.root / 'usr/libexec/lsd', library / 'LaunchDaemons/com.apple.lsd.plist']
        for path in [*expected, springboard / 'Other', self.root / 'usr/libexec/unrelated']:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 0)
            self.assertCountEqual([call.args[0] for call in opened.call_args_list], expected)
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * len(expected))

    def test_metadata_warms_migration_manifests_but_only_observed_binaries(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        folder = self.root / 'System/Library/DataClassMigrators'
        app = self.root / 'Applications/Maps.app/Info.plist'
        app.parent.mkdir(parents=True)
        app.touch()
        files = [app]
        for name in ('00LaunchServicesMigrator', 'CoreLocationMigrator', 'FaceTimeMigrator',
                     'PreferencesMigrator', 'HAENDataMigrator', 'MCMDM', 'MessageAccountsMigrator',
                     'AddressBookLegacy', 'CloudTabsMigrator', 'TVMigrator', 'MCProfile', 'Other'):
            bundle = folder / f'{name}.migrator'
            bundle.mkdir(parents=True)
            for leaf in ('Info.plist', name, 'OtherResource'):
                path = bundle / leaf
                path.touch()
                if leaf == 'Info.plist' or (name != 'Other' and leaf == name):
                    files.append(path)
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 1)
            self.assertEqual([call.args[0] for call in opened.call_args_list], files)
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * 24)

    def test_system_extension_reads_overlap_and_finish_before_remaining_migrations(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        library = self.root / 'System/Library'
        extensions = [library / f'PlugIns/{name}.appex/Info.plist' for name in ('One', 'Two')]
        other = library / 'DataClassMigrators/Other.migrator/Info.plist'
        for info in [*extensions, other]:
            info.parent.mkdir(parents=True)
            info.touch()
        barrier = threading.Barrier(2, timeout=2)
        completed = []

        def warm(path):
            if path in extensions:
                barrier.wait()
            else:
                self.assertCountEqual(completed, extensions)
            completed.append(path)
            return True

        with mock.patch.dict(read.__globals__, warm_file=warm):
            read(self.root)
        self.assertCountEqual(completed, [*extensions, other])

    def test_system_extension_manifests_follow_app_and_migrator_reads(self):
        read = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-warm-app-metadata.py')))['read_metadata']
        library = self.root / 'System/Library'
        app = self.root / 'Applications/Maps.app/Info.plist'
        migrator = library / 'DataClassMigrators/CoreLocationMigrator.migrator'
        extensions = [library / 'ExtensionKit/Extensions/Example.appex/Info.plist',
                      library / 'PlugIns/Widget.appex/Info.plist']
        for path in [app, migrator / 'Info.plist', migrator / 'CoreLocationMigrator', *extensions,
                     library / 'PlugIns/Other.bundle/Info.plist', library / 'Other/Example.appex/Info.plist']:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        with mock.patch.object(pathlib.Path, 'open', autospec=True) as opened:
            self.assertEqual(read(self.root), 1)
            self.assertEqual([call.args[0] for call in opened.call_args_list],
                             [app, migrator / 'Info.plist', migrator / 'CoreLocationMigrator', *extensions])
            self.assertEqual(opened.return_value.__enter__.return_value.read.call_args_list, [mock.call(65536)] * 5)

    def test_metadata_read_follows_successful_discovery_and_preserves_selection_result(self):
        script = pathlib.Path(__file__).with_name('ios-ci-bootstrap.sh').read_text()
        start = script.index('select_for_bootstrap() {')
        select = script[start:script.index('\n}\n', start) + 3]
        chooser = self.root / 'scripts/maestro/select-ios-simulator.sh'
        chooser.parent.mkdir(parents=True)
        chooser.write_text("""#!/bin/bash
echo device
touch selected
exit "$STATUS"
""")
        chooser.chmod(0o755)
        fixture = select + """
ROOT_DIR=$PWD
CAPGO_MAESTRO_IOS_WAIT_FOR_ASSETS=1
run_with_timeout() {
  [[ -f selected && $1 == 2 && $4 == device ]] || return 98
  echo diagnostic
  touch warmed
  return 124
}
select_for_bootstrap
"""
        for runner, status in [('github-hosted', 0), ('github-hosted', 17), ('self-hosted', 0)]:
            for marker in ('selected', 'warmed'):
                (self.root / marker).unlink(missing_ok=True)
            result = subprocess.run(['bash', '-ec', fixture], cwd=self.root, capture_output=True, text=True,
                                    env=dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT=runner, STATUS=str(status)))
            self.assertEqual(result.returncode, status, result.stderr)
            self.assertEqual(result.stdout.strip(), '' if status else 'device')
            self.assertEqual((self.root / 'warmed').exists(), runner == 'github-hosted' and status == 0)

    def test_hosted_selection_overlaps_setup_but_boot_requires_assets(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='stage-assets')

    def test_asset_deadline_prevents_boot_when_setup_is_incomplete(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='missing-assets')

    def test_live_boot_excludes_jobs_before_waiting(self):
        self.run_bootstrap(prewarm=False, trim=True)

    def test_live_boot_waits_for_already_booted_device(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='selected')

    def test_live_boot_waits_for_selected_booting_device(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='booting')

    def test_live_boot_rejects_selected_shutdown_device(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='shutdown')

    def test_live_boot_rejects_failure_with_only_another_device_booted(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='other')

    def test_boot_rejects_unresponsive_ui_before_driver_start(self):
        self.run_bootstrap(prewarm=False, boot_state='ui-failure')

    def test_fast_ui_does_not_mask_slow_process_startup(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='slow-spawn')

    def test_failed_preference_read_stops_boot(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='read-failure')

    def test_slow_valid_ui_response_requires_a_responsive_sample(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='slow-ui')

    def test_boot_rejects_unknown_appearance_before_driver_start(self):
        self.run_bootstrap(prewarm=False, boot_state='ui-unknown')

    def test_live_boot_blocks_unresponsive_preferences(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='preferences-failure')

    def test_stalled_preference_write_fails_once(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='slow-write')
        self.assertEqual((self.root / 'calls').read_text().count('defaults write'), 1)

    def test_boot_and_readiness_probes_share_one_deadline(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='shared-deadline')

    def test_readiness_rejects_invalid_device_before_running_xcrun(self):
        tool = self.root / 'xcrun'
        tool.write_text('#!/bin/sh\ntouch "$HOME/called"\nexit 17\n')
        tool.chmod(0o755)
        script = pathlib.Path(__file__).with_name('ios-simulator-ready.py')
        valid = 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE'
        for args in ([], ['--help'], ['-' * 36], [valid + '\n'], [valid, '--help'], [valid.replace('-', '')]):
            with self.subTest(args=args):
                result = subprocess.run(['python3', str(script), *args], capture_output=True, text=True,
                                        env={**os.environ, 'HOME': str(self.root),
                                             'PATH': f'{self.root}:{os.environ["PATH"]}'}, timeout=5)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / 'called').exists())
                self.assertIn('expected one simulator UUID', result.stderr)

    def test_stalled_ui_probe_cannot_consume_the_boot_budget(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='stalled-ui')
        child = int((self.root / 'probe-child').read_text())
        try:
            with self.assertRaises(ProcessLookupError):
                os.kill(child, 0)
        finally:
            try:
                os.kill(child, signal.SIGKILL)
            except ProcessLookupError:
                pass

    def test_hosted_readiness_reuses_installed_simctl_after_boot(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        command = module['probe_command']
        with mock.patch.dict(os.environ, {}, clear=True), mock.patch.object(os, 'access') as access, \
                mock.patch.object(subprocess, 'check_output', return_value='/selected/Xcode\n') as select:
            self.assertEqual(command(), ('xcrun', 'simctl'))
            os.environ['GITHUB_ACTIONS'] = 'true'
            access.return_value = False
            self.assertEqual(command(), ('xcrun', 'simctl'))
            select.assert_not_called()
            access.return_value = True
            self.assertEqual(command(), (module['CORE_SIMCTL'],))
            self.assertEqual(os.environ['DEVELOPER_DIR'], '/selected/Xcode')
            os.environ['DEVELOPER_DIR'] = '/custom/Xcode'
            self.assertEqual(command(), (module['CORE_SIMCTL'],))
            self.assertEqual(os.environ['DEVELOPER_DIR'], '/custom/Xcode')
            select.assert_called_once()
            del os.environ['DEVELOPER_DIR']
            select.side_effect = subprocess.TimeoutExpired('xcode-select', 3)
            self.assertEqual(command(), ('xcrun', 'simctl'))
            self.assertNotIn('DEVELOPER_DIR', os.environ)

    def test_hosted_write_requires_consecutive_responsive_samples(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui']
        events = []
        samples = iter([True, False, True, False, True, True])

        def preflight(*_):
            events.append(next(samples))
            return events[-1]

        with mock.patch.dict(os.environ, CAPGO_MAESTRO_IOS_KEEP_DAEMONS='0', GITHUB_ACTIONS='true', CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'), mock.patch.dict(
            wait.__globals__, drain_boot_surge=lambda _: events.append('drain'),
            time=mock.Mock(monotonic=lambda: 0, sleep=lambda delay: events.append(f'pause {delay:g}')),
            deprioritize_simulator_background_services=lambda *, previous: events.append('priority'),
            ready_to_write=preflight, enable_reduce_motion=lambda _: events.append('write'),
            responsive_appearance=lambda _: True, responsive_preferences=lambda *_: True
        ):
            wait('device')
        self.assertEqual(events, [True, False, 'drain', 'priority', True, 'pause 2', False, 'pause 1', True, 'pause 2', True, 'write', 'pause 1'])

    def test_extraction_background_policy_preserves_nice(self):
        lower = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['lower_service_priority']
        with mock.patch.object(os, 'PRIO_DARWIN_PROCESS', 4, create=True), mock.patch.object(
            os, 'PRIO_DARWIN_BG', 4096, create=True
        ), mock.patch.object(os, 'setpriority') as priority:
            with mock.patch('builtins.print') as log:
                lower(14, 'STExtractionServ')
            log.assert_any_call('[bootstrap] requested simulator STExtractionServ background scheduling')
            expected = [mock.call(os.PRIO_PROCESS, 14, 19), mock.call(4, 14, 4096)]
            self.assertEqual(priority.call_args_list, expected)
            priority.reset_mock()
            priority.side_effect = [None, PermissionError()]
            with mock.patch('builtins.print') as log:
                lower(14, 'STExtractionServ')
            log.assert_any_call('[bootstrap] skipped simulator STExtractionServ background scheduling')
            log.assert_any_call('[bootstrap] lowered simulator STExtractionServ priority')
            self.assertEqual(priority.call_args_list, expected)

    def test_boot_scans_share_one_bootstatus_and_preserve_failure(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_boot']
        for runner, waits, scans in [('self-hosted', [0], 0), ('github-hosted', [0], 0),
                                     ('github-hosted', [subprocess.TimeoutExpired('bootstatus', 15)] * 2 + [17], 2)]:
            with self.subTest(runner=runner, scans=scans), mock.patch.dict(os.environ, clear=True, CAPGO_IOS_RUNNER_ENVIRONMENT=runner), \
                    mock.patch.object(subprocess, 'Popen') as launch, mock.patch.dict(
                        wait.__globals__, deprioritize_simulator_background_services=mock.Mock()):
                child = launch.return_value.__enter__.return_value
                child.wait.side_effect = waits
                self.assertEqual(wait('device'), waits[-1])
                expected_env = os.environ.copy() if runner == 'github-hosted' else None
                if expected_env is not None:
                    expected_env.setdefault('OS_ACTIVITY_MODE', 'disable')
                launch.assert_called_once_with(['xcrun', 'simctl', 'bootstatus', 'device'], env=expected_env,
                                               stdout=None if runner == 'github-hosted' else subprocess.DEVNULL)
                self.assertEqual(wait.__globals__['deprioritize_simulator_background_services'].call_count, scans)
                self.assertEqual(child.wait.call_args_list, [mock.call(timeout=15 if runner == 'github-hosted' else None)] * len(waits))

    def test_boot_scans_skip_only_successful_continuously_present_services(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_boot']
        base = '1 0 19 launchd_sim\n2 1 19 healthd\n3 1 19 diagnosticd\n'
        snapshots = [base, base + '4 1 19 healthd\n', '1 0 19 launchd_sim\n2 1 19 healthappd\n', base]
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.object(subprocess, 'Popen') as launch, \
                mock.patch.object(subprocess, 'check_output', side_effect=snapshots), \
                mock.patch.object(os, 'setpriority') as priority, \
                mock.patch.dict(wait.__globals__, request_background_scheduling=mock.Mock(
                    side_effect=[True, False] + [True] * 6)):
            child = launch.return_value.__enter__.return_value
            child.wait.side_effect = [subprocess.TimeoutExpired('bootstatus', 15)] * len(snapshots) + [0]
            self.assertEqual(wait('device'), 0)
            self.assertEqual([call.args[1] for call in priority.call_args_list], [2, 3, 3, 4, 2, 2, 3])

    def test_cached_guest_priority_is_rechecked_after_a_reset(self):
        adjust = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['deprioritize_simulator_background_services']
        base = '1 0 0 launchd_sim\n2 1 19 CalendarWidgetEx\n3 1 19 triald\n4 0 0 CalendarWidgetEx\n'
        reset = base.replace('2 1 19', '2 1 0')
        lower = mock.Mock(return_value=True)
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.dict(adjust.__globals__, lower_service_priority=lower), \
                mock.patch.object(subprocess, 'check_output', side_effect=[base, base, reset, base]):
            previous = set()
            for _ in range(4):
                previous = adjust(previous=previous)
        self.assertEqual(lower.call_args_list, [
            mock.call(2, 'CalendarWidgetEx'), mock.call(3, 'triald'), mock.call(2, 'CalendarWidgetEx'),
        ])

    def test_readiness_scans_reuse_only_continuous_successes(self):
        scan = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['scan_background_services']
        base = '1 0 19 launchd_sim\n2 1 19 CalendarWidgetEx\n3 1 19 triald\n'
        snapshots = [base, base, base.replace('triald', 'assetsd'), OSError(), base]
        lower = mock.Mock(side_effect=[True, False] + [True] * 6)
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.dict(scan.__globals__, lower_service_priority=lower), \
                mock.patch.object(subprocess, 'check_output', side_effect=snapshots):
            for _ in snapshots:
                scan()
        self.assertEqual(lower.call_args_list, [
            mock.call(2, 'CalendarWidgetEx'), mock.call(3, 'triald'), mock.call(3, 'triald'),
            mock.call(3, 'assetsd'), mock.call(2, 'CalendarWidgetEx'), mock.call(3, 'triald'),
        ])

    def test_hosted_driver_followup_scans_only_target_late_background_services(self):
        scan = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['scan_during_driver_startup']
        events = mock.Mock()
        with mock.patch.dict(scan.__globals__, deprioritize_simulator_background_services=events.adjust), \
                mock.patch.object(time, 'sleep', events.sleep), \
                mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'):
            scan()
            self.assertEqual(events.mock_calls, [])
            os.environ['CAPGO_IOS_RUNNER_ENVIRONMENT'] = 'github-hosted'
            scan()
            late_services = scan.__globals__['DRIVER_BACKGROUND_SERVICES']
            services = scan.__globals__['BACKGROUND_SERVICES']
            self.assertEqual(events.mock_calls, [mock.call.sleep(15), mock.call.adjust(services | late_services)]
                             + [mock.call.sleep(15), mock.call.adjust(late_services)] * 4)

    def test_cloud_domain_and_account_priority_only_targets_hosted_guest_in_boot_service_set(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        adjust = module['deprioritize_simulator_background_services']
        snapshot = ('1 0 19 launchd\n2 1 19 launchd_sim\n3 1 19 cloudd\n4 2 19 cloudd\n5 2 19 cloudd_helper\n'
                    '6 2 19 nsurlsessiond\n7 2 19 apsd\n8 2 19 trustd\n9 1 19 swcd\n10 2 19 swcd\n11 2 19 swcd_helper\n'
                    '12 1 19 AccountSubscribe\n13 2 19 AccountSubscribe\n14 2 19 AccountSubscribeX\n15 2 19 accountsd')
        background = mock.Mock(return_value=True)
        with mock.patch.dict(adjust.__globals__, request_background_scheduling=background), \
                mock.patch.object(subprocess, 'check_output', return_value=snapshot), \
                mock.patch.object(os, 'setpriority') as priority, \
                mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'):
            adjust()
            os.environ['CAPGO_IOS_RUNNER_ENVIRONMENT'] = 'github-hosted'
            adjust(module['DRIVER_BACKGROUND_SERVICES'])
            priority.assert_not_called()
            adjust()
            self.assertEqual(priority.call_args_list, [mock.call(os.PRIO_PROCESS, pid, 19) for pid in (4, 10, 13)])
            self.assertEqual(background.call_args_list, [mock.call(4), mock.call(10), mock.call(13)])

    def test_pairing_priority_only_targets_simulator_children_in_both_stages(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        adjust = module['deprioritize_simulator_background_services']
        snapshot = '1 0 19 launchd\n2 1 19 launchd_sim\n3 1 19 pairedsyncd\n4 2 19 pairedsyncd_alt\n5 2 19 pairedsyncd\n6 2 19 App\n7 2 19 com.apple.WebKit'
        for stage in ('BACKGROUND_SERVICES', 'DRIVER_BACKGROUND_SERVICES'):
            background = mock.Mock(return_value=True)
            with self.subTest(stage=stage), mock.patch.object(os, 'setpriority') as priority, \
                    mock.patch.dict(adjust.__globals__, request_background_scheduling=background), \
                    mock.patch.object(subprocess, 'check_output', return_value=snapshot), \
                    mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
                adjust(module[stage])
                priority.assert_called_once_with(os.PRIO_PROCESS, 5, 19)
                background.assert_called_once_with(5)

    def test_health_priority_only_targets_simulator_children_in_both_stages(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        adjust = module['deprioritize_simulator_background_services']
        snapshot = '1 0 19 launchd\n2 1 19 launchd_sim\n3 1 19 healthd\n4 1 19 healthappd\n5 2 19 healthd\n6 2 19 healthappd\n7 2 19 Health'
        for stage in ('BACKGROUND_SERVICES', 'DRIVER_BACKGROUND_SERVICES'):
            background = mock.Mock(return_value=True)
            with self.subTest(stage=stage), mock.patch.object(os, 'setpriority') as priority, \
                    mock.patch.dict(adjust.__globals__, request_background_scheduling=background), \
                    mock.patch.object(subprocess, 'check_output', return_value=snapshot), \
                    mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
                adjust(module[stage])
                self.assertEqual(priority.call_args_list, [mock.call(os.PRIO_PROCESS, pid, 19) for pid in (5, 6)])
                self.assertEqual(background.call_args_list, [mock.call(5), mock.call(6)])

    def test_late_widgets_are_scoped_to_simulator_children_through_driver_startup(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        adjust = module['deprioritize_simulator_background_services']
        snapshot = ('1 0 19 launchd\n2 1 19 launchd_sim\n3 1 19 HealthMedication\n4 2 19 HealthMedication\n'
                    '5 1 19 HealthMentalHeal\n6 2 19 HealthMentalHeal\n7 1 19 ShortcutsWidgetE\n8 2 19 ShortcutsWidgetE\n'
                    '9 2 19 Health\n10 2 19 Shortcuts\n11 2 19 chronod\n12 2 19 HealthMedicationX\n'
                    '13 1 19 HealthCycleTrack\n14 2 19 HealthCycleTrack\n15 2 19 HealthCycleTrackX\n'
                    '16 1 19 PhotosReliveWidg\n17 2 19 PhotosReliveWidg\n18 2 19 PhotosReliveWidgX\n19 2 19 Photos\n'
                    '20 1 19 SleepWidgetExten\n21 2 19 SleepWidgetExten\n22 2 19 SleepWidgetExtenX\n'
                    '23 1 19 HealthBalanceWid\n24 2 19 HealthBalanceWid\n25 2 19 HealthBalanceWidX')
        for stage in ('BACKGROUND_SERVICES', 'DRIVER_BACKGROUND_SERVICES'):
            with self.subTest(stage=stage), mock.patch.object(os, 'setpriority') as priority, \
                    mock.patch.dict(adjust.__globals__, request_background_scheduling=mock.Mock()) as scope, \
                    mock.patch.object(subprocess, 'check_output', return_value=snapshot), \
                    mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
                adjust(module[stage])
                self.assertEqual(priority.call_args_list, [mock.call(os.PRIO_PROCESS, pid, 19) for pid in (4, 6, 8, 14, 17, 21, 24)])
                self.assertEqual(scope['request_background_scheduling'].call_args_list, [mock.call(pid) for pid in (4, 6, 8, 14, 17, 21, 24)])

    def test_boot_and_driver_scans_ignore_host_services_and_reserve_assistant_changes_for_driver(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        adjust = module['deprioritize_simulator_background_services']
        snapshot = ('1 0 19 launchd\n2 1 19 launchd_sim\n3 1 19 Unity2025Poster\n4 2 19 Unity2025Poster\n'
                    '5 2 19 SpringBoard\n6 2 19 PosterBoard\n7 2 19 MercuryPosterExt\n8 2 19 OtherPoster\n9 2 19 diagnosticd\n'
                    '10 1 19 assistantd\n11 1 19 assistant_servic\n12 2 19 assistantd\n13 2 19 assistant_servic\n'
                    '14 2 19 assistant_other\n15 2 19 MTLCompilerServi\n16 1 19 MercuryPosterExt')
        for stage, expected, background_pids in (
            ('BACKGROUND_SERVICES', [4, 7, 9], [4, 7, 9]),
            ('DRIVER_BACKGROUND_SERVICES', [4, 7, 12, 13], [4, 7]),
        ):
            background = mock.Mock(return_value=True)
            with self.subTest(stage=stage), mock.patch.object(os, 'setpriority') as priority, \
                    mock.patch.dict(adjust.__globals__, request_background_scheduling=background), \
                    mock.patch.object(subprocess, 'check_output', return_value=snapshot), \
                    mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
                adjust(module[stage])
                self.assertEqual(priority.call_args_list, [mock.call(os.PRIO_PROCESS, pid, 19) for pid in expected])
                self.assertEqual(background.call_args_list, [mock.call(pid) for pid in background_pids])

    def test_background_priority_is_limited_to_hosted_simulator_children(self):
        adjust = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['deprioritize_simulator_background_services']
        snapshot = ('1 0 19 launchd\n2 1 19 amsengagementd\n3 1 19 launchd_sim\n4 3 19 amsengagementd\n'
                    '5 3 19 diagnosticd\n6 3 19 other process\n7 9 19 amsengagementd\n0 3 19 amsengagementd\n8 1 19 diagnosticd\n'
                    '9 1 19 mobileassetd\n10 3 19 mobileassetd\n11 3 19 mobileassetd2\n'
                    '12 3 19 MobileCal\n13 3 19 PeopleWidget_iOS\n14 3 19 STExtractionServ\n'
                    '15 1 19 MobileCal\n16 1 19 PeopleWidget_iOS\n17 1 19 STExtractionServ\n18 3 19 MobileCalendar\n'
                    '19 3 19 NewsTag\n20 3 19 CalendarWidgetEx\n21 3 19 BatteriesAvocado\n'
                    '22 1 19 NewsTag\n23 1 19 CalendarWidgetEx\n24 1 19 BatteriesAvocado\n'
                    '25 3 19 SpringBoard\n26 3 19 PosterBoard\n27 3 19 chronod\n28 3 19 extensionkitserv\n'
                    '29 3 19 AMDEngagementExt\n30 1 19 AMDEngagementExt\n31 3 19 AMDEngagementEx\n32 1 19 WeatherWidget\n'
                    '33 3 19 SleepWidgetExten\n34 1 19 SleepWidgetExten\n35 3 19 SleepWidget\n'
                    '36 3 19 com.apple.MapKit\n37 1 19 com.apple.MapKit\n38 3 19 NewsToday2\n39 1 19 NewsToday2\n'
                    '40 3 19 ScreenTimeWidget\n41 1 19 ScreenTimeWidget\n42 3 19 ScreenTime\n'
                    '43 3 19 GeneralMapsWidge\n44 1 19 GeneralMapsWidge\n45 3 19 HealthBalanceWid\n46 1 19 HealthBalanceWid\n'
                    '47 3 19 FitnessWidget\n48 1 19 FitnessWidget\n49 3 19 Fitness\n50 3 19 HealthBalance\n'
                    '51 3 19 HealthMentalHeal\n52 1 19 HealthMentalHeal\n'
                    '53 3 19 assetsd\n54 1 19 assetsd\n55 3 19 triald\n56 1 19 triald\n'
                    '57 3 19 AegirPoster\n58 1 19 AegirPoster\n59 3 19 nanotimekitcompa\n60 1 19 nanotimekitcompa\n'
                    '61 3 19 WatchEnrollmentS\n62 1 19 WatchEnrollmentS\n63 3 19 WatchEnrollment\n'
                    '64 3 19 searchd\n65 1 19 searchd\n66 3 19 searchd_helper\n67 3 19 PeopleWidget_iOS2\n'
                    '68 3 19 parsecd\n69 1 19 parsecd\n70 3 19 parsecd_helper')
        # macOS ps pads the final ucomm column, including launchd_sim.
        snapshot = ''.join(f'{pid:>5} {parent:>5} {name:<16}\n'
                           for pid, parent, name in (row.split(maxsplit=2) for row in snapshot.splitlines()))
        background = mock.Mock(return_value=False)
        with mock.patch.dict(adjust.__globals__, request_background_scheduling=background), mock.patch.object(
            subprocess, 'check_output', return_value=snapshot
        ) as ps, mock.patch.object(
            os, 'setpriority'
        ) as priority, mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'):
            adjust()
            ps.assert_not_called()
            os.environ['CAPGO_IOS_RUNNER_ENVIRONMENT'] = 'github-hosted'
            adjust()
            ps.assert_called_once_with(['/bin/ps', '-A', '-o', 'pid=,ppid=,nice=,ucomm='], text=True, timeout=3)
            # Exclude host engagement, diagnostics and asset services (2, 8, 9).
            self.assertEqual(background.call_args_list, [mock.call(pid) for pid in (4, 5, 10, 12, 13, 14, 20, 33, 36, 38, 40, 43, 45, 47, 51, 53, 55, 57, 59, 61, 64, 68)])
            expected = [mock.call(os.PRIO_PROCESS, pid, 19) for pid in (4, 5, 10, 12, 13, 14, 19, 20, 21, 29, 33, 36, 38, 40, 43, 45, 47, 51, 53, 55, 57, 59, 61, 64, 68)]
            self.assertEqual(priority.call_args_list, expected)
            priority.reset_mock()
            priority.side_effect = [ProcessLookupError()] + [None] * (len(expected) - 1)
            adjust()
            self.assertEqual(priority.call_args_list, expected)
            ps.side_effect = subprocess.TimeoutExpired('ps', 3)
            adjust()
            self.assertEqual(priority.call_count, len(expected))

    def test_boot_surge_ends_on_stable_load_or_first_window(self):
        drain = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['drain_boot_surge']
        for loads, elapsed, pauses in [([250, 300, 290], 0, 2), ([400, 400], 0, 1),
                                       ([200, 300], 50, 1), ([200], 59, 0), ([OSError()], 0, 0)]:
            clock = mock.Mock()
            clock.monotonic.side_effect = lambda: elapsed + 6 * clock.sleep.call_count
            values = [(load, 0, 0) if isinstance(load, int) else load for load in loads]
            with self.subTest(loads=loads), mock.patch.dict(drain.__globals__, time=clock), mock.patch.object(
                os, 'getloadavg', side_effect=values
            ):
                drain(0)
                self.assertEqual(clock.sleep.call_args_list, [mock.call(6)] * pauses)

    def test_long_boot_reserves_time_for_probes_and_confirmation(self):
        drain = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['drain_boot_surge']
        for remaining, pauses in [(17, 0), (60, 0), (72, 0), (90, 0), (102, 1), (120, 4), (150, 9)]:
            clock = mock.Mock()
            clock.monotonic.side_effect = lambda: 2.41 + 6 * clock.sleep.call_count
            with self.subTest(remaining=remaining), mock.patch.dict(drain.__globals__, time=clock), mock.patch.dict(
                os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS=str(remaining), CAPGO_IOS_SELECTION_SECONDS='0'
            ), mock.patch.object(os, 'getloadavg', side_effect=[(i, 0, 0) for i in range(10)]):
                drain(0)
                self.assertEqual(clock.sleep.call_args_list, [mock.call(6)] * pauses)

    def test_slow_selection_reclaims_only_optional_surge_time(self):
        drain = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['drain_boot_surge']
        for selection, pauses in [(10, 8), (60, 8), (90, 3), (120, 0), (150, 0)]:
            clock = mock.Mock()
            clock.monotonic.side_effect = lambda: 6 + 6 * clock.sleep.call_count
            with self.subTest(selection=selection), mock.patch.dict(drain.__globals__, time=clock), mock.patch.dict(
                os.environ, CAPGO_IOS_SELECTION_SECONDS=str(selection)
            ), mock.patch.object(os, 'getloadavg', side_effect=[(i, 0, 0) for i in range(10)]):
                drain(0)
                self.assertEqual(clock.sleep.call_args_list, [mock.call(6)] * pauses)

    def test_hosted_readback_stalls_yield_without_repeating_the_write(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui']
        events = mock.Mock()
        events.read.side_effect = [False, True, False, True, True]
        events.ui.side_effect = [False, True, True, True, True]
        with mock.patch.dict(os.environ, CAPGO_MAESTRO_IOS_KEEP_DAEMONS='0'), mock.patch.dict(
            wait.__globals__, wait_for_preflight=lambda *_: 0, enable_reduce_motion=lambda _: events.write(),
            responsive_appearance=lambda _: events.ui(), responsive_preferences=lambda *_: events.read(),
            time=mock.Mock(sleep=events.pause, monotonic=lambda: 0)
        ):
            wait('device')
        self.assertEqual(events.mock_calls, [
            mock.call.write(), mock.call.read(), mock.call.pause(1), mock.call.ui(), mock.call.pause(1),
            mock.call.ui(), mock.call.read(), mock.call.pause(1), mock.call.ui(), mock.call.read(), mock.call.pause(1),
            mock.call.ui(), mock.call.read(), mock.call.pause(1), mock.call.ui(), mock.call.read(),
        ])

    def test_hosted_readback_checks_guest_first_and_charges_ui_to_round(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        events = []
        reads = iter([False, False, True, True, True, True, True])
        appearances = iter([(0, True), (3, True), (0, False), (0, True), (0, True)])

        def read(*_):
            events.append('read')
            return next(reads)

        def appearance(_):
            events.append('ui')
            duration, ready = next(appearances)
            clock.monotonic.return_value += duration
            return ready

        with mock.patch.dict(os.environ, CAPGO_MAESTRO_IOS_KEEP_DAEMONS='0', CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                             GITHUB_ACTIONS='true'), mock.patch.dict(
            wait.__globals__, wait_for_preflight=lambda *_: 0, enable_reduce_motion=lambda _: events.append('write'),
            time=clock, responsive_appearance=appearance, responsive_preferences=read,
            deprioritize_simulator_background_services=mock.Mock(),
        ):
            wait('device')
        self.assertEqual(events, ['write', 'read', 'read'] + ['read', 'ui'] * 5)

    def test_before_launch_rechecks_without_writing(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        wait = module['wait_before_launch']
        check = mock.Mock(side_effect=[True, False, True, True])
        write = mock.Mock()
        with mock.patch.dict(wait.__globals__, confirm_readback=check, enable_reduce_motion=write,
                             time=mock.Mock(monotonic=lambda: 0), deprioritize_simulator_background_services=mock.Mock()):
            wait('device')
        write.assert_not_called()
        self.assertEqual(check.call_args_list, [mock.call('device', True)] * 4)

    def test_stalled_readbacks_scan_without_rewriting_or_delaying_confirmation(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        write = mock.Mock()
        scans = []
        replies = iter([(0, False), (14, False), (15, False), (31, True), (33, True)])

        def read(*_):
            now, ready = next(replies)
            clock.monotonic.return_value = now
            return ready

        with mock.patch.dict(os.environ, CAPGO_MAESTRO_IOS_KEEP_DAEMONS='0', GITHUB_ACTIONS='true'), mock.patch.dict(
            wait.__globals__, wait_for_preflight=lambda *_: 0, enable_reduce_motion=write, time=clock,
            responsive_appearance=lambda _: True, responsive_preferences=read,
            deprioritize_simulator_background_services=lambda *, previous: scans.append(clock.monotonic()),
        ):
            wait('device')
        write.assert_called_once_with('device')
        self.assertEqual(scans, [0, 15])
        self.assertEqual(clock.sleep.call_args_list, [mock.call(1)] * 4)

    def test_hosted_readback_recovery_spaces_starts_and_charges_scan_time(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_confirmations']
        for runner, expected in [('github-hosted', [1, 3, 5, 7.25, 9.25]), ('self-hosted', [1, 2.5, 4.25, 6.5, 8.125])]:
            clock = mock.Mock()
            clock.monotonic.return_value = 0
            starts = []
            replies = iter([(0.5, False), (0.75, True), (1.25, False), (0.625, True), (0.625, True)])

            def advance(seconds):
                clock.monotonic.return_value += seconds

            def check(*_):
                starts.append(clock.monotonic())
                elapsed, ready = next(replies)
                advance(elapsed)
                return ready

            clock.sleep.side_effect = advance
            with self.subTest(runner=runner), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT=runner, GITHUB_ACTIONS='true'
            ), mock.patch.dict(wait.__globals__, time=clock, confirm_readback=check,
                               deprioritize_simulator_background_services=lambda *, previous: advance(0.25)):
                wait('device', True, 2, 1)
                self.assertEqual(starts, expected)

    def test_short_boot_trims_only_failed_readback_pauses_and_keeps_both_confirmations(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_confirmations']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        starts = []
        replies = iter([(0.625, False), (0.5, False), (0.625, True), (0.625, True)])

        def advance(seconds):
            clock.monotonic.return_value += seconds

        def check(*_):
            starts.append(clock.monotonic())
            elapsed, ready = next(replies)
            advance(elapsed)
            return ready

        clock.sleep.side_effect = advance
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                             CAPGO_IOS_BOOT_REMAINING_SECONDS='77', GITHUB_ACTIONS='true'), mock.patch.dict(
            wait.__globals__, time=clock, READINESS_STARTED=0, confirm_readback=check,
            deprioritize_simulator_background_services=lambda *, previous: advance(0.25)
        ):
            wait('device', True, 2, 0)
        self.assertEqual(starts, [1, 2.625, 4.125, 6.125])

    def test_stalled_confirmation_rescans_during_quiet_time_only_in_short_window(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_confirmations']
        for remaining, expected in [('58', [0, 6.5]), ('120', [0])]:
            clock = mock.Mock()
            clock.monotonic.return_value = 0
            scans = []
            replies = iter([False] * 4 + [True, True])

            def advance(seconds):
                clock.monotonic.return_value += seconds

            def check(*_):
                advance(0.625)
                return next(replies)

            def scan(*, previous):
                scans.append(clock.monotonic())
                advance(0.25)

            clock.sleep.side_effect = advance
            with self.subTest(remaining=remaining), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                CAPGO_IOS_BOOT_REMAINING_SECONDS=remaining, GITHUB_ACTIONS='true'
            ), mock.patch.dict(wait.__globals__, time=clock, READINESS_STARTED=0, confirm_readback=check,
                               deprioritize_simulator_background_services=scan):
                wait('device', True, 2, 0)
                self.assertEqual(scans, expected)
                self.assertEqual(clock.monotonic(), 10.125 if remaining == '58' else 11.625)

    def test_fast_ui_cannot_mask_slow_hosted_readback(self):
        check = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['responsive_preferences']
        for hosted, duration, expected in [(True, 1.28, False), (True, 1, False), (True, 0.85, True), (False, 1.28, True)]:
            clock = mock.Mock(monotonic=mock.Mock(side_effect=[0.25, 0.25 + duration]))
            with self.subTest(hosted=hosted, duration=duration), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'
            ), mock.patch.dict(
                check.__globals__, time=clock, sample=lambda *_: '1'
            ):
                self.assertEqual(check('device', 0, hosted), expected)

    def test_github_hosted_readback_requires_preflight_headroom(self):
        check = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['responsive_preferences']
        for duration, expected in [(0.96, False), (0.81, False), (0.5, False), (0.49, True)]:
            clock = mock.Mock(monotonic=mock.Mock(side_effect=[0, duration]))
            with self.subTest(duration=duration), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'
            ), mock.patch.dict(check.__globals__, time=clock, sample=lambda *_: '1'):
                self.assertEqual(check('device', 0, True), expected)

    def test_hosted_preflight_starts_guest_before_ui_and_reaps_stalls(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        events = []
        child = mock.MagicMock()
        child.__enter__.side_effect = lambda: events.append('guest') or child
        child.communicate.side_effect = subprocess.TimeoutExpired('simctl', 3)
        worker = mock.Mock()
        worker.submit.side_effect = lambda *_: events.append('ui') or mock.Mock(result=lambda: True)
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            ready.__globals__, SIMCTL=('simctl',)
        ), mock.patch.object(subprocess, 'Popen', return_value=child):
            self.assertFalse(ready('device', time.monotonic(), worker))
        self.assertEqual(events, ['guest', 'ui'])
        child.kill.assert_called_once()
        child.__exit__.assert_called_once()
        self.assertLessEqual(child.communicate.call_args.kwargs['timeout'], 3)

    def test_hosted_preflight_rejects_missing_ui_submission(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            ready.__globals__, sample=mock.Mock(return_value='ok')
        ), self.assertRaisesRegex(RuntimeError, 'did not submit the simulator UI probe'):
            ready('device', time.monotonic(), mock.Mock())

    def test_hosted_preflight_gives_both_clients_the_full_pair_window(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        caller = threading.current_thread()
        started = threading.Barrier(2, timeout=1)
        threads = {}

        def probe(name, result):
            threads[name] = threading.current_thread()
            started.wait()
            return result

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            ready.__globals__, responsive_appearance=lambda _: probe('ui', True),
            sample=lambda *_, after_launch: (after_launch(), probe('preferences', 'ok'))[1], time=mock.Mock(monotonic=lambda: 0.48)
        ), ThreadPoolExecutor(max_workers=1) as worker:
            self.assertTrue(ready('device', 0, worker))
        self.assertIs(threads['preferences'], caller)
        self.assertIsNot(threads['ui'], caller)

    def test_preflight_reserves_time_for_write_and_readback(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        def sample(*_, after_launch=None):
            if after_launch:
                after_launch()
            return 'ok'

        with mock.patch.dict(ready.__globals__, responsive_appearance=lambda _: True, sample=sample,
                             time=mock.Mock(monotonic=mock.Mock(return_value=10))), ThreadPoolExecutor(max_workers=1) as worker:
            self.assertFalse(ready('device', 8.61, worker))
            self.assertFalse(ready('device', 9, worker))
            with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'):
                self.assertTrue(ready('device', 9.09, worker))
            with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
                self.assertFalse(ready('device', 9.34, worker))
                self.assertFalse(ready('device', 9.50, worker))
                self.assertTrue(ready('device', 9.51, worker))

    def test_disabled_motion_setting_fails_boot_after_one_write(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='wrong-readback')
        self.assertEqual((self.root / 'calls').read_text().count('defaults write'), 1)

    def test_preflight_signals_only_double_stalls_for_recovery(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        for ui, prefs in ((False, None), (False, 'ok'), (True, None), (True, 'ok')):
            with self.subTest(ui=ui, prefs=prefs), mock.patch.dict(
                ready.__globals__, responsive_appearance=mock.Mock(return_value=ui), sample=mock.Mock(return_value=prefs)
            ), mock.patch.object(time, 'sleep') as pause, ThreadPoolExecutor(max_workers=1) as worker:
                result = ready('device', time.monotonic(), worker)
                if not ui and prefs is None:
                    self.assertIsNone(result)
                else:
                    self.assertEqual(result, ui and prefs is not None)
                pause.assert_not_called()

    def test_double_stall_suspends_spawns_until_ui_recovery(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        probes = mock.Mock()
        probes.pair.side_effect = [True, None, True, True, False, True, True, True]
        probes.ui.side_effect = [False, False, True]
        with mock.patch.dict(wait.__globals__, ready_to_write=lambda *_: probes.pair(),
                             responsive_appearance=lambda _: probes.ui(), drain_boot_surge=lambda *args, **kwargs: None), mock.patch.object(time, 'monotonic', return_value=0), \
                mock.patch.object(time, 'sleep') as pause:
            wait('device', 2)
        self.assertEqual(probes.mock_calls, [
            mock.call.pair(), mock.call.pair(), mock.call.ui(), mock.call.ui(), mock.call.ui(),
            mock.call.pair(), mock.call.pair(), mock.call.pair(),
            mock.call.pair(), mock.call.pair(), mock.call.pair(),
        ])
        self.assertEqual(pause.call_args_list, [
            mock.call(3), mock.call(1), mock.call(1), mock.call(2), mock.call(2), mock.call(1), mock.call(2), mock.call(2),
        ])

    def test_fast_recovery_pairs_keep_two_seconds_between_starts(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 10
        starts = []
        durations = iter([None, 0.75, 0.5, 0.25])

        def pair(_, started, worker):
            starts.append(started)
            duration = next(durations)
            if duration is None:
                return None
            clock.monotonic.return_value += duration
            return True

        def advance(delay):
            clock.monotonic.return_value += delay

        clock.sleep.side_effect = advance
        with mock.patch.dict(wait.__globals__, ready_to_write=pair, recover_preflight=mock.Mock(), time=clock):
            self.assertEqual(wait('device', 2), 14)
        self.assertEqual(starts, [10, 10, 12, 14])
        self.assertEqual(clock.sleep.call_args_list, [mock.call(1.25), mock.call(1.5)])

    def test_hosted_near_misses_keep_recovery_cadence_without_counting_as_ready(self):
        pace = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['pace_slow_pairs']
        clock = mock.Mock()
        with mock.patch.dict(pace.__globals__, time=clock), mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
            for elapsed, pause in [(0.5, 1.5), (0.65, 1.35), (1, 2), (1.25, 1.75)]:
                with self.subTest(elapsed=elapsed):
                    clock.monotonic.return_value = elapsed
                    self.assertEqual(pace(False, 2, True, 2, 0), 3)
                    clock.sleep.assert_called_once_with(pause)
                    clock.sleep.reset_mock()

    def test_probe_window_counts_elapsed_time_and_selection_overrun(self):
        with mock.patch.object(time, 'monotonic', return_value=100) as now, mock.patch.dict(
            os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='92', CAPGO_IOS_SELECTION_SECONDS='62',
            CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'
        ):
            module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
            pause = module['isolated_read_pause']
            self.assertEqual(pause(6, 0.625), 2.375)
            now.return_value += 2.81
            self.assertEqual(pause(6, 0.625), 0.75)
            self.assertTrue(module['should_isolate_guest'](4, 0, 2))
            del os.environ['CAPGO_IOS_BOOT_REMAINING_SECONDS']
            self.assertEqual(pause(6, 0.625), 2.375)

    def test_long_boot_trims_only_optional_backoff_for_hosted_near_misses(self):
        pace = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['pace_recovery_sample']
        clock = mock.Mock()
        with mock.patch.dict(pace.__globals__, READINESS_STARTED=0, time=clock), mock.patch.dict(
            os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS='65'
        ):
            clock.monotonic.return_value = 0.625
            pace(0, 3, slow_pairs=3)
            clock.monotonic.return_value = 1.25
            pace(0, 3, slow_pairs=3)
            clock.monotonic.return_value = 0.375
            pace(0, 2)
            os.environ['CAPGO_IOS_BOOT_REMAINING_SECONDS'] = '90'
            clock.monotonic.return_value = 0.625
            pace(0, 3, slow_pairs=3)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (1, 1.75, 1.625, 1.375)])

    def test_slow_hosted_pairs_suspend_ui_until_preferences_recover(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        events = []
        pairs = iter([False] * 3 + [True] * 3)
        reads = iter([(3, None), (0.75, 'ok'), (0.5, 'ok'), (0.4, 'ok')])

        def pair(*_):
            events.append('pair')
            return next(pairs)

        def read(*args):
            self.assertEqual(args, ('spawn', 'device', 'defaults', 'read', '-g'))
            events.append('read')
            elapsed, result = next(reads)
            clock.monotonic.return_value += elapsed
            return result

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            wait.__globals__, ready_to_write=pair, recover_preflight=lambda *_: 3, sample=read, READINESS_STARTED=0, time=clock,
            scan_background_services=lambda: events.append('scan') or 18
        ):
            wait('device', 2)
        self.assertEqual(events, ['pair'] * 3 + ['read', 'scan', 'read', 'read', 'read'] + ['pair'] * 3)

    def test_short_boot_window_limits_only_subsecond_isolated_backoff(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        # A slow selection can leave less foreground time than the boot supervisor reports.
        for remaining, selection, pauses in [
            ('70', '0', (1, 1, 1, 2, 0.5, 1.625)), ('120', '60', (1, 1, 2.25, 2, 2.5, 1)),
            ('122', '62', (1, 1, 2.25, 2, 2.5, 1)), ('92', '83', (1, 1, 1, 2, 0.5, 1.625)),
        ]:
            clock = mock.Mock()
            clock.monotonic.return_value = 0
            durations = iter([0.75, 0.75, 0.75, 1, 0.5, 0.375])

            def read(*_):
                clock.monotonic.return_value += next(durations)
                return 'ok'

            with self.subTest(remaining=remaining, selection=selection), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS=remaining,
                CAPGO_IOS_SELECTION_SECONDS=selection
            ), mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock, sample=read):
                recover('device', None)
                self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in pauses])

    def test_sustained_isolated_backoff_has_no_cliff_at_750_ms(self):
        pause = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['isolated_read_pause']
        with mock.patch.dict(os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='88', CAPGO_IOS_SELECTION_SECONDS='57',
                             CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
            for milliseconds, expected in [(500, 0.5), (625, 0.75), (740, 0.98), (750, 1), (760, 1.04), (875, 1.5), (1000, 2), (1250, 1.75)]:
                self.assertAlmostEqual(pause(6, milliseconds / 1000), expected)
            self.assertEqual(pause(5, 0.875), 1)
            os.environ['CAPGO_IOS_BOOT_REMAINING_SECONDS'] = '90'
            self.assertEqual(pause(6, 0.75), 2.25)

    def test_short_window_restores_spacing_during_persistent_guest_stalls(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        durations = iter([0.625] * 5 + [0.875, 0.75, 0.375])

        def read(*_):
            clock.monotonic.return_value += next(durations)
            return 'ok'

        with mock.patch.dict(os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='60', CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock, sample=read):
            recover('device', None)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (0.75, 0.75, 0.75, 0.75, 0.75, 1.5, 1, 1.625)])

    def test_short_window_paces_near_misses_without_crediting_them(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        durations = iter([1] * 5 + [0.625, 0.5, 0.75, 0.625, 0.375])

        def read(*_):
            clock.monotonic.return_value += next(durations)
            return 'ok'

        with mock.patch.dict(os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='62', CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock, sample=read):
            recover('device', None)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (1, 1, 2, 2, 2, 0.75, 0.5, 1, 0.75, 1.625)])

    def test_prolonged_near_misses_ramp_back_to_full_spacing(self):
        pause = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['isolated_read_pause']
        with mock.patch.dict(os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='71', CAPGO_IOS_SELECTION_SECONDS='48',
                             CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'):
            for elapsed, spacing in [(0.49, 1), (0.50, 1.5), (0.51, 1.51), (0.625, 1.625), (0.75, 2), (0.875, 2.5), (1, 3), (1.25, 3)]:
                self.assertAlmostEqual(elapsed + pause(14, elapsed), spacing)
            os.environ['CAPGO_IOS_BOOT_REMAINING_SECONDS'] = '200'
            self.assertAlmostEqual(0.51 + pause(14, 0.51), 3)

    def test_prolonged_guest_misses_track_latency_until_recovery(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        starts = []
        durations = iter([0.625] * 9 + [1, 0.875, 0.75, 0.625, 0.375, 0.625, 0.375])

        def advance(seconds):
            clock.monotonic.return_value += seconds

        def read(*_):
            starts.append(clock.monotonic())
            advance(next(durations))
            return 'ok'

        clock.sleep.side_effect = advance
        with mock.patch.dict(os.environ, CAPGO_IOS_BOOT_REMAINING_SECONDS='75', CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), \
                mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock, sample=read):
            recover('device', None)
            recover('device', None)
        self.assertEqual(len(starts), 16)
        self.assertEqual([b - a for a, b in zip(starts, starts[1:])], [1.375] * 9 + [3, 2.5, 2, 1.625, 2, 1.375])

    def test_rejoining_ui_after_sustained_misses_charges_scan_to_recovery_spacing(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        for misses, expected in [(2, 1), (3, 2)]:
            clock = mock.Mock()
            clock.monotonic.return_value = 0

            def advance(seconds):
                clock.monotonic.return_value += seconds

            clock.sleep.side_effect = advance
            durations = iter([0.5] * misses + [0.4375])
            with self.subTest(misses=misses), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS='69'
            ), mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock,
                               sample=lambda *_: advance(next(durations)) or 'ok',
                               scan_background_services=lambda: advance(0.25) or 20):
                next_scan = misses + 0.25
                self.assertEqual(recover('device', next_scan), 20)
                self.assertEqual(clock.monotonic(), misses + expected)

    def test_short_window_rescans_during_sustained_isolated_misses_without_extra_sleep(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        for remaining, expected in [('45', [8]), ('120', [16.25])]:
            clock = mock.Mock()
            clock.monotonic.return_value = 0
            scans = []
            durations = iter([1] * 6 + [0.25])

            def advance(seconds):
                clock.monotonic.return_value += seconds

            def read(*_):
                advance(next(durations))
                return 'ok'

            def scan(*, previous):
                scans.append(clock.monotonic())
                advance(0.25)

            clock.sleep.side_effect = advance
            with self.subTest(remaining=remaining), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS=remaining
            ), mock.patch.dict(recover.__globals__, READINESS_STARTED=0, time=clock, sample=read, deprioritize_simulator_background_services=scan):
                recover('device', 15)
                self.assertEqual(scans, expected)
                self.assertEqual(clock.monotonic(), 18 if remaining == '45' else 17.25)

    def test_isolated_reads_back_off_under_sustained_load_and_charge_scan_time(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preference_recovery']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        starts = []
        durations = iter([0.75, 0.5, 0.625, 3, 0.375])

        def advance(seconds):
            clock.monotonic.return_value += seconds

        def read(*_):
            starts.append(clock.monotonic())
            elapsed = next(durations)
            advance(elapsed)
            return None if elapsed == 3 else 'ok'

        def scan():
            advance(0.25)
            return 20

        clock.sleep.side_effect = advance
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS='120'), mock.patch.dict(
            recover.__globals__, READINESS_STARTED=0, time=clock, sample=read, scan_background_services=scan
        ):
            self.assertEqual(recover('device', 3), 20)
        self.assertEqual(starts, [0, 1.75, 3.25, 6.25, 10.25])
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (1, 1, 2.125, 1, 1)])

    def test_hosted_recovery_repeats_until_a_fast_pair_resets_the_counter(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        pairs = mock.Mock(side_effect=[False] * 7 + [True, False, False, True, True, True])
        isolated = []

        def recover(device, next_scan):
            isolated.append(pairs.call_count)
            return next_scan

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(),
            wait_for_preference_recovery=recover, pace_recovery_sample=mock.Mock()
        ):
            wait('device', 2)
        self.assertEqual(isolated, [3, 6])
        self.assertEqual(pairs.call_count, 13)

    def test_short_window_paces_transition_to_isolation_without_crediting_misses(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        durations = iter([0.625, 0.625, 0.625, 0.875, 0.25, 0.5, 0.25, 0.25, 0.25])
        isolated = []

        def pair(*_):
            elapsed = next(durations)
            clock.monotonic.return_value += elapsed
            return elapsed < 0.5

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                             CAPGO_IOS_BOOT_REMAINING_SECONDS='56'), mock.patch.dict(
            wait.__globals__, ready_to_write=pair, recover_preflight=mock.Mock(), READINESS_STARTED=0, time=clock,
            wait_for_preference_recovery=lambda *_: isolated.append(clock.sleep.call_count)
        ):
            wait('device', 2)
        self.assertEqual(list(durations), [])
        self.assertEqual(isolated, [2, 3, 5])
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (1, 0.75, 1, 1.75, 1, 1.75, 1.75)])

    def test_short_window_preserves_quiet_stage_after_missed_final_confirmation(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        pairs = iter([None, True, True, False, True, True, True])
        isolated = []

        def pair(*_):
            result = next(pairs)
            clock.monotonic.return_value += 0.51 if result is False else 0.4
            return result

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                             CAPGO_IOS_BOOT_REMAINING_SECONDS='54'), mock.patch.dict(
            wait.__globals__, ready_to_write=pair, recover_preflight=mock.Mock(), READINESS_STARTED=0, time=clock,
            wait_for_preference_recovery=lambda *_: isolated.append(clock.sleep.call_args)
        ):
            wait('device', 2)
        self.assertEqual(isolated, [mock.call(1)])
        self.assertEqual(list(pairs), [])

    def test_short_window_isolates_guest_again_after_transient_fast_pair(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        for remaining, expected in [('89', [3, 4, 5, 7]), ('90', [3])]:
            pairs = mock.Mock(side_effect=[False] * 5 + [True, False, True, True, True])
            isolated = []

            def recover(device, next_scan):
                isolated.append(pairs.call_count)
                return next_scan

            with self.subTest(remaining=remaining), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                CAPGO_IOS_BOOT_REMAINING_SECONDS=remaining, CAPGO_IOS_SELECTION_SECONDS='8'
            ), mock.patch.dict(wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(),
                               wait_for_preference_recovery=recover, pace_recovery_sample=mock.Mock()):
                wait('device', 2)
                self.assertEqual(isolated, expected)
                self.assertEqual(pairs.call_count, 10)

    def test_short_window_keeps_isolation_until_a_pair_recovers_or_both_stall(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        for remaining, expected in [('73', [2, 3, 4, 6]), ('120', [4])]:
            pairs = mock.Mock(side_effect=[True, False, False, False, True, False, None, False, True, True, True])
            isolated = []

            def recover(device, next_scan):
                isolated.append(pairs.call_count)
                return next_scan

            with self.subTest(remaining=remaining), mock.patch.dict(
                os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted',
                CAPGO_IOS_BOOT_REMAINING_SECONDS=remaining, CAPGO_IOS_SELECTION_SECONDS='51'
            ), mock.patch.dict(wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(),
                               wait_for_preference_recovery=recover, pace_recovery_sample=mock.Mock()), mock.patch.object(time, 'sleep'):
                wait('device', 2)
                self.assertEqual(isolated, expected)
                self.assertEqual(pairs.call_count, 11)

    def test_missed_final_pair_isolates_guest_before_restarting_full_streak(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        for runner, miss, expected in [('github-hosted', False, [5]), ('github-hosted', None, []),
                                       ('self-hosted', False, [])]:
            with self.subTest(runner=runner, miss=miss):
                pairs = mock.Mock(side_effect=[False, False, True, True, miss, True, True, True])
                isolated = []

                def recover(device, next_scan):
                    isolated.append(pairs.call_count)
                    return next_scan

                with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT=runner), mock.patch.dict(
                    wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(),
                    wait_for_preference_recovery=recover, pace_recovery_sample=mock.Mock()
                ):
                    wait('device', 2)
                self.assertEqual(isolated, expected)
                self.assertEqual(pairs.call_count, 8)

    def test_sustained_hosted_misses_keep_quiet_stage_and_reset_before_confirmation(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        # A long run of marginal replies must still require three fast pairs.
        durations = iter([0.75] * 5 + [1.25, 0.25, 0.75, 0.75, 0.25, 0.25, 0.25])

        def pair(*_):
            elapsed = next(durations)
            clock.monotonic.return_value += elapsed
            return elapsed < 0.5

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            wait.__globals__, ready_to_write=pair, recover_preflight=mock.Mock(), time=clock,
            wait_for_preference_recovery=mock.Mock()
        ):
            wait('device', 2)
        self.assertEqual(list(durations), [])
        self.assertEqual(clock.sleep.call_args_list, [
            mock.call(n) for n in (1.25, 1.25, 1, 1, 1.75, 1.75, 1, 1.25, 1.75, 1.75)
        ])

    def test_slow_pair_scan_consumes_quiet_time_without_changing_probe_latency(self):
        pace = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['pace_slow_pairs']
        clock = mock.Mock()
        with mock.patch.dict(pace.__globals__, time=clock, READINESS_STARTED=0), mock.patch.dict(
            os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted', CAPGO_IOS_BOOT_REMAINING_SECONDS='76'
        ):
            for isolated, pause in [(True, 0.25), (False, 0.5)]:
                clock.monotonic.return_value = 1.125
                self.assertEqual(pace(False, 2, True, 2, 0, isolating=isolated, finished=0.625), 3)
                clock.sleep.assert_called_once_with(pause)
                clock.sleep.reset_mock()
            clock.monotonic.return_value = 2
            pace(False, 2, True, 2, 0, finished=0.625)
            clock.sleep.assert_not_called()

    def test_slow_pairs_credit_probe_time_but_preserve_a_quiet_stage(self):
        pace = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['pace_slow_pairs']
        clock = mock.Mock()
        with mock.patch.dict(pace.__globals__, time=clock):
            for elapsed, pause in [(1.25, 1.75), (2.99, 1), (3.5, 1)]:
                with self.subTest(elapsed=elapsed):
                    clock.monotonic.return_value = 10 + elapsed
                    self.assertEqual(pace(False, 2, True, 2, 10), 3)
                    clock.sleep.assert_called_once_with(pause)
                    clock.sleep.reset_mock()

    def test_repeated_slow_pairs_require_confirmation_before_write(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui']
        for misses, required in [(1, 2), (2, 3), (3, 3)]:
            with self.subTest(misses=misses):
                pairs = mock.Mock(side_effect=[False] * misses + [True] * required)
                write = mock.Mock()
                with mock.patch.dict(os.environ, CAPGO_MAESTRO_IOS_KEEP_DAEMONS='0'), mock.patch.dict(
                    wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(),
                    time=mock.Mock(monotonic=lambda: 0), enable_reduce_motion=write,
                    responsive_appearance=lambda _: True, responsive_preferences=lambda *_: True,
                ):
                    wait('device')
                self.assertEqual(pairs.call_count, misses + required)
                write.assert_called_once_with('device')

    def test_slow_pairs_back_off_and_reset_after_fast_sample(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        pairs = mock.Mock(side_effect=[None, False, False, False, False, True, False, True, True, True])
        clock = mock.Mock(monotonic=lambda: 0)
        with mock.patch.dict(wait.__globals__, ready_to_write=pairs, recover_preflight=mock.Mock(), time=clock):
            wait('device', 2)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(n) for n in (1, 2, 3, 3, 2, 1, 2, 2)])
        self.assertEqual(pairs.call_count, 10)
        workers = [call.args[2] for call in pairs.call_args_list]
        self.assertTrue(all(worker is workers[0] for worker in workers))
        with self.assertRaises(RuntimeError):
            workers[0].submit(lambda: None)  # Closed before the preference write.

    def test_double_stall_surge_uses_original_window_after_ui_recovers(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['recover_preflight']
        for loads, elapsed, pauses in [
            ([(282, 100), (267, 101), (220, 103), (208, 104)], 12, 3),
            ([(282, 100), (267, 101)], 50, 1),
            ([(8, 1)], 3, 0), ([(100, 83)], 3, 0), ([OSError()], 3, 0),
        ]:
            clock = mock.Mock()
            clock.monotonic.return_value = 3
            def recover_ui(*_):
                clock.monotonic.side_effect = lambda: elapsed + 6 * clock.sleep.call_count
                return 18

            values = [(*load, 34) if isinstance(load, tuple) else load for load in loads]
            with self.subTest(loads=loads, elapsed=elapsed), mock.patch.dict(
                os.environ, GITHUB_ACTIONS='true', CAPGO_IOS_SELECTION_SECONDS='24'
            ), mock.patch.dict(
                recover.__globals__, wait_for_ui_recovery=recover_ui, scan_background_services=lambda: 18, time=clock,
            ), mock.patch.object(os, 'cpu_count', return_value=4), mock.patch.object(os, 'getloadavg', side_effect=values):
                self.assertEqual(recover('device', 0, True), 18)
            self.assertEqual(clock.sleep.call_args_list, [mock.call(6)] * pauses)

    def test_double_stalls_gate_on_ui_without_serial_load_wait(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        events = mock.Mock()
        events.pair.side_effect = [None, None, True, True, True]
        events.ui.side_effect = [False, True, True]
        with mock.patch.dict(os.environ, GITHUB_ACTIONS='true'), mock.patch.dict(
            wait.__globals__, ready_to_write=lambda *_: events.pair(), responsive_appearance=lambda _: events.ui(),
            drain_boot_surge=lambda *args, **kwargs: events.drain(*args, **kwargs),
            deprioritize_simulator_background_services=lambda *, previous: events.priority(),
            time=mock.Mock(sleep=events.pause, monotonic=lambda: 0),
        ):
            wait('device', 2)
        self.assertEqual(events.mock_calls, [
            mock.call.pair(), mock.call.priority(), mock.call.pause(3), mock.call.ui(), mock.call.pause(1), mock.call.ui(),
            mock.call.drain(0, after_ui_recovery=True), mock.call.pair(), mock.call.priority(), mock.call.pause(3), mock.call.ui(),
            mock.call.pair(), mock.call.pause(2), mock.call.pair(), mock.call.pause(2), mock.call.pair(),
        ])

    def test_late_engagement_activation_during_slow_pairs(self):
        wait = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_preflight']
        clock = mock.Mock()
        scans = []
        samples = iter([(0, None), (6, False), (14, False), (15, False), (17, True), (19, True), (21, True)])

        def pair(*_):
            now, ready = next(samples)
            clock.monotonic.return_value = now
            return ready

        with mock.patch.dict(os.environ, GITHUB_ACTIONS='true'), mock.patch.dict(
            wait.__globals__, ready_to_write=pair, responsive_appearance=lambda _: True, time=clock,
            drain_boot_surge=mock.Mock(),
            deprioritize_simulator_background_services=lambda *, previous: scans.append(clock.monotonic()),
        ):
            wait('device', 2)
        self.assertEqual(scans, [0, 15])

    def test_hosted_scans_continue_during_ui_stalls_and_consume_pause(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['recover_preflight']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        scans = []
        replies = iter([(14, False), (15, False), (30, False), (31, False), (33, True)])

        def ui(_):
            now, ready = next(replies)
            clock.monotonic.return_value = now
            return ready

        def scan(*, previous):
            scans.append(clock.monotonic())
            clock.monotonic.return_value += {0: 0, 15: 0.5, 31: 2}[scans[-1]]

        with mock.patch.dict(os.environ, GITHUB_ACTIONS='true'), mock.patch.dict(
            recover.__globals__, time=clock, responsive_appearance=ui, deprioritize_simulator_background_services=scan,
        ):
            self.assertEqual(recover('device', None, True), 48)
        self.assertEqual(scans, [0, 15, 31])
        self.assertEqual(clock.sleep.call_args_list, [mock.call(3), mock.call(1), mock.call(0.5), mock.call(1)])

    def test_host_scan_counts_toward_simulator_quiet_interval(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['recover_preflight']
        for duration in (0, 1.25, 3, 3.5):
            clock = mock.Mock()
            clock.monotonic.return_value = 0
            with self.subTest(duration=duration), mock.patch.dict(os.environ, GITHUB_ACTIONS='true'), mock.patch.dict(
                recover.__globals__, time=clock, responsive_appearance=lambda _: True,
                deprioritize_simulator_background_services=lambda *, previous: setattr(clock.monotonic, 'return_value', duration),
            ):
                self.assertEqual(recover('device', None, True), duration + 15)
                self.assertEqual(clock.sleep.call_args_list, [mock.call(3 - duration)] if duration < 3 else [])

    def test_hosted_ui_recovery_must_fit_the_paired_preference_budget(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['wait_for_ui_recovery']
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        durations = iter([0.82, 0.65, 0.5, 0.49])

        def ui(_):
            clock.monotonic.return_value += next(durations)
            return True

        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            recover.__globals__, time=clock, responsive_appearance=ui
        ):
            self.assertEqual(recover('device', 0, 15), 15)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(1)] * 3)

    def test_slow_ui_reply_does_not_resume_spawns_after_double_stall(self):
        recover = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['recover_preflight']
        clock = mock.Mock()
        clock.monotonic.side_effect = [0, 3, 3, 3, 5.30, 6, 8.91, 9, 11.47, 12, 13, 14, 14.99]
        ui = mock.Mock(return_value=True)
        adjust = mock.Mock()
        with mock.patch.dict(os.environ, GITHUB_ACTIONS='true'), mock.patch.dict(
            recover.__globals__, responsive_appearance=ui, time=clock, deprioritize_simulator_background_services=adjust,
        ):
            next_scan = recover('device', None, True)
        adjust.assert_called_once_with(previous=frozenset())
        self.assertEqual(next_scan, 18)
        self.assertEqual(ui.call_count, 5)
        self.assertEqual(clock.sleep.call_args_list, [mock.call(1)] * 4)

    def test_hosted_preflight_overlaps_only_read_only_probes(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='paired-preflight')

    def test_fast_probe_launch_requires_hosted_backend_and_no_inherited_descriptors(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        options = module['probe_launch_options']
        command = (module['CORE_SIMCTL'],)
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='self-hosted'), \
                mock.patch.object(os, 'listdir', return_value=['0', '1', '2', '3', '4']) as listing, \
                mock.patch.object(os, 'get_inheritable') as inherited:
            self.assertEqual(options(command), {})
            os.environ['CAPGO_IOS_RUNNER_ENVIRONMENT'] = 'github-hosted'
            self.assertEqual(options(module['XCRUN_SIMCTL']), {})
            listing.assert_not_called()
            inherited.side_effect = [OSError(errno.EBADF, 'closed'), True]
            self.assertEqual(options(command), {})
            inherited.side_effect = OSError(errno.EPERM, 'denied')
            self.assertEqual(options(command), {})
            inherited.side_effect = [False, OSError(errno.EBADF, 'closed')]
            self.assertEqual(options(command), {'close_fds': False})
            listing.side_effect = OSError()
            self.assertEqual(options(command), {})

    def test_probe_logging_controls_are_local_to_hosted_readers(self):
        module = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))
        sample = module['sample']
        with mock.patch.dict(os.environ, {'PATH': '/bin'}, clear=True), mock.patch.dict(
            sample.__globals__, SIMCTL=('simctl',)
        ), mock.patch.object(subprocess, 'run', return_value=mock.Mock(stdout='light')) as run:
            sample('ui', 'device', 'appearance')
            self.assertIsNone(run.call_args.kwargs['env'])
            os.environ['CAPGO_IOS_RUNNER_ENVIRONMENT'] = 'github-hosted'
            original = os.environ.copy()
            sample('ui', 'device', 'appearance')
            self.assertEqual(run.call_args.kwargs['env'], {**original, 'OS_ACTIVITY_MODE': 'disable'})
            run.return_value.stdout = b'{}'
            sample('spawn', 'device', 'defaults', 'read', '-g')
            self.assertEqual(run.call_args.kwargs['env'], {
                **original, 'OS_ACTIVITY_MODE': 'disable', 'SIMCTL_CHILD_OS_ACTIVITY_MODE': 'disable'
            })
            module['enable_reduce_motion']('device')
            self.assertNotIn('env', run.call_args.kwargs)
            self.assertEqual(os.environ.copy(), original)
            os.environ['OS_ACTIVITY_MODE'] = 'debug'
            self.assertEqual(module['probe_environment']('ui')['OS_ACTIVITY_MODE'], 'debug')

    def test_hosted_preference_probe_narrows_only_after_observing_device_locale(self):
        sample = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['sample']
        args = ('spawn', 'device', 'defaults', 'read', '-g')
        other = ('spawn', 'other', 'defaults', 'read', '-g')
        domain = b'{\n    AppleLocale = "en_US";\n}'
        error = subprocess.CalledProcessError(1, 'simctl')
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            sample.__globals__, SIMCTL=('simctl',)
        ), mock.patch.object(subprocess, 'run', side_effect=[
            mock.Mock(stdout=b'{\n    AppleLocaleOther = 1;\n}'), mock.Mock(stdout=domain),
            mock.Mock(stdout=b'en_US'), mock.Mock(stdout=b'{}'), error
        ]) as run:
            for request in (args, args, args, other):
                self.assertEqual(sample(*request), '')
            with self.assertRaises(subprocess.CalledProcessError):
                sample(*args)
        full = ['simctl', *args]
        narrow = [*full, 'AppleLocale']
        self.assertEqual([call.args[0] for call in run.call_args_list], [full, full, narrow, ['simctl', *other], narrow])
        self.assertTrue(all(call.kwargs['check'] for call in run.call_args_list))

    def test_hosted_probe_uses_only_observed_top_level_keys_without_logging_values(self):
        sample = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['sample']
        full = ('spawn', 'device', 'defaults', 'read', '-g')
        unknown = b'{\n        AppleLocale = nested;\n    AppleLanguagesOther = secret;\n}'
        languages = b'{\n    AppleLanguages = (secret);\n}'
        locale = b'{\n    AppleLanguages = (secret);\n    "AppleLocale" = secret;\n}'
        with mock.patch.dict(os.environ, CAPGO_IOS_RUNNER_ENVIRONMENT='github-hosted'), mock.patch.dict(
            sample.__globals__, SIMCTL=('simctl',)
        ), mock.patch.object(subprocess, 'run', side_effect=[
            mock.Mock(stdout=value) for value in (unknown, languages, b'secret', locale, b'secret')
        ]) as run, mock.patch('sys.stdout', new_callable=io.StringIO) as log:
            for device in ('device', 'device', 'device', 'second', 'second'):
                sample('spawn', device, *full[2:])
        self.assertEqual([call.args[0][-1] for call in run.call_args_list],
                         ['-g', '-g', 'AppleLanguages', '-g', 'AppleLocale'])
        self.assertIn('full domain', log.getvalue())
        self.assertIn('AppleLanguages', log.getvalue())
        self.assertNotIn('secret', log.getvalue())

    def test_global_probe_waits_for_eof_without_decoding_preferences(self):
        sample = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['sample']
        with mock.patch.dict(sample.__globals__, SIMCTL=('simctl',)), mock.patch.object(
            subprocess, 'run', side_effect=[mock.Mock(stdout=bytes([255])), mock.Mock(stdout='1\n')]
        ) as run:
            self.assertEqual(sample('spawn', 'device', 'defaults', 'read', '-g'), '')
            self.assertEqual(sample('spawn', 'device', 'defaults', 'read', 'com.apple.Accessibility', 'ReduceMotionEnabled'), '1')
            self.assertEqual([call.kwargs['stdout'] for call in run.call_args_list], [subprocess.PIPE] * 2)
            self.assertEqual([call.kwargs['text'] for call in run.call_args_list], [False, True])

    def test_fast_ui_cannot_authorize_write_after_preference_timeout(self):
        ready = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['ready_to_write']
        run = mock.Mock(side_effect=subprocess.TimeoutExpired('xcrun', 3))
        with mock.patch.dict(ready.__globals__, SIMCTL=('xcrun', 'simctl'), responsive_appearance=lambda _: True), \
                mock.patch.object(subprocess, 'run', run), ThreadPoolExecutor(max_workers=1) as worker:
            self.assertIs(ready('device', time.monotonic(), worker), False)
        run.assert_called_once_with(['xcrun', 'simctl', 'spawn', 'device', 'defaults', 'read', '-g'],
                                    check=True, stdout=subprocess.PIPE, text=False, timeout=3, env=mock.ANY)

    def test_fast_ui_waits_for_guest_preferences_before_write(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='slow-preflight')

    def test_hosted_boot_defers_write_after_marginal_ui_response(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='marginal-ui')

    def test_hosted_boot_requires_consecutive_responsive_samples(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='second-slow')

    def test_hosted_boot_rejects_slow_pair_of_individually_fast_probes(self):
        self.run_bootstrap(prewarm=False, trim=True, boot_state='slow-pair')

    def test_single_flow_bootstrap_defers_driver_until_test(self):
        self.run_bootstrap(prewarm=False)

    def test_bootstrap_prewarms_only_the_selected_simulator(self):
        self.run_bootstrap(prewarm=True)

    def run_bootstrap(self, prewarm, trim=False, boot_state='cold'):
        simulator = 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE'
        booted_id = simulator if boot_state != 'other' else '11111111-2222-3333-4444-555555555555'
        state_name = {'booting': 'Booting', 'shutdown': 'Shutdown'}.get(boot_state, 'Booted')
        tools = self.root / '.maestro' / 'bin'
        tools.mkdir(parents=True)
        # Exercise macOS system Bash even when Homebrew Bash is first on PATH.
        if boot_state == 'other':
            (tools / 'bash').symlink_to('/bin/bash')
        xcrun = tools / 'xcrun'
        xcrun.write_text(f"""#!/bin/sh
echo "$*" >> "$HOME/calls"
case "$BOOT_STATE:$2" in
  ui-failure:ui) exit 17 ;;
  preferences-failure:spawn) if [ "$5" = write ]; then exit 17; fi ;;
  shared-deadline:bootstatus) sleep 0.7 ;;
  shared-deadline:ui) sleep 1.5; touch "$HOME/ui-complete"; echo light ;;
  read-failure:spawn) if [ "$5" = read ] && [ "$6" != -g ]; then exit 17; fi ;;
  slow-write:spawn) if [ "$5" = write ]; then sleep 6; fi ;;
  paired-preflight:ui)
    touch "$HOME/ui-start"
    until [ -f "$HOME/read-start" ]; do sleep 0.02; done
    touch "$HOME/ui-ready"
    echo light ;;
  paired-preflight:spawn)
    if [ "$6" = -g ]; then
      touch "$HOME/read-start"
      until [ -f "$HOME/ui-start" ]; do sleep 0.02; done
      touch "$HOME/read-ready"
    elif [ "$5" = write ]; then
      test -f "$HOME/ui-ready" && test -f "$HOME/read-ready" || exit 17
    fi ;;
  slow-preflight:spawn)
    if [ "$6" = -g ] && [ ! -f "$HOME/sampled" ]; then
      touch "$HOME/sampled"
      # Miss the one-second paired gate without consuming the entire
      # three-second probe budget inside the ten-second shell fixture.
      sleep 1.25
    fi ;;
  slow-spawn:spawn)
    if [ "$5" = read ] && [ "$6" != -g ] && [ ! -f "$HOME/sampled" ]; then
      touch "$HOME/sampled"
      sleep 3.1
    fi ;;
  slow-pair:ui|slow-pair:spawn)
    if [ "$(grep -c '^simctl ui ' "$HOME/calls")" = 3 ]; then sleep 1.6; fi
    if [ "$2" = ui ]; then echo light; fi ;;
  marginal-ui:ui)
    if [ ! -f "$HOME/sampled" ]; then
      touch "$HOME/sampled"
      sleep 1.7
    fi
    echo light ;;
  second-slow:ui)
    if [ "$(grep -c '^simctl ui ' "$HOME/calls")" = 3 ]; then sleep 3.1; fi
    echo light ;;
  stalled-ui:ui)
    if [ ! -f "$HOME/sampled" ]; then
      touch "$HOME/sampled"
      sleep 30 &
      echo "$!" > "$HOME/probe-child"
      wait
    fi
    echo dark ;;
  slow-ui:ui)
    if [ ! -f "$HOME/sampled" ]; then
      touch "$HOME/sampled"
      sleep 3.1
    fi
    echo light ;;
  ui-unknown:ui) echo unknown ;;
  selected:ui) echo dark ;;
  *:ui) echo light ;;
esac
if [ "$5" = read ] && [ "$7" = ReduceMotionEnabled ]; then
  if [ "$BOOT_STATE" = wrong-readback ]; then echo 0; else echo 1; fi
fi
case "$BOOT_STATE:$2" in selected:boot|booting:boot|other:boot|shutdown:boot) exit 19 ;; esac
if [ "$*" = "simctl list devices -j" ]; then
  echo '{{"devices":{{"iOS":[{{"udid":"{booted_id}","state":"{state_name}"}}]}}}}'
fi
if [ "$*" = "simctl list devices available" ]; then
  echo "-- iOS 18.5 --"
  echo "    iPhone SE (3rd generation) ({simulator}) (Shutdown)"
  echo "-- iOS 26.2 --"
  echo "    iPhone 16e (11111111-2222-3333-4444-555555555555) (Shutdown)"
fi
""")
        iostat = tools / 'iostat'
        iostat.write_text("""#!/bin/sh
echo iostat >> "$HOME/calls"
exit 17
""")
        iostat.chmod(0o755)
        sysctl = tools / 'sysctl'
        sysctl.write_text('''#!/bin/sh
cat "$HOME/capgo-maestro-ios-bootstrap/stage" > "$HOME/diagnostic-stage"
echo "0 0 0"
''')
        sysctl.chmod(0o755)
        maestro = tools / 'maestro'
        maestro.write_text("""#!/bin/sh
set -eu
test -z "${ANDROID_HOME:-}"
case ":$PATH:" in *":$HOME/sdk/emulator:"*) exit 1 ;; esac
echo "$*" > "$HOME/driver"
xcrun devicectl --json-output "$HOME/devices.json" list devices
""")
        for tool in (xcrun, maestro):
            tool.chmod(0o755)
        state = self.root / 'capgo-maestro-ios-bootstrap'
        state.mkdir()
        (state / 'sentinel').write_text('keep')
        (state / 'status').write_text('stale')
        script = pathlib.Path(__file__).with_name('ios-ci-bootstrap.sh')
        env = {'PATH': f'{tools}:{self.root}/sdk/emulator:{os.environ["PATH"]}',
               'HOME': str(self.root), 'TMPDIR': str(self.root), 'ANDROID_HOME': str(self.root / 'sdk'),
               'GITHUB_PATH': str(self.root / 'github-path'),
               'BOOT_STATE': boot_state,
               'CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR': str(self.root),
               'CAPGO_MAESTRO_IOS_BOOTSTRAP_INSTALL_SECONDS': '5'}
        if trim:
            env['CAPGO_MAESTRO_IOS_KEEP_DAEMONS'] = '0'
        if not prewarm:
            env['CAPGO_MAESTRO_IOS_CHECK_UI'] = '1'
            env['CAPGO_MAESTRO_IOS_PREWARM_DRIVER'] = '0'
        if boot_state == 'shared-deadline':
            env['CAPGO_MAESTRO_IOS_BOOTSTRAP_BOOT_SECONDS'] = '2'
        if boot_state == 'stalled-ui':
            env['CAPGO_MAESTRO_IOS_BOOTSTRAP_BOOT_SECONDS'] = '7'
        if boot_state in ('stage-assets', 'missing-assets'):
            env['CAPGO_MAESTRO_IOS_WAIT_FOR_ASSETS'] = '1'
        if boot_state == 'missing-assets':
            env['CAPGO_MAESTRO_IOS_BOOTSTRAP_ASSET_SECONDS'] = '1'
        for command in ('start', 'maestro-ready', 'wait'):
            if command == 'maestro-ready' and boot_state == 'missing-assets':
                continue
            if command == 'maestro-ready' and boot_state == 'stage-assets':
                deadline = time.monotonic() + 3
                while time.monotonic() < deadline:
                    if (state / 'stage').exists() and (state / 'stage').read_text().strip() == 'asset preparation':
                        break
                    time.sleep(0.03)
                self.assertEqual((state / 'simulator-id').read_text().strip(), simulator)
                self.assertEqual((state / 'stage').read_text().strip(), 'asset preparation')
                self.assertNotIn('simctl boot', (self.root / 'calls').read_text())
            result = subprocess.run(['bash', str(script), command], env=env,
                                    capture_output=True, text=True, timeout=10)
            if command == 'start':
                self.assertFalse((self.root / 'github-path').exists())
            if command == 'wait' and boot_state == 'missing-assets':
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual((state / 'status').read_text().strip(), 'failed:asset preparation')
                self.assertIn('within 1s', result.stdout)
                self.assertNotIn('simctl boot', (self.root / 'calls').read_text())
                return
            if command == 'wait' and boot_state in ('ui-failure', 'ui-unknown', 'preferences-failure', 'read-failure', 'shared-deadline', 'slow-write', 'wrong-readback'):
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual((state / 'status').read_text().strip(), 'failed:simulator boot')
                calls = (self.root / 'calls').read_text().splitlines()
                if boot_state in ('ui-failure', 'ui-unknown'):
                    self.assertFalse(any('defaults write' in line for line in calls))
                if boot_state == 'wrong-readback':
                    self.assertIn('Reduce Motion readback did not confirm the write', result.stdout)
                if boot_state == 'read-failure':
                    self.assertTrue(any('defaults read com.apple.Accessibility' in line for line in calls))
                if boot_state == 'preferences-failure':
                    self.assertIn(f'simctl spawn {simulator} defaults write com.apple.Accessibility ReduceMotionEnabled -bool true', calls)
                    self.assertFalse(any('defaults read com.apple.Accessibility' in line for line in calls))
                if boot_state == 'shared-deadline':
                    self.assertIn(f'simctl ui {simulator} appearance', calls)
                    self.assertIn('Timed out after 2s: bash', result.stdout)
                    self.assertFalse((self.root / 'ui-complete').exists())
                self.assertFalse((self.root / 'diagnostic-stage').exists())
                return
            if command == 'wait' and boot_state in ('other', 'shutdown'):
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual((state / 'status').read_text().strip(), 'failed:simulator boot')
                calls = (self.root / 'calls').read_text()
                self.assertIn('simctl list devices -j', calls)
                self.assertNotIn('simctl bootstatus', calls)
                return
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((state / 'sentinel').read_text(), 'keep')
        self.assertEqual((state / 'status').read_text().strip(), 'ok')
        if prewarm:
            self.assertIn(f'--device {simulator}', (self.root / 'driver').read_text())
            self.assertEqual((self.root / 'devices.json').read_text().strip(), '{"result":{"devices":[]}}')
        else:
            self.assertFalse((self.root / 'driver').exists())
            self.assertIn('deferring Maestro startup', result.stdout)
        calls = (self.root / 'calls').read_text()
        probe = f'simctl ui {simulator} appearance'
        self.assertNotIn('simctl launch ', calls)
        self.assertNotIn('simctl terminate ', calls)
        if prewarm:
            self.assertNotIn(probe, calls)
        else:
            read = f'simctl spawn {simulator} defaults read com.apple.Accessibility ReduceMotionEnabled'
            samples = 2 if trim else 1
            expected = [probe, read] * samples
            if boot_state == 'slow-spawn':
                expected = [probe, read] + expected
            if boot_state in ('slow-ui', 'stalled-ui', 'marginal-ui', 'slow-preflight'):
                expected = [probe] + expected
            if boot_state == 'slow-pair':
                expected = [probe, read] * 4
            if boot_state == 'second-slow':
                expected = [probe, read, probe] + [probe, read] * 2
            if trim:
                expected.insert(0, probe)  # First fast sample alone cannot authorize the write.
            self.assertEqual([line for line in calls.splitlines() if line in (read, probe)], expected)
            self.assertNotIn('iostat', calls)
            preferences = f'simctl spawn {simulator} defaults write com.apple.Accessibility ReduceMotionEnabled -bool true'
            self.assertNotIn('defaults domains', calls)
            preflight = f'simctl spawn {simulator} defaults read -g'
            expected_reads = calls[:calls.index(preferences)].count(probe) if trim else 0
            self.assertEqual(calls.count(preflight), expected_reads)
            if trim:
                self.assertLess(calls.rindex(preflight), calls.index(preferences))
            self.assertEqual(calls.count(preferences), 1)
            self.assertLess(calls.index('simctl bootstatus'), calls.index(preferences))
            self.assertLess(calls.index(probe), calls.index(preferences))
            self.assertLess(calls.index(preferences), calls.index(read))
            if boot_state in ('slow-ui', 'stalled-ui', 'marginal-ui', 'slow-preflight'):
                self.assertEqual(calls[:calls.index(preferences)].count(probe), 3)
        self.assertEqual((self.root / 'diagnostic-stage').read_text().strip(), 'maestro install')
        if trim:
            boot, ready = [line for line in calls.splitlines() if line.startswith('simctl boot')]
            self.assertTrue(boot.startswith(f'simctl boot {simulator} '))
            expected_jobs = (
                'photoanalysisd', 'mediaanalysisd',
                'spotlightknowledged', 'spotlightknowledged.updater',
                'searchd', 'corespotlightd', 'parsecd', 'tipsd', 'icloudmailagent', 'amsengagementd',
            )
            self.assertCountEqual(boot.split()[3:], [f'--disabledJob=com.apple.{job}' for job in expected_jobs])
            for service in (
                'chronod', 'healthd', 'healthappd', 'suggestd', 'knowledgeconstructiond', 'siriknowledged',
                'apsd', 'installd', 'nsurlsessiond', 'WebKit', 'SpringBoard', 'FrontBoard',
            ):
                self.assertNotIn(service, boot)
            self.assertEqual(ready, f'simctl bootstatus {simulator}')
        else:
            self.assertEqual(calls.count(f'simctl bootstatus {simulator} -b'), 1)
            self.assertNotIn('simctl boot ', calls)
        self.assertNotIn('list devicetypes', calls)
        self.assertNotIn('devicectl', calls)
        self.assertNotIn('bootout', calls)
        self.assertFalse(list(self.root.glob('capgo-ios-maestro-bin.*')))

        for status, expected in [('ok', simulator), ('failed:simulator boot', '')]:
            (state / 'status').write_text(status)
            result = subprocess.run(['bash', str(script), 'wait-boot-id'], env=env,
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode == 0, bool(expected), result.stderr)
            self.assertEqual(result.stdout.strip(), expected)

    def test_bootstrap_polls_without_external_stage_or_pid_reads(self):
        script = pathlib.Path(__file__).with_name('ios-ci-bootstrap.sh')
        state = self.root / 'capgo-maestro-ios-bootstrap'
        state.mkdir()
        (state / 'bootstrap.log').touch()
        (state / 'stage').write_text('simulator boot\n')
        (self.root / 'cat').write_text("""#!/bin/bash
case "$1" in
  */pid|*/stage) touch "$CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR/external-read"; exit 1 ;;
esac
exec /bin/cat "$@"
""")
        (self.root / 'cat').chmod(0o755)
        env = dict(os.environ, CAPGO_MAESTRO_IOS_BOOTSTRAP_DIR=str(self.root),
                   PATH=f"{self.root}:{os.environ['PATH']}")
        for mode in ('wait', 'wait-boot'):
            for pid, message in [(str(os.getpid()), 'within 0s'), ('999999999', 'exited without a status')]:
                with self.subTest(mode=mode, pid=pid):
                    (state / 'pid').write_text(pid + '\n')
                    result = subprocess.run(['bash', str(script), mode, '0'], env=env,
                                            capture_output=True, text=True, timeout=5)
                    self.assertEqual(result.returncode, 1)
                    self.assertIn(message, result.stderr)
                    self.assertFalse((self.root / 'external-read').exists())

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

    def test_selection_failure_leaves_no_runner_directories(self):
        xcrun = self.root / 'xcrun'
        xcrun.write_text('#!/bin/sh\necho "selection failed" >&2\nexit 17\n')
        xcrun.chmod(0o755)
        scripts = pathlib.Path(__file__).resolve().parents[1]
        for runner in (scripts / 'test-maestro-ios.sh', scripts / 'maestro/run-ios-live-update.sh'):
            with self.subTest(runner=runner.name):
                result = subprocess.run(
                    ['bash', str(runner)], capture_output=True, text=True, timeout=10,
                    env={'PATH': f'{self.root}:{os.environ["PATH"]}', 'HOME': str(self.root),
                         'TMPDIR': str(self.root), 'CAPGO_MAESTRO_DEVICE_BASE_URL': 'http://127.0.0.1:3192'},
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('selection failed', result.stderr)
                self.assertFalse(list(self.root.glob('capgo-*')))

    def test_hosted_selection_prefers_compact_phone_on_first_iphone_runtime(self):
        xcrun = self.root / 'xcrun'
        first = '11111111-2222-3333-4444-555555555555'
        small = 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE'
        xcrun.write_text(f"""#!/bin/sh
[ "$*" = "simctl list devices available" ] || exit 17
echo "-- iOS 26.2 --"
echo "    iPad Pro (22222222-2222-3333-4444-555555555555) (Shutdown)"
echo "    iPhone 17 Pro ({first}) (Shutdown)"
echo "    iPhone 16e ({small}) (Shutdown)"
echo "-- iOS 26.3 --"
echo "    iPhone SE (3rd generation) (33333333-2222-3333-4444-555555555555) (Shutdown)"
""")
        xcrun.chmod(0o755)
        for hosted, expected in [('0', '33333333-2222-3333-4444-555555555555'), ('1', small)]:
            result = subprocess.run(['/bin/bash', str(pathlib.Path(__file__).with_name('select-ios-simulator.sh'))],
                                    env={'PATH': f'{self.root}:/usr/bin:/bin', 'CAPGO_MAESTRO_IOS_FIRST_IPHONE': hosted},
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), expected)

    def test_hosted_runtime_preference_uses_compact_phone_or_original_fallback(self):
        xcrun = self.root / 'xcrun'
        first = '11111111-2222-3333-4444-555555555555'
        small = 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE'
        xcrun.write_text(f"""#!/bin/sh
[ "$*" = "simctl list devices available" ] || exit 17
echo "-- iOS 26.2 --"
echo "    iPhone 16e ({first}) (Shutdown)"
echo "-- iOS 26.5 --"
echo "    iPhone 17 Pro (22222222-2222-3333-4444-555555555555) (Shutdown)"
echo "    iPhone 17e ({small}) (Shutdown)"
echo "-- iOS 26.6 --"
echo "    iPad Pro (33333333-2222-3333-4444-555555555555) (Shutdown)"
""")
        xcrun.chmod(0o755)
        for runtime, expected in [('26.5', small), ('26.6', first), ('26.1', first)]:
            result = subprocess.run(['/bin/bash', str(pathlib.Path(__file__).with_name('select-ios-simulator.sh'))],
                                    env={'PATH': f'{self.root}:/usr/bin:/bin', 'CAPGO_MAESTRO_IOS_FIRST_IPHONE': '1',
                                         'CAPGO_MAESTRO_IOS_PREFERRED_RUNTIME': runtime},
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), expected)

    def test_hosted_selection_falls_back_to_first_phone_without_creating_one(self):
        xcrun = self.root / 'xcrun'
        first = '11111111-2222-3333-4444-555555555555'
        xcrun.write_text(f"""#!/bin/sh
[ "$*" = "simctl list devices available" ] || exit 17
echo "-- iOS 26.2 --"
echo "    iPhone 17 Pro ({first}) (Shutdown)"
echo "-- iOS 26.3 --"
echo "    iPhone 16e (AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE) (Shutdown)"
""")
        xcrun.chmod(0o755)
        result = subprocess.run(['/bin/bash', str(pathlib.Path(__file__).with_name('select-ios-simulator.sh'))],
                                env={'PATH': f'{self.root}:/usr/bin:/bin', 'CAPGO_MAESTRO_IOS_FIRST_IPHONE': '1'},
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), first)

    def test_hosted_selection_fails_without_preinstalled_iphone(self):
        xcrun = self.root / 'xcrun'
        xcrun.write_text('#!/bin/sh\necho "$*" >> "$HOME/calls"\n')
        xcrun.chmod(0o755)
        result = subprocess.run(['/bin/bash', str(pathlib.Path(__file__).with_name('select-ios-simulator.sh'))],
                                env={'HOME': str(self.root), 'PATH': f'{self.root}:/usr/bin:/bin',
                                     'CAPGO_MAESTRO_IOS_FIRST_IPHONE': '1'},
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('No preinstalled iPhone', result.stderr)
        self.assertEqual((self.root / 'calls').read_text().splitlines(), ['simctl list devices available'])

    def test_creation_queries_device_types_only_once(self):
        xcrun = self.root / 'xcrun'
        xcrun.write_text("""#!/bin/sh
echo "$*" >> "$HOME/calls"
case "$*" in
  "simctl list runtimes available") echo "iOS 26 - com.apple.CoreSimulator.SimRuntime.iOS-26" ;;
  "simctl list devicetypes") echo "iPhone 15 (com.apple.CoreSimulator.SimDeviceType.iPhone-15)" ;;
  "simctl create "*) echo created-device ;;
esac
""")
        xcrun.chmod(0o755)
        result = subprocess.run(['bash', str(pathlib.Path(__file__).with_name('select-ios-simulator.sh'))],
                                env={'HOME': str(self.root), 'TMPDIR': str(self.root),
                                     'PATH': f'{self.root}:{os.environ["PATH"]}'},
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'created-device')
        self.assertEqual((self.root / 'calls').read_text().count('simctl list devicetypes'), 1)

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
        script = ENV_SCRIPT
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
        lines = ENV_SCRIPT.splitlines()
        path_line = lines.index('IOS_MAESTRO_ENV+=("PATH=$IOS_MAESTRO_BIN_DIR:$(ios_maestro_path)")')
        unset_lines = [i for i, line in enumerate(lines) if line.startswith('unset ANDROID_HOME')]
        self.assertEqual(len(unset_lines), 1, unset_lines)
        self.assertGreater(unset_lines[0], path_line)

    def test_ios_maestro_env_unsets_android_sdk_home(self):
        script = ENV_SCRIPT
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

    def test_bootstrap_exports_selected_xcode_once_and_allows_fallback(self):
        script = pathlib.Path(__file__).with_name('ios-ci-bootstrap.sh').read_text()
        start = script.index('cache_bootstrap_developer_dir() {')
        result = self.run_shell(script[start:script.index('\n}', start) + 2] + r'''
run_with_timeout() {
  echo "$*" >&2
  echo "/selected Xcode"
  return "$status"
}
unset DEVELOPER_DIR
status=124
cache_bootstrap_developer_dir
test -z "${DEVELOPER_DIR:-}" || exit 1
status=0
cache_bootstrap_developer_dir
cache_bootstrap_developer_dir
bash -c 'echo "$DEVELOPER_DIR"'
export DEVELOPER_DIR=/custom
cache_bootstrap_developer_dir
echo "$DEVELOPER_DIR"
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ['/selected Xcode', '/custom'])
        self.assertEqual(result.stderr.splitlines(), ['3 /usr/bin/xcode-select -p'] * 2)

    def test_compiled_shard_scopes_direct_discovery_to_simulator_selection(self):
        scripts = self.root / 'scripts'
        (scripts / 'maestro').mkdir(parents=True, exist_ok=True)
        runner = scripts / 'test-ios.sh'
        source = pathlib.Path(__file__).resolve().parents[1] / 'test-ios.sh'
        runner.write_text(source.read_text().replace('/usr/bin/xcrun', str(self.root / 'xcrun')))
        selector = pathlib.Path(__file__).with_name('select-ios-simulator.sh')
        (scripts / 'maestro/select-ios-simulator.sh').write_text(selector.read_text())
        devices = '''-- iOS 26.2 --
    iPhone 17 Pro (AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA) (Shutdown)
    iPhone 16e (BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB) (Shutdown)
-- iOS 26.3 --
    iPhone SE (3rd generation) (CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC) (Shutdown)'''
        wrapper = self.root / 'wrapper'
        wrapper.mkdir()
        (scripts / 'maestro/ios-maestro-env.sh').write_text(f'IOS_MAESTRO_BIN_DIR="{wrapper}"\n')
        for tool, command in [(self.root / 'xcrun', 'exit 9'),
                              (wrapper / 'xcrun', f'echo "{devices}"'),
                              (self.root / 'xcodebuild', 'echo "$*"; command -v xcrun; exit 7')]:
            tool.write_text('#!/bin/sh\n' + command + '\n')
            tool.chmod(0o755)
        env = dict(os.environ, PATH=f'{self.root}:/usr/bin:/bin', GITHUB_ACTIONS='true',
                   CAPGO_IOS_STRIPPED='0', CAPGO_IOS_TEST_ACTION='test-without-building',
                   CAPGO_IOS_XCTESTRUN=str(runner))
        result = subprocess.run(['bash', str(runner)], env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertIn('-destination id=BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB', result.stdout)
        self.assertEqual(result.stdout.splitlines()[-1], str(self.root / 'xcrun'))
        self.assertFalse(wrapper.exists())

    def test_hosted_maestro_simctl_dispatch(self):
        backend = runpy.run_path(str(pathlib.Path(__file__).with_name('ios-simulator-ready.py')))['CORE_SIMCTL']
        wrapper = runner_function('write_ios_maestro_xcrun')
        self.assertIn(backend, wrapper)
        for command, body in [('simctl', 'echo "$DEVELOPER_DIR:$#:$1:$2"; exit 7'),
                              ('xcrun-real', 'echo "fallback $*"'),
                              ('select', 'echo /selected; exit "${SELECT_STATUS:-0}"')]:
            path = self.root / command
            path.write_text('#!/bin/sh\n' + body + '\n')
            path.chmod(0o755)
        wrapper = wrapper.replace(backend, str(self.root / 'simctl')).replace(
            '/usr/bin/xcode-select', str(self.root / 'select')).replace('/usr/bin/xcrun', str(self.root / 'xcrun-real'))
        result = self.run_shell(wrapper + f'''
write_ios_maestro_xcrun "{self.root}"
export GITHUB_ACTIONS=true
unset DEVELOPER_DIR
tool="{self.root}/xcrun"
"$tool" simctl list -j && exit 10 || test $? = 7
"$tool" simctl boot UUID --disabledJob=com.apple.searchd && exit 10 || test $? = 7
"$tool" simctl bootstatus UUID && exit 10 || test $? = 7
DEVELOPER_DIR=/custom "$tool" simctl launch "two words" && exit 10 || test $? = 7
SELECT_STATUS=1 "$tool" simctl list
"$tool" other
rm "{self.root}/simctl"
"$tool" simctl list -j
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ['/selected:2:list:-j', '/selected:3:boot:UUID',
                                                     '/selected:2:bootstatus:UUID', '/custom:2:launch:two words',
                                                     'fallback simctl list', 'fallback other', 'fallback simctl list -j'])

    def test_maestro_xcrun_forwards_other_commands(self):
        fake_bin = self.root / 'fake-usr-bin'
        result = self.run_shell(runner_function('write_ios_maestro_xcrun') + f'''
write_ios_maestro_xcrun "{self.root}"
sed 's#/usr/bin/xcrun#{fake_bin}/xcrun#' "{self.root}/xcrun" > "{self.root}/xcrun-test"
mkdir -p "{fake_bin}"
printf '#!/bin/sh\necho "real xcrun $*"\n' > "{fake_bin}/xcrun"
chmod +x "{fake_bin}/xcrun" "{self.root}/xcrun-test"
GITHUB_ACTIONS=false "{self.root}/xcrun-test" simctl list -j
"{self.root}/xcrun-test" devicectl device uninstall app --device x y
''')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'real xcrun simctl list -j\nreal xcrun devicectl device uninstall app --device x y\n')


if __name__ == '__main__':
    unittest.main()
