// The server returns on the first clean transfer or after five seconds. The UI
// must still prove that the correct release was queued and subsequently applied.
const response = http.get(`${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&waitForCleanBundle=1`);
if (!response.ok) {
  throw new Error(`Checking recovery state failed with HTTP ${response.status}`);
}
