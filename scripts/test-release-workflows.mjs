import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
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
const bump = Bun.YAML.parse(readFileSync(new URL('.github/workflows/bump_version.yml', root), 'utf8'));
const publish = Bun.YAML.parse(readFileSync(new URL('.github/workflows/build.yml', root), 'utf8'));
const tagStep = bump.jobs['bump-version'].steps.find((step) => step.name === 'Tag existing version on versioned branches');
const route = publish.jobs.deploy.steps.find((step) => step.id === 'route');
const versionGuard = publish.jobs.deploy.steps.find((step) => step.name === 'Require release tag to match package version');
const release = publish.jobs.deploy.steps.find((step) => step.id === 'create_release');
const stablePublish = publish.jobs.deploy.steps.find((step) => step.name === 'Stage publish to npm');
const pkg = JSON.parse(readFileSync(new URL('package.json', root), 'utf8'));
const version = pkg.version;
const capacitorMajor = pkg.peerDependencies['@capacitor/core'].replace(/^\D*/, '').split('.')[0];

// The plugin major follows the Capacitor major it declares (9 on main, 5-8 on LTS branches). build.yml runs this
// test before publishing, so it must accept the stable, -alpha.N and -beta.N versions the dist-tag step publishes.
assert.match(version, /^(?:(?:0|[1-9]\d*)\.){2}(?:0|[1-9]\d*)(-(alpha|beta)\.(0|[1-9]\d*))?$/);
assert.equal(version.split('.')[0], capacitorMajor, `package version ${version} must match the Capacitor ${capacitorMajor} peer`);
for (const [file, declaration] of [
  ['ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', /private let pluginVersion: String = "([^"]+)"/],
  ['android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java', /private final String pluginVersion = "([^"]+)";/],
]) {
  assert.equal(readFileSync(new URL(file, root), 'utf8').match(declaration)?.[1], version, `${file} must match the package version`);
}
// bump_version.yml's capacitor-plugin-standard-version rewrites only these exact declarations. Each native file
// must hold exactly one, or a release bumps package.json while the native version stays behind.
for (const [file, bumped] of [
  ['ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', /private\slet\spluginVersion:\sString\s=\s"(.*)"/g],
  ['android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java', /private\sfinal\sString\spluginVersion\s=\s"(.*)";/g],
]) {
  assert.equal(readFileSync(new URL(file, root), 'utf8').match(bumped)?.length, 1, `${file} must declare the version once in the form the release bump rewrites`);
}
assert.ok(tagStep.if.includes("github.ref == 'refs/heads/v8'"));
assert.ok(!tagStep.if.includes("github.ref == 'refs/heads/v9'"));
assert.equal(release.with.prerelease, "${{ steps.route.outputs.prerelease == 'true' }}");
assert.equal(release.with.make_latest, '${{ steps.route.outputs.make_latest }}');
assert.equal(stablePublish.env.DIST_TAG, '${{ steps.route.outputs.dist_tag }}');
assert.match(stablePublish.run, /npm stage publish --tag "\$DIST_TAG" /);
assert.equal(publish.jobs.deploy.steps.filter((step) => /npm stage publish/.test(step.run ?? '')).length, 1, 'Exactly one npm publish step');
assert.ok(publish.jobs.deploy.steps.indexOf(route) < publish.jobs.deploy.steps.indexOf(stablePublish));
assert.ok(publish.jobs.deploy.steps.findIndex((step) => step.uses?.startsWith('actions/checkout@')) < publish.jobs.deploy.steps.indexOf(versionGuard));
assert.ok(publish.jobs.deploy.steps.indexOf(versionGuard) < publish.jobs.deploy.steps.findIndex((step) => step.id === 'install_code'));

