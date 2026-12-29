#!/usr/bin/env node
/**
 * Recurring LTS backport & npm publish reconciler.
 *
 * 1. Reconciles open automated `backport/v9-to-v8-<sha8>` PRs targeting `v8`:
 *    - Merges at most one clean, bot-authored, single-commit, protected-path-free PR whose
 *      `Build source code and test it` run and checks passed on the exact head SHA.
 *    - Reruns `--failed` jobs when the latest CI run failed solely from transient hosted
 *      iOS Maestro / simulator boot / artifact-upload flakes (up to `maxRerunAttempts`).
 * 2. Reconciles LTS branches (`v8`, `v7`, `v6`, `v5`):
 *    - Verifies each branch's `package.json` version is tagged on `origin` and published to
 *      its matching npm dist-tag (`lts-v8`, `lts-v7`, `lts-v6`, `lts-v5`).
 *    - Reruns failed transient `Bump version` runs, dispatches `bump_version.yml` if a tag is
 *      missing with no run (past the recent-commit grace window), reruns failed `build.yml`
 *      publish runs, or opens/updates a deduplicated `lts-backport,needs-attention` issue.
 *
 * Usage:
 *   node .github/scripts/reconcile-lts-publish.mjs
 *   node .github/scripts/reconcile-lts-publish.mjs --dry-run
 *   node .github/scripts/reconcile-lts-publish.mjs --branch v8
 *   node .github/scripts/reconcile-lts-publish.mjs --self-test
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  PROTECTED_PATHS,
  compareVersionTriples,
  flattenPaginatedJsonPages,
  formatCommandOutput,
  isProtectedFile,
  parseVersionTriple,
  redactSecrets,
} from './backport-v9-to-v8.mjs';
import { loadConfig, resolveConfigPath } from './restore-lts-constraints.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..', '..');

const DEFAULT_MAX_RERUN_ATTEMPTS = 4;
const DEFAULT_PUBLISH_GRACE_MS = 30 * 60 * 1000;
const DEFAULT_RECENT_COMMIT_GRACE_MS = 120 * 1000;
const DEFAULT_CMD_TIMEOUT_MS = 30_000;
const DEFAULT_FETCH_TIMEOUT_MS = 20_000;

const MANAGED_BACKPORT_HEAD_RE = /^backport\/v9-to-v8-([0-9a-f]{8})$/i;
const BACKPORTED_FROM_TRAILER_RE = /^Backported-from:\s*([0-9a-f]{40})\s*$/im;
const BOT_NAME = 'github-actions[bot]';
const BOT_EMAIL = 'github-actions[bot]@users.noreply.github.com';

const ACTIVE_RUN_STATUSES = new Set(['queued', 'in_progress', 'waiting', 'requested', 'pending']);
const FAILED_RUN_CONCLUSIONS = new Set(['failure', 'timed_out', 'cancelled']);
const PASSING_CHECK_CONCLUSIONS = new Set(['SUCCESS', 'NEUTRAL', 'SKIPPED', 'success', 'neutral', 'skipped']);
const FAILING_CHECK_CONCLUSIONS = new Set([
  'FAILURE',
  'TIMED_OUT',
  'CANCELLED',
  'ACTION_REQUIRED',
  'STARTUP_FAILURE',
  'STALE',
  'failure',
  'timed_out',
  'cancelled',
  'action_required',
  'startup_failure',
  'stale',
]);

const DETERMINISTIC_JOB_PATTERNS = [
  /^Bump version and create tag$/,
  /^check:wiring\b/,
  /^guard_swiftpm_version$/,
  /^build_android(?:_next_capacitor)?$/,
  /^build_ios$/,
  /^verify_packed_ios$/,
  /^Build code and test$/,
  /^Build iOS native tests$/,
  /^Build Maestro web assets$/,
  /^Build iOS Maestro\b/,
  /^Build Android Maestro\b/,
  /^test_ios\b/,
  /^maestro_android\b/,
  /^Android example app Maestro\b/,
];

const TRANSIENT_JOB_NAME_RE = /^iOS example app Maestro\b/;
const TRANSIENT_STEP_PATTERNS = [
  /^Wait for the iOS simulator to boot$/,
  /^Boot iOS simulator in background$/,
  /^Select simulator while preparing Maestro$/,
  /^Allow simulator boot after asset extraction$/,
  /^Run Maestro smoke tests$/,
  /^Run .* Maestro flows$/,
  /^Upload .* artifacts$/,
];

const SAFE_BRANCH_FILTER_VALUES = new Set(['all', 'v5', 'v6', 'v7', 'v8']);

export function compareSemver(a, b) {
  const parsedA = parseVersionTriple(a);
  const parsedB = parseVersionTriple(b);
  if (!parsedA || !parsedB) {
    throw new Error(`Invalid semver comparison: "${a}" vs "${b}"`);
  }
  const cmp = compareVersionTriples(parsedA, parsedB);
  return cmp < 0 ? -1 : cmp > 0 ? 1 : 0;
}

function normalizeJobName(name) {
  return String(name || '')
    .trim()
    .replace(/^test\s*\/\s*/, '');
}

function isTransientStepName(name) {
  const trimmed = String(name || '').trim();
  return TRANSIENT_STEP_PATTERNS.some((re) => re.test(trimmed));
}

export function isTransientFlakeFailure(failedJobs) {
  if (!Array.isArray(failedJobs) || failedJobs.length === 0) {
    return false;
  }
  for (const job of failedJobs) {
    const normalizedName = normalizeJobName(job?.name);
    if (!normalizedName) {
      return false;
    }
    if (DETERMINISTIC_JOB_PATTERNS.some((re) => re.test(normalizedName))) {
      return false;
    }
    const failingSteps = Array.isArray(job?.steps)
      ? job.steps.filter((step) => FAILED_RUN_CONCLUSIONS.has(String(step?.conclusion || '').toLowerCase()))
      : [];
    const jobMatchesIosMaestro = TRANSIENT_JOB_NAME_RE.test(normalizedName);
    if (failingSteps.length > 0) {
      if (!failingSteps.every((step) => isTransientStepName(step?.name))) {
        return false;
      }
      continue;
    }
    if (jobMatchesIosMaestro) {
      continue;
    }
    return false;
  }
  return true;
}

export function parseBackportedFromTrailer(commitMessage) {
  const match = String(commitMessage || '').match(BACKPORTED_FROM_TRAILER_RE);
  return match ? match[1].toLowerCase() : null;
}

function isBotIdentity({ login, name, email }) {
  if (login === BOT_NAME) {
    return true;
  }
  return name === BOT_NAME && email === BOT_EMAIL;
}

function isBotSingleCommit(commit) {
  if (!commit) {
    return false;
  }
  const authorOk = isBotIdentity({
    login: commit.authorLogin,
    name: commit.authorName,
    email: commit.authorEmail,
  });
  const committerOk = isBotIdentity({
    login: commit.committerLogin,
    name: commit.committerName,
    email: commit.committerEmail,
  });
  return authorOk && committerOk;
}

