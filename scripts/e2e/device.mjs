// Device drivers for the driverless E2E harness. They only manage the app process
// (install, launch, background, kill); every assertion goes through the fake server, which
// the example app reports its state to. No UI automation driver runs on the device.
import { spawn } from 'node:child_process';

import { existsSync } from 'node:fs';
import path from 'node:path';

const APP_ID = 'app.capgo.updater';
const androidHome = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
const ADB =
  androidHome && existsSync(path.join(androidHome, 'platform-tools', 'adb'))
    ? path.join(androidHome, 'platform-tools', 'adb')
    : 'adb';
const ANDROID_ACTIVITY = `${APP_ID}/.MainActivity`;

function run(command, args, { timeoutMs = 30_000, allowFailure = false, input } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { stdio: ['pipe', 'pipe', 'pipe'] });
    let stdout = '';
    let stderr = '';
    const timer = setTimeout(() => {
      child.kill('SIGKILL');
      reject(new Error(`${command} ${args.join(' ')} timed out after ${timeoutMs} ms`));
    }, timeoutMs);
    child.stdout.on('data', (chunk) => {
      stdout += chunk;
    });
    child.stderr.on('data', (chunk) => {
      stderr += chunk;
    });
    child.on('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.on('close', (code) => {
      clearTimeout(timer);
      if (code !== 0 && !allowFailure) {
        reject(new Error(`${command} ${args.join(' ')} exited ${code}: ${stderr.trim() || stdout.trim()}`));
        return;
      }
      resolve({ code, stdout, stderr });
    });
    if (input !== undefined) {
      child.stdin.end(input);
    } else {
      child.stdin.end();
    }
  });
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// Collects the lines a long-running process prints (logcat, the iOS app console) so a test can
// wait for a log line as a lifecycle barrier instead of sleeping.
class LogStream {
  constructor() {
    this.lines = [];
    this.children = new Set();
  }

  attach(command, args) {
    const child = spawn(command, args, { stdio: ['ignore', 'pipe', 'pipe'] });
    let partial = '';
    const onData = (chunk) => {
      partial += chunk.toString();
      const parts = partial.split(/\r?\n/);
      partial = parts.pop() ?? '';
      this.lines.push(...parts);
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.on('close', () => this.children.delete(child));
    this.children.add(child);
    return child;
  }

  count(pattern) {
    return this.lines.reduce((total, line) => total + (pattern.test(line) ? 1 : 0), 0);
  }

  stop() {
    for (const child of this.children) {
      child.kill('SIGKILL');
    }
  }
}

// Polls a fast local probe until it holds. Used for device readiness, never to repeat a test step.
async function waitUntil(description, probe, timeoutMs, intervalMs = 250) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await probe()) {
      return;
    }
    await sleep(intervalMs);
  }
  throw new Error(`Timed out after ${timeoutMs} ms waiting for ${description}`);
}

export class AndroidDevice {
  constructor({ serial = process.env.ANDROID_SERIAL, port }) {
    this.serial = serial;
    this.port = port;
    this.platform = 'android';
  }

  adb(args, options) {
    const prefix = this.serial ? ['-s', this.serial] : [];
    return run(ADB, [...prefix, ...args], options);
  }

  async shell(command, options) {
    return (await this.adb(['shell', command], options)).stdout.trim();
  }

  async prepare() {
    await this.adb(['wait-for-device'], { timeoutMs: 120_000 });
    // Gate on the services install and launch need instead of retrying them when they fail.
    await waitUntil(
      'Android boot to complete',
      async () => (await this.shell('getprop sys.boot_completed', { allowFailure: true })) === '1',
      120_000,
    );
    await waitUntil(
      'the package manager to answer',
      async () =>
        (await this.adb(['shell', 'pm', 'path', 'android'], { allowFailure: true })).stdout.includes('package:'),
      60_000,
    );
    for (const setting of ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']) {
      await this.shell(`settings put global ${setting} 0`, { allowFailure: true });
    }
    await this.shell('input keyevent KEYCODE_WAKEUP', { allowFailure: true });
    await this.shell('wm dismiss-keyguard', { allowFailure: true });
    await this.adb(['reverse', `tcp:${this.port}`, `tcp:${this.port}`]);
    await this.adb(['logcat', '-c'], { allowFailure: true });
    this.logs = new LogStream();
    this.logs.attach(ADB, [...(this.serial ? ['-s', this.serial] : []), 'logcat', '-v', 'time']);
  }

  async install(apkPath) {
    await this.adb(['uninstall', APP_ID], { allowFailure: true, timeoutMs: 60_000 });
    await this.adb(['install', '-r', '-t', '-g', apkPath], { timeoutMs: 120_000 });
  }

  async launch() {
    await this.adb(['reverse', `tcp:${this.port}`, `tcp:${this.port}`]);
    await this.shell(`am start -W -n ${ANDROID_ACTIVITY} --ez isE2E true`, { timeoutMs: 60_000 });
  }

  async kill() {
    await this.shell(`am force-stop ${APP_ID}`);
    await waitUntil('the app process to exit', async () => !(await this.isRunning()), 15_000, 100);
  }

