#!/usr/bin/env node

import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const DEFAULT_CONFIG_PATH = '.github/sibling-sync.json';
const DEFAULT_MODEL = 'gpt-5.4';
const DEFAULT_MAX_DIFF_BYTES = 48_000;
const CODEX_TIMEOUT_MS = 360_000;
const VERIFY_TIMEOUT_MS = 180_000;

const REPO_PATTERN = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
const SHA_PATTERN = /^[0-9a-f]{7,40}$/i;

const EXCLUDED_DIR_PREFIXES = [
  '.github/',
  'example-app/',
  'example/',
  'docs/',
  'assets/',
  'dist/',
  'node_modules/',
  'ios/Pods/',
  'ios/.build/',
  'ios/DerivedData/',
  'android/build/',
  'android/.gradle/',
];

const EXCLUDED_DOC_BASENAME_RE =
  /(?:^|\/)(?:README|CHANGELOG|LICENSE|CONTRIBUTING|SECURITY|AGENTS|CLAUDE)(?:\.md)?$/i;

const LOCKFILE_RE =
  /(?:^|\/)(?:package-lock\.json|bun\.lockb?|yarn\.lock|pnpm-lock\.yaml|Podfile\.lock|Package\.resolved)$/;

const HOUSEKEEPING_SUBJECT_PATTERNS = [
  /^chore\(release\):/i,
  /^chore\(sync\):/i,
  /^chore: record sibling sync/i,
  /^docs\(readme\):/i,
];

const PROTECTED_PACKAGE_FIELDS = ['name', 'version', 'repository', 'homepage', 'bugs', 'scripts'];

