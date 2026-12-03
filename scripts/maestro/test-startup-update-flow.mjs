import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';

const runner = readFileSync(new URL('run-ios-live-update.sh', import.meta.url), 'utf8');
const repoRoot = new URL('../../', import.meta.url);

/** Execute real scenario dispatch and pattern builders with provisioning and Maestro mocked. */
function patterns(scenario) {
  const definitions = [...runner.matchAll(/^(\w+)\(\) \{/gm)];
  const names = new Set(['regex_escape_for_maestro', 'edge_summary_pattern', 'run_core_assert', 'run_startup_update_assert', 'run_scenario']);
  const functions = definitions.flatMap((definition, index) => {
    if (!names.has(definition[1])) {
      return [];
    }
    const block = runner.slice(definition.index, definitions[index + 1]?.index ?? runner.length);
    return [block.slice(0, block.lastIndexOf('\n}') + 2)];
  });
  const script = [
    'set -euo pipefail',
    'ROOT_DIR=$PWD',
    'SKIP_BUILD=1',
    "ASSERT_AUTO_UPDATE_ENABLED='Auto update enabled: true'",
    "ASSERT_AUTO_UPDATE_AVAILABLE='Auto update available: true'",
    "ASSERT_SOURCE_BUILTIN='Current bundle source: builtin'",
    "ASSERT_SOURCE_DOWNLOADED='Current bundle source: downloaded'",
    ...functions,
    'exec 3>&1',
    String.raw`run_flow() { printf '%s\0' "FLOW=$2" >&3; shift 2; printf '%s\0' "$@" >&3; }`,
    'is_supported_scenario() { return 0; }',
    'is_edge_case() { return 1; }',
    'control_server() { :; }',
    'build_and_install_scenario() { :; }',
    String.raw`load_scenario_config() { printf '%s-builtin\t1.0\t%s-v1\tnone\n' "$1" "$1"; }`,
    'run_scenario "$SCENARIO" >/dev/null',
  ].join('\n');
  const result = spawnSync('/bin/bash', ['-c', script], {
    cwd: repoRoot,
    env: { ...process.env, SCENARIO: scenario },
    encoding: 'utf8',
    timeout: 5000,
  });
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

const environments = new Map(['always', 'on-launch'].map((scenario) => [scenario, patterns(scenario)]));

/** Run actual YAML control flow against settled simulator states, including the cold-launch helper. */
function exercise(scenario, initial, afterRetry = 'failed', afterBackground = 'applied') {
  const env = environments.get(scenario);
  const mode = scenario === 'always' ? 'always' : 'onLaunch';
  const builtin = `Harness: ready | Build label: ${scenario}-builtin | Scenario: ${scenario} | Direct update mode: ${mode} | Auto update enabled: true | Auto update available: true | Notify app ready: ok (1.0) | Current bundle source: builtin | Current bundle version: 1.0`;
  const applied = `Harness: ready | Build label: ${scenario}-v1 | Scenario: ${scenario} | Direct update mode: ${mode} | Auto update enabled: true | Auto update available: true | Notify app ready: ok (${scenario}-v1) | Current bundle source: downloaded | Current bundle version: ${scenario}-v1 | Next bundle version: none`;
  const states = {
    failed: `${builtin} | Next bundle version: none | Last completed download: none | No need update event: 1.0`,
    inProgress: `${builtin} | Next bundle version: none | Last completed download: none | No need update event: none`,
    queued: `${builtin} | Next bundle version: ${scenario}-v1 | Last completed download: ${scenario}-v1 | No need update event: none`,
    wrongQueue: `${builtin} | Next bundle version: wrong-v1 | Last completed download: ${scenario}-v1`,
    incomplete: `${builtin} | Next bundle version: ${scenario}-v1 | Last completed download: none`,
    notReady: `${builtin.replace('Harness: ready', 'Harness: starting')} | Next bundle version: ${scenario}-v1 | Last completed download: ${scenario}-v1`,
    applied,
    appliedQueued: applied.replace('Next bundle version: none', `Next bundle version: ${scenario}-v1`),
    appliedNotReady: applied.replace(`Notify app ready: ok (${scenario}-v1)`, 'Notify app ready: pending'),
    appliedWrongVersion: applied.replace(`Current bundle version: ${scenario}-v1`, 'Current bundle version: wrong-v1'),
  };
  let state = initial;
  let launched = false;
  let coldLaunches = 0;
  let resumes = 0;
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
  function execute(file) {
    const [, commands] = Bun.YAML.parse(readFileSync(file, 'utf8'));
    steps(commands, file);
  }
  /** Preserve Maestro's sequential command execution. */
  function steps(commands, file) {
    for (const command of commands) {
      step(command, file);
    }
  }
  /** Apply one YAML command using the simulator's launch and queue transitions. */
  function step(command, file) {
    const [name, value] = typeof command === 'string' ? [command] : Object.entries(command)[0];
    switch (name) {
      case 'stopApp':
        break;
      case 'launchApp':
        // Maestro 2.4.0 stops a running app before launching it unless stopApp is false.
        if (!launched) {
          launched = true;
        } else if (value?.stopApp === false) {
          resumes += 1;
        } else {
          coldLaunches += 1;
          state = afterRetry;
        }
        break;
      case 'pressKey':
        assert.equal(value, 'Home');
        backgrounds += 1;
        if (state === 'queued') state = afterBackground;
        break;
      case 'extendedWaitUntil':
      case 'assertVisible':
        assert.ok(visible(value.visible ?? value), `Unmatched state: ${state}`);
        break;
      case 'runFlow':
        if (typeof value === 'string') {
          execute(new URL(value, file));
        } else if (visible(value.when.visible)) {
          steps(value.commands, file);
        }
        break;
      default:
        assert.fail(`Unsupported Maestro command ${JSON.stringify(command)}`);
    }
  }
  execute(pathToFileURL(env.FLOW));
  return { state, coldLaunches, resumes, backgrounds };
}

for (const scenario of environments.keys()) {
  assert.deepEqual(exercise(scenario, 'applied'), { state: 'applied', coldLaunches: 0, resumes: 0, backgrounds: 0 });
  // The queued release must apply when the same process resumes, never through a cold relaunch.
  assert.deepEqual(exercise(scenario, 'queued'), { state: 'applied', coldLaunches: 0, resumes: 1, backgrounds: 1 });
  assert.deepEqual(exercise(scenario, 'failed', 'queued'), { state: 'applied', coldLaunches: 1, resumes: 1, backgrounds: 1 });
  assert.deepEqual(exercise(scenario, 'failed', 'applied'), { state: 'applied', coldLaunches: 1, resumes: 0, backgrounds: 0 });
  assert.throws(() => exercise(scenario, 'failed', 'failed'), /Unmatched state: failed/);
  assert.throws(() => exercise(scenario, 'inProgress', 'applied'), /Unmatched state: inProgress/);
  for (const invalid of ['wrongQueue', 'incomplete', 'notReady', 'appliedQueued', 'appliedNotReady', 'appliedWrongVersion']) {
    assert.throws(() => exercise(scenario, invalid), new RegExp(`Unmatched state: ${invalid}`));
  }
  assert.throws(() => exercise(scenario, 'queued', 'failed', 'queued'), /Unmatched state: queued/);
  assert.throws(() => exercise(scenario, 'queued', 'failed', 'appliedNotReady'), /Unmatched state: appliedNotReady/);
}
console.log(
  'Startup flow checks passed (both modes: direct/queued success, one failed-check cold retry, repeated failure, invalid states, failed activation).',
);
