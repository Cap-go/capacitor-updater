import assert from 'node:assert/strict';
import process from 'node:process';

const [budget, readyOn, expectedWait] = process.argv.slice(2).map(Number);
let elapsed = 100;
globalThis.HOST_SERVER_URL = 'http://localhost';
globalThis.SCENARIO_ID = 'edge-deferred';
globalThis.SUMMARY_BUDGET = String(budget);
globalThis.output = {};
Date.now = () => elapsed;
await import('../../.maestro/ios/edge-case-mark-launch.js');
assert.equal(globalThis.output.beforeAppliedLaunchMs, 100);
elapsed = 0;
globalThis.http = {
  get(url) {
    assert.equal(url, 'http://localhost/api/control/state?scenario=edge-deferred&waitForAppliedBundle=1&readyAfterMs=100');
    elapsed += 5000;
    const readyLaunchMs = elapsed / 5000 >= readyOn ? 101 : 99;
    return { ok: true, body: JSON.stringify({ activeRelease: 'v1', debug: { lastReadyVersion: 'v1', readyLaunchMs } }) };
  },
};

await import('../../.maestro/ios/edge-case-wait-applied.js');
assert.equal(elapsed, expectedWait);
assert.equal(globalThis.output.remainingSummaryMs, budget - expectedWait);