function escapeRegExp(value) {
  return String(value).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function sliceUtf8ByBytes(buffer, maxBytes) {
  if (maxBytes <= 0) {
    return '';
  }
  if (buffer.length <= maxBytes) {
    return buffer.toString('utf8');
  }

  let end = maxBytes;
  // Walk back past UTF-8 continuation bytes (10xxxxxx) to the leading byte.
  while (end > 0 && (buffer[end] & 0xc0) === 0x80) {
    end -= 1;
  }

  // Verify the final character starting before `end` isn't truncated mid-sequence.
  if (end > 0) {
    let lead = end - 1;
    while (lead > 0 && (buffer[lead] & 0xc0) === 0x80) {
      lead -= 1;
    }
    const leadByte = buffer[lead];
    let charLen = 1;
    if ((leadByte & 0x80) === 0x00) charLen = 1;
    else if ((leadByte & 0xe0) === 0xc0) charLen = 2;
    else if ((leadByte & 0xf0) === 0xe0) charLen = 3;
    else if ((leadByte & 0xf8) === 0xf0) charLen = 4;

    if (lead + charLen > end) {
      end = lead;
    }
  }

  return buffer.subarray(0, end).toString('utf8');
}

/**
 * Returns true ONLY for real plugin source and native/build configuration files.
 * Excludes docs, workflows, example apps, build outputs, lockfiles, and package.json alone.
 */
export function isRelevantSourcePath(filePath) {
  if (typeof filePath !== 'string') {
    return false;
  }

  const normalized = filePath.replace(/\\/g, '/').replace(/^\.\//, '').trim();
  if (!normalized || normalized.startsWith('/') || normalized.includes('../')) {
    return false;
  }

  if (normalized === 'package.json') {
    return false;
  }

  for (const prefix of EXCLUDED_DIR_PREFIXES) {
    if (normalized.startsWith(prefix)) {
      return false;
    }
  }

  if (EXCLUDED_DOC_BASENAME_RE.test(normalized) || LOCKFILE_RE.test(normalized)) {
    return false;
  }

  if (
    normalized.startsWith('src/') ||
    normalized.startsWith('ios/') ||
    normalized.startsWith('android/')
  ) {
    return true;
  }

  if (normalized === 'Package.swift') {
    return true;
  }

  if (/^[^/]+\.podspec$/.test(normalized)) {
    return true;
  }

  if (/^rollup\.config\.[^/]+$/.test(normalized)) {
    return true;
  }

  if (/^tsconfig(?:\.[^/]+)?\.json$/.test(normalized)) {
    return true;
  }

  return false;
}

/**
 * Filters peer commits down to genuine backport candidates, preventing
 * A -> B -> A ping-pong loops, housekeeping churn, and non-source changes.
 */
export function filterCandidateCommits(commits, selfRepo) {
  if (!Array.isArray(commits)) {
    return [];
  }

  const pingPongRe =
    typeof selfRepo === 'string' && selfRepo.trim()
      ? new RegExp(`Sibling-Backport-Source:\\s*${escapeRegExp(selfRepo.trim())}@`, 'i')
      : null;

  return commits.filter((commit) => {
    if (!commit || typeof commit !== 'object') {
      return false;
    }

    const subject = typeof commit.subject === 'string' ? commit.subject.trim() : '';
    const body = typeof commit.body === 'string' ? commit.body : '';
    const files = Array.isArray(commit.files) ? commit.files : [];

    if (pingPongRe && (pingPongRe.test(subject) || pingPongRe.test(body))) {
      return false;
    }

    if (HOUSEKEEPING_SUBJECT_PATTERNS.some((pattern) => pattern.test(subject))) {
      return false;
    }

    return files.some((file) => isRelevantSourcePath(file));
  });
}

/**
 * Parses the final Codex sentinel line: PORTED:, NOT_APPLICABLE:, or NEEDS_MANUAL:.
 */
export function parseAgentOutcome(outputText) {
  if (typeof outputText !== 'string' || !outputText.trim()) {
    return { status: 'UNKNOWN', message: '' };
  }

  const lines = outputText
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);

  for (let i = lines.length - 1; i >= 0; i -= 1) {
    let candidate = lines[i].replace(/^(?:[-*+>]+\s*)+/, '').trim();

    if (
      (candidate.startsWith('**') && candidate.endsWith('**') && candidate.length > 4) ||
      (candidate.startsWith('`') && candidate.endsWith('`') && candidate.length > 2)
    ) {
      candidate = candidate.startsWith('**')
        ? candidate.slice(2, -2).trim()
        : candidate.slice(1, -1).trim();
    }

    const match = candidate.match(
      /^(?:\*{1,2}|`)?(PORTED|NOT_APPLICABLE|NEEDS_MANUAL)(?:\*{1,2}|`)?\s*:\s*(.*)$/,
    );
    if (match) {
      const status = match[1];
      const message = match[2]
        .replace(/^\*{1,2}\s*/, '')
        .replace(/\s*\*{1,2}$/, '')
        .trim();
      return { status, message };
    }
  }

  return {
    status: 'UNKNOWN',
    message: lines[lines.length - 1] || '',
  };
}

/**
 * Bounds a unified diff string by UTF-8 byte length while preserving clean
 * character and line boundaries.
 */
export function truncateDiff(diffText, maxBytes = DEFAULT_MAX_DIFF_BYTES) {
  if (typeof diffText !== 'string' || !diffText) {
    return '';
  }

  const limit =
    Number.isFinite(maxBytes) && maxBytes > 0 ? Math.floor(maxBytes) : DEFAULT_MAX_DIFF_BYTES;
  const buf = Buffer.from(diffText, 'utf8');
  if (buf.length <= limit) {
    return diffText;
  }

  const notice = `\n\n[... diff truncated at ${limit} bytes; inspect the full peer checkout at peerDir for remaining changes ...]\n`;
  const noticeBytes = Buffer.byteLength(notice, 'utf8');

  if (limit <= noticeBytes) {
    return sliceUtf8ByBytes(buf, limit);
  }

  const contentBudget = limit - noticeBytes;
  let sliced = sliceUtf8ByBytes(buf, contentBudget);
  const lastNewline = sliced.lastIndexOf('\n');
  if (lastNewline > Math.floor(sliced.length * 0.5)) {
    sliced = sliced.slice(0, lastNewline);
  }

  return `${sliced}${notice}`;
}

function formatScopeValue(value, fallback) {
  if (Array.isArray(value)) {
    const cleaned = value.map((item) => String(item).trim()).filter(Boolean);
    return cleaned.length > 0 ? cleaned.join(', ') : fallback;
  }
  if (typeof value === 'string' && value.trim()) {
    return value.trim();
  }
  return fallback;
}

/**
 * Builds a tight, direction-aware Codex backport prompt.
 */
export function buildBackportPrompt({ config, peer, candidateCommits, diffText, peerDir }) {
  const role = String(peer.role || config.role || 'subset').toLowerCase();
  const sharedScope = formatScopeValue(peer.sharedScope, 'shared plugin functionality');
  const outOfScope = formatScopeValue(peer.outOfScope, 'none specified');
  const boundedDiff = truncateDiff(diffText || '', DEFAULT_MAX_DIFF_BYTES);

  const commitLines = (candidateCommits || [])
    .map((commit) => {
      const shortSha = String(commit.sha || '').slice(0, 7);
      const relevantFiles = (commit.files || []).filter(isRelevantSourcePath);
      return `- ${shortSha} ${commit.subject || '(no subject)'} [${relevantFiles.join(', ')}]`;
    })
    .join('\n');

  let directionGuardrails;
  if (role === 'subset') {
    directionGuardrails = [
      '- Direction: THIS repository is a focused SUBSET plugin receiving changes from its broader PARENT plugin.',
      `- Port ONLY bug fixes, native iOS/Android crash/SDK/Capacitor 9 fixes, and improvements matching sharedScope: ${sharedScope}.`,
      `- NEVER import, add, or expose outOfScope parent-only APIs, providers, permissions, or native dependencies: ${outOfScope}.`,
      '- If all candidate changes belong strictly to outOfScope parent-only functionality, make NO edits and end with `NOT_APPLICABLE: <reason>`.',
    ].join('\n');
  } else if (role === 'parent') {
    directionGuardrails = [
      '- Direction: THIS repository is the broader PARENT plugin receiving changes from a focused SUBSET plugin.',
      `- Port bug fixes, native edge-case hardening, and compatible enhancements into the matching parent APIs within sharedScope: ${sharedScope}.`,
      `- NEVER remove, narrow, or break parent-only APIs, options, or providers (including areas outside the subset such as: ${outOfScope}).`,
      '- If the changes are already present in this parent repository or do not apply cleanly to the parent architecture, make NO edits and end with `NOT_APPLICABLE: <reason>` or `NEEDS_MANUAL: <reason>`.',
    ].join('\n');
  } else {
    directionGuardrails = [
      `- Direction: bidirectional sibling sync (${role}).`,
      `- Port bug fixes and compatible enhancements within sharedScope: ${sharedScope}.`,
      `- Avoid introducing outOfScope changes: ${outOfScope}.`,
    ].join('\n');
  }

  return [
    `You are performing an automated sibling Capacitor plugin backport into \`${config.selfRepo}\` (${config.selfPlugin || config.selfRepo}).`,
    `Source peer repository: \`${peer.peerRepo}\`${peer.peerPlugin ? ` (${peer.peerPlugin})` : ''}`,
    `Local read-only reference checkout of peer repository: \`${peerDir}\``,
    '',
    '## Scope & Direction Guardrails',
    directionGuardrails,
    '',
    '## Mandatory Preservation Rules',
    '- Preserve this repository\'s `package.json` `name` and `version` (NEVER rename the package or bump its version).',
    '- Preserve this repository\'s `.podspec` filename/target name, `Package.swift` target/package names, and Android package/namespace.',
    '- Do NOT edit `CHANGELOG.md`, README branding, `.github/` workflows/scripts, or `.github/sibling-sync.json`.',
    '- Keep edits minimal, focused, and idiomatic to this repository\'s existing TypeScript, Swift, and Java/Kotlin conventions.',
    '- Inspect full files in the local peer checkout at `' +
      peerDir +
      '` whenever the diff below is truncated or needs surrounding context.',
    '',
    '## Candidate Commits From Peer',
    commitLines || '(none)',
    '',
    '## Relevant Source Diff From Peer',
    '```diff',
    boundedDiff || '(diff unavailable; inspect commits directly in peerDir)',
    '```',
    '',
    '## Required Final Output Line',
    'After completing your analysis and any edits, end your final message with EXACTLY ONE sentinel line as the last line:',
    '- `PORTED: <concise summary of changes ported>`',
    '- `NOT_APPLICABLE: <concise reason no changes apply to this repository>`',
    '- `NEEDS_MANUAL: <concise reason human intervention is required>`',
  ].join('\n');
}

/**
 * Parses `git log --name-only --format=%x1e%H%x1f%s%x1f%b%x1d` output.
 */
export function parseGitLog(rawLog) {
  if (typeof rawLog !== 'string' || !rawLog.trim()) {
    return [];
  }

  return rawLog
    .split('\x1e')
    .map((entry) => entry.trim())
    .filter(Boolean)
    .map((entry) => {
      const [metaPart = '', filesPart = ''] = entry.split('\x1d');
      const [sha = '', subject = '', ...bodyParts] = metaPart.split('\x1f');
      const body = bodyParts.join('\x1f').trim();
      const files = filesPart
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean);
      return {
        sha: sha.trim(),
        subject: subject.trim(),
        body,
        files,
      };
    })
    .filter((commit) => Boolean(commit.sha));
}

/**
 * Validates `.github/sibling-sync.json` structure.
 */
export function validateConfig(config) {
  if (!config || typeof config !== 'object' || Array.isArray(config)) {
    throw new Error('sibling-sync.json must be a JSON object');
  }
  if (typeof config.selfRepo !== 'string' || !REPO_PATTERN.test(config.selfRepo)) {
    throw new Error(`Invalid or missing selfRepo in sibling-sync.json: ${config.selfRepo}`);
  }
  if (typeof config.selfPlugin !== 'string' || !config.selfPlugin.trim()) {
    throw new Error('Invalid or missing selfPlugin in sibling-sync.json');
  }
  if (!Array.isArray(config.peers)) {
    throw new Error('sibling-sync.json must include a peers array');
  }

  for (const [idx, peer] of config.peers.entries()) {
    if (!peer || typeof peer !== 'object') {
      throw new Error(`peers[${idx}] must be an object`);
    }
    if (typeof peer.peerRepo !== 'string' || !REPO_PATTERN.test(peer.peerRepo)) {
      throw new Error(`peers[${idx}].peerRepo is invalid: ${peer.peerRepo}`);
    }
    if (
      peer.lastReviewedPeerSha !== undefined &&
      peer.lastReviewedPeerSha !== null &&
      peer.lastReviewedPeerSha !== '' &&
      (typeof peer.lastReviewedPeerSha !== 'string' || !SHA_PATTERN.test(peer.lastReviewedPeerSha))
    ) {
      throw new Error(
        `peers[${idx}].lastReviewedPeerSha is invalid: ${peer.lastReviewedPeerSha}`,
      );
    }
  }

  return config;
}

