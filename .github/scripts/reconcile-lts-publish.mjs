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
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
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

const ATTENTION_COMMENT_MARKER = '<!-- lts-reconcile-comment -->';
const ATTENTION_STATE_MARKER_RE = /<!-- lts-reconcile-state:([^\n]+) -->/;
const FULL_SHA_RE = /^[0-9a-f]{40}$/i;
const SEMVER_RE = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

const STAGE_PUBLISH_STEP_RE = /^Stage publish to npm$/;

const DETERMINISTIC_PUBLISH_STEP_PATTERNS = [
  /^Pick npm dist-tag$/,
  /^Require release tag to match package version$/,
  /^Check plugin wiring$/,
  /^Build$/,
];

const TRANSIENT_PUBLISH_STEP_PATTERNS = [
  /^Set up job$/,
  /^Check out$/,
  /^Run oven-sh\/setup-bun@/,
  /^Setup Bun$/,
  /^Install dependencies$/,
  /^Setup Node\.js for npm publish$/,
  /^Install npm CLI for staged publishing$/,
  /^Create GitHub release$/,
  /^Complete job$/,
];

const SAFE_BRANCH_FILTER_VALUES = new Set(['all', 'v5', 'v6', 'v7', 'v8']);

export function parseBooleanFlag(value, defaultValue = true) {
  if (value === undefined || value === null || value === '') {
    return defaultValue;
  }
  if (typeof value === 'boolean') {
    return value;
  }
  const normalized = String(value).trim().toLowerCase();
  if (normalized === 'true') {
    return true;
  }
  if (normalized === 'false') {
    return false;
  }
  throw new Error(`Invalid boolean flag value: "${value}"`);
}

export function shouldReconcileV9BackportPrs(branchFilter, runV9Backport = true) {
  return Boolean(runV9Backport) && (branchFilter === 'all' || branchFilter === 'v8');
}

export function parseMajorFromBranch(branch) {
  const match = String(branch || '')
    .trim()
    .match(/^v(\d+)$/);
  return match ? Number(match[1]) : null;
}

export function isVersionMatchingMajor(version, expectedMajor) {
  const parsed = parseVersionTriple(version);
  if (!parsed) {
    return false;
  }
  if (expectedMajor === undefined || expectedMajor === null || expectedMajor === '') {
    return true;
  }
  const majorNum = Number(expectedMajor);
  return Number.isInteger(majorNum) && parsed[0] === majorNum;
}

export function isDistTagSatisfyingVersion({ distTagVersion, version, expectedMajor }) {
  if (!isVersionMatchingMajor(version, expectedMajor)) {
    return false;
  }
  if (!isVersionMatchingMajor(distTagVersion, expectedMajor)) {
    return false;
  }
  return compareSemver(distTagVersion, version) >= 0;
}

export function collectTouchedPaths(files) {
  if (!Array.isArray(files)) {
    return [];
  }
  const paths = [];
  for (const file of files) {
    if (typeof file === 'string') {
      if (file) {
        paths.push(file);
      }
      continue;
    }
    if (file && typeof file === 'object') {
      if (file.filename) {
        paths.push(String(file.filename));
      }
      if (file.previous_filename) {
        paths.push(String(file.previous_filename));
      }
    }
  }
  return paths;
}

export function selectPrCiRun(workflowRuns, { prNumber, headSha, headRefName, baseRefName, repoSlug }) {
  if (!Array.isArray(workflowRuns) || workflowRuns.length === 0) {
    return null;
  }
  const expectedRepo = String(repoSlug || '').toLowerCase();
  const expectedPrNumber = Number(prNumber);
  const matching = workflowRuns.filter((run) => {
    if (!run || String(run.event || '').toLowerCase() !== 'pull_request') {
      return false;
    }
    if (run.head_sha !== headSha || run.head_branch !== headRefName) {
      return false;
    }
    const runRepo = run.head_repository?.full_name ? String(run.head_repository.full_name).toLowerCase() : '';
    if (expectedRepo && runRepo && runRepo !== expectedRepo) {
      return false;
    }
    return (
      Array.isArray(run.pull_requests) &&
      run.pull_requests.some(
        (pr) =>
          Number(pr?.number) === expectedPrNumber && pr?.head?.ref === headRefName && pr?.base?.ref === baseRefName,
      )
    );
  });
  return pickLatestRun(matching);
}

function statusSeverity(state) {
  const normalized = String(state || '').toLowerCase();
  if (normalized === 'failure' || normalized === 'error') {
    return 3;
  }
  if (normalized === 'pending') {
    return 2;
  }
  if (normalized === 'success') {
    return 1;
  }
  return 0;
}

export function tallyCommitStatuses(statusPages) {
  const pages = Array.isArray(statusPages) ? statusPages : [];
  const allStatuses = pages.flatMap((page) => (Array.isArray(page?.statuses) ? page.statuses : []));
  const latestByContext = new Map();
  for (const st of allStatuses) {
    if (!st || typeof st !== 'object') {
      continue;
    }
    const key = String(st.context || `__unnamed_${latestByContext.size}`);
    const existing = latestByContext.get(key);
    if (!existing) {
      latestByContext.set(key, st);
      continue;
    }
    const existingMs = Date.parse(existing.updated_at || existing.created_at || '') || 0;
    const candidateMs = Date.parse(st.updated_at || st.created_at || '') || 0;
    if (candidateMs > existingMs) {
      latestByContext.set(key, st);
      continue;
    }
    if (candidateMs < existingMs) {
      continue;
    }
    const existingId = Number(existing.id || 0);
    const candidateId = Number(st.id || 0);
    if (
      Number.isFinite(existingId) &&
      Number.isFinite(candidateId) &&
      existingId > 0 &&
      candidateId > 0 &&
      existingId !== candidateId
    ) {
      if (candidateId > existingId) {
        latestByContext.set(key, st);
      }
      continue;
    }
    if (statusSeverity(st.state) > statusSeverity(existing.state)) {
      latestByContext.set(key, st);
    }
  }
  let failingChecks = 0;
  let pendingChecks = 0;
  for (const st of latestByContext.values()) {
    const state = String(st.state || '').toLowerCase();
    if (state === 'pending') {
      pendingChecks += 1;
    } else if (state === 'failure' || state === 'error') {
      failingChecks += 1;
    }
  }
  return { failingChecks, pendingChecks };
}

export function buildAttentionIssueMarker(branch, version) {
  return `<!-- lts-reconcile-issue:${branch}:${version} -->`;
}

export function buildAttentionStateMarker({ branch, version, headSha, reason, runId, distTagValue }) {
  const payload = JSON.stringify({
    branch: String(branch || ''),
    version: String(version || ''),
    headSha: String(headSha || ''),
    reason: String(reason || ''),
    runId: String(runId || ''),
    distTag: String(distTagValue || ''),
  }).replaceAll('--', String.raw`\u002d\u002d`);
  return `<!-- lts-reconcile-state:${payload} -->`;
}

function extractAttentionStateMarker(text) {
  const match = String(text || '').match(ATTENTION_STATE_MARKER_RE);
  return match ? match[1].trim() : null;
}

function normalizeBodyForCompare(text) {
  return String(text || '')
    .replaceAll('\r\n', '\n')
    .trim();
}

export function shouldSkipAttentionComment({ issueBody = '', comments = [], nextBody = '' }) {
  const normalizedNext = normalizeBodyForCompare(nextBody);
  if (!normalizedNext) {
    return true;
  }
  let latestText = '';
  const list = Array.isArray(comments) ? comments : [];
  for (let i = list.length - 1; i >= 0; i -= 1) {
    const commentBody = normalizeBodyForCompare(list[i]?.body);
    if (commentBody.includes(ATTENTION_COMMENT_MARKER)) {
      latestText = commentBody;
      break;
    }
  }
  if (!latestText) {
    latestText = normalizeBodyForCompare(issueBody);
  }
  const latestState = extractAttentionStateMarker(latestText);
  const nextState = extractAttentionStateMarker(normalizedNext);
  if (latestState !== null && nextState !== null) {
    return latestState === nextState;
  }
  return latestText === normalizedNext;
}

export function isPublishedHeadVerified(publishedHeads, { headRefName, headRefOid, sourceSha, prNumber }) {
  if (!publishedHeads || typeof publishedHeads !== 'object') {
    return false;
  }
  const record = publishedHeads[headRefName];
  if (!record || typeof record !== 'object') {
    return false;
  }
  const recHeadSha = String(record.headSha || '').trim();
  const recSourceSha = String(record.sourceSha || '')
    .trim()
    .toLowerCase();
  if (!FULL_SHA_RE.test(recHeadSha) || recHeadSha !== headRefOid) {
    return false;
  }
  if (
    !FULL_SHA_RE.test(recSourceSha) ||
    recSourceSha !==
      String(sourceSha || '')
        .trim()
        .toLowerCase()
  ) {
    return false;
  }
  const recPrNumber = String(record.prNumber ?? '').trim();
  const expectedPrNumber = String(prNumber ?? '').trim();
  if (!/^\d+$/.test(recPrNumber) || !/^\d+$/.test(expectedPrNumber) || recPrNumber !== expectedPrNumber) {
    return false;
  }
  return true;
}

function isPlainObject(value) {
  return Boolean(value && typeof value === 'object' && !Array.isArray(value));
}

export function parseSemverInfo(value) {
  if (typeof value !== 'string') {
    return null;
  }
  const match = SEMVER_RE.exec(value);
  if (!match) {
    return null;
  }
  return {
    version: value,
    major: Number(match[1]),
    minor: Number(match[2]),
    patch: Number(match[3]),
    prerelease: match[4] || '',
    stable: Boolean(parseVersionTriple(value)),
  };
}

export function getVersionTagNames(version) {
  const normalized = String(version || '')
    .trim()
    .replace(/^v/, '');
  if (!normalized) {
    return [];
  }
  return [normalized, `v${normalized}`];
}

function hasUsableNpmVersionsMap(versions) {
  if (!isPlainObject(versions)) {
    return false;
  }
  const entries = Object.entries(versions);
  if (entries.length === 0) {
    return false;
  }
  return entries.every(([ver, info]) => Boolean(parseSemverInfo(ver)) && isPlainObject(info));
}

function hasUsableNpmDistTagsMap(distTags) {
  if (!isPlainObject(distTags)) {
    return false;
  }
  const entries = Object.entries(distTags);
  if (entries.length === 0) {
    return false;
  }
  return entries.every(([tag, ver]) => Boolean(tag) && typeof ver === 'string' && Boolean(parseSemverInfo(ver)));
}

export function inspectTargetNpmChannel({
  distTags,
  distTagVersion,
  hasChannel = false,
  npmTag = '',
  expectedMajor,
} = {}) {
  let present;
  let rawValue;
  if (distTags != null && isPlainObject(distTags) && npmTag) {
    present = Object.hasOwn(distTags, npmTag);
    rawValue = present ? distTags[npmTag] : undefined;
  } else {
    present = Boolean(hasChannel) || (distTagVersion != null && distTagVersion !== '');
    rawValue = distTagVersion;
  }
  if (!present) {
    return {
      present: false,
      valid: true,
      malformed: false,
      wrongMajor: false,
      notStable: false,
      version: '',
      reason: '',
    };
  }
  if (typeof rawValue !== 'string') {
    return {
      present: true,
      valid: false,
      malformed: true,
      wrongMajor: false,
      notStable: false,
      version: '',
      reason: 'npm-metadata-unavailable',
    };
  }
  const info = parseSemverInfo(rawValue);
  if (!info) {
    return {
      present: true,
      valid: false,
      malformed: true,
      wrongMajor: false,
      notStable: false,
      version: '',
      reason: 'npm-metadata-unavailable',
    };
  }
  const resolvedMajor = expectedMajor != null && expectedMajor !== '' ? Number(expectedMajor) : null;
  if (resolvedMajor != null && Number.isInteger(resolvedMajor) && info.major !== resolvedMajor) {
    return {
      present: true,
      valid: false,
      malformed: false,
      wrongMajor: true,
      notStable: false,
      version: info.version,
      reason: 'dist-tag-wrong-major',
    };
  }
  if (!info.stable) {
    return {
      present: true,
      valid: false,
      malformed: false,
      wrongMajor: false,
      notStable: true,
      version: info.version,
      reason: 'dist-tag-not-stable',
    };
  }
  return {
    present: true,
    valid: true,
    malformed: false,
    wrongMajor: false,
    notStable: false,
    version: info.version,
    reason: 'ok',
  };
}

export function isUsableNpmMetadata(meta) {
  return Boolean(
    isPlainObject(meta) && hasUsableNpmVersionsMap(meta.versions) && hasUsableNpmDistTagsMap(meta.distTags),
  );
}

export function normalizeNpmPackageMetadata(data, pkgName = '') {
  const label = pkgName ? ` for ${pkgName}` : '';
  if (!isPlainObject(data)) {
    throw new Error(`Malformed npm registry response${label}: expected JSON object`);
  }
  const versions = data.versions;
  const distTags = data['dist-tags'];
  if (!hasUsableNpmVersionsMap(versions)) {
    throw new Error(`Malformed npm registry response${label}: missing, empty, or invalid versions map`);
  }
  if (!hasUsableNpmDistTagsMap(distTags)) {
    throw new Error(`Malformed npm registry response${label}: missing, empty, or invalid dist-tags map`);
  }
  return { distTags, versions };
}

export function isCandidateVersionAllowedByNpm({
  headVersion,
  targetMajor,
  npmVersions,
  npmDistTagVersion,
  hasNpmDistTag = false,
}) {
  if (!hasUsableNpmVersionsMap(npmVersions)) {
    return { ok: false, reason: 'npm-metadata-unavailable' };
  }
  const channel = inspectTargetNpmChannel({
    distTagVersion: npmDistTagVersion,
    hasChannel: Boolean(hasNpmDistTag) || (npmDistTagVersion != null && npmDistTagVersion !== ''),
    expectedMajor: targetMajor,
  });
  if (channel.present && !channel.valid) {
    if (channel.malformed) {
      return { ok: false, reason: 'npm-metadata-unavailable' };
    }
    if (channel.wrongMajor) {
      return { ok: false, reason: 'npm-dist-tag-wrong-major' };
    }
    return { ok: false, reason: 'npm-dist-tag-not-stable' };
  }
  if (channel.present && channel.valid && compareSemver(headVersion, channel.version) <= 0) {
    return { ok: false, reason: 'version-not-above-npm-dist-tag' };
  }
  if (Object.hasOwn(npmVersions, headVersion)) {
    return { ok: false, reason: 'version-already-on-npm' };
  }
  const majorNum = Number(targetMajor);
  if (Number.isInteger(majorNum)) {
    for (const publishedVer of Object.keys(npmVersions)) {
      const parsed = parseVersionTriple(publishedVer);
      if (parsed && parsed[0] === majorNum && compareSemver(headVersion, publishedVer) <= 0) {
        return { ok: false, reason: 'version-not-above-npm-dist-tag' };
      }
    }
  }
  return { ok: true, reason: 'ok' };
}

export function findHighestTagForMajor(existingTags, targetMajor) {
  const majorNum = Number(targetMajor);
  if (!Number.isInteger(majorNum) || !existingTags) {
    return null;
  }
  let bestTag = null;
  let bestParsed = null;
  for (const rawTag of existingTags) {
    const normalized = String(rawTag || '')
      .trim()
      .replace(/^v/, '');
    const parsed = parseVersionTriple(normalized);
    if (!parsed || parsed[0] !== majorNum) {
      continue;
    }
    if (!bestParsed || compareVersionTriples(parsed, bestParsed) > 0) {
      bestParsed = parsed;
      bestTag = normalized;
    }
  }
  return bestTag;
}

export function computeTargetVersionFloor({ targetVersion, targetMajor, existingTags }) {
  if (!isVersionMatchingMajor(targetVersion, targetMajor)) {
    return null;
  }
  const highestTag = findHighestTagForMajor(existingTags, targetMajor);
  if (!highestTag) {
    return String(targetVersion).trim();
  }
  return compareSemver(highestTag, targetVersion) > 0 ? highestTag : String(targetVersion).trim();
}

function isUnknownStagePublishStep(step) {
  const stepName = String(step?.name || '').trim();
  const stepConclusion = String(step?.conclusion || '').toLowerCase();
  if (!STAGE_PUBLISH_STEP_RE.test(stepName) || !FAILED_RUN_CONCLUSIONS.has(stepConclusion)) {
    return false;
  }
  if (stepConclusion === 'failure' || stepConclusion === 'timed_out') {
    return true;
  }
  return Boolean(step?.started_at);
}

