// Driverless E2E scenarios. Each one installs a fresh app, drives it through the fake server
// command channel and process lifecycle (launch, background, kill), and asserts exact app and
// server state. They are written once for Android and iOS. A failed wait fails the scenario:
// nothing here retries a step, and no step sleeps for a fixed time.
import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { getScenario, repoRoot } from '../maestro/scenarios.mjs';

const SMOKE_SEQUENCE_TIMEOUT_MS = 90_000;

function releases(appScenarioId) {
  return getScenario(appScenarioId).releases.map((release) => release.version);
}

function lines({ build, scenario, direct, source, current, next, last, notify }) {
  return [
    build && `Build label: ${build}`,
    scenario && `Scenario: ${scenario}`,
    direct && `Direct update mode: ${direct}`,
    source && `Current bundle source: ${source}`,
    current && `Current bundle version: ${current}`,
    next && `Next bundle version: ${next}`,
    last && `Last completed download: ${last}`,
    notify && `Notify app ready: ok (${notify})`,
  ].filter(Boolean);
}

function textHasAll(text, fragments) {
  return fragments.every((fragment) => text.includes(fragment));
}

async function freshLaunch(t, ctx) {
  await ctx.install();
  t.step('launch');
  await t.device.launch();
  const report = await t.waitForReady();
  ctx.builtinVersion = report.snapshot?.currentBundleSource === 'builtin' ? report.snapshot.currentBundleVersion : ctx.builtinVersion;
  return report;
}

// Startup update: the release applies on launch, or (a legitimate plugin path when the download
// finishes after the splash deadline) it is queued and the next background transition applies it.
async function expectStartupApplied(t, { scenario, direct, builtin, release }) {
  const applied = lines({ build: release, scenario, direct, source: 'downloaded', current: release, next: 'none' });
  const queued = lines({ build: builtin, scenario, direct, source: 'builtin', next: release, last: release });
  const report = await t.waitFor(`${release} applied or queued on launch`, (entry) =>
    textHasAll(entry.text, applied) || textHasAll(entry.text, queued),
  60_000);
  if (!textHasAll(report.text, applied)) {
    t.step(`${release} was queued; applying it through a background transition`);
    await t.backgroundAndResume();
    await t.waitForText(`${release} applied after background`, applied);
  }
  await t.waitForText(`${release} reported app ready`, [`Notify app ready: ok (${release})`]);
}

const webSessionPattern = /Web session: ([a-f0-9]{32})/;

async function liveDeferred(t) {
  const [v1] = releases('deferred');
  const { builtinLabel } = getScenario('deferred');
  await freshLaunch(t, t.ctx);
  await t.waitForText(
    'deferred release downloads while builtin stays active',
    lines({ build: builtinLabel, scenario: 'deferred', direct: 'false', source: 'builtin', next: v1, last: v1 }),
    60_000,
  );
  await t.backgroundAndResume();
  await t.waitForText(
    'deferred release applies after background',
    lines({ build: v1, scenario: 'deferred', direct: 'false', source: 'downloaded', current: v1 }),
  );
}

async function liveAlways(t) {
  const [v1, v2] = releases('always');
  const { builtinLabel } = getScenario('always');
  await freshLaunch(t, t.ctx);
  await expectStartupApplied(t, { scenario: 'always', direct: 'always', builtin: builtinLabel, release: v1 });
  // A resume keeps the same WebView session; a cold launch must start a new one.
  const session = webSessionPattern.exec((await t.server.report()).text)?.[1];
  await t.server.control('advance', 'always');
  await t.backgroundAndResume();
  const resumed = await t.waitForText(
    'always applies the newer release after resume',
    lines({ build: v2, scenario: 'always', direct: 'always', source: 'downloaded', current: v2 }),
    60_000,
  );
  if (!session || !resumed.text.includes(`Web session: ${session}`)) {
    throw new Error('The resume install replaced the WebView session; expected an in-process install');
  }
  await t.coldLaunch();
  const relaunched = await t.waitForText(
    'always keeps the newer release after a cold launch',
    lines({ build: v2, scenario: 'always', source: 'downloaded', current: v2 }),
  );
  if (relaunched.text.includes(`Web session: ${session}`)) {
    throw new Error('A cold launch kept the old WebView session');
  }
}