/**
 * Restores protected identity/version fields in package.json if Codex touched them.
 * Returns the original text verbatim if no non-protected changes remain.
 */
export function sanitizeProtectedPackageJson(originalText, currentText) {
  try {
    const original = JSON.parse(originalText);
    const current = JSON.parse(currentText);

    for (const field of PROTECTED_PACKAGE_FIELDS) {
      if (Object.prototype.hasOwnProperty.call(original, field)) {
        current[field] = original[field];
      } else {
        delete current[field];
      }
    }

    if (JSON.stringify(current) === JSON.stringify(original)) {
      return originalText;
    }

    return `${JSON.stringify(current, null, 2)}\n`;
  } catch {
    return originalText;
  }
}

export function slugifyPeerRepo(peerRepo) {
  const repoName = String(peerRepo || 'peer').split('/').pop() || 'peer';
  return repoName
    .toLowerCase()
    .replace(/[^a-z0-9-]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 48);
}

export function redactSecrets(text, secrets) {
  let result = String(text ?? '');
  for (const secret of secrets || []) {
    if (typeof secret === 'string' && secret.length > 0) {
      result = result.split(secret).join('[REDACTED]');
    }
  }
  return result;
}

// --- Runtime helpers (not invoked on import) ---

function appendStepSummary(markdown) {
  const summaryPath = process.env.GITHUB_STEP_SUMMARY;
  if (!summaryPath) {
    return;
  }
  fs.appendFileSync(summaryPath, `${markdown}\n`, 'utf8');
}

function runCmd(cmd, args, options = {}) {
  const { secrets = [], allowFailure = false, ...spawnOpts } = options;
  const result = spawnSync(cmd, args, {
    encoding: 'utf8',
    maxBuffer: 25 * 1024 * 1024,
    ...spawnOpts,
  });

  const stdout = redactSecrets(result.stdout || '', secrets);
  const stderr = redactSecrets(result.stderr || '', secrets);
  const timedOut = result.error?.code === 'ETIMEDOUT';
  const ok = !result.error && result.status === 0;

  if (!ok && !allowFailure) {
    const detail = redactSecrets(
      [result.error?.message, stderr.trim(), stdout.trim()].filter(Boolean).join('\n'),
      secrets,
    );
    throw new Error(`Command failed (${cmd} ${redactSecrets(args.join(' '), secrets)}): ${detail}`);
  }

  return {
    ok,
    status: result.status,
    signal: result.signal,
    timedOut,
    stdout,
    stderr,
    error: result.error ? redactSecrets(result.error.message, secrets) : null,
  };
}

function getModifiedPaths() {
  const res = runCmd('git', ['status', '--porcelain', '-z']);
  if (!res.stdout) {
    return [];
  }
  const tokens = res.stdout.split('\0').filter(Boolean);
  const paths = [];
  for (let i = 0; i < tokens.length; i += 1) {
    const entry = tokens[i];
    const status = entry.slice(0, 2);
    const filePath = entry.slice(3);
    if (filePath) {
      paths.push(filePath);
    }
    // Renames/copies emit an extra NUL-terminated path entry.
    if (status.includes('R') || status.includes('C')) {
      i += 1;
    }
  }
  return paths;
}

function revertPath(filePath) {
  const tracked = runCmd('git', ['ls-files', '--error-unmatch', '--', filePath], {
    allowFailure: true,
  });
  if (tracked.ok) {
    runCmd('git', ['checkout', 'HEAD', '--', filePath], { allowFailure: true });
  } else {
    fs.rmSync(filePath, { recursive: true, force: true });
  }
}

function revertDisallowedEdits(originalPkgText) {
  const modified = getModifiedPaths();
  for (const filePath of modified) {
    const normalized = filePath.replace(/\\/g, '/');
    if (
      normalized === 'CHANGELOG.md' ||
      normalized === '.github/sibling-sync.json' ||
      normalized.startsWith('.github/workflows/') ||
      normalized.startsWith('.github/scripts/')
    ) {
      console.log(`Reverting disallowed edit to ${normalized}`);
      revertPath(filePath);
      continue;
    }

    if (normalized === 'package.json' && originalPkgText !== null && fs.existsSync('package.json')) {
      const currentPkgText = fs.readFileSync('package.json', 'utf8');
      const sanitized = sanitizeProtectedPackageJson(originalPkgText, currentPkgText);
      if (sanitized === originalPkgText) {
        console.log('Reverting protected-only edits to package.json');
        revertPath('package.json');
      } else if (sanitized !== currentPkgText) {
        console.log('Restored protected fields (name/version/metadata) in package.json');
        fs.writeFileSync('package.json', sanitized, 'utf8');
      }
    }
  }
}

function ensureGitIdentity() {
  const name = runCmd('git', ['config', 'user.name'], { allowFailure: true });
  if (!name.ok || !name.stdout.trim()) {
    runCmd('git', ['config', '--local', 'user.name', 'github-actions[bot]']);
  }
  const email = runCmd('git', ['config', 'user.email'], { allowFailure: true });
  if (!email.ok || !email.stdout.trim()) {
    runCmd('git', [
      'config',
      '--local',
      'user.email',
      'github-actions[bot]@users.noreply.github.com',
    ]);
  }
}

function ensureLabels(ghRepo, secrets) {
  const labels = [
    ['sibling-backport', '1d76db', 'Automated sibling plugin backport'],
    ['automated', '0e8a16', 'Fully automated workflow-managed change'],
    ['needs-attention', 'b60205', 'Needs human follow-up'],
  ];

  for (const [name, color, description] of labels) {
    runCmd(
      'gh',
      [
        'label',
        'create',
        name,
        '--repo',
        ghRepo,
        '--color',
        color,
        '--description',
        description,
        '--force',
      ],
      { allowFailure: true, secrets },
    );
  }
}

function repoHasIssuesEnabled(ghRepo, secrets) {
  const res = runCmd('gh', ['api', `repos/${ghRepo}`, '--jq', '.has_issues'], {
    allowFailure: true,
    secrets,
  });
  return res.ok && res.stdout.trim() === 'true';
}

