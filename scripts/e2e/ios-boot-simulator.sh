#!/usr/bin/env bash
# Starts booting an iPhone simulator without waiting, so CI overlaps the boot with the app build.
# Prints the simulator UDID. scripts/e2e/run.mjs waits for the boot (simctl bootstatus).
set -euo pipefail

udid="$(xcrun simctl list devices available --json | node -e '
const data = JSON.parse(require("node:fs").readFileSync(0, "utf8"));
const runtimes = Object.keys(data.devices)
  .filter((runtime) => runtime.includes("SimRuntime.iOS"))
  .sort((a, b) => {
    const version = (id) => id.split("iOS-")[1].split("-").map(Number);
    const [left, right] = [version(a), version(b)];
    return right[0] - left[0] || (right[1] ?? 0) - (left[1] ?? 0);
  });
for (const runtime of runtimes) {
  const device = data.devices[runtime].find((entry) => /^iPhone \d+( Pro)?$/.test(entry.name))
    ?? data.devices[runtime].find((entry) => entry.name.startsWith("iPhone"));
  if (device) {
    console.log(device.udid);
    process.exit(0);
  }
}
process.exit(1);
')"

# First-boot indexing and health daemons compete with the app for the runner's CPU.
disabled=()
for job in com.apple.healthd com.apple.healthappd com.apple.healthrecordsd com.apple.fitnessintelligenced \
  com.apple.photoanalysisd com.apple.mediaanalysisd com.apple.suggestd com.apple.spotlightknowledged \
  com.apple.knowledgeconstructiond com.apple.siriknowledged com.apple.triald com.apple.parsecd; do
  disabled+=("--disabledJob=$job")
done

nohup xcrun simctl boot "$udid" "${disabled[@]}" >/dev/null 2>&1 &
echo "$udid"