function pickLatestRun(runs) {
  if (!Array.isArray(runs) || runs.length === 0) {
    return null;
  }
  const sorted = [...runs].sort((a, b) => {
    const ta = Date.parse(a.createdAt || a.created_at || '') || 0;
    const tb = Date.parse(b.createdAt || b.created_at || '') || 0;
    if (tb !== ta) {
      return tb - ta;
    }
    return Number(b.id || 0) - Number(a.id || 0);
  });
  return sorted[0];
}

export function evaluateBackportPrForReconcile(pr, context) {
  const {
    targetBranch = 'v8',
    targetMajor = 8,
    targetVersion,
    existingTags = new Set(),
    skipCommits = new Set(),
    protectedPaths = PROTECTED_PATHS,
    autoMergeCleanPrs = true,
    maxRerunAttempts = DEFAULT_MAX_RERUN_ATTEMPTS,
    isSourceAncestorOfMain = false,
    latestCiRun = null,
    failedJobs = [],
    failingChecks = 0,
    pendingChecks = 0,
  } = context || {};

  if (!pr || pr.baseRefName !== targetBranch) {
    return { action: 'skip', reason: 'wrong-base-branch' };
  }
  if (pr.isDraft === true) {
    return { action: 'skip', reason: 'draft-pr' };
  }
  if (pr.isCrossRepository !== false) {
    return { action: 'skip', reason: 'cross-repo-pr' };
  }
  const branchMatch = String(pr.headRefName || '').match(MANAGED_BACKPORT_HEAD_RE);
  if (!branchMatch) {
    return { action: 'skip', reason: 'unmanaged-head-branch' };
  }
  const expectedShaPrefix = branchMatch[1].toLowerCase();
  if (pr.commitCount !== 1) {
    return { action: 'skip', reason: 'not-single-commit' };
  }
  if (pr.commit?.parentCount !== undefined && pr.commit.parentCount !== 1) {
    return { action: 'skip', reason: 'not-single-parent' };
  }
  if (pr.commit?.sha && pr.headRefOid && pr.commit.sha !== pr.headRefOid) {
    return { action: 'skip', reason: 'commit-sha-mismatch' };
  }
  if (!isBotSingleCommit(pr.commit)) {
    return { action: 'skip', reason: 'not-bot-authored' };
  }
  const sourceSha = parseBackportedFromTrailer(pr.commit?.message);
  if (!sourceSha || !sourceSha.startsWith(expectedShaPrefix)) {
    return { action: 'skip', reason: 'missing-or-mismatched-backport-trailer' };
  }
  if (!isSourceAncestorOfMain) {
    return { action: 'skip', reason: 'source-not-in-main' };
  }
  if (skipCommits.has(sourceSha)) {
    return { action: 'skip', reason: 'source-in-skip-list' };
  }
  if (!Array.isArray(pr.changedFiles) || pr.changedFiles.length === 0) {
    return { action: 'skip', reason: 'no-changed-files' };
  }
  if (pr.changedFiles.some((file) => String(file).replace(/\\/g, '/') === 'BACKPORT_CONFLICT.md')) {
    return { action: 'skip', reason: 'conflict-marker-present' };
  }
  const touchedProtected = pr.changedFiles.find((file) => isProtectedFile(file, protectedPaths));
  if (touchedProtected) {
    return { action: 'skip', reason: `protected-path:${touchedProtected}` };
  }
  const headParsed = parseVersionTriple(pr.headVersion);
  const targetParsed = parseVersionTriple(targetVersion);
  if (!headParsed || !targetParsed || headParsed[0] !== Number(targetMajor)) {
    return { action: 'skip', reason: 'invalid-head-version' };
  }
  if (compareVersionTriples(headParsed, targetParsed) <= 0) {
    return { action: 'skip', reason: 'stale-head-version' };
  }
  if (existingTags.has(pr.headVersion)) {
    return { action: 'skip', reason: 'version-already-tagged' };
  }
  if (pr.hasChangesRequested === true) {
    return { action: 'skip', reason: 'changes-requested' };
  }

  if (!latestCiRun) {
    return { action: 'wait', reason: 'ci-missing' };
  }
  const ciStatus = String(latestCiRun.status || '').toLowerCase();
  const ciConclusion = String(latestCiRun.conclusion || '').toLowerCase();
  const runAttempt = Number(latestCiRun.runAttempt ?? latestCiRun.run_attempt ?? 1);

  if (ciStatus !== 'completed') {
    return { action: 'wait', reason: 'ci-in-progress' };
  }
  if (ciConclusion === 'success') {
    if (!autoMergeCleanPrs) {
      return { action: 'skip', reason: 'auto-merge-disabled' };
    }
    if (pendingChecks > 0) {
      return { action: 'wait', reason: 'checks-pending' };
    }
    if (failingChecks > 0) {
      return { action: 'skip', reason: 'checks-failing' };
    }
    if (pr.mergeable !== 'MERGEABLE' || pr.mergeStateStatus !== 'CLEAN') {
      return { action: 'skip', reason: `not-clean:${pr.mergeable}/${pr.mergeStateStatus}` };
    }
    return {
      action: 'merge',
      prNumber: String(pr.number),
      headRefName: pr.headRefName,
      headRefOid: pr.headRefOid,
      headVersion: pr.headVersion,
      sourceSha,
    };
  }
  if (FAILED_RUN_CONCLUSIONS.has(ciConclusion)) {
    if (runAttempt < maxRerunAttempts && isTransientFlakeFailure(failedJobs)) {
      return {
        action: 'rerun-failed',
        runId: String(latestCiRun.id),
        prNumber: String(pr.number),
        headRefOid: pr.headRefOid,
        runAttempt,
      };
    }
    return {
      action: 'skip',
      reason: runAttempt >= maxRerunAttempts ? 'ci-rerun-limit-reached' : 'ci-non-transient-failure',
    };
  }
  return { action: 'skip', reason: `ci-conclusion-${ciConclusion || 'unknown'}` };
}

