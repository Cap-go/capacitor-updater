// Allows the startup retry only after a failed update check. Maestro runs this on the host, so
// HOST_SERVER_URL is the host loopback URL. A release the fake server already offered means the check
// succeeded and the device then rejected that release or failed to download it: fail instead of retrying.
const response = http.get(`${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}`);

if (!response.ok) {
  throw new Error(`Reading the fake server state failed with HTTP ${response.status}`);
}

const debug = JSON.parse(response.body).debug || {};
const releaseOffers = Number(debug.releaseOffers || 0);

if (releaseOffers > 0) {
  throw new Error(`The update check succeeded (${releaseOffers} release offers), but nothing was applied or queued`);
}
