#!/usr/bin/env python3
"""Bound Maestro teardown after its final summary and successful JUnit report."""
import os
from pathlib import Path
import re
import selectors
import signal
import subprocess
import sys
import tempfile
import time
import zipfile
import xml.etree.ElementTree as ET


def report_passed(report):
    try:
        root = ET.parse(report).getroot()
        cases = list(root.iter('testcase'))
        return bool(cases) and not any(
            list(root.iter(tag)) for tag in ('failure', 'error', 'skipped')
        ) and all(
            int(suite.get('failures', '0')) == 0 and int(suite.get('errors', '0')) == 0
            for suite in root.iter('testsuite')
        )
    except (OSError, ET.ParseError, ValueError):
        return False


ROOT = Path(__file__).resolve().parents[2]
FLOWS = {
    'manual-zip': ROOT / '.maestro/android/example-app-smoke.yaml',
    'manual-zip-no-persist': ROOT / '.maestro/android/example-app-smoke-no-persist.yaml',
    'manual-zip-config-guards': ROOT / '.maestro/android/example-app-smoke-config-guards.yaml',
}


def install_driver(device, deadline):
    # Use platform-tools for the same two APKs that Maestro 2.4.0 would
    # transfer over dadb before the first flow. The shell resets both first.
    jar = Path.home() / '.maestro/lib/maestro-client.jar'
    with zipfile.ZipFile(jar) as archive, tempfile.TemporaryDirectory() as directory:
        for name in ('maestro-app.apk', 'maestro-server.apk'):
            print(f'Installing {name} on {device}', flush=True)
            apk = archive.extract(name, directory)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError('Android driver installation exhausted startup budget')
            subprocess.run(
                ['adb', '-s', device, 'install', '-r', '-t', apk],
                check=True, timeout=min(30, remaining),
            )
    print('Maestro Android driver installed', flush=True)


def run(timeout, scenario, device):
    if not 0 < timeout <= 600:
        raise ValueError('Maestro timeout must be between 0 and 600 seconds')
    if scenario not in FLOWS:
        raise ValueError('Unknown Android smoke scenario')
    if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}', device):
        raise ValueError('Invalid Android device identifier')
    results = ROOT / 'maestro-results'
    results.mkdir(exist_ok=True)
    report = results / 'junit.xml'
    command = [
        'maestro', 'test', '--config', str(ROOT / '.maestro/config.yaml'), str(FLOWS[scenario]),
        '--platform', 'android', '--udid', device,
        '--format', 'junit', '--output', str(report),
        '--debug-output', str(results / 'debug'), '--flatten-debug-output',
        '--test-output-dir', str(results / 'artifacts'),
    ]
    # A report from an earlier attempt must never authorize success.
    try:
        os.remove(report)
    except FileNotFoundError:
        pass
    env = os.environ.copy()
    if env.get('CAPGO_PREINSTALL_ANDROID_DRIVER') == '1':
        started = time.monotonic()
        driver_budget = int(env['MAESTRO_DRIVER_STARTUP_TIMEOUT'])
        try:
            install_driver(device, started + min(timeout, driver_budget / 1000))
        except (subprocess.TimeoutExpired, TimeoutError) as error:
            print(f'Android driver installation timed out: {error}', file=sys.stderr)
            return 124
        elapsed = time.monotonic() - started
        remaining_ms = driver_budget - int(elapsed * 1000)
        timeout -= elapsed
        if remaining_ms <= 0 or timeout <= 0:
            print('Android driver installation exhausted startup budget', file=sys.stderr)
            return 124
        env['MAESTRO_DRIVER_STARTUP_TIMEOUT'] = str(remaining_ms)
        command.append('--no-reinstall-driver')
    return run_command(command, report, timeout, env)


def run_command(command, report, timeout, env):
    process = None
    termination_signal = 0

    def request_termination(signum, _frame):
        nonlocal termination_signal
        termination_signal = signum

    # Record cancellation instead of raising during Popen or interrupting cleanup.
    previous_handler = signal.signal(signal.SIGTERM, request_termination)
    try:
        process = subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)
            status = monitor_process(process, selector, report, timeout, lambda: termination_signal)
    finally:
        try:
            if process is not None:
                stop_process(process)
        finally:
            signal.signal(signal.SIGTERM, previous_handler)
    return 128 + termination_signal if termination_signal else status


def read_output(selector, output):
    for key, _ in selector.select(0.2):
        chunk = os.read(key.fileobj.fileno(), 65536)
        if not chunk:
            selector.unregister(key.fileobj)
            continue
        sys.stdout.buffer.write(chunk)
        sys.stdout.buffer.flush()
        output = (output + chunk.decode('utf-8', errors='replace'))[-8192:]
    return output


def monitor_process(process, selector, report, timeout, termination_signal):
    deadline = time.monotonic() + timeout
    passed_at = None
    output = ''
    while process.poll() is None:
        if termination_signal():
            return 128 + termination_signal()
        output = read_output(selector, output)
        summary_passed = bool(re.search(r'\b(\d+)/\1 Flow Passed\b', output))
        if summary_passed and report_passed(report):
            passed_at = passed_at or time.monotonic()
            if time.monotonic() - passed_at >= 5:
                print('Maestro flow and JUnit report passed; stopping stalled CLI teardown.', flush=True)
                return 0
        else:
            passed_at = None
        if time.monotonic() >= deadline:
            return 124
    return process.returncode


def signal_process_group(process, signum):
    try:
        os.killpg(process.pid, signum)
    except ProcessLookupError:
        pass


def stop_process(process):
    signal_process_group(process, signal.SIGTERM)
    try:
        process.wait(timeout=2)
    except subprocess.TimeoutExpired:
        pass
    # Descendants may outlive the CLI and keep its output pipe or device session open.
    signal_process_group(process, signal.SIGKILL)
    process.wait()
    os.set_blocking(process.stdout.fileno(), False)
    remaining = process.stdout.read()
    if remaining:
        sys.stdout.buffer.write(remaining)
    process.stdout.close()


if __name__ == '__main__':
    sys.exit(run(float(sys.argv[1]), sys.argv[2], sys.argv[3]))
