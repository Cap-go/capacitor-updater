// Poll the host instead of repeatedly snapshotting a WebView while it starts.
// Missing telemetry still leaves the UI assertion as the source of truth.
const budget = Number(SUMMARY_BUDGET);
const start = Date.now();
const url = `${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&waitForAppliedBundle=1&readyAfterMs=${output.beforeAppliedLaunchMs}`;
for (let poll = 0; poll < 6 && Date.now() - start + 5000 <= budget / 2; poll += 1) {
  const response = http.get(url);
  if (!response.ok) throw new Error(`Checking applied release failed with HTTP ${response.status}`);
  const state = JSON.parse(response.body);
  if (state.debug.lastReadyVersion === state.activeRelease && state.debug.readyLaunchMs > output.beforeAppliedLaunchMs)
    break;
}
output.remainingSummaryMs = Math.max(1, budget - (Date.now() - start));
