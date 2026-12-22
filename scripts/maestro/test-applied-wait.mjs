import assert from 'node:assert/strict';
import process from 'node:process';

const [budget, readyOn, expectedWait] = process.argv.slice(2).map(Number);
let elapsed = 0;
globalThis.HOST_SERVER_URL = 'http://localhost';
globalThis.SCENARIO_ID = 'edge-deferred';
globalThis.SUMMARY_BUDGET = String(budget);
globalThis.output = {};
Date.now = () => elapsed;
globalThis.http = {
  get(url) {
    assert.equal(url, 'http://localhost/api/control/state?scenario=edge-deferred&waitForAppliedBundle=1');
    elapsed += 5000;
    const lastReadyVersion = elapsed / 5000 >= readyOn ? 'v1' : 'builtin';
    return { ok: true, body: JSON.stringify({ activeRelease: 'v1', debug: { lastReadyVersion } }) };
  },
};

await import('../../.maestro/ios/edge-case-wait-applied.js');
assert.equal(elapsed, expectedWait);
assert.equal(globalThis.output.remainingSummaryMs, budget - expectedWait);
