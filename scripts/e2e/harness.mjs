// Runner side of the driverless E2E channel. Every wait is event driven: it polls the local fake
// server (no device round trip) for an exact state and fails at a fixed deadline. Nothing retries.
import { spawn } from 'node:child_process';
import { createWriteStream } from 'node:fs';
import { mkdir } from 'node:fs/promises';
import path from 'node:path';
import { repoRoot } from '../maestro/scenarios.mjs';
import { sleep } from './device.mjs';

const POLL_MS = 100;
export const DEFAULT_WAIT_MS = Number(process.env.CAPGO_E2E_WAIT_MS ?? 30_000);

export class FakeServer {
  constructor({ port, logFile }) {
    this.port = port;
    this.logFile = logFile;
    this.baseUrl = `http://127.0.0.1:${port}`;
  }

  async start() {
    const relative = path.relative(process.cwd(), path.resolve(this.logFile));
    if (!relative || relative.startsWith('..') || path.isAbsolute(relative)) {
      throw new Error(`Fake server log must be inside ${process.cwd()}: ${this.logFile}`);
    }
    await mkdir(path.dirname(this.logFile), { recursive: true });
    const log = createWriteStream(this.logFile, { flags: 'a' });
    this.child = spawn(process.execPath, [path.join(repoRoot, 'scripts/maestro/fake-capgo-server.mjs')], {
      cwd: repoRoot,
      env: { ...process.env, CAPGO_MAESTRO_PORT: String(this.port) },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    this.child.stdout.pipe(log);
    this.child.stderr.pipe(log);
    const deadline = Date.now() + 15_000;
    while (Date.now() < deadline) {
      if (this.child.exitCode !== null) {
        throw new Error(`Fake server exited early (code ${this.child.exitCode}); see ${this.logFile}`);
      }
      try {
        const response = await fetch(`${this.baseUrl}/health`);
        if (response.ok) {
          return;
        }
      } catch {
        // Not listening yet.
      }
      await sleep(POLL_MS);
    }
    throw new Error('Fake server did not start within 15 s');
  }

  async stop() {
    if (this.child && this.child.exitCode === null) {
      this.child.kill('SIGTERM');
      await new Promise((resolve) => this.child.once('close', resolve));
    }
  }

  async request(method, pathname, body) {
    const response = await fetch(`${this.baseUrl}${pathname}`, {
      method,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (!response.ok) {
      throw new Error(`${method} ${pathname} -> HTTP ${response.status}`);
    }
    return response.status === 204 ? null : response.json();
  }

  control(action, scenario) {
    return this.request('POST', `/api/control/${action}?scenario=${encodeURIComponent(scenario)}`);
  }

  fault(scenario, target, mode) {
    return this.request(
      'POST',
      `/api/control/fault?scenario=${encodeURIComponent(scenario)}&target=${target}&mode=${mode}`,
    );
  }

  state(scenario) {
    return this.request('GET', `/api/control/state?scenario=${encodeURIComponent(scenario)}`);
  }

  report() {
    return this.request('GET', '/api/control/e2e/report');
  }
}

export class E2E {
  constructor({ server, device, scenario, log = console.log }) {
    this.server = server;
    this.device = device;
    this.scenario = scenario;
    this.log = log;
    this.lastReport = null;
  }

  step(message) {
    this.log(`  - ${message}`);
  }

  async resetChannel() {
    await this.server.request('POST', '/api/control/e2e/reset');
  }

  // Resolves with the latest report once `predicate(report)` holds; fails with the last state seen.
  async waitFor(description, predicate, timeoutMs = DEFAULT_WAIT_MS) {
    const started = Date.now();
    const deadline = started + timeoutMs;
    while (Date.now() < deadline) {
      const report = await this.server.report();
      this.lastReport = report;
      if (report.seq > 0 && predicate(report)) {
        this.step(`${description} (${Date.now() - started} ms)`);
        return report;
      }
      await sleep(POLL_MS);
    }
    const snapshot = JSON.stringify(this.lastReport?.snapshot ?? null);
    throw new Error(`Timed out after ${timeoutMs} ms waiting for: ${description}\nLast app state: ${snapshot}`);
  }

  // Each fragment must appear in the rendered app text, like the visible-text assertions it replaces.
  waitForText(description, fragments, timeoutMs) {
    const patterns = fragments.map((fragment) => (fragment instanceof RegExp ? fragment : null));
    return this.waitFor(
      description,
      (report) =>
        fragments.every((fragment, index) =>
          patterns[index] ? patterns[index].test(report.text) : report.text.includes(fragment),
        ),
      timeoutMs,
    );
  }

  waitForSnapshot(description, expected, timeoutMs) {
    return this.waitFor(
      description,
      (report) =>
        report.snapshot && Object.entries(expected).every(([key, value]) => report.snapshot[key] === value),
      timeoutMs,
    );
  }

  // Waits for a JS context that has not reported before: a cold launch or a WebView reload.
  async waitForNewBoot(previousBoots, timeoutMs) {
    return this.waitFor(
      'a new app JS context reported',
      (report) => report.boot && !previousBoots.includes(report.boot),
      timeoutMs,
    );
  }

  async boots() {
    return (await this.server.report()).boots ?? [];
  }

  async waitForReady(timeoutMs = 60_000) {
    return this.waitForText('harness ready', ['Harness: ready'], timeoutMs);
  }

  async command(kind, value, timeoutMs = 15_000) {
    const { id } = await this.server.request('POST', '/api/control/e2e/command', { kind, value });
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const { state } = await this.server.request('GET', `/api/control/e2e/command-state?id=${id}`);
      if (state === 'acked') {
        return;
      }
      await sleep(POLL_MS);
    }
    throw new Error(`The app did not pick up command ${kind}:${value} within ${timeoutMs} ms`);
  }

  // Runs a harness quick action and waits for its marker, like tapping its button did.
  async action(actionId, marker = actionId, { outcome = 'success', timeoutMs } = {}) {
    this.step(`action ${actionId}`);
    await this.command('action', actionId);
    if (marker === null) {
      return null;
    }
    const outcomes = Array.isArray(outcome) ? outcome : [outcome];
    return this.waitFor(
      `marker ${marker}:${outcomes.join('|')}`,
      (report) => outcomes.some((entry) => report.snapshot?.lastActionMarker === `${marker}:${entry}`),
      timeoutMs,
    );
  }

  async waitForServer(description, predicate, timeoutMs = DEFAULT_WAIT_MS, scenario = this.scenario) {
    const started = Date.now();
    const deadline = started + timeoutMs;
    let state = null;
    while (Date.now() < deadline) {
      state = await this.server.state(scenario);
      if (predicate(state.debug ?? {}, state)) {
        this.step(`server: ${description} (${Date.now() - started} ms)`);
        return state;
      }
      await sleep(POLL_MS);
    }
    throw new Error(`Timed out after ${timeoutMs} ms waiting for server: ${description}\nLast state: ${JSON.stringify(state?.debug ?? null)}`);
  }

  // Lifecycle barrier: wait until the plugin's own background handler logged that it checked for a
  // pending update. Foreground handling runs after it on the same thread, so resuming cannot race it.
  async backgroundAndResume() {
    const pattern = /Check(ing)? for pending update/;
    const before = this.device.logs.count(pattern);
    this.step('background');
    await this.device.background();
    const deadline = Date.now() + 15_000;
    while (this.device.logs.count(pattern) <= before) {
      if (Date.now() > deadline) {
        throw new Error('The plugin did not handle the background transition within 15 s');
      }
      await sleep(50);
    }
    this.step('plugin handled background; resume');
    await this.device.resume();
  }

  // A user closes an app from the background, never mid-frame. Backgrounding first lets the OS flush
  // pending native writes (Android runs QueuedWork on onStop), then the process is killed.
  async coldLaunch() {
    const boots = await this.boots();
    this.step('background then kill');
    await this.device.background();
    await this.device.kill();
    this.step('launch');
    await this.device.launch();
    await this.waitForNewBoot(boots, 60_000);
  }
}
