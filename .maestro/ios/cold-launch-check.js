// Take a baseline with the app stopped. On launch, wait for a fresh request
// before querying XCTest. The UI and session assertions still decide success.
const query = PHASE === 'after' ? `&afterUpdate=${output.beforeLaunchCount}` : '';
const state = http.get(`${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}${query}`);
if (!state.ok) {
  throw new Error(`Cannot read cold launch state (HTTP ${state.status})`);
}
if (PHASE === 'before') {
  output.beforeLaunchCount = JSON.parse(state.body).debug.requestCounts.update;
}