async function liveAtInstall(t) {
  const [v1, v2] = releases('at-install');
  const { builtinLabel } = getScenario('at-install');
  await freshLaunch(t, t.ctx);
  await expectStartupApplied(t, { scenario: 'at-install', direct: 'atInstall', builtin: builtinLabel, release: v1 });
  await t.server.control('advance', 'at-install');
  await t.backgroundAndResume();
  await t.waitForText(
    'atInstall downloads the next release on resume without applying it',
    lines({ build: v1, scenario: 'at-install', direct: 'atInstall', source: 'downloaded', current: v1, next: v2, last: v2 }),
    60_000,
  );
  await t.backgroundAndResume();
  await t.waitForText(
    'atInstall applies the downloaded release on the next background',
    lines({ build: v2, scenario: 'at-install', direct: 'atInstall', source: 'downloaded', current: v2 }),
  );
}

async function liveOnLaunch(t) {
  const [v1, v2] = releases('on-launch');
  const { builtinLabel } = getScenario('on-launch');
  await freshLaunch(t, t.ctx);
  await expectStartupApplied(t, { scenario: 'on-launch', direct: 'onLaunch', builtin: builtinLabel, release: v1 });
  await t.server.control('advance', 'on-launch');
  await t.coldLaunch();
  await expectStartupApplied(t, { scenario: 'on-launch', direct: 'onLaunch', builtin: v1, release: v2 });
}

async function manualZip(t) {
  const [v1, v2, v3] = releases('manual-zip');
  await freshLaunch(t, t.ctx);
  await t.action('set-runtime-urls');
  await t.action('reset-server-release', 'reset');
  await t.action('download-latest-bundle', 'download');
  await t.waitForText('download events for v1', [
    new RegExp(`Download event: .*${v1}`),
    `Download complete event: ${v1}`,
    `Update available event: ${v1}`,
  ]);
  let boots = await t.boots();
  await t.action('set-last-downloaded-bundle', null);
  await t.waitFor(`${v1} applied in a reloaded WebView`, (report) =>
    !boots.includes(report.boot) && textHasAll(report.text, lines({ source: 'downloaded', current: v1 })),
  );
  await t.action('advance-server-release', 'advance');
  await t.action('download-latest-bundle', 'download');
  await t.action('queue-last-downloaded-bundle', 'queue');
  await t.waitForText('v2 queued as next', [`Set next event: ${v2}`]);
  await t.action('get-next-bundle', 'next');
  await t.waitForText('next bundle is v2', [`Next bundle version: ${v2}`]);
  await t.action('set-multi-delay', 'delay');
  await t.action('cancel-delay', 'cancel');
  boots = await t.boots();
  await t.action('reload-app', null);
  await t.waitFor(`${v2} active after reload`, (report) =>
    !boots.includes(report.boot) && textHasAll(report.text, lines({ source: 'downloaded', current: v2 })),
  );
  await t.action('get-latest-no-update', 'no-update');
  await t.action('advance-server-release', 'advance');
  await t.action('download-latest-bundle', 'download');
  await t.waitForText('broken v3 downloaded', [`Download complete event: ${v3}`, `Update available event: ${v3}`]);
  boots = await t.boots();
  await t.action('set-last-downloaded-bundle', null);
  // v3 never calls notifyAppReady, so the plugin must roll back to v2 in a new WebView.
  await t.waitFor(`rollback from ${v3} to ${v2}`, (report) =>
    !boots.includes(report.boot) &&
    textHasAll(report.text, lines({ build: v2, source: 'downloaded', current: v2 })),
  );
  await t.action('get-failed-update', 'failed');
  await t.waitForText('v3 reported as the failed update', [`Failed update: ${v3}`]);
}