const fixture = mkdtempSync(path.join(os.tmpdir(), 'capgo-release-test-'));
try {
  /** Run a workflow boundary in an isolated repository without remotes or publishing credentials. */
  function run(command, args, extraEnv = {}) {
    return spawnSync(command, args, {
      cwd: fixture,
      // Resolve git and bash from PATH (Git for Windows provides both); Windows also needs its system root to spawn.
      env: {
        PATH: process.env.PATH ?? process.env.Path,
        ...(process.env.SystemRoot ? { SystemRoot: process.env.SystemRoot } : {}),
        ...extraEnv,
      },
      encoding: 'utf8',
      timeout: 5000,
    });
  }
  /** Use real Git refs so tag creation and repeat execution are checked end to end. */
  function git(...args) {
    const result = run('git', args);
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  }
  git('init', '--quiet');
  git('config', 'user.name', 'Release test');
  git('config', 'user.email', 'release-test@example.invalid');
  writeFileSync(path.join(fixture, 'fixture.txt'), 'release fixture\n');
  git('add', 'fixture.txt');
  git('commit', '--quiet', '-m', 'feat!: migration must release the declared version');
  const head = git('rev-parse', 'HEAD');

  for (const candidate of ['8.54.3', '8.55.0', '8.60.12']) {
    writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: candidate }));
    const env = { GITHUB_REF: 'refs/heads/v8', GITHUB_SHA: head };
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const result = run('bash', ['-c', tagStep.run], env);
      assert.equal(result.status, 0, result.stderr);
      assert.equal(git('rev-parse', `refs/tags/${candidate}`), head);
      assert.equal(JSON.parse(readFileSync(path.join(fixture, 'package.json'), 'utf8')).version, candidate);
    }
    for (const tag of [candidate, `v${candidate}`]) {
      const versionResult = run('bash', ['-c', versionGuard.run], { GITHUB_REF_NAME: tag });
      assert.equal(versionResult.status, 0, versionResult.stderr);
    }
  }
  const tags = git('tag', '--list');
  for (const [tag, declared] of [
    ['9.0.1', '9.0.0'],
    ['v9.0.1', '9.0.0'],
    ['9.0.0', '9.0.1'],
    ['9.0.0', '9.0.0-beta.0'],
    ['9.0.0', '8.49.0'],
  ]) {
    writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: declared }));
    const result = run('bash', ['-c', versionGuard.run], { GITHUB_REF_NAME: tag });
    assert.equal(result.status, 1, `${tag} must reject package version ${declared}`);
    assert.ok(result.stdout.includes(`package.json declares ${declared}`));
    assert.equal(JSON.parse(readFileSync(path.join(fixture, 'package.json'), 'utf8')).version, declared);
    assert.equal(git('tag', '--list'), tags, 'Mismatched releases must not change tags');
  }
  /** Run the dist-tag step and read the outputs it writes. */
  function routeFor(tag) {
    const output = path.join(fixture, 'route-output');
    writeFileSync(output, '');
    const result = run('bash', ['-c', route.run], { GITHUB_REF_NAME: tag, GITHUB_OUTPUT: output });
    return { status: result.status, outputs: Object.fromEntries(readFileSync(output, 'utf8').trim().split('\n').filter(Boolean).map((line) => line.split('='))) };
  }
  for (const [tag, dist_tag, make_latest, prerelease] of [
    ['9.0.0', 'latest', 'true', 'false'],
    ['v9.0.1', 'latest', 'true', 'false'],
    ['9.12.3', 'latest', 'true', 'false'],
    ['10.0.0', 'latest', 'true', 'false'],
    ['9.1.0-alpha.1', 'next', 'false', 'true'],
    ['9.1.0-beta.0', 'beta', 'false', 'true'],
    ['8.54.3', 'lts-v8', 'false', 'false'],
    ['v8.54.3', 'lts-v8', 'false', 'false'],
    ['7.54.3', 'lts-v7', 'false', 'false'],
    ['6.53.1', 'lts-v6', 'false', 'false'],
    ['5.51.24', 'lts-v5', 'false', 'false'],
  ]) {
    const { status, outputs } = routeFor(tag);
    assert.equal(status, 0, tag);
    assert.deepEqual(outputs, { dist_tag, make_latest, prerelease }, tag);
  }
  for (const tag of ['4.43.6', '8.55.0-beta.0', '7.54.0-alpha.1', '9.0.0-rc.1', '9.00.0', '9.1000.0.1', 'unexpected/9.0.0', 'latest']) {
    assert.equal(routeFor(tag).status, 1, `${tag} must not publish`);
  }
  for (const [ref, candidate] of [['refs/heads/v8', '9.0.0'], ['refs/heads/v8', '7.54.3'], ['refs/heads/v7', '8.54.3']]) {
    writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: candidate }));
    assert.equal(run('bash', ['-c', tagStep.run], { GITHUB_REF: ref }).status, 1, `${ref} must not tag ${candidate}`);
    assert.equal(git('tag', '--list'), tags, 'Rejected releases must not create tags');
  }
  assert.equal(git('rev-parse', 'HEAD'), head, 'Release tagging must not bump the declared version');
  writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: '8.54.3' }));
  git('commit', '--allow-empty', '-m', 'fix: later LTS change without a version bump');
  const staleVersion = run('bash', ['-c', tagStep.run], { GITHUB_REF: 'refs/heads/v8', GITHUB_SHA: git('rev-parse', 'HEAD') });
  assert.equal(staleVersion.status, 1, 'a later v8 change must not silently reuse the release tag');

  // Verify AI changelog configuration and fallback behavior (retired kimi-k2.7-code / kimi-k2.6 return HTTP 410).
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

  const tried = [];
  const recovered = await generateChangelogWithFallback('prompt', ['model-410', 'model-ok'], async (_p, m) => {
    tried.push(m);
    if (m === 'model-410') {
      throw new ChangelogAiRequestError(410, 'Cloudflare AI request failed with status 410 (Model deprecated)');
    }
    return '## Fixed\n\n- Fixed release notes.';
  });
  assert.deepEqual(tried, ['model-410', 'model-ok']);
  assert.equal(recovered, '## Fixed\n\n- Fixed release notes.');

  await assert.rejects(
    () =>
      generateChangelogWithFallback('prompt', ['model-401', 'model-never'], async (_p, m) => {
        if (m === 'model-401') {
          throw new ChangelogAiRequestError(401, 'Unauthorized');
        }
        return 'should not reach';
      }),
    /Unauthorized/,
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
    'chore(release): 9.1.1',
    'docs: update doc',
    'feat(android): add HTTP/3 downloads',
    'fix(ios): avoid deadlock on reload',
    'feat!: drop legacy listener',
  ]);
  assert.ok(fallbackMd.includes('## Breaking Changes') && fallbackMd.includes('- drop legacy listener'));
  assert.ok(fallbackMd.includes('## Added') && fallbackMd.includes('- **android**: add HTTP/3 downloads'));
  assert.ok(fallbackMd.includes('## Fixed') && fallbackMd.includes('- **ios**: avoid deadlock on reload'));
  assert.ok(!fallbackMd.includes('chore(release)'));

  // Verify LTS backport workflow and configuration invariants.
  const backportWorkflow = Bun.YAML.parse(readFileSync(new URL('.github/workflows/backport-lts.yml', root), 'utf8'));
  const backportConfig = JSON.parse(readFileSync(new URL('.github/lts-backport.json', root), 'utf8'));
  const v9Script = readFileSync(new URL('.github/scripts/backport-v9-to-v8.mjs', root), 'utf8');

  assert.equal(backportConfig.mainUntil, '7057a2037ff50a28b15e458db5fa4704c66ea095');
  assert.equal(backportConfig.targets.v8.sourceBranch, 'main');
  for (const branch of ['v5', 'v6', 'v7']) {
    assert.equal(backportConfig.targets[branch].sourceBranch, 'v8', `${branch} must cascade from v8`);
  }
  assert.match(backportConfig.v9Backport.startAfter, /^[0-9a-f]{40}$/);
  assert.equal(backportConfig.v9Backport.sourceBranch, 'main');
  assert.equal(backportConfig.v9Backport.targetBranch, 'v8');
  assert.equal(backportConfig.v9Backport.stateBranch, 'backport/v9-to-v8-state');
  assert.ok(Array.isArray(backportConfig.v9Backport.skipCommits));
  assert.equal(backportConfig.v9Backport.conflictDrafts, true, 'CI must route failed candidates to resolution drafts');
  assert.equal(backportConfig.v9Backport.autoMergeCleanPrs, true, 'v9Backport.autoMergeCleanPrs must be enabled for recurring automation');
  assert.ok(backportConfig.reconcile?.maxRerunAttempts >= 2, 'reconcile.maxRerunAttempts must allow transient flake recovery');
  assert.ok(backportConfig.v9Backport.maxOpenPrs >= 2, 'v9Backport.maxOpenPrs must allow independent commits past open PRs');
  assert.ok(v9Script.includes('collectOpenManagedBackportPrs'), 'backport-v9-to-v8.mjs must export collectOpenManagedBackportPrs');
  assert.ok(v9Script.includes('refreshExistingPr'), 'backport-v9-to-v8.mjs must support auto-refreshing stale open PRs');
  const backportScript = readFileSync(new URL('.github/scripts/backport-lts.sh', root), 'utf8');
  assert.ok(
    backportScript.includes('"autoSplashscreen":true') && backportScript.includes('"publicKey":"capgo-lts-v5-placeholder"'),
    'backport-lts.sh v5 cascade must keep autoSplashscreen and publicKey encryption compiled',
  );

  assert.equal(backportWorkflow.concurrency, undefined, 'Concurrency must live per job rather than canceling across unrelated main pushes');
  assert.deepEqual(backportWorkflow.on.workflow_run?.workflows, ['Bump version']);
  assert.deepEqual(backportWorkflow.on.workflow_run?.branches, ['v8']);

  for (const jobName of ['backport-v8', 'backport-cascade', 'backport-v9-to-v8-prepare', 'backport-v9-to-v8-publish']) {
    const job = backportWorkflow.jobs[jobName];
    assert.ok(job, `Missing ${jobName} job`);
    assert.equal(job.concurrency?.['cancel-in-progress'], false, `${jobName} concurrency must keep cancel-in-progress: false`);
  }
  assert.ok(
    String(backportWorkflow.jobs['backport-cascade'].concurrency?.group || '').includes('${{ matrix.branch }}'),
    'backport-cascade concurrency group must be per matrix.branch',
  );

  const prepareJob = backportWorkflow.jobs['backport-v9-to-v8-prepare'];
  const prepareCheckoutStep = prepareJob.steps.find((step) => step.uses?.startsWith('actions/checkout@'));
  assert.equal(prepareCheckoutStep?.with?.['persist-credentials'], false, 'prepare checkout must set persist-credentials: false');
  const prepareText = JSON.stringify(prepareJob);
  assert.doesNotMatch(prepareText, /apparmor_restrict_unprivileged_userns|unprivileged_userns_clone/);
  assert.doesNotMatch(prepareText, /OPENAI_API_TOKEN|CODEX_API_KEY|BACKPORT_MODEL/);
  assert.ok(!prepareText.includes('PERSONAL_ACCESS_TOKEN'), 'prepare job must never receive PERSONAL_ACCESS_TOKEN');
  assert.ok(!prepareText.includes('insteadOf'), 'prepare job must not persist credentials via git config insteadOf');
  assert.ok(!prepareText.includes('git config --global'), 'prepare job must not persist global git credentials');

  const prepareUploadStep = prepareJob.steps.find((step) => step.id === 'upload');
  assert.ok(prepareUploadStep, 'prepare job must define id: upload on artifact upload step');
  assert.ok(
    String(prepareUploadStep.if || '').includes('!cancelled()') && !String(prepareUploadStep.if || '').includes('always()'),
    'prepare upload step must gate with !cancelled() without always()',
  );
  assert.ok(
    String(prepareJob.outputs?.has_artifact || '').includes("steps.upload.outcome == 'success'"),
    'prepare job output has_artifact must require steps.upload.outcome == success',
  );

  const publishJob = backportWorkflow.jobs['backport-v9-to-v8-publish'];
  const publishCheckoutStep = publishJob.steps.find((step) => step.uses?.startsWith('actions/checkout@'));
  assert.equal(publishCheckoutStep?.with?.['persist-credentials'], false, 'publish checkout must set persist-credentials: false');
  const publishText = JSON.stringify(publishJob);
  const publishStepsText = JSON.stringify(publishJob.steps);
  for (const jobName of ['backport-cascade', 'backport-v9-to-v8-prepare', 'backport-v9-to-v8-publish']) {
    const jobIf = String(backportWorkflow.jobs[jobName]?.if || '').trim();
    assert.ok(
      jobIf.startsWith('!cancelled() &&'),
      `${jobName} if must start with !cancelled() && so skipped ancestors still allow downstream jobs while manual cancellation stops them`,
    );
    assert.ok(!jobIf.includes('always()'), `${jobName} if must not use always()`);
  }
  assert.ok(!publishText.includes('OPENAI_API_TOKEN'), 'publish job must never receive OPENAI_API_TOKEN');
  assert.ok(!publishStepsText.includes('setup-bun') && !/\bbun\b/.test(publishStepsText), 'publish job must not run bun on untrusted candidate code');
  assert.ok(publishText.includes('--publish-artifact'), 'publish job must publish prepared artifact');
  assert.deepEqual(publishJob.needs, ['matrix', 'backport-v8', 'backport-v9-to-v8-prepare']);
  assert.ok(
    publishText.includes("needs.backport-v8.result == 'success' || needs.backport-v8.result == 'skipped'"),
    'publish job must run when backport-v8 is skipped (workflow_dispatch on v5/v6/v7 with v9_backport)',
  );
  assert.ok(
    String(publishJob.if || '').includes("needs.backport-v9-to-v8-prepare.result == 'failure'") &&
      String(publishJob.if || '').includes("needs.backport-v9-to-v8-prepare.outputs.has_artifact == 'true'"),
    'publish job must allow prepared artifact publication even if prepare recovery failed',
  );
  assert.ok(
    String(publishJob.if || '').includes('inputs.dry_run != true') &&
      String(publishJob.if || '').includes("inputs.dry_run != 'true'"),
    'publish job must be skipped for workflow_dispatch dry_run',
  );
  assert.ok(
    String(prepareUploadStep.if || '').includes('inputs.dry_run != true') &&
      String(prepareUploadStep.if || '').includes("inputs.dry_run != 'true'"),
    'prepare artifact upload must be skipped for workflow_dispatch dry_run',
  );
  for (const jobName of ['backport-v8', 'backport-cascade']) {
    const job = backportWorkflow.jobs[jobName];
    const backportStep = job.steps.find((step) => String(step.run || '').includes('backport-lts.sh'));
    assert.ok(backportStep, `${jobName} must run backport-lts.sh`);
    assert.ok(
      JSON.stringify(backportStep.env || {}).includes('DRY_RUN'),
      `${jobName} backport step must pass DRY_RUN from workflow_dispatch dry_run input`,
    );
  }
  const prepareBackportStep = prepareJob.steps.find((step) => step.id === 'prepare');
  assert.ok(prepareBackportStep, 'prepare job must define id: prepare on backport step');
  assert.ok(
    JSON.stringify(prepareBackportStep.env || {}).includes('DRY_RUN'),
    'prepare backport step must pass DRY_RUN from workflow_dispatch dry_run input',
  );

  const reconcileJob = backportWorkflow.jobs['reconcile-lts-releases'];
  assert.ok(reconcileJob, 'Missing reconcile-lts-releases job');
  assert.equal(reconcileJob.concurrency?.['cancel-in-progress'], false, 'reconcile-lts-releases concurrency must keep cancel-in-progress: false');
  const reconcileIf = String(reconcileJob.if || '').trim();
  assert.ok(reconcileIf.startsWith('!cancelled() &&'), 'reconcile-lts-releases if must start with !cancelled() &&');
  assert.ok(!reconcileIf.includes('always()'), 'reconcile-lts-releases if must not use always()');
  const reconcileCheckoutStep = reconcileJob.steps.find((step) => step.uses?.startsWith('actions/checkout@'));
  assert.equal(reconcileCheckoutStep?.with?.['persist-credentials'], false, 'reconcile checkout must set persist-credentials: false');
  const reconcileStepsText = JSON.stringify(reconcileJob.steps);
  assert.ok(!reconcileStepsText.includes('setup-bun') && !/\bbun\b/.test(reconcileStepsText), 'reconcile job must not run bun');
  const reconcileRunStep = reconcileJob.steps.find(
    (step) =>
      String(step.run || '').includes('reconcile-lts-publish.mjs') &&
      !String(step.run || '').includes('--self-test'),
  );
  assert.ok(reconcileRunStep, 'reconcile job must define the reconcile-lts-publish.mjs execution step');
  assert.equal(
    reconcileRunStep.env?.RUN_V9_BACKPORT,
    '${{ needs.matrix.outputs.run_v9_backport }}',
    'reconcile step must bind env.RUN_V9_BACKPORT to needs.matrix.outputs.run_v9_backport',
  );

  for (const [jobName, job] of Object.entries(backportWorkflow.jobs)) {
    assert.ok(job['timeout-minutes'] > 0 && job['timeout-minutes'] <= 10, `${jobName} must cap timeout-minutes <= 10`);
  }
  assert.ok(!v9Script.includes('--full-auto'), 'backport-v9-to-v8.mjs must not pass unsupported --full-auto to Codex');
  assert.ok(v9Script.includes('--draft'), 'unresolved backports need draft PRs');
  assert.ok(v9Script.includes('core.hooksPath=/dev/null'), 'backport-v9-to-v8.mjs must disable repo git hooks');
  assert.ok(v9Script.includes('formatCommandOutput'), 'backport-v9-to-v8.mjs must capture combined command tails and timeouts');
  assert.ok(v9Script.includes('--topo-order'), 'backport-v9-to-v8.mjs must walk commits in topological order');
  assert.ok(v9Script.includes('BACKPORT_DECISION'), 'backport-v9-to-v8.mjs must require explicit structured skip decision');
  assert.ok(v9Script.includes('validateStagedDiff'), 'backport-v9-to-v8.mjs must validate final staged diff');
  assert.ok(v9Script.includes('killSignal'), 'backport-v9-to-v8.mjs must enforce hard killSignal on timeouts');
  assert.ok(v9Script.includes('createPrivateTempDir'), 'backport-v9-to-v8.mjs must use private temp dirs for Sonar-safe paths');
  assert.ok(v9Script.includes('bumpBudgetDeferInState'), 'backport-v9-to-v8.mjs must track repeated budget defers in queue state');
  assert.ok(backportConfig.v9Backport?.maxBudgetDefers >= 1, 'v9Backport.maxBudgetDefers must be configured');
  assert.ok(v9Script.includes("'.github/actions'"), 'backport-v9-to-v8.mjs must protect .github/actions');

  const rootDir = fileURLToPath(root);
  const selfTestScripts = ['.github/scripts/restore-lts-constraints.mjs', '.github/scripts/reconcile-lts-publish.mjs'];
  if (process.platform !== 'win32') {
    selfTestScripts.push('.github/scripts/backport-v9-to-v8.mjs');
  }
  for (const selfTestScript of selfTestScripts) {
    const selfTestArgs =
      selfTestScript.endsWith('backport-v9-to-v8.mjs') && process.platform === 'darwin'
        ? ['--self-test-fast']
        : ['--self-test'];
    const res = spawnSync(process.execPath, [selfTestScript, ...selfTestArgs], {
      cwd: rootDir,
      encoding: 'utf8',
      timeout: 120000,
    });
    assert.equal(res.status, 0, `${selfTestScript} --self-test failed:\n${res.stderr || res.stdout}`);
    assert.match(res.stdout, /self-test passed/, `${selfTestScript} --self-test did not report completion:\n${res.stdout}\n${res.stderr}`);
  }

  console.log(
    'Release regressions passed: exact/idempotent LTS tags, tag/package mismatches, npm dist-tag routing (latest, next, beta, lts-vN), refused tags, native metadata, AI changelog fallback, LTS backport pipeline config, and GitHub release flags.',
  );
} finally {
  rmSync(fixture, { recursive: true, force: true });
}