export function evaluateBranchReleaseState(branchInfo, context = {}) {
  const {
    branch,
    npmTag,
    headSha,
    headCommittedAtMs = 0,
    version,
    tagExists = false,
    tagCreatedAtMs = 0,
    npmVersions = {},
    npmDistTags = {},
    bumpRuns = [],
    publishRuns = [],
  } = branchInfo || {};
  const {
    nowMs = Date.now(),
    maxRerunAttempts = DEFAULT_MAX_RERUN_ATTEMPTS,
    publishGraceMs = DEFAULT_PUBLISH_GRACE_MS,
    recentCommitGraceMs = DEFAULT_RECENT_COMMIT_GRACE_MS,
  } = context;

  if (!parseVersionTriple(version)) {
    return { action: 'open-issue', reason: 'invalid-package-version', branch, version, headSha };
  }

  if (!tagExists) {
    const matchingBumpRuns = (bumpRuns || []).filter((run) => !headSha || run.headSha === headSha || run.head_sha === headSha);
    if (matchingBumpRuns.some((run) => ACTIVE_RUN_STATUSES.has(String(run.status || '').toLowerCase()))) {
      return { action: 'wait', reason: 'bump-in-progress', branch, version, headSha };
    }
    const latestBump = pickLatestRun(matchingBumpRuns);
    if (!latestBump) {
      if (headCommittedAtMs > 0 && nowMs - headCommittedAtMs < recentCommitGraceMs) {
        return { action: 'wait', reason: 'recent-commit-grace', branch, version, headSha };
      }
      return { action: 'dispatch-bump', branch, version, headSha };
    }
    const bumpConclusion = String(latestBump.conclusion || '').toLowerCase();
    const bumpAttempt = Number(latestBump.runAttempt ?? latestBump.run_attempt ?? 1);
    if (FAILED_RUN_CONCLUSIONS.has(bumpConclusion)) {
      if (bumpAttempt < maxRerunAttempts && isTransientFlakeFailure(latestBump.failedJobs || [])) {
        return {
          action: 'rerun-failed-bump',
          runId: String(latestBump.id),
          runAttempt: bumpAttempt,
          branch,
          version,
          headSha,
        };
      }
      return {
        action: 'open-issue',
        reason: bumpAttempt >= maxRerunAttempts ? 'bump-rerun-limit-reached' : 'bump-failed',
        branch,
        version,
        headSha,
        runId: String(latestBump.id),
      };
    }
    return {
      action: 'open-issue',
      reason: 'tag-missing-after-bump',
      branch,
      version,
      headSha,
      runId: String(latestBump.id),
    };
  }

  const published = Boolean(npmVersions && Object.prototype.hasOwnProperty.call(npmVersions, version));
  const distTagVersion = npmDistTags ? npmDistTags[npmTag] : '';
  const distTagCurrent = Boolean(distTagVersion && parseVersionTriple(distTagVersion) && compareSemver(distTagVersion, version) >= 0);
  if (published && distTagCurrent) {
    return { action: 'ok', reason: 'published', branch, version, headSha, npmTag, distTagVersion };
  }

  const matchingPublishRuns = (publishRuns || []).filter((run) => {
    const runBranch = run.headBranch ?? run.head_branch;
    return runBranch === version;
  });
  if (matchingPublishRuns.some((run) => ACTIVE_RUN_STATUSES.has(String(run.status || '').toLowerCase()))) {
    return { action: 'wait', reason: 'publish-in-progress', branch, version, headSha };
  }
  const latestPublish = pickLatestRun(matchingPublishRuns);
  if (!latestPublish) {
    if (tagCreatedAtMs > 0 && nowMs - tagCreatedAtMs < recentCommitGraceMs) {
      return { action: 'wait', reason: 'recent-tag-grace', branch, version, headSha };
    }
    return { action: 'open-issue', reason: 'npm-unpublished', branch, version, headSha };
  }
  const publishConclusion = String(latestPublish.conclusion || '').toLowerCase();
  const publishAttempt = Number(latestPublish.runAttempt ?? latestPublish.run_attempt ?? 1);
  if (FAILED_RUN_CONCLUSIONS.has(publishConclusion)) {
    if (publishAttempt < maxRerunAttempts) {
      return {
        action: 'rerun-failed-publish',
        runId: String(latestPublish.id),
        runAttempt: publishAttempt,
        branch,
        version,
        headSha,
      };
    }
    return {
      action: 'open-issue',
      reason: 'publish-failed',
      branch,
      version,
      headSha,
      runId: String(latestPublish.id),
    };
  }
  if (publishConclusion === 'success') {
    const completedAtMs = Date.parse(latestPublish.updatedAt || latestPublish.updated_at || latestPublish.createdAt || latestPublish.created_at || '') || 0;
    if (completedAtMs > 0 && nowMs - completedAtMs < publishGraceMs) {
      return { action: 'wait', reason: 'awaiting-npm-stage-approval', branch, version, headSha, runId: String(latestPublish.id) };
    }
  }
  return {
    action: 'open-issue',
    reason: 'npm-unpublished',
    branch,
    version,
    headSha,
    runId: String(latestPublish.id),
  };
}

function runCmd(cmd, args, { cwd = REPO_ROOT, env = process.env, timeout = DEFAULT_CMD_TIMEOUT_MS, secrets = [] } = {}) {
  const res = spawnSync(cmd, args, {
    cwd,
    env,
    encoding: 'utf8',
    timeout,
    maxBuffer: 20 * 1024 * 1024,
  });
  return {
    ok: !res.error && res.status === 0,
    status: res.status ?? -1,
    stdout: res.stdout || '',
    stderr: res.stderr || '',
    error: res.error ? redactSecrets(String(res.error.message || res.error), secrets) : '',
    signal: res.signal || null,
  };
}

function runGit(args, opts = {}) {
  return runCmd('git', ['-c', 'core.hooksPath=/dev/null', ...args], opts);
}

function runGhJson(args, opts = {}) {
  const res = runCmd('gh', args, opts);
  if (!res.ok) {
    throw new Error(`gh ${args.slice(0, 3).join(' ')} failed: ${redactSecrets(formatCommandOutput(res, 500), opts.secrets || [])}`);
  }
  const text = res.stdout.trim();
  return text ? JSON.parse(text) : null;
}

function runGhPaginatedArray(endpoint, opts = {}) {
  const res = runCmd('gh', ['api', '--paginate', '--slurp', endpoint], opts);
  if (!res.ok) {
    throw new Error(`gh api ${endpoint} failed: ${redactSecrets(formatCommandOutput(res, 500), opts.secrets || [])}`);
  }
  const raw = res.stdout.trim();
  if (!raw) {
    return [];
  }
  return flattenPaginatedJsonPages(raw);
}

function resolveRepoSlug(repoRoot, env) {
  if (env.GITHUB_REPOSITORY) {
    return env.GITHUB_REPOSITORY;
  }
  const res = runGit(['remote', 'get-url', 'origin'], { cwd: repoRoot });
  if (!res.ok) {
    return '';
  }
  const match = res.stdout.trim().match(/github\.com[:/]([^/\s]+\/[^/\s]+?)(?:\.git)?$/);
  return match ? match[1] : '';
}

function readJsonFromGitRef(repoRoot, ref, filePath) {
  const res = runGit(['show', `${ref}:${filePath}`], { cwd: repoRoot });
  if (!res.ok) {
    return null;
  }
  return JSON.parse(res.stdout);
}

