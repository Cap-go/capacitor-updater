// Poll the host instead of repeatedly snapshotting a WebView while it starts.
// Missing telemetry still leaves the UI assertion as the source of truth.
const budget = Number(SUMMARY_BUDGET);
const start = Date.now();
const url = `${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&waitForAppliedBundle=1&readyAfterMs=${output.beforeAppliedLaunchMs}`;
for (let poll = 0; poll < 6 && Date.now() - start + 5000 <= budget / 2; poll += 1) {
  // Bound the local server wait from dispatch, including time queued on the host.
  const deadlineMs = Math.min(start + budget / 2, Date.now() + 5000);
  const response = http.get(url + '&deadlineMs=' + deadlineMs);
  if (!response.ok) throw new Error(`Checking applied release failed with HTTP ${response.status}`);
  const state = JSON.parse(response.body);
  if (state.debug.lastReadyVersion === state.activeRelease && state.debug.readyLaunchMs > output.beforeAppliedLaunchMs)
    break;
}
output.remainingSummaryMs = Math.max(1, budget - (Date.now() - start));
