import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import process from 'node:process';

const flowDir = new URL('../../.maestro/ios/', import.meta.url);
const [, deferred] = Bun.YAML.parse(await readFile(new URL('live-update-deferred.yaml', flowDir), 'utf8'));
const [, core] = Bun.YAML.parse(await readFile(new URL('assert-live-update-core.yaml', flowDir), 'utf8'));
const call = deferred.find((step) => step.runFlow?.file === 'assert-live-update-core.yaml')?.runFlow;
assert.ok(call?.env, 'Deferred relaunch must supply the core assertion parameters');

const fields = {
  FIRST_BUILD_LABEL: 'Build label: 1.2.3+deferred',
  SCENARIO_LINE: 'Scenario: deferred',
  DIRECT_UPDATE_LINE: 'Direct update mode: false',
  AUTO_UPDATE_ENABLED_LINE: 'Auto update enabled: true',
  AUTO_UPDATE_AVAILABLE_LINE: 'Auto update available: true',
  FIRST_NOTIFY_READY_LINE: 'Notify app ready: ok (1.2.3+deferred)',
  DOWNLOADED_SOURCE_LINE: 'Current bundle source: downloaded',
  FIRST_CURRENT_VERSION_LINE: 'Current bundle version: 1.2.3+deferred',
};
const parameters = Object.fromEntries(
  Object.entries(call.env).map(([name, reference]) => {
    const source = /^\$\{(\w+)\}$/.exec(reference)?.[1];
    assert.ok(Object.hasOwn(fields, source), `Missing deferred fixture for ${source}`);
    const escaped = fields[source].replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`);
    return [name, `.*${escaped}.*`];
  }),
);
const template = core.find((step) => step.extendedWaitUntil?.visible.includes('${'))?.extendedWaitUntil.visible;
assert.ok(template, 'Core assertion must wait for the pinned state summary');
const pattern = template.replace(/\$\{(\w+)\}/g, (_, name) => {
  assert.ok(Object.hasOwn(parameters, name), `Deferred flow does not supply ${name}`);
  return parameters[name];
});
const matcher = new RegExp(`^${pattern}$`);
const summary = `Harness: ready | ${Object.values(fields).join(' | ')} | Next bundle version: none`;
assert.match(summary, matcher);
assert.doesNotMatch(summary.replace('Harness: ready', 'Harness: booting'), matcher);
for (const field of Object.values(fields)) {
  assert.doesNotMatch(summary.replace(field, 'incorrect state'), matcher, `Must check ${field}`);
}

const [, recovery] = Bun.YAML.parse(await readFile(new URL('edge-case-recover-deferred.yaml', flowDir), 'utf8'));
const [, wait] = Bun.YAML.parse(await readFile(new URL('edge-case-wait-summary.yaml', flowDir), 'utf8'));
assert.equal(wait[0].extendedWaitUntil?.visible, '${SUMMARY_PATTERN}');
assert.deepEqual(
  recovery
    .filter((step) => step.runFlow?.file === 'edge-case-wait-summary.yaml')
    .map((step) => step.runFlow.env.SUMMARY_PATTERN),
  ['${BUILTIN_PATTERN}', '${DOWNLOADED_PATTERN}', '${APPLIED_PATTERN}'],
  'Recovery must prove the original, queued and active bundle states in order',
);
const coldLaunch = recovery.findIndex((step) => step.runFlow?.file === '../helpers/cold-launch-app.yaml');
const relaunch = recovery.findIndex((step) => step.launchApp?.arguments?.isE2E);
assert.ok(coldLaunch >= 0 && relaunch > coldLaunch, 'The conditional launch must precede activation');
assert.equal(recovery[coldLaunch].runFlow.when.true, '${EDGE_CASE_ID != "edge-kill-download"}');
assert.equal(recovery[relaunch - 4]?.pressKey, 'Home');
assert.deepEqual(recovery[relaunch - 3], { launchApp: { stopApp: false, permissions: {} } });
assert.deepEqual(
  recovery[relaunch - 2]?.extendedWaitUntil,
  { visible: '${APPLIED_PATTERN}', timeout: '${output.activationMs}' },
  'Every deferred recovery must acknowledge activation before the cold persistence check',
);
assert.equal(
  recovery[relaunch - 5]?.evalScript,
  '${output.activationMs = Math.floor(Number(CAPGO_MAESTRO_SUMMARY_WAIT_MS || 120000) / (EDGE_CASE_ID == "edge-kill-download" ? 1 : 2))}',
  'Only kill recovery already had two full waits',
);
assert.deepEqual(recovery[relaunch].launchApp.permissions, {}, 'Leave simulator permissions unchanged on relaunch');
assert.notEqual(recovery[relaunch].launchApp.stopApp, false, 'Persistence must still be checked after a cold launch');
const runner = await readFile(new URL('run-ios-live-update.sh', import.meta.url), 'utf8');
assert.match(runner, /edge-case-recover-deferred\.yaml[^|]+"EDGE_CASE_ID=\$edge_case_id"/);
const killRecovery = runner.split('if [[ "$edge_case_id" == "edge-kill-download" ]]; then')[1]?.split('  else')[0];
assert.ok(killRecovery, 'The runner must handle kill-download before Maestro starts');
assert.match(killRecovery, /downloads\.aborted >= 1.*bundle none/s);
const restart = recovery[0].runFlow;
assert.equal(restart.when.true, '${EDGE_CASE_ID == "edge-kill-download"}');
assert.deepEqual(restart.commands[0], { runScript: 'edge-case-mark-launch.js' });
assert.deepEqual(restart.commands[1], { launchApp: { stopApp: false, permissions: {} } });
assert.equal(restart.commands[2].runScript.file, 'edge-case-wait-launch.js');
assert.equal(restart.commands[2].runScript.env.WAIT_STAGE, 'queued');
assert.equal(recovery[1].runFlow.env.SUMMARY_PATTERN, '${BUILTIN_PATTERN}');
assert.equal(
  recovery[1].runFlow.env.CAPGO_MAESTRO_SUMMARY_WAIT_MS,
  '${EDGE_CASE_ID == "edge-kill-download" ? output.remainingSummaryMs : (CAPGO_MAESTRO_SUMMARY_WAIT_MS || 120000)}',
);
assert.equal(recovery[coldLaunch - 1]?.runScript, 'edge-case-mark-launch.js');
assert.equal(recovery[coldLaunch + 2]?.runFlow?.env?.CAPGO_MAESTRO_SUMMARY_WAIT_MS, '${output.remainingSummaryMs}');
assert.deepEqual(recovery[coldLaunch + 1]?.runScript, {
  file: 'edge-case-wait-launch.js',
  env: {
    WAIT_STAGE: '${EDGE_CASE_ID == "edge-kill-download" ? "resumed" : "queued"}',
    SUMMARY_BUDGET: '${CAPGO_MAESTRO_SUMMARY_WAIT_MS || 120000}',
    HOST_SERVER_URL: '${HOST_SERVER_URL}',
    SCENARIO_ID: '${SCENARIO_ID}',
  },
});
assert.equal(recovery[coldLaunch + 2]?.runFlow?.env?.SUMMARY_PATTERN, '${DOWNLOADED_PATTERN}');
assert.equal(recovery[relaunch - 1]?.runScript, 'edge-case-mark-launch.js');
assert.deepEqual(recovery[relaunch + 1]?.runScript, {
  file: 'edge-case-wait-launch.js',
  env: {
    WAIT_STAGE: 'applied',
    HOST_SERVER_URL: '${HOST_SERVER_URL}',
    SCENARIO_ID: '${SCENARIO_ID}',
    SUMMARY_BUDGET: '${output.activationMs}',
  },
});
assert.equal(recovery[relaunch + 2]?.runFlow?.env?.SUMMARY_PATTERN, '${APPLIED_PATTERN}');
assert.equal(recovery[relaunch + 2]?.runFlow?.env?.CAPGO_MAESTRO_SUMMARY_WAIT_MS, '${output.remainingSummaryMs}');
// Each case gets fresh Maestro globals and its own module cache.
const fixture = fileURLToPath(new URL('test-applied-wait.mjs', import.meta.url));
// Budget, first fresh launch poll, first matching version poll, expected elapsed time.
for (const args of [
  ['180000', '2', 'Infinity', '10000', 'smoke'],
  ['180000', 'Infinity', '1', '30000', 'smoke'],
  ['120000', '2', '1', '10000'],
  ['120000', '1', '2', '10000'],
  ['120000', 'Infinity', '1', '30000'],
  ['8000', 'Infinity', '1', '0'],
  ['120000', '2', '1', '10000', 'queued'],
  ['120000', '1', '2', '10000', 'queued'],
  ['120000', 'Infinity', '1', '30000', 'queued'],
  ['120000', 'Infinity', '1', '5000', 'resumed'],
  ['120000', 'Infinity', 'Infinity', '5000', 'resumed'],
]) {
  execFileSync(process.execPath, [fixture, ...args], { timeout: 5000 });
}

function checkFirstLaunch(steps, smoke = false) {
  assert.equal(
    steps[0].evalScript,
    smoke
      ? '${output.beforeLaunchMs = typeof PRELAUNCH_MS === "undefined" ? 0 : Number(PRELAUNCH_MS)}'
      : '${output.beforeLaunchMs = Number(PRELAUNCH_MS)}',
  );
  assert.deepEqual(steps[1].runFlow, {
    when: { true: '${output.beforeLaunchMs == 0}' },
    commands: smoke
      ? ['stopApp', { runScript: 'ios/edge-case-mark-launch.js' }, { launchApp: { arguments: { isE2E: true } } }]
      : [{ runScript: 'edge-case-mark-launch.js' }, { launchApp: { permissions: {} } }],
  });
  return 1;
}

for (const file of [
  'assert-live-update-summary.yaml',
  '../example-app-api-smoke-sequence-manual-zip-ios.yaml',
  '../example-app-api-smoke-no-persist-ios.yaml',
  '../example-app-api-smoke-sequence-config-guards-ios.yaml',
]) {
  const [, steps] = Bun.YAML.parse(await readFile(new URL(file, flowDir), 'utf8'));
  const smoke = file.startsWith('../');
  const index = checkFirstLaunch(steps, smoke);
  const prefix = smoke ? 'ios/' : '';
  const hint = steps[index + 1].runScript;
  assert.equal(hint.file, prefix + 'edge-case-wait-launch.js');
  assert.equal(hint.env.WAIT_STAGE, smoke ? 'smoke' : 'applied');
  assert.equal(hint.env.SUMMARY_BUDGET, smoke ? '180000' : '120000');
  assert.deepEqual(steps[index + 2].extendedWaitUntil, {
    visible: smoke ? '@capgo/capacitor-updater' : '${SUMMARY_PATTERN}',
    timeout: '${output.remainingSummaryMs}',
  });
}

const [, direct] = Bun.YAML.parse(await readFile(new URL('edge-case-recover-direct.yaml', flowDir), 'utf8'));
const launch = direct.findIndex((step) => step.runFlow === '../helpers/cold-launch-app.yaml');
assert.equal(direct[launch - 1]?.runScript, 'edge-case-mark-launch.js');
const readiness = direct[launch + 1]?.runScript;
assert.equal(readiness?.file, 'edge-case-wait-launch.js');
assert.equal(readiness.env.WAIT_STAGE, 'applied');
assert.equal(readiness.env.SUMMARY_BUDGET, '${CAPGO_MAESTRO_SUMMARY_WAIT_MS || 180000}');
assert.deepEqual(direct[launch + 2]?.extendedWaitUntil, {
  visible: '${APPLIED_PATTERN}|${DOWNLOADED_PATTERN}',
  timeout: '${output.remainingSummaryMs}',
});

const [, onLaunch] = Bun.YAML.parse(await readFile(new URL('live-update-on-launch.yaml', flowDir), 'utf8'));
const queued = onLaunch.find((step) => step.runFlow?.when?.visible === '${QUEUED_PATTERN}')?.runFlow;
assert.equal(queued?.commands[0]?.pressKey, 'Home');
for (const [steps, visible, stage] of [
  [onLaunch, '${APPLIED_PATTERN}|${QUEUED_PATTERN}', 'queued'],
  [queued.commands, '${APPLIED_PATTERN}', 'applied'],
]) {
  const index = steps === onLaunch ? checkFirstLaunch(steps) : steps.findIndex((step) => step.launchApp);
  if (steps !== onLaunch) {
    assert.equal(steps[index - 1]?.runScript, 'edge-case-mark-launch.js');
    assert.deepEqual(steps[index].launchApp.permissions, {});
  }
  assert.deepEqual(steps[index + 1]?.runScript, {
    file: 'edge-case-wait-launch.js',
    env: {
      WAIT_STAGE: stage,
      HOST_SERVER_URL: '${HOST_SERVER_URL}',
      SCENARIO_ID: 'on-launch',
      SUMMARY_BUDGET: '120000',
    },
  });
  assert.deepEqual(steps[index + 2]?.extendedWaitUntil, { visible, timeout: '${output.remainingSummaryMs}' });
}
assert.deepEqual(onLaunch.slice(-2), [
  { assertVisible: '${APPLIED_PATTERN}' },
  { assertVisible: '@capgo/capacitor-updater' },
]);
console.log('Deferred, direct and on-launch flow checks passed.');