function getCommitTimestampMs(repoRoot, ref) {
  const res = runGit(['log', '-1', '--format=%ct', ref], { cwd: repoRoot });
  if (!res.ok) {
    return 0;
  }
  const seconds = Number(res.stdout.trim());
  return Number.isFinite(seconds) && seconds > 0 ? seconds * 1000 : 0;
}

function getTagCreatedAtMs(repoRoot, tag) {
  const res = runGit(['for-each-ref', '--format=%(creatordate:unix)', `refs/tags/${tag}`], { cwd: repoRoot });
  if (!res.ok) {
    return 0;
  }
  const seconds = Number(res.stdout.trim());
  return Number.isFinite(seconds) && seconds > 0 ? seconds * 1000 : 0;
}

function listExistingTags(repoRoot) {
  const res = runGit(['tag', '--list'], { cwd: repoRoot });
  if (!res.ok) {
    return new Set();
  }
  return new Set(
    res.stdout
      .split('\n')
      .map((line) => line.trim())
      .filter(Boolean),
  );
}

async function fetchNpmPackageMetadata(pkgName) {
  const url = `https://registry.npmjs.org/${encodeURIComponent(pkgName)}`;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), DEFAULT_FETCH_TIMEOUT_MS);
  try {
    const response = await fetch(url, {
      headers: { Accept: 'application/vnd.npm.install-v1+json' },
      signal: controller.signal,
    });
    if (!response.ok) {
      throw new Error(`npm registry returned HTTP ${response.status} for ${pkgName}`);
    }
    const data = await response.json();
    return {
      distTags: data['dist-tags'] || {},
      versions: data.versions || {},
    };
  } finally {
    clearTimeout(timer);
  }
}

function summarizeRunJobs(repoSlug, runId, ghEnv, secrets) {
  const pages = runGhPaginatedArray(
    `repos/${repoSlug}/actions/runs/${runId}/jobs?filter=latest&per_page=100`,
    { env: ghEnv, secrets },
  );
  const jobs = pages.flatMap((page) => (Array.isArray(page?.jobs) ? page.jobs : []));
  return jobs
    .filter((job) => FAILED_RUN_CONCLUSIONS.has(String(job?.conclusion || '').toLowerCase()))
    .map((job) => ({
      id: job.id,
      name: job.name,
      conclusion: job.conclusion,
      steps: Array.isArray(job.steps)
        ? job.steps.map((step) => ({ name: step.name, conclusion: step.conclusion }))
        : [],
    }));
}

function countChecksOnCommit(repoSlug, headSha, ghEnv, secrets) {
  let failingChecks = 0;
  let pendingChecks = 0;
  const checkPages = runGhPaginatedArray(
    `repos/${repoSlug}/commits/${headSha}/check-runs?filter=latest&per_page=100`,
    { env: ghEnv, secrets },
  );
  const checkRuns = checkPages.flatMap((page) => (Array.isArray(page?.check_runs) ? page.check_runs : []));
  for (const run of checkRuns) {
    if (String(run.status || '').toLowerCase() !== 'completed') {
      pendingChecks += 1;
      continue;
    }
    const conclusion = String(run.conclusion || '');
    if (FAILING_CHECK_CONCLUSIONS.has(conclusion)) {
      failingChecks += 1;
    } else if (conclusion && !PASSING_CHECK_CONCLUSIONS.has(conclusion)) {
      failingChecks += 1;
    }
  }
  const statusPayload = runGhJson([
    'api',
    `repos/${repoSlug}/commits/${headSha}/status`,
  ], { env: ghEnv, secrets });
  for (const st of statusPayload?.statuses || []) {
    const state = String(st.state || '').toLowerCase();
    if (state === 'pending') {
      pendingChecks += 1;
    } else if (state === 'failure' || state === 'error') {
      failingChecks += 1;
    }
  }
  return { failingChecks, pendingChecks };
}

function hasChangesRequestedReview(repoSlug, prNumber, ghEnv, secrets) {
  const reviews = runGhPaginatedArray(`repos/${repoSlug}/pulls/${prNumber}/reviews?per_page=100`, {
    env: ghEnv,
    secrets,
  });
  const latestByUser = new Map();
  for (const review of reviews) {
    const state = String(review?.state || '').toUpperCase();
    if (state === 'COMMENTED' || state === 'PENDING') {
      continue;
    }
    const login = review?.user?.login;
    if (!login) {
      continue;
    }
    latestByUser.set(login, state);
  }
  return [...latestByUser.values()].includes('CHANGES_REQUESTED');
}

function ensureAttentionLabels(repoSlug, ghEnv, secrets) {
  const labels = [
    ['lts-backport', '1d76db', 'LTS branch backport automation'],
    ['needs-attention', 'd93f0b', 'Requires maintainer attention'],
  ];
  for (const [name, color, description] of labels) {
    runCmd(
      'gh',
      ['label', 'create', name, '--repo', repoSlug, '--color', color, '--description', description, '--force'],
      { env: ghEnv, secrets },
    );
  }
}

function createOrUpdateAttentionIssue({ repoSlug, title, body, searchText, ghEnv, secrets, dryRun }) {
  if (dryRun) {
    console.log(`[dry-run] Would open/update issue: ${title}`);
    return;
  }
  ensureAttentionLabels(repoSlug, ghEnv, secrets);
  const existing = runGhJson(
    ['issue', 'list', '--repo', repoSlug, '--state', 'open', '--search', searchText, '--json', 'number'],
    { env: ghEnv, secrets },
  );
  if (Array.isArray(existing) && existing.length > 0 && existing[0]?.number) {
    const num = String(existing[0].number);
    const commentRes = runCmd('gh', ['issue', 'comment', num, '--repo', repoSlug, '--body', body], {
      env: ghEnv,
      secrets,
    });
    if (!commentRes.ok) {
      console.warn(`Warning: could not comment on issue #${num}: ${redactSecrets(formatCommandOutput(commentRes, 300), secrets)}`);
    } else {
      console.log(`Updated existing attention issue #${num}: ${title}`);
    }
    return;
  }
  const createRes = runCmd(
    'gh',
    ['issue', 'create', '--repo', repoSlug, '--title', title, '--body', body, '--label', 'lts-backport', '--label', 'needs-attention'],
    { env: ghEnv, secrets },
  );
  if (!createRes.ok) {
    console.warn(`Warning: could not create attention issue "${title}": ${redactSecrets(formatCommandOutput(createRes, 300), secrets)}`);
  } else {
    console.log(`Created attention issue: ${title}`);
  }
}