function upsertNeedsAttentionIssue({ ghRepo, peerRepo, peerHeadSha, title, body, secrets }) {
  if (!repoHasIssuesEnabled(ghRepo, secrets)) {
    appendStepSummary(`### ${title}\n\n${body}`);
    return { opened: false, url: null, fallbackToSummary: true };
  }

  const listRes = runCmd(
    'gh',
    [
      'issue',
      'list',
      '--repo',
      ghRepo,
      '--state',
      'open',
      '--label',
      'sibling-backport',
      '--limit',
      '50',
      '--json',
      'number,title,url,body,comments',
    ],
    { allowFailure: true, secrets },
  );

  let existing = null;
  if (listRes.ok && listRes.stdout.trim()) {
    try {
      const issues = JSON.parse(listRes.stdout);
      existing = issues.find(
        (issue) =>
          issue.title === title ||
          (typeof issue.body === 'string' && issue.body.includes(`Peer: \`${peerRepo}\``)),
      );
    } catch {
      existing = null;
    }
  }

  if (existing) {
    const alreadyRecorded =
      (typeof existing.body === 'string' && existing.body.includes(peerHeadSha)) ||
      (Array.isArray(existing.comments) &&
        existing.comments.some((c) => typeof c?.body === 'string' && c.body.includes(peerHeadSha)));
    if (alreadyRecorded) {
      return { opened: false, url: existing.url, duplicate: true };
    }
    const commentRes = runCmd(
      'gh',
      ['issue', 'comment', String(existing.number), '--repo', ghRepo, '--body', body],
      { allowFailure: true, secrets },
    );
    if (commentRes.ok) {
      return { opened: true, url: existing.url, updated: true };
    }
  } else {
    const createRes = runCmd(
      'gh',
      [
        'issue',
        'create',
        '--repo',
        ghRepo,
        '--title',
        title,
        '--body',
        body,
        '--label',
        'sibling-backport',
        '--label',
        'needs-attention',
      ],
      { allowFailure: true, secrets },
    );
    if (createRes.ok) {
      return { opened: true, url: createRes.stdout.trim() };
    }
  }

  appendStepSummary(`### ${title}\n\n${body}`);
  return { opened: false, url: null, fallbackToSummary: true };
}

function findDuplicateOpenPr(ghRepo, peerHeadSha, branchName, secrets) {
  const res = runCmd(
    'gh',
    [
      'pr',
      'list',
      '--repo',
      ghRepo,
      '--state',
      'open',
      '--label',
      'sibling-backport',
      '--limit',
      '100',
      '--json',
      'number,url,body,headRefName',
    ],
    { allowFailure: true, secrets },
  );

  if (!res.ok || !res.stdout.trim()) {
    return null;
  }

  try {
    const prs = JSON.parse(res.stdout);
    const shaLower = peerHeadSha.toLowerCase();
    return (
      prs.find((pr) => {
        const bodyLower = String(pr.body || '').toLowerCase();
        return bodyLower.includes(shaLower) || pr.headRefName === branchName;
      }) || null
    );
  } catch {
    return null;
  }
}

export function buildGitAuthArgs(ghPat) {
  if (!ghPat) {
    return { args: [], extraSecrets: [] };
  }
  const basic = Buffer.from(`x-access-token:${ghPat}`, 'utf8').toString('base64');
  return {
    args: ['-c', `http.https://github.com/.extraheader=AUTHORIZATION: basic ${basic}`],
    extraSecrets: [basic],
  };
}

export function scrubRepoGitCredentials(repoDir, secrets = []) {
  runCmd('git', ['-C', repoDir, 'config', '--unset-all', 'http.https://github.com/.extraheader'], {
    allowFailure: true,
    secrets,
  });
  runCmd('git', ['-C', repoDir, 'config', '--unset-all', 'http.extraheader'], {
    allowFailure: true,
    secrets,
  });
  const urlRes = runCmd('git', ['-C', repoDir, 'config', '--get', 'remote.origin.url'], {
    allowFailure: true,
    secrets,
  });
  if (urlRes.ok && urlRes.stdout.trim()) {
    const cleaned = urlRes.stdout.trim().replace(/^(https?:\/\/)[^@\s/]+@/i, '$1');
    if (cleaned !== urlRes.stdout.trim()) {
      runCmd('git', ['-C', repoDir, 'remote', 'set-url', 'origin', cleaned], {
        allowFailure: true,
        secrets,
      });
    }
  }
}

export function buildCursorCommitMessage(peerRepo, peerHeadSha, { skipCi }) {
  const shortSha = peerHeadSha.slice(0, 7);
  const subject = skipCi
    ? `chore(sync): mark ${peerRepo}@${shortSha} reviewed (not applicable) [skip ci]`
    : `chore(sync): mark ${peerRepo}@${shortSha} reviewed (not applicable)`;
  return [subject, '', `Sibling-Backport-Source: ${peerRepo}@${peerHeadSha}`].join('\n');
}

function collectPeerCommits(peerDir, peer, peerBranch, gitAuthArgs, secrets) {
  const lastSha = typeof peer.lastReviewedPeerSha === 'string' ? peer.lastReviewedPeerSha.trim() : '';
  let rangeBase = null;

  if (lastSha && SHA_PATTERN.test(lastSha)) {
    let hasCommit = runCmd('git', ['-C', peerDir, 'cat-file', '-e', `${lastSha}^{commit}`], {
      allowFailure: true,
      secrets,
    }).ok;

    if (!hasCommit) {
      runCmd('git', [...gitAuthArgs, '-C', peerDir, 'fetch', '--deepen=200', 'origin', peerBranch], {
        allowFailure: true,
        secrets,
      });
      hasCommit = runCmd('git', ['-C', peerDir, 'cat-file', '-e', `${lastSha}^{commit}`], {
        allowFailure: true,
        secrets,
      }).ok;
    }

    if (!hasCommit) {
      runCmd('git', [...gitAuthArgs, '-C', peerDir, 'fetch', '--unshallow', 'origin', peerBranch], {
        allowFailure: true,
        secrets,
      });
      hasCommit = runCmd('git', ['-C', peerDir, 'cat-file', '-e', `${lastSha}^{commit}`], {
        allowFailure: true,
        secrets,
      }).ok;
    }

    if (hasCommit) {
      const isAncestor = runCmd(
        'git',
        ['-C', peerDir, 'merge-base', '--is-ancestor', lastSha, 'HEAD'],
        { allowFailure: true, secrets },
      ).ok;
      if (isAncestor) {
        rangeBase = lastSha;
      }
    }
  }

  const logArgs = ['-C', peerDir, 'log', '--reverse', '--name-only', '--format=%x1e%H%x1f%s%x1f%b%x1d'];
  let mode = 'range';

  if (rangeBase) {
    logArgs.push(`${rangeBase}..HEAD`);
  } else if (typeof peer.recordedAt === 'string' && !Number.isNaN(Date.parse(peer.recordedAt))) {
    mode = 'since-recordedAt';
    logArgs.push(`--since=${peer.recordedAt}`, '-n', '30');
  } else {
    mode = 'recent-fallback';
    logArgs.push('-n', '20');
  }

  const logRes = runCmd('git', logArgs, { secrets });
  return {
    commits: parseGitLog(logRes.stdout),
    rangeBase,
    mode,
  };
}

export function collectRelevantDiff(peerDir, _rangeBase, _peerHeadSha, candidateCommits, secrets = []) {
  // Always construct the diff strictly from filtered candidate commits so excluded
  // backport commits touching the same files never leak back into the prompt.
  const ordered = [...candidateCommits].reverse();
  const chunks = [];

  for (const commit of ordered) {
    if (!commit?.sha) {
      continue;
    }
    const commitFiles = [...new Set((commit.files || []).filter(isRelevantSourcePath))];
    if (commitFiles.length === 0) {
      continue;
    }
    const showRes = runCmd(
      'git',
      [
        '-C',
        peerDir,
        'show',
        '--patch',
        '--no-color',
        '--format==== Commit %H: %s ===',
        commit.sha,
        '--',
        ...commitFiles,
      ],
      { allowFailure: true, secrets },
    );
    if (showRes.ok && showRes.stdout.trim()) {
      chunks.push(showRes.stdout.trimEnd());
    }
  }

  return chunks.join('\n\n');
}