export function classifyPublishRunFailure(failedJobs, runConclusion) {
  const jobs = Array.isArray(failedJobs) ? failedJobs : [];
  const conclusion = String(runConclusion || '').toLowerCase();
  for (const job of jobs) {
    const steps = Array.isArray(job?.steps) ? job.steps : [];
    for (const step of steps) {
      const stepName = String(step?.name || '').trim();
      const stepConclusion = String(step?.conclusion || '').toLowerCase();
      if (STAGE_PUBLISH_STEP_RE.test(stepName) && stepConclusion === 'success') {
        return {
          retryable: false,
          mode: null,
          stageSucceeded: true,
          stageOutcomeUnknown: false,
          reason: 'post-stage-publish-failure',
        };
      }
    }
  }
  for (const job of jobs) {
    const steps = Array.isArray(job?.steps) ? job.steps : [];
    for (const step of steps) {
      if (isUnknownStagePublishStep(step)) {
        return {
          retryable: false,
          mode: null,
          stageSucceeded: false,
          stageOutcomeUnknown: true,
          reason: 'stage-publish-outcome-unknown',
        };
      }
    }
  }
  let sawFailureOrTimeout = false;
  for (const job of jobs) {
    const jobConclusion = String(job?.conclusion || '').toLowerCase();
    if (jobConclusion === 'failure' || jobConclusion === 'timed_out') {
      sawFailureOrTimeout = true;
    }
    const failingSteps = Array.isArray(job?.steps)
      ? job.steps.filter((step) => {
          const stepConclusion = String(step?.conclusion || '').toLowerCase();
          return stepConclusion === 'failure' || stepConclusion === 'timed_out';
        })
      : [];
    for (const step of failingSteps) {
      const stepName = String(step?.name || '').trim();
      sawFailureOrTimeout = true;
      if (DETERMINISTIC_PUBLISH_STEP_PATTERNS.some((re) => re.test(stepName))) {
        return {
          retryable: false,
          mode: null,
          stageSucceeded: false,
          stageOutcomeUnknown: false,
          reason: 'publish-deterministic-failure',
        };
      }
      if (!TRANSIENT_PUBLISH_STEP_PATTERNS.some((re) => re.test(stepName))) {
        return {
          retryable: false,
          mode: null,
          stageSucceeded: false,
          stageOutcomeUnknown: false,
          reason: 'publish-failed',
        };
      }
    }
  }
  if (sawFailureOrTimeout) {
    return {
      retryable: true,
      mode: 'failed',
      stageSucceeded: false,
      stageOutcomeUnknown: false,
      reason: 'transient-publish-failure',
    };
  }
  if (conclusion === 'cancelled') {
    return {
      retryable: true,
      mode: 'full',
      stageSucceeded: false,
      stageOutcomeUnknown: false,
      reason: 'publish-cancelled',
    };
  }
  return {
    retryable: false,
    mode: null,
    stageSucceeded: false,
    stageOutcomeUnknown: false,
    reason: 'publish-failed',
  };
}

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
    const jobConclusion = String(job?.conclusion || '').toLowerCase();
    const jobMatchesIosMaestro = TRANSIENT_JOB_NAME_RE.test(normalizedName);
    if (failingSteps.length > 0) {
      if (!failingSteps.every((step) => isTransientStepName(step?.name))) {
        return false;
      }
      continue;
    }
    if (jobConclusion === 'cancelled' && (!Array.isArray(job?.steps) || job.steps.length === 0)) {
      return false;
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
  return login === BOT_NAME && name === BOT_NAME && email === BOT_EMAIL;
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

export function findPriorStageSuccess(matchingPublishRuns) {
  let latestAtMs = 0;
  let latestRunId = '';
  for (const run of matchingPublishRuns || []) {
    if (!run) {
      continue;
    }
    const runAtMs = Date.parse(run.updatedAt || run.updated_at || run.createdAt || run.created_at || '') || 0;
    const classified = classifyPublishRunFailure(run.failedJobs || [], run.conclusion);
    const succeeded =
      run.stageSucceeded === true ||
      classified.stageSucceeded === true ||
      String(run.conclusion || '').toLowerCase() === 'success';
    if (!succeeded) {
      continue;
    }
    const effectiveAtMs = Number(run.stageSucceededAtMs || 0) || runAtMs;
    if (!latestRunId || effectiveAtMs >= latestAtMs) {
      latestAtMs = effectiveAtMs;
      latestRunId = String(run.id || '');
    }
  }
  return latestRunId ? { found: true, atMs: latestAtMs, runId: latestRunId } : { found: false, atMs: 0, runId: '' };
}

export function findPriorUnknownStageOutcome(matchingPublishRuns) {
  let latestAtMs = 0;
  let latestRunId = '';
  for (const run of matchingPublishRuns || []) {
    if (!run) {
      continue;
    }
    const classified = classifyPublishRunFailure(run.failedJobs || [], run.conclusion);
    const unknown = run.stageOutcomeUnknown === true || classified.stageOutcomeUnknown === true;
    if (!unknown) {
      continue;
    }
    const runAtMs = Date.parse(run.updatedAt || run.updated_at || run.createdAt || run.created_at || '') || 0;
    if (!latestRunId || runAtMs >= latestAtMs) {
      latestAtMs = runAtMs;
      latestRunId = String(run.id || '');
    }
  }
  return latestRunId ? { found: true, runId: latestRunId } : { found: false, runId: '' };
}

export function isPublishedRecordBlockedByLifecycle(publishedRecord, closeOrReopenAtMs) {
  const parsedCloseOrReopenAtMs = Number(closeOrReopenAtMs ?? 0);
  const safeCloseOrReopenAtMs = Number.isFinite(parsedCloseOrReopenAtMs) ? parsedCloseOrReopenAtMs : 0;
  if (safeCloseOrReopenAtMs <= 0) {
    return false;
  }
  const parsedRecordUpdatedAtMs = Date.parse(publishedRecord?.updatedAt || '');
  const recordUpdatedAtMs = Number.isFinite(parsedRecordUpdatedAtMs) ? parsedRecordUpdatedAtMs : 0;
  return recordUpdatedAtMs <= safeCloseOrReopenAtMs;
}

export function evaluateBackportPrForReconcile(pr, context) {
  const {
    targetBranch = 'v8',
    targetMajor = 8,
    targetVersion,
    existingTags = new Set(),
    skipCommits = new Set(),
    protectedPaths = PROTECTED_PATHS,
    allowedPrAuthors = new Set([BOT_NAME]),
    publishedHeads = null,
    queueEntries = {},
    autoMergeCleanPrs = true,
    maxRerunAttempts = DEFAULT_MAX_RERUN_ATTEMPTS,
    isSourceAncestorOfMain = false,
    latestCiRun = null,
    failedJobs = [],
    failingChecks = 0,
    pendingChecks = 0,
    npmVersions = null,
    npmDistTagVersion = '',
    hasNpmDistTag = false,
    requireNpmCheck = false,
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
  if (!pr.authorLogin || !allowedPrAuthors.has(pr.authorLogin)) {
    return { action: 'skip', reason: 'untrusted-pr-author' };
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
  if (
    !isPublishedHeadVerified(publishedHeads, {
      headRefName: pr.headRefName,
      headRefOid: pr.headRefOid,
      sourceSha,
      prNumber: pr.number,
    })
  ) {
    return { action: 'skip', reason: 'unverified-published-head' };
  }
  const publishedRecord = publishedHeads[pr.headRefName];
  const parsedRecordUpdatedAtMs = Date.parse(publishedRecord?.updatedAt || '');
  const recordUpdatedAtMs = Number.isFinite(parsedRecordUpdatedAtMs) ? parsedRecordUpdatedAtMs : 0;
  const parsedCloseOrReopenAtMs = Number(pr.latestCloseOrReopenAtMs ?? 0);
  const closeOrReopenAtMs = Number.isFinite(parsedCloseOrReopenAtMs) ? parsedCloseOrReopenAtMs : 0;
  if (isPublishedRecordBlockedByLifecycle(publishedRecord, closeOrReopenAtMs)) {
    return { action: 'skip', reason: 'pr-was-closed-or-reopened' };
  }
  const queueEntry = queueEntries && typeof queueEntries === 'object' ? queueEntries[sourceSha] : null;
  if (queueEntry?.status === 'rejected') {
    const parsedRejectedAtMs = Date.parse(queueEntry.updatedAt || '');
    const rejectedAtMs = Number.isFinite(parsedRejectedAtMs) ? parsedRejectedAtMs : 0;
    const samePr = Boolean(queueEntry.prNumber && String(queueEntry.prNumber) === String(pr.number));
    if (
      recordUpdatedAtMs <= rejectedAtMs ||
      (samePr && recordUpdatedAtMs <= Math.max(rejectedAtMs, closeOrReopenAtMs))
    ) {
      return { action: 'skip', reason: 'source-rejected' };
    }
  }
  if (pr.changedFilesCount != null && pr.fetchedFilesCount != null && pr.fetchedFilesCount !== pr.changedFilesCount) {
    return { action: 'skip', reason: 'changed-files-count-mismatch' };
  }
  if (!Array.isArray(pr.changedFiles) || pr.changedFiles.length === 0) {
    return { action: 'skip', reason: 'no-changed-files' };
  }
  if (pr.changedFiles.some((file) => String(file).replaceAll('\\', '/') === 'BACKPORT_CONFLICT.md')) {
    return { action: 'skip', reason: 'conflict-marker-present' };
  }
  const touchedProtected = pr.changedFiles.find((file) => isProtectedFile(file, protectedPaths));
  if (touchedProtected) {
    return { action: 'skip', reason: `protected-path:${touchedProtected}` };
  }
  const headParsed = parseVersionTriple(pr.headVersion);
  const versionFloor = computeTargetVersionFloor({ targetVersion, targetMajor, existingTags });
  if (!versionFloor) {
    return { action: 'skip', reason: 'invalid-target-version' };
  }
  if (!headParsed || headParsed[0] !== Number(targetMajor)) {
    return { action: 'skip', reason: 'invalid-head-version' };
  }
  if (existingTags.has(pr.headVersion) || existingTags.has(`v${pr.headVersion}`)) {
    return { action: 'skip', reason: 'version-already-tagged' };
  }
  if (compareVersionTriples(headParsed, parseVersionTriple(versionFloor)) <= 0) {
    return { action: 'skip', reason: 'stale-head-version' };
  }
  if (requireNpmCheck || npmVersions !== null || hasNpmDistTag || npmDistTagVersion) {
    const npmCheck = isCandidateVersionAllowedByNpm({
      headVersion: pr.headVersion,
      targetMajor,
      npmVersions,
      npmDistTagVersion,
      hasNpmDistTag,
    });
    if (!npmCheck.ok) {
      return { action: 'skip', reason: npmCheck.reason };
    }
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
    expectedMajor,
    npmTag,
    headSha,
    headCommittedAtMs = 0,
    version,
    tagExists = false,
    tagNames = [],
    tagCommitByName = null,
    tagCommitSha = '',
    tagConflict = false,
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

  const resolvedMajor =
    expectedMajor !== undefined && expectedMajor !== null && expectedMajor !== ''
      ? Number(expectedMajor)
      : parseMajorFromBranch(branch);

  if (!isVersionMatchingMajor(version, resolvedMajor)) {
    return { action: 'open-issue', reason: 'invalid-package-version', branch, version, headSha };
  }

  if (
    !isPlainObject(npmVersions) ||
    Object.entries(npmVersions).some(([ver, info]) => !parseSemverInfo(ver) || !isPlainObject(info))
  ) {
    return { action: 'wait', reason: 'npm-metadata-unavailable', branch, version, headSha, npmTag };
  }
  const channel = inspectTargetNpmChannel({ distTags: npmDistTags, npmTag, expectedMajor: resolvedMajor });
  if (channel.present && channel.malformed) {
    return { action: 'wait', reason: 'npm-metadata-unavailable', branch, version, headSha, npmTag };
  }

  const matchingBumpRuns = (bumpRuns || []).filter(
    (run) => !headSha || run.headSha === headSha || run.head_sha === headSha,
  );
  const published = Object.hasOwn(npmVersions, version);
  const distTagVersion = channel.version;
  if (!published && channel.present && !channel.valid) {
    return {
      action: 'open-issue',
      reason: channel.reason,
      branch,
      version,
      headSha,
      npmTag,
      distTagVersion,
    };
  }
  const distTagStrictlyNewer = Boolean(
    !published && channel.present && channel.valid && compareSemver(distTagVersion, version) > 0,
  );
  const hasNewerPublishedSameMajor = Boolean(
    !published &&
    resolvedMajor != null &&
    Object.keys(npmVersions).some((ver) => {
      const parsed = parseVersionTriple(ver);
      return parsed && parsed[0] === resolvedMajor && compareSemver(ver, version) > 0;
    }),
  );
  if (distTagStrictlyNewer || hasNewerPublishedSameMajor) {
    return {
      action: 'open-issue',
      reason: 'npm-version-behind-dist-tag',
      branch,
      version,
      headSha,
      npmTag,
      distTagVersion,
    };
  }
  if (!tagExists && published) {
    return {
      action: 'open-issue',
      reason: 'tag-missing-for-published-version',
      branch,
      version,
      headSha,
      npmTag,
      distTagVersion,
    };
  }

  if (!tagExists) {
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

  const tagCommitValues = isPlainObject(tagCommitByName)
    ? [...new Set(Object.values(tagCommitByName).filter((sha) => FULL_SHA_RE.test(String(sha || ''))))]
    : [];
  const hasTagConflict = Boolean(tagConflict) || tagCommitValues.length > 1;
  if (hasTagConflict) {
    return { action: 'open-issue', reason: 'conflicting-release-tags', branch, version, headSha };
  }

  const distTagCurrent = isDistTagSatisfyingVersion({
    distTagVersion: channel.valid ? distTagVersion : '',
    version,
    expectedMajor: resolvedMajor,
  });
  if (published && distTagCurrent) {
    return { action: 'ok', reason: 'published', branch, version, headSha, npmTag, distTagVersion };
  }
  if (published && channel.present && !channel.valid) {
    return {
      action: 'open-issue',
      reason: channel.reason,
      branch,
      version,
      headSha,
      npmTag,
      distTagVersion,
    };
  }

  const allowedPublishBranches = new Set(getVersionTagNames(version));
  const matchingPublishRuns = (publishRuns || []).filter((run) =>
    allowedPublishBranches.has(String(run.headBranch ?? run.head_branch ?? '')),
  );
  if (matchingPublishRuns.some((run) => ACTIVE_RUN_STATUSES.has(String(run.status || '').toLowerCase()))) {
    return { action: 'wait', reason: 'publish-in-progress', branch, version, headSha };
  }
  const existingTagSet = new Set(Array.isArray(tagNames) ? tagNames : []);
  const liveTagRuns =
    existingTagSet.size > 0
      ? matchingPublishRuns.filter((run) => existingTagSet.has(String(run.headBranch ?? run.head_branch ?? '')))
      : [];
  const latestPublish = pickLatestRun(liveTagRuns.length > 0 ? liveTagRuns : matchingPublishRuns);
  const priorStage = findPriorStageSuccess(matchingPublishRuns);
  const priorUnknownStage = findPriorUnknownStageOutcome(matchingPublishRuns);

  if (published && !distTagCurrent) {
    const latestPublishAtMs =
      priorStage.atMs ||
      (latestPublish
        ? Date.parse(
            latestPublish.updatedAt ||
              latestPublish.updated_at ||
              latestPublish.createdAt ||
              latestPublish.created_at ||
              '',
          ) || 0
        : 0);
    if (latestPublishAtMs > 0 && nowMs - latestPublishAtMs < publishGraceMs) {
      return {
        action: 'wait',
        reason: 'awaiting-npm-dist-tag-sync',
        branch,
        version,
        headSha,
        ...(latestPublish ? { runId: String(latestPublish.id) } : {}),
      };
    }
    return {
      action: 'open-issue',
      reason: 'npm-dist-tag-lagging',
      branch,
      version,
      headSha,
      npmTag,
      distTagVersion,
      ...(latestPublish ? { runId: String(latestPublish.id) } : {}),
    };
  }

  if (!latestPublish) {
    if (matchingBumpRuns.some((run) => ACTIVE_RUN_STATUSES.has(String(run.status || '').toLowerCase()))) {
      return { action: 'wait', reason: 'bump-in-progress', branch, version, headSha };
    }
    const latestSuccessBump = pickLatestRun(
      matchingBumpRuns.filter((run) => String(run.conclusion || '').toLowerCase() === 'success'),
    );
    const latestSuccessBumpAtMs = latestSuccessBump
      ? Date.parse(
          latestSuccessBump.updatedAt ||
            latestSuccessBump.updated_at ||
            latestSuccessBump.createdAt ||
            latestSuccessBump.created_at ||
            '',
        ) || 0
      : 0;
    const effectiveTagAtMs = Math.max(tagCreatedAtMs || 0, latestSuccessBumpAtMs || 0);
    if (effectiveTagAtMs > 0 && nowMs - effectiveTagAtMs < recentCommitGraceMs) {
      return { action: 'wait', reason: 'recent-tag-grace', branch, version, headSha };
    }
    return { action: 'open-issue', reason: 'npm-unpublished', branch, version, headSha };
  }
  const publishConclusion = String(latestPublish.conclusion || '').toLowerCase();
  const publishAttempt = Number(latestPublish.runAttempt ?? latestPublish.run_attempt ?? 1);
  const latestPublishSha = String(latestPublish.headSha ?? latestPublish.head_sha ?? '');
  const selectedTagName = String(latestPublish.headBranch ?? latestPublish.head_branch ?? version);
  const expectedTagSha = (isPlainObject(tagCommitByName) && tagCommitByName[selectedTagName]) || tagCommitSha;
  if (FAILED_RUN_CONCLUSIONS.has(publishConclusion) && priorStage.found) {
    if (priorStage.atMs > 0 && nowMs - priorStage.atMs < publishGraceMs) {
      return {
        action: 'wait',
        reason: 'awaiting-npm-stage-approval-after-post-stage-failure',
        branch,
        version,
        headSha,
        runId: priorStage.runId || String(latestPublish.id),
      };
    }
    return {
      action: 'open-issue',
      reason: 'post-stage-publish-failure',
      branch,
      version,
      headSha,
      runId: priorStage.runId || String(latestPublish.id),
    };
  }
  if (FAILED_RUN_CONCLUSIONS.has(publishConclusion) && priorUnknownStage.found) {
    return {
      action: 'open-issue',
      reason: 'stage-publish-outcome-unknown',
      branch,
      version,
      headSha,
      runId: priorUnknownStage.runId || String(latestPublish.id),
    };
  }
  if (existingTagSet.size > 0 && !existingTagSet.has(selectedTagName)) {
    return {
      action: 'open-issue',
      reason: 'publish-tag-sha-mismatch',
      branch,
      version,
      headSha,
      tagCommitSha: expectedTagSha,
      runId: String(latestPublish.id),
    };
  }
  if (expectedTagSha && latestPublishSha !== expectedTagSha) {
    return {
      action: 'open-issue',
      reason: 'publish-tag-sha-mismatch',
      branch,
      version,
      headSha,
      tagCommitSha: expectedTagSha,
      runId: String(latestPublish.id),
    };
  }
  if (FAILED_RUN_CONCLUSIONS.has(publishConclusion)) {
    const classification = classifyPublishRunFailure(latestPublish.failedJobs || [], publishConclusion);
    if (publishAttempt < maxRerunAttempts && classification.retryable) {
      return {
        action: classification.mode === 'full' ? 'rerun-publish' : 'rerun-failed-publish',
        runId: String(latestPublish.id),
        runTagName: selectedTagName,
        runHeadSha: latestPublishSha,
        runAttempt: publishAttempt,
        branch,
        version,
        headSha,
      };
    }
    return {
      action: 'open-issue',
      reason:
        classification.retryable && publishAttempt >= maxRerunAttempts
          ? 'publish-rerun-limit-reached'
          : classification.reason || 'publish-failed',
      branch,
      version,
      headSha,
      runId: String(latestPublish.id),
    };
  }
  if (publishConclusion === 'success') {
    const completedAtMs =
      Date.parse(
        latestPublish.updatedAt ||
          latestPublish.updated_at ||
          latestPublish.createdAt ||
          latestPublish.created_at ||
          '',
      ) || 0;
    if (completedAtMs > 0 && nowMs - completedAtMs < publishGraceMs) {
      return {
        action: 'wait',
        reason: 'awaiting-npm-stage-approval',
        branch,
        version,
        headSha,
        runId: String(latestPublish.id),
      };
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

let ghCommandOverride = null;

function runCmd(
  cmd,
  args,
  { cwd = REPO_ROOT, env = process.env, timeout = DEFAULT_CMD_TIMEOUT_MS, secrets = [] } = {},
) {
  if (cmd === 'gh' && typeof ghCommandOverride === 'function') {
    return ghCommandOverride(args, { cwd, env, timeout, secrets });
  }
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
    throw new Error(
      `gh ${args.slice(0, 3).join(' ')} failed: ${redactSecrets(formatCommandOutput(res, 500), opts.secrets || [])}`,
    );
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
    throw new Error(`Could not list git tags in ${repoRoot}: ${formatCommandOutput(res, 300)}`);
  }
  return new Set(
    res.stdout
      .split('\n')
      .map((line) => line.trim())
      .filter(Boolean),
  );
}

export function peelRemoteTagObject(repoSlug, refObject, ghEnv, secrets, fetchTagObj) {
  const loadTagObj =
    fetchTagObj ||
    ((sha) => runGhJson(['api', `repos/${repoSlug}/git/tags/${encodeURIComponent(sha)}`], { env: ghEnv, secrets }));
  let current = refObject;
  for (let hop = 0; hop < 5; hop += 1) {
    const type = String(current?.type || '').toLowerCase();
    const sha = String(current?.sha || '');
    if (type === 'commit' && FULL_SHA_RE.test(sha)) {
      return sha;
    }
    if (type === 'tag' && FULL_SHA_RE.test(sha)) {
      const tagObj = loadTagObj(sha);
      current = tagObj?.object || null;
      continue;
    }
    break;
  }
  return '';
}

function fetchLiveRemoteTagRefs(repoSlug, ghEnv, secrets) {
  const refs = runGhPaginatedArray(`repos/${repoSlug}/git/matching-refs/tags?per_page=100`, {
    env: ghEnv,
    secrets,
  });
  const tags = new Set();
  const tagObjects = new Map();
  for (const entry of refs) {
    const refName = String(entry?.ref || '');
    if (refName.startsWith('refs/tags/')) {
      const tagName = refName.slice('refs/tags/'.length);
      tags.add(tagName);
      if (entry?.object && typeof entry.object === 'object') {
        tagObjects.set(tagName, { sha: String(entry.object.sha || ''), type: String(entry.object.type || '') });
      }
    }
  }
  return { tags, tagObjects };
}

function fetchLiveRemoteTags(repoSlug, ghEnv, secrets) {
  return fetchLiveRemoteTagRefs(repoSlug, ghEnv, secrets).tags;
}

function fetchRemoteTagInfo(repoSlug, tag, ghEnv, secrets) {
  const res = runCmd('gh', ['api', `repos/${repoSlug}/git/ref/tags/${encodeURIComponent(tag)}`], {
    env: ghEnv,
    secrets,
  });
  if (res.ok) {
    const payload = res.stdout.trim() ? JSON.parse(res.stdout) : null;
    const commitSha = peelRemoteTagObject(repoSlug, payload?.object, ghEnv, secrets);
    if (!commitSha) {
      throw new Error(`Remote tag ${tag} does not peel to a commit SHA`);
    }
    return { exists: true, commitSha };
  }
  const output = redactSecrets(formatCommandOutput(res, 300), secrets);
  if (/HTTP 404|\bNot Found\b/i.test(output)) {
    return { exists: false, commitSha: '' };
  }
  throw new Error(`Failed checking remote tag ${tag}: ${output}`);
}

function fetchLiveReleaseTags({ repoSlug, version, ghEnv, secrets, fetchTagInfo = fetchRemoteTagInfo }) {
  const tagNames = [];
  const tagCommitByName = {};
  for (const tagName of getVersionTagNames(version)) {
    const info = fetchTagInfo(repoSlug, tagName, ghEnv, secrets);
    if (info?.exists) {
      tagNames.push(tagName);
      if (FULL_SHA_RE.test(String(info.commitSha || ''))) {
        tagCommitByName[tagName] = String(info.commitSha);
      }
    }
  }
  const uniqueShas = [...new Set(Object.values(tagCommitByName))];
  const tagConflict = tagNames.length > 1 && uniqueShas.length > 1;
  const tagCommitSha = !tagConflict && uniqueShas.length === 1 ? uniqueShas[0] : '';
  return { tagExists: tagNames.length > 0, tagNames, tagCommitByName, tagCommitSha, tagConflict };
}

function resolveTagCommitsForMatchingNames({
  repoSlug,
  repoRoot,
  tagNames,
  tagObjects,
  initialTagCommitByName = {},
  ghEnv,
  secrets,
  fetchTagInfo,
}) {
  const tagCommitByName = {};
  for (const tagName of tagNames) {
    if (FULL_SHA_RE.test(String(initialTagCommitByName[tagName] || ''))) {
      tagCommitByName[tagName] = String(initialTagCommitByName[tagName]);
      continue;
    }
    if (tagObjects?.has(tagName)) {
      const peeledSha = peelRemoteTagObject(repoSlug, tagObjects.get(tagName), ghEnv, secrets);
      if (!peeledSha) {
        throw new Error(`Tag ${tagName} does not peel to a commit SHA`);
      }
      tagCommitByName[tagName] = peeledSha;
      continue;
    }
    if (typeof fetchTagInfo === 'function') {
      const info = fetchTagInfo(repoSlug, tagName, ghEnv, secrets);
      if (info?.exists && FULL_SHA_RE.test(String(info.commitSha || ''))) {
        tagCommitByName[tagName] = String(info.commitSha);
        continue;
      }
    }
    const localTagShaRes = runGit(['rev-parse', `refs/tags/${tagName}^{commit}`], { cwd: repoRoot });
    const localTagSha = localTagShaRes.ok ? localTagShaRes.stdout.trim() : '';
    if (FULL_SHA_RE.test(localTagSha)) {
      tagCommitByName[tagName] = localTagSha;
      continue;
    }
    const remoteInfo = fetchRemoteTagInfo(repoSlug, tagName, ghEnv, secrets);
    if (remoteInfo?.exists && FULL_SHA_RE.test(String(remoteInfo.commitSha || ''))) {
      tagCommitByName[tagName] = String(remoteInfo.commitSha);
    }
  }
  const uniqueShas = [...new Set(Object.values(tagCommitByName))];
  const tagConflict = tagNames.length > 1 && uniqueShas.length > 1;
  const tagCommitSha = !tagConflict && uniqueShas.length === 1 ? uniqueShas[0] : '';
  return { tagCommitByName, tagCommitSha, tagConflict };
}

export function verifyLiveTagForPublishRetry({
  repoSlug,
  version,
  selectedRunTagName = '',
  selectedRunHeadSha,
  ghEnv,
  secrets,
  fetchTagInfo = fetchRemoteTagInfo,
}) {
  const selectedSha = String(selectedRunHeadSha || '');
  if (!FULL_SHA_RE.test(selectedSha)) {
    return { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: '' };
  }
  const targetTagName = String(selectedRunTagName || version || '').trim();
  const liveTag = fetchTagInfo(repoSlug, targetTagName, ghEnv, secrets);
  if (!liveTag?.exists || !FULL_SHA_RE.test(String(liveTag.commitSha || ''))) {
    return { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: '' };
  }
  if (liveTag.commitSha !== selectedSha) {
    return { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: liveTag.commitSha };
  }
  const siblingTagName = targetTagName.startsWith('v') ? targetTagName.slice(1) : `v${targetTagName}`;
  const siblingTag = fetchTagInfo(repoSlug, siblingTagName, ghEnv, secrets);
  if (
    siblingTag?.exists &&
    (!FULL_SHA_RE.test(String(siblingTag.commitSha || '')) || siblingTag.commitSha !== liveTag.commitSha)
  ) {
    return {
      ok: false,
      reason: 'conflicting-release-tags',
      liveTagCommitSha: liveTag.commitSha,
      siblingTagCommitSha: siblingTag.commitSha || '',
    };
  }
  return { ok: true, liveTagCommitSha: liveTag.commitSha };
}

export function validateLivePrForMerge(
  liveDetail,
  { repoSlug, targetBranch, expectedBaseSha = '', allowedBaseShas = null, headRefName, headRefOid },
) {
  if (!liveDetail || typeof liveDetail !== 'object') {
    return { ok: false, reason: 'missing-pr-detail' };
  }
  const state = String(liveDetail.state || '').toLowerCase();
  if (state !== 'open') {
    return { ok: false, reason: `state-changed:${state || 'unknown'}` };
  }
  if (liveDetail.draft === true) {
    return { ok: false, reason: 'became-draft' };
  }
  const baseRef = String(liveDetail.base?.ref || '');
  if (baseRef !== targetBranch) {
    return { ok: false, reason: `base-ref-changed:${baseRef || 'unknown'}` };
  }
  const baseSha = String(liveDetail.base?.sha || '');
  const allowed =
    Array.isArray(allowedBaseShas) && allowedBaseShas.length > 0
      ? allowedBaseShas.filter(Boolean)
      : expectedBaseSha
        ? [expectedBaseSha]
        : [];
  if (allowed.length > 0 && !allowed.includes(baseSha)) {
    return { ok: false, reason: 'base-sha-changed' };
  }
  const liveHeadRef = String(liveDetail.head?.ref || '');
  if (liveHeadRef !== headRefName) {
    return { ok: false, reason: `head-ref-changed:${liveHeadRef || 'unknown'}` };
  }
  const liveHeadSha = String(liveDetail.head?.sha || '');
  if (liveHeadSha !== headRefOid) {
    return { ok: false, reason: 'head-sha-changed' };
  }
  const liveHeadRepo = String(liveDetail.head?.repo?.full_name || '').toLowerCase();
  if (liveHeadRepo !== String(repoSlug || '').toLowerCase()) {
    return { ok: false, reason: 'cross-repository-head' };
  }
  if (liveDetail.mergeable !== true) {
    return { ok: false, reason: `not-mergeable:${String(liveDetail.mergeable)}` };
  }
  const mergeState = String(liveDetail.mergeable_state || '').toUpperCase();
  if (mergeState !== 'CLEAN') {
    return { ok: false, reason: `merge-state:${mergeState || 'UNKNOWN'}` };
  }
  return { ok: true, reason: 'ok' };
}

export function verifyLiveBranchForBumpAction({
  action,
  repoSlug,
  branch,
  version,
  expectedHeadSha,
  ghEnv,
  secrets,
  fetchBranchHeadSha,
  fetchTagInfo = fetchRemoteTagInfo,
  fetchBumpRuns,
}) {
  const loadBranchSha =
    fetchBranchHeadSha ||
    (() => {
      const res = runGhJson(['api', `repos/${repoSlug}/git/ref/heads/${encodeURIComponent(branch)}`], {
        env: ghEnv,
        secrets,
      });
      return String(res?.object?.sha || '');
    });
  const liveBranchSha = String(loadBranchSha() || '');
  if (!FULL_SHA_RE.test(liveBranchSha) || liveBranchSha !== expectedHeadSha) {
    return { ok: false, reason: 'branch-head-moved', liveBranchSha };
  }
  for (const tagName of getVersionTagNames(version)) {
    const liveTag = fetchTagInfo(repoSlug, tagName, ghEnv, secrets);
    if (liveTag?.exists) {
      return { ok: false, reason: 'tag-appeared', liveBranchSha };
    }
  }
  if (action === 'dispatch-bump') {
    const loadRuns =
      fetchBumpRuns ||
      (() => {
        const payload = runGhJson(
          [
            'api',
            `repos/${repoSlug}/actions/workflows/bump_version.yml/runs?branch=${encodeURIComponent(branch)}&per_page=20`,
          ],
          { env: ghEnv, secrets },
        );
        return Array.isArray(payload?.workflow_runs) ? payload.workflow_runs : [];
      });
    const runs = loadRuns();
    if (
      runs.some((run) => {
        const status = String(run?.status || '').toLowerCase();
        const runSha = String(run?.headSha ?? run?.head_sha ?? '');
        return ACTIVE_RUN_STATUSES.has(status) && (!runSha || runSha === expectedHeadSha);
      })
    ) {
      return { ok: false, reason: 'bump-already-active', liveBranchSha };
    }
    if (runs.some((run) => String(run?.headSha ?? run?.head_sha ?? '') === expectedHeadSha)) {
      return { ok: false, reason: 'bump-run-appeared', liveBranchSha };
    }
  }
  return { ok: true, liveBranchSha };
}

function fetchBackportQueueState(repoSlug, stateBranch, stateFile, ghEnv, secrets) {
  const encodedPath = String(stateFile)
    .split('/')
    .map((segment) => encodeURIComponent(segment))
    .join('/');
  const res = runCmd(
    'gh',
    ['api', `repos/${repoSlug}/contents/${encodedPath}?ref=${encodeURIComponent(stateBranch)}`],
    {
      env: ghEnv,
      secrets,
    },
  );
  if (!res.ok) {
    const output = redactSecrets(formatCommandOutput(res, 300), secrets);
    if (/HTTP 404|\bNot Found\b|No commit found for the ref/i.test(output)) {
      return { entries: {}, publishedHeads: {} };
    }
    throw new Error(`Failed to fetch backport queue state from ${stateBranch}:${stateFile}: ${output}`);
  }
  const payload = JSON.parse(res.stdout.trim() || '{}');
  if (!payload?.content) {
    return { entries: {}, publishedHeads: {} };
  }
  const parsed = JSON.parse(Buffer.from(payload.content, 'base64').toString('utf8'));
  return {
    entries: parsed?.entries && typeof parsed.entries === 'object' ? parsed.entries : {},
    publishedHeads: parsed?.publishedHeads && typeof parsed.publishedHeads === 'object' ? parsed.publishedHeads : {},
  };
}

function fetchPrCloseOrReopenTimestampMs(repoSlug, prNumber, ghEnv, secrets) {
  const events = runGhPaginatedArray(`repos/${repoSlug}/issues/${prNumber}/events?per_page=100`, {
    env: ghEnv,
    secrets,
  });
  let latestMs = 0;
  for (const ev of events) {
    const eventName = String(ev?.event || '').toLowerCase();
    if (eventName !== 'closed' && eventName !== 'reopened') {
      continue;
    }
    const ms = Date.parse(ev?.created_at || '') || 0;
    if (ms > latestMs) {
      latestMs = ms;
    }
  }
  return latestMs;
}

function inspectPublishRunJobs(repoSlug, runId, ghEnv, secrets) {
  const pages = runGhPaginatedArray(`repos/${repoSlug}/actions/runs/${runId}/jobs?filter=all&per_page=100`, {
    env: ghEnv,
    secrets,
  });
  const jobs = pages.flatMap((page) => (Array.isArray(page?.jobs) ? page.jobs : []));
  let stageSucceeded = false;
  let stageSucceededAtMs = 0;
  let stageOutcomeUnknown = false;
  let maxAttempt = 1;
  for (const job of jobs) {
    const attempt = Number(job?.run_attempt || 1);
    if (Number.isFinite(attempt) && attempt > maxAttempt) {
      maxAttempt = attempt;
    }
    for (const step of Array.isArray(job?.steps) ? job.steps : []) {
      const stepName = String(step?.name || '').trim();
      const stepConclusion = String(step?.conclusion || '').toLowerCase();
      if (STAGE_PUBLISH_STEP_RE.test(stepName)) {
        if (stepConclusion === 'success') {
          stageSucceeded = true;
          const ms = Date.parse(step.completed_at || job.completed_at || job.started_at || '') || 0;
          if (ms > stageSucceededAtMs) {
            stageSucceededAtMs = ms;
          }
        } else if (isUnknownStagePublishStep(step)) {
          stageOutcomeUnknown = true;
        }
      }
    }
  }
  if (stageSucceeded) {
    stageOutcomeUnknown = false;
  }
  const failedJobs = jobs
    .filter(
      (job) =>
        Number(job?.run_attempt || 1) === maxAttempt &&
        FAILED_RUN_CONCLUSIONS.has(String(job?.conclusion || '').toLowerCase()),
    )
    .map((job) => ({
      id: job.id,
      name: job.name,
      conclusion: job.conclusion,
      steps: Array.isArray(job.steps)
        ? job.steps.map((step) => ({
            name: step.name,
            conclusion: step.conclusion,
            ...(isPlainObject(step) && Object.hasOwn(step, 'started_at') ? { started_at: step.started_at } : {}),
          }))
        : [],
    }));
  return { stageSucceeded, stageSucceededAtMs, stageOutcomeUnknown, failedJobs };
}

export async function fetchNpmPackageMetadata(pkgName, fetchImpl = fetch) {
  const url = `https://registry.npmjs.org/${encodeURIComponent(pkgName)}`;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), DEFAULT_FETCH_TIMEOUT_MS);
  try {
    const response = await fetchImpl(url, {
      headers: { Accept: 'application/vnd.npm.install-v1+json' },
      signal: controller.signal,
    });
    if (!response.ok) {
      throw new Error(`npm registry returned HTTP ${response.status} for ${pkgName}`);
    }
    const data = await response.json();
    return normalizeNpmPackageMetadata(data, pkgName);
  } finally {
    clearTimeout(timer);
  }
}

export async function verifyLiveNpmForBranchMutation({
  pkgName,
  version,
  expectedMajor,
  npmTag,
  tagExists,
  tagConflict = false,
  checkLiveTagState,
  checkLiveTagExists,
  fetchNpmMetadata = fetchNpmPackageMetadata,
}) {
  let liveNpmMeta;
  try {
    liveNpmMeta = await fetchNpmMetadata(pkgName);
    if (!isUsableNpmMetadata(liveNpmMeta)) {
      throw new Error(`Malformed npm registry metadata for ${pkgName}`);
    }
  } catch {
    return { ok: false, action: 'wait', reason: 'npm-metadata-unavailable', liveNpmMeta: null };
  }
  const resolvedMajor = expectedMajor != null && expectedMajor !== '' ? Number(expectedMajor) : null;
  const channel = inspectTargetNpmChannel({
    distTags: liveNpmMeta.distTags,
    npmTag,
    expectedMajor: resolvedMajor,
  });
  if (channel.present && channel.malformed) {
    return { ok: false, action: 'wait', reason: 'npm-metadata-unavailable', liveNpmMeta: null };
  }
  const livePublished = Object.hasOwn(liveNpmMeta.versions, version);
  if (livePublished) {
    let effectiveTagExists = Boolean(tagExists);
    let effectiveTagConflict = Boolean(tagConflict);
    if (typeof checkLiveTagState === 'function') {
      const liveTags = checkLiveTagState();
      if (isPlainObject(liveTags)) {
        effectiveTagExists = Boolean(liveTags.tagExists);
        effectiveTagConflict = Boolean(liveTags.tagConflict);
      }
    } else if (!effectiveTagExists && typeof checkLiveTagExists === 'function') {
      effectiveTagExists = Boolean(checkLiveTagExists());
    }
    if (!effectiveTagExists) {
      return { ok: false, action: 'open-issue', reason: 'tag-missing-for-published-version', liveNpmMeta };
    }
    if (effectiveTagConflict) {
      return { ok: false, action: 'open-issue', reason: 'conflicting-release-tags', liveNpmMeta };
    }
    if (channel.present && !channel.valid) {
      return { ok: false, action: 'open-issue', reason: channel.reason, liveNpmMeta };
    }
    if (isDistTagSatisfyingVersion({ distTagVersion: channel.version, version, expectedMajor: resolvedMajor })) {
      return { ok: false, action: 'ok', reason: 'published', liveNpmMeta };
    }
    return { ok: false, action: 'wait', reason: 'npm-published-during-run', liveNpmMeta };
  }
  const check = isCandidateVersionAllowedByNpm({
    headVersion: version,
    targetMajor: resolvedMajor,
    npmVersions: liveNpmMeta.versions,
    npmDistTagVersion: channel.present ? liveNpmMeta.distTags[npmTag] : '',
    hasNpmDistTag: channel.present,
  });
  if (!check.ok) {
    if (check.reason === 'npm-metadata-unavailable') {
      return { ok: false, action: 'wait', reason: 'npm-metadata-unavailable', liveNpmMeta };
    }
    if (check.reason === 'npm-dist-tag-wrong-major') {
      return { ok: false, action: 'open-issue', reason: 'dist-tag-wrong-major', liveNpmMeta };
    }
    if (check.reason === 'npm-dist-tag-not-stable') {
      return { ok: false, action: 'open-issue', reason: 'dist-tag-not-stable', liveNpmMeta };
    }
    return { ok: false, action: 'open-issue', reason: 'npm-version-behind-dist-tag', liveNpmMeta };
  }
  return { ok: true, liveNpmMeta };
}

function summarizeRunJobs(repoSlug, runId, ghEnv, secrets) {
  const pages = runGhPaginatedArray(`repos/${repoSlug}/actions/runs/${runId}/jobs?filter=latest&per_page=100`, {
    env: ghEnv,
    secrets,
  });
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
  const checkPages = runGhPaginatedArray(`repos/${repoSlug}/commits/${headSha}/check-runs?filter=latest&per_page=100`, {
    env: ghEnv,
    secrets,
  });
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
  const statusPages = runGhPaginatedArray(`repos/${repoSlug}/commits/${headSha}/status?per_page=100`, {
    env: ghEnv,
    secrets,
  });
  const statusTallies = tallyCommitStatuses(statusPages);
  failingChecks += statusTallies.failingChecks;
  pendingChecks += statusTallies.pendingChecks;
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

function resolveAllowedPrAuthors(ghEnv, secrets) {
  const allowed = new Set([BOT_NAME]);
  const res = runCmd('gh', ['api', 'user', '--jq', '.login'], { env: ghEnv, secrets });
  if (res.ok) {
    const login = res.stdout.trim();
    if (login) {
      allowed.add(login);
    }
  } else {
    console.warn(
      `Warning: could not resolve token owner login; allowing only ${BOT_NAME} PR authors: ${redactSecrets(formatCommandOutput(res, 200), secrets)}`,
    );
  }
  return allowed;
}

function createOrUpdateAttentionIssue({ repoSlug, title, body, marker, titlePrefix, ghEnv, secrets, dryRun }) {
  if (dryRun) {
    console.log(`[dry-run] Would open/update issue: ${title}`);
    return { ok: true, action: 'dry-run' };
  }
  ensureAttentionLabels(repoSlug, ghEnv, secrets);
  const existingIssues = runGhJson(
    [
      'issue',
      'list',
      '--repo',
      repoSlug,
      '--state',
      'open',
      '--label',
      'lts-backport',
      '--limit',
      '100',
      '--json',
      'number,title,body',
    ],
    { env: ghEnv, secrets },
  );
  const matched = Array.isArray(existingIssues)
    ? existingIssues.find((issue) => {
        const issueBody = String(issue?.body || '');
        const issueTitle = String(issue?.title || '');
        return (marker && issueBody.includes(marker)) || (titlePrefix && issueTitle.startsWith(titlePrefix));
      })
    : null;
  if (matched?.number) {
    const num = String(matched.number);
    const comments = runGhPaginatedArray(`repos/${repoSlug}/issues/${num}/comments?per_page=100`, {
      env: ghEnv,
      secrets,
    });
    if (shouldSkipAttentionComment({ issueBody: matched.body || '', comments, nextBody: body })) {
      console.log(`Attention issue #${num} already reflects current state; skipping duplicate comment.`);
      return { ok: true, action: 'skipped-duplicate', issueNumber: num };
    }
    const commentRes = runCmd('gh', ['issue', 'comment', num, '--repo', repoSlug, '--body', body], {
      env: ghEnv,
      secrets,
    });
    if (!commentRes.ok) {
      const error = `Could not comment on issue #${num}: ${redactSecrets(formatCommandOutput(commentRes, 300), secrets)}`;
      console.warn(`Warning: ${error}`);
      return { ok: false, action: 'comment-failed', issueNumber: num, error };
    }
    console.log(`Updated existing attention issue #${num}: ${title}`);
    return { ok: true, action: 'commented', issueNumber: num };
  }
  const createRes = runCmd(
    'gh',
    [
      'issue',
      'create',
      '--repo',
      repoSlug,
      '--title',
      title,
      '--body',
      body,
      '--label',
      'lts-backport',
      '--label',
      'needs-attention',
    ],
    { env: ghEnv, secrets },
  );
  if (!createRes.ok) {
    const error = `Could not create attention issue "${title}": ${redactSecrets(formatCommandOutput(createRes, 300), secrets)}`;
    console.warn(`Warning: ${error}`);
    return { ok: false, action: 'create-failed', error };
  }
  console.log(`Created attention issue: ${title}`);
  return { ok: true, action: 'created' };
}

async function reconcileOpenBackportPrs({
  repoRoot,
  repoSlug,
  config,
  existingTags,
  ghEnv,
  secrets,
  dryRun,
  maxRerunAttempts,
  npmMeta = null,
  pkgName = '@capgo/capacitor-updater',
  fetchNpmMetadata = fetchNpmPackageMetadata,
}) {
  const v9Cfg = config.v9Backport || {};
  const targetBranch = v9Cfg.targetBranch || 'v8';
  const targetMajor = Number(config.targets?.[targetBranch]?.major ?? 8);
  const targetNpmTag = config.targets?.[targetBranch]?.npmTag || `lts-${targetBranch}`;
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
    return { merged: null, rerunIds: [], errors: [] };
  }

  const allowedPrAuthors = resolveAllowedPrAuthors(ghEnv, secrets);
  const stateBranch = v9Cfg.stateBranch || `backport/v9-to-${targetBranch}-state`;
  const stateFile = v9Cfg.stateFile || '.github/v9-backport-state.json';
  const queueState = fetchBackportQueueState(repoSlug, stateBranch, stateFile, ghEnv, secrets);
  let merged = null;
  let latestNpmMeta = isUsableNpmMetadata(npmMeta) ? npmMeta : null;
  const rerunIds = [];
  const errors = [];

  for (const summaryPr of candidatePrs) {
    const prNumber = summaryPr.number;
    try {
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
          const pkgRes = runGhJson(['api', `repos/${repoSlug}/contents/package.json?ref=${headRefOid}`], {
            env: ghEnv,
            secrets,
          });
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
      const latestCloseOrReopenAtMs = fetchPrCloseOrReopenTimestampMs(repoSlug, prNumber, ghEnv, secrets);

      const testRunPages = runGhPaginatedArray(
        `repos/${repoSlug}/actions/workflows/test.yml/runs?event=pull_request&head_sha=${headRefOid}&per_page=100`,
        { env: ghEnv, secrets },
      );
      const testRuns = testRunPages.flatMap((page) => (Array.isArray(page?.workflow_runs) ? page.workflow_runs : []));
      const latestCiRun = selectPrCiRun(testRuns, {
        prNumber,
        headSha: headRefOid,
        headRefName,
        baseRefName: targetBranch,
        repoSlug,
      });
      let failedJobs = [];
      if (latestCiRun && FAILED_RUN_CONCLUSIONS.has(String(latestCiRun.conclusion || '').toLowerCase())) {
        failedJobs = summarizeRunJobs(repoSlug, latestCiRun.id, ghEnv, secrets);
      }
      const { failingChecks, pendingChecks } = countChecksOnCommit(repoSlug, headRefOid, ghEnv, secrets);

      const usableNpmMeta = isUsableNpmMetadata(latestNpmMeta) ? latestNpmMeta : null;
      const hasTargetNpmDistTag = usableNpmMeta != null && Object.hasOwn(usableNpmMeta.distTags, targetNpmTag);
      const decision = evaluateBackportPrForReconcile(
        {
          number: prNumber,
          authorLogin: detail.user?.login || '',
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
          changedFiles: collectTouchedPaths(files),
          fetchedFilesCount: files.length,
          changedFilesCount: Number.isInteger(detail.changed_files) ? detail.changed_files : null,
          headVersion,
          hasChangesRequested,
          latestCloseOrReopenAtMs,
        },
        {
          targetBranch,
          targetMajor,
          targetVersion,
          existingTags,
          skipCommits,
          protectedPaths: PROTECTED_PATHS,
          allowedPrAuthors,
          publishedHeads: queueState.publishedHeads,
          queueEntries: queueState.entries,
          autoMergeCleanPrs,
          maxRerunAttempts,
          isSourceAncestorOfMain,
          latestCiRun,
          failedJobs,
          failingChecks,
          pendingChecks,
          npmVersions: usableNpmMeta?.versions ?? null,
          npmDistTagVersion: hasTargetNpmDistTag ? usableNpmMeta.distTags[targetNpmTag] : '',
          hasNpmDistTag: hasTargetNpmDistTag,
          requireNpmCheck: true,
        },
      );

      if (decision.action === 'merge') {
        if (merged) {
          console.log(
            `Skipping auto-merge of PR #${prNumber} (${headRefName}): already merged PR #${merged} in this run.`,
          );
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
        const liveTags = fetchLiveRemoteTags(repoSlug, ghEnv, secrets);
        const liveFloor = computeTargetVersionFloor({
          targetVersion,
          targetMajor,
          existingTags: liveTags,
        });
        if (!liveFloor || compareSemver(headVersion, liveFloor) <= 0) {
          console.log(
            `Skipping auto-merge of PR #${prNumber} (${headRefName}): version ${headVersion} is not above live ${targetBranch} floor ${liveFloor || 'invalid'}.`,
          );
          continue;
        }
        const liveCloseOrReopenAtMs = fetchPrCloseOrReopenTimestampMs(repoSlug, prNumber, ghEnv, secrets);
        if (isPublishedRecordBlockedByLifecycle(queueState.publishedHeads?.[headRefName], liveCloseOrReopenAtMs)) {
          console.log(
            `Skipping auto-merge of PR #${prNumber} (${headRefName}): PR was closed or reopened during reconciliation.`,
          );
          continue;
        }
        const liveDetail = runGhJson(['api', `repos/${repoSlug}/pulls/${prNumber}`], { env: ghEnv, secrets });
        const livePrCheck = validateLivePrForMerge(liveDetail, {
          repoSlug,
          targetBranch,
          allowedBaseShas: [detail.base?.sha, initialTargetSha].filter(Boolean),
          headRefName,
          headRefOid,
        });
        if (!livePrCheck.ok) {
          console.log(
            `Skipping auto-merge of PR #${prNumber} (${headRefName}): live PR state changed before merge (${livePrCheck.reason}).`,
          );
          continue;
        }
        let liveNpmMeta;
        try {
          liveNpmMeta = await fetchNpmMetadata(pkgName);
          if (!isUsableNpmMetadata(liveNpmMeta)) {
            throw new Error(`Malformed npm registry metadata for ${pkgName}`);
          }
          latestNpmMeta = liveNpmMeta;
        } catch (err) {
          const msg = redactSecrets(err?.message || String(err), secrets);
          console.log(`Skipping auto-merge of PR #${prNumber} (${headRefName}): live npm check failed (${msg}).`);
          continue;
        }
        const liveHasTargetDistTag = Object.hasOwn(liveNpmMeta.distTags, targetNpmTag);
        const liveNpmCheck = isCandidateVersionAllowedByNpm({
          headVersion,
          targetMajor,
          npmVersions: liveNpmMeta.versions,
          npmDistTagVersion: liveHasTargetDistTag ? liveNpmMeta.distTags[targetNpmTag] : '',
          hasNpmDistTag: liveHasTargetDistTag,
        });
        if (!liveNpmCheck.ok) {
          console.log(
            `Skipping auto-merge of PR #${prNumber} (${headRefName}): live npm check rejected ${headVersion} (${liveNpmCheck.reason}).`,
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
          [
            'pr',
            'merge',
            String(prNumber),
            '--repo',
            repoSlug,
            '--merge',
            '--match-head-commit',
            headRefOid,
            '--delete-branch',
          ],
          { env: ghEnv, secrets },
        );
        if (!mergeRes.ok) {
          const detail = redactSecrets(formatCommandOutput(mergeRes, 400), secrets);
          const errorMsg = `PR #${prNumber} (${headRefName}): failed to auto-merge: ${detail}`;
          console.warn(errorMsg);
          errors.push(errorMsg);
          continue;
        }
        console.log(
          `Auto-merged clean backport PR #${prNumber} (${headRefName}, ${headVersion}) onto ${targetBranch}.`,
        );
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
          const detail = redactSecrets(formatCommandOutput(rerunRes, 400), secrets);
          const errorMsg = `PR #${prNumber} (${headRefName}): failed to rerun CI run ${decision.runId}: ${detail}`;
          console.warn(errorMsg);
          errors.push(errorMsg);
        } else {
          console.log(`Triggered --failed rerun for backport PR #${prNumber} CI run ${decision.runId}.`);
          rerunIds.push(decision.runId);
        }
        continue;
      }

      console.log(`Backport PR #${prNumber} (${headRefName}): ${decision.action} (${decision.reason}).`);
    } catch (err) {
      const msg = redactSecrets(err?.message || String(err), secrets);
      console.warn(`Backport PR #${prNumber}: error during reconciliation: ${msg}`);
      errors.push(`PR #${prNumber}: ${msg}`);
    }
  }

  return { merged, rerunIds, errors, latestNpmMeta };
}

function formatAttentionIssueBody({
  repoSlug,
  branch,
  version,
  headSha,
  npmTag,
  reason,
  runId,
  distTagValue,
  errorDetail,
  pkgName = '',
}) {
  const marker = buildAttentionIssueMarker(branch, version);
  const stateMarker = buildAttentionStateMarker({ branch, version, headSha, reason, runId, distTagValue });
  const unknownStageGuidance =
    reason === 'stage-publish-outcome-unknown'
      ? `- Action required: \`Stage publish to npm\` started before failing or being cancelled, so npm may already hold an unapproved staged release. Run \`npm stage list ${pkgName || '<package>'}\` and approve or reject the staged version before retrying.`
      : '';
  return [
    marker,
    stateMarker,
    ATTENTION_COMMENT_MARKER,
    `Automated LTS release reconciliation detected an issue for \`${branch}\` version \`${version}\` (\`${String(headSha || '').slice(0, 10) || 'unknown'}\`, npm dist-tag \`${npmTag}\`).`,
    '',
    `- Reason: \`${reason}\``,
    runId ? `- Related workflow run: https://github.com/${repoSlug}/actions/runs/${runId}` : '',
    `- Current npm \`${npmTag}\`: \`${distTagValue || 'missing'}\``,
    unknownStageGuidance,
    errorDetail ? `- Error detail: \`${errorDetail.replaceAll('`', "'")}\`` : '',
    '',
    'Reconciliation stopped automatically retrying to avoid masking a non-transient failure.',
  ]
    .filter(Boolean)
    .join('\n');
}

function reportBranchAttention({
  repoSlug,
  branch,
  version,
  headSha,
  npmTag,
  reason,
  runId,
  distTagValue,
  errorDetail,
  pkgName = '',
  ghEnv,
  secrets,
  dryRun,
  errors,
}) {
  const titlePrefix = `LTS release ${branch} (${version}) needs attention`;
  const title = `⚠️ ${titlePrefix}: ${reason}`;
  const body = formatAttentionIssueBody({
    repoSlug,
    branch,
    version,
    headSha,
    npmTag,
    reason,
    runId,
    distTagValue,
    errorDetail,
    pkgName,
  });
  const issueRes = createOrUpdateAttentionIssue({
    repoSlug,
    title,
    body,
    marker: buildAttentionIssueMarker(branch, version),
    titlePrefix: `⚠️ ${titlePrefix}`,
    ghEnv,
    secrets,
    dryRun,
  });
  if (!issueRes.ok && issueRes.error) {
    errors.push(`${branch}: ${issueRes.error}`);
  }
}

export async function reconcileLtsReleases(options = {}) {
  const repoRoot = options.repoRoot || REPO_ROOT;
  const env = options.env || process.env;
  const dryRun = options.dryRun ?? env.DRY_RUN === 'true';
  const branchFilter = String(options.branchFilter ?? (env.TARGET_BRANCH_FILTER || 'all')).trim() || 'all';
  if (!SAFE_BRANCH_FILTER_VALUES.has(branchFilter)) {
    throw new Error(`Invalid TARGET_BRANCH_FILTER "${branchFilter}"`);
  }
  const runV9Backport = parseBooleanFlag(options.runV9Backport ?? env.RUN_V9_BACKPORT, true);
  const ghToken = options.ghToken ?? (env.GH_TOKEN || env.GITHUB_TOKEN || '');
  const secrets = ghToken ? [ghToken] : [];
  const ghEnv = { ...env, ...(ghToken ? { GH_TOKEN: ghToken } : {}) };
  const config = options.config || loadConfig(options.configPath || resolveConfigPath(SCRIPT_DIR));
  const repoSlug = options.repoSlug || resolveRepoSlug(repoRoot, env);
  if (!repoSlug) {
    throw new Error('Could not resolve GitHub repository slug');
  }

  const reconcileCfg = config.reconcile || {};
  const maxRerunAttempts = Number(reconcileCfg.maxRerunAttempts ?? DEFAULT_MAX_RERUN_ATTEMPTS);
  const publishGraceMs = Number(reconcileCfg.publishGraceMinutes ?? 30) * 60 * 1000;
  const recentCommitGraceMs = Number(reconcileCfg.recentCommitGraceSeconds ?? 120) * 1000;
  const nowMs = options.nowMs ?? Date.now();

  const rootPkg = options.pkgName
    ? { name: options.pkgName }
    : readJsonFromGitRef(repoRoot, 'origin/main', 'package.json');
  const pkgName = rootPkg?.name || '@capgo/capacitor-updater';
  let existingTags;
  let tagObjects = new Map();
  if (options.existingTags) {
    existingTags = options.existingTags;
  } else {
    const liveTagRefs = fetchLiveRemoteTagRefs(repoSlug, ghEnv, secrets);
    existingTags = liveTagRefs.tags;
    tagObjects = liveTagRefs.tagObjects;
  }
  const errors = [];

  const fetchNpmMetadataFn = options.fetchNpmMetadata || fetchNpmPackageMetadata;
  let npmMeta = null;
  let npmMetaError = null;
  try {
    npmMeta = await fetchNpmMetadataFn(pkgName);
    if (!isUsableNpmMetadata(npmMeta)) {
      throw new Error(`Malformed npm registry metadata for ${pkgName}`);
    }
  } catch (err) {
    npmMeta = null;
    npmMetaError = err;
    console.warn(
      `Warning: failed to fetch npm metadata for ${pkgName} before Phase 1: ${redactSecrets(err?.message || String(err), secrets)}`,
    );
  }

  // Phase 1: Reconcile open automated v9 -> v8 backport PRs
  let mergedPrOntoV8 = null;
  let phase1Ran = false;
  if (shouldReconcileV9BackportPrs(branchFilter, runV9Backport)) {
    phase1Ran = true;
    try {
      const prOutcome = await (options.reconcilePrs || reconcileOpenBackportPrs)({
        repoRoot,
        repoSlug,
        config,
        existingTags,
        ghEnv,
        secrets,
        dryRun,
        maxRerunAttempts,
        npmMeta,
        pkgName,
        fetchNpmMetadata: fetchNpmMetadataFn,
      });
      if (isUsableNpmMetadata(prOutcome?.latestNpmMeta)) {
        npmMeta = prOutcome.latestNpmMeta;
      }
      if (Array.isArray(prOutcome?.errors) && prOutcome.errors.length > 0) {
        errors.push(...prOutcome.errors);
      }
      if (prOutcome?.merged && !dryRun) {
        mergedPrOntoV8 = prOutcome.merged;
        console.log(`Merged PR #${prOutcome.merged} onto v8; continuing to remaining LTS branches.`);
      }
    } catch (err) {
      const msg = redactSecrets(err?.message || String(err), secrets);
      console.warn(`Phase 1 backport PR reconciliation failed: ${msg}`);
      errors.push(`phase1: ${msg}`);
    }
  } else if (branchFilter === 'all' || branchFilter === 'v8') {
    console.log('Skipping Phase 1 backport PR reconciliation (RUN_V9_BACKPORT=false).');
  }

  // Phase 2: Reconcile LTS branch tags and npm dist-tags
  const orderedBranches = ['v8', 'v7', 'v6', 'v5'].filter(
    (b) => config.targets?.[b] && (branchFilter === 'all' || branchFilter === b),
  );
  const remainingBranches = orderedBranches.filter((branch) => !(mergedPrOntoV8 && branch === 'v8'));
  if (phase1Ran && remainingBranches.length > 0) {
    try {
      const refreshedNpmMeta = await fetchNpmMetadataFn(pkgName);
      if (!isUsableNpmMetadata(refreshedNpmMeta)) {
        throw new Error(`Malformed npm registry metadata for ${pkgName}`);
      }
      npmMeta = refreshedNpmMeta;
      npmMetaError = null;
    } catch (err) {
      npmMeta = null;
      npmMetaError = err;
      console.warn(
        `Warning: failed to refresh npm metadata for ${pkgName} before Phase 2: ${redactSecrets(err?.message || String(err), secrets)}`,
      );
    }
  }
  if (remainingBranches.length > 0 && npmMetaError) {
    throw npmMetaError;
  }
  if (remainingBranches.length > 0 && (!npmMeta || !isUsableNpmMetadata(npmMeta))) {
    throw new Error(`Malformed npm registry metadata for ${pkgName}`);
  }
  const fetchRemoteTagInfoFn = options.fetchRemoteTagInfo || fetchRemoteTagInfo;

  const results = [];
  for (const branch of orderedBranches) {
    if (mergedPrOntoV8 && branch === 'v8') {
      console.log(`v8: skipping Phase 2 (just merged PR #${mergedPrOntoV8}; awaiting push-triggered Bump version).`);
      continue;
    }
    const targetCfg = config.targets[branch];
    const npmTag = targetCfg.npmTag;
    const expectedMajor = targetCfg.major ?? parseMajorFromBranch(branch);

    if (options.reconcileBranch) {
      try {
        const customDecision = await options.reconcileBranch({
          branch,
          targetCfg,
          npmTag,
          expectedMajor,
          npmMeta,
          nowMs,
          maxRerunAttempts,
          publishGraceMs,
          recentCommitGraceMs,
          dryRun,
        });
        if (customDecision) {
          results.push(customDecision);
        }
      } catch (err) {
        const msg = redactSecrets(err?.message || String(err), secrets);
        console.warn(`${branch}: reconciliation failed: ${msg}`);
        errors.push(`${branch}: ${msg}`);
      }
      continue;
    }

    let headSha = '';
    let version = '';
    try {
      const headShaRes = runGit(['rev-parse', `origin/${branch}`], { cwd: repoRoot });
      if (!headShaRes.ok) {
        throw new Error(`Could not resolve origin/${branch} SHA`);
      }
      headSha = headShaRes.stdout.trim();
      const headCommittedAtMs = getCommitTimestampMs(repoRoot, `origin/${branch}`);
      const branchPkg = readJsonFromGitRef(repoRoot, `origin/${branch}`, 'package.json');
      version = branchPkg?.version || '';
      const validVersion = isVersionMatchingMajor(version, expectedMajor);
      let matchingTagNames = validVersion
        ? getVersionTagNames(version).filter((tagName) => existingTags.has(tagName))
        : [];
      let tagExists = matchingTagNames.length > 0;
      let tagCommitByName = {};
      let tagCommitSha = '';
      let tagConflict = false;
      let tagCreatedAtMs = tagExists ? Math.max(0, ...matchingTagNames.map((t) => getTagCreatedAtMs(repoRoot, t))) : 0;

      let bumpRuns = [];
      let publishRuns = [];
      if (validVersion) {
        const published = Object.hasOwn(npmMeta.versions, version);
        const channel = inspectTargetNpmChannel({
          distTags: npmMeta.distTags,
          npmTag,
          expectedMajor,
        });
        const distTagVersion = channel.version;
        const channelInvalid = channel.present && !channel.valid;
        const distTagStrictlyNewer = Boolean(
          !published && channel.present && channel.valid && compareSemver(distTagVersion, version) > 0,
        );
        const hasNewerPublishedSameMajor = Boolean(
          !published &&
          expectedMajor != null &&
          Object.keys(npmMeta.versions).some((ver) => {
            const parsed = parseVersionTriple(ver);
            return parsed && parsed[0] === Number(expectedMajor) && compareSemver(ver, version) > 0;
          }),
        );
        if (published && !tagExists && !channel.malformed) {
          const liveTags = fetchLiveReleaseTags({
            repoSlug,
            version,
            ghEnv,
            secrets,
            fetchTagInfo: fetchRemoteTagInfoFn,
          });
          if (liveTags.tagExists) {
            matchingTagNames = liveTags.tagNames;
            tagExists = true;
            tagCommitByName = liveTags.tagCommitByName;
            tagCommitSha = liveTags.tagCommitSha;
            tagConflict = liveTags.tagConflict;
            for (const tagName of liveTags.tagNames) {
              existingTags.add(tagName);
            }
            tagCreatedAtMs = Math.max(0, ...matchingTagNames.map((t) => getTagCreatedAtMs(repoRoot, t)));
          }
        }
        if (!channelInvalid && !distTagStrictlyNewer && !hasNewerPublishedSameMajor && !(published && !tagExists)) {
          if (!tagExists) {
            const payload = runGhJson(
              [
                'api',
                `repos/${repoSlug}/actions/workflows/bump_version.yml/runs?branch=${encodeURIComponent(branch)}&per_page=20`,
              ],
              { env: ghEnv, secrets },
            );
            bumpRuns = (payload?.workflow_runs || []).filter((r) => r.head_sha === headSha);
            for (const run of bumpRuns) {
              if (FAILED_RUN_CONCLUSIONS.has(String(run.conclusion || '').toLowerCase())) {
                run.failedJobs = summarizeRunJobs(repoSlug, run.id, ghEnv, secrets);
              }
            }
            if (String(pickLatestRun(bumpRuns)?.conclusion || '').toLowerCase() === 'success') {
              const liveTags = fetchLiveReleaseTags({
                repoSlug,
                version,
                ghEnv,
                secrets,
                fetchTagInfo: fetchRemoteTagInfoFn,
              });
              if (liveTags.tagExists) {
                matchingTagNames = liveTags.tagNames;
                tagExists = true;
                tagCommitByName = liveTags.tagCommitByName;
                tagCommitSha = liveTags.tagCommitSha;
                tagConflict = liveTags.tagConflict;
                for (const tagName of liveTags.tagNames) {
                  existingTags.add(tagName);
                }
                tagCreatedAtMs = Math.max(0, ...matchingTagNames.map((t) => getTagCreatedAtMs(repoRoot, t)));
              }
            }
          }
          if (tagExists) {
            const distTagCurrent = isDistTagSatisfyingVersion({
              distTagVersion: channel.valid ? distTagVersion : '',
              version,
              expectedMajor,
            });
            const shouldResolveTagCommits =
              matchingTagNames.length > 1 || ((!published || !distTagCurrent) && !(published && channelInvalid));
            if (shouldResolveTagCommits) {
              const resolved = resolveTagCommitsForMatchingNames({
                repoSlug,
                repoRoot,
                tagNames: matchingTagNames,
                tagObjects,
                initialTagCommitByName: tagCommitByName,
                ghEnv,
                secrets,
                fetchTagInfo: options.fetchRemoteTagInfo,
              });
              tagCommitByName = resolved.tagCommitByName;
              tagCommitSha = resolved.tagCommitSha;
              tagConflict = resolved.tagConflict;
            }
            if ((!published || !distTagCurrent) && !(published && channelInvalid) && !tagConflict) {
              const seenRunIds = new Set();
              for (const tagName of getVersionTagNames(version)) {
                const publishRunPages = runGhPaginatedArray(
                  `repos/${repoSlug}/actions/workflows/build.yml/runs?branch=${encodeURIComponent(tagName)}&per_page=100`,
                  { env: ghEnv, secrets },
                );
                const branchRuns = publishRunPages.flatMap((page) =>
                  Array.isArray(page?.workflow_runs) ? page.workflow_runs : [],
                );
                for (const run of branchRuns) {
                  const runBranch = String(run?.head_branch ?? run?.headBranch ?? '');
                  if (runBranch !== tagName) {
                    continue;
                  }
                  const runId = String(run?.id ?? '');
                  if (runId && seenRunIds.has(runId)) {
                    continue;
                  }
                  if (runId) {
                    seenRunIds.add(runId);
                  }
                  publishRuns.push(run);
                }
              }
              for (const run of publishRuns) {
                const inspected = inspectPublishRunJobs(repoSlug, run.id, ghEnv, secrets);
                run.stageSucceeded = inspected.stageSucceeded;
                run.stageSucceededAtMs = inspected.stageSucceededAtMs;
                run.stageOutcomeUnknown = inspected.stageOutcomeUnknown;
                run.failedJobs = inspected.failedJobs;
              }
              if (publishRuns.length === 0 && bumpRuns.length === 0) {
                const bumpPayload = runGhJson(
                  [
                    'api',
                    `repos/${repoSlug}/actions/workflows/bump_version.yml/runs?branch=${encodeURIComponent(branch)}&per_page=20`,
                  ],
                  { env: ghEnv, secrets },
                );
                bumpRuns = (bumpPayload?.workflow_runs || []).filter((r) => r.head_sha === headSha);
              }
            }
          }
        }
      }

      const decision = evaluateBranchReleaseState(
        {
          branch,
          expectedMajor,
          npmTag,
          headSha,
          headCommittedAtMs,
          version,
          tagExists,
          tagNames: matchingTagNames,
          tagCommitByName,
          tagCommitSha,
          tagConflict,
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

      if (
        decision.action === 'rerun-failed-bump' ||
        decision.action === 'rerun-failed-publish' ||
        decision.action === 'rerun-publish'
      ) {
        const liveNpmCheck = await verifyLiveNpmForBranchMutation({
          pkgName,
          version,
          expectedMajor,
          npmTag,
          tagExists,
          tagConflict,
          checkLiveTagState: () =>
            fetchLiveReleaseTags({
              repoSlug,
              version,
              ghEnv,
              secrets,
              fetchTagInfo: fetchRemoteTagInfoFn,
            }),
          fetchNpmMetadata: fetchNpmMetadataFn,
        });
        if (liveNpmCheck.liveNpmMeta) {
          npmMeta = liveNpmCheck.liveNpmMeta;
        }
        if (!liveNpmCheck.ok) {
          const updatedDecision = {
            action: liveNpmCheck.action,
            reason: liveNpmCheck.reason,
            branch,
            version,
            headSha,
            runId: decision.runId,
          };
          results[results.length - 1] = updatedDecision;
          console.log(`${branch} (${version}): skipping ${decision.action} (${liveNpmCheck.reason}).`);
          if (liveNpmCheck.action === 'open-issue') {
            reportBranchAttention({
              repoSlug,
              branch,
              version,
              headSha,
              npmTag,
              reason: liveNpmCheck.reason,
              runId: decision.runId,
              distTagValue: npmMeta?.distTags?.[npmTag],
              ghEnv,
              secrets,
              dryRun,
              errors,
            });
          }
          continue;
        }
        if (decision.action === 'rerun-failed-publish' || decision.action === 'rerun-publish') {
          const selectedTagName = decision.runTagName || version;
          const liveTagCheck = verifyLiveTagForPublishRetry({
            repoSlug,
            version,
            selectedRunTagName: selectedTagName,
            selectedRunHeadSha: decision.runHeadSha,
            ghEnv,
            secrets,
            fetchTagInfo: fetchRemoteTagInfoFn,
          });
          if (!liveTagCheck.ok) {
            const failReason = liveTagCheck.reason || 'publish-tag-sha-mismatch';
            const mismatchDecision = {
              action: 'open-issue',
              reason: failReason,
              branch,
              version,
              headSha,
              tagCommitSha: liveTagCheck.liveTagCommitSha,
              runId: decision.runId,
            };
            results[results.length - 1] = mismatchDecision;
            let detail;
            if (failReason === 'conflicting-release-tags') {
              detail = `Release tags for ${version} point to conflicting commits (${String(liveTagCheck.liveTagCommitSha || '').slice(0, 10)} vs ${String(liveTagCheck.siblingTagCommitSha || 'unknown').slice(0, 10)})`;
            } else if (liveTagCheck.liveTagCommitSha) {
              detail = `Live tag ${selectedTagName} now points to ${liveTagCheck.liveTagCommitSha.slice(0, 10)}, not selected run SHA ${String(decision.runHeadSha || '').slice(0, 10)}`;
            } else {
              detail = `Live tag ${selectedTagName} is missing or changed before publish retry`;
            }
            console.warn(`${branch} (${version}): skipping publish rerun of ${decision.runId}: ${detail}.`);
            reportBranchAttention({
              repoSlug,
              branch,
              version,
              headSha,
              npmTag,
              reason: failReason,
              runId: decision.runId,
              distTagValue: npmMeta.distTags?.[npmTag],
              errorDetail: detail,
              ghEnv,
              secrets,
              dryRun,
              errors,
            });
            continue;
          }
        }
        if (decision.action === 'rerun-failed-bump') {
          const liveBumpCheck = verifyLiveBranchForBumpAction({
            action: decision.action,
            repoSlug,
            branch,
            version,
            expectedHeadSha: headSha,
            ghEnv,
            secrets,
            fetchBranchHeadSha: options.fetchBranchHeadSha,
            fetchTagInfo: options.fetchRemoteTagInfo || fetchRemoteTagInfo,
            fetchBumpRuns: options.fetchBumpRuns,
          });
          if (!liveBumpCheck.ok) {
            results[results.length - 1] = { action: 'wait', reason: liveBumpCheck.reason, branch, version, headSha };
            console.log(`${branch} (${version}): deferring ${decision.action} (${liveBumpCheck.reason}).`);
            continue;
          }
        }
        const isFullRerun = decision.action === 'rerun-publish';
        const kind = decision.action === 'rerun-failed-bump' ? 'Bump version' : 'Build and publish';
        if (dryRun) {
          console.log(
            `[dry-run] Would rerun ${isFullRerun ? 'cancelled' : 'failed'} ${kind} run ${decision.runId} (attempt ${decision.runAttempt}) for ${branch} (${version}).`,
          );
          continue;
        }
        const rerunArgs = isFullRerun
          ? ['run', 'rerun', decision.runId, '--repo', repoSlug]
          : ['run', 'rerun', decision.runId, '--repo', repoSlug, '--failed'];
        const rerunRes = runCmd('gh', rerunArgs, {
          env: ghEnv,
          secrets,
        });
        if (!rerunRes.ok) {
          const detail = redactSecrets(formatCommandOutput(rerunRes, 500), secrets);
          const errorMsg = `${branch}: failed to rerun ${kind} run ${decision.runId}: ${detail}`;
          console.warn(errorMsg);
          errors.push(errorMsg);
          reportBranchAttention({
            repoSlug,
            branch,
            version,
            headSha,
            npmTag,
            reason: 'rerun-rejected',
            runId: decision.runId,
            distTagValue: npmMeta.distTags?.[npmTag],
            errorDetail: detail,
            ghEnv,
            secrets,
            dryRun,
            errors,
          });
          continue;
        }
        console.log(
          `Triggered ${isFullRerun ? 'full' : '--failed'} rerun for ${branch} (${version}) ${kind} run ${decision.runId}.`,
        );
        continue;
      }

      if (decision.action === 'dispatch-bump') {
        const liveNpmCheck = await verifyLiveNpmForBranchMutation({
          pkgName,
          version,
          expectedMajor,
          npmTag,
          tagExists,
          tagConflict,
          checkLiveTagState: () =>
            fetchLiveReleaseTags({
              repoSlug,
              version,
              ghEnv,
              secrets,
              fetchTagInfo: fetchRemoteTagInfoFn,
            }),
          fetchNpmMetadata: fetchNpmMetadataFn,
        });
        if (liveNpmCheck.liveNpmMeta) {
          npmMeta = liveNpmCheck.liveNpmMeta;
        }
        if (!liveNpmCheck.ok) {
          const updatedDecision = {
            action: liveNpmCheck.action,
            reason: liveNpmCheck.reason,
            branch,
            version,
            headSha,
          };
          results[results.length - 1] = updatedDecision;
          console.log(`${branch} (${version}): skipping ${decision.action} (${liveNpmCheck.reason}).`);
          if (liveNpmCheck.action === 'open-issue') {
            reportBranchAttention({
              repoSlug,
              branch,
              version,
              headSha,
              npmTag,
              reason: liveNpmCheck.reason,
              distTagValue: npmMeta?.distTags?.[npmTag],
              ghEnv,
              secrets,
              dryRun,
              errors,
            });
          }
          continue;
        }
        const liveBumpCheck = verifyLiveBranchForBumpAction({
          action: decision.action,
          repoSlug,
          branch,
          version,
          expectedHeadSha: headSha,
          ghEnv,
          secrets,
          fetchBranchHeadSha: options.fetchBranchHeadSha,
          fetchTagInfo: options.fetchRemoteTagInfo || fetchRemoteTagInfo,
          fetchBumpRuns: options.fetchBumpRuns,
        });
        if (!liveBumpCheck.ok) {
          results[results.length - 1] = { action: 'wait', reason: liveBumpCheck.reason, branch, version, headSha };
          console.log(`${branch} (${version}): deferring ${decision.action} (${liveBumpCheck.reason}).`);
          continue;
        }
        if (dryRun) {
          console.log(`[dry-run] Would dispatch bump_version.yml on ${branch} (${version}, ${headSha.slice(0, 8)}).`);
          continue;
        }
        const dispatchRes = runCmd('gh', ['workflow', 'run', 'bump_version.yml', '--repo', repoSlug, '--ref', branch], {
          env: ghEnv,
          secrets,
        });
        if (!dispatchRes.ok) {
          const detail = redactSecrets(formatCommandOutput(dispatchRes, 500), secrets);
          const errorMsg = `${branch}: failed to dispatch bump_version.yml: ${detail}`;
          console.warn(errorMsg);
          errors.push(errorMsg);
          reportBranchAttention({
            repoSlug,
            branch,
            version,
            headSha,
            npmTag,
            reason: 'dispatch-bump-failed',
            distTagValue: npmMeta.distTags?.[npmTag],
            errorDetail: detail,
            ghEnv,
            secrets,
            dryRun,
            errors,
          });
          continue;
        }
        console.log(`Dispatched bump_version.yml on ${branch} (${version}, ${headSha.slice(0, 8)}).`);
        continue;
      }

      if (decision.action === 'open-issue') {
        const errorDetail =
          decision.reason === 'publish-tag-sha-mismatch' && decision.tagCommitSha
            ? `Expected publish run head_sha to match peeled tag commit ${decision.tagCommitSha.slice(0, 10)}`
            : undefined;
        reportBranchAttention({
          repoSlug,
          branch,
          version,
          headSha,
          npmTag,
          reason: decision.reason,
          runId: decision.runId,
          distTagValue: npmMeta.distTags?.[npmTag],
          errorDetail,
          pkgName,
          ghEnv,
          secrets,
          dryRun,
          errors,
        });
      }
    } catch (err) {
      const msg = redactSecrets(err?.message || String(err), secrets);
      console.warn(`${branch} (${version || 'unknown'}): error during reconciliation: ${msg}`);
      errors.push(`${branch}: ${msg}`);
    }
  }

  if (errors.length > 0) {
    throw new Error(`LTS reconciliation completed with ${errors.length} error(s):\n- ${errors.join('\n- ')}`);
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
      if (val === undefined) {
        throw new Error('--branch requires a value (all|v5|v6|v7|v8)');
      }
      const normalized = String(val).trim();
      if (!normalized || !SAFE_BRANCH_FILTER_VALUES.has(normalized)) {
        throw new Error(`Invalid --branch value "${val}" (expected all|v5|v6|v7|v8)`);
      }
      branchFilter = normalized;
      i += 1;
    } else if (arg.startsWith('--branch=')) {
      const val = arg.slice('--branch='.length);
      const normalized = val.trim();
      if (!normalized || !SAFE_BRANCH_FILTER_VALUES.has(normalized)) {
        throw new Error(`Invalid --branch value "${val}" (expected all|v5|v6|v7|v8)`);
      }
      branchFilter = normalized;
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return { dryRun, branchFilter, selfTest };
}

function runSelfTest() {
  return runSelfTestAsync();
}

async function runSelfTestAsync() {
  // 1. compareSemver
  assert.equal(compareSemver('8.54.12', '8.54.11'), 1);
  assert.equal(compareSemver('8.54.11', '8.54.11'), 0);
  assert.equal(compareSemver('7.54.14', '7.54.19'), -1);
  assert.throws(() => compareSemver('invalid', '8.0.0'));

  // 1b. parseBooleanFlag / shouldReconcileV9BackportPrs / major helpers
  assert.equal(parseBooleanFlag(undefined, true), true);
  assert.equal(parseBooleanFlag('', true), true);
  assert.equal(parseBooleanFlag('false', true), false);
  assert.equal(parseBooleanFlag('true', false), true);
  assert.equal(parseBooleanFlag(false, true), false);
  assert.throws(() => parseBooleanFlag('maybe', true));
  assert.equal(shouldReconcileV9BackportPrs('all', false), false);
  assert.equal(shouldReconcileV9BackportPrs('v8', false), false);
  assert.equal(shouldReconcileV9BackportPrs('all', true), true);
  assert.equal(shouldReconcileV9BackportPrs('v8', true), true);
  assert.equal(shouldReconcileV9BackportPrs('v7', true), false);
  assert.equal(isVersionMatchingMajor('8.54.12', 8), true);
  assert.equal(isVersionMatchingMajor('9.1.0', 8), false);
  assert.equal(isVersionMatchingMajor('invalid', 8), false);
  assert.equal(isDistTagSatisfyingVersion({ distTagVersion: '9.1.0', version: '8.54.12', expectedMajor: 8 }), false);
  assert.equal(isDistTagSatisfyingVersion({ distTagVersion: '8.54.12', version: '8.54.12', expectedMajor: 8 }), true);
  assert.equal(isDistTagSatisfyingVersion({ distTagVersion: '8.54.11', version: '8.54.12', expectedMajor: 8 }), false);

  // 1c. collectTouchedPaths / selectPrCiRun / tallyCommitStatuses
  assert.deepEqual(
    collectTouchedPaths([{ filename: 'notes.txt', previous_filename: '.github/workflows/test.yml' }, 'package.json']),
    ['notes.txt', '.github/workflows/test.yml', 'package.json'],
  );
  const matchingRun = {
    id: 202,
    event: 'pull_request',
    head_sha: 'a'.repeat(40),
    head_branch: 'backport/v9-to-v8-12345678',
    head_repository: { full_name: 'Cap-go/capacitor-updater' },
    created_at: '2026-12-30T10:00:00Z',
    pull_requests: [{ number: 1200, head: { ref: 'backport/v9-to-v8-12345678' }, base: { ref: 'v8' } }],
  };
  assert.equal(
    selectPrCiRun(
      [
        { ...matchingRun, id: 200, event: 'workflow_dispatch' },
        {
          ...matchingRun,
          id: 201,
          pull_requests: [{ number: 1200, head: { ref: 'backport/v9-to-v8-12345678' }, base: { ref: 'main' } }],
        },
        {
          ...matchingRun,
          id: 203,
          pull_requests: [{ number: 9999, head: { ref: 'backport/v9-to-v8-12345678' }, base: { ref: 'v8' } }],
        },
        { ...matchingRun, id: 204, pull_requests: [] },
        matchingRun,
      ],
      {
        prNumber: 1200,
        headSha: 'a'.repeat(40),
        headRefName: 'backport/v9-to-v8-12345678',
        baseRefName: 'v8',
        repoSlug: 'Cap-go/capacitor-updater',
      },
    )?.id,
    202,
  );
  assert.deepEqual(tallyCommitStatuses([{ state: 'pending', total_count: 0, statuses: [] }]), {
    failingChecks: 0,
    pendingChecks: 0,
  });
  assert.deepEqual(
    tallyCommitStatuses([
      { statuses: [{ context: 'ci/a', state: 'success', updated_at: '2026-12-30T01:00:00Z' }] },
      {
        statuses: [
          { context: 'ci/b', state: 'failure', updated_at: '2026-12-30T02:00:00Z' },
          { context: 'ci/c', state: 'pending', updated_at: '2026-12-30T02:00:00Z' },
        ],
      },
    ]),
    { failingChecks: 1, pendingChecks: 1 },
  );
  // Conservative same-timestamp tie-breaking
  assert.deepEqual(
    tallyCommitStatuses([
      { statuses: [{ id: 12, context: 'ci/tie', state: 'failure', updated_at: '2026-12-30T02:00:00Z' }] },
      { statuses: [{ id: 11, context: 'ci/tie', state: 'success', updated_at: '2026-12-30T02:00:00Z' }] },
    ]),
    { failingChecks: 1, pendingChecks: 0 },
  );
  assert.deepEqual(
    tallyCommitStatuses([
      { statuses: [{ id: 11, context: 'ci/tie', state: 'success', updated_at: '2026-12-30T02:00:00Z' }] },
      { statuses: [{ id: 12, context: 'ci/tie', state: 'failure', updated_at: '2026-12-30T02:00:00Z' }] },
    ]),
    { failingChecks: 1, pendingChecks: 0 },
  );
  assert.deepEqual(
    tallyCommitStatuses([
      { statuses: [{ id: 11, context: 'ci/tie', state: 'failure', updated_at: '2026-12-30T02:00:00Z' }] },
      { statuses: [{ id: 12, context: 'ci/tie', state: 'success', updated_at: '2026-12-30T02:00:00Z' }] },
    ]),
    { failingChecks: 0, pendingChecks: 0 },
  );
  assert.deepEqual(
    tallyCommitStatuses([
      { statuses: [{ context: 'ci/tie', state: 'failure', updated_at: '2026-12-30T02:00:00Z' }] },
      { statuses: [{ context: 'ci/tie', state: 'success', updated_at: '2026-12-30T02:00:00Z' }] },
    ]),
    { failingChecks: 1, pendingChecks: 0 },
  );
  assert.throws(() => listExistingTags('/nonexistent-git-dir-for-self-test'));

  // 2. isTransientFlakeFailure
  assert.equal(isTransientFlakeFailure([]), false);
  assert.equal(
    isTransientFlakeFailure([
      {
        name: 'test / iOS example app Maestro edge case / edge-network-drop',
        steps: [
          { name: 'Run edge case Maestro flows', conclusion: 'failure' },
          { name: 'Upload edge case Maestro artifacts', conclusion: 'failure' },
        ],
      },
      {
        name: 'test / iOS example app Maestro smoke / manual-zip',
        steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }],
      },
    ]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([
      {
        name: 'iOS example app Maestro smoke / manual-zip-config-guards',
        steps: [{ name: 'Run Maestro smoke tests', conclusion: 'failure' }],
      },
    ]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([{ name: 'test / iOS example app Maestro live update / always', steps: [] }]),
    true,
  );
  assert.equal(
    isTransientFlakeFailure([
      { name: 'test / iOS example app Maestro live update / always', conclusion: 'cancelled', steps: [] },
    ]),
    false,
  );
  assert.equal(
    isTransientFlakeFailure([
      {
        name: 'Bump version and create tag',
        steps: [{ name: 'Tag existing version on LTS branches', conclusion: 'failure' }],
      },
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
      {
        name: 'test / iOS example app Maestro smoke / manual-zip',
        steps: [{ name: 'Install dependencies', conclusion: 'failure' }],
      },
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
      {
        name: 'test / iOS example app Maestro smoke / manual-zip',
        steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }],
      },
      { name: 'test / check:wiring / ubuntu-latest', steps: [{ name: 'Check wiring', conclusion: 'failure' }] },
    ]),
    false,
  );

  // 2b. classifyPublishRunFailure
  for (const stepName of [
    'Pick npm dist-tag',
    'Require release tag to match package version',
    'Check plugin wiring',
    'Build',
  ]) {
    assert.deepEqual(
      classifyPublishRunFailure(
        [{ conclusion: 'failure', steps: [{ name: stepName, conclusion: 'failure' }] }],
        'failure',
      ),
      {
        retryable: false,
        mode: null,
        stageSucceeded: false,
        stageOutcomeUnknown: false,
        reason: 'publish-deterministic-failure',
      },
    );
  }
  assert.deepEqual(
    classifyPublishRunFailure(
      [
        {
          conclusion: 'failure',
          steps: [
            {
              name: 'Install npm CLI for staged publishing',
              conclusion: 'failure',
              started_at: '2026-12-30T10:00:00Z',
            },
            { name: 'Stage publish to npm', conclusion: 'skipped', started_at: null },
          ],
        },
      ],
      'failure',
    ),
    {
      retryable: true,
      mode: 'failed',
      stageSucceeded: false,
      stageOutcomeUnknown: false,
      reason: 'transient-publish-failure',
    },
  );
  for (const stepConclusion of ['cancelled', 'failure', 'timed_out']) {
    assert.deepEqual(
      classifyPublishRunFailure(
        [
          {
            conclusion: stepConclusion,
            steps: [
              {
                name: 'Stage publish to npm',
                conclusion: stepConclusion,
                started_at: '2026-12-30T10:00:00Z',
              },
            ],
          },
        ],
        stepConclusion,
      ),
      {
        retryable: false,
        mode: null,
        stageSucceeded: false,
        stageOutcomeUnknown: true,
        reason: 'stage-publish-outcome-unknown',
      },
    );
  }
  assert.deepEqual(
    classifyPublishRunFailure(
      [
        {
          conclusion: 'cancelled',
          steps: [{ name: 'Stage publish to npm', conclusion: 'cancelled', started_at: null }],
        },
      ],
      'cancelled',
    ),
    {
      retryable: true,
      mode: 'full',
      stageSucceeded: false,
      stageOutcomeUnknown: false,
      reason: 'publish-cancelled',
    },
  );
  assert.deepEqual(classifyPublishRunFailure([], 'cancelled'), {
    retryable: true,
    mode: 'full',
    stageSucceeded: false,
    stageOutcomeUnknown: false,
    reason: 'publish-cancelled',
  });

  // 3. evaluateBackportPrForReconcile
  const srcSha = '1234567890abcdef1234567890abcdef12345678';
  const basePr = {
    number: 1200,
    authorLogin: BOT_NAME,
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
      authorLogin: BOT_NAME,
      authorName: BOT_NAME,
      authorEmail: BOT_EMAIL,
      committerLogin: BOT_NAME,
      committerName: BOT_NAME,
      committerEmail: BOT_EMAIL,
    },
    changedFiles: ['android/consumer-rules.pro', 'package.json'],
    fetchedFilesCount: 2,
    changedFilesCount: 2,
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
    allowedPrAuthors: new Set([BOT_NAME]),
    publishedHeads: {
      [basePr.headRefName]: {
        headSha: basePr.headRefOid,
        sourceSha: srcSha,
        prNumber: String(basePr.number),
        updatedAt: '2026-12-30T10:00:00Z',
      },
    },
    queueEntries: {},
    autoMergeCleanPrs: true,
    maxRerunAttempts: 4,
    isSourceAncestorOfMain: true,
    latestCiRun: { id: 555, status: 'completed', conclusion: 'success', run_attempt: 1 },
    failedJobs: [],
    failingChecks: 0,
    pendingChecks: 0,
  };

  assert.equal(evaluateBackportPrForReconcile(basePr, baseCtx).action, 'merge');
  assert.equal(
    evaluateBackportPrForReconcile(basePr, { ...baseCtx, publishedHeads: {} }).reason,
    'unverified-published-head',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      publishedHeads: {
        [basePr.headRefName]: { headSha: 'd'.repeat(40), sourceSha: srcSha, prNumber: String(basePr.number) },
      },
    }).reason,
    'unverified-published-head',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      publishedHeads: {
        [basePr.headRefName]: {
          headSha: basePr.headRefOid,
          sourceSha: 'e'.repeat(40),
          prNumber: String(basePr.number),
        },
      },
    }).reason,
    'unverified-published-head',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      publishedHeads: {
        [basePr.headRefName]: { headSha: basePr.headRefOid, sourceSha: srcSha, prNumber: '9999' },
      },
    }).reason,
    'unverified-published-head',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, latestCloseOrReopenAtMs: Date.parse('2026-12-30T11:00:00Z') }, baseCtx)
      .reason,
    'pr-was-closed-or-reopened',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, latestCloseOrReopenAtMs: Date.parse('2026-12-30T09:00:00Z') }, baseCtx)
      .action,
    'merge',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      queueEntries: {
        [srcSha]: {
          status: 'rejected',
          reason: 'pr-closed-unmerged',
          prNumber: String(basePr.number),
          updatedAt: '2026-12-30T11:00:00Z',
        },
      },
    }).reason,
    'source-rejected',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.14' },
      { ...baseCtx, targetVersion: '8.54.13', existingTags: new Set(['8.54.15']) },
    ).reason,
    'stale-head-version',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, authorLogin: 'random-writer' }, baseCtx).reason,
    'untrusted-pr-author',
  );
  assert.equal(evaluateBackportPrForReconcile({ ...basePr, isDraft: true }, baseCtx).reason, 'draft-pr');
  assert.equal(evaluateBackportPrForReconcile({ ...basePr, commitCount: 2 }, baseCtx).reason, 'not-single-commit');
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, commit: { ...basePr.commit, parentCount: 2 } }, baseCtx).reason,
    'not-single-parent',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, commit: { ...basePr.commit, sha: 'c'.repeat(40) } }, baseCtx).reason,
    'commit-sha-mismatch',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, commit: { ...basePr.commit, authorLogin: 'spoofed', authorName: BOT_NAME, authorEmail: BOT_EMAIL } },
      baseCtx,
    ).reason,
    'not-bot-authored',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, commit: { ...basePr.commit, authorLogin: '', authorName: BOT_NAME, authorEmail: BOT_EMAIL } },
      baseCtx,
    ).reason,
    'not-bot-authored',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      {
        ...basePr,
        changedFiles: collectTouchedPaths([{ filename: 'notes.txt', previous_filename: '.github/workflows/test.yml' }]),
      },
      baseCtx,
    ).reason,
    'protected-path:.github/workflows/test.yml',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, fetchedFilesCount: 1, changedFilesCount: 2 }, baseCtx).reason,
    'changed-files-count-mismatch',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, changedFiles: ['.github/workflows/test.yml'] }, baseCtx).action,
    'skip',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, changedFiles: ['BACKPORT_CONFLICT.md'] }, baseCtx).reason,
    'conflict-marker-present',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, headVersion: '8.54.12' }, baseCtx).reason,
    'stale-head-version',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.13' },
      { ...baseCtx, existingTags: new Set(['8.54.13']) },
    ).reason,
    'version-already-tagged',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, hasChangesRequested: true }, baseCtx).reason,
    'changes-requested',
  );
  assert.equal(
    evaluateBackportPrForReconcile({ ...basePr, headRefName: 'backport/v9-to-v8-12345678-conflict' }, baseCtx).reason,
    'unmanaged-head-branch',
  );
  assert.equal(evaluateBackportPrForReconcile(basePr, { ...baseCtx, failingChecks: 1 }).reason, 'checks-failing');
  assert.equal(evaluateBackportPrForReconcile(basePr, { ...baseCtx, pendingChecks: 1 }).action, 'wait');
  assert.equal(
    evaluateBackportPrForReconcile(basePr, { ...baseCtx, autoMergeCleanPrs: false }).reason,
    'auto-merge-disabled',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 2 },
      failedJobs: [
        {
          name: 'iOS example app Maestro smoke / manual-zip',
          steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }],
        },
      ],
    }).action,
    'rerun-failed',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 4 },
      failedJobs: [
        {
          name: 'iOS example app Maestro smoke / manual-zip',
          steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }],
        },
      ],
    }).reason,
    'ci-rerun-limit-reached',
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      latestCiRun: { id: 777, status: 'completed', conclusion: 'failure', run_attempt: 1 },
      failedJobs: [
        { name: 'build_android', steps: [{ name: 'Build and test Android plugin', conclusion: 'failure' }] },
      ],
    }).reason,
    'ci-non-transient-failure',
  );

  // 4. evaluateBranchReleaseState
  const now = 1_800_000_000_000;
  const branchCtx = { nowMs: now, maxRerunAttempts: 4, publishGraceMs: 30 * 60_000, recentCommitGraceMs: 120_000 };
  const headSha = 'b'.repeat(40);

  // Wrong major version on branch or dist-tag -> open-issue (never ok or dispatch-bump)
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        expectedMajor: 8,
        npmTag: 'lts-v8',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '9.1.0',
        tagExists: false,
        bumpRuns: [],
      },
      branchCtx,
    ).reason,
    'invalid-package-version',
  );
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        expectedMajor: 8,
        npmTag: 'lts-v8',
        headSha,
        version: '8.54.12',
        tagExists: true,
        npmVersions: { '8.54.12': {} },
        npmDistTags: { 'lts-v8': '9.1.0' },
      },
      branchCtx,
    ).reason,
    'dist-tag-wrong-major',
  );
  // Missing tag: in progress -> wait
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '8.54.12',
        tagExists: false,
        bumpRuns: [{ id: 1, headSha, status: 'in_progress', conclusion: '' }],
      },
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
            failedJobs: [
              {
                name: 'test / iOS example app Maestro smoke / manual-zip',
                steps: [{ name: 'Wait for the iOS simulator to boot', conclusion: 'failure' }],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).action,
    'rerun-failed-bump',
  );
  // Missing tag: queued-cancelled with empty steps -> open-issue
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
            id: 22,
            headSha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            failedJobs: [
              { name: 'test / iOS example app Maestro smoke / manual-zip', conclusion: 'cancelled', steps: [] },
            ],
          },
        ],
      },
      branchCtx,
    ).action,
    'open-issue',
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
            failedJobs: [
              {
                name: 'Bump version and create tag',
                steps: [{ name: 'Tag existing version on LTS branches', conclusion: 'failure' }],
              },
            ],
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
      {
        branch: 'v7',
        npmTag: 'lts-v7',
        headSha,
        headCommittedAtMs: now - 30_000,
        version: '7.54.19',
        tagExists: false,
        bumpRuns: [],
      },
      branchCtx,
    ).reason,
    'recent-commit-grace',
  );
  // Missing tag: no run, past grace -> dispatch-bump
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v7',
        npmTag: 'lts-v7',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '7.54.19',
        tagExists: false,
        bumpRuns: [],
      },
      branchCtx,
    ).action,
    'dispatch-bump',
  );
  // Missing tag: bump succeeded yet tag still missing -> open-issue
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v7',
        npmTag: 'lts-v7',
        headSha,
        headCommittedAtMs: now - 300_000,
        version: '7.54.19',
        tagExists: false,
        bumpRuns: [{ id: 4, headSha, status: 'completed', conclusion: 'success' }],
      },
      branchCtx,
    ).reason,
    'tag-missing-after-bump',
  );
  // Tag exists & published & dist-tag current -> ok
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        npmVersions: { '5.54.19': {} },
        npmDistTags: { 'lts-v5': '5.54.19' },
      },
      branchCtx,
    ).action,
    'ok',
  );
  // Lightweight tag on old commit, recent successful bump -> wait (recent-tag-grace)
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        tagCreatedAtMs: now - 6 * 3600_000,
        npmVersions: {},
        npmDistTags: { 'lts-v5': '5.54.18' },
        bumpRuns: [
          {
            id: 9,
            headSha,
            status: 'completed',
            conclusion: 'success',
            updated_at: new Date(now - 30_000).toISOString(),
          },
        ],
        publishRuns: [],
      },
      branchCtx,
    ).reason,
    'recent-tag-grace',
  );
  // Lightweight tag on old commit, stale successful bump -> open-issue (npm-unpublished)
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        tagCreatedAtMs: now - 6 * 3600_000,
        npmVersions: {},
        npmDistTags: { 'lts-v5': '5.54.18' },
        bumpRuns: [
          {
            id: 9,
            headSha,
            status: 'completed',
            conclusion: 'success',
            updated_at: new Date(now - 5 * 60_000).toISOString(),
          },
        ],
        publishRuns: [],
      },
      branchCtx,
    ).reason,
    'npm-unpublished',
  );
  // Tag exists, unpublished, publish run in progress -> wait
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
        publishRuns: [{ id: 10, head_branch: '5.54.19', status: 'in_progress' }],
      },
      branchCtx,
    ).reason,
    'publish-in-progress',
  );
  // Tag exists, unpublished, publish run failed transiently -> rerun-failed-publish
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
        publishRuns: [
          {
            id: 11,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            failedJobs: [
              {
                conclusion: 'failure',
                steps: [
                  {
                    name: 'Install npm CLI for staged publishing',
                    conclusion: 'failure',
                    started_at: '2026-12-30T10:00:00Z',
                  },
                  { name: 'Stage publish to npm', conclusion: 'skipped', started_at: null },
                ],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).action,
    'rerun-failed-publish',
  );
  // Tag exists, unpublished, publish run failed deterministically -> open-issue immediately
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
        publishRuns: [
          {
            id: 14,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            failedJobs: [{ conclusion: 'failure', steps: [{ name: 'Check plugin wiring', conclusion: 'failure' }] }],
          },
        ],
      },
      branchCtx,
    ).reason,
    'publish-deterministic-failure',
  );
  // Tag exists, unpublished, publish run cancelled before any job failed -> rerun-publish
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
        publishRuns: [
          {
            id: 15,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            failedJobs: [],
          },
        ],
      },
      branchCtx,
    ).action,
    'rerun-publish',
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
        publishRuns: [
          {
            id: 12,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'success',
            updated_at: new Date(now - 5 * 60_000).toISOString(),
          },
        ],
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
        publishRuns: [
          {
            id: 13,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'success',
            updated_at: new Date(now - 45 * 60_000).toISOString(),
          },
        ],
      },
      branchCtx,
    ).reason,
    'npm-unpublished',
  );

  // 5. shouldSkipAttentionComment
  const bodyA = `${buildAttentionIssueMarker('v8', '8.54.12')}\n${ATTENTION_COMMENT_MARKER}\nstate A`;
  const bodyB = `${buildAttentionIssueMarker('v8', '8.54.12')}\n${ATTENTION_COMMENT_MARKER}\nstate B`;
  assert.equal(shouldSkipAttentionComment({ issueBody: bodyA, comments: [], nextBody: bodyA }), true);
  assert.equal(shouldSkipAttentionComment({ issueBody: bodyA, comments: [], nextBody: bodyB }), false);
  assert.equal(
    shouldSkipAttentionComment({
      issueBody: bodyA,
      comments: [{ body: bodyB }, { body: 'human reply without marker' }],
      nextBody: bodyB,
    }),
    true,
  );
  assert.equal(
    shouldSkipAttentionComment({
      issueBody: bodyA,
      comments: [{ body: bodyB }, { body: 'human reply without marker' }],
      nextBody: bodyA,
    }),
    false,
  );
  const stateBody1 = formatAttentionIssueBody({
    repoSlug: 'Cap-go/capacitor-updater',
    branch: 'v8',
    version: '8.54.12',
    headSha,
    npmTag: 'lts-v8',
    reason: 'rerun-rejected',
    runId: '123',
    distTagValue: '8.54.11',
    errorDetail: 'HTTP 500 request-id=aaa',
  });
  const stateBody1NewReqId = formatAttentionIssueBody({
    repoSlug: 'Cap-go/capacitor-updater',
    branch: 'v8',
    version: '8.54.12',
    headSha,
    npmTag: 'lts-v8',
    reason: 'rerun-rejected',
    runId: '123',
    distTagValue: '8.54.11',
    errorDetail: 'HTTP 500 request-id=bbb',
  });
  const stateBody2 = formatAttentionIssueBody({
    repoSlug: 'Cap-go/capacitor-updater',
    branch: 'v8',
    version: '8.54.12',
    headSha,
    npmTag: 'lts-v8',
    reason: 'publish-failed',
    runId: '124',
    distTagValue: '8.54.11',
    errorDetail: 'HTTP 500 request-id=ccc',
  });
  assert.equal(shouldSkipAttentionComment({ issueBody: stateBody1, comments: [], nextBody: stateBody1NewReqId }), true);
  assert.equal(
    shouldSkipAttentionComment({
      issueBody: stateBody1,
      comments: [{ body: stateBody2 }],
      nextBody: stateBody1NewReqId,
    }),
    false,
  );

  // 5b. Post-stage publish failure & cancelled Build step & active bump with visible lightweight tag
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
        publishRuns: [
          {
            id: 16,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            updated_at: new Date(now - 5 * 60_000).toISOString(),
            failedJobs: [
              {
                conclusion: 'failure',
                steps: [
                  { name: 'Stage publish to npm', conclusion: 'success' },
                  { name: 'Create GitHub release', conclusion: 'failure' },
                ],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).reason,
    'awaiting-npm-stage-approval-after-post-stage-failure',
  );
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
        publishRuns: [
          {
            id: 17,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            run_attempt: 1,
            updated_at: new Date(now - 45 * 60_000).toISOString(),
            failedJobs: [
              {
                conclusion: 'failure',
                steps: [
                  { name: 'Stage publish to npm', conclusion: 'success' },
                  { name: 'Create GitHub release', conclusion: 'failure' },
                ],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).reason,
    'post-stage-publish-failure',
  );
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
        publishRuns: [
          {
            id: 18,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            failedJobs: [{ conclusion: 'cancelled', steps: [{ name: 'Build', conclusion: 'cancelled' }] }],
          },
        ],
      },
      branchCtx,
    ).action,
    'rerun-publish',
  );
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        tagCreatedAtMs: now - 6 * 3600_000,
        npmVersions: {},
        npmDistTags: { 'lts-v5': '5.54.18' },
        bumpRuns: [{ id: 19, headSha, status: 'in_progress', conclusion: '' }],
        publishRuns: [],
      },
      branchCtx,
    ).reason,
    'bump-in-progress',
  );
  // Prior run succeeded at Stage publish to npm, newer run cancelled -> NEVER rerun-publish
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
        publishRuns: [
          {
            id: 20,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            created_at: new Date(now - 10 * 60_000).toISOString(),
            updated_at: new Date(now - 5 * 60_000).toISOString(),
            stageSucceeded: true,
            stageSucceededAtMs: now - 5 * 60_000,
            failedJobs: [],
          },
          {
            id: 21,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'cancelled',
            created_at: new Date(now - 2 * 60_000).toISOString(),
            updated_at: new Date(now - 60_000).toISOString(),
            stageSucceeded: false,
            failedJobs: [],
          },
        ],
      },
      branchCtx,
    ).reason,
    'awaiting-npm-stage-approval-after-post-stage-failure',
  );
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
        publishRuns: [
          {
            id: 20,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            created_at: new Date(now - 50 * 60_000).toISOString(),
            updated_at: new Date(now - 45 * 60_000).toISOString(),
            stageSucceeded: true,
            stageSucceededAtMs: now - 45 * 60_000,
            failedJobs: [],
          },
          {
            id: 21,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'cancelled',
            created_at: new Date(now - 2 * 60_000).toISOString(),
            updated_at: new Date(now - 60_000).toISOString(),
            stageSucceeded: false,
            failedJobs: [],
          },
        ],
      },
      branchCtx,
    ).reason,
    'post-stage-publish-failure',
  );
  // Exact version already in npm, lagging dist-tag, failed publish run -> NEVER rerun
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        npmVersions: { '5.54.19': {} },
        npmDistTags: { 'lts-v5': '5.54.18' },
        publishRuns: [
          {
            id: 22,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            updated_at: new Date(now - 5 * 60_000).toISOString(),
            failedJobs: [
              {
                conclusion: 'failure',
                steps: [
                  {
                    name: 'Install npm CLI for staged publishing',
                    conclusion: 'failure',
                    started_at: '2026-12-30T10:00:00Z',
                  },
                  { name: 'Stage publish to npm', conclusion: 'skipped', started_at: null },
                ],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).reason,
    'awaiting-npm-dist-tag-sync',
  );
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v5',
        npmTag: 'lts-v5',
        headSha,
        version: '5.54.19',
        tagExists: true,
        npmVersions: { '5.54.19': {} },
        npmDistTags: { 'lts-v5': '5.54.18' },
        publishRuns: [
          {
            id: 22,
            head_branch: '5.54.19',
            status: 'completed',
            conclusion: 'failure',
            updated_at: new Date(now - 45 * 60_000).toISOString(),
            failedJobs: [
              {
                conclusion: 'failure',
                steps: [
                  {
                    name: 'Install npm CLI for staged publishing',
                    conclusion: 'failure',
                    started_at: '2026-12-30T10:00:00Z',
                  },
                  { name: 'Stage publish to npm', conclusion: 'skipped', started_at: null },
                ],
              },
            ],
          },
        ],
      },
      branchCtx,
    ).reason,
    'npm-dist-tag-lagging',
  );

  // 6. reconcileLtsReleases: runV9Backport=false skips Phase 1, and v8 error does not block v7/v6/v5
  let phase1Calls = 0;
  const visitedBranches = [];
  const mockConfig = {
    targets: {
      v8: { npmTag: 'lts-v8', major: 8 },
      v7: { npmTag: 'lts-v7', major: 7 },
      v6: { npmTag: 'lts-v6', major: 6 },
      v5: { npmTag: 'lts-v5', major: 5 },
    },
  };
  await assert.rejects(
    reconcileLtsReleases({
      config: mockConfig,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      existingTags: new Set(),
      branchFilter: 'all',
      runV9Backport: false,
      dryRun: true,
      fetchNpmMetadata: async () => ({ versions: { '8.54.12': {} }, distTags: { 'lts-v8': '8.54.12' } }),
      reconcilePrs: async () => {
        phase1Calls += 1;
        return { merged: null, rerunIds: [], errors: [] };
      },
      reconcileBranch: async ({ branch }) => {
        visitedBranches.push(branch);
        if (branch === 'v8') {
          throw new Error('simulated rerun rejection');
        }
        return { action: 'ok', branch };
      },
    }),
    /simulated rerun rejection/,
  );
  assert.equal(phase1Calls, 0);
  assert.deepEqual(visitedBranches, ['v8', 'v7', 'v6', 'v5']);

  // 7. isPublishedRecordBlockedByLifecycle boundary checks
  assert.equal(isPublishedRecordBlockedByLifecycle({ updatedAt: '2026-12-30T10:00:00.000Z' }, 0), false);
  assert.equal(isPublishedRecordBlockedByLifecycle({ updatedAt: '2026-12-30T10:00:00.000Z' }, Number.NaN), false);
  assert.equal(
    isPublishedRecordBlockedByLifecycle(
      { updatedAt: '2026-12-30T10:00:00.000Z' },
      Date.parse('2026-12-30T09:59:59.000Z'),
    ),
    false,
  );
  assert.equal(
    isPublishedRecordBlockedByLifecycle(
      { updatedAt: '2026-12-30T10:00:00.000Z' },
      Date.parse('2026-12-30T10:00:00.000Z'),
    ),
    true,
  );
  assert.equal(
    isPublishedRecordBlockedByLifecycle(
      { updatedAt: '2026-12-30T10:00:00.000Z' },
      Date.parse('2026-12-30T10:00:01.000Z'),
    ),
    true,
  );
  assert.equal(isPublishedRecordBlockedByLifecycle({}, Date.parse('2026-12-30T10:00:00.000Z')), true);
  assert.equal(
    isPublishedRecordBlockedByLifecycle({ updatedAt: 'not-a-date' }, Date.parse('2026-12-30T10:00:00.000Z')),
    true,
  );

  // 8. peelRemoteTagObject: lightweight commit, annotated tag, nested annotated tag
  const tagCommit = 'a'.repeat(40);
  const tagObj1 = 'b'.repeat(40);
  const tagObj2 = 'c'.repeat(40);
  assert.equal(
    peelRemoteTagObject('org/repo', { type: 'commit', sha: tagCommit }, {}, [], () => null),
    tagCommit,
  );
  assert.equal(
    peelRemoteTagObject('org/repo', { type: 'tag', sha: tagObj1 }, {}, [], (sha) =>
      sha === tagObj1 ? { object: { type: 'commit', sha: tagCommit } } : null,
    ),
    tagCommit,
  );
  assert.equal(
    peelRemoteTagObject('org/repo', { type: 'tag', sha: tagObj1 }, {}, [], (sha) =>
      sha === tagObj1
        ? { object: { type: 'tag', sha: tagObj2 } }
        : sha === tagObj2
          ? { object: { type: 'commit', sha: tagCommit } }
          : null,
    ),
    tagCommit,
  );

  // 9. tagCommitSha validation for publish retries and cross-run priorStage preservation
  const staleSha = 'd'.repeat(40);
  const mismatchRunDecision = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: {},
      npmDistTags: { 'lts-v8': '8.54.13' },
      publishRuns: [
        {
          id: 901,
          head_branch: '8.54.14',
          head_sha: staleSha,
          status: 'completed',
          conclusion: 'cancelled',
          run_attempt: 1,
          updated_at: new Date(now - 10 * 60_000).toISOString(),
          failedJobs: [],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(mismatchRunDecision.action, 'open-issue');
  assert.equal(mismatchRunDecision.reason, 'publish-tag-sha-mismatch');
  const missingShaRunDecision = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: {},
      npmDistTags: { 'lts-v8': '8.54.13' },
      publishRuns: [
        {
          id: 902,
          head_branch: '8.54.14',
          status: 'completed',
          conclusion: 'cancelled',
          run_attempt: 1,
          updated_at: new Date(now - 10 * 60_000).toISOString(),
          failedJobs: [],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(missingShaRunDecision.action, 'open-issue');
  assert.equal(missingShaRunDecision.reason, 'publish-tag-sha-mismatch');
  const matchingNewerRunDecision = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: {},
      npmDistTags: { 'lts-v8': '8.54.13' },
      publishRuns: [
        {
          id: 903,
          head_branch: '8.54.14',
          head_sha: staleSha,
          status: 'completed',
          conclusion: 'cancelled',
          run_attempt: 1,
          updated_at: new Date(now - 20 * 60_000).toISOString(),
          failedJobs: [],
        },
        {
          id: 904,
          head_branch: '8.54.14',
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'cancelled',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(matchingNewerRunDecision.action, 'rerun-publish');
  assert.equal(matchingNewerRunDecision.runId, '904');
  assert.equal(matchingNewerRunDecision.runHeadSha, tagCommit);

  // 10. verifyLiveTagForPublishRetry: live match, moved tag, deleted tag, invalid selected SHA
  assert.deepEqual(
    verifyLiveTagForPublishRetry({
      repoSlug: 'org/repo',
      version: '8.54.14',
      selectedRunHeadSha: tagCommit,
      ghEnv: {},
      secrets: [],
      fetchTagInfo: () => ({ exists: true, commitSha: tagCommit }),
    }),
    { ok: true, liveTagCommitSha: tagCommit },
  );
  assert.deepEqual(
    verifyLiveTagForPublishRetry({
      repoSlug: 'org/repo',
      version: '8.54.14',
      selectedRunHeadSha: tagCommit,
      ghEnv: {},
      secrets: [],
      fetchTagInfo: () => ({ exists: true, commitSha: staleSha }),
    }),
    { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: staleSha },
  );
  assert.deepEqual(
    verifyLiveTagForPublishRetry({
      repoSlug: 'org/repo',
      version: '8.54.14',
      selectedRunHeadSha: tagCommit,
      ghEnv: {},
      secrets: [],
      fetchTagInfo: () => ({ exists: false, commitSha: '' }),
    }),
    { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: '' },
  );
  let invalidShaLookupCalls = 0;
  assert.deepEqual(
    verifyLiveTagForPublishRetry({
      repoSlug: 'org/repo',
      version: '8.54.14',
      selectedRunHeadSha: '',
      ghEnv: {},
      secrets: [],
      fetchTagInfo: () => {
        invalidShaLookupCalls += 1;
        return { exists: true, commitSha: tagCommit };
      },
    }),
    { ok: false, reason: 'publish-tag-sha-mismatch', liveTagCommitSha: '' },
  );
  assert.equal(invalidShaLookupCalls, 0);

  const crossRunPriorStageDecision = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: {},
      npmDistTags: { 'lts-v8': '8.54.13' },
      publishRuns: [
        {
          id: 905,
          head_branch: '8.54.14',
          head_sha: staleSha,
          status: 'completed',
          conclusion: 'failure',
          stageSucceeded: true,
          stageSucceededAtMs: now - 10 * 60_000,
          updated_at: new Date(now - 10 * 60_000).toISOString(),
          failedJobs: [],
        },
        {
          id: 906,
          head_branch: '8.54.14',
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'failure',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(crossRunPriorStageDecision.action, 'wait');
  assert.equal(crossRunPriorStageDecision.reason, 'awaiting-npm-stage-approval-after-post-stage-failure');

  // 11. Older missing version must NOT retry either mode when same-major dist-tag is strictly newer
  const behindDistTagCancelled = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: { '8.54.15': {} },
      npmDistTags: { 'lts-v8': '8.54.15' },
      publishRuns: [
        {
          id: 910,
          head_branch: '8.54.14',
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'cancelled',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(behindDistTagCancelled.action, 'open-issue');
  assert.equal(behindDistTagCancelled.reason, 'npm-version-behind-dist-tag');
  const behindDistTagFailed = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      version: '8.54.14',
      tagExists: true,
      tagCommitSha: tagCommit,
      npmVersions: { '8.54.15': {} },
      npmDistTags: { 'lts-v8': '8.54.15' },
      publishRuns: [
        {
          id: 911,
          head_branch: '8.54.14',
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'failure',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [{ conclusion: 'failure', steps: [{ name: 'Stage publish to npm', conclusion: 'failure' }] }],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(behindDistTagFailed.action, 'open-issue');
  assert.equal(behindDistTagFailed.reason, 'npm-version-behind-dist-tag');
  // Missing-tag cases must also refuse dispatch-bump and rerun-failed-bump when behind same-major dist-tag
  const missingTagBehindDispatch = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      headCommittedAtMs: now - 30 * 60_000,
      version: '8.54.13',
      tagExists: false,
      npmVersions: { '8.54.14': {} },
      npmDistTags: { 'lts-v8': '8.54.14' },
      bumpRuns: [],
    },
    branchCtx,
  );
  assert.equal(missingTagBehindDispatch.action, 'open-issue');
  assert.equal(missingTagBehindDispatch.reason, 'npm-version-behind-dist-tag');
  const missingTagBehindRerun = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      headCommittedAtMs: now - 30 * 60_000,
      version: '8.54.13',
      tagExists: false,
      npmVersions: { '8.54.14': {} },
      npmDistTags: { 'lts-v8': '8.54.14' },
      bumpRuns: [
        {
          id: 912,
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'failure',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [
            {
              name: 'iOS example app Maestro smoke / manual-zip',
              conclusion: 'failure',
              steps: [{ name: 'Run Maestro smoke tests', conclusion: 'failure' }],
            },
          ],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(missingTagBehindRerun.action, 'open-issue');
  assert.equal(missingTagBehindRerun.reason, 'npm-version-behind-dist-tag');

  // 12. validateLivePrForMerge guards base-only retarget, SHA/ref changes, state, draft, repo, mergeability
  const cleanLiveDetail = {
    state: 'open',
    draft: false,
    base: { ref: 'v8', sha: staleSha },
    head: { ref: 'backport/v9-to-v8-12345678', sha: tagCommit, repo: { full_name: 'Cap-go/capacitor-updater' } },
    mergeable: true,
    mergeable_state: 'clean',
  };
  const mergeExpect = {
    repoSlug: 'Cap-go/capacitor-updater',
    targetBranch: 'v8',
    expectedBaseSha: staleSha,
    headRefName: 'backport/v9-to-v8-12345678',
    headRefOid: tagCommit,
  };
  assert.deepEqual(validateLivePrForMerge(cleanLiveDetail, mergeExpect), { ok: true, reason: 'ok' });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'main', sha: staleSha } }, mergeExpect), {
    ok: false,
    reason: 'base-ref-changed:main',
  });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'v8', sha: tagObj1 } }, mergeExpect), {
    ok: false,
    reason: 'base-sha-changed',
  });
  assert.deepEqual(
    validateLivePrForMerge({ ...cleanLiveDetail, head: { ...cleanLiveDetail.head, sha: tagObj2 } }, mergeExpect),
    { ok: false, reason: 'head-sha-changed' },
  );
  assert.deepEqual(
    validateLivePrForMerge({ ...cleanLiveDetail, head: { ...cleanLiveDetail.head, ref: 'other-branch' } }, mergeExpect),
    { ok: false, reason: 'head-ref-changed:other-branch' },
  );
  assert.deepEqual(
    validateLivePrForMerge(
      { ...cleanLiveDetail, head: { ...cleanLiveDetail.head, repo: { full_name: 'evil/fork' } } },
      mergeExpect,
    ),
    { ok: false, reason: 'cross-repository-head' },
  );
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, state: 'closed' }, mergeExpect), {
    ok: false,
    reason: 'state-changed:closed',
  });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, draft: true }, mergeExpect), {
    ok: false,
    reason: 'became-draft',
  });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, mergeable: false }, mergeExpect), {
    ok: false,
    reason: 'not-mergeable:false',
  });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, mergeable_state: 'dirty' }, mergeExpect), {
    ok: false,
    reason: 'merge-state:DIRTY',
  });
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, mergeable_state: 'blocked' }, mergeExpect), {
    ok: false,
    reason: 'merge-state:BLOCKED',
  });

  // 13. verifyLiveBranchForBumpAction guards stale branch head, appeared tag, active/new bump run
  const bumpBase = {
    action: 'dispatch-bump',
    repoSlug: 'org/repo',
    branch: 'v8',
    version: '8.54.14',
    expectedHeadSha: tagCommit,
    ghEnv: {},
    secrets: [],
    fetchBranchHeadSha: () => tagCommit,
    fetchTagInfo: () => ({ exists: false, commitSha: '' }),
    fetchBumpRuns: () => [],
  };
  assert.deepEqual(verifyLiveBranchForBumpAction(bumpBase), { ok: true, liveBranchSha: tagCommit });
  assert.deepEqual(verifyLiveBranchForBumpAction({ ...bumpBase, fetchBranchHeadSha: () => staleSha }), {
    ok: false,
    reason: 'branch-head-moved',
    liveBranchSha: staleSha,
  });
  assert.deepEqual(
    verifyLiveBranchForBumpAction({ ...bumpBase, action: 'rerun-failed-bump', fetchBranchHeadSha: () => staleSha }),
    { ok: false, reason: 'branch-head-moved', liveBranchSha: staleSha },
  );
  assert.deepEqual(
    verifyLiveBranchForBumpAction({ ...bumpBase, fetchTagInfo: () => ({ exists: true, commitSha: tagCommit }) }),
    { ok: false, reason: 'tag-appeared', liveBranchSha: tagCommit },
  );
  assert.deepEqual(
    verifyLiveBranchForBumpAction({
      ...bumpBase,
      fetchBumpRuns: () => [{ status: 'in_progress', head_sha: tagCommit }],
    }),
    { ok: false, reason: 'bump-already-active', liveBranchSha: tagCommit },
  );
  assert.deepEqual(
    verifyLiveBranchForBumpAction({
      ...bumpBase,
      fetchBumpRuns: () => [{ status: 'completed', head_sha: tagCommit }],
    }),
    { ok: false, reason: 'bump-run-appeared', liveBranchSha: tagCommit },
  );

  // 14. isPublishedHeadVerified requires a matching numeric prNumber (null/empty fail closed)
  assert.equal(
    isPublishedHeadVerified(
      { [basePr.headRefName]: { headSha: basePr.headRefOid, sourceSha: srcSha, prNumber: null } },
      { headRefName: basePr.headRefName, headRefOid: basePr.headRefOid, sourceSha: srcSha, prNumber: basePr.number },
    ),
    false,
  );
  assert.equal(
    isPublishedHeadVerified(
      { [basePr.headRefName]: { headSha: basePr.headRefOid, sourceSha: srcSha, prNumber: '' } },
      { headRefName: basePr.headRefName, headRefOid: basePr.headRefOid, sourceSha: srcSha, prNumber: basePr.number },
    ),
    false,
  );
  assert.equal(
    evaluateBackportPrForReconcile(basePr, {
      ...baseCtx,
      publishedHeads: { [basePr.headRefName]: { headSha: basePr.headRefOid, sourceSha: srcSha, prNumber: null } },
    }).reason,
    'unverified-published-head',
  );

  // 15. isCandidateVersionAllowedByNpm + evaluateBackportPrForReconcile block merges behind npm
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.13' },
      {
        ...baseCtx,
        targetVersion: '8.54.12',
        existingTags: new Set(['8.54.12']),
        npmVersions: { '8.54.12': {} },
        npmDistTagVersion: '8.54.14',
        requireNpmCheck: true,
      },
    ).reason,
    'version-not-above-npm-dist-tag',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.13' },
      {
        ...baseCtx,
        targetVersion: '8.54.12',
        existingTags: new Set(['8.54.12']),
        npmVersions: { '8.54.13': {} },
        npmDistTagVersion: '8.54.12',
        requireNpmCheck: true,
      },
    ).reason,
    'version-already-on-npm',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.13' },
      {
        ...baseCtx,
        targetVersion: '8.54.12',
        existingTags: new Set(['8.54.12']),
        npmVersions: null,
        npmDistTagVersion: '',
        requireNpmCheck: true,
      },
    ).reason,
    'npm-metadata-unavailable',
  );
  assert.equal(
    evaluateBackportPrForReconcile(
      { ...basePr, headVersion: '8.54.15' },
      {
        ...baseCtx,
        targetVersion: '8.54.12',
        existingTags: new Set(['8.54.12']),
        npmVersions: { '8.54.14': {} },
        npmDistTagVersion: '8.54.14',
        requireNpmCheck: true,
      },
    ).action,
    'merge',
  );

  // 16. validateLivePrForMerge with allowedBaseShas permits older recorded v8 base while blocking retargets
  const olderBaseExpect = {
    ...mergeExpect,
    expectedBaseSha: undefined,
    allowedBaseShas: [tagObj1, staleSha],
  };
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'v8', sha: tagObj1 } }, olderBaseExpect), {
    ok: true,
    reason: 'ok',
  });
  assert.deepEqual(
    validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'v8', sha: staleSha } }, olderBaseExpect),
    { ok: true, reason: 'ok' },
  );
  assert.deepEqual(
    validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'main', sha: tagObj1 } }, olderBaseExpect),
    { ok: false, reason: 'base-ref-changed:main' },
  );
  assert.deepEqual(validateLivePrForMerge({ ...cleanLiveDetail, base: { ref: 'v8', sha: tagObj2 } }, olderBaseExpect), {
    ok: false,
    reason: 'base-sha-changed',
  });

  // 17. Missing Git tag for an already-published version must not dispatch or rerun bump_version.yml
  const missingTagPublishedDispatch = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      headCommittedAtMs: now - 30 * 60_000,
      version: '8.54.13',
      tagExists: false,
      npmVersions: { '8.54.13': {}, '8.54.14': {} },
      npmDistTags: { 'lts-v8': '8.54.14' },
      bumpRuns: [],
    },
    branchCtx,
  );
  assert.equal(missingTagPublishedDispatch.action, 'open-issue');
  assert.equal(missingTagPublishedDispatch.reason, 'tag-missing-for-published-version');
  const missingTagPublishedRerun = evaluateBranchReleaseState(
    {
      branch: 'v8',
      npmTag: 'lts-v8',
      headSha: tagCommit,
      headCommittedAtMs: now - 30 * 60_000,
      version: '8.54.13',
      tagExists: false,
      npmVersions: { '8.54.13': {}, '8.54.14': {} },
      npmDistTags: { 'lts-v8': '8.54.14' },
      bumpRuns: [
        {
          id: 913,
          head_sha: tagCommit,
          status: 'completed',
          conclusion: 'failure',
          run_attempt: 1,
          updated_at: new Date(now - 5 * 60_000).toISOString(),
          failedJobs: [
            {
              name: 'iOS example app Maestro smoke / manual-zip',
              conclusion: 'failure',
              steps: [{ name: 'Run Maestro smoke tests', conclusion: 'failure' }],
            },
          ],
        },
      ],
    },
    branchCtx,
  );
  assert.equal(missingTagPublishedRerun.action, 'open-issue');
  assert.equal(missingTagPublishedRerun.reason, 'tag-missing-for-published-version');
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha: tagCommit,
        version: '8.54.13',
        tagExists: true,
        npmVersions: { '8.54.13': {}, '8.54.14': {} },
        npmDistTags: { 'lts-v8': '8.54.14' },
      },
      branchCtx,
    ).action,
    'ok',
  );

  // 18. parseCliArgs rejects empty, whitespace-only, missing, or unknown --branch values
  assert.throws(() => parseCliArgs(['--branch=']), /Invalid --branch value/);
  assert.throws(() => parseCliArgs(['--branch=   ']), /Invalid --branch value/);
  assert.throws(() => parseCliArgs(['--branch', '']), /Invalid --branch value/);
  assert.throws(() => parseCliArgs(['--branch', '   ']), /Invalid --branch value/);
  assert.throws(() => parseCliArgs(['--branch=main']), /Invalid --branch value/);
  assert.throws(() => parseCliArgs(['--branch']), /--branch requires a value/);
  assert.equal(parseCliArgs(['--branch=v8']).branchFilter, 'v8');
  assert.equal(parseCliArgs(['--branch', ' v8 ']).branchFilter, 'v8');

  // 19. Strict npm metadata validation through fetchNpmPackageMetadata
  await assert.rejects(
    fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({ ok: true, json: async () => ({}) })),
    /Malformed npm registry response/,
  );
  await assert.rejects(
    fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({
      ok: true,
      json: async () => ({ versions: {}, 'dist-tags': { latest: '9.0.0' } }),
    })),
    /Malformed npm registry response/,
  );
  await assert.rejects(
    fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({
      ok: true,
      json: async () => ({ versions: { '8.54.12': {} } }),
    })),
    /Malformed npm registry response/,
  );
  await assert.rejects(
    fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({
      ok: true,
      json: async () => ({ versions: { error: null }, 'dist-tags': { 'lts-v8': { value: '8.54.14' } } }),
    })),
    /Malformed npm registry response/,
  );
  await assert.rejects(
    fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({
      ok: true,
      json: async () => ({ versions: { '8.54.12': null }, 'dist-tags': { 'lts-v8': '8.54.12' } }),
    })),
    /Malformed npm registry response/,
  );
  const validMeta = await fetchNpmPackageMetadata('@capgo/capacitor-updater', async () => ({
    ok: true,
    json: async () => ({
      versions: { '8.54.12': {}, '9.0.0-beta.1': {} },
      'dist-tags': { 'lts-v8': '8.54.12', beta: '9.0.0-beta.1' },
    }),
  }));
  assert.equal(isUsableNpmMetadata(validMeta), true);
  assert.deepEqual(
    isCandidateVersionAllowedByNpm({
      headVersion: '8.54.13',
      targetMajor: 8,
      npmVersions: {},
      npmDistTagVersion: '',
    }),
    { ok: false, reason: 'npm-metadata-unavailable' },
  );
  assert.deepEqual(
    isCandidateVersionAllowedByNpm({
      headVersion: '8.54.13',
      targetMajor: 8,
      npmVersions: validMeta.versions,
      npmDistTagVersion: validMeta.distTags['lts-v8'],
      hasNpmDistTag: true,
    }),
    { ok: true, reason: 'ok' },
  );

  // 20. Unpublished wrong-major/prerelease target channel and higher published same-major version block retries
  for (const tagExistsFlag of [false, true]) {
    assert.equal(
      evaluateBranchReleaseState(
        {
          branch: 'v8',
          npmTag: 'lts-v8',
          headSha: tagCommit,
          headCommittedAtMs: now - 30 * 60_000,
          version: '8.54.13',
          tagExists: tagExistsFlag,
          tagCommitSha: tagExistsFlag ? tagCommit : '',
          npmVersions: { '8.54.12': {} },
          npmDistTags: { 'lts-v8': '9.0.0' },
          bumpRuns: [],
          publishRuns: [],
        },
        branchCtx,
      ).reason,
      'dist-tag-wrong-major',
    );
    assert.equal(
      evaluateBranchReleaseState(
        {
          branch: 'v8',
          npmTag: 'lts-v8',
          headSha: tagCommit,
          headCommittedAtMs: now - 30 * 60_000,
          version: '8.54.13',
          tagExists: tagExistsFlag,
          tagCommitSha: tagExistsFlag ? tagCommit : '',
          npmVersions: { '8.54.12': {}, '9.0.0-beta.1': {} },
          npmDistTags: { 'lts-v8': '9.0.0-beta.1' },
          bumpRuns: [],
          publishRuns: [],
        },
        branchCtx,
      ).reason,
      'dist-tag-wrong-major',
    );
    assert.equal(
      evaluateBranchReleaseState(
        {
          branch: 'v8',
          npmTag: 'lts-v8',
          headSha: tagCommit,
          headCommittedAtMs: now - 30 * 60_000,
          version: '8.54.13',
          tagExists: tagExistsFlag,
          tagCommitSha: tagExistsFlag ? tagCommit : '',
          npmVersions: { '8.54.12': {}, '8.54.14-beta.1': {} },
          npmDistTags: { 'lts-v8': '8.54.14-beta.1' },
          bumpRuns: [],
          publishRuns: [],
        },
        branchCtx,
      ).reason,
      'dist-tag-not-stable',
    );
    assert.equal(
      evaluateBranchReleaseState(
        {
          branch: 'v8',
          npmTag: 'lts-v8',
          headSha: tagCommit,
          headCommittedAtMs: now - 30 * 60_000,
          version: '8.54.13',
          tagExists: tagExistsFlag,
          tagCommitSha: tagExistsFlag ? tagCommit : '',
          npmVersions: { '8.54.12': {}, '8.54.15': {} },
          npmDistTags: { 'lts-v8': '8.54.12' },
          bumpRuns: [],
          publishRuns: [],
        },
        branchCtx,
      ).reason,
      'npm-version-behind-dist-tag',
    );
  }
  assert.deepEqual(
    isCandidateVersionAllowedByNpm({
      headVersion: '8.54.13',
      targetMajor: 8,
      npmVersions: { '8.54.12': {}, '9.0.0-beta.1': {} },
      npmDistTagVersion: '9.0.0-beta.1',
      hasNpmDistTag: true,
    }),
    { ok: false, reason: 'npm-dist-tag-wrong-major' },
  );
  assert.deepEqual(
    isCandidateVersionAllowedByNpm({
      headVersion: '8.54.13',
      targetMajor: 8,
      npmVersions: { '8.54.12': {}, '8.54.14-beta.1': {} },
      npmDistTagVersion: '8.54.14-beta.1',
      hasNpmDistTag: true,
    }),
    { ok: false, reason: 'npm-dist-tag-not-stable' },
  );
  assert.equal(
    (
      await verifyLiveNpmForBranchMutation({
        pkgName: '@capgo/capacitor-updater',
        version: '8.54.13',
        expectedMajor: 8,
        npmTag: 'lts-v8',
        tagExists: false,
        fetchNpmMetadata: async () => ({
          versions: { '8.54.12': {}, '9.0.0-beta.1': {} },
          distTags: { 'lts-v8': '9.0.0-beta.1' },
        }),
      })
    ).reason,
    'dist-tag-wrong-major',
  );
  assert.equal(
    (
      await verifyLiveNpmForBranchMutation({
        pkgName: '@capgo/capacitor-updater',
        version: '8.54.13',
        expectedMajor: 8,
        npmTag: 'lts-v8',
        tagExists: true,
        fetchNpmMetadata: async () => ({
          versions: { '8.54.12': {}, '8.54.14-beta.1': {} },
          distTags: { 'lts-v8': '8.54.14-beta.1' },
        }),
      })
    ).reason,
    'dist-tag-not-stable',
  );
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha: tagCommit,
        version: '8.54.13',
        tagExists: true,
        npmVersions: { error: null },
        npmDistTags: { 'lts-v8': '8.54.12' },
      },
      branchCtx,
    ).reason,
    'npm-metadata-unavailable',
  );
  assert.equal(
    evaluateBranchReleaseState(
      {
        branch: 'v8',
        npmTag: 'lts-v8',
        headSha: tagCommit,
        version: '8.54.13',
        tagExists: true,
        npmVersions: { '8.54.12': {} },
        npmDistTags: { 'lts-v8': { value: '8.54.14' } },
      },
      branchCtx,
    ).reason,
    'npm-metadata-unavailable',
  );

  // Isolated fixture helper for end-to-end reconcileLtsReleases tests using an in-process gh override (cross-platform).
  async function withReconcileFixture(fn) {
    const tmpDir = mkdtempSync(path.join(os.tmpdir(), 'reconcile-lts-selftest-'));
    try {
      const repoDir = path.join(tmpDir, 'repo');
      mkdirSync(repoDir, { recursive: true });
      let ghState = {};
      let ghCalls = [];
      ghCommandOverride = (args) => {
        ghCalls.push([...args]);
        const respond = (status, body) => {
          const out = typeof body === 'string' ? body : JSON.stringify(body);
          return status >= 400
            ? { ok: false, status: 1, stdout: '', stderr: out, error: '', signal: null }
            : { ok: true, status: 0, stdout: out, stderr: '', error: '', signal: null };
        };
        if (args[0] === 'api') {
          let i = 1;
          while (i < args.length && String(args[i]).startsWith('--')) i += 1;
          const endpoint = String(args[i] || '');
          const slurp = args.includes('--slurp');
          if (endpoint === 'user') return respond(200, 'github-actions[bot]\n');
          if (endpoint.startsWith('repos/') && endpoint.includes('/git/ref/heads/')) {
            const br = decodeURIComponent(endpoint.split('/git/ref/heads/')[1]);
            const sha = ghState.heads?.[br];
            if (!sha) return respond(404, 'HTTP 404: Not Found');
            return respond(200, { object: { type: 'commit', sha } });
          }
          if (endpoint.startsWith('repos/') && endpoint.includes('/git/ref/tags/')) {
            const tag = decodeURIComponent(endpoint.split('/git/ref/tags/')[1]);
            const sha = ghState.tags?.[tag];
            if (!sha) return respond(404, 'HTTP 404: Not Found');
            return respond(200, { object: { type: 'commit', sha } });
          }
          if (endpoint.includes('/git/matching-refs/tags')) {
            const refs = Object.entries(ghState.tags || {}).map(([tag, sha]) => ({
              ref: `refs/tags/${tag}`,
              object: { type: 'commit', sha },
            }));
            return respond(200, slurp ? [refs] : refs);
          }
          if (endpoint.includes('/contents/.github/v9-backport-state.json')) {
            const content = Buffer.from(
              JSON.stringify(ghState.queueState || { entries: {}, publishedHeads: {} }),
            ).toString('base64');
            return respond(200, { content });
          }
          if (endpoint.includes('/contents/package.json?ref=')) {
            const content = Buffer.from(JSON.stringify({ version: ghState.prHeadVersion || '8.54.14' })).toString(
              'base64',
            );
            return respond(200, { content });
          }
          if (endpoint.includes('/pulls?state=open')) {
            const prs = ghState.openPrs || [];
            return respond(200, slurp ? [prs] : prs);
          }
          const prMatch = /\/pulls\/(\d+)$/.exec(endpoint);
          if (prMatch) {
            const detail = ghState.prDetails?.[prMatch[1]];
            if (!detail) return respond(404, 'HTTP 404: Not Found');
            return respond(200, detail);
          }
          if (endpoint.includes('/pulls/') && endpoint.includes('/commits')) {
            const list = ghState.prCommits || [];
            return respond(200, slurp ? [list] : list);
          }
          if (endpoint.includes('/pulls/') && endpoint.includes('/files')) {
            const list = ghState.prFiles || [];
            return respond(200, slurp ? [list] : list);
          }
          if (endpoint.includes('/pulls/') && endpoint.includes('/reviews')) {
            return respond(200, slurp ? [[]] : []);
          }
          if (endpoint.includes('/issues/') && endpoint.includes('/events')) {
            return respond(200, slurp ? [[]] : []);
          }
          if (endpoint.includes('/issues/') && endpoint.includes('/comments')) {
            return respond(200, slurp ? [[]] : []);
          }
          if (endpoint.includes('/workflows/test.yml/runs')) {
            const runs = ghState.testRuns || [];
            return respond(200, slurp ? [{ workflow_runs: runs }] : { workflow_runs: runs });
          }
          if (endpoint.includes('/workflows/bump_version.yml/runs')) {
            const runs = ghState.bumpRuns || [];
            return respond(200, { workflow_runs: runs });
          }
          if (endpoint.includes('/workflows/build.yml/runs')) {
            const match = /branch=([^&]+)/.exec(endpoint);
            const br = match ? decodeURIComponent(match[1]) : '';
            const runs = (ghState.publishRunsByBranch && ghState.publishRunsByBranch[br]) || [];
            return respond(200, slurp ? [{ workflow_runs: runs }] : { workflow_runs: runs });
          }
          const jobsMatch = /\/actions\/runs\/(\d+)\/jobs/.exec(endpoint);
          if (jobsMatch) {
            const jobs = (ghState.jobsByRunId && ghState.jobsByRunId[jobsMatch[1]]) || [];
            return respond(200, slurp ? [{ jobs }] : { jobs });
          }
          if (endpoint.includes('/check-runs')) {
            return respond(200, slurp ? [{ check_runs: [] }] : { check_runs: [] });
          }
          if (endpoint.includes('/status?')) {
            return respond(200, slurp ? [{ statuses: [] }] : { statuses: [] });
          }
          return respond(404, `HTTP 404: unhandled endpoint ${endpoint}`);
        }
        if (args[0] === 'issue' && args[1] === 'list') return respond(200, []);
        if (args[0] === 'label' && args[1] === 'create') return respond(200, '');
        if (args[0] === 'issue' && args[1] === 'create') {
          return respond(200, 'https://github.com/Cap-go/capacitor-updater/issues/999\n');
        }
        if (args[0] === 'pr' && args[1] === 'merge') return respond(200, '');
        if (args[0] === 'workflow' && args[1] === 'run') return respond(200, '');
        if (args[0] === 'run' && args[1] === 'rerun') return respond(200, '');
        return respond(404, `HTTP 404: unhandled gh command ${args.join(' ')}`);
      };

      const gitRun = (...gitArgs) => {
        const res = runGit(gitArgs, { cwd: repoDir });
        assert.equal(res.ok, true, `git ${gitArgs.join(' ')} failed: ${res.stderr}`);
        return res.stdout.trim();
      };
      gitRun('init', '-b', 'main');
      gitRun('config', 'user.name', 'Test User');
      gitRun('config', 'user.email', 'test@example.invalid');
      writeFileSync(
        path.join(repoDir, 'package.json'),
        JSON.stringify({ name: '@capgo/capacitor-updater', version: '9.1.0' }),
      );
      gitRun('add', 'package.json');
      gitRun('commit', '-m', 'feat: main commit');
      const mainSha = gitRun('rev-parse', 'HEAD');
      gitRun('update-ref', 'refs/remotes/origin/main', mainSha);

      gitRun('checkout', '-b', 'v8');
      writeFileSync(
        path.join(repoDir, 'package.json'),
        JSON.stringify({ name: '@capgo/capacitor-updater', version: '8.54.13' }),
      );
      gitRun('add', 'package.json');
      gitRun('commit', '-m', 'chore(release): 8.54.13');
      const v8Sha = gitRun('rev-parse', 'HEAD');
      gitRun('update-ref', 'refs/remotes/origin/v8', v8Sha);

      const env = { ...process.env, GH_TOKEN: '', GITHUB_TOKEN: '' };
      const setGhState = (nextState) => {
        ghState = nextState;
        ghCalls = [];
      };
      const readGhCalls = () => ghCalls.map((call) => [...call]);
      const baseCfg = {
        targets: { v8: { npmTag: 'lts-v8', major: 8 } },
        v9Backport: {
          targetBranch: 'v8',
          stateBranch: 'backport/v9-to-v8-state',
          stateFile: '.github/v9-backport-state.json',
          autoMergeCleanPrs: true,
          skipCommits: [],
        },
        reconcile: { maxRerunAttempts: 4, publishGraceMinutes: 30, recentCommitGraceSeconds: 120 },
      };
      await fn({ repoDir, mainSha, v8Sha, env, setGhState, readGhCalls, baseCfg, gitRun });
    } finally {
      ghCommandOverride = null;
      rmSync(tmpDir, { recursive: true, force: true });
    }
  }

  // 21. End-to-end sequential npm reads through reconcileLtsReleases (Phase 1 merge, all 4 Phase 2 actions, Phase 2 refresh)
  await withReconcileFixture(async ({ repoDir, mainSha, v8Sha, env, setGhState, readGhCalls, baseCfg }) => {
    const seqFetch = (responses) => {
      let idx = 0;
      return (pkg) =>
        fetchNpmPackageMetadata(pkg, async () => {
          const payload = responses[Math.min(idx, responses.length - 1)];
          idx += 1;
          return { ok: true, json: async () => payload };
        });
    };
    const prHeadRef = `backport/v9-to-v8-${mainSha.slice(0, 8)}`;
    const prHeadSha = 'e'.repeat(40);
    const prDetail = {
      number: 1200,
      state: 'open',
      draft: false,
      user: { login: BOT_NAME },
      base: { ref: 'v8', sha: v8Sha },
      head: { ref: prHeadRef, sha: prHeadSha, repo: { full_name: 'Cap-go/capacitor-updater' } },
      mergeable: true,
      mergeable_state: 'clean',
      changed_files: 1,
    };
    const makePrState = () => ({
      heads: { v8: v8Sha },
      tags: { '8.54.12': v8Sha },
      queueState: {
        entries: {},
        publishedHeads: {
          [prHeadRef]: {
            headSha: prHeadSha,
            sourceSha: mainSha,
            prNumber: '1200',
            updatedAt: '2026-12-30T10:00:00.000Z',
          },
        },
      },
      prHeadVersion: '8.54.14',
      openPrs: [prDetail],
      prDetails: { 1200: prDetail },
      prCommits: [
        {
          sha: prHeadSha,
          parents: [{ sha: v8Sha }],
          commit: {
            message: `fix: backport\n\nBackported-from: ${mainSha}\n`,
            author: { name: BOT_NAME, email: BOT_EMAIL },
            committer: { name: BOT_NAME, email: BOT_EMAIL },
          },
          author: { login: BOT_NAME },
          committer: { login: BOT_NAME },
        },
      ],
      prFiles: [{ filename: 'package.json' }],
      testRuns: [
        {
          id: 501,
          event: 'pull_request',
          head_sha: prHeadSha,
          head_branch: prHeadRef,
          head_repository: { full_name: 'Cap-go/capacitor-updater' },
          status: 'completed',
          conclusion: 'success',
          run_attempt: 1,
          created_at: '2026-12-30T10:05:00.000Z',
          pull_requests: [{ number: 1200, head: { ref: prHeadRef }, base: { ref: 'v8' } }],
        },
      ],
    });
    const valid85412 = { versions: { '8.54.12': {} }, 'dist-tags': { 'lts-v8': '8.54.12' } };
    const malformedSecond = { versions: { error: null }, 'dist-tags': { 'lts-v8': { value: '8.54.14' } } };
    const prereleaseTarget = {
      versions: { '8.54.12': {}, '9.0.0-beta.1': {} },
      'dist-tags': { 'lts-v8': '9.0.0-beta.1' },
    };
    const validWithBeta = {
      versions: { '8.54.12': {}, '9.0.0-beta.1': {} },
      'dist-tags': { 'lts-v8': '8.54.12', beta: '9.0.0-beta.1' },
    };

    // Phase 1: malformed second read blocks merge and fails closed before Phase 2
    setGhState(makePrState());
    await assert.rejects(
      reconcileLtsReleases({
        repoRoot: repoDir,
        repoSlug: 'Cap-go/capacitor-updater',
        pkgName: '@capgo/capacitor-updater',
        config: baseCfg,
        env,
        existingTags: new Set(['8.54.12', '8.54.13']),
        branchFilter: 'v8',
        runV9Backport: true,
        dryRun: false,
        nowMs: Date.now(),
        fetchNpmMetadata: seqFetch([valid85412, malformedSecond]),
      }),
      /Malformed npm registry response/,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'pr' && c[1] === 'merge'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Phase 1: prerelease target channel on second read blocks merge
    setGhState(makePrState());
    await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.12', '8.54.13']),
      branchFilter: 'v8',
      runV9Backport: true,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: seqFetch([valid85412, prereleaseTarget]),
    });
    assert.equal(
      readGhCalls().some((c) => c[0] === 'pr' && c[1] === 'merge'),
      false,
    );

    // Phase 1: unrelated prerelease beta channel still permits merge
    setGhState(makePrState());
    await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.12', '8.54.13']),
      branchFilter: 'v8',
      runV9Backport: true,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: seqFetch([valid85412, validWithBeta]),
    });
    assert.equal(
      readGhCalls().some((c) => c[0] === 'pr' && c[1] === 'merge'),
      true,
    );

    // Phase 2: all 4 branch actions refuse malformed or prerelease-channel second reads
    const phase2Cases = [
      {
        name: 'dispatch-bump',
        tags: new Set(['8.54.12']),
        state: {
          heads: { v8: v8Sha },
          tags: { '8.54.12': v8Sha },
          bumpRuns: [],
          publishRunsByBranch: {},
          jobsByRunId: {},
        },
      },
      {
        name: 'rerun-failed-bump',
        tags: new Set(['8.54.12']),
        state: {
          heads: { v8: v8Sha },
          tags: { '8.54.12': v8Sha },
          bumpRuns: [
            {
              id: 701,
              head_sha: v8Sha,
              status: 'completed',
              conclusion: 'failure',
              run_attempt: 1,
              updated_at: new Date(Date.now() - 10 * 60_000).toISOString(),
            },
          ],
          publishRunsByBranch: {},
          jobsByRunId: {
            701: [
              {
                id: 7011,
                name: 'iOS example app Maestro smoke / manual-zip',
                conclusion: 'failure',
                run_attempt: 1,
                steps: [{ name: 'Run Maestro smoke tests', conclusion: 'failure' }],
              },
            ],
          },
        },
      },
      {
        name: 'rerun-publish',
        tags: new Set(['8.54.13']),
        state: {
          heads: { v8: v8Sha },
          tags: { '8.54.13': v8Sha },
          bumpRuns: [],
          publishRunsByBranch: {
            '8.54.13': [
              {
                id: 702,
                head_branch: '8.54.13',
                head_sha: v8Sha,
                status: 'completed',
                conclusion: 'cancelled',
                run_attempt: 1,
                updated_at: new Date(Date.now() - 10 * 60_000).toISOString(),
              },
            ],
          },
          jobsByRunId: { 702: [] },
        },
      },
      {
        name: 'rerun-failed-publish',
        tags: new Set(['8.54.13']),
        state: {
          heads: { v8: v8Sha },
          tags: { '8.54.13': v8Sha },
          bumpRuns: [],
          publishRunsByBranch: {
            '8.54.13': [
              {
                id: 703,
                head_branch: '8.54.13',
                head_sha: v8Sha,
                status: 'completed',
                conclusion: 'failure',
                run_attempt: 1,
                updated_at: new Date(Date.now() - 10 * 60_000).toISOString(),
              },
            ],
          },
          jobsByRunId: {
            703: [
              {
                id: 7031,
                name: 'Build code and npm release',
                conclusion: 'failure',
                run_attempt: 1,
                steps: [
                  {
                    name: 'Install npm CLI for staged publishing',
                    conclusion: 'failure',
                    started_at: '2026-12-30T10:00:00Z',
                  },
                  { name: 'Stage publish to npm', conclusion: 'skipped', started_at: null },
                ],
              },
            ],
          },
        },
      },
    ];
    for (const badSecond of [malformedSecond, prereleaseTarget]) {
      for (const tc of phase2Cases) {
        setGhState(tc.state);
        const res = await reconcileLtsReleases({
          repoRoot: repoDir,
          repoSlug: 'Cap-go/capacitor-updater',
          pkgName: '@capgo/capacitor-updater',
          config: baseCfg,
          env,
          existingTags: new Set(tc.tags),
          branchFilter: 'v8',
          runV9Backport: false,
          dryRun: false,
          nowMs: Date.now() + 10 * 60_000,
          fetchNpmMetadata: seqFetch([valid85412, badSecond]),
        });
        const calls = readGhCalls();
        assert.equal(
          calls.some((c) => c[0] === 'workflow' && c[1] === 'run'),
          false,
          tc.name,
        );
        assert.equal(
          calls.some((c) => c[0] === 'run' && c[1] === 'rerun'),
          false,
          tc.name,
        );
        assert.equal(res[0].action, badSecond === malformedSecond ? 'wait' : 'open-issue', tc.name);
      }
    }

    // Phase 1 -> Phase 2 npm refresh: version published between Phase 1 start and Phase 2 returns ok without querying publish runs
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha },
      openPrs: [],
      publishRunsByBranch: {},
      jobsByRunId: {},
    });
    const refreshRes = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13']),
      branchFilter: 'v8',
      runV9Backport: true,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: seqFetch([
        valid85412,
        { versions: { '8.54.12': {}, '8.54.13': {} }, 'dist-tags': { 'lts-v8': '8.54.13' } },
      ]),
    });
    assert.equal(refreshRes[0].action, 'ok');
    assert.equal(refreshRes[0].reason, 'published');
    assert.equal(
      readGhCalls().some((c) => c.some((arg) => String(arg).includes('/workflows/build.yml/runs'))),
      false,
    );
  });

  // 22. End-to-end prefixed/bare release tags and live-tag recheck for published versions
  await withReconcileFixture(async ({ repoDir, v8Sha, env, setGhState, readGhCalls, baseCfg }) => {
    const otherSha = 'f'.repeat(40);
    const pub85413 = async () => ({
      versions: { '8.54.12': {}, '8.54.13': {} },
      distTags: { 'lts-v8': '8.54.13' },
    });
    const unpub85412 = async () => ({
      versions: { '8.54.12': {} },
      distTags: { 'lts-v8': '8.54.12' },
    });

    // Published 8.54.13 with missing initial snapshot tag, live bare tag appeared -> ok (no issue, no bump)
    setGhState({ heads: { v8: v8Sha }, tags: { '8.54.13': v8Sha }, publishRunsByBranch: {}, jobsByRunId: {} });
    const liveTagOk = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: pub85413,
    });
    assert.equal(liveTagOk[0].action, 'ok');
    assert.equal(liveTagOk[0].reason, 'published');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'issue' && c[1] === 'create'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );

    // Published 8.54.13 with neither live tag present -> open-issue tag-missing-for-published-version (no bump)
    setGhState({ heads: { v8: v8Sha }, tags: {}, publishRunsByBranch: {}, jobsByRunId: {} });
    const liveTagMissing = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: pub85413,
    });
    assert.equal(liveTagMissing[0].action, 'open-issue');
    assert.equal(liveTagMissing[0].reason, 'tag-missing-for-published-version');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Only prefixed v8.54.13 tag exists (unpublished 8.54.12) -> never dispatch bump; retries cancelled v8.54.13 run
    setGhState({
      heads: { v8: v8Sha },
      tags: { 'v8.54.13': v8Sha },
      bumpRuns: [],
      publishRunsByBranch: {
        'v8.54.13': [
          {
            id: 801,
            head_branch: 'v8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            updated_at: new Date(Date.now() - 10 * 60_000).toISOString(),
          },
        ],
      },
      jobsByRunId: { 801: [] },
    });
    const prefixedRetry = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['v8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: unpub85412,
      fetchRemoteTagInfo: (_repo, tag) =>
        tag === 'v8.54.13' ? { exists: true, commitSha: v8Sha } : { exists: false, commitSha: '' },
    });
    assert.equal(prefixedRetry[0].action, 'rerun-publish');
    assert.equal(prefixedRetry[0].runId, '801');
    assert.equal(
      readGhCalls().some((c) => c.some((arg) => String(arg).includes('/workflows/build.yml/runs'))),
      true,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun' && c[2] === '801'),
      true,
    );

    // Both bare and prefixed tags point to same commit; prefixed run succeeded, bare run cancelled -> no retry
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha, 'v8.54.13': v8Sha },
      publishRunsByBranch: {
        'v8.54.13': [
          {
            id: 802,
            head_branch: 'v8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'success',
            run_attempt: 1,
            updated_at: new Date(Date.now() - 5 * 60_000).toISOString(),
          },
        ],
        '8.54.13': [
          {
            id: 803,
            head_branch: '8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            updated_at: new Date(Date.now() - 60_000).toISOString(),
          },
        ],
      },
      jobsByRunId: { 802: [], 803: [] },
    });
    const combinedStage = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13', 'v8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: unpub85412,
      fetchRemoteTagInfo: () => ({ exists: true, commitSha: v8Sha }),
    });
    assert.equal(combinedStage[0].action, 'wait');
    assert.equal(combinedStage[0].reason, 'awaiting-npm-stage-approval-after-post-stage-failure');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Both bare and prefixed tags point to DIFFERENT commits -> conflicting-release-tags, zero mutations
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha, 'v8.54.13': otherSha },
      publishRunsByBranch: {},
      jobsByRunId: {},
    });
    const conflictRes = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13', 'v8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: unpub85412,
      fetchRemoteTagInfo: (_repo, tag) =>
        tag === 'v8.54.13'
          ? { exists: true, commitSha: otherSha }
          : tag === '8.54.13'
            ? { exists: true, commitSha: v8Sha }
            : { exists: false, commitSha: '' },
    });
    assert.equal(conflictRes[0].action, 'open-issue');
    assert.equal(conflictRes[0].reason, 'conflicting-release-tags');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Published 8.54.13 (lts-v8 = 8.54.13) with conflicting tags in initial snapshot -> conflicting-release-tags
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha, 'v8.54.13': otherSha },
      publishRunsByBranch: {},
      jobsByRunId: {},
    });
    const pubSnapshotConflict = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13', 'v8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: pub85413,
    });
    assert.equal(pubSnapshotConflict[0].action, 'open-issue');
    assert.equal(pubSnapshotConflict[0].reason, 'conflicting-release-tags');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'issue' && c[1] === 'create'),
      true,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Published 8.54.13 (lts-v8 = 8.54.13) with conflicting tags discovered on live lookup -> conflicting-release-tags
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha, 'v8.54.13': otherSha },
      publishRunsByBranch: {},
      jobsByRunId: {},
    });
    const pubLiveConflict = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: pub85413,
    });
    assert.equal(pubLiveConflict[0].action, 'open-issue');
    assert.equal(pubLiveConflict[0].reason, 'conflicting-release-tags');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Pre-dispatch npm refresh discovers 8.54.13 published while live tags conflict -> conflicting-release-tags
    let refreshIdx = 0;
    const seqUnpubThenPub = async () => {
      const val =
        refreshIdx === 0
          ? { versions: { '8.54.12': {} }, distTags: { 'lts-v8': '8.54.12' } }
          : { versions: { '8.54.12': {}, '8.54.13': {} }, distTags: { 'lts-v8': '8.54.13' } };
      refreshIdx += 1;
      return val;
    };
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha, 'v8.54.13': otherSha },
      bumpRuns: [],
      publishRunsByBranch: {},
      jobsByRunId: {},
    });
    const preDispatchConflict = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now() + 10 * 60_000,
      fetchNpmMetadata: seqUnpubThenPub,
    });
    assert.equal(preDispatchConflict[0].action, 'open-issue');
    assert.equal(preDispatchConflict[0].reason, 'conflicting-release-tags');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'workflow' && c[1] === 'run'),
      false,
    );
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // 23. Unknown npm stage outcome (started_at non-null + cancelled/failure/timed_out) must NEVER rerun
    for (const stageConclusion of ['cancelled', 'failure', 'timed_out']) {
      setGhState({
        heads: { v8: v8Sha },
        tags: { '8.54.13': v8Sha },
        publishRunsByBranch: {
          '8.54.13': [
            {
              id: 810,
              head_branch: '8.54.13',
              head_sha: v8Sha,
              status: 'completed',
              conclusion: stageConclusion,
              run_attempt: 1,
              updated_at: new Date(Date.now() - 5 * 60_000).toISOString(),
            },
          ],
        },
        jobsByRunId: {
          810: [
            {
              id: 8101,
              name: 'Build code and npm release',
              conclusion: stageConclusion,
              run_attempt: 1,
              steps: [
                {
                  name: 'Stage publish to npm',
                  conclusion: stageConclusion,
                  started_at: '2026-12-30T10:00:00Z',
                },
              ],
            },
          ],
        },
      });
      const unknownStageRes = await reconcileLtsReleases({
        repoRoot: repoDir,
        repoSlug: 'Cap-go/capacitor-updater',
        pkgName: '@capgo/capacitor-updater',
        config: baseCfg,
        env,
        existingTags: new Set(['8.54.13']),
        branchFilter: 'v8',
        runV9Backport: false,
        dryRun: false,
        nowMs: Date.now(),
        fetchNpmMetadata: unpub85412,
      });
      assert.equal(unknownStageRes[0].action, 'open-issue', stageConclusion);
      assert.equal(unknownStageRes[0].reason, 'stage-publish-outcome-unknown', stageConclusion);
      assert.equal(
        readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
        false,
        stageConclusion,
      );
      const issueCall = readGhCalls().find((c) => c[0] === 'issue' && c[1] === 'create');
      assert.ok(issueCall, `expected attention issue for ${stageConclusion}`);
      const bodyIdx = issueCall.indexOf('--body');
      assert.ok(bodyIdx !== -1 && issueCall[bodyIdx + 1].includes('npm stage list @capgo/capacitor-updater'));
    }

    // Prior run had unknown stage outcome; newer run cancelled before stage started -> still open-issue, NEVER rerun
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha },
      publishRunsByBranch: {
        '8.54.13': [
          {
            id: 811,
            head_branch: '8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            created_at: new Date(Date.now() - 10 * 60_000).toISOString(),
            updated_at: new Date(Date.now() - 9 * 60_000).toISOString(),
          },
          {
            id: 812,
            head_branch: '8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            created_at: new Date(Date.now() - 5 * 60_000).toISOString(),
            updated_at: new Date(Date.now() - 4 * 60_000).toISOString(),
          },
        ],
      },
      jobsByRunId: {
        811: [
          {
            id: 8111,
            name: 'Build code and npm release',
            conclusion: 'cancelled',
            run_attempt: 1,
            steps: [{ name: 'Stage publish to npm', conclusion: 'cancelled', started_at: '2026-12-30T10:00:00Z' }],
          },
        ],
        812: [
          {
            id: 8121,
            name: 'Build code and npm release',
            conclusion: 'cancelled',
            run_attempt: 1,
            steps: [{ name: 'Stage publish to npm', conclusion: 'skipped', started_at: null }],
          },
        ],
      },
    });
    const crossRunUnknown = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: unpub85412,
    });
    assert.equal(crossRunUnknown[0].action, 'open-issue');
    assert.equal(crossRunUnknown[0].reason, 'stage-publish-outcome-unknown');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
      false,
    );

    // Run cancelled BEFORE Stage publish to npm started (started_at: null) -> STILL reruns
    setGhState({
      heads: { v8: v8Sha },
      tags: { '8.54.13': v8Sha },
      publishRunsByBranch: {
        '8.54.13': [
          {
            id: 813,
            head_branch: '8.54.13',
            head_sha: v8Sha,
            status: 'completed',
            conclusion: 'cancelled',
            run_attempt: 1,
            updated_at: new Date(Date.now() - 5 * 60_000).toISOString(),
          },
        ],
      },
      jobsByRunId: {
        813: [
          {
            id: 8131,
            name: 'Build code and npm release',
            conclusion: 'cancelled',
            run_attempt: 1,
            steps: [{ name: 'Stage publish to npm', conclusion: 'cancelled', started_at: null }],
          },
        ],
      },
    });
    const preStageCancel = await reconcileLtsReleases({
      repoRoot: repoDir,
      repoSlug: 'Cap-go/capacitor-updater',
      pkgName: '@capgo/capacitor-updater',
      config: baseCfg,
      env,
      existingTags: new Set(['8.54.13']),
      branchFilter: 'v8',
      runV9Backport: false,
      dryRun: false,
      nowMs: Date.now(),
      fetchNpmMetadata: unpub85412,
    });
    assert.equal(preStageCancel[0].action, 'rerun-publish');
    assert.equal(preStageCancel[0].runId, '813');
    assert.equal(
      readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun' && c[2] === '813'),
      true,
    );

    // Omitted started_at with failure or timed_out on Stage publish to npm (lone and cross-run) -> open-issue, NEVER rerun
    for (const omittedConclusion of ['failure', 'timed_out']) {
      setGhState({
        heads: { v8: v8Sha },
        tags: { '8.54.13': v8Sha },
        publishRunsByBranch: {
          '8.54.13': [
            {
              id: 814,
              head_branch: '8.54.13',
              head_sha: v8Sha,
              status: 'completed',
              conclusion: omittedConclusion,
              run_attempt: 1,
              updated_at: new Date(Date.now() - 5 * 60_000).toISOString(),
            },
          ],
        },
        jobsByRunId: {
          814: [
            {
              id: 8141,
              name: 'Build code and npm release',
              conclusion: omittedConclusion,
              run_attempt: 1,
              steps: [{ name: 'Stage publish to npm', conclusion: omittedConclusion }],
            },
          ],
        },
      });
      const loneOmitted = await reconcileLtsReleases({
        repoRoot: repoDir,
        repoSlug: 'Cap-go/capacitor-updater',
        pkgName: '@capgo/capacitor-updater',
        config: baseCfg,
        env,
        existingTags: new Set(['8.54.13']),
        branchFilter: 'v8',
        runV9Backport: false,
        dryRun: false,
        nowMs: Date.now(),
        fetchNpmMetadata: unpub85412,
      });
      assert.equal(loneOmitted[0].action, 'open-issue', `lone ${omittedConclusion}`);
      assert.equal(loneOmitted[0].reason, 'stage-publish-outcome-unknown', `lone ${omittedConclusion}`);
      assert.equal(
        readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
        false,
        `lone ${omittedConclusion}`,
      );
      const loneIssueCall = readGhCalls().find((c) => c[0] === 'issue' && c[1] === 'create');
      assert.ok(loneIssueCall, `expected issue for lone ${omittedConclusion}`);
      const loneBodyIdx = loneIssueCall.indexOf('--body');
      assert.ok(
        loneBodyIdx !== -1 && loneIssueCall[loneBodyIdx + 1].includes('npm stage list @capgo/capacitor-updater'),
      );

      setGhState({
        heads: { v8: v8Sha },
        tags: { '8.54.13': v8Sha },
        publishRunsByBranch: {
          '8.54.13': [
            {
              id: 811,
              head_branch: '8.54.13',
              head_sha: v8Sha,
              status: 'completed',
              conclusion: omittedConclusion,
              run_attempt: 1,
              created_at: new Date(Date.now() - 10 * 60_000).toISOString(),
              updated_at: new Date(Date.now() - 9 * 60_000).toISOString(),
            },
            {
              id: 812,
              head_branch: '8.54.13',
              head_sha: v8Sha,
              status: 'completed',
              conclusion: 'cancelled',
              run_attempt: 1,
              created_at: new Date(Date.now() - 5 * 60_000).toISOString(),
              updated_at: new Date(Date.now() - 4 * 60_000).toISOString(),
            },
          ],
        },
        jobsByRunId: {
          811: [
            {
              id: 8111,
              name: 'Build code and npm release',
              conclusion: omittedConclusion,
              run_attempt: 1,
              steps: [{ name: 'Stage publish to npm', conclusion: omittedConclusion }],
            },
          ],
          812: [
            {
              id: 8121,
              name: 'Build code and npm release',
              conclusion: 'cancelled',
              run_attempt: 1,
              steps: [{ name: 'Stage publish to npm', conclusion: 'skipped', started_at: null }],
            },
          ],
        },
      });
      const crossRunOmitted = await reconcileLtsReleases({
        repoRoot: repoDir,
        repoSlug: 'Cap-go/capacitor-updater',
        pkgName: '@capgo/capacitor-updater',
        config: baseCfg,
        env,
        existingTags: new Set(['8.54.13']),
        branchFilter: 'v8',
        runV9Backport: false,
        dryRun: false,
        nowMs: Date.now(),
        fetchNpmMetadata: unpub85412,
      });
      assert.equal(crossRunOmitted[0].action, 'open-issue', `cross-run ${omittedConclusion}`);
      assert.equal(crossRunOmitted[0].reason, 'stage-publish-outcome-unknown', `cross-run ${omittedConclusion}`);
      assert.equal(
        readGhCalls().some((c) => c[0] === 'run' && c[1] === 'rerun'),
        false,
        `cross-run ${omittedConclusion}`,
      );
    }
  });

  console.log('reconcile-lts-publish self-test passed');
}

const isDirectRun = process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;

if (isDirectRun) {
  const args = parseCliArgs(process.argv.slice(2));
  if (args.selfTest) {
    await runSelfTest();
    process.exit(0);
  }
  await reconcileLtsReleases({
    dryRun: args.dryRun ?? undefined,
    branchFilter: args.branchFilter ?? undefined,
  });
}
