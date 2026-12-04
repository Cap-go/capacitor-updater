import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const helper = fileURLToPath(new URL('./runner-attempt-cleanup.sh', import.meta.url));
const marker = '.capgo-maestro-runner-attempt';

/** Build a results folder with marked runner attempts and an unmarked caller folder, then run the cleanup. */
function cleanup({ resultsArg, keepArg, cwd = 'root' }) {
  const root = realpathSync(mkdtempSync(path.join(os.tmpdir(), 'capgo-attempt-cleanup-')));
  try {
    const results = path.join(root, 'results');
    for (const name of ['attempt-1', 'attempt-2', 'attempt-prebuilt']) {
      mkdirSync(path.join(results, name, 'App.app'), { recursive: true });
    }
    writeFileSync(path.join(results, 'attempt-1', marker), '');
    writeFileSync(path.join(results, 'attempt-2', marker), '');
    const subdir = path.join(results, 'attempt-1', 'subdir');
    mkdirSync(subdir);
    symlinkSync(subdir, path.join(root, 'alias'));
    symlinkSync(results, path.join(root, 'results-link'));
    const run = spawnSync(
      '/bin/bash',
      ['-c', 'source "$1"; clear_runner_attempt_dirs "$2" "$3"', 'cleanup', helper, resultsArg(root), keepArg(root)],
      { cwd: cwd === 'root' ? root : results, encoding: 'utf8' },
    );
    assert.equal(run.status, 0, run.stderr);
    return Object.fromEntries(
      ['attempt-1', 'attempt-2', 'attempt-prebuilt'].map((name) => [name, existsSync(path.join(results, name))]),
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

// Absolute results path, relative app path: the marked folder holding the app this run installs stays.
assert.deepEqual(
  cleanup({ resultsArg: (root) => path.join(root, 'results'), keepArg: () => 'results/attempt-1/App.app' }),
  { 'attempt-1': true, 'attempt-2': false, 'attempt-prebuilt': true },
);
// Relative results path, absolute app path, and ./.. segments.
assert.deepEqual(
  cleanup({ resultsArg: () => './results', keepArg: (root) => path.join(root, 'results/../results/attempt-2/App.app') }),
  { 'attempt-1': false, 'attempt-2': true, 'attempt-prebuilt': true },
);
// The app reached through a symlinked results path.
assert.deepEqual(
  cleanup({ resultsArg: (root) => path.join(root, 'results'), keepArg: () => 'results-link/attempt-1/App.app' }),
  { 'attempt-1': true, 'attempt-2': false, 'attempt-prebuilt': true },
);
// The OS resolves the alias before traversing its parent.
assert.deepEqual(
  cleanup({ resultsArg: () => 'results', keepArg: () => 'alias/../App.app' }),
  { 'attempt-1': true, 'attempt-2': false, 'attempt-prebuilt': true },
);
// No app to keep: every marked attempt goes, the caller's unmarked folder stays.
assert.deepEqual(
  cleanup({ resultsArg: (root) => path.join(root, 'results'), keepArg: () => '' }),
  { 'attempt-1': false, 'attempt-2': false, 'attempt-prebuilt': true },
);
// The kept path can be the attempt folder itself.
assert.deepEqual(
  cleanup({ resultsArg: (root) => path.join(root, 'results'), keepArg: () => 'results/attempt-1' }),
  { 'attempt-1': true, 'attempt-2': false, 'attempt-prebuilt': true },
);
console.log('Runner attempt cleanup passed (marked folders only, canonical app path, symlinks, relative paths).');