export function buildCodexEnv(baseEnv, openaiApiKey, bunBinDir) {
  const codexEnv = { ...baseEnv };
  delete codexEnv.GH_PAT;
  delete codexEnv.GH_TOKEN;
  delete codexEnv.GITHUB_TOKEN;
  codexEnv.CODEX_API_KEY = openaiApiKey;
  codexEnv.OPENAI_API_KEY = openaiApiKey;
  codexEnv.PATH = `${bunBinDir}${path.delimiter}${baseEnv.PATH || ''}`;
  return codexEnv;
}

export function buildCodexExecArgs({ model, peerDir, outFile, prompt }) {
  return [
    'exec',
    '--sandbox',
    'workspace-write',
    '--model',
    model,
    '--add-dir',
    peerDir,
    '--output-last-message',
    outFile,
    prompt,
  ];
}

function resolveCodexBinary() {
  const bunBinDir = process.env.BUN_INSTALL
    ? path.join(process.env.BUN_INSTALL, 'bin')
    : path.join(os.homedir(), '.bun', 'bin');
  const candidate = path.join(bunBinDir, 'codex');
  if (fs.existsSync(candidate)) {
    return { bin: candidate, bunBinDir };
  }
  return { bin: 'codex', bunBinDir };
}

function tailLines(text, maxLines = 40) {
  const lines = String(text || '')
    .trim()
    .split(/\r?\n/)
    .filter(Boolean);
  if (lines.length <= maxLines) {
    return lines.join('\n');
  }
  return lines.slice(-maxLines).join('\n');
}

export function buildVerificationEnv(baseEnv) {
  const cleanEnv = {};
  for (const [key, value] of Object.entries(baseEnv || {})) {
    if (/(?:TOKEN|SECRET|API_KEY|PASSWORD|AUTH|CREDENTIAL)/i.test(key) || /(?:^|_)PAT(?:$|_)/i.test(key)) {
      continue;
    }
    cleanEnv[key] = value;
  }
  return cleanEnv;
}

export function shouldOpenAsDraft({ needsAttention, verification }) {
  return Boolean(needsAttention || !verification?.fullNativeVerified);
}

function runLocalVerification(packageJsonModifiedByAgent, secrets) {
  const results = [];
  const verifyEnv = buildVerificationEnv(process.env);
  let pkgScripts = {};
  try {
    if (fs.existsSync('package.json')) {
      const pkg = JSON.parse(fs.readFileSync('package.json', 'utf8'));
      pkgScripts = pkg.scripts || {};
    }
  } catch {
    pkgScripts = {};
  }

  let installRes = runCmd('bun', ['install', '--frozen-lockfile'], {
    allowFailure: true,
    timeout: VERIFY_TIMEOUT_MS,
    env: verifyEnv,
    secrets,
  });
  if (!installRes.ok) {
    installRes = runCmd('bun', ['install'], {
      allowFailure: true,
      timeout: VERIFY_TIMEOUT_MS,
      env: verifyEnv,
      secrets,
    });
  }
  results.push({
    name: 'bun install',
    status: installRes.ok ? 'passed' : 'failed',
    output: installRes.ok ? '' : tailLines(`${installRes.stderr}\n${installRes.stdout}`),
  });

  if (!packageJsonModifiedByAgent) {
    for (const filePath of getModifiedPaths()) {
      if (LOCKFILE_RE.test(filePath.replace(/\\/g, '/'))) {
        revertPath(filePath);
      }
    }
  }

  const isMac = process.platform === 'darwin';
  let fullNativeVerified = false;

  if (isMac && pkgScripts.fmt) {
    const fmtRes = runCmd('bun', ['run', 'fmt'], {
      allowFailure: true,
      timeout: VERIFY_TIMEOUT_MS,
      env: verifyEnv,
      secrets,
    });
    results.push({
      name: 'bun run fmt',
      status: fmtRes.ok ? 'passed' : 'failed',
      output: fmtRes.ok ? '' : tailLines(`${fmtRes.stderr}\n${fmtRes.stdout}`),
    });
  } else {
    if (pkgScripts.prettier) {
      const prettierRes = runCmd('bun', ['run', 'prettier', '--', '--write'], {
        allowFailure: true,
        timeout: VERIFY_TIMEOUT_MS,
        env: verifyEnv,
        secrets,
      });
      results.push({
        name: 'bun run prettier -- --write',
        status: prettierRes.ok ? 'passed' : 'failed',
        output: prettierRes.ok ? '' : tailLines(`${prettierRes.stderr}\n${prettierRes.stdout}`),
      });
    }
    if (pkgScripts.eslint) {
      const eslintFixRes = runCmd('bun', ['run', 'eslint', '--', '--fix'], {
        allowFailure: true,
        timeout: VERIFY_TIMEOUT_MS,
        env: verifyEnv,
        secrets,
      });
      results.push({
        name: 'bun run eslint -- --fix',
        status: eslintFixRes.ok ? 'passed' : 'failed',
        output: eslintFixRes.ok ? '' : tailLines(`${eslintFixRes.stderr}\n${eslintFixRes.stdout}`),
      });
    }
  }

  if (isMac && pkgScripts.verify) {
    const verifyRes = runCmd('bun', ['run', 'verify'], {
      allowFailure: true,
      timeout: VERIFY_TIMEOUT_MS,
      env: verifyEnv,
      secrets,
    });
    fullNativeVerified = verifyRes.ok;
    results.push({
      name: 'bun run verify',
      status: verifyRes.ok ? 'passed' : 'failed',
      output: verifyRes.ok ? '' : tailLines(`${verifyRes.stderr}\n${verifyRes.stdout}`),
    });
  } else {
    const webVerifyScript = pkgScripts['verify:web'] ? 'verify:web' : pkgScripts.build ? 'build' : null;
    if (webVerifyScript) {
      const buildRes = runCmd('bun', ['run', webVerifyScript], {
        allowFailure: true,
        timeout: VERIFY_TIMEOUT_MS,
        env: verifyEnv,
        secrets,
      });
      results.push({
        name: `bun run ${webVerifyScript}`,
        status: buildRes.ok ? 'passed' : 'failed',
        output: buildRes.ok ? '' : tailLines(`${buildRes.stderr}\n${buildRes.stdout}`),
      });
    } else {
      results.push({ name: 'bun run build', status: 'skipped', output: 'No build script in package.json' });
    }
  }

  if (pkgScripts.eslint) {
    const lintRes = runCmd('bun', ['run', 'eslint'], {
      allowFailure: true,
      timeout: VERIFY_TIMEOUT_MS,
      env: verifyEnv,
      secrets,
    });
    results.push({
      name: 'bun run eslint',
      status: lintRes.ok ? 'passed' : 'failed',
      output: lintRes.ok ? '' : tailLines(`${lintRes.stderr}\n${lintRes.stdout}`),
    });
  } else {
    results.push({ name: 'bun run eslint', status: 'skipped', output: 'No eslint script in package.json' });
  }

  const passed = results.every((step) => step.status !== 'failed');
  return { passed, fullNativeVerified, results };
}

