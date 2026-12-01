import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { spawnSync } from 'node:child_process';

const runner = await readFile(new URL('run-ios-live-update.sh', import.meta.url), 'utf8');
const flowRoot = new URL('../../.maestro/ios/', import.meta.url);

/** Execute the production pattern builder, substituting only the Maestro process boundary. */
function patterns() {
  const functions = ['regex_escape_for_maestro', 'edge_summary_pattern', 'run_on_launch_assert'].map((name) => {
    const start = runner.indexOf(`${name}() {`);
    assert.ok(start >= 0, `Missing production helper ${name}`);
    return runner.slice(start, runner.indexOf('\n}\n', start) + 3);
  });
  const script = [
    'set -euo pipefail',
    'ROOT_DIR=$PWD',
    "ASSERT_AUTO_UPDATE_ENABLED='Auto update enabled: true'",
    "ASSERT_AUTO_UPDATE_AVAILABLE='Auto update available: true'",
    "ASSERT_SOURCE_BUILTIN='Current bundle source: builtin'",
    "ASSERT_SOURCE_DOWNLOADED='Current bundle source: downloaded'",
    ...functions,
    'run_flow() { shift 2; printf "%s\\0" "$@"; }',
    'run_on_launch_assert on-launch-builtin 1.0 on-launch-v1',
  ].join('\n');
  const result = spawnSync('/bin/bash', ['-c', script], { encoding: 'utf8', timeout: 5000 });
  assert.equal(result.status, 0, result.stderr);
  return Object.fromEntries(
    result.stdout
      .split('\0')
      .filter(Boolean)
      .map((value) => {
        const split = value.indexOf('=');
        return [value.slice(0, split), value.slice(split + 1)];
      }),
  );
}

const env = patterns();
const builtin =
  'Harness: ready | Build label: on-launch-builtin | Scenario: on-launch | Direct update mode: onLaunch | Auto update enabled: true | Auto update available: true | Notify app ready: ok (1.0) | Current bundle source: builtin | Current bundle version: 1.0';
const states = {
  failed: `${builtin} | Next bundle version: none | Last completed download: none | No need update event: 1.0`,
  inProgress: `${builtin} | Next bundle version: none | Last completed download: none | No need update event: none`,
  queued: `${builtin} | Next bundle version: on-launch-v1 | Last completed download: on-launch-v1 | No need update event: none`,
  applied:
    'Harness: ready | Build label: on-launch-v1 | Scenario: on-launch | Direct update mode: onLaunch | Auto update enabled: true | Auto update available: true | Notify app ready: ok (on-launch-v1) | Current bundle source: downloaded | Current bundle version: on-launch-v1 | Next bundle version: none',
};

/** Run actual YAML control flow against settled simulator states, including the cold-launch helper. */
async function exercise(initial, afterRetry = 'failed') {
  let state = initial;
  let stopped = false;
  let coldLaunches = 0;
  let backgrounds = 0;
  /** Match a production-supplied pattern against the simulated screen. */
  function visible(template) {
    if (template === '@capgo/capacitor-updater') return true;
    const pattern = template.replace(/\$\{(\w+)\}/g, (_, name) => {
      assert.ok(Object.hasOwn(env, name), `Missing production parameter ${name}`);
      return env[name];
    });
    return new RegExp(`^(?:${pattern})$`).test(states[state]);
  }
  /** Load each referenced YAML file, including the shared cold-launch helper. */
  async function execute(file) {
    const [, commands] = Bun.YAML.parse(await readFile(file, 'utf8'));
    await steps(commands);
  }
  /** Preserve Maestro's sequential command execution. */
  async function steps(commands) {
    for (const command of commands) {
      await step(command);
    }
  }
  /** Apply one YAML command using the simulator's launch and queue transitions. */
  async function step(command) {
    const [name, value] = typeof command === 'string' ? [command] : Object.entries(command)[0];
    switch (name) {
      case 'stopApp':
        stopped = true;
        break;
      case 'launchApp':
        if (stopped) {
          coldLaunches += 1;
          state = afterRetry;
          stopped = false;
        }
        break;
      case 'pressKey':
        assert.equal(value, 'Home');
        backgrounds += 1;
        if (state === 'queued') state = 'applied';
        break;
      case 'extendedWaitUntil':
      case 'assertVisible':
        assert.ok(visible(value.visible ?? value), `Unmatched state: ${state}`);
        break;
      case 'runFlow':
        if (typeof value === 'string') {
          await execute(new URL(value, flowRoot));
        } else if (visible(value.when.visible)) {
          await steps(value.commands);
        }
        break;
      default:
        assert.fail(`Unsupported Maestro command ${JSON.stringify(command)}`);
    }
  }
  await execute(new URL('live-update-on-launch.yaml', flowRoot));
  return { state, coldLaunches, backgrounds };
}

assert.deepEqual(await exercise('applied'), { state: 'applied', coldLaunches: 0, backgrounds: 0 });
assert.deepEqual(await exercise('queued'), { state: 'applied', coldLaunches: 0, backgrounds: 1 });
assert.deepEqual(await exercise('failed', 'queued'), { state: 'applied', coldLaunches: 1, backgrounds: 1 });
assert.deepEqual(await exercise('failed', 'applied'), { state: 'applied', coldLaunches: 1, backgrounds: 0 });
await assert.rejects(exercise('failed', 'failed'), /Unmatched state: failed/);
await assert.rejects(exercise('inProgress', 'applied'), /Unmatched state: inProgress/);
console.log(
  'On-launch flow checks passed (direct/queued success, one failed-check cold retry, repeated failure, in-progress rejection).',
);