async function manualManifest(t) {
  const [v1, v2] = releases('manual-manifest');
  await freshLaunch(t, t.ctx);
  await t.waitForText('runtime URLs ready', ['Runtime URLs: ready']);
  await t.action('reset-server-release', 'reset');
  await t.action('download-latest-bundle', 'download');
  await t.action('queue-last-downloaded-bundle', 'queue');
  await t.waitForText('manifest v1 queued', [`Set next event: ${v1}`]);
  let boots = await t.boots();
  await t.action('reload-app', null);
  await t.waitFor('manifest v1 active after reload', (report) =>
    !boots.includes(report.boot) && textHasAll(report.text, lines({ source: 'downloaded', current: v1 })),
  );
  await t.coldLaunch();
  await t.waitForText('manifest v1 still active after relaunch', lines({ source: 'downloaded', current: v1 }));
  await t.waitForReady();
  await t.action('advance-server-release', 'advance');
  await t.action('download-latest-bundle', 'download');
  await t.action('queue-last-downloaded-bundle', 'queue');
  await t.waitForText('manifest v2 queued', [`Set next event: ${v2}`]);
  boots = await t.boots();
  await t.action('reload-app', null);
  await t.waitFor('manifest v2 active after reload', (report) =>
    !boots.includes(report.boot) && textHasAll(report.text, lines({ source: 'downloaded', current: v2 })),
  );
  await t.action('get-latest-no-update', 'no-update');
  await t.waitForServer('manifest traffic reached the server', (debug, state) =>
    state.activeRelease === v2 &&
    (debug.lastUpdateRequest?.url ?? '').includes('/api/updates/manual-manifest') &&
    (debug.requestCounts?.update ?? 0) >= 2 &&
    (debug.requestCounts?.manifestFile ?? 0) >= 2 &&
    (debug.requestCounts?.stats ?? 0) >= 1,
  );
}

async function manualZipConfigGuards(t) {
  const [v1] = releases('manual-zip-config-guards');
  const { builtinLabel } = getScenario('manual-zip-config-guards');
  await freshLaunch(t, t.ctx);
  await t.action('reset-server-release', 'reset');
  await t.action('download-latest-bundle', 'download');
  await t.action('set-bundle-error', 'bundle', { outcome: 'expected-rejection' });
  await t.waitForText('setBundleError is rejected and the download stays intact', [
    `Build label: ${builtinLabel}`,
    `Last completed download: ${v1}`,
  ]);
}

function runNodeCheck(script, args) {
  execFileSync(process.execPath, [path.join(repoRoot, 'scripts/maestro', script), ...args], { stdio: 'inherit' });
}

async function smoke(t) {
  const scenarioId = t.ctx.appScenarioId;
  await freshLaunch(t, t.ctx);
  t.step('run smoke sequence');
  await t.command('run', 'smoke-sequence');
  await t.waitFor(
    'smoke sequence succeeded',
    (report) => report.snapshot?.lastActionMarker === 'smoke-sequence:success' || report.text.includes('Smoke sequence: success'),
    SMOKE_SEQUENCE_TIMEOUT_MS,
  );
  if (scenarioId === 'manual-zip-config-guards') {
    await t.action('get-latest');
  }
  const before = await t.server.state(scenarioId);
  const channelBefore = String(before.debug?.requestCounts?.channel ?? 0);
  await t.coldLaunch();
  await t.waitForReady();
  // The smoke sequence also queues this check in localStorage for the next boot, but WebView storage
  // is flushed lazily and may not survive the kill. The runner asks for it directly instead.
  await t.action('verify-persisted-config-boot', 'persisted');
  const state = await t.waitForServer('boot sent a channel request with the persisted contract', (_debug, current) => {
    try {
      runNodeCheck('smoke-boot-verification.mjs', [JSON.stringify(current), scenarioId, channelBefore, 'app.capgo.updater']);
      return true;
    } catch {
      return false;
    }
  });
  runNodeCheck('smoke-server-assert.mjs', [JSON.stringify(state), scenarioId]);
}