function resetWorkingTree(baseRef, baseSha, secrets) {
  runCmd('git', ['checkout', '--force', baseRef === 'HEAD' ? baseSha : baseRef], {
    allowFailure: true,
    secrets,
  });
  runCmd('git', ['reset', '--hard', baseSha], { allowFailure: true, secrets });
  runCmd('git', ['clean', '-fd'], { allowFailure: true, secrets });
}

function formatCommitMarkdownList(commits, peerRepo) {
  return commits
    .map((commit) => {
      const shortSha = commit.sha.slice(0, 7);
      const relevant = commit.files.filter(isRelevantSourcePath).join(', ');
      return `- [\`${shortSha}\`](https://github.com/${peerRepo}/commit/${commit.sha}) ${commit.subject} (\`${relevant}\`)`;
    })
    .join('\n');
}

export function buildPrBody({ peer, peerHeadSha, candidateCommits, outcome, verification, codexRes }) {
  const shortSha = peerHeadSha.slice(0, 7);
  const statusEmoji = {
    passed: '✅',
    failed: '❌',
    skipped: '⏭️',
  };

  const verifyLines = verification.results
    .map((item) => `- ${statusEmoji[item.status] || 'ℹ️'} \`${item.name}\`: **${item.status}**`)
    .join('\n');

  const failureDetails = verification.results
    .filter((item) => item.status === 'failed' && item.output)
    .map((item) => `<details>\n<summary>${item.name} output</summary>\n\n\`\`\`\n${item.output}\n\`\`\`\n</details>`)
    .join('\n\n');

  const codexNotice = codexRes && !codexRes.ok
    ? `> ⚠️ Codex exited with status ${codexRes.status ?? 'unknown'}${codexRes.timedOut ? ' (timed out)' : ''}; this PR is opened as a draft for manual review.`
    : '';

  const isCursorOnly = outcome.status === 'NOT_APPLICABLE';
  const whatLine = isCursorOnly
    ? `Record [${peer.peerRepo}@${shortSha}](https://github.com/${peer.peerRepo}/commit/${peerHeadSha}) as reviewed (\`NOT_APPLICABLE\`) in \`.github/sibling-sync.json\` with no plugin source changes.`
    : `Backport applicable shared-scope fixes/improvements from [${peer.peerRepo}@${shortSha}](https://github.com/${peer.peerRepo}/commit/${peerHeadSha}) and advance \`.github/sibling-sync.json\`.`;

  const whyLine = isCursorOnly
    ? `Codex verified that the candidate peer commits do not apply to this repository's shared scope (${outcome.message || 'no applicable changes'}). Persisting the cursor prevents repeated daily AI runs on the same commits.`
    : `Keep shared native/TypeScript behavior aligned with sibling plugin \`${peer.peerPlugin || peer.peerRepo}\` while respecting this plugin's scope boundaries.`;

  const howLines = [
    `- **Outcome:** \`${outcome.status}\``,
    `- **Summary:** ${outcome.message || 'No summary message provided.'}`,
    `- Updated \`.github/sibling-sync.json\` \`lastReviewedPeerSha\` to \`${peerHeadSha}\`.`,
  ];

  const notTestedLines = isCursorOnly
    ? [
        '- Native iOS (`xcodebuild`), Android (`./gradlew`), and device runtime tests were not run because only `.github/sibling-sync.json` changed.',
      ]
    : [
        '- Native iOS (`xcodebuild` / `verify:ios`), native Android (`./gradlew` / `verify:android`), and on-device runtime tests do not run inside the `ubuntu-latest` sync job; they are exercised by this PR\'s CI workflows and reviewer checks.',
      ];

  const lines = [
    `## Sibling Backport from [${peer.peerRepo}](https://github.com/${peer.peerRepo})`,
    '',
    `Sibling-Backport-Source: ${peer.peerRepo}@${peerHeadSha}`,
    '',
    '## What',
    whatLine,
    '',
    '## Why',
    whyLine,
    '',
    '## How',
    ...howLines,
  ];

  if (codexNotice) {
    lines.push('', codexNotice);
  }

  lines.push(
    '',
    '### Candidate Peer Commits',
    formatCommitMarkdownList(candidateCommits, peer.peerRepo),
    '',
    '## Testing',
    verifyLines || '- ⏭️ No local JS/TS build or lint checks needed for cursor-only update.',
    '',
    '## Not Tested',
    ...notTestedLines,
  );

  if (failureDetails) {
    lines.push('', failureDetails);
  }

  lines.push(
    '',
    '---',
    '_Generated by `Sibling Backport Sync`. Auto-merge is intentionally disabled — please review before merging._',
  );

  return lines.join('\n');
}

