import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { cpSync, linkSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { detachLocalPluginManifest } from './purge-local-plugin-copy.mjs';
import { exampleAppDir } from './scenarios.mjs';

// Ordinary `bun install` + `cap sync ios` in the example app must detach the manifest too, not only Maestro prep.
const examplePackage = JSON.parse(readFileSync(path.join(exampleAppDir, 'package.json'), 'utf8'));
assert.equal(
  examplePackage.scripts?.postinstall,
  'node scripts/detach-plugin-manifest.mjs',
  'The example app must detach the installed plugin manifest after every install',
);
// CI copies the example app elsewhere to verify the packed plugin: the postinstall must run from the copy alone.
const copiedApp = mkdtempSync(path.join(os.tmpdir(), 'capgo-example-copy-'));
try {
  cpSync(path.join(exampleAppDir, 'scripts'), path.join(copiedApp, 'scripts'), { recursive: true });
  // Hardlink a manifest at the copied app's installed plugin path, so the default lookup is exercised.
  const pluginDir = path.join(copiedApp, 'node_modules/@capgo/capacitor-updater');
  mkdirSync(pluginDir, { recursive: true });
  const original = path.join(copiedApp, 'original-Package.swift');
  const installed = path.join(pluginDir, 'Package.swift');
  writeFileSync(original, 'original manifest\n');
  linkSync(original, installed);
  const postinstall = spawnSync(process.execPath, ['scripts/detach-plugin-manifest.mjs'], { cwd: copiedApp, encoding: 'utf8' });
  assert.equal(postinstall.status, 0, postinstall.stderr);
  assert.notEqual(statSync(original).ino, statSync(installed).ino, 'The postinstall must detach the installed manifest');
  writeFileSync(installed, 'rewritten by cap sync\n');
  assert.equal(readFileSync(original, 'utf8'), 'original manifest\n', 'The original manifest must stay unchanged');
} finally {
  rmSync(copiedApp, { recursive: true, force: true });
}

const tempDir = mkdtempSync(path.join(os.tmpdir(), 'capgo-manifest-test-'));
try {
  const originalManifest = path.join(tempDir, 'canonical-Package.swift');
  const installedManifest = path.join(tempDir, 'installed-Package.swift');
  const canonicalContent = '.package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "9.0.0")\n';
  const installedContent = '.package(name: "Capacitor", path: "../../../@capacitor/ios")\n';
  writeFileSync(originalManifest, canonicalContent);
  linkSync(originalManifest, installedManifest);
  assert.equal(
    statSync(originalManifest).ino,
    statSync(installedManifest).ino,
    'Fixture must use hardlinked manifests',
  );
  assert.equal(statSync(originalManifest).nlink, 2);

  detachLocalPluginManifest(installedManifest);
  assert.notEqual(
    statSync(originalManifest).ino,
    statSync(installedManifest).ino,
    'Installed manifest must be detached',
  );
  assert.equal(readFileSync(installedManifest, 'utf8'), canonicalContent, 'Detaching must preserve manifest content');

  // Match Capacitor's in-place rewrite of the installed plugin's SPM dependency.
  writeFileSync(installedManifest, installedContent);
  assert.equal(readFileSync(originalManifest, 'utf8'), canonicalContent, 'Sync must preserve the repository manifest');
  assert.equal(
    readFileSync(installedManifest, 'utf8'),
    installedContent,
    'Sync must still update the installed manifest',
  );
  assert.deepEqual(readdirSync(tempDir).sort(), ['canonical-Package.swift', 'installed-Package.swift']);

  assert.throws(() => detachLocalPluginManifest(path.join(tempDir, 'missing-Package.swift')), { code: 'ENOENT' });
  assert.deepEqual(
    readdirSync(tempDir).sort(),
    ['canonical-Package.swift', 'installed-Package.swift'],
    'Failed detachment must clean up temporary files',
  );
  console.log('Local plugin manifest regression passed (hardlink isolation, installed rewrite, temporary cleanup).');
} finally {
  rmSync(tempDir, { recursive: true, force: true });
}
