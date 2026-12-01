import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const root = new URL('../', import.meta.url);
const bump = Bun.YAML.parse(readFileSync(new URL('.github/workflows/bump_version.yml', root), 'utf8'));
const publish = Bun.YAML.parse(readFileSync(new URL('.github/workflows/build.yml', root), 'utf8'));
const tagStep = bump.jobs['bump-version'].steps.find((step) => step.name === 'Tag existing version on versioned branches');
const guard = publish.jobs.deploy.steps.find((step) => step.name === 'Validate stable Capacitor 9 release tag');
const versionGuard = publish.jobs.deploy.steps.find((step) => step.name === 'Require release tag to match package version');
const release = publish.jobs.deploy.steps.find((step) => step.id === 'create_release');
const stablePublish = publish.jobs.deploy.steps.find((step) => step.name === 'Stage publish to npm');
const version = JSON.parse(readFileSync(new URL('package.json', root), 'utf8')).version;

assert.match(version, /^9\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/);
for (const [file, declaration] of [
  ['ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift', /private let pluginVersion: String = "([^"]+)"/],
  ['android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java', /static final String PLUGIN_VERSION = "([^"]+)"/],
]) {
  assert.equal(readFileSync(new URL(file, root), 'utf8').match(declaration)?.[1], version, `${file} must match the package version`);
}
assert.ok(tagStep.if.includes("github.ref == 'refs/heads/v9'"));
assert.equal(release.with.prerelease, false);
assert.equal(release.with.make_latest, true);
assert.match(stablePublish.run, /npm stage publish --tag latest /);
assert.ok(publish.jobs.deploy.steps.findIndex((step) => step.uses?.startsWith('actions/checkout@')) < publish.jobs.deploy.steps.indexOf(versionGuard));
assert.ok(publish.jobs.deploy.steps.indexOf(versionGuard) < publish.jobs.deploy.steps.findIndex((step) => step.id === 'install_code'));

const fixture = mkdtempSync(path.join(os.tmpdir(), 'capgo-release-test-'));
try {
  /** Run a workflow boundary in an isolated repository without remotes or publishing credentials. */
  function run(command, args, extraEnv = {}) {
    return spawnSync(command, args, {
      cwd: fixture,
      env: { PATH: process.env.PATH, ...extraEnv },
      encoding: 'utf8',
      timeout: 5000,
    });
  }
  /** Use real Git refs so tag creation and repeat execution are checked end to end. */
  function git(...args) {
    const result = run('/usr/bin/git', args);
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

  for (const candidate of ['9.0.0', '9.0.1', '9.12.3']) {
    writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: candidate }));
    const env = { GITHUB_REF: 'refs/heads/v9' };
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const result = run('/bin/bash', ['-c', tagStep.run], env);
      assert.equal(result.status, 0, result.stderr);
      assert.equal(git('rev-parse', `refs/tags/${candidate}`), head);
      assert.equal(JSON.parse(readFileSync(path.join(fixture, 'package.json'), 'utf8')).version, candidate);
    }
    for (const tag of [candidate, `v${candidate}`]) {
      const result = run('/bin/bash', ['-c', guard.run], { GITHUB_REF_NAME: tag });
      assert.equal(result.status, 0, result.stderr);
      const versionResult = run('/bin/bash', ['-c', versionGuard.run], { GITHUB_REF_NAME: tag });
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
    const result = run('/bin/bash', ['-c', versionGuard.run], { GITHUB_REF_NAME: tag });
    assert.equal(result.status, 1, `${tag} must reject package version ${declared}`);
    assert.ok(result.stdout.includes(`package.json declares ${declared}`));
    assert.equal(JSON.parse(readFileSync(path.join(fixture, 'package.json'), 'utf8')).version, declared);
    assert.equal(git('tag', '--list'), tags, 'Mismatched releases must not change tags');
  }
  for (const candidate of ['9.0.0-beta.0', '9.0.0-alpha.1', '8.49.0', '10.0.0', '9.00.0', '9.1000.0.1', 'unexpected/9.0.0']) {
    writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: candidate }));
    assert.equal(run('/bin/bash', ['-c', tagStep.run], { GITHUB_REF: 'refs/heads/v9' }).status, 1, candidate);
    assert.equal(run('/bin/bash', ['-c', guard.run], { GITHUB_REF_NAME: candidate }).status, 1, candidate);
    assert.equal(git('tag', '--list'), tags, 'Rejected releases must not create tags');
  }
  writeFileSync(path.join(fixture, 'package.json'), JSON.stringify({ version: '9.0.0' }));
  assert.equal(run('/bin/bash', ['-c', tagStep.run], { GITHUB_REF: 'refs/heads/v8' }).status, 1);
  assert.equal(git('tag', '--list'), tags);
  assert.equal(git('rev-parse', 'HEAD'), head, 'Release tagging must not bump the declared version');
  console.log('Stable release regressions passed: exact/idempotent tags, tag/package mismatches, invalid versions, native metadata, npm latest, and GitHub release flags.');
} finally {
  rmSync(fixture, { recursive: true, force: true });
}
