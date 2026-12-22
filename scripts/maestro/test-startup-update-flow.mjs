import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';
import process from 'node:process';

const runner = readFileSync(new URL('run-ios-live-update.sh', import.meta.url), 'utf8');
const repoRoot = new URL('../../', import.meta.url);
const nodeExecutable = Bun.which('node');
assert.ok(nodeExecutable, 'The startup guard fixture requires Node');
const scriptHost = new URL('maestro-script-host.mjs', import.meta.url).href;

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
    'HOST_SERVER_URL=http://127.0.0.1:3192',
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

let maxWaitBudgetMs = 0;
const environments = new Map(['always', 'on-launch'].map((scenario) => [scenario, patterns(scenario)]));

/** Run actual YAML control flow against settled simulator states, including the cold-launch helper. */
function exercise(
  scenario,
  initial,
  afterRetry = 'failed',
  afterBackground = 'applied',
  {
    processDiesOnHome = false,
    webSessionToken = null,
    retryHelperSkipsLaunchStop = false,
    releaseOffers = 0,
    unansweredUpdateChecks = 0,
    copySelector = null,
    wrapSummary = true,
    copyText = (element) => element,
    sessionLast = false,
  } = {},
) {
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
  let foreground = false;
  let waitBudgetMs = 0;
  // A new process gets a new web session token; a resume, including the in-WebView bundle reload, keeps it.
  let webSession = 1;
  let processAlive = true;
  let copiedText = '';
  const output = {};
  /** The e2e summary as the example app renders it; on iOS the WebView text keeps the line wrap after the label. */
  function screen() {
    const separator = wrapSummary ? '\n' : ' ';
    const session = `Web session:${separator}${webSessionToken ?? String(webSession).padStart(32, '0')}`;
    // The app renders more fields than these states pin; pad to its real length so the copy limit applies.
    const events = 'Smoke sequence: idle | Action marker: none | M:none';
    const tail = 'Download event: none | Update failed event: none | Failed update: none';
    const fields = sessionLast
      ? [events, states[state], tail, session, 'Last error: none']
      : [session, events, states[state], tail, 'Last error: none'];
    return fields.join(' | ');
  }
  function startNewProcess() {
    webSession += 1;
    processAlive = true;
  }
  /** The text elements Maestro can match: the e2e summary and the app title are separate elements. */
  function elements() {
    return foreground ? [screen(), '@capgo/capacitor-updater'] : [];
  }
  /** The element whose whole text matches a production-supplied pattern, like Maestro's text selector. */
  function matchingElement(template) {
    const pattern = template.replace(/\$\{([\w.]+)\}/g, (_, name) => {
      if (name.startsWith('output.')) {
        const key = name.slice('output.'.length);
        assert.ok(Object.hasOwn(output, key), `Flow reads ${name} before setting it`);
        return output[key];
      }
      assert.ok(Object.hasOwn(env, name), `Missing production parameter ${name}`);
      return env[name];
    });
    const regex = new RegExp(`^(?:${pattern})$`);
    // Like Maestro, a text selector also matches the element text with line breaks read as spaces.
    return elements().find((element) => regex.test(element) || regex.test(element.replaceAll('\n', ' ')));
  }
  function visible(template) {
    return matchingElement(template) !== undefined;
  }
  /** Load each referenced YAML file, including the shared cold-launch helper. */
  function execute(file) {
    let [, commands] = Bun.YAML.parse(readFileSync(file, 'utf8'));
    if (retryHelperSkipsLaunchStop && String(file).endsWith('/helpers/cold-launch-app.yaml')) {
      // Variant of the shared retry helper whose launch after stopApp sets stopApp: false.
      commands = commands.map((command) => (command.launchApp ? { launchApp: { ...command.launchApp, stopApp: false } } : command));
    }
    steps(commands, file);
  }
  /** Preserve Maestro's sequential command execution. */
  function steps(commands, file) {
    for (const command of commands) {
      step(command, file);
    }
  }
  /** Maestro 2.4.0 stops a running app before launching it unless stopApp is false. */
  function launchApp(value) {
    foreground = true;
    if (!launched) {
      launched = true;
    } else if (value?.stopApp === false && processAlive) {
      resumes += 1;
    } else {
      // A new process: either launchApp stopped the app, or it was already gone (an explicit stopApp, or an exit
      // after Home). An applied bundle persists across it; otherwise this is the failed-check retry.
      coldLaunches += 1;
      startNewProcess();
      if (!state.startsWith('applied')) state = afterRetry;
    }
  }
  /** Run the real host-side script under Node against a fake server that reports releaseOffers. */
  function runScript(value, file) {
    const scriptEnv = Object.fromEntries(
      Object.entries(value.env ?? {}).map(([key, template]) => [
        key,
        template.replace(/\$\{(\w+)\}/g, (_, name) => {
          assert.ok(Object.hasOwn(env, name), `Missing production parameter ${name}`);
          return env[name];
        }),
      ]),
    );
    const scriptPath = fileURLToPath(new URL(value.file, file));
    const scriptText = readFileSync(scriptPath, 'utf8');
    const settleAttempts = Number(/const SETTLE_ATTEMPTS = (\d+);/.exec(scriptText)?.[1] ?? 0);
    const settleMs = Number(/const SETTLE_MS = (\d+);/.exec(scriptText)?.[1] ?? 0);
    // The server may hold each state read up to settleReleaseOffersMs: count the worst case in the wait budget.
    waitBudgetMs += settleAttempts * settleMs;
    const stateUrl = `${env.HOST_SERVER_URL}/api/control/state?scenario=${scenario}&settleReleaseOffersMs=${settleMs}`;
    const responses = {
      [stateUrl]: { status: 200, body: JSON.stringify({ debug: { releaseOffers, unansweredUpdateChecks } }) },
    };
    if (value.file === 'cold-launch-check.js') {
      const after = scriptEnv.PHASE === 'after';
      assert.equal(processAlive, after);
      if (after) waitBudgetMs += 7000;
      const url = `${env.HOST_SERVER_URL}/api/control/state?scenario=${scenario}${after ? '&afterUpdate=1' : ''}`;
      responses[url] = { status: 200, body: JSON.stringify({ debug: { requestCounts: { update: after ? 2 : 1 } } }) };
    }
    const outputDir = mkdtempSync(join(tmpdir(), 'maestro-script-output-'));
    const outputFile = join(outputDir, 'output.json');
    const result = spawnSync(
      nodeExecutable,
      ['--import', scriptHost, scriptPath],
      {
        encoding: 'utf8',
        env: {
          ...process.env,
          MAESTRO_SCRIPT_ENV: JSON.stringify(scriptEnv),
          FAKE_HTTP_RESPONSES: JSON.stringify(responses),
          MAESTRO_COPIED_TEXT: copiedText,
          MAESTRO_OUTPUT_FILE: outputFile,
          MAESTRO_INITIAL_OUTPUT: JSON.stringify(output),
        },
        timeout: 5000,
      },
    );
    // Maestro fails the flow when the script throws.
    if (value.file.endsWith('assert-update-check-failed.js')) assert.equal(coldLaunches, 0, 'The guard must run before the retry launches');
    try {
      assert.equal(result.status, 0, `runScript ${value.file} failed: ${result.stderr}`);
      // Values the script stores on output are visible to later commands, like in Maestro.
      Object.assign(output, JSON.parse(readFileSync(outputFile, 'utf8')));
    } finally {
      rmSync(outputDir, { recursive: true, force: true });
    }
  }
  function pressHome(value) {
    assert.equal(value, 'Home');
    foreground = false;
    backgrounds += 1;
    if (state === 'queued') state = afterBackground;
    if (processDiesOnHome) processAlive = false;
  }
  /** Apply one YAML command using the simulator's launch and queue transitions. */
  function step(command, file) {
    const [name, value] = typeof command === 'string' ? [command] : Object.entries(command)[0];
    switch (name) {
      case 'stopApp':
        foreground = false;
        processAlive = false;
        break;
      case 'launchApp':
        launchApp(value);
        break;
      case 'copyTextFrom':
        // iOS WebView content has no accessibility ids: the flow must select the summary by its text.
        assert.equal(value.id, undefined, 'copyTextFrom by id never matches WebView content on iOS');
        assert.equal(typeof value.text, 'string');
        {
          // Maestro copies the text of the element that matched, and fails the step when none matches.
          const element = matchingElement(copySelector ?? value.text);
          assert.ok(element !== undefined, `Unmatched state: ${state} (copyTextFrom found no element)`);
          // Maestro's iOS copyTextFrom keeps only the first 512 characters of the element text (seen on CI).
          copiedText = copyText(element).slice(0, 512);
        }
        break;
      case 'runScript':
        runScript(value, file);
        break;
      case 'pressKey':
        pressHome(value);
        break;
      case 'extendedWaitUntil':
        waitBudgetMs += Number(value.timeout);
        assert.ok(visible(value.visible ?? value), `Unmatched state: ${state} (waited for ${value.visible ?? value})`);
        break;
      case 'assertNotVisible':
        assert.ok(!visible(value), `Unexpected match in state: ${state}`);
        break;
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
  maxWaitBudgetMs = Math.max(maxWaitBudgetMs, waitBudgetMs);
  return { state, coldLaunches, resumes, backgrounds };
}

for (const scenario of environments.keys()) {
  // Every path ends with one control relaunch that must change the web session token.
  assert.deepEqual(exercise(scenario, 'applied'), { state: 'applied', coldLaunches: 1, resumes: 0, backgrounds: 0 });
  // The queued release must apply when the same process resumes, never through a cold relaunch.
  assert.deepEqual(exercise(scenario, 'queued'), { state: 'applied', coldLaunches: 1, resumes: 1, backgrounds: 1 });
  // The same session extraction works when the summary is not wrapped.
  assert.deepEqual(exercise(scenario, 'queued', 'failed', 'applied', { wrapSummary: false }), {
    state: 'applied',
    coldLaunches: 1,
    resumes: 1,
    backgrounds: 1,
  });
  assert.deepEqual(exercise(scenario, 'failed', 'queued'), { state: 'applied', coldLaunches: 2, resumes: 1, backgrounds: 1 });
  assert.deepEqual(exercise(scenario, 'failed', 'applied'), { state: 'applied', coldLaunches: 2, resumes: 0, backgrounds: 0 });
  // The copy may drop the whitespace at the wrap after the label (seen on CI) or end right after the token.
  for (const copyText of [
    (element) => element.replace(/Web session:\s+/, 'Web session:'),
    (element) => element.replace(/ \| Last error: none$/, ''),
  ]) {
    assert.deepEqual(exercise(scenario, 'queued', 'failed', 'applied', { copyText }), {
      state: 'applied',
      coldLaunches: 1,
      resumes: 1,
      backgrounds: 1,
    });
  }
  // Without sessionStorage the app shows a constant fallback; the flow waits for a 32-hex token and fails when none shows.
  assert.throws(
    () => exercise(scenario, 'queued', 'failed', 'applied', { webSessionToken: 'unavailable' }),
    /Unmatched state: queued \(waited for .*Web session: \[a-f0-9\]\{32\}/,
  );
  assert.throws(
    () => exercise(scenario, 'applied', 'failed', 'applied', { webSessionToken: 'unavailable' }),
    /Unmatched state: applied \(waited for .*Web session: \[a-f0-9\]\{32\}/,
  );
  // A session token rendered after the first 512 characters is cut from the copy: the flow fails clearly.
  assert.throws(
    () => exercise(scenario, 'queued', 'failed', 'applied', { sessionLast: true }),
    /No 32-character web session token after "Web session:" in the copied text/,
  );
  // A copy without a token fails with the copied text instead of a null regex match.
  assert.throws(
    () => exercise(scenario, 'queued', 'failed', 'applied', { copyText: () => 'Web session: unavailable' }),
    /No 32-character web session token after "Web session:" in the copied text: "Web session: unavailable"/,
  );
  // Maestro copies the matched element: selecting the title copies no session token, while the summary selector
  // in the flow (the control above) does.
  assert.throws(
    () => exercise(scenario, 'applied', 'failed', 'applied', { copySelector: '@capgo/capacitor-updater' }),
    /No 32-character web session token .*@capgo\/capacitor-updater/,
  );
  // A token that survives a real termination would make the resume check meaningless; the control step catches it.
  assert.throws(
    () => exercise(scenario, 'applied', 'failed', 'applied', { webSessionToken: '0123456789abcdef0123456789abcdef' }),
    /Unexpected match in state: applied/,
  );
  assert.throws(() => exercise(scenario, 'failed', 'failed'), /Unmatched state: failed/);
  assert.throws(() => exercise(scenario, 'inProgress', 'applied'), /Unmatched state: inProgress/);
  for (const invalid of ['wrongQueue', 'incomplete', 'notReady', 'appliedQueued', 'appliedNotReady', 'appliedWrongVersion']) {
    assert.throws(() => exercise(scenario, invalid), new RegExp(`Unmatched state: ${invalid}`));
  }
  assert.throws(() => exercise(scenario, 'queued', 'failed', 'queued'), /Unmatched state: queued/);
  assert.throws(() => exercise(scenario, 'queued', 'failed', 'appliedNotReady'), /Unmatched state: appliedNotReady/);
  // A release rejected after a successful check (no checksum, failing download URL) looks like a failed check on
  // screen; the server already offered it, so the flow must fail instead of retrying until a later launch works.
  assert.throws(() => exercise(scenario, 'failed', 'applied', 'applied', { releaseOffers: 1 }), /update check succeeded/);
  assert.throws(() => exercise(scenario, 'failed', 'queued', 'applied', { releaseOffers: 2 }), /update check succeeded/);
  // An offer the device never read (its check timed out, so it reported update_check_error timeout_error)
  // still allows the retry; a second offer it did not report as unanswered does not.
  assert.deepEqual(
    exercise(scenario, 'failed', 'applied', 'applied', { releaseOffers: 1, unansweredUpdateChecks: 1 }),
    { state: 'applied', coldLaunches: 2, resumes: 0, backgrounds: 0 },
  );
  assert.throws(
    () => exercise(scenario, 'failed', 'applied', 'applied', { releaseOffers: 2, unansweredUpdateChecks: 1 }),
    /update check succeeded \(2 release offers, 1 reported unanswered/,
  );
  // Offers after a successful first launch do not matter: the retry branch never runs.
  assert.deepEqual(exercise(scenario, 'applied', 'failed', 'applied', { releaseOffers: 1 }), {
    state: 'applied',
    coldLaunches: 1,
    resumes: 0,
    backgrounds: 0,
  });
  // A retry helper that adds stopApp: false after its explicit stopApp still launches a new process.
  assert.deepEqual(exercise(scenario, 'failed', 'applied', 'applied', { retryHelperSkipsLaunchStop: true }), {
    state: 'applied',
    coldLaunches: 2,
    resumes: 0,
    backgrounds: 0,
  });
  // A relaunched process also applies the persisted queue; only the web session token shows it was not a resume.
  assert.throws(() => exercise(scenario, 'queued', 'failed', 'applied', { processDiesOnHome: true }), /Unmatched state: applied/);
}
// The CI wrapper kills the whole Maestro run at CAPGO_MAESTRO_TIMEOUT_SECONDS. Keep the summed wait bounds of the
// longest path under it, leaving at least a minute for app launches after driver startup.
const workflow = readFileSync(new URL('../../.github/workflows/test.yml', import.meta.url), 'utf8');
const jobStart = workflow.indexOf('\n  maestro_ios_live_update:');
assert.ok(jobStart >= 0, 'test.yml must define maestro_ios_live_update');
// Stop at the next top-level job so a later job's timeout cannot satisfy this check.
const nextJob = workflow.slice(jobStart + 1).search(/\n {2}[\w-]+:\n/);
const liveUpdateJob = workflow.slice(jobStart, nextJob < 0 ? undefined : jobStart + 1 + nextJob);
const wrapperSeconds = Number(/CAPGO_MAESTRO_TIMEOUT_SECONDS=(\d+)/.exec(liveUpdateJob)?.[1]);
assert.ok(wrapperSeconds > 0, 'maestro_ios_live_update must set CAPGO_MAESTRO_TIMEOUT_SECONDS');
const jobMinutes = Number(/^ {4}timeout-minutes: (\d+)$/m.exec(liveUpdateJob)?.[1]);
const attempts = Number(/^[ \t]*CAPGO_MAESTRO_TEST_RETRIES=(\d+)[ \t]+\\$/m.exec(liveUpdateJob)?.[1]);
assert.ok(attempts > 0, 'missing Maestro attempt count');
const setupAllowanceSeconds = 180;
assert.ok(
  attempts * wrapperSeconds + setupAllowanceSeconds <= jobMinutes * 60,
  'The iOS job timeout must cover setup and the full Maestro wrapper timeout',
);
const driverStartupMs = Number(/MAESTRO_DRIVER_STARTUP_TIMEOUT=(\d+)/.exec(liveUpdateJob)?.[1]);
assert.ok(driverStartupMs > 0, 'missing driver startup allowance');
assert.ok(
  maxWaitBudgetMs + driverStartupMs + 60_000 <= wrapperSeconds * 1000,
  `Longest startup path waits up to ${maxWaitBudgetMs} ms; the ${wrapperSeconds} s wrapper needs 60 s of headroom`,
);
console.log(
  'Startup flow checks passed (both modes: direct/queued success, one failed-check cold retry, repeated failure, invalid states, failed activation).',
);
