// Give the app up to five seconds to check in. The UI must still prove each state.
const response = http.get(`${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&${RECOVERY_WAIT}=1`);
if (!response.ok) {
  throw new Error(`Checking recovery state failed with HTTP ${response.status}`);
}
