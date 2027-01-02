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
  recovery.filter((step) => step.runFlow?.file === 'edge-case-wait-summary.yaml').map((step) => step.runFlow.env.SUMMARY_PATTERN),
  ['${BUILTIN_PATTERN}', '${DOWNLOADED_PATTERN}', '${APPLIED_PATTERN}'],
  'Recovery must prove the original, queued and active bundle states in order',
);
const coldLaunch = recovery.findIndex((step) => step.runFlow?.file === '../helpers/cold-launch-app.yaml');
const relaunch = recovery.findIndex((step) => step.launchApp?.arguments?.isE2E);
assert.ok(coldLaunch >= 0 && relaunch > coldLaunch, 'The conditional launch must precede activation');
assert.equal(recovery[coldLaunch].runFlow.when.true, '${EDGE_CASE_ID != "edge-kill-download"}');
const runner = await readFile(new URL('run-ios-live-update.sh', import.meta.url), 'utf8');
assert.match(runner, /edge-case-recover-deferred\.yaml[^|]+"EDGE_CASE_ID=\$edge_case_id"/);
const killRecovery = runner.split('if [[ "$edge_case_id" == "edge-kill-download" ]]; then')[1]?.split('  else')[0];
assert.ok(killRecovery, 'The runner must handle kill-download before Maestro starts');
assert.match(killRecovery, /downloads\.aborted >= 1.*bundle none.*launch_example_app/s);
assert.ok(recovery.slice(coldLaunch + 1, relaunch).some((step) => step.runFlow?.env?.SUMMARY_PATTERN === '${DOWNLOADED_PATTERN}'));
assert.equal(recovery[relaunch - 1]?.runScript, 'edge-case-mark-launch.js');
assert.deepEqual(recovery[relaunch + 1]?.runScript, {
  file: 'edge-case-wait-applied.js',
  env: {
    HOST_SERVER_URL: '${HOST_SERVER_URL}',
    SCENARIO_ID: '${SCENARIO_ID}',
    SUMMARY_BUDGET: '${CAPGO_MAESTRO_SUMMARY_WAIT_MS || 120000}',
  },
});
assert.equal(recovery[relaunch + 2]?.runFlow?.env?.SUMMARY_PATTERN, '${APPLIED_PATTERN}');
assert.equal(recovery[relaunch + 2]?.runFlow?.env?.CAPGO_MAESTRO_SUMMARY_WAIT_MS, '${output.remainingSummaryMs}');
// Each case gets fresh Maestro globals and its own module cache.
const fixture = fileURLToPath(new URL('test-applied-wait.mjs', import.meta.url));
// Budget, first fresh launch poll, first matching version poll, expected elapsed time.
for (const args of [
  ['120000', '2', '1', '10000'],
  ['120000', '1', '2', '10000'],
  ['120000', 'Infinity', '1', '30000'],
  ['8000', 'Infinity', '1', '0'],
]) {
  execFileSync(process.execPath, [fixture, ...args], { timeout: 5000 });
}

const [, direct] = Bun.YAML.parse(await readFile(new URL('edge-case-recover-direct.yaml', flowDir), 'utf8'));
const branch = direct.find((step) => step.runFlow?.when)?.runFlow;
assert.equal(branch?.when.visible, '${DOWNLOADED_PATTERN}');
assert.equal(branch.commands[0].pressKey, 'Home');
for (const steps of [direct, branch.commands]) {
  const launch = steps.findIndex((step) => step === 'launchApp' || step.runFlow === '../helpers/cold-launch-app.yaml');
  assert.equal(steps[launch - 1]?.runScript, 'edge-case-mark-launch.js');
  assert.deepEqual(steps[launch + 1]?.runScript, recovery[relaunch + 1].runScript, 'Poll the host before querying the WebView');
}
assert.deepEqual(direct.find((step) => step.extendedWaitUntil)?.extendedWaitUntil, {
  visible: '${APPLIED_PATTERN}|${DOWNLOADED_PATTERN}',
  timeout: '${output.remainingSummaryMs}',
});
assert.deepEqual(direct.at(-1), recovery[relaunch + 2], 'Both direct recovery paths must prove the active release');
console.log('Deferred and direct recovery flow checks passed.');
