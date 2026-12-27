import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

assert.equal(process.versions.bun, undefined, 'Run this regression with Node, not Bun');

const dir = path.dirname(fileURLToPath(import.meta.url));
const temp = await mkdtemp(path.join(os.tmpdir(), 'capgo-maestro-test-'));
let server;
try {
  const scripts = path.join(temp, 'scripts/maestro');
  const bundles = path.join(temp, '.maestro-artifacts/bundles');
  const manifest = path.join(temp, '.maestro-artifacts/manifest');
  await mkdir(scripts, { recursive: true });
  await mkdir(bundles, { recursive: true });
  await mkdir(path.join(manifest, 'manual-manifest-v1'), { recursive: true });
  await Promise.all(
    ['fake-capgo-server.mjs', 'scenarios.mjs'].map((file) => copyFile(path.join(dir, file), path.join(scripts, file))),
  );
  const bytes = Buffer.alloc(16384, 42);
  await writeFile(path.join(bundles, 'edge-deferred-v1.zip'), bytes);
  await writeFile(path.join(bundles, 'edge-deferred-v1.checksum'), 'test-checksum\n');
  await writeFile(
    path.join(manifest, 'manual-manifest-v1.json'),
    JSON.stringify({ files: [{ file_name: 'index.html', file_hash: 'test-hash' }] }),
  );
  await writeFile(path.join(manifest, 'manual-manifest-v1/index.html'), 'manifest fixture');
  const listener = net.createServer();
  listener.listen(0, '127.0.0.1');
  await once(listener, 'listening');
  const port = listener.address().port;
  await new Promise((resolve) => listener.close(resolve));
  const base = `http://127.0.0.1:${port}`;
  let logs = '';
  // Explicitly use Node: running this fixture under Bun would conceal the original CI bug.
  server = spawn(process.execPath, [path.join(scripts, 'fake-capgo-server.mjs')], {
    env: { ...process.env, CAPGO_MAESTRO_PORT: String(port), CAPGO_MAESTRO_DEVICE_BASE_URL: base },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  server.stdout.on('data', (chunk) => {
    logs += chunk;
  });
  server.stderr.on('data', (chunk) => {
    logs += chunk;
  });
  async function request(route, options = {}) {
    const response = await fetch(base + route, { ...options, signal: AbortSignal.timeout(3000) });
    assert.equal(response.ok, true, `${route}: ${response.status}\n${logs}`);
    return response;
  }
  // The server emits its first output only after listen() completes.
  await once(server.stdout, 'data', { signal: AbortSignal.timeout(5000) });
  await request('/health');
  const update = await (
    await request('/api/updates/edge-deferred', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
  ).json();
  assert.equal(update.checksum, 'test-checksum');
  assert.deepEqual(Buffer.from(await (await request('/bundles/edge-deferred-v1.zip')).arrayBuffer()), bytes);
  const ranged = await request('/bundles/edge-deferred-v1.zip', { headers: { range: 'bytes=100-' } });
  assert.equal(ranged.status, 206);
  assert.equal(ranged.headers.get('content-range'), 'bytes 100-16383/16384');
  assert.deepEqual(Buffer.from(await ranged.arrayBuffer()), bytes.subarray(100));
  await request('/api/control/fault?scenario=edge-deferred&target=bundle&mode=corrupt', { method: 'POST' });
  const corrupt = Buffer.from(await (await request('/bundles/edge-deferred-v1.zip')).arrayBuffer());
  assert.equal(corrupt.length, bytes.length);
  assert.notDeepEqual(corrupt, bytes);
  await request('/api/control/fault?scenario=edge-deferred&target=bundle&mode=none', { method: 'POST' });
  const recoveryUpdate = await (
    await request('/api/updates/edge-deferred', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
  ).json();
  assert.deepEqual(recoveryUpdate, update, 'Recovery must offer the same release and original checksum');
  assert.deepEqual(Buffer.from(await (await request('/bundles/edge-deferred-v1.zip')).arrayBuffer()), bytes);
  // Checking for updates and acknowledging the builtin page are both too early.
  const reportLaunch = (version, started = 300) =>
    request('/api/stats?scenario=edge-deferred', {
      method: 'POST',
      body: JSON.stringify([{ action: 'app_launch_ready', version_name: version, metadata: { launch_started_at: String(started) } }]),
    });
  await reportLaunch('1.0');
  await request('/api/updates/edge-deferred', { method: 'POST', body: JSON.stringify({ version_name: 'edge-deferred-v1' }) });
  await reportLaunch('edge-deferred-v1', 100);
  const appliedPath = '/api/control/state?scenario=edge-deferred&waitForAppliedBundle=1&readyAfterMs=200';
  const expired = await request('/api/control/state?scenario=edge-deferred&deadlineMs=1&waitForAppliedBundle=1&readyAfterMs=200');
  assert.equal((await expired.json()).debug.readyLaunchMs, 100, 'An expired poll returns immediately with stale state');
  const appliedState = request(appliedPath).then((r) => r.json());
  const appliedSignal = AbortSignal.timeout(2000);
  while (!logs.includes(appliedPath)) {
    await once(server.stdout, 'data', { signal: appliedSignal });
  }
  await new Promise((resolve) => setTimeout(resolve, 200));
  await reportLaunch('edge-deferred-v1');
  assert.equal((await appliedState).debug.readyLaunchMs, 300, 'An earlier launch of the same version cannot release the wait');
  await reportLaunch('edge-deferred-v1', 100);
  await reportLaunch('1.0');
  const lateBuiltin = await (await request('/api/control/state?scenario=edge-deferred')).json();
  assert.equal(lateBuiltin.debug.readyLaunchMs, 300, 'A late event cannot move readiness backwards');
  assert.equal(lateBuiltin.debug.lastReadyVersion, 'edge-deferred-v1', 'A delayed builtin event must not erase readiness');
  const manifestUpdate = await (
    await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
  ).json();
  assert.equal(manifestUpdate.manifest[0].file_name, 'index.html');
  assert.equal(await (await request('/manifest/manual-manifest-v1/index.html')).text(), 'manifest fixture');
  // The iOS startup retry reads releaseOffers: ZIP and manifest offers count, injected update failures do not.
  const releaseOffers = async (scenario) =>
    (await (await request(`/api/control/state?scenario=${scenario}`)).json()).debug.releaseOffers;
  assert.equal(await releaseOffers('edge-deferred'), 2);
  assert.equal(await releaseOffers('manual-manifest'), 1);
  const manifestFaultRoute = '/api/control/fault?scenario=manual-manifest&target=bundle&mode=';
  await request(manifestFaultRoute + 'corrupt', { method: 'POST' });
  await request('/api/control/clear-release-offers?scenario=manual-manifest', { method: 'POST' });
  assert.equal(await releaseOffers('manual-manifest'), 0);
  const clearedState = await (await request('/api/control/state?scenario=manual-manifest')).json();
  assert.equal(clearedState.faults.bundle, 'corrupt');
  await request(manifestFaultRoute + 'none', { method: 'POST' });
  assert.equal(await releaseOffers('edge-deferred'), 2, 'Clearing offers is per scenario');
  await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) });
  assert.equal(await releaseOffers('manual-manifest'), 1);
  await request('/api/control/reset?scenario=edge-deferred', { method: 'POST' });
  assert.equal(await releaseOffers('edge-deferred'), 0);
  assert.equal(await releaseOffers('manual-manifest'), 1, 'Resetting offers is per scenario');
  await request('/api/control/fault?scenario=edge-deferred&target=update&mode=http-500', { method: 'POST' });
  const failedCheck = await fetch(`${base}/api/updates/edge-deferred`, {
    method: 'POST',
    body: JSON.stringify({ version_name: '1.0' }),
    signal: AbortSignal.timeout(3000),
  });
  assert.equal(failedCheck.status, 500);
  assert.equal(await releaseOffers('edge-deferred'), 0);
  await request('/api/control/fault?scenario=edge-deferred&target=update&mode=none', { method: 'POST' });
  // An update request from an earlier attempt that is still in flight when the next attempt clears the count
  // must not count its offer afterwards. Hold its body open across the clear, then let it finish.
  let finishBody;
  const bodyDone = new Promise((resolve) => {
    finishBody = resolve;
  });
  const staleBody = new ReadableStream({
    async start(controller) {
      controller.enqueue(new TextEncoder().encode('{"version_name":'));
      await bodyDone;
      controller.enqueue(new TextEncoder().encode('"1.0"}'));
      controller.close();
    },
  });
  const logsBeforeStaleUpdate = logs.length;
  // A unique tag tells this request's arrival apart from earlier requests to the same route.
  const staleTag = `stale-${Date.now()}`;
  const staleUpdate = fetch(`${base}/api/updates/manual-manifest?attempt=${staleTag}`, {
    method: 'POST',
    body: staleBody,
    duplex: 'half',
    // Allow three seconds each for arrival, the clear request, and the final response.
    signal: AbortSignal.timeout(9000),
  });
  async function clearAfterArrival() {
    // Clear only once the server has registered the request's arrival (logged before its body is read).
    const arrivedUrl = `/api/updates/manual-manifest?attempt=${staleTag}`;
    const hasArrived = () =>
      logs
        .slice(logsBeforeStaleUpdate)
        .split('\n')
        .some((line) => line.includes('update request arrived #') && line.endsWith(arrivedUrl));
    if (!hasArrived()) {
      await new Promise((resolve, reject) => {
        const onOutput = () => {
          if (hasArrived()) {
            clearTimeout(timeout);
            server.stdout.off('data', onOutput);
            resolve();
          }
        };
        const timeout = setTimeout(() => {
          server.stdout.off('data', onOutput);
          reject(new Error(`The stale update request never reached the server\n${logs}`));
        }, 3000);
        server.stdout.on('data', onOutput);
      });
    }
    await request('/api/control/clear-release-offers?scenario=manual-manifest', { method: 'POST' });
  }
  async function clearAndFinishBody() {
    try {
      await clearAfterArrival();
    } finally {
      finishBody();
    }
  }
  const [staleResponse] = await Promise.all([staleUpdate, clearAndFinishBody()]);
  assert.equal(staleResponse.status, 200);
  assert.deepEqual(await staleResponse.json(), manifestUpdate);
  assert.equal(await releaseOffers('manual-manifest'), 0, 'An offer from a request before the clear must not count');
  await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) });
  assert.equal(await releaseOffers('manual-manifest'), 1, 'A request after the clear still counts');
  // The device can time out before it reads a counted offer; its update_check_error stats tell the guard so.
  const debugState = async (scenario, query = '') =>
    (await (await request(`/api/control/state?scenario=${scenario}${query}`)).json()).debug;
  const checkError = (error, timestamp = Date.now()) =>
    request('/api/stats?scenario=manual-manifest', {
      method: 'POST',
      body: JSON.stringify([{ action: 'update_check_error', metadata: { error }, timestamp }]),
    });
  await checkError('invalid_checksum');
  await checkError('timeout_error', 0);
  assert.equal((await debugState('manual-manifest')).unansweredUpdateChecks, 0, 'Only unanswered checks after the clear count');
  await checkError('timeout_error');
  assert.equal((await debugState('manual-manifest')).unansweredUpdateChecks, 1);
  await checkError('response_error');
  assert.equal((await debugState('manual-manifest')).unansweredUpdateChecks, 2);
  await request('/api/control/clear-release-offers?scenario=manual-manifest', { method: 'POST' });
  assert.deepEqual(
    ((state) => [state.releaseOffers, state.unansweredUpdateChecks])(await debugState('manual-manifest')),
    [0, 0],
  );
  // A state read with settleReleaseOffersMs returns once the device reports the offer as unanswered.
  await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) });
  const settleStarted = Date.now();
  const [settled] = await Promise.all([
    debugState('manual-manifest', '&settleReleaseOffersMs=2500'),
    new Promise((resolve) => setTimeout(resolve, 300)).then(() => checkError('timeout_error')),
  ]);
  assert.deepEqual([settled.releaseOffers, settled.unansweredUpdateChecks], [1, 1]);
  assert.ok(Date.now() - settleStarted < 2000, 'The settle wait ends when the offer is accounted for');
  // Without a device report, the settle wait is bounded and the offer still counts as received.
  await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) });
  const unsettledStarted = Date.now();
  const unsettled = await debugState('manual-manifest', '&settleReleaseOffersMs=400');
  assert.deepEqual([unsettled.releaseOffers, unsettled.unansweredUpdateChecks], [2, 1]);
  assert.ok(Date.now() - unsettledStarted >= 350, 'The settle wait holds the read while an offer is unexplained');
  const baseline = (await (await request('/api/control/state?scenario=manual-manifest')).json()).serverTimeMs;
  const launch = (started) =>
    request('/api/stats?scenario=manual-manifest', {
      method: 'POST',
      body: JSON.stringify([{ action: 'app_launch_start', metadata: { launch_started_at: String(started) } }]),
    });
  const relaunch = debugState('manual-manifest', `&afterLaunchMs=${baseline}`);
  await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) });
  await launch(baseline - 1);
  await new Promise((resolve) => setTimeout(resolve, 200));
  await launch(baseline + 1);
  assert.equal((await relaunch).latestLaunchMs, baseline + 1, 'Only the new process releases the cold-launch wait');
  const conditions = new Map([
    ['downloads.aborted >= 1', { bundleDownloads: { aborted: 1 } }],
    ['downloads.ranged >= 1', { bundleDownloads: { ranged: 1 } }],
    ['downloads.dropped >= 1', { bundleDownloads: { dropped: 1 } }],
    ['downloads.inFlight >= 1', { bundleDownloads: { inFlight: 1 } }],
    ['downloads.faulted >= 1', { bundleDownloads: { faulted: 1 } }],
    ['downloads.served >= 1', { bundleDownloads: { served: 1 } }],
    ['downloads.started === 0', { bundleDownloads: { started: 0 } }],
    ['debug.updateFaults >= 1', { updateFaults: 1 }],
    ['(stats.checksum_fail ?? 0) >= 1', { statsActionCounts: { checksum_fail: 1 } }],
    ['(stats.download_fail ?? 0) >= 1', { statsActionCounts: { download_fail: 1 } }],
    ['(stats.update_check_error ?? 0) >= 1', { statsActionCounts: { update_check_error: 1 } }],
  ]);
  const conditionScript = path.join(dir, 'server-condition.mjs');
  for (const [condition, debug] of conditions) {
    assert.equal(spawnSync(process.execPath, [conditionScript, JSON.stringify({ debug }), condition]).status, 0, condition);
    assert.equal(spawnSync(process.execPath, [conditionScript, '{}', condition]).status, 1, condition);
  }
  assert.equal(spawnSync(process.execPath, [conditionScript, '{}', 'process.exit(0)']).status, 2);
  console.log(
    'Maestro helper regression checks passed (Node server, ZIP, Range, corruption recovery, manifest, condition allowlist).',
  );
} finally {
  if (server?.exitCode === null) {
    server.kill();
    await once(server, 'exit');
  }
  await rm(temp, { recursive: true, force: true });
}
