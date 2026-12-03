// Preload for running a Maestro runScript file under Node in tests: exposes the script's env as
// globals (MAESTRO_SCRIPT_ENV, JSON) and a Maestro-like http.get that answers from FAKE_HTTP_RESPONSES
// (JSON map of URL to { status, body }). Unknown URLs fail the script, like an unreachable server.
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
