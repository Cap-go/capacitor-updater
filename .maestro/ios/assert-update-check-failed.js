// Allows the startup retry only after a failed update check. Maestro runs this on the host, so
// HOST_SERVER_URL is the host loopback URL. A release the fake server offered that the device did not
// report as unanswered means the check succeeded and the device then rejected that release or failed to
// download it: fail instead of retrying.
// The server counts an offer when it builds the response, but a device on a slow runner can still time
// out before reading it (update_check_error with timeout_error or response_error). Those stats can arrive
// after the failed check is on screen, so each state read lets the server wait for them, up to
// SETTLE_ATTEMPTS x SETTLE_MS in total (short requests stay under any HTTP client read timeout).
const SETTLE_ATTEMPTS = 3;
const SETTLE_MS = 7000;
let releaseOffers = 0;
let unansweredUpdateChecks = 0;

for (let attempt = 0; attempt < SETTLE_ATTEMPTS; attempt += 1) {
  const response = http.get(
    `${HOST_SERVER_URL}/api/control/state?scenario=${SCENARIO_ID}&settleReleaseOffersMs=${SETTLE_MS}`,
  );

  if (!response.ok) {
    throw new Error(`Reading the fake server state failed with HTTP ${response.status}`);
  }

  const debug = JSON.parse(response.body).debug || {};
  releaseOffers = Number(debug.releaseOffers || 0);
  unansweredUpdateChecks = Number(debug.unansweredUpdateChecks || 0);
  if (releaseOffers <= unansweredUpdateChecks) {
    break;
  }
}

if (releaseOffers > unansweredUpdateChecks) {
  throw new Error(
    `The update check succeeded (${releaseOffers} release offers, ${unansweredUpdateChecks} reported unanswered by the device), but nothing was applied or queued`,
  );
}
