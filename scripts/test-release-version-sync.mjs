import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  ChangelogAiRequestError,
  DEFAULT_MODEL,
  DEFAULT_TOTAL_BUDGET_MS,
  FALLBACK_MODELS,
  buildFallbackChangelog,
  buildModelCandidates,
  buildRequestBody,
  generateChangelogWithFallback,
  shouldRetryWithFallbackModel,
} from './generate-ai-changelog.mjs';

const root = new URL('../', import.meta.url);
const pkg = JSON.parse(readFileSync(new URL('package.json', root), 'utf8'));
const version = pkg.version;
const capacitorMajor = pkg.peerDependencies['@capacitor/core'].replace(/^\D*/, '').split('.')[0];

assert.match(version, /^(?:(?:0|[1-9]\d*)\.){2}(?:0|[1-9]\d*)(-(alpha|beta)\.(0|[1-9]\d*))?$/);
assert.equal(
  version.split('.')[0],
  capacitorMajor,
  `package version ${version} must match the Capacitor ${capacitorMajor} peer`,
);

for (const [file, declaration] of [
  ['ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', /private let pluginVersion: String = "([^"]+)"/],
  [
    'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
    /private final String pluginVersion = "([^"]+)";/,
  ],
]) {
  assert.equal(
    readFileSync(new URL(file, root), 'utf8').match(declaration)?.[1],
    version,
    `${file} must match the package version`,
  );
}

// bump_version.yml's capacitor-plugin-standard-version rewrites only these exact declarations.
for (const [file, bumped] of [
  [
    'ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
    /private\slet\spluginVersion:\sString\s=\s"(.*)"/g,
  ],
  [
    'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
    /private\sfinal\sString\spluginVersion\s=\s"(.*)";/g,
  ],
]) {
  assert.equal(
    readFileSync(new URL(file, root), 'utf8').match(bumped)?.length,
    1,
    `${file} must declare the version once in the form the release bump rewrites`,
  );
}

const retiredModels = new Set(['@cf/moonshotai/kimi-k2.7-code', '@cf/moonshotai/kimi-k2.6']);
assert.ok(!retiredModels.has(DEFAULT_MODEL), `DEFAULT_MODEL ${DEFAULT_MODEL} must not be a retired Workers AI model`);
assert.ok(FALLBACK_MODELS.length > 0, 'FALLBACK_MODELS must contain at least one backup model');
for (const fallback of FALLBACK_MODELS) {
  assert.ok(!retiredModels.has(fallback), `FALLBACK_MODELS must not contain retired model ${fallback}`);
}
assert.deepEqual(
  buildModelCandidates({
    explicitModel: '@cf/custom/model',
    envModel: DEFAULT_MODEL,
    defaultModel: DEFAULT_MODEL,
    fallbackModels: ['@cf/custom/model', '@cf/backup/model'],
  }),
  ['@cf/custom/model', DEFAULT_MODEL, '@cf/backup/model'],
);
assert.deepEqual(buildRequestBody('hello', '@cf/qwen/qwen3.8-27b').chat_template_kwargs, { enable_thinking: false });
assert.equal(buildRequestBody('hello', '@cf/meta/llama-3.3-70b-instruct-fp8-fast').chat_template_kwargs, undefined);
assert.equal(shouldRetryWithFallbackModel(410), true);
assert.equal(shouldRetryWithFallbackModel(429), true);
assert.equal(shouldRetryWithFallbackModel(503), true);
assert.equal(shouldRetryWithFallbackModel(401), false);
assert.equal(shouldRetryWithFallbackModel(403), false);
assert.equal(shouldRetryWithFallbackModel(403, [10000]), false);
assert.equal(shouldRetryWithFallbackModel(403, [5035]), true);

const tried = [];
const recovered = await generateChangelogWithFallback(
  'prompt',
  ['model-410', 'model-403-5035', 'model-ok'],
  async (_p, m) => {
    tried.push(m);
    if (m === 'model-410') {
      throw new ChangelogAiRequestError(410, 'Cloudflare AI request failed with status 410 (Model deprecated)');
    }
    if (m === 'model-403-5035') {
      throw new ChangelogAiRequestError(
        403,
        'Cloudflare AI request failed with status 403 (Paid plan required)',
        [5035],
      );
    }
    return '## Fixed\n\n- Fixed release notes.';
  },
  { totalBudgetMs: 90000, perRequestTimeoutMs: 25000, now: () => 0 },
);
assert.deepEqual(tried, ['model-410', 'model-403-5035', 'model-ok']);
assert.equal(recovered, '## Fixed\n\n- Fixed release notes.');

await assert.rejects(
  () =>
    generateChangelogWithFallback(
      'prompt',
      ['model-403-auth', 'model-never'],
      async (_p, m) => {
        if (m === 'model-403-auth') {
          throw new ChangelogAiRequestError(403, 'Forbidden', [10000]);
        }
        return 'should not reach';
      },
      { totalBudgetMs: 90000, perRequestTimeoutMs: 25000, now: () => 0 },
    ),
  /Forbidden/,
);

assert.ok(DEFAULT_TOTAL_BUDGET_MS < 120000, 'Total AI retry budget must stay under the 2-minute workflow step timeout');
let fakeNow = 0;
const budgetedCalls = [];
await assert.rejects(
  () =>
    generateChangelogWithFallback(
      'prompt',
      ['slow-1', 'slow-2', 'never-started'],
      async (_p, m, timeoutMs) => {
        budgetedCalls.push({ model: m, timeoutMs });
        fakeNow += 50000;
        throw new ChangelogAiRequestError(503, 'Service unavailable');
      },
      { totalBudgetMs: 90000, perRequestTimeoutMs: 60000, now: () => fakeNow },
    ),
  /Service unavailable/,
);
assert.deepEqual(budgetedCalls, [
  { model: 'slow-1', timeoutMs: 60000 },
  { model: 'slow-2', timeoutMs: 40000 },
]);

const fallbackMd = buildFallbackChangelog([
  'chore(release): 8.54.3',
  'docs: update doc',
  'feat: HTTP/3 bundle downloads via HttpEngine (#1028)',
  'fix(android): bump plugin version',
]);
assert.ok(fallbackMd.includes('## Added') && fallbackMd.includes('HTTP/3'));
assert.ok(fallbackMd.includes('## Fixed') && fallbackMd.includes('**android**: bump plugin version'));
assert.ok(!fallbackMd.includes('chore(release)'));

console.log('Release version sync and AI changelog checks passed.');
