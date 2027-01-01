#!/usr/bin/env node
/**
 * Automated post-v9 backporter from main (Capacitor 9) onto v8 (Capacitor 8 LTS).
 *
 * Strategy:
 * 1. Validate configuration upfront, ensure mainUntil is merged into v8, and ensure no managed
 *    v9-backport PR is already open (unless updating the same branch via explicit COMMIT_SHA).
 * 2. Read queue state from a dedicated orphan branch (`backport/v9-to-v8-state`) so state-only
 *    updates never trigger v8 -> v5/v6/v7 cascades.
 * 3. Walk main commits in topological parent-before-child order from v9Backport.startAfter.
 * 4. Skip already-recorded commits, release chores, already-backported commits, closed-unmerged PRs,
 *    skipCommits/trailers, and protected-path-only commits.
 * 5. For each candidate: try clean `git cherry-pick --no-commit`, restore protected paths,
 *    apply v8 constraints + bump patch version (falling back on constraint errors), validate final
 *    staged diff for protected files & v9 markers, and run `bun` verification in a secret-free env.
 * 6. CI queues failed candidates as isolated resolution drafts. Only the local legacy
 *    fallback can invoke Codex when conflict drafts are disabled.
 * 7. Supports two-job privilege separation: `--prepare-only --output-dir <dir>` exports an
 *    unprivileged patch + state artifact (`candidate.patch` + `result.json`), and
 *    `--publish-artifact <dir>` validates, commits, pushes, and opens PRs/issues in a separate
 *    fresh checkout with zero untrusted code execution or AI credentials.
 *
 * Usage:
 *   node .github/scripts/backport-v9-to-v8.mjs
 *   node .github/scripts/backport-v9-to-v8.mjs --prepare-only --output-dir <dir>
 *   node .github/scripts/backport-v9-to-v8.mjs --publish-artifact <dir>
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
const PR_HISTORY_TIMEOUT_MS = 30_000;
// Allow one advisory read plus the next candidate's resolution and ordinary PR reads.
const ADVISORY_HISTORY_BUDGET_MS = MIN_CHERRY_PICK_BUDGET_MS + 3 * PR_HISTORY_TIMEOUT_MS;
const DEFAULT_MAX_BUDGET_DEFERS = 3;
const DEFAULT_CMD_TIMEOUT_MS = 120_000;
const MIN_STEP_TIMEOUT_MS = 15_000;
const MAX_PATCH_PREVIEW_CHARS = 30_000;
export const CODEX_CLI_PACKAGE = '@openai/codex@0.177.4';
const VALID_SHA_RE = /^[0-9a-f]{7,40}$/i;
const IGNORED_SUBJECT_RE = /^(chore\(release\):|docs:\s*update doc$|chore:\s*commit any remaining changes$)/i;
const SKIP_BACKPORT_TRAILER_RE = /^(?:backport:\s*none|skip-backport:\s*true)\s*$/im;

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
  '.github/actions',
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

export function formatCommandOutput(res, maxChars = 800) {
  const prefixParts = [];
  if (res?.error) {
    prefixParts.push(`[error: ${String(res.error).trim()}]`);
  }
  if (res?.signal) {
    prefixParts.push(`[signal: ${String(res.signal).trim()}]`);
  }
  const prefix = prefixParts.length > 0 ? `${prefixParts.join(' ')} ` : '';
  const outStr = typeof res?.stdout === 'string' ? res.stdout.trim() : '';
  const errStr = typeof res?.stderr === 'string' ? res.stderr.trim() : '';
  let body = '';
  if (outStr && errStr) {
    body = `${errStr}\n${outStr}`;
  } else {
    body = errStr || outStr;
  }
  if (!body) {
    return (prefix || `exit status ${res?.status ?? 'unknown'}`).trim().slice(0, maxChars);
  }
  const available = Math.max(0, maxChars - prefix.length);
  if (body.length > available) {
    const tailLen = Math.max(0, available - 3);
    body = tailLen > 0 ? `...${body.slice(-tailLen)}` : '';
  }
  return `${prefix}${body}`.trim();
}

export function bumpBudgetDeferInState(state, sha, subject, reason) {
  const existing = state.entries?.[sha] && typeof state.entries[sha] === 'object' ? state.entries[sha] : {};
  const count = Number(existing.budgetDeferCount || 0) + 1;
  state.entries[sha] = {
    ...existing,
    status: 'deferred',
    method: 'budget-defer',
    reason,
    budgetDeferCount: count,
    subject: subject || existing.subject,
    updatedAt: new Date().toISOString(),
  };
  state.updatedAt = new Date().toISOString();
  return count;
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

function stripLeadingSeparators(text) {
  let out = text.trim();
  while (out.startsWith(':') || out.startsWith('-')) {
    out = out.slice(1).trim();
  }
  return out;
}

function parseCodexDecisionLine(rawLine) {
  const prefix = 'BACKPORT_DECISION:';
  const line = rawLine.trim();
  if (!line.toUpperCase().startsWith(prefix)) {
    return null;
  }
  const rest = line.slice(prefix.length).trim();
  const restUpper = rest.toUpperCase();
  const decision = ['NOT_APPLICABLE', 'ALREADY_COVERED'].find((d) => restUpper.startsWith(d));
  if (!decision) {
    return null;
  }
  const tail = rest.slice(decision.length);
  if (tail && !' \t:-'.includes(tail[0])) {
    return null;
  }
  return { decision, reason: stripLeadingSeparators(tail) };
}

export function parseCodexSkipDecision(outputText) {
  for (const rawLine of String(outputText || '').split(/\r?\n/)) {
    const parsed = parseCodexDecisionLine(rawLine);
    if (parsed) {
      return parsed;
    }
  }
  return null;
}

export function validateTargetConfig(targetBranch, targetConfig) {
  if (!targetConfig || typeof targetConfig !== 'object') {
    throw new Error(`Invalid targets.${targetBranch} configuration in lts-backport.json`);
  }
  if (typeof targetConfig.major !== 'number' || !Number.isInteger(targetConfig.major)) {
    throw new Error(`Invalid targets.${targetBranch}.major in lts-backport.json`);
  }
  for (const field of ['capacitorRange', 'iosDeployment', 'iosPlatform', 'swiftPm']) {
    if (!String(targetConfig[field] ?? '').trim()) {
      throw new Error(`Missing targets.${targetBranch}.${field} in lts-backport.json`);
    }
  }
  const android = targetConfig.android;
  if (!android || typeof android !== 'object') {
    throw new Error(`Missing targets.${targetBranch}.android in lts-backport.json`);
  }
  for (const field of ['minSdk', 'compileSdk']) {
    if (typeof android[field] !== 'number' || !Number.isInteger(android[field])) {
      throw new Error(`Invalid targets.${targetBranch}.android.${field} in lts-backport.json`);
    }
  }
  if (!String(android.agp ?? '').trim()) {
    throw new Error(`Missing targets.${targetBranch}.android.agp in lts-backport.json`);
  }
}

function privateTempRoot() {
  const runnerTemp = String(process.env.RUNNER_TEMP || '').trim();
  return runnerTemp || os.tmpdir();
}

export function createPrivateTempDir(prefix) {
  const dir = fs.mkdtempSync(path.join(privateTempRoot(), prefix));
  try {
    fs.chmodSync(dir, 0o700);
  } catch {
    // Ignore chmod failures on filesystems that do not support POSIX modes.
  }
  return dir;
}

function remainingStepTimeoutMs(startTime, totalBudgetMs, nowFn = Date.now) {
  if (!startTime || !totalBudgetMs) {
    return DEFAULT_CMD_TIMEOUT_MS;
  }
  const remaining = totalBudgetMs - (nowFn() - startTime);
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

const DEAD_LINUX_PROC_STATES = new Set(['Z', 'X', 'x']);

export function parseLinuxProcStat(statText) {
  const raw = String(statText || '');
  const closeParen = raw.lastIndexOf(')');
  if (closeParen === -1) {
    return null;
  }
  const fields = raw
    .slice(closeParen + 1)
    .trim()
    .split(/\s+/);
  if (fields.length < 3) {
    return null;
  }
  const state = fields[0];
  const ppid = Number(fields[1]);
  const pgrp = Number(fields[2]);
  if (!state || !Number.isInteger(ppid) || !Number.isInteger(pgrp)) {
    return null;
  }
  return { state, ppid, pgrp };
}

function isProcGoneErr(err) {
  return err?.code === 'ENOENT' || err?.code === 'ESRCH';
}

function isSingleLinuxTaskDead(pid, tid) {
  try {
    const statText = fs.readFileSync(`/proc/${pid}/task/${tid}/stat`, 'utf8');
    const parsed = parseLinuxProcStat(statText);
    return Boolean(parsed && DEAD_LINUX_PROC_STATES.has(parsed.state));
  } catch (err) {
    return isProcGoneErr(err);
  }
}

function isLinuxProcTaskTreeDead(pid) {
  let tids;
  try {
    tids = fs.readdirSync(`/proc/${pid}/task`);
  } catch (err) {
    return isProcGoneErr(err);
  }
  for (const tid of tids) {
    if (/^\d+$/.test(tid) && !isSingleLinuxTaskDead(pid, tid)) {
      return false;
    }
  }
  return true;
}

export function isProcessTerminated(pid) {
  if (!Number.isInteger(pid) || pid <= 0) {
    throw new TypeError('PID must be a positive integer');
  }
  try {
    process.kill(pid, 0);
  } catch (err) {
    return err?.code === 'ESRCH';
  }
  if (process.platform !== 'linux') {
    return false;
  }
  try {
    const selfStat = fs.readFileSync('/proc/self/stat', 'utf8');
    if (!selfStat.startsWith(`${process.pid} `)) {
      return false;
    }
    const statText = fs.readFileSync(`/proc/${pid}/stat`, 'utf8');
    const parsed = parseLinuxProcStat(statText);
    return Boolean(parsed && DEAD_LINUX_PROC_STATES.has(parsed.state) && isLinuxProcTaskTreeDead(pid));
  } catch (err) {
    return isProcGoneErr(err);
  }
}

export function advanceCleanupConfirmation(state, check) {
  if (check.state === 'gone' || check.state === 'zombies-only') {
    const sameScan = state.lastState === check.state && state.lastZombieIds === check.zombieIds;
    const nextCount = sameScan ? state.consecutiveCleanScans + 1 : 1;
    return {
      confirmed: nextCount >= 2,
      consecutiveCleanScans: nextCount,
      lastState: check.state,
      lastZombieIds: check.zombieIds,
    };
  }
  return { confirmed: false, consecutiveCleanScans: 0, lastState: null, lastZombieIds: null };
}

const PROCESS_GROUP_SUPERVISOR_SRC = `(() => {
  const fs = require('node:fs');
  const { spawn, execFileSync } = require('node:child_process');
  const spec = JSON.parse(fs.readFileSync(0, 'utf8'));
  const subreaperActive = process.env.CAPGO_SUPERVISOR_SUBREAPER === '1';
  delete process.env.CAPGO_SUPERVISOR_SUBREAPER;
  const TOKEN_ENV_KEY = 'CAPGO_BACKPORT_SUPERVISOR_TOKEN';
  const tokenEntry = spec.runToken ? TOKEN_ENV_KEY + '=' + spec.runToken : '';
  let trackedPids = new Map();
  const outChunks = [];
  const errChunks = [];
  const maxBuffer = Number(spec.maxBuffer) || 20 * 1024 * 1024;
  let outBytes = 0;
  let errBytes = 0;
  let child = null;
  let pgid = 0;
  let childExited = false;
  let timedOut = false;
  let maxBufferErr = null;
  let spawnErr = null;
  let exitCode = null;
  let exitSignal = null;
  let cleanupConfirmed = true;
  let timer = null;
  let waitingGroup = false;
  let emitted = false;

  const finish = (payload) => {
    if (emitted) return;
    emitted = true;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    process.stdout.write(JSON.stringify(payload), () => {
      process.exit(0);
    });
  };

  const buildPayload = () => {
    const outBuf = Buffer.concat(outChunks);
    const errBuf = Buffer.concat(errChunks);
    let error = null;
    let signal = exitSignal;
    if (spawnErr) {
      error = 'spawn ' + spec.cmd + ' ' + (spawnErr.code || spawnErr.message || String(spawnErr));
    } else if (timedOut) {
      error = 'spawnSync ' + spec.cmd + ' ETIMEDOUT';
      signal = signal || 'SIGKILL';
    } else if (maxBufferErr) {
      error = maxBufferErr;
      signal = signal || 'SIGKILL';
    }
    return {
      status: timedOut || maxBufferErr || spawnErr ? null : exitCode,
      signal,
      error,
      stdoutB64: outBuf.toString('base64'),
      stderrB64: errBuf.toString('base64'),
      cleanupConfirmed,
      subreaperActive,
    };
  };

  const DEAD_PROC_STATES = new Set(['Z', 'X', 'x']);

  const isProcGone = (err) => Boolean(err && (err.code === 'ENOENT' || err.code === 'ESRCH'));

  const parseProcStat = (statText) => {
    const closeParen = statText.lastIndexOf(')');
    if (closeParen === -1) return null;
    const fields = statText.slice(closeParen + 1).trim().split(/\\s+/);
    if (fields.length < 4) return null;
    const state = fields[0];
    const ppid = Number(fields[1]);
    const pgrp = Number(fields[2]);
    const session = Number(fields[3]);
    const rawStart = fields.length > 19 ? Number(fields[19]) : null;
    const starttime = rawStart !== null && Number.isFinite(rawStart) ? rawStart : null;
    return state && Number.isInteger(ppid) && Number.isInteger(pgrp) && Number.isInteger(session)
      ? { state, ppid, pgrp, session, starttime }
      : null;
  };

  const isProcTaskTreeDead = (pidStr) => {
    let tids;
    try {
      tids = fs.readdirSync('/proc/' + pidStr + '/task');
    } catch (err) {
      return isProcGone(err);
    }
    for (const tid of tids) {
      if (!/^\\d+$/.test(tid)) continue;
      try {
        const taskStat = fs.readFileSync('/proc/' + pidStr + '/task/' + tid + '/stat', 'utf8');
        const parsed = parseProcStat(taskStat);
        if (!parsed || !DEAD_PROC_STATES.has(parsed.state)) return false;
      } catch (err) {
        if (!isProcGone(err)) return false;
      }
    }
    return true;
  };

  const hasLinuxProcToken = (pidStr, myUid) => {
    if (!tokenEntry) return false;
    try {
      if (myUid !== null && fs.statSync('/proc/' + pidStr).uid !== myUid) {
        return false;
      }
      const envText = fs.readFileSync('/proc/' + pidStr + '/environ', 'utf8');
      return envText.split('\\0').includes(tokenEntry);
    } catch (err) {
      if (isProcGone(err) || (err && (err.code === 'EACCES' || err.code === 'EPERM'))) {
        return false;
      }
      return null;
    }
  };

  const scanLinuxDescendants = () => {
    try {
      const selfStat = fs.readFileSync('/proc/self/stat', 'utf8');
      const selfParsed = parseProcStat(selfStat);
      if (!selfStat.startsWith(String(process.pid) + ' ') || !selfParsed) {
        return { ok: false, alive: [], sawZombie: false };
      }
      const myUid = typeof process.getuid === 'function' ? process.getuid() : null;
      const procEntries = fs.readdirSync('/proc');
      const procs = [];
      const matched = new Set();
      if (pgid > 0) matched.add(pgid);
      for (const name of procEntries) {
        if (!/^\\d+$/.test(name)) continue;
        const pid = Number(name);
        if (pid === process.pid) continue;
        let procStat;
        try {
          procStat = fs.readFileSync('/proc/' + name + '/stat', 'utf8');
        } catch (err) {
          if (isProcGone(err)) continue;
          return { ok: false, alive: [], sawZombie: false };
        }
        const parsed = parseProcStat(procStat);
        if (!parsed) continue;
        const maybeNew =
          selfParsed.starttime === null || parsed.starttime === null || parsed.starttime >= selfParsed.starttime;
        const tokenHit = maybeNew ? hasLinuxProcToken(name, myUid) : false;
        if (tokenHit === null) {
          return { ok: false, alive: [], sawZombie: false };
        }
        procs.push({ pid, pidStr: name, ...parsed });
        const trackedStart = trackedPids.get(pid);
        const trackedMatch =
          trackedPids.has(pid) && (trackedStart === null || parsed.starttime === null || trackedStart === parsed.starttime);
        if (
          trackedMatch ||
          (pgid > 0 && (parsed.pgrp === pgid || parsed.session === pgid)) ||
          (subreaperActive && parsed.ppid === process.pid) ||
          tokenHit
        ) {
          matched.add(pid);
        }
      }
      let added = true;
      while (added) {
        added = false;
        for (const p of procs) {
          if (!matched.has(p.pid) && matched.has(p.ppid)) {
            matched.add(p.pid);
            added = true;
          }
        }
      }
      const alive = [];
      const deadPids = [];
      const nextTracked = new Map();
      let sawZombie = false;
      for (const p of procs) {
        if (!matched.has(p.pid)) continue;
        nextTracked.set(p.pid, p.starttime);
        if (!DEAD_PROC_STATES.has(p.state) || !isProcTaskTreeDead(p.pidStr)) {
          alive.push({ pid: p.pid, pgrp: p.pgrp });
        } else {
          sawZombie = true;
          deadPids.push(p.pid);
        }
      }
      trackedPids = nextTracked;
      return { ok: true, alive, sawZombie, zombieIds: deadPids.sort((a, b) => a - b).join(',') };
    } catch {
      return { ok: false, alive: [], sawZombie: false, zombieIds: '' };
    }
  };

  const scanPosixPsDescendants = () => {
    try {
      const psBin = fs.existsSync('/bin/ps') ? '/bin/ps' : 'ps';
      const out = execFileSync(psBin, ['axeww', '-o', 'pid=,ppid=,pgid=,stat=,command='], {
        encoding: 'utf8',
        maxBuffer: 20 * 1024 * 1024,
      });
      const rows = [];
      const matched = new Set();
      if (pgid > 0) matched.add(pgid);
      for (const rawLine of out.split(/\\r?\\n/)) {
        const line = rawLine.trim();
        if (!line) continue;
        const m = /^(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+(\\S+)\\s+(.*)$/.exec(line);
        if (!m) continue;
        const pid = Number(m[1]);
        const ppid = Number(m[2]);
        const pgrp = Number(m[3]);
        const stat = m[4];
        const rest = m[5];
        if (pid === process.pid || (ppid === process.pid && pid !== pgid)) continue;
        rows.push({ pid, ppid, pgrp, stat });
        if (trackedPids.has(pid) || (pgid > 0 && pgrp === pgid) || (tokenEntry && rest.includes(tokenEntry))) {
          matched.add(pid);
        }
      }
      let added = true;
      while (added) {
        added = false;
        for (const r of rows) {
          if (!matched.has(r.pid) && matched.has(r.ppid)) {
            matched.add(r.pid);
            added = true;
          }
        }
      }
      const alive = [];
      const deadPids = [];
      const nextTracked = new Map();
      let sawZombie = false;
      for (const r of rows) {
        if (!matched.has(r.pid)) continue;
        nextTracked.set(r.pid, true);
        if (!r.stat.startsWith('Z')) {
          alive.push({ pid: r.pid, pgrp: r.pgrp });
        } else {
          sawZombie = true;
          deadPids.push(r.pid);
        }
      }
      trackedPids = nextTracked;
      return { ok: true, alive, sawZombie, zombieIds: deadPids.sort((a, b) => a - b).join(',') };
    } catch {
      return { ok: false, alive: [], sawZombie: false, zombieIds: '' };
    }
  };

  const killGroup = () => {
    if (pgid > 0 && pgid !== process.pid) {
      try { process.kill(-pgid, 'SIGKILL'); } catch { /* group already exited */ }
      try { process.kill(pgid, 'SIGKILL'); } catch { /* process already exited */ }
    }
  };

  const killGroupAndDescendants = (aliveList) => {
    killGroup();
    for (const target of aliveList) {
      if (target.pid > 1 && target.pid !== process.pid && target.pid !== process.ppid) {
        if (target.pgrp > 1 && target.pgrp === target.pid && target.pgrp !== pgid) {
          try { process.kill(-target.pgrp, 'SIGKILL'); } catch { /* detached group exited */ }
        }
        try { process.kill(target.pid, 'SIGKILL'); } catch { /* descendant already exited */ }
      }
    }
  };

  const checkTreeState = () => {
    const scan = process.platform === 'linux' ? scanLinuxDescendants() : scanPosixPsDescendants();
    const zombieIds = scan.zombieIds || '';
    if (!scan.ok) {
      return { state: 'alive', alive: [], zombieIds };
    }
    if (scan.alive.length > 0) {
      return { state: 'alive', alive: scan.alive, zombieIds };
    }
    if (pgid <= 0 || pgid === process.pid) {
      return { state: 'gone', alive: [], zombieIds };
    }
    try {
      process.kill(-pgid, 0);
    } catch (err) {
      return err && err.code === 'EPERM' ? { state: 'alive', alive: [], zombieIds } : { state: 'gone', alive: [], zombieIds };
    }
    return scan.sawZombie ? { state: 'zombies-only', alive: [], zombieIds } : { state: 'alive', alive: [], zombieIds };
  };

  const advanceCleanupConfirmation = ${advanceCleanupConfirmation.toString()};

  const waitForGroupGone = (deadline, done) => {
    if (waitingGroup) return;
    waitingGroup = true;
    let settleState = { consecutiveCleanScans: 0, lastState: null, lastZombieIds: null };
    const poll = () => {
      killGroup();
      const check = checkTreeState();
      if (check.alive.length > 0) {
        killGroupAndDescendants(check.alive);
      }
      settleState = advanceCleanupConfirmation(settleState, check);
      if (settleState.confirmed) {
        cleanupConfirmed = true;
        done();
        return;
      }
      if (Date.now() >= deadline) {
        cleanupConfirmed = false;
        done();
        return;
      }
      setTimeout(poll, 15);
    };
    poll();
  };

  const abortAndWaitForTree = () => {
    cleanupConfirmed = false;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    killGroup();
    if (childExited) {
      if (child && child.stdout) child.stdout.destroy();
      if (child && child.stderr) child.stderr.destroy();
      waitForGroupGone(Date.now() + 3000, () => finish(buildPayload()));
    }
  };

  const readyMarkerBuf =
    typeof spec.startTimeoutAfterStdout === 'string' && spec.startTimeoutAfterStdout.length > 0
      ? Buffer.from(spec.startTimeoutAfterStdout, 'utf8')
      : null;
  let readySeen = !readyMarkerBuf;

  const armCommandTimeout = () => {
    if (emitted || timedOut || maxBufferErr || spawnErr || childExited) return;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    timer = setTimeout(() => {
      timedOut = true;
      abortAndWaitForTree();
    }, Number(spec.timeout));
  };

  const childEnv = spec.runToken ? { ...spec.env, [TOKEN_ENV_KEY]: spec.runToken } : spec.env;
  child = spawn(spec.cmd, spec.args || [], {
    cwd: spec.cwd,
    env: childEnv,
    detached: true,
    stdio: ['pipe', 'pipe', 'pipe'],
  });
  pgid = child.pid || 0;

  if (child.stdin) {
    child.stdin.on('error', () => {});
    if (spec.input !== null && spec.input !== undefined) {
      const inBuf = spec.inputEncoding === 'base64'
        ? Buffer.from(spec.input, 'base64')
        : Buffer.from(spec.input, 'utf8');
      child.stdin.end(inBuf);
    } else {
      child.stdin.end();
    }
  }

  const pushChunk = (chunks, len, chunk) => {
    const nextLen = len + chunk.length;
    if (nextLen > maxBuffer) {
      if (!maxBufferErr) {
        maxBufferErr = 'spawnSync ' + spec.cmd + ' ENOBUFS';
        abortAndWaitForTree();
      }
      return len;
    }
    chunks.push(chunk);
    return nextLen;
  };

  if (child.stdout) {
    child.stdout.on('data', (chunk) => {
      outBytes = pushChunk(outChunks, outBytes, chunk);
      if (!readySeen && !maxBufferErr && readyMarkerBuf && Buffer.concat(outChunks).includes(readyMarkerBuf)) {
        readySeen = true;
        armCommandTimeout();
      }
    });
  }
  if (child.stderr) {
    child.stderr.on('data', (chunk) => {
      errBytes = pushChunk(errChunks, errBytes, chunk);
    });
  }

  child.on('error', (err) => {
    spawnErr = err;
    finish(buildPayload());
  });

  child.on('exit', (code, signal) => {
    childExited = true;
    exitCode = code;
    exitSignal = signal;
    if (timedOut || maxBufferErr) {
      abortAndWaitForTree();
    }
  });

  child.on('close', (code, signal) => {
    if (exitCode === null && code !== null) exitCode = code;
    if (!exitSignal && signal) exitSignal = signal;
    if (!timedOut && !maxBufferErr && !spawnErr) {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      cleanupConfirmed = false;
      waitForGroupGone(Date.now() + 3000, () => finish(buildPayload()));
    }
  });

  if (readySeen) {
    armCommandTimeout();
  } else {
    timer = setTimeout(() => {
      timedOut = true;
      abortAndWaitForTree();
    }, Math.max(Number(spec.timeout), Number(spec.readyWaitMs) || 2000));
  }
})();`;

function encodeSupervisorInput(rawInput) {
  if (rawInput === undefined || rawInput === null) {
    return { input: null, inputEncoding: 'utf8' };
  }
  if (Buffer.isBuffer(rawInput)) {
    return { input: rawInput.toString('base64'), inputEncoding: 'base64' };
  }
  return { input: String(rawInput), inputEncoding: 'utf8' };
}

function decodeSupervisorStream(b64, binaryOutput) {
  const buf = Buffer.from(String(b64 || ''), 'base64');
  return binaryOutput ? buf : buf.toString('utf8');
}

export function parseSupervisorResult(supRes, binaryOutput, { requireLinuxSubreaper = false } = {}) {
  const emptyOut = binaryOutput ? Buffer.alloc(0) : '';
  const rawSupOut = typeof supRes.stdout === 'string' ? supRes.stdout.trim() : '';
  if (supRes.status !== 0 || supRes.error || !rawSupOut) {
    return {
      ok: false,
      status: supRes.status,
      signal: supRes.signal ?? 'SIGKILL',
      error: supRes.error ? String(supRes.error.message || supRes.error) : `Process supervisor exited ${supRes.status}`,
      stdout: emptyOut,
      stderr: typeof supRes.stderr === 'string' ? supRes.stderr : '',
      cleanupConfirmed: false,
      subreaperActive: false,
    };
  }
  try {
    const parsed = JSON.parse(rawSupOut);
    const subreaperActive = parsed.subreaperActive === true;
    const cleanupConfirmed = parsed.cleanupConfirmed === true && (!requireLinuxSubreaper || subreaperActive);
    const cleanupErr =
      requireLinuxSubreaper && !subreaperActive
        ? 'Linux PR_SET_CHILD_SUBREAPER could not be enabled; refusing to confirm detached descendant cleanup'
        : 'Process group cleanup could not be confirmed after exit';
    const error = parsed.error ?? (cleanupConfirmed ? null : cleanupErr);
    return {
      ok: parsed.status === 0 && !error && cleanupConfirmed,
      status: parsed.status,
      signal: parsed.signal ?? null,
      error,
      stdout: decodeSupervisorStream(parsed.stdoutB64, binaryOutput),
      stderr: decodeSupervisorStream(parsed.stderrB64, false),
      cleanupConfirmed,
      subreaperActive,
    };
  } catch (err) {
    return {
      ok: false,
      status: null,
      signal: supRes.signal ?? 'SIGKILL',
      error: `Supervisor parse failed: ${err instanceof Error ? err.message : String(err)}`,
      stdout: emptyOut,
      stderr: supRes.stderr ?? '',
      cleanupConfirmed: false,
      subreaperActive: false,
    };
  }
}

const LINUX_SUBREAPER_EXEC_PY = [
  'import ctypes, os, sys',
  'try:',
  '  libc = ctypes.CDLL(None)',
  '  libc.prctl.argtypes = [ctypes.c_int, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]',
  '  libc.prctl.restype = ctypes.c_int',
  '  if libc.prctl(36, 1, 0, 0, 0) != 0:',
  '    print("Error: prctl(PR_SET_CHILD_SUBREAPER) failed in supervisor bootstrap", file=sys.stderr)',
  '    sys.exit(126)',
  '  os.environ["CAPGO_SUPERVISOR_SUBREAPER"] = "1"',
  'except (OSError, AttributeError) as err:',
  '  print("Error: could not enable Linux supervisor subreaper: " + str(err), file=sys.stderr)',
  '  sys.exit(126)',
  'os.execv(sys.argv[1], sys.argv[1:])',
].join('\n');

const LINUX_SUBREAPER_PROBE_PY = [
  'import ctypes, sys',
  'try:',
  '  libc = ctypes.CDLL(None)',
  '  libc.prctl.argtypes = [ctypes.c_int, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]',
  '  libc.prctl.restype = ctypes.c_int',
  '  sys.exit(0 if libc.prctl(36, 1, 0, 0, 0) == 0 else 2)',
  'except Exception:',
  '  sys.exit(1)',
].join('\n');

let linuxSupervisorSubreaperAvailability = null;
let linuxSubreaperWarned = false;

export function isLinuxSupervisorSubreaperAvailable() {
  if (process.platform !== 'linux') {
    return false;
  }
  if (linuxSupervisorSubreaperAvailability !== null) {
    return linuxSupervisorSubreaperAvailability;
  }
  if (!fs.existsSync('/usr/bin/python3')) {
    linuxSupervisorSubreaperAvailability = false;
    return false;
  }
  const probe = spawnSync('/usr/bin/python3', ['-I', '-c', LINUX_SUBREAPER_PROBE_PY], {
    encoding: 'utf8',
    env: buildSanitizedToolEnv(),
    cwd: privateTempRoot(),
    timeout: 5000,
    stdio: 'pipe',
  });
  linuxSupervisorSubreaperAvailability = probe.status === 0 && !probe.error;
  return linuxSupervisorSubreaperAvailability;
}

function warnLinuxSupervisorSubreaperUnavailable() {
  if (linuxSubreaperWarned || process.platform !== 'linux') {
    return;
  }
  linuxSubreaperWarned = true;
  if (!fs.existsSync('/usr/bin/python3')) {
    console.warn(
      'Warning: Linux supervisor subreaper disabled (/usr/bin/python3 missing); detached children with empty env may not be reaped.',
    );
    return;
  }
  console.warn(
    'Warning: Linux supervisor subreaper disabled (prctl PR_SET_CHILD_SUBREAPER failed or blocked); detached children with empty env may not be reaped.',
  );
}

export function runWithProcessGroupTimeout(
  cmd,
  args,
  effectiveOpts,
  binaryOutput,
  supervisorTimeoutMs,
  { platform = process.platform, subreaperAvailable, startTimeoutAfterStdout = null } = {},
) {
  const isLinux = platform === 'linux';
  const useLinuxSubreaper = isLinux ? (subreaperAvailable ?? isLinuxSupervisorSubreaperAvailable()) : false;
  if (isLinux && !useLinuxSubreaper) {
    if (platform === process.platform) {
      warnLinuxSupervisorSubreaperUnavailable();
    }
    return {
      ok: false,
      status: null,
      signal: null,
      error:
        'Linux PR_SET_CHILD_SUBREAPER could not be enabled; refusing to run supervised command without detached descendant cleanup',
      stdout: binaryOutput ? Buffer.alloc(0) : '',
      stderr: '',
      cleanupConfirmed: false,
      subreaperActive: false,
    };
  }
  const resolvedChildCwd = effectiveOpts.cwd ? path.resolve(String(effectiveOpts.cwd)) : process.cwd();
  const rawMaxBuffer = effectiveOpts.maxBuffer ?? 20 * 1024 * 1024;
  const maxEncodedPerStream = Math.ceil(rawMaxBuffer / 3) * 4;
  const supervisorMaxBuffer = maxEncodedPerStream * 2 + 1024 * 1024;
  const encodedInput = encodeSupervisorInput(effectiveOpts.input);
  const readyMarker =
    typeof startTimeoutAfterStdout === 'string' && startTimeoutAfterStdout.length > 0 ? startTimeoutAfterStdout : null;
  const readyWaitMs = readyMarker ? 2_000 : 0;
  const spec = {
    cmd,
    args,
    cwd: resolvedChildCwd,
    env: effectiveOpts.env ?? process.env,
    timeout: effectiveOpts.timeout,
    maxBuffer: rawMaxBuffer,
    input: encodedInput.input,
    inputEncoding: encodedInput.inputEncoding,
    runToken: crypto.randomBytes(16).toString('hex'),
    ...(readyMarker ? { startTimeoutAfterStdout: readyMarker, readyWaitMs } : {}),
  };
  const outerTimeout = Math.min(600_000, supervisorTimeoutMs ?? effectiveOpts.timeout + readyWaitMs + 15_000);
  const supCmd = useLinuxSubreaper ? '/usr/bin/python3' : process.execPath;
  const supArgs = useLinuxSubreaper
    ? ['-I', '-c', LINUX_SUBREAPER_EXEC_PY, process.execPath, '-e', PROCESS_GROUP_SUPERVISOR_SRC]
    : ['-e', PROCESS_GROUP_SUPERVISOR_SRC];
  const supRes = spawnSync(supCmd, supArgs, {
    input: JSON.stringify(spec),
    encoding: 'utf8',
    env: buildSanitizedToolEnv(),
    cwd: useLinuxSubreaper ? privateTempRoot() : effectiveOpts.cwd,
    maxBuffer: supervisorMaxBuffer,
    timeout: outerTimeout,
    killSignal: 'SIGKILL',
  });
  const parsedResult = parseSupervisorResult(supRes, binaryOutput, {
    requireLinuxSubreaper: isLinux,
  });
  if (isLinux && !parsedResult.subreaperActive && platform === process.platform) {
    warnLinuxSupervisorSubreaperUnavailable();
  }
  return parsedResult;
}

export function tryRun(cmd, args, opts = {}) {
  const binaryOutput = opts.encoding === null;
  const { supervisorTimeoutMs, startTimeoutAfterStdout, ...spawnOpts } = opts;
  const effectiveOpts = {
    encoding: 'utf8',
    stdio: 'pipe',
    maxBuffer: 20 * 1024 * 1024,
    ...spawnOpts,
  };
  if (effectiveOpts.timeout !== undefined && effectiveOpts.killSignal === undefined) {
    effectiveOpts.killSignal = 'SIGKILL';
  }

  if (process.platform !== 'win32' && typeof effectiveOpts.timeout === 'number' && effectiveOpts.timeout > 0) {
    return runWithProcessGroupTimeout(cmd, args, effectiveOpts, binaryOutput, supervisorTimeoutMs, {
      startTimeoutAfterStdout,
    });
  }

  const res = spawnSync(cmd, args, effectiveOpts);
  const rawStderr = typeof res.stderr === 'string' ? res.stderr : res.stderr ? res.stderr.toString('utf8') : '';
  return {
    ok: res.status === 0 && !res.error,
    status: res.status,
    signal: res.signal ?? null,
    error: res.error ? String(res.error.message || res.error) : null,
    stdout: res.stdout ?? '',
    stderr: rawStderr,
    cleanupConfirmed: !(res.error && res.error.code === 'ETIMEDOUT'),
  };
}

function runGit(args, opts = {}) {
  return run('git', ['-c', 'core.hooksPath=/dev/null', ...args], {
    ...opts,
    env: opts.env ?? buildSanitizedToolEnv(),
  });
}

function tryRunGit(args, opts = {}) {
  return tryRun('git', ['-c', 'core.hooksPath=/dev/null', ...args], {
    ...opts,
    env: opts.env ?? buildSanitizedToolEnv(),
  });
}

function tryRunGitRemote(args, { cwd, ghToken = '', timeout = DEFAULT_CMD_TIMEOUT_MS, secretsToRedact = [] } = {}) {
  const res = tryRun('git', ['-c', 'core.hooksPath=/dev/null', ...args], {
    cwd,
    env: buildGitRemoteEnv(ghToken),
    timeout,
  });
  return {
    ...res,
    stdout: typeof res.stdout === 'string' ? redactSecrets(res.stdout, secretsToRedact) : res.stdout,
    stderr: redactSecrets(res.stderr, secretsToRedact),
    error: res.error ? redactSecrets(res.error, secretsToRedact) : null,
  };
}

function runGitRemote(args, { cwd, ghToken = '', timeout = DEFAULT_CMD_TIMEOUT_MS, secretsToRedact = [] } = {}) {
  const res = tryRunGitRemote(args, { cwd, ghToken, timeout, secretsToRedact });
  if (!res.ok) {
    const detail = redactSecrets(formatCommandOutput(res, 800), secretsToRedact);
    throw new Error(`git ${args[0]} failed: ${detail}`);
  }
  return res.stdout;
}

function isSafeRef(ref) {
  return Boolean(ref) && /^[A-Za-z0-9._/-]+$/.test(ref) && !ref.startsWith('-') && !ref.includes('..');
}

function stripEdgeSlashes(value, fromStart) {
  let out = String(value);
  if (fromStart) {
    while (out.startsWith('/')) {
      out = out.slice(1);
    }
  } else {
    while (out.endsWith('/')) {
      out = out.slice(0, -1);
    }
  }
  return out;
}

export function isProtectedFile(filePath, protectedPaths = PROTECTED_PATHS) {
  const normalized = stripEdgeSlashes(filePath, true);
  return protectedPaths.some((p) => {
    const clean = stripEdgeSlashes(p, false);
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
  const re = /^(?:Backported-from:[ \t]*|\(?cherry picked from commit[ \t]+)([0-9a-f]{7,40})\)?[ \t]*$/gim;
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
    const retryable =
      recordedStatus === 'deferred' ||
      (explicitCommit && (recordedStatus === 'skipped' || recordedStatus === 'rejected'));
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

export function flattenPaginatedJsonPages(rawStdout) {
  const trimmed = String(rawStdout || '').trim();
  if (!trimmed) {
    return [];
  }
  const parsed = JSON.parse(trimmed);
  if (!Array.isArray(parsed)) {
    throw new TypeError('Expected JSON array from paginated GitHub API response');
  }
  return parsed.flatMap((page) => (Array.isArray(page) ? page : [page]));
}

export function normalizeApiPullRequest(pr) {
  if (!pr || typeof pr !== 'object') {
    return pr;
  }
  const headRefName = pr.headRefName ?? pr.head?.ref ?? '';
  const headRefOid = pr.headRefOid ?? pr.head?.sha ?? '';
  return {
    ...pr,
    headRefName: String(headRefName || ''),
    headRefOid: String(headRefOid || ''),
    labels: Array.isArray(pr.labels) ? pr.labels : [],
  };
}

const conflictPrefix = '[Backport conflict] ';
function isResolutionBranch(branch) {
  return /-[a-f0-9]{8}-conflict$/.test(branch);
}

// Check before selecting a draft so a maintainer edit cannot repeatedly stall the
// queue. Publish independently fetches and verifies again before opening a PR.
function checkOrphanDraft({ repoRoot, branchName, skipRemoteFetch, ghToken, secretsToRedact, repoSlug, targetBranch, sha, baseV8Sha }) {
  const options = { cwd: repoRoot, ghToken, secretsToRedact, timeout: PR_HISTORY_TIMEOUT_MS };
  const remote = observeRemoteBranchHead({ ...options, repoRoot, branchName, skipRemoteFetch });
  if (!remote.ok) throw new Error(remote.error);
  if (!remote.headSha) return;
  if (!skipRemoteFetch) runGitRemote(['fetch', 'origin', 'refs/heads/' + branchName], options);
  const { title, checklist } = resolutionChecklist(repoSlug, targetBranch, sha);
  verifyChecklist(repoRoot, remote.headSha, baseV8Sha, title, checklist, skipRemoteFetch ? 'refs/remotes/origin/' + branchName : 'FETCH_HEAD');
}

function verifyChecklist(repoRoot, head, target, title, body, fetchedRef = 'FETCH_HEAD') {
  const git = (...args) => runGit(args, { cwd: repoRoot }).trim();
  if (git('rev-parse', fetchedRef) !== head) throw new Error('Resolution branch changed during fetch');
  const parent = git('show', '-s', '--format=%P', head);
  if (!VALID_SHA_RE.test(parent) || git('show', '-s', '--format=%s', head) !== title ||
      !/^[AM]\tBACKPORT_CONFLICT\.md$/.test(git('diff', '--no-renames', '--name-status', parent, head)) ||
      !git('ls-tree', head, 'BACKPORT_CONFLICT.md').startsWith('100644 blob ') ||
      !runGit(['cat-file', 'blob', head + ':BACKPORT_CONFLICT.md'], { cwd: repoRoot, encoding: null }).equals(Buffer.from(body + '\n'))) {
    throw new Error('Refusing to reuse a modified resolution branch');
  }
  git('merge-base', '--is-ancestor', parent, target);
}

export function collectOpenManagedBackportPrs(prs, targetBranch) {
  if (!Array.isArray(prs)) {
    return [];
  }
  const branchPrefix = `backport/v9-to-${targetBranch}-`;
  const result = [];
  for (const rawPr of prs) {
    const pr = normalizeApiPullRequest(rawPr);
    const headRefName = String(pr?.headRefName || '');
    const labels = Array.isArray(pr?.labels) ? pr.labels.map((l) => (typeof l === 'string' ? l : l?.name)) : [];
    if (headRefName.startsWith(branchPrefix) && isResolutionBranch(headRefName)) continue;
    if (headRefName.startsWith(branchPrefix) || labels.includes('v9-backport')) {
      result.push({
        number: String(pr.number || ''),
        headRefName,
        ...(pr.headRefOid ? { headRefOid: pr.headRefOid } : {}),
        ...(rawPr?.base?.sha ? { baseRefOid: String(rawPr.base.sha) } : {}),
        ...(typeof rawPr?.mergeable === 'boolean' ? { mergeable: rawPr.mergeable } : {}),
        ...(rawPr?.mergeable_state ? { mergeableState: String(rawPr.mergeable_state) } : {}),
        ...(rawPr?.needsRefresh !== undefined ? { needsRefresh: Boolean(rawPr.needsRefresh) } : {}),
      });
    }
  }
  return result;
}

export function matchOpenManagedBackportPr(prs, targetBranch) {
  return collectOpenManagedBackportPrs(prs, targetBranch)[0] || null;
}

function readResolutionVersion(repoSlug, sha, env, run = tryRun) {
  const options = { env, timeout: 30_000 };
  const pkg = run('gh', ['api', `repos/${repoSlug}/contents/package.json?ref=${sha}`, '-H', 'Accept: application/vnd.github.raw+json'], options);
  if (!pkg.ok) {
    // Distinguish an incomplete resolution from a failed API request.
    const tree = run('gh', ['api', `repos/${repoSlug}/git/trees/${sha}`], options);
    if (tree.ok) {
      const root = JSON.parse(tree.stdout);
      if (root.truncated === false && Array.isArray(root.tree) && !root.tree.some((item) => item.path === 'package.json')) return null;
    }
    throw new Error('Failed to inspect resolution package at ' + sha);
  }
  try {
    return JSON.parse(pkg.stdout).version;
  } catch {
    return null;
  }
}

function resolutionVersionAtHead(repoRoot, repoSlug, sha, env, run = tryRun) {
  // Both jobs use a full checkout. Read immutable Git objects, never the working tree.
  const entry = tryRunGit(['ls-tree', sha, '--', 'package.json'], { cwd: repoRoot });
  if (entry.ok && !entry.stdout.trim()) return null;
  if (entry.ok && /^100(644|755) blob /.test(entry.stdout)) {
    const blob = tryRunGit(['cat-file', 'blob', sha + ':package.json'], { cwd: repoRoot });
    if (blob.ok) {
      try {
        return JSON.parse(blob.stdout)?.version;
      } catch {
        return null;
      }
    }
  }
  // The PR may have advanced since checkout.
  return readResolutionVersion(repoSlug, sha, env, run);
}

function collectResolutions(prs, targetBranch, readVersion) {
  const versions = new Map();
  const prefix = `backport/v9-to-${targetBranch}-`;
  for (const pr of prs) {
    const head = pr?.head;
    const labels = Array.isArray(pr?.labels) ? pr.labels.map((l) => (typeof l === 'string' ? l : l?.name)) : [];
    const isManaged = Boolean(head?.ref && (head.ref.startsWith(prefix) || labels.includes('v9-backport')));
    if (!isManaged) continue;
    if (!/^[a-f0-9]{40}$/.test(head.sha)) throw new Error('Invalid resolution head');
    // Reserve versions from conflict drafts, prefixed backport branches, and label-managed PRs.
    versions.set(head.ref, () => readVersion(head.sha));
  }
  return versions;
}

function resolveReservationVersion(reservation) {
  const value = typeof reservation === 'function' ? reservation() : reservation;
  return typeof value === 'string' ? value.trim() : '';
}

function reservedVersions(resolutions, excludeBranch = null) {
  const versions = [];
  for (const [branch, reservation] of resolutions.entries()) {
    if (excludeBranch && branch === excludeBranch) continue;
    const version = resolveReservationVersion(reservation);
    if (parseVersionTriple(version)?.[0] === 8) versions.push(version);
  }
  return versions;
}

function doesPrConflictWithBase(repoRoot, repoSlug, pr, baseTargetSha, ghEnv) {
  if (pr.mergeable === false || pr.mergeableState === 'dirty') {
    return true;
  }
  if (baseTargetSha && pr.headRefOid) {
    const mergeCheck = tryRunGit(['merge-tree', '--write-tree', baseTargetSha, pr.headRefOid], { cwd: repoRoot });
    if (mergeCheck.ok) {
      return false;
    }
    const output = `${mergeCheck.stdout || ''}\n${mergeCheck.stderr || ''}`;
    if (/CONFLICT|Automatic merge failed/i.test(output)) {
      return true;
    }
  }
  if (repoSlug && pr.number && pr.mergeable === undefined) {
    const detailRes = tryRun('gh', ['api', `repos/${repoSlug}/pulls/${pr.number}`], { env: ghEnv, timeout: 30_000 });
    if (detailRes.ok) {
      try {
        const detail = JSON.parse(detailRes.stdout || '{}');
        if (detail.mergeable === false || detail.mergeable_state === 'dirty') {
          return true;
        }
      } catch {
        // Ignore unparseable advisory PR detail payloads.
      }
    }
  }
  return false;
}

function isBotAuthorOrCommitter(name, email) {
  const cleanName = String(name || '').trim();
  const cleanEmail = String(email || '').trim();
  return (
    cleanName === 'github-actions[bot]' &&
    /^(?:41898282\+)?github-actions\[bot\]@users\.noreply\.github\.com$/i.test(cleanEmail)
  );
}

function isUntouchedBotBackportHead(repoRoot, repoSlug, pr, baseTargetSha, targetBranch, ghEnv) {
  const prefix = `backport/v9-to-${targetBranch}-`;
  const branchName = String(pr?.headRefName || '');
  if (!branchName.startsWith(prefix)) return false;
  const sourcePrefix = branchName.slice(prefix.length);
  if (!/^[0-9a-f]{7,40}$/i.test(sourcePrefix)) return false;
  if (!VALID_SHA_RE.test(String(pr?.headRefOid || ''))) return false;

  const hasBotTrailers = (message) => {
    const msg = String(message || '');
    if (!/^Backport-method:[ \t]+\S+/im.test(msg)) return false;
    return isShaInSet(sourcePrefix, extractBackportedShas(msg));
  };

  if (repoSlug && pr.number) {
    const commitsRes = tryRun(
      'gh',
      ['api', `repos/${repoSlug}/pulls/${pr.number}/commits?per_page=2`],
      { env: ghEnv, timeout: 30_000 },
    );
    if (!commitsRes.ok) {
      return false;
    }
    let commits;
    try {
      commits = JSON.parse(commitsRes.stdout || '[]');
    } catch {
      return false;
    }
    if (!Array.isArray(commits) || commits.length !== 1) return false;
    const only = commits[0];
    if (only?.sha !== pr.headRefOid) return false;
    if (!Array.isArray(only?.parents) || only.parents.length !== 1) return false;
    if (only?.author?.login !== 'github-actions[bot]' || only?.committer?.login !== 'github-actions[bot]') {
      return false;
    }
    return hasBotTrailers(only?.commit?.message);
  }

  if (!baseTargetSha) return false;
  if (!tryRunGit(['cat-file', '-e', `${baseTargetSha}^{commit}`], { cwd: repoRoot }).ok) return false;
  if (!tryRunGit(['cat-file', '-e', `${pr.headRefOid}^{commit}`], { cwd: repoRoot }).ok) return false;
  const revListRes = tryRunGit(['rev-list', `${baseTargetSha}..${pr.headRefOid}`], { cwd: repoRoot });
  if (!revListRes.ok) return false;
  const shas = revListRes.stdout.trim().split('\n').filter(Boolean);
  if (shas.length !== 1 || shas[0] !== pr.headRefOid) return false;
  const parentsRes = tryRunGit(['rev-list', '--parents', '-n', '1', pr.headRefOid], { cwd: repoRoot });
  if (!parentsRes.ok) return false;
  if (parentsRes.stdout.trim().split(/\s+/).filter(Boolean).length !== 2) return false;
  const logRes = tryRunGit(['log', '-1', '--format=%an%x1f%ae%x1f%cn%x1f%ce%x1f%B', pr.headRefOid], { cwd: repoRoot });
  if (!logRes.ok) return false;
  const parts = logRes.stdout.split('\x1f');
  if (parts.length < 5) return false;
  const [an, ae, cn, ce, ...msgParts] = parts;
  if (!isBotAuthorOrCommitter(an, ae) || !isBotAuthorOrCommitter(cn, ce)) return false;
  return hasBotTrailers(msgParts.join('\x1f'));
}

function findOpenManagedBackportPrs(repoSlug, targetBranch, ghEnv, secretsToRedact, resolutions, repoRoot, baseTargetSha = '') {
  const res = tryRun(
    'gh',
    [
      'api',
      '--paginate',
      '--slurp',
      `repos/${repoSlug}/pulls?state=open&base=${encodeURIComponent(targetBranch)}&per_page=100`,
    ],
    { env: ghEnv, timeout: 60_000 },
  );
  if (!res.ok) {
    throw new Error(
      `Failed to query open ${targetBranch} backport PRs: ${redactSecrets(formatCommandOutput(res, 500), secretsToRedact)}`,
    );
  }
  let prs;
  try {
    prs = flattenPaginatedJsonPages(res.stdout || '[]');
  } catch (err) {
    throw new Error(`Invalid JSON from gh api pulls lookup: ${err instanceof Error ? err.message : String(err)}`);
  }
  const upstream = prs.filter((pr) => pr.head?.repo?.full_name?.toLowerCase() === repoSlug.toLowerCase());
  const versions = collectResolutions(upstream, targetBranch, (sha) => resolutionVersionAtHead(repoRoot, repoSlug, sha, ghEnv));
  for (const [branch, version] of versions) resolutions.set(branch, version);
  const managed = collectOpenManagedBackportPrs(upstream, targetBranch);
  const branchPrefix = `backport/v9-to-${targetBranch}-`;
  for (const pr of managed) {
    if (!pr.headRefName.startsWith(branchPrefix)) continue;
    if (baseTargetSha) {
      const conflicts = doesPrConflictWithBase(repoRoot, repoSlug, pr, baseTargetSha, ghEnv);
      pr.hasConflicts = conflicts;
      if (conflicts) {
        const botOnly = isUntouchedBotBackportHead(repoRoot, repoSlug, pr, baseTargetSha, targetBranch, ghEnv);
        pr.needsRefresh = botOnly;
        pr.untouchedBotHead = botOnly;
        if (!botOnly) {
          console.log(
            `Leaving conflicting PR #${pr.number || '?'} (${pr.headRefName}) untouched because head is not an unmodified single-commit bot backport.`,
          );
        }
      } else {
        pr.needsRefresh = false;
      }
    }
  }
  return managed;
}

function findOpenManagedBackportPr(repoSlug, targetBranch, ghEnv, secretsToRedact, resolutions, repoRoot) {
  return findOpenManagedBackportPrs(repoSlug, targetBranch, ghEnv, secretsToRedact, resolutions, repoRoot)[0] || null;
}

export function classifyPrListStates(prs) {
  if (!Array.isArray(prs) || prs.length === 0) {
    return { status: 'none', prNumber: null };
  }
  prs = prs.filter((pr) => pr?.isCrossRepository === false || !Object.hasOwn(pr || {}, 'isCrossRepository'));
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
      'all',
      '--limit',
      '100',
      '--json',
      'number,state,mergedAt,isCrossRepository',
    ],
    { env: ghEnv, timeout: PR_HISTORY_TIMEOUT_MS },
  );
  if (!res.ok) {
    throw new Error(
      `Failed to inspect PR history for ${branchName}: ${redactSecrets(formatCommandOutput(res, 500), secretsToRedact)}`,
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
  targetRef = null,
  protectedPaths = PROTECTED_PATHS,
  allowRootLockfile = false,
}) {
  const nameArgs = targetRef ? ['diff', '--name-only', baseRef, targetRef] : ['diff', '--cached', '--name-only', baseRef];
  const stagedFilesOut = runGit(nameArgs, { cwd: repoRoot }).trim();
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
  const diffArgs = targetRef ? ['diff', baseRef, targetRef] : ['diff', '--cached', baseRef];
  const diffOut = runGit(diffArgs, { cwd: repoRoot });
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
    tryRunGit(['rm', '-rf', '--ignore-unmatch', '-q', '--', relPath], { cwd: repoRoot });
    fs.rmSync(path.join(repoRoot, relPath), { recursive: true, force: true });
    if (tryRunGit(['cat-file', '-e', `${baseRef}:${relPath}`], { cwd: repoRoot }).ok) {
      runGit(['checkout', baseRef, '--', relPath], { cwd: repoRoot });
    }
  }
}

export function clearStaleGitIndexLock(repoRoot) {
  const lockPathRes = tryRunGit(['rev-parse', '--git-path', 'index.lock'], { cwd: repoRoot });
  if (!lockPathRes.ok) {
    return;
  }
  const relLock = lockPathRes.stdout.trim();
  if (!relLock) {
    return;
  }
  fs.rmSync(path.resolve(repoRoot, relLock), { force: true });
}

export function tryResetBranchToBase(repoRoot, baseRef, depTracker = null, baseDepsKey = null) {
  tryRunGit(['cherry-pick', '--abort'], { cwd: repoRoot });
  const resetRes = tryRunGit(['reset', '--hard', baseRef], { cwd: repoRoot });
  if (!resetRes.ok) {
    return { ok: false, error: formatCommandOutput(resetRes, 500) };
  }
  const cleanRes = tryRunGit(['clean', '-fd'], { cwd: repoRoot });
  if (!cleanRes.ok) {
    return { ok: false, error: formatCommandOutput(cleanRes, 500) };
  }
  const untrackedRes = tryRunGit(['ls-files', '--others', '--exclude-standard', '--directory', '-z'], {
    cwd: repoRoot,
  });
  if (!untrackedRes.ok) {
    return {
      ok: false,
      error: `Failed to inspect untracked entries after git clean -fd: ${formatCommandOutput(untrackedRes, 500)}`,
    };
  }
  const remainingUntracked = untrackedRes.stdout.split('\0').filter(Boolean);
  if (remainingUntracked.length > 0) {
    return {
      ok: false,
      error: `git clean -fd left untracked entries in checkout (${remainingUntracked.slice(0, 5).join(', ')}); refusing to reuse checkout without force-deleting nested repositories`,
    };
  }
  if (depTracker && depTracker.installedKey !== null && depTracker.installedKey !== baseDepsKey) {
    try {
      fs.rmSync(path.join(repoRoot, 'node_modules'), { recursive: true, force: true });
    } catch (rmErr) {
      return { ok: false, error: rmErr instanceof Error ? rmErr.message : String(rmErr) };
    }
    depTracker.installedKey = null;
  }
  return { ok: true, error: null };
}

export function resetBranchToBase(repoRoot, baseRef, depTracker = null, baseDepsKey = null) {
  const resetRes = tryResetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
  if (!resetRes.ok) {
    throw new Error(`git reset/clean to ${baseRef} failed: ${resetRes.error}`);
  }
}

function appendPrepareOnlyRecoveryDetails({
  errMsg,
  body,
  resetRes,
  restoreRes,
  baseRef,
  startingHeadState,
}) {
  let nextErrMsg = errMsg;
  let nextBody = body;
  const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
  if (resetRes && !resetRes.ok) {
    nextErrMsg += ` (recovery stopped: reset to ${baseRef} failed; checkout was not restored to ${targetLabel}: ${resetRes.error})`;
    nextBody += `\n\nRecovery stopped: reset to \`${baseRef}\` failed; checkout was not restored to \`${targetLabel}\`:\n\`\`\`\n${resetRes.error}\n\`\`\``;
  } else if (restoreRes && !restoreRes.ok) {
    nextErrMsg += ` (recovery reset ${baseRef} but failed to restore starting checkout ${targetLabel}: ${restoreRes.error})`;
    nextBody += `\n\nRecovery reset \`${baseRef}\` but failed to restore starting checkout \`${targetLabel}\`:\n\`\`\`\n${restoreRes.error}\n\`\`\``;
  }
  return { errMsg: nextErrMsg, body: nextBody };
}

export function snapshotWorkingTreeState(repoRoot) {
  const status = runGit(['status', '--porcelain', '-uall'], { cwd: repoRoot });
  const diff = runGit(['diff', '--binary', 'HEAD'], { cwd: repoRoot });
  const cachedDiff = runGit(['diff', '--cached', '--binary', 'HEAD'], { cwd: repoRoot });
  const untrackedOut = runGit(['ls-files', '--others', '--exclude-standard', '-z'], { cwd: repoRoot });
  const untrackedFiles = untrackedOut.split('\0').filter(Boolean).sort((a, b) => a.localeCompare(b));
  const untrackedHashes = {};
  for (const relPath of untrackedFiles) {
    const absPath = path.join(repoRoot, relPath);
    try {
      const stat = fs.lstatSync(absPath);
      if (stat.isSymbolicLink()) {
        untrackedHashes[relPath] = `symlink:${fs.readlinkSync(absPath)}`;
      } else if (stat.isFile()) {
        untrackedHashes[relPath] = crypto.createHash('sha256').update(fs.readFileSync(absPath)).digest('hex');
      } else {
        untrackedHashes[relPath] = `mode:${stat.mode}`;
      }
    } catch {
      untrackedHashes[relPath] = 'missing';
    }
  }
  return { status, diff, cachedDiff, untrackedHashes };
}

export function didWorkingTreeChange(before, after) {
  if (!before || !after) {
    return true;
  }
  if (before.status !== after.status || before.diff !== after.diff || before.cachedDiff !== after.cachedDiff) {
    return true;
  }
  return JSON.stringify(before.untrackedHashes || {}) !== JSON.stringify(after.untrackedHashes || {});
}

function resolveCanonicalCheckPath(targetPath) {
  try {
    return fs.realpathSync(targetPath);
  } catch {
    const abs = path.resolve(targetPath);
    try {
      return path.join(fs.realpathSync(path.dirname(abs)), path.basename(abs));
    } catch {
      return abs;
    }
  }
}

function listPreExistingIgnored(repoRoot) {
  const entries = runGit(['ls-files', '--others', '--ignored', '--exclude-standard', '--directory', '-z'], {
    cwd: repoRoot,
  })
    .split('\0')
    .filter(Boolean);
  const files = new Set();
  const dirs = [];
  for (const entry of entries) {
    if (entry.endsWith('/')) {
      dirs.push(entry);
    } else {
      files.add(entry);
    }
  }
  return { files, dirs, size: files.size + dirs.length };
}

function findExposedIgnoredFiles(repoRoot, preExistingIgnored) {
  if (!preExistingIgnored || preExistingIgnored.size === 0) {
    return [];
  }
  const untracked = runGit(['ls-files', '--others', '--exclude-standard', '-z'], { cwd: repoRoot })
    .split('\0')
    .filter(Boolean);
  return untracked.filter(
    (relPath) =>
      preExistingIgnored.files.has(relPath) || preExistingIgnored.dirs.some((dir) => relPath.startsWith(dir)),
  );
}

function doesPathCollideWithIgnored(repoRoot, relPath, preExistingIgnored) {
  if (!relPath || !preExistingIgnored || preExistingIgnored.size === 0) {
    return false;
  }
  const clean = relPath.replace(/\/+$/, '');
  const asDir = `${clean}/`;
  if (preExistingIgnored.files.has(clean)) {
    return true;
  }
  if (preExistingIgnored.dirs.some((dir) => dir === asDir || dir.startsWith(asDir))) {
    return true;
  }
  for (const file of preExistingIgnored.files) {
    if (file.startsWith(asDir) || clean.startsWith(`${file}/`)) {
      return true;
    }
  }
  const underIgnoredDir = preExistingIgnored.dirs.some((dir) => clean.startsWith(dir));
  if (!underIgnoredDir) {
    return false;
  }
  if (lstatIfExists(path.join(repoRoot, clean))) {
    return true;
  }
  const parts = clean.split('/');
  for (let i = 1; i < parts.length; i += 1) {
    const ancestor = parts.slice(0, i).join('/');
    const ancestorStat = lstatIfExists(path.join(repoRoot, ancestor));
    if (ancestorStat && !ancestorStat.isDirectory()) {
      return true;
    }
  }
  return false;
}

function findCandidateIgnoredCollisions(repoRoot, sha, preExistingIgnored) {
  if (!preExistingIgnored || preExistingIgnored.size === 0) {
    return [];
  }
  const changed = runGit(['diff-tree', '--no-commit-id', '--name-only', '-r', '--root', '-z', sha], { cwd: repoRoot })
    .split('\0')
    .filter(Boolean);
  return changed.filter((relPath) => doesPathCollideWithIgnored(repoRoot, relPath, preExistingIgnored));
}

export function restoreStartingHead(repoRoot, startingHeadState) {
  if (!startingHeadState?.sha) {
    return { ok: true, error: null };
  }
  const res = startingHeadState.branch
    ? tryRunGit(['checkout', '--no-overwrite-ignore', startingHeadState.branch], { cwd: repoRoot })
    : tryRunGit(['checkout', '--no-overwrite-ignore', '--detach', startingHeadState.sha], { cwd: repoRoot });
  return {
    ok: res.ok,
    error: res.ok ? null : formatCommandOutput(res, 500),
  };
}

function assertNoExposedIgnoredBeforeStaging(repoRoot, baseRef, preExistingIgnored, startingHeadState) {
  const exposedIgnored = findExposedIgnoredFiles(repoRoot, preExistingIgnored);
  if (exposedIgnored.length === 0) {
    return;
  }
  const primaryMsg = `Candidate changes exposed previously ignored local files as untracked (${exposedIgnored.slice(0, 5).join(', ')}); run in a clean checkout instead.`;
  tryRunGit(['cherry-pick', '--abort'], { cwd: repoRoot });
  const resetRes = tryRunGit(['reset', '--hard', baseRef], { cwd: repoRoot });
  if (!resetRes.ok) {
    throw new Error(
      `${primaryMsg} (recovery stopped: git reset --hard ${baseRef} failed; checkout was not restored: ${formatCommandOutput(resetRes, 500)})`,
    );
  }
  const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
  if (!restoreRes.ok) {
    const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
    throw new Error(
      `${primaryMsg} (recovery reset ${baseRef} but failed to restore starting checkout ${targetLabel}: ${restoreRes.error})`,
    );
  }
  throw new Error(primaryMsg);
}

function stageAllSafely(repoRoot, { baseRef, preExistingIgnored, startingHeadState }) {
  assertNoExposedIgnoredBeforeStaging(repoRoot, baseRef, preExistingIgnored, startingHeadState);
  runGit(['add', '-A'], { cwd: repoRoot });
}

export function assertCleanTrackedCheckout(
  repoRoot,
  { rejectUntracked = false, allowedUntrackedDirs = [], allowedUntrackedFiles = [], protectedPaths = [] } = {},
) {
  const dirtyTracked = runGit(['status', '--porcelain', '--untracked-files=no'], { cwd: repoRoot }).trim();
  if (dirtyTracked) {
    const preview = dirtyTracked.split('\n').slice(0, 5).join(', ');
    throw new Error(
      `Refusing to run with pre-staged or modified tracked files in ${repoRoot} (${preview}); commit, stash, or clean tracked changes first.`,
    );
  }
  const repoReal = fs.realpathSync(repoRoot);
  if (protectedPaths.length > 0) {
    const ignoredRaw = runGit(
      ['ls-files', '--others', '--ignored', '--exclude-standard', '--directory', '-z', '--', ...protectedPaths],
      { cwd: repoRoot },
    );
    const ignoredProtected = ignoredRaw.split('\0').filter(Boolean);
    if (ignoredProtected.length > 0) {
      const preview = ignoredProtected.slice(0, 5).join(', ');
      throw new Error(
        `Refusing to run with ignored local files under protected paths in ${repoRoot} (${preview}); move or remove them first so restoration cannot delete them.`,
      );
    }
  }
  if (!rejectUntracked) {
    return;
  }
  const allowedRealDirs = allowedUntrackedDirs
    .filter(Boolean)
    .map(resolveCanonicalCheckPath)
    .filter((dir) => dir !== repoReal);
  const allowedRealFiles = new Set(allowedUntrackedFiles.filter(Boolean).map(resolveCanonicalCheckPath));
  const untrackedRaw = runGit(['ls-files', '--others', '--exclude-standard', '-z'], { cwd: repoRoot });
  const untrackedFiles = untrackedRaw
    .split('\0')
    .filter(Boolean)
    .filter((relPath) => {
      const absCandidate = path.resolve(repoReal, relPath);
      if (allowedRealFiles.has(absCandidate)) {
        return false;
      }
      if (allowedRealDirs.length === 0) {
        return true;
      }
      return !allowedRealDirs.some((allowedDir) => {
        const rel = path.relative(allowedDir, absCandidate);
        return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
      });
    });
  if (untrackedFiles.length > 0) {
    const preview = untrackedFiles.slice(0, 5).join(', ');
    throw new Error(
      `Refusing to run with untracked files in ${repoRoot} (${preview}); remove, ignore, or move them outside the checkout first.`,
    );
  }
}

function isConfirmedAbsentGitRefPath(repoRoot, ref, filePath, showRes, runGitCmd) {
  const refRes = runGitCmd(['rev-parse', '--verify', '--quiet', `${ref}^{commit}`], { cwd: repoRoot });
  if (refRes.status === 1 && !refRes.error && !refRes.signal) {
    if (String(refRes.stderr || '').trim()) {
      throw new Error(
        `Ref ${ref} could not be confirmed absent before reading ${filePath}: ${formatCommandOutput(refRes, 500)}`,
      );
    }
    if (VALID_SHA_RE.test(String(ref || ''))) {
      throw new Error(`Commit ${ref} could not be resolved before reading ${filePath}: ${formatCommandOutput(showRes, 500)}`);
    }
    const candidateRefs = [`refs/heads/${ref}`, `refs/remotes/${ref}`, `refs/tags/${ref}`, ref];
    const refListRes = runGitCmd(
      ['for-each-ref', '--format=%(refname) %(objectname)', ...candidateRefs],
      { cwd: repoRoot },
    );
    if (!refListRes.ok || String(refListRes.stderr || '').trim()) {
      throw new Error(`Failed to inspect refs for ${ref} before reading ${filePath}: ${formatCommandOutput(refListRes, 500)}`);
    }
    const exactRefs = new Set(candidateRefs);
    const matchedExact = String(refListRes.stdout || '')
      .split(/\r?\n/)
      .map((line) => line.trim().split(' ')[0])
      .some((refName) => exactRefs.has(refName));
    if (matchedExact) {
      throw new Error(
        `Ref ${ref} exists but cannot be resolved to a commit before reading ${filePath}: ${formatCommandOutput(showRes, 500)}`,
      );
    }
    return true;
  }
  if (!refRes.ok) {
    throw new Error(`Failed to verify ref ${ref} before reading ${filePath}: ${formatCommandOutput(refRes, 500)}`);
  }
  const treeRes = runGitCmd(['ls-tree', '--name-only', ref, '--', filePath], { cwd: repoRoot });
  if (!treeRes.ok) {
    throw new Error(`Failed to inspect ${ref}:${filePath}: ${formatCommandOutput(treeRes, 500)}`);
  }
  return !String(treeRes.stdout || '').trim();
}

export function readJsonFromGitRef(
  repoRoot,
  ref,
  filePath,
  { strict = false, expectObject = false, maxBuffer, runGitCmd = tryRunGit } = {},
) {
  const showOpts = { cwd: repoRoot, ...(maxBuffer ? { maxBuffer } : {}) };
  const res = runGitCmd(['show', `${ref}:${filePath}`], showOpts);
  if (!res.ok) {
    if (!strict || isConfirmedAbsentGitRefPath(repoRoot, ref, filePath, res, runGitCmd)) {
      return null;
    }
    throw new Error(`Failed to read ${ref}:${filePath}: ${formatCommandOutput(res, 500)}`);
  }
  let parsed;
  try {
    parsed = JSON.parse(res.stdout);
  } catch (error) {
    if (strict) {
      throw new Error(`Invalid JSON in ${ref}:${filePath}: ${error instanceof Error ? error.message : String(error)}`);
    }
    return null;
  }
  if (expectObject && (!parsed || typeof parsed !== 'object' || Array.isArray(parsed))) {
    if (strict) {
      throw new Error(`Expected JSON object in ${ref}:${filePath}`);
    }
    return null;
  }
  return parsed;
}

function packageDepsSnapshot(pkg) {
  return JSON.stringify({
    dependencies: pkg?.dependencies ?? {},
    optionalDependencies: pkg?.optionalDependencies ?? {},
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
  const lockRes = tryRunGit(['show', `${ref}:bun.lock`], {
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
  const tagsRes = tryRunGit(['tag', '-l', '8.*'], { cwd: repoRoot });
  const tags = tagsRes.ok ? tagsRes.stdout.split('\n').map((s) => s.trim()).filter(Boolean) : [];
  return highestVersion([pkgVersion, ...tags]) || pkgVersion;
}

function ensureLabels(repo, env, run = tryRun) {
  const labels = [
    ['automated', '0e8a16', 'Fully automated workflow-managed change'],
    ['needs-attention', 'b60205', 'Needs human follow-up'],
    ['merge-conflict', 'd93f0b', 'Merge conflict detected during automation'],
    ['lts-backport', '1d76db', 'Automated backport onto an LTS Capacitor branch'],
    ['v9-backport', '5319e7', 'Automated backport from main (v9) onto v8'],
  ];
  for (const [name, color, description] of labels) {
    if (!run('gh', ['api', `repos/${repo}/labels/${name}`], { env, timeout: 30_000 }).ok) {
      run('gh', ['label', 'create', name, '--repo', repo, '--color', color, '--description', description], {
        env,
        timeout: 30_000,
      });
    }
  }
}

function createOrUpdateIssue(repo, title, body, searchTitle, env, commentOnExisting = true, run = tryRun) {
  const hasIssuesRes = run('gh', ['api', `repos/${repo}`, '--jq', '.has_issues'], { env, timeout: 30_000 });
  if (!hasIssuesRes.ok || hasIssuesRes.stdout.trim() !== 'true') {
    return null;
  }
  const existing = run(
    'gh',
    ['issue', 'list', '--repo', repo, '--state', commentOnExisting ? 'open' : 'all', '--search', `${searchTitle} in:title`,
      '--json', 'number,title', '-q', commentOnExisting ? '.[0].number // empty' :
        `[.[] | select(.title == ${JSON.stringify(title)})][0].number // empty`],
    { env, timeout: 30_000 },
  );
  // Failed lookups cannot establish that creating a new issue is safe.
  if (!existing.ok) return null;
  if (existing.stdout.trim()) {
    const num = existing.stdout.trim();
    if (commentOnExisting) {
      run('gh', ['issue', 'comment', num, '--repo', repo, '--body', body], { env, timeout: 30_000 });
    }
    return num;
  }
  ensureLabels(repo, env, run);
  const created = run(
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

const FROZEN_LOCKFILE_MISMATCH_PATTERNS = [
  /lockfile had changes/i,
  /lockfile is frozen/i,
  /frozen lockfile/i,
  /requires a lockfile/i,
  /lockfile mismatch/i,
  /lockfile is out of (?:date|sync)/i,
  /out of (?:date|sync) lockfile/i,
  /missing lockfile/i,
  /cannot find lockfile/i,
];

export function isFrozenLockfileMismatchError(rawOutput) {
  const text = String(rawOutput || '');
  if (
    !text ||
    /ETIMEDOUT|ECONNRESET|ECONNREFUSED|ENOTFOUND|EAI_AGAIN|FailedToOpenSocket|Insufficient remaining workflow budget/i.test(
      text,
    )
  ) {
    return false;
  }
  return FROZEN_LOCKFILE_MISMATCH_PATTERNS.some((pattern) => pattern.test(text));
}

function isCommandTimeout(res) {
  return Boolean(res && String(res.error || '').includes('ETIMEDOUT'));
}

function isBudgetExhaustedFailure(res, startTime, totalBudgetMs, nowFn = Date.now) {
  if (!startTime || !totalBudgetMs || res?.cleanupConfirmed === false || !isCommandTimeout(res)) {
    return false;
  }
  return totalBudgetMs - (nowFn() - startTime) < MIN_STEP_TIMEOUT_MS;
}

function runSanitizedBunStep({
  repoRoot,
  args,
  label,
  toolEnv,
  startTime,
  totalBudgetMs,
  nowFn = Date.now,
  runCommand = tryRun,
}) {
  const timeout = remainingStepTimeoutMs(startTime, totalBudgetMs, nowFn);
  if (timeout === null) {
    return {
      ok: false,
      cleanupConfirmed: true,
      budgetExhausted: true,
      frozenLockfileMismatch: false,
      rawOutput: '',
      error: `Insufficient remaining workflow budget before ${label}`,
    };
  }
  const res = runCommand('bun', args, { cwd: repoRoot, env: toolEnv, timeout });
  if (!res.ok) {
    const fullOutput = [res.stdout, res.stderr, res.error].filter(Boolean).join('\n').trim();
    const rawOutput = formatCommandOutput(res, 800);
    return {
      ok: false,
      cleanupConfirmed: res.cleanupConfirmed !== false,
      budgetExhausted: isBudgetExhaustedFailure(res, startTime, totalBudgetMs, nowFn),
      frozenLockfileMismatch: isFrozenLockfileMismatchError(fullOutput),
      rawOutput,
      error: `${label} failed: ${rawOutput}`,
    };
  }
  return { ok: true, cleanupConfirmed: true, budgetExhausted: false, frozenLockfileMismatch: false, rawOutput: '', error: null };
}

function ensureBaseDependencies({
  repoRoot,
  startTime,
  totalBudgetMs,
  depTracker,
  nowFn = Date.now,
  runCommand = tryRun,
}) {
  const nodeModulesPath = path.join(repoRoot, 'node_modules');
  const currentDepsKey = computeDepsFingerprint(repoRoot);
  if (fs.existsSync(nodeModulesPath)) {
    if (!depTracker || depTracker.installedKey === currentDepsKey) {
      return { ok: true, cleanupConfirmed: true, error: null };
    }
    fs.rmSync(nodeModulesPath, { recursive: true, force: true });
    depTracker.installedKey = null;
  }

  const toolEnv = buildSanitizedToolEnv();
  if (depTracker) {
    depTracker.installedKey = 'dirty';
  }
  const installRes = runSanitizedBunStep({
    repoRoot,
    args: ['install', '--frozen-lockfile', '--ignore-scripts'],
    label: 'Base bun install --frozen-lockfile --ignore-scripts',
    toolEnv,
    startTime,
    totalBudgetMs,
    nowFn,
    runCommand,
  });
  if (!installRes.ok) {
    if (installRes.cleanupConfirmed === false) {
      return {
        ok: false,
        cleanupConfirmed: false,
        budgetExhausted: false,
        error: `Refusing to reuse checkout after unconfirmed process cleanup: ${installRes.error}`,
      };
    }
    if (installRes.budgetExhausted) {
      return installRes;
    }
    if (installRes.frozenLockfileMismatch) {
      return {
        ok: false,
        cleanupConfirmed: true,
        basePrerequisiteFailure: true,
        budgetExhausted: false,
        error: `Base branch lockfile is out of sync (Base bun install --frozen-lockfile --ignore-scripts failed): ${installRes.error}`,
      };
    }
    return installRes;
  }
  if (depTracker) {
    depTracker.installedKey = computeDepsFingerprint(repoRoot);
  }
  return { ok: true, cleanupConfirmed: true, error: null };
}

function installCandidateDependencies({
  repoRoot,
  depsChanged,
  toolEnv,
  startTime,
  totalBudgetMs,
  depTracker,
  nowFn = Date.now,
}) {
  const nodeModulesPath = path.join(repoRoot, 'node_modules');
  const hasNodeModules = fs.existsSync(nodeModulesPath);
  const currentDepsKey = computeDepsFingerprint(repoRoot);
  const keyMismatch = Boolean(depTracker && depTracker.installedKey !== currentDepsKey);

  if (!depsChanged && hasNodeModules && !keyMismatch) {
    return { ok: true, cleanupConfirmed: true, budgetExhausted: false, error: null };
  }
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
      nowFn,
    });
    if (!updateLockRes.ok) {
      return updateLockRes;
    }
  }
  const installRes = runSanitizedBunStep({
    repoRoot,
    args: ['install', '--frozen-lockfile', '--ignore-scripts'],
    label: 'bun install --frozen-lockfile --ignore-scripts',
    toolEnv,
    startTime,
    totalBudgetMs,
    nowFn,
  });
  if (!installRes.ok) {
    if (installRes.cleanupConfirmed === false || installRes.budgetExhausted) {
      return installRes;
    }
    if (!depsChanged && installRes.frozenLockfileMismatch) {
      return {
        ok: false,
        cleanupConfirmed: true,
        basePrerequisiteFailure: true,
        budgetExhausted: false,
        error: `Base branch lockfile is out of sync (bun install --frozen-lockfile --ignore-scripts failed with unchanged dependencies): ${installRes.error}`,
      };
    }
    return installRes;
  }
  if (depTracker) {
    depTracker.installedKey = computeDepsFingerprint(repoRoot);
  }
  return { ok: true, cleanupConfirmed: true, budgetExhausted: false, error: null };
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
  nowFn = Date.now,
  preExistingIgnored = { files: new Set(), dirs: [], size: 0 },
  startingHeadState = null,
}) {
  restoreProtectedPaths(repoRoot, baseRef, protectedPaths);
  const dirtyCheck = runGit(['status', '--porcelain'], { cwd: repoRoot }).trim();
  if (!dirtyCheck) {
    return { ok: true, empty: true, markers: [], error: null, versionInfo: null, depsChanged: false, cleanupConfirmed: true };
  }

  assertNoExposedIgnoredBeforeStaging(repoRoot, baseRef, preExistingIgnored, startingHeadState);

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
      cleanupConfirmed: true,
    };
  }

  // Stage all changes (including new files) so diff --cached catches markers in newly created files too.
  stageAllSafely(repoRoot, { baseRef, preExistingIgnored, startingHeadState });
  const initialMarkerDiff = runGit(['diff', '--cached', baseRef], { cwd: repoRoot });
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
      cleanupConfirmed: true,
    };
  }

  const basePkg = readJsonFromGitRef(repoRoot, baseRef, 'package.json');
  const currentPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8'));
  const depsChanged = packageDepsSnapshot(basePkg) !== packageDepsSnapshot(currentPkg);

  if (!skipBuildChecks) {
    const toolEnv = buildSanitizedToolEnv();
    const fail = (
      err,
      { markers: stepMarkers = [], cleanupConfirmed = true, basePrerequisiteFailure = false, budgetExhausted = false } = {},
    ) => ({
      ok: false,
      empty: false,
      markers: stepMarkers,
      error: err,
      versionInfo,
      depsChanged,
      cleanupConfirmed,
      basePrerequisiteFailure,
      budgetExhausted,
    });

    const installRes = installCandidateDependencies({
      repoRoot,
      depsChanged,
      toolEnv,
      startTime,
      totalBudgetMs,
      depTracker,
      nowFn,
    });
    if (!installRes.ok) {
      return fail(installRes.error, {
        cleanupConfirmed: installRes.cleanupConfirmed !== false,
        basePrerequisiteFailure: Boolean(installRes.basePrerequisiteFailure),
        budgetExhausted: Boolean(installRes.budgetExhausted),
      });
    }

    for (const [args, label] of [
      [['run', 'build'], 'bun run build'],
      [['run', 'check:wiring'], 'bun run check:wiring'],
    ]) {
      const stepRes = runSanitizedBunStep({ repoRoot, args, label, toolEnv, startTime, totalBudgetMs, nowFn });
      if (!stepRes.ok) {
        return fail(stepRes.error, {
          cleanupConfirmed: stepRes.cleanupConfirmed !== false,
          budgetExhausted: Boolean(stepRes.budgetExhausted),
        });
      }
    }

    const prettierWriteTimeout = remainingStepTimeoutMs(startTime, totalBudgetMs, nowFn);
    if (prettierWriteTimeout === null) {
      return fail('Insufficient remaining workflow budget before bun run prettier -- --write', {
        budgetExhausted: true,
      });
    }
    const prettierRes = tryRun('bun', ['run', 'prettier', '--', '--write'], {
      cwd: repoRoot,
      env: toolEnv,
      timeout: prettierWriteTimeout,
    });
    if (prettierRes.cleanupConfirmed === false) {
      return fail(
        `Refusing to reuse checkout after unconfirmed process cleanup during bun run prettier -- --write: ${formatCommandOutput(prettierRes, 800)}`,
        { cleanupConfirmed: false },
      );
    }
    if (!prettierRes.ok && isBudgetExhaustedFailure(prettierRes, startTime, totalBudgetMs, nowFn)) {
      return fail(`bun run prettier -- --write failed: ${formatCommandOutput(prettierRes, 800)}`, {
        budgetExhausted: true,
      });
    }

    for (const [args, label] of [
      [['run', 'eslint'], 'bun run eslint'],
      [['run', 'prettier', '--', '--check'], 'bun run prettier -- --check'],
    ]) {
      const stepRes = runSanitizedBunStep({ repoRoot, args, label, toolEnv, startTime, totalBudgetMs, nowFn });
      if (!stepRes.ok) {
        return fail(stepRes.error, {
          cleanupConfirmed: stepRes.cleanupConfirmed !== false,
          budgetExhausted: Boolean(stepRes.budgetExhausted),
        });
      }
    }
  }

  stageAllSafely(repoRoot, { baseRef, preExistingIgnored, startingHeadState });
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
      cleanupConfirmed: true,
    };
  }

  return { ok: true, empty: false, markers: [], error: null, versionInfo, depsChanged, cleanupConfirmed: true };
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
    '4. NEVER modify protected paths: .github/workflows/, .github/actions/, .github/scripts/, .github/lts-backport.json, .github/sibling-sync.json, .github/v9-backport-state.json, scripts/test-release-workflows.mjs, example-app/android/, example-app/ios/, android/gradle/, android/gradlew, android/gradlew.bat, CHANGELOG.md, bun.lock, example-app/bun.lock.',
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
  const codexTmpDir = createPrivateTempDir('capgo-codex-');
  try {
    const codexEnv = {
      ...buildSanitizedToolEnv(),
      TMPDIR: codexTmpDir,
      CODEX_API_KEY: resolvedKey,
    };
    const cmd = codexBin || 'bunx';
    const args = codexBin
      ? ['exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-']
      : ['--bun', CODEX_CLI_PACKAGE, 'exec', '--sandbox', 'workspace-write', '--ephemeral', '-m', model, '-'];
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
  const posixStateFile = stripEdgeSlashes(String(stateFile).replaceAll('\\', '/'), true);
  if (!posixStateFile || posixStateFile.startsWith('..') || posixStateFile.includes('/../')) {
    throw new Error(`Unsafe stateFile path: ${stateFile}`);
  }

  let parentSha = null;
  const remoteRefRes = tryRunGit(['rev-parse', '--verify', `refs/remotes/${remote}/${stateBranch}^{commit}`], {
    cwd: repoRoot,
  });
  if (remoteRefRes.ok && remoteRefRes.stdout.trim()) {
    parentSha = remoteRefRes.stdout.trim();
  } else {
    const localRefRes = tryRunGit(['rev-parse', '--verify', `refs/heads/${stateBranch}^{commit}`], {
      cwd: repoRoot,
    });
    if (localRefRes.ok && localRefRes.stdout.trim()) {
      parentSha = localRefRes.stdout.trim();
    }
  }

  const serializedState = `${JSON.stringify(state, null, 2)}\n`;
  const blobSha = runGit(['hash-object', '-w', '--stdin'], {
    cwd: repoRoot,
    input: serializedState,
  }).trim();

  const indexTmpDir = createPrivateTempDir('capgo-git-idx-');
  let treeSha = '';
  try {
    const tempIndexFile = path.join(indexTmpDir, 'index');
    const indexEnv = { ...buildSanitizedToolEnv(), GIT_INDEX_FILE: tempIndexFile };
    if (parentSha) {
      runGit(['read-tree', parentSha], { cwd: repoRoot, env: indexEnv });
    }
    runGit(['update-index', '--add', '--cacheinfo', `100644,${blobSha},${posixStateFile}`], {
      cwd: repoRoot,
      env: indexEnv,
    });
    treeSha = runGit(['write-tree'], { cwd: repoRoot, env: indexEnv }).trim();
  } finally {
    fs.rmSync(indexTmpDir, { recursive: true, force: true });
  }

  if (parentSha) {
    const parentTreeSha = runGit(['rev-parse', `${parentSha}^{tree}`], { cwd: repoRoot }).trim();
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
  const commitSha = runGit(commitArgs, { cwd: repoRoot }).trim();

  if (!skipPush) {
    const pushRes = tryRunGitRemote(['push', remote, `${commitSha}:refs/heads/${stateBranch}`], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
    if (!pushRes.ok) {
      const error = redactSecrets(formatCommandOutput(pushRes, 800), secretsToRedact);
      console.warn(`Warning: could not push state update to ${remote}/${stateBranch}: ${error}`);
      return { ok: false, changed: true, commitSha: null, error };
    }
  }

  runGit(['update-ref', `refs/heads/${stateBranch}`, commitSha], { cwd: repoRoot });
  runGit(['update-ref', `refs/remotes/${remote}/${stateBranch}`, commitSha], { cwd: repoRoot });
  console.log(`Recorded queue state in ${stateFile} on ${skipPush ? `local branch ${stateBranch}` : stateBranch}.`);
  return { ok: true, changed: true, commitSha, error: null };
}

function observeRemoteBranchHead({
  repoRoot,
  branchName,
  skipRemoteFetch = false,
  ghToken = '',
  timeout = DEFAULT_CMD_TIMEOUT_MS,
  secretsToRedact = [],
  fallbackHeadSha = '',
  runRemote = tryRunGitRemote,
}) {
  if (!skipRemoteFetch) {
    const lsRes = runRemote(['ls-remote', '--heads', 'origin', `refs/heads/${branchName}`], {
      cwd: repoRoot,
      ghToken,
      timeout,
      secretsToRedact,
    });
    if (!lsRes.ok) {
      return {
        ok: false,
        timedOut: String(lsRes.error || '').includes('ETIMEDOUT'),
        cleanupConfirmed: lsRes.cleanupConfirmed !== false,
        error: redactSecrets(formatCommandOutput(lsRes, 500), secretsToRedact),
        headSha: '',
      };
    }
    const firstLine = String(lsRes.stdout || '')
      .split(/\r?\n/)
      .map((line) => line.trim())
      .find(Boolean);
    const remoteSha = firstLine ? firstLine.split(/\s+/)[0] || '' : '';
    return {
      ok: true,
      timedOut: false,
      cleanupConfirmed: true,
      error: null,
      headSha: VALID_SHA_RE.test(remoteSha) ? remoteSha : '',
    };
  }
  const localRemoteRef = tryRunGit(['rev-parse', '--verify', `refs/remotes/origin/${branchName}^{commit}`], {
    cwd: repoRoot,
  });
  if (localRemoteRef.ok && VALID_SHA_RE.test(localRemoteRef.stdout.trim())) {
    return {
      ok: true,
      timedOut: false,
      cleanupConfirmed: true,
      error: null,
      headSha: localRemoteRef.stdout.trim(),
    };
  }
  const cleanFallback = String(fallbackHeadSha || '').trim();
  return {
    ok: true,
    timedOut: false,
    cleanupConfirmed: true,
    error: null,
    headSha: VALID_SHA_RE.test(cleanFallback) ? cleanFallback : '',
  };
}

function fetchRemoteStateBranch({
  repoRoot,
  stateBranch,
  ghToken = '',
  secretsToRedact = [],
  runRemote = tryRunGitRemote,
}) {
  const fetchRes = runRemote(
    ['fetch', '--no-tags', 'origin', `+refs/heads/${stateBranch}:refs/remotes/origin/${stateBranch}`],
    {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    },
  );
  if (fetchRes.ok) {
    return { absent: false };
  }
  const headRes = observeRemoteBranchHead({
    repoRoot,
    branchName: stateBranch,
    skipRemoteFetch: false,
    ghToken,
    secretsToRedact,
    runRemote,
  });
  const fetchDetail = redactSecrets(formatCommandOutput(fetchRes, 500), secretsToRedact);
  if (!headRes.ok) {
    throw new Error(`Failed to refresh queue state branch ${stateBranch}: ${fetchDetail}`);
  }
  if (headRes.headSha) {
    throw new Error(
      `Failed to refresh existing queue state branch ${stateBranch} (${headRes.headSha.slice(0, 8)}): ${fetchDetail}`,
    );
  }
  const deleteRefRes = tryRunGit(['update-ref', '-d', `refs/remotes/origin/${stateBranch}`], { cwd: repoRoot });
  if (!deleteRefRes.ok) {
    const deleteDetail = redactSecrets(formatCommandOutput(deleteRefRes, 500), secretsToRedact);
    throw new Error(`Failed to delete stale remote tracking ref refs/remotes/origin/${stateBranch}: ${deleteDetail}`);
  }
  return { absent: true };
}

export function rollbackStagedPublish(repoRoot, baseRef, primaryErr) {
  const resetRes = tryRunGit(['reset', '--hard', baseRef], { cwd: repoRoot });
  if (!resetRes.ok) {
    const primaryMsg = primaryErr instanceof Error ? primaryErr.message : String(primaryErr);
    const resetMsg = formatCommandOutput(resetRes, 500);
    throw new Error(
      `${primaryMsg} (rollback via git reset --hard ${baseRef} failed; the patch may still be staged: ${resetMsg})`,
    );
  }
  throw primaryErr instanceof Error ? primaryErr : new Error(String(primaryErr));
}

export function commitPushAndOpenPr({
  repoRoot,
  baseRef,
  targetBranch,
  branchName,
  sha,
  method,
  versionInfo,
  commitMsg,
  prTitle,
  prBody,
  protectedPaths,
  allowRootLockfile,
  stageAll = true,
  dryRun,
  skipPush,
  ghToken,
  repoSlug,
  ghEnv,
  secretsToRedact,
  depTracker,
  baseDepsKey,
  expectedRemoteHeadSha,
  preExistingIgnored = null,
  startingHeadState = null,
  validateDiff = validateStagedDiff,
  requireExistingPr = false,
  expectedPrNumber = '',
}) {
  if (stageAll && preExistingIgnored) {
    assertNoExposedIgnoredBeforeStaging(repoRoot, baseRef, preExistingIgnored, startingHeadState);
  }
  try {
    if (stageAll) {
      runGit(['add', '-A'], { cwd: repoRoot });
    }
    const finalStageCheck = validateDiff({
      repoRoot,
      baseRef,
      protectedPaths,
      allowRootLockfile,
    });
    if (!finalStageCheck.ok) {
      throw new Error(`Final staged diff validation failed for ${sha.slice(0, 8)}: ${finalStageCheck.error}`);
    }
    runGit(['commit', '-m', commitMsg], { cwd: repoRoot });
  } catch (preCommitErr) {
    if (stageAll) {
      const primaryMsg = preCommitErr instanceof Error ? preCommitErr.message : String(preCommitErr);
      const resetRes = tryResetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
      if (!resetRes.ok) {
        throw new Error(
          `${primaryMsg} (direct rollback via resetBranchToBase(${baseRef}) failed; changes may still be staged: ${resetRes.error})`,
        );
      }
      throw preCommitErr;
    }
    rollbackStagedPublish(repoRoot, baseRef, preCommitErr);
  }

  if (stageAll) {
    try {
      runGit(['checkout', '--no-overwrite-ignore', '-B', branchName, 'HEAD'], { cwd: repoRoot });
    } catch (branchSwitchErr) {
      const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
      if (!restoreRes.ok) {
        const switchMsg = branchSwitchErr instanceof Error ? branchSwitchErr.message : String(branchSwitchErr);
        const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
        throw new Error(`${switchMsg} (failed to restore starting checkout ${targetLabel}: ${restoreRes.error})`);
      }
      throw branchSwitchErr;
    }
  }

  if (dryRun || skipPush) {
    const titleFirstLine = commitMsg.split('\n')[0];
    const headSha = runGit(['rev-parse', 'HEAD'], { cwd: repoRoot }).trim();
    console.log(`[dry-run] Prepared backport commit on ${branchName} (${method}, ${versionInfo?.toVersion}): ${titleFirstLine}`);
    return { branch: branchName, sha, method, version: versionInfo?.toVersion || null, headSha, dryRun: true };
  }

  if (requireExistingPr && ghToken && repoSlug) {
    const authOptions = { cwd: repoRoot, env: ghEnv, timeout: 30_000 };
    if (expectedPrNumber) {
      const viewRes = tryRun(
        'gh',
        ['pr', 'view', String(expectedPrNumber), '--repo', repoSlug, '--json', 'state,baseRefName,headRefName,headRefOid,isCrossRepository'],
        authOptions,
      );
      if (!viewRes.ok) {
        throw new Error(
          `Refusing to push refresh for ${branchName}: could not verify open PR #${expectedPrNumber}: ${redactSecrets(formatCommandOutput(viewRes, 500), secretsToRedact)}`,
        );
      }
      const viewData = JSON.parse(viewRes.stdout || '{}');
      const headMatches = !expectedRemoteHeadSha || viewData.headRefOid === expectedRemoteHeadSha;
      if (
        viewData.state !== 'OPEN' ||
        viewData.baseRefName !== targetBranch ||
        viewData.headRefName !== branchName ||
        viewData.isCrossRepository !== false ||
        !headMatches
      ) {
        throw new Error(
          `Refusing to push refresh for ${branchName}: PR #${expectedPrNumber} is no longer open/authorized at expected head`,
        );
      }
    } else {
      const listRes = tryRun(
        'gh',
        ['pr', 'list', '--repo', repoSlug, '--base', targetBranch, '--head', branchName, '--state', 'open', '--json', 'number,headRefOid,isCrossRepository'],
        authOptions,
      );
      if (!listRes.ok) {
        throw new Error(
          `Refusing to push refresh for ${branchName}: could not verify open PR: ${redactSecrets(formatCommandOutput(listRes, 500), secretsToRedact)}`,
        );
      }
      const matched = (JSON.parse(listRes.stdout || '[]') || []).find(
        (p) => p.isCrossRepository === false && (!expectedRemoteHeadSha || p.headRefOid === expectedRemoteHeadSha),
      );
      if (!matched) {
        throw new Error(`Refusing to push refresh for ${branchName}: PR #? is no longer open/authorized at expected head`);
      }
    }
  }

  const leaseArg =
    expectedRemoteHeadSha === undefined
      ? '--force-with-lease'
      : `--force-with-lease=refs/heads/${branchName}:${expectedRemoteHeadSha}`;
  runGitRemote(['push', leaseArg, 'origin', `HEAD:refs/heads/${branchName}`], {
    cwd: repoRoot,
    ghToken,
    secretsToRedact,
  });
  const pushedHeadOid = runGit(['rev-parse', 'HEAD'], { cwd: repoRoot }).trim();
  const draftHead = method === 'conflict' ? pushedHeadOid : null;
  return openBackportPr({
    repoRoot,
    branchName,
    targetBranch,
    sha,
    method,
    versionInfo,
    ghToken,
    repoSlug,
    ghEnv,
    secretsToRedact,
    prTitle,
    prBody,
    draftHead,
    requireExistingPr,
    expectedPrNumber,
    expectedHeadOid: requireExistingPr ? pushedHeadOid : '',
    publishedHeadSha: pushedHeadOid,
  });
}

function verifyDraftHead(runPr, repoSlug, prNumber, draftHead, branchName, targetBranch) {
  if (!prNumber || !draftHead) throw new Error('Cannot verify published resolution draft');
  const fields = 'headRefOid,isDraft,state,headRefName,baseRefName,isCrossRepository';
  const actual = JSON.parse(runPr(['view', prNumber, '--repo', repoSlug, '--json', fields],
    'Failed to read resolution draft state'));
  if (actual.headRefOid !== draftHead || actual.isDraft !== true || actual.state !== 'OPEN' ||
      actual.headRefName !== branchName || actual.baseRefName !== targetBranch || actual.isCrossRepository !== false) {
    throw new Error(`Resolution draft #${prNumber} changed during publication. Inspect the branch before continuing.`);
  }
}

function openBackportPr({
  repoRoot,
  branchName,
  targetBranch,
  sha,
  method,
  versionInfo,
  ghToken,
  repoSlug,
  ghEnv,
  secretsToRedact,
  prTitle,
  prBody,
  draftHead,
  requireExistingPr = false,
  expectedPrNumber = '',
  expectedHeadOid = '',
  publishedHeadSha = '',
}) {
  const result = {
    branch: branchName,
    sha,
    method,
    version: versionInfo?.toVersion || null,
    headSha: publishedHeadSha || expectedHeadOid || null,
  };
  if (!ghToken || !repoSlug) {
    return expectedPrNumber ? { ...result, prNumber: String(expectedPrNumber) } : result;
  }

  ensureLabels(repoSlug, ghEnv);
  const options = { cwd: repoRoot, env: ghEnv, timeout: 30_000 };
  const branchArgs = ['--repo', repoSlug, '--base', targetBranch, '--head', branchName];
  const metadata = ['--title', prTitle, '--body', prBody];
  const runPr = (args, failure) => {
    const response = tryRun('gh', ['pr', ...args], options);
    if (!response.ok) {
      throw new Error(`${failure}: ${redactSecrets(formatCommandOutput(response, 500), secretsToRedact)}`);
    }
    return response.stdout.trim();
  };
  const verifyPrHeadOid = (num, phase) => {
    const fields = 'state,baseRefName,headRefName,headRefOid,isCrossRepository';
    const actual = JSON.parse(runPr(['view', String(num), '--repo', repoSlug, '--json', fields],
      `Failed to verify PR #${num} head ${phase} metadata update`));
    if (
      actual.state !== 'OPEN' ||
      actual.baseRefName !== targetBranch ||
      actual.headRefName !== branchName ||
      actual.isCrossRepository !== false ||
      actual.headRefOid !== expectedHeadOid
    ) {
      throw new Error(
        `Refusing metadata update for PR #${num} (${branchName}) ${phase} edit: expected open head ${expectedHeadOid.slice(0, 8)}, saw ${actual.state} ${String(actual.headRefOid || '').slice(0, 8)}`,
      );
    }
  };
  const lookup = ['list', ...branchArgs, '--state', 'open', '--json', 'number,isCrossRepository', '-q', '[.[] | select(.isCrossRepository == false)][0].number // empty'];
  let prNumber = runPr(lookup, `Pushed backport branch ${branchName}, but failed to query existing open PRs`);
  if (requireExistingPr && (!prNumber || (expectedPrNumber && String(prNumber) !== String(expectedPrNumber)))) {
    throw new Error(
      `Refusing to create a new PR during refresh for ${branchName} (expected open PR #${expectedPrNumber || '?'})`,
    );
  }
  if (prNumber) {
    if (method === 'conflict') verifyDraftHead(runPr, repoSlug, prNumber, draftHead, branchName, targetBranch);
    if (expectedHeadOid) verifyPrHeadOid(prNumber, 'before');
    // `gh pr edit` also loads reviewer teams, which needs read:org; the backport token has only repo scope.
    // The REST PATCH updates title and body with repo scope alone.
    const editArgs = ['api', '-X', 'PATCH', `repos/${repoSlug}/pulls/${prNumber}`, '-f', `title=${prTitle}`, '-f', `body=${prBody}`, '--silent'];
    if (!tryRun('gh', editArgs, options).ok) {
      const retry = tryRun('gh', editArgs, options);
      if (!retry.ok) {
        throw new Error(
          `Pushed backport branch ${branchName}, but failed to update metadata for existing PR #${prNumber}: ${redactSecrets(formatCommandOutput(retry, 500), secretsToRedact)}`,
        );
      }
    }
    if (expectedHeadOid) verifyPrHeadOid(prNumber, 'after');
  } else {
    const create = ['create', ...(method === 'conflict' ? ['--draft'] : []), ...branchArgs, ...metadata];
    const labels = ['--label', 'lts-backport', '--label', 'automated', '--label', 'v9-backport'];
    if (!tryRun('gh', ['pr', ...create, ...labels], options).ok) {
      runPr(create, `Pushed backport branch ${branchName}, but failed to create PR`);
    }
    prNumber = runPr(lookup, `Created PR from ${branchName}, but failed to read PR number`);
  }
  if (method === 'conflict') verifyDraftHead(runPr, repoSlug, prNumber, draftHead, branchName, targetBranch);
  console.log(`Opened/updated v8 backport PR #${prNumber || '(unknown)'} from ${branchName}.`);
  return { ...result, prNumber };
}

function hasPrBeenReopened(repoSlug, prNumber, ghEnv, secretsToRedact, runCommand = tryRun) {
  const eventsRes = runCommand(
    'gh',
    ['api', '--paginate', '--slurp', `repos/${repoSlug}/issues/${prNumber}/events?per_page=100`],
    { env: ghEnv, timeout: 30_000 },
  );
  if (!eventsRes.ok) {
    return {
      ok: false,
      error: redactSecrets(formatCommandOutput(eventsRes, 500), secretsToRedact),
    };
  }
  try {
    const prEvents = flattenPaginatedJsonPages(eventsRes.stdout || '[]');
    return { ok: true, reopened: prEvents.some((ev) => ev?.event === 'closed' || ev?.event === 'reopened') };
  } catch (err) {
    return { ok: false, error: err instanceof Error ? err.message : String(err) };
  }
}

function hasBoundPublishedHead(publishedHeads, branchName, headSha, prNumber = null) {
  const rec = publishedHeads?.[branchName];
  if (!rec || typeof rec !== 'object') return false;
  if (!VALID_SHA_RE.test(String(rec.headSha || '')) || rec.headSha !== headSha) return false;
  const recPrNumber = String(rec.prNumber ?? '').trim();
  if (!/^\d+$/.test(recPrNumber)) return false;
  if (prNumber !== null && prNumber !== undefined && String(prNumber).trim() !== '') {
    return recPrNumber === String(prNumber).trim();
  }
  return true;
}

export function isPrClosedOrReopenedForPublish(context, pr) {
  if (typeof context.options.checkPrReopened === 'function') {
    return Boolean(context.options.checkPrReopened(pr));
  }
  if (!context.skipPush && context.ghToken && context.repoSlug) {
    const prNum = String(pr?.number || '').trim();
    if (!/^\d+$/.test(prNum)) {
      return true;
    }
    const reopenCheck = hasPrBeenReopened(
      context.repoSlug,
      prNum,
      context.ghEnv,
      context.secretsToRedact,
    );
    return !reopenCheck.ok || reopenCheck.reopened;
  }
  return false;
}

function closeObsoleteBackportPr({
  repoRoot,
  repoSlug,
  targetBranch,
  closePr,
  ghToken,
  ghEnv,
  secretsToRedact,
  skipPush,
  runCommand = tryRun,
}) {
  const prNumber = String(closePr?.prNumber || '').trim();
  const branchName = String(closePr?.branchName || '');
  const expectedHeadOid = String(closePr?.expectedRemoteHeadSha || '').trim();
  if (skipPush) {
    console.log(
      `[dry-run] Would close obsolete PR #${prNumber || '?'} (${branchName}) for ${String(closePr?.sha || '').slice(0, 8)} (${closePr?.reason || 'no-effective-changes'}).`,
    );
    return { prNumber, branch: branchName, sha: closePr?.sha, reason: closePr?.reason || 'no-effective-changes', dryRun: true };
  }
  if (!ghToken || !repoSlug) {
    throw new Error(`Cannot close obsolete PR #${prNumber || '?'} (${branchName}) without GitHub credentials`);
  }
  if (!/^\d+$/.test(prNumber)) {
    throw new Error(`Cannot close obsolete PR for ${branchName}: invalid PR number "${prNumber}"`);
  }
  const options = { cwd: repoRoot, env: ghEnv, timeout: 30_000 };
  const fields = 'state,baseRefName,headRefName,headRefOid,isCrossRepository';
  const viewPr = (phase) => {
    const res = runCommand('gh', ['pr', 'view', prNumber, '--repo', repoSlug, '--json', fields], options);
    if (!res.ok) {
      throw new Error(
        `Failed to inspect PR #${prNumber} ${phase} close: ${redactSecrets(formatCommandOutput(res, 500), secretsToRedact)}`,
      );
    }
    return JSON.parse(res.stdout || '{}');
  };
  const before = viewPr('before');
  if (
    before.baseRefName !== targetBranch ||
    before.headRefName !== branchName ||
    before.isCrossRepository !== false
  ) {
    throw new Error(
      `Refusing to close PR #${prNumber}: branch/base mismatch (${before.baseRefName} <- ${before.headRefName})`,
    );
  }
  if (before.state === 'MERGED') {
    throw new Error(`Refusing to record ${branchName} as skipped: PR #${prNumber} was already merged`);
  }
  if (before.state === 'CLOSED') {
    if (expectedHeadOid && before.headRefOid !== expectedHeadOid) {
      throw new Error(
        `Refusing to acknowledge already-closed PR #${prNumber} (${branchName}): head changed (${expectedHeadOid.slice(0, 8)} -> ${String(before.headRefOid || '').slice(0, 8)})`,
      );
    }
    return { prNumber, branch: branchName, sha: closePr.sha, reason: closePr.reason || 'no-effective-changes', alreadyClosed: true };
  }
  if (before.state !== 'OPEN') {
    throw new Error(`Refusing to close PR #${prNumber} (${branchName}): unexpected state ${before.state}`);
  }
  if (expectedHeadOid && before.headRefOid !== expectedHeadOid) {
    throw new Error(
      `Refusing to close PR #${prNumber} (${branchName}): head changed (${expectedHeadOid.slice(0, 8)} -> ${String(before.headRefOid || '').slice(0, 8)})`,
    );
  }
  const reopenCheck = hasPrBeenReopened(repoSlug, prNumber, ghEnv, secretsToRedact, runCommand);
  if (!reopenCheck.ok) {
    throw new Error(
      `Refusing to close PR #${prNumber} (${branchName}): could not verify reopen history: ${reopenCheck.error}`,
    );
  }
  if (reopenCheck.reopened) {
    throw new Error(`Refusing to close PR #${prNumber} (${branchName}): PR was previously reopened by a maintainer`);
  }
  if (closePr.baseV8Sha) {
    const refRes = runCommand(
      'gh',
      ['api', `repos/${repoSlug}/git/ref/heads/${encodeURIComponent(targetBranch)}`],
      options,
    );
    if (!refRes.ok) {
      throw new Error(
        `Refusing to close PR #${prNumber} (${branchName}): could not verify live origin/${targetBranch} tip: ${redactSecrets(formatCommandOutput(refRes, 500), secretsToRedact)}`,
      );
    }
    let liveTargetSha = '';
    try {
      liveTargetSha = String(JSON.parse(refRes.stdout || '{}')?.object?.sha || '').trim();
    } catch {
      liveTargetSha = '';
    }
    if (!VALID_SHA_RE.test(liveTargetSha)) {
      throw new Error(
        `Refusing to close PR #${prNumber} (${branchName}): invalid live origin/${targetBranch} tip response`,
      );
    }
    if (liveTargetSha !== closePr.baseV8Sha) {
      throw new Error(
        `Refusing to close PR #${prNumber} (${branchName}): live origin/${targetBranch} advanced (${closePr.baseV8Sha.slice(0, 8)} -> ${liveTargetSha.slice(0, 8)}); reprepare before closing`,
      );
    }
  }
  const comment = String(
    closePr.comment ||
      `Closing obsolete backport PR: \`${closePr.sha}\` has no effective changes onto \`${targetBranch}\` after restoring protected paths.`,
  );
  const closeRes = runCommand('gh', ['pr', 'close', prNumber, '--repo', repoSlug, '--comment', comment], options);
  if (!closeRes.ok) {
    throw new Error(
      `Failed to close obsolete PR #${prNumber} (${branchName}): ${redactSecrets(formatCommandOutput(closeRes, 500), secretsToRedact)}`,
    );
  }
  const after = viewPr('after');
  if (after.state === 'CLOSED' && expectedHeadOid && after.headRefOid !== expectedHeadOid) {
    runCommand(
      'gh',
      [
        'pr',
        'reopen',
        prNumber,
        '--repo',
        repoSlug,
        '--comment',
        'Reopening PR because a newer revision was pushed before automated closure completed.',
      ],
      options,
    );
    throw new Error(
      `Expected PR #${prNumber} (${branchName}) to be CLOSED at prepared head ${expectedHeadOid.slice(0, 8)}, saw ${after.state} ${String(after.headRefOid || '').slice(0, 8)} (attempted reopen)`,
    );
  }
  if (
    after.state !== 'CLOSED' ||
    after.baseRefName !== targetBranch ||
    after.headRefName !== branchName ||
    after.isCrossRepository !== false ||
    (expectedHeadOid && after.headRefOid !== expectedHeadOid)
  ) {
    throw new Error(
      `Expected PR #${prNumber} (${branchName}) to be CLOSED at prepared head ${expectedHeadOid.slice(0, 8)}, saw ${after.state} ${String(after.headRefOid || '').slice(0, 8)} (${after.baseRefName} <- ${after.headRefName})`,
    );
  }
  console.log(`Closed obsolete v8 backport PR #${prNumber} (${branchName}).`);
  return { prNumber, branch: branchName, sha: closePr.sha, reason: closePr.reason || 'no-effective-changes' };
}

const PREPARED_ARTIFACT_TYPE = 'capgo-v9-backport-prepared';

function isRecognizedPreparedPayload(parsed) {
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return false;
  }
  if (parsed.artifactType === PREPARED_ARTIFACT_TYPE) {
    return typeof parsed.targetBranch === 'string' && typeof parsed.stateBranch === 'string';
  }
  return (
    parsed.version === 2 &&
    typeof parsed.targetBranch === 'string' &&
    typeof parsed.stateBranch === 'string' &&
    typeof parsed.stateFile === 'string' &&
    typeof parsed.stateChanged === 'boolean' &&
    Object.hasOwn(parsed, 'pr') &&
    Object.hasOwn(parsed, 'patchFile')
  );
}

function lstatIfExists(targetPath) {
  try {
    return fs.lstatSync(targetPath);
  } catch (err) {
    if (err && (err.code === 'ENOENT' || err.code === 'ENOTDIR')) {
      return null;
    }
    throw err;
  }
}

function inspectPriorPreparedArtifact(outputDir) {
  if (!outputDir) {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: false };
  }
  const resultPath = path.join(outputDir, 'result.json');
  const patchPath = path.join(outputDir, 'candidate.patch');
  const resultStat = lstatIfExists(resultPath);
  const patchStat = lstatIfExists(patchPath);
  if (!resultStat && !patchStat) {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: false };
  }
  if (!resultStat || !resultStat.isFile()) {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: true };
  }
  let parsed;
  try {
    parsed = JSON.parse(fs.readFileSync(resultPath, 'utf8'));
  } catch {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: true };
  }
  if (!isRecognizedPreparedPayload(parsed)) {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: true };
  }
  if (patchStat && (!patchStat.isFile() || parsed.patchFile !== 'candidate.patch')) {
    return { recognized: false, files: [], hasUnrecognizedArtifactFiles: true };
  }
  const files = patchStat ? [resultPath, patchPath] : [resultPath];
  return { recognized: true, files, hasUnrecognizedArtifactFiles: false };
}

function writePreparedArtifact({ outputDir, payload, patchText }) {
  fs.mkdirSync(outputDir, { recursive: true });
  const resultPath = path.join(outputDir, 'result.json');
  const patchPath = path.join(outputDir, 'candidate.patch');
  const hasPatch = Buffer.isBuffer(patchText) ? patchText.length > 0 : Boolean(patchText);
  fs.rmSync(resultPath, { force: true });
  fs.rmSync(patchPath, { force: true });
  if (hasPatch) {
    fs.writeFileSync(patchPath, patchText);
  }
  fs.writeFileSync(resultPath, `${JSON.stringify(payload, null, 2)}\n`);
  return { resultPath, patchPath: hasPatch ? patchPath : null };
}

function resolvePreparedArtifactFilesToClear(outputDir, filesToRemove) {
  if (Array.isArray(filesToRemove)) {
    return filesToRemove;
  }
  const inspected = inspectPriorPreparedArtifact(outputDir);
  if (inspected.hasUnrecognizedArtifactFiles) {
    throw new Error(
      `Refusing to overwrite unrecognized files in output directory ${outputDir}; use an empty output directory or remove them first.`,
    );
  }
  return inspected.files;
}

function clearPreparedArtifact(outputDir, filesToRemove = null) {
  if (!outputDir) {
    return;
  }
  const targets = resolvePreparedArtifactFilesToClear(outputDir, filesToRemove);
  for (const target of targets) {
    fs.rmSync(target, { force: true });
  }
}

export function runBackportV9ToV8(options = {}) {
  const now = typeof options.now === 'function' ? options.now : Date.now;
  const startTime = now();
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
  validateTargetConfig(targetBranch, targetConfig);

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
  const parsedMaxOpenPrs = Number(options.maxOpenPrs ?? v9Cfg.maxOpenPrs ?? 1);
  const maxOpenPrs = Number.isFinite(parsedMaxOpenPrs) && parsedMaxOpenPrs >= 1 ? Math.floor(parsedMaxOpenPrs) : 1;
  const useLegacySingleOpenPr = Boolean(options.findOpenPr) && !options.findOpenPrs;
  const totalBudgetMs = Number(options.totalBudgetMs ?? TOTAL_BUDGET_MS);
  const verifyReserveMs = Number(options.verifyReserveMs ?? VERIFY_RESERVE_MS);
  const parsedMaxBudgetDefers = Number(options.maxBudgetDefers ?? v9Cfg.maxBudgetDefers ?? DEFAULT_MAX_BUDGET_DEFERS);
  const maxBudgetDefers =
    Number.isFinite(parsedMaxBudgetDefers) && parsedMaxBudgetDefers >= 1
      ? Math.floor(parsedMaxBudgetDefers)
      : DEFAULT_MAX_BUDGET_DEFERS;
  const dryRun = options.dryRun ?? process.env.DRY_RUN === 'true';
  const prepareOnly = Boolean(options.prepareOnly);
  const outputDir = options.outputDir ? path.resolve(options.outputDir) : '';
  if (prepareOnly && !outputDir) {
    throw new Error('--prepare-only requires --output-dir <dir>');
  }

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

  const resolutions = new Map(options.openResolutions);
  const findOpenPr =
    options.findOpenPr ||
    ((branch) =>
      !skipPush && ghToken && repoSlug
        ? findOpenManagedBackportPr(repoSlug, branch, ghEnv, secretsToRedact, resolutions, repoRoot)
        : null);
  const findOpenPrs =
    options.findOpenPrs ||
    ((branch, baseSha = '') =>
      !skipPush && ghToken && repoSlug
        ? findOpenManagedBackportPrs(repoSlug, branch, ghEnv, secretsToRedact, resolutions, repoRoot, baseSha)
        : []);

  const lookupPrState =
    options.lookupPrState ||
    ((branch) =>
      !skipPush && ghToken && repoSlug
        ? lookupBackportPrState(repoSlug, targetBranch, branch, ghEnv, secretsToRedact)
        : { status: 'none', prNumber: null });

  const validateFinalStagedDiff = options.validateStagedDiff || validateStagedDiff;
  const capturePreparedPatch =
    options.capturePreparedPatch ||
    (({ repoRoot: dir, baseRef: ref, treeRef }) =>
      runGit(treeRef ? ['diff', '--binary', ref, treeRef] : ['diff', '--cached', '--binary', ref], {
        cwd: dir,
        encoding: null,
      }));

  if (!isSafeRef(sourceBranch) || !isSafeRef(targetBranch) || !isSafeRef(stateBranch)) {
    throw new Error(`Unsafe branch name: source=${sourceBranch} target=${targetBranch} state=${stateBranch}`);
  }
  const priorArtifact = prepareOnly && !dryRun && outputDir ? inspectPriorPreparedArtifact(outputDir) : null;
  if (priorArtifact?.hasUnrecognizedArtifactFiles) {
    throw new Error(
      `Refusing to overwrite unrecognized files in output directory ${outputDir}; use an empty output directory or remove them first.`,
    );
  }
  assertCleanTrackedCheckout(repoRoot, {
    rejectUntracked: true,
    allowedUntrackedFiles: priorArtifact?.recognized ? priorArtifact.files : [],
    protectedPaths,
  });
  if (prepareOnly && !dryRun && priorArtifact?.recognized) {
    clearPreparedArtifact(outputDir, priorArtifact.files);
  }
  const startingBranch = tryRunGit(['symbolic-ref', '--short', '-q', 'HEAD'], { cwd: repoRoot }).stdout.trim();
  const startingHeadSha = runGit(['rev-parse', 'HEAD'], { cwd: repoRoot }).trim();
  const startingHeadState = { branch: startingBranch || null, sha: startingHeadSha };
  const preExistingIgnored = listPreExistingIgnored(repoRoot);

  if (!skipRemoteFetch) {
    const runRemote = options.runGitRemote || tryRunGitRemote;
    const fetchRes = runRemote(['fetch', 'origin', sourceBranch, targetBranch, '--tags'], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
    if (!fetchRes.ok) {
      throw new Error(`git fetch failed: ${redactSecrets(formatCommandOutput(fetchRes, 800), secretsToRedact)}`);
    }
    fetchRemoteStateBranch({
      repoRoot,
      stateBranch,
      ghToken,
      secretsToRedact,
      runRemote,
    });
  }

  if (config.mainUntil) {
    const ancestor = tryRunGit(['merge-base', '--is-ancestor', config.mainUntil, `origin/${targetBranch}`], {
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
    resolvedExplicitSha = runGit(['rev-parse', '--verify', `${explicitCommit}^{commit}`], { cwd: repoRoot }).trim();
    const onSource = tryRunGit(['merge-base', '--is-ancestor', resolvedExplicitSha, `origin/${sourceBranch}`], {
      cwd: repoRoot,
    });
    if (!onSource.ok) {
      throw new Error(`COMMIT_SHA ${resolvedExplicitSha} is not on origin/${sourceBranch}`);
    }
    const beforeStart = tryRunGit(['merge-base', '--is-ancestor', resolvedExplicitSha, v9Cfg.startAfter], {
      cwd: repoRoot,
    });
    if (beforeStart.ok) {
      throw new Error(`COMMIT_SHA ${resolvedExplicitSha} is at or before startAfter ${v9Cfg.startAfter}`);
    }
    const parentsLine = runGit(['rev-list', '--parents', '-n', '1', resolvedExplicitSha], { cwd: repoRoot }).trim();
    const parentParts = parentsLine.split(/\s+/).filter(Boolean);
    if (parentParts.length > 2) {
      throw new Error(
        `COMMIT_SHA ${resolvedExplicitSha} is a merge commit (${parentParts.length - 1} parents); pass a single-parent commit SHA instead.`,
      );
    }
  }

  const baseTargetShaForPrCheck = tryRunGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).stdout.trim();
  const openPr = useLegacySingleOpenPr ? findOpenPr(targetBranch) : null;
  const openManagedPrs = useLegacySingleOpenPr
    ? openPr
      ? [openPr]
      : []
    : findOpenPrs(targetBranch, baseTargetShaForPrCheck);
  const openManagedByBranch = new Map(openManagedPrs.map((pr) => [pr.headRefName, pr]));
  const managedBranchPrefix = `backport/v9-to-${targetBranch}-`;
  const staleRefreshBranches = new Set();
  if (useLegacySingleOpenPr && openPr) {
    const expectedExplicitBranch = resolvedExplicitSha ? `backport/v9-to-${targetBranch}-${resolvedExplicitSha.slice(0, 8)}` : null;
    if (!(resolvedExplicitSha && openPr.headRefName === expectedExplicitBranch)) {
      console.log(
        `Open v9-backport PR #${openPr.number || '?'} (${openPr.headRefName}) already exists targeting ${targetBranch}; skipping.`,
      );
      return { status: 'open-pr-exists', prNumber: String(openPr.number || ''), createdPrs: [] };
    }
  } else if (resolvedExplicitSha) {
    const expectedExplicitBranch = `${managedBranchPrefix}${resolvedExplicitSha.slice(0, 8)}`;
    if (!openManagedByBranch.has(expectedExplicitBranch) && openManagedPrs.length >= maxOpenPrs) {
      const firstOpen = openManagedPrs[0];
      console.log(
        `Open v9-backport PR count reached maxOpenPrs (${openManagedPrs.length}/${maxOpenPrs}) targeting ${targetBranch} (first: #${firstOpen?.number || '?'} ${firstOpen?.headRefName}); skipping explicit dispatch for ${resolvedExplicitSha.slice(0, 8)}.`,
      );
      return { status: 'open-pr-exists', prNumber: String(firstOpen?.number || ''), createdPrs: [] };
    }
  }

  let rawState = readJsonFromGitRef(repoRoot, `origin/${stateBranch}`, stateFile, { strict: true, expectObject: true });
  if (!rawState && skipPush) {
    rawState = readJsonFromGitRef(repoRoot, stateBranch, stateFile, { strict: true, expectObject: true });
  }
  if (!rawState) {
    rawState = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, stateFile, { strict: true, expectObject: true });
  }
  const state = {
    lastReviewedMainSha: rawState?.lastReviewedMainSha || v9Cfg.startAfter,
    updatedAt: rawState?.updatedAt || null,
    entries: { ...(rawState?.entries || {}) },
    ...(rawState?.publishedHeads && typeof rawState.publishedHeads === 'object'
      ? { publishedHeads: structuredClone(rawState.publishedHeads) }
      : {}),
  };
  let initialEntries = rawState?.entries ? structuredClone(rawState.entries) : {};
  let initialLastReviewedMainSha = rawState?.lastReviewedMainSha || v9Cfg.startAfter;
  const changedEntryShas = new Set();
  let lastReviewedChanged = false;

  if (!VALID_SHA_RE.test(state.lastReviewedMainSha)) {
    throw new Error(`Invalid lastReviewedMainSha: ${state.lastReviewedMainSha}`);
  }

  const v8LogRange = config.mainUntil ? `${config.mainUntil}..origin/${targetBranch}` : `origin/${targetBranch}`;
  const v8LogRes = tryRunGit(['log', '--format=%B', v8LogRange], { cwd: repoRoot });
  const backportedShas = extractBackportedShas(v8LogRes.ok ? v8LogRes.stdout : '');

  const checkPrClosedOrReopened = (pr, { forceRecheck = false } = {}) => {
    if (!forceRecheck && pr.wasReopened !== undefined) {
      return pr.wasReopened;
    }
    if (typeof options.checkPrReopened === 'function') {
      pr.wasReopened = Boolean(options.checkPrReopened(pr));
    } else if (!skipPush && ghToken && repoSlug) {
      const prNum = String(pr?.number || '').trim();
      if (!/^\d+$/.test(prNum)) {
        pr.wasReopened = true;
      } else {
        const reopenCheck = hasPrBeenReopened(repoSlug, prNum, ghEnv, secretsToRedact);
        pr.wasReopened = !reopenCheck.ok || reopenCheck.reopened;
      }
    } else {
      pr.wasReopened = false;
    }
    return pr.wasReopened;
  };

  const isRetirableOpenPr = (pr) => {
    if (!pr?.headRefName?.startsWith(managedBranchPrefix)) return false;
    if (!VALID_SHA_RE.test(String(pr?.headRefOid || ''))) return false;
    if (pr.untouchedBotHead === false) return false;
    if (pr.needsRefresh !== true && pr.untouchedBotHead !== true) {
      pr.untouchedBotHead = isUntouchedBotBackportHead(
        repoRoot,
        !skipPush && ghToken && repoSlug ? repoSlug : '',
        pr,
        baseTargetShaForPrCheck,
        targetBranch,
        ghEnv,
      );
      if (!pr.untouchedBotHead) return false;
    }
    const hadCached = pr.wasReopened !== undefined;
    const reopened = checkPrClosedOrReopened(pr);
    if (reopened && !hadCached) {
      console.log(
        `Leaving obsolete PR #${pr.number || '?'} (${pr.headRefName}) open because it was previously reopened or reopen history could not be verified.`,
      );
    }
    return !reopened;
  };

  const retirableObsoleteBranches = new Set();
  const recoveryBranches = new Set();
  const skipCommitSet = new Set(skipCommits.map((s) => String(s).toLowerCase()));
  if (!useLegacySingleOpenPr && !resolvedExplicitSha) {
    for (const pr of openManagedPrs) {
      if (!pr.headRefName.startsWith(managedBranchPrefix)) continue;
      if (pr.needsRefresh === true && VALID_SHA_RE.test(String(pr.headRefOid || ''))) {
        if (checkPrClosedOrReopened(pr)) {
          pr.needsRefresh = false;
          console.log(
            `Leaving conflicting PR #${pr.number || '?'} (${pr.headRefName}) untouched because it was previously closed/reopened or history could not be verified.`,
          );
        } else {
          staleRefreshBranches.add(pr.headRefName);
        }
      }
      const sourcePrefix = pr.headRefName.slice(managedBranchPrefix.length);
      if (!/^[0-9a-f]{7,40}$/i.test(sourcePrefix)) continue;
      if (isShaInSet(sourcePrefix, backportedShas) && isRetirableOpenPr(pr)) {
        retirableObsoleteBranches.add(pr.headRefName);
        continue;
      }
      if (
        !pr.needsRefresh &&
        pr.hasConflicts === false &&
        VALID_SHA_RE.test(String(pr.headRefOid || '')) &&
        !hasBoundPublishedHead(state.publishedHeads, pr.headRefName, pr.headRefOid, pr.number) &&
        !isShaInSet(sourcePrefix, backportedShas) &&
        !isShaInSet(sourcePrefix, skipCommitSet) &&
        !Object.entries(state.entries || {}).some(
          ([entrySha, entry]) =>
            entrySha.toLowerCase().startsWith(sourcePrefix.toLowerCase()) &&
            ['skipped', 'rejected', 'backported'].includes(entry?.status),
        ) &&
        isRetirableOpenPr(pr)
      ) {
        pr.recoverPublishedHeadOnly = true;
        recoveryBranches.add(pr.headRefName);
      }
    }
    if (
      openManagedPrs.length >= maxOpenPrs &&
      staleRefreshBranches.size === 0 &&
      recoveryBranches.size === 0 &&
      retirableObsoleteBranches.size === 0
    ) {
      const firstOpen = openManagedPrs[0];
      console.log(
        `Open v9-backport PR count reached maxOpenPrs (${openManagedPrs.length}/${maxOpenPrs}) targeting ${targetBranch} (first: #${firstOpen?.number || '?'} ${firstOpen?.headRefName}); skipping.`,
      );
      return { status: 'open-pr-exists', prNumber: String(firstOpen?.number || ''), createdPrs: [] };
    }
  }

  let candidates = [];
  if (resolvedExplicitSha) {
    candidates = [resolvedExplicitSha];
  } else {
    const revOut = runGit(
      ['rev-list', '--topo-order', '--no-merges', '--reverse', `${v9Cfg.startAfter}..origin/${sourceBranch}`],
      { cwd: repoRoot },
    ).trim();
    candidates = revOut ? revOut.split('\n').filter(Boolean) : [];
  }

  if (candidates.length === 0) {
    console.log(`No new commits on origin/${sourceBranch} after ${v9Cfg.startAfter.slice(0, 8)}.`);
    return { status: 'up-to-date', createdPrs: [] };
  }

  const baseV8Pkg = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, 'package.json');
  const baseV8Version = baseV8Pkg?.version || '8.0.0';
  const baseVersionFloor = readNextV8BaseVersion(repoRoot, targetBranch);
  let nextBaseVersion;
  const baseDepsKey = computeRefDepsFingerprint(repoRoot, `origin/${targetBranch}`);
  const depTracker = { installedKey: null };

  let stateChanged = false;
  let openPrFound = null;
  let preparedPr = null;
  let preparedClosePr = null;
  let preparedPatchText = null;
  let preparedIssue = null;
  const missingTrailers = [];
  let preparedFatalError = null;
  let preparedRecoveryError = null;
  const createdPrs = [];
  let newPrsOpenedInRun = 0;
  const skipped = [];
  const deferred = [];
  const dryRunNeedsCodex = [];

  const recordRecoveryFailure = (message) => {
    const cleanRecovery = redactSecrets(message, secretsToRedact);
    preparedRecoveryError = preparedRecoveryError ? `${preparedRecoveryError}; ${cleanRecovery}` : cleanRecovery;
    console.error(cleanRecovery);
    return cleanRecovery;
  };

  const resetCandidateCheckout = (sha, contextLabel, targetBaseRef = `origin/${targetBranch}`) => {
    const resetRes = tryResetBranchToBase(repoRoot, targetBaseRef, depTracker, baseDepsKey);
    if (resetRes.ok) {
      return { ok: true, error: null, errSuffix: '', bodySuffix: '' };
    }
    const recoveryErr = `Checkout cleanup failed (${contextLabel}) for ${sha.slice(0, 8)} while resetting to ${targetBaseRef}: ${resetRes.error}`;
    recordRecoveryFailure(recoveryErr);
    return {
      ok: false,
      error: resetRes.error,
      errSuffix: ` (checkout cleanup failed while resetting to ${targetBaseRef}: ${resetRes.error})`,
      bodySuffix: `\n\nCheckout cleanup failed while resetting to \`${targetBaseRef}\`:\n\`\`\`\n${resetRes.error}\n\`\`\``,
    };
  };

  const flushStateIfNeeded = ({ strict = true } = {}) => {
    if (!stateChanged || dryRun || prepareOnly) {
      return true;
    }
    const deltaEntries = {};
    const baseDeltaEntries = {};
    for (const changedSha of changedEntryShas) {
      deltaEntries[changedSha] = state.entries[changedSha];
      baseDeltaEntries[changedSha] = initialEntries[changedSha] ?? null;
    }
    const incomingDelta = {
      baseLastReviewedMainSha: initialLastReviewedMainSha,
      lastReviewedMainSha: lastReviewedChanged ? state.lastReviewedMainSha : null,
      updatedAt: state.updatedAt,
      baseEntries: baseDeltaEntries,
      entries: deltaEntries,
    };
    const latestRemote = readCurrentRemoteQueueState({
      repoRoot,
      stateBranch,
      targetBranch,
      stateFile,
      skipPush,
    });
    const mergedState = mergeQueueStates(latestRemote || rawState || null, incomingDelta, {
      allowPublishedHeads: false,
    });
    const persistRes = persistStateToStateBranch({
      repoRoot,
      stateBranch,
      targetBranch,
      stateFile,
      state: mergedState,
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
    state.lastReviewedMainSha = mergedState.lastReviewedMainSha;
    state.updatedAt = mergedState.updatedAt;
    state.entries = { ...(mergedState.entries || {}) };
    if (mergedState.publishedHeads) {
      state.publishedHeads = structuredClone(mergedState.publishedHeads);
    } else {
      delete state.publishedHeads;
    }
    initialEntries = structuredClone(state.entries);
    initialLastReviewedMainSha = state.lastReviewedMainSha;
    changedEntryShas.clear();
    lastReviewedChanged = false;
    stateChanged = false;
    return true;
  };

  const handleCandidateError = ({ sha, title, body, searchTitle, errorMessage, kind = null }) => {
    const cleanErr = redactSecrets(errorMessage, secretsToRedact);
    const cleanBody = redactSecrets(body, secretsToRedact);
    if (prepareOnly) {
      preparedIssue = {
        sha,
        ...(kind ? { kind } : {}),
        title,
        body: cleanBody,
        searchTitle,
      };
      preparedFatalError = cleanErr;
      return;
    }
    flushStateIfNeeded({ strict: false });
    if (!dryRun && !skipPush && ghToken && repoSlug) {
      createOrUpdateIssue(repoSlug, title, cleanBody, searchTitle, ghEnv);
    }
    throw new Error(cleanErr);
  };

  const handleBaseLockfileFailure = ({ sha, subject, error }) => {
    const title = `⚠️ v9 → ${targetBranch} backport blocked by stale ${targetBranch} lockfile`;
    const searchTitle = `v9 → ${targetBranch} backport blocked by stale ${targetBranch} lockfile`;
    const body = `Candidate verification for \`${sha}\` (${subject}) could not install frozen dependencies on \`${targetBranch}\` because \`bun.lock\` on \`${targetBranch}\` is out of sync.\n\nUpdate \`bun.lock\` on \`${targetBranch}\` before re-running.\n\nDetails:\n\`\`\`\n${error}\n\`\`\``;
    handleCandidateError({ sha, title, body, searchTitle, errorMessage: error });
  };

  const recordStateEntry = (entrySha, entryValue) => {
    state.entries[entrySha] = entryValue;
    state.updatedAt = new Date().toISOString();
    changedEntryShas.add(entrySha);
    stateChanged = true;
  };

  const recordLastReviewed = (reviewedSha) => {
    if (!resolvedExplicitSha) {
      state.lastReviewedMainSha = reviewedSha;
      state.updatedAt = new Date().toISOString();
      lastReviewedChanged = true;
      stateChanged = true;
    }
  };

  const handleBudgetShortfall = ({ sha, subject, reason, logLine, issueDetail }) => {
    if (dryRun) {
      deferred.push({ sha, reason, count: null, dryRun: true });
      console.log(`[dry-run] ${logLine || `Would defer ${sha.slice(0, 8)} (${reason})`}`);
      return 'deferred';
    }
    const count = bumpBudgetDeferInState(state, sha, subject, reason);
    changedEntryShas.add(sha);
    stateChanged = true;
    if (count >= maxBudgetDefers) {
      handleCandidateError({
        sha,
        kind: 'budget-defer-limit',
        title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
        body:
          `Commit \`${sha}\` (${subject}) repeatedly hit insufficient workflow budget (${count} defers, limit ${maxBudgetDefers}; last reason: ${reason}).\n\n${issueDetail || ''}`.trim(),
        searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
        errorMessage: `Budget defer limit (${maxBudgetDefers}) exceeded for ${sha.slice(0, 8)}: ${reason}`,
      });
      return 'escalated';
    }
    flushStateIfNeeded({ strict: true });
    deferred.push({ sha, reason, count });
    console.log(
      logLine ||
        `Deferred ${sha.slice(0, 8)} (${reason}; ${count}/${maxBudgetDefers} budget defers): ${subject}`,
    );
    return 'deferred';
  };

  const retireObsoleteOpenPr = ({
    sha,
    subject,
    branchName,
    existingOpenManaged,
    reason,
    recordStatus,
    recordMethod,
    comment,
    wasAlreadyRecorded = false,
    restoreAfter = false,
  }) => {
    if (restoreAfter) {
      const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
      if (!restoreRes.ok) {
        if (prepareOnly) {
          recordRecoveryFailure(restoreRes.error);
          return 'prepared-break';
        }
        throw new Error(`Obsolete PR retirement for ${sha.slice(0, 8)} left checkout unrecovered: ${restoreRes.error}`);
      }
    }
    if (options.conflictDrafts ?? v9Cfg.conflictDrafts) {
      try {
        if (lookupPrState(branchName + '-conflict').status === 'open') {
          console.log(
            `Skipping obsolete PR retirement for ${sha.slice(0, 8)} because open resolution draft ${branchName}-conflict owns it.`,
          );
          return 'leave-open';
        }
      } catch (error) {
        console.warn(
          `Deferring obsolete PR retirement of ${sha} because PR history is unavailable: ${redactSecrets(error.message, secretsToRedact)}`,
        );
        deferred.push({ sha, reason: 'pr-history-unavailable' });
        return 'deferred';
      }
    }
    const closePrPayload = {
      sha,
      subject,
      branchName,
      prNumber: String(existingOpenManaged.number || ''),
      expectedRemoteHeadSha: existingOpenManaged.headRefOid,
      reason,
      recordStatus,
      recordMethod,
      wasAlreadyRecorded,
      targetBranch,
      baseV8Sha: runGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).trim(),
      comment,
    };
    if (dryRun) {
      console.log(
        `[dry-run] Would close obsolete PR #${closePrPayload.prNumber || '?'} (${branchName}) for ${sha.slice(0, 8)} (${reason}).`,
      );
      skipped.push({ sha, reason, closedPrNumber: closePrPayload.prNumber, dryRun: true });
      return 'dry-run';
    }
    if (prepareOnly) {
      preparedClosePr = closePrPayload;
      return 'prepared-break';
    }
    closeObsoleteBackportPr({
      repoRoot,
      repoSlug,
      targetBranch,
      closePr: closePrPayload,
      ghToken,
      ghEnv,
      secretsToRedact,
      skipPush,
    });
    openManagedByBranch.delete(branchName);
    const openIdx = openManagedPrs.findIndex((p) => p.headRefName === branchName);
    if (openIdx !== -1) openManagedPrs.splice(openIdx, 1);
    resolutions.delete(branchName);
    return 'closed';
  };

  if (!resolvedExplicitSha && (staleRefreshBranches.size > 0 || recoveryBranches.size > 0 || retirableObsoleteBranches.size > 0)) {
    const prioritized = [];
    const remaining = [];
    for (const candidateSha of candidates) {
      const candidateBranch = `${managedBranchPrefix}${candidateSha.slice(0, 8)}`;
      if (
        staleRefreshBranches.has(candidateBranch) ||
        recoveryBranches.has(candidateBranch) ||
        retirableObsoleteBranches.has(candidateBranch)
      ) {
        prioritized.push(candidateSha);
      } else {
        remaining.push(candidateSha);
      }
    }
    candidates = [...prioritized, ...remaining];
  }

  for (const sha of candidates) {
    const branchName = `backport/v9-to-${targetBranch}-${sha.slice(0, 8)}`;
    const existingOpenManaged = openManagedByBranch.get(branchName) || null;
    if (!resolvedExplicitSha && state.entries[sha] && state.entries[sha].status !== 'deferred') {
      // A retry can merge after an earlier rejection. Only target history proves delivery.
      const prior = state.entries[sha];
      const delivered = isShaInSet(sha, backportedShas);
      if (existingOpenManaged && delivered && isRetirableOpenPr(existingOpenManaged)) {
        const priorSubject = prior.subject || runGit(['log', '-1', '--format=%s', sha], { cwd: repoRoot }).trim();
        const retireOutcome = retireObsoleteOpenPr({
          sha,
          subject: priorSubject,
          branchName,
          existingOpenManaged,
          reason: 'already-in-v8',
          recordStatus: 'backported',
          recordMethod: 'git',
          wasAlreadyRecorded: true,
          comment: `Closing obsolete backport PR: \`${sha}\` (${priorSubject}) is already delivered on \`${targetBranch}\`.`,
        });
        if (retireOutcome === 'prepared-break') break;
        if (retireOutcome === 'dry-run' || retireOutcome === 'deferred') continue;
        if (retireOutcome === 'closed' && ['rejected', 'skipped'].includes(prior.status) && delivered) {
          recordStateEntry(sha, {
            status: 'backported', method: 'git', reason: 'already-in-v8',
            subject: priorSubject,
            updatedAt: new Date().toISOString(),
          });
        }
        continue;
      }
      if (['rejected', 'skipped'].includes(prior.status) && delivered) {
        recordStateEntry(sha, {
          status: 'backported', method: 'git', reason: 'already-in-v8',
          subject: prior.subject || runGit(['log', '-1', '--format=%s', sha], { cwd: repoRoot }).trim(),
          updatedAt: new Date().toISOString(),
        });
      } else if (['rejected', 'skipped'].includes(prior.status) &&
          !['release-or-ci-chore', 'empty-commit', 'protected-paths-only'].includes(prior.reason) &&
          (options.conflictDrafts ?? v9Cfg.conflictDrafts)) {
        if (totalBudgetMs - (now() - startTime) < ADVISORY_HISTORY_BUDGET_MS) continue;
        // Only advisory for terminal entries. Each scheduled scan revisits the full range.
        try {
          if (lookupPrState(`backport/v9-to-${targetBranch}-${sha.slice(0, 8)}-conflict`).status === 'merged') {
            missingTrailers.push(sha);
          }
        } catch {
          console.warn(`Could not recheck resolution history for ${sha}. Keeping ${prior.status} and retrying next scan.`);
        }
      }
      continue;
    }

    const subject = runGit(['log', '-1', '--format=%s', sha], { cwd: repoRoot }).trim();
    const fullMessage = runGit(['log', '-1', '--format=%B', sha], { cwd: repoRoot }).trim();
    const changedOut = runGit(['diff-tree', '--no-commit-id', '--name-only', '-r', sha], { cwd: repoRoot }).trim();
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
      if (!resolvedExplicitSha && existingOpenManaged) {
        if (isInV8 && isRetirableOpenPr(existingOpenManaged)) {
          const retireOutcome = retireObsoleteOpenPr({
            sha,
            subject,
            branchName,
            existingOpenManaged,
            reason: skipDecision.reason,
            recordStatus: 'backported',
            recordMethod: 'git',
            wasAlreadyRecorded: false,
            comment: `Closing obsolete backport PR: \`${sha}\` (${subject}) is already delivered on \`${targetBranch}\`.`,
          });
          if (retireOutcome === 'prepared-break') break;
          if (retireOutcome === 'dry-run' || retireOutcome === 'deferred' || retireOutcome === 'leave-open') continue;
        } else {
          console.log(
            `Leaving open PR #${existingOpenManaged.number || '?'} (${branchName}) untouched (${isInV8 ? 'not retirable' : `skip reason ${skipDecision.reason} may be an explicit retry`}).`,
          );
          continue;
        }
      }
      const existing = state.entries[sha];
      if (!existing || existing.status === 'deferred' || (isInV8 && existing.status !== 'backported')) {
        recordStateEntry(sha, {
          status: isInV8 ? 'backported' : 'skipped',
          method: isInV8 ? 'git' : 'skip',
          reason: skipDecision.reason,
          subject,
          updatedAt: new Date().toISOString(),
        });
      }
      recordLastReviewed(sha);
      skipped.push({ sha, reason: skipDecision.reason });
      continue;
    }

    const isRefreshCandidate = Boolean(
      !resolvedExplicitSha &&
        existingOpenManaged &&
        existingOpenManaged.needsRefresh === true &&
        existingOpenManaged.headRefOid,
    );
    const isRecoveryCandidate = Boolean(
      !resolvedExplicitSha &&
        !isRefreshCandidate &&
        existingOpenManaged &&
        existingOpenManaged.recoverPublishedHeadOnly === true &&
        existingOpenManaged.headRefOid,
    );
    const isExistingPrAction = isRefreshCandidate || isRecoveryCandidate;

    if (!resolvedExplicitSha && isExistingPrAction && checkPrClosedOrReopened(existingOpenManaged)) {
      console.log(
        `Skipping automatic ${isRecoveryCandidate ? 'recovery' : 'refresh'} for PR #${existingOpenManaged.number || '?'} (${branchName}) because it was previously closed/reopened or history could not be verified.`,
      );
      continue;
    }

    if (!resolvedExplicitSha && existingOpenManaged && !isExistingPrAction) {
      console.log(
        `Open v9-backport PR #${existingOpenManaged.number || '?'} (${branchName}) is already open (${existingOpenManaged.hasConflicts ? 'leaving untouched' : 'mergeable'}); continuing.`,
      );
      continue;
    }
    if (!existingOpenManaged && openManagedPrs.length + newPrsOpenedInRun >= maxOpenPrs) {
      console.log(
        `Open v9-backport PR count reached maxOpenPrs (${openManagedPrs.length + newPrsOpenedInRun}/${maxOpenPrs}) targeting ${targetBranch}; stopping before ${sha.slice(0, 8)}.`,
      );
      openPrFound = String(openManagedPrs[0]?.number || 'open');
      break;
    }

    if (resolvedExplicitSha && (options.conflictDrafts ?? v9Cfg.conflictDrafts) &&
        lookupPrState(branchName + '-conflict').status === 'open') {
      throw new Error('Resolve the existing conflict PR before dispatching another backport for ' + sha);
    }
    if (!resolvedExplicitSha && isExistingPrAction && (options.conflictDrafts ?? v9Cfg.conflictDrafts)) {
      try {
        const resolution = lookupPrState(branchName + '-conflict');
        if (resolution.status === 'merged') {
          missingTrailers.push(sha);
          console.warn('Merged resolution missing Backported-from trailer for ' + sha + '; leaving unacknowledged.');
          continue;
        }
        if (resolution.status === 'open') {
          console.log(`Skipping stale PR ${isRecoveryCandidate ? 'recovery' : 'refresh'} for ${sha.slice(0, 8)} because open resolution draft ${branchName}-conflict owns it.`);
          continue;
        }
        if (resolution.status === 'closed-unmerged' && isRecoveryCandidate) {
          console.log(
            `Skipping publishedHeads recovery for ${sha.slice(0, 8)} because resolution draft ${branchName}-conflict was closed unmerged.`,
          );
          continue;
        }
      } catch (error) {
        console.warn(`Deferring ${isRecoveryCandidate ? 'recovery' : 'refresh'} of ${sha} because PR history is unavailable: ${redactSecrets(error.message, secretsToRedact)}`);
        deferred.push({ sha, reason: 'pr-history-unavailable' });
        if (totalBudgetMs - (now() - startTime) < MIN_CHERRY_PICK_BUDGET_MS) break;
        continue;
      }
    }
    if (!resolvedExplicitSha && !isExistingPrAction) {
      // Only a Backported-from trailer on the target proves delivery of a resolution.
      let prState;
      try {
        if (options.conflictDrafts ?? v9Cfg.conflictDrafts) {
          const resolution = lookupPrState(branchName + '-conflict');
          if (resolution.status === 'merged') {
            missingTrailers.push(sha);
            console.warn('Merged resolution missing Backported-from trailer for ' + sha + '; leaving unacknowledged.');
            continue;
          }
          if (resolution.status === 'open') continue;
          if (resolution.status === 'closed-unmerged') prState = resolution;
        }
        prState ??= lookupPrState(branchName);
      } catch (error) {
        if (!(options.conflictDrafts ?? v9Cfg.conflictDrafts)) throw error;
        // Ownership is unknown. Leave this source untouched for the next full scan.
        console.warn(`Deferring ${sha} because PR history is unavailable: ${redactSecrets(error.message, secretsToRedact)}`);
        deferred.push({ sha, reason: 'pr-history-unavailable' });
        if (totalBudgetMs - (now() - startTime) < MIN_CHERRY_PICK_BUDGET_MS) break;
        continue;
      }
      if (prState.status === 'merged') {
        console.log(`Skipping ${sha.slice(0, 8)} (backport PR #${prState.prNumber || '?'} already merged into ${targetBranch}).`);
        recordStateEntry(sha, {
          status: 'backported',
          method: 'pr-merged',
          reason: 'pr-merged',
          prNumber: prState.prNumber,
          subject,
          updatedAt: new Date().toISOString(),
        });
        recordLastReviewed(sha);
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
        recordStateEntry(sha, {
          status: 'rejected',
          method: 'skip',
          reason: 'pr-closed-unmerged',
          prNumber: prState.prNumber,
          subject,
          updatedAt: new Date().toISOString(),
        });
        recordLastReviewed(sha);
        flushStateIfNeeded({ strict: true });
        skipped.push({ sha, reason: 'pr-closed-unmerged' });
        continue;
      }
    }

    const elapsedMs = now() - startTime;
    const remainingMs = totalBudgetMs - elapsedMs;
    if (remainingMs < MIN_CHERRY_PICK_BUDGET_MS) {
      const detail = `Insufficient remaining workflow budget (${Math.round(remainingMs / 1000)}s) before attempting onto \`${targetBranch}\`.`;
      handleBudgetShortfall({
        sha,
        subject,
        reason: 'workflow-budget-before-attempt',
        issueDetail: detail,
        logLine: `Stopping before ${sha.slice(0, 8)} (${Math.round(remainingMs / 1000)}s left in ${Math.round(totalBudgetMs / 1000)}s budget).`,
      });
      break;
    }

    let recoveryOriginalVersion = '';
    let recoveryBaseVersion = '';
    if (isRecoveryCandidate) {
      const ownReservation = resolveReservationVersion(resolutions.get(branchName));
      recoveryOriginalVersion =
        ownReservation ||
        (tryRunGit(['cat-file', '-e', `${existingOpenManaged.headRefOid}^{commit}`], { cwd: repoRoot }).ok
          ? readJsonFromGitRef(repoRoot, existingOpenManaged.headRefOid, 'package.json')?.version || ''
          : '');
      const origParsed = parseVersionTriple(recoveryOriginalVersion);
      const baseFloorParsed = parseVersionTriple(baseVersionFloor);
      const baseV8Parsed = parseVersionTriple(baseV8Version);
      const duplicateVersion = [...resolutions.entries()].some(
        ([b, v]) => b !== branchName && resolveReservationVersion(v) === recoveryOriginalVersion,
      );
      const eligible = Boolean(
        origParsed &&
          baseFloorParsed &&
          baseV8Parsed &&
          origParsed[0] === Number(targetConfig.major) &&
          origParsed[2] > 0 &&
          compareVersionTriples(origParsed, baseFloorParsed) > 0 &&
          compareVersionTriples([origParsed[0], origParsed[1], origParsed[2] - 1], baseV8Parsed) >= 0 &&
          !duplicateVersion,
      );
      if (!eligible) {
        console.log(
          `Leaving unrecorded clean PR #${existingOpenManaged.number || '?'} (${branchName}) untouched for explicit republication (version ${recoveryOriginalVersion || 'unknown'} not uniquely eligible above ${baseVersionFloor}).`,
        );
        continue;
      }
      recoveryBaseVersion = `${origParsed[0]}.${origParsed[1]}.${origParsed[2] - 1}`;
    }

    const baseRef = `origin/${targetBranch}`;
    const baseV8Sha = runGit(['rev-parse', baseRef], { cwd: repoRoot }).trim();
    const remoteLookupTimeoutMs = remainingStepTimeoutMs(startTime, totalBudgetMs, now);
    if (remoteLookupTimeoutMs === null) {
      handleBudgetShortfall({
        sha,
        subject,
        reason: 'workflow-budget-before-remote-lookup',
        issueDetail: `Insufficient remaining workflow budget before remote head lookup for \`${branchName}\`.`,
        logLine: `Stopping before remote lookup for ${sha.slice(0, 8)} (insufficient remaining budget).`,
      });
      break;
    }
    const remoteHeadRes = isExistingPrAction
      ? { ok: true, headSha: existingOpenManaged.headRefOid }
      : observeRemoteBranchHead({
          repoRoot,
          branchName,
          skipRemoteFetch,
          ghToken,
          timeout: remoteLookupTimeoutMs,
          secretsToRedact,
          fallbackHeadSha: openPr && openPr.headRefName === branchName ? openPr.headRefOid || '' : '',
          runRemote: options.runGitRemote || tryRunGitRemote,
        });
    if (!remoteHeadRes.ok) {
      const remainingAfterLookup = totalBudgetMs - (now() - startTime);
      if (remoteHeadRes.timedOut && remainingAfterLookup < MIN_STEP_TIMEOUT_MS) {
        handleBudgetShortfall({
          sha,
          subject,
          reason: 'workflow-budget-during-remote-lookup',
          issueDetail: `Remote branch lookup for \`${branchName}\` timed out and exhausted the remaining workflow budget: ${remoteHeadRes.error}`,
          logLine: `Stopping after remote lookup timed out for ${sha.slice(0, 8)} (workflow budget exhausted).`,
        });
        break;
      }
      throw new Error(`Failed to inspect remote branch ${branchName}: ${remoteHeadRes.error}`);
    }
    const expectedRemoteHeadSha = remoteHeadRes.headSha;
    if (!resolvedExplicitSha && !isExistingPrAction && expectedRemoteHeadSha) {
      const dispatchMsg = `Refusing to overwrite existing remote branch ${branchName} (${expectedRemoteHeadSha.slice(0, 8)}) in scheduled mode; dispatch explicitly with COMMIT_SHA=${sha} to update it.`;
      if (dryRun) {
        console.log(`[dry-run] ${dispatchMsg}`);
        break;
      }
      handleCandidateError({
        sha,
        subject,
        title: `⚠️ v9 → ${targetBranch} backport needs explicit dispatch for ${sha.slice(0, 8)}`,
        body: `Scheduled run observed existing remote branch \`${branchName}\` (${expectedRemoteHeadSha.slice(0, 8)}) for \`${sha}\` (${subject}). Dispatch explicitly with \`COMMIT_SHA=${sha}\` to update an existing backport branch.`,
        searchTitle: `v9 → ${targetBranch} backport needs explicit dispatch for ${sha.slice(0, 8)}`,
        errorMessage: dispatchMsg,
      });
      break;
    }
    const pickTimeoutMs = remainingStepTimeoutMs(startTime, totalBudgetMs, now);
    if (pickTimeoutMs === null) {
      handleBudgetShortfall({
        sha,
        subject,
        reason: 'workflow-budget-before-cherry-pick',
        issueDetail: `Insufficient remaining workflow budget before cherry-picking onto \`${targetBranch}\`.`,
        logLine: `Stopping before cherry-pick of ${sha.slice(0, 8)} (insufficient remaining budget).`,
      });
      break;
    }
    const ignoredCollisions = findCandidateIgnoredCollisions(repoRoot, sha, preExistingIgnored);
    if (ignoredCollisions.length > 0) {
      throw new Error(
        `Refusing to cherry-pick ${sha.slice(0, 8)}: candidate touches paths colliding with pre-existing ignored local files (${ignoredCollisions.slice(0, 5).join(', ')}); move or remove them first so cherry-pick cannot overwrite them.`,
      );
    }
    runGit(['checkout', '--no-overwrite-ignore', '--detach', baseRef], { cwd: repoRoot });
    const exposedAfterCheckout = findExposedIgnoredFiles(repoRoot, preExistingIgnored);
    if (exposedAfterCheckout.length > 0) {
      const primaryMsg = `Refusing to run: switching to ${baseRef} exposed previously ignored local files as untracked (${exposedAfterCheckout.slice(0, 5).join(', ')}); remove, move, or ignore them on ${targetBranch} first.`;
      const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
      if (!restoreRes.ok) {
        const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
        throw new Error(
          `${primaryMsg} (recovery failed to restore starting checkout ${targetLabel}: ${restoreRes.error})`,
        );
      }
      throw new Error(primaryMsg);
    }

    console.log(`\n=== Attempting backport of ${sha.slice(0, 8)}: ${subject} ===`);
    let method = null;
    let versionInfo = null;
    let candidateDepsChanged = false;
    let attempt1Reason = '';

    // Attempt 1: deterministic cherry-pick
    let cleanupAborted = false;
    const pickRes = tryRunGit(['cherry-pick', '--no-commit', sha], { cwd: repoRoot, timeout: pickTimeoutMs });
    let pickUsable = pickRes.ok;
    let initialConflicts = [];
    const pickKilled = Boolean(pickRes.signal || String(pickRes.error || '').includes('ETIMEDOUT'));
    if (!pickUsable) {
      if (pickRes.cleanupConfirmed === false) {
        const pickErr = `Refusing to reuse checkout after unconfirmed process cleanup during git cherry-pick of ${sha.slice(0, 8)}: ${formatCommandOutput(pickRes, 500)}`;
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Cherry-pick for \`${sha}\` (${subject}) onto \`${targetBranch}\` could not confirm child-process cleanup:\n\`\`\`\n${pickErr}\n\`\`\``,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: pickErr,
        });
        break;
      }
      if (!pickKilled) {
        initialConflicts = tryRunGit(['diff', '--name-only', '--diff-filter=U'], { cwd: repoRoot })
          .stdout.trim()
          .split('\n')
          .filter(Boolean);
        if (initialConflicts.length > 0 && initialConflicts.every((file) => isProtectedFile(file, protectedPaths))) {
          restoreProtectedPaths(repoRoot, baseRef, protectedPaths);
          tryRunGit(['cherry-pick', '--quit'], { cwd: repoRoot });
          const leftover = tryRunGit(['diff', '--name-only', '--diff-filter=U'], { cwd: repoRoot }).stdout.trim();
          if (!leftover) {
            pickUsable = true;
          }
        }
      }
    }
    let candidateBaseVersion = nextBaseVersion;
    const excludeReservedBranch = isExistingPrAction || resolvedExplicitSha ? branchName : null;
    if (isRecoveryCandidate) {
      candidateBaseVersion = recoveryBaseVersion;
    } else if (pickUsable || !(options.conflictDrafts ?? v9Cfg.conflictDrafts)) {
      try {
        candidateBaseVersion = highestVersion([
          baseVersionFloor,
          ...reservedVersions(resolutions, excludeReservedBranch),
        ]);
        if (!excludeReservedBranch) {
          nextBaseVersion = candidateBaseVersion;
        }
      } catch (error) {
        const cleanup = resetCandidateCheckout(sha, 'after resolution version lookup');
        const restored = restoreStartingHead(repoRoot, startingHeadState);
        if (prepareOnly) {
          if (!restored.ok) recordRecoveryFailure(restored.error);
          preparedFatalError = redactSecrets(error.message, secretsToRedact);
          break;
        }
        throw new Error(error.message + cleanup.errSuffix + (restored.ok ? '' : ' ' + restored.error), { cause: error });
      }
    }
    if (pickUsable) {
      const checkRes = verifyCandidateBuildAndWiring({
        repoRoot,
        baseRef,
        targetConfig,
        baseV8Version,
        nextBaseVersion: candidateBaseVersion,
        protectedPaths,
        skipBuildChecks,
        startTime,
        totalBudgetMs,
        depTracker,
        nowFn: now,
        preExistingIgnored,
        startingHeadState,
      });
      if (checkRes.ok && checkRes.empty) {
        console.log(`Skipping ${sha.slice(0, 8)} (no-effective-changes after restoring protected paths).`);
        const cleanupRes = resetCandidateCheckout(sha, 'after no-effective-changes check');
        if (!cleanupRes.ok) {
          cleanupAborted = true;
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Checkout cleanup failed after confirming \`${sha}\` (${subject}) had no effective changes onto \`${targetBranch}\`; stopping without reusing checkout.${cleanupRes.bodySuffix}`,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: `Refusing to reuse checkout after no-effective-changes check for ${sha.slice(0, 8)}${cleanupRes.errSuffix}`,
          });
          break;
        }
        if (isExistingPrAction) {
          if (!isRetirableOpenPr(existingOpenManaged)) {
            const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
            if (!restoreRes.ok) {
              if (prepareOnly) {
                recordRecoveryFailure(restoreRes.error);
                break;
              }
              throw new Error(`Could not restore checkout after skipping reopened PR ${sha.slice(0, 8)}: ${restoreRes.error}`);
            }
            continue;
          }
          const retireOutcome = retireObsoleteOpenPr({
            sha,
            subject,
            branchName,
            existingOpenManaged,
            reason: 'no-effective-changes',
            recordStatus: 'skipped',
            recordMethod: 'skip',
            wasAlreadyRecorded: false,
            restoreAfter: true,
            comment: `Closing obsolete backport PR: \`${sha}\` (${subject}) has no effective changes onto \`${targetBranch}\` after restoring protected paths.`,
          });
          if (retireOutcome === 'prepared-break') break;
          if (retireOutcome === 'dry-run' || retireOutcome === 'deferred' || retireOutcome === 'leave-open') continue;
        }
        recordStateEntry(sha, {
          status: 'skipped',
          method: 'skip',
          reason: 'no-effective-changes',
          subject,
          updatedAt: new Date().toISOString(),
        });
        recordLastReviewed(sha);
        skipped.push({ sha, reason: 'no-effective-changes' });
        continue;
      }
      if (checkRes.ok) {
        method = 'cherry-pick';
        versionInfo = checkRes.versionInfo;
        candidateDepsChanged = checkRes.depsChanged;
      } else if (checkRes.cleanupConfirmed === false) {
        cleanupAborted = true;
        const cleanupErr = `Refusing to reuse checkout after unconfirmed process cleanup during verification of ${sha.slice(0, 8)}: ${checkRes.error}`;
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Verification of \`${sha}\` (${subject}) onto \`${targetBranch}\` stopped because timed-out process cleanup was unconfirmed:\n\`\`\`\n${cleanupErr}\n\`\`\``,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: cleanupErr,
        });
      } else if (checkRes.basePrerequisiteFailure) {
        cleanupAborted = true;
        const cleanupRes = resetCandidateCheckout(sha, 'after base lockfile check');
        handleBaseLockfileFailure({ sha, subject, error: `${checkRes.error}${cleanupRes.errSuffix}` });
      } else if (checkRes.budgetExhausted) {
        cleanupAborted = true;
        const cleanupRes = resetCandidateCheckout(sha, 'after budget check');
        if (!cleanupRes.ok) {
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Candidate verification for \`${sha}\` (${subject}) onto \`${targetBranch}\` exhausted workflow budget and checkout cleanup failed:\n\`\`\`\n${checkRes.error}\n\`\`\`${cleanupRes.bodySuffix}`,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: `Candidate verification exhausted workflow budget for ${sha.slice(0, 8)}: ${checkRes.error}${cleanupRes.errSuffix}`,
          });
        } else {
          handleBudgetShortfall({
            sha,
            subject,
            reason: 'workflow-budget-during-verify',
            issueDetail: `Candidate verification ran out of workflow budget: ${checkRes.error}`,
            logLine: `Stopping after verification exhausted workflow budget for ${sha.slice(0, 8)}.`,
          });
        }
      } else {
        attempt1Reason = checkRes.error;
        console.log(`Cherry-pick failed verification for ${sha.slice(0, 8)}: ${attempt1Reason}`);
        const cleanupRes = resetCandidateCheckout(sha, 'after cherry-pick verification failure');
        if (!cleanupRes.ok) {
          cleanupAborted = true;
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Cherry-pick verification failed for \`${sha}\` (${subject}) onto \`${targetBranch}\` and checkout cleanup failed before Codex fallback:\n\`\`\`\n${attempt1Reason}\n\`\`\`${cleanupRes.bodySuffix}`,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: `Cherry-pick verification failed for ${sha.slice(0, 8)} (${attempt1Reason})${cleanupRes.errSuffix}`,
          });
        }
      }
    } else if (pickKilled) {
      attempt1Reason = `git cherry-pick interrupted: ${formatCommandOutput(pickRes, 500)}`;
      console.log(`Cherry-pick interrupted for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      let resetFailed = false;
      let resetFailureSuffix = '';
      let resetFailureBody = '';
      try {
        clearStaleGitIndexLock(repoRoot);
        const cleanupRes = resetCandidateCheckout(sha, 'after interrupted cherry-pick');
        if (!cleanupRes.ok) {
          resetFailed = true;
          resetFailureSuffix = cleanupRes.errSuffix;
          resetFailureBody = cleanupRes.bodySuffix;
        }
      } catch (resetErr) {
        resetFailed = true;
        const resetMsg = resetErr instanceof Error ? resetErr.message : String(resetErr);
        recordRecoveryFailure(
          `Failed to reset checkout after interrupted cherry-pick for ${sha.slice(0, 8)}: ${resetMsg}`,
        );
        resetFailureSuffix = ` (checkout cleanup failed: ${resetMsg})`;
        resetFailureBody = `\n\nCheckout cleanup failed:\n\`\`\`\n${resetMsg}\n\`\`\``;
      }
      if (resetFailed) {
        cleanupAborted = true;
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Cherry-pick for \`${sha}\` (${subject}) onto \`${targetBranch}\` was interrupted and checkout reset failed:\n\`\`\`\n${attempt1Reason}\n\`\`\`${resetFailureBody}`,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: `Failed to reset checkout after interrupted cherry-pick for ${sha.slice(0, 8)}: ${attempt1Reason}${resetFailureSuffix}`,
        });
      }
    } else {
      attempt1Reason = initialConflicts.length > 0
        ? `Merge conflicts in: ${initialConflicts.join(', ')}`
        : `git cherry-pick failed: ${formatCommandOutput(pickRes, 500)}`;
      console.log(`Cherry-pick conflict for ${sha.slice(0, 8)}: ${attempt1Reason}`);
      const cleanupRes = resetCandidateCheckout(sha, 'after cherry-pick conflict');
      if (!cleanupRes.ok) {
        cleanupAborted = true;
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Cherry-pick conflict for \`${sha}\` (${subject}) onto \`${targetBranch}\` could not be cleaned up before Codex fallback:\n\`\`\`\n${attempt1Reason}\n\`\`\`${cleanupRes.bodySuffix}`,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: `Cherry-pick conflict for ${sha.slice(0, 8)} (${attempt1Reason})${cleanupRes.errSuffix}`,
        });
      }
    }
    if (cleanupAborted) {
      break;
    }

    if (isRecoveryCandidate && (!method || versionInfo?.toVersion !== recoveryOriginalVersion)) {
      if (method) {
        const cleanupRes = resetCandidateCheckout(sha, 'after recovery version mismatch');
        if (!cleanupRes.ok) {
          if (prepareOnly) {
            break;
          }
          throw new Error(`Recovery cleanup failed for ${sha.slice(0, 8)}: ${cleanupRes.error}`);
        }
      }
      console.log(
        `Leaving unrecorded clean PR #${existingOpenManaged.number || '?'} (${branchName}) untouched for explicit republication (${attempt1Reason || `version mismatch ${versionInfo?.toVersion || '?'} !== ${recoveryOriginalVersion}`}).`,
      );
      const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
      if (!restoreRes.ok) {
        const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
        const msg = `Skipped publishedHeads recovery for ${sha.slice(0, 8)}, but failed to restore starting checkout ${targetLabel}: ${restoreRes.error}`;
        if (prepareOnly) {
          recordRecoveryFailure(msg);
          break;
        }
        throw new Error(msg);
      }
      continue;
    }

    if (!method && isRefreshCandidate) {
      console.warn(
        `Could not auto-refresh stale open PR #${existingOpenManaged.number || '?'} (${branchName}) onto ${targetBranch}: ${attempt1Reason}; leaving existing PR untouched and continuing.`,
      );
      deferred.push({ sha, reason: 'refresh-failed' });
      const restoreRes = restoreStartingHead(repoRoot, startingHeadState);
      if (!restoreRes.ok) {
        const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
        const msg = `Deferred stale PR refresh for ${sha.slice(0, 8)}, but failed to restore starting checkout ${targetLabel}: ${restoreRes.error}`;
        if (prepareOnly) {
          recordRecoveryFailure(msg);
          break;
        }
        throw new Error(msg);
      }
      continue;
    }

    if (!method && (options.conflictDrafts ?? v9Cfg.conflictDrafts)) {
      if (dryRun) {
        console.log(`[dry-run] Would open a resolution draft for ${sha}: ${attempt1Reason}`);
        continue;
      }
      if (!prepareOnly || expectedRemoteHeadSha) {
        throw new Error(`Cannot replace an existing branch or create a draft outside prepare mode: ${attempt1Reason}`);
      }
      const restored = restoreStartingHead(repoRoot, startingHeadState);
      if (!restored.ok) recordRecoveryFailure(restored.error);
      const draftBranch = branchName + '-conflict';
      if (restored.ok && !resolvedExplicitSha) {
        try {
          checkOrphanDraft({ repoRoot, branchName: draftBranch, skipRemoteFetch, ghToken, secretsToRedact,
            repoSlug, targetBranch, sha, baseV8Sha });
        } catch (error) {
          console.warn(`Inspect ${draftBranch} before retrying: ${redactSecrets(error.message, secretsToRedact)}`);
          deferred.push({ sha, reason: 'unverified-resolution-branch' });
          continue;
        }
      }
      preparedPr = { sha, baseV8Sha, branchName: draftBranch, method: 'conflict', conflicts: initialConflicts,
        explicitDispatch: Boolean(resolvedExplicitSha) };
      break;
    }

    // Optional legacy fallback for local configurations.
    if (!method) {
      if (dryRun) {
        console.log(`[dry-run] Would invoke Codex (${model}) fallback for ${sha.slice(0, 8)} (${attempt1Reason})`);
        dryRunNeedsCodex.push({ sha, subject, reason: attempt1Reason });
        continue;
      }
      const budgetBeforeInstall = computeCodexBudgetMs({
        totalBudgetMs,
        elapsedMs: now() - startTime,
        codexTimeoutMs,
        verifyReserveMs,
      });
      if (budgetBeforeInstall < MIN_CODEX_BUDGET_MS) {
        handleBudgetShortfall({
          sha,
          subject,
          reason: 'codex-budget-before-install',
          issueDetail: `Deterministic cherry-pick could not be used and insufficient budget (${Math.round(budgetBeforeInstall / 1000)}s after ${Math.round(verifyReserveMs / 1000)}s verification reserve) remained for Codex fallback.\n\nAttempt 1:\n\`\`\`\n${attempt1Reason}\n\`\`\``,
          logLine: `Insufficient budget (${Math.round(budgetBeforeInstall / 1000)}s after ${Math.round(verifyReserveMs / 1000)}s verification reserve) left for Codex on ${sha.slice(0, 8)}; deferring.`,
        });
        break;
      }
      if (!codexApiKey && !codexBin) {
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Automatic cherry-pick of \`${sha}\` (${subject}) into \`${targetBranch}\` failed and \`CODEX_API_KEY\` is unavailable for Codex fallback.\n\nReason:\n\`\`\`\n${attempt1Reason}\n\`\`\``,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: `CODEX_API_KEY is not set and cherry-pick failed for ${sha.slice(0, 8)}: ${attempt1Reason}`,
        });
        break;
      }

      if (!skipBuildChecks) {
        const depRes = ensureBaseDependencies({ repoRoot, startTime, totalBudgetMs, depTracker, nowFn: now });
        if (!depRes.ok) {
          if (depRes.basePrerequisiteFailure) {
            handleBaseLockfileFailure({ sha, subject, error: depRes.error });
            break;
          }
          if (depRes.budgetExhausted) {
            handleBudgetShortfall({
              sha,
              subject,
              reason: 'workflow-budget-during-base-install',
              issueDetail: `Base dependency install before Codex fallback ran out of workflow budget: ${depRes.error}`,
              logLine: `Stopping after base dependency install exhausted workflow budget for ${sha.slice(0, 8)}.`,
            });
            break;
          }
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Dependency installation before Codex fallback failed for \`${sha}\` (${subject}) onto \`${targetBranch}\`.\n\nError:\n\`\`\`\n${depRes.error}\n\`\`\``,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: depRes.error,
          });
          break;
        }
      }

      const budgetForCodex = computeCodexBudgetMs({
        totalBudgetMs,
        elapsedMs: now() - startTime,
        codexTimeoutMs,
        verifyReserveMs,
      });
      if (budgetForCodex < MIN_CODEX_BUDGET_MS) {
        handleBudgetShortfall({
          sha,
          subject,
          reason: 'codex-budget-after-install',
          issueDetail: `Insufficient budget (${Math.round(budgetForCodex / 1000)}s after dependency install and ${Math.round(verifyReserveMs / 1000)}s verification reserve) left for Codex.`,
          logLine: `Insufficient budget (${Math.round(budgetForCodex / 1000)}s after install and ${Math.round(verifyReserveMs / 1000)}s verification reserve) left for Codex on ${sha.slice(0, 8)}; deferring.`,
        });
        break;
      }

      const stat = runGit(['show', '--stat', '--format=', sha], { cwd: repoRoot }).trim();
      const rawPatch = runGit(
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

      const treeBeforeCodex = snapshotWorkingTreeState(repoRoot);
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
        const cleanupBlocked = codexRes.cleanupConfirmed === false;
        const failureMsg = cleanupBlocked
          ? `Refusing to reuse checkout after unconfirmed process cleanup during Codex for ${sha.slice(0, 8)}: ${formatCommandOutput(codexRes, 800)}`
          : `Codex failed for ${sha.slice(0, 8)}: ${formatCommandOutput(codexRes, 800)}`;
        const cleanupRes = !cleanupBlocked
          ? resetCandidateCheckout(sha, 'after Codex failure')
          : { ok: true, errSuffix: '', bodySuffix: '' };
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Both cherry-pick and Codex (${model}) fallback failed for \`${sha}\` (${subject}) onto \`${targetBranch}\`.\n\nAttempt 1:\n\`\`\`\n${attempt1Reason}\n\`\`\`\n\nCodex failure:\n\`\`\`\n${failureMsg}\n\`\`\`${cleanupRes.bodySuffix}`,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: `${failureMsg}${cleanupRes.errSuffix}`,
        });
        break;
      }

      const treeAfterCodex = snapshotWorkingTreeState(repoRoot);
      const codexMadeEdits = didWorkingTreeChange(treeBeforeCodex, treeAfterCodex);
      const codexCheck = verifyCandidateBuildAndWiring({
        repoRoot,
        baseRef,
        targetConfig,
        baseV8Version,
        nextBaseVersion: candidateBaseVersion,
        protectedPaths,
        skipBuildChecks,
        startTime,
        totalBudgetMs,
        depTracker,
        nowFn: now,
        preExistingIgnored,
        startingHeadState,
      });
      if (codexCheck.ok && codexCheck.empty) {
        const skipDecisionMatch = parseCodexSkipDecision(`${codexRes.stdout}\n${codexRes.stderr}`);
        if (codexMadeEdits || !skipDecisionMatch) {
          let reasonDetail;
          if (codexMadeEdits && skipDecisionMatch) {
            reasonDetail = `Codex modified only protected files (all edits were discarded by constraint restore) despite outputting \`BACKPORT_DECISION: ${skipDecisionMatch.decision}\``;
          } else if (codexMadeEdits) {
            reasonDetail =
              'Codex modified only protected files (all edits were discarded by constraint restore) without producing valid non-protected changes';
          } else {
            reasonDetail =
              'Codex made no file edits and did not output an explicit `BACKPORT_DECISION: NOT_APPLICABLE` or `BACKPORT_DECISION: ALREADY_COVERED` line';
          }
          const cleanupRes = resetCandidateCheckout(sha, 'after ambiguous empty Codex result');
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Codex (${model}) produced an ambiguous empty adaptation for \`${sha}\` (${subject}) onto \`${targetBranch}\` and was NOT marked skipped so it remains retryable.\n\nReason:\n\`\`\`\n${reasonDetail}\n\`\`\`${cleanupRes.bodySuffix}`,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: `Ambiguous empty Codex result for ${sha.slice(0, 8)}: ${reasonDetail}${cleanupRes.errSuffix}`,
          });
          break;
        }
        const skipReason =
          skipDecisionMatch.decision === 'ALREADY_COVERED' ? 'codex-already-covered' : 'codex-not-applicable';
        console.log(`Codex determined ${sha.slice(0, 8)} is ${skipReason}; skipping.`);
        const cleanupRes = resetCandidateCheckout(sha, 'after Codex skip');
        if (!cleanupRes.ok) {
          handleCandidateError({
            sha,
            title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            body: `Codex (${model}) classified \`${sha}\` (${subject}) as ${skipReason} onto \`${targetBranch}\`, but checkout cleanup failed; stopping without reusing checkout.${cleanupRes.bodySuffix}`,
            searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
            errorMessage: `Refusing to reuse checkout after Codex skip (${skipReason}) for ${sha.slice(0, 8)}${cleanupRes.errSuffix}`,
          });
          break;
        }
        recordStateEntry(sha, {
          status: 'skipped',
          method: 'codex',
          reason: skipReason,
          subject,
          updatedAt: new Date().toISOString(),
        });
        recordLastReviewed(sha);
        flushStateIfNeeded({ strict: true });
        skipped.push({ sha, reason: skipReason });
        continue;
      }
      if (!codexCheck.ok) {
        if (codexCheck.basePrerequisiteFailure) {
          const cleanupRes = resetCandidateCheckout(sha, 'after Codex base lockfile check');
          handleBaseLockfileFailure({ sha, subject, error: `${codexCheck.error}${cleanupRes.errSuffix}` });
          break;
        }
        if (codexCheck.budgetExhausted) {
          const cleanupRes = resetCandidateCheckout(sha, 'after Codex verify budget check');
          if (!cleanupRes.ok) {
            handleCandidateError({
              sha,
              title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              body: `Post-Codex candidate verification for \`${sha}\` (${subject}) onto \`${targetBranch}\` exhausted workflow budget and checkout cleanup failed:\n\`\`\`\n${codexCheck.error}\n\`\`\`${cleanupRes.bodySuffix}`,
              searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
              errorMessage: `Post-Codex candidate verification exhausted workflow budget for ${sha.slice(0, 8)}: ${codexCheck.error}${cleanupRes.errSuffix}`,
            });
          } else {
            handleBudgetShortfall({
              sha,
              subject,
              reason: 'workflow-budget-during-codex-verify',
              issueDetail: `Post-Codex candidate verification ran out of workflow budget: ${codexCheck.error}`,
              logLine: `Stopping after post-Codex verification exhausted workflow budget for ${sha.slice(0, 8)}.`,
            });
          }
          break;
        }
        const cleanupBlocked = codexCheck.cleanupConfirmed === false;
        const errMsg = cleanupBlocked
          ? `Refusing to reuse checkout after unconfirmed process cleanup during Codex verification for ${sha.slice(0, 8)}: ${codexCheck.error}`
          : `Codex adaptation failed verification for ${sha.slice(0, 8)}: ${codexCheck.error}`;
        const cleanupRes = !cleanupBlocked
          ? resetCandidateCheckout(sha, 'after Codex verification failure')
          : { ok: true, errSuffix: '', bodySuffix: '' };
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body: `Codex (${model}) adaptation for \`${sha}\` (${subject}) onto \`${targetBranch}\` failed verification:\n\`\`\`\n${codexCheck.error}\n\`\`\`${cleanupRes.bodySuffix}`,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: `${errMsg}${cleanupRes.errSuffix}`,
        });
        break;
      }

      method = 'codex';
      versionInfo = codexCheck.versionInfo;
      candidateDepsChanged = codexCheck.depsChanged;
    }

    const commitTitle = `chore(backport): ${subject} (${targetBranch})`;
    const commitMsg = `${commitTitle}\n\nBackported-from: ${sha}\nBackport-method: ${method}`;
    const prTitle = `${subject} (${targetBranch} backport of ${sha.slice(0, 8)})`;
    const prBody = createBackportPrBody({ sha, subject, method, versionInfo, v8Branch: targetBranch, model, stateBranch });

    if (prepareOnly) {
      assertNoExposedIgnoredBeforeStaging(repoRoot, baseRef, preExistingIgnored, startingHeadState);
      let stageFailure = null;
      let stageFailurePrefix = 'Final staging failed';
      try {
        const stagedTreeSha = runGit(['write-tree'], { cwd: repoRoot }).trim();
        stageFailurePrefix = 'Final staged diff validation failed';
        const finalStageCheck = validateFinalStagedDiff({
          repoRoot,
          baseRef,
          targetRef: stagedTreeSha,
          protectedPaths,
          allowRootLockfile: candidateDepsChanged,
        });
        if (!finalStageCheck.ok) {
          stageFailure = finalStageCheck.error;
        } else {
          if (isRecoveryCandidate) {
            const matchesRemote = doesRemoteHeadMatchStagedCommit({
              repoRoot,
              remoteHead: existingOpenManaged.headRefOid,
              baseV8Sha,
              stagedTreeSha,
              commitMsg,
              branchName,
              skipRemoteFetch,
              ghToken,
              secretsToRedact,
            });
            if (!matchesRemote) {
              const resetRes = tryResetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
              const restoreRes = resetRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : null;
              if (!resetRes.ok || !restoreRes.ok) {
                const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
                const rawRecovery = !resetRes.ok
                  ? `Checkout recovery stopped after recovery mismatch for ${sha.slice(0, 8)}: reset to ${baseRef} failed; checkout was not restored to ${targetLabel}: ${resetRes.error}`
                  : `Checkout recovery reset ${baseRef} after recovery mismatch for ${sha.slice(0, 8)}, but failed to restore starting checkout ${targetLabel}: ${restoreRes.error}`;
                recordRecoveryFailure(rawRecovery);
                break;
              }
              console.log(
                `Leaving unrecorded clean PR #${existingOpenManaged.number || '?'} (${branchName}) untouched for explicit republication (remote head does not match regenerated commit).`,
              );
              continue;
            }
          }
          stageFailurePrefix = 'Prepared patch capture failed';
          const capturedPatch = capturePreparedPatch({ repoRoot, baseRef, treeRef: stagedTreeSha });
          const patchLen = Buffer.isBuffer(capturedPatch)
            ? capturedPatch.length
            : Buffer.byteLength(String(capturedPatch || ''), 'utf8');
          if (patchLen === 0) {
            stageFailure = 'Captured prepared patch is empty (0 bytes)';
          } else {
            preparedPatchText = capturedPatch;
          }
        }
      } catch (stageOrCaptureErr) {
        stageFailure = stageOrCaptureErr instanceof Error ? stageOrCaptureErr.message : String(stageOrCaptureErr);
      }
      if (stageFailure !== null) {
        const resetRes = tryResetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
        const restoreRes = resetRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : null;
        let errMsg = `${stageFailurePrefix} for ${sha.slice(0, 8)}: ${stageFailure}`;
        let body = `${stageFailurePrefix} for \`${sha}\` (${subject}) onto \`${targetBranch}\`:\n\`\`\`\n${stageFailure}\n\`\`\``;
        ({ errMsg, body } = appendPrepareOnlyRecoveryDetails({
          errMsg,
          body,
          resetRes,
          restoreRes,
          baseRef,
          startingHeadState,
        }));
        if (!resetRes.ok || !restoreRes.ok) {
          const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
          const rawRecovery = !resetRes.ok
            ? `Checkout recovery stopped after ${stageFailurePrefix.toLowerCase()} for ${sha.slice(0, 8)}: reset to ${baseRef} failed; checkout was not restored to ${targetLabel}: ${resetRes.error}`
            : `Checkout recovery reset ${baseRef} after ${stageFailurePrefix.toLowerCase()} for ${sha.slice(0, 8)}, but failed to restore starting checkout ${targetLabel}: ${restoreRes.error}`;
          recordRecoveryFailure(rawRecovery);
        }
        handleCandidateError({
          sha,
          title: `⚠️ v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          body,
          searchTitle: `v9 → ${targetBranch} backport needs manual resolution for ${sha.slice(0, 8)}`,
          errorMessage: errMsg,
        });
        break;
      }
      preparedPr = {
        sha,
        subject,
        branchName,
        explicitDispatch: Boolean(resolvedExplicitSha),
        refreshExistingPr: isRefreshCandidate,
        ...(isRecoveryCandidate ? { recoverPublishedHeadOnly: true } : {}),
        ...(isExistingPrAction && existingOpenManaged?.number
          ? { refreshPrNumber: String(existingOpenManaged.number) }
          : {}),
        expectedRemoteHeadSha,
        method,
        versionInfo,
        model,
        targetBranch,
        baseV8Sha,
        commitMsg,
        prTitle,
        prBody,
      };
      createdPrs.push({ branch: branchName, sha, method, version: versionInfo?.toVersion || null, prepared: true });
      if (dryRun) {
        if (isRefreshCandidate) {
          console.log(
            `[dry-run] Would refresh stale conflicting PR #${existingOpenManaged.number || '?'} (${branchName}) onto ${targetBranch} (${versionInfo?.toVersion || '?'}).`,
          );
        } else if (isRecoveryCandidate) {
          console.log(
            `[dry-run] Would recover publishedHeads for PR #${existingOpenManaged.number || '?'} (${branchName}) onto ${targetBranch} (${versionInfo?.toVersion || '?'}).`,
          );
        } else {
          console.log(
            `[dry-run] Would prepare backport PR on ${branchName} (${method}, ${versionInfo?.toVersion || '?'}): ${commitTitle}`,
          );
        }
      }
      const resetRes = tryResetBranchToBase(repoRoot, baseRef, depTracker, baseDepsKey);
      const restoreRes = resetRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : null;
      if (!resetRes.ok || !restoreRes.ok) {
        const targetLabel = startingHeadState?.branch || startingHeadState?.sha?.slice(0, 8) || 'HEAD';
        const rawErr = !resetRes.ok
          ? `Prepared backport artifact for ${sha.slice(0, 8)}, but reset to ${baseRef} failed and checkout was not restored to ${targetLabel}: ${resetRes.error}`
          : `Prepared backport artifact for ${sha.slice(0, 8)}, but failed to restore starting checkout ${targetLabel}: ${restoreRes.error}`;
        recordRecoveryFailure(rawErr);
      }
      break;
    }

    if (isRefreshCandidate && dryRun) {
      console.log(
        `[dry-run] Would refresh stale conflicting PR #${existingOpenManaged.number || '?'} (${branchName}) onto ${targetBranch} (${versionInfo?.toVersion || '?'}).`,
      );
      const cleanupRes = resetCandidateCheckout(sha, 'after dry-run refresh');
      const restoreRes = cleanupRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : { ok: false, error: null };
      if (!cleanupRes.ok || !restoreRes.ok) {
        throw new Error(
          `Dry-run refresh for ${sha.slice(0, 8)} left the checkout unrecovered: ${cleanupRes.error ?? restoreRes.error}`,
        );
      }
      createdPrs.push({
        branch: branchName,
        sha,
        method,
        version: versionInfo?.toVersion || null,
        refreshed: true,
        dryRun: true,
      });
      if (versionInfo?.toVersion) {
        resolutions.set(branchName, versionInfo.toVersion);
      }
      if (createdPrs.length >= maxCommitsPerRun) {
        break;
      }
      continue;
    }

    if (isRecoveryCandidate) {
      const scheduledRecordAt = floorTimestampToWholeSecondIso();
      runGit(['add', '-A'], { cwd: repoRoot });
      const stagedTreeSha = runGit(['write-tree'], { cwd: repoRoot }).trim();
      const matchesRemote = doesRemoteHeadMatchStagedCommit({
        repoRoot,
        remoteHead: existingOpenManaged.headRefOid,
        baseV8Sha,
        stagedTreeSha,
        commitMsg,
        branchName,
        skipPush,
        skipRemoteFetch,
        ghToken,
        secretsToRedact,
      });
      const cleanupRes = resetCandidateCheckout(sha, 'after publishedHeads recovery');
      const restoreRes = cleanupRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : { ok: false, error: null };
      if (!cleanupRes.ok || !restoreRes.ok) {
        throw new Error(
          `Direct publishedHeads recovery for ${sha.slice(0, 8)} left checkout unrecovered: ${cleanupRes.error ?? restoreRes.error}`,
        );
      }
      if (!matchesRemote) {
        console.log(
          `Leaving unrecorded clean PR #${existingOpenManaged.number || '?'} (${branchName}) untouched for explicit republication (remote head does not match regenerated commit).`,
        );
        continue;
      }
      if (!resolvedExplicitSha && checkPrClosedOrReopened(existingOpenManaged, { forceRecheck: true })) {
        console.log(
          `Skipping direct publishedHeads recovery for PR #${existingOpenManaged.number || '?'} (${branchName}) because it was closed/reopened or history could not be verified.`,
        );
        continue;
      }
      if (!dryRun && !skipPush) {
        const mergedAfterRecover = recordPublishedHeadInState({
          repoRoot,
          stateBranch,
          targetBranch,
          stateFile,
          v9Cfg,
          ghToken,
          skipPush,
          secretsToRedact,
          currentState: null,
          publishedPr: {
            branch: branchName,
            headSha: existingOpenManaged.headRefOid,
            prNumber: existingOpenManaged.number ? String(existingOpenManaged.number) : null,
            version: versionInfo?.toVersion || null,
          },
          sourceSha: sha,
          updatedAt: scheduledRecordAt,
        });
        if (mergedAfterRecover.publishedHeads) {
          state.publishedHeads = structuredClone(mergedAfterRecover.publishedHeads);
        }
      }
      createdPrs.push({
        branch: branchName,
        sha,
        method,
        version: versionInfo?.toVersion || null,
        headSha: existingOpenManaged.headRefOid,
        prNumber: existingOpenManaged.number ? String(existingOpenManaged.number) : null,
        recovered: true,
        ...(dryRun ? { dryRun: true } : {}),
      });
      if (createdPrs.length >= maxCommitsPerRun) {
        break;
      }
      continue;
    }

    if (isRefreshCandidate && !resolvedExplicitSha && checkPrClosedOrReopened(existingOpenManaged, { forceRecheck: true })) {
      const cleanupRes = resetCandidateCheckout(sha, 'after reopened refresh recheck');
      const restoreRes = cleanupRes.ok ? restoreStartingHead(repoRoot, startingHeadState) : { ok: false, error: null };
      if (!cleanupRes.ok || !restoreRes.ok) {
        throw new Error(
          `Direct refresh skip for ${sha.slice(0, 8)} left checkout unrecovered: ${cleanupRes.error ?? restoreRes.error}`,
        );
      }
      console.log(
        `Skipping direct refresh for PR #${existingOpenManaged.number || '?'} (${branchName}) because it was closed/reopened or history could not be verified.`,
      );
      continue;
    }

    // Flush earlier skipped commits to the state branch before opening the PR for this commit.
    // This commit itself is NOT marked done in state until its PR is merged (or rejected).
    flushStateIfNeeded({ strict: true });

    const scheduledRecordAt = resolvedExplicitSha ? null : floorTimestampToWholeSecondIso();
    const createdPr = commitPushAndOpenPr({
      repoRoot,
      baseRef,
      targetBranch,
      branchName,
      sha,
      method,
      versionInfo,
      commitMsg,
      prTitle,
      prBody,
      protectedPaths,
      allowRootLockfile: candidateDepsChanged,
      dryRun,
      skipPush,
      ghToken,
      repoSlug,
      ghEnv,
      secretsToRedact,
      depTracker,
      baseDepsKey,
      expectedRemoteHeadSha,
      preExistingIgnored,
      startingHeadState,
      requireExistingPr: isRefreshCandidate,
      expectedPrNumber: isRefreshCandidate ? String(existingOpenManaged?.number || '') : '',
    });
    if (!isRefreshCandidate) {
      newPrsOpenedInRun += 1;
    }
    if (method !== 'conflict' && createdPr?.headSha && !createdPr.dryRun && !dryRun && !skipPush) {
      let skipPublishedRecord = false;
      if (!resolvedExplicitSha) {
        const prForLifecycleCheck = {
          ...(existingOpenManaged || {}),
          number: createdPr.prNumber || existingOpenManaged?.number || '',
          headRefName: branchName,
        };
        if (checkPrClosedOrReopened(prForLifecycleCheck, { forceRecheck: true })) {
          skipPublishedRecord = true;
          console.log(
            `Skipping publishedHeads write for PR #${prForLifecycleCheck.number || '?'} (${branchName}) because it was closed/reopened during publication or history could not be verified.`,
          );
        }
      }
      if (!skipPublishedRecord) {
        const mergedAfterPublish = recordPublishedHeadInState({
          repoRoot,
          stateBranch,
          targetBranch,
          stateFile,
          v9Cfg,
          ghToken,
          skipPush,
          secretsToRedact,
          currentState: null,
          publishedPr: createdPr,
          sourceSha: sha,
          updatedAt: scheduledRecordAt,
        });
        if (mergedAfterPublish.publishedHeads) {
          state.publishedHeads = structuredClone(mergedAfterPublish.publishedHeads);
        }
      }
    }
    if (versionInfo?.toVersion) {
      resolutions.set(branchName, versionInfo.toVersion);
    }
    createdPrs.push(createdPr);

    if (createdPrs.length >= maxCommitsPerRun) {
      break;
    }
  }

  if (prepareOnly) {
    if (!dryRun && (stateChanged || preparedPr || preparedClosePr || preparedIssue || missingTrailers.length || preparedFatalError || preparedRecoveryError)) {
      const deltaEntries = {};
      const baseDeltaEntries = {};
      for (const changedSha of changedEntryShas) {
        deltaEntries[changedSha] = state.entries[changedSha];
        baseDeltaEntries[changedSha] = initialEntries[changedSha] ?? null;
      }
      const stateDelta = stateChanged
        ? {
            baseLastReviewedMainSha: initialLastReviewedMainSha,
            lastReviewedMainSha: lastReviewedChanged ? state.lastReviewedMainSha : null,
            updatedAt: state.updatedAt,
            baseEntries: baseDeltaEntries,
            entries: deltaEntries,
          }
        : null;
      const payload = {
        artifactType: PREPARED_ARTIFACT_TYPE,
        version: 2,
        targetBranch,
        stateBranch,
        stateFile,
        stateChanged,
        stateDelta,
        skippedCount: skipped.length,
        deferredCount: deferred.length,
        pr: preparedPr,
        ...(preparedClosePr ? { closePr: preparedClosePr } : {}),
        patchFile: preparedPatchText ? 'candidate.patch' : null,
        issue: preparedIssue,
        missingTrailers,
        fatalError: preparedFatalError,
        ...(preparedRecoveryError ? { recoveryError: preparedRecoveryError } : {}),
      };
      const artifactPaths = writePreparedArtifact({
        outputDir,
        payload,
        patchText: preparedPatchText,
      });
      console.log(`Prepared v9->${targetBranch} artifact at ${artifactPaths.resultPath}.`);
    }
    let status = 'nothing-new';
    if (preparedFatalError) {
      status = 'prepared-error';
    } else if (preparedPr && preparedRecoveryError) {
      status = 'prepared-pr-recovery-failed';
    } else if (preparedPr) {
      status = 'prepared-pr';
    } else if (preparedClosePr && preparedRecoveryError) {
      status = 'prepared-close-pr-recovery-failed';
    } else if (preparedClosePr) {
      status = 'prepared-close-pr';
    } else if (openPrFound) {
      status = 'open-pr-exists';
    } else if (dryRunNeedsCodex.length > 0) {
      status = 'dry-run-needs-codex';
    } else if (skipped.length > 0) {
      status = 'prepared-skips';
    } else if (deferred.length > 0) {
      status = dryRun ? 'dry-run-deferred' : 'prepared-deferred';
    } else if (stateChanged) {
      status = 'prepared-skips';
    }
    return {
      status,
      ...(openPrFound ? { prNumber: openPrFound } : {}),
      ...(preparedFatalError ? { fatalError: preparedFatalError } : {}),
      ...(preparedRecoveryError ? { recoveryError: preparedRecoveryError } : {}),
      createdPrs,
      skipped,
      deferred,
      dryRunNeedsCodex,
      hasArtifact: !dryRun && Boolean(stateChanged || preparedPr || preparedClosePr || preparedIssue || missingTrailers.length || preparedFatalError || preparedRecoveryError),
    };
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
  } else if (skipped.length > 0) {
    status = 'recorded-skips';
  } else if (deferred.length > 0) {
    status = dryRun ? 'dry-run-deferred' : 'deferred';
  } else if (persistedEndState) {
    status = 'recorded-skips';
  }

  return {
    status,
    ...(openPrFound ? { prNumber: openPrFound } : {}),
    createdPrs,
    skipped,
    deferred,
    dryRunNeedsCodex,
  };
}

function assertPreparedTargetFresh({
  repoRoot,
  targetBranch,
  targetConfig,
  baseV8Sha,
  basePkg,
  stagedPkg,
  resolutions,
  excludeBranch = null,
}) {
  const currentTargetSha = runGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).trim();
  if (baseV8Sha !== currentTargetSha) {
    throw new Error(
      `Target branch origin/${targetBranch} advanced (${baseV8Sha.slice(0, 8)} -> ${currentTargetSha.slice(0, 8)}) since preparation; rerun to reprepare against current tip`,
    );
  }
  const tagList = runGit(['tag', '--list', `${targetConfig.major}.*`], { cwd: repoRoot })
    .split('\n')
    .map((t) => t.trim())
    .filter(Boolean);
  const currentFloor = highestVersion([basePkg?.version, ...tagList, ...reservedVersions(resolutions, excludeBranch)]);
  const stagedTriple = parseVersionTriple(stagedPkg?.version);
  const floorTriple = parseVersionTriple(currentFloor);
  if (!stagedTriple || (floorTriple && compareVersionTriples(stagedTriple, floorTriple) <= 0)) {
    throw new Error(
      `Prepared version ${stagedPkg?.version || '(missing)'} is not strictly higher than current ${targetBranch} version/tag floor ${currentFloor || '(none)'}`,
    );
  }
}

const STATE_STATUS_RANK = {
  deferred: 1,
  skipped: 2,
  rejected: 2,
  backported: 3,
  done: 3,
};

function statusRank(status) {
  return STATE_STATUS_RANK[status || 'done'] || 0;
}

function canonicalJsonValue(val) {
  if (Array.isArray(val)) {
    return val.map(canonicalJsonValue);
  }
  if (val && typeof val === 'object') {
    const sorted = {};
    for (const key of Object.keys(val).sort((a, b) => a.localeCompare(b))) {
      if (val[key] !== undefined) {
        sorted[key] = canonicalJsonValue(val[key]);
      }
    }
    return sorted;
  }
  return val;
}

function canonicalEntryJson(entry) {
  if (!entry || typeof entry !== 'object') {
    return 'null';
  }
  return JSON.stringify(canonicalJsonValue(entry));
}

function mergeStateEntry(remoteEntry, incomingEntry, baseEntry = null, hasBase = false) {
  if (!remoteEntry || typeof remoteEntry !== 'object') {
    return incomingEntry;
  }
  if (!incomingEntry || typeof incomingEntry !== 'object') {
    return remoteEntry;
  }
  if (hasBase && canonicalEntryJson(remoteEntry) === canonicalEntryJson(baseEntry)) {
    return incomingEntry;
  }
  const remoteStatus = remoteEntry.status || 'done';
  const incomingStatus = incomingEntry.status || 'done';
  if (incomingStatus === 'deferred' && remoteStatus === 'deferred') {
    const remoteCount = Number(remoteEntry.budgetDeferCount || 0);
    const incomingCount = Number(incomingEntry.budgetDeferCount || 0);
    return {
      ...remoteEntry,
      ...incomingEntry,
      budgetDeferCount: Math.max(remoteCount, incomingCount),
    };
  }
  const remoteRank = statusRank(remoteStatus);
  const incomingRank = statusRank(incomingStatus);
  if (remoteRank !== incomingRank) {
    return remoteRank > incomingRank ? remoteEntry : incomingEntry;
  }
  if (hasBase) {
    return remoteEntry;
  }
  return incomingEntry;
}

export function mergeQueueStates(remoteState, incomingState, options = {}) {
  const allowPublishedHeads = options?.allowPublishedHeads === true;
  const baseEntries =
    incomingState?.baseEntries && typeof incomingState.baseEntries === 'object' ? incomingState.baseEntries : null;
  const mergedPublishedHeads = {};
  if (remoteState?.publishedHeads && typeof remoteState.publishedHeads === 'object') {
    for (const [branch, entry] of Object.entries(remoteState.publishedHeads)) {
      if (entry && typeof entry === 'object') {
        mergedPublishedHeads[branch] = entry;
      }
    }
  }
  if (allowPublishedHeads && incomingState?.publishedHeads && typeof incomingState.publishedHeads === 'object') {
    for (const [branch, entry] of Object.entries(incomingState.publishedHeads)) {
      if (entry === null) {
        delete mergedPublishedHeads[branch];
      } else if (entry && typeof entry === 'object') {
        mergedPublishedHeads[branch] = entry;
      }
    }
  }
  const hasPublishedHeads = Object.keys(mergedPublishedHeads).length > 0;
  if (!remoteState || typeof remoteState !== 'object') {
    const out = {
      lastReviewedMainSha: incomingState?.lastReviewedMainSha || incomingState?.baseLastReviewedMainSha || null,
      updatedAt: incomingState?.updatedAt || null,
      entries: incomingState?.entries ? { ...incomingState.entries } : {},
    };
    if (hasPublishedHeads) {
      out.publishedHeads = mergedPublishedHeads;
    }
    return out;
  }
  const remoteEntries = remoteState.entries && typeof remoteState.entries === 'object' ? remoteState.entries : {};
  const incomingEntries =
    incomingState?.entries && typeof incomingState.entries === 'object' ? incomingState.entries : {};
  const mergedEntries = { ...remoteEntries };
  for (const [sha, incomingEntry] of Object.entries(incomingEntries)) {
    const hasBase = Boolean(baseEntries && Object.hasOwn(baseEntries, sha));
    const baseEntry = hasBase ? baseEntries[sha] : null;
    mergedEntries[sha] = mergeStateEntry(remoteEntries[sha], incomingEntry, baseEntry, hasBase);
  }
  for (const [sha, entry] of Object.entries(mergedEntries)) {
    if (entry?.status !== 'rejected') continue;
    const shaLower = sha.toLowerCase();
    for (const [branch, rec] of Object.entries(mergedPublishedHeads)) {
      if (String(rec?.sourceSha || '').toLowerCase() !== shaLower) continue;
      if (
        allowPublishedHeads &&
        incomingState?.publishedHeads &&
        Object.hasOwn(incomingState.publishedHeads, branch) &&
        incomingState.publishedHeads[branch] !== null
      ) {
        const recAt = rec.updatedAt ? Date.parse(rec.updatedAt) || 0 : 0;
        const entryAt = entry.updatedAt ? Date.parse(entry.updatedAt) || 0 : 0;
        if (recAt > entryAt) {
          delete mergedEntries[sha];
        }
        continue;
      }
      const recAt = rec.updatedAt ? Date.parse(rec.updatedAt) || 0 : 0;
      const entryAt = entry.updatedAt ? Date.parse(entry.updatedAt) || 0 : 0;
      if (!rec.updatedAt || !entry.updatedAt || recAt <= entryAt) {
        delete mergedPublishedHeads[branch];
      }
    }
  }
  const hasMergedPublishedHeads = Object.keys(mergedPublishedHeads).length > 0;
  const hasBaseLastReviewed = Boolean(incomingState && Object.hasOwn(incomingState, 'baseLastReviewedMainSha'));
  let mergedLastReviewed = remoteState.lastReviewedMainSha || null;
  if (incomingState?.lastReviewedMainSha) {
    if (
      !mergedLastReviewed ||
      !hasBaseLastReviewed ||
      mergedLastReviewed === incomingState.baseLastReviewedMainSha
    ) {
      mergedLastReviewed = incomingState.lastReviewedMainSha;
    }
  }
  const out = {
    lastReviewedMainSha: mergedLastReviewed,
    updatedAt: incomingState?.updatedAt || remoteState.updatedAt || null,
    entries: mergedEntries,
  };
  if (hasMergedPublishedHeads) {
    out.publishedHeads = mergedPublishedHeads;
  }
  return out;
}

function isSupersededBudgetEscalation(artifact, incomingState, mergedState) {
  const escalationSha = artifact?.issue?.sha || null;
  if (!escalationSha) {
    return { superseded: false, sha: null, mergedStatus: null };
  }
  const isBudgetDefer =
    artifact.issue?.kind === 'budget-defer-limit' ||
    incomingState?.entries?.[escalationSha]?.status === 'deferred';
  if (!isBudgetDefer) {
    return { superseded: false, sha: escalationSha, mergedStatus: null };
  }
  const mergedEntry = mergedState?.entries?.[escalationSha] || null;
  return {
    superseded: Boolean(mergedEntry && mergedEntry.status !== 'deferred'),
    sha: escalationSha,
    mergedStatus: mergedEntry?.status || null,
  };
}

function readCurrentRemoteQueueState({ repoRoot, stateBranch, targetBranch, stateFile, skipPush }) {
  let existingRemoteState = readJsonFromGitRef(repoRoot, `origin/${stateBranch}`, stateFile, {
    strict: true,
    expectObject: true,
  });
  if (!existingRemoteState && skipPush) {
    existingRemoteState = readJsonFromGitRef(repoRoot, stateBranch, stateFile, { strict: true, expectObject: true });
  }
  if (!existingRemoteState) {
    existingRemoteState = readJsonFromGitRef(repoRoot, `origin/${targetBranch}`, stateFile, {
      strict: true,
      expectObject: true,
    });
  }
  return existingRemoteState;
}

export function publishPreparedBackport(options = {}) {
  // Finish independent publications before surfacing notification failures.
  const failedNotices = [];
  let result;
  try {
    result = publishBackportArtifact(options, failedNotices);
  } catch (error) {
    if (!failedNotices.length) throw error;
    throw new Error(`${error.message || error}. Failed to notify maintainers of missing trailers for ${failedNotices.join(', ')}`, { cause: error });
  }
  if (failedNotices.length) {
    throw new Error('Failed to notify maintainers of missing trailers for ' + failedNotices.join(', '));
  }
  return result;
}

function readPublication(options) {
  const repoRoot = options.repoRoot || REPO_ROOT;
  const artifactDir = path.resolve(options.artifactDir || '');
  if (!options.artifactDir || !fs.existsSync(artifactDir)) {
    throw new Error(`Missing artifact directory: ${options.artifactDir || '(empty)'}`);
  }
  const resultPath = path.join(artifactDir, 'result.json');
  if (!fs.existsSync(resultPath)) {
    throw new Error(`Missing prepared result.json at ${resultPath}`);
  }
  const artifact = JSON.parse(fs.readFileSync(resultPath, 'utf8'));

  const configPath = options.configPath || resolveConfigPath(SCRIPT_DIR);
  const config = loadConfig(configPath);
  const v9Cfg = config.v9Backport;
  if (!v9Cfg) {
    throw new Error('Missing v9Backport configuration in lts-backport.json');
  }
  const targetBranch = artifact.targetBranch || v9Cfg.targetBranch || 'v8';
  if (!isSafeRef(targetBranch) || targetBranch !== (v9Cfg.targetBranch || 'v8')) {
    throw new Error(`Invalid artifact targetBranch: ${targetBranch}`);
  }
  const targetConfig = config.targets?.[targetBranch];
  validateTargetConfig(targetBranch, targetConfig);
  const expectedStateBranch = v9Cfg.stateBranch || `backport/v9-to-${targetBranch}-state`;
  const stateBranch = artifact.stateBranch || expectedStateBranch;
  const stateFile = v9Cfg.stateFile || '.github/v9-backport-state.json';
  const protectedPaths = [...new Set([...PROTECTED_PATHS, stateFile])];
  if (!isSafeRef(stateBranch) || stateBranch !== expectedStateBranch) {
    throw new Error(`Invalid artifact stateBranch: ${stateBranch}`);
  }
  assertCleanTrackedCheckout(repoRoot, { rejectUntracked: true, allowedUntrackedDirs: [artifactDir] });
  return { repoRoot, artifactDir, artifact, v9Cfg, targetBranch, targetConfig, stateBranch, stateFile, protectedPaths };
}

function publicationContext(options) {
  const publication = readPublication(options);
  const { repoRoot } = publication;
  const ghToken = options.ghToken ?? process.env.GH_TOKEN ?? '';
  const repoSlug = options.repoSlug ?? process.env.GITHUB_REPOSITORY ?? '';
  const skipPush = Boolean(options.skipPush);
  const ghEnv = buildGhEnv(ghToken);
  const secretsToRedact = ghToken
    ? [ghToken, Buffer.from(`x-access-token:${ghToken}`, 'utf8').toString('base64')]
    : [];

  const resolutions = new Map(options.openResolutions);
  const findOpenPr =
    options.findOpenPr ||
    ((branch) =>
      !skipPush && ghToken && repoSlug
        ? findOpenManagedBackportPr(repoSlug, branch, ghEnv, secretsToRedact, resolutions, repoRoot)
        : null);
  const findOpenPrs =
    options.findOpenPrs ||
    ((branch, baseSha = '') =>
      !skipPush && ghToken && repoSlug
        ? findOpenManagedBackportPrs(repoSlug, branch, ghEnv, secretsToRedact, resolutions, repoRoot, baseSha)
        : []);
  const createIssue = options.createIssue || createOrUpdateIssue;
  return { ...publication, options, ghToken, repoSlug, skipPush, ghEnv, secretsToRedact,
    resolutions, findOpenPr, findOpenPrs, createIssue };
}

function fetchPublicationRefs({ options, repoRoot, targetBranch, stateBranch, ghToken, secretsToRedact, artifact, v9Cfg }) {
  if (!options.skipRemoteFetch) {
    const runRemote = options.runGitRemote || tryRunGitRemote;
    const refs = [targetBranch];
    if (artifact.pr?.method === 'conflict') {
      const source = v9Cfg.sourceBranch || 'main';
      if (!isSafeRef(source)) throw new Error('Invalid backport source branch');
      refs.push(`+refs/heads/${source}:refs/remotes/origin/${source}`);
    }
    const targetFetchRes = runRemote(['fetch', 'origin', ...refs, '--tags'], {
      cwd: repoRoot,
      ghToken,
      secretsToRedact,
    });
    if (!targetFetchRes.ok) {
      throw new Error(`git fetch failed: ${redactSecrets(formatCommandOutput(targetFetchRes, 800), secretsToRedact)}`);
    }
    fetchRemoteStateBranch({
      repoRoot,
      stateBranch,
      ghToken,
      secretsToRedact,
      runRemote,
    });
  }
}

function updatePublicationQueue(context) {
  const { artifact, repoRoot, stateBranch, targetBranch, stateFile, skipPush } = context;
  const incomingState = artifact.stateDelta || artifact.state;
  const needRemoteQueueState = Boolean(
    (artifact.stateChanged && incomingState) ||
      (artifact.pr && artifact.pr.explicitDispatch !== true) ||
      artifact.closePr,
  );
  const existingRemoteState = needRemoteQueueState
    ? readCurrentRemoteQueueState({ repoRoot, stateBranch, targetBranch, stateFile, skipPush })
    : null;
  let mergedState = null;
  if (artifact.stateChanged && incomingState) {
    mergedState = persistPublicationDelta(context, incomingState, existingRemoteState);
  }
  const escalationCheck = isSupersededBudgetEscalation(artifact, incomingState, mergedState);
  return { incomingState, mergedState, effectiveQueueState: mergedState || existingRemoteState, escalationCheck };
}

function floorTimestampToWholeSecondIso(ms = Date.now()) {
  return new Date(Math.floor(ms / 1000) * 1000).toISOString();
}

function recordPublishedHeadInState({
  repoRoot,
  stateBranch,
  targetBranch,
  stateFile,
  v9Cfg,
  ghToken,
  skipPush,
  secretsToRedact,
  currentState,
  publishedPr,
  sourceSha,
  updatedAt = null,
}) {
  const baseState =
    currentState ||
    readCurrentRemoteQueueState({
      repoRoot,
      stateBranch,
      targetBranch,
      stateFile,
      skipPush,
    }) || {
      lastReviewedMainSha: v9Cfg.startAfter,
      updatedAt: null,
      entries: {},
    };
  const nowIso = new Date().toISOString();
  const recordUpdatedAt = updatedAt || nowIso;
  const mergedState = mergeQueueStates(
    baseState,
    {
      updatedAt: nowIso,
      entries: {},
      publishedHeads: {
        [publishedPr.branch]: {
          headSha: publishedPr.headSha,
          sourceSha,
          prNumber: publishedPr.prNumber ? String(publishedPr.prNumber) : null,
          version: publishedPr.version || null,
          updatedAt: recordUpdatedAt,
        },
      },
    },
    { allowPublishedHeads: true },
  );
  const persistRes = persistStateToStateBranch({
    repoRoot,
    stateBranch,
    targetBranch,
    stateFile,
    state: mergedState,
    ghToken,
    skipPush,
    secretsToRedact,
  });
  if (!persistRes.ok) {
    throw new Error(`Failed to persist publishedHeads to ${stateBranch}: ${persistRes.error}`);
  }
  return mergedState;
}

function persistPublicationDelta(context, incomingState, existingRemoteState, mergeOptions = {}) {
  const { repoRoot, stateBranch, targetBranch, stateFile, skipPush, v9Cfg, ghToken, secretsToRedact } = context;
  const baseRemoteState = existingRemoteState || {
    lastReviewedMainSha:
      incomingState.lastReviewedMainSha || incomingState.baseLastReviewedMainSha || v9Cfg.startAfter,
    updatedAt: incomingState.updatedAt || null,
    entries: {},
  };
  const mergedState = mergeQueueStates(baseRemoteState, incomingState, mergeOptions);
  const persistRes = persistStateToStateBranch({
    repoRoot,
    stateBranch,
    targetBranch,
    stateFile,
    state: mergedState,
    ghToken,
    skipPush,
    secretsToRedact,
  });
  if (!persistRes.ok) {
    throw new Error(`Failed to persist backport queue state to ${stateBranch}: ${persistRes.error}`);
  }
  return mergedState;
}

function publishTrailerNotices(context, failedNotices) {
  const { artifact, createIssue, repoSlug, ghEnv } = context;
  if (artifact.missingTrailers?.length) {
    const history = runGit(['log', '--format=%B', 'origin/' + context.targetBranch], { cwd: context.repoRoot });
    const delivered = extractBackportedShas(history);
    for (const sha of new Set(artifact.missingTrailers)) {
      if (!VALID_SHA_RE.test(sha)) throw new Error('Invalid missing-trailer SHA');
      if (isShaInSet(sha, delivered)) continue;
      const title = 'Verify undelivered v8 resolution ' + sha;
      const body = `The merged resolution for ${sha} lacks a Backported-from trailer. Verify the target tree, remove any outstanding checklist and apply the source fix if missing. Add the source trailer only after confirming delivery. The queue has not acknowledged this commit.`;
      if (!createIssue(repoSlug, title, body, title, ghEnv, false)) failedNotices.push(sha);
    }
  }
}

function publishNotices(context, escalationCheck, failedNotices) {
  const { artifact, skipPush, ghToken, repoSlug, createIssue, ghEnv, secretsToRedact } = context;
  if (escalationCheck.superseded) {
    console.log(
      `Suppressing superseded budget-deferral escalation for ${escalationCheck.sha.slice(0, 8)} (merged state is ${escalationCheck.mergedStatus}).`,
    );
  }

  if (skipPush || !ghToken || !repoSlug) return;
  publishTrailerNotices(context, failedNotices);
  if (artifact.issue && !escalationCheck.superseded) {
    createIssue(
      repoSlug,
      artifact.issue.title,
      redactSecrets(artifact.issue.body, secretsToRedact),
      artifact.issue.searchTitle,
      ghEnv,
      artifact.issue.kind !== 'missing-trailer',
    );
  }
}

function validatePublicationRef(pr, targetBranch) {
  if (!VALID_SHA_RE.test(String(pr.sha || '')) || !VALID_SHA_RE.test(String(pr.baseV8Sha || ''))) {
    throw new Error(`Invalid SHAs in prepared PR artifact: sha=${pr.sha} baseV8Sha=${pr.baseV8Sha}`);
  }
  const expectedBranch = `backport/v9-to-${targetBranch}-${pr.sha.slice(0, 8)}` + (pr.method === 'conflict' ? '-conflict' : '');
  if (!isSafeRef(pr.branchName) || pr.branchName !== expectedBranch) {
    throw new Error(`Invalid branchName in prepared PR artifact: ${pr.branchName}`);
  }
  if (!['cherry-pick', 'codex', 'conflict'].includes(pr.method)) {
    throw new Error(`Invalid method in prepared PR artifact: ${pr.method}`);
  }
  const explicitDispatch = pr.explicitDispatch === true;
  const refreshExistingPr = pr.refreshExistingPr === true;
  const recoverPublishedHead = pr.recoverPublishedHeadOnly === true;
  if (refreshExistingPr && recoverPublishedHead) {
    throw new Error(`Prepared PR artifact for ${pr.branchName} cannot set both refreshExistingPr and recoverPublishedHeadOnly`);
  }
  const refreshPrNumber = typeof pr.refreshPrNumber === 'string' ? pr.refreshPrNumber.trim() : '';
  if (refreshPrNumber && !/^\d+$/.test(refreshPrNumber)) {
    throw new Error(`Invalid refreshPrNumber in prepared PR artifact: ${pr.refreshPrNumber}`);
  }
  const expectedRemoteHeadSha =
    typeof pr.expectedRemoteHeadSha === 'string' ? pr.expectedRemoteHeadSha.trim() : '';
  if (expectedRemoteHeadSha !== '' && !VALID_SHA_RE.test(expectedRemoteHeadSha)) {
    throw new Error(`Invalid expectedRemoteHeadSha in prepared PR artifact: ${pr.expectedRemoteHeadSha}`);
  }
  if (!explicitDispatch && !refreshExistingPr && !recoverPublishedHead && expectedRemoteHeadSha !== '') {
    throw new Error(
      `Scheduled artifact for ${pr.branchName} cannot carry non-empty expectedRemoteHeadSha (${expectedRemoteHeadSha.slice(0, 8)}); dispatch explicitly with COMMIT_SHA to update an existing branch`,
    );
  }
  return { expectedBranch, explicitDispatch, refreshExistingPr, recoverPublishedHead, refreshPrNumber, expectedRemoteHeadSha };
}

function hasResolutionHistory(context, ref) {
  const { options, v9Cfg, artifact: { pr }, skipPush, repoSlug, targetBranch, ghEnv, secretsToRedact } = context;
  const { expectedBranch, explicitDispatch, refreshExistingPr } = ref;
  const resolutionBranch = pr.method === 'conflict' ? expectedBranch : expectedBranch + '-conflict';
  if (pr.method === 'conflict' || (!explicitDispatch && (options.conflictDrafts ?? v9Cfg.conflictDrafts))) {
    let priorStatus = 'none';
    if (options.lookupPrState) {
      priorStatus = options.lookupPrState(resolutionBranch).status;
    } else if (!skipPush) {
      priorStatus = lookupBackportPrState(repoSlug, targetBranch, resolutionBranch, ghEnv, secretsToRedact).status;
    }
    if (priorStatus !== 'none' && !((explicitDispatch || refreshExistingPr) && priorStatus === 'closed-unmerged')) {
      return true;
    }
  }
  return false;
}

function publicationBlocker(context, ref, queue) {
  const { artifact: { pr }, options, v9Cfg, targetBranch, findOpenPr, findOpenPrs, resolutions, repoRoot } = context;
  const { explicitDispatch, refreshExistingPr, refreshPrNumber } = ref;
  const currentTargetSha = runGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).trim();
  const parsedMaxOpenPrs = Number(options.maxOpenPrs ?? v9Cfg.maxOpenPrs ?? 1);
  const maxOpenPrs = Number.isFinite(parsedMaxOpenPrs) && parsedMaxOpenPrs >= 1 ? Math.floor(parsedMaxOpenPrs) : 1;
  const useLegacySingleOpenPr = Boolean(options.findOpenPr) && !options.findOpenPrs;
  if (useLegacySingleOpenPr) {
    const openPr = findOpenPr(targetBranch);
    if (resolutions.has(`backport/v9-to-${targetBranch}-${pr.sha.slice(0, 8)}-conflict`)) {
      return { status: 'pr-exists', createdPrs: [] };
    }
    if (openPr && (!explicitDispatch || openPr.headRefName !== pr.branchName)) {
      console.log(
        `Open v9-backport PR #${openPr.number || '?'} (${openPr.headRefName}) already exists; skipping ${explicitDispatch ? 'conflicting' : 'scheduled'} publish.`,
      );
      return { status: 'open-pr-exists', prNumber: String(openPr.number || ''), createdPrs: [] };
    }
  } else {
    const openManagedPrs = findOpenPrs(targetBranch, currentTargetSha);
    if (resolutions.has(`backport/v9-to-${targetBranch}-${pr.sha.slice(0, 8)}-conflict`)) {
      return { status: 'pr-exists', createdPrs: [] };
    }
    if (refreshExistingPr || ref.recoverPublishedHead) {
      const sameBranchPr =
        openManagedPrs.find(
          (p) => p.headRefName === pr.branchName && (!refreshPrNumber || String(p.number) === refreshPrNumber),
        ) || null;
      if (!sameBranchPr) {
        return { status: 'pr-closed', createdPrs: [] };
      }
      if (!explicitDispatch && isPrClosedOrReopenedForPublish(context, sameBranchPr)) {
        console.log(
          `Open v9-backport PR #${sameBranchPr.number || '?'} (${pr.branchName}) was closed/reopened or history is unavailable; skipping automatic ${ref.recoverPublishedHead ? 'publishedHeads recovery' : 'refresh'}.`,
        );
        return { status: 'open-pr-exists', prNumber: String(sameBranchPr.number || ''), createdPrs: [] };
      }
      ref.matchedRefreshPr = sameBranchPr;
    } else {
      const sameBranchPr = openManagedPrs.find((p) => p.headRefName === pr.branchName) || null;
      if (sameBranchPr && !explicitDispatch) {
        if (
          pr.method !== 'conflict' &&
          sameBranchPr.headRefOid &&
          !hasBoundPublishedHead(queue?.effectiveQueueState?.publishedHeads, pr.branchName, sameBranchPr.headRefOid, sameBranchPr.number)
        ) {
          if (!isPrClosedOrReopenedForPublish(context, sameBranchPr)) {
            ref.recoverPublishedHead = true;
            ref.matchedRefreshPr = sameBranchPr;
            ref.refreshPrNumber = String(sameBranchPr.number || '');
          } else {
            console.log(
              `Open v9-backport PR #${sameBranchPr.number || '?'} (${pr.branchName}) was reopened or reopen history is unavailable; skipping publishedHeads recovery.`,
            );
            return { status: 'open-pr-exists', prNumber: String(sameBranchPr.number || ''), createdPrs: [] };
          }
        } else {
          console.log(
            `Open v9-backport PR #${sameBranchPr.number || '?'} (${pr.branchName}) already exists; skipping duplicate publish.`,
          );
          return { status: 'open-pr-exists', prNumber: String(sameBranchPr.number || ''), createdPrs: [] };
        }
      }
      if (!sameBranchPr && openManagedPrs.length >= maxOpenPrs) {
        console.log(
          `Reached maxOpenPrs (${openManagedPrs.length}/${maxOpenPrs}) targeting ${targetBranch}; skipping publish of ${pr.branchName}.`,
        );
        return { status: 'open-pr-exists', prNumber: String(openManagedPrs[0]?.number || ''), createdPrs: [] };
      }
    }
  }
  const maybeExactReplay = Boolean(
    refreshExistingPr &&
      ref.matchedRefreshPr?.headRefOid &&
      ref.expectedRemoteHeadSha &&
      ref.matchedRefreshPr.headRefOid !== ref.expectedRemoteHeadSha,
  );
  if (!maybeExactReplay && pr.baseV8Sha !== currentTargetSha) {
    throw new Error(
      `Target branch origin/${targetBranch} advanced (${pr.baseV8Sha.slice(0, 8)} -> ${currentTargetSha.slice(0, 8)}) since preparation; rerun to reprepare against current tip`,
    );
  }
  return hasResolutionHistory(context, ref) ? { status: 'pr-exists', createdPrs: [] } : null;
}

function stageChecklist(repoRoot, checklist, git = runGit) {
  const marker = 'BACKPORT_CONFLICT.md';
  const file = path.join(repoRoot, marker);
  const tracked = git(['ls-files', '--stage', '--', marker], { cwd: repoRoot }).trim();
  if (tracked && !/^100(?:644|755) [a-f0-9]+ 0\tBACKPORT_CONFLICT\.md$/.test(tracked)) {
    throw new Error('Tracked BACKPORT_CONFLICT.md must be a regular file');
  }
  if (tracked) git(['rm', '--', marker], { cwd: repoRoot });
  let created = false;
  try {
    fs.writeFileSync(file, checklist + '\n', { flag: 'wx' });
    created = true;
    git(['add', '-f', '--', marker], { cwd: repoRoot });
  } catch (error) {
    if (created) fs.rmSync(file, { force: true });
    if (tracked) runGit(['restore', '--source=HEAD', '--staged', '--worktree', '--', marker], { cwd: repoRoot });
    throw error;
  }
}

function resolutionChecklist(repoSlug, targetBranch, sha) {
  const title = `${conflictPrefix}${sha.slice(0, 8)} onto ${targetBranch}`;
  const checklist = [
    '## What', `Resolve the [source commit](https://github.com/${repoSlug}/commit/${sha}) on ${targetBranch}.`,
    '## Why', 'Automatic application or verification failed. Inspect the prepare job log.',
    '## How', `Update this branch from ${targetBranch}. Run \`git rm BACKPORT_CONFLICT.md\` and commit the removal, then \`git cherry-pick --no-commit ${sha}\`. Resolve conflicts, preserve LTS pins and APIs, assign a fresh v8 package version and matching native versions before verification and merge. Rebase onto the latest target and recheck the version against tags and all open backports immediately before merge. Then add the full source SHA as a standalone \`Backported-from\` trailer to the final merge commit after applying the fix.`,
    '## Testing', 'Run bun run fmt and bun run verify before requesting review.',
    '## Not Tested', 'This automated draft contains only this checklist. No source changes have been applied.',
  ].join('\n\n');
  return { title, checklist };
}

function publishResolutionDraft(context, ref) {
  const { artifact, targetBranch, v9Cfg, repoRoot, repoSlug, ghToken, ghEnv, secretsToRedact, skipPush, protectedPaths } = context;
  const { expectedBranch, expectedRemoteHeadSha } = ref;
  const pr = artifact.pr;
  const currentTargetSha = pr.baseV8Sha;
  if (expectedRemoteHeadSha || artifact.patchFile || !/^[a-f0-9]{40}$/.test(pr.sha)) {
    throw new Error('Resolution drafts must be new branches with no supplied patch');
  }
  runGit(['merge-base', '--is-ancestor', pr.sha, `origin/${v9Cfg.sourceBranch || 'main'}`], { cwd: repoRoot });
  const paths = (Array.isArray(pr.conflicts) ? pr.conflicts : [])
    .filter((file) => typeof file === 'string' && /^[a-zA-Z0-9_./-]{1,250}$/.test(file))
    .slice(0, 40);
  const { title, checklist } = resolutionChecklist(repoSlug, targetBranch, pr.sha);
  // Only PR prose depends on the current conflicts. The committed marker stays reproducible across target advances.
  const body = paths.length ? checklist + '\n\nConflicting files: ' + paths.join(', ') : checklist;
  const remote = observeRemoteBranchHead({ repoRoot, branchName: expectedBranch, ghToken, secretsToRedact });
  if (!remote.ok) throw new Error(remote.error);
  if (remote.headSha) {
    // A previous push may have succeeded before PR creation failed. Never push over it.
    runGitRemote(['fetch', 'origin', 'refs/heads/' + expectedBranch], { cwd: repoRoot, ghToken, secretsToRedact });
    verifyChecklist(repoRoot, remote.headSha, currentTargetSha, title, checklist);
    return skipPush ? { branch: expectedBranch, sha: pr.sha, method: 'conflict', dryRun: true } :
      openBackportPr({ repoRoot, branchName: expectedBranch, targetBranch, sha: pr.sha, method: 'conflict', draftHead: remote.headSha,
        ghToken, repoSlug, ghEnv, secretsToRedact, prTitle: title, prBody: body });
  } else {
    runGit(['checkout', '--no-overwrite-ignore', '-B', expectedBranch, currentTargetSha], { cwd: repoRoot });
    stageChecklist(repoRoot, checklist);
    return commitPushAndOpenPr({
      repoRoot, baseRef: currentTargetSha, targetBranch, branchName: expectedBranch, sha: pr.sha,
      method: 'conflict', commitMsg: title, prTitle: title, prBody: body, protectedPaths,
      stageAll: false, skipPush, ghToken, repoSlug, ghEnv, secretsToRedact, expectedRemoteHeadSha: '',
    });
  }
}

export function doesRemoteHeadMatchStagedCommit({
  repoRoot,
  remoteHead,
  baseV8Sha,
  stagedTreeSha,
  commitMsg,
  branchName,
  skipRemoteFetch,
  ghToken,
  secretsToRedact,
}) {
  let hasCommit = tryRunGit(['cat-file', '-e', `${remoteHead}^{commit}`], { cwd: repoRoot }).ok;
  if (!hasCommit && !skipRemoteFetch) {
    tryRunGitRemote(['fetch', 'origin', `refs/heads/${branchName}`], { cwd: repoRoot, ghToken, secretsToRedact });
    hasCommit = tryRunGit(['cat-file', '-e', `${remoteHead}^{commit}`], { cwd: repoRoot }).ok;
  }
  if (!hasCommit) {
    return false;
  }
  const parentsParts = runGit(['rev-list', '--parents', '-n', '1', remoteHead], { cwd: repoRoot })
    .trim()
    .split(/\s+/)
    .filter(Boolean);
  const remoteTree = runGit(['rev-parse', `${remoteHead}^{tree}`], { cwd: repoRoot }).trim();
  const rawCommitObj = runGit(['cat-file', 'commit', remoteHead], { cwd: repoRoot, encoding: null });
  const headerSepIdx = rawCommitObj.indexOf(Buffer.from('\n\n'));
  if (headerSepIdx === -1) {
    return false;
  }
  const remoteRawMsg = rawCommitObj.subarray(headerSepIdx + 2);
  const expectedRawMsg = runGit(['stripspace'], {
    cwd: repoRoot,
    input: Buffer.from(String(commitMsg || ''), 'utf8'),
    encoding: null,
  });
  return (
    parentsParts.length === 2 &&
    parentsParts[1] === baseV8Sha &&
    remoteTree === stagedTreeSha &&
    remoteRawMsg.equals(expectedRawMsg)
  );
}

function publishValidatedPatch(context, ref) {
  const { artifact, artifactDir, repoRoot, targetBranch, targetConfig, resolutions, protectedPaths,
    skipPush, ghToken, repoSlug, ghEnv, secretsToRedact, options } = context;
  const { expectedRemoteHeadSha } = ref;
  const pr = artifact.pr;
  const patchFileName = artifact.patchFile || 'candidate.patch';
  if (patchFileName.includes('/') || patchFileName.includes('\\') || patchFileName.includes('..')) {
    throw new Error(`Unsafe patchFile name: ${patchFileName}`);
  }
  const patchPath = path.join(artifactDir, patchFileName);
  if (!fs.existsSync(patchPath)) {
    throw new Error(`Missing prepared patch file at ${patchPath}`);
  }

  runGit(['checkout', '--no-overwrite-ignore', '-B', pr.branchName, pr.baseV8Sha], { cwd: repoRoot });
  let allowRootLockfile = false;
  let alreadyPublishedExact = false;
  try {
    runGit(['apply', '--index', '--binary', patchPath], { cwd: repoRoot });

    if (
      (ref.refreshExistingPr || ref.recoverPublishedHead) &&
      ref.matchedRefreshPr?.headRefOid
    ) {
      const remoteHead = ref.matchedRefreshPr.headRefOid;
      const shouldCheckExactMatch =
        ref.recoverPublishedHead ||
        (ref.expectedRemoteHeadSha && remoteHead !== ref.expectedRemoteHeadSha) ||
        remoteHead === ref.expectedRemoteHeadSha;
      if (shouldCheckExactMatch) {
        const stagedTreeSha = runGit(['write-tree'], { cwd: repoRoot }).trim();
        alreadyPublishedExact = doesRemoteHeadMatchStagedCommit({
          repoRoot,
          remoteHead,
          baseV8Sha: pr.baseV8Sha,
          stagedTreeSha,
          commitMsg: pr.commitMsg,
          branchName: pr.branchName,
          skipPush,
          skipRemoteFetch: options.skipRemoteFetch,
          ghToken,
          secretsToRedact,
        });
        if (!alreadyPublishedExact && ref.recoverPublishedHead) {
          throw new Error(
            `Refusing to recover publishedHeads for PR #${ref.matchedRefreshPr.number || '?'} (${pr.branchName}): remote head ${remoteHead.slice(0, 8)} does not match regenerated commit.`,
          );
        }
        if (
          !alreadyPublishedExact &&
          ref.expectedRemoteHeadSha &&
          remoteHead !== ref.expectedRemoteHeadSha
        ) {
          throw new Error(
            `Open PR #${ref.matchedRefreshPr.number || '?'} (${pr.branchName}) advanced (${ref.expectedRemoteHeadSha.slice(0, 8)} -> ${remoteHead.slice(0, 8)}) since preparation; rerun to reprepare.`,
          );
        }
      }
    }

    if (!alreadyPublishedExact) {
      const basePkg = readJsonFromGitRef(repoRoot, pr.baseV8Sha, 'package.json');
      const stagedPkgText = runGit(['show', ':package.json'], { cwd: repoRoot });
      const stagedPkg = JSON.parse(stagedPkgText);
      assertPreparedTargetFresh({
        repoRoot,
        targetBranch,
        targetConfig,
        baseV8Sha: pr.baseV8Sha,
        basePkg,
        stagedPkg,
        resolutions,
        excludeBranch: pr.refreshExistingPr === true || pr.explicitDispatch === true ? pr.branchName : null,
      });
      allowRootLockfile = packageDepsSnapshot(basePkg) !== packageDepsSnapshot(stagedPkg);
    }
  } catch (err) {
    rollbackStagedPublish(repoRoot, pr.baseV8Sha, err);
  }

  if (alreadyPublishedExact) {
    const resetRes = tryRunGit(['reset', '--hard', pr.baseV8Sha], { cwd: repoRoot });
    if (!resetRes.ok) {
      throw new Error(
        `Exact replay for ${pr.branchName} could not reset checkout to ${pr.baseV8Sha.slice(0, 8)}: ${formatCommandOutput(resetRes, 500)}`,
      );
    }
    if (skipPush) {
      console.log(`[dry-run] Reconciled exact replay on ${pr.branchName} (${pr.method}, ${pr.versionInfo?.toVersion})`);
      return {
        branch: pr.branchName,
        sha: pr.sha,
        method: pr.method,
        version: pr.versionInfo?.toVersion || null,
        headSha: ref.matchedRefreshPr.headRefOid,
        dryRun: true,
      };
    }
    return openBackportPr({
      repoRoot,
      branchName: pr.branchName,
      targetBranch,
      sha: pr.sha,
      method: pr.method,
      versionInfo: pr.versionInfo,
      ghToken,
      repoSlug,
      ghEnv,
      secretsToRedact,
      prTitle: pr.prTitle,
      prBody: pr.prBody,
      draftHead: null,
      requireExistingPr: true,
      expectedPrNumber: ref.refreshPrNumber || String(ref.matchedRefreshPr?.number || ''),
      expectedHeadOid: ref.matchedRefreshPr.headRefOid,
      publishedHeadSha: ref.matchedRefreshPr.headRefOid,
    });
  }

  return commitPushAndOpenPr({
    repoRoot,
    baseRef: pr.baseV8Sha,
    targetBranch,
    branchName: pr.branchName,
    sha: pr.sha,
    method: pr.method,
    versionInfo: pr.versionInfo,
    commitMsg: pr.commitMsg,
    prTitle: pr.prTitle,
    prBody: pr.prBody,
    protectedPaths,
    allowRootLockfile,
    stageAll: false,
    dryRun: false,
    skipPush,
    ghToken,
    repoSlug,
    ghEnv,
    secretsToRedact,
    expectedRemoteHeadSha,
    requireExistingPr: Boolean(ref.refreshExistingPr),
    expectedPrNumber: ref.refreshExistingPr ? ref.refreshPrNumber || String(ref.matchedRefreshPr?.number || '') : '',
  });
}

function publicationResult(artifact, queue, publishedPr) {
  const { incomingState, mergedState, escalationCheck } = queue;
  const affectedShas = Object.keys(incomingState?.entries || {});
  const survivedEntries = affectedShas.map((sha) => mergedState?.entries?.[sha]).filter(Boolean);
  const survivedDeferredCount = survivedEntries.filter((entry) => entry.status === 'deferred').length;
  const isDeferredOnlyState =
    !publishedPr &&
    artifact.stateChanged &&
    !escalationCheck.superseded &&
    survivedDeferredCount > 0 &&
    survivedDeferredCount === survivedEntries.length;

  let publishStatus = 'nothing-new';
  if (publishedPr) {
    publishStatus = 'created-pr';
  } else if (isDeferredOnlyState) {
    publishStatus = 'recorded-deferred';
  } else if (artifact.stateChanged) {
    publishStatus = 'recorded-skips';
  }

  return {
    status: publishStatus,
    createdPrs: publishedPr ? [publishedPr] : [],
  };
}

function validateClosePrArtifact(closePr, targetBranch) {
  if (!VALID_SHA_RE.test(String(closePr.sha || '')) || !VALID_SHA_RE.test(String(closePr.baseV8Sha || ''))) {
    throw new Error(`Invalid SHAs in closePr artifact: sha=${closePr.sha} baseV8Sha=${closePr.baseV8Sha}`);
  }
  const expectedBranch = `backport/v9-to-${targetBranch}-${closePr.sha.slice(0, 8)}`;
  if (!isSafeRef(closePr.branchName) || closePr.branchName !== expectedBranch) {
    throw new Error(`Invalid branchName in closePr artifact: ${closePr.branchName}`);
  }
  const prNumber = String(closePr.prNumber || '').trim();
  if (!/^\d+$/.test(prNumber)) {
    throw new Error(`Invalid prNumber in closePr artifact: ${closePr.prNumber}`);
  }
  const expectedRemoteHeadSha = String(closePr.expectedRemoteHeadSha || '').trim();
  if (!VALID_SHA_RE.test(expectedRemoteHeadSha)) {
    throw new Error(`Invalid expectedRemoteHeadSha in closePr artifact: ${closePr.expectedRemoteHeadSha}`);
  }
  const recordStatus = closePr.recordStatus ?? 'skipped';
  if (!['skipped', 'backported'].includes(recordStatus)) {
    throw new Error(`Invalid recordStatus in closePr artifact: ${recordStatus}`);
  }
  const recordMethod = closePr.recordMethod ?? 'skip';
  if (!['skip', 'git'].includes(recordMethod)) {
    throw new Error(`Invalid recordMethod in closePr artifact: ${recordMethod}`);
  }
  return {
    ...closePr,
    prNumber,
    expectedRemoteHeadSha,
    recordStatus,
    recordMethod,
    wasAlreadyRecorded: closePr.wasAlreadyRecorded === true,
  };
}

function publishClosePrArtifact(context, queue) {
  const { artifact, options, repoRoot, repoSlug, targetBranch, ghToken, ghEnv, secretsToRedact, skipPush, findOpenPrs, resolutions, v9Cfg } = context;
  const closePr = validateClosePrArtifact(artifact.closePr, targetBranch);
  const existingStatus = queue.effectiveQueueState?.entries?.[closePr.sha]?.status;
  if (!closePr.wasAlreadyRecorded && ['skipped', 'rejected', 'backported'].includes(existingStatus)) {
    console.log(`Skipping obsolete PR close for ${closePr.sha.slice(0, 8)} (queue already records ${existingStatus}).`);
    return { status: 'already-recorded', createdPrs: [] };
  }
  const currentTargetSha = runGit(['rev-parse', `origin/${targetBranch}`], { cwd: repoRoot }).trim();
  if (closePr.baseV8Sha !== currentTargetSha) {
    throw new Error(
      `Target branch origin/${targetBranch} advanced (${closePr.baseV8Sha.slice(0, 8)} -> ${currentTargetSha.slice(0, 8)}) since preparation; rerun to reprepare before closing PR #${closePr.prNumber}`,
    );
  }
  if (!skipPush || options.findOpenPrs) {
    const openManagedPrs = findOpenPrs(targetBranch, currentTargetSha);
    const openMatch = openManagedPrs.find(
      (p) => p.headRefName === closePr.branchName && String(p.number) === closePr.prNumber,
    );
    if (openMatch && openMatch.headRefOid !== closePr.expectedRemoteHeadSha) {
      throw new Error(
        `Refusing to close PR #${closePr.prNumber} (${closePr.branchName}): head advanced (${closePr.expectedRemoteHeadSha.slice(0, 8)} -> ${String(openMatch.headRefOid || '').slice(0, 8)})`,
      );
    }
  }
  const conflictBranch = `${closePr.branchName}-conflict`;
  let conflictDraftOpen = resolutions.has(conflictBranch);
  if (!conflictDraftOpen && (options.conflictDrafts ?? v9Cfg.conflictDrafts)) {
    if (options.lookupPrState) {
      conflictDraftOpen = options.lookupPrState(conflictBranch).status === 'open';
    } else if (!skipPush && ghToken && repoSlug) {
      conflictDraftOpen =
        lookupBackportPrState(repoSlug, targetBranch, conflictBranch, ghEnv, secretsToRedact).status === 'open';
    }
  }
  if (conflictDraftOpen) {
    console.log(
      `Skipping obsolete PR close for ${closePr.sha.slice(0, 8)} because open resolution draft ${conflictBranch} owns it.`,
    );
    return { status: 'pr-exists', createdPrs: [] };
  }
  const closeFn = options.closePr || closeObsoleteBackportPr;
  const closedPr = closeFn({
    repoRoot,
    repoSlug,
    targetBranch,
    closePr,
    ghToken,
    ghEnv,
    secretsToRedact,
    skipPush,
  });
  const baseState = queue.effectiveQueueState;
  const skipDelta = {
    baseLastReviewedMainSha: baseState?.lastReviewedMainSha || context.v9Cfg.startAfter,
    lastReviewedMainSha: null,
    updatedAt: new Date().toISOString(),
    baseEntries: { [closePr.sha]: baseState?.entries?.[closePr.sha] ?? null },
    entries: {
      [closePr.sha]: {
        status: closePr.recordStatus,
        method: closePr.recordMethod,
        reason: closePr.reason || 'no-effective-changes',
        subject: closePr.subject || '',
        updatedAt: new Date().toISOString(),
      },
    },
    publishedHeads: { [closePr.branchName]: null },
  };
  persistPublicationDelta(context, skipDelta, baseState, { allowPublishedHeads: true });
  return { status: 'closed-pr', closedPr, createdPrs: [] };
}

function publishBackportArtifact(options, failedNotices) {
  const context = publicationContext(options);
  const { artifact, targetBranch, secretsToRedact } = context;
  fetchPublicationRefs(context);
  const queue = updatePublicationQueue(context);
  publishNotices(context, queue.escalationCheck, failedNotices);
  const { pr, closePr } = artifact;
  if (pr && closePr) {
    throw new Error('Prepared artifact cannot specify both pr and closePr');
  }
  if (artifact.fatalError && !queue.escalationCheck.superseded) {
    const prefix = pr || closePr ? 'Refusing to publish PR artifact with publish-blocking fatalError: ' : '';
    throw new Error(prefix + redactSecrets(artifact.fatalError, secretsToRedact));
  }
  if (closePr) return publishClosePrArtifact(context, queue);
  if (!pr) return publicationResult(artifact, queue, null);
  const ref = validatePublicationRef(pr, targetBranch);
  const status = queue.effectiveQueueState?.entries?.[pr.sha]?.status;
  if (!ref.explicitDispatch && ['skipped', 'rejected', 'backported'].includes(status)) {
    console.log(`Skipping scheduled publish for ${pr.sha.slice(0, 8)} (queue already records ${status}).`);
    return publicationResult(artifact, queue, null);
  }
  const blocker = publicationBlocker(context, ref, queue);
  if (blocker) return blocker;
  const scheduledRecordAt = ref.explicitDispatch ? null : floorTimestampToWholeSecondIso();
  const publishedPr = pr.method === 'conflict'
    ? publishResolutionDraft(context, ref)
    : publishValidatedPatch(context, ref);
  if (pr.method !== 'conflict' && publishedPr?.headSha && !publishedPr.dryRun) {
    let skipPublishedRecord = false;
    if (!ref.explicitDispatch) {
      const prForLifecycleCheck = {
        ...(ref.matchedRefreshPr || {}),
        number: publishedPr.prNumber || ref.matchedRefreshPr?.number || ref.refreshPrNumber || '',
        headRefName: publishedPr.branch,
      };
      if (isPrClosedOrReopenedForPublish(context, prForLifecycleCheck)) {
        skipPublishedRecord = true;
        console.log(
          `Skipping publishedHeads write for PR #${prForLifecycleCheck.number || '?'} (${publishedPr.branch}) because it was closed/reopened during publication or history could not be verified.`,
        );
      }
    }
    if (!skipPublishedRecord) {
      recordPublishedHeadInState({
        repoRoot: context.repoRoot,
        stateBranch: context.stateBranch,
        targetBranch: context.targetBranch,
        stateFile: context.stateFile,
        v9Cfg: context.v9Cfg,
        ghToken: context.ghToken,
        skipPush: context.skipPush,
        secretsToRedact: context.secretsToRedact,
        currentState: queue.mergedState || queue.effectiveQueueState,
        publishedPr,
        sourceSha: pr.sha,
        updatedAt: scheduledRecordAt,
      });
    }
  }
  return publicationResult(artifact, queue, publishedPr);
}

function createFixtureRepo(rootDir) {
  const remoteDir = path.join(rootDir, 'remote.git');
  const workDir = path.join(rootDir, 'work');
  runGit(['init', '--bare', remoteDir]);
  runGit(['clone', remoteDir, workDir]);
  runGit(['config', 'core.autocrlf', 'false'], { cwd: workDir });
  runGit(['config', 'user.name', 'Test User'], { cwd: workDir });
  runGit(['config', 'user.email', 'test@example.invalid'], { cwd: workDir });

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
  write('.gitignore', 'node_modules/\n');
  write('.github/workflows/test.yml', 'name: test-v8\n');
  runGit(['add', '-A'], { cwd: workDir });
  runGit(['commit', '-m', 'chore: base v8'], { cwd: workDir });
  const mainUntilSha = runGit(['rev-parse', 'HEAD'], { cwd: workDir }).trim();
  runGit(['branch', '-M', 'main'], { cwd: workDir });

  // Create v8 branch at 8.54.3
  runGit(['checkout', '-b', 'v8'], { cwd: workDir });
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
  runGit(['add', '-A'], { cwd: workDir });
  runGit(['commit', '-m', 'chore(release): 8.54.3'], { cwd: workDir });
  runGit(['tag', '8.54.3'], { cwd: workDir });
  runGit(['push', 'origin', 'v8', '--tags'], { cwd: workDir });

  // Move main to v9 (startAfter)
  runGit(['checkout', 'main'], { cwd: workDir });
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
  runGit(['add', '-A'], { cwd: workDir });
  runGit(['commit', '-m', 'ci: move main to Capacitor 9'], { cwd: workDir });
  const startAfterSha = runGit(['rev-parse', 'HEAD'], { cwd: workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: workDir });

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

function assertOrdinaryExitCleansDetachedHelper(tmpRoot) {
  const bgPidFile = path.join(tmpRoot, 'ordinary-exit-bg.pid');
  const bgCode = [
    'const fs = require("node:fs");',
    'const tmpFile = process.argv[1] + ".tmp";',
    'fs.writeFileSync(tmpFile, String(process.pid));',
    'fs.renameSync(tmpFile, process.argv[1]);',
    'setTimeout(() => process.exit(0), 500);',
  ].join(' ');
  const bgLauncher = [
    'const fs = require("node:fs");',
    'const { spawn } = require("node:child_process");',
    'const child = spawn(process.execPath, ["-e", process.argv[1], process.argv[2]], { stdio: "ignore" });',
    'child.unref();',
    'const deadline = Date.now() + 500;',
    'while (!fs.existsSync(process.argv[2]) && Date.now() < deadline) {}',
    'process.stdout.write("launcher-done");',
  ].join(' ');
  const res = tryRun(process.execPath, ['-e', bgLauncher, bgCode, bgPidFile], { timeout: 5000 });
  assert.equal(res.ok, true);
  assert.equal(res.stdout, 'launcher-done');
  assert.equal(res.cleanupConfirmed, true);
  assert.equal(fs.existsSync(bgPidFile), true, 'Detached-stdio helper must record PID before launcher exits');
  const bgPid = Number(fs.readFileSync(bgPidFile, 'utf8').trim());
  assert.ok(Number.isInteger(bgPid) && bgPid > 0, 'Background helper PID must be recorded');
  assert.equal(
    isProcessTerminated(bgPid),
    true,
    'Ordinary-exit supervisor must kill leftover group processes before returning',
  );
}

function assertDetachedGrandchildCleanup(tmpRoot) {
  // Deterministic two-scan settle verification (first clean scan must NOT confirm before a second identical clean scan)
  let settle = { consecutiveCleanScans: 0, lastState: null, lastZombieIds: null };
  settle = advanceCleanupConfirmation(settle, { state: 'gone', zombieIds: '' });
  assert.equal(settle.confirmed, false, 'First clean scan must not confirm cleanup');
  assert.equal(settle.consecutiveCleanScans, 1);
  // Changing clean state (gone -> zombies-only) resets confirmation count
  settle = advanceCleanupConfirmation(settle, { state: 'zombies-only', zombieIds: '' });
  assert.equal(settle.confirmed, false);
  assert.equal(settle.consecutiveCleanScans, 1);
  // Late fork detected on confirming scan resets confirmation counter
  settle = advanceCleanupConfirmation(settle, { state: 'alive', zombieIds: '' });
  assert.equal(settle.confirmed, false);
  assert.equal(settle.consecutiveCleanScans, 0);
  // Changing zombie set resets consecutive count; matching second scan confirms
  settle = advanceCleanupConfirmation(settle, { state: 'zombies-only', zombieIds: '101' });
  assert.equal(settle.confirmed, false);
  settle = advanceCleanupConfirmation(settle, { state: 'zombies-only', zombieIds: '101,102' });
  assert.equal(settle.confirmed, false);
  assert.equal(settle.consecutiveCleanScans, 1);
  settle = advanceCleanupConfirmation(settle, { state: 'zombies-only', zombieIds: '101,102' });
  assert.equal(settle.confirmed, true);

  // parseSupervisorResult and runWithProcessGroupTimeout must fail closed on Linux when PR_SET_CHILD_SUBREAPER could not be enabled
  const fakePayload = (subreaperActive) => ({
    status: 0,
    signal: null,
    error: null,
    stdout: JSON.stringify({
      status: 0,
      signal: null,
      error: null,
      stdoutB64: '',
      stderrB64: '',
      cleanupConfirmed: true,
      subreaperActive,
    }),
    stderr: '',
  });
  const blockedSubreaper = parseSupervisorResult(fakePayload(false), false, { requireLinuxSubreaper: true });
  assert.equal(blockedSubreaper.ok, false);
  assert.equal(blockedSubreaper.cleanupConfirmed, false);
  assert.match(blockedSubreaper.error, /Linux PR_SET_CHILD_SUBREAPER could not be enabled/);
  const activeSubreaper = parseSupervisorResult(fakePayload(true), false, { requireLinuxSubreaper: true });
  assert.equal(activeSubreaper.ok, true);
  assert.equal(activeSubreaper.cleanupConfirmed, true);

  const blockedBootstrap = parseSupervisorResult(
    {
      status: 126,
      signal: null,
      error: null,
      stdout: '',
      stderr: 'Error: prctl(PR_SET_CHILD_SUBREAPER) failed in supervisor bootstrap\n',
    },
    false,
    { requireLinuxSubreaper: true },
  );
  assert.equal(blockedBootstrap.ok, false);
  assert.equal(blockedBootstrap.cleanupConfirmed, false);
  assert.equal(blockedBootstrap.subreaperActive, false);

  const sentinelPath = path.join(tmpRoot, 'subreaper-must-not-run.txt');
  const linuxBlockedRun = runWithProcessGroupTimeout(
    process.execPath,
    ['-e', 'require("node:fs").writeFileSync(process.argv[1], "ran")', sentinelPath],
    { timeout: 5000 },
    false,
    undefined,
    { platform: 'linux', subreaperAvailable: false },
  );
  assert.equal(linuxBlockedRun.ok, false);
  assert.equal(linuxBlockedRun.cleanupConfirmed, false);
  assert.equal(linuxBlockedRun.subreaperActive, false);
  assert.match(linuxBlockedRun.error, /Linux PR_SET_CHILD_SUBREAPER could not be enabled/);
  assert.equal(
    fs.existsSync(sentinelPath),
    false,
    'Linux supervised command must not spawn when subreaper is unavailable',
  );

  const gcPidFile = path.join(tmpRoot, 'detached-grandchild.pid');
  const gcCode = [
    'const fs = require("node:fs");',
    'const tmpFile = process.argv[1] + ".tmp";',
    'fs.writeFileSync(tmpFile, String(process.pid));',
    'fs.renameSync(tmpFile, process.argv[1]);',
    'setTimeout(() => process.exit(0), 500);',
  ].join(' ');
  const gcLauncher = [
    'const fs = require("node:fs");',
    'const { spawn } = require("node:child_process");',
    'const child = spawn(process.execPath, ["-e", process.argv[1], process.argv[2]], { detached: true, stdio: "ignore" });',
    'child.unref();',
    'const deadline = Date.now() + 500;',
    'while (!fs.existsSync(process.argv[2]) && Date.now() < deadline) {}',
    'process.stdout.write("detached-launcher-done");',
  ].join(' ');
  const res = tryRun(process.execPath, ['-e', gcLauncher, gcCode, gcPidFile], { timeout: 5000 });
  assert.equal(res.ok, true);
  assert.equal(res.stdout, 'detached-launcher-done');
  assert.equal(res.cleanupConfirmed, true);
  assert.equal(fs.existsSync(gcPidFile), true, 'Detached grandchild must record PID before launcher exits');
  const gcPid = Number(fs.readFileSync(gcPidFile, 'utf8').trim());
  assert.ok(Number.isInteger(gcPid) && gcPid > 0, 'Detached grandchild PID must be valid');
  assert.equal(
    isProcessTerminated(gcPid),
    true,
    'Supervisor must kill detached grandchildren outside original process group before confirming cleanup',
  );

  if (process.platform === 'linux') {
    const subreaperSupported = isLinuxSupervisorSubreaperAvailable();
    if (process.env.CI === 'true' || process.env.GITHUB_ACTIONS === 'true') {
      assert.equal(subreaperSupported, true, 'Linux CI runners must support PR_SET_CHILD_SUBREAPER via /usr/bin/python3');
    }
    if (!subreaperSupported) {
      console.log('Skipping Linux env:{} detached grandchild subreaper test: subreaper unavailable on this host.');
      return;
    }

    const cleanPidFile = path.join(tmpRoot, 'detached-clean-env.pid');
    const cleanLauncher = [
      'const fs = require("node:fs");',
      'const { spawn } = require("node:child_process");',
      'const child = spawn(process.execPath, ["-e", process.argv[1], process.argv[2]], { detached: true, env: {}, stdio: "ignore" });',
      'child.unref();',
      'const deadline = Date.now() + 3000;',
      'while (!fs.existsSync(process.argv[2]) && Date.now() < deadline) {}',
      'process.stdout.write("clean-env-launcher-done");',
    ].join(' ');
    const cleanRes = tryRun(
      process.execPath,
      ['-e', cleanLauncher, gcCode, cleanPidFile],
      { timeout: 5000 },
    );
    assert.equal(cleanRes.ok, true);
    assert.equal(cleanRes.stdout, 'clean-env-launcher-done');
    assert.equal(cleanRes.cleanupConfirmed, true);
    assert.equal(cleanRes.subreaperActive, true);
    assert.equal(fs.existsSync(cleanPidFile), true, 'Sanitized-env detached grandchild must record PID');
    const cleanPid = Number(fs.readFileSync(cleanPidFile, 'utf8').trim());
    assert.ok(Number.isInteger(cleanPid) && cleanPid > 0, 'Sanitized-env grandchild PID must be valid');
    assert.equal(
      isProcessTerminated(cleanPid),
      true,
      'Linux subreaper must reap and kill detached grandchildren even when spawned with env: {}',
    );

    // Chained grandchild B forked by env:{} helper A right before A exits must also be caught and killed
    const chainPidAFile = path.join(tmpRoot, 'detached-chain-a.pid');
    const chainPidBFile = path.join(tmpRoot, 'detached-chain-b.pid');
    const chainCodeA = [
      'const fs = require("node:fs");',
      'const { spawn } = require("node:child_process");',
      'const b = spawn(process.execPath, ["-e", process.argv[3], process.argv[2]], { detached: true, env: {}, stdio: "ignore" });',
      'b.unref();',
      'const tmpFile = process.argv[1] + ".tmp";',
      'fs.writeFileSync(tmpFile, String(process.pid));',
      'fs.renameSync(tmpFile, process.argv[1]);',
      'const dl = Date.now() + 3000;',
      'while (!fs.existsSync(process.argv[2]) && Date.now() < dl) {}',
    ].join(' ');
    const chainLauncher = [
      'const fs = require("node:fs");',
      'const { spawn } = require("node:child_process");',
      'const a = spawn(process.execPath, ["-e", process.argv[1], process.argv[2], process.argv[3], process.argv[4]], { detached: true, env: {}, stdio: "ignore" });',
      'a.unref();',
      'const dl = Date.now() + 3000;',
      'while ((!fs.existsSync(process.argv[2]) || !fs.existsSync(process.argv[3])) && Date.now() < dl) {}',
      'process.stdout.write("chain-launcher-done");',
    ].join(' ');
    const chainRes = tryRun(
      process.execPath,
      ['-e', chainLauncher, chainCodeA, chainPidAFile, chainPidBFile, gcCode],
      { timeout: 5000 },
    );
    assert.equal(chainRes.ok, true);
    assert.equal(chainRes.cleanupConfirmed, true);
    const chainPidA = Number(fs.readFileSync(chainPidAFile, 'utf8').trim());
    const chainPidB = Number(fs.readFileSync(chainPidBFile, 'utf8').trim());
    assert.ok(Number.isInteger(chainPidA) && chainPidA > 0);
    assert.ok(Number.isInteger(chainPidB) && chainPidB > 0);
    assert.equal(isProcessTerminated(chainPidA), true, 'Intermediate detached helper A must be terminated');
    assert.equal(isProcessTerminated(chainPidB), true, 'Chained detached grandchild B must be terminated');

    // Run a fresh driver process with RUNNER_TEMP=poisonCwd while CWD is childWorkDir so python3 -I runs inside poisonCwd and child uses childWorkDir
    const poisonCwd = path.join(tmpRoot, 'python-poison-cwd');
    const childWorkDir = path.join(tmpRoot, 'python-child-cwd');
    fs.mkdirSync(poisonCwd, { recursive: true });
    fs.mkdirSync(childWorkDir, { recursive: true });
    fs.writeFileSync(path.join(poisonCwd, 'ctypes.py'), 'raise RuntimeError("CWD ctypes shadowed stdlib")\n');
    const moduleUrl = pathToFileURL(fileURLToPath(import.meta.url)).href;
    const poisonDriver = [
      `import { isLinuxSupervisorSubreaperAvailable, tryRun } from ${JSON.stringify(moduleUrl)};`,
      'import assert from "node:assert/strict";',
      'import fs from "node:fs";',
      'assert.equal(isLinuxSupervisorSubreaperAvailable(), true);',
      'const r = tryRun(process.execPath, ["-e", "process.stdout.write(process.cwd())"], { timeout: 5000 });',
      'assert.equal(r.ok, true);',
      'assert.equal(r.subreaperActive, true);',
      `assert.equal(fs.realpathSync(r.stdout), fs.realpathSync(${JSON.stringify(childWorkDir)}));`,
    ].join('\n');
    const poisonRes = spawnSync(process.execPath, ['--input-type=module', '-e', poisonDriver], {
      cwd: childWorkDir,
      env: { ...process.env, RUNNER_TEMP: poisonCwd },
      encoding: 'utf8',
      timeout: 15000,
    });
    assert.equal(poisonRes.status, 0, `Fresh driver in poisonCwd failed:\n${poisonRes.stderr || poisonRes.stdout}`);
  }
}

function assertStaleV8LockfilePrerequisite(tmpRoot) {
  const dirD3 = path.join(tmpRoot, 'case-d3');
  fs.mkdirSync(dirD3, { recursive: true });
  const fxD3 = createFixtureRepo(dirD3);
  runGit(['checkout', 'v8'], { cwd: fxD3.workDir });
  const baseLockContent = '{"lockfileVersion":2,"base":true}\n';
  fxD3.write('bun.lock', baseLockContent);
  fxD3.write(
    'package.json',
    `${JSON.stringify(
      {
        name: '@capgo/capacitor-updater',
        version: '8.54.3',
        scripts: {
          build: 'node -e "process.exit(0)"',
          'check:wiring': 'node -e "process.exit(0)"',
          eslint: 'node -e "process.exit(0)"',
          prettier: 'node -e "process.exit(0)"',
        },
        devDependencies: { '@capacitor/core': '^8.0.0' },
        peerDependencies: { '@capacitor/core': '^8.0.0' },
      },
      null,
      2,
    )}\n`,
  );
  runGit(['add', 'bun.lock', 'package.json'], { cwd: fxD3.workDir });
  runGit(['commit', '-m', 'chore: add v8 lockfile for source test'], { cwd: fxD3.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxD3.workDir });

  runGit(['checkout', 'main'], { cwd: fxD3.workDir });
  fxD3.write('src/web.ts', 'export const fix = () => 1;\n');
  runGit(['add', 'src/web.ts'], { cwd: fxD3.workDir });
  runGit(['commit', '-m', 'fix(web): source-only change'], { cwd: fxD3.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxD3.workDir });

  const fakeBunDir = path.join(dirD3, 'fake-bin');
  fs.mkdirSync(fakeBunDir, { recursive: true });
  const failFrozenFlag = path.join(dirD3, 'fail-frozen.flag');
  const failOtherFlag = path.join(dirD3, 'fail-other.flag');
  const unfrozenCalledFlag = path.join(dirD3, 'unfrozen-called.flag');
  const codexCalledFlag = path.join(dirD3, 'codex-called.flag');
  fs.writeFileSync(failFrozenFlag, '1');
  const fakeBunJs = path.join(dirD3, 'fake-bun.mjs');
  fs.writeFileSync(
    fakeBunJs,
    [
      'import fs from "node:fs";',
      'const args = process.argv.slice(2);',
      'if (args[0] === "install" && args.includes("--frozen-lockfile")) {',
      `  if (fs.existsSync(${JSON.stringify(failFrozenFlag)})) { console.error("error: lockfile had changes, but lockfile is frozen\\n" + "x".repeat(1200)); process.exit(1); }`,
      `  if (fs.existsSync(${JSON.stringify(failOtherFlag)})) { console.error("HTTP 503 Service Unavailable"); process.exit(1); }`,
      '  const pkgNow = JSON.parse(fs.readFileSync("package.json", "utf8"));',
      '  const lockNow = fs.existsSync("bun.lock") ? fs.readFileSync("bun.lock", "utf8") : "";',
      '  if (pkgNow.optionalDependencies?.["opt-pkg"] && !lockNow.includes("rewritten")) { console.error("error: lockfile had changes, but lockfile is frozen\\n" + "x".repeat(1200)); process.exit(1); }',
      '  fs.mkdirSync("node_modules", { recursive: true });',
      '  process.exit(0);',
      '}',
      'if (args[0] === "install") {',
      `  fs.writeFileSync(${JSON.stringify(unfrozenCalledFlag)}, "1");`,
      '  fs.writeFileSync("bun.lock", "{\\"rewritten\\":true}\\n");',
      '  process.exit(0);',
      '}',
      'process.exit(0);',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(fakeBunDir, 'bun'),
    `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeBunJs)} "$@"\n`,
    { mode: 0o755 },
  );
  const codexSentinel = path.join(dirD3, 'codex-sentinel.mjs');
  fs.writeFileSync(
    codexSentinel,
    `#!/usr/bin/env node\nimport fs from "node:fs";\nfs.writeFileSync(${JSON.stringify(codexCalledFlag)}, "1");\n`,
    { mode: 0o755 },
  );

  // Conflicting candidate repo sharing the same base lockfile must ALSO fail in ensureBaseDependencies before calling Codex
  const dirD3Conflict = path.join(dirD3, 'conflict-repo');
  fs.mkdirSync(dirD3Conflict, { recursive: true });
  const fxD3Conflict = createFixtureRepo(dirD3Conflict);
  runGit(['checkout', 'v8'], { cwd: fxD3Conflict.workDir });
  fxD3Conflict.write('bun.lock', baseLockContent);
  fxD3Conflict.write('src/plugin.ts', 'export const mode = "v8-base";\n');
  runGit(['add', 'bun.lock', 'src/plugin.ts'], { cwd: fxD3Conflict.workDir });
  runGit(['commit', '-m', 'chore: add v8 lockfile & diverge plugin.ts'], { cwd: fxD3Conflict.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxD3Conflict.workDir });
  runGit(['checkout', 'main'], { cwd: fxD3Conflict.workDir });
  fxD3Conflict.write('src/plugin.ts', 'export const mode = "main-conflict";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxD3Conflict.workDir });
  runGit(['commit', '-m', 'fix(web): conflicting source change'], { cwd: fxD3Conflict.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxD3Conflict.workDir });

  const prevPath = process.env.PATH || '';
  process.env.PATH = `${fakeBunDir}${path.delimiter}${prevPath}`;
  try {
    // 1. Clean cherry-pick with stale lockfile fails as base prerequisite without calling Codex
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxD3.workDir,
          configPath: fxD3.cfgPath,
          skipPush: true,
          skipBuildChecks: false,
          codexBin: codexSentinel,
          codexApiKey: 'test-openai-key',
        }),
      /Base branch lockfile is out of sync/,
    );
    assert.equal(fs.existsSync(unfrozenCalledFlag), false, 'Candidate verification must not rewrite bun.lock when depsChanged is false');
    assert.equal(fs.existsSync(codexCalledFlag), false, 'Stale v8 bun.lock must fail as base prerequisite without calling Codex');
    assert.equal(fs.readFileSync(path.join(fxD3.workDir, 'bun.lock'), 'utf8'), baseLockContent);

    // 2. Conflicting cherry-pick with stale lockfile fails in ensureBaseDependencies before calling Codex
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxD3Conflict.workDir,
          configPath: fxD3Conflict.cfgPath,
          skipPush: true,
          skipBuildChecks: false,
          codexBin: codexSentinel,
          codexApiKey: 'test-openai-key',
        }),
      /Base branch lockfile is out of sync/,
    );
    assert.equal(fs.existsSync(unfrozenCalledFlag), false);
    assert.equal(fs.existsSync(codexCalledFlag), false, 'Conflicting cherry-pick with stale v8 bun.lock must fail before invoking Codex');

    // 3. Transient network/HTTP install error must NOT be misclassified as out-of-sync lockfile
    fs.rmSync(failFrozenFlag, { force: true });
    fs.writeFileSync(failOtherFlag, '1');
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxD3.workDir,
          configPath: fxD3.cfgPath,
          skipPush: true,
          skipBuildChecks: false,
          codexBin: codexSentinel,
          codexApiKey: 'test-openai-key',
        }),
      (err) =>
        /HTTP 503 Service Unavailable/.test(String(err?.message || '')) &&
        !/Base branch lockfile is out of sync/.test(String(err?.message || '')),
    );
    assert.equal(fs.existsSync(codexCalledFlag), false);

    // 4. When frozen install succeeds, source-only candidate completes cleanly
    fs.rmSync(failOtherFlag, { force: true });
    const resOk = runBackportV9ToV8({
      repoRoot: fxD3.workDir,
      configPath: fxD3.cfgPath,
      skipPush: true,
      skipBuildChecks: false,
      codexBin: codexSentinel,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(resOk.createdPrs.length, 1);
    assert.equal(resOk.createdPrs[0].method, 'cherry-pick');

    // 4b. optionalDependencies-only change triggers lockfile regeneration and allowRootLockfile on publish
    const dirOptDep = path.join(dirD3, 'opt-dep-repo');
    fs.mkdirSync(dirOptDep, { recursive: true });
    const fxOptDep = createFixtureRepo(dirOptDep);
    const makeOptPkg = (coreRange, extraOptDeps = null) => ({
      name: '@capgo/capacitor-updater',
      version: coreRange === '^8.0.0' ? '8.54.3' : '9.0.0',
      scripts: {
        build: 'node -e "process.exit(0)"',
        'check:wiring': 'node -e "process.exit(0)"',
        eslint: 'node -e "process.exit(0)"',
        prettier: 'node -e "process.exit(0)"',
      },
      devDependencies: { '@capacitor/core': coreRange },
      peerDependencies: { '@capacitor/core': coreRange },
      license: 'MIT',
      description: 'opt-dep test',
      homepage: 'https://example.invalid',
      ...(extraOptDeps ? { optionalDependencies: extraOptDeps } : {}),
      author: 'test',
      bugs: 'https://example.invalid/issues',
      keywords: ['capacitor'],
    });
    runGit(['checkout', 'v8'], { cwd: fxOptDep.workDir });
    fxOptDep.write('bun.lock', baseLockContent);
    fxOptDep.write('package.json', `${JSON.stringify(makeOptPkg('^8.0.0'), null, 2)}\n`);
    runGit(['add', 'bun.lock', 'package.json'], { cwd: fxOptDep.workDir });
    runGit(['commit', '-m', 'chore: add v8 lockfile for opt-dep test'], { cwd: fxOptDep.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxOptDep.workDir });
    runGit(['checkout', 'main'], { cwd: fxOptDep.workDir });
    fxOptDep.write('package.json', `${JSON.stringify(makeOptPkg('^9.0.0'), null, 2)}\n`);
    runGit(['add', 'package.json'], { cwd: fxOptDep.workDir });
    runGit(['commit', '-m', 'ci: align package metadata for opt-dep test'], { cwd: fxOptDep.workDir });
    const optStartAfter = runGit(['rev-parse', 'HEAD'], { cwd: fxOptDep.workDir }).trim();
    const optCfg = loadConfig(fxOptDep.cfgPath);
    optCfg.v9Backport.startAfter = optStartAfter;
    fs.writeFileSync(fxOptDep.cfgPath, `${JSON.stringify(optCfg, null, 2)}\n`);
    fxOptDep.write('package.json', `${JSON.stringify(makeOptPkg('^9.0.0', { 'opt-pkg': '^1.0.0' }), null, 2)}\n`);
    runGit(['add', 'package.json'], { cwd: fxOptDep.workDir });
    runGit(['commit', '-m', 'fix: add optional dependency'], { cwd: fxOptDep.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxOptDep.workDir });

    const optArtDir = path.join(dirOptDep, 'art-opt-dep');
    const prepOpt = runBackportV9ToV8({
      repoRoot: fxOptDep.workDir,
      configPath: fxOptDep.cfgPath,
      prepareOnly: true,
      outputDir: optArtDir,
      skipPush: true,
      skipBuildChecks: false,
      codexBin: codexSentinel,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(prepOpt.status, 'prepared-pr');
    assert.equal(fs.existsSync(unfrozenCalledFlag), true, 'optionalDependencies change must trigger bun install --ignore-scripts');
    assert.equal(fs.existsSync(codexCalledFlag), false);
    const pubOptClone = path.join(dirOptDep, 'publish-clone');
    runGit(['clone', fxOptDep.remoteDir, pubOptClone]);
    runGit(['config', 'user.name', 'Publish Bot'], { cwd: pubOptClone });
    runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: pubOptClone });
    runGit(['checkout', 'v8'], { cwd: pubOptClone });
    const pubOpt = publishPreparedBackport({
      repoRoot: pubOptClone,
      artifactDir: optArtDir,
      configPath: fxOptDep.cfgPath,
      skipPush: true,
    });
    assert.equal(pubOpt.status, 'created-pr');

    // 5. Verification reaching installCandidateDependencies with < 15s left must defer cleanly (not blame bun.lock)
    const dirBudget = path.join(dirD3, 'verify-budget-repo');
    fs.mkdirSync(dirBudget, { recursive: true });
    const fxBudget = createFixtureRepo(dirBudget);
    runGit(['checkout', 'v8'], { cwd: fxBudget.workDir });
    fxBudget.write('bun.lock', baseLockContent);
    runGit(['add', 'bun.lock'], { cwd: fxBudget.workDir });
    runGit(['commit', '-m', 'chore: add v8 lockfile for budget check'], { cwd: fxBudget.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxBudget.workDir });
    runGit(['checkout', 'main'], { cwd: fxBudget.workDir });
    fxBudget.write('src/budget.ts', 'export const budgetCheck = true;\n');
    runGit(['add', 'src/budget.ts'], { cwd: fxBudget.workDir });
    runGit(['commit', '-m', 'fix(web): test verify budget shortfall'], { cwd: fxBudget.workDir });
    const shaBudget = runGit(['rev-parse', 'HEAD'], { cwd: fxBudget.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxBudget.workDir });
    runGit(['checkout', 'v8'], { cwd: fxBudget.workDir });

    const verifyBudgetArtDir = path.join(dirBudget, 'art-verify-budget');
    const verifyBudgetRes = runBackportV9ToV8({
      repoRoot: fxBudget.workDir,
      configPath: fxBudget.cfgPath,
      prepareOnly: true,
      outputDir: verifyBudgetArtDir,
      skipPush: true,
      skipBuildChecks: false,
      codexBin: codexSentinel,
      codexApiKey: 'test-openai-key',
      totalBudgetMs: 80_000,
      now: () => (fs.existsSync(path.join(fxBudget.workDir, 'src/budget.ts')) ? 1_066_000 : 1_000_000),
    });
    assert.equal(verifyBudgetRes.status, 'prepared-deferred');
    assert.equal(verifyBudgetRes.deferred.length, 1);
    assert.equal(fs.existsSync(codexCalledFlag), false);
    const verifyBudgetPayload = JSON.parse(fs.readFileSync(path.join(verifyBudgetArtDir, 'result.json'), 'utf8'));
    assert.equal(verifyBudgetPayload.issue, null);
    assert.equal(verifyBudgetPayload.stateDelta?.entries?.[shaBudget]?.status, 'deferred');
    assert.equal(verifyBudgetPayload.stateDelta?.entries?.[shaBudget]?.reason, 'workflow-budget-during-verify');
  } finally {
    process.env.PATH = prevPath;
  }
}

function assertRemoteLookupBudgetDeferral(tmpRoot) {
  const dirN = path.join(tmpRoot, 'case-remote-timeout');
  fs.mkdirSync(dirN, { recursive: true });
  const fxN = createFixtureRepo(dirN);
  runGit(['checkout', 'main'], { cwd: fxN.workDir });
  fxN.write('src/web.ts', 'export const lookupBudgetTest = true;\n');
  runGit(['add', 'src/web.ts'], { cwd: fxN.workDir });
  runGit(['commit', '-m', 'fix(web): test remote lookup deferral'], { cwd: fxN.workDir });
  const shaN = runGit(['rev-parse', 'HEAD'], { cwd: fxN.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxN.workDir });

  const artifactDirN = path.join(dirN, 'art-remote-timeout');
  let fakeNow = 1_000_000;
  const deferRes = runBackportV9ToV8({
    repoRoot: fxN.workDir,
    configPath: fxN.cfgPath,
    prepareOnly: true,
    outputDir: artifactDirN,
    skipRemoteFetch: false,
    skipPush: true,
    skipBuildChecks: true,
    totalBudgetMs: 80_000,
    now: () => fakeNow,
    runGitRemote: (args, opts) => {
      if (args[0] === 'ls-remote' && args.some((a) => String(a).includes(shaN.slice(0, 8)))) {
        fakeNow += 70_000;
        return {
          ok: false,
          status: null,
          signal: 'SIGKILL',
          error: 'spawnSync git ETIMEDOUT',
          stdout: '',
          stderr: '',
          cleanupConfirmed: true,
        };
      }
      return tryRunGitRemote(args, opts);
    },
  });
  assert.equal(deferRes.status, 'prepared-deferred');
  const deferredResult = JSON.parse(fs.readFileSync(path.join(artifactDirN, 'result.json'), 'utf8'));
  assert.equal(deferredResult.deferredCount, 1);
  assert.equal(deferredResult.stateDelta?.entries?.[shaN]?.status, 'deferred');
  assert.equal(deferredResult.stateDelta?.entries?.[shaN]?.reason, 'workflow-budget-during-remote-lookup');

  fakeNow = 1_000_000;
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxN.workDir,
        configPath: fxN.cfgPath,
        prepareOnly: true,
        outputDir: artifactDirN,
        skipRemoteFetch: false,
        skipPush: true,
        skipBuildChecks: true,
        totalBudgetMs: 80_000,
        now: () => fakeNow,
        runGitRemote: (args, opts) => {
          if (args[0] === 'ls-remote' && args.some((a) => String(a).includes(shaN.slice(0, 8)))) {
            return {
              ok: false,
              status: 128,
              signal: null,
              error: null,
              stdout: '',
              stderr: 'fatal: repository access denied',
              cleanupConfirmed: true,
            };
          }
          return tryRunGitRemote(args, opts);
        },
      }),
    /Failed to inspect remote branch/,
  );

  // Remote lookup timeout with sufficient workflow budget remaining must throw rather than deferring
  fakeNow = 1_000_000;
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxN.workDir,
        configPath: fxN.cfgPath,
        prepareOnly: true,
        outputDir: artifactDirN,
        skipRemoteFetch: false,
        skipPush: true,
        skipBuildChecks: true,
        totalBudgetMs: 80_000,
        now: () => fakeNow,
        runGitRemote: (args, opts) => {
          if (args[0] === 'ls-remote' && args.some((a) => String(a).includes(shaN.slice(0, 8)))) {
            fakeNow += 10_000;
            return {
              ok: false,
              status: null,
              signal: 'SIGKILL',
              error: 'spawnSync git ETIMEDOUT',
              stdout: '',
              stderr: '',
              cleanupConfirmed: true,
            };
          }
          return tryRunGitRemote(args, opts);
        },
      }),
    /Failed to inspect remote branch/,
  );
}

function assertArtifactPublishAndStateHardening(tmpRoot) {
  const dirM = path.join(tmpRoot, 'case-m');
  fs.mkdirSync(dirM, { recursive: true });
  const fxM = createFixtureRepo(dirM);
  runGit(['checkout', 'main'], { cwd: fxM.workDir });
  fxM.write('src/index.ts', 'export const cleanPublish = true;\n');
  runGit(['add', 'src/index.ts'], { cwd: fxM.workDir });
  runGit(['commit', '-m', 'fix(web): clean artifact publish'], { cwd: fxM.workDir });
  const shaM = runGit(['rev-parse', 'HEAD'], { cwd: fxM.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxM.workDir });

  const publishCloneM = path.join(dirM, 'publish-clone');
  runGit(['clone', fxM.remoteDir, publishCloneM]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneM });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneM });

  // 1. Unignored --output-dir inside publish checkout must NOT leak into the committed PR tree
  const insideArtifactDir = path.join(publishCloneM, 'unignored-artifacts');
  const prepResM = runBackportV9ToV8({
    repoRoot: fxM.workDir,
    configPath: fxM.cfgPath,
    prepareOnly: true,
    outputDir: insideArtifactDir,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepResM.status, 'prepared-pr');
  const pubResM = publishPreparedBackport({
    repoRoot: publishCloneM,
    artifactDir: insideArtifactDir,
    configPath: fxM.cfgPath,
    skipPush: false,
  });
  assert.equal(pubResM.status, 'created-pr');
  const branchM = `backport/v9-to-v8-${shaM.slice(0, 8)}`;
  const committedFiles = runGit(['diff', '--name-only', 'origin/v8', `origin/${branchM}`], { cwd: publishCloneM })
    .trim()
    .split('\n')
    .filter(Boolean);
  assert.ok(committedFiles.includes('src/index.ts'));
  assert.equal(
    committedFiles.some((file) => file.startsWith('unignored-artifacts/')),
    false,
    'publishPreparedBackport must commit only the applied candidate patch',
  );

  // 2. Stale .git/index.lock cleanup lets resetBranchToBase recover cleanly
  const staleLockPath = path.join(fxM.workDir, '.git', 'index.lock');
  fs.writeFileSync(staleLockPath, 'stale-lock\n');
  clearStaleGitIndexLock(fxM.workDir);
  resetBranchToBase(fxM.workDir, 'origin/v8');
  assert.equal(fs.existsSync(staleLockPath), false);

  // 3. Corrupt JSON on backport/v9-to-v8-state must stop publishPreparedBackport before overwriting state
  const badStateDir = path.join(dirM, 'bad-state-repo');
  fs.mkdirSync(badStateDir, { recursive: true });
  const fxBadState = createFixtureRepo(badStateDir);
  runGit(['checkout', 'main'], { cwd: fxBadState.workDir });
  fxBadState.write('CHANGELOG.md', '## 9.0.8\n');
  runGit(['add', 'CHANGELOG.md'], { cwd: fxBadState.workDir });
  runGit(['commit', '-m', 'chore(release): 9.0.8'], { cwd: fxBadState.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxBadState.workDir });

  const badStateArtDir = path.join(dirM, 'art-bad-state');
  const prepSkipRes = runBackportV9ToV8({
    repoRoot: fxBadState.workDir,
    configPath: fxBadState.cfgPath,
    prepareOnly: true,
    outputDir: badStateArtDir,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepSkipRes.status, 'prepared-skips');

  const publishCloneBad = path.join(dirM, 'publish-clone-bad-state');
  runGit(['clone', fxBadState.remoteDir, publishCloneBad]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneBad });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneBad });

  const badBlob = runGit(['hash-object', '-w', '--stdin'], { cwd: fxBadState.workDir, input: '{not-valid-json\n' }).trim();
  const tempIdxDir = path.join(dirM, 'temp-idx');
  fs.mkdirSync(tempIdxDir, { recursive: true });
  const tempIdxEnv = { ...buildSanitizedToolEnv(), GIT_INDEX_FILE: path.join(tempIdxDir, 'index') };
  runGit(['update-index', '--add', '--cacheinfo', `100644,${badBlob},.github/v9-backport-state.json`], {
    cwd: fxBadState.workDir,
    env: tempIdxEnv,
  });
  const badTree = runGit(['write-tree'], { cwd: fxBadState.workDir, env: tempIdxEnv }).trim();
  const badCommit = runGit(['commit-tree', badTree, '-m', 'corrupt state'], { cwd: fxBadState.workDir }).trim();
  runGit(['push', '--force', 'origin', `${badCommit}:refs/heads/backport/v9-to-v8-state`], { cwd: fxBadState.workDir });
  runGit(['fetch', 'origin', 'backport/v9-to-v8-state'], { cwd: publishCloneBad });

  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: publishCloneBad,
        artifactDir: badStateArtDir,
        configPath: fxBadState.cfgPath,
        skipPush: false,
      }),
    /Invalid JSON/,
  );
  const remoteStateAfterBad = runGit(
    ['ls-remote', 'origin', 'refs/heads/backport/v9-to-v8-state'],
    { cwd: publishCloneBad },
  ).trim().split(/\s+/)[0];
  assert.equal(remoteStateAfterBad, badCommit, 'Corrupt queue state must abort publication without pushing');

  // 4. Strict git read errors (ENOBUFS) must throw rather than looking like a missing ref/file
  assert.equal(
    readJsonFromGitRef(fxM.workDir, 'origin/nonexistent-ref', '.github/v9-backport-state.json', {
      strict: true,
      expectObject: true,
    }),
    null,
  );
  assert.equal(
    readJsonFromGitRef(fxM.workDir, 'origin/v8', '.github/missing-state.json', {
      strict: true,
      expectObject: true,
    }),
    null,
  );
  assert.throws(
    () =>
      readJsonFromGitRef(fxM.workDir, 'origin/v8', 'package.json', {
        strict: true,
        expectObject: true,
        maxBuffer: 16,
      }),
    /Failed to read/,
  );

  // Existing ref pointing to a missing commit object or corrupt ref must fail closed; absent directory prefix must return null
  const danglingRefRel = path.join('.git', 'refs', 'remotes', 'origin', 'broken-state');
  const danglingRefAbs = path.join(fxM.workDir, danglingRefRel);
  const corruptRefAbs = path.join(fxM.workDir, '.git', 'refs', 'remotes', 'origin', 'corrupt-state');
  const nestedStateRefAbs = path.join(fxM.workDir, '.git', 'refs', 'remotes', 'origin', 'nested-prefix', 'leaf');
  const existingV8ShaM = runGit(['rev-parse', 'origin/v8'], { cwd: fxM.workDir }).trim();
  fs.mkdirSync(path.dirname(danglingRefAbs), { recursive: true });
  fs.writeFileSync(danglingRefAbs, '0123456789abcdef0123456789abcdef01234567\n');
  fs.writeFileSync(corruptRefAbs, 'not-a-valid-sha\n');
  fs.mkdirSync(path.dirname(nestedStateRefAbs), { recursive: true });
  fs.writeFileSync(nestedStateRefAbs, `${existingV8ShaM}\n`);
  try {
    assert.throws(
      () =>
        readJsonFromGitRef(fxM.workDir, 'origin/broken-state', '.github/v9-backport-state.json', {
          strict: true,
          expectObject: true,
        }),
      /exists but cannot be resolved to a commit/,
    );
    assert.throws(
      () =>
        readJsonFromGitRef(fxM.workDir, 'origin/corrupt-state', '.github/v9-backport-state.json', {
          strict: true,
          expectObject: true,
        }),
      /could not be confirmed absent/,
    );
    assert.equal(
      readJsonFromGitRef(fxM.workDir, 'origin/nested-prefix', '.github/v9-backport-state.json', {
        strict: true,
        expectObject: true,
      }),
      null,
      'Absent prefix ref must not match nested child ref',
    );
  } finally {
    fs.rmSync(danglingRefAbs, { force: true });
    fs.rmSync(corruptRefAbs, { force: true });
    fs.rmSync(path.dirname(nestedStateRefAbs), { recursive: true, force: true });
  }
}

function assertQueueFetchAndSafetyGuards(tmpRoot) {
  const dirQ = path.join(tmpRoot, 'case-queue-guards');
  fs.mkdirSync(dirQ, { recursive: true });
  const fxQ = createFixtureRepo(dirQ);
  runGit(['checkout', 'main'], { cwd: fxQ.workDir });
  fxQ.write('src/web.ts', 'export const guardTest = true;\n');
  runGit(['add', 'src/web.ts'], { cwd: fxQ.workDir });
  runGit(['commit', '-m', 'fix(web): queue and safety guards'], { cwd: fxQ.workDir });
  const shaQ = runGit(['rev-parse', 'HEAD'], { cwd: fxQ.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxQ.workDir });

  // Seed existing remote state branch so failed refresh must fail closed
  const seedShaQ = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb';
  const seedStateResQ = persistStateToStateBranch({
    repoRoot: fxQ.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: fxQ.startAfterSha,
      updatedAt: '2026-01-01T00:00:00.000Z',
      entries: {
        [seedShaQ]: { status: 'skipped', method: 'skip', reason: 'seeded', subject: 'chore: seed' },
      },
    },
    skipPush: false,
  });
  assert.equal(seedStateResQ.ok, true);

  const failStateFetchRemote = (args, opts) => {
    if (args[0] === 'fetch' && args.some((a) => String(a).includes('backport/v9-to-v8-state'))) {
      return {
        ok: false,
        status: 128,
        signal: null,
        error: null,
        stdout: '',
        stderr: 'fatal: transient state fetch error',
        cleanupConfirmed: true,
      };
    }
    return tryRunGitRemote(args, opts);
  };
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxQ.workDir,
        configPath: fxQ.cfgPath,
        prepareOnly: true,
        outputDir: path.join(dirQ, 'art-fetch-fail'),
        skipRemoteFetch: false,
        skipPush: true,
        skipBuildChecks: true,
        runGitRemote: failStateFetchRemote,
      }),
    /Failed to refresh existing queue state branch/,
  );

  // Prepare clean artifact for publish-side tests
  const artQ = path.join(dirQ, 'art-q');
  const prepQ = runBackportV9ToV8({
    repoRoot: fxQ.workDir,
    configPath: fxQ.cfgPath,
    prepareOnly: true,
    outputDir: artQ,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepQ.status, 'prepared-pr');

  const publishCloneQ = path.join(dirQ, 'publish-clone');
  runGit(['clone', fxQ.remoteDir, publishCloneQ]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneQ });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneQ });
  runGit(['checkout', 'v8'], { cwd: publishCloneQ });

  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: publishCloneQ,
        artifactDir: artQ,
        configPath: fxQ.cfgPath,
        skipRemoteFetch: false,
        skipPush: true,
        runGitRemote: failStateFetchRemote,
      }),
    /Failed to refresh existing queue state branch/,
  );

  // Pre-staged tracked file must fail without discarding user changes (untracked artifact dirs remain allowed)
  const insideArtQ = path.join(publishCloneQ, 'unignored-art');
  fs.cpSync(artQ, insideArtQ, { recursive: true });
  fs.writeFileSync(path.join(publishCloneQ, 'src/plugin.ts'), 'export const userLocalEdit = true;\n');
  runGit(['add', 'src/plugin.ts'], { cwd: publishCloneQ });
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: publishCloneQ,
        artifactDir: insideArtQ,
        configPath: fxQ.cfgPath,
        skipRemoteFetch: true,
        skipPush: true,
      }),
    /Refusing to run with pre-staged or modified tracked files/,
  );
  assert.equal(
    runGit(['diff', '--cached', '--name-only'], { cwd: publishCloneQ }).trim(),
    'src/plugin.ts',
    'User pre-staged file must not be discarded',
  );
  runGit(['reset', '--hard', 'HEAD'], { cwd: publishCloneQ });

  // Unrelated untracked files must be rejected without deletion in both prepare and publish modes
  const notesPrepare = path.join(fxQ.workDir, 'notes.txt');
  fs.writeFileSync(notesPrepare, 'keep me\n');
  try {
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxQ.workDir,
          configPath: fxQ.cfgPath,
          prepareOnly: true,
          outputDir: path.join(dirQ, 'art-untracked-fail'),
          skipRemoteFetch: true,
          skipPush: true,
          skipBuildChecks: true,
        }),
      /Refusing to run with untracked files.*notes\.txt/,
    );
    assert.equal(fs.readFileSync(notesPrepare, 'utf8'), 'keep me\n');
  } finally {
    fs.rmSync(notesPrepare, { force: true });
  }

  const notesPublish = path.join(publishCloneQ, 'notes.txt');
  fs.writeFileSync(notesPublish, 'keep publish notes\n');
  try {
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneQ,
          artifactDir: insideArtQ,
          configPath: fxQ.cfgPath,
          skipRemoteFetch: true,
          skipPush: true,
        }),
      /Refusing to run with untracked files.*notes\.txt/,
    );
    assert.equal(fs.readFileSync(notesPublish, 'utf8'), 'keep publish notes\n');
    assert.equal(fs.existsSync(path.join(insideArtQ, 'result.json')), true);
  } finally {
    fs.rmSync(notesPublish, { force: true });
  }
  fs.rmSync(insideArtQ, { recursive: true, force: true });

  // Scheduled dry-run encountering existing remote branch must log explicit COMMIT_SHA instructions and write no artifact
  const existingBranchQ = `backport/v9-to-v8-${shaQ.slice(0, 8)}`;
  runGit(['push', 'origin', `${fxQ.mainUntilSha}:refs/heads/${existingBranchQ}`], { cwd: fxQ.workDir });
  const dryExistingOutDir = path.join(dirQ, 'art-dry-existing');
  const loggedLines = [];
  const origConsoleLog = console.log;
  console.log = (...args) => loggedLines.push(args.join(' '));
  try {
    const dryExistingRes = runBackportV9ToV8({
      repoRoot: fxQ.workDir,
      configPath: fxQ.cfgPath,
      dryRun: true,
      prepareOnly: true,
      outputDir: dryExistingOutDir,
      skipRemoteFetch: false,
      skipPush: true,
      skipBuildChecks: true,
      findOpenPr: () => null,
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(dryExistingRes.status, 'nothing-new');
    assert.equal(fs.existsSync(path.join(dryExistingOutDir, 'result.json')), false);
  } finally {
    console.log = origConsoleLog;
  }
  assert.ok(
    loggedLines.some((line) => line.includes(`Refusing to overwrite existing remote branch ${existingBranchQ}`) && line.includes(`COMMIT_SHA=${shaQ}`)),
    'Scheduled dry-run must print COMMIT_SHA dispatch instruction for existing branch',
  );
  runGit(['push', 'origin', `:refs/heads/${existingBranchQ}`], { cwd: fxQ.workDir });

  // Scheduled patch-only artifact must honor concurrent remote skip while explicit dispatch still publishes
  const patchOnlyRes = persistStateToStateBranch({
    repoRoot: fxQ.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: shaQ,
      updatedAt: '2026-01-01T12:00:00.000Z',
      entries: {
        [shaQ]: { status: 'skipped', method: 'codex', reason: 'codex-not-applicable', subject: 'fix(web): queue and safety guards' },
      },
    },
    skipPush: false,
  });
  assert.equal(patchOnlyRes.ok, true);
  let patchPrCalls = 0;
  const skippedSchedPub = publishPreparedBackport({
    repoRoot: publishCloneQ,
    artifactDir: artQ,
    configPath: fxQ.cfgPath,
    skipPush: false,
    ghToken: 'test-gh-token',
    repoSlug: 'Cap-go/capacitor-updater',
    findOpenPr: () => null,
    createIssue: () => null,
  });
  assert.equal(skippedSchedPub.status, 'nothing-new');
  assert.equal(skippedSchedPub.createdPrs.length, 0);

  const explicitArtQ = path.join(dirQ, 'art-q-explicit');
  const prepExplicitQ = runBackportV9ToV8({
    repoRoot: fxQ.workDir,
    configPath: fxQ.cfgPath,
    commitSha: shaQ,
    prepareOnly: true,
    outputDir: explicitArtQ,
    skipPush: true,
    skipBuildChecks: true,
    lookupPrState: () => ({ status: 'none', prNumber: null }),
  });
  assert.equal(prepExplicitQ.status, 'prepared-pr');
  const pubExplicitQ = publishPreparedBackport({
    repoRoot: publishCloneQ,
    artifactDir: explicitArtQ,
    configPath: fxQ.cfgPath,
    skipPush: true,
    findOpenPr: () => {
      patchPrCalls += 1;
      return null;
    },
  });
  assert.equal(pubExplicitQ.status, 'created-pr');
  assert.equal(patchPrCalls, 1, 'Explicit dispatch must override prior queue skip at publish time');
  runGit(['checkout', 'v8'], { cwd: publishCloneQ });

  // Stale tracking ref deletion failure must fail closed when remote state branch is absent
  const staleOnlyDir = path.join(dirQ, 'stale-ref-lock-repo');
  fs.mkdirSync(staleOnlyDir, { recursive: true });
  const fxStaleRef = createFixtureRepo(staleOnlyDir);
  const v8ShaStale = runGit(['rev-parse', 'v8'], { cwd: fxStaleRef.workDir }).trim();
  const staleTrackRef = path.join(fxStaleRef.workDir, '.git', 'refs', 'remotes', 'origin', 'backport', 'v9-to-v8-state');
  fs.mkdirSync(path.dirname(staleTrackRef), { recursive: true });
  fs.writeFileSync(staleTrackRef, `${v8ShaStale}\n`);
  fs.writeFileSync(`${staleTrackRef}.lock`, 'locked\n');
  try {
    assert.throws(
      () =>
        fetchRemoteStateBranch({
          repoRoot: fxStaleRef.workDir,
          stateBranch: 'backport/v9-to-v8-state',
        }),
      /Failed to delete stale remote tracking ref/,
    );
  } finally {
    fs.rmSync(`${staleTrackRef}.lock`, { force: true });
    fs.rmSync(staleTrackRef, { force: true });
  }

  // Below-limit budget deferral overwritten by concurrent remote skip must return recorded-skips
  const dirDeferRace = path.join(dirQ, 'defer-race-repo');
  fs.mkdirSync(dirDeferRace, { recursive: true });
  const fxDeferRace = createFixtureRepo(dirDeferRace);
  runGit(['checkout', 'v8'], { cwd: fxDeferRace.workDir });
  fxDeferRace.write('src/plugin.ts', 'export const mode = "v8-defer-race";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxDeferRace.workDir });
  runGit(['commit', '-m', 'fix(v8): diverge defer race'], { cwd: fxDeferRace.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxDeferRace.workDir });
  runGit(['checkout', 'main'], { cwd: fxDeferRace.workDir });
  fxDeferRace.write('src/plugin.ts', 'export const mode = "main-defer-race";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxDeferRace.workDir });
  runGit(['commit', '-m', 'fix: defer race conflict'], { cwd: fxDeferRace.workDir });
  const shaDeferRace = runGit(['rev-parse', 'HEAD'], { cwd: fxDeferRace.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxDeferRace.workDir });

  const artDeferRace = path.join(dirDeferRace, 'art-defer-race');
  const prepDeferRace = runBackportV9ToV8({
    repoRoot: fxDeferRace.workDir,
    configPath: fxDeferRace.cfgPath,
    prepareOnly: true,
    outputDir: artDeferRace,
    skipPush: true,
    skipBuildChecks: true,
    totalBudgetMs: 150_000,
    verifyReserveMs: 120_000,
    maxBudgetDefers: 3,
  });
  assert.equal(prepDeferRace.status, 'prepared-deferred');
  const pubDeferClone = path.join(dirDeferRace, 'publish-clone');
  runGit(['clone', fxDeferRace.remoteDir, pubDeferClone]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: pubDeferClone });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: pubDeferClone });
  const remoteSkipRace = persistStateToStateBranch({
    repoRoot: fxDeferRace.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: shaDeferRace,
      updatedAt: '2026-01-02T00:00:00.000Z',
      entries: {
        [shaDeferRace]: { status: 'skipped', method: 'codex', reason: 'codex-not-applicable', subject: 'fix: defer race conflict' },
      },
    },
    skipPush: false,
  });
  assert.equal(remoteSkipRace.ok, true);
  const pubDeferRace = publishPreparedBackport({
    repoRoot: pubDeferClone,
    artifactDir: artDeferRace,
    configPath: fxDeferRace.cfgPath,
    skipPush: false,
  });
  assert.equal(pubDeferRace.status, 'recorded-skips', 'Superseded below-limit deferral must report recorded-skips instead of recorded-deferred');
  assert.equal(
    readJsonFromGitRef(pubDeferClone, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json').entries[shaDeferRace].status,
    'skipped',
  );

  // Superseded budget-deferral escalation must NOT notify or throw once queue merge kept terminal skip
  const dirEsc = path.join(dirQ, 'escalation-repo');
  fs.mkdirSync(dirEsc, { recursive: true });
  const fxEsc = createFixtureRepo(dirEsc);
  runGit(['checkout', 'v8'], { cwd: fxEsc.workDir });
  fxEsc.write('src/plugin.ts', 'export const mode = "v8-esc";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxEsc.workDir });
  runGit(['commit', '-m', 'fix(v8): diverge esc'], { cwd: fxEsc.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxEsc.workDir });
  runGit(['checkout', 'main'], { cwd: fxEsc.workDir });
  fxEsc.write('src/plugin.ts', 'export const mode = "main-esc";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxEsc.workDir });
  runGit(['commit', '-m', 'fix: esc conflict'], { cwd: fxEsc.workDir });
  const shaEsc = runGit(['rev-parse', 'HEAD'], { cwd: fxEsc.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxEsc.workDir });

  const escArtDir = path.join(dirEsc, 'art-esc');
  const prepEsc = runBackportV9ToV8({
    repoRoot: fxEsc.workDir,
    configPath: fxEsc.cfgPath,
    prepareOnly: true,
    outputDir: escArtDir,
    skipPush: true,
    skipBuildChecks: true,
    totalBudgetMs: 150_000,
    verifyReserveMs: 120_000,
    maxBudgetDefers: 1,
  });
  assert.equal(prepEsc.status, 'prepared-error');
  const publishCloneEsc1 = path.join(dirEsc, 'pub-superseded');
  runGit(['clone', fxEsc.remoteDir, publishCloneEsc1]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneEsc1 });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneEsc1 });
  const terminalRes = persistStateToStateBranch({
    repoRoot: fxEsc.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: shaEsc,
      updatedAt: '2026-01-02T00:00:00.000Z',
      entries: {
        [shaEsc]: { status: 'skipped', method: 'codex', reason: 'codex-not-applicable', subject: 'fix: esc conflict' },
      },
    },
    skipPush: false,
  });
  assert.equal(terminalRes.ok, true);
  let issueCalls = 0;
  const pubSuperseded = publishPreparedBackport({
    repoRoot: publishCloneEsc1,
    artifactDir: escArtDir,
    configPath: fxEsc.cfgPath,
    skipPush: false,
    ghToken: 'test-gh-token',
    repoSlug: 'Cap-go/capacitor-updater',
    createIssue: () => {
      issueCalls += 1;
      return null;
    },
  });
  assert.equal(pubSuperseded.status, 'recorded-skips');
  assert.equal(issueCalls, 0, 'Superseded budget escalation must not create issue or throw');
  assert.equal(
    readJsonFromGitRef(publishCloneEsc1, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json').entries[shaEsc].status,
    'skipped',
  );

  // Non-superseded escalation (no terminal remote skip) still creates issue and throws fatalError
  const resetStateRes = persistStateToStateBranch({
    repoRoot: publishCloneEsc1,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: fxEsc.startAfterSha,
      updatedAt: '2026-01-03T00:00:00.000Z',
      entries: {
        [shaEsc]: { status: 'deferred', method: 'defer', reason: 'codex-budget-before-install', budgetDeferCount: 1 },
      },
    },
    skipPush: false,
  });
  assert.equal(resetStateRes.ok, true);
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: publishCloneEsc1,
        artifactDir: escArtDir,
        configPath: fxEsc.cfgPath,
        skipPush: false,
        ghToken: 'test-gh-token',
        repoSlug: 'Cap-go/capacitor-updater',
        createIssue: () => {
          issueCalls += 1;
          return null;
        },
      }),
    /Budget defer limit \(1\) exceeded/,
  );
  assert.equal(issueCalls, 1);

  // Killed cherry-pick with unremovable .git/index.lock directory must produce structured reset failure without invoking Codex
  const dirLock = path.join(dirQ, 'lock-dir-repo');
  fs.mkdirSync(dirLock, { recursive: true });
  const fxLock = createFixtureRepo(dirLock);
  runGit(['checkout', 'main'], { cwd: fxLock.workDir });
  fxLock.write('src/lock.ts', 'export const lockTest = true;\n');
  runGit(['add', 'src/lock.ts'], { cwd: fxLock.workDir });
  runGit(['commit', '-m', 'fix(web): test index.lock dir failure'], { cwd: fxLock.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxLock.workDir });

  const realGitRes = tryRun('which', ['git']);
  const realGitPath = realGitRes.ok ? String(realGitRes.stdout || '').trim().split('\n')[0] : '/usr/bin/git';
  const fakeGitDir = path.join(dirLock, 'fake-git-bin');
  fs.mkdirSync(fakeGitDir, { recursive: true });
  const fakeGitJs = path.join(dirLock, 'fake-git.mjs');
  fs.writeFileSync(
    fakeGitJs,
    [
      'import fs from "node:fs";',
      'import path from "node:path";',
      'import { spawnSync } from "node:child_process";',
      `const realGit = ${JSON.stringify(realGitPath)};`,
      'const args = process.argv.slice(2);',
      'if (args.includes("cherry-pick")) {',
      '  fs.mkdirSync(path.join(process.cwd(), ".git", "index.lock"), { recursive: true });',
      '  process.kill(process.pid, "SIGKILL");',
      '} else {',
      '  const out = spawnSync(realGit, args, { stdio: "inherit" });',
      '  process.exit(out.status ?? 1);',
      '}',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(fakeGitDir, 'git'),
    `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeGitJs)} "$@"\n`,
    { mode: 0o755 },
  );
  const codexLockFlag = path.join(dirLock, 'codex-called.flag');
  const codexLockSentinel = path.join(dirLock, 'codex-lock.mjs');
  fs.writeFileSync(
    codexLockSentinel,
    `#!/usr/bin/env node\nimport fs from "node:fs";\nfs.writeFileSync(${JSON.stringify(codexLockFlag)}, "1");\n`,
    { mode: 0o755 },
  );
  const lockArtDir = path.join(dirLock, 'art-lock');
  const prevPathLock = process.env.PATH || '';
  process.env.PATH = `${fakeGitDir}${path.delimiter}${prevPathLock}`;
  try {
    const lockRes = runBackportV9ToV8({
      repoRoot: fxLock.workDir,
      configPath: fxLock.cfgPath,
      prepareOnly: true,
      outputDir: lockArtDir,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: codexLockSentinel,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(lockRes.status, 'prepared-error');
    assert.equal(fs.existsSync(codexLockFlag), false, 'Failed lock removal must abort without running Codex');
    const lockPayload = JSON.parse(fs.readFileSync(path.join(lockArtDir, 'result.json'), 'utf8'));
    assert.match(lockPayload.fatalError, /Failed to reset checkout after interrupted cherry-pick/);
  } finally {
    process.env.PATH = prevPathLock;
    fs.rmSync(path.join(fxLock.workDir, '.git', 'index.lock'), { recursive: true, force: true });
  }

  // Retryable --prepare-only --output-dir inside checkout must replace its own artifacts while rejecting extra files & ignored protected files;
  // publish failure after git apply --index must clean staged patch without removing artifactDir
  const dirRetryIgn = path.join(dirQ, 'retry-ignored-repo');
  fs.mkdirSync(dirRetryIgn, { recursive: true });
  const fxRetryIgn = createFixtureRepo(dirRetryIgn);
  runGit(['checkout', 'v8'], { cwd: fxRetryIgn.workDir });
  fxRetryIgn.write('.gitignore', 'node_modules/\nlocal.properties\n.env.local\n');
  fxRetryIgn.write('example-app/android/build.gradle', 'android {}\n');
  runGit(['add', '.gitignore', 'example-app/android/build.gradle'], { cwd: fxRetryIgn.workDir });
  runGit(['commit', '-m', 'chore: add ignore rules and protected example-app path'], { cwd: fxRetryIgn.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxRetryIgn.workDir });

  runGit(['checkout', 'main'], { cwd: fxRetryIgn.workDir });
  fxRetryIgn.write('src/retry.ts', 'export const retrySafe = true;\n');
  runGit(['add', 'src/retry.ts'], { cwd: fxRetryIgn.workDir });
  runGit(['commit', '-m', 'fix(web): retry and ignored safety'], { cwd: fxRetryIgn.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxRetryIgn.workDir });

  // Non-protected ignored file must be allowed and preserved; protected ignored file must be rejected without deletion
  runGit(['checkout', 'v8'], { cwd: fxRetryIgn.workDir });
  fs.writeFileSync(path.join(fxRetryIgn.workDir, '.env.local'), 'LOCAL_SECRET=keep\n');
  const protectedIgnoredPath = path.join(fxRetryIgn.workDir, 'example-app', 'android', 'local.properties');
  fs.writeFileSync(protectedIgnoredPath, 'sdk.dir=/keep/me\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: path.join(fxRetryIgn.workDir, 'artifacts'),
        skipPush: true,
        skipBuildChecks: true,
      }),
    /Refusing to run with ignored local files under protected paths.*local\.properties/,
  );
  assert.equal(fs.readFileSync(protectedIgnoredPath, 'utf8'), 'sdk.dir=/keep/me\n');
  fs.rmSync(protectedIgnoredPath, { force: true });

  const insidePrepareArt = path.join(fxRetryIgn.workDir, 'artifacts');
  const prepRetry1 = runBackportV9ToV8({
    repoRoot: fxRetryIgn.workDir,
    configPath: fxRetryIgn.cfgPath,
    prepareOnly: true,
    outputDir: insidePrepareArt,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepRetry1.status, 'prepared-pr');
  assert.equal(fs.readFileSync(path.join(fxRetryIgn.workDir, '.env.local'), 'utf8'), 'LOCAL_SECRET=keep\n');

  const prepRetry2 = runBackportV9ToV8({
    repoRoot: fxRetryIgn.workDir,
    configPath: fxRetryIgn.cfgPath,
    prepareOnly: true,
    outputDir: insidePrepareArt,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepRetry2.status, 'prepared-pr', 'Direct --prepare-only retry must replace its own artifact files');

  const extraInsideArt = path.join(insidePrepareArt, 'extra.txt');
  fs.writeFileSync(extraInsideArt, 'unrelated\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: insidePrepareArt,
        skipPush: true,
        skipBuildChecks: true,
      }),
    /Refusing to run with untracked files.*extra\.txt/,
  );
  assert.equal(fs.existsSync(extraInsideArt), true);
  assert.equal(fs.existsSync(path.join(insidePrepareArt, 'result.json')), true);
  fs.rmSync(extraInsideArt, { force: true });

  // Failed publish validation after git apply --index must clean staged patch while preserving inside artifactDir
  const pubFloorClone = path.join(dirRetryIgn, 'publish-floor-clone');
  runGit(['clone', fxRetryIgn.remoteDir, pubFloorClone]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: pubFloorClone });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: pubFloorClone });
  runGit(['checkout', 'v8'], { cwd: pubFloorClone });
  const v8FloorSha = runGit(['rev-parse', 'origin/v8'], { cwd: fxRetryIgn.workDir }).trim();
  // Create a tag >= prepared 8.54.4 version on v8 commit so assertPreparedTargetFresh throws after git apply --index
  runGit(['tag', '8.54.4', v8FloorSha], { cwd: fxRetryIgn.workDir });
  runGit(['push', 'origin', 'refs/tags/8.54.4'], { cwd: fxRetryIgn.workDir });
  const pubInsideArt = path.join(pubFloorClone, 'art-inside');
  fs.cpSync(insidePrepareArt, pubInsideArt, { recursive: true });
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: pubFloorClone,
        artifactDir: pubInsideArt,
        configPath: fxRetryIgn.cfgPath,
        skipPush: true,
      }),
    /Prepared version .* is not strictly higher than current/,
  );
  assert.equal(runGit(['status', '--porcelain', '--untracked-files=no'], { cwd: pubFloorClone }).trim(), '', 'Staged patch must be cleaned on publish validation failure');
  assert.equal(fs.existsSync(path.join(pubInsideArt, 'result.json')), true, 'Artifact directory inside checkout must be preserved on validation failure');

  const savedPrepareArt = path.join(dirRetryIgn, 'saved-artifacts');
  fs.cpSync(insidePrepareArt, savedPrepareArt, { recursive: true });
  fs.rmSync(insidePrepareArt, { recursive: true, force: true });

  // Unrecognized result.json, standalone candidate.patch, or dangling symlink must be rejected WITHOUT deletion
  const fakeToolArt = path.join(fxRetryIgn.workDir, 'other-tool-art');
  fs.mkdirSync(fakeToolArt, { recursive: true });
  const fakeResultPath = path.join(fakeToolArt, 'result.json');
  fs.writeFileSync(fakeResultPath, '{"tool":"other-report","ok":true}\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: fakeToolArt,
        skipPush: true,
        skipBuildChecks: true,
      }),
    /Refusing to overwrite unrecognized files in output directory/,
  );
  assert.equal(fs.readFileSync(fakeResultPath, 'utf8'), '{"tool":"other-report","ok":true}\n');
  fs.rmSync(fakeToolArt, { recursive: true, force: true });

  const soloPatchDir = path.join(fxRetryIgn.workDir, 'solo-patch-art');
  fs.mkdirSync(soloPatchDir, { recursive: true });
  const soloPatchPath = path.join(soloPatchDir, 'candidate.patch');
  fs.writeFileSync(soloPatchPath, 'keep my manual patch\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: soloPatchDir,
        skipPush: true,
        skipBuildChecks: true,
      }),
    /Refusing to overwrite unrecognized files in output directory/,
  );
  assert.equal(fs.readFileSync(soloPatchPath, 'utf8'), 'keep my manual patch\n');
  fs.rmSync(soloPatchDir, { recursive: true, force: true });

  const danglingArtDir = path.join(fxRetryIgn.workDir, 'dangling-art');
  fs.mkdirSync(danglingArtDir, { recursive: true });
  const danglingResultLink = path.join(danglingArtDir, 'result.json');
  fs.symlinkSync(path.join(dirRetryIgn, 'nonexistent-target.json'), danglingResultLink);
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: danglingArtDir,
        skipPush: true,
        skipBuildChecks: true,
      }),
    /Refusing to overwrite unrecognized files in output directory/,
  );
  assert.equal(fs.lstatSync(danglingResultLink).isSymbolicLink(), true);
  fs.rmSync(danglingArtDir, { recursive: true, force: true });

  // Ignored file and directory on main whose ignore rules are absent on v8 must abort cleanly before staging/cleaning
  fs.rmSync(path.join(fxRetryIgn.workDir, '.env.local'), { force: true });
  runGit(['checkout', 'main'], { cwd: fxRetryIgn.workDir });
  fxRetryIgn.write('.gitignore', 'node_modules/\nscratch.txt\nscratch-dir/\n');
  runGit(['add', '.gitignore'], { cwd: fxRetryIgn.workDir });
  runGit(['commit', '-m', 'chore(main): ignore scratch.txt and scratch-dir'], { cwd: fxRetryIgn.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxRetryIgn.workDir });
  const scratchPath = path.join(fxRetryIgn.workDir, 'scratch.txt');
  fs.writeFileSync(scratchPath, 'main ignored scratch\n');
  const scratchDirPath = path.join(fxRetryIgn.workDir, 'scratch-dir');
  fs.mkdirSync(scratchDirPath, { recursive: true });
  const scratchDirFilePath = path.join(scratchDirPath, 'note.txt');
  fs.writeFileSync(scratchDirFilePath, 'main ignored dir note\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: path.join(dirRetryIgn, 'art-scratch-exposed'),
        skipPush: true,
        skipBuildChecks: true,
      }),
    /exposed previously ignored local files as untracked.*scratch/,
  );
  assert.equal(fs.readFileSync(scratchPath, 'utf8'), 'main ignored scratch\n');
  assert.equal(fs.readFileSync(scratchDirFilePath, 'utf8'), 'main ignored dir note\n');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxRetryIgn.workDir }).trim(), 'main');

  // Same-branch tip preservation: if starting HEAD is already the candidate backport branch, failed switch must restore its tip
  const retryCandidateSha = runGit(
    ['log', '-1', '--grep=retry and ignored safety', '--format=%H', 'origin/main'],
    { cwd: fxRetryIgn.workDir },
  ).trim();
  assert.ok(VALID_SHA_RE.test(retryCandidateSha));
  const sameBranchName = `backport/v9-to-v8-${retryCandidateSha.slice(0, 8)}`;
  const sameBranchTip = runGit(['rev-parse', 'HEAD'], { cwd: fxRetryIgn.workDir }).trim();
  runGit(['checkout', '-B', sameBranchName], { cwd: fxRetryIgn.workDir });
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxRetryIgn.workDir,
        configPath: fxRetryIgn.cfgPath,
        prepareOnly: true,
        outputDir: path.join(dirRetryIgn, 'art-scratch-same-branch'),
        skipPush: true,
        skipBuildChecks: true,
      }),
    /exposed previously ignored local files as untracked.*scratch/,
  );
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxRetryIgn.workDir }).trim(), sameBranchName);
  assert.equal(runGit(['rev-parse', 'HEAD'], { cwd: fxRetryIgn.workDir }).trim(), sameBranchTip);
  assert.equal(fs.readFileSync(scratchPath, 'utf8'), 'main ignored scratch\n');
  runGit(['checkout', 'main'], { cwd: fxRetryIgn.workDir });
  runGit(['branch', '-D', sameBranchName], { cwd: fxRetryIgn.workDir });
  fs.rmSync(scratchPath, { force: true });
  fs.rmSync(scratchDirPath, { recursive: true, force: true });

  // git commit failure (missing git identity) during publishPreparedBackport must roll back staged patch while preserving artifactDir
  const pubCommitFailClone = path.join(dirRetryIgn, 'publish-commit-fail-clone');
  runGit(['clone', fxRetryIgn.remoteDir, pubCommitFailClone]);
  runGit(['config', 'user.name', ''], { cwd: pubCommitFailClone });
  runGit(['config', 'user.email', ''], { cwd: pubCommitFailClone });
  runGit(['checkout', 'v8'], { cwd: pubCommitFailClone });
  runGit(['tag', '-d', '8.54.4'], { cwd: pubCommitFailClone });
  const commitFailArt = path.join(pubCommitFailClone, 'commit-fail-art');
  fs.cpSync(savedPrepareArt, commitFailArt, { recursive: true });
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: pubCommitFailClone,
        artifactDir: commitFailArt,
        configPath: fxRetryIgn.cfgPath,
        skipRemoteFetch: true,
        skipPush: true,
      }),
    /Command failed: git .*commit|Author identity unknown|empty ident name/,
  );
  assert.equal(
    runGit(['status', '--porcelain', '--untracked-files=no'], { cwd: pubCommitFailClone }).trim(),
    '',
    'git commit failure must roll back staged patch',
  );
  assert.equal(
    fs.existsSync(path.join(commitFailArt, 'result.json')),
    true,
    'artifactDir must stay intact after commit rollback',
  );

  // rollbackStagedPublish failure (held index.lock) must report both primary and rollback errors without deleting lock
  const heldLockPath = path.join(pubCommitFailClone, '.git', 'index.lock');
  fs.writeFileSync(heldLockPath, 'held by another git process\n');
  try {
    assert.throws(
      () => rollbackStagedPublish(pubCommitFailClone, 'v8', new Error('version floor failed')),
      (err) => {
        const msg = String(err?.message || '');
        return (
          msg.includes('version floor failed') &&
          msg.includes('rollback via git reset --hard v8 failed; the patch may still be staged')
        );
      },
    );
    assert.equal(fs.existsSync(heldLockPath), true, 'rollbackStagedPublish must not delete index.lock owned elsewhere');
  } finally {
    fs.rmSync(heldLockPath, { force: true });
  }

  // Thrown error during validateStagedDiff must also roll back staged patch before commit
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: pubCommitFailClone });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: pubCommitFailClone });
  runGit(['apply', '--index', '--binary', path.join(commitFailArt, 'candidate.patch')], { cwd: pubCommitFailClone });
  const pubBaseV8Sha = runGit(['rev-parse', 'v8'], { cwd: pubCommitFailClone }).trim();
  assert.throws(
    () =>
      commitPushAndOpenPr({
        repoRoot: pubCommitFailClone,
        baseRef: pubBaseV8Sha,
        targetBranch: 'v8',
        branchName: sameBranchName,
        sha: retryCandidateSha,
        method: 'cherry-pick',
        commitMsg: 'chore(backport): test validateStagedDiff throw rollback',
        protectedPaths: [],
        allowRootLockfile: false,
        stageAll: false,
        dryRun: false,
        skipPush: true,
        validateDiff: () => {
          throw new Error('simulated ENOBUFS in validateStagedDiff');
        },
      }),
    /simulated ENOBUFS in validateStagedDiff/,
  );
  assert.equal(
    runGit(['status', '--porcelain', '--untracked-files=no'], { cwd: pubCommitFailClone }).trim(),
    '',
    'validateStagedDiff exception must roll back staged patch',
  );
  assert.equal(
    fs.existsSync(path.join(commitFailArt, 'result.json')),
    true,
    'artifactDir must stay intact after validateStagedDiff rollback',
  );

  // Worktree-locked candidate branch failure (requiring reset on Git 2.43+) after commit must restore starting branch without touching other worktree
  const lockedWorktreeDir = path.join(dirRetryIgn, 'locked-branch-worktree');
  runGit(['worktree', 'add', '-B', sameBranchName, lockedWorktreeDir, 'main'], { cwd: fxRetryIgn.workDir });
  try {
    const lockedWorktreeBefore = runGit(['rev-parse', 'HEAD'], { cwd: lockedWorktreeDir }).trim();
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxRetryIgn.workDir,
          configPath: fxRetryIgn.cfgPath,
          prepareOnly: false,
          skipPush: true,
          skipBuildChecks: true,
        }),
      /already used by worktree|already checked out at|cannot force update|git .* failed|Command failed: git/,
    );
    assert.equal(
      runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxRetryIgn.workDir }).trim(),
      'main',
      'Caller checkout must be restored to starting branch when candidate branch switch fails',
    );
    assert.equal(runGit(['status', '--porcelain'], { cwd: fxRetryIgn.workDir }).trim(), '');
    assert.equal(runGit(['rev-parse', 'HEAD'], { cwd: lockedWorktreeDir }).trim(), lockedWorktreeBefore);
  } finally {
    tryRunGit(['worktree', 'remove', '--force', lockedWorktreeDir], { cwd: fxRetryIgn.workDir });
    tryRunGit(['worktree', 'prune'], { cwd: fxRetryIgn.workDir });
    tryRunGit(['branch', '-D', sameBranchName], { cwd: fxRetryIgn.workDir });
  }

  // Direct rollback (stageAll: true) failure must preserve primary pre-commit error and report rollback failure
  runGit(['checkout', '--detach', pubBaseV8Sha], { cwd: pubCommitFailClone });
  try {
    assert.throws(
      () =>
        commitPushAndOpenPr({
          repoRoot: pubCommitFailClone,
          baseRef: pubBaseV8Sha,
          targetBranch: 'v8',
          branchName: sameBranchName,
          sha: retryCandidateSha,
          method: 'cherry-pick',
          commitMsg: 'chore(backport): test direct rollback failure',
          protectedPaths: [],
          allowRootLockfile: false,
          stageAll: true,
          dryRun: false,
          skipPush: true,
          validateDiff: () => {
            fs.writeFileSync(heldLockPath, 'held by another git process\n');
            throw new Error('simulated ENOBUFS direct');
          },
        }),
      (err) => {
        const msg = String(err?.message || '');
        return (
          msg.includes('simulated ENOBUFS direct') &&
          msg.includes('direct rollback via resetBranchToBase') &&
          msg.includes('may still be staged')
        );
      },
    );
    assert.equal(fs.existsSync(heldLockPath), true, 'direct rollback failure must not delete index.lock owned elsewhere');
  } finally {
    fs.rmSync(heldLockPath, { force: true });
    runGit(['checkout', 'v8'], { cwd: pubCommitFailClone });
  }

  // Detached candidate preparation + restoreStartingHead must never rewind an externally advanced starting branch
  const dirAdv = path.join(dirRetryIgn, 'advance-starting-branch-repo');
  fs.mkdirSync(dirAdv, { recursive: true });
  const fxAdv = createFixtureRepo(dirAdv);
  const v8TipAdv = runGit(['rev-parse', 'v8'], { cwd: fxAdv.workDir }).trim();
  runGit(['checkout', 'main'], { cwd: fxAdv.workDir });
  const tipAdvA = runGit(['rev-parse', 'HEAD'], { cwd: fxAdv.workDir }).trim();
  fxAdv.write('src/adv.ts', 'export const adv = 2;\n');
  runGit(['add', 'src/adv.ts'], { cwd: fxAdv.workDir });
  runGit(['commit', '-m', 'feat: external advance B'], { cwd: fxAdv.workDir });
  const tipAdvB = runGit(['rev-parse', 'HEAD'], { cwd: fxAdv.workDir }).trim();
  runGit(['update-ref', 'refs/heads/main', tipAdvA], { cwd: fxAdv.workDir });
  runGit(['checkout', '--no-overwrite-ignore', '--detach', v8TipAdv], { cwd: fxAdv.workDir });
  runGit(['update-ref', 'refs/heads/main', tipAdvB], { cwd: fxAdv.workDir });
  runGit(['reset', '--hard', v8TipAdv], { cwd: fxAdv.workDir });
  const restoreAdvanced = restoreStartingHead(fxAdv.workDir, { branch: 'main', sha: tipAdvA });
  assert.equal(restoreAdvanced.ok, true);
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxAdv.workDir }).trim(), 'main');
  assert.equal(
    runGit(['rev-parse', 'main'], { cwd: fxAdv.workDir }).trim(),
    tipAdvB,
    'restoreStartingHead must reattach to main without rewinding external advance B',
  );

  const failedRestore = restoreStartingHead(fxAdv.workDir, { branch: 'nonexistent-branch-for-failure', sha: tipAdvA });
  assert.equal(failedRestore.ok, false);
  assert.ok(failedRestore.error && failedRestore.error.length > 0);

  // Prepare-only checkout restoration failures (competing worktree) must report error while preserving artifact/error details
  const dirPrepRestore = path.join(dirRetryIgn, 'prepare-only-restore-fail-repo');
  fs.mkdirSync(dirPrepRestore, { recursive: true });
  const fxPrepRestore = createFixtureRepo(dirPrepRestore);
  runGit(['checkout', 'main'], { cwd: fxPrepRestore.workDir });
  fxPrepRestore.write('src/prep-restore.ts', 'export const prepRestore = 1;\n');
  runGit(['add', 'src/prep-restore.ts'], { cwd: fxPrepRestore.workDir });
  runGit(['commit', '-m', 'feat(web): commit for prepare-only restore failure tests'], { cwd: fxPrepRestore.workDir });
  const candPrepRestoreSha = runGit(['rev-parse', 'HEAD'], { cwd: fxPrepRestore.workDir }).trim();
  const candPrepRestoreBranch = `backport/v9-to-v8-${candPrepRestoreSha.slice(0, 8)}`;
  runGit(['push', 'origin', 'main'], { cwd: fxPrepRestore.workDir });

  const scrubPrepRestoreWorkDir = () => {
    tryRunGit(['worktree', 'prune'], { cwd: fxPrepRestore.workDir });
    tryResetBranchToBase(fxPrepRestore.workDir, 'origin/v8');
    runGit(['checkout', 'main'], { cwd: fxPrepRestore.workDir });
    tryRunGit(['reset', '--hard', 'HEAD'], { cwd: fxPrepRestore.workDir });
  };

  // Subtest A: prepared-PR path fails restoreStartingHead because competing worktree checked out main while detached at v8
  const competingWtPr = path.join(dirPrepRestore, 'competing-wt-pr');
  const artRestorePr = path.join(dirPrepRestore, 'art-restore-pr');
  let prepRestorePrRes;
  try {
    prepRestorePrRes = runBackportV9ToV8({
      repoRoot: fxPrepRestore.workDir,
      configPath: fxPrepRestore.cfgPath,
      prepareOnly: true,
      outputDir: artRestorePr,
      skipPush: true,
      skipBuildChecks: true,
      validateStagedDiff: (args) => {
        runGit(['worktree', 'add', competingWtPr, 'main'], { cwd: fxPrepRestore.workDir });
        return validateStagedDiff(args);
      },
    });
    assert.equal(prepRestorePrRes.status, 'prepared-pr-recovery-failed');
    assert.equal(prepRestorePrRes.hasArtifact, true);
    assert.equal(prepRestorePrRes.fatalError, undefined);
    assert.match(
      prepRestorePrRes.recoveryError || '',
      /Prepared backport artifact for .*failed to restore starting checkout main:/,
    );
    const prPayload = JSON.parse(fs.readFileSync(path.join(artRestorePr, 'result.json'), 'utf8'));
    assert.equal(prPayload.pr?.sha, candPrepRestoreSha);
    assert.equal(prPayload.patchFile, 'candidate.patch');
    assert.equal(prPayload.issue, null);
    assert.equal(prPayload.fatalError, null);
    assert.match(
      prPayload.recoveryError || '',
      /Prepared backport artifact for .*failed to restore starting checkout main:/,
    );
    const prPatchText = fs.readFileSync(path.join(artRestorePr, 'candidate.patch'), 'utf8');
    assert.match(prPatchText, /src\/prep-restore\.ts/);
    assert.equal(runGit(['status', '--porcelain'], { cwd: fxPrepRestore.workDir }).trim(), '');
    assert.equal(tryRunGit(['symbolic-ref', '--short', '-q', 'HEAD'], { cwd: fxPrepRestore.workDir }).ok, false);
    assert.equal(
      runGit(['rev-parse', 'HEAD'], { cwd: fxPrepRestore.workDir }).trim(),
      runGit(['rev-parse', 'origin/v8'], { cwd: fxPrepRestore.workDir }).trim(),
    );
  } finally {
    tryRunGit(['worktree', 'remove', '--force', competingWtPr], { cwd: fxPrepRestore.workDir });
    scrubPrepRestoreWorkDir();
  }

  // Publish on the preserved artifact must succeed independently of preparation checkout recovery, while fatalError still blocks
  const openPrPublishRes = publishPreparedBackport({
    repoRoot: fxPrepRestore.workDir,
    artifactDir: artRestorePr,
    configPath: fxPrepRestore.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    findOpenPr: () => ({ number: 999, headRefName: 'backport/v9-to-v8-other' }),
  });
  assert.deepEqual(openPrPublishRes, { status: 'open-pr-exists', prNumber: '999', createdPrs: [] });
  assert.equal(
    tryRunGit(['rev-parse', '--verify', candPrepRestoreBranch], { cwd: fxPrepRestore.workDir }).ok,
    false,
    'open-pr-exists early return must not create the backport branch',
  );
  const createdPublishRes = publishPreparedBackport({
    repoRoot: fxPrepRestore.workDir,
    artifactDir: artRestorePr,
    configPath: fxPrepRestore.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
  });
  assert.equal(createdPublishRes.status, 'created-pr');
  assert.equal(tryRunGit(['rev-parse', '--verify', candPrepRestoreBranch], { cwd: fxPrepRestore.workDir }).ok, true);
  assert.match(
    runGit(['show', `${candPrepRestoreBranch}:src/prep-restore.ts`], { cwd: fxPrepRestore.workDir }),
    /prepRestore = 1/,
  );
  scrubPrepRestoreWorkDir();
  runGit(['branch', '-D', candPrepRestoreBranch], { cwd: fxPrepRestore.workDir });
  scrubPrepRestoreWorkDir();

  const artFatalOpenPr = path.join(dirPrepRestore, 'art-fatal-open-pr');
  fs.cpSync(artRestorePr, artFatalOpenPr, { recursive: true });
  const fatalOpenPrPayload = JSON.parse(fs.readFileSync(path.join(artFatalOpenPr, 'result.json'), 'utf8'));
  fatalOpenPrPayload.fatalError = 'Simulated publish-blocking fatal error';
  fs.writeFileSync(path.join(artFatalOpenPr, 'result.json'), `${JSON.stringify(fatalOpenPrPayload, null, 2)}\n`);
  for (const openPrFinder of [
    () => ({ number: 999, headRefName: 'backport/v9-to-v8-other' }),
    undefined,
  ]) {
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: fxPrepRestore.workDir,
          artifactDir: artFatalOpenPr,
          configPath: fxPrepRestore.cfgPath,
          skipRemoteFetch: true,
          skipPush: true,
          ...(openPrFinder ? { findOpenPr: openPrFinder } : {}),
        }),
      /Refusing to publish PR artifact with publish-blocking fatalError:.*Simulated publish-blocking fatal error/,
    );
    assert.equal(
      tryRunGit(['rev-parse', '--verify', candPrepRestoreBranch], { cwd: fxPrepRestore.workDir }).ok,
      false,
      'conflicting pr + fatalError artifact must be rejected before creating the candidate branch',
    );
  }

  // Subtest B: validation-failure path fails restoreStartingHead and reports both original error and checkout failure
  const competingWtVal = path.join(dirPrepRestore, 'competing-wt-val');
  const artRestoreVal = path.join(dirPrepRestore, 'art-restore-val');
  try {
    const prepRestoreValRes = runBackportV9ToV8({
      repoRoot: fxPrepRestore.workDir,
      configPath: fxPrepRestore.cfgPath,
      prepareOnly: true,
      outputDir: artRestoreVal,
      skipPush: true,
      skipBuildChecks: true,
      validateStagedDiff: () => {
        runGit(['worktree', 'add', competingWtVal, 'main'], { cwd: fxPrepRestore.workDir });
        return { ok: false, error: 'Simulated final staged diff rejection' };
      },
    });
    assert.equal(prepRestoreValRes.status, 'prepared-error');
    assert.equal(prepRestoreValRes.hasArtifact, true);
    const valPayload = JSON.parse(fs.readFileSync(path.join(artRestoreVal, 'result.json'), 'utf8'));
    assert.equal(valPayload.pr, null);
    assert.equal(fs.existsSync(path.join(artRestoreVal, 'candidate.patch')), false);
    assert.match(valPayload.fatalError || '', /Simulated final staged diff rejection/);
    assert.match(valPayload.fatalError || '', /failed to restore starting checkout main:/);
    assert.match(valPayload.issue?.body || '', /Simulated final staged diff rejection/);
    assert.match(valPayload.issue?.body || '', /failed to restore starting checkout `main`/);
  } finally {
    tryRunGit(['worktree', 'remove', '--force', competingWtVal], { cwd: fxPrepRestore.workDir });
    scrubPrepRestoreWorkDir();
  }

  // Subtest C: validation failure must still write result.json when recovery reset fails (index.lock)
  const heldLockResetVal = path.join(fxPrepRestore.workDir, '.git', 'index.lock');
  const artResetValFail = path.join(dirPrepRestore, 'art-reset-val-fail');
  try {
    const prepResetValRes = runBackportV9ToV8({
      repoRoot: fxPrepRestore.workDir,
      configPath: fxPrepRestore.cfgPath,
      prepareOnly: true,
      outputDir: artResetValFail,
      skipPush: true,
      skipBuildChecks: true,
      validateStagedDiff: () => {
        fs.writeFileSync(heldLockResetVal, 'held by another git process\n');
        return { ok: false, error: 'Simulated final staged diff rejection' };
      },
    });
    assert.equal(prepResetValRes.status, 'prepared-error');
    assert.equal(prepResetValRes.hasArtifact, true);
    assert.match(
      prepResetValRes.recoveryError || '',
      /reset to .* failed; checkout was not restored to main:/,
    );
    const resetValPayload = JSON.parse(fs.readFileSync(path.join(artResetValFail, 'result.json'), 'utf8'));
    assert.equal(resetValPayload.pr, null);
    assert.equal(fs.existsSync(path.join(artResetValFail, 'candidate.patch')), false);
    assert.equal(fs.existsSync(heldLockResetVal), true);
    assert.match(
      resetValPayload.recoveryError || '',
      /reset to .* failed; checkout was not restored to main:/,
    );
    assert.match(resetValPayload.fatalError || '', /Simulated final staged diff rejection/);
    assert.match(
      resetValPayload.fatalError || '',
      /recovery stopped: reset to .* failed; checkout was not restored to main:/,
    );
    assert.match(resetValPayload.issue?.body || '', /Simulated final staged diff rejection/);
    assert.match(
      resetValPayload.issue?.body || '',
      /Recovery stopped: reset to `.*` failed; checkout was not restored to `main`:/,
    );
  } finally {
    fs.rmSync(heldLockResetVal, { force: true });
    scrubPrepRestoreWorkDir();
  }

  // Subtest D: prepared-PR path must preserve artifact and report recoveryError separately when post-prepare reset fails (index.lock)
  const heldLockResetPr = path.join(fxPrepRestore.workDir, '.git', 'index.lock');
  const artResetPrFail = path.join(dirPrepRestore, 'art-reset-pr-fail');
  try {
    const prepResetPrRes = runBackportV9ToV8({
      repoRoot: fxPrepRestore.workDir,
      configPath: fxPrepRestore.cfgPath,
      prepareOnly: true,
      outputDir: artResetPrFail,
      skipPush: true,
      skipBuildChecks: true,
      validateStagedDiff: (args) => {
        const check = validateStagedDiff(args);
        if (check.ok) {
          fs.writeFileSync(heldLockResetPr, 'held by another git process\n');
        }
        return check;
      },
    });
    assert.equal(prepResetPrRes.status, 'prepared-pr-recovery-failed');
    assert.equal(prepResetPrRes.hasArtifact, true);
    assert.equal(prepResetPrRes.fatalError, undefined);
    const resetPrPayload = JSON.parse(fs.readFileSync(path.join(artResetPrFail, 'result.json'), 'utf8'));
    assert.equal(resetPrPayload.pr?.sha, candPrepRestoreSha);
    assert.equal(resetPrPayload.patchFile, 'candidate.patch');
    assert.equal(resetPrPayload.issue, null);
    assert.equal(resetPrPayload.fatalError, null);
    assert.equal(fs.existsSync(heldLockResetPr), true);
    assert.match(
      resetPrPayload.recoveryError || '',
      /Prepared backport artifact for .*reset to .* failed and checkout was not restored to main:/,
    );
    assert.match(fs.readFileSync(path.join(artResetPrFail, 'candidate.patch'), 'utf8'), /src\/prep-restore\.ts/);
  } finally {
    fs.rmSync(heldLockResetPr, { force: true });
    scrubPrepRestoreWorkDir();
  }

  // Subtest E1: thrown capturePreparedPatch must reset and restore starting checkout while preserving the error
  const artCaptureThrow = path.join(dirPrepRestore, 'art-capture-throw');
  const captureThrowRes = runBackportV9ToV8({
    repoRoot: fxPrepRestore.workDir,
    configPath: fxPrepRestore.cfgPath,
    prepareOnly: true,
    outputDir: artCaptureThrow,
    skipPush: true,
    skipBuildChecks: true,
    capturePreparedPatch: () => {
      throw new Error('git diff --binary ENOBUFS');
    },
  });
  assert.equal(captureThrowRes.status, 'prepared-error');
  assert.equal(captureThrowRes.hasArtifact, true);
  assert.equal(captureThrowRes.recoveryError, undefined);
  const captureThrowPayload = JSON.parse(fs.readFileSync(path.join(artCaptureThrow, 'result.json'), 'utf8'));
  assert.equal(captureThrowPayload.pr, null);
  assert.equal(fs.existsSync(path.join(artCaptureThrow, 'candidate.patch')), false);
  assert.match(captureThrowPayload.fatalError || '', /Prepared patch capture failed.*git diff --binary ENOBUFS/);
  assert.equal(captureThrowPayload.recoveryError, undefined);
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxPrepRestore.workDir }).trim(), 'main');
  assert.equal(runGit(['status', '--porcelain'], { cwd: fxPrepRestore.workDir }).trim(), '');

  // Subtest E2: thrown validateStagedDiff with held index.lock must preserve original error and report recovery stopped
  const artValThrowLock = path.join(dirPrepRestore, 'art-val-throw-lock');
  const heldLockValThrow = path.join(fxPrepRestore.workDir, '.git', 'index.lock');
  try {
    const valThrowRes = runBackportV9ToV8({
      repoRoot: fxPrepRestore.workDir,
      configPath: fxPrepRestore.cfgPath,
      prepareOnly: true,
      outputDir: artValThrowLock,
      skipPush: true,
      skipBuildChecks: true,
      validateStagedDiff: () => {
        fs.writeFileSync(heldLockValThrow, 'held during thrown validator\n');
        throw new Error('Validator crashed unexpectedly');
      },
    });
    assert.equal(valThrowRes.status, 'prepared-error');
    assert.equal(valThrowRes.hasArtifact, true);
    assert.match(valThrowRes.recoveryError || '', /reset to .* failed; checkout was not restored to main:/);
    const valThrowPayload = JSON.parse(fs.readFileSync(path.join(artValThrowLock, 'result.json'), 'utf8'));
    assert.match(valThrowPayload.fatalError || '', /Validator crashed unexpectedly/);
    assert.match(valThrowPayload.fatalError || '', /recovery stopped: reset to .* failed; checkout was not restored to main:/);
    assert.match(valThrowPayload.recoveryError || '', /reset to .* failed; checkout was not restored to main:/);
    assert.equal(fs.existsSync(heldLockValThrow), true);
  } finally {
    fs.rmSync(heldLockValThrow, { force: true });
    scrubPrepRestoreWorkDir();
  }

  // Subtest F: tryResetBranchToBase must clean ordinary untracked dirs but refuse checkout reuse when a nested Git repo remains
  const ordUntrackedFile = path.join(fxPrepRestore.workDir, 'tmp-gen', 'out.txt');
  fs.mkdirSync(path.dirname(ordUntrackedFile), { recursive: true });
  fs.writeFileSync(ordUntrackedFile, 'temp build output\n');
  const ordCleanRes = tryResetBranchToBase(fxPrepRestore.workDir, 'HEAD');
  assert.equal(ordCleanRes.ok, true);
  assert.equal(fs.existsSync(path.join(fxPrepRestore.workDir, 'tmp-gen')), false);

  const nestedRepoDir = path.join(fxPrepRestore.workDir, 'nested-build-repo');
  try {
    fs.mkdirSync(nestedRepoDir, { recursive: true });
    runGit(['init'], { cwd: nestedRepoDir });
    const nestedResetRes = tryResetBranchToBase(fxPrepRestore.workDir, 'HEAD');
    assert.equal(nestedResetRes.ok, false);
    assert.match(nestedResetRes.error || '', /nested-build-repo\//);
    assert.match(nestedResetRes.error || '', /refusing to reuse checkout/);
    assert.equal(fs.existsSync(path.join(nestedRepoDir, '.git')), true);
  } finally {
    fs.rmSync(nestedRepoDir, { recursive: true, force: true });
    scrubPrepRestoreWorkDir();
  }

  // Subtest E3a: unstaging index after write-tree must still validate and capture the immutable staged tree
  const artImmutableTree = path.join(dirPrepRestore, 'art-immutable-tree');
  const immutableTreeRes = runBackportV9ToV8({
    repoRoot: fxPrepRestore.workDir,
    configPath: fxPrepRestore.cfgPath,
    prepareOnly: true,
    outputDir: artImmutableTree,
    skipPush: true,
    skipBuildChecks: true,
    validateStagedDiff: (args) => {
      runGit(['reset', 'HEAD'], { cwd: fxPrepRestore.workDir });
      return validateStagedDiff(args);
    },
  });
  assert.equal(immutableTreeRes.status, 'prepared-pr');
  assert.equal(immutableTreeRes.hasArtifact, true);
  const immPatch = fs.readFileSync(path.join(artImmutableTree, 'candidate.patch'), 'utf8');
  assert.match(immPatch, /src\/prep-restore\.ts/);

  // Subtest E3b: zero-byte patch capture must be rejected and recovered rather than reporting a prepared PR
  const artEmptyCapture = path.join(dirPrepRestore, 'art-empty-capture');
  const emptyCaptureRes = runBackportV9ToV8({
    repoRoot: fxPrepRestore.workDir,
    configPath: fxPrepRestore.cfgPath,
    prepareOnly: true,
    outputDir: artEmptyCapture,
    skipPush: true,
    skipBuildChecks: true,
    capturePreparedPatch: () => Buffer.alloc(0),
  });
  assert.equal(emptyCaptureRes.status, 'prepared-error');
  assert.equal(emptyCaptureRes.hasArtifact, true);
  const emptyCapPayload = JSON.parse(fs.readFileSync(path.join(artEmptyCapture, 'result.json'), 'utf8'));
  assert.equal(emptyCapPayload.pr, null);
  assert.equal(fs.existsSync(path.join(artEmptyCapture, 'candidate.patch')), false);
  assert.match(
    emptyCapPayload.fatalError || '',
    /Prepared patch capture failed.*Captured prepared patch is empty \(0 bytes\)/,
  );
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxPrepRestore.workDir }).trim(), 'main');
  assert.equal(runGit(['status', '--porcelain'], { cwd: fxPrepRestore.workDir }).trim(), '');

  // Subtest G: non-UTF-8 Latin-1 file bytes must be preserved end-to-end across prepare and publish
  const dirLatin1 = path.join(dirRetryIgn, 'latin1-raw-bytes-repo');
  fs.mkdirSync(dirLatin1, { recursive: true });
  const fxLatin1 = createFixtureRepo(dirLatin1);
  runGit(['checkout', 'main'], { cwd: fxLatin1.workDir });
  const latin1Bytes = Buffer.from([0x63, 0x61, 0x66, 0xe9, 0x0a]);
  fs.mkdirSync(path.join(fxLatin1.workDir, 'src'), { recursive: true });
  fs.writeFileSync(path.join(fxLatin1.workDir, 'src', 'latin1.txt'), latin1Bytes);
  runGit(['add', 'src/latin1.txt'], { cwd: fxLatin1.workDir });
  runGit(['commit', '-m', 'feat(web): preserve raw latin1 bytes'], { cwd: fxLatin1.workDir });
  const latin1Sha = runGit(['rev-parse', 'HEAD'], { cwd: fxLatin1.workDir }).trim();
  const latin1Branch = `backport/v9-to-v8-${latin1Sha.slice(0, 8)}`;
  runGit(['push', 'origin', 'main'], { cwd: fxLatin1.workDir });

  const artLatin1 = path.join(dirLatin1, 'art-latin1');
  const latin1PrepRes = runBackportV9ToV8({
    repoRoot: fxLatin1.workDir,
    configPath: fxLatin1.cfgPath,
    prepareOnly: true,
    outputDir: artLatin1,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(latin1PrepRes.status, 'prepared-pr');
  const latin1PatchBuf = fs.readFileSync(path.join(artLatin1, 'candidate.patch'));
  assert.equal(latin1PatchBuf.includes(latin1Bytes), true, 'candidate.patch must preserve raw non-UTF-8 bytes');
  assert.equal(
    latin1PatchBuf.includes(Buffer.from([0xef, 0xbf, 0xbd])),
    false,
    'candidate.patch must not contain UTF-8 replacement characters',
  );
  const latin1PubRes = publishPreparedBackport({
    repoRoot: fxLatin1.workDir,
    artifactDir: artLatin1,
    configPath: fxLatin1.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
  });
  assert.equal(latin1PubRes.status, 'created-pr');
  const publishedLatin1 = runGit(['show', `${latin1Branch}:src/latin1.txt`], {
    cwd: fxLatin1.workDir,
    encoding: null,
  });
  assert.equal(Buffer.compare(publishedLatin1, latin1Bytes), 0, 'published tree must preserve exact non-UTF-8 bytes');

  // Subtest H: failed Codex creating an untracked nested Git repo must preserve Codex failure and refuse checkout reuse
  const dirCodexNested = path.join(dirRetryIgn, 'codex-nested-repo-cleanup');
  fs.mkdirSync(dirCodexNested, { recursive: true });
  const fxCodexNested = createFixtureRepo(dirCodexNested);
  runGit(['checkout', 'v8'], { cwd: fxCodexNested.workDir });
  fxCodexNested.write('src/plugin.ts', 'export const mode = "v8-nested";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxCodexNested.workDir });
  runGit(['commit', '-m', 'fix(v8): diverge for codex nested repo test'], { cwd: fxCodexNested.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxCodexNested.workDir });

  runGit(['checkout', 'main'], { cwd: fxCodexNested.workDir });
  fxCodexNested.write('src/plugin.ts', 'export const mode = "main-nested";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxCodexNested.workDir });
  runGit(['commit', '-m', 'fix(web): conflict for codex nested repo test'], { cwd: fxCodexNested.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxCodexNested.workDir });

  const nestedCodexBin = path.join(dirCodexNested, 'fake-codex-nested.mjs');
  fs.writeFileSync(
    nestedCodexBin,
    [
      '#!/usr/bin/env node',
      "import { execFileSync } from 'node:child_process';",
      "execFileSync('git', ['init', 'nested-codex-repo'], { stdio: 'inherit' });",
      "console.error('codex simulated failure with leftover nested repo');",
      'process.exit(1);',
    ].join('\n'),
    { mode: 0o755 },
  );
  const artCodexNested = path.join(dirCodexNested, 'art-codex-nested');
  const createdNestedGitDir = path.join(fxCodexNested.workDir, 'nested-codex-repo');
  try {
    const codexNestedRes = runBackportV9ToV8({
      repoRoot: fxCodexNested.workDir,
      configPath: fxCodexNested.cfgPath,
      prepareOnly: true,
      outputDir: artCodexNested,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: nestedCodexBin,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(codexNestedRes.status, 'prepared-error');
    assert.equal(codexNestedRes.hasArtifact, true);
    assert.match(codexNestedRes.recoveryError || '', /nested-codex-repo\//);
    const codexNestedPayload = JSON.parse(fs.readFileSync(path.join(artCodexNested, 'result.json'), 'utf8'));
    assert.equal(codexNestedPayload.pr, null);
    assert.match(codexNestedPayload.fatalError || '', /Codex failed for/);
    assert.match(codexNestedPayload.fatalError || '', /codex simulated failure with leftover nested repo/);
    assert.match(codexNestedPayload.fatalError || '', /nested-codex-repo\//);
    assert.match(codexNestedPayload.recoveryError || '', /nested-codex-repo\//);
    assert.match(codexNestedPayload.issue?.body || '', /codex simulated failure with leftover nested repo/);
    assert.match(codexNestedPayload.issue?.body || '', /nested-codex-repo\//);
    assert.equal(fs.existsSync(path.join(createdNestedGitDir, '.git')), true);
  } finally {
    fs.rmSync(createdNestedGitDir, { recursive: true, force: true });
  }

  // Subtest I: budget-exhausted verification with failed checkout cleanup must escalate instead of deferring
  const dirBudgetCleanup = path.join(dirRetryIgn, 'budget-cleanup-failure');
  fs.mkdirSync(dirBudgetCleanup, { recursive: true });
  const fxBudgetCleanup = createFixtureRepo(dirBudgetCleanup);
  fxBudgetCleanup.write('src/budget-cleanup.ts', 'export const budgetCleanup = true;\n');
  runGit(['add', 'src/budget-cleanup.ts'], { cwd: fxBudgetCleanup.workDir });
  runGit(['commit', '-m', 'feat(web): trigger build budget check with nested repo'], { cwd: fxBudgetCleanup.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxBudgetCleanup.workDir });

  const nestedBudgetDir = path.join(fxBudgetCleanup.workDir, 'nested-budget-repo');
  const fakeBudgetBunDir = path.join(dirBudgetCleanup, 'fake-bin');
  fs.mkdirSync(fakeBudgetBunDir, { recursive: true });
  const fakeBudgetBunJs = path.join(dirBudgetCleanup, 'fake-bun.mjs');
  fs.writeFileSync(
    fakeBudgetBunJs,
    [
      'import { execFileSync } from "node:child_process";',
      'import fs from "node:fs";',
      'const args = process.argv.slice(2);',
      'if (args[0] === "install") { fs.mkdirSync("node_modules", { recursive: true }); process.exit(0); }',
      'if (args[0] === "run" && args[1] === "build") { execFileSync("git", ["init", "nested-budget-repo"], { stdio: "inherit" }); process.exit(0); }',
      'process.exit(0);',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(fakeBudgetBunDir, 'bun'),
    `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeBudgetBunJs)} "$@"\n`,
    { mode: 0o755 },
  );

  const prevPathBudget = process.env.PATH || '';
  process.env.PATH = `${fakeBudgetBunDir}${path.delimiter}${prevPathBudget}`;
  try {
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxBudgetCleanup.workDir,
          configPath: fxBudgetCleanup.cfgPath,
          prepareOnly: false,
          skipPush: true,
          skipBuildChecks: false,
          now: () => (fs.existsSync(nestedBudgetDir) ? 600_000 : 1_000),
        }),
      (err) =>
        /exhausted workflow budget/.test(err?.message || '') && /nested-budget-repo\//.test(err?.message || ''),
    );
    assert.equal(fs.existsSync(path.join(nestedBudgetDir, '.git')), true);

    fs.rmSync(nestedBudgetDir, { recursive: true, force: true });
    fs.rmSync(path.join(fxBudgetCleanup.workDir, 'node_modules'), { recursive: true, force: true });
    runGit(['checkout', '-f', 'main'], { cwd: fxBudgetCleanup.workDir });
    runGit(['clean', '-fd'], { cwd: fxBudgetCleanup.workDir });

    const artBudgetPrep = path.join(dirBudgetCleanup, 'art-budget-cleanup');
    const prepBudgetRes = runBackportV9ToV8({
      repoRoot: fxBudgetCleanup.workDir,
      configPath: fxBudgetCleanup.cfgPath,
      prepareOnly: true,
      outputDir: artBudgetPrep,
      skipPush: true,
      skipBuildChecks: false,
      now: () => (fs.existsSync(nestedBudgetDir) ? 600_000 : 1_000),
    });
    assert.equal(prepBudgetRes.status, 'prepared-error');
    assert.equal(prepBudgetRes.hasArtifact, true);
    assert.match(prepBudgetRes.recoveryError || '', /nested-budget-repo\//);
    const budgetPayload = JSON.parse(fs.readFileSync(path.join(artBudgetPrep, 'result.json'), 'utf8'));
    assert.equal(budgetPayload.pr, null);
    assert.equal(budgetPayload.stateChanged, false);
    assert.match(budgetPayload.fatalError || '', /exhausted workflow budget/);
    assert.match(budgetPayload.fatalError || '', /nested-budget-repo\//);
    assert.match(budgetPayload.recoveryError || '', /nested-budget-repo\//);
    assert.match(budgetPayload.issue?.body || '', /exhausted workflow budget/);
    assert.match(budgetPayload.issue?.body || '', /nested-budget-repo\//);
    assert.equal(fs.existsSync(path.join(nestedBudgetDir, '.git')), true);

    // Also verify post-Codex verification budget exhaustion with failed checkout cleanup escalates instead of deferring
    const dirCodexBudget = path.join(dirRetryIgn, 'codex-budget-cleanup-failure');
    fs.mkdirSync(dirCodexBudget, { recursive: true });
    const fxCodexBudget = createFixtureRepo(dirCodexBudget);
    runGit(['checkout', 'v8'], { cwd: fxCodexBudget.workDir });
    fxCodexBudget.write('src/plugin.ts', 'export const mode = "v8-codex-budget";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxCodexBudget.workDir });
    runGit(['commit', '-m', 'fix(v8): diverge for codex budget cleanup test'], { cwd: fxCodexBudget.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxCodexBudget.workDir });

    runGit(['checkout', 'main'], { cwd: fxCodexBudget.workDir });
    fxCodexBudget.write('src/plugin.ts', 'export const mode = "main-codex-budget";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxCodexBudget.workDir });
    runGit(['commit', '-m', 'fix(web): conflict for codex budget cleanup test'], { cwd: fxCodexBudget.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxCodexBudget.workDir });

    const fakeCodexBudgetBin = path.join(dirCodexBudget, 'fake-codex-budget.mjs');
    fs.writeFileSync(
      fakeCodexBudgetBin,
      [
        '#!/usr/bin/env node',
        'import fs from "node:fs";',
        'fs.writeFileSync("src/plugin.ts", "export const mode = \\"adapted-codex-budget\\";\\n");',
        'console.log("BACKPORT_DECISION: BACKPORTED - adapted around conflict");',
      ].join('\n'),
      { mode: 0o755 },
    );
    const nestedCodexBudgetDir = path.join(fxCodexBudget.workDir, 'nested-budget-repo');
    try {
      assert.throws(
        () =>
          runBackportV9ToV8({
            repoRoot: fxCodexBudget.workDir,
            configPath: fxCodexBudget.cfgPath,
            prepareOnly: false,
            skipPush: true,
            skipBuildChecks: false,
            codexBin: fakeCodexBudgetBin,
            codexApiKey: 'test-openai-key',
            now: () => (fs.existsSync(nestedCodexBudgetDir) ? 600_000 : 1_000),
          }),
        (err) =>
          /exhausted workflow budget/.test(err?.message || '') && /nested-budget-repo\//.test(err?.message || ''),
      );
      assert.equal(fs.existsSync(path.join(nestedCodexBudgetDir, '.git')), true);
    } finally {
      fs.rmSync(nestedCodexBudgetDir, { recursive: true, force: true });
    }
  } finally {
    process.env.PATH = prevPathBudget;
    fs.rmSync(nestedBudgetDir, { recursive: true, force: true });
  }

  // Sibling addition inside an ignored directory must succeed while exact-match collision must abort before cherry-pick
  const dirSibling = path.join(dirRetryIgn, 'sibling-ignored-dir-repo');
  fs.mkdirSync(dirSibling, { recursive: true });
  const fxSib = createFixtureRepo(dirSibling);
  runGit(['checkout', 'v8'], { cwd: fxSib.workDir });
  fxSib.write('.gitignore', 'node_modules/\nscratch-dir/\n');
  runGit(['add', '.gitignore'], { cwd: fxSib.workDir });
  runGit(['commit', '-m', 'chore(v8): ignore scratch-dir'], { cwd: fxSib.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxSib.workDir });

  runGit(['checkout', 'main'], { cwd: fxSib.workDir });
  fxSib.write('scratch-dir/cand.txt', 'sibling-candidate-content\n');
  runGit(['add', 'scratch-dir/cand.txt'], { cwd: fxSib.workDir });
  runGit(['commit', '-m', 'feat(web): add sibling file inside ignored dir'], { cwd: fxSib.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxSib.workDir });

  runGit(['checkout', 'v8'], { cwd: fxSib.workDir });
  const sibLocalPath = path.join(fxSib.workDir, 'scratch-dir', 'local.txt');
  fs.mkdirSync(path.dirname(sibLocalPath), { recursive: true });
  fs.writeFileSync(sibLocalPath, 'sibling-local-keep\n');
  const sibArtDir = path.join(dirSibling, 'art-sibling');
  const sibPrep = runBackportV9ToV8({
    repoRoot: fxSib.workDir,
    configPath: fxSib.cfgPath,
    prepareOnly: true,
    outputDir: sibArtDir,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(sibPrep.status, 'prepared-pr');
  const sibPatch = fs.readFileSync(path.join(sibArtDir, 'candidate.patch'), 'utf8');
  assert.match(sibPatch, /scratch-dir\/cand\.txt/);
  assert.doesNotMatch(sibPatch, /scratch-dir\/local\.txt/);
  assert.equal(fs.readFileSync(sibLocalPath, 'utf8'), 'sibling-local-keep\n');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxSib.workDir }).trim(), 'v8');

  // Formatter/verification removing an ignore rule before final staging must abort without staging or deleting local file
  const dirFmtExpose = path.join(dirRetryIgn, 'formatter-expose-repo');
  fs.mkdirSync(dirFmtExpose, { recursive: true });
  const fxFmt = createFixtureRepo(dirFmtExpose);
  runGit(['checkout', 'v8'], { cwd: fxFmt.workDir });
  fxFmt.write('.gitignore', 'node_modules/\nscratch-dir/\n');
  runGit(['add', '.gitignore'], { cwd: fxFmt.workDir });
  runGit(['commit', '-m', 'chore(v8): ignore scratch-dir before formatter'], { cwd: fxFmt.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxFmt.workDir });

  runGit(['checkout', 'main'], { cwd: fxFmt.workDir });
  fxFmt.write('scratch-dir/cand.txt', 'sibling-from-main\n');
  runGit(['add', 'scratch-dir/cand.txt'], { cwd: fxFmt.workDir });
  runGit(['commit', '-m', 'feat(web): add sibling file for formatter expose test'], { cwd: fxFmt.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxFmt.workDir });

  runGit(['checkout', 'v8'], { cwd: fxFmt.workDir });
  const fmtLocalPath = path.join(fxFmt.workDir, 'scratch-dir', 'local.txt');
  fs.mkdirSync(path.dirname(fmtLocalPath), { recursive: true });
  fs.writeFileSync(fmtLocalPath, 'formatter-must-keep\n');
  const fakeBunDirFmt = path.join(dirFmtExpose, 'fake-bin');
  fs.mkdirSync(fakeBunDirFmt, { recursive: true });
  const fakeBunJsFmt = path.join(dirFmtExpose, 'fake-bun.mjs');
  fs.writeFileSync(
    fakeBunJsFmt,
    [
      'import fs from "node:fs";',
      'const args = process.argv.slice(2);',
      'if (args[0] === "install") { fs.mkdirSync("node_modules", { recursive: true }); process.exit(0); }',
      'if (args[0] === "run" && args[1] === "prettier" && args.includes("--write")) {',
      '  fs.writeFileSync(".gitignore", "node_modules/\\n");',
      '  process.exit(0);',
      '}',
      'process.exit(0);',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(fakeBunDirFmt, 'bun'),
    `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeBunJsFmt)} "$@"\n`,
    { mode: 0o755 },
  );
  const fmtArtDir = path.join(dirFmtExpose, 'art-fmt-expose');
  const prevPathFmt = process.env.PATH || '';
  process.env.PATH = `${fakeBunDirFmt}${path.delimiter}${prevPathFmt}`;
  try {
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxFmt.workDir,
          configPath: fxFmt.cfgPath,
          prepareOnly: true,
          outputDir: fmtArtDir,
          skipPush: true,
          skipBuildChecks: false,
        }),
      /Candidate changes exposed previously ignored local files as untracked.*scratch-dir\/local\.txt/,
    );
  } finally {
    process.env.PATH = prevPathFmt;
  }
  assert.equal(fs.readFileSync(fmtLocalPath, 'utf8'), 'formatter-must-keep\n');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxFmt.workDir }).trim(), 'v8');
  assert.equal(runGit(['status', '--porcelain'], { cwd: fxFmt.workDir }).trim(), '');
  assert.equal(fs.existsSync(path.join(fmtArtDir, 'candidate.patch')), false);

  // Exact-match collision on scratch.txt and scratch-dir/local.txt must reject before cherry-pick overwrites either file
  const dirCherryCollision = path.join(dirRetryIgn, 'cherry-collision-repo');
  fs.mkdirSync(dirCherryCollision, { recursive: true });
  const fxColl = createFixtureRepo(dirCherryCollision);
  runGit(['checkout', 'v8'], { cwd: fxColl.workDir });
  fxColl.write('.gitignore', 'node_modules/\nscratch.txt\nscratch-dir/\n');
  runGit(['add', '.gitignore'], { cwd: fxColl.workDir });
  runGit(['commit', '-m', 'chore(v8): ignore scratch paths'], { cwd: fxColl.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxColl.workDir });

  runGit(['checkout', 'main'], { cwd: fxColl.workDir });
  fxColl.write('scratch.txt', 'candidate-overwrite\n');
  fxColl.write('scratch-dir/local.txt', 'candidate-exact-dir-overwrite\n');
  runGit(['add', 'scratch.txt', 'scratch-dir/local.txt'], { cwd: fxColl.workDir });
  runGit(['commit', '-m', 'feat(web): add exact colliding ignored files'], { cwd: fxColl.workDir });
  runGit(['push', 'origin', 'main'], { cwd: fxColl.workDir });

  runGit(['checkout', 'v8'], { cwd: fxColl.workDir });
  const collScratchFile = path.join(fxColl.workDir, 'scratch.txt');
  const collScratchDirFile = path.join(fxColl.workDir, 'scratch-dir', 'local.txt');
  fs.writeFileSync(collScratchFile, 'local-ignored-keep\n');
  fs.mkdirSync(path.dirname(collScratchDirFile), { recursive: true });
  fs.writeFileSync(collScratchDirFile, 'local-dir-keep\n');
  assert.throws(
    () =>
      runBackportV9ToV8({
        repoRoot: fxColl.workDir,
        configPath: fxColl.cfgPath,
        prepareOnly: true,
        outputDir: path.join(dirCherryCollision, 'art-collision'),
        skipPush: true,
        skipBuildChecks: true,
      }),
    /colliding with pre-existing ignored local files.*scratch\.txt/,
  );
  assert.equal(fs.readFileSync(collScratchFile, 'utf8'), 'local-ignored-keep\n');
  assert.equal(fs.readFileSync(collScratchDirFile, 'utf8'), 'local-dir-keep\n');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fxColl.workDir }).trim(), 'v8');
  assert.equal(runGit(['status', '--porcelain'], { cwd: fxColl.workDir }).trim(), '');
}

function minimalCoreBackportWriteSelfTest(tmpRoot) {
  const dir = path.join(tmpRoot, 'core-write-guards');
  fs.mkdirSync(dir, { recursive: true });
  const fx = createFixtureRepo(dir);
  runGit(['checkout', 'main'], { cwd: fx.workDir });
  fx.write('src/core-write.ts', 'export const coreWrite = true;\n');
  runGit(['add', 'src/core-write.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'fix(web): core write guards'], { cwd: fx.workDir });
  const sha = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fx.workDir });

  const artifactDir = path.join(dir, 'artifact');
  const prepRes = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: artifactDir,
    skipPush: true,
    skipBuildChecks: true,
  });
  assert.equal(prepRes.status, 'prepared-pr');
  assert.equal(prepRes.hasArtifact, true);
  assert.ok(fs.existsSync(path.join(artifactDir, 'result.json')));
  assert.ok(fs.existsSync(path.join(artifactDir, 'candidate.patch')));

  const publishClone = path.join(dir, 'publish-clone');
  runGit(['clone', fx.remoteDir, publishClone]);
  runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishClone });
  runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishClone });
  const pubRes = publishPreparedBackport({
    repoRoot: publishClone,
    artifactDir,
    configPath: fx.cfgPath,
    skipPush: true,
  });
  assert.equal(pubRes.status, 'created-pr');
  assert.equal(pubRes.createdPrs[0]?.sha, sha);

  const statePersist = persistStateToStateBranch({
    repoRoot: fx.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: { lastReviewedMainSha: sha, updatedAt: new Date().toISOString(), entries: {} },
    skipPush: true,
  });
  assert.equal(statePersist.ok, true);
  assert.equal(statePersist.changed, true);
}

function selfTest({ fast = false } = {}) {
  // 1. Unit tests for classifyCommitForSkip, model resolution, budget math, PR states, skip decisions, output formatting
  for (const [lookup, expected] of [[{ ok: false }, null], [{ ok: true, stdout: '123' }, '123']]) {
    const requests = [];
    const result = createOrUpdateIssue('owner/repo', 'title', 'body', 'title', {}, false, (_, args) => {
      if (args[0] === 'issue') {
        assert.equal(args[args.indexOf('--state') + 1], 'all');
        assert.ok(args.at(-1).includes('select(.title == "title")'));
      }
      requests.push(args.slice(0, 2).join(' '));
      return args[0] === 'api' ? { ok: true, stdout: 'true' } : lookup;
    });
    assert.equal(result, expected);
    assert.deepEqual(requests, ['api repos/owner/repo', 'issue list']);
  }
  const sampleState = {
    entries: {
      abcdef1234567: { status: 'backported' },
      skip111222333: { status: 'skipped', reason: 'codex-not-applicable' },
      rej4445556667: { status: 'rejected', reason: 'pr-closed-unmerged' },
      def7778889990: { status: 'deferred', reason: 'codex-budget-before-install', budgetDeferCount: 1 },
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
    classifyCommitForSkip({ sha: 'def7778889990', subject: 'fix: deferred', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: false }).skip,
    false,
  );
  assert.equal(
    classifyCommitForSkip({ sha: 'def7778889990', subject: 'fix: deferred', changedFiles: ['src/web.ts'], state: sampleState, backportedShas: sampleBackported, explicitCommit: true }).skip,
    false,
  );
  assert.equal(
    classifyCommitForSkip({
      sha: 'def7778889990',
      subject: 'fix: deferred overridden by skipCommits',
      changedFiles: ['src/web.ts'],
      state: sampleState,
      backportedShas: sampleBackported,
      skipCommits: ['def7778889990'],
      explicitCommit: false,
    }).reason,
    'config-skip-list',
  );
  const mergedQueue = mergeQueueStates(
    {
      lastReviewedMainSha: '1111111',
      entries: {
        termSha: { status: 'backported', method: 'pr-merged' },
        deferSha: { status: 'deferred', budgetDeferCount: 2, reason: 'earlier' },
        toSkipSha: { status: 'deferred', budgetDeferCount: 1, reason: 'earlier' },
      },
    },
    {
      lastReviewedMainSha: '2222222',
      entries: {
        termSha: { status: 'deferred', budgetDeferCount: 1, reason: 'stale-overlap' },
        deferSha: { status: 'deferred', budgetDeferCount: 1, reason: 'smaller-overlap' },
        toSkipSha: { status: 'skipped', method: 'codex', reason: 'codex-not-applicable' },
      },
    },
  );
  assert.equal(mergedQueue.entries.termSha.status, 'backported');
  assert.equal(mergedQueue.entries.deferSha.budgetDeferCount, 2);
  assert.equal(mergedQueue.entries.toSkipSha.status, 'skipped');

  assert.equal(isFrozenLockfileMismatchError('error: lockfile had changes, but lockfile is frozen'), true);
  assert.equal(isFrozenLockfileMismatchError('error: --frozen-lockfile requires a lockfile'), true);
  assert.equal(isFrozenLockfileMismatchError('frozen lockfile mismatch'), true);
  assert.equal(isFrozenLockfileMismatchError('error: FailedToOpenSocket'), false);
  assert.equal(isFrozenLockfileMismatchError('ECONNRESET'), false);
  assert.equal(isFrozenLockfileMismatchError('[error: spawnSync bun ETIMEDOUT]'), false);
  assert.equal(isFrozenLockfileMismatchError('HTTP 503 Service Unavailable'), false);
  assert.equal(isFrozenLockfileMismatchError(''), false);

  // 3-way stateDelta merge rules: unchanged entries not clobbered, higher-rank remote preserved on conflict
  const mergedDeltaConflict = mergeQueueStates(
    {
      lastReviewedMainSha: '3333333',
      entries: {
        xSha: { status: 'backported', method: 'git', reason: 'already-in-v8' },
        zSha: { status: 'rejected', reason: 'pr-closed-unmerged' },
      },
    },
    {
      baseLastReviewedMainSha: '1111111',
      lastReviewedMainSha: '2222222',
      baseEntries: {
        xSha: { status: 'rejected', reason: 'pr-closed-unmerged' },
        ySha: null,
        zSha: { status: 'rejected', reason: 'pr-closed-unmerged' },
      },
      entries: {
        xSha: { status: 'skipped', method: 'codex', reason: 'codex-not-applicable' },
        ySha: { status: 'skipped', method: 'skip', reason: 'release-or-ci-chore' },
        zSha: { status: 'skipped', method: 'codex', reason: 'explicit-override' },
      },
    },
  );
  assert.equal(mergedDeltaConflict.entries.xSha.status, 'backported', 'Concurrent remote backported must beat stale skipped');
  assert.equal(mergedDeltaConflict.entries.ySha.status, 'skipped');
  assert.equal(mergedDeltaConflict.entries.zSha.status, 'skipped', 'Unmodified remote entry accepts incoming update');
  assert.equal(mergedDeltaConflict.lastReviewedMainSha, '3333333', 'Concurrent remote lastReviewedMainSha must be kept');

  const mergedExplicitDelta = mergeQueueStates(
    { lastReviewedMainSha: '3333333', entries: {} },
    { baseLastReviewedMainSha: '1111111', lastReviewedMainSha: null, baseEntries: {}, entries: { ySha: { status: 'skipped' } } },
  );
  assert.equal(mergedExplicitDelta.lastReviewedMainSha, '3333333');

  // publishedHeads trust boundary: ignored unless allowPublishedHeads === true
  const trustedHead = { headSha: 'a'.repeat(40), sourceSha: 'b'.repeat(40), prNumber: '42', version: '8.54.9' };
  const forgedHead = { headSha: 'f'.repeat(40), sourceSha: 'b'.repeat(40), prNumber: '42', version: '8.54.9' };
  const ignoredPublishedHeads = mergeQueueStates(
    { lastReviewedMainSha: '1111111', entries: {}, publishedHeads: { 'backport/v9-to-v8-bbbbbbbb': trustedHead } },
    { entries: {}, publishedHeads: { 'backport/v9-to-v8-bbbbbbbb': forgedHead, 'backport/v9-to-v8-cccccccc': forgedHead } },
  );
  assert.deepEqual(ignoredPublishedHeads.publishedHeads, { 'backport/v9-to-v8-bbbbbbbb': trustedHead });
  const updatedPublishedHeads = mergeQueueStates(
    ignoredPublishedHeads,
    { entries: {}, publishedHeads: { 'backport/v9-to-v8-cccccccc': trustedHead } },
    { allowPublishedHeads: true },
  );
  assert.equal(updatedPublishedHeads.publishedHeads['backport/v9-to-v8-cccccccc']?.headSha, trustedHead.headSha);
  const deletedPublishedHeads = mergeQueueStates(
    updatedPublishedHeads,
    { entries: {}, publishedHeads: { 'backport/v9-to-v8-bbbbbbbb': null, 'backport/v9-to-v8-cccccccc': null } },
    { allowPublishedHeads: true },
  );
  assert.equal(deletedPublishedHeads.publishedHeads, undefined);

  // Rejection invalidates matching publishedHeads even without allowPublishedHeads
  const rejectedInvalidated = mergeQueueStates(
    {
      lastReviewedMainSha: '1111111',
      entries: {},
      publishedHeads: {
        'backport/v9-to-v8-bbbbbbbb': { ...trustedHead, updatedAt: '2026-12-30T10:00:00Z' },
      },
    },
    {
      entries: {
        ['b'.repeat(40)]: { status: 'rejected', reason: 'pr-closed-unmerged', prNumber: '42', updatedAt: '2026-12-30T11:00:00Z' },
      },
    },
  );
  assert.equal(rejectedInvalidated.publishedHeads, undefined);

  // Newer explicit republication supersedes stale rejection and survives later unrelated flush
  const republishedAfterReject = mergeQueueStates(
    {
      lastReviewedMainSha: '1111111',
      entries: {
        ['b'.repeat(40)]: { status: 'rejected', reason: 'pr-closed-unmerged', prNumber: '42', updatedAt: '2026-12-30T10:00:00Z' },
      },
      publishedHeads: {},
    },
    {
      entries: {},
      publishedHeads: {
        'backport/v9-to-v8-bbbbbbbb': { ...trustedHead, updatedAt: '2026-12-30T12:00:00Z' },
      },
    },
    { allowPublishedHeads: true },
  );
  assert.equal(republishedAfterReject.entries['b'.repeat(40)], undefined);
  const afterUnrelatedSkip = mergeQueueStates(
    republishedAfterReject,
    { entries: { ['d'.repeat(40)]: { status: 'skipped', reason: 'release-or-ci-chore', updatedAt: '2026-12-30T13:00:00Z' } } },
    { allowPublishedHeads: false },
  );
  assert.equal(afterUnrelatedSkip.publishedHeads?.['backport/v9-to-v8-bbbbbbbb']?.headSha, trustedHead.headSha);

  // Strict CLI flag parsing
  assert.deepEqual(parseCliArgs([]), { mode: 'run', prepareOnly: false, outputDir: '' });
  assert.deepEqual(parseCliArgs(['--self-test']), { mode: 'self-test' });
  assert.deepEqual(parseCliArgs(['--publish-artifact', 'artifact-dir-a']), {
    mode: 'publish-artifact',
    artifactDir: 'artifact-dir-a',
  });
  assert.deepEqual(parseCliArgs(['--publish-artifact=artifact-dir-b']), {
    mode: 'publish-artifact',
    artifactDir: 'artifact-dir-b',
  });
  assert.deepEqual(parseCliArgs(['--prepare-only', '--output-dir', 'artifact-dir-a']), {
    mode: 'run',
    prepareOnly: true,
    outputDir: 'artifact-dir-a',
  });
  assert.deepEqual(parseCliArgs(['--prepare-only', '--output-dir=artifact-dir-b']), {
    mode: 'run',
    prepareOnly: true,
    outputDir: 'artifact-dir-b',
  });
  assert.throws(() => parseCliArgs(['--publish-artifact']), /--publish-artifact requires a directory path/);
  assert.throws(() => parseCliArgs(['--publish-artifact=']), /--publish-artifact requires a directory path/);
  assert.throws(() => parseCliArgs(['--publish-artifact', '--prepare-only']), /--publish-artifact requires a directory path/);
  assert.throws(() => parseCliArgs(['--prepare-only', '--output-dir=']), /--output-dir requires a directory path/);
  assert.throws(() => parseCliArgs(['--prepare-only', '--output-dir']), /--output-dir requires a directory path/);
  assert.throws(() => parseCliArgs(['--prepare-only']), /--prepare-only requires --output-dir <dir>/);
  assert.throws(() => parseCliArgs(['--output-dir', 'artifact-dir-a']), /--output-dir requires --prepare-only/);
  assert.throws(() => parseCliArgs(['--self-tset']), /Unknown CLI argument: --self-tset/);
  assert.throws(() => parseCliArgs(['extra-arg']), /Unknown CLI argument: extra-arg/);
  assert.throws(() => parseCliArgs(['--self-test', '--prepare-only']), /--self-test cannot be combined/);
  assert.throws(() => parseCliArgs(['--publish-artifact', 'artifact-dir-a', '--self-test']), /--publish-artifact cannot be combined/);
  assert.equal(resolvePrepareCliExitCode({ prepareOnly: true }, { status: 'prepared-pr', hasArtifact: true }), 0);
  assert.equal(
    resolvePrepareCliExitCode(
      { prepareOnly: true },
      { status: 'prepared-pr-recovery-failed', hasArtifact: true, recoveryError: 'failed' },
    ),
    1,
  );
  assert.equal(
    resolvePrepareCliExitCode(
      { prepareOnly: true },
      { status: 'prepared-pr-recovery-failed', hasArtifact: false, recoveryError: 'failed' },
    ),
    1,
  );
  assert.equal(
    resolvePrepareCliExitCode({ prepareOnly: true }, { status: 'prepared-error', hasArtifact: true, fatalError: 'fatal' }),
    0,
  );
  assert.equal(
    resolvePrepareCliExitCode({ prepareOnly: true }, { status: 'prepared-error', hasArtifact: false, fatalError: 'fatal' }),
    1,
  );
  assert.equal(
    resolvePrepareCliExitCode(
      { prepareOnly: true },
      { status: 'prepared-error', hasArtifact: true, fatalError: 'fatal', recoveryError: 'rec' },
    ),
    1,
  );
  assert.equal(
    resolvePrepareCliExitCode(
      { prepareOnly: false },
      { status: 'prepared-error', hasArtifact: true, fatalError: 'fatal', recoveryError: 'rec' },
    ),
    0,
  );
  const selfScriptPath = fileURLToPath(import.meta.url);
  for (const [badArgs, pattern] of [
    [['--publish-artifact'], /--publish-artifact requires a directory path/],
    [['--publish-artifact='], /--publish-artifact requires a directory path/],
    [['--self-tset'], /Unknown CLI argument: --self-tset/],
  ]) {
    const cliFail = tryRun(process.execPath, [selfScriptPath, ...badArgs], { timeout: 10_000 });
    assert.equal(cliFail.ok, false, `Expected CLI failure for ${badArgs.join(' ')}`);
    assert.match(cliFail.stderr, pattern);
  }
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
  assert.match(CODEX_CLI_PACKAGE, /^@openai\/codex@\d+\.\d+\.\d+$/, 'CODEX_CLI_PACKAGE must be pinned to an exact version');
  assert.equal(remainingStepTimeoutMs(1000, 100_000, () => 90_000), null);
  assert.equal(remainingStepTimeoutMs(1000, 100_000, () => 50_000), 51_000);
  assert.ok(
    PROCESS_GROUP_SUPERVISOR_SRC.includes('if (isProcGone(err)) continue;'),
    'Linux zombie scan must fail closed on EACCES/EPERM',
  );

  assert.equal(parseCodexSkipDecision('notes\nBACKPORT_DECISION: NOT_APPLICABLE - v9 only')?.decision, 'NOT_APPLICABLE');
  assert.equal(parseCodexSkipDecision('BACKPORT_DECISION: ALREADY_COVERED: in #1058')?.decision, 'ALREADY_COVERED');
  assert.equal(parseCodexSkipDecision('BACKPORT_DECISION: NOT_APPLICABLE_EXTRA'), null);
  assert.equal(parseCodexSkipDecision('Edited some files without explicit skip decision'), null);

  assert.equal(matchOpenManagedBackportPr([{ number: 77, headRefName: 'backport/v9-to-v8-12345678', labels: [] }], 'v8')?.number, '77');
  assert.equal(matchOpenManagedBackportPr([{ number: 78, headRefName: 'manual-branch', labels: [{ name: 'v9-backport' }] }], 'v8')?.number, '78');
  assert.equal(matchOpenManagedBackportPr([{ number: 79, headRefName: 'feat/unrelated', labels: [] }], 'v8'), null);
  const page1Unrelated = Array.from({ length: 35 }, (_, idx) => ({
    number: 1000 + idx,
    head: { ref: `feat/unrelated-${idx}`, sha: `000000000000000000000000000000000000${String(idx).padStart(4, '0')}` },
    labels: [],
  }));
  const paginatedMatch = matchOpenManagedBackportPr(
    flattenPaginatedJsonPages(
      JSON.stringify([
        page1Unrelated,
        [{ number: 99, head: { ref: 'backport/v9-to-v8-abcd1234', sha: 'deadbeefdeadbeefdeadbeefdeadbeefdeadbeef' }, labels: [] }],
      ]),
    ),
    'v8',
  );
  assert.equal(paginatedMatch?.number, '99');
  assert.equal(paginatedMatch?.headRefOid, 'deadbeefdeadbeefdeadbeefdeadbeefdeadbeef');
  assert.equal(matchOpenManagedBackportPr(flattenPaginatedJsonPages('[[]]'), 'v8'), null);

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

  // Verify formatCommandOutput preserves stdout errors behind bun stderr echo and preserves timeout errors/signals
  const formattedTsc = formatCommandOutput(
    {
      stderr: '$ bun run build\n' + 'info '.repeat(200),
      stdout: 'src/plugin.ts(42,3): error TS2322: Type string is not assignable',
      error: null,
      signal: null,
      status: 2,
    },
    300,
  );
  assert.match(formattedTsc, /error TS2322/);

  const formattedTimeout = formatCommandOutput(
    {
      stderr: 'long log '.repeat(200),
      stdout: '',
      error: 'spawnSync bunx ETIMEDOUT',
      signal: 'SIGKILL',
      status: null,
    },
    200,
  );
  assert.match(formattedTimeout, /^\[error: spawnSync bunx ETIMEDOUT\] \[signal: SIGKILL\]/);

  assert.throws(() => validateTargetConfig('v8', { major: 'invalid' }), /targets\.v8\.major/);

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

  const killRes = tryRun(
    process.execPath,
    ['-e', 'process.on("SIGTERM", () => {}); setTimeout(() => {}, 10000);'],
    { timeout: 200 },
  );
  assert.equal(killRes.ok, false);
  assert.equal(killRes.signal, 'SIGKILL');

  // 4. Integration tests in temp git repo
  const tmpRoot = createPrivateTempDir('v9-backport-selftest-');
  try {
    // 3b. Process-group termination & immediate descendant exit probe on timeout, outer timeout unconfirmed cleanup, and base64 NUL-byte stream transport
    const startedMarker = path.join(tmpRoot, 'grandchild-started.txt');
    const orphanMarker = path.join(tmpRoot, 'grandchild-should-not-exist.txt');
    const gcCode = [
      'const fs = require("node:fs");',
      'const tmpFile = process.argv[1] + ".tmp";',
      'fs.writeFileSync(tmpFile, String(process.pid));',
      'fs.renameSync(tmpFile, process.argv[1]);',
      'process.stdout.write("READY\\n");',
      'setTimeout(() => fs.writeFileSync(process.argv[2], "leaked"), 700);',
    ].join(' ');
    const parentLauncher =
      'const { spawn } = require("node:child_process"); spawn(process.execPath, ["-e", process.argv[1], process.argv[2], process.argv[3]], { stdio: "inherit" }); setTimeout(() => {}, 10000);';
    const treeRes = tryRun(
      process.execPath,
      ['-e', parentLauncher, gcCode, startedMarker, orphanMarker],
      { timeout: 200, startTimeoutAfterStdout: 'READY\n' },
    );
    assert.equal(treeRes.ok, false);
    assert.equal(treeRes.signal, 'SIGKILL');
    assert.match(treeRes.error || '', /ETIMEDOUT/);
    assert.equal(treeRes.cleanupConfirmed, true);
    assert.match(treeRes.stdout || '', /READY\n/);
    assert.equal(fs.existsSync(startedMarker), true, 'Grandchild must start before timeout');
    const grandchildPid = Number(fs.readFileSync(startedMarker, 'utf8').trim());
    assert.ok(Number.isInteger(grandchildPid) && grandchildPid > 0, 'Grandchild PID must be recorded');
    assert.equal(
      isProcessTerminated(grandchildPid),
      true,
      'Grandchild process must already be terminated immediately when tryRun returns',
    );
    assert.equal(fs.existsSync(orphanMarker), false, 'Timed-out grandchild must not write before or at tryRun return');
    assert.deepEqual(parseLinuxProcStat('1234 (node) Z 1 1230 1230 0 -1'), { state: 'Z', ppid: 1, pgrp: 1230 });
    assert.deepEqual(parseLinuxProcStat('5678 (bun (worker) 1) D 1 5670 5670'), { state: 'D', ppid: 1, pgrp: 5670 });
    assert.equal(parseLinuxProcStat('malformed'), null);
    assert.equal(isProcessTerminated(process.pid), false);

    const outerPidFile = path.join(tmpRoot, 'outer-timeout.pid');
    try {
      const outerTimeoutRes = tryRun(
        process.execPath,
        [
          '-e',
          'require("node:fs").writeFileSync(process.argv[1], String(process.pid)); setTimeout(() => {}, 1500);',
          outerPidFile,
        ],
        {
          timeout: 2000,
          supervisorTimeoutMs: 120,
        },
      );
      assert.equal(outerTimeoutRes.ok, false);
      assert.equal(outerTimeoutRes.cleanupConfirmed, false, 'Outer supervisor timeout must report cleanupConfirmed=false');
    } finally {
      if (fs.existsSync(outerPidFile)) {
        const outerPid = Number(fs.readFileSync(outerPidFile, 'utf8').trim());
        if (Number.isInteger(outerPid) && outerPid > 1 && outerPid !== process.pid) {
          try {
            process.kill(-outerPid, 'SIGKILL');
          } catch {
            /* group already exited */
          }
          try {
            process.kill(outerPid, 'SIGKILL');
          } catch {
            /* process already exited */
          }
        }
      }
    }

    const nulStreamSize = 400 * 1024;
    const nulRes = tryRun(
      process.execPath,
      ['-e', `process.stdout.write(Buffer.alloc(${nulStreamSize}, 0));`],
      { timeout: 5000, maxBuffer: 512 * 1024, encoding: null },
    );
    assert.equal(nulRes.ok, true);
    assert.equal(Buffer.isBuffer(nulRes.stdout), true);
    assert.equal(nulRes.stdout.length, nulStreamSize, 'Base64 supervisor framing must preserve NUL-heavy payloads within maxBuffer');
    assert.equal(nulRes.cleanupConfirmed, true);

    const fastTimedRes = tryRun(process.execPath, ['-e', 'process.stdout.write("timed-ok");'], { timeout: 5000 });
    assert.equal(fastTimedRes.ok, true);
    assert.equal(fastTimedRes.stdout, 'timed-ok');
    assert.equal(fastTimedRes.cleanupConfirmed, true);
    assertOrdinaryExitCleansDetachedHelper(tmpRoot);
    assertDetachedGrandchildCleanup(tmpRoot);

    if (fast) {
      minimalCoreBackportWriteSelfTest(tmpRoot);
      console.log('backport-v9-to-v8 self-test passed');
      return;
    }

    // 4a. Clean cherry-pick + skips persisted on orphan state branch (never on v8 or PR commit)
    const dirA = path.join(tmpRoot, 'case-a');
    fs.mkdirSync(dirA, { recursive: true });
    const fxA = createFixtureRepo(dirA);
    const v8HeadBeforeA = runGit(['rev-parse', 'origin/v8'], { cwd: fxA.workDir }).trim();

    runGit(['checkout', 'main'], { cwd: fxA.workDir });
    fxA.write('CHANGELOG.md', '## 9.0.3\n');
    runGit(['add', 'CHANGELOG.md'], { cwd: fxA.workDir });
    runGit(['commit', '-m', 'chore(release): 9.0.3'], { cwd: fxA.workDir });

    fxA.write('.github/workflows/test.yml', 'name: test-v9-updated\n');
    runGit(['add', '.github/workflows/test.yml'], { cwd: fxA.workDir });
    runGit(['commit', '-m', 'ci: update v9 workflow only'], { cwd: fxA.workDir });
    const ciShaA = runGit(['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();

    fxA.write('src/plugin.ts', 'export const mode = "fixed";\n');
    fxA.write('.github/workflows/test.yml', 'name: test-v9-touched-too\n');
    runGit(['add', '-A'], { cwd: fxA.workDir });
    runGit(['commit', '-m', 'fix(web): harden mode handling'], { cwd: fxA.workDir });
    const fixShaA = runGit(['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxA.workDir });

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
    const prChangedFiles = runGit(['diff-tree', '--no-commit-id', '--name-only', '-r', 'HEAD'], { cwd: fxA.workDir }).trim().split('\n');
    assert.ok(!prChangedFiles.includes('.github/v9-backport-state.json'), 'PR commit must not modify stateFile');
    assert.equal(runGit(['rev-parse', 'origin/v8'], { cwd: fxA.workDir }).trim(), v8HeadBeforeA, 'origin/v8 must not be touched');
    const savedStateA = readJsonFromGitRef(fxA.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateA.lastReviewedMainSha, ciShaA);
    assert.equal(savedStateA.entries[fixShaA], undefined, 'Unmerged PR commit stays pending until merged or closed');

    // Validate staged diff policy enforcement on bun.lock & protected paths
    runGit(['reset', '--soft', 'HEAD~1'], { cwd: fxA.workDir });
    fxA.write('bun.lock', '{}');
    runGit(['add', 'bun.lock'], { cwd: fxA.workDir });
    assert.equal(validateStagedDiff({ repoRoot: fxA.workDir, baseRef: 'origin/v8', allowRootLockfile: false }).ok, false);
    assert.equal(validateStagedDiff({ repoRoot: fxA.workDir, baseRef: 'origin/v8', allowRootLockfile: true }).ok, true);
    runGit(['reset', '--mixed', 'HEAD'], { cwd: fxA.workDir });
    fxA.write('.github/workflows/test.yml', 'name: bad-protected-stage\n');
    runGit(['add', '.github/workflows/test.yml'], { cwd: fxA.workDir });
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
    const prCommitShaA = runGit(['rev-parse', 'HEAD'], { cwd: fxA.workDir }).trim();
    runGit(['checkout', 'v8'], { cwd: fxA.workDir });
    runGit(['merge', '--ff-only', prCommitShaA], { cwd: fxA.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxA.workDir });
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
    runGit(['checkout', 'v8'], { cwd: fxB.workDir });
    fxB.write('src/plugin.ts', 'export const mode = "v8-diverged";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxB.workDir });
    runGit(['commit', '-m', 'fix(v8): diverged line'], { cwd: fxB.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxB.workDir });

    runGit(['checkout', 'main'], { cwd: fxB.workDir });
    fxB.write('src/plugin.ts', 'export const mode = "v9-fix";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxB.workDir });
    runGit(['commit', '-m', 'fix(web): conflicting fix'], { cwd: fxB.workDir });
    const fixShaB = runGit(['rev-parse', 'HEAD'], { cwd: fxB.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxB.workDir });

    const draftDir = path.join(dirB, 'draft');
    const draftOptions = { repoRoot: fxB.workDir, configPath: fxB.cfgPath, prepareOnly: true,
      outputDir: draftDir, skipPush: true, skipBuildChecks: true, conflictDrafts: true, codexApiKey: '' };
    const unavailablePeer = [['backport/v9-to-v8-aaaaaaaa-conflict', () => { throw new Error('peer unavailable'); }]];
    assert.equal(runBackportV9ToV8({ ...draftOptions, openResolutions: unavailablePeer }).status, 'prepared-pr');
    const draft = JSON.parse(fs.readFileSync(path.join(draftDir, 'result.json'), 'utf8'));
    assert.equal(draft.pr.method, 'conflict');
    assert.equal(draft.patchFile, null);
    const draftClone = path.join(dirB, 'draft-clone');
    runGit(['clone', fxB.remoteDir, draftClone]);
    runGit(['config', 'user.name', 'Test'], { cwd: draftClone });
    runGit(['config', 'user.email', 'test@example.invalid'], { cwd: draftClone });
    const checkDraft = (overrides) => verifyDraftHead(() => JSON.stringify({
      headRefOid: fixShaB, isDraft: true, state: 'OPEN', headRefName: draft.pr.branchName,
      baseRefName: 'v8', isCrossRepository: false, ...overrides,
    }), 'owner/repo', '3', fixShaB, draft.pr.branchName, 'v8');
    checkDraft({});
    for (const change of [{ headRefOid: 'changed' }, { isDraft: false }, { state: 'CLOSED' },
      { headRefName: 'other' }, { baseRefName: 'main' }, { isCrossRepository: true }]) {
      assert.throws(() => checkDraft(change), /changed during publication/);
    }
    assert.throws(() => stageChecklist(draftClone, 'test', (args) => {
      if (args[0] === 'add') throw new Error('add failed');
      return '';
    }), /add failed/);
    assert.equal(fs.existsSync(path.join(draftClone, 'BACKPORT_CONFLICT.md')), false);
    const markerPath = path.join(draftClone, 'BACKPORT_CONFLICT.md');
    fs.symlinkSync('package.json', markerPath);
    runGit(['add', '-f', 'BACKPORT_CONFLICT.md'], { cwd: draftClone });
    assert.throws(() => stageChecklist(draftClone, 'test'), /must be a regular file/);
    assert.equal(fs.readlinkSync(markerPath), 'package.json');
    runGit(['rm', '-f', 'BACKPORT_CONFLICT.md'], { cwd: draftClone });
    const excludes = path.join(draftClone, '.git/info/exclude');
    const originalExcludes = fs.readFileSync(excludes, 'utf8');
    runGit(['update-ref', '-d', 'refs/remotes/origin/main'], { cwd: draftClone });
    fs.appendFileSync(excludes, '\nBACKPORT_CONFLICT.md\n');
    publishPreparedBackport({ repoRoot: draftClone, configPath: fxB.cfgPath, artifactDir: draftDir, skipPush: true, openResolutions: unavailablePeer });
    fs.writeFileSync(excludes, originalExcludes);
    assert.equal(runGit(['diff', '--name-only', 'origin/v8', 'HEAD'], { cwd: draftClone }).trim(), 'BACKPORT_CONFLICT.md');
    assert.equal(extractBackportedShas(fs.readFileSync(path.join(draftClone, 'BACKPORT_CONFLICT.md'), 'utf8')).size, 0);
    assert.equal(extractBackportedShas('Example: Backported-from: ' + fixShaB).size, 0);
    assert.match(fs.readFileSync(path.join(draftClone, 'BACKPORT_CONFLICT.md'), 'utf8'), /fresh v8 package version and matching native versions/);

    assert.equal(classifyPrListStates([{ state: 'CLOSED', isCrossRepository: true }]).status, 'none');
    const missingPackage = (_, args) => args[1].includes('/git/trees/')
      ? { ok: true, stdout: JSON.stringify({ truncated: false, tree: [{ path: 'src' }] }) }
      : { ok: false };
    const incomplete = collectResolutions([{ head: { ref: draft.pr.branchName, sha: fixShaB } }], 'v8',
      (sha) => readResolutionVersion('owner/repo', sha, {}, missingPackage));
    assert.ok(incomplete.has(draft.pr.branchName));
    assert.deepEqual(reservedVersions(incomplete), []);
    const targetHead = runGit(['rev-parse', 'origin/v8'], { cwd: draftClone }).trim();
    const localVersion = resolutionVersionAtHead(draftClone, 'owner/repo', targetHead, {}, () => assert.fail('unexpected API request'));
    assert.equal(localVersion, '8.54.3');
    assert.equal(resolutionVersionAtHead(draftClone, 'owner/repo', 'f'.repeat(40), {},
      () => ({ ok: true, stdout: '{"version":"8.54.9"}' })), '8.54.9');
    assert.throws(() => readResolutionVersion('owner/repo', fixShaB, {}, () => ({ ok: false })), /Failed to inspect/);
    const reservations = collectResolutions([{ head: { ref: draft.pr.branchName, sha: fixShaB } }], 'v8', () => '8.54.12');
    assert.deepEqual(reservedVersions(reservations), ['8.54.12']);
    const pending = { state: 'OPEN', title: conflictPrefix + 'test', draft: true, headRefName: draft.pr.branchName };
    assert.equal(matchOpenManagedBackportPr([pending], 'v8'), null);
    assert.equal(matchOpenManagedBackportPr([{ ...pending, draft: false, title: 'renamed' }], 'v8'), null);
    fxB.write('src/independent.ts', 'export const independent = true;\n');
    runGit(['add', 'src/independent.ts'], { cwd: fxB.workDir });
    runGit(['commit', '-m', 'fix: independent'], { cwd: fxB.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxB.workDir });
    const next = runBackportV9ToV8({ ...draftOptions, openResolutions: reservations, outputDir: path.join(dirB, 'next'),
      lookupPrState: (branch) => classifyPrListStates(branch === pending.headRefName ? [pending] : []) });
    assert.equal(next.createdPrs[0].method, 'cherry-pick');
    assert.notEqual(next.createdPrs[0].sha, fixShaB);
    assert.equal(next.createdPrs[0].version, '8.54.13');
    const nextPublish = { repoRoot: draftClone, configPath: fxB.cfgPath, artifactDir: path.join(dirB, 'next'), skipPush: true };
    assert.throws(() => publishPreparedBackport({ ...nextPublish, openResolutions: unavailablePeer }), /peer unavailable/);
    const sameSource = 'backport/v9-to-v8-' + next.createdPrs[0].sha.slice(0, 8) + '-conflict';
    assert.equal(publishPreparedBackport({ ...nextPublish, openResolutions: [[sameSource, '8.54.14']] }).status, 'pr-exists');
    assert.throws(() => publishPreparedBackport({ ...nextPublish, openResolutions: [[draft.pr.branchName, '8.54.13']] }), /not strictly higher/);

    const activeHistoryDir = path.join(dirB, 'unknown-owner');
    const unknownOwner = runBackportV9ToV8({ ...draftOptions, outputDir: activeHistoryDir,
      lookupPrState: (branch) => {
        if (branch === pending.headRefName) throw new Error('conflict history unavailable');
        return { status: 'none' };
      } });
    assert.deepEqual(unknownOwner.deferred, [{ sha: fixShaB, reason: 'pr-history-unavailable' }]);
    assert.equal(unknownOwner.createdPrs[0].sha, next.createdPrs[0].sha);

    const failedLookupDir = path.join(dirB, 'failed-peer-lookup');
    const beforeLookup = runGit(['rev-parse', 'HEAD'], { cwd: fxB.workDir });
    const failedLookup = runBackportV9ToV8({ ...draftOptions, outputDir: failedLookupDir, openResolutions: unavailablePeer,
      lookupPrState: (branch) => classifyPrListStates(branch === pending.headRefName ? [{ state: 'MERGED' }] : []) });
    assert.equal(failedLookup.status, 'prepared-error');
    const lookupArtifact = JSON.parse(fs.readFileSync(path.join(failedLookupDir, 'result.json'), 'utf8'));
    assert.match(lookupArtifact.fatalError, /peer unavailable/);
    assert.deepEqual(lookupArtifact.missingTrailers, [fixShaB]);
    assert.equal(lookupArtifact.pr, null);
    assert.equal(lookupArtifact.patchFile, null);
    assert.equal(runGit(['rev-parse', 'HEAD'], { cwd: fxB.workDir }), beforeLookup);
    assert.equal(runGit(['status', '--porcelain'], { cwd: fxB.workDir }).trim(), '');

    const missingTrailerDir = path.join(dirB, 'missing-trailer');
    runBackportV9ToV8({ ...draftOptions, outputDir: missingTrailerDir,
      lookupPrState: (branch) => classifyPrListStates(branch === pending.headRefName ? [{ state: 'MERGED' }] : []) });
    const missingTrailer = JSON.parse(fs.readFileSync(path.join(missingTrailerDir, 'result.json'), 'utf8'));
    assert.equal(missingTrailer.stateDelta?.entries?.[fixShaB], undefined);
    assert.deepEqual(missingTrailer.missingTrailers, [fixShaB]);
    assert.equal(missingTrailer.pr.sha, next.createdPrs[0].sha);
    const multipleDir = path.join(dirB, 'multiple-trailers');
    runBackportV9ToV8({ ...draftOptions, outputDir: multipleDir,
      lookupPrState: (branch) => ({ status: [pending.headRefName, sameSource].includes(branch) ? 'merged' : 'none' }) });
    const multiple = JSON.parse(fs.readFileSync(path.join(multipleDir, 'result.json'), 'utf8'));
    assert.deepEqual(multiple.missingTrailers, [fixShaB, next.createdPrs[0].sha]);
    const notices = [];
    const noticeOptions = { ...nextPublish, artifactDir: multipleDir, skipPush: false, ghToken: 'test',
      repoSlug: 'owner/repo', skipRemoteFetch: true };
    publishPreparedBackport({ ...noticeOptions, createIssue: (...args) => notices.push(args[1]) });
    const attempted = [];
    assert.throws(() => publishPreparedBackport({ ...noticeOptions, createIssue: (_, title) => {
      attempted.push(title);
      return title.includes(fixShaB) ? null : '123';
    } }), new RegExp('Failed to notify maintainers of missing trailers for ' + fixShaB));
    assert.deepEqual(attempted, notices);
    fs.writeFileSync(path.join(multipleDir, 'result.json'), JSON.stringify({ ...multiple, fatalError: 'publication failed' }));
    assert.throws(() => publishPreparedBackport({ ...noticeOptions, createIssue: () => null }),
      new RegExp('publication failed.*' + fixShaB));
    fs.writeFileSync(path.join(multipleDir, 'result.json'), JSON.stringify(multiple));
    assert.deepEqual(notices, multiple.missingTrailers.map((sha) => 'Verify undelivered v8 resolution ' + sha));
    assert.equal(publishPreparedBackport({ ...nextPublish, conflictDrafts: true,
      lookupPrState: (branch) => ({ status: branch === sameSource ? 'closed-unmerged' : 'none' }) }).status, 'pr-exists');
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
    assert.equal(fs.readFileSync(path.join(fxB.workDir, 'src/plugin.ts'), 'utf8'), 'export const mode = "v8-adapted";\n');
    assert.equal(fs.readFileSync(path.join(fxB.workDir, '.github/workflows/test.yml'), 'utf8'), 'name: test-v8\n');
    assert.equal(JSON.parse(fs.readFileSync(path.join(fxB.workDir, 'package.json'), 'utf8')).version, '8.54.4');
    const logB = runGit(['log', '-1', '--format=%B'], { cwd: fxB.workDir });
    assert.match(logB, new RegExp(`Backported-from: ${fixShaB}`));
    assert.match(logB, /Backport-method: codex/);

    // An explicit retry may replace a closed rejection only after the remote branch is gone.
    const rejectedState = persistStateToStateBranch({
      repoRoot: draftClone, targetBranch: 'v8', stateBranch: 'backport/v9-to-v8-state',
      stateFile: '.github/v9-backport-state.json', skipPush: false,
      state: { lastReviewedMainSha: fixShaB, entries: { [fixShaB]: { status: 'rejected', reason: 'pr-closed-unmerged' } } },
    });
    assert.ok(rejectedState.ok, rejectedState.error);
    const advisoryCalls = [];
    const tightBudget = runBackportV9ToV8({ ...draftOptions, repoRoot: draftClone, outputDir: path.join(dirB, 'tight-history'),
      now: () => 1, totalBudgetMs: 100_000,
      lookupPrState: (branch) => {
        advisoryCalls.push(branch);
        return { status: 'none' };
      } });
    assert.ok(!advisoryCalls.includes(pending.headRefName));
    assert.equal(tightBudget.createdPrs[0].sha, next.createdPrs[0].sha);
    const historyDir = path.join(dirB, 'unavailable-history');
    let historyAttempts = 0;
    runBackportV9ToV8({ ...draftOptions, repoRoot: draftClone, outputDir: historyDir,
      lookupPrState: (branch) => {
        if (branch === pending.headRefName) {
          historyAttempts++;
          throw new Error('history unavailable');
        }
        return { status: 'none' };
      } });
    const historyArtifact = JSON.parse(fs.readFileSync(path.join(historyDir, 'result.json'), 'utf8'));
    assert.equal(historyAttempts, 1);
    assert.equal(historyArtifact.pr.sha, next.createdPrs[0].sha);
    assert.equal(historyArtifact.stateDelta?.entries?.[fixShaB], undefined);
    assert.deepEqual(historyArtifact.missingTrailers, []);
    const retryNoticeDir = path.join(dirB, 'retry-notice');
    runBackportV9ToV8({ ...draftOptions, repoRoot: draftClone, outputDir: retryNoticeDir,
      lookupPrState: (branch) => ({ status: branch === pending.headRefName ? 'merged' : 'none' }) });
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(retryNoticeDir, 'result.json'), 'utf8')).missingTrailers, [fixShaB]);
    const retryDir = path.join(dirB, 'retry');
    const retryOptions = { ...draftOptions, repoRoot: draftClone, commitSha: fixShaB, outputDir: retryDir };
    runGit(['checkout', 'main'], { cwd: draftClone });
    assert.equal(runBackportV9ToV8(retryOptions).status, 'prepared-pr');
    const retry = JSON.parse(fs.readFileSync(path.join(retryDir, 'result.json'), 'utf8'));
    assert.equal(retry.pr.explicitDispatch, true);
    const retryPublish = { repoRoot: draftClone, configPath: fxB.cfgPath, artifactDir: retryDir, skipPush: true };
    for (const status of ['open', 'merged']) {
      assert.equal(publishPreparedBackport({ ...retryPublish, lookupPrState: () => ({ status }) }).status, 'pr-exists');
    }
    const retried = publishPreparedBackport({ ...retryPublish, lookupPrState: () => ({ status: 'closed-unmerged' }) });
    assert.equal(retried.status, 'created-pr');
    assert.equal(runGit(['diff', '--name-only', 'origin/v8', 'HEAD'], { cwd: draftClone }).trim(), 'BACKPORT_CONFLICT.md');
    runGit(['push', 'origin', draft.pr.branchName], { cwd: draftClone });
    runGit(['checkout', 'main'], { cwd: draftClone });
    runGit(['checkout', 'v8'], { cwd: draftClone });
    fs.writeFileSync(path.join(draftClone, 'BACKPORT_CONFLICT.md'), 'previous source checklist');
    runGit(['add', 'BACKPORT_CONFLICT.md'], { cwd: draftClone });
    runGit(['commit', '-m', 'advance target while draft publication is interrupted'], { cwd: draftClone });
    runGit(['push', 'origin', 'v8'], { cwd: draftClone });
    retry.pr.baseV8Sha = runGit(['rev-parse', 'HEAD'], { cwd: draftClone }).trim();
    runGit(['checkout', 'main'], { cwd: draftClone });
    retry.pr.conflicts = ['different-after-advance.ts'];
    fs.writeFileSync(path.join(retryDir, 'result.json'), JSON.stringify(retry));
    assert.equal(publishPreparedBackport(retryPublish).status, 'created-pr');
    assert.throws(() => verifyChecklist(draftClone, retry.pr.baseV8Sha, retry.pr.baseV8Sha, '', ''), /changed during fetch/);
    const otherDir = path.join(dirB, 'other-draft');
    fs.mkdirSync(otherDir);
    const other = { ...retry, pr: { ...retry.pr, sha: next.createdPrs[0].sha, branchName: sameSource } };
    fs.writeFileSync(path.join(otherDir, 'result.json'), JSON.stringify(other));
    assert.equal(publishPreparedBackport({ ...retryPublish, artifactDir: otherDir }).status, 'created-pr');
    assert.ok(fs.readFileSync(path.join(draftClone, 'BACKPORT_CONFLICT.md'), 'utf8').includes(other.pr.sha));
    runGit(['checkout', draft.pr.branchName], { cwd: draftClone });
    runGit(['commit', '--allow-empty', '-m', 'maintainer edit'], { cwd: draftClone });
    runGit(['push', 'origin', draft.pr.branchName], { cwd: draftClone });
    runGit(['checkout', 'main'], { cwd: draftClone });
    assert.throws(() => publishPreparedBackport(retryPublish), /modified resolution branch/);
    const orphanScan = runBackportV9ToV8({ ...draftOptions, repoRoot: draftClone,
      stateBranch: 'backport/empty-fixture-state', outputDir: path.join(dirB, 'modified-orphan') });
    assert.deepEqual(orphanScan.deferred, [{ sha: fixShaB, reason: 'unverified-resolution-branch' }]);
    assert.equal(orphanScan.createdPrs[0].sha, next.createdPrs[0].sha);

    runGit(['checkout', 'v8'], { cwd: draftClone });
    runGit(['cherry-pick', '-Xtheirs', '--no-commit', fixShaB], { cwd: draftClone });
    runGit(['commit', '-m', 'fix: resolved retry', '-m', `Backported-from: ${fixShaB}`], { cwd: draftClone });
    runGit(['push', 'origin', 'v8'], { cwd: draftClone });
    runGit(['checkout', 'main'], { cwd: draftClone });
    const mergedDir = path.join(dirB, 'merged-retry');
    runBackportV9ToV8({ ...draftOptions, repoRoot: draftClone, outputDir: mergedDir });
    const mergedRetry = JSON.parse(fs.readFileSync(path.join(mergedDir, 'result.json'), 'utf8'));
    assert.equal(mergedRetry.stateDelta.entries[fixShaB].status, 'backported');
    assert.equal(mergedRetry.pr.method, 'cherry-pick');
    const remaining = [];
    publishPreparedBackport({ ...noticeOptions, createIssue: (_, title) => remaining.push(title) });
    assert.deepEqual(remaining, [notices[1]]);

    runGit(['checkout', '-b', 'rename-checklist'], { cwd: draftClone });
    fs.writeFileSync(path.join(draftClone, 'previous.md'), 'same checklist');
    runGit(['add', 'previous.md'], { cwd: draftClone });
    runGit(['commit', '-m', 'prior document'], { cwd: draftClone });
    runGit(['mv', 'previous.md', 'BACKPORT_CONFLICT.md'], { cwd: draftClone });
    runGit(['commit', '-m', 'rename attempt'], { cwd: draftClone });
    runGit(['push', 'origin', 'rename-checklist'], { cwd: draftClone });
    runGit(['fetch', 'origin', 'rename-checklist'], { cwd: draftClone });
    const renamed = runGit(['rev-parse', 'HEAD'], { cwd: draftClone }).trim();
    assert.throws(() => verifyChecklist(draftClone, renamed, renamed, 'rename attempt', 'same checklist'), /modified resolution branch/);

    fs.writeFileSync(path.join(draftClone, 'BACKPORT_CONFLICT.md'), '    same checklist\n');
    runGit(['commit', '-am', 'indent checklist'], { cwd: draftClone });
    runGit(['push', 'origin', 'rename-checklist'], { cwd: draftClone });
    runGit(['fetch', 'origin', 'rename-checklist'], { cwd: draftClone });
    const indented = runGit(['rev-parse', 'HEAD'], { cwd: draftClone }).trim();
    assert.throws(() => verifyChecklist(draftClone, indented, indented, 'indent checklist', 'same checklist'), /modified resolution branch/);
    verifyChecklist(draftClone, indented, indented, 'indent checklist', '    same checklist');

    // 4c. mainUntil gate + open-PR gate + invalid targetConfig check
    const dirC = path.join(tmpRoot, 'case-c');
    fs.mkdirSync(dirC, { recursive: true });
    const fxC = createFixtureRepo(dirC);
    runGit(['checkout', 'main'], { cwd: fxC.workDir });
    fxC.write('src/plugin.ts', 'export const mode = "new";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxC.workDir });
    runGit(['commit', '-m', 'fix: post-v9'], { cwd: fxC.workDir });
    const shaC = runGit(['rev-parse', 'HEAD'], { cwd: fxC.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxC.workDir });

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

    const badCfgPath = path.join(dirC, 'bad-config.json');
    const badCfg = JSON.parse(JSON.stringify(cfgC));
    delete badCfg.targets.v8.android.agp;
    fs.writeFileSync(badCfgPath, `${JSON.stringify(badCfg, null, 2)}\n`);
    assert.throws(
      () => runBackportV9ToV8({ repoRoot: fxC.workDir, configPath: badCfgPath, skipPush: true, skipBuildChecks: true }),
      /targets\.v8\.android\.agp/,
    );

    // 4d. Structured Codex skip decision enforcement + ambiguous empty rejection + explicit retry
    const dirD = path.join(tmpRoot, 'case-d');
    fs.mkdirSync(dirD, { recursive: true });
    const fxD = createFixtureRepo(dirD);
    const v8HeadBeforeD = runGit(['rev-parse', 'origin/v8'], { cwd: fxD.workDir }).trim();
    runGit(['checkout', 'main'], { cwd: fxD.workDir });
    fxD.write('src/plugin.ts', 'export const emit = () => "updaterEvent";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxD.workDir });
    runGit(['commit', '-m', 'feat!: v9-only updaterEvent change'], { cwd: fxD.workDir });
    const v9OnlySha = runGit(['rev-parse', 'HEAD'], { cwd: fxD.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxD.workDir });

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
      /modified only protected files.*despite outputting/,
    );
    assert.equal(readJsonFromGitRef(fxD.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json'), null);

    // Base install lockfile rewrite before Codex must NOT cause false protected-file edit rejection
    const dirD2 = path.join(tmpRoot, 'case-d2');
    fs.mkdirSync(dirD2, { recursive: true });
    const fxD2 = createFixtureRepo(dirD2);
    runGit(['checkout', 'v8'], { cwd: fxD2.workDir });
    fxD2.write('bun.lock', '{"lockfileVersion":2,"base":true}\n');
    fxD2.write(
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
    runGit(['add', 'bun.lock', 'package.json'], { cwd: fxD2.workDir });
    runGit(['commit', '-m', 'chore: add v8 lockfile'], { cwd: fxD2.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxD2.workDir });

    runGit(['checkout', 'main'], { cwd: fxD2.workDir });
    fxD2.write('src/plugin.ts', 'export const emit = () => "updaterEvent";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxD2.workDir });
    runGit(['commit', '-m', 'feat!: v9-only with lockfile drift on v8'], { cwd: fxD2.workDir });
    const d2Sha = runGit(['rev-parse', 'HEAD'], { cwd: fxD2.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxD2.workDir });

    const noopV9CodexD2 = path.join(tmpRoot, 'noop-v9-d2.mjs');
    fs.writeFileSync(
      noopV9CodexD2,
      '#!/usr/bin/env node\nconsole.log("BACKPORT_DECISION: NOT_APPLICABLE - v9-only");\n',
      { mode: 0o755 },
    );
    const fakeBunBinDir = path.join(dirD2, 'fake-bin');
    fs.mkdirSync(fakeBunBinDir, { recursive: true });
    const fakeBunJs = path.join(dirD2, 'fake-bun.mjs');
    fs.writeFileSync(
      fakeBunJs,
      [
        'import fs from "node:fs";',
        'const args = process.argv.slice(2);',
        `if (args[0] === "install" && args.includes("--frozen-lockfile")) { fs.mkdirSync("node_modules", { recursive: true }); fs.writeFileSync("bun.lock", ${JSON.stringify('{"lockfileVersion":2,"rewritten":true}\n')}); process.exit(0); }`,
        'process.exit(0);',
      ].join('\n'),
    );
    fs.writeFileSync(
      path.join(fakeBunBinDir, 'bun'),
      `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeBunJs)} "$@"\n`,
      { mode: 0o755 },
    );
    const prevPathD2 = process.env.PATH || '';
    process.env.PATH = `${fakeBunBinDir}${path.delimiter}${prevPathD2}`;
    try {
      const resD2 = runBackportV9ToV8({
        repoRoot: fxD2.workDir,
        configPath: fxD2.cfgPath,
        skipPush: true,
        skipBuildChecks: false,
        codexBin: noopV9CodexD2,
        codexApiKey: 'test-openai-key',
      });
      assert.equal(resD2.status, 'recorded-skips');
      assert.equal(resD2.skipped[0].sha, d2Sha);
      assert.equal(resD2.skipped[0].reason, 'codex-not-applicable');
    } finally {
      process.env.PATH = prevPathD2;
    }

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
    assert.equal(runGit(['rev-parse', 'origin/v8'], { cwd: fxD.workDir }).trim(), v8HeadBeforeD, 'Skips must not move v8');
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

    // 4e. Untracked v9-marker detection, dry-run safety, closed-unmerged PR rejection,
    // first-candidate budget failure vs second-candidate clean deferral
    const dirE = path.join(tmpRoot, 'case-e');
    fs.mkdirSync(dirE, { recursive: true });
    const fxE = createFixtureRepo(dirE);
    runGit(['checkout', 'v8'], { cwd: fxE.workDir });
    fxE.write('src/plugin.ts', 'export const mode = "v8-conflict";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxE.workDir });
    runGit(['commit', '-m', 'fix(v8): conflict branch'], { cwd: fxE.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxE.workDir });

    runGit(['checkout', 'main'], { cwd: fxE.workDir });
    fxE.write('src/plugin.ts', 'export const mode = "v9-conflict";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxE.workDir });
    runGit(['commit', '-m', 'fix: conflicting commit'], { cwd: fxE.workDir });
    const conflictShaE = runGit(['rev-parse', 'HEAD'], { cwd: fxE.workDir }).trim();
    fxE.write('ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift', 'let evt = "updaterEvent"\n');
    runGit(['add', 'ios/Sources/CapacitorUpdaterPlugin/NewV9File.swift'], { cwd: fxE.workDir });
    runGit(['commit', '-m', 'feat: add new v9 swift file'], { cwd: fxE.workDir });
    const swiftShaE = runGit(['rev-parse', 'HEAD'], { cwd: fxE.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxE.workDir });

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

    assert.equal(bumpBudgetDeferInState({ entries: {} }, swiftShaE, 'subject', 'test'), 1);
    assert.equal(bumpBudgetDeferInState({ entries: { [swiftShaE]: { budgetDeferCount: 1 } } }, swiftShaE, 'subject', 'test'), 2);

    // Multi-run defer -> retry -> escalate lifecycle with maxBudgetDefers=2
    const resEDefer1 = runBackportV9ToV8({
      repoRoot: fxE.workDir,
      configPath: fxE.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      totalBudgetMs: 150_000,
      verifyReserveMs: 120_000,
      maxBudgetDefers: 2,
      lookupPrState: (branch) =>
        branch.endsWith(conflictShaE.slice(0, 8))
          ? { status: 'closed-unmerged', prNumber: '999' }
          : { status: 'none', prNumber: null },
    });
    assert.equal(resEDefer1.status, 'recorded-skips');
    const savedStateE = readJsonFromGitRef(fxE.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateE.entries[conflictShaE].status, 'rejected');
    assert.equal(savedStateE.entries[swiftShaE].status, 'deferred');
    assert.equal(savedStateE.entries[swiftShaE].budgetDeferCount, 1);

    // Second run must retry deferred swiftShaE (not skip it), bump count to 2, and escalate
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxE.workDir,
          configPath: fxE.cfgPath,
          skipPush: true,
          skipBuildChecks: true,
          totalBudgetMs: 150_000,
          verifyReserveMs: 120_000,
          maxBudgetDefers: 2,
        }),
      /Budget defer limit \(2\) exceeded/,
    );
    const savedStateE2 = readJsonFromGitRef(fxE.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(savedStateE2.entries[swiftShaE].status, 'deferred');
    assert.equal(savedStateE2.entries[swiftShaE].budgetDeferCount, 2);

    // Second attempted candidate running out of budget after first candidate succeeded/skipped must defer cleanly (exit 0)
    const dirE2 = path.join(tmpRoot, 'case-e2');
    fs.mkdirSync(dirE2, { recursive: true });
    const fxE2 = createFixtureRepo(dirE2);
    runGit(['checkout', 'main'], { cwd: fxE2.workDir });
    fxE2.write('src/plugin.ts', 'export const evt = () => "updaterEvent";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxE2.workDir });
    runGit(['commit', '-m', 'feat!: first v9-only'], { cwd: fxE2.workDir });
    const firstShaE2 = runGit(['rev-parse', 'HEAD'], { cwd: fxE2.workDir }).trim();
    fxE2.write('src/plugin2.ts', 'export const evt2 = () => "updaterEvent";\n');
    runGit(['add', 'src/plugin2.ts'], { cwd: fxE2.workDir });
    runGit(['commit', '-m', 'feat!: second v9-only'], { cwd: fxE2.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxE2.workDir });

    const tickFileE2 = path.join(dirE2, 'codex-ran.flag');
    const tickSkipCodexPath = path.join(tmpRoot, 'tick-skip-codex.mjs');
    fs.writeFileSync(
      tickSkipCodexPath,
      `#!/usr/bin/env node\nimport fs from 'node:fs';\nfs.writeFileSync(${JSON.stringify(tickFileE2)}, '1');\nconsole.log("BACKPORT_DECISION: NOT_APPLICABLE");\n`,
      { mode: 0o755 },
    );
    const resEDeferSecond = runBackportV9ToV8({
      repoRoot: fxE2.workDir,
      configPath: fxE2.cfgPath,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: tickSkipCodexPath,
      codexApiKey: 'test-openai-key',
      verifyReserveMs: 120_000,
      totalBudgetMs: 120_000 + MIN_CODEX_BUDGET_MS + 30_000,
      now: () => (fs.existsSync(tickFileE2) ? 1_040_000 : 1_000_000),
    });
    assert.equal(resEDeferSecond.status, 'recorded-skips');
    assert.equal(resEDeferSecond.skipped[0].sha, firstShaE2);

    // 4f. Secret-env isolation + failed-candidate node_modules invalidation
    const dirF = path.join(tmpRoot, 'case-f');
    fs.mkdirSync(dirF, { recursive: true });
    const fxF = createFixtureRepo(dirF);
    const guardCmd = 'node env-guard.mjs';
    runGit(['checkout', 'v8'], { cwd: fxF.workDir });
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
    runGit(['add', 'env-guard.mjs', 'package.json'], { cwd: fxF.workDir });
    runGit(['commit', '-m', 'ci: add env secret guard scripts'], { cwd: fxF.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxF.workDir });

    runGit(['checkout', 'main'], { cwd: fxF.workDir });
    fxF.write('src/plugin.ts', 'export const mode = "env-checked";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxF.workDir });
    runGit(['commit', '-m', 'fix(web): clean commit for env check'], { cwd: fxF.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxF.workDir });
    // Populate stale pre-existing node_modules from main; script must discard and reinstall v8 deps before verifying
    const staleMainPkgDir = path.join(fxF.workDir, 'node_modules', 'stale-main-pkg');
    fs.mkdirSync(staleMainPkgDir, { recursive: true });
    fs.writeFileSync(path.join(staleMainPkgDir, 'index.js'), 'export const v9Only = true;\n');

    const fakeBunDirF = path.join(dirF, 'fake-bin');
    fs.mkdirSync(fakeBunDirF, { recursive: true });
    const bunInstallFlagF = path.join(dirF, 'bun-install.flag');
    const fakeBunJsF = path.join(dirF, 'fake-bun.mjs');
    fs.writeFileSync(
      fakeBunJsF,
      [
        'import fs from "node:fs";',
        'import { execFileSync } from "node:child_process";',
        'for (const k of ["GH_TOKEN","GITHUB_TOKEN","CODEX_API_KEY","OPENAI_API_KEY","NPM_TOKEN","SSH_AUTH_SOCK"]) {',
        '  if (process.env[k]) { console.error("LEAK:" + k); process.exit(99); }',
        '}',
        'const args = process.argv.slice(2);',
        'if (args[0] === "install") {',
        '  if (fs.existsSync("node_modules/stale-main-pkg")) { console.error("STALE_NODE_MODULES_NOT_REMOVED"); process.exit(97); }',
        `  fs.writeFileSync(${JSON.stringify(bunInstallFlagF)}, "1");`,
        '  fs.mkdirSync("node_modules", { recursive: true });',
        '  process.exit(0);',
        '}',
        'if (args[0] === "run") {',
        '  execFileSync(process.execPath, ["env-guard.mjs"], { stdio: "inherit" });',
        '  process.exit(0);',
        '}',
        'process.exit(0);',
      ].join('\n'),
    );
    fs.writeFileSync(
      path.join(fakeBunDirF, 'bun'),
      `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeBunJsF)} "$@"\n`,
      { mode: 0o755 },
    );

    const failCodexPath = path.join(tmpRoot, 'fail-if-called.mjs');
    fs.writeFileSync(failCodexPath, '#!/usr/bin/env node\nprocess.exit(98);\n', { mode: 0o755 });

    const prevEnv = {
      GH_TOKEN: process.env.GH_TOKEN,
      GITHUB_TOKEN: process.env.GITHUB_TOKEN,
      CODEX_API_KEY: process.env.CODEX_API_KEY,
      OPENAI_API_KEY: process.env.OPENAI_API_KEY,
      PATH: process.env.PATH,
    };
    process.env.GH_TOKEN = 'secret-gh-token';
    process.env.GITHUB_TOKEN = 'secret-github-token';
    process.env.CODEX_API_KEY = 'secret-codex-key';
    process.env.OPENAI_API_KEY = 'secret-openai-key';
    process.env.PATH = `${fakeBunDirF}${path.delimiter}${prevEnv.PATH || ''}`;
    try {
      const resF = runBackportV9ToV8({
        repoRoot: fxF.workDir,
        configPath: fxF.cfgPath,
        skipPush: true,
        skipBuildChecks: false,
        codexBin: failCodexPath,
      });
      assert.equal(resF.status, 'created-pr');
      assert.equal(fs.existsSync(bunInstallFlagF), true, 'Unverified pre-existing node_modules must trigger bun install');
      assert.equal(
        fs.existsSync(staleMainPkgDir),
        false,
        'Stale pre-existing node_modules must be removed before verification',
      );
    } finally {
      for (const [k, v] of Object.entries(prevEnv)) {
        if (v === undefined) {
          delete process.env[k];
        } else {
          process.env[k] = v;
        }
      }
    }

    const taintedTracker = { installedKey: 'tainted-candidate-deps' };
    fs.mkdirSync(path.join(fxF.workDir, 'node_modules/stale-pkg'), { recursive: true });
    resetBranchToBase(fxF.workDir, 'origin/v8', taintedTracker, 'base-deps-key');
    assert.equal(fs.existsSync(path.join(fxF.workDir, 'node_modules')), false);
    assert.equal(taintedTracker.installedKey, null);

    // 4g. Constraint restore throwing inside applyConstraints falls back cleanly to Codex
    const dirG = path.join(tmpRoot, 'case-g');
    fs.mkdirSync(dirG, { recursive: true });
    const fxG = createFixtureRepo(dirG);
    runGit(['checkout', 'main'], { cwd: fxG.workDir });
    runGit(['rm', 'android/build.gradle'], { cwd: fxG.workDir });
    runGit(['commit', '-m', 'fix: remove gradle file cleanly'], { cwd: fxG.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxG.workDir });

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
    runGit(['checkout', 'main'], { cwd: fxH.workDir });
    fxH.write('src/a.ts', 'export const a = 1;\n');
    runGit(['add', 'src/a.ts'], { cwd: fxH.workDir });
    runGit(['commit', '-m', 'fix: parent A'], {
      cwd: fxH.workDir,
      env: { ...buildSanitizedToolEnv(), GIT_COMMITTER_DATE: '2026-01-10T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-10T00:00:00Z' },
    });
    const shaA = runGit(['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
    runGit(['checkout', '-b', 'side-q'], { cwd: fxH.workDir });
    fxH.write('src/q.ts', 'export const q = 1;\n');
    runGit(['add', 'src/q.ts'], { cwd: fxH.workDir });
    runGit(['commit', '-m', 'fix: child Q with older date'], {
      cwd: fxH.workDir,
      env: { ...buildSanitizedToolEnv(), GIT_COMMITTER_DATE: '2026-01-01T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-01T00:00:00Z' },
    });
    runGit(['checkout', 'main'], { cwd: fxH.workDir });
    fxH.write('src/p.ts', 'export const p = 1;\n');
    runGit(['add', 'src/p.ts'], { cwd: fxH.workDir });
    runGit(['commit', '-m', 'fix: sibling P'], {
      cwd: fxH.workDir,
      env: { ...buildSanitizedToolEnv(), GIT_COMMITTER_DATE: '2026-01-11T00:00:00Z', GIT_AUTHOR_DATE: '2026-01-11T00:00:00Z' },
    });
    runGit(['merge', '--no-ff', 'side-q', '-m', 'Merge side-q'], { cwd: fxH.workDir });
    const mergeShaH = runGit(['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxH.workDir });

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
    runGit(['checkout', 'main'], { cwd: fxI.workDir });
    fxI.write('CHANGELOG.md', '## 9.0.4\n');
    runGit(['add', 'CHANGELOG.md'], { cwd: fxI.workDir });
    runGit(['commit', '-m', 'chore(release): 9.0.4'], { cwd: fxI.workDir });
    runGit(['push', 'origin', 'main'], { cwd: fxI.workDir });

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

    // 4j. Two-job --prepare-only -> --publish-artifact roundtrip on a fresh second clone (PR + error paths)
    const dirJ = path.join(tmpRoot, 'case-j');
    fs.mkdirSync(dirJ, { recursive: true });
    const fxJ = createFixtureRepo(dirJ);
    runGit(['checkout', 'main'], { cwd: fxJ.workDir });
    fxJ.write('CHANGELOG.md', '## 9.0.5\n');
    runGit(['add', 'CHANGELOG.md'], { cwd: fxJ.workDir });
    runGit(['commit', '-m', 'chore(release): 9.0.5'], { cwd: fxJ.workDir });
    const releaseShaJ = runGit(['rev-parse', 'HEAD'], { cwd: fxJ.workDir }).trim();
    fxJ.write('src/plugin.ts', 'export const mode = "two-job-ok";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxJ.workDir });
    runGit(['commit', '-m', 'fix(web): prepared cherry-pick'], { cwd: fxJ.workDir });
    const fixShaJ = runGit(['rev-parse', 'HEAD'], { cwd: fxJ.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxJ.workDir });

    const artifactDirJ = path.join(dirJ, 'artifact');
    const prepResJ = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: artifactDirJ,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepResJ.status, 'prepared-pr');
    assert.equal(prepResJ.hasArtifact, true);
    assert.ok(fs.existsSync(path.join(artifactDirJ, 'result.json')));
    assert.ok(fs.existsSync(path.join(artifactDirJ, 'candidate.patch')));

    const publishCloneJ = path.join(dirJ, 'publish-clone');
    runGit(['clone', fxJ.remoteDir, publishCloneJ]);
    runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneJ });
    runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneJ });
    const concurrentShaJ = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
    const seedResJ = persistStateToStateBranch({
      repoRoot: fxJ.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: concurrentShaJ,
        updatedAt: '2026-01-01T00:00:00.000Z',
        entries: {
          [concurrentShaJ]: {
            status: 'skipped',
            method: 'skip',
            reason: 'concurrent-run',
            subject: 'chore: concurrent entry',
          },
        },
      },
      skipPush: false,
    });
    assert.equal(seedResJ.ok, true);
    const pubResJ = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artifactDirJ,
      configPath: fxJ.cfgPath,
      skipPush: false,
    });
    assert.equal(pubResJ.status, 'created-pr');
    assert.equal(pubResJ.createdPrs[0].sha, fixShaJ);
    const remoteStateJ = readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(remoteStateJ.entries[concurrentShaJ]?.reason, 'concurrent-run');
    assert.equal(remoteStateJ.entries[releaseShaJ].status, 'skipped');
    const publishedLogJ = runGit(['log', '-1', '--format=%B', `origin/backport/v9-to-v8-${fixShaJ.slice(0, 8)}`], {
      cwd: publishCloneJ,
    });
    assert.match(publishedLogJ, new RegExp(`Backported-from: ${fixShaJ}`));
    const publishedBranchJ = `backport/v9-to-v8-${fixShaJ.slice(0, 8)}`;
    const expectedHeadShaJ = runGit(['rev-parse', `origin/${publishedBranchJ}`], { cwd: publishCloneJ }).trim();
    assert.equal(remoteStateJ.publishedHeads?.[publishedBranchJ]?.headSha, expectedHeadShaJ);
    assert.equal(remoteStateJ.publishedHeads?.[publishedBranchJ]?.sourceSha, fixShaJ);

    // Recover missing publishedHeads on replay of exact matching remote head; refuse tampered head
    const stateWithoutHeadsJ = { ...remoteStateJ };
    delete stateWithoutHeadsJ.publishedHeads;
    persistStateToStateBranch({
      repoRoot: publishCloneJ,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: stateWithoutHeadsJ,
      skipPush: false,
    });
    const recoveredJ = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artifactDirJ,
      configPath: fxJ.cfgPath,
      skipPush: false,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(recoveredJ.status, 'created-pr');
    const stateAfterRecoverJ = readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(stateAfterRecoverJ.publishedHeads?.[publishedBranchJ]?.headSha, expectedHeadShaJ);
    // Reset publishedHeads and verify tampered head is rejected
    persistStateToStateBranch({
      repoRoot: publishCloneJ,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: stateWithoutHeadsJ,
      skipPush: false,
    });
    runGit(['checkout', '-B', 'tamper-tmp', expectedHeadShaJ], { cwd: publishCloneJ });
    fs.writeFileSync(path.join(publishCloneJ, 'tamper.txt'), 'tampered\n');
    runGit(['add', 'tamper.txt'], { cwd: publishCloneJ });
    runGit(['commit', '-m', 'tampered'], { cwd: publishCloneJ });
    const tamperedHeadJ = runGit(['rev-parse', 'HEAD'], { cwd: publishCloneJ }).trim();
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artifactDirJ,
          configPath: fxJ.cfgPath,
          skipPush: false,
          findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: tamperedHeadJ }],
        }),
      /Refusing to recover publishedHeads/,
    );
    const stateAfterTamperJ = readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(stateAfterTamperJ.publishedHeads, undefined);
    // Reopened PR between prepare and publish refuses automatic recovery & refresh without writing publishedHeads
    const reopenedRecoveryRes = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artifactDirJ,
      configPath: fxJ.cfgPath,
      skipPush: false,
      checkPrReopened: () => true,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(reopenedRecoveryRes.status, 'open-pr-exists');
    assert.equal(
      readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json').publishedHeads,
      undefined,
    );
    // Scheduled recovery preserves original version even when a sibling PR reserves a higher version (including lazy thunks)
    const artDirSchedRecover = path.join(dirJ, 'art-sched-recover');
    const prepSchedRecoverDup = runBackportV9ToV8({
      repoRoot: publishCloneJ,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: path.join(dirJ, 'art-sched-recover-dup'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[publishedBranchJ, () => '8.54.4'], ['backport/v9-to-v8-99999999', () => '8.54.4']],
      findOpenPrs: () => [
        { number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepSchedRecoverDup.status, 'nothing-new');
    const prepSchedRecover = runBackportV9ToV8({
      repoRoot: publishCloneJ,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: artDirSchedRecover,
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[publishedBranchJ, () => '8.54.4'], ['backport/v9-to-v8-99999999', () => '8.54.5']],
      findOpenPrs: () => [
        { number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepSchedRecover.status, 'prepared-pr');
    const schedArtJson = JSON.parse(fs.readFileSync(path.join(artDirSchedRecover, 'result.json'), 'utf8'));
    assert.equal(schedArtJson.pr.recoverPublishedHeadOnly, true);
    assert.equal(schedArtJson.pr.refreshExistingPr, false);
    assert.equal(schedArtJson.pr.versionInfo.toVersion, '8.54.4');
    // Byte-exact message check rejects whitespace/blank-line tampering
    runGit(['checkout', '-B', 'msg-tamper-tmp', expectedHeadShaJ], { cwd: publishCloneJ });
    const expectedOrigRawMsg = runGit(['log', '-1', '--format=%B', expectedHeadShaJ], { cwd: publishCloneJ });
    runGit(['commit', '--amend', '--cleanup=verbatim', '-m', `  ${expectedOrigRawMsg}\n   \n`], { cwd: publishCloneJ });
    const msgTamperedHeadJ = runGit(['rev-parse', 'HEAD'], { cwd: publishCloneJ }).trim();
    assert.notEqual(msgTamperedHeadJ, expectedHeadShaJ);
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artDirSchedRecover,
          configPath: fxJ.cfgPath,
          skipPush: false,
          findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: msgTamperedHeadJ }],
        }),
      /Refusing to recover publishedHeads/,
    );
    runGit(['checkout', '--detach', expectedHeadShaJ], { cwd: publishCloneJ });
    tryRunGit(['branch', '-D', 'msg-tamper-tmp'], { cwd: publishCloneJ });
    const pubSchedRecoverReopened = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artDirSchedRecover,
      configPath: fxJ.cfgPath,
      skipPush: false,
      checkPrReopened: () => true,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(pubSchedRecoverReopened.status, 'open-pr-exists');
    let splitPreWriteChecks = 0;
    const pubSchedRecoverPreWriteBlocked = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artDirSchedRecover,
      configPath: fxJ.cfgPath,
      skipPush: false,
      checkPrReopened: () => {
        splitPreWriteChecks += 1;
        return splitPreWriteChecks > 1;
      },
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(pubSchedRecoverPreWriteBlocked.status, 'created-pr');
    assert.equal(splitPreWriteChecks, 2);
    assert.equal(
      readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json')
        .publishedHeads?.[publishedBranchJ],
      undefined,
    );
    const pubSchedRecover = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artDirSchedRecover,
      configPath: fxJ.cfgPath,
      skipPush: false,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(pubSchedRecover.status, 'created-pr');
    assert.equal(
      runGit(['rev-parse', `origin/${publishedBranchJ}`], { cwd: publishCloneJ }).trim(),
      expectedHeadShaJ,
    );
    const pubSchedRecoverRec = readJsonFromGitRef(
      publishCloneJ,
      'origin/backport/v9-to-v8-state',
      '.github/v9-backport-state.json',
    ).publishedHeads?.[publishedBranchJ];
    assert.equal(pubSchedRecoverRec?.headSha, expectedHeadShaJ);
    assert.match(String(pubSchedRecoverRec?.updatedAt || ''), /\.000Z$/);
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artDirSchedRecover,
          configPath: fxJ.cfgPath,
          skipPush: false,
          findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: tamperedHeadJ }],
        }),
      /Refusing to recover publishedHeads/,
    );
    runGit(['checkout', '--detach', expectedHeadShaJ], { cwd: publishCloneJ });
    tryRunGit(['branch', '-D', 'tamper-tmp'], { cwd: publishCloneJ });
    // Explicit dispatch override still writes publishedHeads even when checkPrReopened returns true
    const artDirExplicitOverride = path.join(dirJ, 'art-explicit-override');
    const prepExplicitOverride = runBackportV9ToV8({
      repoRoot: publishCloneJ,
      configPath: fxJ.cfgPath,
      commitSha: fixShaJ,
      prepareOnly: true,
      outputDir: artDirExplicitOverride,
      skipPush: true,
      skipBuildChecks: true,
      openResolutions: [[publishedBranchJ, () => '8.54.4']],
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(prepExplicitOverride.status, 'prepared-pr');
    persistStateToStateBranch({
      repoRoot: publishCloneJ,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: stateWithoutHeadsJ,
      skipPush: false,
    });
    const pubExplicitOverride = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artDirExplicitOverride,
      configPath: fxJ.cfgPath,
      skipPush: false,
      checkPrReopened: () => true,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(pubExplicitOverride.status, 'created-pr');
    const explicitHeadSha = pubExplicitOverride.createdPrs[0]?.headSha;
    assert.ok(explicitHeadSha);
    assert.equal(
      runGit(['rev-parse', `origin/${publishedBranchJ}`], { cwd: publishCloneJ }).trim(),
      explicitHeadSha,
    );
    assert.equal(
      readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json')
        .publishedHeads?.[publishedBranchJ]?.headSha,
      explicitHeadSha,
    );
    // Missing/non-numeric PR number fails closed in live lifecycle checks
    assert.equal(
      isPrClosedOrReopenedForPublish(
        { options: {}, skipPush: false, ghToken: 'tok', repoSlug: 'Cap-go/capacitor-updater', ghEnv: {}, secretsToRedact: [] },
        { number: null },
      ),
      true,
    );
    assert.equal(
      isPrClosedOrReopenedForPublish(
        { options: {}, skipPush: false, ghToken: 'tok', repoSlug: 'Cap-go/capacitor-updater', ghEnv: {}, secretsToRedact: [] },
        { number: '' },
      ),
      true,
    );
    // Unbound publishedHeads record (prNumber: null) triggers checked recovery and binds numeric prNumber
    const stateWithUnboundPr = {
      ...stateWithoutHeadsJ,
      publishedHeads: {
        [publishedBranchJ]: {
          headSha: expectedHeadShaJ,
          sourceSha: fixShaJ,
          prNumber: null,
          updatedAt: '2026-01-01T00:00:00.000Z',
        },
      },
    };
    runGit(['push', '--force', 'origin', `${expectedHeadShaJ}:refs/heads/${publishedBranchJ}`], { cwd: publishCloneJ });
    persistStateToStateBranch({
      repoRoot: publishCloneJ,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: stateWithUnboundPr,
      skipPush: false,
    });
    const prepUnboundRecover = runBackportV9ToV8({
      repoRoot: publishCloneJ,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: path.join(dirJ, 'art-unbound-recover'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[publishedBranchJ, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepUnboundRecover.status, 'prepared-pr');
    assert.equal(
      JSON.parse(fs.readFileSync(path.join(dirJ, 'art-unbound-recover', 'result.json'), 'utf8')).pr.recoverPublishedHeadOnly,
      true,
    );
    const pubUnboundRecover = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: path.join(dirJ, 'art-unbound-recover'),
      configPath: fxJ.cfgPath,
      skipPush: false,
      findOpenPrs: () => [{ number: '501', headRefName: publishedBranchJ, headRefOid: expectedHeadShaJ }],
    });
    assert.equal(pubUnboundRecover.status, 'created-pr');
    assert.equal(
      readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json')
        .publishedHeads?.[publishedBranchJ]?.prNumber,
      '501',
    );

    // Permanent recovery mismatch skips source 1 in prepareOnly and prepares source 2
    const recoverSkipDir = path.join(dirJ, 'recover-mismatch-continue');
    fs.mkdirSync(recoverSkipDir, { recursive: true });
    const fxRecSkip = createFixtureRepo(recoverSkipDir);
    runGit(['checkout', 'main'], { cwd: fxRecSkip.workDir });
    fxRecSkip.write('src/rec1.ts', 'export const rec1 = 1;\n');
    runGit(['add', 'src/rec1.ts'], { cwd: fxRecSkip.workDir });
    runGit(['commit', '-m', 'fix(web): recovery candidate one'], { cwd: fxRecSkip.workDir });
    const recSrc1 = runGit(['rev-parse', 'HEAD'], { cwd: fxRecSkip.workDir }).trim();
    fxRecSkip.write('src/rec2.ts', 'export const rec2 = 2;\n');
    runGit(['add', 'src/rec2.ts'], { cwd: fxRecSkip.workDir });
    runGit(['commit', '-m', 'fix(web): recovery candidate two'], { cwd: fxRecSkip.workDir });
    const recSrc2 = runGit(['rev-parse', 'HEAD'], { cwd: fxRecSkip.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxRecSkip.workDir });
    const recBranch1 = `backport/v9-to-v8-${recSrc1.slice(0, 8)}`;
    runGit(['checkout', '-B', recBranch1, 'origin/v8'], { cwd: fxRecSkip.workDir });
    fxRecSkip.write('src/rec1.ts', 'export const rec1 = 999;\n');
    const recPkg1 = JSON.parse(fs.readFileSync(path.join(fxRecSkip.workDir, 'package.json'), 'utf8'));
    recPkg1.version = '8.54.4';
    fxRecSkip.write('package.json', `${JSON.stringify(recPkg1, null, 2)}\n`);
    runGit(['add', 'src/rec1.ts', 'package.json'], { cwd: fxRecSkip.workDir });
    runGit(['commit', '-m', `chore(backport): fix(web): recovery candidate one (v8)\n\nBackported-from: ${recSrc1}\nBackport-method: cherry-pick`], { cwd: fxRecSkip.workDir });
    const recHead1 = runGit(['rev-parse', 'HEAD'], { cwd: fxRecSkip.workDir }).trim();
    runGit(['push', 'origin', recBranch1], { cwd: fxRecSkip.workDir });
    runGit(['checkout', 'main'], { cwd: fxRecSkip.workDir });
    const prepRecSkip = runBackportV9ToV8({
      repoRoot: fxRecSkip.workDir,
      configPath: fxRecSkip.cfgPath,
      prepareOnly: true,
      outputDir: path.join(recoverSkipDir, 'art-rec-skip'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[recBranch1, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '601', headRefName: recBranch1, headRefOid: recHead1, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepRecSkip.status, 'prepared-pr');
    assert.equal(
      JSON.parse(fs.readFileSync(path.join(recoverSkipDir, 'art-rec-skip', 'result.json'), 'utf8')).pr.sha,
      recSrc2,
    );

    // Closed-unmerged conflict draft skips an otherwise exactly recoverable candidate when conflictDrafts is enabled
    const closedConflictDir = path.join(dirJ, 'recover-closed-conflict-draft');
    fs.mkdirSync(closedConflictDir, { recursive: true });
    const fxClosed = createFixtureRepo(closedConflictDir);
    const closedCfg = JSON.parse(fs.readFileSync(fxClosed.cfgPath, 'utf8'));
    closedCfg.v9Backport = { ...(closedCfg.v9Backport || {}), conflictDrafts: true };
    fs.writeFileSync(fxClosed.cfgPath, `${JSON.stringify(closedCfg, null, 2)}\n`);
    runGit(['checkout', 'main'], { cwd: fxClosed.workDir });
    fxClosed.write('src/closed1.ts', 'export const closed1 = 1;\n');
    runGit(['add', 'src/closed1.ts'], { cwd: fxClosed.workDir });
    runGit(['commit', '-m', 'fix(web): closed draft candidate one'], { cwd: fxClosed.workDir });
    const closedSrc1 = runGit(['rev-parse', 'HEAD'], { cwd: fxClosed.workDir }).trim();
    fxClosed.write('src/closed2.ts', 'export const closed2 = 2;\n');
    runGit(['add', 'src/closed2.ts'], { cwd: fxClosed.workDir });
    runGit(['commit', '-m', 'fix(web): pending candidate two'], { cwd: fxClosed.workDir });
    const closedSrc2 = runGit(['rev-parse', 'HEAD'], { cwd: fxClosed.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxClosed.workDir });
    const closedBranch1 = `backport/v9-to-v8-${closedSrc1.slice(0, 8)}`;
    const prepClosedSeed = runBackportV9ToV8({
      repoRoot: fxClosed.workDir,
      configPath: fxClosed.cfgPath,
      commitSha: closedSrc1,
      prepareOnly: true,
      outputDir: path.join(closedConflictDir, 'art-seed'),
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepClosedSeed.status, 'prepared-pr');
    const pubClosedSeed = publishPreparedBackport({
      repoRoot: fxClosed.workDir,
      artifactDir: path.join(closedConflictDir, 'art-seed'),
      configPath: fxClosed.cfgPath,
      skipPush: false,
      findOpenPrs: () => [],
    });
    assert.equal(pubClosedSeed.status, 'created-pr');
    const closedHead1 = runGit(['rev-parse', `origin/${closedBranch1}`], { cwd: fxClosed.workDir }).trim();
    // Clear publishedHeads so source 1 is an unrecorded clean bot PR with an exact recoverable head
    persistStateToStateBranch({
      repoRoot: fxClosed.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: fxClosed.mainUntilSha,
        updatedAt: '2026-01-01T00:00:00.000Z',
        entries: {},
      },
      skipPush: false,
    });
    const prepClosedControl = runBackportV9ToV8({
      repoRoot: fxClosed.workDir,
      configPath: fxClosed.cfgPath,
      prepareOnly: true,
      outputDir: path.join(closedConflictDir, 'art-control'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[closedBranch1, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '611', headRefName: closedBranch1, headRefOid: closedHead1, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(prepClosedControl.status, 'prepared-pr');
    const closedControlArt = JSON.parse(fs.readFileSync(path.join(closedConflictDir, 'art-control', 'result.json'), 'utf8'));
    assert.equal(closedControlArt.pr.sha, closedSrc1);
    assert.equal(closedControlArt.pr.recoverPublishedHeadOnly, true);

    let closedDraftLookups = 0;
    const prepRecClosedConflict = runBackportV9ToV8({
      repoRoot: fxClosed.workDir,
      configPath: fxClosed.cfgPath,
      prepareOnly: true,
      outputDir: path.join(closedConflictDir, 'art-rec-closed-conflict'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      openResolutions: [[closedBranch1, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '611', headRefName: closedBranch1, headRefOid: closedHead1, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
      lookupPrState: (branch) => {
        if (branch === `${closedBranch1}-conflict`) {
          closedDraftLookups += 1;
          return { status: 'closed-unmerged', prNumber: '88' };
        }
        return { status: 'none', prNumber: null };
      },
    });
    assert.ok(closedDraftLookups >= 1);
    assert.equal(prepRecClosedConflict.status, 'prepared-pr');
    const closedSkipArt = JSON.parse(
      fs.readFileSync(path.join(closedConflictDir, 'art-rec-closed-conflict', 'result.json'), 'utf8'),
    );
    assert.equal(closedSkipArt.pr.sha, closedSrc2);
    assert.notEqual(closedSkipArt.pr.recoverPublishedHeadOnly, true);

    // Full-queue recovery prioritization: pending source 1 without PR must not starve recovery of source 2 at maxOpenPrs=1
    const recoverPrioDir = path.join(dirJ, 'recover-priority-full-queue');
    fs.mkdirSync(recoverPrioDir, { recursive: true });
    const fxRecPrio = createFixtureRepo(recoverPrioDir);
    runGit(['checkout', 'main'], { cwd: fxRecPrio.workDir });
    fxRecPrio.write('src/pending1.ts', 'export const pending1 = 1;\n');
    runGit(['add', 'src/pending1.ts'], { cwd: fxRecPrio.workDir });
    runGit(['commit', '-m', 'fix(web): pending source one'], { cwd: fxRecPrio.workDir });
    fxRecPrio.write('src/recover2.ts', 'export const recover2 = 2;\n');
    runGit(['add', 'src/recover2.ts'], { cwd: fxRecPrio.workDir });
    runGit(['commit', '-m', 'fix(web): recoverable source two'], { cwd: fxRecPrio.workDir });
    const recPrioSrc2 = runGit(['rev-parse', 'HEAD'], { cwd: fxRecPrio.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxRecPrio.workDir });
    const recPrioBranch2 = `backport/v9-to-v8-${recPrioSrc2.slice(0, 8)}`;
    const prepRecPrioOrig = runBackportV9ToV8({
      repoRoot: fxRecPrio.workDir,
      configPath: fxRecPrio.cfgPath,
      commitSha: recPrioSrc2,
      prepareOnly: true,
      outputDir: path.join(recoverPrioDir, 'art-seed'),
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepRecPrioOrig.status, 'prepared-pr');
    const pubRecPrioSeed = publishPreparedBackport({
      repoRoot: fxRecPrio.workDir,
      artifactDir: path.join(recoverPrioDir, 'art-seed'),
      configPath: fxRecPrio.cfgPath,
      skipPush: false,
      findOpenPrs: () => [],
    });
    assert.equal(pubRecPrioSeed.status, 'created-pr');
    const recPrioHead2 = runGit(['rev-parse', `origin/${recPrioBranch2}`], { cwd: fxRecPrio.workDir }).trim();
    // Clear publishedHeads to simulate pre-registry clean bot PR at capacity
    persistStateToStateBranch({
      repoRoot: fxRecPrio.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: fxRecPrio.mainUntilSha,
        updatedAt: '2026-01-01T00:00:00.000Z',
        entries: {},
      },
      skipPush: false,
    });
    const prepRecPrio = runBackportV9ToV8({
      repoRoot: fxRecPrio.workDir,
      configPath: fxRecPrio.cfgPath,
      prepareOnly: true,
      outputDir: path.join(recoverPrioDir, 'art-rec-prio'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 1,
      openResolutions: [[recPrioBranch2, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '602', headRefName: recPrioBranch2, headRefOid: recPrioHead2, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepRecPrio.status, 'prepared-pr');
    const recPrioArt = JSON.parse(fs.readFileSync(path.join(recoverPrioDir, 'art-rec-prio', 'result.json'), 'utf8'));
    assert.equal(recPrioArt.pr.sha, recPrioSrc2);
    assert.equal(recPrioArt.pr.recoverPublishedHeadOnly, true);

    // Raw non-UTF-8 byte equality rejects 0xff vs UTF-8 U+FFFD (ef bf bd)
    const rawCommitBase = runGit(['cat-file', 'commit', recPrioHead2], { cwd: fxRecPrio.workDir, encoding: null });
    const rawHeaderSep = rawCommitBase.indexOf(Buffer.from('\n\n'));
    assert.notEqual(rawHeaderSep, -1);
    const rawHeader = rawCommitBase.subarray(0, rawHeaderSep + 2);
    const rawBody = rawCommitBase.subarray(rawHeaderSep + 2);
    const badByteCommitSha = runGit(['hash-object', '-t', 'commit', '-w', '--stdin'], {
      cwd: fxRecPrio.workDir,
      input: Buffer.concat([rawHeader, Buffer.from([0xff]), rawBody]),
    }).trim();
    const recPrioTree = runGit(['rev-parse', `${recPrioHead2}^{tree}`], { cwd: fxRecPrio.workDir }).trim();
    const recPrioBase = runGit(['rev-parse', `${recPrioHead2}^`], { cwd: fxRecPrio.workDir }).trim();
    assert.equal(
      doesRemoteHeadMatchStagedCommit({
        repoRoot: fxRecPrio.workDir,
        remoteHead: badByteCommitSha,
        baseV8Sha: recPrioBase,
        stagedTreeSha: recPrioTree,
        commitMsg: `\ufffd${rawBody.toString('utf8')}`,
        branchName: recPrioBranch2,
        skipRemoteFetch: true,
        ghToken: '',
        secretsToRedact: [],
      }),
      false,
    );
    assert.equal(
      doesRemoteHeadMatchStagedCommit({
        repoRoot: fxRecPrio.workDir,
        remoteHead: recPrioHead2,
        baseV8Sha: recPrioBase,
        stagedTreeSha: recPrioTree,
        commitMsg: rawBody.toString('utf8'),
        branchName: recPrioBranch2,
        skipRemoteFetch: true,
        ghToken: '',
        secretsToRedact: [],
      }),
      true,
    );

    // Empty recovery candidate retires its obsolete PR before recording a skip
    const emptyRecDir = path.join(dirJ, 'recover-empty-retire');
    fs.mkdirSync(emptyRecDir, { recursive: true });
    const fxEmptyRec = createFixtureRepo(emptyRecDir);
    runGit(['checkout', 'main'], { cwd: fxEmptyRec.workDir });
    fxEmptyRec.write('src/manual.ts', 'export const manual = 1;\n');
    runGit(['add', 'src/manual.ts'], { cwd: fxEmptyRec.workDir });
    runGit(['commit', '-m', 'fix(web): manually applied on v8'], { cwd: fxEmptyRec.workDir });
    const emptyRecSrc = runGit(['rev-parse', 'HEAD'], { cwd: fxEmptyRec.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxEmptyRec.workDir });
    const emptyRecBranch = `backport/v9-to-v8-${emptyRecSrc.slice(0, 8)}`;
    const prepEmptySeed = runBackportV9ToV8({
      repoRoot: fxEmptyRec.workDir,
      configPath: fxEmptyRec.cfgPath,
      commitSha: emptyRecSrc,
      prepareOnly: true,
      outputDir: path.join(emptyRecDir, 'art-seed'),
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepEmptySeed.status, 'prepared-pr');
    assert.equal(
      publishPreparedBackport({
        repoRoot: fxEmptyRec.workDir,
        artifactDir: path.join(emptyRecDir, 'art-seed'),
        configPath: fxEmptyRec.cfgPath,
        skipPush: false,
        findOpenPrs: () => [],
      }).status,
      'created-pr',
    );
    const emptyRecHead = runGit(['rev-parse', `origin/${emptyRecBranch}`], { cwd: fxEmptyRec.workDir }).trim();
    runGit(['checkout', 'v8'], { cwd: fxEmptyRec.workDir });
    fxEmptyRec.write('src/manual.ts', 'export const manual = 1;\n');
    runGit(['add', 'src/manual.ts'], { cwd: fxEmptyRec.workDir });
    runGit(['commit', '-m', 'fix(web): apply manual change directly'], { cwd: fxEmptyRec.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxEmptyRec.workDir });
    persistStateToStateBranch({
      repoRoot: fxEmptyRec.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: { lastReviewedMainSha: fxEmptyRec.mainUntilSha, updatedAt: '2026-01-01T00:00:00.000Z', entries: {} },
      skipPush: false,
    });
    const emptyRecArtDir = path.join(emptyRecDir, 'art-empty-retire');
    const prepEmptyRec = runBackportV9ToV8({
      repoRoot: fxEmptyRec.workDir,
      configPath: fxEmptyRec.cfgPath,
      prepareOnly: true,
      outputDir: emptyRecArtDir,
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 1,
      openResolutions: [[emptyRecBranch, () => '8.54.4']],
      findOpenPrs: () => [
        { number: '603', headRefName: emptyRecBranch, headRefOid: emptyRecHead, hasConflicts: false, needsRefresh: false, untouchedBotHead: true },
      ],
    });
    assert.equal(prepEmptyRec.status, 'prepared-close-pr');
    const emptyRecArt = JSON.parse(fs.readFileSync(path.join(emptyRecArtDir, 'result.json'), 'utf8'));
    assert.equal(emptyRecArt.stateChanged, false);
    assert.equal(emptyRecArt.closePr.sha, emptyRecSrc);
    assert.equal(emptyRecArt.closePr.branchName, emptyRecBranch);
    assert.equal(emptyRecArt.closePr.prNumber, '603');
    assert.equal(emptyRecArt.closePr.reason, 'no-effective-changes');
    assert.equal(emptyRecArt.closePr.recordStatus, 'skipped');
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: fxEmptyRec.workDir,
          artifactDir: emptyRecArtDir,
          configPath: fxEmptyRec.cfgPath,
          skipPush: false,
          findOpenPrs: () => [{ number: '603', headRefName: emptyRecBranch, headRefOid: emptyRecHead }],
          closePr: () => {
            throw new Error('close failed');
          },
        }),
      /close failed/,
    );
    assert.equal(
      readJsonFromGitRef(fxEmptyRec.workDir, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json')
        ?.entries?.[emptyRecSrc],
      undefined,
    );
    const pubEmptyRec = publishPreparedBackport({
      repoRoot: fxEmptyRec.workDir,
      artifactDir: emptyRecArtDir,
      configPath: fxEmptyRec.cfgPath,
      skipPush: false,
      findOpenPrs: () => [{ number: '603', headRefName: emptyRecBranch, headRefOid: emptyRecHead }],
      closePr: ({ closePr }) => ({ prNumber: closePr.prNumber, branch: closePr.branchName, sha: closePr.sha, reason: closePr.reason }),
    });
    assert.equal(pubEmptyRec.status, 'closed-pr');
    const emptyRecEntry = readJsonFromGitRef(
      fxEmptyRec.workDir,
      'origin/backport/v9-to-v8-state',
      '.github/v9-backport-state.json',
    )?.entries?.[emptyRecSrc];
    assert.equal(emptyRecEntry?.status, 'skipped');
    assert.equal(emptyRecEntry?.reason, 'no-effective-changes');

    // Reopened conflicting backport is skipped in prepareOnly, direct mode, and mid-run reopen recheck
    const reopenedConflictDir = path.join(dirJ, 'reopened-conflict');
    fs.mkdirSync(reopenedConflictDir, { recursive: true });
    const fxReopen = createFixtureRepo(reopenedConflictDir);
    runGit(['checkout', 'main'], { cwd: fxReopen.workDir });
    fxReopen.write('src/conflict1.ts', 'export const conflict1 = "first";\n');
    runGit(['add', 'src/conflict1.ts'], { cwd: fxReopen.workDir });
    runGit(['commit', '-m', 'fix(web): conflicting reopened one'], { cwd: fxReopen.workDir });
    const reopenSrc1 = runGit(['rev-parse', 'HEAD'], { cwd: fxReopen.workDir }).trim();
    fxReopen.write('src/conflict2.ts', 'export const conflict2 = "second";\n');
    runGit(['add', 'src/conflict2.ts'], { cwd: fxReopen.workDir });
    runGit(['commit', '-m', 'fix(web): clean second commit'], { cwd: fxReopen.workDir });
    const reopenSrc2 = runGit(['rev-parse', 'HEAD'], { cwd: fxReopen.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxReopen.workDir });
    const reopenBranch1 = `backport/v9-to-v8-${reopenSrc1.slice(0, 8)}`;
    runGit(['checkout', '-B', reopenBranch1, 'origin/v8'], { cwd: fxReopen.workDir });
    fxReopen.write('src/conflict1.ts', 'export const conflict1 = "stale";\n');
    runGit(['add', 'src/conflict1.ts'], { cwd: fxReopen.workDir });
    runGit(['commit', '-m', `chore(backport): fix(web): conflicting reopened one (v8)\n\nBackported-from: ${reopenSrc1}\nBackport-method: cherry-pick`], { cwd: fxReopen.workDir });
    const reopenHead1 = runGit(['rev-parse', 'HEAD'], { cwd: fxReopen.workDir }).trim();
    runGit(['push', 'origin', reopenBranch1], { cwd: fxReopen.workDir });
    runGit(['checkout', 'main'], { cwd: fxReopen.workDir });

    let reopenChecksPrep = 0;
    const prepReopenRes = runBackportV9ToV8({
      repoRoot: fxReopen.workDir,
      configPath: fxReopen.cfgPath,
      prepareOnly: true,
      outputDir: path.join(reopenedConflictDir, 'art-reopen'),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      checkPrReopened: () => {
        reopenChecksPrep += 1;
        return true;
      },
      findOpenPrs: () => [
        { number: '701', headRefName: reopenBranch1, headRefOid: reopenHead1, hasConflicts: true, needsRefresh: true, untouchedBotHead: true },
      ],
    });
    assert.ok(reopenChecksPrep >= 1);
    assert.equal(prepReopenRes.status, 'prepared-pr');
    assert.equal(
      JSON.parse(fs.readFileSync(path.join(reopenedConflictDir, 'art-reopen', 'result.json'), 'utf8')).pr.sha,
      reopenSrc2,
    );

    let reopenChecksDirect = 0;
    const directReopenRes = runBackportV9ToV8({
      repoRoot: fxReopen.workDir,
      configPath: fxReopen.cfgPath,
      skipPush: false,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      checkPrReopened: () => {
        reopenChecksDirect += 1;
        return true;
      },
      findOpenPrs: () => [
        { number: '701', headRefName: reopenBranch1, headRefOid: reopenHead1, hasConflicts: true, needsRefresh: true, untouchedBotHead: true },
      ],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.ok(reopenChecksDirect >= 1);
    assert.equal(directReopenRes.status, 'created-pr');
    assert.equal(directReopenRes.createdPrs[0]?.sha, reopenSrc2);
    assert.equal(runGit(['rev-parse', `origin/${reopenBranch1}`], { cwd: fxReopen.workDir }).trim(), reopenHead1);
    assert.equal(
      readJsonFromGitRef(fxReopen.workDir, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json')
        ?.publishedHeads?.[reopenBranch1],
      undefined,
    );

    // Mid-run reopen between candidate selection and direct write leaves remote head untouched
    let midRunChecks = 0;
    const midRunDir = path.join(dirJ, 'reopened-conflict-midrun');
    fs.mkdirSync(midRunDir, { recursive: true });
    const fxMid = createFixtureRepo(midRunDir);
    runGit(['checkout', 'main'], { cwd: fxMid.workDir });
    fxMid.write('src/mid.ts', 'export const mid = "fresh";\n');
    runGit(['add', 'src/mid.ts'], { cwd: fxMid.workDir });
    runGit(['commit', '-m', 'fix(web): mid-run reopen test'], { cwd: fxMid.workDir });
    const midSrc = runGit(['rev-parse', 'HEAD'], { cwd: fxMid.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxMid.workDir });
    const midBranch = `backport/v9-to-v8-${midSrc.slice(0, 8)}`;
    runGit(['checkout', '-B', midBranch, 'origin/v8'], { cwd: fxMid.workDir });
    fxMid.write('src/mid.ts', 'export const mid = "stale";\n');
    runGit(['add', 'src/mid.ts'], { cwd: fxMid.workDir });
    runGit(['commit', '-m', `chore(backport): fix(web): mid-run reopen test (v8)\n\nBackported-from: ${midSrc}\nBackport-method: cherry-pick`], { cwd: fxMid.workDir });
    const midHead = runGit(['rev-parse', 'HEAD'], { cwd: fxMid.workDir }).trim();
    runGit(['push', 'origin', midBranch], { cwd: fxMid.workDir });
    runGit(['checkout', 'main'], { cwd: fxMid.workDir });
    const midRunRes = runBackportV9ToV8({
      repoRoot: fxMid.workDir,
      configPath: fxMid.cfgPath,
      skipPush: false,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      checkPrReopened: () => {
        midRunChecks += 1;
        return midRunChecks > 1;
      },
      findOpenPrs: () => [
        { number: '702', headRefName: midBranch, headRefOid: midHead, hasConflicts: true, needsRefresh: true, untouchedBotHead: true },
      ],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.ok(midRunChecks >= 2);
    assert.equal(midRunRes.status, 'nothing-new');
    assert.equal(runGit(['rev-parse', `origin/${midBranch}`], { cwd: fxMid.workDir }).trim(), midHead);
    assert.equal(
      readJsonFromGitRef(fxMid.workDir, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json'),
      null,
    );

    // Direct-mode skip flush preserves two unrelated publishedHeads records
    const directDirPubHeads = path.join(dirJ, 'direct-preserve-heads');
    fs.mkdirSync(directDirPubHeads, { recursive: true });
    const fxPubHeads = createFixtureRepo(directDirPubHeads);
    runGit(['checkout', 'main'], { cwd: fxPubHeads.workDir });
    fxPubHeads.write('src/skip-me.ts', 'export const skipMe = true;\n');
    runGit(['add', 'src/skip-me.ts'], { cwd: fxPubHeads.workDir });
    runGit(['commit', '-m', 'chore(release): 9.9.9'], { cwd: fxPubHeads.workDir });
    const skipMeSha = runGit(['rev-parse', 'HEAD'], { cwd: fxPubHeads.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxPubHeads.workDir });
    const rec1 = { headSha: '1'.repeat(40), sourceSha: '2'.repeat(40), prNumber: '11', version: '8.54.4' };
    const rec2 = { headSha: '3'.repeat(40), sourceSha: '4'.repeat(40), prNumber: '12', version: '8.54.5' };
    persistStateToStateBranch({
      repoRoot: fxPubHeads.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: fxPubHeads.mainUntilSha,
        updatedAt: '2026-01-01T00:00:00.000Z',
        entries: {},
        publishedHeads: { 'backport/v9-to-v8-22222222': rec1, 'backport/v9-to-v8-44444444': rec2 },
      },
      skipPush: false,
    });
    const directSkipRes = runBackportV9ToV8({
      repoRoot: fxPubHeads.workDir,
      configPath: fxPubHeads.cfgPath,
      skipPush: false,
      skipBuildChecks: true,
      findOpenPrs: () => [],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(directSkipRes.status, 'recorded-skips');
    const stateAfterDirectSkip = readJsonFromGitRef(fxPubHeads.workDir, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(stateAfterDirectSkip.entries?.[skipMeSha]?.status, 'skipped');
    assert.deepEqual(stateAfterDirectSkip.publishedHeads, {
      'backport/v9-to-v8-22222222': rec1,
      'backport/v9-to-v8-44444444': rec2,
    });

    // Direct-mode PR creation also records publishedHeads
    fxPubHeads.write('src/direct-fix.ts', 'export const directFix = true;\n');
    runGit(['add', 'src/direct-fix.ts'], { cwd: fxPubHeads.workDir });
    runGit(['commit', '-m', 'fix(web): direct publish record'], { cwd: fxPubHeads.workDir });
    const directFixSha = runGit(['rev-parse', 'HEAD'], { cwd: fxPubHeads.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxPubHeads.workDir });
    const directPrRes = runBackportV9ToV8({
      repoRoot: fxPubHeads.workDir,
      configPath: fxPubHeads.cfgPath,
      skipPush: false,
      skipBuildChecks: true,
      findOpenPrs: () => [],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(directPrRes.status, 'created-pr');
    const directBranch = `backport/v9-to-v8-${directFixSha.slice(0, 8)}`;
    const directHeadSha = runGit(['rev-parse', `origin/${directBranch}`], { cwd: fxPubHeads.workDir }).trim();
    const stateAfterDirectPr = readJsonFromGitRef(fxPubHeads.workDir, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(stateAfterDirectPr.publishedHeads?.[directBranch]?.headSha, directHeadSha);
    assert.equal(stateAfterDirectPr.publishedHeads?.[directBranch]?.sourceSha, directFixSha);
    assert.match(String(stateAfterDirectPr.publishedHeads?.[directBranch]?.updatedAt || ''), /\.000Z$/);

    // Direct-mode scheduled publish skips publishedHeads write if PR was closed/reopened during publish
    const directBlockedDir = path.join(dirJ, 'direct-publish-reopen-blocked');
    fs.mkdirSync(directBlockedDir, { recursive: true });
    const fxDirectBlocked = createFixtureRepo(directBlockedDir);
    runGit(['checkout', 'main'], { cwd: fxDirectBlocked.workDir });
    fxDirectBlocked.write('src/direct-blocked.ts', 'export const directBlocked = true;\n');
    runGit(['add', 'src/direct-blocked.ts'], { cwd: fxDirectBlocked.workDir });
    runGit(['commit', '-m', 'fix(web): direct publish reopen blocked'], { cwd: fxDirectBlocked.workDir });
    const directBlockedSha = runGit(['rev-parse', 'HEAD'], { cwd: fxDirectBlocked.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxDirectBlocked.workDir });
    const directBlockedRes = runBackportV9ToV8({
      repoRoot: fxDirectBlocked.workDir,
      configPath: fxDirectBlocked.cfgPath,
      skipPush: false,
      skipBuildChecks: true,
      checkPrReopened: () => true,
      findOpenPrs: () => [],
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(directBlockedRes.status, 'created-pr');
    const directBlockedBranch = `backport/v9-to-v8-${directBlockedSha.slice(0, 8)}`;
    const stateAfterDirectBlocked = readJsonFromGitRef(
      fxDirectBlocked.workDir,
      'origin/backport/v9-to-v8-state',
      '.github/v9-backport-state.json',
    );
    assert.equal(stateAfterDirectBlocked?.publishedHeads?.[directBlockedBranch], undefined);

    // Also verify prepared error writes result.json with fatalError and publish throws it after saving skips
    const artifactErrDirJ = path.join(dirJ, 'artifact-err');
    const prepErrJ = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      commitSha: fixShaJ,
      prepareOnly: true,
      outputDir: artifactErrDirJ,
      skipPush: true,
      skipBuildChecks: true,
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(prepErrJ.status, 'prepared-pr');
    // Force an ambiguous Codex error in prepareOnly on a conflicting commit
    runGit(['checkout', 'v8'], { cwd: fxJ.workDir });
    fxJ.write('src/plugin.ts', 'export const mode = "conflict-v8";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxJ.workDir });
    runGit(['commit', '-m', 'fix(v8): diverge'], { cwd: fxJ.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxJ.workDir });
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artifactDirJ,
          configPath: fxJ.cfgPath,
          skipPush: true,
        }),
      /Target branch origin\/v8 advanced .* since preparation/,
    );
    const prepSilentErr = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      commitSha: fixShaJ,
      prepareOnly: true,
      outputDir: artifactErrDirJ,
      skipPush: true,
      skipBuildChecks: true,
      codexBin: silentCodexPath,
      codexApiKey: 'test-openai-key',
    });
    assert.equal(prepSilentErr.status, 'prepared-error');
    assert.equal(prepSilentErr.hasArtifact, true);
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artifactErrDirJ,
          configPath: fxJ.cfgPath,
          skipPush: true,
        }),
      /Ambiguous empty Codex result/,
    );

    const dryDeferResJ = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      commitSha: fixShaJ,
      dryRun: true,
      skipPush: true,
      skipBuildChecks: true,
      totalBudgetMs: 30_000,
    });
    assert.equal(dryDeferResJ.status, 'dry-run-deferred');
    assert.equal(dryDeferResJ.deferred.length, 1);
    assert.equal(dryDeferResJ.deferred[0].sha, fixShaJ);
    assert.equal(dryDeferResJ.deferred[0].dryRun, true);

    runGit(['push', 'origin', `:refs/heads/backport/v9-to-v8-${fixShaJ.slice(0, 8)}`], { cwd: fxJ.workDir });
    const artifactDefDirJ = path.join(dirJ, 'artifact-defer');
    const prepDef1J = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: artifactDefDirJ,
      skipPush: true,
      skipBuildChecks: true,
      totalBudgetMs: 150_000,
      verifyReserveMs: 120_000,
      maxBudgetDefers: 2,
    });
    assert.equal(prepDef1J.status, 'prepared-deferred');
    assert.equal(prepDef1J.hasArtifact, true);
    assert.equal(prepDef1J.deferred.length, 1);
    assert.equal(prepDef1J.deferred[0].sha, fixShaJ);
    assert.equal(prepDef1J.deferred[0].count, 1);
    const pubDef1J = publishPreparedBackport({
      repoRoot: publishCloneJ,
      artifactDir: artifactDefDirJ,
      configPath: fxJ.cfgPath,
      skipPush: false,
    });
    assert.equal(pubDef1J.status, 'recorded-deferred');
    const remoteDef1J = readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(remoteDef1J.entries[fixShaJ].status, 'deferred');
    assert.equal(remoteDef1J.entries[fixShaJ].budgetDeferCount, 1);

    const prepDef2J = runBackportV9ToV8({
      repoRoot: fxJ.workDir,
      configPath: fxJ.cfgPath,
      prepareOnly: true,
      outputDir: artifactDefDirJ,
      skipPush: true,
      skipBuildChecks: true,
      totalBudgetMs: 150_000,
      verifyReserveMs: 120_000,
      maxBudgetDefers: 2,
    });
    assert.equal(prepDef2J.status, 'prepared-error');
    assert.equal(prepDef2J.hasArtifact, true);
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: artifactDefDirJ,
          configPath: fxJ.cfgPath,
          skipPush: false,
        }),
      /Budget defer limit \(2\) exceeded/,
    );
    const remoteDef2J = readJsonFromGitRef(publishCloneJ, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(remoteDef2J.entries[fixShaJ].status, 'deferred');
    assert.equal(remoteDef2J.entries[fixShaJ].budgetDeferCount, 2);

    const tamperedDirJ = path.join(dirJ, 'artifact-tampered');
    fs.mkdirSync(tamperedDirJ, { recursive: true });
    fs.writeFileSync(
      path.join(tamperedDirJ, 'result.json'),
      `${JSON.stringify({ version: 1, targetBranch: 'v8', stateBranch: 'main', stateChanged: true, state: { entries: {} } })}\n`,
    );
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneJ,
          artifactDir: tamperedDirJ,
          configPath: fxJ.cfgPath,
          skipPush: true,
        }),
      /Invalid artifact stateBranch/,
    );

    // 4k. State delta isolation, scheduled open-PR overwrite prevention, explicit head lease, & gh pr edit failure
    const dirK = path.join(tmpRoot, 'case-k');
    fs.mkdirSync(dirK, { recursive: true });
    const fxK = createFixtureRepo(dirK);
    const shaXK = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb';
    runGit(['checkout', 'main'], { cwd: fxK.workDir });
    fxK.write('CHANGELOG.md', '## 9.0.6\n');
    runGit(['add', 'CHANGELOG.md'], { cwd: fxK.workDir });
    runGit(['commit', '-m', 'chore(release): 9.0.6'], { cwd: fxK.workDir });
    const shaYK = runGit(['rev-parse', 'HEAD'], { cwd: fxK.workDir }).trim();
    fxK.write('src/plugin.ts', 'export const mode = "lease-test";\n');
    runGit(['add', 'src/plugin.ts'], { cwd: fxK.workDir });
    runGit(['commit', '-m', 'fix(web): lease & delta test'], { cwd: fxK.workDir });
    const fixShaK = runGit(['rev-parse', 'HEAD'], { cwd: fxK.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxK.workDir });

    persistStateToStateBranch({
      repoRoot: fxK.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: fxK.startAfterSha,
        updatedAt: '2026-01-01T00:00:00.000Z',
        entries: {
          [shaXK]: { status: 'rejected', method: 'skip', reason: 'pr-closed-unmerged', subject: 'old X' },
        },
      },
      skipPush: false,
    });

    const artifactK1 = path.join(dirK, 'art-sched-1');
    const prepK1 = runBackportV9ToV8({
      repoRoot: fxK.workDir,
      configPath: fxK.cfgPath,
      prepareOnly: true,
      outputDir: artifactK1,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepK1.status, 'prepared-pr');
    const resJsonK1 = JSON.parse(fs.readFileSync(path.join(artifactK1, 'result.json'), 'utf8'));
    assert.equal(resJsonK1.stateDelta.entries[shaXK], undefined, 'Unchanged snapshot entry X must not be emitted');
    assert.equal(resJsonK1.stateDelta.entries[shaYK]?.status, 'skipped');
    assert.equal(resJsonK1.pr.explicitDispatch, false);
    assert.equal(resJsonK1.pr.expectedRemoteHeadSha, '');

    // Concurrent explicit run upgrades X -> backported before art-sched-1 publishes
    persistStateToStateBranch({
      repoRoot: fxK.workDir,
      stateBranch: 'backport/v9-to-v8-state',
      targetBranch: 'v8',
      stateFile: '.github/v9-backport-state.json',
      state: {
        lastReviewedMainSha: fxK.startAfterSha,
        updatedAt: '2026-01-02T00:00:00.000Z',
        entries: {
          [shaXK]: { status: 'backported', method: 'git', reason: 'already-in-v8', subject: 'old X' },
        },
      },
      skipPush: false,
    });

    const publishCloneK = path.join(dirK, 'publish-clone');
    runGit(['clone', fxK.remoteDir, publishCloneK]);
    runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneK });
    runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneK });

    const branchK = `backport/v9-to-v8-${fixShaK.slice(0, 8)}`;
    const blockedSched = publishPreparedBackport({
      repoRoot: publishCloneK,
      artifactDir: artifactK1,
      configPath: fxK.cfgPath,
      skipPush: true,
      findOpenPr: () => ({ number: '501', headRefName: branchK }),
    });
    assert.equal(blockedSched.status, 'open-pr-exists');

    const pubK1 = publishPreparedBackport({
      repoRoot: publishCloneK,
      artifactDir: artifactK1,
      configPath: fxK.cfgPath,
      skipPush: false,
    });
    assert.equal(pubK1.status, 'created-pr');
    const stateAfterK1 = readJsonFromGitRef(publishCloneK, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(stateAfterK1.entries[shaXK].status, 'backported', 'Concurrent remote X=backported must survive Y skip publish');
    assert.equal(stateAfterK1.entries[shaYK].status, 'skipped');

    // Explicit dispatch observes H1, then maintainer pushes H2 -> both stale scheduled and explicit artifacts must fail lease without clobbering H2
    const headH1 = runGit(['rev-parse', 'HEAD'], { cwd: publishCloneK }).trim();
    const artifactExp1 = path.join(dirK, 'art-exp-1');
    runBackportV9ToV8({
      repoRoot: fxK.workDir,
      configPath: fxK.cfgPath,
      commitSha: fixShaK,
      prepareOnly: true,
      outputDir: artifactExp1,
      skipPush: true,
      skipBuildChecks: true,
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    const expJson1 = JSON.parse(fs.readFileSync(path.join(artifactExp1, 'result.json'), 'utf8'));
    assert.equal(expJson1.pr.explicitDispatch, true);
    assert.equal(expJson1.pr.expectedRemoteHeadSha, headH1);

    const maintainerCloneK = path.join(dirK, 'maintainer-clone');
    runGit(['clone', fxK.remoteDir, maintainerCloneK]);
    runGit(['config', 'user.name', 'Maintainer'], { cwd: maintainerCloneK });
    runGit(['config', 'user.email', 'maintainer@example.invalid'], { cwd: maintainerCloneK });
    runGit(['checkout', '-B', branchK, `origin/${branchK}`], { cwd: maintainerCloneK });
    fs.writeFileSync(path.join(maintainerCloneK, 'src/maintainer-note.ts'), 'export const manualEdit = true;\n');
    runGit(['add', 'src/maintainer-note.ts'], { cwd: maintainerCloneK });
    runGit(['commit', '-m', 'fix: manual tweak on backport branch'], { cwd: maintainerCloneK });
    runGit(['push', 'origin', branchK], { cwd: maintainerCloneK });
    const headH2 = runGit(['rev-parse', 'HEAD'], { cwd: maintainerCloneK }).trim();

    // Scheduled artifact with empty expectedRemoteHeadSha cannot clobber branch even if findOpenPr missed it
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneK,
          artifactDir: artifactK1,
          configPath: fxK.cfgPath,
          skipPush: false,
          findOpenPr: () => null,
        }),
      /git push failed/,
    );

    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneK,
          artifactDir: artifactExp1,
          configPath: fxK.cfgPath,
          skipPush: false,
          findOpenPr: () => ({ number: '501', headRefName: branchK, headRefOid: headH1 }),
        }),
      /git push failed/,
    );
    runGitRemote(['fetch', 'origin', `refs/heads/${branchK}:refs/remotes/origin/${branchK}`], { cwd: publishCloneK });
    assert.equal(runGit(['rev-parse', `origin/${branchK}`], { cwd: publishCloneK }).trim(), headH2, 'Maintainer commit H2 must be preserved');

    // Scheduled prepare observing non-empty remote head H2 must refuse overwrite; publisher must reject scheduled non-empty lease
    const artifactSchedExistingK = path.join(dirK, 'art-sched-existing');
    const prepSchedExisting = runBackportV9ToV8({
      repoRoot: fxK.workDir,
      configPath: fxK.cfgPath,
      prepareOnly: true,
      outputDir: artifactSchedExistingK,
      skipRemoteFetch: false,
      skipPush: true,
      skipBuildChecks: true,
      findOpenPr: () => null,
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    assert.equal(prepSchedExisting.status, 'prepared-error');
    const schedExistingPayload = JSON.parse(fs.readFileSync(path.join(artifactSchedExistingK, 'result.json'), 'utf8'));
    assert.match(schedExistingPayload.fatalError, /Refusing to overwrite existing remote branch/);

    const artifactSchedBadLeaseK = path.join(dirK, 'art-sched-bad-lease');
    fs.mkdirSync(artifactSchedBadLeaseK, { recursive: true });
    fs.copyFileSync(path.join(artifactExp1, 'candidate.patch'), path.join(artifactSchedBadLeaseK, 'candidate.patch'));
    fs.writeFileSync(
      path.join(artifactSchedBadLeaseK, 'result.json'),
      `${JSON.stringify({ ...expJson1, pr: { ...expJson1.pr, explicitDispatch: false } }, null, 2)}\n`,
    );
    assert.throws(
      () =>
        publishPreparedBackport({
          repoRoot: publishCloneK,
          artifactDir: artifactSchedBadLeaseK,
          configPath: fxK.cfgPath,
          skipPush: true,
          findOpenPr: () => null,
        }),
      /Scheduled artifact for .* cannot carry non-empty expectedRemoteHeadSha/,
    );
    assert.equal(runGit(['rev-parse', `origin/${branchK}`], { cwd: publishCloneK }).trim(), headH2);

    // Re-prepare against H2 and verify gh pr edit failure reporting & retry
    const artifactExp2 = path.join(dirK, 'art-exp-2');
    runBackportV9ToV8({
      repoRoot: fxK.workDir,
      configPath: fxK.cfgPath,
      commitSha: fixShaK,
      prepareOnly: true,
      outputDir: artifactExp2,
      skipPush: true,
      skipBuildChecks: true,
      lookupPrState: () => ({ status: 'none', prNumber: null }),
    });
    const expJson2 = JSON.parse(fs.readFileSync(path.join(artifactExp2, 'result.json'), 'utf8'));
    assert.equal(expJson2.pr.expectedRemoteHeadSha, headH2);

    const fakeGhBinDir = path.join(dirK, 'fake-gh-bin');
    fs.mkdirSync(fakeGhBinDir, { recursive: true });
    const ghLogPath = path.join(dirK, 'gh-calls.log');
    const ghFailModePath = path.join(dirK, 'gh-fail-edit.flag');
    fs.writeFileSync(ghFailModePath, '1');
    const fakeGhJs = path.join(dirK, 'fake-gh.mjs');
    fs.writeFileSync(
      fakeGhJs,
      [
        'import fs from "node:fs";',
        `const logPath = ${JSON.stringify(ghLogPath)};`,
        `const failFlag = ${JSON.stringify(ghFailModePath)};`,
        'const args = process.argv.slice(2);',
        'fs.appendFileSync(logPath, `${args.join(" ")}${String.fromCharCode(10)}`);',
        'if (args[0] === "api" && args.some((a) => String(a).includes("/pulls?"))) { console.log(JSON.stringify([[{ number: 501, head: { ref: ' +
          JSON.stringify(branchK) +
          ', sha: ' +
          JSON.stringify(headH2) +
          ', repo: {full_name: "Cap-go/capacitor-updater"} }, labels: [] }]])); process.exit(0); }',
        'if (args[0] === "api" && args[1] === "-X" && args[2] === "PATCH") { if (fs.existsSync(failFlag)) { console.error("mock edit outage"); process.exit(1); } process.exit(0); }',
        'if (args[0] === "api") { console.log("{}"); process.exit(0); }',
        'if (args[0] === "pr" && args[1] === "list") { console.log("501"); process.exit(0); }',
        'process.exit(2);',
      ].join('\n'),
    );
    fs.writeFileSync(
      path.join(fakeGhBinDir, 'gh'),
      `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(fakeGhJs)} "$@"\n`,
      { mode: 0o755 },
    );
    const prevPathK = process.env.PATH || '';
    process.env.PATH = `${fakeGhBinDir}${path.delimiter}${prevPathK}`;
    try {
      assert.throws(
        () =>
          publishPreparedBackport({
            repoRoot: publishCloneK,
            artifactDir: artifactExp2,
            configPath: fxK.cfgPath,
            skipPush: false,
            ghToken: 'test-gh-token',
            repoSlug: 'Cap-go/capacitor-updater',
          }),
        /Pushed backport branch .* failed to update metadata for existing PR #501/,
      );

      fs.unlinkSync(ghFailModePath);
      const artifactExp3 = path.join(dirK, 'art-exp-3');
      runBackportV9ToV8({
        repoRoot: fxK.workDir,
        configPath: fxK.cfgPath,
        commitSha: fixShaK,
        prepareOnly: true,
        outputDir: artifactExp3,
        skipPush: true,
        skipBuildChecks: true,
        lookupPrState: () => ({ status: 'none', prNumber: null }),
      });
      const retryPubK = publishPreparedBackport({
        repoRoot: publishCloneK,
        artifactDir: artifactExp3,
        configPath: fxK.cfgPath,
        skipPush: false,
        ghToken: 'test-gh-token',
        repoSlug: 'Cap-go/capacitor-updater',
      });
      assert.equal(retryPubK.status, 'created-pr');
      assert.equal(retryPubK.createdPrs[0].prNumber, '501');
      const ghCalls = fs.readFileSync(ghLogPath, 'utf8');
      assert.match(ghCalls, /api -X PATCH repos\/Cap-go\/capacitor-updater\/pulls\/501 /);
      assert.ok(!ghCalls.includes('pr edit'), 'PR metadata updates must not use gh pr edit, which needs read:org');
      assert.ok(!ghCalls.includes('pr create'), 'Retry after failed PR metadata update must update existing PR rather than creating another');
    } finally {
      process.env.PATH = prevPathK;
    }

    // 4l. Creating a brand-new state branch must preserve fallback v8 queue entries + unconfirmed cleanup halts caller retries
    const dirL = path.join(tmpRoot, 'case-l');
    fs.mkdirSync(dirL, { recursive: true });
    const fxL = createFixtureRepo(dirL);
    const legacySkippedShaL = 'cccccccccccccccccccccccccccccccccccccccc';
    runGit(['checkout', 'v8'], { cwd: fxL.workDir });
    fxL.write(
      '.github/v9-backport-state.json',
      `${JSON.stringify(
        {
          lastReviewedMainSha: fxL.startAfterSha,
          updatedAt: '2026-01-01T00:00:00.000Z',
          entries: {
            [legacySkippedShaL]: {
              status: 'skipped',
              method: 'skip',
              reason: 'legacy-v8-state',
              subject: 'chore: pre-state-branch decision',
            },
          },
        },
        null,
        2,
      )}\n`,
    );
    runGit(['add', '.github/v9-backport-state.json'], { cwd: fxL.workDir });
    runGit(['commit', '-m', 'chore: seed legacy v8 state'], { cwd: fxL.workDir });
    runGit(['push', 'origin', 'v8'], { cwd: fxL.workDir });

    runGit(['checkout', 'main'], { cwd: fxL.workDir });
    fxL.write('CHANGELOG.md', '## 9.0.7\n');
    runGit(['add', 'CHANGELOG.md'], { cwd: fxL.workDir });
    runGit(['commit', '-m', 'chore(release): 9.0.7'], { cwd: fxL.workDir });
    const releaseShaL = runGit(['rev-parse', 'HEAD'], { cwd: fxL.workDir }).trim();
    runGit(['push', 'origin', 'main'], { cwd: fxL.workDir });

    const artifactDirL = path.join(dirL, 'art-bootstrap');
    const prepResL = runBackportV9ToV8({
      repoRoot: fxL.workDir,
      configPath: fxL.cfgPath,
      prepareOnly: true,
      outputDir: artifactDirL,
      skipPush: true,
      skipBuildChecks: true,
    });
    assert.equal(prepResL.status, 'prepared-skips');
    const publishCloneL = path.join(dirL, 'publish-clone');
    runGit(['clone', fxL.remoteDir, publishCloneL]);
    runGit(['config', 'user.name', 'Publish Bot'], { cwd: publishCloneL });
    runGit(['config', 'user.email', 'publish@example.invalid'], { cwd: publishCloneL });
    const pubResL = publishPreparedBackport({
      repoRoot: publishCloneL,
      artifactDir: artifactDirL,
      configPath: fxL.cfgPath,
      skipPush: false,
    });
    assert.equal(pubResL.status, 'recorded-skips');
    const bootstrappedStateL = readJsonFromGitRef(publishCloneL, 'origin/backport/v9-to-v8-state', '.github/v9-backport-state.json');
    assert.equal(bootstrappedStateL.entries[legacySkippedShaL]?.status, 'skipped', 'v8 fallback state entries must survive initial state branch creation');
    assert.equal(bootstrappedStateL.entries[releaseShaL]?.status, 'skipped');

    let baseInstallAttemptsL = 0;
    const unconfirmedDepResL = ensureBaseDependencies({
      repoRoot: fxL.workDir,
      startTime: Date.now(),
      totalBudgetMs: 120_000,
      runCommand: () => {
        baseInstallAttemptsL += 1;
        return { ok: false, cleanupConfirmed: false, error: 'timed out' };
      },
    });
    assert.equal(baseInstallAttemptsL, 1, 'ensureBaseDependencies must not retry when cleanupConfirmed is false');
    assert.equal(unconfirmedDepResL.ok, false);
    assert.equal(unconfirmedDepResL.cleanupConfirmed, false);

    assertStaleV8LockfilePrerequisite(tmpRoot);
    assertRemoteLookupBudgetDeferral(tmpRoot);
    assertArtifactPublishAndStateHardening(tmpRoot);
    assertQueueFetchAndSafetyGuards(tmpRoot);
    assertMultiOpenPrAndRefreshSupport(tmpRoot);
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }

  console.log('backport-v9-to-v8 self-test passed');
}

function assertMultiOpenPrAndRefreshSupport(tmpRoot) {
  const dir = path.join(tmpRoot, 'case-multi-refresh');
  fs.mkdirSync(dir, { recursive: true });
  const fx = createFixtureRepo(dir);

  runGit(['checkout', 'main'], { cwd: fx.workDir });
  fx.write('src/first.ts', 'export const first = 1;\n');
  runGit(['add', 'src/first.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'feat: add first'], { cwd: fx.workDir });
  const sha1 = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  fx.write('src/second.ts', 'export const second = 2;\n');
  runGit(['add', 'src/second.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'feat: add second'], { cwd: fx.workDir });
  const sha2 = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  fx.write('src/third.ts', 'export const third = 3;\n');
  runGit(['add', 'src/third.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'feat: add third'], { cwd: fx.workDir });
  const sha3 = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fx.workDir });

  // Create a healthy open PR for sha1 reserving 8.54.3
  const branch1 = `backport/v9-to-v8-${sha1.slice(0, 8)}`;
  runGit(['checkout', '-B', branch1, 'origin/v8'], { cwd: fx.workDir });
  fx.write('src/first.ts', 'export const first = 1;\n');
  const pkg1 = JSON.parse(fs.readFileSync(path.join(fx.workDir, 'package.json'), 'utf8'));
  pkg1.version = '8.54.3';
  fx.write('package.json', `${JSON.stringify(pkg1, null, 2)}\n`);
  runGit(['add', '-A'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: open pr1'], { cwd: fx.workDir });
  const pr1Head = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  runGit(['push', 'origin', branch1], { cwd: fx.workDir });
  runGit(['checkout', 'v8'], { cwd: fx.workDir });

  // (a) Healthy open PR does not block preparing a second commit when maxOpenPrs > 1, and reserves above floor (8.54.5 -> 8.54.6)
  const labelResolutions = collectResolutions(
    [{ head: { ref: 'manual-backport', sha: pr1Head }, labels: [{ name: 'v9-backport' }] }],
    'v8',
    () => '8.54.5',
  );
  assert.ok(labelResolutions.has('manual-backport'), 'label-managed PRs must reserve versions even without managed branch prefix');
  const art2 = path.join(dir, 'art-2');
  const prep2 = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: art2,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 2,
    openResolutions: [[branch1, '8.54.5']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(prep2.status, 'prepared-pr');
  assert.equal(prep2.createdPrs[0].sha, sha2);
  assert.equal(prep2.createdPrs[0].version, '8.54.6', 'must bump past version reserved by open managed PR #101 above floor');
  const pub2 = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: art2,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    maxOpenPrs: 2,
    openResolutions: [[branch1, '8.54.5']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(pub2.status, 'created-pr');

  // (b) Reaching maxOpenPrs blocks opening another PR when none needs refresh
  const blocked = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dir, 'art-blocked'),
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(blocked.status, 'open-pr-exists');

  // (c) Stale/conflicting open PR is prioritized and auto-refreshed with expectedRemoteHeadSha = old head
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  fx.write('src/v8-bump.ts', 'export const v8Bump = true;\n');
  const pkgV8 = JSON.parse(fs.readFileSync(path.join(fx.workDir, 'package.json'), 'utf8'));
  pkgV8.version = '8.54.5';
  fx.write('package.json', `${JSON.stringify(pkgV8, null, 2)}\n`);
  runGit(['add', '-A'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: advance v8'], { cwd: fx.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fx.workDir });

  const baseV8TipAfterAdvance = runGit(['rev-parse', 'v8'], { cwd: fx.workDir }).trim();
  runGit(['checkout', '-B', 'tmp-conflict-check', 'v8~1'], { cwd: fx.workDir });
  const pkgConflict = JSON.parse(fs.readFileSync(path.join(fx.workDir, 'package.json'), 'utf8'));
  pkgConflict.version = '8.54.4';
  fx.write('package.json', `${JSON.stringify(pkgConflict, null, 2)}\n`);
  runGit(['add', 'package.json'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: conflicting bump on older v8 base'], { cwd: fx.workDir });
  const conflictHead = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  runGit(['branch', '-D', 'tmp-conflict-check'], { cwd: fx.workDir });
  assert.equal(
    doesPrConflictWithBase(
      fx.workDir,
      '',
      { number: '101', headRefName: branch1, headRefOid: conflictHead, baseRefOid: baseV8TipAfterAdvance },
      baseV8TipAfterAdvance,
      process.env,
    ),
    true,
    'must detect package.json conflict even when REST API base.sha matches current origin/v8',
  );
  runGit(['checkout', '-B', 'tmp-clean-check', 'origin/v8'], { cwd: fx.workDir });
  fx.write('src/clean-only.ts', 'export const cleanOnly = true;\n');
  runGit(['add', 'src/clean-only.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'feat: clean branch on v8 tip'], { cwd: fx.workDir });
  const cleanHead = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  runGit(['branch', '-D', 'tmp-clean-check'], { cwd: fx.workDir });
  assert.equal(
    doesPrConflictWithBase(
      fx.workDir,
      '',
      { number: '102', headRefName: 'backport/v9-to-v8-clean', headRefOid: cleanHead, baseRefOid: baseV8TipAfterAdvance },
      baseV8TipAfterAdvance,
      process.env,
    ),
    false,
    'clean branch on latest origin/v8 must not be flagged conflicting',
  );

  // (c.0) Unattended refresh ownership guard accepts only single-commit bot backports matching branch source SHA
  runGit(['checkout', '-B', 'tmp-bot-head', 'v8~1'], { cwd: fx.workDir });
  fx.write('src/bot-only.ts', 'export const botOnly = true;\n');
  runGit(['add', 'src/bot-only.ts'], { cwd: fx.workDir });
  runGit(
    ['-c', 'user.name=github-actions[bot]', '-c', 'user.email=github-actions[bot]@users.noreply.github.com', 'commit', '-m', `chore(backport): add bot file (v8)\n\nBackported-from: ${sha1}\nBackport-method: cherry-pick`],
    { cwd: fx.workDir },
  );
  const botOnlyHead = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  assert.equal(
    isUntouchedBotBackportHead(
      fx.workDir,
      '',
      { number: '101', headRefName: branch1, headRefOid: botOnlyHead },
      baseV8TipAfterAdvance,
      'v8',
      process.env,
    ),
    true,
    'single-commit github-actions[bot] head with matching trailers must be eligible for refresh',
  );
  fx.write('src/maintainer-edit.ts', 'export const maintainerEdit = true;\n');
  runGit(['add', 'src/maintainer-edit.ts'], { cwd: fx.workDir });
  runGit(
    ['-c', 'user.name=Maintainer', '-c', 'user.email=maintainer@example.invalid', 'commit', '-m', 'docs: maintainer follow-up'],
    { cwd: fx.workDir },
  );
  const maintainerHead = runGit(['rev-parse', 'HEAD'], { cwd: fx.workDir }).trim();
  assert.equal(
    isUntouchedBotBackportHead(
      fx.workDir,
      '',
      { number: '101', headRefName: branch1, headRefOid: maintainerHead },
      baseV8TipAfterAdvance,
      'v8',
      process.env,
    ),
    false,
    'PR head with a maintainer commit on top must never be replaced by unattended refresh',
  );
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  runGit(['branch', '-D', 'tmp-bot-head'], { cwd: fx.workDir });

  // (c) Stale/conflicting open PR is prioritized and auto-refreshed with expectedRemoteHeadSha = old head and own-branch exclusion above floor
  const artRefresh = path.join(dir, 'art-refresh');
  const prepRefresh = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: artRefresh,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
  });
  assert.equal(prepRefresh.status, 'prepared-pr');
  assert.equal(prepRefresh.createdPrs[0].sha, sha1);
  const refreshPayload = JSON.parse(fs.readFileSync(path.join(artRefresh, 'result.json'), 'utf8'));
  assert.equal(refreshPayload.pr.refreshExistingPr, true);
  assert.equal(refreshPayload.pr.refreshPrNumber, '101');
  assert.equal(refreshPayload.pr.expectedRemoteHeadSha, pr1Head);
  assert.equal(refreshPayload.pr.versionInfo.toVersion, '8.54.6', 'own-branch exclusion must keep 8.54.6 instead of bumping to 8.54.7');
  const pubRefresh = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artRefresh,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
  });
  assert.equal(pubRefresh.status, 'created-pr');
  const exactRefreshedHead = runGit(['rev-parse', branch1], { cwd: fx.workDir }).trim();
  const pubRefreshReplayExact = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artRefresh,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6'], ['backport/v9-to-v8-peer0001', '8.54.9']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: exactRefreshedHead, needsRefresh: false }],
  });
  assert.equal(pubRefreshReplayExact.status, 'created-pr', 'replaying exact pushed refresh commit must reconcile PR metadata cleanly even with higher peer reservation');
  assert.equal(pubRefreshReplayExact.createdPrs[0].dryRun, true, 'exact replay must preserve skipPush dry-run semantics');

  // Exact replay must still succeed even if origin/v8 advances by an unrelated commit
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  fx.write('src/unrelated-v8-advance.ts', 'export const unrelated = true;\n');
  runGit(['add', 'src/unrelated-v8-advance.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: unrelated advance on v8'], { cwd: fx.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fx.workDir });
  const pubRefreshReplayAfterAdvance = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artRefresh,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6'], ['backport/v9-to-v8-peer0001', '8.54.9']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: exactRefreshedHead, needsRefresh: false }],
  });
  assert.equal(pubRefreshReplayAfterAdvance.status, 'created-pr', 'exact replay must pass earlier target-freshness gate even after unrelated v8 advance');
  assert.equal(pubRefreshReplayAfterAdvance.createdPrs[0].dryRun, true);
  // Restore v8 to pre-advance commit so subsequent assertions keep matching expected base
  runGit(['reset', '--hard', baseV8TipAfterAdvance], { cwd: fx.workDir });
  runGit(['push', '--force', 'origin', 'v8'], { cwd: fx.workDir });
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: fx.workDir,
        artifactDir: artRefresh,
        configPath: fx.cfgPath,
        skipRemoteFetch: true,
        skipPush: true,
        maxOpenPrs: 1,
        openResolutions: [[branch1, '8.54.6']],
        findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: cleanHead, needsRefresh: false }],
      }),
    /advanced/,
    'different head commit on refresh PR must still be rejected',
  );
  // Open conflict draft owns the source and must suppress refresh of competing ordinary PR
  const skipConflictOwner = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dir, 'art-conflict-owner'),
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    conflictDrafts: true,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
    lookupPrState: (branch) => (branch === `${branch1}-conflict` ? { status: 'open', prNumber: '202' } : { status: 'none', prNumber: null }),
  });
  assert.equal(skipConflictOwner.createdPrs.length, 0, 'open -conflict draft must block refresh of competing ordinary PR');
  runGit(['checkout', 'v8'], { cwd: fx.workDir });

  // (d) Failed refresh of a genuinely conflicting open PR leaves it untouched and continues to next clean commit
  const branchConflict = `backport/v9-to-v8-${sha3.slice(0, 8)}`;
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  fx.write('src/third.ts', 'export const third = 999;\n');
  runGit(['add', 'src/third.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: conflict src/third.ts on v8'], { cwd: fx.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fx.workDir });
  const fakeConflictHead = 'd'.repeat(40);
  const artAfterFailedRefresh = path.join(dir, 'art-after-failed-refresh');
  const prepAfterFailed = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: artAfterFailedRefresh,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 3,
    openResolutions: [[branch1, '8.54.3']],
    findOpenPrs: () => [
      { number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false },
      { number: '103', headRefName: branchConflict, headRefOid: fakeConflictHead, needsRefresh: true },
    ],
  });
  assert.equal(prepAfterFailed.status, 'prepared-pr');
  assert.equal(prepAfterFailed.createdPrs[0].sha, sha2, 'must continue to next eligible commit when refresh conflicts');
  assert.ok(prepAfterFailed.deferred.some((item) => item.sha === sha3 && item.reason === 'refresh-failed'));

  // All remaining refresh candidates failing must restore starting checkout branch
  const branch2 = `backport/v9-to-v8-${sha2.slice(0, 8)}`;
  runGit(['checkout', 'main'], { cwd: fx.workDir });
  const allDeferred = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dir, 'art-all-deferred'),
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 3,
    openResolutions: [[branch1, '8.54.3'], [branch2, '8.54.4']],
    findOpenPrs: () => [
      { number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false },
      { number: '102', headRefName: branch2, headRefOid: 'e'.repeat(40), needsRefresh: false },
      { number: '103', headRefName: branchConflict, headRefOid: fakeConflictHead, needsRefresh: true },
    ],
  });
  assert.equal(allDeferred.status, 'prepared-deferred');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fx.workDir }).trim(), 'main', 'must restore starting branch when all refreshes fail');

  // (e) Dry-run refresh honors maxCommitsPerRun: 1
  const dryRunRefreshLimited = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    dryRun: true,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 3,
    maxCommitsPerRun: 1,
    openResolutions: [[branch1, '8.54.3'], [branch2, '8.54.4']],
    findOpenPrs: () => [
      { number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true },
      { number: '102', headRefName: branch2, headRefOid: 'e'.repeat(40), needsRefresh: true },
    ],
  });
  assert.equal(dryRunRefreshLimited.createdPrs.length, 1, 'dry-run refresh must stop after maxCommitsPerRun');

  const dryRunRefreshReserved = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    dryRun: true,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 3,
    maxCommitsPerRun: 2,
    openResolutions: [[branch1, '8.54.3'], [branch2, '8.54.4']],
    findOpenPrs: () => [
      { number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true },
      { number: '102', headRefName: branch2, headRefOid: 'e'.repeat(40), needsRefresh: true },
    ],
  });
  assert.equal(dryRunRefreshReserved.createdPrs.length, 2, 'dry-run refresh must preview both candidates when maxCommitsPerRun is 2');
  assert.equal(dryRunRefreshReserved.createdPrs[0].version, '8.54.6');
  assert.equal(dryRunRefreshReserved.createdPrs[1].version, '8.54.7', 'dry-run refresh must reserve simulated versions before moving to the next candidate');

  // Explicit dispatch respects maxOpenPrs for new PRs while still permitting updates to an existing open PR
  const explicitBlocked = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    commitSha: sha2,
    dryRun: true,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(explicitBlocked.status, 'open-pr-exists', 'explicit dispatch for a new PR must respect maxOpenPrs');
  const explicitExistingAllowed = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    commitSha: sha1,
    dryRun: true,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(explicitExistingAllowed.createdPrs.length, 1, 'explicit dispatch targeting an existing open PR must remain allowed at maxOpenPrs');

  // Dry-run mode must count previewed new PRs toward maxOpenPrs
  const dryRunOpenLimit = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    dryRun: true,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 2,
    maxCommitsPerRun: 3,
    openResolutions: [[branch1, '8.54.5']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: false }],
  });
  assert.equal(dryRunOpenLimit.createdPrs.length, 1, 'dry-run must count previewed new PRs against maxOpenPrs');

  // (f) Empty refresh emits prepared-close-pr without recording skipped until publish closes the PR
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  fx.write('src/first.ts', 'export const first = 1;\n');
  runGit(['add', 'src/first.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: already apply first.ts without trailer'], { cwd: fx.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fx.workDir });
  const artClosePr = path.join(dir, 'art-close-pr');
  const prepClosePr = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: artClosePr,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 2,
    openResolutions: [[branch1, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
  });
  assert.equal(prepClosePr.status, 'prepared-close-pr');
  assert.equal(prepClosePr.hasArtifact, true);
  assert.equal(prepClosePr.skipped.length, 0, 'empty refresh must not mark source skipped before closing PR');
  const closePayload = JSON.parse(fs.readFileSync(path.join(artClosePr, 'result.json'), 'utf8'));
  assert.equal(closePayload.stateChanged, false);
  assert.equal(closePayload.closePr.prNumber, '101');
  assert.equal(closePayload.closePr.branchName, branch1);
  // Closing an obsolete PR must fail if target advanced since preparation
  runGit(['checkout', 'v8'], { cwd: fx.workDir });
  fx.write('src/post-close-prep-advance.ts', 'export const advanced = true;\n');
  runGit(['add', 'src/post-close-prep-advance.ts'], { cwd: fx.workDir });
  runGit(['commit', '-m', 'chore: advance v8 after close artifact prepared'], { cwd: fx.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fx.workDir });
  assert.throws(
    () =>
      publishPreparedBackport({
        repoRoot: fx.workDir,
        artifactDir: artClosePr,
        configPath: fx.cfgPath,
        skipRemoteFetch: true,
        skipPush: true,
        findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
      }),
    /Target branch origin\/v8 advanced/,
    'closePr publication must reject stale target branch tip',
  );
  runGit(['reset', '--hard', closePayload.closePr.baseV8Sha], { cwd: fx.workDir });
  runGit(['push', '--force', 'origin', 'v8'], { cwd: fx.workDir });

  // Early exits from empty-refresh retirement (open conflict draft / lookup error) must restore starting branch
  runGit(['checkout', 'main'], { cwd: fx.workDir });
  let openDraftLookupCalls = 0;
  runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dir, 'art-close-early-open'),
    skipPush: true,
    skipBuildChecks: true,
    conflictDrafts: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
    lookupPrState: (branch) => {
      if (branch === `${branch1}-conflict`) {
        openDraftLookupCalls += 1;
        if (openDraftLookupCalls >= 2) return { status: 'open', prNumber: '202' };
      }
      return { status: 'none', prNumber: null };
    },
  });
  assert.ok(openDraftLookupCalls >= 2, 'must exercise second lookupPrState inside retireObsoleteOpenPr after empty refresh');
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fx.workDir }).trim(), 'main', 'must restore starting branch when conflict draft owns empty refresh PR');
  let lookupErrCalls = 0;
  const earlyExitLookupErr = runBackportV9ToV8({
    repoRoot: fx.workDir,
    configPath: fx.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dir, 'art-close-early-err'),
    skipPush: true,
    skipBuildChecks: true,
    conflictDrafts: true,
    maxOpenPrs: 1,
    openResolutions: [[branch1, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
    lookupPrState: (branch) => {
      if (branch === `${branch1}-conflict`) {
        lookupErrCalls += 1;
        if (lookupErrCalls >= 2) throw new Error('lookup unavailable');
      }
      return { status: 'none', prNumber: null };
    },
  });
  assert.ok(lookupErrCalls >= 2, 'must exercise second lookupPrState error inside retireObsoleteOpenPr after empty refresh');
  assert.ok(earlyExitLookupErr.deferred.some((d) => d.sha === sha1 && d.reason === 'pr-history-unavailable'));
  assert.equal(runGit(['symbolic-ref', '--short', 'HEAD'], { cwd: fx.workDir }).trim(), 'main', 'must restore starting branch when PR history lookup fails during empty refresh retirement');
  runGit(['checkout', 'v8'], { cwd: fx.workDir });

  // Open conflict draft between prepare and publish must block closing and terminal state persistence
  const blockedByConflictDraft = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artClosePr,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    conflictDrafts: true,
    openResolutions: [[`${branch1}-conflict`, '8.54.6']],
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
    lookupPrState: () => ({ status: 'open', prNumber: '202' }),
    closePr: () => {
      throw new Error('must not close PR when conflict draft is open');
    },
  });
  assert.deepEqual(blockedByConflictDraft, { status: 'pr-exists', createdPrs: [] });
  const stateAfterConflictBlock = readJsonFromGitRef(fx.workDir, 'backport/v9-to-v8-state', '.github/v9-backport-state.json');
  assert.equal(stateAfterConflictBlock?.entries?.[sha1], undefined, 'must not persist terminal status while conflict draft owns PR');

  const pubClosePr = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artClosePr,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
  });
  assert.equal(pubClosePr.status, 'closed-pr');
  assert.equal(pubClosePr.closedPr.dryRun, true);
  assert.equal(pubClosePr.closedPr.prNumber, '101');

  // Replaying an un-recorded close artifact after queue already records skipped must skip closing
  const replayAlreadyRecorded = publishPreparedBackport({
    repoRoot: fx.workDir,
    artifactDir: artClosePr,
    configPath: fx.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    findOpenPrs: () => [{ number: '101', headRefName: branch1, headRefOid: pr1Head, needsRefresh: true }],
    closePr: () => {
      throw new Error('must not call closePr when queue already records terminal status');
    },
  });
  assert.equal(replayAlreadyRecorded.status, 'already-recorded', 'close artifact replay must not close a PR once queue records terminal status');

  // Post-close validation must attempt reopen and reject if PR head changed before closure completed
  let closeStubStep = 0;
  let reopenCalled = false;
  assert.throws(
    () =>
      closeObsoleteBackportPr({
        repoRoot: fx.workDir,
        repoSlug: 'Cap-go/capacitor-updater',
        targetBranch: 'v8',
        closePr: closePayload.closePr,
        ghToken: 'test-token',
        ghEnv: process.env,
        secretsToRedact: ['test-token'],
        skipPush: false,
        runCommand: (_cmd, args) => {
          if (args[0] === 'api' && String(args[1] || '').includes('/git/ref/heads/')) {
            return { ok: true, stdout: JSON.stringify({ object: { sha: closePayload.closePr.baseV8Sha } }), stderr: '' };
          }
          if (args[0] === 'api') {
            return { ok: true, stdout: '[]', stderr: '' };
          }
          if (args[1] === 'view') {
            closeStubStep += 1;
            return {
              ok: true,
              stdout: JSON.stringify({
                state: closeStubStep === 1 ? 'OPEN' : 'CLOSED',
                baseRefName: 'v8',
                headRefName: branch1,
                headRefOid: closeStubStep === 1 ? pr1Head : 'f'.repeat(40),
                isCrossRepository: false,
              }),
              stderr: '',
            };
          }
          if (args[1] === 'close') {
            return { ok: true, stdout: '', stderr: '' };
          }
          if (args[1] === 'reopen') {
            reopenCalled = true;
            return { ok: true, stdout: '', stderr: '' };
          }
          return { ok: true, stdout: '', stderr: '' };
        },
      }),
    /CLOSED at prepared head/,
    'post-close verification must reject PR head drift during closure',
  );
  assert.equal(reopenCalled, true, 'post-close head drift must attempt to reopen the PR');

  // Live target tip check must refuse closing when remote target advanced after preparation
  assert.throws(
    () =>
      closeObsoleteBackportPr({
        repoRoot: fx.workDir,
        repoSlug: 'Cap-go/capacitor-updater',
        targetBranch: 'v8',
        closePr: closePayload.closePr,
        ghToken: 'test-token',
        ghEnv: process.env,
        secretsToRedact: ['test-token'],
        skipPush: false,
        runCommand: (_cmd, args) => {
          if (args[0] === 'api' && String(args[1] || '').includes('/git/ref/heads/')) {
            return { ok: true, stdout: JSON.stringify({ object: { sha: 'a'.repeat(40) } }), stderr: '' };
          }
          if (args[0] === 'api') {
            return { ok: true, stdout: '[]', stderr: '' };
          }
          if (args[1] === 'view') {
            return {
              ok: true,
              stdout: JSON.stringify({
                state: 'OPEN',
                baseRefName: 'v8',
                headRefName: branch1,
                headRefOid: pr1Head,
                isCrossRepository: false,
              }),
              stderr: '',
            };
          }
          throw new Error('must not close PR after live target branch advanced');
        },
      }),
    /live origin\/v8 advanced/,
    'shared close path must verify live target tip before closing',
  );

  // Reopen history check must refuse closing a PR previously reopened by a maintainer
  assert.throws(
    () =>
      closeObsoleteBackportPr({
        repoRoot: fx.workDir,
        repoSlug: 'Cap-go/capacitor-updater',
        targetBranch: 'v8',
        closePr: closePayload.closePr,
        ghToken: 'test-token',
        ghEnv: process.env,
        secretsToRedact: ['test-token'],
        skipPush: false,
        runCommand: (_cmd, args) => {
          if (args[0] === 'api' && String(args[1] || '').includes('/git/ref/heads/')) {
            return { ok: true, stdout: JSON.stringify({ object: { sha: closePayload.closePr.baseV8Sha } }), stderr: '' };
          }
          if (args[0] === 'api') {
            return { ok: true, stdout: JSON.stringify([[{ event: 'reopened' }]]), stderr: '' };
          }
          if (args[1] === 'view') {
            return {
              ok: true,
              stdout: JSON.stringify({
                state: 'OPEN',
                baseRefName: 'v8',
                headRefName: branch1,
                headRefOid: pr1Head,
                isCrossRepository: false,
              }),
              stderr: '',
            };
          }
          throw new Error('must not close previously reopened PR');
        },
      }),
    /previously reopened/,
    'must refuse to close a PR that was previously reopened by a maintainer',
  );

  // (g) Already-delivered source with Backported-from trailer and previously recorded terminal state still retire obsolete bot PR
  const dirG = path.join(tmpRoot, 'case-retire-delivered');
  fs.mkdirSync(dirG, { recursive: true });
  const fxG = createFixtureRepo(dirG);
  runGit(['checkout', 'main'], { cwd: fxG.workDir });
  fxG.write('src/delivered.ts', 'export const delivered = true;\n');
  runGit(['add', 'src/delivered.ts'], { cwd: fxG.workDir });
  runGit(['commit', '-m', 'feat: delivered source'], { cwd: fxG.workDir });
  const shaG = runGit(['rev-parse', 'HEAD'], { cwd: fxG.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxG.workDir });
  const branchG = `backport/v9-to-v8-${shaG.slice(0, 8)}`;
  runGit(['checkout', '-B', branchG, 'origin/v8'], { cwd: fxG.workDir });
  fxG.write('src/delivered.ts', 'export const delivered = true;\n');
  runGit(['add', 'src/delivered.ts'], { cwd: fxG.workDir });
  runGit(['commit', '-m', 'chore: open pr g'], { cwd: fxG.workDir });
  const prGHead = runGit(['rev-parse', 'HEAD'], { cwd: fxG.workDir }).trim();
  runGit(['checkout', 'v8'], { cwd: fxG.workDir });
  fxG.write('src/delivered.ts', 'export const delivered = true;\n');
  runGit(['add', 'src/delivered.ts'], { cwd: fxG.workDir });
  runGit(['commit', '-m', `chore: land delivered\n\nBackported-from: ${shaG}`], { cwd: fxG.workDir });
  runGit(['push', 'origin', 'v8'], { cwd: fxG.workDir });

  const artDeliveredClose = path.join(dirG, 'art-delivered-close');
  const prepDeliveredClose = runBackportV9ToV8({
    repoRoot: fxG.workDir,
    configPath: fxG.cfgPath,
    prepareOnly: true,
    outputDir: artDeliveredClose,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    findOpenPrs: () => [{ number: '201', headRefName: branchG, headRefOid: prGHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(prepDeliveredClose.status, 'prepared-close-pr', 'delivered source must still emit prepared-close-pr for obsolete bot PR');
  const deliveredPayload = JSON.parse(fs.readFileSync(path.join(artDeliveredClose, 'result.json'), 'utf8'));
  assert.equal(deliveredPayload.stateChanged, false);
  assert.equal(deliveredPayload.closePr.recordStatus, 'backported');
  assert.equal(deliveredPayload.closePr.recordMethod, 'git');

  // Persist backported state directly, then verify already-recorded obsolete PR still retires at maxOpenPrs=1
  const pubDeliveredClose = publishPreparedBackport({
    repoRoot: fxG.workDir,
    artifactDir: artDeliveredClose,
    configPath: fxG.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    findOpenPrs: () => [{ number: '201', headRefName: branchG, headRefOid: prGHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(pubDeliveredClose.status, 'closed-pr');
  const artRecordedClose = path.join(dirG, 'art-recorded-close');
  const prepRecordedClose = runBackportV9ToV8({
    repoRoot: fxG.workDir,
    configPath: fxG.cfgPath,
    prepareOnly: true,
    outputDir: artRecordedClose,
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 1,
    findOpenPrs: () => [{ number: '201', headRefName: branchG, headRefOid: prGHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(prepRecordedClose.status, 'prepared-close-pr', 'previously recorded terminal entry must still emit prepared-close-pr while obsolete bot PR remains open');
  const recordedPayload = JSON.parse(fs.readFileSync(path.join(artRecordedClose, 'result.json'), 'utf8'));
  assert.equal(recordedPayload.closePr.wasAlreadyRecorded, true);
  const pubRecordedClose = publishPreparedBackport({
    repoRoot: fxG.workDir,
    artifactDir: artRecordedClose,
    configPath: fxG.cfgPath,
    skipRemoteFetch: true,
    skipPush: true,
    findOpenPrs: () => [{ number: '201', headRefName: branchG, headRefOid: prGHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(pubRecordedClose.status, 'closed-pr');

  // Reopened obsolete bot PR must be skipped during preparation on repeated runs so later commits still progress
  runGit(['checkout', 'main'], { cwd: fxG.workDir });
  fxG.write('src/after-reopened.ts', 'export const afterReopened = true;\n');
  runGit(['add', 'src/after-reopened.ts'], { cwd: fxG.workDir });
  runGit(['commit', '-m', 'feat: independent after reopened'], { cwd: fxG.workDir });
  const shaG2 = runGit(['rev-parse', 'HEAD'], { cwd: fxG.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxG.workDir });
  for (let attempt = 1; attempt <= 2; attempt += 1) {
    const prepReopenedSkipped = runBackportV9ToV8({
      repoRoot: fxG.workDir,
      configPath: fxG.cfgPath,
      prepareOnly: true,
      outputDir: path.join(dirG, `art-reopened-${attempt}`),
      skipPush: true,
      skipBuildChecks: true,
      maxOpenPrs: 2,
      checkPrReopened: (pr) => pr.number === '201',
      findOpenPrs: () => [{ number: '201', headRefName: branchG, headRefOid: prGHead, needsRefresh: true, untouchedBotHead: true }],
    });
    assert.equal(prepReopenedSkipped.status, 'prepared-pr', `reopened obsolete PR must be skipped on scan ${attempt}`);
    assert.equal(prepReopenedSkipped.createdPrs[0].sha, shaG2, `scan ${attempt} must advance to independent commit shaG2`);
  }

  // (h) Explicit retry of a previously skipped or skip-listed commit must not be auto-closed as obsolete
  const dirH = path.join(tmpRoot, 'case-preserve-explicit-retry');
  fs.mkdirSync(dirH, { recursive: true });
  const fxH = createFixtureRepo(dirH);
  runGit(['checkout', 'main'], { cwd: fxH.workDir });
  fxH.write('src/explicit-retry.ts', 'export const retry = true;\n');
  runGit(['add', 'src/explicit-retry.ts'], { cwd: fxH.workDir });
  runGit(['commit', '-m', 'feat: explicit retry target'], { cwd: fxH.workDir });
  const shaH = runGit(['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxH.workDir });
  const branchH = `backport/v9-to-v8-${shaH.slice(0, 8)}`;
  runGit(['checkout', '-B', branchH, 'origin/v8'], { cwd: fxH.workDir });
  fxH.write('src/explicit-retry.ts', 'export const retry = true;\n');
  runGit(['add', 'src/explicit-retry.ts'], { cwd: fxH.workDir });
  runGit(['commit', '-m', 'chore: explicit retry bot pr'], { cwd: fxH.workDir });
  const prHHead = runGit(['rev-parse', 'HEAD'], { cwd: fxH.workDir }).trim();
  runGit(['checkout', 'v8'], { cwd: fxH.workDir });
  const cfgSkipList = JSON.parse(fs.readFileSync(fxH.cfgPath, 'utf8'));
  cfgSkipList.v9Backport.skipCommits = [shaH];
  fs.writeFileSync(fxH.cfgPath, `${JSON.stringify(cfgSkipList, null, 2)}\n`);
  const scanSkipList = runBackportV9ToV8({
    repoRoot: fxH.workDir,
    configPath: fxH.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dirH, 'art-skip-list'),
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 2,
    findOpenPrs: () => [{ number: '301', headRefName: branchH, headRefOid: prHHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(scanSkipList.status, 'nothing-new', 'skip-list entry without target delivery must not auto-close an explicit retry PR');
  assert.equal(scanSkipList.skipped.length, 0, 'skip-list entry with open explicit retry PR must leave it untouched without recording skip');
  cfgSkipList.v9Backport.skipCommits = [];
  fs.writeFileSync(fxH.cfgPath, `${JSON.stringify(cfgSkipList, null, 2)}\n`);
  persistStateToStateBranch({
    repoRoot: fxH.workDir,
    stateBranch: 'backport/v9-to-v8-state',
    targetBranch: 'v8',
    stateFile: '.github/v9-backport-state.json',
    state: {
      lastReviewedMainSha: fxH.startAfterSha,
      updatedAt: new Date().toISOString(),
      entries: {
        [shaH]: { status: 'skipped', method: 'skip', reason: 'no-effective-changes', subject: 'feat: explicit retry target' },
      },
    },
    skipPush: true,
    secretsToRedact: [],
  });
  const scanAfterRecordedSkip = runBackportV9ToV8({
    repoRoot: fxH.workDir,
    configPath: fxH.cfgPath,
    prepareOnly: true,
    outputDir: path.join(dirH, 'art-recorded-skip'),
    skipPush: true,
    skipBuildChecks: true,
    maxOpenPrs: 2,
    findOpenPrs: () => [{ number: '301', headRefName: branchH, headRefOid: prHHead, needsRefresh: false, untouchedBotHead: true }],
  });
  assert.equal(scanAfterRecordedSkip.status, 'nothing-new', 'previously recorded skip must not auto-close an explicit retry PR');

  // (i) Direct mode must throw when a failed stale refresh cannot restore starting branch (competing worktree)
  const dirI = path.join(tmpRoot, 'case-direct-refresh-restore-fail');
  fs.mkdirSync(dirI, { recursive: true });
  const fxI = createFixtureRepo(dirI);
  runGit(['checkout', 'main'], { cwd: fxI.workDir });
  fxI.write('src/plugin.ts', 'export const emit = () => "updaterEvent";\n');
  runGit(['add', 'src/plugin.ts'], { cwd: fxI.workDir });
  runGit(['commit', '-m', 'feat!: v9-only marker on stale refresh'], { cwd: fxI.workDir });
  const shaI = runGit(['rev-parse', 'HEAD'], { cwd: fxI.workDir }).trim();
  runGit(['push', 'origin', 'main'], { cwd: fxI.workDir });
  const branchI = `backport/v9-to-v8-${shaI.slice(0, 8)}`;
  const competingWtI = path.join(dirI, 'competing-wt-i');
  let lockedMainOnce = false;
  try {
    assert.throws(
      () =>
        runBackportV9ToV8({
          repoRoot: fxI.workDir,
          configPath: fxI.cfgPath,
          dryRun: false,
          skipPush: true,
          skipBuildChecks: true,
          maxOpenPrs: 2,
          openResolutions: [
            [
              'backport/v9-to-v8-peer9999',
              () => {
                if (!lockedMainOnce) {
                  lockedMainOnce = true;
                  runGit(['worktree', 'add', competingWtI, 'main'], { cwd: fxI.workDir });
                }
                return '8.54.3';
              },
            ],
          ],
          findOpenPrs: () => [{ number: '401', headRefName: branchI, headRefOid: 'c'.repeat(40), needsRefresh: true, untouchedBotHead: true }],
        }),
      /Deferred stale PR refresh for .*failed to restore starting checkout main:/,
      'direct mode must throw when failed stale refresh cannot restore starting checkout',
    );
    assert.equal(lockedMainOnce, true, 'must have triggered competing worktree lock while detached');
  } finally {
    tryRunGit(['worktree', 'remove', '--force', competingWtI], { cwd: fxI.workDir });
    tryRunGit(['worktree', 'prune'], { cwd: fxI.workDir });
  }
}

function consumeOptionValue(argv, index, flagName) {
  const arg = argv[index];
  if (arg === flagName) {
    const next = argv[index + 1];
    const trimmed = next !== undefined && !String(next).startsWith('--') ? String(next).trim() : '';
    if (!trimmed) {
      throw new Error(`${flagName} requires a directory path`);
    }
    return { value: trimmed, nextIndex: index + 1 };
  }
  const prefix = `${flagName}=`;
  if (arg.startsWith(prefix)) {
    const trimmed = arg.slice(prefix.length).trim();
    if (!trimmed) {
      throw new Error(`${flagName} requires a directory path`);
    }
    return { value: trimmed, nextIndex: index };
  }
  return null;
}

function resolveParsedCliMode({ selfTestMode, selfTestFastMode, prepareOnly, artifactDir, outputDir }) {
  if (artifactDir) {
    if (selfTestMode || selfTestFastMode || prepareOnly || outputDir) {
      throw new Error('--publish-artifact cannot be combined with other flags');
    }
    return { mode: 'publish-artifact', artifactDir };
  }
  if (selfTestMode || selfTestFastMode) {
    if (selfTestMode && selfTestFastMode) {
      throw new Error('--self-test cannot be combined with --self-test-fast');
    }
    if (prepareOnly || outputDir) {
      throw new Error('--self-test cannot be combined with other flags');
    }
    return { mode: selfTestFastMode ? 'self-test-fast' : 'self-test' };
  }
  if (prepareOnly !== Boolean(outputDir)) {
    throw new Error(prepareOnly ? '--prepare-only requires --output-dir <dir>' : '--output-dir requires --prepare-only');
  }
  return { mode: 'run', prepareOnly, outputDir };
}

export function parseCliArgs(argv) {
  let selfTestMode = false;
  let selfTestFastMode = false;
  let prepareOnly = false;
  let artifactDir = '';
  let outputDir = '';

  for (let i = 0; i < argv.length; i += 1) {
    const arg = String(argv[i] ?? '');
    if (arg === '--self-test') {
      selfTestMode = true;
      continue;
    }
    if (arg === '--self-test-fast') {
      selfTestFastMode = true;
      continue;
    }
    if (arg === '--prepare-only') {
      prepareOnly = true;
      continue;
    }
    const publishVal = consumeOptionValue(argv, i, '--publish-artifact');
    if (publishVal) {
      artifactDir = publishVal.value;
      i = publishVal.nextIndex;
      continue;
    }
    const outputVal = consumeOptionValue(argv, i, '--output-dir');
    if (outputVal) {
      outputDir = outputVal.value;
      i = outputVal.nextIndex;
      continue;
    }
    throw new Error(`Unknown CLI argument: ${arg}`);
  }

  return resolveParsedCliMode({ selfTestMode, selfTestFastMode, prepareOnly, artifactDir, outputDir });
}

function isEntrypoint(metaUrl, argv1) {
  if (!argv1) {
    return false;
  }
  let candidateUrl;
  try {
    candidateUrl = pathToFileURL(fs.realpathSync(path.resolve(argv1))).href;
  } catch {
    candidateUrl = pathToFileURL(path.resolve(argv1)).href;
  }
  return process.platform === 'win32'
    ? metaUrl.toLowerCase() === candidateUrl.toLowerCase()
    : metaUrl === candidateUrl;
}

export function resolvePrepareCliExitCode(parsedArgs, result) {
  if (!parsedArgs?.prepareOnly) {
    return 0;
  }
  if (result?.recoveryError) {
    return 1;
  }
  if (result?.fatalError && !result?.hasArtifact) {
    return 1;
  }
  return 0;
}

const isDirectRun = isEntrypoint(import.meta.url, process.argv[1]);
if (isDirectRun) {
  const parsedArgs = parseCliArgs(process.argv.slice(2));
  if (parsedArgs.mode === 'publish-artifact') {
    publishPreparedBackport({ artifactDir: parsedArgs.artifactDir });
    process.exit(0);
  }
  if (parsedArgs.mode === 'self-test') {
    selfTest();
    process.exit(0);
  }
  if (parsedArgs.mode === 'self-test-fast') {
    selfTest({ fast: true });
    process.exit(0);
  }
  const runRes = runBackportV9ToV8({ prepareOnly: parsedArgs.prepareOnly, outputDir: parsedArgs.outputDir });
  const exitCode = resolvePrepareCliExitCode(parsedArgs, runRes);
  if (exitCode !== 0) {
    process.exitCode = exitCode;
  }
}
