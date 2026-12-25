#!/usr/bin/env node
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  DEFAULT_FEATURE_FLAGS,
  configureDependencies,
  readFeatureFlags,
} from './configure-dependencies.mjs';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function makeTempFixture() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-updater-configure-'));
  fs.mkdirSync(path.join(tmpDir, 'android'), { recursive: true });
  fs.copyFileSync(path.join(repoRoot, 'Package.swift'), path.join(tmpDir, 'Package.swift'));
  fs.copyFileSync(
    path.join(repoRoot, 'CapgoCapacitorUpdater.podspec'),
    path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'),
  );
  fs.copyFileSync(
    path.join(repoRoot, 'android', 'gradle.properties'),
    path.join(tmpDir, 'android', 'gradle.properties'),
  );
  return tmpDir;
}

const stripped = { ...DEFAULT_FEATURE_FLAGS, shakeMenu: false };
function testReadFeatureFlags() {
  const flags = (options) => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: options } }));
  assert.equal(flags({ shakeMenu: false, allowShakeChannelSelector: false }).shakeMenu, true);
  assert.deepEqual(flags({ stripShakeMenu: true }), stripped);
  for (const key of ['shakeMenu', 'allowShakeChannelSelector', 'allowPreview']) {
    assert.equal(flags({ stripShakeMenu: true, [key]: true }).shakeMenu, true);
  }
  assert.deepEqual(readFeatureFlags(undefined), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(readFeatureFlags(''), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(readFeatureFlags('{}'), DEFAULT_FEATURE_FLAGS);

  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { shakeMenu: true } } })),
    { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
  );

  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowShakeChannelSelector: true } } })),
    { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
  );

  // allowPreview implies shakeMenu so testers can exit a preview session
  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowPreview: true } } })),
    { shakeMenu: true, preview: true, allowModifyUrl: false, allowModifyAppId: false },
  );

  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: { CapacitorUpdater: { allowModifyUrl: true, allowModifyAppId: true } },
      }),
    ),
    { shakeMenu: true, preview: false, allowModifyUrl: true, allowModifyAppId: true },
  );

  assert.throws(() => readFeatureFlags('{not-json'), /CAPACITOR_CONFIG is not valid JSON/);
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { shakeMenu: 'true' } } })),
    /CapacitorUpdater\.shakeMenu must be a boolean/,
  );
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowPreview: 1 } } })),
    /CapacitorUpdater\.allowPreview must be a boolean/,
  );
}

const legacyCli = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8')).version.startsWith('5.');
const allFeatures = { shakeMenu: true, preview: true, allowModifyUrl: true, allowModifyAppId: true };

function testHardlinkIsolation() {
  const tmpDir = makeTempFixture();
  try {
    configureDependencies(tmpDir, stripped);
    const files = ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties'];
    const snapshots = files.map((name) => {
      const file = path.join(tmpDir, name);
      fs.linkSync(file, file + '.other');
      return fs.readFileSync(file, 'utf8');
    });
    assert.deepEqual(configureDependencies(tmpDir, allFeatures), files);
    files.forEach((name, index) => {
      const file = path.join(tmpDir, name);
      assert.equal(fs.readFileSync(file + '.other', 'utf8'), snapshots[index]);
      assert.notEqual(fs.readFileSync(file, 'utf8'), snapshots[index]);
      assert.ok(!fs.readdirSync(path.dirname(file)).some((entry) => entry.startsWith('.capgo-features-')));
    });
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function testCheckedInDefaults() {
  if (legacyCli) {
    // Capacitor 5 runs app hooks only. Its package must include the runtime-gated features.
    const tmpDir = makeTempFixture();
    try {
      assert.deepEqual(configureDependencies(tmpDir, allFeatures), []);
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
    return;
  }
  const pkg = fs.readFileSync(path.join(repoRoot, 'Package.swift'), 'utf8');
  assert.match(pkg, /"PreviewSession\.swift"/);
  assert.doesNotMatch(pkg, /"ShakeMenu\.swift"/);
  assert.match(pkg, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_PREVIEW/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_URL/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_APP_ID/);

  const podspec = fs.readFileSync(path.join(repoRoot, 'CapgoCapacitorUpdater.podspec'), 'utf8');
  assert.match(podspec, /PreviewSession\.swift/);
  assert.doesNotMatch(podspec, /ShakeMenu\.swift/);
  assert.match(podspec, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_PREVIEW/);

  const gradleProps = fs.readFileSync(path.join(repoRoot, 'android', 'gradle.properties'), 'utf8');
  assert.match(gradleProps, /capgoUpdater\.shakeMenu\.include=true/);
}

function testConfigureRoundTrip() {
  const tmpDir = makeTempFixture();
  try {
    if (legacyCli) configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS);
    // Reapplying defaults should be a no-op.
    assert.deepEqual(configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS), []);

    // Web platform should never modify native files
    assert.deepEqual(
      configureDependencies(
        tmpDir,
        { shakeMenu: true, preview: true, allowModifyUrl: true, allowModifyAppId: true },
        'web',
      ),
      [],
    );

    configureDependencies(tmpDir, stripped);
    // Enable shakeMenu only on iOS
    const wroteIos = configureDependencies(
      tmpDir,
      { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
      'ios',
    );
    assert.deepEqual(wroteIos, ['Package.swift', 'CapgoCapacitorUpdater.podspec']);

    const pkgShakeOnly = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
    assert.match(pkgShakeOnly, /"PreviewSession\.swift"/);
    assert.doesNotMatch(pkgShakeOnly, /"ShakeMenu\.swift"/);
    assert.match(pkgShakeOnly, /\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/);
    assert.doesNotMatch(pkgShakeOnly, /CAPGO_UPDATER_PREVIEW/);

    const gradleUnchanged = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
    assert.match(gradleUnchanged, /capgoUpdater\.shakeMenu\.include=false/);

    // Enable all features across all platforms
    const allFlags = {
      shakeMenu: true,
      preview: true,
      allowModifyUrl: true,
      allowModifyAppId: true,
    };
    const wroteAll = configureDependencies(tmpDir, allFlags);
    assert.deepEqual(wroteAll, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);

    const pkgAll = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
    assert.match(pkgAll, /exclude: \[\],/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_PREVIEW"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_ALLOW_MODIFY_URL"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_ALLOW_MODIFY_APP_ID"\)/);

    const podspecAll = fs.readFileSync(path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
    assert.match(podspecAll, /s\.exclude_files = \[\]/);
    assert.match(
      podspecAll,
      /SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '\$\(inherited\) CAPGO_UPDATER_SHAKE_MENU CAPGO_UPDATER_PREVIEW CAPGO_UPDATER_ALLOW_MODIFY_URL CAPGO_UPDATER_ALLOW_MODIFY_APP_ID'/,
    );

    const gradleAll = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
    assert.match(gradleAll, /capgoUpdater\.shakeMenu\.include=true/);

    // Re-running with same flags is idempotent
    assert.deepEqual(configureDependencies(tmpDir, allFlags), []);

    // Reset back to defaults
    const wroteReset = configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS);
    assert.deepEqual(wroteReset, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

testReadFeatureFlags();
testCheckedInDefaults();
testHardlinkIsolation();
testConfigureRoundTrip();
console.log('configure-dependencies tests OK.');