// Edge cases inject a network fault on the fake server, prove the failure stays contained to the
// builtin bundle, lift the fault, then drive one lifecycle step at a time until the release applies.
const edgeFaults = {
  'edge-network-drop': { target: 'bundle', mode: 'drop', hit: (d) => d.bundleDownloads?.dropped >= 1 },
  'edge-direct-network-drop': { target: 'bundle', mode: 'drop', hit: (d) => d.bundleDownloads?.dropped >= 1 },
  'edge-kill-download': { target: 'bundle', mode: 'stall', hit: (d) => d.bundleDownloads?.inFlight >= 1 },
  'edge-corrupt-bundle': { target: 'bundle', mode: 'corrupt', hit: (d) => d.bundleDownloads?.faulted >= 1 },
  'edge-offline-check': { target: 'update', mode: 'drop', hit: (d) => d.updateFaults >= 1 },
};

function edgeCase(edgeCaseId) {
  return async (t) => {
    const appScenarioId = t.ctx.appScenarioId;
    const { builtinLabel } = getScenario(appScenarioId);
    const [v1] = releases(appScenarioId);
    const direct = appScenarioId === 'edge-direct' ? 'always' : 'false';
    const fault = edgeFaults[edgeCaseId];

    await t.server.fault(appScenarioId, fault.target, fault.mode);
    await freshLaunch(t, t.ctx);
    await t.waitForServer(`${edgeCaseId} fault hit the app`, fault.hit);

    if (edgeCaseId === 'edge-kill-download') {
      await t.device.kill();
      await t.waitForServer('server saw the killed download disconnect', (d) => d.bundleDownloads?.aborted >= 1);
      await t.server.fault(appScenarioId, 'bundle', 'none');
      t.step('launch after kill');
      await t.device.launch();
      await t.waitForReady();
    } else {
      await t.waitForText(
        'builtin bundle keeps running with nothing queued',
        lines({ build: builtinLabel, scenario: appScenarioId, direct, source: 'builtin', next: 'none' }),
      );
      if (edgeCaseId === 'edge-offline-check') {
        await t.waitForServer('no bundle was requested while the check failed', (d) => d.bundleDownloads?.started === 0);
        await t.waitForServer('the failed check was reported', (d) => (d.statsActionCounts?.update_check_error ?? 0) >= 1);
      }
      if (edgeCaseId === 'edge-corrupt-bundle') {
        await t.waitForServer('the checksum mismatch was reported', (d) => (d.statsActionCounts?.checksum_fail ?? 0) >= 1);
      }
      await t.server.fault(appScenarioId, 'bundle', 'none');
      await t.server.fault(appScenarioId, 'update', 'none');
      await t.coldLaunch();
    }

    await expectStartupApplied(t, { scenario: appScenarioId, direct, builtin: builtinLabel, release: v1 });
    await t.waitForServer('a full bundle download was served after the fault cleared', (d) => d.bundleDownloads?.served >= 1);
  };
}

// Each scenario runs against one app build (its app scenario).
export const e2eScenarios = {
  deferred: { app: 'deferred', run: liveDeferred },
  always: { app: 'always', run: liveAlways },
  'at-install': { app: 'at-install', run: liveAtInstall },
  'on-launch': { app: 'on-launch', run: liveOnLaunch },
  'manual-zip': { app: 'manual-zip', run: manualZip },
  'manual-manifest': { app: 'manual-manifest', run: manualManifest },
  'manual-zip-config-guards': { app: 'manual-zip-config-guards', run: manualZipConfigGuards },
  'smoke-manual-zip': { app: 'manual-zip', run: smoke },
  'smoke-manual-zip-no-persist': { app: 'manual-zip-no-persist', run: smoke },
  'smoke-manual-zip-config-guards': { app: 'manual-zip-config-guards', run: smoke },
  'edge-network-drop': { app: 'edge-deferred', run: edgeCase('edge-network-drop') },
  'edge-kill-download': { app: 'edge-deferred', run: edgeCase('edge-kill-download') },
  'edge-corrupt-bundle': { app: 'edge-deferred', run: edgeCase('edge-corrupt-bundle') },
  'edge-offline-check': { app: 'edge-deferred', run: edgeCase('edge-offline-check') },
  'edge-direct-network-drop': { app: 'edge-direct', run: edgeCase('edge-direct-network-drop') },
};
