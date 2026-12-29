// Preload for running a Maestro runScript file under Node in tests: exposes the script's env as
// globals (MAESTRO_SCRIPT_ENV, JSON) and a Maestro-like http.get that answers from FAKE_HTTP_RESPONSES
// (JSON map of URL to { status, body }). Unknown URLs fail the script, like an unreachable server.
// maestro.copiedText comes from MAESTRO_COPIED_TEXT; when the script succeeds, the output object it
// filled is written as JSON to MAESTRO_OUTPUT_FILE.
import { writeFileSync } from 'node:fs';
import process from 'node:process';

const responses = JSON.parse(process.env.FAKE_HTTP_RESPONSES ?? '{}');
Object.assign(globalThis, JSON.parse(process.env.MAESTRO_SCRIPT_ENV ?? '{}'));
globalThis.http = {
  get(url) {
    const response = responses[url];
    if (!response) {
      throw new Error(`Unexpected request: ${url}`);
    }
    return { ok: response.status >= 200 && response.status < 300, status: response.status, body: response.body };
  },
};
globalThis.maestro = { copiedText: process.env.MAESTRO_COPIED_TEXT ?? '' };
globalThis.output = JSON.parse(process.env.MAESTRO_INITIAL_OUTPUT ?? '{}');
process.on('exit', (code) => {
  if (code === 0 && process.env.MAESTRO_OUTPUT_FILE) {
    writeFileSync(process.env.MAESTRO_OUTPUT_FILE, JSON.stringify(globalThis.output));
  }
});