function reconcileOpenBackportPrs({
  repoRoot,
  repoSlug,
  config,
  existingTags,
  ghEnv,
  secrets,
  dryRun,
  maxRerunAttempts,
}) {
  const v9Cfg = config.v9Backport || {};
  const targetBranch = v9Cfg.targetBranch || 'v8';
  const targetMajor = Number(config.targets?.[targetBranch]?.major ?? 8);
  const autoMergeCleanPrs = v9Cfg.autoMergeCleanPrs === true;
  const skipCommits = new Set((v9Cfg.skipCommits || []).map((sha) => String(sha).toLowerCase()));

  const targetPkg = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, 'package.json');
  const targetVersion = targetPkg?.version;
  const initialTargetSha = runGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).stdout.trim();
  if (!targetVersion || !initialTargetSha) {
    throw new Error(`Could not read package.json or SHA for origin/${targetBranch}`);
  }

  const rawPrs = runGhPaginatedArray(
    `repos/${repoSlug}/pulls?state=open&base=${encodeURIComponent(targetBranch)}&sort=created&direction=asc&per_page=100`,
    { env: ghEnv, secrets },
  );
  const candidatePrs = rawPrs.filter(
    (pr) =>
      pr &&
      pr.draft === false &&
      pr.head?.repo?.full_name?.toLowerCase() === repoSlug.toLowerCase() &&
      MANAGED_BACKPORT_HEAD_RE.test(String(pr.head?.ref || '')),
  );
  if (candidatePrs.length === 0) {
    console.log(`No open managed non-draft backport PRs targeting ${targetBranch}.`);
    return { merged: null, rerunIds: [] };
  }

  let merged = null;
  const rerunIds = [];

  for (const summaryPr of candidatePrs) {
    const prNumber = summaryPr.number;
    const detail = runGhJson(['api', `repos/${repoSlug}/pulls/${prNumber}`], { env: ghEnv, secrets });
    const headRefOid = detail.head?.sha || '';
    const headRefName = detail.head?.ref || '';

    const commits = runGhPaginatedArray(`repos/${repoSlug}/pulls/${prNumber}/commits?per_page=100`, {
      env: ghEnv,
      secrets,
    });
    const files = runGhPaginatedArray(`repos/${repoSlug}/pulls/${prNumber}/files?per_page=100`, {
      env: ghEnv,
      secrets,
    });
    const singleCommit = commits.length === 1 ? commits[0] : null;
    let headVersion = '';
    if (singleCommit) {
      try {
        const pkgRes = runGhJson(
          ['api', `repos/${repoSlug}/contents/package.json?ref=${headRefOid}`],
          { env: ghEnv, secrets },
        );
        if (pkgRes?.content) {
          headVersion = JSON.parse(Buffer.from(pkgRes.content, 'base64').toString('utf8')).version || '';
        }
      } catch {
        headVersion = '';
      }
    }

    const sourceSha = parseBackportedFromTrailer(singleCommit?.commit?.message);
    const isSourceAncestorOfMain = sourceSha
      ? runGit(['merge-base', '--is-ancestor', sourceSha, 'origin/main'], { cwd: repoRoot }).ok
      : false;
    const hasChangesRequested = hasChangesRequestedReview(repoSlug, prNumber, ghEnv, secrets);

    const testRunsPayload = runGhJson(
      ['api', `repos/${repoSlug}/actions/workflows/test.yml/runs?head_sha=${headRefOid}&per_page=20`],
      { env: ghEnv, secrets },
    );
    const latestCiRun = pickLatestRun(
      (testRunsPayload?.workflow_runs || []).filter((r) => r.head_sha === headRefOid),
    );
    let failedJobs = [];
    if (latestCiRun && FAILED_RUN_CONCLUSIONS.has(String(latestCiRun.conclusion || '').toLowerCase())) {
      failedJobs = summarizeRunJobs(repoSlug, latestCiRun.id, ghEnv, secrets);
    }
    const { failingChecks, pendingChecks } = countChecksOnCommit(repoSlug, headRefOid, ghEnv, secrets);

    const decision = evaluateBackportPrForReconcile(
      {
        number: prNumber,
        baseRefName: detail.base?.ref,
        headRefName,
        headRefOid,
        isDraft: Boolean(detail.draft),
        isCrossRepository: detail.head?.repo?.full_name?.toLowerCase() !== repoSlug.toLowerCase(),
        mergeable: detail.mergeable === true ? 'MERGEABLE' : detail.mergeable === false ? 'CONFLICTING' : 'UNKNOWN',
        mergeStateStatus: String(detail.mergeable_state || '').toUpperCase(),
        commitCount: commits.length,
        commit: singleCommit
          ? {
              sha: singleCommit.sha || '',
              parentCount: Array.isArray(singleCommit.parents) ? singleCommit.parents.length : 0,
              message: singleCommit.commit?.message || '',
              authorLogin: singleCommit.author?.login || '',
              authorName: singleCommit.commit?.author?.name || '',
              authorEmail: singleCommit.commit?.author?.email || '',
              committerLogin: singleCommit.committer?.login || '',
              committerName: singleCommit.commit?.committer?.name || '',
              committerEmail: singleCommit.commit?.committer?.email || '',
            }
          : null,
        changedFiles: files.map((f) => f.filename),
        headVersion,
        hasChangesRequested,
      },
      {
        targetBranch,
        targetMajor,
        targetVersion,
        existingTags,
        skipCommits,
        protectedPaths: PROTECTED_PATHS,
        autoMergeCleanPrs,
        maxRerunAttempts,
        isSourceAncestorOfMain,
        latestCiRun,
        failedJobs,
        failingChecks,
        pendingChecks,
      },
    );

    if (decision.action === 'merge') {
      if (merged) {
        console.log(`Skipping auto-merge of PR #${prNumber} (${headRefName}): already merged PR #${merged} in this run.`);
        continue;
      }
      const liveTargetRes = runGhJson(['api', `repos/${repoSlug}/git/ref/heads/${targetBranch}`], {
        env: ghEnv,
        secrets,
      });
      const liveTargetSha = liveTargetRes?.object?.sha || '';
      if (liveTargetSha !== initialTargetSha) {
        console.log(
          `Skipping auto-merge of PR #${prNumber} (${headRefName}): origin/${targetBranch} advanced (${initialTargetSha.slice(0, 8)} -> ${liveTargetSha.slice(0, 8)}).`,
        );
        continue;
      }
      if (dryRun) {
        console.log(
          `[dry-run] Would auto-merge clean backport PR #${prNumber} (${headRefName}, ${headVersion}) at ${headRefOid.slice(0, 8)} onto ${targetBranch}.`,
        );
        merged = String(prNumber);
        continue;
      }
      const mergeRes = runCmd(
        'gh',
        ['pr', 'merge', String(prNumber), '--repo', repoSlug, '--merge', '--match-head-commit', headRefOid, '--delete-branch'],
        { env: ghEnv, secrets },
      );
      if (!mergeRes.ok) {
        console.warn(
          `Could not auto-merge PR #${prNumber} (${headRefName}): ${redactSecrets(formatCommandOutput(mergeRes, 400), secrets)}`,
        );
        continue;
      }
      console.log(`Auto-merged clean backport PR #${prNumber} (${headRefName}, ${headVersion}) onto ${targetBranch}.`);
      merged = String(prNumber);
      continue;
    }

    if (decision.action === 'rerun-failed') {
      if (dryRun) {
        console.log(
          `[dry-run] Would rerun failed CI jobs for backport PR #${prNumber} (${headRefName}, run ${decision.runId}, attempt ${decision.runAttempt}).`,
        );
        rerunIds.push(decision.runId);
        continue;
      }
      const rerunRes = runCmd('gh', ['run', 'rerun', decision.runId, '--repo', repoSlug, '--failed'], {
        env: ghEnv,
        secrets,
      });
      if (!rerunRes.ok) {
        console.warn(
          `Could not rerun failed CI run ${decision.runId} for PR #${prNumber}: ${redactSecrets(formatCommandOutput(rerunRes, 400), secrets)}`,
        );
      } else {
        console.log(`Triggered --failed rerun for backport PR #${prNumber} CI run ${decision.runId}.`);
        rerunIds.push(decision.runId);
      }
      continue;
    }

    console.log(`Backport PR #${prNumber} (${headRefName}): ${decision.action} (${decision.reason}).`);
  }

  return { merged, rerunIds };
}

