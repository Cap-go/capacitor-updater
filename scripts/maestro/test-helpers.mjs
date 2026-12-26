import assert from 'node:assert/strict';
import { fork, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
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
  let logs = '';
  // Hold one archive read in the child until the parent verifies the server
  // can still handle other requests and exposes only the committed release.
  const launcher = path.join(scripts, 'delayed-read.mjs');
  await writeFile(
    launcher,
    `
    import fs from 'node:fs/promises';
    import { syncBuiltinESMExports } from 'node:module';
    import { once } from 'node:events';
    const read = fs.readFile;
    fs.readFile = async (file, ...args) => {
      const bytes = await read(file, ...args);
      if (String(file).endsWith('legacy-true-v2.zip')) {
        const resume = once(process, 'message');
        process.send('reading');
        await resume;
        process.send('resumed');
      }
      return bytes;
    };
    syncBuiltinESMExports();
    await import('./fake-capgo-server.mjs');
  `,
  );
  server = fork(launcher, ['--ephemeral-loopback'], {
    execArgv: [],
    silent: true,
  });
  const closed = once(server, 'close').then(([code, signal]) => {
    return new Error(`Fake server exited (${signal ?? code}):\n${logs}`);
  });
  async function waitForEvent(stream, event, signal) {
    const result = await Promise.race([once(stream, event, { signal }), closed]);
    if (result instanceof Error) throw result;
    return result;
  }
  server.stdout.on('data', (chunk) => {
    logs += chunk;
  });
  server.stderr.on('data', (chunk) => {
    logs += chunk;
  });
  const [port] = await waitForEvent(server, 'message', AbortSignal.timeout(5000));
  assert.ok(Number.isInteger(port) && port > 0 && port <= 65535);
  const base = `http://127.0.0.1:${port}`;
  async function request(route, options = {}) {
    const response = await fetch(base + route, { ...options, signal: AbortSignal.timeout(3000) });
    assert.equal(response.ok, true, `${route}: ${response.status}\n${logs}`);
    return response;
  }
  await request('/health');
  // A prepared release should not dispatch file reads on the app's launch request.
  const checksumFile = path.join(bundles, 'legacy-true-v1.checksum');
  await writeFile(path.join(bundles, 'legacy-true-v1.zip'), bytes);
  const reset = () => request('/api/control/reset?scenario=legacy-true', { method: 'POST' });
  const latest = async () =>
    (
      await request('/api/updates/legacy-true', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
    ).json();
  await reset();
  await writeFile(checksumFile, 'first');
  assert.equal((await latest()).checksum, 'first', 'A missing sidecar must not be cached');
  await reset();
  const rebuilt = Buffer.from('rebuilt ZIP');
  const download = async () => Buffer.from(await (await request('/bundles/legacy-true-v1.zip')).arrayBuffer());
  await writeFile(path.join(bundles, 'legacy-true-v1.zip'), rebuilt);
  await writeFile(checksumFile, 'rebuilt');
  assert.deepEqual(await download(), bytes, 'Prepared ZIP must stay paired with the original checksum');
  assert.equal((await latest()).checksum, 'first');
  await reset();
  assert.equal((await latest()).checksum, 'rebuilt');
  assert.deepEqual(await download(), rebuilt);
  const nextZip = path.join(bundles, 'legacy-true-v2.zip');
  async function checkFailedControl(action, file, expectedChecksum) {
    await mkdir(file);
    const response = await fetch(base + '/api/control/' + action + '?scenario=legacy-true', {
      method: 'POST',
      signal: AbortSignal.timeout(3000),
    });
    assert.equal(response.status, 500);
    await rm(file, { recursive: true });
    assert.equal((await latest()).checksum, expectedChecksum, 'Failed ' + action + ' changed the active release');
  }
  const nextChecksum = path.join(bundles, 'legacy-true-v2.checksum');
  await checkFailedControl('advance', nextChecksum, 'rebuilt');
  await writeFile(nextChecksum, 'second');
  await checkFailedControl('advance', nextZip, 'rebuilt');
  await writeFile(nextZip, bytes);
  // Keep the underlying read stalled even after the caller disconnects.
  // Recovery must proceed before the old read finishes.
  const controller = new AbortController();
  const stalled = waitForEvent(server, 'message', AbortSignal.timeout(3000));
  const disconnected = assert.rejects(
    fetch(base + '/api/control/advance?scenario=legacy-true', { method: 'POST', signal: controller.signal }),
    { name: 'AbortError' },
  );
  assert.equal((await stalled)[0], 'reading');
  controller.abort();
  await disconnected;
  await request('/api/control/fault?scenario=legacy-true&target=bundle&mode=none', { method: 'POST' });
  assert.equal((await latest()).checksum, 'rebuilt');
  const resumed = waitForEvent(server, 'message', AbortSignal.timeout(3000));
  server.send('resume');
  assert.equal((await resumed)[0], 'resumed');
  assert.equal((await latest()).checksum, 'rebuilt', 'Abandoned ZIP read changed the active release');
  const reading = waitForEvent(server, 'message', AbortSignal.timeout(3000));
  async function checkWhilePreparing() {
    const [message] = await reading;
    assert.equal(message, 'reading');
    await request('/health');
    await request('/api/control/reset?scenario=edge-deferred', { method: 'POST' });
    assert.equal((await latest()).checksum, 'rebuilt');
    server.send('resume');
  }
  await Promise.all([request('/api/control/advance?scenario=legacy-true', { method: 'POST' }), checkWhilePreparing()]);
  assert.equal((await latest()).checksum, 'second');
  await rm(checksumFile);
  await checkFailedControl('reset', checksumFile, 'second');

  // Start the recovery wait before the device requests the clean ZIP. A faulted
  // transfer cannot release it, and the wait must not block other server requests.
  await request('/api/control/fault?scenario=edge-deferred&target=bundle&mode=corrupt', { method: 'POST' });
  await (await request('/bundles/edge-deferred-v1.zip')).arrayBuffer();
  const statePath = '/api/control/state?scenario=edge-deferred&waitForCleanBundle=1';
  const recoveryState = request(statePath).then((r) => r.json());
  const signal = AbortSignal.timeout(2000);
  while (!logs.includes(statePath)) {
    await waitForEvent(server.stdout, 'data', signal);
  }
  const ordinaryState = await (await request('/api/control/state?scenario=edge-deferred')).json();
  assert.equal(ordinaryState.debug.bundleDownloads.served, 0);
  await request('/api/control/fault?scenario=edge-deferred&target=bundle&mode=none', { method: 'POST' });
  await (await request('/bundles/edge-deferred-v1.zip')).arrayBuffer();
  assert.equal((await recoveryState).debug.bundleDownloads.served, 1);
  await request('/api/control/reset?scenario=edge-deferred', { method: 'POST' });
  const update = await (
    await request('/api/updates/edge-deferred', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
  ).json();
  assert.equal(update.checksum, 'test-checksum');
  assert.equal(update.url, base + '/bundles/edge-deferred-v1.zip');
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
      body: JSON.stringify([
        { action: 'app_launch_ready', version_name: version, metadata: { launch_started_at: String(started) } },
      ]),
    });
  await reportLaunch('1.0', 100);
  const queuedPath = statePath + '&readyAfterMs=200';
  const queuedState = request(queuedPath).then((r) => r.json());
  const queuedSignal = AbortSignal.timeout(2000);
  while (!logs.includes(queuedPath)) {
    await waitForEvent(server.stdout, 'data', queuedSignal);
  }
  await reportLaunch('1.0', 300);
  assert.equal(
    (await queuedState).debug.latestReadyLaunchMs,
    300,
    'A served ZIP and stale WebView must not release the recovery wait',
  );
  await request('/api/updates/edge-deferred', {
    method: 'POST',
    body: JSON.stringify({ version_name: 'edge-deferred-v1' }),
  });
  await reportLaunch('edge-deferred-v1', 100);
  const appliedPath = '/api/control/state?scenario=edge-deferred&waitForAppliedBundle=1&readyAfterMs=200';
  const expired = await request(
    '/api/control/state?scenario=edge-deferred&deadlineMs=1&waitForAppliedBundle=1&readyAfterMs=200',
  );
  assert.equal((await expired.json()).debug.readyLaunchMs, 100, 'An expired poll returns immediately with stale state');
  const appliedState = request(appliedPath).then((r) => r.json());
  const appliedSignal = AbortSignal.timeout(2000);
  while (!logs.includes(appliedPath)) {
    await waitForEvent(server.stdout, 'data', appliedSignal);
  }
  await new Promise((resolve) => setTimeout(resolve, 200));
  await reportLaunch('edge-deferred-v1');
  assert.equal(
    (await appliedState).debug.readyLaunchMs,
    300,
    'An earlier launch of the same version cannot release the wait',
  );
  await reportLaunch('edge-deferred-v1', 100);
  await reportLaunch('1.0');
  const lateBuiltin = await (await request('/api/control/state?scenario=edge-deferred')).json();
  assert.equal(lateBuiltin.debug.readyLaunchMs, 300, 'A late event cannot move readiness backwards');
  assert.equal(
    lateBuiltin.debug.lastReadyVersion,
    'edge-deferred-v1',
    'A delayed builtin event must not erase readiness',
  );
  const smokePath = '/api/control/state?scenario=edge-deferred&waitForLaunch=1&readyAfterMs=300';
  const smokeState = request(smokePath).then((r) => r.json());
  const smokeSignal = AbortSignal.timeout(2000);
  while (!logs.includes(smokePath)) {
    await waitForEvent(server.stdout, 'data', smokeSignal);
  }
  await reportLaunch('1.0', 400);
  assert.equal((await smokeState).debug.latestReadyLaunchMs, 400, 'A fresh builtin launch releases smoke');
  const manifestUpdate = await (
    await request('/api/updates/manual-manifest', { method: 'POST', body: JSON.stringify({ version_name: '1.0' }) })
  ).json();
  assert.equal(manifestUpdate.manifest[0].file_name, 'index.html');
  assert.equal(await (await request('/manifest/manual-manifest-v1/index.html')).text(), 'manifest fixture');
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
    ['(stats.update_check_error ?? 0) >= 1', { statsActionCounts: { update_check_error: 1 } }],
  ]);
  const conditionScript = path.join(dir, 'server-condition.mjs');
  for (const [condition, debug] of conditions) {
    assert.equal(
      spawnSync(process.execPath, [conditionScript, JSON.stringify({ debug }), condition]).status,
      0,
      condition,
    );
    assert.equal(spawnSync(process.execPath, [conditionScript, '{}', condition]).status, 1, condition);
  }
  assert.equal(spawnSync(process.execPath, [conditionScript, '{}', 'process.exit(0)']).status, 2);
  console.log(
    'Maestro helper regression checks passed (Node server, ZIP, Range, corruption recovery, manifest, condition allowlist).',
  );
} finally {
  if (server?.pid && server.exitCode === null && server.signalCode === null) {
    server.kill();
    await once(server, 'exit');
  }
  await rm(temp, { recursive: true, force: true });
}
