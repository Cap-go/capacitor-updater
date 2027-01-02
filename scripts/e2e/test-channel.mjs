// Unit test for the fake server's driverless E2E channel: reports, command delivery, the lease
// that hands a command to a new WebView when the old one died before acking, and reset.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const port = 39000 + Math.floor(Math.random() * 1000);
const base = `http://127.0.0.1:${port}`;
const server = spawn(process.execPath, [path.join(root, 'scripts/maestro/fake-capgo-server.mjs')], {
  env: { ...process.env, CAPGO_MAESTRO_PORT: String(port), CAPGO_E2E_COMMAND_WAIT_MS: '5000' },
  stdio: 'ignore',
});

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const post = (pathname, body) =>
  fetch(`${base}${pathname}`, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body) });
const getJson = async (pathname) => (await fetch(`${base}${pathname}`)).json();

try {
  for (let attempt = 0; ; attempt += 1) {
    try {
      if ((await fetch(`${base}/health`)).ok) break;
    } catch {
      if (attempt > 100) throw new Error('fake server did not start');
      await sleep(50);
    }
  }

  // Reports keep the latest state and every boot seen.
  await post('/api/control/e2e/report', { boot: 'a', text: 'Harness: pending', snapshot: { x: 1 } });
  await post('/api/control/e2e/report', { boot: 'b', text: 'Harness: ready', snapshot: { x: 2 } });
  let report = await getJson('/api/control/e2e/report');
  assert.equal(report.seq, 2);
  assert.equal(report.text, 'Harness: ready');
  assert.deepEqual(report.boots, ['a', 'b']);

  // A waiting app receives a command as soon as it is queued.
  const pending = fetch(`${base}/api/control/e2e/command?boot=b`);
  await sleep(50);
  const { id } = await (await post('/api/control/e2e/command', { kind: 'action', value: 'reload-app' })).json();
  const delivered = await (await pending).json();
  assert.deepEqual(delivered, { id, kind: 'action', value: 'reload-app' });
  assert.equal((await getJson(`/api/control/e2e/command-state?id=${id}`)).state, 'leased');

  // A page that is not the latest reporter (a dead WebView whose poll is still open) never gets a command.
  const stalePoll = fetch(`${base}/api/control/e2e/command?boot=a`);
  // The WebView reloaded before acking: the new page reports, and gets the command at once.
  const livePoll = fetch(`${base}/api/control/e2e/command?boot=c`);
  await sleep(50);
  await post('/api/control/e2e/report', { boot: 'c', text: 'Harness: ready', snapshot: { x: 3 } });
  const redelivered = await (await livePoll).json();
  assert.equal(redelivered.id, id);
  await post(`/api/control/e2e/ack?id=${id}`);
  assert.equal((await getJson(`/api/control/e2e/command-state?id=${id}`)).state, 'acked');

  // An unacked lease on the live page is offered again to its next poll once the lease expires.
  const second = fetch(`${base}/api/control/e2e/command?boot=c`);
  await sleep(50);
  const { id: id2 } = await (await post('/api/control/e2e/command', { kind: 'run', value: 'refresh-state' })).json();
  assert.equal((await (await second).json()).id, id2);
  const waitingAgain = fetch(`${base}/api/control/e2e/command?boot=c`);
  const started = Date.now();
  assert.equal((await (await waitingAgain).json()).id, id2);
  assert.ok(Date.now() - started >= 2900, 'lease redelivery happened before the lease expired');
  await post(`/api/control/e2e/ack?id=${id2}`);
  assert.equal((await stalePoll).status, 204);

  // Reset clears reports and commands for the next scenario.
  await post('/api/control/e2e/reset');
  report = await getJson('/api/control/e2e/report');
  assert.equal(report.seq, 0);
  assert.deepEqual(report.boots, []);
  console.log('E2E channel test passed');
} finally {
  server.kill();
}
