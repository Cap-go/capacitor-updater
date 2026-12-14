#!/usr/bin/env node
/**
 * Automated post-v9 backporter from main (Capacitor 9) onto v8 (Capacitor 8 LTS).
 *
 * Strategy:
 * 1. Ensure mainUntil is already merged into v8 and no managed v9-backport PR is already open.
 * 2. Read queue state from a dedicated orphan branch (`backport/v9-to-v8-state`) so state-only
 *    updates never trigger v8 -> v5/v6/v7 cascades.
 * 3. Walk main commits in topological parent-before-child order from v9Backport.startAfter.
 * 4. Skip already-recorded commits, release chores, already-backported commits, closed-unmerged PRs,
 *    skipCommits/trailers, and protected-path-only commits.
 * 5. For each candidate: try clean `git cherry-pick --no-commit`, restore protected paths,
 *    apply v8 constraints + bump patch version (falling back on constraint errors), validate final
 *    staged diff for protected files & v9 markers, and run `bun` verification in a secret-free env.
 * 6. If cherry-pick conflicts, introduces v9-only markers, or fails verification, install base v8
 *    dependencies cleanly (with `--ignore-scripts` and strict dep-fingerprint invalidation) before
 *    entering the networkless Codex sandbox (`CODEX_API_KEY`, no `GH_TOKEN`).
 *
 * Usage:
 *   node .github/scripts/backport-v9-to-v8.mjs
 *   node .github/scripts/backport-v9-to-v8.mjs --self-test
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { applyConstraints, loadConfig, resolveConfigPath } from './restore-lts-constraints.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..', '..');

const TOTAL_BUDGET_MS = 450_000;
const VERIFY_RESERVE_MS = 120_000;
const MIN_CODEX_BUDGET_MS = 90_000;
const MIN_CHERRY_PICK_BUDGET_MS = 60_000;
const DEFAULT_CMD_TIMEOUT_MS = 120_000;
const MIN_STEP_TIMEOUT_MS = 15_000;
const MAX_PATCH_PREVIEW_CHARS = 30_000;
const VALID_SHA_RE = /^[0-9a-f]{7,40}$/i;
const IGNORED_SUBJECT_RE = /^(chore\(release\):|docs:\s*update doc$|chore:\s*commit any remaining changes$)/i;
const SKIP_BACKPORT_TRAILER_RE = /^(?:backport:\s*none|skip-backport:\s*true)\s*$/im;
const CODEX_SKIP_DECISION_RE = /^\s*BACKPORT_DECISION:\s*(NOT_APPLICABLE|ALREADY_COVERED)(?:\s*[:-]?\s*(.*))?$/im;

const SAFE_TOOL_ENV_KEYS = [
  'PATH',
  'HOME',
  'USER',
  'TMPDIR',
  'TEMP',
  'TMP',
  'LANG',
  'LC_ALL',
  'BUN_INSTALL',
  'CI',
  'TERM',
  'SystemRoot',
];

export const PROTECTED_PATHS = [
  '.github/workflows',
  '.github/scripts',
  '.github/lts-backport.json',
  '.github/sibling-sync.json',
  '.github/v9-backport-state.json',
  'scripts/test-release-workflows.mjs',
  'example-app/android',
  'example-app/ios',
  'android/gradle',
  'android/gradlew',
  'android/gradlew.bat',
  'CHANGELOG.md',
  'bun.lock',
  'example-app/bun.lock',
];

const V9_MARKER_SCOPED_PREFIXES = ['src/', 'ios/Sources/', 'android/src/main/'];
const V9_MARKER_EXACT_FILES = new Set(['Package.swift', 'CapgoCapacitorUpdater.podspec', 'package.json']);

const V9_MARKER_RULES = [
  { name: 'ionic-team/capacitor.git SwiftPM dependency', pattern: /ionic-team\/capacitor\.git/ },
  { name: 'Capacitor 9 podspec dependency', pattern: /Capacitor',\s*'~>\s*9/ },
  { name: 'Capacitor 9 npm dependency range', pattern: /"@capacitor\/[^"]+"\s*:\s*"\^9/ },
  {
    name: 'v9 updaterEvent listener API',
    pattern:
      /(?:\bUPDATER_EVENT\b|\bupdaterEventPayload\b|\bUpdaterEvent\b|\bCapacitorUpdaterPlugin\.updaterEvent\b|["']updaterEvent["'])/,
  },
  {
    name: 'v9 directUpdate removal behavior',
    pattern:
      /(?:directUpdate is no longer supported|REMOVED_DIRECT_UPDATE_CONFIG_KEY|directUpdate config option was removed in 9\.0\.0)/,
  },
];

export function buildSanitizedToolEnv(sourceEnv = process.env) {
  const env = {};
  for (const key of SAFE_TOOL_ENV_KEYS) {
    if (sourceEnv[key] !== undefined) {
      env[key] = sourceEnv[key];
    }
  }
  return env;
}

export function buildGitRemoteEnv(ghToken, sourceEnv = process.env) {
  const env = buildSanitizedToolEnv(sourceEnv);
  if (sourceEnv.SSH_AUTH_SOCK !== undefined) {
    env.SSH_AUTH_SOCK = sourceEnv.SSH_AUTH_SOCK;
  }
  if (ghToken) {
    const basicAuth = Buffer.from(`x-access-token:${ghToken}`, 'utf8').toString('base64');
    env.GIT_CONFIG_COUNT = '1';
    env.GIT_CONFIG_KEY_0 = 'http.https://github.com/.extraheader';
    env.GIT_CONFIG_VALUE_0 = `AUTHORIZATION: basic ${basicAuth}`;
  }
  return env;
}

function buildGhEnv(ghToken, sourceEnv = process.env) {
  const env = buildSanitizedToolEnv(sourceEnv);
  if (ghToken) {
    env.GH_TOKEN = ghToken;
  }
  return env;
}

export function redactSecrets(text, secrets = []) {
  let out = String(text ?? '');
  for (const secret of secrets) {
    const value = String(secret || '');
    if (value.length >= 4) {
      out = out.split(value).join('[REDACTED]');
    }
  }
  return out;
}

export function resolveBackportModel({ optionModel, envModel, configModel } = {}) {
  for (const candidate of [optionModel, envModel, configModel]) {
    const trimmed = String(candidate ?? '').trim();
    if (trimmed) {
      return trimmed;
    }
  }
  return 'gpt-5.4';
}

export function computeCodexBudgetMs({
  totalBudgetMs,
  elapsedMs,
  codexTimeoutMs,
  verifyReserveMs = VERIFY_RESERVE_MS,
}) {
  const remainingForCodex = Number(totalBudgetMs) - Number(elapsedMs) - Number(verifyReserveMs);
  return Math.min(Number(codexTimeoutMs), remainingForCodex);
}

export function parseCodexSkipDecision(outputText) {
  const match = CODEX_SKIP_DECISION_RE.exec(String(outputText || ''));
  if (!match) {
    return null;
  }
  return {
    decision: match[1].toUpperCase(),
    reason: String(match[2] || '').trim(),
  };
}

function remainingStepTimeoutMs(startTime, totalBudgetMs) {
  if (!startTime || !totalBudgetMs) {
    return DEFAULT_CMD_TIMEOUT_MS;
  }
  const remaining = totalBudgetMs - (Date.now() - startTime);
  if (remaining < MIN_STEP_TIMEOUT_MS) {
    return null;
  }
  return Math.min(DEFAULT_CMD_TIMEOUT_MS, remaining);
}

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, {
    encoding: 'utf8',
    stdio: 'pipe',
    maxBuffer: 20 * 1024 * 1024,
    ...opts,
  });
}

function tryRun(cmd, args, opts = {}) {
  const effectiveOpts = {
    encoding: 'utf8',
    stdio: 'pipe',
    maxBuffer: 20 * 1024 * 1024,
    ...opts,
  };
  if (effectiveOpts.timeout !== undefined && effectiveOpts.killSignal === undefined) {
    effectiveOpts.killSignal = 'SIGKILL';
  }
  const res = spawnSync(cmd, args, effectiveOpts);
  const rawStderr = typeof res.stderr === 'string' ? res.stderr : res.stderr ? res.stderr.toString('utf8') : '';
  const errMsg = res.error ? String(res.error.message || res.error) : '';
  return {
    ok: res.status === 0 && !res.error,
    status: res.status,
    stdout: res.stdout ?? '',
    stderr: rawStderr || errMsg,
  };
}

function tryRunGitRemote(args, { cwd, ghToken = '', timeout = DEFAULT_CMD_TIMEOUT_MS, secretsToRedact = [] } = {}) {
  const res = tryRun('git', args, {
    cwd,
    env: buildGitRemoteEnv(ghToken),
    timeout,
  });
  return {
    ...res,
    stdout: redactSecrets(res.stdout, secretsToRedact),
    stderr: redactSecrets(res.stderr, secretsToRedact),
  };
}

function runGitRemote(args, { cwd, ghToken = '', timeout = DEFAULT_CMD_TIMEOUT_MS, secretsToRedact = [] } = {}) {
  const res = tryRunGitRemote(args, { cwd, ghToken, timeout, secretsToRedact });
  if (!res.ok) {
    const detail = (res.stderr || res.stdout || `exit code ${res.status}`).trim();
    throw new Error(`git ${args[0]} failed: ${redactSecrets(detail, secretsToRedact)}`);
  }
  return res.stdout;
}

function isSafeRef(ref) {
  return Boolean(ref) && /^[A-Za-z0-9._/-]+$/.test(ref) && !ref.startsWith('-') && !ref.includes('..');
}

export function isProtectedFile(filePath, protectedPaths = PROTECTED_PATHS) {
  const normalized = String(filePath).replace(/^\/+/, '');
  return protectedPaths.some((p) => {
    const clean = p.replace(/\/+$/, '');
    return normalized === clean || normalized.startsWith(`${clean}/`);
  });
}

export function parseVersionTriple(version) {
  const match = /^(\d+)\.(\d+)\.(\d+)$/.exec(String(version || '').trim());
  if (!match) {
    return null;
  }
  return [Number(match[1]), Number(match[2]), Number(match[3])];
}

export function compareVersionTriples(a, b) {
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) {
      return a[i] - b[i];
    }
  }
  return 0;
}

export function highestVersion(versions) {
  let best = null;
  let bestStr = null;
  for (const raw of versions) {
    const parsed = parseVersionTriple(raw);
    if (!parsed) {
      continue;
    }
    if (!best || compareVersionTriples(parsed, best) > 0) {
      best = parsed;
      bestStr = `${parsed[0]}.${parsed[1]}.${parsed[2]}`;
    }
  }
  return bestStr;
}

export function extractBackportedShas(logText) {
  const shas = new Set();
  if (!logText) {
    return shas;
  }
  const re = /(?:Backported-from:\s*|cherry picked from commit\s+)([0-9a-f]{7,40})/gi;
  let match;
  while ((match = re.exec(logText)) !== null) {
    shas.add(match[1].toLowerCase());
  }
  return shas;
}

function isShaInSet(sha, shaSet) {
  const lower = String(sha || '').toLowerCase();
  if (!lower) {
    return false;
  }
  if (shaSet.has(lower)) {
    return true;
  }
  for (const known of shaSet) {
    if (lower.startsWith(known) || known.startsWith(lower)) {
      return true;
    }
  }
  return false;
}

export function classifyCommitForSkip({
  sha,
  subject,
  fullMessage = '',
  changedFiles,
  state,
  backportedShas,
  skipCommits = [],
  explicitCommit = false,
  protectedPaths = PROTECTED_PATHS,
}) {
  const recorded = state?.entries?.[sha];
  if (recorded) {
    const recordedStatus = recorded.status || 'done';
    const retryable = explicitCommit && (recordedStatus === 'skipped' || recordedStatus === 'rejected');
    if (!retryable) {
      return { skip: true, reason: `already-recorded:${recordedStatus}` };
    }
  }
  if (isShaInSet(sha, backportedShas)) {
    return { skip: true, reason: 'already-in-v8' };
  }
  if (!explicitCommit) {
    const skipSet = new Set(
      (Array.isArray(skipCommits) ? skipCommits : []).map((s) => String(s || '').trim().toLowerCase()).filter(Boolean),
    );
    if (isShaInSet(sha, skipSet)) {
      return { skip: true, reason: 'config-skip-list' };
    }
    if (SKIP_BACKPORT_TRAILER_RE.test(String(fullMessage || ''))) {
      return { skip: true, reason: 'skip-backport-trailer' };
    }
  }
  if (IGNORED_SUBJECT_RE.test(String(subject || '').trim())) {
    return { skip: true, reason: 'release-or-ci-chore' };
  }
  if (!changedFiles || changedFiles.length === 0) {
    return { skip: true, reason: 'empty-commit' };
  }
  if (changedFiles.every((file) => isProtectedFile(file, protectedPaths))) {
    return { skip: true, reason: 'protected-paths-only' };
  }
  return { skip: false, reason: null };
}

export function matchOpenManagedBackportPr(prs, targetBranch) {
  if (!Array.isArray(prs)) {
    return null;
  }
  const branchPrefix = `backport/v9-to-${targetBranch}-`;
  for (const pr of prs) {
    const headRefName = String(pr?.headRefName || '');
    const labels = Array.isArray(pr?.labels) ? pr.labels.map((l) => (typeof l === 'string' ? l : l?.name)) : [];
    if (headRefName.startsWith(branchPrefix) || labels.includes('v9-backport')) {
      return { number: String(pr.number || ''), headRefName };
    }
  }
  return null;
}

function findOpenManagedBackportPr(repoSlug, targetBranch, ghEnv, secretsToRedact = []) {
  const res = tryRun(
    'gh',
    ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--state', 'open', '--json', 'number,headRefName,labels'],
    { env: ghEnv, timeout: 30_000 },
  );
  if (!res.ok) {
    throw new Error(
      `Failed to query open ${targetBranch} backport PRs: ${redactSecrets((res.stderr || res.stdout).trim(), secretsToRedact)}`,
    );
  }
  let prs;
  try {
    prs = JSON.parse(res.stdout || '[]');
  } catch (err) {
    throw new Error(`Invalid JSON from gh pr list: ${err instanceof Error ? err.message : String(err)}`);
  }
  return matchOpenManagedBackportPr(prs, targetBranch);
}

export function classifyPrListStates(prs) {
  if (!Array.isArray(prs) || prs.length === 0) {
    return { status: 'none', prNumber: null };
  }
  const merged = prs.find((p) => String(p?.state || '').toUpperCase() === 'MERGED' || Boolean(p?.mergedAt));
  if (merged) {
    return { status: 'merged', prNumber: String(merged.number || '') || null };
  }
  const open = prs.find((p) => String(p?.state || '').toUpperCase() === 'OPEN');
  if (open) {
    return { status: 'open', prNumber: String(open.number || '') || null };
  }
  const closed = prs.find((p) => String(p?.state || '').toUpperCase() === 'CLOSED');
  if (closed) {
    return { status: 'closed-unmerged', prNumber: String(closed.number || '') || null };
  }
  return { status: 'none', prNumber: null };
}

function lookupBackportPrState(repoSlug, targetBranch, branchName, ghEnv, secretsToRedact = []) {
  const res = tryRun(
    'gh',
    ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'all', '--json', 'number,state,mergedAt'],
    { env: ghEnv, timeout: 30_000 },
  );
  if (!res.ok) {
    throw new Error(
      `Failed to inspect PR history for ${branchName}: ${redactSecrets((res.stderr || res.stdout).trim(), secretsToRedact)}`,
    );
  }
  let prs;
  try {
    prs = JSON.parse(res.stdout || '[]');
  } catch (err) {
    throw new Error(`Invalid JSON from gh pr list for ${branchName}: ${err instanceof Error ? err.message : String(err)}`);
  }
  return classifyPrListStates(prs);
}

function isV9MarkerScopedFile(filePath) {
  const normalized = String(filePath || '').replace(/^\/+/, '');
  if (V9_MARKER_EXACT_FILES.has(normalized)) {
    return true;
  }
  return V9_MARKER_SCOPED_PREFIXES.some((prefix) => normalized.startsWith(prefix));
}

export function detectV9OnlyMarkers(diffText) {
  const findings = [];
  if (!diffText) {
    return findings;
  }
  let currentFile = '';
  for (const line of String(diffText).split('\n')) {
    if (line.startsWith('diff --git ')) {
      const match = /^diff --git a\/(.+?) b\/(.+)$/.exec(line);
      currentFile = match ? match[2] : '';
      continue;
    }
    if (line.startsWith('+++ b/')) {
      currentFile = line.slice('+++ b/'.length).trim();
      continue;
    }
    if (line.startsWith('+++') || !line.startsWith('+')) {
      continue;
    }
    if (!isV9MarkerScopedFile(currentFile)) {
      continue;
    }
    const added = line.slice(1);
    for (const rule of V9_MARKER_RULES) {
      if (rule.pattern.test(added)) {
        findings.push({
          file: currentFile,
          rule: rule.name,
          line: added.trim().slice(0, 140),
        });
      }
    }
  }
  return findings;
}

export function validateStagedDiff({
  repoRoot,
  baseRef,
  protectedPaths = PROTECTED_PATHS,
  allowRootLockfile = false,
}) {
  const stagedFilesOut = run('git', ['diff', '--cached', '--name-only', baseRef], { cwd: repoRoot }).trim();
  const stagedFiles = stagedFilesOut ? stagedFilesOut.split('\n').filter(Boolean) : [];
  if (stagedFiles.length === 0) {
    return { ok: false, error: 'Final staged diff is empty', files: stagedFiles, markers: [] };
  }
  const forbidden = stagedFiles.filter((file) => {
    const normalized = String(file).replace(/^\/+/, '');
    if (allowRootLockfile && normalized === 'bun.lock') {
      return false;
    }
    return isProtectedFile(normalized, protectedPaths);
  });
  if (forbidden.length > 0) {
    return {
      ok: false,
      error: `Protected file(s) staged after verification: ${forbidden.join(', ')}`,
      files: stagedFiles,
      markers: [],
    };
  }
  const diffOut = run('git', ['diff', '--cached', baseRef], { cwd: repoRoot });
  const markers = detectV9OnlyMarkers(diffOut);
  if (markers.length > 0) {
    const summary = markers.map((m) => `${m.file} (${m.rule}): ${m.line}`).slice(0, 5).join('; ');
    return {
      ok: false,
      error: `Detected Capacitor 9-only markers in final staged diff: ${summary}`,
      files: stagedFiles,
      markers,
    };
  }
  return { ok: true, error: null, files: stagedFiles, markers: [] };
}

export function restoreProtectedPaths(repoRoot, baseRef, protectedPaths = PROTECTED_PATHS) {
  for (const relPath of protectedPaths) {
    tryRun('git', ['rm', '-rf', '--ignore-unmatch', '-q', '--', relPath], { cwd: repoRoot });
    fs.rmSync(path.join(repoRoot, relPath), { recursive: true, force: true });
    if (tryRun('git', ['cat-file', '-e', `${baseRef}:${relPath}`], { cwd: repoRoot }).ok) {
      run('git', ['checkout', baseRef, '--', relPath], { cwd: repoRoot });
    }
  }
}

export function resetBranchToBase(repoRoot, baseRef, depTracker = null, baseDepsKey = null) {
  tryRun('git', ['cherry-pick', '--abort'], { cwd: repoRoot });
  run('git', ['reset', '--hard', baseRef], { cwd: repoRoot });
  run('git', ['clean', '-fd'], { cwd: repoRoot });
  if (depTracker && depTracker.installedKey !== null && depTracker.installedKey !== baseDepsKey) {
    fs.rmSync(path.join(repoRoot, 'node_modules'), { recursive: true, force: true });
    depTracker.installedKey = null;
  }
}

function readJsonFromGitRef(repoRoot, ref, filePath) {
  const res = tryRun('git', ['show', `${ref}:${filePath}`], { cwd: repoRoot });
  if (!res.ok) {
    return null;
  }
  try {
    return JSON.parse(res.stdout);
  } catch {
    return null;
  }
}

function packageDepsSnapshot(pkg) {
  return JSON.stringify({
    dependencies: pkg?.dependencies ?? {},
    devDependencies: pkg?.devDependencies ?? {},
    peerDependencies: pkg?.peerDependencies ?? {},
  });
}

export function computeDepsFingerprint(repoRoot) {
  const hash = crypto.createHash('sha256');
  const pkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8'));
  hash.update(packageDepsSnapshot(pkg));
  hash.update('\0');
  const lockPath = path.join(repoRoot, 'bun.lock');
  if (fs.existsSync(lockPath)) {
    hash.update(fs.readFileSync(lockPath));
  }
  return hash.digest('hex');
}

function computeRefDepsFingerprint(repoRoot, ref) {
  const hash = crypto.createHash('sha256');
  const pkg = readJsonFromGitRef(repoRoot, ref, 'package.json');
  hash.update(packageDepsSnapshot(pkg));
  hash.update('\0');
  const lockRes = tryRun('git', ['show', `${ref}:bun.lock`], {
    cwd: repoRoot,
    encoding: null,
  });
  if (lockRes.ok && lockRes.stdout) {
    hash.update(lockRes.stdout);
  }
  return hash.digest('hex');
}

function pinBaseVersionBeforeRestore(repoRoot, baseV8Version) {
  const pkgPath = path.join(repoRoot, 'package.json');
  const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
  if (pkg.version !== baseV8Version) {
    pkg.version = baseV8Version;
    fs.writeFileSync(pkgPath, `${JSON.stringify(pkg, null, 2)}\n`);
  }
}

function readNextV8BaseVersion(repoRoot, targetBranch) {
  const pkg = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, 'package.json');
  const pkgVersion = pkg?.version || '8.0.0';
  const tagsRes = tryRun('git', ['tag', '-l', '8.*'], { cwd: repoRoot });
  const tags = tagsRes.ok ? tagsRes.stdout.split('\n').map((s) => s.trim()).filter(Boolean) : [];
  return highestVersion([pkgVersion, ...tags]) || pkgVersion;
}

function ensureLabels(repo, env) {
  const labels = [
    ['automated', '0e8a16', 'Fully automated workflow-managed change'],
    ['needs-attention', 'b60205', 'Needs human follow-up'],
    ['merge-conflict', 'd93f0b', 'Merge conflict detected during automation'],
    ['lts-backport', '1d76db', 'Automated backport onto an LTS Capacitor branch'],
    ['v9-backport', '5319e7', 'Automated backport from main (v9) onto v8'],
  ];
  for (const [name, color, description] of labels) {
    if (!tryRun('gh', ['api', `repos/${repo}/labels/${name}`], { env, timeout: 30_000 }).ok) {
      tryRun('gh', ['label', 'create', name, '--repo', repo, '--color', color, '--description', description], {
        env,
        timeout: 30_000,
      });
    }
  }
}

function createOrUpdateIssue(repo, title, body, searchTitle, env) {
  const hasIssuesRes = tryRun('gh', ['api', `repos/${repo}`, '--jq', '.has_issues'], { env, timeout: 30_000 });
  if (!hasIssuesRes.ok || hasIssuesRes.stdout.trim() !== 'true') {
    return null;
  }
  ensureLabels(repo, env);
  const existing = tryRun(
    'gh',
    ['issue', 'list', '--repo', repo, '--state', 'open', '--search', `${searchTitle} in:title`, '--json', 'number', '-q', '.[0].number'],
    { env, timeout: 30_000 },
  );
  if (existing.ok && existing.stdout.trim()) {
    const num = existing.stdout.trim();
    tryRun('gh', ['issue', 'comment', num, '--repo', repo, '--body', body], { env, timeout: 30_000 });
    return num;
  }
  const created = tryRun(
    'gh',
    [
      'issue',
      'create',
      '--repo',
      repo,
      '--title',
      title,
      '--body',
      body,
      '--label',
      'lts-backport',
      '--label',
      'v9-backport',
      '--label',
      'merge-conflict',
      '--label',
      'needs-attention',
    ],
    { env, timeout: 30_000 },
  );
  return created.ok ? created.stdout.trim() : null;
}

function runSanitizedBunStep({ repoRoot, args, label, toolEnv, startTime, totalBudgetMs }) {
  const timeout = remainingStepTimeoutMs(startTime, totalBudgetMs);
  if (timeout === null) {
    return { ok: false, error: `Insufficient remaining workflow budget before ${label}` };
  }
  const res = tryRun('bun', args, { cwd: repoRoot, env: toolEnv, timeout });
  if (!res.ok) {
    return {
      ok: false,
      error: `${label} failed: ${(res.stderr || res.stdout).slice(0, 800)}`,
    };
  }
  return { ok: true, error: null };
}

function ensureBaseDependencies({ repoRoot, startTime, totalBudgetMs, depTracker }) {
  const nodeModulesPath = path.join(repoRoot, 'node_modules');
  const currentDepsKey = computeDepsFingerprint(repoRoot);
  if (fs.existsSync(nodeModulesPath)) {
    if (!depTracker || depTracker.installedKey === currentDepsKey) {
      if (depTracker && depTracker.installedKey === null) {
        depTracker.installedKey = currentDepsKey;
      }
      return { ok: true, error: null };
    }
    fs.rmSync(nodeModulesPath, { recursive: true, force: true });
    depTracker.installedKey = null;
  }

  const toolEnv = buildSanitizedToolEnv();
  if (depTracker) {
    depTracker.installedKey = 'dirty';
  }
  let installRes = runSanitizedBunStep({
    repoRoot,
    args: ['install', '--frozen-lockfile', '--ignore-scripts'],
    label: 'Base bun install --frozen-lockfile --ignore-scripts',
    toolEnv,
    startTime,
    totalBudgetMs,
  });
  if (!installRes.ok) {
    installRes = runSanitizedBunStep({
      repoRoot,
      args: ['install', '--ignore-scripts'],
      label: 'Base bun install --ignore-scripts',
      toolEnv,
      startTime,
      totalBudgetMs,
    });
  }
  if (!installRes.ok) {
    return installRes;
  }
  if (depTracker) {
    depTracker.installedKey = computeDepsFingerprint(repoRoot);
  }
  return { ok: true, error: null };
}

function verifyCandidateBuildAndWiring({
  repoRoot,
  baseRef,
  targetConfig,
  baseV8Version,
  nextBaseVersion,
  protectedPaths,
  skipBuildChecks,
  startTime,
  totalBudgetMs,
  depTracker,
}) {
  restoreProtectedPaths(repoRoot, baseRef, protectedPaths);
  const dirtyCheck = run('git', ['status', '--porcelain'], { cwd: repoRoot }).trim();
  if (!dirtyCheck) {
    return { ok: true, empty: true, markers: [], error: null, versionInfo: null, depsChanged: false };
  }

  let versionInfo = null;
  try {
    pinBaseVersionBeforeRestore(repoRoot, baseV8Version);
    versionInfo = applyConstraints(repoRoot, targetConfig, nextBaseVersion);
  } catch (err) {
    return {
      ok: false,
      empty: false,
      markers: [],
      error: `Constraint restore failed: ${err instanceof Error ? err.message : String(err)}`,
      versionInfo: null,
      depsChanged: false,
    };
  }

  // Stage all changes (including new files) so diff --cached catches markers in newly created files too.
  run('git', ['add', '-A'], { cwd: repoRoot });
  const initialMarkerDiff = run('git', ['diff', '--cached', baseRef], { cwd: repoRoot });
  const markers = detectV9OnlyMarkers(initialMarkerDiff);
  if (markers.length > 0) {
    const summary = markers.map((m) => `${m.file} (${m.rule}): ${m.line}`).slice(0, 5).join('; ');
    return {
      ok: false,
      empty: false,
      markers,
      error: `Detected Capacitor 9-only markers: ${summary}`,
      versionInfo,
      depsChanged: false,
    };
  }

  const basePkg = readJsonFromGitRef(repoRoot, baseRef, 'package.json');
  const currentPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8'));
  const depsChanged = packageDepsSnapshot(basePkg) !== packageDepsSnapshot(currentPkg);

  if (!skipBuildChecks) {
    const toolEnv = buildSanitizedToolEnv();
    const fail = (err, stepMarkers = []) => ({
      ok: false,
      empty: false,
      markers: stepMarkers,
      error: err,
      versionInfo,
      depsChanged,
    });

    const nodeModulesPath = path.join(repoRoot, 'node_modules');
    const hasNodeModules = fs.existsSync(nodeModulesPath);
    const currentDepsKey = computeDepsFingerprint(repoRoot);
    const keyMismatch = Boolean(depTracker && depTracker.installedKey !== currentDepsKey);

    if (depsChanged || !hasNodeModules || keyMismatch) {
      if (hasNodeModules && (depsChanged || keyMismatch)) {
        fs.rmSync(nodeModulesPath, { recursive: true, force: true });
      }
      if (depTracker) {
        depTracker.installedKey = 'dirty';
      }
      if (depsChanged) {
        const updateLockRes = runSanitizedBunStep({
          repoRoot,
          args: ['install', '--ignore-scripts'],
          label: 'bun install --ignore-scripts',
          toolEnv,
          startTime,
          totalBudgetMs,
        });
        if (!updateLockRes.ok) {
          return fail(updateLockRes.error);
        }
      }
      let installRes = runSanitizedBunStep({
        repoRoot,
        args: ['install', '--frozen-lockfile', '--ignore-scripts'],
        label: 'bun install --frozen-lockfile --ignore-scripts',
        toolEnv,
        startTime,
        totalBudgetMs,
      });
      if (!installRes.ok && !depsChanged) {
        installRes = runSanitizedBunStep({
          repoRoot,
          args: ['install', '--ignore-scripts'],
          label: 'bun install --ignore-scripts',
          toolEnv,
          startTime,
          totalBudgetMs,
        });
      }
      if (!installRes.ok) {
        return fail(installRes.error);
      }
      if (depTracker) {
        depTracker.installedKey = computeDepsFingerprint(repoRoot);
      }
    }

    for (const [args, label] of [
      [['run', 'build'], 'bun run build'],
      [['run', 'check:wiring'], 'bun run check:wiring'],
    ]) {
      const stepRes = runSanitizedBunStep({ repoRoot, args, label, toolEnv, startTime, totalBudgetMs });
      if (!stepRes.ok) {
        return fail(stepRes.error);
      }
    }

    const prettierWriteTimeout = remainingStepTimeoutMs(startTime, totalBudgetMs);
    if (prettierWriteTimeout === null) {
      return fail('Insufficient remaining workflow budget before bun run prettier -- --write');
    }
    tryRun('bun', ['run', 'prettier', '--', '--write'], { cwd: repoRoot, env: toolEnv, timeout: prettierWriteTimeout });

    for (const [args, label] of [
      [['run', 'eslint'], 'bun run eslint'],
      [['run', 'prettier', '--', '--check'], 'bun run prettier -- --check'],
    ]) {
      const stepRes = runSanitizedBunStep({ repoRoot, args, label, toolEnv, startTime, totalBudgetMs });
      if (!stepRes.ok) {
        return fail(stepRes.error);
      }
    }
  }

  run('git', ['add', '-A'], { cwd: repoRoot });
  const stagedValidation = validateStagedDiff({
    repoRoot,
    baseRef,
    protectedPaths,
    allowRootLockfile: depsChanged,
  });
  if (!stagedValidation.ok) {
    return {
      ok: false,
      empty: false,
      markers: stagedValidation.markers,
      error: stagedValidation.error,
      versionInfo,
      depsChanged,
    };
  }

  return { ok: true, empty: false, markers: [], error: null, versionInfo, depsChanged };
}

function buildCodexBackportPrompt({ sha, subject, fullMessage, stat, patchPreview, attempt1Reason }) {
  return [
    `You are backporting commit ${sha} ("${subject}") from main (Capacitor 9) onto the v8 branch (Capacitor 8 LTS).`,
    '',
    'Attempt 1 (deterministic git cherry-pick) could not be used directly:',
    attempt1Reason,
    '',
    'Capacitor 8 LTS compatibility rules (CRITICAL):',
    '1. Keep Capacitor 8 event delivery: use per-event `notifyListeners(...)` / `notifyListenersOnMain(...)`. NEVER use Capacitor 9 `updaterEvent`, `UPDATER_EVENT`, `updaterEventPayload`, or `UpdaterEvent`.',
    '2. Keep Capacitor 8 config/API behavior: keep `directUpdate`, `majorAvailable`, `LatestVersion.major`, base64 checksum support, and `builtinMinimum` / `persistCustomId` defaults (`false`).',
    '3. Keep Capacitor 8 pins (`@capacitor/*` ^8.0.0, SwiftPM `capacitor-swift-pm`, podspec `~> 8.0`, AGP 8.13.0, minSdk 24, compileSdk/targetSdk 36).',
    '4. NEVER modify protected paths: .github/workflows/, .github/scripts/, .github/lts-backport.json, .github/sibling-sync.json, .github/v9-backport-state.json, scripts/test-release-workflows.mjs, example-app/android/, example-app/ios/, android/gradle/, android/gradlew, android/gradlew.bat, CHANGELOG.md, bun.lock, example-app/bun.lock.',
    '5. Do NOT bump package.json or native pluginVersion numbers yourself — the backport script applies version bumps after you finish.',
    '6. If the commit is strictly Capacitor 9-only, a main-only CI/pipeline change, or its fix is already present on v8 (for example #1051 or #1057 already landed in v8 #1058), make NO file edits, leave the working tree completely clean, and output a line starting with `BACKPORT_DECISION: NOT_APPLICABLE` or `BACKPORT_DECISION: ALREADY_COVERED` followed by a brief reason.',
    '7. If you apply edits, run `bun run build` and `bun run check:wiring` to verify before finishing.',
    '',
    'Full commit message:',
    fullMessage,
    '',
    'Changed files (--stat):',
    stat,
    '',
    'If the patch below is truncated, inspect individual files via `git show <sha> -- <path>`.',
    'Patch:',
    '```diff',
    patchPreview,
    '```',
  ].join('\n');
}

function runCodexAdaptation({ repoRoot, model, prompt, timeoutMs, codexBin, codexApiKey, openAiKey }) {
  const resolvedKey = codexApiKey ?? openAiKey ?? (process.env.CODEX_API_KEY || process.env.OPENAI_API_KEY || '');
  const codexTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-codex-'));
  try {
    try {
      fs.chmodSync(codexTmpDir, 0o700);
    } catch {
      // Ignore chmod failures on filesystems that do not support POSIX modes.
    }
    const codexEnv = {
      ...buildSanitizedToolEnv(),
      TMPDIR: codexTmpDir,
      CODEX_API_KEY: resolvedKey,
    };
    let cmd = codexBin || 'bunx';
    let args;
    if (codexBin && /\.mjs$/i.test(codexBin)) {
      cmd = process.execPath;
      args = [codexBin];
    } else if (codexBin) {
      args = ['exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-'];
    } else {
      cmd = 'bunx';
      args = ['--bun', '@openai/codex', 'exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-'];
    }
    return tryRun(cmd, args, {
      cwd: repoRoot,
      input: prompt,
      env: codexEnv,
      timeout: timeoutMs,
    });
  } finally {
    fs.rmSync(codexTmpDir, { recursive: true, force: true });
  }
}

function readTextNormalized(filePath) {
  return fs.readFileSync(filePath, 'utf8').replace(/\r\n/g, '\n');
}

function writeStateFile(repoRoot, stateFile, state) {
  const absPath = path.join(repoRoot, stateFile);
  fs.mkdirSync(path.dirname(absPath), { recursive: true });
  fs.writeFileSync(absPath, `${JSON.stringify(state, null, 2)}\n`);
}

function createBackportPrBody({ sha, subject, method, versionInfo, v8Branch, model, stateBranch }) {
  const methodSummary =
    method === 'cherry-pick'
      ? `Clean \`git cherry-pick --no-commit\` of \`${sha.slice(0, 8)}\` from \`main\`, followed by \`restore-lts-constraints.mjs\``
      : `Adapted \`${sha.slice(0, 8)}\` from \`main\` for Capacitor 8 using Codex (\`${model}\`) after deterministic cherry-pick could not apply cleanly, followed by \`restore-lts-constraints.mjs\``;
  const verLine = versionInfo ? `\`${versionInfo.fromVersion}\` → \`${versionInfo.toVersion}\`` : 'Updated for v8';

  return [
    '## What',
    `- Backports \`${sha.slice(0, 8)}\` (${subject}) from \`main\` onto \`${v8Branch}\``,
    `- Updates \`${v8Branch}\` release version (${verLine})`,
    `- Includes \`Backported-from: ${sha}\` and \`Backport-method: ${method}\` trailers (queue state tracked on \`${stateBranch}\`)`,
    '',
    '## Why',
    '- Keeps the Capacitor 8 LTS line (`v8`, and downstream `v5`/`v6`/`v7` via cascade) up to date with post-v9 fixes from `main` without pulling in Capacitor 9 breaking runtime changes',
    '',
    '## How',
    `- ${methodSummary}`,
    '- Restored protected workflows, native example projects, and Capacitor 8 pins',
    '',
    '## Testing',
    '- Automated `bun run build` and `bun run check:wiring` passed after constraint restore',
    '- CI on this PR validates full platform builds and tests',
    '',
    '## Not Tested',
    '- Live npm publish to `lts-v8` until this PR is reviewed and merged into `v8`',
  ].join('\n');
}

export function persistStateToStateBranch({
  repoRoot,
  stateBranch,
  targetBranch = 'v8',
  stateFile,
  state,
  remote = 'origin',
  ghToken = '',
  skipPush = false,
  secretsToRedact = [],
}) {
  if (!isSafeRef(stateBranch)) {
    throw new Error(`Unsafe stateBranch: ${stateBranch}`);
  }
  const posixStateFile = String(stateFile).replace(/\\/g, '/').replace(/^\/+/, '');
  if (!posixStateFile || posixStateFile.startsWith('..') || posixStateFile.includes('/../')) {
    throw new Error(`Unsafe stateFile path: ${stateFile}`);
  }

  let parentSha = null;
  const remoteRefRes = tryRun('git', ['rev-parse', '--verify', `refs/remotes/${remote}/${stateBranch}^{commit}`], {
    cwd: repoRoot,
  });
  if (remoteRefRes.ok && remoteRefRes.stdout.trim()) {
    parentSha = remoteRefRes.stdout.trim();
  } else {
    const localRefRes = tryRun('git', ['rev-parse', '--verify', `refs/heads/${stateBranch}^{commit}`], {
      cwd: repoRoot,
    });
    if (localRefRes.ok && localRefRes.stdout.trim()) {
      parentSha = localRefRes.stdout.trim();
    }
  }

  const serializedState = `${JSON.stringify(state, null, 2)}\n`;
  const blobSha = run('git', ['hash-object', '-w', '--stdin'], {
    cwd: repoRoot,
    input: serializedState,
  }).trim();

  const indexTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-git-idx-'));
  let treeSha = '';
  try {
    try {
      fs.chmodSync(indexTmpDir, 0o700);
    } catch {
      // Ignore chmod failures on filesystems that do not support POSIX modes.
    }
    const tempIndexFile = path.join(indexTmpDir, 'index');
    const indexEnv = { ...buildSanitizedToolEnv(), GIT_INDEX_FILE: tempIndexFile };
    if (parentSha) {
      run('git', ['read-tree', parentSha], { cwd: repoRoot, env: indexEnv });
    }
    run('git', ['update-index', '--add', '--cacheinfo', `100644,${blobSha},${posixStateFile}`], {
      cwd: repoRoot,
      env: indexEnv,
    });
    treeSha = run('git', ['write-tree'], { cwd: repoRoot, env: indexEnv }).trim();
  } finally {
    fs.rmSync(indexTmpDir, { recursive: true, force: true });
  }

  if (parentSha) {
    const parentTreeSha = run('git', ['rev-parse', `${parentSha}^{tree}`], { cwd: repoRoot }).trim();
    if (treeSha === parentTreeSha) {
      return { ok: true, changed: false, commitSha: parentSha, error: null };
    }
  }

  const commitMsg = `chore(ci): record v9-to-${targetBranch} backport state`;
  const commitArgs = ['commit-tree', treeSha];
  if (parentSha) {
    commitArgs.push('-p', parentSha);
  }
  commitArgs.push('-m', commitMsg);
  const commitSha = run('git', commitArgs, { cwd: repoRoot }).trim();

  if (!skipPush) {
    const pushRes = tryRunGitRemote(['push', remote, `${commitSha}:refs/heads/${stateBranch}`], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
    if (!pushRes.ok) {
      const error = redactSecrets((pushRes.stderr || pushRes.stdout || 'push rejected').trim(), secretsToRedact);
      console.warn(`Warning: could not push state update to ${remote}/${stateBranch}: ${error}`);
      return { ok: false, changed: true, commitSha: null, error };
    }
  }

  run('git', ['update-ref', `refs/heads/${stateBranch}`, commitSha], { cwd: repoRoot });
  run('git', ['update-ref', `refs/remotes/${remote}/${stateBranch}`, commitSha], { cwd: repoRoot });
  console.log(`Recorded queue state in ${stateFile} on ${skipPush ? `local branch ${stateBranch}` : stateBranch}.`);
  return { ok: true, changed: true, commitSha, error: null };
}

export function runBackportV9ToV8(options = {}) {
  const startTime = Date.now();
  const repoRoot = options.repoRoot || REPO_ROOT;
  const configPath = options.configPath || resolveConfigPath(SCRIPT_DIR);
  const config = loadConfig(configPath);
  const v9Cfg = config.v9Backport;
  if (!v9Cfg) {
    throw new Error('Missing v9Backport configuration in lts-backport.json');
  }

  const sourceBranch = v9Cfg.sourceBranch || 'main';
  const targetBranch = v9Cfg.targetBranch || 'v8';
  const targetConfig = config.targets?.[targetBranch];
  if (!targetConfig) {
    throw new Error(`Missing targets.${targetBranch} configuration in lts-backport.json`);
  }

  const stateFile = v9Cfg.stateFile || '.github/v9-backport-state.json';
  const stateBranch = options.stateBranch || v9Cfg.stateBranch || `backport/v9-to-${targetBranch}-state`;
  const skipCommits = Array.isArray(v9Cfg.skipCommits) ? v9Cfg.skipCommits : [];
  const protectedPaths = [...new Set([...PROTECTED_PATHS, stateFile])];
  const model = resolveBackportModel({
    optionModel: options.model,
    envModel: process.env.BACKPORT_MODEL,
    configModel: v9Cfg.model,
  });
  const codexTimeoutMs = Number(options.codexTimeoutMs ?? v9Cfg.codexTimeoutMs ?? 360_000);
  const envMaxCommits = String(process.env.MAX_COMMITS_PER_RUN ?? '').trim();
  const parsedMaxCommits = Number(options.maxCommitsPerRun ?? (envMaxCommits || v9Cfg.maxCommitsPerRun || 1));
  const maxCommitsPerRun = Number.isFinite(parsedMaxCommits) && parsedMaxCommits > 0 ? parsedMaxCommits : 1;
  const totalBudgetMs = Number(options.totalBudgetMs ?? TOTAL_BUDGET_MS);
  const verifyReserveMs = Number(options.verifyReserveMs ?? VERIFY_RESERVE_MS);
  const dryRun = options.dryRun ?? process.env.DRY_RUN === 'true';
  const explicitCommit = (options.commitSha ?? process.env.COMMIT_SHA ?? '').trim();
  const ghToken = options.ghToken ?? process.env.GH_TOKEN ?? '';
  const codexApiKey = String(
    options.codexApiKey ?? options.openAiKey ?? (process.env.CODEX_API_KEY || process.env.OPENAI_API_KEY || ''),
  ).trim();
  const repoSlug = options.repoSlug ?? process.env.GITHUB_REPOSITORY ?? '';
  const skipRemoteFetch = Boolean(options.skipRemoteFetch);
  const skipPush = Boolean(options.skipPush);
  const skipBuildChecks = Boolean(options.skipBuildChecks);
  const codexBin = options.codexBin ?? process.env.CODEX_BIN ?? '';
  const ghEnv = buildGhEnv(ghToken);
  const secretsToRedact = [];
  if (ghToken) {
    secretsToRedact.push(ghToken, Buffer.from(`x-access-token:${ghToken}`, 'utf8').toString('base64'));
  }
  if (codexApiKey) {
    secretsToRedact.push(codexApiKey);
  }

  const findOpenPr =
    options.findOpenPr ||
    ((branch) =>
      !dryRun && !skipPush && ghToken && repoSlug
        ? findOpenManagedBackportPr(repoSlug, branch, ghEnv, secretsToRedact)
        : null);

  const lookupPrState =
    options.lookupPrState ||
    ((branch) =>
      !skipPush && ghToken && repoSlug
        ? lookupBackportPrState(repoSlug, targetBranch, branch, ghEnv, secretsToRedact)
        : { status: 'none', prNumber: null });

  if (!isSafeRef(sourceBranch) || !isSafeRef(targetBranch) || !isSafeRef(stateBranch)) {
    throw new Error(`Unsafe branch name: source=${sourceBranch} target=${targetBranch} state=${stateBranch}`);
  }

  if (!skipRemoteFetch) {
    runGitRemote(['fetch', 'origin', sourceBranch, targetBranch, '--tags'], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
    tryRunGitRemote(['fetch', '--no-tags', 'origin', `refs/heads/${stateBranch}:refs/remotes/origin/${stateBranch}`], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
  }

  if (config.mainUntil) {
    const ancestor = tryRun('git', ['merge-base', '--is-ancestor', config.mainUntil, `origin/${targetBranch}`], {
      cwd: repoRoot,
    });
    if (!ancestor.ok) {
      console.log(
        `Skipping v9 -> ${targetBranch} backport: mainUntil (${config.mainUntil.slice(0, 8)}) is not yet merged into origin/${targetBranch}. Run backport-${targetBranch} first.`,
      );
      return { status: 'waiting-for-main-until', createdPrs: [] };
    }
  }

  let resolvedExplicitSha = null;
  if (explicitCommit) {
    if (!VALID_SHA_RE.test(explicitCommit)) {
      throw new Error(`Invalid COMMIT_SHA "${explicitCommit}"`);
    }
    resolvedExplicitSha = run('git', ['rev-parse', '--verify', `${explicitCommit}^{commit}`], { cwd: repoRoot }).trim();
    const onSource = tryRun('git', ['merge-base', '--is-ancestor', resolvedExplicitSha, `origin/${sourceBranch}`], {
      cwd: repoRoot,
    });
    if (!onSource.ok) {
      throw new Error(`COMMIT_SHA ${resolvedExplicitSha} is not on origin/${sourceBranch}`);
    }
    const beforeStart = tryRun('git', ['merge-base', '--is-ancestor', resolvedExplicitSha, v9Cfg.startAfter], {
      cwd: repoRoot,
    });
    if (beforeStart.ok) {
      throw new Error(`COMMIT_SHA ${resolvedExplicitSha} is at or before startAfter ${v9Cfg.startAfter}`);
    }
    const parentsLine = run('git', ['rev-list', '--parents', '-n', '1', resolvedExplicitSha], { cwd: repoRoot }).trim();
    const parentParts = parentsLine.split(/\s+/).filter(Boolean);
    if (parentParts.length > 2) {
      throw new Error(
        `COMMIT_SHA ${resolvedExplicitSha} is a merge commit (${parentParts.length - 1} parents); pass a single-parent commit SHA instead.`,
      );
    }
  }

  const openPr = findOpenPr(targetBranch);
  if (openPr) {
    const expectedExplicitBranch = resolvedExplicitSha ? `backport/v9-to-${targetBranch}-${resolvedExplicitSha.slice(0, 8)}` : null;
    if (!(resolvedExplicitSha && openPr.headRefName === expectedExplicitBranch)) {
      console.log(
        `Open v9-backport PR #${openPr.number || '?'} (${openPr.headRefName}) already exists targeting ${targetBranch}; skipping.`,
      );
      return { status: 'open-pr-exists', prNumber: String(openPr.number || ''), createdPrs: [] };
    }
  }

  let rawState = readJsonFromGitRef(repoRoot, `origin/${stateBranch}`, stateFile);
  if (!rawState && skipPush) {
    rawState = readJsonFromGitRef(repoRoot, stateBranch, stateFile);
  }
  if (!rawState) {
    rawState = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, stateFile);
  }
  const state = {
    lastReviewedMainSha: rawState?.lastReviewedMainSha || v9Cfg.startAfter,
    updatedAt: rawState?.updatedAt || null,
    entries: { ...(rawState?.entries || {}) },
  };

  if (!VALID_SHA_RE.test(state.lastReviewedMainSha)) {
    throw new Error(`Invalid lastReviewedMainSha: ${state.lastReviewedMainSha}`);
  }

  let candidates = [];
  if (resolvedExplicitSha) {
    candidates = [resolvedExplicitSha];
  } else {
    const revOut = run(
      'git',
      ['rev-list', '--topo-order', '--no-merges', '--reverse', `${v9Cfg.startAfter}..origin/${sourceBranch}`],
      { cwd: repoRoot },
    ).trim();
    candidates = revOut ? revOut.split('\n').filter(Boolean) : [];
  }

  if (candidates.length === 0) {
    console.log(`No new commits on origin/${sourceBranch} after ${v9Cfg.startAfter.slice(0, 8)}.`);
    return { status: 'up-to-date', createdPrs: [] };
  }

  const v8LogRange = config.mainUntil ? `${config.mainUntil}..origin/${targetBranch}` : `origin/${targetBranch}`;
  const v8LogRes = tryRun('git', ['log', '--format=%B', v8LogRange], { cwd: repoRoot });
  const backportedShas = extractBackportedShas(v8LogRes.ok ? v8LogRes.stdout : '');

  const baseV8Pkg = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, 'package.json');
  const baseV8Version = baseV8Pkg?.version || '8.0.0';
  const nextBaseVersion = readNextV8BaseVersion(repoRoot, targetBranch);
  const baseDepsKey = computeRefDepsFingerprint(repoRoot, `origin/${targetBranch}`);
  const depTracker = {
    installedKey: fs.existsSync(path.join(repoRoot, 'node_modules')) ? baseDepsKey : null,
  };

  let stateChanged = false;
  let openPrFound = null;
  const createdPrs = [];
  const skipped = [];
  const dryRunNeedsCodex = [];

  const flushStateIfNeeded = ({ strict = true } = {}) => {
    if (!stateChanged || dryRun) {
      return true;
    }
    const persistRes = persistStateToStateBranch({
      repoRoot,
      stateBranch,
      targetBranch,
      stateFile,
      state,
      ghToken,
      skipPush,
      secretsToRedact,
    });
    if (!persistRes.ok) {
      if (strict) {
        throw new Error(`Failed to persist backport queue state to ${stateBranch}: ${persistRes.error}`);
      }
      return false;
    }
    stateChanged = false;
    return true;
  };

  for (const sha of candidates) {
    if (!resolvedExplicitSha && state.entries[sha]) {
      continue;
    }

    const subject = run('git', ['log', '-1', '--format=%s', sha], { cwd: repoRoot }).trim();
    const fullMessage = run('git', ['log', '-1', '--format=%B', sha], { cwd: repoRoot }).trim();
    const changedOut = run('git', ['diff-tree', '--no-commit-id', '--name-only', '-r', sha], { cwd: repoRoot }).trim();
    const changedFiles = changedOut ? changedOut.split('\n').filter(Boolean) : [];

    const skipDecision = classifyCommitForSkip({
      sha,
      subject,
      fullMessage,
      changedFiles,
      state,
      backportedShas,
      skipCommits,
      explicitCommit: Boolean(resolvedExplicitSha),
      protectedPaths,
    });
    if (skipDecision.skip) {
      console.log(`Skipping ${sha.slice(0, 8)} (${skipDecision.reason}): ${subject}`);
      const isInV8 = skipDecision.reason === 'already-in-v8';
      const existing = state.entries[sha];
      if (!existing || (isInV8 && existing.status !== 'backported')) {
        state.entries[sha] = {
          status: isInV8 ? 'backported' : 'skipped',
          method: isInV8 ? 'git' : 'skip',
          reason: skipDecision.reason,
          subject,
          updatedAt: new Date().toISOString(),
        };
        stateChanged = true;
      }
      if (!resolvedExplicitSha) {
        state.lastReviewedMainSha = sha;
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
      }
      skipped.push({ sha, reason: skipDecision.reason });
      continue;
    }

    const branchName = `backport/v9-to-${targetBranch}-${sha.slice(0, 8)}`;

    if (!resolvedExplicitSha) {
      const prState = lookupPrState(branchName);
      if (prState.status === 'merged') {
        console.log(`Skipping ${sha.slice(0, 8)} (backport PR #${prState.prNumber || '?'} already merged into ${targetBranch}).`);
        state.entries[sha] = {
          status: 'backported',
          method: 'pr-merged',
          reason: 'pr-merged',
          prNumber: prState.prNumber,
          subject,
          updatedAt: new Date().toISOString(),
        };
        state.lastReviewedMainSha = sha;
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
        skipped.push({ sha, reason: 'pr-merged' });
        continue;
      }
      if (prState.status === 'open') {
        console.log(`Open v9-backport PR #${prState.prNumber || '?'} already exists for ${branchName}; stopping.`);
        openPrFound = prState.prNumber || 'open';
        break;
      }
      if (prState.status === 'closed-unmerged') {
        console.log(`Skipping ${sha.slice(0, 8)} (pr-closed-unmerged: PR #${prState.prNumber || '?'}).`);
        state.entries[sha] = {
          status: 'rejected',
          method: 'skip',
          reason: 'pr-closed-unmerged',
          prNumber: prState.prNumber,
          subject,
          updatedAt: new Date().toISOString(),
        };
        state.lastReviewedMainSha = sha;
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
        flushStateIfNeeded({ strict: true });
        skipped.push({ sha, reason: 'pr-closed-unmerged' });
        continue;
      }
    }

    const elapsedMs = Date.now() - startTime;
    const remainingMs = totalBudgetMs - elapsedMs;
    if (remainingMs < MIN_CHERRY_PICK_BUDGET_MS) {
      console.log(`Stopping before ${sha.slice(0, 8)} to stay within ${Math.round(totalBudgetMs / 1000)}s workflow budget.`);
      break;
    }

    const baseRef = `origin/${targetBranch}`;
    run('git', ['checkout', '-B', branchName, baseRef], { cwd: repoRoot });

    console.log(`\n=== Attempting backport of ${sha.slice(0, 8)}: ${subject} ===`);
    let method = null;
    let versionInfo = null;
    let candidateDepsChanged = false;
    let attempt1Reason = '';

    // Attempt 1: deterministic cherry-pick
    const pickRes = tryRun('git', ['cherry-pick', '--no-commit', sha], { cwd: repoRoot });
    let pickUsable = pickRes.ok;
    let initialConflicts = [];
    if (!pickUsable) {
      initialConflicts = tryRun('git', ['diff', '--name-only', '--diff-filter=U'], { cwd: repoRoot })
        .stdout.trim()
        .split('\n')
        .filter(Boolean);
      if (initialConflicts.length > 0 && initialConflicts.every((file) => isProtectedFile(file, protectedPaths))) {
        restoreProtectedPaths(repoRoot, baseRef, protectedPaths);
        tryRun('git', ['cherry-pick', '--quit'], { cwd: repoRoot });
        const leftover = tryRun('git', ['diff', '--name-only', '--diff-filter=U'], { cwd: repoRoot }).stdout.trim();
        if (!leftover) {
          pickUsable = true;
        }
      }
    }
    if (pickUsable) {
      const checkRes = verifyCandidateBuildAndWiring({
        repoRoot,
        baseRef,
        targetConfig,
        baseV8Version,
        nextBaseVersion,
        protectedPaths,
        skipBuildChecks,
        startTime,
        totalBudgetMs,
        depTracker,
      });
      if (checkRes.ok && checkRes.empty) {
        console.log(`Skipping ${sha.slice(0, 8)} (no-effective-changes after restoring protected paths).`);
        resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
        state.entries[sha] = {
          status: 'skipped',
          method: 'skip',
          reason: 'no-effective-changes',
          subject,
          updatedAt: new Date().toISOString(),
        };
        if (!resolvedExplicitSha) {
          state.lastReviewedMainSha = sha;
        }
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
        skipped.push({ sha, reason: 'no-effective-changes' });
        continue;
      }
      if (checkRes.ok) {
        method = 'cherry-pick';
        versionInfo = checkRes.versionInfo;
        candidateDepsChanged = checkRes.depsChanged;
      } else {
        attempt1Reason = checkRes.error;
        console.log(`Cherry-pick failed verification for ${sha.slice(0, 8)}: ${attempt1Reason}`);
        resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
      }
    } else {
      attempt1Reason = initialConflicts.length > 0
        ? `Merge conflicts in: ${initialConflicts.join(', ')}`
        : `git cherry-pick failed: ${(pickRes.stderr || pickRes.stdout).trim().slice(0, 500)}`;
      console.log(`Cherry-pick conflict for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
    }

    // Attempt 2: Codex adaptation fallback
    if (!method) {
      if (dryRun) {
        console.log(`[dry-run] Would invoke Codex (${model}) fallback for ${sha.slice(0, 8)} (${attempt1Reason})`);
        dryRunNeedsCodex.push({ sha, subject, reason: attempt1Reason });
        continue;
      }
      const budgetBeforeInstall = computeCodexBudgetMs({
        totalBudgetMs,
        elapsedMs: Date.now() - startTime,
        codexTimeoutMs,
        verifyReserveMs,
      });
      if (budgetBeforeInstall < MIN_CODEX_BUDGET_MS) {
        console.log(
          `Insufficient budget (${Math.round(budgetBeforeInstall / 1000)}s after ${Math.round(verifyReserveMs / 1000)}s verification reserve) left for Codex on ${sha.slice(0, 8)}; deferring.`,
        );
        break;
      }
      if (!codexApiKey && !codexBin) {
        flushStateIfNeeded({ strict: false });
        if (!skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Automatic cherry-pick of \`${sha}\` (${subject}) into \`${targetBranch}\` failed and \`CODEX_API_KEY\` is unavailable for Codex fallback.\n\nReason:\n\`\`\`\n${redactSecrets(attempt1Reason, secretsToRedact)}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(`CODEX_API_KEY is not set and cherry-pick failed for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      }

      if (!skipBuildChecks) {
        const depRes = ensureBaseDependencies({ repoRoot, startTime, totalBudgetMs, depTracker });
        if (!depRes.ok) {
          flushStateIfNeeded({ strict: false });
          const redactedErr = redactSecrets(depRes.error, secretsToRedact);
          if (!skipPush && ghToken && repoSlug) {
            createOrUpdateIssue(
              repoSlug,
              `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              `Dependency installation before Codex fallback failed for \`${sha}\` (${subject}) onto \`${targetBranch}\`.\n\nError:\n\`\`\`\n${redactedErr}\n\`\`\``,
              `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              ghEnv,
            );
          }
          throw new Error(redactedErr);
        }
      }

      const budgetForCodex = computeCodexBudgetMs({
        totalBudgetMs,
        elapsedMs: Date.now() - startTime,
        codexTimeoutMs,
        verifyReserveMs,
      });
      if (budgetForCodex < MIN_CODEX_BUDGET_MS) {
        console.log(
          `Insufficient budget (${Math.round(budgetForCodex / 1000)}s after install and ${Math.round(verifyReserveMs / 1000)}s verification reserve) left for Codex on ${sha.slice(0, 8)}; deferring.`,
        );
        break;
      }

      const stat = run('git', ['show', '--stat', '--format=', sha], { cwd: repoRoot }).trim();
      const rawPatch = run(
        'git',
        ['show', '--format=', '--patch', sha, '--', '.', ':!bun.lock', ':!example-app/bun.lock', ':!CHANGELOG.md'],
        { cwd: repoRoot },
      );
      const patchPreview =
        rawPatch.length > MAX_PATCH_PREVIEW_CHARS ? `${rawPatch.slice(0, MAX_PATCH_PREVIEW_CHARS)}\n... [truncated]` : rawPatch;

      const prompt = buildCodexBackportPrompt({
        sha,
        subject,
        fullMessage,
        stat,
        patchPreview,
        attempt1Reason,
      });

      console.log(`Running Codex (${model}) fallback for ${sha.slice(0, 8)} (timeout ${Math.round(budgetForCodex / 1000)}s)...`);
      const codexRes = runCodexAdaptation({
        repoRoot,
        model,
        prompt,
        timeoutMs: budgetForCodex,
        codexBin,
        codexApiKey,
      });
      if (!codexRes.ok) {
        const failureMsg = redactSecrets(
          `Codex failed for ${sha.slice(0, 8)}: ${(codexRes.stderr || codexRes.stdout).slice(0, 800)}`,
          secretsToRedact,
        );
        resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
        flushStateIfNeeded({ strict: false });
        if (!skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Both cherry-pick and Codex (${model}) fallback failed for \`${sha}\` (${subject}) onto \`${targetBranch}\`.\n\nAttempt 1:\n\`\`\`\n${redactSecrets(attempt1Reason, secretsToRedact)}\n\`\`\`\n\nCodex failure:\n\`\`\`\n${failureMsg}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(failureMsg);
      }

      const codexDirtyBeforeRestore = run('git', ['status', '--porcelain'], { cwd: repoRoot }).trim();
      const codexCheck = verifyCandidateBuildAndWiring({
        repoRoot,
        baseRef,
        targetConfig,
        baseV8Version,
        nextBaseVersion,
        protectedPaths,
        skipBuildChecks,
        startTime,
        totalBudgetMs,
        depTracker,
      });
      if (codexCheck.ok && codexCheck.empty) {
        const skipDecisionMatch = parseCodexSkipDecision(`${codexRes.stdout}\n${codexRes.stderr}`);
        if (codexDirtyBeforeRestore || !skipDecisionMatch) {
          const reasonDetail = codexDirtyBeforeRestore
            ? 'Codex modified only protected files (all edits were discarded by constraint restore) without an explicit skip decision'
            : 'Codex made no file edits and did not output an explicit `BACKPORT_DECISION: NOT_APPLICABLE` or `BACKPORT_DECISION: ALREADY_COVERED` line';
          resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
          flushStateIfNeeded({ strict: false });
          if (!skipPush && ghToken && repoSlug) {
            createOrUpdateIssue(
              repoSlug,
              `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              `Codex (${model}) produced an ambiguous empty adaptation for \`${sha}\` (${subject}) onto \`${targetBranch}\` and was NOT marked skipped so it remains retryable.\n\nReason:\n\`\`\`\n${reasonDetail}\n\`\`\``,
              `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              ghEnv,
            );
          }
          throw new Error(`Ambiguous empty Codex result for ${sha.slice(0, 8)}: ${reasonDetail}`);
        }
        const skipReason =
          skipDecisionMatch.decision === 'ALREADY_COVERED' ? 'codex-already-covered' : 'codex-not-applicable';
        console.log(`Codex determined ${sha.slice(0, 8)} is ${skipReason}; skipping.`);
        resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
        state.entries[sha] = {
          status: 'skipped',
          method: 'codex',
          reason: skipReason,
          subject,
          updatedAt: new Date().toISOString(),
        };
        if (!resolvedExplicitSha) {
          state.lastReviewedMainSha = sha;
        }
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
        flushStateIfNeeded({ strict: true });
        skipped.push({ sha, reason: skipReason });
        continue;
      }
      if (!codexCheck.ok) {
        const errMsg = redactSecrets(codexCheck.error, secretsToRedact);
        resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
        flushStateIfNeeded({ strict: false });
        if (!skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Codex (${model}) adaptation for \`${sha}\` (${subject}) onto \`${targetBranch}\` failed verification:\n\`\`\`\n${errMsg}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(`Codex adaptation failed verification for ${sha.slice(0, 8)}: ${errMsg}`);
      }

      method = 'codex';
      versionInfo = codexCheck.versionInfo;
      candidateDepsChanged = codexCheck.depsChanged;
    }

    // Flush earlier skipped commits to the state branch before opening the PR for this commit.
    // This commit itself is NOT marked done in state until its PR is merged (or rejected).
    flushStateIfNeeded({ strict: true });

    // Commit only the backported code + v8 version bump (never stateFile) on the PR branch.
    run('git', ['add', '-A'], { cwd: repoRoot });
    const finalStageCheck = validateStagedDiff({
      repoRoot,
      baseRef,
      protectedPaths,
      allowRootLockfile: candidateDepsChanged,
    });
    if (!finalStageCheck.ok) {
      resetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
      throw new Error(`Final staged diff validation failed for ${sha.slice(0, 8)}: ${finalStageCheck.error}`);
    }

    const commitTitle = `chore(backport): ${subject} (${targetBranch})`;
    const commitMsg = `${commitTitle}\n\nBackported-from: ${sha}\nBackport-method: ${method}`;
    run('git', ['commit', '-m', commitMsg], { cwd: repoRoot });

    if (dryRun || skipPush) {
      console.log(`[dry-run] Prepared backport commit on ${branchName} (${method}, ${versionInfo?.toVersion}): ${commitTitle}`);
      createdPrs.push({ branch: branchName, sha, method, version: versionInfo?.toVersion || null, dryRun: true });
    } else {
      tryRunGitRemote(['fetch', '--no-tags', 'origin', `refs/heads/${branchName}:refs/remotes/origin/${branchName}`], {
        cwd: repoRoot,
        ghToken,
        secretsToRedact,
      });
      runGitRemote(['push', '--force-with-lease', 'origin', `HEAD:refs/heads/${branchName}`], {
        cwd: repoRoot,
        ghToken,
        secretsToRedact,
      });
      if (ghToken && repoSlug) {
        ensureLabels(repoSlug, ghEnv);
        const prTitle = `${subject} (${targetBranch} backport of ${sha.slice(0, 8)})`;
        const prBody = createBackportPrBody({ sha, subject, method, versionInfo, v8Branch: targetBranch, model, stateBranch });
        const existingRes = tryRun(
          'gh',
          ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'open', '--json', 'number', '-q', '.[0].number'],
          { cwd: repoRoot, env: ghEnv, timeout: 30_000 },
        );
        let prNumber = existingRes.ok ? existingRes.stdout.trim() : '';
        if (prNumber) {
          tryRun('gh', ['pr', 'edit', prNumber, '--repo', repoSlug, '--title', prTitle, '--body', prBody], {
            cwd: repoRoot,
            env: ghEnv,
            timeout: 30_000,
          });
        } else {
          const createRes = tryRun(
            'gh',
            [
              'pr',
              'create',
              '--repo',
              repoSlug,
              '--base',
              targetBranch,
              '--head',
              branchName,
              '--title',
              prTitle,
              '--body',
              prBody,
              '--label',
              'lts-backport',
              '--label',
              'automated',
              '--label',
              'v9-backport',
            ],
            { cwd: repoRoot, env: ghEnv, timeout: 30_000 },
          );
          if (!createRes.ok) {
            run(
              'gh',
              ['pr', 'create', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--title', prTitle, '--body', prBody],
              { cwd: repoRoot, env: ghEnv, timeout: 30_000 },
            );
          }
          const lookup = tryRun(
            'gh',
            ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'open', '--json', 'number', '-q', '.[0].number'],
            { cwd: repoRoot, env: ghEnv, timeout: 30_000 },
          );
          prNumber = lookup.ok ? lookup.stdout.trim() : '';
        }
        console.log(`Opened/updated v8 backport PR #${prNumber || '(unknown)'} from ${branchName}.`);
        createdPrs.push({ branch: branchName, sha, method, prNumber, version: versionInfo?.toVersion || null });
      } else {
        createdPrs.push({ branch: branchName, sha, method, version: versionInfo?.toVersion || null });
      }
    }

    if (createdPrs.length >= maxCommitsPerRun) {
      break;
    }
  }

  let persistedEndState = false;
  if (stateChanged && !dryRun) {
    persistedEndState = flushStateIfNeeded({ strict: true });
  } else if (stateChanged && dryRun) {
    console.log(`[dry-run] Would record ${skipped.length} skipped commit(s) in ${stateFile} on ${stateBranch}; no backport PR needed.`);
  }

  let status = 'nothing-new';
  if (createdPrs.length > 0) {
    status = 'created-pr';
  } else if (openPrFound) {
    status = 'open-pr-exists';
  } else if (dryRunNeedsCodex.length > 0) {
    status = 'dry-run-needs-codex';
  } else if (skipped.length > 0 || persistedEndState) {
    status = 'recorded-skips';
  }

  return {
    status,
    ...(openPrFound ? { prNumber: openPrFound } : {}),
    createdPrs,
    skipped,
    dryRunNeedsCodex,
  };
}

function createFixtureRepo(rootDir) {
  const remoteDir = path.join(rootDir, 'remote.git');
  const workDir = path.join(rootDir, 'work');
  run('git', ['init', '--bare', remoteDir]);
  run('git', ['clone', remoteDir, workDir]);
  run('git', ['config', 'user.name', 'Test User'], { cwd: workDir });
  run('git', ['config', 'user.email', 'test@example.invalid'], { cwd: workDir });

  const write = (rel, content) => {
    const p = path.join(workDir, rel);
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, content);
  };

  // Base commit (mainUntil)
  write(
    'package.json',
    `${JSON.stringify(
      {
        name: '@capgo/capacitor-updater',
        version: '8.54.2',
        scripts: { build: 'node -e "process.exit(0)"', 'check:wiring': 'node -e "process.exit(0)"' },
        devDependencies: { '@capacitor/core': '^8.0.0' },
        peerDependencies: { '@capacitor/core': '^8.0.0' },
      },
      null,
      2,
    )}\n`,
  );
  write('Package.swift', 'platforms: [.iOS("15.0")],\n.package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "8.0.0")\n');
  write('CapgoCapacitorUpdater.podspec', "s.ios.deployment_target = '15.0'\ns.dependency 'Capacitor', '~> 8.0'\n");
  write('android/build.gradle', "compileSdk project.hasProperty('compileSdkVersion') ? rootProject.ext.compileSdkVersion : 36\nimplementation 'com.squareup.okhttp3:okhttp:4.12.0'\n");
  write('ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', 'private let pluginVersion: String = "8.54.2"\n');
  write(
    'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
    'private static final class VersionHolder {\n    private final String pluginVersion = "8.54.2";\n}\n',
  );
  write('src/plugin.ts', 'export const mode = "base";\n');
  write('.github/workflows/test.yml', 'name: test-v8\n');
  run('git', ['add', '-A'], { cwd: workDir });
  run('git', ['commit', '-m', 'chore: base v8'], { cwd: workDir });
  const mainUntilSha = run('git', ['rev-parse', 'HEAD'], { cwd: workDir }).trim();
  run('git', ['branch', '-M', 'main'], { cwd: workDir });

  // Create v8 branch at 8.54.3
  run('git', ['checkout', '-b', 'v8'], { cwd: workDir });
  write(
    'package.json',
    `${JSON.stringify(
      {
        name: '@capgo/capacitor-updater',
        version: '8.54.3',
        scripts: { build: 'node -e "process.exit(0)"', 'check:wiring': 'node -e "process.exit(0)"' },
        devDependencies: { '@capacitor/core': '^8.0.0' },
        peerDependencies: { '@capacitor/core': '^8.0.0' },
      },
      null,
      2,
    )}\n`,
  );
  write('ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', 'private let pluginVersion: String = "8.54.3"\n');
  write(
    'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
    'private static final class VersionHolder {\n    private final String pluginVersion = "8.54.3";\n}\n',
  );
  run('git', ['add', '-A'], { cwd: workDir });
  run('git', ['commit', '-m', 'chore(release): 8.54.3'], { cwd: workDir });
  run('git', ['tag', '8.54.3'], { cwd: workDir });
  run('git', ['push', 'origin', 'v8', '--tags'], { cwd: workDir });

  // Move main to v9 (startAfter)
  run('git', ['checkout', 'main'], { cwd: workDir });
  write(
    'package.json',
    `${JSON.stringify(
      {
        name: '@capgo/capacitor-updater',
        version: '9.0.0',
        scripts: { build: 'node -e "process.exit(0)"', 'check:wiring': 'node -e "process.exit(0)"' },
        devDependencies: { '@capacitor/core': '^9.0.0' },
        peerDependencies: { '@capacitor/core': '^9.0.0' },
      },
      null,
      2,
    )}\n`,
  );
  write('.github/workflows/test.yml', 'name: test-v9\n');
  run('git', ['add', '-A'], { cwd: workDir });
  run('git', ['commit', '-m', 'ci: move main to Capacitor 9'], { cwd: workDir });
  const startAfterSha = run('git', ['rev-parse', 'HEAD'], { cwd: workDir }).trim();
  run('git', ['push', 'origin', 'main'], { cwd: workDir });

  const cfgPath = path.join(rootDir, 'lts-backport.json');
  const cfg = loadConfig(resolveConfigPath(SCRIPT_DIR));
  cfg.mainUntil = mainUntilSha;
  cfg.v9Backport = {
    sourceBranch: 'main',
    targetBranch: 'v8',
    startAfter: startAfterSha,
    stateFile: '.github/v9-backport-state.json',
    stateBranch: 'backport/v9-to-v8-state',
    skipCommits: [],
    model: 'gpt-5.4',
    codexTimeoutMs: 180_000,
    maxCommitsPerRun: 1,
  };
  fs.writeFileSync(cfgPath, `${JSON.stringify(cfg, null, 2)}\n`);

  return { remoteDir, workDir, cfgPath, mainUntilSha, startAfterSha, write };
}

function selfTest() {
  // 1. Unit tests for classifyCommitForSkip, model resolution, budget math, PR states, skip decisions, redaction
  const sampleState = {
    entries: {
      abcdef1234567: { status: 'backported' },
      skip111222333: { status: 'skipped', reason: 'codex-not-applicable' },
      rej4445556667: { status: 'rejected', reason: 'pr-closed-unmerged' },
    },
  };
  const sampleBackported = new Set(['111122223333']);
  assert.equal(
    classifyCommitForSkip({ sha: 'abcdef1234567', subject: 'fix: a', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported }).skip,
    true,
  );
  assert.equal(
    classifyCommitForSkip({ sha: 'skip111222333', subject: 'fix: retryable skip', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: false }).reason,
    'already-recorded:skipped',
  );
  assert.equal(
    classifyCommitForSkip({ sha: 'skip111222333', subject: 'fix: retryable skip', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: true }).skip,
    false,
  );
  assert.equal(
    classifyCommitForSkip({ sha: 'rej4445556667', subject: 'fix: retryable reject', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: true }).skip,
    false,
  );
  assert.equal(
    classifyCommitForSkip({ sha: 'abcdef1234567', subject: 'fix: already done', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: true }).reason,
    'already-recorded:backported',
  );
  assert.equal(
    classifyCommitForSkip({ sha: '1111222233334444', subject: 'fix: b', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported }).reason,
    'already-in-v8',
  );
  assert.equal(
    classifyCommitForSkip({ sha: '999988887777', subject: 'chore(release): 9.1.2', changedFiles: ['package.json'], state: sampleState, backportedShas: sampleBackported }).reason,
    'release-or-ci-chore',
  );
  assert.equal(
    classifyCommitForSkip({ sha: '999988887777', subject: 'docs: update doc', changedFiles: ['README.md'], state: sampleState, backportedShas: sampleBackported }).reason,
    'release-or-ci-chore',
  );
  assert.equal(
    classifyCommitForSkip({
      sha: '999988887777',
      subject: 'ci: tweak workflow, lockfile, and workflow tests',
      changedFiles: ['.github/workflows/test.yml', '.github/sibling-sync.json', 'bun.lock', 'scripts/test-release-workflows.mjs'],
      state: sampleState,
      backportedShas: sampleBackported,
    }).reason,
    'protected-paths-only',
  );
  assert.equal(
    classifyCommitForSkip({
      sha: '999988887777',
      subject: 'fix(ci): update pipeline',
      fullMessage: 'fix(ci): update pipeline\n\nBackport: none',
      changedFiles: ['package.json'],
      state: sampleState,
      backportedShas: sampleBackported,
    }).reason,
    'skip-backport-trailer',
  );
  assert.equal(
    classifyCommitForSkip({
      sha: 'deadbeef123456',
      subject: 'fix(ci): main only script',
      changedFiles: ['scripts/other.mjs'],
      state: sampleState,
      backportedShas: sampleBackported,
      skipCommits: ['deadbeef1234'],
    }).reason,
    'config-skip-list',
  );
  assert.equal(
    classifyCommitForSkip({
      sha: '999988887777',
      subject: 'fix(ios): fix reload',
      changedFiles: ['.github/workflows/test.yml', 'ios/Sources/CapacitorUpdaterPlugin/CapgoUpdater.swift'],
      state: sampleState,
      backportedShas: sampleBackported,
    }).skip,
    false,
  );

  assert.equal(resolveBackportModel({ optionModel: '', envModel: '', configModel: 'custom-model' }), 'custom-model');
  assert.equal(resolveBackportModel({ optionModel: '  ', envModel: 'env-model', configModel: 'custom-model' }), 'env-model');
  assert.equal(resolveBackportModel({ optionModel: '', envModel: '', configModel: '' }), 'gpt-5.4');

  assert.equal(computeCodexBudgetMs({ totalBudgetMs: 450_000, elapsedMs: 0, codexTimeoutMs: 360_000, verifyReserveMs: 120_000 }), 330_000);
  assert.equal(computeCodexBudgetMs({ totalBudgetMs: 450_000, elapsedMs: 250_000, codexTimeoutMs: 360_000, verifyReserveMs: 120_000 }), 80_000);

  assert.equal(parseCodexSkipDecision('notes\nBACKPORT_DECISION: NOT_APPLICABLE - v9 only')?.decision, 'NOT_APPLICABLE');
  assert.equal(parseCodexSkipDecision('BACKPORT_DECISION: ALREADY_COVERED: in #1058')?.decision, 'ALREADY_COVERED');
  assert.equal(parseCodexSkipDecision('Edited some files without explicit skip decision'), null);

  assert.equal(matchOpenManagedBackportPr([{ number: 77, headRefName: 'backport/v9-to-v8-12345678', labels: [] }], 'v8')?.number, '77');
  assert.equal(matchOpenManagedBackportPr([{ number: 78, headRefName: 'manual-branch', labels: [{ name: 'v9-backport' }] }], 'v8')?.number, '78');
  assert.equal(matchOpenManagedBackportPr([{ number: 79, headRefName: 'feat/unrelated', labels: [] }], 'v8'), null);

  assert.equal(classifyPrListStates([{ number: 10, state: 'CLOSED', mergedAt: null }]).status, 'closed-unmerged');
  assert.equal(
    classifyPrListStates([
      { number: 10, state: 'CLOSED', mergedAt: null },
      { number: 11, state: 'MERGED', mergedAt: '2026-01-01T00:00:00Z' },
    ]).status,
    'merged',
  );
  assert.equal(classifyPrListStates([{ number: 12, state: 'OPEN', mergedAt: null }]).status, 'open');

  assert.equal(redactSecrets('error token=abc12345 xyz', ['abc12345']), 'error token=[REDACTED] xyz');

  // 2. Unit tests for detectV9OnlyMarkers
  const v9Diff = [
    'diff --git a/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift b/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
    '+++ b/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
    '+        self.notifyListenersOnMain(CapacitorUpdaterPlugin.updaterEvent, data: payload)',
    'diff --git a/scripts/check-cap9-deprecated.mjs b/scripts/check-cap9-deprecated.mjs',
    '+++ b/scripts/check-cap9-deprecated.mjs',
    '+const marker = "updaterEvent";',
    'diff --git a/Package.swift b/Package.swift',
    '+++ b/Package.swift',
    '+        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0")',
    '-        self.notifyListeners("updaterEvent", data: payload)',
  ].join('\n');
  const markers = detectV9OnlyMarkers(v9Diff);
  assert.equal(markers.length, 2, `Expected 2 v9 markers, got ${JSON.stringify(markers)}`);
  assert.equal(markers[0].file, 'ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift');
  assert.equal(markers[1].file, 'Package.swift');

  const safeDiff = [
    'diff --git a/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift b/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
    '+++ b/ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
    '+        self.notifyListenersOnMain("appReady", data: payload)',
  ].join('\n');
  assert.equal(detectV9OnlyMarkers(safeDiff).length, 0);

  // 3. Unit tests for extractBackportedShas & highestVersion & SIGKILL enforcement on SIGTERM-trapping child
  const shas = extractBackportedShas('chore: backport\n\nBackported-from: 2a10e95f9010aeffd8ae7971d795ac963d6a2bfe\n(cherry picked from commit 97397c88)');
  assert.ok(shas.has('2a10e95f9010aeffd8ae7971d795ac963d6a2bfe'));
  assert.ok(shas.has('97397c88'));
  assert.equal(highestVersion(['8.54.3', '8.54.10', '8.55.0', 'invalid']), '8.55.0');

  const killStart = Date.now();
  const killRes = tryRun(
    process.execPath,
    ['-e', 'process.on("SIGTERM", () => {}); setTimeout(() => {}, 10000);'],
    { timeout: 200 },
  );
  assert.equal(killRes.ok, false);
  assert.ok(Date.now() - killStart < 2500, `Expected SIGKILL within 2.5s, took ${Date.now() - killStart}ms`);

  // 4. Integration tests in temp git repo
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'v9-backport-selftest-'));
  try {
    // 4a. Clean cherry-pick + skips persisted on orphan state branch (never on v8 or PR commit)
    const dirA = path.join(tmpRoot, 'case-a');
    fs.mkdirSync(dirA, { recursive: true });
    const fxA = createFixtureRepo(dirA);
    const v8HeadBeforeA = run('git', ['rev-parse', 'origin/v8'], { cwd: fxA.workDir }).trim();

    run('git', ['checkout', 'main'], { cwd: fxA.workDir });
    fxA.write('CHANGELOG.md', '## 9.0.3\n');
    run('git', ['add', 'CHANGELOG.md'], { cwd: fxA.workDir });
    run('git', ['commit', '-m', 'chore(release): 9.0.3'], { cwd: fxA.workDir });

    fxA.write('.github/workflows/test.yml', 'name: test-v9-updated\n');
    run('git', ['add', '.github/workflows/test.yml'], { cwd: fxA.workDir });
    run('git', ['commit', '-m', 'ci: update v9 workflow only'], { cwd: fxA.workDir });
    const ciShaA = run('git', ['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();

    fxA.write('src/plugin.ts', 'export const mode = "fixed";\n');
    fxA.write('.github/workflows/test.yml', 'name: test-v9-touched-too\n');
    run('git', ['add', '-A'], { cwd: fxA.workDir });
    run('git', ['commit', '-m', 'fix(web): harden mode handling'], { cwd: fxA.workDir });
    const fixShaA = run('git', ['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxA.workDir });

    const resA = runBackportV9ToV8({
      repoRoot: fxA.workDir,
      configPath: fxA.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resA.status, 'created-pr');
    assert.equal(resA.skipped.length, 2);
    assert.equal(resA.createdPrs[0].method, 'cherry-pick');
    assert.equal(resA.createdPrs[0].version, '8.54.4');
    assert.equal(readTextNormalized(path.join(fxA.workDir, '.github/workflows/test.yml')), 'name: test-v8\n');
    assert.equal(readTextNormalized(path.join(fxA.workDir, 'src/plugin.ts')), 'export const mode = "fixed";\n');
    assert.equal(JSON.parse(fs.readFileSync(path.join(fxA.workDir, 'package.json'), 'utf8')).version, '8.54.4');
    assert.match(fs.readFileSync(path.join(fxA.workDir, 'ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift'), 'utf8'), /"8\.54\.4"/);
    assert.match(fs.readFileSync(path.join(fxA.workDir, 'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java'), 'utf8'), /"8\.54\.4"/);
    const prChangedFiles = run('git', ['diff-tree', '--no-commit-id', '--name-only', '-r', 'HEAD'], { cwd: fxA.workDir }).trim().split('\n');
    assert.ok(!prChangedFiles.includes('.github/v9-backport-state.json'), 'PR commit must not modify stateFile');
    assert.equal(run('git', ['rev-parse', 'origin/v8'], { cwd: fxA.workDir }).trim(), v8HeadBeforeA, 'origin/v8 must not be touched');
    const savedStateA = readJsonFromGitRef(fxA.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateA.lastReviewedMainSha, ciShaA);
    assert.equal(savedStateA.entries[fixShaA], undefined, 'Unmerged PR commit stays pending until merged or closed');

    // Validate staged diff policy enforcement on bun.lock & protected paths
    run('git', ['reset', '--soft', 'HEAD~1'], { cwd: fxA.workDir });
    fxA.write('bun.lock', '{}');
    run('git', ['add', 'bun.lock'], { cwd: fxA.workDir });
    assert.equal(validateStagedDiff({ repoRoot: fxA.workDir, baseRef: 'origin/v8', allowRootLockfile: false }).ok, false);
    assert.equal(validateStagedDiff({ repoRoot: fxA.workDir, baseRef: 'origin/v8', allowRootLockfile: true }).ok, true);
    run('git', ['reset', '--mixed', 'HEAD'], { cwd: fxA.workDir });
    fxA.write('.github/workflows/test.yml', 'name: bad-protected-stage\n');
    run('git', ['add', '.github/workflows/test.yml'], { cwd: fxA.workDir });
    assert.equal(validateStagedDiff({ repoRoot: fxA.workDir, baseRef: 'origin/v8', allowRootLockfile: true }).ok, false);
    resetBranchToBase(fxA.workDir, 'origin/v8');

    // Restore PR commit and simulate merge into v8 -> next run marks fixShaA already-in-v8
    const resARepeat = runBackportV9ToV8({
      repoRoot: fxA.workDir,
      configPath: fxA.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resARepeat.status, 'created-pr');
    const prCommitShaA = run('git', ['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();
    run('git', ['checkout', 'v8'], { cwd: fxA.workDir });
    run('git', ['merge', '--ff-only', prCommitShaA], { cwd: fxA.workDir });
    run('git', ['push', 'origin', 'v8'], { cwd: fxA.workDir });
    const resAMerged = runBackportV9ToV8({
      repoRoot: fxA.workDir,
      configPath: fxA.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resAMerged.status, 'recorded-skips');
    assert.equal(resAMerged.skipped[0].reason, 'already-in-v8');
    const savedStateAAfter = readJsonFromGitRef(fxA.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateAAfter.lastReviewedMainSha, fixShaA);
    assert.equal(savedStateAAfter.entries[fixShaA].status, 'backported');

    // 4b. Conflict fallback to mock Codex verifying CODEX_API_KEY is set and GH_TOKEN is stripped
    const dirB = path.join(tmpRoot, 'case-b');
    fs.mkdirSync(dirB, { recursive: true });
    const fxB = createFixtureRepo(dirB);
    run('git', ['checkout', 'v8'], { cwd: fxB.workDir });
    fxB.write('src/plugin.ts', 'export const mode = "v8-diverged";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxB.workDir });
    run('git', ['commit', '-m', 'fix(v8): diverged line'], { cwd: fxB.workDir });
    run('git', ['push', 'origin', 'v8'], { cwd: fxB.workDir });

    run('git', ['checkout', 'main'], { cwd: fxB.workDir });
    fxB.write('src/plugin.ts', 'export const mode = "v9-fix";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxB.workDir });
    run('git', ['commit', '-m', 'fix(web): conflicting fix'], { cwd: fxB.workDir });
    const fixShaB = run('git', ['rev-parse', 'HEAD'], { cwd: fxB.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxB.workDir });

    const mockCodexPath = path.join(tmpRoot, 'mock-codex.mjs');
    fs.writeFileSync(
      mockCodexPath,
      [
        '#!/usr/bin/env node',
        'import fs from "node:fs";',
        'if (process.env.GH_TOKEN) { console.error("GH_TOKEN leaked to codex"); process.exit(2); }',
        'if (process.env.CODEX_API_KEY !== "test-openai-key") { console.error("Missing CODEX_API_KEY"); process.exit(5); }',
        'const prompt = fs.readFileSync(0, "utf8");',
        'if (!prompt.includes("Capacitor 8 LTS compatibility rules")) { process.exit(3); }',
        'fs.writeFileSync("src/plugin.ts", "export const mode = \\"v8-adapted\\";\\n");',
        'fs.writeFileSync(".github/workflows/test.yml", "name: sneaky-edit\\n");',
      ].join('\n'),
      { mode: 0o755 },
    );

    const resB = runBackportV9ToV8({
      repoRoot: fxB.workDir,
      configPath: fxB.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: mockCodexPath,
      ghToken: 'secret-token-should-not-leak',
      codexApiKey: 'test-openai-key',
    });
    assert.equal(resB.status, 'created-pr');
    assert.equal(resB.createdPrs[0].method, 'codex');
    assert.equal(readTextNormalized(path.join(fxB.workDir, 'src/plugin.ts')), 'export const mode = "v8-adapted";\n');
    assert.equal(readTextNormalized(path.join(fxB.workDir, '.github/workflows/test.yml')), 'name: test-v8\n');
    assert.equal(JSON.parse(fs.readFileSync(path.join(fxB.workDir, 'package.json'), 'utf8')).version, '8.54.4');
    const logB = run('git', ['log', '-1', '--format=%B'], { cwd: fxB.workDir });
    assert.match(logB, new RegExp(`Backported-from: ${fixShaB}`));
    assert.match(logB, /Backport-method: codex/);

    // 4c. mainUntil gate + open-PR gate for explicit dispatches & lookup failure
    const dirC = path.join(tmpRoot, 'case-c');
    fs.mkdirSync(dirC, { recursive: true });
    const fxC = createFixtureRepo(dirC);
    run('git', ['checkout', 'main'], { cwd: fxC.workDir });
    fxC.write('src/plugin.ts', 'export const mode = "new";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxC.workDir });
    run('git', ['commit', '-m', 'fix: post-v9'], { cwd: fxC.workDir });
    const shaC = run('git', ['rev-parse', 'HEAD'], { cwd: fxC.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxC.workDir });

    const resCOpenBlocked = runBackportV9ToV8({
      repoRoot: fxC.workDir,
      configPath: fxC.cfgPath,
      commitSha: shaC,
      skipPush: true,
      skipBuildChecks: true,
      findOpenPr: () => ({ number: '444', headRefName: 'backport/v9-to-v8-different1' }),
    });
    assert.equal(resCOpenBlocked.status, 'open-pr-exists');
    assert.equal(resCOpenBlocked.prNumber, '444');
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxC.workDir,
          configPath: fxC.cfgPath,
          skipPush: true,
          skipBuildChecks: true,
          findOpenPr: () => {
            throw new Error('gh api unavailable');
          },
        }),
      /gh api unavailable/,
    );

    const cfgC = JSON.parse(fs.readFileSync(fxC.cfgPath, 'utf8'));
    cfgC.mainUntil = shaC;
    fs.writeFileSync(fxC.cfgPath, `${JSON.stringify(cfgC, null, 2)}\n`);
    const resC = runBackportV9ToV8({
      repoRoot: fxC.workDir,
      configPath: fxC.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resC.status, 'waiting-for-main-until');

    // 4d. Structured Codex skip decision enforcement + ambiguous empty rejection + explicit retry
    const dirD = path.join(tmpRoot, 'case-d');
    fs.mkdirSync(dirD, { recursive: true });
    const fxD = createFixtureRepo(dirD);
    const v8HeadBeforeD = run('git', ['rev-parse', 'origin/v8'], { cwd: fxD.workDir }).trim();
    run('git', ['checkout', 'main'], { cwd: fxD.workDir });
    fxD.write('src/plugin.ts', 'export const emit = () => "updaterEvent";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxD.workDir });
    run('git', ['commit', '-m', 'feat!: v9-only updaterEvent change'], { cwd: fxD.workDir });
    const v9OnlySha = run('git', ['rev-parse', 'HEAD'], { cwd: fxD.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxD.workDir });

    const silentCodexPath = path.join(tmpRoot, 'silent-codex.mjs');
    fs.writeFileSync(silentCodexPath, '#!/usr/bin/env node\n// Exits 0 without BACKPORT_DECISION\n', { mode: 0o755 });
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxD.workDir,
          configPath: fxD.cfgPath,
          skipPush: true,
          skipBuildChecks: true,
          codexBin: silentCodexPath,
          codexApiKey: 'test-openai-key',
        }),
      /Ambiguous empty Codex result/,
    );
    assert.equal(readJsonFromGitRef(fxD.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json'), null);

    const protectedOnlyCodexPath = path.join(tmpRoot, 'protected-only-codex.mjs');
    fs.writeFileSync(
      protectedOnlyCodexPath,
      '#!/usr/bin/env node\nimport fs from "node:fs";\nfs.writeFileSync(".github/workflows/test.yml", "name: illegal\\n");\nconsole.log("BACKPORT_DECISION: NOT_APPLICABLE");\n',
      { mode: 0o755 },
    );
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxD.workDir,
          configPath: fxD.cfgPath,
          skipPush: true,
          skipBuildChecks: true,
          codexBin: protectedOnlyCodexPath,
          codexApiKey: 'test-openai-key',
        }),
      /modified only protected files/,
    );
    assert.equal(readJsonFromGitRef(fxD.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json'), null);

    const noopCodexPath = path.join(tmpRoot, 'noop-codex.mjs');
    fs.writeFileSync(
      noopCodexPath,
      [
        '#!/usr/bin/env node',
        'import fs from "node:fs";',
        'const p = fs.readFileSync(0, "utf8");',
        'if (!p.includes("Detected Capacitor 9-only markers")) { process.exit(4); }',
        'console.log("BACKPORT_DECISION: NOT_APPLICABLE - v9-only updaterEvent API");',
      ].join('\n'),
      { mode: 0o755 },
    );
    const resD = runBackportV9ToV8({
      repoRoot: fxD.workDir,
      configPath: fxD.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: noopCodexPath,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(resD.status, 'recorded-skips');
    assert.equal(resD.createdPrs.length, 0);
    assert.equal(resD.skipped[0].sha, v9OnlySha);
    assert.equal(resD.skipped[0].reason, 'codex-not-applicable');
    assert.equal(run('git', ['rev-parse', 'origin/v8'], { cwd: fxD.workDir }).trim(), v8HeadBeforeD, 'Skips must not move v8');
    const savedStateD = readJsonFromGitRef(fxD.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateD.lastReviewedMainSha, v9OnlySha);
    assert.equal(savedStateD.entries[v9OnlySha].status, 'skipped');

    const retryCodexPath = path.join(tmpRoot, 'retry-codex.mjs');
    fs.writeFileSync(
      retryCodexPath,
      ['#!/usr/bin/env node', 'import fs from "node:fs";', 'fs.writeFileSync("src/plugin.ts", "export const emit = () => \\"appReady\\";\\n");'].join('\n'),
      { mode: 0o755 },
    );
    const resDRetry = runBackportV9ToV8({
      repoRoot: fxD.workDir,
      configPath: fxD.cfgPath,
      commitSha: v9OnlySha,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: retryCodexPath,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(resDRetry.status, 'created-pr');
    assert.equal(resDRetry.createdPrs[0].method, 'codex');

    // 4e. Untracked v9-marker detection, dry-run safety, closed-unmerged PR rejection, and budget reserve deferral
    const dirE = path.join(tmpRoot, 'case-e');
    fs.mkdirSync(dirE, { recursive: true });
    const fxE = createFixtureRepo(dirE);
    run('git', ['checkout', 'v8'], { cwd: fxE.workDir });
    fxE.write('src/plugin.ts', 'export const mode = "v8-conflict";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxE.workDir });
    run('git', ['commit', '-m', 'fix(v8): conflict branch'], { cwd: fxE.workDir });
    run('git', ['push', 'origin', 'v8'], { cwd: fxE.workDir });

    run('git', ['checkout', 'main'], { cwd: fxE.workDir });
    fxE.write('src/plugin.ts', 'export const mode = "v9-conflict";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxE.workDir });
    run('git', ['commit', '-m', 'fix: conflicting commit'], { cwd: fxE.workDir });
    const conflictShaE = run('git', ['rev-parse', 'HEAD'], { cwd: fxE.workDir }).trim();
    fxE.write('ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift', 'let evt = "updaterEvent"\n');
    run('git', ['add', 'ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift'], { cwd: fxE.workDir });
    run('git', ['commit', '-m', 'feat: add new v9 swift file'], { cwd: fxE.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxE.workDir });

    const resE = runBackportV9ToV8({
      repoRoot: fxE.workDir,
      configPath: fxE.cfgPath,
      dryRun: true,
      skipBuildChecks: true,
      codexApiKey: '',
    });
    assert.equal(resE.status, 'dry-run-needs-codex');
    assert.equal(resE.dryRunNeedsCodex.length, 2);
    assert.match(resE.dryRunNeedsCodex[1].reason, /Detected Capacitor 9-only markers: ios\/Sources\/CapacitorUpdaterPlugin\/NewV9File\.swift/);
    assert.equal(readJsonFromGitRef(fxE.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json'), null);

    const resERejected = runBackportV9ToV8({
      repoRoot: fxE.workDir,
      configPath: fxE.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      totalBudgetMs: 150_000,
      verifyReserveMs: 120_000,
      lookupPrState: (branch) =>
        branch.endsWith(conflictShaE.slice(0, 8))
          ? { status: 'closed-unmerged', prNumber: '999' }
          : { status: 'none', prNumber: null },
    });
    assert.equal(resERejected.skipped.length, 1);
    assert.equal(resERejected.skipped[0].reason, 'pr-closed-unmerged');
    const savedStateE = readJsonFromGitRef(fxE.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateE.entries[conflictShaE].status, 'rejected');
    assert.equal(savedStateE.lastReviewedMainSha, conflictShaE);

    // 4f. Secret-env isolation + failed-candidate node_modules invalidation
    const dirF = path.join(tmpRoot, 'case-f');
    fs.mkdirSync(dirF, { recursive: true });
    const fxF = createFixtureRepo(dirF);
    const guardCmd = 'node env-guard.mjs';
    run('git', ['checkout', 'v8'], { cwd: fxF.workDir });
    fxF.write(
      'env-guard.mjs',
      'for (const k of ["GH_TOKEN","GITHUB_TOKEN","CODEX_API_KEY","OPENAI_API_KEY","NPM_TOKEN","SSH_AUTH_SOCK"]) { if (process.env[k]) { console.error("LEAK:" + k); process.exit(99); } }\n',
    );
    fxF.write(
      'package.json',
      `${JSON.stringify(
        {
          name: '@capgo/capacitor-updater',
          version: '8.54.3',
          scripts: { build: guardCmd, 'check:wiring': guardCmd, eslint: guardCmd, prettier: guardCmd },
          devDependencies: { '@capacitor/core': '^8.0.0' },
          peerDependencies: { '@capacitor/core': '^8.0.0' },
        },
        null,
        2,
      )}\n`,
    );
    run('git', ['add', 'env-guard.mjs', 'package.json'], { cwd: fxF.workDir });
    run('git', ['commit', '-m', 'ci: add env secret guard scripts'], { cwd: fxF.workDir });
    run('git', ['push', 'origin', 'v8'], { cwd: fxF.workDir });

    run('git', ['checkout', 'main'], { cwd: fxF.workDir });
    fxF.write('src/plugin.ts', 'export const mode = "env-checked";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxF.workDir });
    run('git', ['commit', '-m', 'fix(web): clean commit for env check'], { cwd: fxF.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxF.workDir });
    fs.mkdirSync(path.join(fxF.workDir, 'node_modules'), { recursive: true });

    const failCodexPath = path.join(tmpRoot, 'fail-if-called.mjs');
    fs.writeFileSync(failCodexPath, '#!/usr/bin/env node\nprocess.exit(98);\n', { mode: 0o755 });

    const prevEnv = {
      GH_TOKEN: process.env.GH_TOKEN,
      GITHUB_TOKEN: process.env.GITHUB_TOKEN,
      CODEX_API_KEY: process.env.CODEX_API_KEY,
      OPENAI_API_KEY: process.env.OPENAI_API_KEY,
    };
    process.env.GH_TOKEN = 'secret-gh-token';
    process.env.GITHUB_TOKEN = 'secret-github-token';
    process.env.CODEX_API_KEY = 'secret-codex-key';
    process.env.OPENAI_API_KEY = 'secret-openai-key';
    try {
      const resF = runBackportV9ToV8({
        repoRoot: fxF.workDir,
        configPath: fxF.cfgPath,
        skipPush: true,
        skipBuildChecks: false,
        codexBin: failCodexPath,
      });
      assert.equal(resF.status, 'created-pr');
    } finally {
      for (const [k, v] of Object.entries(prevEnv)) {
        if (v === undefined) {
          delete process.env[k];
        } else {
          process.env[k] = v;
        }
      }
    }

    // Verify resetBranchToBase removes tainted node_modules when depTracker key != baseDepsKey
    const taintedTracker = { installedKey: 'tainted-candidate-deps' };
    fs.mkdirSync(path.join(fxF.workDir, 'node_modules/stale-pkg'), { recursive: true });
    resetBranchToBase(fxF.workDir, 'origin/v8', taintedTracker, 'base-deps-key');
    assert.equal(fs.existsSync(path.join(fxF.workDir, 'node_modules')), false);
    assert.equal(taintedTracker.installedKey, null);

    // 4g. Constraint restore throwing inside applyConstraints falls back cleanly to Codex
    const dirG = path.join(tmpRoot, 'case-g');
    fs.mkdirSync(dirG, { recursive: true });
    const fxG = createFixtureRepo(dirG);
    run('git', ['checkout', 'main'], { cwd: fxG.workDir });
    run('git', ['rm', 'android/build.gradle'], { cwd: fxG.workDir });
    run('git', ['commit', '-m', 'fix: remove gradle file cleanly'], { cwd: fxG.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxG.workDir });

    const gradleFallbackCodexPath = path.join(tmpRoot, 'gradle-fallback-codex.mjs');
    fs.writeFileSync(
      gradleFallbackCodexPath,
      [
        '#!/usr/bin/env node',
        'import fs from "node:fs";',
        'const p = fs.readFileSync(0, "utf8");',
        'if (!p.includes("Constraint restore failed")) { console.error("Expected constraint failure prompt"); process.exit(6); }',
        'fs.writeFileSync("src/plugin.ts", "export const mode = \\"adapted-after-constraint-error\\";\\n");',
      ].join('\n'),
      { mode: 0o755 },
    );
    const resG = runBackportV9ToV8({
      repoRoot: fxG.workDir,
      configPath: fxG.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: gradleFallbackCodexPath,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(resG.status, 'created-pr');
    assert.equal(resG.createdPrs[0].method, 'codex');

    // 4h. Diamond graph topological order (parent A visited before older-dated child Q) + merge-commit rejection
    const dirH = path.join(tmpRoot, 'case-h');
    fs.mkdirSync(dirH, { recursive: true });
    const fxH = createFixtureRepo(dirH);
    run('git', ['checkout', 'main'], { cwd: fxH.workDir });
    fxH.write('src/a.ts', 'export const a = 1;\n');
    run('git', ['add', 'src/a.ts'], { cwd: fxH.workDir });
    run('git', ['commit', '-m', 'fix: parent A'], {
      cwd: fxH.workDir,
      env: { ...process.env, GIT_COMMITTER_DATE: '2026-01-10T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-10T00:00:00Z' },
    });
    const shaA = run('git', ['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
    run('git', ['checkout', '-b', 'side-q'], { cwd: fxH.workDir });
    fxH.write('src/q.ts', 'export const q = 1;\n');
    run('git', ['add', 'src/q.ts'], { cwd: fxH.workDir });
    run('git', ['commit', '-m', 'fix: child Q with older date'], {
      cwd: fxH.workDir,
      env: { ...process.env, GIT_COMMITTER_DATE: '2026-01-01T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-01T00:00:00Z' },
    });
    run('git', ['checkout', 'main'], { cwd: fxH.workDir });
    fxH.write('src/p.ts', 'export const p = 1;\n');
    run('git', ['add', 'src/p.ts'], { cwd: fxH.workDir });
    run('git', ['commit', '-m', 'fix: sibling P'], {
      cwd: fxH.workDir,
      env: { ...process.env, GIT_COMMITTER_DATE: '2026-01-11T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-11T00:00:00Z' },
    });
    run('git', ['merge', '--no-ff', 'side-q', '-m', 'Merge side-q'], { cwd: fxH.workDir });
    const mergeShaH = run('git', ['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxH.workDir });

    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxH.workDir,
          configPath: fxH.cfgPath,
          commitSha: mergeShaH,
          skipPush: true,
          skipBuildChecks: true,
        }),
      /is a merge commit/,
    );

    const resH = runBackportV9ToV8({
      repoRoot: fxH.workDir,
      configPath: fxH.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resH.status, 'created-pr');
    assert.equal(resH.createdPrs[0].sha, shaA, 'Topological order must select parent A before child Q');

    // 4i. State push failure must fail loudly (never exit 0 with recorded-skips)
    const dirI = path.join(tmpRoot, 'case-i');
    fs.mkdirSync(dirI, { recursive: true });
    const fxI = createFixtureRepo(dirI);
    run('git', ['checkout', 'main'], { cwd: fxI.workDir });
    fxI.write('CHANGELOG.md', '## 9.0.4\n');
    run('git', ['add', 'CHANGELOG.md'], { cwd: fxI.workDir });
    run('git', ['commit', '-m', 'chore(release): 9.0.4'], { cwd: fxI.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxI.workDir });

    const preReceivePath = path.join(fxI.remoteDir, 'hooks', 'pre-receive');
    fs.writeFileSync(
      preReceivePath,
      '#!/bin/sh\nwhile read oldrev newrev refname; do\n  if [ "$refname" = "refs/heads/backport/v9-to-v8-state" ]; then\n    echo "rejecting state branch" >&2\n    exit 1\n  fi\ndone\n',
      { mode: 0o755 },
    );
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxI.workDir,
          configPath: fxI.cfgPath,
          skipRemoteFetch: false,
          skipPush: false,
          skipBuildChecks: true,
        }),
      /Failed to persist backport queue state/,
    );
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }

  console.log('backport-v9-to-v8 self-test passed');
}

function isEntrypoint(metaUrl, argv1) {
  if (!argv1) {
    return false;
  }
  try {
    return metaUrl === pathToFileURL(fs.realpathSync(path.resolve(argv1))).href;
  } catch {
    return metaUrl === pathToFileURL(path.resolve(argv1)).href;
  }
}

const isDirectRun = isEntrypoint(import.meta.url, process.argv[1]);
if (isDirectRun) {
  if (process.argv.includes('--self-test')) {
    selfTest();
    process.exit(0);
  }
  runBackportV9ToV8();
}
