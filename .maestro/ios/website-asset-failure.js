// Fails unless the website crawl requested the intentionally missing asset and got its 404, so the
// relaunch check that follows proves the failed crawl was discarded instead of passing trivially.
// Maestro runs this on the host, so HOST_SERVER_URL is the host loopback URL. Maestro scripts have
// no sleep: each request long-polls the fake server for up to 5 seconds, within a 90 second window.
const deadline = Date.now() + 90000;
let lastState = '';
let failures = 0;
while (failures < 1 && Date.now() < deadline) {
  const response = http.get(
    `${HOST_SERVER_URL}/api/control/state?scenario=website-fail&waitForWebsiteAssetFailureMs=5000`,
  );
  if (response.ok) {
    lastState = response.body;
    const state = json(response.body);
    failures = (state.debug && state.debug.websiteAssetFailures) || 0;
  }
}
if (failures < 1) {
  throw new Error(`The website crawl never requested the missing asset. Last fake server state: ${lastState}`);
}
output.websiteAssetFailures = failures;
