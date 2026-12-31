#!/usr/bin/env node
// Runs driverless E2E scenarios on one booted device (Android emulator or iOS simulator).
//
//   node scripts/e2e/run.mjs --platform android --apps <dir> [--results <dir>] <scenario...>
//
// Android apps are read from <dir>/<app-scenario>.apk, iOS apps from <dir>/<app-scenario>/App.app.
// Scenarios run one after another; each one starts from a fresh install and fresh server state.
// A scenario fails on its first unmet expectation. There are no retries.
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import process from 'node:process';
import { parseArgs } from 'node:util';
import { defaultPort } from '../maestro/scenarios.mjs';
import { createDevice } from './device.mjs';
import { E2E, FakeServer } from './harness.mjs';
import { e2eScenarios } from './scenarios.mjs';

const SCENARIO_TIMEOUT_MS = Number(process.env.CAPGO_E2E_SCENARIO_TIMEOUT_MS ?? 240_000);

const { values, positionals } = parseArgs({
  allowPositionals: true,
  options: {
    platform: { type: 'string' },
    apps: { type: 'string' },
    results: { type: 'string', default: 'e2e-results' },
  },
});

const platform = values.platform;
if (platform !== 'android' && platform !== 'ios') {
  console.error('--platform must be android or ios');
  process.exit(2);
}
const appsDir = path.resolve(values.apps ?? '');
// Results are written, so keep them inside the working directory: no absolute paths, no `..` escapes.
const resultsDir = path.resolve(process.cwd(), values.results);
const resultsRelative = path.relative(process.cwd(), resultsDir);
if (!resultsRelative || resultsRelative.startsWith('..') || path.isAbsolute(resultsRelative)) {
  console.error(`--results must be a directory inside ${process.cwd()}`);
  process.exit(2);
}
const selected = positionals.length ? positionals : Object.keys(e2eScenarios);

for (const id of selected) {
  if (!e2eScenarios[id]) {
    console.error(`Unknown E2E scenario: ${id}. Known: ${Object.keys(e2eScenarios).join(', ')}`);
    process.exit(2);
  }
}

function appPath(appScenarioId) {
  return platform === 'android'
    ? path.join(appsDir, `${appScenarioId}.apk`)
    : path.join(appsDir, appScenarioId, 'App.app');
}

function withTimeout(promise, ms, label) {
  let timer;
  return Promise.race([
    promise.finally(() => clearTimeout(timer)),
    new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`${label} exceeded ${ms} ms`)), ms);
    }),
  ]);
}

await mkdir(resultsDir, { recursive: true });
const server = new FakeServer({ port: defaultPort, logFile: path.join(resultsDir, 'fake-capgo-server.log') });
const device = createDevice(platform, { port: defaultPort });
const results = [];
const startedAll = Date.now();

await server.start();
try {
  console.log(`Preparing ${platform} device`);
  await device.prepare();

  for (const id of selected) {
    const { app, run } = e2eScenarios[id];
    const t = new E2E({ server, device, scenario: app });
    t.ctx = {
      appScenarioId: app,
      install: async () => {
        t.step(`install ${app}`);
        await device.install(appPath(app));
      },
    };
    const started = Date.now();
    console.log(`\n=== ${id} (app ${app}) ===`);
    try {
      await server.control('reset', app);
      await t.resetChannel();
      await withTimeout(run(t), SCENARIO_TIMEOUT_MS, id);
      const seconds = ((Date.now() - started) / 1000).toFixed(1);
      console.log(`PASS ${id} in ${seconds}s`);
      results.push({ id, ok: true, seconds });
    } catch (error) {
      const seconds = ((Date.now() - started) / 1000).toFixed(1);
      console.error(`FAIL ${id} after ${seconds}s: ${error.message}`);
      results.push({ id, ok: false, seconds, error: error.message });
      const dir = path.join(resultsDir, id);
      await mkdir(dir, { recursive: true });
      await device.collectLogs(path.join(dir, `${platform}-device.log`)).catch(() => {});
      await writeFile(path.join(dir, 'last-report.json'), JSON.stringify(t.lastReport, null, 2)).catch(() => {});
      await server
        .state(app)
        .then((state) => writeFile(path.join(dir, 'server-state.json'), JSON.stringify(state, null, 2)))
        .catch(() => {});
    } finally {
      await device.kill().catch(() => {});
    }
  }
} finally {
  device.stop?.();
  await server.stop();
}

const total = ((Date.now() - startedAll) / 1000).toFixed(1);
console.log(`\n${platform} E2E summary (${total}s):`);
for (const result of results) {
  console.log(`  ${result.ok ? 'PASS' : 'FAIL'} ${result.id} (${result.seconds}s)${result.ok ? '' : ` - ${result.error.split('\n')[0]}`}`);
}
await writeFile(path.join(resultsDir, 'summary.json'), JSON.stringify({ platform, total, results }, null, 2));
process.exit(results.every((result) => result.ok) ? 0 : 1);