export async function main() {
  const configPath = process.env.SIBLING_SYNC_CONFIG || DEFAULT_CONFIG_PATH;
  if (!fs.existsSync(configPath)) {
    throw new Error(`Configuration file not found: ${configPath}`);
  }

  const rawConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
  const config = validateConfig(rawConfig);

  const ghRepo = (process.env.GITHUB_REPOSITORY || config.selfRepo).trim();
  const ghPat = (process.env.GH_PAT || process.env.GH_TOKEN || '').trim();
  const openaiApiKey = (process.env.OPENAI_API_KEY || '').trim();
  const dryRun = String(process.env.DRY_RUN || 'false').toLowerCase() === 'true';
  const peerFilter = (process.env.PEER_FILTER || '').trim().toLowerCase();
  const model = (process.env.BACKPORT_MODEL || DEFAULT_MODEL).trim() || DEFAULT_MODEL;
  const { args: gitAuthArgs, extraSecrets } = buildGitAuthArgs(ghPat);
  const secrets = [ghPat, openaiApiKey, ...extraSecrets].filter(Boolean);

  ensureGitIdentity();
  scrubRepoGitCredentials(process.cwd(), secrets);

  const baseRef = runCmd('git', ['rev-parse', '--abbrev-ref', 'HEAD'], { secrets }).stdout.trim();
  let baseSha = runCmd('git', ['rev-parse', 'HEAD'], { secrets }).stdout.trim();
  const prBaseBranch = baseRef && baseRef !== 'HEAD' ? baseRef : 'main';

  const selectedPeers = config.peers.filter((peer) => {
    if (!peerFilter) {
      return true;
    }
    const full = peer.peerRepo.toLowerCase();
    const shortName = full.split('/').pop() || full;
    return full === peerFilter || shortName === peerFilter;
  });

  if (selectedPeers.length === 0) {
    const msg = peerFilter
      ? `No configured peers matched PEER_FILTER=\`${peerFilter}\`.`
      : 'No peers configured in `.github/sibling-sync.json`.';
    console.log(msg);
    appendStepSummary(`## Sibling Backport Sync\n\n${msg}`);
    return;
  }

  appendStepSummary(`## Sibling Backport Sync (\`${ghRepo}\`)\n`);

  let codexInstalled = false;
  const tmpBase = process.env.RUNNER_TEMP || os.tmpdir();

  for (const peer of selectedPeers) {
    const peerBranch = (peer.peerBranch || 'main').trim();
    const runTmpDir = fs.mkdtempSync(path.join(tmpBase, 'sibling-backport-'));
    const peerDir = path.join(runTmpDir, 'peer');
    const outFile = path.join(runTmpDir, 'codex-last-message.txt');

    try {
      console.log(`\n=== Checking peer ${peer.peerRepo} (${peerBranch}) ===`);

      const cloneUrl = `https://github.com/${peer.peerRepo}.git`;

      runCmd(
        'git',
        [...gitAuthArgs, 'clone', '--depth', '50', '--branch', peerBranch, '--single-branch', cloneUrl, peerDir],
        { secrets },
      );

      const peerHeadSha = runCmd('git', ['-C', peerDir, 'rev-parse', 'HEAD'], {
        secrets,
      }).stdout.trim();
      const shortSha = peerHeadSha.slice(0, 7);

      if (
        peer.lastReviewedPeerSha &&
        peerHeadSha.toLowerCase() === peer.lastReviewedPeerSha.trim().toLowerCase()
      ) {
        console.log(`${peer.peerRepo} is already up to date at ${shortSha} (0 AI tokens).`);
        appendStepSummary(`- **${peer.peerRepo}**: Up to date at \`${shortSha}\` (0 AI tokens).`);
        continue;
      }

      const { commits, rangeBase, mode } = collectPeerCommits(peerDir, peer, peerBranch, gitAuthArgs, secrets);
      const candidateCommits = filterCandidateCommits(commits, config.selfRepo);

      if (candidateCommits.length === 0) {
        console.log(
          `${peer.peerRepo}@${shortSha}: 0 relevant source commits (${commits.length} total scanned via ${mode}, 0 AI tokens).`,
        );
        appendStepSummary(
          `- **${peer.peerRepo}** (\`${shortSha}\`): 0 relevant source commits (${commits.length} total scanned; 0 AI tokens).`,
        );
        continue;
      }

      const peerSlug = slugifyPeerRepo(peer.peerRepo);
      const branchName = `sync/backport-${peerSlug}-${shortSha}`;

      const duplicatePr = findDuplicateOpenPr(ghRepo, peerHeadSha, branchName, secrets);
      if (duplicatePr) {
        console.log(
          `Skipping ${peer.peerRepo}@${shortSha}: open PR #${duplicatePr.number} already exists (${duplicatePr.url}).`,
        );
        appendStepSummary(
          `- **${peer.peerRepo}** (\`${shortSha}\`): Open backport PR already exists ([#${duplicatePr.number}](${duplicatePr.url})).`,
        );
        continue;
      }

      if (dryRun) {
        console.log(
          `[DRY RUN] ${peer.peerRepo}@${shortSha}: ${candidateCommits.length} candidate commit(s).`,
        );
        appendStepSummary(
          [
            `### [DRY RUN] ${peer.peerRepo} (\`${shortSha}\`)`,
            `Found **${candidateCommits.length}** candidate commit(s):`,
            formatCommitMarkdownList(candidateCommits, peer.peerRepo),
          ].join('\n'),
        );
        continue;
      }

      ensureLabels(ghRepo, secrets);

      if (!openaiApiKey) {
        const issueTitle = `Sibling backport needed from ${peer.peerRepo} (OPENAI_API_TOKEN missing)`;
        const issueBody = [
          `Peer: \`${peer.peerRepo}\``,
          `Peer HEAD: \`${peerHeadSha}\``,
          '',
          '`OPENAI_API_TOKEN` is not configured in this repository/organization, so automated AI backporting could not run.',
          '',
          '### Candidate Commits',
          formatCommitMarkdownList(candidateCommits, peer.peerRepo),
        ].join('\n');

        const issueResult = upsertNeedsAttentionIssue({
          ghRepo,
          peerRepo: peer.peerRepo,
          peerHeadSha,
          title: issueTitle,
          body: issueBody,
          secrets,
        });
        console.log(
          `OPENAI_API_KEY missing for ${peer.peerRepo}@${shortSha}; issue=${issueResult.url || 'summary fallback'}.`,
        );
        continue;
      }

      const diffText = collectRelevantDiff(peerDir, rangeBase, peerHeadSha, candidateCommits, secrets);
      const prompt = buildBackportPrompt({
        config,
        peer,
        candidateCommits,
        diffText,
        peerDir,
      });

      if (!codexInstalled) {
        console.log('Installing @openai/codex via bun...');
        runCmd('bun', ['add', '-g', '@openai/codex'], {
          env: buildVerificationEnv(process.env),
          secrets,
        });
        codexInstalled = true;
      }

      const originalPkgText = fs.existsSync('package.json')
        ? fs.readFileSync('package.json', 'utf8')
        : null;

      // Scrub any persisted Git credentials from both checkouts before invoking Codex.
      scrubRepoGitCredentials(peerDir, secrets);
      scrubRepoGitCredentials(process.cwd(), secrets);

      const { bin: codexBin, bunBinDir } = resolveCodexBinary();
      const codexEnv = buildCodexEnv(process.env, openaiApiKey, bunBinDir);

      console.log(`Running Codex (${model}) for ${peer.peerRepo}@${shortSha}...`);
      const codexRes = runCmd(
        codexBin,
        buildCodexExecArgs({ model, peerDir, outFile, prompt }),
        {
          allowFailure: true,
          timeout: CODEX_TIMEOUT_MS,
          env: codexEnv,
          secrets,
        },
      );

      const lastMessage = fs.existsSync(outFile)
        ? fs.readFileSync(outFile, 'utf8')
        : codexRes.stdout;
      const outcome = parseAgentOutcome(lastMessage);

      revertDisallowedEdits(originalPkgText);

      const modifiedAfterAgent = getModifiedPaths();
      const hasRelevantSourceChanges = modifiedAfterAgent.some((filePath) =>
        isRelevantSourcePath(filePath),
      );
      const pkgModifiedByAgent = modifiedAfterAgent.some(
        (filePath) => filePath.replace(/\\/g, '/') === 'package.json',
      );

      if (outcome.status === 'NOT_APPLICABLE' && !hasRelevantSourceChanges) {
        console.log(`${peer.peerRepo}@${shortSha}: NOT_APPLICABLE — ${outcome.message}`);
        // Persist reviewed peer SHA so subsequent scheduled runs do not re-spend AI tokens on the same commits.
        resetWorkingTree(baseRef, baseSha, secrets);
        const updatedCursorConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
        const cursorPeerEntry = updatedCursorConfig.peers.find(
          (entry) => entry.peerRepo.toLowerCase() === peer.peerRepo.toLowerCase(),
        );
        if (cursorPeerEntry) {
          cursorPeerEntry.lastReviewedPeerSha = peerHeadSha;
          cursorPeerEntry.recordedAt = new Date().toISOString();
          fs.writeFileSync(configPath, `${JSON.stringify(updatedCursorConfig, null, 2)}\n`, 'utf8');
        }

        const pushRemote = `https://github.com/${ghRepo}.git`;
        const cursorCommitMsg = buildCursorCommitMessage(peer.peerRepo, peerHeadSha, {
          skipCi: true,
        });

        runCmd('git', ['add', configPath], { secrets });
        runCmd('git', ['commit', '-m', cursorCommitMsg], { secrets });

        const directPush = runCmd(
          'git',
          [...gitAuthArgs, 'push', pushRemote, `HEAD:refs/heads/${prBaseBranch}`],
          {
            allowFailure: true,
            secrets,
          },
        );

        if (directPush.ok) {
          baseSha = runCmd('git', ['rev-parse', 'HEAD'], { secrets }).stdout.trim();
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): \`NOT_APPLICABLE\` — cursor persisted to \`${prBaseBranch}\` (${outcome.message || 'No applicable changes.'}).`,
          );
        } else {
          // Drop [skip ci] on fallback PR commits so required PR checks run and do not stay pending.
          const prCursorCommitMsg = buildCursorCommitMessage(peer.peerRepo, peerHeadSha, {
            skipCi: false,
          });
          const cursorBranch = `sync/reviewed-${peerSlug}-${shortSha}`;
          runCmd('git', ['checkout', '-B', cursorBranch], { secrets });
          runCmd('git', ['commit', '--amend', '-m', prCursorCommitMsg], { secrets });
          runCmd(
            'git',
            [...gitAuthArgs, 'push', '--force', pushRemote, `HEAD:refs/heads/${cursorBranch}`],
            { secrets },
          );
          const cursorPrTitle = `chore(sync): mark ${peer.peerRepo}@${shortSha} reviewed (not applicable)`;
          const cursorPrBody = buildPrBody({
            peer,
            peerHeadSha,
            candidateCommits,
            outcome,
            verification: { passed: true, results: [] },
            codexRes,
          });
          const cursorPrArgs = [
            'pr',
            'create',
            '--repo',
            ghRepo,
            '--base',
            prBaseBranch,
            '--head',
            cursorBranch,
            '--title',
            cursorPrTitle,
            '--body',
            cursorPrBody,
            '--label',
            'sibling-backport',
            '--label',
            'automated',
          ];
          let cursorPrRes = runCmd('gh', cursorPrArgs, { allowFailure: true, secrets });
          if (!cursorPrRes.ok) {
            const fallbackArgs = cursorPrArgs.filter(
              (arg, idx) => arg !== '--label' && cursorPrArgs[idx - 1] !== '--label',
            );
            cursorPrRes = runCmd('gh', fallbackArgs, { secrets });
          }
          const cursorPrUrl = cursorPrRes.stdout.trim();
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): \`NOT_APPLICABLE\` — opened cursor PR ${cursorPrUrl} (${outcome.message || 'No applicable changes.'}).`,
          );
        }
        continue;
      }

      if (modifiedAfterAgent.length === 0) {
        if (outcome.status === 'NEEDS_MANUAL') {
          const title = `Manual sibling backport needed from ${peer.peerRepo}`;
          const body = [
            `Peer: \`${peer.peerRepo}\``,
            `Peer HEAD: \`${peerHeadSha}\``,
            '',
            `Codex flagged this sync as \`NEEDS_MANUAL\`: ${outcome.message || 'Manual intervention required.'}`,
            '',
            '### Candidate Commits',
            formatCommitMarkdownList(candidateCommits, peer.peerRepo),
          ].join('\n');
          upsertNeedsAttentionIssue({
            ghRepo,
            peerRepo: peer.peerRepo,
            peerHeadSha,
            title,
            body,
            secrets,
          });
          continue;
        }

        const errNote = !codexRes.ok
          ? `Codex failed (status=${codexRes.status ?? 'unknown'}${codexRes.timedOut ? ', timed out' : ''}): ${tailLines(codexRes.stderr || codexRes.error || '', 10)}`
          : `No source files were modified (outcome: \`${outcome.status}\` ${outcome.message}).`;
        console.log(`${peer.peerRepo}@${shortSha}: ${errNote}`);
        appendStepSummary(`- **${peer.peerRepo}** (\`${shortSha}\`): ${errNote}`);
        continue;
      }

      // Update sync cursor for this peer in .github/sibling-sync.json.
      const updatedConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
      const peerEntry = updatedConfig.peers.find(
        (entry) => entry.peerRepo.toLowerCase() === peer.peerRepo.toLowerCase(),
      );
      if (peerEntry) {
        peerEntry.lastReviewedPeerSha = peerHeadSha;
        peerEntry.recordedAt = new Date().toISOString();
        fs.writeFileSync(configPath, `${JSON.stringify(updatedConfig, null, 2)}\n`, 'utf8');
      }

      const verification = runLocalVerification(pkgModifiedByAgent, secrets);
      const needsAttention =
        !verification.passed || outcome.status === 'NEEDS_MANUAL' || !codexRes.ok;
      const openAsDraft = shouldOpenAsDraft({ needsAttention, verification });

      runCmd('git', ['checkout', '-B', branchName], { secrets });
      runCmd('git', ['add', '-A'], { secrets });

      const commitMessage = [
        `chore(sync): backport changes from ${peer.peerRepo}@${shortSha}`,
        '',
        `Sibling-Backport-Source: ${peer.peerRepo}@${peerHeadSha}`,
      ].join('\n');

      runCmd('git', ['commit', '-m', commitMessage], { secrets });

      const pushRemote = `https://github.com/${ghRepo}.git`;
      runCmd(
        'git',
        [...gitAuthArgs, 'push', '--force', pushRemote, `HEAD:refs/heads/${branchName}`],
        { secrets },
      );

      const prTitle = `chore(sync): backport changes from ${peer.peerRepo}@${shortSha}`;
      const prBody = buildPrBody({
        peer,
        peerHeadSha,
        candidateCommits,
        outcome,
        verification,
        codexRes,
      });

      const prLabels = needsAttention
        ? ['sibling-backport', 'automated', 'needs-attention']
        : ['sibling-backport', 'automated'];

      const prArgs = [
        'pr',
        'create',
        '--repo',
        ghRepo,
        '--base',
        prBaseBranch,
        '--head',
        branchName,
        '--title',
        prTitle,
        '--body',
        prBody,
      ];
      if (openAsDraft) {
        prArgs.push('--draft');
      }
      for (const label of prLabels) {
        prArgs.push('--label', label);
      }

      let prRes = runCmd('gh', prArgs, { allowFailure: true, secrets });
      if (!prRes.ok) {
        // Retry without labels in case label creation was restricted.
        const fallbackArgs = prArgs.filter(
          (arg, idx) => arg !== '--label' && prArgs[idx - 1] !== '--label',
        );
        prRes = runCmd('gh', fallbackArgs, { secrets });
      }

      const prUrl = prRes.stdout.trim();
      console.log(`Opened ${openAsDraft ? 'draft ' : ''}PR: ${prUrl}`);
      appendStepSummary(
        `- **${peer.peerRepo}** (\`${shortSha}\`): Opened ${openAsDraft ? 'draft ' : ''}PR ${prUrl} (\`${outcome.status}\`).`,
      );
    } finally {
      resetWorkingTree(baseRef, baseSha, secrets);
      fs.rmSync(runTmpDir, { recursive: true, force: true });
    }
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href
) {
  main().catch((error) => {
    const secrets = [process.env.GH_PAT, process.env.GH_TOKEN, process.env.OPENAI_API_KEY].filter(
      Boolean,
    );
    console.error(redactSecrets(error?.stack || error?.message || String(error), secrets));
    process.exitCode = 1;
  });
}