export async function reconcileLtsReleases(options = {}) {
  const repoRoot = options.repoRoot || REPO_ROOT;
  const env = options.env || process.env;
  const dryRun = options.dryRun ?? env.DRY_RUN === 'true';
  const branchFilter = String(options.branchFilter ?? (env.TARGET_BRANCH_FILTER || 'all')).trim() || 'all';
  if (!SAFE_BRANCH_FILTER_VALUES.has(branchFilter)) {
    throw new Error(`Invalid TARGET_BRANCH_FILTER "${branchFilter}"`);
  }
  const ghToken = options.ghToken ?? (env.GH_TOKEN || env.GITHUB_TOKEN || '');
  const secrets = ghToken ? [ghToken] : [];
  const ghEnv = { ...env, ...(ghToken ? { GH_TOKEN: ghToken } : {}) };
  const configPath = options.configPath || resolveConfigPath(SCRIPT_DIR);
  const config = loadConfig(configPath);
  const repoSlug = options.repoSlug || resolveRepoSlug(repoRoot, env);
  if (!repoSlug) {
    throw new Error('Could not resolve GitHub repository slug');
  }

  const reconcileCfg = config.reconcile || {};
  const maxRerunAttempts = Number(reconcileCfg.maxRerunAttempts ?? DEFAULT_MAX_RERUN_ATTEMPTS);
  const publishGraceMs = Number(reconcileCfg.publishGraceMinutes ?? 30) * 60 * 1000;
  const recentCommitGraceMs = Number(reconcileCfg.recentCommitGraceSeconds ?? 120) * 1000;
  const nowMs = options.nowMs ?? Date.now();

  const rootPkg = readJsonFromGitRef(repoRoot, 'origin/main', 'package.json');
  const pkgName = rootPkg?.name || '@capgo/capacitor-updater';
  const existingTags = listExistingTags(repoRoot);

  // Phase 1: Reconcile open automated v9 -> v8 backport PRs
  let mergedPrOntoV8 = null;
  if (branchFilter === 'all' || branchFilter === 'v8') {
    const prOutcome = reconcileOpenBackportPrs({
      repoRoot,
      repoSlug,
      config,
      existingTags,
      ghEnv,
      secrets,
      dryRun,
      maxRerunAttempts,
    });
    if (prOutcome.merged && !dryRun) {
      mergedPrOntoV8 = prOutcome.merged;
      console.log(`Merged PR #${prOutcome.merged} onto v8; continuing to remaining LTS branches.`);
    }
  }

  // Phase 2: Reconcile LTS branch tags and npm dist-tags
  const npmMeta = await (options.fetchNpmMetadata || fetchNpmPackageMetadata)(pkgName);
  const orderedBranches = ['v8', 'v7', 'v6', 'v5'].filter(
    (b) => config.targets?.[b] && (branchFilter === 'all' || branchFilter === b),
  );

  const results = [];
  for (const branch of orderedBranches) {
    if (mergedPrOntoV8 && branch === 'v8') {
      console.log(`v8: skipping Phase 2 (just merged PR #${mergedPrOntoV8}; awaiting push-triggered Bump version).`);
      continue;
    }
    const targetCfg = config.targets[branch];
    const npmTag = targetCfg.npmTag;
    const headShaRes = runGit(['rev-parse', `origin/${branch}`], { cwd: repoRoot });
    if (!headShaRes.ok) {
      throw new Error(`Could not resolve origin/${branch} SHA`);
    }
    const headSha = headShaRes.stdout.trim();
    const headCommittedAtMs = getCommitTimestampMs(repoRoot, `origin/${branch}`);
    const branchPkg = readJsonFromGitRef(repoRoot, `origin/${branch}`, 'package.json');
    const version = branchPkg?.version || '';
    const tagExists = Boolean(version && existingTags.has(version));
    const tagCreatedAtMs = tagExists ? getTagCreatedAtMs(repoRoot, version) : 0;

    let bumpRuns = [];
    let publishRuns = [];
    if (!tagExists) {
      const payload = runGhJson(
        ['api', `repos/${repoSlug}/actions/workflows/bump_version.yml/runs?branch=${encodeURIComponent(branch)}&per_page=20`],
        { env: ghEnv, secrets },
      );
      bumpRuns = (payload?.workflow_runs || []).filter((r) => r.head_sha === headSha);
      for (const run of bumpRuns) {
        if (FAILED_RUN_CONCLUSIONS.has(String(run.conclusion || '').toLowerCase())) {
          run.failedJobs = summarizeRunJobs(repoSlug, run.id, ghEnv, secrets);
        }
      }
    } else {
      const published = Object.prototype.hasOwnProperty.call(npmMeta.versions || {}, version);
      const distTagVersion = npmMeta.distTags?.[npmTag] || '';
      const distTagCurrent = Boolean(
        distTagVersion && parseVersionTriple(distTagVersion) && compareSemver(distTagVersion, version) >= 0,
      );
      if (!published || !distTagCurrent) {
        const payload = runGhJson(
          ['api', `repos/${repoSlug}/actions/workflows/build.yml/runs?branch=${encodeURIComponent(version)}&per_page=20`],
          { env: ghEnv, secrets },
        );
        publishRuns = payload?.workflow_runs || [];
      }
    }

    const decision = evaluateBranchReleaseState(
      {
        branch,
        npmTag,
        headSha,
        headCommittedAtMs,
        version,
        tagExists,
        tagCreatedAtMs,
        npmVersions: npmMeta.versions,
        npmDistTags: npmMeta.distTags,
        bumpRuns,
        publishRuns,
      },
      { nowMs, maxRerunAttempts, publishGraceMs, recentCommitGraceMs },
    );
    results.push(decision);

    if (decision.action === 'ok' || decision.action === 'wait') {
      console.log(`${branch} (${version}, ${npmTag}): ${decision.action} (${decision.reason}).`);
      continue;
    }

    if (decision.action === 'rerun-failed-bump' || decision.action === 'rerun-failed-publish') {
      const kind = decision.action === 'rerun-failed-bump' ? 'Bump version' : 'Build and publish';
      if (dryRun) {
        console.log(
          `[dry-run] Would rerun failed ${kind} run ${decision.runId} (attempt ${decision.runAttempt}) for ${branch} (${version}).`,
        );
        continue;
      }
      const rerunRes = runCmd('gh', ['run', 'rerun', decision.runId, '--repo', repoSlug, '--failed'], {
        env: ghEnv,
        secrets,
      });
      if (!rerunRes.ok) {
        throw new Error(
          `Failed to rerun ${kind} run ${decision.runId} for ${branch}: ${redactSecrets(formatCommandOutput(rerunRes, 500), secrets)}`,
        );
      }
      console.log(`Triggered --failed rerun for ${branch} (${version}) ${kind} run ${decision.runId}.`);
      continue;
    }

    if (decision.action === 'dispatch-bump') {
      if (dryRun) {
        console.log(`[dry-run] Would dispatch bump_version.yml on ${branch} (${version}, ${headSha.slice(0, 8)}).`);
        continue;
      }
      const dispatchRes = runCmd(
        'gh',
        ['workflow', 'run', 'bump_version.yml', '--repo', repoSlug, '--ref', branch],
        { env: ghEnv, secrets },
      );
      if (!dispatchRes.ok) {
        throw new Error(
          `Failed to dispatch bump_version.yml on ${branch}: ${redactSecrets(formatCommandOutput(dispatchRes, 500), secrets)}`,
        );
      }
      console.log(`Dispatched bump_version.yml on ${branch} (${version}, ${headSha.slice(0, 8)}).`);
      continue;
    }

    if (decision.action === 'open-issue') {
      const title = `⚠️ LTS release ${branch} (${version}) needs attention: ${decision.reason}`;
      const body = [
        `Automated LTS release reconciliation detected an issue for \`${branch}\` version \`${version}\` (\`${headSha.slice(0, 10)}\`, npm dist-tag \`${npmTag}\`).`,
        '',
        `- Reason: \`${decision.reason}\``,
        decision.runId ? `- Related workflow run: https://github.com/${repoSlug}/actions/runs/${decision.runId}` : '',
        `- Current npm \`${npmTag}\`: \`${npmMeta.distTags?.[npmTag] || 'missing'}\``,
        '',
        'Reconciliation stopped automatically retrying to avoid masking a non-transient failure.',
      ]
        .filter(Boolean)
        .join('\n');
      createOrUpdateAttentionIssue({
        repoSlug,
        title,
        body,
        searchText: `LTS release ${branch} (${version}) needs attention in:title`,
        ghEnv,
        secrets,
        dryRun,
      });
    }
  }

  return results;
}

