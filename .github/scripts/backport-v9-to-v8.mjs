#!/usr/bin/env node
/**
 * Automated post-v9 backporter from main (Capacitor 9) onto v8 (Capacitor 8 LTS).
 *
 * Strategy:
 * 1. Ensure mainUntil is already merged into v8 and no v9-backport PR is already open.
 * 2. Walk main commits after v9Backport.startAfter (or stateFile.lastReviewedMainSha) in order.
 * 3. Skip release chores, already-backported commits, and protected-path-only commits.
 * 4. For each candidate: try clean `git cherry-pick --no-commit`, restore protected paths,
 *    apply v8 constraints + bump patch version, check for v9-only API markers, and run
 *    `bun run build` + `bun run check:wiring`.
 * 5. If cherry-pick conflicts, introduces v9-only markers, or fails verification, fall back
 *    to Codex (with GH_TOKEN stripped from its env) to adapt the fix to Capacitor 8 or skip it
 *    when v9-only / already covered.
 *
 * Usage:
 *   node .github/scripts/backport-v9-to-v8.mjs
 *   node .github/scripts/backport-v9-to-v8.mjs --self-test
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { applyConstraints, loadConfig, resolveConfigPath } from './restore-lts-constraints.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..', '..');

const TOTAL_BUDGET_MS = 480_000;
const MIN_CODEX_BUDGET_MS = 90_000;
const VERIFICATION_RESERVE_MS = 120_000;
const VERIFY_CMD_TIMEOUT_MS = 60_000;
const MAX_PATCH_PREVIEW_CHARS = 30_000;
const BACKPORT_SKIP_V8_TRAILER_RE = /^Backport-Skip-v8:\s*yes\s*$/im;
const VALID_SHA_RE = /^[0-9a-f]{7,40}$/i;
const IGNORED_SUBJECT_RE = /^(chore\(release\):|docs:\s*update doc$|chore:\s*commit any remaining changes$)/i;

export const PROTECTED_PATHS = [
  '.github/workflows',
  '.github/scripts',
  '.github/lts-backport.json',
  '.github/sibling-sync.json',
  '.github/v9-backport-state.json',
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
    pattern: /(?:\bUPDATER_EVENT\b|\bupdaterEventPayload\b|\bUpdaterEvent\b|\bCapacitorUpdaterPlugin\.updaterEvent\b|["']updaterEvent["'])/,
  },
  {
    name: 'v9 directUpdate removal behavior',
    pattern: /(?:directUpdate is no longer supported|REMOVED_DIRECT_UPDATE_CONFIG_KEY|directUpdate config option was removed in 9\.0\.0)/,
  },
];

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, {
    encoding: 'utf8',
    stdio: 'pipe',
    maxBuffer: 20 * 1024 * 1024,
    ...opts,
  });
}

function tryRun(cmd, args, opts = {}) {
  const res = spawnSync(cmd, args, {
    encoding: 'utf8',
    stdio: 'pipe',
    maxBuffer: 20 * 1024 * 1024,
    ...opts,
  });
  return {
    ok: res.status === 0 && !res.error,
    status: res.status,
    stdout: res.stdout ?? '',
    stderr: res.stderr ?? (res.error ? String(res.error.message || res.error) : ''),
  };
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

export function buildMinimalChildEnv(extra = {}) {
  return {
    PATH: process.env.PATH || '',
    HOME: process.env.HOME || '',
    USER: process.env.USER || '',
    LANG: process.env.LANG || 'C.UTF-8',
    ...extra,
  };
}

export function resolveBackportModel(options = {}, env = process.env, v9Cfg = {}) {
  const chosen = (options.model || env.BACKPORT_MODEL || v9Cfg.model || 'gpt-5.4').trim();
  return chosen || 'gpt-5.4';
}

function isCommitListedInSkipList(sha, skipCommits = []) {
  const lower = String(sha || '').toLowerCase();
  if (!lower) {
    return false;
  }
  for (const entry of skipCommits) {
    const needle = String(entry || '').toLowerCase();
    if (!needle) {
      continue;
    }
    if (lower === needle || lower.startsWith(needle) || needle.startsWith(lower)) {
      return true;
    }
  }
  return false;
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
  fullMessage,
  changedFiles,
  state,
  backportedShas,
  protectedPaths = PROTECTED_PATHS,
  skipCommits = [],
  forceRetry = false,
  explicitCommit = false,
}) {
  if (fullMessage && BACKPORT_SKIP_V8_TRAILER_RE.test(fullMessage)) {
    return { skip: true, reason: 'backport-skip-trailer' };
  }
  if (isCommitListedInSkipList(sha, skipCommits)) {
    return { skip: true, reason: 'configured-skip-commit' };
  }
  if (state?.entries?.[sha]) {
    const recorded = state.entries[sha];
    if (recorded.status === 'rejected') {
      return { skip: true, reason: 'rejected-by-maintainer' };
    }
    if (forceRetry && explicitCommit && recorded.status === 'skipped') {
      // Explicit COMMIT_SHA + force_retry overrides a prior skip record.
    } else {
      return { skip: true, reason: `already-recorded:${recorded.status || 'done'}` };
    }
  }
  if (isShaInSet(sha, backportedShas)) {
    return { skip: true, reason: 'already-in-v8' };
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

export function restoreProtectedPaths(repoRoot, baseRef, protectedPaths = PROTECTED_PATHS) {
  for (const relPath of protectedPaths) {
    tryRun('git', ['rm', '-rf', '--ignore-unmatch', '-q', '--', relPath], { cwd: repoRoot });
    fs.rmSync(path.join(repoRoot, relPath), { recursive: true, force: true });
    if (tryRun('git', ['cat-file', '-e', `${baseRef}:${relPath}`], { cwd: repoRoot }).ok) {
      run('git', ['checkout', baseRef, '--', relPath], { cwd: repoRoot });
    }
  }
}

function resetBranchToBase(repoRoot, baseRef) {
  tryRun('git', ['cherry-pick', '--abort'], { cwd: repoRoot });
  run('git', ['reset', '--hard', baseRef], { cwd: repoRoot });
  run('git', ['clean', '-fd'], { cwd: repoRoot });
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
    if (!tryRun('gh', ['api', `repos/${repo}/labels/${name}`], { env }).ok) {
      tryRun('gh', ['label', 'create', name, '--repo', repo, '--color', color, '--description', description], { env });
    }
  }
}

function createOrUpdateIssue(repo, title, body, searchTitle, env) {
  const hasIssuesRes = tryRun('gh', ['api', `repos/${repo}`, '--jq', '.has_issues'], { env });
  if (!hasIssuesRes.ok || hasIssuesRes.stdout.trim() !== 'true') {
    return null;
  }
  ensureLabels(repo, env);
  const existing = tryRun(
    'gh',
    ['issue', 'list', '--repo', repo, '--state', 'open', '--search', `${searchTitle} in:title`, '--json', 'number', '-q', '.[0].number'],
    { env },
  );
  if (existing.ok && existing.stdout.trim()) {
    const num = existing.stdout.trim();
    tryRun('gh', ['issue', 'comment', num, '--repo', repo, '--body', body], { env });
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
    { env },
  );
  return created.ok ? created.stdout.trim() : null;
}

function ensureBunInstall(repoRoot, childEnv) {
  const hasNodeModules = fs.existsSync(path.join(repoRoot, 'node_modules'));
  if (hasNodeModules) {
    return { ok: true };
  }
  let installRes = tryRun('bun', ['install', '--frozen-lockfile'], {
    cwd: repoRoot,
    env: childEnv,
    timeout: VERIFY_CMD_TIMEOUT_MS,
  });
  if (!installRes.ok) {
    installRes = tryRun('bun', ['install'], { cwd: repoRoot, env: childEnv, timeout: VERIFY_CMD_TIMEOUT_MS });
  }
  return installRes;
}

function verifyCandidateBuildAndWiring({
  repoRoot,
  baseRef,
  targetConfig,
  baseV8Version,
  nextBaseVersion,
  protectedPaths,
  skipBuildChecks,
  childEnv = buildMinimalChildEnv(),
}) {
  restoreProtectedPaths(repoRoot, baseRef, protectedPaths);
  const dirtyCheck = run('git', ['status', '--porcelain'], { cwd: repoRoot }).trim();
  if (!dirtyCheck) {
    return { ok: true, empty: true, markers: [], error: null, versionInfo: null };
  }

  pinBaseVersionBeforeRestore(repoRoot, baseV8Version);
  const versionInfo = applyConstraints(repoRoot, targetConfig, nextBaseVersion);

  // Stage all changes (including new files) so diff --cached catches markers in newly created files too.
  run('git', ['add', '-A'], { cwd: repoRoot });
  const diffOut = run('git', ['diff', '--cached', baseRef], { cwd: repoRoot });
  const markers = detectV9OnlyMarkers(diffOut);
  if (markers.length > 0) {
    const summary = markers.map((m) => `${m.file} (${m.rule}): ${m.line}`).slice(0, 5).join('; ');
    return { ok: false, empty: false, markers, error: `Detected Capacitor 9-only markers: ${summary}`, versionInfo };
  }

  if (!skipBuildChecks) {
    const basePkg = readJsonFromGitRef(repoRoot, baseRef, 'package.json');
    const currentPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8'));
    const depsChanged = packageDepsSnapshot(basePkg) !== packageDepsSnapshot(currentPkg);
    const hasNodeModules = fs.existsSync(path.join(repoRoot, 'node_modules'));

    if (depsChanged || !hasNodeModules) {
      let installRes = depsChanged
        ? { ok: false }
        : tryRun('bun', ['install', '--frozen-lockfile'], {
            cwd: repoRoot,
            env: childEnv,
            timeout: VERIFY_CMD_TIMEOUT_MS,
          });
      if (!installRes.ok) {
        installRes = tryRun('bun', ['install'], {
          cwd: repoRoot,
          env: childEnv,
          timeout: VERIFY_CMD_TIMEOUT_MS,
        });
      }
      if (!installRes.ok) {
        return {
          ok: false,
          empty: false,
          markers: [],
          error: `bun install failed: ${(installRes.stderr || installRes.stdout).slice(0, 800)}`,
          versionInfo,
        };
      }
    }

    const buildRes = tryRun('bun', ['run', 'build'], {
      cwd: repoRoot,
      env: childEnv,
      timeout: VERIFY_CMD_TIMEOUT_MS,
    });
    if (!buildRes.ok) {
      return {
        ok: false,
        empty: false,
        markers: [],
        error: `bun run build failed: ${(buildRes.stderr || buildRes.stdout).slice(0, 800)}`,
        versionInfo,
      };
    }

    const wiringRes = tryRun('bun', ['run', 'check:wiring'], {
      cwd: repoRoot,
      env: childEnv,
      timeout: VERIFY_CMD_TIMEOUT_MS,
    });
    if (!wiringRes.ok) {
      return {
        ok: false,
        empty: false,
        markers: [],
        error: `bun run check:wiring failed: ${(wiringRes.stderr || wiringRes.stdout).slice(0, 800)}`,
        versionInfo,
      };
    }

    tryRun('bun', ['run', 'prettier', '--', '--write'], {
      cwd: repoRoot,
      env: childEnv,
      timeout: VERIFY_CMD_TIMEOUT_MS,
    });
    const eslintRes = tryRun('bun', ['run', 'eslint'], {
      cwd: repoRoot,
      env: childEnv,
      timeout: VERIFY_CMD_TIMEOUT_MS,
    });
    if (!eslintRes.ok) {
      return {
        ok: false,
        empty: false,
        markers: [],
        error: `bun run eslint failed: ${(eslintRes.stderr || eslintRes.stdout).slice(0, 800)}`,
        versionInfo,
      };
    }
    const prettierRes = tryRun('bun', ['run', 'prettier', '--', '--check'], {
      cwd: repoRoot,
      env: childEnv,
      timeout: VERIFY_CMD_TIMEOUT_MS,
    });
    if (!prettierRes.ok) {
      return {
        ok: false,
        empty: false,
        markers: [],
        error: `bun run prettier -- --check failed: ${(prettierRes.stderr || prettierRes.stdout).slice(0, 800)}`,
        versionInfo,
      };
    }
  }

  return { ok: true, empty: false, markers: [], error: null, versionInfo };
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
    '4. NEVER modify protected paths: .github/workflows/, .github/scripts/, .github/lts-backport.json, .github/sibling-sync.json, .github/v9-backport-state.json, example-app/android/, example-app/ios/, android/gradle/, android/gradlew, android/gradlew.bat, CHANGELOG.md, bun.lock, example-app/bun.lock.',
    '5. Do NOT bump package.json or native pluginVersion numbers yourself — the backport script applies version bumps after you finish.',
    '6. If the commit is strictly Capacitor 9-only or its fix is already present on v8 (for example #1051 or #1057 already landed in v8 #1058), make NO file edits and leave the working tree completely clean.',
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

function runCodexAdaptation({ repoRoot, model, prompt, timeoutMs, codexBin, openAiKey }) {
  const codexTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-codex-'));
  try {
    try {
      fs.chmodSync(codexTmpDir, 0o700);
    } catch {
      // Ignore chmod failures on filesystems that do not support POSIX modes.
    }
    const apiKey = openAiKey ?? process.env.CODEX_API_KEY ?? process.env.OPENAI_API_KEY ?? '';
    const codexEnv = {
      PATH: process.env.PATH || '',
      HOME: process.env.HOME || '',
      TMPDIR: codexTmpDir,
      CODEX_API_KEY: apiKey,
    };
    const cmd = codexBin || 'bunx';
    const args = codexBin
      ? ['exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-']
      : ['--bun', '@openai/codex', 'exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-'];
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

function writeStateFile(repoRoot, stateFile, state) {
  const absPath = path.join(repoRoot, stateFile);
  fs.mkdirSync(path.dirname(absPath), { recursive: true });
  fs.writeFileSync(absPath, `${JSON.stringify(state, null, 2)}\n`);
}

function createBackportPrBody({ sha, subject, method, versionInfo, v8Branch, model, stateFile }) {
  const methodSummary =
    method === 'cherry-pick'
      ? `Clean \`git cherry-pick --no-commit\` of \`${sha.slice(0, 8)}\` from \`main\`, followed by \`restore-lts-constraints.mjs\``
      : `Adapted \`${sha.slice(0, 8)}\` from \`main\` for Capacitor 8 using Codex (\`${model}\`) after deterministic cherry-pick could not apply cleanly, followed by \`restore-lts-constraints.mjs\``;
  const verLine = versionInfo ? `\`${versionInfo.fromVersion}\` → \`${versionInfo.toVersion}\`` : 'Updated for v8';

  return [
    '## What',
    `- Backports \`${sha.slice(0, 8)}\` (${subject}) from \`main\` onto \`${v8Branch}\``,
    `- Updates \`${v8Branch}\` release version (${verLine}) and records state in \`${stateFile}\``,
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

function persistStateToStateBranch({
  repoRoot,
  targetBranch,
  stateBranch,
  stateFile,
  state,
  remote = 'origin',
}) {
  const stateRemoteRef = `${remote}/${stateBranch}`;
  const bootstrapRef = tryRun('git', ['rev-parse', '--verify', stateRemoteRef], { cwd: repoRoot }).ok
    ? stateRemoteRef
    : `${remote}/${targetBranch}`;
  run('git', ['checkout', '-B', stateBranch, bootstrapRef], { cwd: repoRoot });
  writeStateFile(repoRoot, stateFile, state);
  run('git', ['add', stateFile], { cwd: repoRoot });
  const staged = run('git', ['diff', '--cached', '--name-only'], { cwd: repoRoot }).trim();
  if (!staged) {
    return false;
  }
  run('git', ['commit', '-m', `chore(ci): record reviewed main commits for ${targetBranch} backport [skip ci]`], {
    cwd: repoRoot,
  });
  const pushRes = tryRun('git', ['push', remote, `HEAD:${stateBranch}`], { cwd: repoRoot });
  if (!pushRes.ok) {
    console.warn(`Warning: could not push state update to ${remote}/${stateBranch}: ${pushRes.stderr}`);
    return false;
  }
  console.log(`Recorded skipped commits in ${stateFile} on ${stateBranch}.`);
  return true;
}

function persistSkippedStateToTargetBranch(opts) {
  return persistStateToStateBranch(opts);
}

function isClosedUnmergedBackportPr(repoSlug, targetBranch, branchName, ghEnv) {
  const listed = tryRun(
    'gh',
    [
      'pr',
      'list',
      '--repo',
      repoSlug,
      '--base',
      targetBranch,
      '--head',
      branchName,
      '--state',
      'closed',
      '--json',
      'mergedAt,number',
      '-q',
      '.[0]',
    ],
    { env: ghEnv },
  );
  if (!listed.ok || !listed.stdout.trim() || listed.stdout.trim() === 'null') {
    return false;
  }
  try {
    const row = JSON.parse(listed.stdout);
    return row && row.mergedAt == null;
  } catch {
    return false;
  }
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
  const stateBranch = v9Cfg.stateBranch || 'backport/v9-backport-state';
  const skipCommits = [...(v9Cfg.skipCommits || [])];
  const protectedPaths = [...new Set([...PROTECTED_PATHS, stateFile])];
  const model = resolveBackportModel(options, process.env, v9Cfg);
  const codexTimeoutMs = Number(options.codexTimeoutMs ?? v9Cfg.codexTimeoutMs ?? 360_000);
  const maxCommitsPerRun = Number(options.maxCommitsPerRun ?? process.env.MAX_COMMITS_PER_RUN ?? v9Cfg.maxCommitsPerRun ?? 1);
  const totalBudgetMs = Number(options.totalBudgetMs ?? TOTAL_BUDGET_MS);
  const dryRun = options.dryRun ?? process.env.DRY_RUN === 'true';
  const explicitCommit = (options.commitSha ?? process.env.COMMIT_SHA ?? '').trim();
  const forceRetry =
    options.forceRetry ?? (process.env.FORCE_RETRY === 'true' || process.env.FORCE_RETRY === '1');
  const ghToken = options.ghToken ?? process.env.GH_TOKEN ?? '';
  const openAiKey = options.openAiKey ?? process.env.CODEX_API_KEY ?? process.env.OPENAI_API_KEY ?? '';
  const childEnv = buildMinimalChildEnv();
  const repoSlug = options.repoSlug ?? process.env.GITHUB_REPOSITORY ?? '';
  const skipRemoteFetch = Boolean(options.skipRemoteFetch);
  const skipPush = Boolean(options.skipPush);
  const skipBuildChecks = Boolean(options.skipBuildChecks);
  const codexBin = options.codexBin ?? process.env.CODEX_BIN ?? '';
  const ghEnv = { ...process.env, GH_TOKEN: ghToken };

  if (!isSafeRef(sourceBranch) || !isSafeRef(targetBranch)) {
    throw new Error(`Unsafe branch name: source=${sourceBranch} target=${targetBranch}`);
  }

  if (!skipRemoteFetch) {
    run('git', ['fetch', 'origin', sourceBranch, targetBranch, '--tags'], { cwd: repoRoot });
    tryRun(
      'git',
      ['fetch', 'origin', `refs/heads/${stateBranch}:refs/remotes/origin/${stateBranch}`],
      { cwd: repoRoot },
    );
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

  if (!explicitCommit && !dryRun && !skipPush && ghToken && repoSlug) {
    const openPrRes = tryRun(
      'gh',
      ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--label', 'v9-backport', '--state', 'open', '--json', 'number', '-q', '.[0].number'],
      { cwd: repoRoot, env: ghEnv },
    );
    if (openPrRes.ok && openPrRes.stdout.trim()) {
      console.log(`Open v9-backport PR #${openPrRes.stdout.trim()} already exists targeting ${targetBranch}; skipping.`);
      return { status: 'open-pr-exists', prNumber: openPrRes.stdout.trim(), createdPrs: [] };
    }
  }

  const stateRemoteRef = tryRun('git', ['rev-parse', '--verify', `origin/${stateBranch}`], { cwd: repoRoot }).ok
    ? `origin/${stateBranch}`
    : `origin/${targetBranch}`;
  const rawState = readJsonFromGitRef(repoRoot, stateRemoteRef, stateFile);
  const state = {
    lastReviewedMainSha: rawState?.lastReviewedMainSha || v9Cfg.startAfter,
    updatedAt: rawState?.updatedAt || null,
    entries: { ...(rawState?.entries || {}) },
  };

  if (!VALID_SHA_RE.test(state.lastReviewedMainSha)) {
    throw new Error(`Invalid lastReviewedMainSha: ${state.lastReviewedMainSha}`);
  }

  let candidates = [];
  if (explicitCommit) {
    if (!VALID_SHA_RE.test(explicitCommit)) {
      throw new Error(`Invalid COMMIT_SHA "${explicitCommit}"`);
    }
    const resolved = run('git', ['rev-parse', '--verify', `${explicitCommit}^{commit}`], { cwd: repoRoot }).trim();
    const onSource = tryRun('git', ['merge-base', '--is-ancestor', resolved, `origin/${sourceBranch}`], {
      cwd: repoRoot,
    });
    if (!onSource.ok) {
      throw new Error(`COMMIT_SHA ${resolved} is not on origin/${sourceBranch}`);
    }
    const beforeStart = tryRun('git', ['merge-base', '--is-ancestor', resolved, v9Cfg.startAfter], {
      cwd: repoRoot,
    });
    if (beforeStart.ok) {
      throw new Error(`COMMIT_SHA ${resolved} is at or before startAfter ${v9Cfg.startAfter}`);
    }
    candidates = [resolved];
  } else {
    const revOut = run(
      'git',
      ['rev-list', '--no-merges', '--reverse', `${state.lastReviewedMainSha}..origin/${sourceBranch}`],
      { cwd: repoRoot },
    ).trim();
    candidates = revOut ? revOut.split('\n').filter(Boolean) : [];
  }

  if (candidates.length === 0) {
    console.log(`No new commits on origin/${sourceBranch} after ${state.lastReviewedMainSha.slice(0, 8)}.`);
    return { status: 'up-to-date', createdPrs: [] };
  }

  const v8LogRange = config.mainUntil ? `${config.mainUntil}..origin/${targetBranch}` : `origin/${targetBranch}`;
  const v8LogRes = tryRun('git', ['log', '--format=%B', v8LogRange], { cwd: repoRoot });
  const backportedShas = extractBackportedShas(v8LogRes.ok ? v8LogRes.stdout : '');

  const baseV8Pkg = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, 'package.json');
  const baseV8Version = baseV8Pkg?.version || '8.0.0';
  const nextBaseVersion = readNextV8BaseVersion(repoRoot, targetBranch);

  let stateChanged = false;
  const createdPrs = [];
  const skipped = [];
  const dryRunNeedsCodex = [];

  for (const sha of candidates) {
    const subject = run('git', ['log', '-1', '--format=%s', sha], { cwd: repoRoot }).trim();
    const fullMessage = run('git', ['log', '-1', '--format=%B', sha], { cwd: repoRoot }).trim();
    const changedOut = run('git', ['diff-tree', '--no-commit-id', '--name-only', '-r', sha], { cwd: repoRoot }).trim();
    const changedFiles = changedOut ? changedOut.split('\n').filter(Boolean) : [];

    const branchName = `backport/v9-to-${targetBranch}-${sha.slice(0, 8)}`;
    if (
      !state.entries[sha] &&
      !forceRetry &&
      ghToken &&
      repoSlug &&
      !dryRun &&
      isClosedUnmergedBackportPr(repoSlug, targetBranch, branchName, ghEnv)
    ) {
      console.log(`Skipping ${sha.slice(0, 8)} (rejected-by-maintainer): closed PR without merge for ${branchName}`);
      state.entries[sha] = {
        status: 'rejected',
        method: 'manual',
        reason: 'closed-unmerged-pr',
        subject,
        updatedAt: new Date().toISOString(),
      };
      if (!explicitCommit) {
        state.lastReviewedMainSha = sha;
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
      }
      skipped.push({ sha, reason: 'rejected-by-maintainer' });
      if (!dryRun && !skipPush && stateChanged) {
        persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
        stateChanged = false;
      }
      continue;
    }

    const skipDecision = classifyCommitForSkip({
      sha,
      subject,
      fullMessage,
      changedFiles,
      state,
      backportedShas,
      protectedPaths,
      skipCommits,
      forceRetry,
      explicitCommit: Boolean(explicitCommit),
    });
    if (skipDecision.skip) {
      console.log(`Skipping ${sha.slice(0, 8)} (${skipDecision.reason}): ${subject}`);
      if (!state.entries[sha]) {
        state.entries[sha] = {
          status: 'skipped',
          method: 'skip',
          reason: skipDecision.reason,
          subject,
          updatedAt: new Date().toISOString(),
        };
        stateChanged = true;
      }
      if (!explicitCommit) {
        state.lastReviewedMainSha = sha;
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
      }
      skipped.push({ sha, reason: skipDecision.reason });
      continue;
    }

    const elapsedMs = Date.now() - startTime;
    const remainingMs = totalBudgetMs - elapsedMs;
    if (remainingMs < MIN_CODEX_BUDGET_MS) {
      console.log(`Stopping before ${sha.slice(0, 8)} to stay within ${Math.round(totalBudgetMs / 1000)}s workflow budget.`);
      break;
    }

    const baseRef = `origin/${targetBranch}`;
    run('git', ['checkout', '-B', branchName, baseRef], { cwd: repoRoot });

    console.log(`\n=== Attempting backport of ${sha.slice(0, 8)}: ${subject} ===`);
    let method = null;
    let versionInfo = null;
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
        childEnv,
      });
      if (checkRes.ok && checkRes.empty) {
        console.log(`Skipping ${sha.slice(0, 8)} (no-effective-changes after restoring protected paths).`);
        resetBranchToBase(repoRoot, baseRef);
        state.entries[sha] = {
          status: 'skipped',
          method: 'skip',
          reason: 'no-effective-changes',
          subject,
          updatedAt: new Date().toISOString(),
        };
        if (!explicitCommit) {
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
      } else {
        attempt1Reason = checkRes.error;
        console.log(`Cherry-pick failed verification for ${sha.slice(0, 8)}: ${attempt1Reason}`);
        resetBranchToBase(repoRoot, baseRef);
      }
    } else {
      attempt1Reason = initialConflicts.length > 0
        ? `Merge conflicts in: ${initialConflicts.join(', ')}`
        : `git cherry-pick failed: ${(pickRes.stderr || pickRes.stdout).trim().slice(0, 500)}`;
      console.log(`Cherry-pick conflict for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      resetBranchToBase(repoRoot, baseRef);
    }

    // Attempt 2: Codex adaptation fallback
    if (!method) {
      if (dryRun) {
        console.log(`[dry-run] Would invoke Codex (${model}) fallback for ${sha.slice(0, 8)} (${attempt1Reason})`);
        dryRunNeedsCodex.push({ sha, subject, reason: attempt1Reason });
        continue;
      }
      const remainingBudgetMs = totalBudgetMs - (Date.now() - startTime);
      const remainingForCodexMs = remainingBudgetMs - VERIFICATION_RESERVE_MS;
      if (remainingForCodexMs < MIN_CODEX_BUDGET_MS) {
        console.log(
          `Insufficient budget (${Math.round(remainingForCodexMs / 1000)}s after ${Math.round(VERIFICATION_RESERVE_MS / 1000)}s verification reserve) left for Codex on ${sha.slice(0, 8)}; deferring.`,
        );
        break;
      }
      const budgetForCodex = Math.min(codexTimeoutMs, remainingForCodexMs);
      if (!skipBuildChecks) {
        const installBeforeCodex = ensureBunInstall(repoRoot, childEnv);
        if (!installBeforeCodex.ok) {
          throw new Error(
            `bun install before Codex failed: ${(installBeforeCodex.stderr || installBeforeCodex.stdout).slice(0, 800)}`,
          );
        }
      }
      if (!openAiKey && !codexBin) {
        if (stateChanged && !dryRun && !skipPush) {
          persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
        }
        if (!dryRun && !skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Automatic cherry-pick of \`${sha}\` (${subject}) into \`${targetBranch}\` failed and Codex credentials are unavailable for fallback.\n\nReason:\n\`\`\`\n${attempt1Reason}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(`OPENAI_API_KEY is not set and cherry-pick failed for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      }

      const fullMessage = run('git', ['log', '-1', '--format=%B', sha], { cwd: repoRoot }).trim();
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
        openAiKey,
      });
      if (!codexRes.ok) {
        const failureMsg = `Codex failed for ${sha.slice(0, 8)}: ${(codexRes.stderr || codexRes.stdout).slice(0, 800)}`;
        resetBranchToBase(repoRoot, baseRef);
        if (stateChanged && !dryRun && !skipPush) {
          persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
        }
        if (!dryRun && !skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Both cherry-pick and Codex (${model}) fallback failed for \`${sha}\` (${subject}) onto \`${targetBranch}\`.\n\nAttempt 1:\n\`\`\`\n${attempt1Reason}\n\`\`\`\n\nCodex failure:\n\`\`\`\n${failureMsg}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(failureMsg);
      }

      const codexCheck = verifyCandidateBuildAndWiring({
        repoRoot,
        baseRef,
        targetConfig,
        baseV8Version,
        nextBaseVersion,
        protectedPaths,
        skipBuildChecks,
        childEnv,
      });
      if (codexCheck.ok && codexCheck.empty) {
        console.log(`Codex determined ${sha.slice(0, 8)} is not applicable / already covered on ${targetBranch}; skipping.`);
        resetBranchToBase(repoRoot, baseRef);
        state.entries[sha] = {
          status: 'skipped',
          method: 'codex',
          reason: 'codex-not-applicable',
          subject,
          updatedAt: new Date().toISOString(),
        };
        if (!explicitCommit) {
          state.lastReviewedMainSha = sha;
        }
        state.updatedAt = new Date().toISOString();
        stateChanged = true;
        skipped.push({ sha, reason: 'codex-not-applicable' });
        if (!dryRun && !skipPush) {
          persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
        }
        continue;
      }
      if (!codexCheck.ok) {
        resetBranchToBase(repoRoot, baseRef);
        if (stateChanged && !dryRun && !skipPush) {
          persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
        }
        if (!dryRun && !skipPush && ghToken && repoSlug) {
          createOrUpdateIssue(
            repoSlug,
            `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            `Codex (${model}) adaptation for \`${sha}\` (${subject}) onto \`${targetBranch}\` failed verification:\n\`\`\`\n${codexCheck.error}\n\`\`\``,
            `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            ghEnv,
          );
        }
        throw new Error(`Codex adaptation failed verification for ${sha.slice(0, 8)}: ${codexCheck.error}`);
      }

      method = 'codex';
      versionInfo = codexCheck.versionInfo;
    }

    // Record successful backport into state file and commit.
    state.entries[sha] = {
      status: 'backported',
      method,
      subject,
      version: versionInfo?.toVersion || null,
      updatedAt: new Date().toISOString(),
    };
    if (!explicitCommit) {
      state.lastReviewedMainSha = sha;
    }
    state.updatedAt = new Date().toISOString();
    stateChanged = true;

    writeStateFile(repoRoot, stateFile, state);
    run('git', ['add', '-A'], { cwd: repoRoot });

    const commitTitle = `chore(backport): ${subject} (${targetBranch})`;
    const commitMsg = `${commitTitle}\n\nBackported-from: ${sha}\nBackport-method: ${method}`;
    run('git', ['commit', '-m', commitMsg], { cwd: repoRoot });

    if (dryRun || skipPush) {
      console.log(`[dry-run] Prepared backport commit on ${branchName} (${method}, ${versionInfo?.toVersion}): ${commitTitle}`);
      createdPrs.push({ branch: branchName, sha, method, version: versionInfo?.toVersion || null, dryRun: true });
    } else {
      tryRun('git', ['fetch', '--no-tags', 'origin', `refs/heads/${branchName}:refs/remotes/origin/${branchName}`], {
        cwd: repoRoot,
      });
      run('git', ['push', '--force-with-lease', 'origin', `HEAD:refs/heads/${branchName}`], { cwd: repoRoot });
      if (ghToken && repoSlug) {
        ensureLabels(repoSlug, ghEnv);
        const prTitle = `${subject} (${targetBranch} backport of ${sha.slice(0, 8)})`;
        const prBody = createBackportPrBody({ sha, subject, method, versionInfo, v8Branch: targetBranch, model, stateFile });
        const existingRes = tryRun(
          'gh',
          ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'open', '--json', 'number', '-q', '.[0].number'],
          { cwd: repoRoot, env: ghEnv },
        );
        let prNumber = existingRes.ok ? existingRes.stdout.trim() : '';
        if (prNumber) {
          tryRun('gh', ['pr', 'edit', prNumber, '--repo', repoSlug, '--title', prTitle, '--body', prBody], {
            cwd: repoRoot,
            env: ghEnv,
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
            { cwd: repoRoot, env: ghEnv },
          );
          if (!createRes.ok) {
            run(
              'gh',
              ['pr', 'create', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--title', prTitle, '--body', prBody],
              { cwd: repoRoot, env: ghEnv },
            );
          }
          const lookup = tryRun(
            'gh',
            ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'open', '--json', 'number', '-q', '.[0].number'],
            { cwd: repoRoot, env: ghEnv },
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

  if (createdPrs.length === 0 && stateChanged) {
    if (dryRun || skipPush) {
      console.log(`[dry-run] Recorded ${skipped.length} skipped commit(s) in ${stateFile}; no backport PR needed.`);
    } else {
      persistStateToStateBranch({ repoRoot, targetBranch, stateBranch, stateFile, state });
    }
  }

  return {
    status: createdPrs.length > 0 ? 'created-pr' : dryRunNeedsCodex.length > 0 ? 'dry-run-needs-codex' : stateChanged ? 'recorded-skips' : 'nothing-new',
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
    model: 'gpt-5.4',
    codexTimeoutMs: 60_000,
    maxCommitsPerRun: 1,
  };
  fs.writeFileSync(cfgPath, `${JSON.stringify(cfg, null, 2)}\n`);

  return { remoteDir, workDir, cfgPath, mainUntilSha, startAfterSha, write };
}

function selfTest() {
  // 1. Unit tests for classifyCommitForSkip
  const sampleState = { entries: { abcdef1234567: { status: 'backported' } } };
  const sampleBackported = new Set(['111122223333']);
  assert.equal(
    classifyCommitForSkip({ sha: 'abcdef1234567', subject: 'fix: a', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported }).skip,
    true,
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
      subject: 'ci: tweak workflow and lockfile',
      changedFiles: ['.github/workflows/test.yml', '.github/sibling-sync.json', 'bun.lock'],
      state: sampleState,
      backportedShas: sampleBackported,
    }).reason,
    'protected-paths-only',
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

  // 3. Unit tests for extractBackportedShas & highestVersion
  const shas = extractBackportedShas('chore: backport\n\nBackported-from: 2a10e95f9010aeffd8ae7971d795ac963d6a2bfe\n(cherry picked from commit 97397c88)');
  assert.ok(shas.has('2a10e95f9010aeffd8ae7971d795ac963d6a2bfe'));
  assert.ok(shas.has('97397c88'));
  assert.equal(highestVersion(['8.54.3', '8.54.10', '8.55.0', 'invalid']), '8.55.0');

  assert.equal(resolveBackportModel({}, { BACKPORT_MODEL: '' }, { model: 'gpt-5.4' }), 'gpt-5.4');
  assert.equal(resolveBackportModel({ model: 'custom-model' }, { BACKPORT_MODEL: '' }, { model: 'gpt-5.4' }), 'custom-model');
  assert.equal(
    classifyCommitForSkip({
      sha: 'abc123def456',
      subject: 'ci: pipeline',
      changedFiles: ['package.json'],
      state: { entries: {} },
      backportedShas: new Set(),
      skipCommits: ['abc123def456'],
    }).reason,
    'configured-skip-commit',
  );
  assert.equal(
    classifyCommitForSkip({
      sha: 'deadbeef0001',
      subject: 'fix: retry me',
      fullMessage: 'fix: retry me\n\nBody',
      changedFiles: ['src/web.ts'],
      state: { entries: { deadbeef0001: { status: 'skipped' } } },
      backportedShas: new Set(),
      forceRetry: true,
      explicitCommit: true,
    }).skip,
    false,
  );
  const secretChildEnv = buildMinimalChildEnv();
  assert.equal(secretChildEnv.GH_TOKEN, undefined);
  assert.equal(secretChildEnv.OPENAI_API_KEY, undefined);

  // 4. Integration tests in temp git repo
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'v9-backport-selftest-'));
  try {
    // 4a. Clean cherry-pick + skips + protected path preservation + version bump
    const dirA = path.join(tmpRoot, 'case-a');
    fs.mkdirSync(dirA, { recursive: true });
    const fxA = createFixtureRepo(dirA);

    run('git', ['checkout', 'main'], { cwd: fxA.workDir });
    fxA.write('CHANGELOG.md', '## 9.0.3\n');
    run('git', ['add', 'CHANGELOG.md'], { cwd: fxA.workDir });
    run('git', ['commit', '-m', 'chore(release): 9.0.3'], { cwd: fxA.workDir });

    fxA.write('.github/workflows/test.yml', 'name: test-v9-updated\n');
    run('git', ['add', '.github/workflows/test.yml'], { cwd: fxA.workDir });
    run('git', ['commit', '-m', 'ci: update v9 workflow only'], { cwd: fxA.workDir });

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
    assert.equal(fs.readFileSync(path.join(fxA.workDir, '.github/workflows/test.yml'), 'utf8'), 'name: test-v8\n');
    assert.equal(fs.readFileSync(path.join(fxA.workDir, 'src/plugin.ts'), 'utf8'), 'export const mode = "fixed";\n');
    assert.equal(JSON.parse(fs.readFileSync(path.join(fxA.workDir, 'package.json'), 'utf8')).version, '8.54.4');
    assert.match(fs.readFileSync(path.join(fxA.workDir, 'ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift'), 'utf8'), /"8\.54\.4"/);
    assert.match(fs.readFileSync(path.join(fxA.workDir, 'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java'), 'utf8'), /"8\.54\.4"/);
    const savedStateA = JSON.parse(fs.readFileSync(path.join(fxA.workDir, '.github/v9-backport-state.json'), 'utf8'));
    assert.equal(savedStateA.lastReviewedMainSha, fixShaA);
    assert.equal(savedStateA.entries[fixShaA].method, 'cherry-pick');

    // 4b. Conflict + v9-marker fallback to mock Codex (verifying GH_TOKEN is stripped!)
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
        'if (!process.env.CODEX_API_KEY) { console.error("CODEX_API_KEY missing from codex env"); process.exit(2); }',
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
      openAiKey: 'test-openai-key',
    });
    assert.equal(resB.status, 'created-pr');
    assert.equal(resB.createdPrs[0].method, 'codex');
    assert.equal(fs.readFileSync(path.join(fxB.workDir, 'src/plugin.ts'), 'utf8'), 'export const mode = "v8-adapted";\n');
    assert.equal(fs.readFileSync(path.join(fxB.workDir, '.github/workflows/test.yml'), 'utf8'), 'name: test-v8\n');
    assert.equal(JSON.parse(fs.readFileSync(path.join(fxB.workDir, 'package.json'), 'utf8')).version, '8.54.4');
    const logB = run('git', ['log', '-1', '--format=%B'], { cwd: fxB.workDir });
    assert.match(logB, new RegExp(`Backported-from: ${fixShaB}`));
    assert.match(logB, /Backport-method: codex/);

    // 4c. mainUntil gate blocks cleanly when mainUntil is not yet merged into v8
    const dirC = path.join(tmpRoot, 'case-c');
    fs.mkdirSync(dirC, { recursive: true });
    const fxC = createFixtureRepo(dirC);
    run('git', ['checkout', 'main'], { cwd: fxC.workDir });
    fxC.write('src/plugin.ts', 'export const mode = "new";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxC.workDir });
    run('git', ['commit', '-m', 'fix: post-v9'], { cwd: fxC.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxC.workDir });
    const cfgC = JSON.parse(fs.readFileSync(fxC.cfgPath, 'utf8'));
    cfgC.mainUntil = run('git', ['rev-parse', 'HEAD'], { cwd: fxC.workDir }).trim();
    fs.writeFileSync(fxC.cfgPath, `${JSON.stringify(cfgC, null, 2)}\n`);
    const resC = runBackportV9ToV8({
      repoRoot: fxC.workDir,
      configPath: fxC.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(resC.status, 'waiting-for-main-until');

    // 4d. Clean cherry-pick introducing a v9-only marker is rejected and handed to Codex,
    // and Codex leaving the tree clean marks the commit skipped.
    const dirD = path.join(tmpRoot, 'case-d');
    fs.mkdirSync(dirD, { recursive: true });
    const fxD = createFixtureRepo(dirD);
    run('git', ['checkout', 'main'], { cwd: fxD.workDir });
    fxD.write('src/plugin.ts', 'export const emit = () => "updaterEvent";\n');
    run('git', ['add', 'src/plugin.ts'], { cwd: fxD.workDir });
    run('git', ['commit', '-m', 'feat!: v9-only updaterEvent change'], { cwd: fxD.workDir });
    const v9OnlySha = run('git', ['rev-parse', 'HEAD'], { cwd: fxD.workDir }).trim();
    run('git', ['push', 'origin', 'main'], { cwd: fxD.workDir });

    const noopCodexPath = path.join(tmpRoot, 'noop-codex.mjs');
    fs.writeFileSync(
      noopCodexPath,
      ['#!/usr/bin/env node', 'import fs from "node:fs";', 'const p = fs.readFileSync(0, "utf8");', 'if (!p.includes("Detected Capacitor 9-only markers")) { process.exit(4); }'].join('\n'),
      { mode: 0o755 },
    );
    const resD = runBackportV9ToV8({
      repoRoot: fxD.workDir,
      configPath: fxD.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: noopCodexPath,
      openAiKey: 'test-openai-key',
    });
    assert.equal(resD.status, 'recorded-skips');
    assert.equal(resD.createdPrs.length, 0);
    assert.equal(resD.skipped[0].sha, v9OnlySha);
    assert.equal(resD.skipped[0].reason, 'codex-not-applicable');

    // 4e. Untracked new file under ios/Sources/ containing updaterEvent is caught by staged diff,
    // and DRY_RUN=true on a conflicting commit does not require OPENAI_API_KEY or invoke Codex.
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
    fxE.write('ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift', 'let evt = "updaterEvent"\n');
    run('git', ['add', 'ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift'], { cwd: fxE.workDir });
    run('git', ['commit', '-m', 'feat: add new v9 swift file'], { cwd: fxE.workDir });
    run('git', ['push', 'origin', 'main'], { cwd: fxE.workDir });

    const resE = runBackportV9ToV8({
      repoRoot: fxE.workDir,
      configPath: fxE.cfgPath,
      dryRun: true,
      skipBuildChecks: true,
      openAiKey: '',
    });
    assert.equal(resE.status, 'dry-run-needs-codex');
    assert.equal(resE.dryRunNeedsCodex.length, 2);
    assert.match(resE.dryRunNeedsCodex[1].reason, /Detected Capacitor 9-only markers: ios\/Sources\/CapacitorUpdaterPlugin\/NewV9File\.swift/);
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