// Releases that overlap: B is merged while A is tested, C while B is. test.yml lets each finish, so B and C are
// released from a checkout that is older than the release before them. Runs the real steps against a local remote.
assert.equal(
  Bun.YAML.parse(readFileSync(new URL('.github/workflows/test.yml', root), 'utf8')).concurrency['cancel-in-progress'],
  "${{ github.workflow != 'Bump version' }}",
  'A merge must not cancel the tests of the release before it',
);
assert.equal(bump.name, 'Bump version', 'test.yml recognizes release runs by this name');
if (process.platform !== 'win32') {
  const sandbox = mkdtempSync(path.join(os.tmpdir(), 'capgo-release-overlap-'));
  try {
    const remote = path.join(sandbox, 'remote.git');
    const bot = 'github-actions[bot]';
    const stepRun = (name) => bump.jobs['bump-version'].steps.find((step) => step.name === name).run;
    const shell = (cwd, script, env = {}) => {
      const result = spawnSync('/bin/bash', ['-e', '-c', script], {
        cwd,
        env: {
          PATH: '/usr/bin:/bin',
          HOME: sandbox,
          GIT_AUTHOR_NAME: 'dev',
          GIT_COMMITTER_NAME: 'dev',
          GIT_AUTHOR_EMAIL: 'dev@example.invalid',
          GIT_COMMITTER_EMAIL: 'dev@example.invalid',
          ...env,
        },
        encoding: 'utf8',
        timeout: 20000,
      });
      assert.equal(result.status, 0, `${script}\n${result.stdout}${result.stderr}`);
      return result.stdout.trim();
    };
    const dev = path.join(sandbox, 'dev');
    shell(
      sandbox,
      `git init -q --bare -b main remote.git && git clone -q remote.git dev && cd dev && git checkout -q -B main
       echo 1.0.0 > version && echo > api.md && git add . && git commit -qm init && git tag 1.0.0 && git push -q origin main 1.0.0`,
    );
    const merge = (name) =>
      shell(
        dev,
        `git pull -q --rebase origin main && echo ${name} > ${name} && git add . && git commit -qm 'fix: ${name}' && git push -q origin main && git rev-parse HEAD`,
      );
    /** What bump_version.yml does with a tested commit; the version tool is replaced by a patch bump of one file. */
    const release = (sha) => {
      const dir = path.join(sandbox, sha);
      const env = {
        GIT_AUTHOR_NAME: bot,
        GIT_COMMITTER_NAME: bot,
        RUNNER_TEMP: `${dir}-tmp`,
        GITHUB_ENV: `${dir}-env`,
        GITHUB_ACTOR: 'actor',
        GITHUB_REPOSITORY: 'owner/repo',
      };
      shell(
        sandbox,
        `mkdir ${sha}-tmp && touch ${sha}-env && git clone -q remote.git ${sha} && cd ${sha} && git checkout -q -B main ${sha}
         git config url.${remote}.insteadOf https://actor:token@github.com/owner/repo.git
         git tag -l | sort > ../${sha}-tmp/tags-before.txt`,
      );
      shell(dir, stepRun('Continue from the last release'), env);
      const next = shell(
        dir,
        `ls [A-Z] > api.md && git commit -qam 'docs: update doc'
         next=1.0.$(($(cut -d. -f3 version) + 1)) && echo $next > version && git commit -qam "chore(release): $next" && git tag $next && echo $next`,
        env,
      );
      const base = readFileSync(env.GITHUB_ENV, 'utf8').trim().split('=')[1];
      shell(dir, stepRun('Push to origin').replaceAll('${{ secrets.PERSONAL_ACCESS_TOKEN }}', 'token'), {
        ...env,
        ...(base ? { RELEASE_BASE: base } : {}),
      });
      // Counting from the previous tag needs it in the history of this one.
      return [
        next,
        shell(remote, String.raw`git ls-tree --name-only ${next} | grep '^[A-Z]$' | tr -d '\n'`),
        shell(remote, `git describe --tags --abbrev=0 ${next}^`),
      ];
    };

    const a = merge('A');
    const b = merge('B');
    assert.deepEqual(release(a), ['1.0.1', 'A', '1.0.0']);
    const c = merge('C');
    assert.deepEqual(
      release(b),
      ['1.0.2', 'AB', '1.0.1'],
      'must continue from 1.0.1 and leave out C, which was not tested',
    );
    assert.deepEqual(release(c), ['1.0.3', 'ABC', '1.0.2']);
    assert.deepEqual(
      release(merge('D')),
      ['1.0.4', 'ABCD', shell(remote, 'git describe --tags --abbrev=0 main~1')],
      'without overlap nothing changes',
    );
    assert.equal(shell(remote, 'git rev-list --merges --count main'), '0', 'main stays linear');
    assert.equal(shell(remote, 'git show main:version'), '1.0.4');
  } finally {
    rmSync(sandbox, { recursive: true, force: true });
  }
}