function parseCliArgs(argv) {
  let dryRun = null;
  let branchFilter = null;
  let selfTest = false;
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--self-test') {
      selfTest = true;
    } else if (arg === '--dry-run') {
      dryRun = true;
    } else if (arg === '--branch') {
      const val = argv[i + 1];
      if (!val) {
        throw new Error('--branch requires a value (all|v5|v6|v7|v8)');
      }
      branchFilter = val;
      i += 1;
    } else if (arg.startsWith('--branch=')) {
      branchFilter = arg.slice('--branch='.length);
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return { dryRun, branchFilter, selfTest };
}

function runSelfTest() {
  // 1. compareSemver
  assert.equal(compareSemver('8.54.12', '8.54.11'), 1);
  assert.equal(compareSemver('8.54.11', '8.54.11'), 0);
  assert.equal(compareSemver('7.54.14', '7.54.19'), -1);
  assert.throws(() => compareSemver('invalid', '8.0.0'));

  // 2. isTransientFlakeFailure
  assert.equal(isTransientFlakeFailure([]), false);
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / iOS example app Maestro edge case / edge-network-drop', steps: [{ name: 'Run edge case Maestro flows', conclusion: 'failure' }, { name: 'Upload edge case Maestro artifacts', conclusion: 'failure' }] },
      { name: 'test / iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }] },
    ]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'iOS example app Maestro smoke / manual-zip-config-guards', steps: [{ name: 'Run Maestro smoke tests', conclusion: 'failure' }] },
    ]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / iOS example app Maestro live update / always', steps: [] },
    ]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'Bump version and create tag', steps: [{ name: 'Tag existing version on LTS branches', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / build_android', steps: [{ name: 'Build and test Android plugin', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / test_ios / core-a', steps: [{ name: 'Run iOS tests', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / maestro_android / deferred', steps: [{ name: 'Run Maestro', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Install dependencies', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / unknown-new-check', steps: [{ name: 'Check something', conclusion: 'failure' }] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }] },
      { name: 'test / check:wiring / ubuntu-latest', steps: [{ name: 'Check wiring', conclusion: 'failure' }] },
    ]),
    false,
  );

  // 3. evaluateBackportPrForReconcile
  const srcSha = '1234567890abcdef1234567890abcdef12345678';
  const basePr = {
    number: 1200,
    baseRefName: 'v8',
    headRefName: 'backport/v9-to-v8-12345678',
    headRefOid: 'a'.repeat(40),
    isDraft: false,
    isCrossRepository: false,
    mergeable: 'MERGEABLE',
    mergeStateStatus: 'CLEAN',
    commitCount: 1,
    commit: {
      sha: 'a'.repeat(40),
      parentCount: 1,
      message: `chore(backport): fix(android): test (v8)\n\nBackported-from: ${srcSha}\nBackport-method: cherry-pick`,
      authorLogin: '',
      authorName: BOT_NAME,
      authorEmail: BOT_EMAIL,
      committerLogin: '',
      committerName: BOT_NAME,
      committerEmail: BOT_EMAIL,
    },
    changedFiles: ['android/consumer-rules.pro', 'package.json'],
    headVersion: '8.54.13',
    hasChangesRequested: false,
  };
  const baseCtx = {
    targetBranch: 'v8',
    targetMajor: 8,
    targetVersion: '8.54.12',
    existingTags: new Set(['8.54.11']),
    skipCommits: new Set(),
    protectedPaths: PROTECTED_PATHS,
    autoMergeCleanPrs: true,
    maxRerunAttempts: 4,
    isSourceAncestorOfMain: true,
    latestCiRun: { id: 555, status: 'completed', conclusion: 'success', run_attempt: 1 },
    failedJobs: [],
    failingChecks: 0,
    pendingChecks: 0,
  };

  assert.equal(evaluateBackportPrForReconcile(basePr, baseCtx).action, 'merge');
  assert.equal(evaluateBackportPrForReconcile({ ...basePr, isDraft: true }, baseCtx).reason, 'draft-pr');
  assert.equal(evaluateBackportPrForReconcile({ ...basePr, commitCount: 2 }, baseCtx).reason, 'not-single-commit');
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, commit: { ...basePr.commit, parentCount: 2 } },
      baseCtx,
    ).reason,
    'not-single-parent',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, commit: { ...basePr.commit, sha: 'c'.repeat(40) } },
      baseCtx,
    ).reason,
    'commit-sha-mismatch',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, commit: { ...basePr.commit, authorName: 'Human', authorEmail: 'human@example.com' } },
      baseCtx,
    ).reason,
    'not-bot-authored',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, changedFiles: ['.github/workflows/test.yml'] },
      baseCtx,
    ).action,
    'skip',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, changedFiles: ['BACKPORT_CONFLICT.md'] },
      baseCtx,
    ).reason,
    'conflict-marker-present',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, headVersion: '8.54.12' }, baseCtx).reason,
    'stale-head-version',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, headVersion: '8.54.13' }, { ...baseCtx, existingTags: new Set(['8.54.13']) }).reason,
    'version-already-tagged',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, hasChangesRequested: true }, baseCtx).reason,
    'changes-requested',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headRefName: 'backport/v9-to-v8-12345678-conflict' },
      baseCtx,
    ).reason,
    'unmanaged-head-branch',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, { ...baseCtx, failingChecks: 1 }).reason,
    'checks-failing',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, { ...baseCtx, pendingChecks: 1 }).action,
    'wait',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, { ...baseCtx, autoMergeCleanPrs: false }).reason,
    'auto-merge-disabled',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 2 },
      failedJobs: [{ name: 'iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }] }],
    }).action,
    'rerun-failed',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 4 },
      failedJobs: [{ name: 'iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }] }],
    }).reason,
    'ci-rerun-limit-reached',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 1 },
      failedJobs: [{ name: 'build_android', steps: [{ name: 'Build and test Android plugin', conclusion: 'failure' }] }],
    }).reason,
    'ci-non-transient-failure',
  );

  // 4. evaluateBranchReleaseState
  const now = 1_800_000_000_000;
  const branchCtx = { nowMs: now, maxRerunAttempts: 4, publishGraceMs: 30 * 60_000, recentCommitGraceMs: 120_000 };
  const headSha = 'b'.repeat(40);

  // Missing tag: in progress -> wait
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v8', npmTag: 'lts-v8', headSha, headCommittedAtMs: now - 300_000, version: '8.54.12', tagExists: false, bumpRuns: [{ id: 1, headSha, status: 'in_progress', conclusion: '' }] },
      branchCtx,
    ).action,
    'wait',
  );
  // Missing tag: failed transient -> rerun
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '8.54.12',
        tagExists: false,
        bumpRuns: [
          {
            id: 2,
            headSha,
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            failedJobs: [{ name: 'test / iOS example app Maestro smoke / manual-zip', steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }] }],
          },
        ],
      },
      branchCtx,
    ).action,
    'rerun-failed-bump',
  );
  // Missing tag: failed deterministic -> open-issue
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '8.54.12',
        tagExists: false,
        bumpRuns: [
          {
            id: 3,
            headSha,
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            failedJobs: [{ name: 'Bump version and create tag', steps: [{ name: 'Tag existing version on LTS branches', conclusion: 'failure' }] }],
          },
        ],
      },
      branchCtx,
    ).action,
    'open-issue',
  );
  // Missing tag: no run, inside recent-commit grace -> wait
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v7', npmTag: 'lts-v7', headSha, headCommittedAtMs: now - 30_000, version: '7.54.19', tagExists: false, bumpRuns: [] },
      branchCtx,
    ).reason,
    'recent-commit-grace',
  );
  // Missing tag: no run, past grace -> dispatch-bump
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v7', npmTag: 'lts-v7', headSha, headCommittedAtMs: now - 300_000, version: '7.54.19', tagExists: false, bumpRuns: [] },
      branchCtx,
    ).action,
    'dispatch-bump',
  );
  // Missing tag: bump succeeded yet tag still missing -> open-issue
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v7', npmTag: 'lts-v7', headSha, headCommittedAtMs: now - 300_000, version: '7.54.19', tagExists: false, bumpRuns: [{ id: 4, headSha, status: 'completed', conclusion: 'success' }] },
      branchCtx,
    ).reason,
    'tag-missing-after-bump',
  );
  // Tag exists & published & dist-tag current -> ok
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v5', npmTag: 'lts-v5', headSha, version: '5.54.19', tagExists: true, npmVersions: { '5.54.19': {} }, npmDistTags: { 'lts-v5': '5.54.19' } },
      branchCtx,
    ).action,
    'ok',
  );
  // Tag exists, unpublished, publish run in progress -> wait
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v5', npmTag: 'lts-v5', headSha, version: '5.54.19', tagExists: true, npmVersions: {}, npmDistTags: { 'lts-v5': '5.54.18' }, publishRuns: [{ id: 10, head_branch: '5.54.19', status: 'in_progress' }] },
      branchCtx,
    ).reason,
    'publish-in-progress',
  );
  // Tag exists, unpublished, publish run failed -> rerun
  assert.equal(
    evaluateBranchReleaseState(
      { branch: 'v5', npmTag: 'lts-v5', headSha, version: '5.54.19', tagExists: true, npmVersions: {}, npmDistTags: { 'lts-v5': '5.54.18' }, publishRuns: [{ id: 11, head_branch: '5.54.19', status: 'completed', conclusion: 'failure', run_attempt: 1 }] },
      branchCtx,
    ).action,
    'rerun-failed-publish',
  );
  // Tag exists, unpublished, publish run succeeded inside grace window -> wait
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        npmVersions: {},
        npmDistTags: { 'lts-v5': '5.54.18' },
        publishRuns: [{ id: 12, head_branch: '5.54.19', status: 'completed', conclusion: 'success', updated_at: new Date(now - 5 * 60_000).toISOString() }],
      },
      branchCtx,
    ).reason,
    'awaiting-npm-stage-approval',
  );
  // Tag exists, unpublished, publish run succeeded past grace window -> open-issue
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        npmVersions: {},
        npmDistTags: { 'lts-v5': '5.54.18' },
        publishRuns: [{ id: 13, head_branch: '5.54.19', status: 'completed', conclusion: 'success', updated_at: new Date(now - 45 * 60_000).toISOString() }],
      },
      branchCtx,
    ).reason,
    'npm-unpublished',
  );

  console.log('reconcile-lts-publish self-test passed');
}

const isDirectRun =
  process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;

if (isDirectRun) {
  const args = parseCliArgs(process.argv.slice(2));
  if (args.selfTest) {
    runSelfTest();
    process.exit(0);
  }
  await reconcileLtsReleases({
    dryRun: args.dryRun ?? undefined,
    branchFilter: args.branchFilter ?? undefined,
  });
}