  async isRunning() {
    return (await this.shell(`pidof ${APP_ID}`, { allowFailure: true })) !== '';
  }

  async background() {
    await this.shell('input keyevent KEYCODE_HOME');
    await waitUntil(
      'the app to leave the foreground',
      async () =>
        !(await this.shell('dumpsys activity activities', { allowFailure: true }))
          .split('\n')
          .some((line) => /mResumedActivity|topResumedActivity/.test(line) && line.includes(APP_ID)),
      15_000,
      100,
    );
  }

  async resume() {
    await this.launch();
  }

  async collectLogs(file) {
    const { writeFile } = await import('node:fs/promises');
    await writeFile(file, `${this.logs?.lines.join('\n') ?? ''}\n`);
  }

  stop() {
    this.logs?.stop();
  }
}

export class IosDevice {
  constructor({ udid = process.env.CAPGO_E2E_IOS_UDID ?? 'booted' }) {
    this.udid = udid;
    this.platform = 'ios';
  }

  simctl(args, options) {
    return run('xcrun', ['simctl', ...args], options);
  }

  async prepare() {
    await this.simctl(['bootstatus', this.udid, '-b'], { timeoutMs: 240_000 });
    // bootstatus returns before SpringBoard takes app requests, and the first simctl app call can
    // then block. Launching a system app only returns once SpringBoard can launch apps. It stays
    // open: simctl terminate can hang on a freshly booted simulator, and the test app launches over it.
    await this.simctl(['launch', this.udid, 'com.apple.Preferences'], { timeoutMs: 120_000 });
    this.logs = new LogStream();
  }

  async install(appPath) {
    // uninstall terminates a running copy first.
    await this.simctl(['uninstall', this.udid, APP_ID], { allowFailure: true, timeoutMs: 60_000 });
    await this.simctl(['install', this.udid, appPath], { timeoutMs: 120_000 });
    // Simulator apps run as host processes from this per-install bundle path, so the host process
    // table shows the app pid directly, without asking the simulator.
    const { stdout } = await this.simctl(['get_app_container', this.udid, APP_ID], { timeoutMs: 60_000 });
    this.appBundlePath = `${stdout.trim()}/`;
  }

  async appPid() {
    const { stdout } = await run('pgrep', ['-f', this.appBundlePath], { allowFailure: true, timeoutMs: 10_000 });
    const pid = Number(stdout.trim().split('\n')[0]);
    return Number.isSafeInteger(pid) && pid > 0 ? pid : null;
  }

  // A new process: its console (a pty, so Swift print is line buffered) feeds the log stream and
  // exits when the app dies.
  async launch() {
    const previous = await this.appPid();
    const child = this.logs.attach('xcrun', [
      'simctl',
      'launch',
      '--console-pty',
      '--terminate-running-process',
      this.udid,
      APP_ID,
    ]);
    this.appConsole = child;
    await waitUntil(
      'the app process to start',
      async () => {
        if (child.exitCode !== null || child.signalCode !== null) {
          throw new Error(`simctl launch exited early:\n${this.logs.lines.slice(-20).join('\n')}`);
        }
        const pid = await this.appPid();
        if (pid === null || pid === previous) {
          return false;
        }
        this.pid = pid;
        return true;
      },
      60_000,
      50,
    );
  }

  // Simulator apps are host processes: SIGKILL ends the app at once, like a user force quit,
  // without simctl terminate, which can block while SpringBoard is busy.
  async kill() {
    const pid = this.pid ?? (await this.appPid());
    const child = this.appConsole;
    this.pid = null;
    this.appConsole = null;
    if (pid === null) {
      return;
    }
    try {
      process.kill(pid, 'SIGKILL');
    } catch (error) {
      if (error.code !== 'ESRCH') throw error;
    }
    await waitUntil(
      'the app process to exit',
      async () => {
        try {
          process.kill(pid, 0);
          return false;
        } catch (error) {
          if (error.code === 'ESRCH') return true;
          throw error;
        }
      },
      15_000,
      50,
    );
    if (child) {
      await waitUntil(
        'the app console to close',
        async () => child.exitCode !== null || child.signalCode !== null,
        15_000,
        50,
      );
    }
  }

  async background() {
    // Bringing another app to the front sends ours through the real background lifecycle.
    await this.simctl(['launch', this.udid, 'com.apple.Preferences'], { timeoutMs: 60_000 });
  }

  // Foregrounds the running process; simctl launch without --terminate-running-process keeps it.
  async resume() {
    await this.simctl(['launch', this.udid, APP_ID], { timeoutMs: 60_000 });
  }

  async collectLogs(file) {
    const { writeFile } = await import('node:fs/promises');
    await writeFile(file, `${this.logs?.lines.join('\n') ?? ''}\n`);
  }

  stop() {
    this.logs?.stop();
  }
}

export function createDevice(platform, options) {
  if (platform === 'android') {
    return new AndroidDevice(options);
  }
  if (platform === 'ios') {
    return new IosDevice(options);
  }
  throw new Error(`Unknown platform: ${platform}`);
}

export { APP_ID, run, sleep, waitUntil };
