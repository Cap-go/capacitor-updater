#!/usr/bin/env node

import { spawn, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const DEFAULT_CONFIG_PATH = '.github/sibling-sync.json';
const DEFAULT_MODEL = 'gpt-5.4';
const DEFAULT_MAX_DIFF_BYTES = 48_000;
const MAX_PROMPT_FILES_PER_COMMIT = 25;
const JOB_BUDGET_MS = 510_000;
const CODEX_TIMEOUT_MS = 360_000;
const CODEX_POST_RESERVE_MS = 120_000;
const MIN_CODEX_TIMEOUT_MS = 30_000;
const VERIFY_TIMEOUT_MS = 180_000;
const VERIFY_PUBLISH_RESERVE_MS = 45_000;
const CODEX_LAUNCH_RESERVE_MS = MIN_CODEX_TIMEOUT_MS + CODEX_POST_RESERVE_MS;
const DIFF_COLLECTION_RESERVE_MS = CODEX_LAUNCH_RESERVE_MS;
const GIT_SHOW_TIMEOUT_MS = 30_000;
const GIT_SHOW_STDERR_READ_LIMIT = 8192;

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

export const HARDENED_GIT_ARGS = [
  '-c',
  'core.hooksPath=/dev/null',
  '-c',
  'core.fsmonitor=false',
  '-c',
  'core.sshCommand=false',
];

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

  const normalized = filePath.replace(/\\/g, '/').replace(/^\.\//, '');
  if (!normalized || !normalized.trim() || normalized.startsWith('/') || normalized.includes('../')) {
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

function hasPingPongProvenance(commit, pingPongRe) {
  if (!pingPongRe || !commit || typeof commit !== 'object') {
    return false;
  }
  const subject = typeof commit.subject === 'string' ? commit.subject.trim() : '';
  const body = typeof commit.body === 'string' ? commit.body : '';
  return pingPongRe.test(subject) || pingPongRe.test(body);
}

function isHousekeepingSubject(subject) {
  const trimmed = typeof subject === 'string' ? subject.trim() : '';
  return HOUSEKEEPING_SUBJECT_PATTERNS.some((pattern) => pattern.test(trimmed));
}

function isSyncMergeCommit(commit) {
  if (!commit || typeof commit !== 'object') {
    return false;
  }
  const subject = typeof commit.subject === 'string' ? commit.subject.trim() : '';
  const body = typeof commit.body === 'string' ? commit.body : '';
  const isMerge =
    (Array.isArray(commit.parents) && commit.parents.length > 1) || /^Merge\b/i.test(subject);
  if (!isMerge) {
    return false;
  }
  if (/\bMerge pull request #\d+ from [^/\s]+\/sync\/(?:backport|reviewed)-/i.test(subject)) {
    return true;
  }
  if (/\bMerge branch ['"]?sync\/(?:backport|reviewed)-/i.test(subject)) {
    return true;
  }
  const firstBodyLine = body
    .split(/\r?\n/)
    .map((line) => line.trim())
    .find((line) => line.length > 0);
  return Boolean(firstBodyLine && /^chore\(sync\):/i.test(firstBodyLine));
}

/**
 * Filters peer commits down to genuine backport candidates, preventing
 * A -> B -> A ping-pong loops (including merge-committed backport PRs),
 * housekeeping churn, and non-source changes.
 */
export function filterCandidateCommits(commits, selfRepo, diagnostics = null) {
  if (!Array.isArray(commits)) {
    return [];
  }

  const pingPongRe =
    typeof selfRepo === 'string' && selfRepo.trim()
      ? new RegExp(`Sibling-Backport-Source:\\s*${escapeRegExp(selfRepo.trim())}@`, 'i')
      : null;

  const accepted = [];
  const seenShas = new Set();

  const pushUnique = (candidate) => {
    const key = typeof candidate?.sha === 'string' && candidate.sha ? candidate.sha : null;
    if (key && seenShas.has(key)) {
      return;
    }
    if (key) {
      seenShas.add(key);
    }
    accepted.push(candidate);
  };

  for (const commit of commits) {
    if (!commit || typeof commit !== 'object') {
      continue;
    }

    const subject = typeof commit.subject === 'string' ? commit.subject.trim() : '';
    const files = Array.isArray(commit.files) ? commit.files : [];

    if (hasPingPongProvenance(commit, pingPongRe)) {
      continue;
    }

    if (isHousekeepingSubject(subject)) {
      continue;
    }

    if (commit.sideHistoryTruncated) {
      // Do not classify or emit a merge commit whose merged side-branch history is truncated;
      // collectPeerCommits already marks completeHistory = false so the cursor is preserved.
      continue;
    }

    const mergedCommits = Array.isArray(commit.mergedCommits) ? commit.mergedCommits : [];
    if (mergedCommits.length > 0) {
      const hasAnyPingPong = mergedCommits.some((mc) => hasPingPongProvenance(mc, pingPongRe));
      const allMergedArePingPongOrHousekeeping = mergedCommits.every(
        (mc) => hasPingPongProvenance(mc, pingPongRe) || isHousekeepingSubject(mc?.subject),
      );
      const allMergedAreHousekeeping = mergedCommits.every((mc) =>
        isHousekeepingSubject(mc?.subject),
      );

      if (hasAnyPingPong) {
        if (allMergedArePingPongOrHousekeeping || isSyncMergeCommit(commit)) {
          continue;
        }
        // Mixed merge (e.g., a long-lived branch containing both a backport from selfRepo
        // and unrelated fixes): partition the files that actually changed in the merge commit
        // (commit.files, i.e., parent1..merge) so:
        // 1. Files dropped during conflict resolution (e.g., --ours keeping parent1) are never
        //    offered as superseded constituent patches.
        // 2. Changed files untouched by excluded backport/housekeeping commits use the exact
        //    merge commit diff (parent1..merge) restricted to those files, capturing both clean
        //    independent fixes and conflict resolutions without leaking excluded backports.
        // 3. Changed files touched by BOTH an excluded commit AND a retained commit or --cc
        //    conflict resolution cannot be separated safely without risking leaking inherited
        //    backport lines or offering merge-discarded edits; suppress them from automated
        //    patches and record them for manual review (preserving the sync cursor).
        const mergeChangedRelevant = [...new Set(files.filter((file) => isRelevantSourcePath(file)))];
        if (mergeChangedRelevant.length === 0) {
          continue;
        }
        const excludedMergedFiles = new Set();
        for (const mc of mergedCommits) {
          if (hasPingPongProvenance(mc, pingPongRe) || isHousekeepingSubject(mc?.subject)) {
            for (const f of Array.isArray(mc?.files) ? mc.files : []) {
              excludedMergedFiles.add(f);
            }
          }
        }

        const mergeSafeFiles = mergeChangedRelevant.filter((f) => !excludedMergedFiles.has(f));
        const overlapFileSet = new Set(
          mergeChangedRelevant.filter((f) => excludedMergedFiles.has(f)),
        );

        if (mergeSafeFiles.length > 0) {
          pushUnique({
            ...commit,
            files: mergeSafeFiles,
          });
        }

        if (overlapFileSet.size > 0) {
          const retainedTouchSet = new Set();
          for (const subCandidate of filterCandidateCommits(mergedCommits, selfRepo)) {
            for (const f of subCandidate.files || []) {
              if (overlapFileSet.has(f)) {
                retainedTouchSet.add(f);
              }
            }
          }
          for (const f of Array.isArray(commit.mergeResolutionFiles)
            ? commit.mergeResolutionFiles
            : []) {
            if (overlapFileSet.has(f)) {
              retainedTouchSet.add(f);
            }
          }
          if (
            retainedTouchSet.size > 0 &&
            diagnostics &&
            Array.isArray(diagnostics.ambiguousMixedMerges)
          ) {
            diagnostics.ambiguousMixedMerges.push({
              sha: commit.sha,
              subject,
              files: [...retainedTouchSet].sort((a, b) => a.localeCompare(b)),
            });
          }
        }
        continue;
      }

      if (allMergedAreHousekeeping && isSyncMergeCommit(commit)) {
        continue;
      }
    } else if (isSyncMergeCommit(commit)) {
      continue;
    }

    if (files.some((file) => isRelevantSourcePath(file))) {
      pushUnique(commit);
    }
  }

  return accepted;
}

const SENTINEL_STATUSES = ['NOT_APPLICABLE', 'NEEDS_MANUAL', 'PORTED'];

function isEmphasisChar(ch) {
  return ch === '*' || ch === '_' || ch === '`';
}

function stripLeadingListMarkers(line) {
  let i = 0;
  while (i < line.length) {
    while (i < line.length && (line[i] === ' ' || line[i] === '\t')) {
      i += 1;
    }
    const ch = line[i];
    if (ch === '>') {
      i += 1;
      continue;
    }
    if (ch === '-' || ch === '*' || ch === '+') {
      let j = i + 1;
      while (j < line.length && (line[j] === '-' || line[j] === '*' || line[j] === '+')) {
        j += 1;
      }
      // Treat as a list bullet only when followed by whitespace (do not strip `**PORTED:**`).
      if (j < line.length && (line[j] === ' ' || line[j] === '\t')) {
        i = j;
        continue;
      }
    }
    break;
  }
  return line.slice(i).trim();
}

function stripOuterEmphasis(text) {
  let s = text.trim();
  for (let pass = 0; pass < 4 && s.length >= 2; pass += 1) {
    let stripped = false;
    for (const delim of ['**', '__', '*', '_', '`']) {
      if (
        s.length > delim.length * 2 &&
        s.startsWith(delim) &&
        s.endsWith(delim) &&
        s.indexOf(delim, delim.length) === s.length - delim.length
      ) {
        s = s.slice(delim.length, -delim.length).trim();
        stripped = true;
        break;
      }
    }
    if (!stripped) {
      break;
    }
  }
  return s;
}

/**
 * Parses ONLY the final nonblank Codex sentinel line: PORTED:, NOT_APPLICABLE:, or NEEDS_MANUAL:.
 * Uses strictly linear scanning/trimming with zero backtracking whitespace/emphasis regexes.
 */
export function parseAgentOutcome(outputText) {
  if (typeof outputText !== 'string') {
    return { status: 'UNKNOWN', message: '' };
  }

  const rawLines = outputText.split(/\r?\n/);
  let lastLine = '';
  for (let i = rawLines.length - 1; i >= 0; i -= 1) {
    const trimmed = rawLines[i].trim();
    if (trimmed) {
      lastLine = trimmed;
      break;
    }
  }
  if (!lastLine) {
    return { status: 'UNKNOWN', message: '' };
  }

  const candidate = stripOuterEmphasis(stripLeadingListMarkers(lastLine));

  let pos = 0;
  let openedDelim = '';
  while (pos < candidate.length && isEmphasisChar(candidate[pos]) && openedDelim.length < 3) {
    openedDelim += candidate[pos];
    pos += 1;
  }

  const matchedStatus = SENTINEL_STATUSES.find((token) => candidate.startsWith(token, pos));
  if (!matchedStatus) {
    return { status: 'UNKNOWN', message: lastLine };
  }

  pos += matchedStatus.length;
  let closedOpening = false;
  while (pos < candidate.length && isEmphasisChar(candidate[pos])) {
    pos += 1;
    closedOpening = true;
  }
  while (pos < candidate.length && (candidate[pos] === ' ' || candidate[pos] === '\t')) {
    pos += 1;
  }
  if (candidate[pos] !== ':') {
    return { status: 'UNKNOWN', message: lastLine };
  }
  pos += 1;

  while (pos < candidate.length && isEmphasisChar(candidate[pos])) {
    pos += 1;
    closedOpening = true;
  }

  let message = candidate.slice(pos).trim();
  if (openedDelim && !closedOpening && message.endsWith(openedDelim)) {
    message = message.slice(0, -openedDelim.length).trim();
  }

  return { status: matchedStatus, message };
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
      const relevantFiles = [...new Set((commit.files || []).filter(isRelevantSourcePath))];
      const shownFiles = relevantFiles.slice(0, MAX_PROMPT_FILES_PER_COMMIT);
      const hiddenCount = relevantFiles.length - shownFiles.length;
      const filesSummary =
        hiddenCount > 0 ? `${shownFiles.join(', ')} (+${hiddenCount} more)` : shownFiles.join(', ');
      return `- ${shortSha} ${commit.subject || '(no subject)'} [${filesSummary}]`;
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
 * Parses `git log --name-only --format=%x1e%H%x1c%P%x1f%s%x1f%b%x1d`
 * (or legacy `%x1e%H%x1f%s%x1f%b%x1d`) output.
 */
export function parseGitLog(rawLog) {
  if (typeof rawLog !== 'string' || !rawLog.trim()) {
    return [];
  }

  return rawLog
    .split('\x1e')
    .filter((entry) => entry.replace(/\0/g, '').trim().length > 0)
    .map((entry) => {
      const [metaPart = '', filesPart = ''] = entry.split('\x1d');
      const cleanMeta = metaPart.replace(/^\0+|\0+$/g, '');
      const [shaPart = '', subject = '', ...bodyParts] = cleanMeta.split('\x1f');
      const [sha = '', parentsRaw = ''] = shaPart.split('\x1c');
      const parents = parentsRaw.trim() ? parentsRaw.trim().split(/\s+/).filter(Boolean) : [];
      const body = bodyParts.join('\x1f').trim();
      const rawFiles = filesPart.includes('\0')
        ? filesPart.replace(/^\0?\r?\n/, '').split('\0')
        : filesPart.split(/\r?\n/).map((line) => line.trim());
      const files = [...new Set(rawFiles.filter((file) => file.length > 0))];
      return {
        sha: sha.trim(),
        parents,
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

  const rawStdout = result.stdout || '';
  const rawStderr = result.stderr || '';
  const stdoutBytes = Buffer.byteLength(rawStdout, 'utf8');
  const stderrBytes = Buffer.byteLength(rawStderr, 'utf8');
  const stdout = redactSecrets(rawStdout, secrets);
  const stderr = redactSecrets(rawStderr, secrets);
  const errorCode = result.error?.code || null;
  const timedOut = errorCode === 'ETIMEDOUT';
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
    errorCode,
    stdoutBytes,
    stderrBytes,
    stdout,
    stderr,
    error: result.error ? redactSecrets(result.error.message, secrets) : null,
  };
}

function isProtectedDisallowedPath(filePath) {
  const normalized = String(filePath || '').replaceAll('\\', '/');
  const lower = normalized.toLowerCase();
  return (
    lower === 'changelog.md' ||
    lower === '.github/sibling-sync.json' ||
    lower === '.github/workflows' ||
    lower.startsWith('.github/workflows/') ||
    lower === '.github/scripts' ||
    lower.startsWith('.github/scripts/')
  );
}

export function getModifiedPaths(cwd = process.cwd(), secrets = []) {
  const res = runCmd(
    'git',
    ['-C', cwd, ...HARDENED_GIT_ARGS, 'status', '--porcelain', '--no-renames', '--untracked-files=all', '-z'],
    { env: buildVerificationEnv(process.env), secrets },
  );
  if (!res.stdout) {
    return [];
  }
  const tokens = res.stdout.split('\0').filter(Boolean);
  const paths = new Set();
  for (let i = 0; i < tokens.length; i += 1) {
    const entry = tokens[i];
    const status = entry.slice(0, 2);
    const filePath = entry.slice(3);
    if (filePath) {
      paths.add(filePath);
    }
    // Defense in depth: if rename/copy entries ever appear, include both destination and source paths.
    if (status.includes('R') || status.includes('C')) {
      const origPath = tokens[i + 1];
      if (origPath) {
        paths.add(origPath);
      }
      i += 1;
    }
  }
  return [...paths];
}

export function getStagedDiffPaths(cwd = process.cwd(), baseSha = 'HEAD', secrets = []) {
  const res = runCmd(
    'git',
    [
      '-C',
      cwd,
      ...HARDENED_GIT_ARGS,
      'diff',
      '--cached',
      '--no-renames',
      '--name-only',
      '-z',
      baseSha,
    ],
    { env: buildVerificationEnv(process.env), secrets },
  );
  if (!res.ok || !res.stdout) {
    return [];
  }
  return [...new Set(res.stdout.split('\0').filter((file) => file.length > 0))];
}

export function buildSyncBranchNames(peerRepo, peerHeadSha, baseBranch = 'main') {
  const peerSlug = slugifyPeerRepo(peerRepo);
  const shortSha = String(peerHeadSha || '').slice(0, 7);
  const rawBase = String(baseBranch || 'main').trim() || 'main';
  const baseSlugRaw = rawBase
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 32);
  const baseHash = crypto.createHash('sha256').update(rawBase).digest('hex').slice(0, 6);
  const basePart = rawBase === 'main' ? 'main' : `${baseSlugRaw || 'base'}-${baseHash}`;
  return {
    backportBranch: `sync/backport-${basePart}-${peerSlug}-${shortSha}`,
    cursorBranch: `sync/reviewed-${basePart}-${peerSlug}-${shortSha}`,
  };
}

export function revertPath(filePath, baseSha = 'HEAD', secrets = [], cwd = process.cwd()) {
  const normalized = String(filePath).replace(/\\/g, '/');
  const cleanEnv = buildVerificationEnv(process.env);
  const existedInBase = runCmd(
    'git',
    ['-C', cwd, ...HARDENED_GIT_ARGS, 'cat-file', '-e', `${baseSha}:${normalized}`],
    { allowFailure: true, env: cleanEnv, secrets },
  ).ok;

  if (existedInBase) {
    runCmd('git', ['-C', cwd, ...HARDENED_GIT_ARGS, 'checkout', baseSha, '--', filePath], {
      env: cleanEnv,
      secrets,
    });
  } else {
    runCmd(
      'git',
      ['-C', cwd, ...HARDENED_GIT_ARGS, 'rm', '-f', '--cached', '--ignore-unmatch', '--', filePath],
      {
        allowFailure: true,
        env: cleanEnv,
        secrets,
      },
    );
    fs.rmSync(path.resolve(cwd, filePath), { recursive: true, force: true });
  }
}

export function revertDisallowedEdits(
  originalPkgText,
  baseSha = 'HEAD',
  secrets = [],
  cwd = process.cwd(),
) {
  const modified = getModifiedPaths(cwd, secrets);
  for (const filePath of modified) {
    const normalized = filePath.replace(/\\/g, '/');
    if (isProtectedDisallowedPath(normalized)) {
      console.log(`Reverting disallowed edit to ${normalized}`);
      revertPath(filePath, baseSha, secrets, cwd);
    }
  }

  const pkgPath = path.join(cwd, 'package.json');
  if (originalPkgText !== null) {
    const pkgModified = modified.some((p) => p.replace(/\\/g, '/') === 'package.json');
    if (!fs.existsSync(pkgPath)) {
      console.log('Restoring deleted package.json from base commit');
      revertPath('package.json', baseSha, secrets, cwd);
    } else if (pkgModified) {
      const currentPkgText = fs.readFileSync(pkgPath, 'utf8');
      const sanitized = sanitizeProtectedPackageJson(originalPkgText, currentPkgText);
      if (sanitized === originalPkgText) {
        console.log('Reverting protected-only edits to package.json');
        revertPath('package.json', baseSha, secrets, cwd);
      } else if (sanitized !== currentPkgText) {
        console.log('Restored protected fields (name/version/metadata) in package.json');
        fs.writeFileSync(pkgPath, sanitized, 'utf8');
        runCmd('git', ['-C', cwd, 'reset', '--', 'package.json'], {
          allowFailure: true,
          secrets,
        });
      }
    }

    if (!fs.existsSync(pkgPath)) {
      throw new Error('Failed to restore deleted package.json');
    }
  }

  const remainingProtected = getModifiedPaths(cwd, secrets).filter((filePath) =>
    isProtectedDisallowedPath(filePath),
  );
  if (remainingProtected.length > 0) {
    throw new Error(
      `Protected path(s) remained modified after revert: ${remainingProtected.join(', ')}`,
    );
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

export function buildOpenBackportPrListArgs(ghRepo, prBaseBranch) {
  return [
    'pr',
    'list',
    '--repo',
    ghRepo,
    '--base',
    prBaseBranch,
    '--state',
    'open',
    '--limit',
    '100',
    '--json',
    'number,url,body,headRefName',
  ];
}

export function matchOpenBackportPr(
  prs,
  { peerRepo, peerHeadSha, backportBranch, cursorBranch },
) {
  if (!Array.isArray(prs)) {
    return null;
  }
  const cleanPeer = typeof peerRepo === 'string' ? peerRepo.trim() : '';
  const cleanSha = typeof peerHeadSha === 'string' ? peerHeadSha.trim() : '';
  const provenanceRe =
    cleanPeer && cleanSha
      ? new RegExp(
          `^\\s*Sibling-Backport-Source:\\s*${escapeRegExp(cleanPeer)}@${escapeRegExp(cleanSha)}\\s*$`,
          'im',
        )
      : null;

  return (
    prs.find((pr) => {
      if (!pr || typeof pr !== 'object') {
        return false;
      }
      const body = typeof pr.body === 'string' ? pr.body : '';
      return (
        (Boolean(provenanceRe) && provenanceRe.test(body)) ||
        (Boolean(backportBranch) && pr.headRefName === backportBranch) ||
        (Boolean(cursorBranch) && pr.headRefName === cursorBranch)
      );
    }) || null
  );
}

function findOpenBackportPr(
  ghRepo,
  prBaseBranch,
  peerRepo,
  peerHeadSha,
  backportBranch,
  cursorBranch,
  secrets,
) {
  const res = runCmd('gh', buildOpenBackportPrListArgs(ghRepo, prBaseBranch), {
    allowFailure: true,
    secrets,
  });

  if (!res.ok || !res.stdout.trim()) {
    return null;
  }

  try {
    const prs = JSON.parse(res.stdout);
    return matchOpenBackportPr(prs, { peerRepo, peerHeadSha, backportBranch, cursorBranch });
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

export function collectPeerCommits(peerDir, peer, peerBranch, gitAuthArgs = [], secrets = []) {
  const lastSha = typeof peer.lastReviewedPeerSha === 'string' ? peer.lastReviewedPeerSha.trim() : '';
  let rangeBase = null;

  const resolveRangeBase = () => {
    if (!lastSha || !SHA_PATTERN.test(lastSha)) {
      return null;
    }
    const hasCommit = runCmd('git', ['-C', peerDir, 'cat-file', '-e', `${lastSha}^{commit}`], {
      allowFailure: true,
      secrets,
    }).ok;
    if (!hasCommit) {
      return null;
    }
    const isAncestor = runCmd(
      'git',
      ['-C', peerDir, 'merge-base', '--is-ancestor', lastSha, 'HEAD'],
      { allowFailure: true, secrets },
    ).ok;
    return isAncestor ? lastSha : null;
  };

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
    }

    rangeBase = resolveRangeBase();
  }

  const readFirstParentLog = (base) => {
    const logArgs = [
      '-C',
      peerDir,
      'log',
      '-z',
      '-m',
      '--first-parent',
      '--no-renames',
      '--reverse',
      '--name-only',
      '--format=%x1e%H%x1c%P%x1f%s%x1f%b%x1d',
    ];
    let currentMode = 'range';

    if (base) {
      logArgs.push(`${base}..HEAD`);
    } else if (typeof peer.recordedAt === 'string' && !Number.isNaN(Date.parse(peer.recordedAt))) {
      currentMode = 'since-recordedAt';
      logArgs.push(`--since=${peer.recordedAt}`, '-n', '30');
    } else {
      currentMode = 'recent-fallback';
      logArgs.push('-n', '20');
    }

    const logRes = runCmd('git', logArgs, { secrets });
    return {
      rawCommits: parseGitLog(logRes.stdout),
      mode: currentMode,
    };
  };

  let { rawCommits, mode } = readFirstParentLog(rangeBase);
  let hasMergeCommit = rawCommits.some((commit) => commit.parents.length > 1);

  const isPeerRepoShallow = () =>
    runCmd('git', ['-C', peerDir, 'rev-parse', '--is-shallow-repository'], {
      allowFailure: true,
      secrets,
    }).stdout.trim() === 'true';

  if (hasMergeCommit && isPeerRepoShallow()) {
    // A depth-50 clone can contain rangeBase via a merge's second parent while omitting older
    // first-parent commits OR truncating a merged side branch. Unshallow and recompute the
    // range and commit list so no older commits or provenance trailers are missed.
    runCmd(
      'git',
      [...gitAuthArgs, '-C', peerDir, 'fetch', '--unshallow', 'origin', peerBranch],
      { allowFailure: true, secrets },
    );
    if (!isPeerRepoShallow()) {
      rangeBase = resolveRangeBase();
      ({ rawCommits, mode } = readFirstParentLog(rangeBase));
      hasMergeCommit = rawCommits.some((commit) => commit.parents.length > 1);
    }
  }

  let completeHistory = Boolean(rangeBase);
  const stillShallowAfterFetch = hasMergeCommit ? isPeerRepoShallow() : false;
  if (stillShallowAfterFetch) {
    completeHistory = false;
  }

  const commits = rawCommits.map((commit) => {
    if (commit.parents.length <= 1) {
      return commit;
    }
    const mergedLogRes = runCmd(
      'git',
      [
        '-C',
        peerDir,
        'log',
        '-z',
        '--no-merges',
        '--no-renames',
        '--reverse',
        '--name-only',
        '--format=%x1e%H%x1c%P%x1f%s%x1f%b%x1d',
        `${commit.parents[0]}..${commit.sha}`,
      ],
      { allowFailure: true, secrets },
    );
    const sideHistoryTruncated = !mergedLogRes.ok || stillShallowAfterFetch;
    if (sideHistoryTruncated) {
      completeHistory = false;
    }
    const mergedCommits =
      mergedLogRes.ok && mergedLogRes.stdout ? parseGitLog(mergedLogRes.stdout) : [];

    // Inspect both the outer merge commit and any nested merge commits within parent1..sha
    // for conflict-resolution / evil-merge edits (--cc) so nested merge adjustments to files
    // touched by tagged backports are never silently treated as reviewed.
    const resolutionFileSet = new Set();
    const mergeShasToInspect = [commit.sha];
    const nestedMergesRes = runCmd(
      'git',
      ['-C', peerDir, 'rev-list', '--merges', `${commit.parents[0]}..${commit.sha}`],
      { allowFailure: true, secrets },
    );
    if (!nestedMergesRes.ok) {
      completeHistory = false;
    }
    if (nestedMergesRes.ok && nestedMergesRes.stdout) {
      for (const sha of nestedMergesRes.stdout.split(/\r?\n/)) {
        const trimmed = sha.trim();
        if (trimmed && trimmed !== commit.sha) {
          mergeShasToInspect.push(trimmed);
        }
      }
    }
    for (const mergeSha of mergeShasToInspect) {
      const resolutionFilesRes = runCmd(
        'git',
        [
          '-C',
          peerDir,
          'diff-tree',
          '-r',
          '--cc',
          '--no-renames',
          '--no-commit-id',
          '--name-only',
          '-z',
          mergeSha,
        ],
        { allowFailure: true, secrets },
      );
      if (!resolutionFilesRes.ok) {
        completeHistory = false;
      }
      if (resolutionFilesRes.ok && resolutionFilesRes.stdout) {
        for (const file of resolutionFilesRes.stdout.split('\0')) {
          if (file.length > 0) {
            resolutionFileSet.add(file);
          }
        }
      }
    }
    const mergeResolutionFiles = [...resolutionFileSet];

    return {
      ...commit,
      mergedCommits,
      mergeResolutionFiles,
      sideHistoryTruncated,
    };
  });

  return {
    commits,
    rangeBase,
    mode,
    completeHistory,
  };
}

function runCmdBoundedStreams(
  cmd,
  args,
  {
    maxStdoutBytes = DEFAULT_MAX_DIFF_BYTES + 4096,
    maxStderrBytes = GIT_SHOW_STDERR_READ_LIMIT,
    timeoutMs = GIT_SHOW_TIMEOUT_MS,
    secrets = [],
  } = {},
) {
  return new Promise((resolve) => {
    // Allow a small raw capture cushion past maxStdoutBytes so secrets crossing the
    // truncation boundary are redacted in full before final byte slicing.
    const rawStdoutCaptureLimit = maxStdoutBytes + 2048;
    const postExitDrainMs = 250;
    const stdoutChunks = [];
    let stdoutBytes = 0;

    const stderrChunks = [];
    let stderrBytes = 0;
    // Record ONLY the first event that requested cancellation ('truncation' vs 'timeout')
    // so a timed-out command can never be reclassified as a successful truncation.
    let cancelReason = null;
    let spawnError = null;
    let settled = false;
    let exitedCode = null;
    let hasExited = false;
    let forceKillTimer = null;
    let postExitTimer = null;

    const child = spawn(cmd, args, {
      stdio: ['ignore', 'pipe', 'pipe'],
    });

    const destroyStreams = () => {
      try {
        child.stdout?.destroy();
      } catch {
        // Ignore stream destroy errors.
      }
      try {
        child.stderr?.destroy();
      } catch {
        // Ignore stream destroy errors.
      }
    };

    const finish = (code) => {
      if (settled) {
        return;
      }
      settled = true;
      if (timer) {
        clearTimeout(timer);
      }
      if (forceKillTimer) {
        clearTimeout(forceKillTimer);
      }
      if (postExitTimer) {
        clearTimeout(postExitTimer);
      }

      const rawStdout = Buffer.concat(stdoutChunks).toString('utf8');
      const redactedStdout = redactSecrets(rawStdout, secrets);
      const rawStderr = Buffer.concat(stderrChunks).toString('utf8').trim();
      const redactedStderr = redactSecrets(rawStderr, secrets);

      if (cancelReason === 'truncation') {
        const redactedBuf = Buffer.from(redactedStdout, 'utf8');
        const text = sliceUtf8ByBytes(redactedBuf, Math.min(redactedBuf.length, maxStdoutBytes));
        resolve({ ok: true, stdout: text, truncated: true, error: '' });
        return;
      }

      if (spawnError || cancelReason === 'timeout' || code !== 0) {
        const errMsg =
          cancelReason === 'timeout'
            ? `${cmd} timed out after ${timeoutMs}ms`
            : spawnError?.message || redactedStderr || `${cmd} exited with status ${code}`;
        resolve({
          ok: false,
          stdout: '',
          truncated: false,
          error: redactSecrets(errMsg, secrets),
        });
        return;
      }

      const redactedBuf = Buffer.from(redactedStdout, 'utf8');
      const truncated = redactedBuf.length > maxStdoutBytes;
      const text = sliceUtf8ByBytes(redactedBuf, Math.min(redactedBuf.length, maxStdoutBytes));
      resolve({ ok: true, stdout: text, truncated, error: '' });
    };

    const killChild = () => {
      if (hasExited || child.exitCode !== null) {
        destroyStreams();
        finish(exitedCode ?? child.exitCode);
        return;
      }
      if (!child.killed) {
        try {
          child.kill('SIGTERM');
        } catch {
          // Ignore kill race if process already exited.
        }
      }
      if (!forceKillTimer) {
        forceKillTimer = setTimeout(() => {
          if (!hasExited && child.exitCode === null) {
            try {
              child.kill('SIGKILL');
            } catch {
              // Ignore kill race.
            }
          }
          destroyStreams();
          finish(exitedCode ?? child.exitCode);
        }, 500);
        forceKillTimer.unref?.();
      }
    };

    const timer =
      Number.isFinite(timeoutMs) && timeoutMs > 0
        ? setTimeout(() => {
            if (hasExited || child.exitCode !== null) {
              destroyStreams();
              finish(exitedCode ?? child.exitCode);
              return;
            }
            if (!cancelReason) {
              cancelReason = 'timeout';
            }
            killChild();
          }, timeoutMs)
        : null;
    timer?.unref?.();

    child.stdout.on('data', (chunk) => {
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      if (stdoutBytes < rawStdoutCaptureLimit) {
        const remaining = rawStdoutCaptureLimit - stdoutBytes;
        const slice = buf.length > remaining ? buf.subarray(0, remaining) : buf;
        stdoutChunks.push(slice);
        stdoutBytes += slice.length;
      }
      if (!cancelReason && stdoutBytes >= rawStdoutCaptureLimit) {
        cancelReason = 'truncation';
        killChild();
      }
    });

    child.stderr.on('data', (chunk) => {
      // Drain stderr continuously so the child never blocks on a full pipe, while
      // discarding bytes past maxStderrBytes so neither RAM nor disk grows unbounded.
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      if (stderrBytes < maxStderrBytes) {
        const remaining = maxStderrBytes - stderrBytes;
        const slice = buf.length > remaining ? buf.subarray(0, remaining) : buf;
        stderrChunks.push(slice);
        stderrBytes += slice.length;
      }
    });

    child.on('exit', (code) => {
      hasExited = true;
      exitedCode = code;
      if (!settled && !postExitTimer) {
        // Bound post-exit pipe drain so a descendant helper holding stderr/stdout open
        // cannot stall collection past the child's exit or trigger a false timeout.
        postExitTimer = setTimeout(() => {
          destroyStreams();
          finish(exitedCode);
        }, postExitDrainMs);
        postExitTimer.unref?.();
      }
    });

    child.on('error', (err) => {
      spawnError = err;
      destroyStreams();
      finish(null);
    });

    child.on('close', (code) => {
      finish(code ?? exitedCode);
    });
  });
}

function runGitShowBounded(args, maxBytes, secrets = [], timeoutMs = GIT_SHOW_TIMEOUT_MS) {
  return runCmdBoundedStreams('git', args, {
    maxStdoutBytes: maxBytes,
    maxStderrBytes: GIT_SHOW_STDERR_READ_LIMIT,
    timeoutMs,
    secrets,
  });
}

export async function collectRelevantDiff(
  peerDir,
  _rangeBase,
  _peerHeadSha,
  candidateCommits,
  secrets = [],
  diagnostics = null,
  deadlineMs = null,
) {
  // Always construct the diff strictly from filtered candidate commits so excluded
  // backport commits touching the same files never leak back into the prompt.
  // Stream stdout and stderr independently with in-memory byte bounds (zero temp files),
  // redact secrets before returning, and respect the job deadline so collection cannot
  // starve Codex or publication.
  const ordered = [...candidateCommits].reverse();
  const chunks = [];
  const perCommitMaxBytes = DEFAULT_MAX_DIFF_BYTES + 4096;

  for (const commit of ordered) {
    if (!commit?.sha) {
      continue;
    }
    const commitFiles = [...new Set((commit.files || []).filter(isRelevantSourcePath))];
    if (commitFiles.length === 0) {
      continue;
    }

    let showTimeoutMs = GIT_SHOW_TIMEOUT_MS;
    if (Number.isFinite(deadlineMs)) {
      const remainingForDiffMs = deadlineMs - Date.now() - DIFF_COLLECTION_RESERVE_MS;
      if (remainingForDiffMs <= 0) {
        const budgetError = 'Skipped patch collection due to job time budget';
        if (diagnostics && Array.isArray(diagnostics.failedPatchCommits)) {
          diagnostics.failedPatchCommits.push({
            sha: commit.sha,
            subject: commit.subject || '',
            error: budgetError,
          });
        }
        chunks.push(
          `=== Commit ${commit.sha}: ${commit.subject || '(no subject)'} ===\n[ERROR: failed to collect diff (${budgetError}); inspect this commit directly in peerDir]`,
        );
        continue;
      }
      showTimeoutMs = Math.min(GIT_SHOW_TIMEOUT_MS, Math.max(1_000, remainingForDiffMs));
    }

    const showRes = await runGitShowBounded(
      [
        '--literal-pathspecs',
        '-C',
        peerDir,
        'show',
        '-m',
        '--first-parent',
        '--no-renames',
        '--patch',
        '--no-color',
        '--format==== Commit %H: %s ===',
        commit.sha,
        '--',
        ...commitFiles,
      ],
      perCommitMaxBytes,
      secrets,
      showTimeoutMs,
    );
    if (!showRes.ok) {
      if (diagnostics && Array.isArray(diagnostics.failedPatchCommits)) {
        diagnostics.failedPatchCommits.push({
          sha: commit.sha,
          subject: commit.subject || '',
          error: showRes.error,
        });
      }
      chunks.push(
        `=== Commit ${commit.sha}: ${commit.subject || '(no subject)'} ===\n[ERROR: failed to collect diff (${showRes.error}); inspect this commit directly in peerDir]`,
      );
      continue;
    }
    if (showRes.stdout.trim()) {
      const suffix = showRes.truncated
        ? '\n[... commit patch truncated; inspect the full peer checkout at peerDir ...]'
        : '';
      chunks.push(`${showRes.stdout.trimEnd()}${suffix}`);
    }
  }

  return chunks.join('\n\n');
}

export function buildCodexEnv(baseEnv, openaiApiKey, bunBinDir, { homeDir } = {}) {
  const codexEnv = buildVerificationEnv(baseEnv, { homeDir });
  codexEnv.CODEX_API_KEY = openaiApiKey;
  codexEnv.OPENAI_API_KEY = openaiApiKey;
  if (homeDir) {
    codexEnv.CODEX_HOME = path.join(homeDir, '.codex');
  }
  codexEnv.PATH = `${bunBinDir}${path.delimiter}${baseEnv?.PATH || ''}`;
  return codexEnv;
}

export function buildCodexExecArgs({ model, peerDir, outFile }) {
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
    '-',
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

export function buildVerificationEnv(baseEnv, { homeDir } = {}) {
  const cleanEnv = {};
  const bunInstall =
    baseEnv?.BUN_INSTALL ||
    (baseEnv?.HOME ? path.join(baseEnv.HOME, '.bun') : path.join(os.homedir(), '.bun'));

  for (const [key, value] of Object.entries(baseEnv || {})) {
    if (
      /(?:TOKEN|SECRET|API_KEY|PASSWORD|CREDENTIAL|AUTHORIZATION)/i.test(key) ||
      /(?:^|_)(?:PAT|AUTH)(?:$|_)/i.test(key)
    ) {
      continue;
    }
    cleanEnv[key] = value;
  }

  if (bunInstall) {
    cleanEnv.BUN_INSTALL = bunInstall;
  }
  if (homeDir) {
    cleanEnv.HOME = homeDir;
    cleanEnv.XDG_CONFIG_HOME = path.join(homeDir, '.config');
    cleanEnv.XDG_CACHE_HOME = path.join(homeDir, '.cache');
    cleanEnv.GIT_CONFIG_NOSYSTEM = '1';
    cleanEnv.GIT_CONFIG_GLOBAL = '/dev/null';
  }
  return cleanEnv;
}

export function createIsolatedStageRepo(sourceDir, baseSha, stageDir, secrets = []) {
  const resolvedSource = path.resolve(sourceDir);
  const resolvedStage = path.resolve(stageDir);
  fs.mkdirSync(resolvedStage, { recursive: true });

  const sourceHeadRes = runCmd(
    'git',
    ['-C', resolvedSource, ...HARDENED_GIT_ARGS, 'rev-parse', 'HEAD'],
    { allowFailure: true, secrets },
  );
  const sourceHead = sourceHeadRes.ok ? sourceHeadRes.stdout.trim() : '';

  if (sourceHead && sourceHead === baseSha) {
    runCmd('git', ['-C', resolvedStage, ...HARDENED_GIT_ARGS, 'init'], { secrets });
    runCmd(
      'git',
      [
        '-C',
        resolvedStage,
        ...HARDENED_GIT_ARGS,
        'fetch',
        '--no-tags',
        '--depth=1',
        resolvedSource,
        'HEAD',
      ],
      { secrets },
    );
    runCmd(
      'git',
      ['-C', resolvedStage, ...HARDENED_GIT_ARGS, 'checkout', '--detach', 'FETCH_HEAD'],
      { secrets },
    );
  } else {
    fs.rmSync(resolvedStage, { recursive: true, force: true });
    runCmd(
      'git',
      [...HARDENED_GIT_ARGS, 'clone', '--no-hardlinks', '--no-checkout', '--local', resolvedSource, resolvedStage],
      { secrets },
    );
    runCmd(
      'git',
      ['-C', resolvedStage, ...HARDENED_GIT_ARGS, 'checkout', '--detach', baseSha],
      { secrets },
    );
  }

  scrubRepoGitCredentials(resolvedStage, secrets);
}

function isSafeRelativeTransferPath(rawPath) {
  if (typeof rawPath !== 'string' || !rawPath || rawPath.includes('\0')) {
    return false;
  }
  const normalized = rawPath.replaceAll('\\', '/');
  if (normalized.startsWith('/') || /^[A-Za-z]:/.test(normalized)) {
    return false;
  }
  const segments = normalized.split('/');
  if (segments.some((seg) => seg === '' || seg === '.' || seg === '..')) {
    return false;
  }
  const firstLower = segments[0].toLowerCase();
  if (firstLower === '.git' || firstLower === 'node_modules') {
    return false;
  }
  return !isProtectedDisallowedPath(normalized);
}

function canonicalizeRelativeTransferPath(rawPath) {
  if (typeof rawPath !== 'string') {
    return null;
  }
  const normalized = rawPath.replaceAll('\\', '/');
  if (!isSafeRelativeTransferPath(normalized)) {
    return null;
  }
  return normalized;
}

export function collectBundleFileOps(stageDir, targetRefDir, modifiedPaths) {
  const resolvedStage = path.resolve(stageDir);
  const resolvedTarget = path.resolve(targetRefDir);
  const realStage = fs.realpathSync(resolvedStage);
  const stagePrefix = `${resolvedStage}${path.sep}`;
  const targetPrefix = `${resolvedTarget}${path.sep}`;
  const realStagePrefix = `${realStage}${path.sep}`;

  const directDeletions = [];
  const enotdirCandidates = [];
  const fileToDirCandidates = [];
  const writes = [];
  const dropped = [];

  for (const rawPath of modifiedPaths || []) {
    if (typeof rawPath !== 'string') {
      continue;
    }
    const normalized = canonicalizeRelativeTransferPath(rawPath);
    if (!normalized) {
      if (rawPath) {
        dropped.push(rawPath);
      }
      continue;
    }

    const srcPath = path.resolve(resolvedStage, normalized);
    const dstPath = path.resolve(resolvedTarget, normalized);
    const relFromStage = path.relative(resolvedStage, srcPath).replaceAll('\\', '/');
    const relFromTarget = path.relative(resolvedTarget, dstPath).replaceAll('\\', '/');
    if (
      !srcPath.startsWith(stagePrefix) ||
      !dstPath.startsWith(targetPrefix) ||
      relFromStage !== normalized ||
      relFromTarget !== normalized ||
      !isSafeRelativeTransferPath(relFromTarget)
    ) {
      dropped.push(normalized);
      continue;
    }

    let srcStat = null;
    try {
      srcStat = fs.lstatSync(srcPath);
    } catch (err) {
      if (err?.code === 'ENOENT') {
        srcStat = null;
      } else if (err?.code === 'ENOTDIR') {
        enotdirCandidates.push(normalized);
        continue;
      } else {
        dropped.push(normalized);
        continue;
      }
    }

    if (!srcStat) {
      directDeletions.push({ op: 'delete', path: normalized });
      continue;
    }

    if (srcStat.isSymbolicLink()) {
      console.log(`Skipping non-regular/symlink staged path: ${normalized}`);
      dropped.push(normalized);
      continue;
    }

    if (srcStat.isDirectory()) {
      // File-to-directory replacement candidate: only remove the old file if at least one
      // approved regular file exists under `${normalized}/` (never emit a deletion-only half
      // when all replacement children were rejected symlinks/disallowed paths).
      let dstStat = null;
      try {
        dstStat = fs.lstatSync(dstPath);
      } catch {
        dstStat = null;
      }
      if (dstStat && !dstStat.isDirectory()) {
        fileToDirCandidates.push(normalized);
      }
      continue;
    }

    if (!srcStat.isFile()) {
      console.log(`Skipping non-regular staged path: ${normalized}`);
      dropped.push(normalized);
      continue;
    }

    const realSrc = fs.realpathSync(srcPath);
    if (!realSrc.startsWith(realStagePrefix)) {
      console.log(`Skipping stage path resolving outside stage root: ${normalized}`);
      dropped.push(normalized);
      continue;
    }

    writes.push({
      op: 'write',
      path: normalized,
      contentBase64: fs.readFileSync(srcPath).toString('base64'),
      mode: srcStat.mode & 0o777,
    });
  }

  const fileOps = [...directDeletions];
  for (const childPath of enotdirCandidates) {
    // Directory-to-file replacement (e.g., `src/a/b.ts` replaced by regular file `src/a`):
    // ENOTDIR is an expected deletion ONLY when an approved regular-file write replaces an ancestor.
    const replacedByAncestorWrite = writes.some((item) => childPath.startsWith(`${item.path}/`));
    if (replacedByAncestorWrite) {
      fileOps.push({ op: 'delete', path: childPath });
    } else {
      dropped.push(childPath);
    }
  }
  for (const dirPath of fileToDirCandidates) {
    const dirPrefix = `${dirPath}/`;
    const hasApprovedChild = writes.some((item) => item.path.startsWith(dirPrefix));
    if (hasApprovedChild) {
      fileOps.push({ op: 'delete', path: dirPath });
    } else {
      console.log(`Rejecting file-to-directory replacement with no approved files: ${dirPath}`);
      dropped.push(dirPath);
    }
  }
  fileOps.push(...writes);

  return { fileOps, dropped };
}

export function applyValidatedFileOps(targetDir, fileOps, originalPkgText = null) {
  const resolvedTarget = path.resolve(targetDir);
  const realTarget = fs.realpathSync(resolvedTarget);
  const targetPrefix = `${resolvedTarget}${path.sep}`;
  const realTargetPrefix = `${realTarget}${path.sep}`;

  const deletions = [];
  const writes = [];
  const dropped = [];
  const transferred = [];
  const createdPathSet = new Set();
  const createdDirSet = new Set();

  const pathExistsLstat = (absPath) => {
    try {
      fs.lstatSync(absPath);
      return true;
    } catch {
      return false;
    }
  };

  for (const op of fileOps || []) {
    if (!op || typeof op !== 'object' || typeof op.path !== 'string') {
      continue;
    }
    const normalized = canonicalizeRelativeTransferPath(op.path);
    if (!normalized) {
      if (op.path) {
        dropped.push(op.path);
      }
      continue;
    }
    const dstPath = path.resolve(resolvedTarget, normalized);
    const relFromTarget = path.relative(resolvedTarget, dstPath).replaceAll('\\', '/');
    if (
      !dstPath.startsWith(targetPrefix) ||
      relFromTarget !== normalized ||
      !isSafeRelativeTransferPath(relFromTarget)
    ) {
      dropped.push(normalized);
      continue;
    }
    if (op.op === 'delete') {
      deletions.push({ normalized, dstPath });
    } else if (op.op === 'write' && typeof op.contentBase64 === 'string') {
      writes.push({
        normalized,
        dstPath,
        contentBase64: op.contentBase64,
        mode: Number.isInteger(op.mode) ? op.mode & 0o777 : 0o644,
        existedBefore: pathExistsLstat(dstPath),
        missingAncestorsBefore: (() => {
          const missing = [];
          let cur = path.dirname(normalized);
          while (cur && cur !== '.' && cur !== '/') {
            const absDir = path.resolve(resolvedTarget, cur);
            if (!absDir.startsWith(targetPrefix) || pathExistsLstat(absDir)) {
              break;
            }
            missing.push(cur);
            const parent = path.dirname(cur);
            if (parent === cur) {
              break;
            }
            cur = parent;
          }
          return missing;
        })(),
      });
    } else {
      dropped.push(normalized);
    }
  }

  // Phase 1: apply tracked deletions & file-to-directory removals; ignore ONLY confirmed ENOENT.
  for (const { normalized, dstPath } of deletions) {
    let dstStat = null;
    try {
      dstStat = fs.lstatSync(dstPath);
    } catch (err) {
      if (err && err.code === 'ENOENT') {
        continue;
      }
      console.warn(`Failed to inspect deletion target ${normalized}: ${err?.message || err}`);
      dropped.push(normalized);
      continue;
    }

    try {
      if (dstStat.isDirectory()) {
        fs.rmSync(dstPath, { recursive: true, force: true });
      } else {
        fs.rmSync(dstPath, { force: true });
      }
      transferred.push(normalized);
    } catch (err) {
      console.warn(`Failed to delete ${normalized}: ${err?.message || err}`);
      dropped.push(normalized);
    }
  }

  // Phase 2: write approved regular files (re-sanitizing package.json against originalPkgText).
  for (const {
    normalized,
    dstPath,
    contentBase64,
    mode,
    existedBefore,
    missingAncestorsBefore,
  } of writes) {
    try {
      const dstParent = path.dirname(dstPath);
      fs.mkdirSync(dstParent, { recursive: true });
      for (const dirRel of missingAncestorsBefore) {
        if (pathExistsLstat(path.resolve(resolvedTarget, dirRel))) {
          createdDirSet.add(dirRel);
        }
      }
      const realDstParent = fs.realpathSync(dstParent);
      if (realDstParent !== realTarget && !realDstParent.startsWith(realTargetPrefix)) {
        console.log(`Skipping target path resolving outside repo root: ${normalized}`);
        dropped.push(normalized);
        continue;
      }
      const realRelPath = path
        .relative(realTarget, path.join(realDstParent, path.basename(dstPath)))
        .replaceAll('\\', '/');
      if (!isSafeRelativeTransferPath(realRelPath)) {
        console.log(`Skipping target path resolving to protected location: ${normalized}`);
        dropped.push(normalized);
        continue;
      }

      try {
        const dstStat = fs.lstatSync(dstPath);
        if (dstStat.isSymbolicLink() || dstStat.isDirectory()) {
          fs.rmSync(dstPath, { recursive: true, force: true });
        }
      } catch (err) {
        if (!err || err.code !== 'ENOENT') {
          throw err;
        }
      }

      let buf = Buffer.from(contentBase64, 'base64');
      if (realRelPath.toLowerCase() === 'package.json' && originalPkgText !== null) {
        const sanitized = sanitizeProtectedPackageJson(originalPkgText, buf.toString('utf8'));
        buf = Buffer.from(sanitized, 'utf8');
      }

      // Register newly created targets before writeFileSync so even a partial write
      // (e.g., EFBIG / ENOSPC leaving a truncated file on disk) is cleaned up on rollback.
      if (!existedBefore) {
        createdPathSet.add(normalized);
      }
      fs.writeFileSync(dstPath, buf);
      fs.chmodSync(dstPath, mode);
      transferred.push(normalized);
    } catch (err) {
      console.warn(`Failed to write ${normalized}: ${err?.message || err}`);
      dropped.push(normalized);
    }
  }

  return {
    transferred,
    dropped,
    createdPaths: [...createdPathSet],
    createdDirs: [...createdDirSet],
  };
}

export function transferApprovedChangesFromStage(stageDir, targetDir, modifiedPaths) {
  const { fileOps, dropped: collectDropped } = collectBundleFileOps(
    stageDir,
    targetDir,
    modifiedPaths,
  );
  const { transferred, dropped: applyDropped } = applyValidatedFileOps(targetDir, fileOps, null);
  return {
    transferred,
    dropped: [...new Set([...collectDropped, ...applyDropped])],
  };
}

export function syncApprovedChangesFromStage(stageDir, targetDir, modifiedPaths) {
  return transferApprovedChangesFromStage(stageDir, targetDir, modifiedPaths).transferred;
}

export function summarizeVerificationResults(results, fullNativeVerified = false) {
  const list = Array.isArray(results) ? results : [];
  const hasFailed = list.some((step) => step?.status === 'failed');
  const incomplete = list.some((step) => Boolean(step?.deadlineSkipped));
  const passed = !hasFailed && !incomplete;
  return {
    passed,
    incomplete,
    fullNativeVerified: passed && Boolean(fullNativeVerified),
    results: list,
  };
}

export function shouldAdvanceSourceCursor({
  completeHistory,
  codexOk,
  outcomeStatus,
  hasRelevantSourceChanges,
  verificationPassed,
}) {
  return Boolean(
    completeHistory &&
      codexOk &&
      outcomeStatus === 'PORTED' &&
      hasRelevantSourceChanges &&
      verificationPassed,
  );
}

export function shouldOpenAsDraft({ needsAttention, verification }) {
  return Boolean(needsAttention || !verification?.passed || !verification?.fullNativeVerified);
}

function runLocalVerification(
  packageJsonModifiedByAgent,
  baseSha,
  secrets,
  deadlineMs,
  cwd = process.cwd(),
  homeDir = undefined,
) {
  const results = [];
  const verifyEnv = buildVerificationEnv(process.env, { homeDir });
  let pkgScripts = {};
  const pkgFile = path.join(cwd, 'package.json');
  try {
    if (fs.existsSync(pkgFile)) {
      const pkg = JSON.parse(fs.readFileSync(pkgFile, 'utf8'));
      pkgScripts = pkg.scripts || {};
    }
  } catch {
    pkgScripts = {};
  }

  const remainingMs = () =>
    typeof deadlineMs === 'number' ? deadlineMs - Date.now() : VERIFY_TIMEOUT_MS;

  const runStep = (name, cmd, args) => {
    const remaining = remainingMs();
    if (remaining < VERIFY_PUBLISH_RESERVE_MS) {
      results.push({
        name,
        status: 'skipped',
        deadlineSkipped: true,
        output: 'Skipped due to job deadline to reserve time for PR publication',
      });
      return { skipped: true, deadlineSkipped: true, ok: false };
    }
    const stepTimeout = Math.min(VERIFY_TIMEOUT_MS, remaining);
    const res = runCmd(cmd, args, {
      cwd,
      allowFailure: true,
      timeout: stepTimeout,
      env: verifyEnv,
      secrets,
    });
    results.push({
      name,
      status: res.ok ? 'passed' : 'failed',
      output: res.ok ? '' : tailLines(`${res.stderr}\n${res.stdout}`),
    });
    return { skipped: false, deadlineSkipped: false, ok: res.ok, res };
  };

  const installRemaining = remainingMs();
  if (installRemaining < VERIFY_PUBLISH_RESERVE_MS) {
    results.push({
      name: 'bun install',
      status: 'skipped',
      deadlineSkipped: true,
      output: 'Skipped due to job deadline to reserve time for PR publication',
    });
  } else {
    let installRes = runCmd('bun', ['install', '--frozen-lockfile'], {
      cwd,
      allowFailure: true,
      timeout: Math.min(VERIFY_TIMEOUT_MS, installRemaining),
      env: verifyEnv,
      secrets,
    });
    if (!installRes.ok) {
      const retryRemaining = remainingMs();
      if (retryRemaining >= VERIFY_PUBLISH_RESERVE_MS) {
        installRes = runCmd('bun', ['install'], {
          cwd,
          allowFailure: true,
          timeout: Math.min(VERIFY_TIMEOUT_MS, retryRemaining),
          env: verifyEnv,
          secrets,
        });
      }
    }
    results.push({
      name: 'bun install',
      status: installRes.ok ? 'passed' : 'failed',
      output: installRes.ok ? '' : tailLines(`${installRes.stderr}\n${installRes.stdout}`),
    });
  }

  if (!packageJsonModifiedByAgent) {
    for (const filePath of getModifiedPaths(cwd, secrets)) {
      if (LOCKFILE_RE.test(filePath.replace(/\\/g, '/'))) {
        revertPath(filePath, baseSha, secrets, cwd);
      }
    }
  }

  const isMac = process.platform === 'darwin';
  let fullNativeVerified = false;

  if (isMac && pkgScripts.fmt) {
    runStep('bun run fmt', 'bun', ['run', 'fmt']);
  } else {
    if (pkgScripts.prettier) {
      runStep('bun run prettier -- --write', 'bun', ['run', 'prettier', '--', '--write']);
    }
    if (pkgScripts.eslint) {
      runStep('bun run eslint -- --fix', 'bun', ['run', 'eslint', '--', '--fix']);
    }
  }

  if (isMac && pkgScripts.verify) {
    const verifyStep = runStep('bun run verify', 'bun', ['run', 'verify']);
    fullNativeVerified = verifyStep.ok;
  } else {
    const webVerifyScript = pkgScripts['verify:web'] ? 'verify:web' : pkgScripts.build ? 'build' : null;
    if (webVerifyScript) {
      runStep(`bun run ${webVerifyScript}`, 'bun', ['run', webVerifyScript]);
    } else {
      results.push({ name: 'bun run build', status: 'skipped', output: 'No build script in package.json' });
    }
  }

  if (pkgScripts.eslint) {
    runStep('bun run eslint', 'bun', ['run', 'eslint']);
  } else {
    results.push({ name: 'bun run eslint', status: 'skipped', output: 'No eslint script in package.json' });
  }

  return summarizeVerificationResults(results, fullNativeVerified);
}

export function resetWorkingTree(
  baseRef,
  baseSha,
  secrets = [],
  { createdPaths = [], createdDirs = [] } = {},
) {
  const cleanEnv = buildVerificationEnv(process.env);
  const failures = [];
  const checkoutTarget = baseRef === 'HEAD' ? baseSha : baseRef;
  const formatCmdFailure = (res) => res.error || res.stderr.trim() || `status ${res.status}`;
  const repoRoot = path.resolve(process.cwd());
  const repoPrefix = `${repoRoot}${path.sep}`;

  // Remove any action-created files/directories explicitly before & verify after git rollback
  // so files newly written into a directory that becomes re-ignored when .gitignore is restored
  // cannot silently survive `git clean -fd`, while pre-existing ignored files remain untouched.
  const safeCreatedPaths = [...new Set(createdPaths || [])].filter((rel) =>
    isSafeRelativeTransferPath(rel),
  );
  const safeCreatedDirs = [...new Set(createdDirs || [])]
    .filter((rel) => isSafeRelativeTransferPath(rel))
    .sort((a, b) => b.length - a.length || a.localeCompare(b));

  for (const relPath of safeCreatedPaths) {
    const absPath = path.resolve(repoRoot, relPath);
    if (!absPath.startsWith(repoPrefix)) {
      continue;
    }
    try {
      fs.rmSync(absPath, { force: true });
    } catch (err) {
      failures.push(
        `failed to remove action-created path ${relPath}: ${redactSecrets(err?.message || String(err), secrets)}`,
      );
    }
  }
  for (const relDir of safeCreatedDirs) {
    const absDir = path.resolve(repoRoot, relDir);
    if (!absDir.startsWith(repoPrefix)) {
      continue;
    }
    try {
      const st = fs.lstatSync(absDir);
      if (st.isDirectory()) {
        fs.rmdirSync(absDir);
      }
    } catch (err) {
      if (!err || err.code !== 'ENOENT') {
        failures.push(
          `failed to remove action-created directory ${relDir}: ${redactSecrets(err?.message || String(err), secrets)}`,
        );
      }
    }
  }

  const checkoutRes = runCmd('git', [...HARDENED_GIT_ARGS, 'checkout', '--force', checkoutTarget], {
    allowFailure: true,
    env: cleanEnv,
    secrets,
  });
  if (!checkoutRes.ok) {
    failures.push(`git checkout --force ${checkoutTarget}: ${formatCmdFailure(checkoutRes)}`);
  }

  const resetRes = runCmd('git', [...HARDENED_GIT_ARGS, 'reset', '--hard', baseSha], {
    allowFailure: true,
    env: cleanEnv,
    secrets,
  });
  if (!resetRes.ok) {
    failures.push(`git reset --hard ${baseSha}: ${formatCmdFailure(resetRes)}`);
  }

  const cleanRes = runCmd('git', [...HARDENED_GIT_ARGS, 'clean', '-fd'], {
    allowFailure: true,
    env: cleanEnv,
    secrets,
  });
  if (!cleanRes.ok) {
    failures.push(`git clean -fd: ${formatCmdFailure(cleanRes)}`);
  }

  const headRes = runCmd('git', [...HARDENED_GIT_ARGS, 'rev-parse', 'HEAD'], {
    allowFailure: true,
    env: cleanEnv,
    secrets,
  });
  if (!headRes.ok || headRes.stdout.trim() !== baseSha) {
    const actualHead = headRes.ok ? headRes.stdout.trim() : formatCmdFailure(headRes);
    failures.push(`HEAD verification failed (expected ${baseSha}, got ${actualHead})`);
  }

  for (const relPath of safeCreatedPaths) {
    const absPath = path.resolve(repoRoot, relPath);
    if (!absPath.startsWith(repoPrefix)) {
      continue;
    }
    try {
      fs.lstatSync(absPath);
      failures.push(`action-created path still present after cleanup: ${relPath}`);
    } catch (err) {
      if (err && err.code !== 'ENOENT' && err.code !== 'ENOTDIR') {
        failures.push(
          `failed to verify removal of ${relPath}: ${redactSecrets(err?.message || String(err), secrets)}`,
        );
      }
    }
  }
  for (const relDir of safeCreatedDirs) {
    const absDir = path.resolve(repoRoot, relDir);
    if (!absDir.startsWith(repoPrefix)) {
      continue;
    }
    try {
      fs.lstatSync(absDir);
      failures.push(`action-created directory still present after cleanup: ${relDir}`);
    } catch (err) {
      if (err && err.code !== 'ENOENT' && err.code !== 'ENOTDIR') {
        failures.push(
          `failed to verify removal of directory ${relDir}: ${redactSecrets(err?.message || String(err), secrets)}`,
        );
      }
    }
  }

  try {
    const remainingMods = getModifiedPaths(process.cwd(), secrets);
    if (remainingMods.length > 0) {
      failures.push(
        `working tree still dirty (${remainingMods.length} path(s): ${remainingMods.slice(0, 10).join(', ')})`,
      );
    }
  } catch (err) {
    failures.push(`status check failed: ${redactSecrets(err?.message || String(err), secrets)}`);
  }

  if (failures.length > 0) {
    return { ok: false, error: redactSecrets(failures.join('; '), secrets) };
  }
  return { ok: true, error: '' };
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

function formatAmbiguousMixedMergesMarkdown(ambiguousMixedMerges, peerRepo) {
  if (!Array.isArray(ambiguousMixedMerges) || ambiguousMixedMerges.length === 0) {
    return '';
  }
  return ambiguousMixedMerges
    .map(
      (item) =>
        `- [\`${String(item.sha || '').slice(0, 7)}\`](https://github.com/${peerRepo}/commit/${item.sha}) ${item.subject || '(merge commit)'} (\`${(item.files || []).join(', ')}\`)`,
    )
    .join('\n');
}

function writeGithubOutput(key, value) {
  const outputPath = process.env.GITHUB_OUTPUT;
  if (!outputPath) {
    return;
  }
  try {
    fs.appendFileSync(outputPath, `${key}=${value}\n`, 'utf8');
  } catch {
    // Non-fatal outside GitHub Actions.
  }
}

export function buildPrBody({
  peer,
  peerHeadSha,
  candidateCommits,
  outcome,
  verification,
  codexRes,
  isCursorOnly = false,
  cursorAdvanced = true,
  hasRelevantSourceChanges = true,
  ambiguousMixedMerges = [],
}) {
  const shortSha = peerHeadSha.slice(0, 7);
  const statusEmoji = {
    passed: '✅',
    failed: '❌',
    skipped: '⏭️',
  };

  const verifyLines = verification.results
    .map((item) => {
      const suffix =
        item.status === 'skipped' && item.output ? ` (${item.output})` : '';
      return `- ${statusEmoji[item.status] || 'ℹ️'} \`${item.name}\`: **${item.status}**${suffix}`;
    })
    .join('\n');

  const failureDetails = verification.results
    .filter((item) => item.status === 'failed' && item.output)
    .map((item) => `<details>\n<summary>${item.name} output</summary>\n\n\`\`\`\n${item.output}\n\`\`\`\n</details>`)
    .join('\n\n');

  const codexNotice = codexRes && !codexRes.ok
    ? `> ⚠️ Codex exited with status ${codexRes.status ?? 'unknown'}${codexRes.timedOut ? ' (timed out)' : ''}; this PR is opened as a draft for manual review.`
    : '';

  const hasNotApplicableConflict = !isCursorOnly && outcome?.status === 'NOT_APPLICABLE';
  const hasPortedWithoutSourceConflict =
    !isCursorOnly && outcome?.status === 'PORTED' && hasRelevantSourceChanges === false;
  const conflictNotice = hasNotApplicableConflict
    ? `> ⚠️ Conflicting agent outcome: Codex reported \`NOT_APPLICABLE\`, yet the working tree contains repository changes. This PR is opened as a draft with \`needs-attention\` for manual review.`
    : hasPortedWithoutSourceConflict
      ? `> ⚠️ Conflicting agent outcome: Codex reported \`PORTED\`, yet no relevant plugin source files were modified (only non-source files changed). This PR is opened as a draft with \`needs-attention\` and the sync cursor was preserved.`
      : '';

  const incompleteHistoryNotice = !cursorAdvanced
    ? `> ⚠️ Sync cursor preserved: \`.github/sibling-sync.json\` was intentionally **not** advanced because one or more safety gates were not satisfied (complete peer history, clean Codex \`PORTED\` exit, relevant source file changes, and passing/complete local verification). Please review before updating the cursor.`
    : '';

  const whatLine = isCursorOnly
    ? `Record [${peer.peerRepo}@${shortSha}](https://github.com/${peer.peerRepo}/commit/${peerHeadSha}) as reviewed (\`NOT_APPLICABLE\`) in \`.github/sibling-sync.json\` with no plugin source changes.`
    : cursorAdvanced
      ? `Backport applicable shared-scope fixes/improvements from [${peer.peerRepo}@${shortSha}](https://github.com/${peer.peerRepo}/commit/${peerHeadSha}) and advance \`.github/sibling-sync.json\`.`
      : `Backport applicable shared-scope fixes/improvements from [${peer.peerRepo}@${shortSha}](https://github.com/${peer.peerRepo}/commit/${peerHeadSha}) (cursor preserved for manual verification).`;

  const whyLine = isCursorOnly
    ? `Codex verified that the candidate peer commits do not apply to this repository's shared scope (${outcome.message || 'no applicable changes'}). Persisting the cursor prevents repeated daily AI runs on the same commits.`
    : `Keep shared native/TypeScript behavior aligned with sibling plugin \`${peer.peerPlugin || peer.peerRepo}\` while respecting this plugin's scope boundaries.`;

  const howLines = [
    `- **Outcome:** \`${outcome.status}\``,
    `- **Summary:** ${outcome.message || 'No summary message provided.'}`,
    cursorAdvanced
      ? `- Updated \`.github/sibling-sync.json\` \`lastReviewedPeerSha\` to \`${peerHeadSha}\`.`
      : `- Preserved existing \`.github/sibling-sync.json\` \`lastReviewedPeerSha\` pending manual review.`,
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
  if (conflictNotice) {
    lines.push('', conflictNotice);
  }
  if (incompleteHistoryNotice) {
    lines.push('', incompleteHistoryNotice);
  }

  const ambiguousMarkdown = formatAmbiguousMixedMergesMarkdown(ambiguousMixedMerges, peer.peerRepo);
  if (ambiguousMarkdown) {
    lines.push(
      '',
      '### Ambiguous Mixed-Merge Files (Manual Review Required)',
      'The following overlapping file(s) were omitted from automated diffing because both an excluded origin backport and an independent change or conflict resolution touched them; the sync cursor was preserved:',
      ambiguousMarkdown,
    );
  }

  lines.push(
    '',
    '### Candidate Peer Commits',
    formatCommitMarkdownList(candidateCommits, peer.peerRepo),
    '',
    '## Testing',
    verifyLines ||
      (isCursorOnly
        ? '- ⏭️ No local JS/TS build or lint checks needed for cursor-only update.'
        : '- ⏭️ Local JS/TS build and lint checks were not run.'),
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

export function publishActionBundle(
  bundleDir,
  { config, configPath, ghRepo, prBaseBranch, baseRef, baseSha: initialBaseSha, gitAuthArgs, secrets },
) {
  const manifestPath = path.join(bundleDir, 'manifest.json');
  if (!fs.existsSync(manifestPath)) {
    console.log(`No publication bundle manifest found at ${manifestPath}; nothing to publish.`);
    return { publishedCount: 0, applyFailures: [] };
  }

  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  const actions = Array.isArray(manifest?.actions) ? manifest.actions : [];
  if (actions.length === 0) {
    console.log('Publication bundle contains 0 actions.');
    return { publishedCount: 0, applyFailures: [] };
  }

  const preExistingMods = getModifiedPaths(process.cwd(), secrets);
  if (preExistingMods.length > 0) {
    throw new Error(
      `Refusing to mutate dirty working tree (${preExistingMods.length} uncommitted path(s): ${preExistingMods.slice(0, 10).join(', ')}). Commit or stash local changes first.`,
    );
  }

  const baseSha = initialBaseSha;
  const commitEnv = buildVerificationEnv(process.env);
  const pushRemote = `https://github.com/${ghRepo}.git`;
  const originalPkgText = fs.existsSync('package.json')
    ? fs.readFileSync('package.json', 'utf8')
    : null;
  let publishedCount = 0;
  const applyFailures = [];
  let pendingCleanupError = null;

  ensureLabels(ghRepo, secrets);

  for (const action of actions) {
    if (pendingCleanupError) {
      throw pendingCleanupError;
    }
    if (!action || typeof action !== 'object') {
      continue;
    }

    const peerRepo = typeof action.peerRepo === 'string' ? action.peerRepo.trim() : '';
    const peerHeadSha = typeof action.peerHeadSha === 'string' ? action.peerHeadSha.trim() : '';
    const peer = config.peers.find((entry) => entry.peerRepo.toLowerCase() === peerRepo.toLowerCase());
    if (!peer || !SHA_PATTERN.test(peerHeadSha)) {
      console.warn(`Skipping untrusted bundle action for peer=${peerRepo} sha=${peerHeadSha}`);
      continue;
    }

    const shortSha = peerHeadSha.slice(0, 7);
    const { backportBranch, cursorBranch } = buildSyncBranchNames(
      peer.peerRepo,
      peerHeadSha,
      prBaseBranch,
    );

    if (action.type === 'needs-attention-issue') {
      const title =
        typeof action.title === 'string' && action.title.trim()
          ? action.title.trim()
          : `Manual sibling backport review needed from ${peer.peerRepo}`;
      const body = typeof action.body === 'string' ? action.body : '';
      const issueRes = upsertNeedsAttentionIssue({
        ghRepo,
        peerRepo: peer.peerRepo,
        peerHeadSha,
        title,
        body,
        secrets,
      });
      console.log(`Published needs-attention issue for ${peer.peerRepo}@${shortSha}: ${issueRes.url || 'summary'}`);
      publishedCount += 1;
      continue;
    }

    if (action.baseSha !== initialBaseSha || action.prBaseBranch !== prBaseBranch) {
      console.warn(
        `Skipping bundle action for ${peer.peerRepo}@${shortSha}: checkout base mismatch (expected ${initialBaseSha} on ${prBaseBranch}, bundle had ${action.baseSha} on ${action.prBaseBranch}).`,
      );
      continue;
    }

    const duplicatePr = findOpenBackportPr(
      ghRepo,
      prBaseBranch,
      peer.peerRepo,
      peerHeadSha,
      backportBranch,
      cursorBranch,
      secrets,
    );
    if (duplicatePr) {
      console.log(
        `Skipping ${peer.peerRepo}@${shortSha} in publish: open PR #${duplicatePr.number} already exists (${duplicatePr.url}).`,
      );
      appendStepSummary(
        `- **${peer.peerRepo}** (\`${shortSha}\`): Open backport PR already exists ([#${duplicatePr.number}](${duplicatePr.url})).`,
      );
      continue;
    }

    let touched = false;
    let skipFinallyReset = false;
    let actionError = null;
    let actionCreatedPaths = [];
    let actionCreatedDirs = [];
    try {
      if (action.type === 'cursor-update') {
        if (action.completeHistory !== true || action.outcome?.status !== 'NOT_APPLICABLE') {
          console.warn(
            `Skipping cursor-update for ${peer.peerRepo}@${shortSha}: missing completeHistory/NOT_APPLICABLE review evidence.`,
          );
          continue;
        }
        // Always route cursor updates from the unprivileged prepare job through a reviewed PR
        // (never direct-pushing to the base branch without human review).
        touched = true;
        const preReset = resetWorkingTree(baseRef, baseSha, secrets);
        if (!preReset.ok) {
          skipFinallyReset = true;
          throw new Error(
            `Failed to reset checkout to ${baseRef}@${baseSha} before publishing ${peer.peerRepo}@${shortSha}: ${preReset.error}`,
          );
        }
        const updatedCursorConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
        const cursorPeerEntry = updatedCursorConfig.peers.find(
          (entry) => entry.peerRepo.toLowerCase() === peer.peerRepo.toLowerCase(),
        );
        if (cursorPeerEntry) {
          cursorPeerEntry.lastReviewedPeerSha = peerHeadSha;
          cursorPeerEntry.recordedAt = new Date().toISOString();
          fs.writeFileSync(configPath, `${JSON.stringify(updatedCursorConfig, null, 2)}\n`, 'utf8');
        }

        const prCursorCommitMsg = buildCursorCommitMessage(peer.peerRepo, peerHeadSha, {
          skipCi: false,
        });
        runCmd('git', [...HARDENED_GIT_ARGS, 'checkout', '-B', cursorBranch], {
          env: commitEnv,
          secrets,
        });
        runCmd('git', [...HARDENED_GIT_ARGS, 'add', '--', configPath], {
          env: commitEnv,
          secrets,
        });
        runCmd('git', [...HARDENED_GIT_ARGS, 'commit', '--no-verify', '-m', prCursorCommitMsg], {
          env: commitEnv,
          secrets,
        });
        runCmd(
          'git',
          [
            ...HARDENED_GIT_ARGS,
            ...gitAuthArgs,
            'push',
            '--no-verify',
            '--force',
            pushRemote,
            `HEAD:refs/heads/${cursorBranch}`,
          ],
          { secrets },
        );
        const cursorPrTitle = `chore(sync): mark ${peer.peerRepo}@${shortSha} reviewed (not applicable)`;
        const cursorPrBody = buildPrBody({
          peer,
          peerHeadSha,
          candidateCommits: Array.isArray(action.candidateCommits) ? action.candidateCommits : [],
          outcome: action.outcome || { status: 'NOT_APPLICABLE', message: '' },
          verification: { passed: true, results: [] },
          codexRes: { ok: true, status: 0, timedOut: false },
          isCursorOnly: true,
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
          `- **${peer.peerRepo}** (\`${shortSha}\`): \`NOT_APPLICABLE\` — opened reviewed cursor PR ${cursorPrUrl} (${action.outcome?.message || 'No applicable changes.'}).`,
        );
        publishedCount += 1;
        continue;
      }

      if (action.type === 'backport-pr') {
        touched = true;
        const preReset = resetWorkingTree(baseRef, baseSha, secrets);
        if (!preReset.ok) {
          skipFinallyReset = true;
          throw new Error(
            `Failed to reset checkout to ${baseRef}@${baseSha} before publishing ${peer.peerRepo}@${shortSha}: ${preReset.error}`,
          );
        }

        const applyRes = applyValidatedFileOps(
          process.cwd(),
          Array.isArray(action.fileOps) ? action.fileOps : [],
          originalPkgText,
        );
        actionCreatedPaths = applyRes.createdPaths || [];
        actionCreatedDirs = applyRes.createdDirs || [];
        if (applyRes.dropped.length > 0) {
          // Abort publication cleanly on any partial apply failure (e.g., disk full or permission error)
          // so a deletion half is never committed without its replacement. Confirm cleanup BEFORE
          // reporting that the checkout was discarded or continuing to any subsequent action.
          const cleanupRes = resetWorkingTree(baseRef, baseSha, secrets, {
            createdPaths: actionCreatedPaths,
            createdDirs: actionCreatedDirs,
          });
          skipFinallyReset = true;
          applyFailures.push({
            peerRepo: peer.peerRepo,
            peerHeadSha,
            dropped: applyRes.dropped,
            cleanupOk: cleanupRes.ok,
            cleanupError: cleanupRes.error || null,
          });
          if (!cleanupRes.ok) {
            const msg = `Aborting publication for ${peer.peerRepo}@${shortSha}: failed/dropped path(s) while applying validated patch (${applyRes.dropped.join(', ')}), and checkout cleanup failed (${cleanupRes.error}). The checkout may still contain part of the patch; stopped processing further actions.`;
            console.error(msg);
            appendStepSummary(
              `- **${peer.peerRepo}** (\`${shortSha}\`): ❌ Aborted publication because patch application failed on \`${applyRes.dropped.join(', ')}\`, and checkout cleanup failed (\`${cleanupRes.error}\`) — **the checkout may still contain part of the patch**; stopped processing further actions (cursor preserved).`,
            );
            throw new Error(msg);
          }
          console.error(
            `Aborting publication for ${peer.peerRepo}@${shortSha}: failed/dropped path(s) while applying validated patch: ${applyRes.dropped.join(', ')} (checkout cleanup confirmed).`,
          );
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): ❌ Aborted publication because patch application failed on: \`${applyRes.dropped.join(', ')}\` (checkout discarded; cursor preserved).`,
          );
          continue;
        }
        revertDisallowedEdits(originalPkgText, baseSha, secrets);

        const verification = action.verification || {
          passed: false,
          fullNativeVerified: false,
          results: [],
        };

        runCmd('git', [...HARDENED_GIT_ARGS, 'checkout', '-B', backportBranch], {
          env: commitEnv,
          secrets,
        });
        runCmd('git', [...HARDENED_GIT_ARGS, 'add', '-A'], { env: commitEnv, secrets });

        const stagedDiffPaths = getStagedDiffPaths(process.cwd(), baseSha, secrets);
        if (stagedDiffPaths.length === 0) {
          console.log(
            `${peer.peerRepo}@${shortSha}: No staged diff remained after applying validated bundle.`,
          );
          continue;
        }

        const hasStagedRelevantSource = stagedDiffPaths.some((filePath) =>
          isRelevantSourcePath(filePath),
        );
        const outcome = action.outcome || { status: 'UNKNOWN', message: '' };
        const codexRes = action.codexRes || { ok: false, status: null, timedOut: false };
        const completeHistory = Boolean(action.completeHistory);

        const canAdvanceSourceCursor = shouldAdvanceSourceCursor({
          completeHistory,
          codexOk: Boolean(codexRes.ok),
          outcomeStatus: outcome.status,
          hasRelevantSourceChanges: hasStagedRelevantSource,
          verificationPassed: Boolean(verification.passed),
        });
        let cursorAdvanced = false;
        if (canAdvanceSourceCursor) {
          const updatedConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
          const peerEntry = updatedConfig.peers.find(
            (entry) => entry.peerRepo.toLowerCase() === peer.peerRepo.toLowerCase(),
          );
          if (peerEntry) {
            peerEntry.lastReviewedPeerSha = peerHeadSha;
            peerEntry.recordedAt = new Date().toISOString();
            fs.writeFileSync(configPath, `${JSON.stringify(updatedConfig, null, 2)}\n`, 'utf8');
            runCmd('git', [...HARDENED_GIT_ARGS, 'add', '--', configPath], {
              env: commitEnv,
              secrets,
            });
            cursorAdvanced = true;
          }
        }

        const hasConflictingOutcome =
          outcome.status === 'NOT_APPLICABLE' ||
          (outcome.status === 'PORTED' && !hasStagedRelevantSource);
        const needsAttention =
          !verification.passed ||
          outcome.status === 'NEEDS_MANUAL' ||
          hasConflictingOutcome ||
          !completeHistory ||
          !codexRes.ok;
        const openAsDraft = shouldOpenAsDraft({ needsAttention, verification });

        const commitMessage = [
          `chore(sync): backport changes from ${peer.peerRepo}@${shortSha}`,
          '',
          `Sibling-Backport-Source: ${peer.peerRepo}@${peerHeadSha}`,
        ].join('\n');

        runCmd('git', [...HARDENED_GIT_ARGS, 'commit', '--no-verify', '-m', commitMessage], {
          env: commitEnv,
          secrets,
        });
        runCmd(
          'git',
          [
            ...HARDENED_GIT_ARGS,
            ...gitAuthArgs,
            'push',
            '--no-verify',
            '--force',
            pushRemote,
            `HEAD:refs/heads/${backportBranch}`,
          ],
          { secrets },
        );

        const prTitle = `chore(sync): backport changes from ${peer.peerRepo}@${shortSha}`;
        const prBody = buildPrBody({
          peer,
          peerHeadSha,
          candidateCommits: Array.isArray(action.candidateCommits) ? action.candidateCommits : [],
          outcome,
          verification,
          codexRes,
          isCursorOnly: false,
          cursorAdvanced,
          hasRelevantSourceChanges: hasStagedRelevantSource,
          ambiguousMixedMerges: Array.isArray(action.ambiguousMixedMerges)
            ? action.ambiguousMixedMerges
            : [],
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
          backportBranch,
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
        publishedCount += 1;
      }
    } catch (err) {
      actionError = err;
      throw err;
    } finally {
      if (touched && !skipFinallyReset) {
        const cleanupRes = resetWorkingTree(baseRef, baseSha, secrets, {
          createdPaths: actionCreatedPaths,
          createdDirs: actionCreatedDirs,
        });
        if (!cleanupRes.ok) {
          const cleanupMsg = `Checkout cleanup failed after processing ${peer.peerRepo}@${shortSha}: ${cleanupRes.error}. The checkout may still contain part of the patch.`;
          console.error(cleanupMsg);
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): ❌ Checkout cleanup failed (\`${cleanupRes.error}\`) — **the checkout may still contain part of the patch**; stopped processing further actions.`,
          );
          if (!actionError) {
            pendingCleanupError = new Error(cleanupMsg);
          }
        }
      }
    }
    if (pendingCleanupError) {
      throw pendingCleanupError;
    }
  }

  if (pendingCleanupError) {
    throw pendingCleanupError;
  }

  return { publishedCount, applyFailures };
}

function assertNoPublishApplyFailures(publishRes) {
  const failures = Array.isArray(publishRes?.applyFailures) ? publishRes.applyFailures : [];
  if (failures.length === 0) {
    return;
  }
  const summary = failures
    .map(
      (item) =>
        `${item.peerRepo}@${String(item.peerHeadSha || '').slice(0, 7)} (${(item.dropped || []).join(', ')})`,
    )
    .join('; ');
  throw new Error(
    `Publication failed to apply prepared patch for ${failures.length} action(s): ${summary}`,
  );
}

export async function main() {
  const jobDeadlineMs = Date.now() + JOB_BUDGET_MS;
  const configPath = process.env.SIBLING_SYNC_CONFIG || DEFAULT_CONFIG_PATH;
  if (!fs.existsSync(configPath)) {
    throw new Error(`Configuration file not found: ${configPath}`);
  }

  const rawConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
  const config = validateConfig(rawConfig);

  const syncMode = (process.env.SYNC_MODE || 'all').trim().toLowerCase();
  const ghRepo = (process.env.GITHUB_REPOSITORY || config.selfRepo).trim();
  const ghPat = (process.env.GH_PAT || process.env.GH_TOKEN || '').trim();
  const openaiApiKey = (process.env.OPENAI_API_KEY || '').trim();
  const dryRun = String(process.env.DRY_RUN || 'false').toLowerCase() === 'true';
  const peerFilter = (process.env.PEER_FILTER || '').trim().toLowerCase();
  const model = (process.env.BACKPORT_MODEL || DEFAULT_MODEL).trim() || DEFAULT_MODEL;
  const { args: gitAuthArgs, extraSecrets } = buildGitAuthArgs(ghPat);
  const secrets = [ghPat, openaiApiKey, ...extraSecrets].filter(Boolean);

  if (!dryRun && syncMode !== 'prepare') {
    ensureGitIdentity();
    scrubRepoGitCredentials(process.cwd(), secrets);
  }

  const baseRef = runCmd('git', ['rev-parse', '--abbrev-ref', 'HEAD'], { secrets }).stdout.trim();
  const baseSha = runCmd('git', ['rev-parse', 'HEAD'], { secrets }).stdout.trim();
  const prBaseBranch = baseRef && baseRef !== 'HEAD' ? baseRef : 'main';

  if (syncMode === 'publish') {
    const bundleInputDir = (process.env.BUNDLE_INPUT_DIR || '').trim();
    if (!bundleInputDir) {
      throw new Error('SYNC_MODE=publish requires BUNDLE_INPUT_DIR.');
    }
    appendStepSummary(`## Sibling Backport Publish (\`${ghRepo}\`)\n`);
    const publishRes = publishActionBundle(bundleInputDir, {
      config,
      configPath,
      ghRepo,
      prBaseBranch,
      baseRef,
      baseSha,
      gitAuthArgs,
      secrets,
    });
    assertNoPublishApplyFailures(publishRes);
    return;
  }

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
    writeGithubOutput('has_actions', 'false');
    writeGithubOutput('prepare_failed', 'false');
    return;
  }

  appendStepSummary(`## Sibling Backport Sync (\`${ghRepo}\`)\n`);

  let codexInstalled = false;
  const tmpBase = process.env.RUNNER_TEMP || os.tmpdir();
  const bundleDir =
    (process.env.BUNDLE_OUTPUT_DIR || '').trim() ||
    fs.mkdtempSync(path.join(tmpBase, 'sibling-backport-bundle-'));
  const cleanupLocalBundle = !process.env.BUNDLE_OUTPUT_DIR;
  const pendingActions = [];
  let deferredInstallError = null;

  try {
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

        const { commits, rangeBase, mode, completeHistory: rawCompleteHistory } = collectPeerCommits(
          peerDir,
          peer,
          peerBranch,
          gitAuthArgs,
          secrets,
        );
        const filterDiagnostics = { ambiguousMixedMerges: [] };
        const candidateCommits = filterCandidateCommits(commits, config.selfRepo, filterDiagnostics);
        const hasAmbiguousMixedMerge = filterDiagnostics.ambiguousMixedMerges.length > 0;
        const completeHistory = rawCompleteHistory && !hasAmbiguousMixedMerge;
        const ambiguousMarkdown = formatAmbiguousMixedMergesMarkdown(
          filterDiagnostics.ambiguousMixedMerges,
          peer.peerRepo,
        );

        if (candidateCommits.length === 0) {
          if (hasAmbiguousMixedMerge && !dryRun) {
            pendingActions.push({
              type: 'needs-attention-issue',
              peerRepo: peer.peerRepo,
              peerHeadSha,
              baseSha,
              prBaseBranch,
              title: `Manual sibling backport review needed from ${peer.peerRepo}`,
              body: [
                `Peer: \`${peer.peerRepo}\``,
                `Peer HEAD: \`${peerHeadSha}\``,
                '',
                'A mixed merge commit touched the same file(s) in both an excluded origin backport and an independent change/conflict resolution. Because these overlapping edits cannot be separated automatically without risking ping-pong loops or merge-discarded hunks, manual review is required and the sync cursor was preserved.',
                '',
                '### Ambiguous Mixed-Merge Files',
                ambiguousMarkdown,
              ].join('\n'),
            });
            continue;
          }
          if (!rawCompleteHistory) {
            const truncatedMerges = commits.filter((c) => c.sideHistoryTruncated).length;
            const reason =
              truncatedMerges > 0
                ? `incomplete history coverage (${truncatedMerges} merge commit(s) had truncated side-branch history after unshallow attempt; mode=${mode})`
                : `incomplete history coverage (mode=${mode})`;
            console.warn(
              `${peer.peerRepo}@${shortSha}: ${reason}; 0 safe candidate commits admitted and sync cursor preserved.`,
            );
            appendStepSummary(
              `- **${peer.peerRepo}** (\`${shortSha}\`): ⚠️ ${reason} — 0 safe candidate commits admitted; sync cursor preserved (0 AI tokens).`,
            );
            continue;
          }
          if (hasAmbiguousMixedMerge) {
            console.warn(
              `${peer.peerRepo}@${shortSha}: [DRY RUN] ${filterDiagnostics.ambiguousMixedMerges.length} ambiguous mixed-merge file overlap(s) require manual review; sync cursor preserved.`,
            );
            appendStepSummary(
              [
                `### [DRY RUN] ${peer.peerRepo} (\`${shortSha}\`)`,
                '⚠️ Ambiguous mixed-merge file overlap(s) require manual review; sync cursor preserved:',
                ambiguousMarkdown,
              ].join('\n'),
            );
            continue;
          }
          console.log(
            `${peer.peerRepo}@${shortSha}: 0 relevant source commits (${commits.length} total scanned via ${mode}, 0 AI tokens).`,
          );
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): 0 relevant source commits (${commits.length} total scanned; 0 AI tokens).`,
          );
          continue;
        }

        const { backportBranch: branchName, cursorBranch } = buildSyncBranchNames(
          peer.peerRepo,
          peerHeadSha,
          prBaseBranch,
        );

        const duplicatePr = findOpenBackportPr(
          ghRepo,
          prBaseBranch,
          peer.peerRepo,
          peerHeadSha,
          branchName,
          cursorBranch,
          secrets,
        );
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
          const dryRunLines = [
            `### [DRY RUN] ${peer.peerRepo} (\`${shortSha}\`)`,
            `Found **${candidateCommits.length}** candidate commit(s):`,
            formatCommitMarkdownList(candidateCommits, peer.peerRepo),
          ];
          if (ambiguousMarkdown) {
            dryRunLines.push(
              '',
              '⚠️ **Ambiguous Mixed-Merge Files (omitted for manual review; cursor preserved):**',
              ambiguousMarkdown,
            );
          }
          appendStepSummary(dryRunLines.join('\n'));
          continue;
        }

        if (!openaiApiKey) {
          pendingActions.push({
            type: 'needs-attention-issue',
            peerRepo: peer.peerRepo,
            peerHeadSha,
            baseSha,
            prBaseBranch,
            title: `Sibling backport needed from ${peer.peerRepo} (OPENAI_API_TOKEN missing)`,
            body: [
              `Peer: \`${peer.peerRepo}\``,
              `Peer HEAD: \`${peerHeadSha}\``,
              '',
              '`OPENAI_API_TOKEN` is not configured in this repository/organization, so automated AI backporting could not run.',
              '',
              '### Candidate Commits',
              formatCommitMarkdownList(candidateCommits, peer.peerRepo),
            ].join('\n'),
          });
          console.log(`OPENAI_API_KEY missing for ${peer.peerRepo}@${shortSha}; queued needs-attention issue.`);
          continue;
        }

        if (jobDeadlineMs - Date.now() < CODEX_LAUNCH_RESERVE_MS) {
          console.log(`Skipping ${peer.peerRepo}@${shortSha}: insufficient job time budget remaining.`);
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): Skipped to stay within the 10-minute job budget.`,
          );
          break;
        }

        const diffDiagnostics = { failedPatchCommits: [] };
        const diffText = await collectRelevantDiff(
          peerDir,
          rangeBase,
          peerHeadSha,
          candidateCommits,
          secrets,
          diffDiagnostics,
          jobDeadlineMs,
        );
        const hasPatchCollectionFailure = diffDiagnostics.failedPatchCommits.length > 0;
        const effectiveCompleteHistory = completeHistory && !hasPatchCollectionFailure;
        const prompt = buildBackportPrompt({
          config,
          peer,
          candidateCommits,
          diffText,
          peerDir,
        });

        const preExistingMods = getModifiedPaths(process.cwd(), secrets);
        if (preExistingMods.length > 0) {
          throw new Error(
            `Refusing to mutate dirty working tree (${preExistingMods.length} uncommitted path(s): ${preExistingMods.slice(0, 10).join(', ')}). Commit or stash local changes first.`,
          );
        }

        if (!codexInstalled) {
          const installBudgetMs = jobDeadlineMs - Date.now() - CODEX_LAUNCH_RESERVE_MS;
          if (installBudgetMs <= 0) {
            console.log(
              `Skipping ${peer.peerRepo}@${shortSha}: insufficient job time budget remaining for Codex install.`,
            );
            appendStepSummary(
              `- **${peer.peerRepo}** (\`${shortSha}\`): Skipped to stay within the 10-minute job budget.`,
            );
            break;
          }
          console.log('Installing @openai/codex via bun...');
          const installTimeoutMs = Math.min(VERIFY_TIMEOUT_MS, installBudgetMs);
          const installRes = runCmd('bun', ['add', '-g', '@openai/codex'], {
            allowFailure: true,
            timeout: installTimeoutMs,
            env: buildVerificationEnv(process.env),
            secrets,
          });
          if (!installRes.ok) {
            const budgetExhausted = jobDeadlineMs - Date.now() <= CODEX_LAUNCH_RESERVE_MS;
            if (installRes.timedOut && budgetExhausted) {
              console.log(
                `Skipping ${peer.peerRepo}@${shortSha}: Codex install consumed remaining job time budget.`,
              );
              appendStepSummary(
                `- **${peer.peerRepo}** (\`${shortSha}\`): Skipped because Codex install consumed the remaining job time budget.`,
              );
              break;
            }
            const detail = redactSecrets(
              [installRes.error, installRes.stderr.trim(), installRes.stdout.trim()]
                .filter(Boolean)
                .join('\n'),
              secrets,
            );
            const installErrMsg = `Command failed (bun add -g @openai/codex): ${detail}`;
            console.error(installErrMsg);
            appendStepSummary(
              `- **${peer.peerRepo}** (\`${shortSha}\`): ❌ Codex install failed (${detail || 'timed out before job budget was exhausted'}).`,
            );
            // Defer throwing until after any already-queued actions are written to manifest.json.
            deferredInstallError = new Error(installErrMsg);
            break;
          }
          codexInstalled = true;
        }

        const originalPkgText = fs.existsSync('package.json')
          ? fs.readFileSync('package.json', 'utf8')
          : null;

        // Scrub any persisted Git credentials from both checkouts before creating the isolated stage.
        scrubRepoGitCredentials(peerDir, secrets);
        scrubRepoGitCredentials(process.cwd(), secrets);

        const stageDir = path.join(runTmpDir, 'stage-repo');
        const stageHome = path.join(runTmpDir, 'stage-home');
        fs.mkdirSync(path.join(stageHome, '.config'), { recursive: true });
        fs.mkdirSync(path.join(stageHome, '.cache'), { recursive: true });
        fs.mkdirSync(path.join(stageHome, '.codex'), { recursive: true });
        createIsolatedStageRepo(process.cwd(), baseSha, stageDir, secrets);

        const remainingBeforeCodexMs = jobDeadlineMs - Date.now();
        if (remainingBeforeCodexMs < CODEX_LAUNCH_RESERVE_MS) {
          console.log(
            `Skipping ${peer.peerRepo}@${shortSha}: insufficient job time budget remaining before Codex launch.`,
          );
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): Skipped to stay within the 10-minute job budget.`,
          );
          break;
        }

        const { bin: codexBin, bunBinDir } = resolveCodexBinary();
        const codexEnv = buildCodexEnv(process.env, openaiApiKey, bunBinDir, { homeDir: stageHome });
        const codexTimeoutMs = Math.min(
          CODEX_TIMEOUT_MS,
          remainingBeforeCodexMs - CODEX_POST_RESERVE_MS,
        );

        console.log(`Running Codex (${model}) for ${peer.peerRepo}@${shortSha}...`);
        const codexRes = runCmd(
          codexBin,
          buildCodexExecArgs({ model, peerDir, outFile }),
          {
            cwd: stageDir,
            allowFailure: true,
            timeout: codexTimeoutMs,
            input: prompt,
            env: codexEnv,
            secrets,
          },
        );

        const rawLastMessage = fs.existsSync(outFile)
          ? fs.readFileSync(outFile, 'utf8')
          : codexRes.stdout;
        const lastMessage = redactSecrets(rawLastMessage, secrets);
        const outcome = parseAgentOutcome(lastMessage);

        revertDisallowedEdits(originalPkgText, baseSha, secrets, stageDir);

        const modifiedAfterAgent = getModifiedPaths(stageDir, secrets);
        const hasRelevantSourceChanges = modifiedAfterAgent.some((filePath) =>
          isRelevantSourcePath(filePath),
        );
        const pkgModifiedByAgent = modifiedAfterAgent.some(
          (filePath) => filePath.replace(/\\/g, '/') === 'package.json',
        );

        if (codexRes.ok && outcome.status === 'NOT_APPLICABLE' && !hasRelevantSourceChanges) {
          if (!effectiveCompleteHistory) {
            console.log(
              `${peer.peerRepo}@${shortSha}: NOT_APPLICABLE (${outcome.message}), but history/patch coverage was incomplete (${mode}); leaving .github/sibling-sync.json cursor unchanged.`,
            );
            appendStepSummary(
              `- **${peer.peerRepo}** (\`${shortSha}\`): \`NOT_APPLICABLE\` (${outcome.message || 'No applicable changes.'}) — incomplete history/patch coverage (\`${mode}\`); cursor left unchanged.`,
            );
            continue;
          }

          console.log(`${peer.peerRepo}@${shortSha}: NOT_APPLICABLE — ${outcome.message}`);
          pendingActions.push({
            type: 'cursor-update',
            peerRepo: peer.peerRepo,
            peerHeadSha,
            baseSha,
            prBaseBranch,
            completeHistory: true,
            candidateCommits,
            outcome,
          });
          continue;
        }

        if (modifiedAfterAgent.length === 0) {
          if (outcome.status === 'NEEDS_MANUAL') {
            pendingActions.push({
              type: 'needs-attention-issue',
              peerRepo: peer.peerRepo,
              peerHeadSha,
              baseSha,
              prBaseBranch,
              title: `Manual sibling backport needed from ${peer.peerRepo}`,
              body: [
                `Peer: \`${peer.peerRepo}\``,
                `Peer HEAD: \`${peerHeadSha}\``,
                '',
                `Codex flagged this sync as \`NEEDS_MANUAL\`: ${outcome.message || 'Manual intervention required.'}`,
                '',
                '### Candidate Commits',
                formatCommitMarkdownList(candidateCommits, peer.peerRepo),
              ].join('\n'),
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

        // Transfer ONLY the approved regular-file patch into a fresh isolated verification checkout
        // so checks run on the exact approved patch (with any untrusted symlinks already excluded).
        const verifyDir = path.join(runTmpDir, 'verify-repo');
        createIsolatedStageRepo(process.cwd(), baseSha, verifyDir, secrets);
        const preVerifyTransfer = transferApprovedChangesFromStage(
          stageDir,
          verifyDir,
          modifiedAfterAgent,
        );
        if (preVerifyTransfer.transferred.length === 0) {
          console.log(
            `${peer.peerRepo}@${shortSha}: No approved regular-file changes remained after stage sanitization.`,
          );
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): No approved regular-file changes remained after stage sanitization.`,
          );
          continue;
        }

        let verification = runLocalVerification(
          pkgModifiedByAgent,
          baseSha,
          secrets,
          jobDeadlineMs,
          verifyDir,
          stageHome,
        );
        // Re-enforce protected path & package.json invariants after verification/formatting.
        revertDisallowedEdits(originalPkgText, baseSha, secrets, verifyDir);

        const finalVerifyModified = getModifiedPaths(verifyDir, secrets);
        const bundleOps = collectBundleFileOps(verifyDir, process.cwd(), finalVerifyModified);
        const allDropped = [...new Set([...preVerifyTransfer.dropped, ...bundleOps.dropped])];
        if (allDropped.length > 0) {
          verification = {
            ...verification,
            passed: false,
            incomplete: true,
            fullNativeVerified: false,
            results: [
              ...verification.results,
              {
                name: 'approved-patch transfer',
                status: 'failed',
                output: `Dropped unapproved path(s) during sanitization/transfer: ${allDropped.join(', ')}`,
              },
            ],
          };
        }

        if (bundleOps.fileOps.length === 0) {
          console.log(
            `${peer.peerRepo}@${shortSha}: No approved file operations remained after isolated verification.`,
          );
          appendStepSummary(
            `- **${peer.peerRepo}** (\`${shortSha}\`): No approved file operations remained after isolated verification.`,
          );
          continue;
        }

        pendingActions.push({
          type: 'backport-pr',
          peerRepo: peer.peerRepo,
          peerHeadSha,
          baseSha,
          prBaseBranch,
          candidateCommits,
          outcome,
          verification,
          codexRes: {
            ok: Boolean(codexRes.ok),
            status: codexRes.status ?? null,
            timedOut: Boolean(codexRes.timedOut),
          },
          completeHistory: effectiveCompleteHistory,
          ambiguousMixedMerges: filterDiagnostics.ambiguousMixedMerges,
          fileOps: bundleOps.fileOps,
        });
      } finally {
        fs.rmSync(runTmpDir, { recursive: true, force: true });
      }
    }

    writeGithubOutput('prepare_failed', deferredInstallError ? 'true' : 'false');
    if (pendingActions.length > 0) {
      fs.mkdirSync(bundleDir, { recursive: true });
      fs.writeFileSync(
        path.join(bundleDir, 'manifest.json'),
        `${JSON.stringify({ version: 1, baseSha, prBaseBranch, actions: pendingActions }, null, 2)}\n`,
        'utf8',
      );
      writeGithubOutput('has_actions', 'true');
      if (syncMode === 'all') {
        const publishRes = publishActionBundle(bundleDir, {
          config,
          configPath,
          ghRepo,
          prBaseBranch,
          baseRef,
          baseSha,
          gitAuthArgs,
          secrets,
        });
        assertNoPublishApplyFailures(publishRes);
      } else {
        console.log(`Prepared ${pendingActions.length} validated publication action(s) in ${bundleDir}.`);
      }
    } else {
      writeGithubOutput('has_actions', 'false');
    }

    if (deferredInstallError) {
      if (syncMode === 'prepare' && pendingActions.length > 0 && Boolean(process.env.GITHUB_OUTPUT)) {
        console.error(
          'Prepare step queued valid actions before Codex install failed; exiting cleanly so the workflow can upload and publish the bundle, while reporting failure via the final status check.',
        );
      } else {
        throw deferredInstallError;
      }
    }
  } finally {
    if (cleanupLocalBundle) {
      fs.rmSync(bundleDir, { recursive: true, force: true });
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
