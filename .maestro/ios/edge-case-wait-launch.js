// Poll the host instead of repeatedly snapshotting a WebView while it starts.
// Missing telemetry still leaves the UI assertion as the source of truth.
const budget = Number(SUMMARY_BUDGET);
const start = Date.now();
// The resumed stage already proved the recovery launch through the builtin UI.
const applied = WAIT_STAGE === 'applied';
const after = WAIT_STAGE === 'resumed' ? 0 : output.beforeLaunchMs;
const maxPolls = WAIT_STAGE === 'resumed' ? 1 : 6;
let wait = applied ? 'waitForAppliedBundle' : 'waitForCleanBundle';
if (WAIT_STAGE === 'smoke') wait = 'waitForLaunch';
const url = `${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&${wait}=1&readyAfterMs=${after}`;
for (let poll = 0; poll < maxPolls && Date.now() - start + 5000 <= budget / 2; poll += 1) {
  // Bound the local server wait from dispatch, including time queued on the host.
  const deadlineMs = Math.min(start + budget / 2, Date.now() + 5000);
  const response = http.get(url + '&deadlineMs=' + deadlineMs);
  if (!response.ok) throw new Error(`Checking launch readiness failed with HTTP ${response.status}`);
  const state = JSON.parse(response.body);
  // Smoke starts on builtin and downloads only after the user taps.
  if (WAIT_STAGE === 'smoke') {
    if (state.debug.latestReadyLaunchMs > after) break;
    continue;
  }
  const ready = applied
    ? state.debug.lastReadyVersion === state.activeRelease && state.debug.readyLaunchMs > after
    : state.debug.bundleDownloads.served > 0 && (!after || state.debug.latestReadyLaunchMs > after);
  if (ready) break;
}
output.remainingSummaryMs = Math.max(1, budget - (Date.now() - start));
