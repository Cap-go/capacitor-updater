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
  readPluginMajor,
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

const NONE = Object.freeze({
  shakeMenu: false,
  preview: false,
  allowModifyUrl: false,
  allowModifyAppId: false,
  autoSplashscreen: false,
  encryption: false,
});
const stripped = NONE;
const TEST_KEY = '-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----';

function testReadFeatureFlags() {
  const flags = (options, major) => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: options } }), major);

  // Running the hook without config differs from skipping it entirely.
  assert.deepEqual(readFeatureFlags(undefined), { ...DEFAULT_FEATURE_FLAGS, shakeMenu: false });
  assert.deepEqual(readFeatureFlags(''), { ...DEFAULT_FEATURE_FLAGS, shakeMenu: false });
  assert.equal(DEFAULT_FEATURE_FLAGS.shakeMenu, true);
  assert.equal(DEFAULT_FEATURE_FLAGS.encryption, true);
  assert.equal(DEFAULT_FEATURE_FLAGS.autoSplashscreen, true);

  // Sync strips gestures unless an option requires them.
  assert.deepEqual(readFeatureFlags('{}'), NONE);
  assert.deepEqual(flags({}), NONE);
  assert.deepEqual(flags({ stripShakeMenu: true }), NONE);
  assert.equal(flags({ shakeMenu: false, allowShakeChannelSelector: false }).shakeMenu, false);
  assert.equal(flags({ stripShakeMenu: true, shakeMenu: false, allowShakeChannelSelector: false }).shakeMenu, false);
  assert.equal(flags({ stripShakeMenu: false }).shakeMenu, true);
  for (const key of ['shakeMenu', 'allowShakeChannelSelector', 'allowPreview', 'keepShakeMenu']) {
    assert.equal(flags({ [key]: true }).shakeMenu, true);
    assert.equal(flags({ stripShakeMenu: true, [key]: true }).shakeMenu, true);
  }

  assert.deepEqual(flags({ shakeMenu: true }), { ...NONE, shakeMenu: true });
  assert.deepEqual(flags({ allowShakeChannelSelector: true }), { ...NONE, shakeMenu: true });
  // allowPreview implies shakeMenu so testers can exit a preview session
  assert.deepEqual(flags({ allowPreview: true }), { ...NONE, shakeMenu: true, preview: true });
  assert.deepEqual(flags({ allowModifyUrl: true, allowModifyAppId: true }), {
    ...NONE,
    allowModifyUrl: true,
    allowModifyAppId: true,
  });
  assert.deepEqual(flags({ autoSplashscreen: true, publicKey: TEST_KEY }), {
    ...NONE,
    autoSplashscreen: true,
    encryption: true,
  });
  // Native treats any non-empty key as "encryption on", so the hook must compile decryption in.
  assert.equal(flags({ publicKey: '   ' }).encryption, true);
  assert.equal(flags({ publicKey: '' }).encryption, false);

  // Capacitor 5 never runs plugin hooks: the LTS cascade calls this script, which must keep
  // gestures, encryption and autoSplashscreen compiled for existing apps.
  assert.deepEqual(flags({ allowPreview: true, allowModifyUrl: true, allowModifyAppId: true }, 5), allFeatures);
  assert.deepEqual(readFeatureFlags(undefined, 5), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(flags({ stripShakeMenu: true }, 5), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(flags({}, 5), { ...NONE, shakeMenu: true, autoSplashscreen: true, encryption: true });
  assert.deepEqual(flags({}, 6), NONE);
  assert.deepEqual(flags({}, 8), NONE);

  assert.throws(() => flags({ keepShakeMenu: 'true' }), /CapacitorUpdater\.keepShakeMenu must be a boolean/);
  assert.throws(() => flags({ stripShakeMenu: 0 }), /CapacitorUpdater\.stripShakeMenu must be a boolean/);
  assert.throws(() => readFeatureFlags('{not-json'), /CAPACITOR_CONFIG is not valid JSON/);
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { shakeMenu: 'true' } } })),
    /CapacitorUpdater\.shakeMenu must be a boolean/,
  );
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowPreview: 1 } } })),
    /CapacitorUpdater\.allowPreview must be a boolean/,
  );
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { autoSplashscreen: 'true' } } })),
    /CapacitorUpdater\.autoSplashscreen must be a boolean/,
  );
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { publicKey: true } } })),
    /CapacitorUpdater\.publicKey must be a string/,
  );
}

function testReadPluginMajor() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-updater-major-'));
  try {
    for (const [version, major] of [
      ['5.54.10', 5],
      ['8.54.11', 8],
    ]) {
      fs.writeFileSync(path.join(tmpDir, 'package.json'), JSON.stringify({ version }));
      assert.equal(readPluginMajor(tmpDir), major);
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

const legacyCli = JSON.parse(fs.readFileSync(path.join(repoRoot, 'package.json'), 'utf8')).version.startsWith('5.');
const allFeatures = Object.freeze({
  shakeMenu: true,
  preview: true,
  allowModifyUrl: true,
  allowModifyAppId: true,
  autoSplashscreen: true,
  encryption: true,
});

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
  // The checked-in files are what an app builds when the hook never ran: they must match
  // DEFAULT_FEATURE_FLAGS and keep gestures, encryption and autoSplashscreen compiled.
  const tmpDir = makeTempFixture();
  try {
    assert.deepEqual(configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS), []);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }

  const pkg = fs.readFileSync(path.join(repoRoot, 'Package.swift'), 'utf8');
  assert.match(pkg, /"Info\.plist"/);
  assert.match(pkg, /\.copy\("PrivacyInfo\.xcprivacy"\)/);
  assert.match(pkg, /"PreviewSession\.swift"/);
  assert.doesNotMatch(pkg, /"ShakeMenu\.swift"/);
  assert.doesNotMatch(pkg, /"AES\.swift"/);
  assert.doesNotMatch(pkg, /"CapgoRawRsa\.swift"/);
  assert.doesNotMatch(pkg, /"RSA\.swift"/);
  assert.doesNotMatch(pkg, /"WKWebView\+CapgoObjcBridge\.swift"/);
  assert.match(pkg, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.match(pkg, /CAPGO_UPDATER_AUTO_SPLASHSCREEN/);
  assert.match(pkg, /CAPGO_UPDATER_ENCRYPTION/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_PREVIEW/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_URL/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_APP_ID/);

  const podspec = fs.readFileSync(path.join(repoRoot, 'CapgoCapacitorUpdater.podspec'), 'utf8');
  assert.match(podspec, /PreviewSession\.swift/);
  assert.doesNotMatch(podspec, /ShakeMenu\.swift/);
  assert.doesNotMatch(podspec, /AES\.swift/);
  assert.doesNotMatch(podspec, /WKWebView\+CapgoObjcBridge\.swift/);
  assert.match(podspec, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.match(podspec, /CAPGO_UPDATER_AUTO_SPLASHSCREEN/);
  assert.match(podspec, /CAPGO_UPDATER_ENCRYPTION/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_PREVIEW/);

  const gradleProps = fs.readFileSync(path.join(repoRoot, 'android', 'gradle.properties'), 'utf8');
  assert.match(gradleProps, /capgoUpdater\.shakeMenu\.include=true/);
}

function testGestureConfig() {
  const tmpDir = makeTempFixture();
  const config = (options) => JSON.stringify({ plugins: { CapacitorUpdater: options } });
  function check(input, keep) {
    const flags = readFeatureFlags(input);
    assert.equal(flags.shakeMenu, keep, input);
    configureDependencies(tmpDir, flags);
    const pkg = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
    const podspec = fs.readFileSync(path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
    const gradle = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
    assert.equal(pkg.includes('"ShakeMenu.swift"'), !keep, input);
    assert.equal(pkg.split('.define("CAPGO_UPDATER_SHAKE_MENU")').length - 1, keep ? 2 : 0, input);
    assert.equal(podspec.includes('ShakeMenu.swift'), !keep, input);
    assert.equal(podspec.includes('CAPGO_UPDATER_SHAKE_MENU'), keep, input);
    assert.equal(gradle.includes(`capgoUpdater.shakeMenu.include=${keep}`), true, input);
  }
  try {
    for (const input of [undefined, '', '{}', '{"appId":"test"}', config({}), config({ stripShakeMenu: true })]) {
      check(input, false);
    }
    for (const key of ['shakeMenu', 'allowShakeChannelSelector', 'allowPreview', 'keepShakeMenu']) {
      check(config({ [key]: true }), true);
      check(config({ [key]: false }), false);
    }
    check(config({ stripShakeMenu: false }), true);
    check(config({ stripShakeMenu: true, keepShakeMenu: true }), true);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function testConfigureRoundTrip() {
  const tmpDir = makeTempFixture();
  try {
    assert.deepEqual(configureDependencies(tmpDir, stripped), [
      'Package.swift',
      'CapgoCapacitorUpdater.podspec',
      'android/gradle.properties',
    ]);
    // Reapplying defaults should be a no-op.
    assert.deepEqual(configureDependencies(tmpDir, stripped), []);

    // Web platform should never modify native files
    assert.deepEqual(
      configureDependencies(
        tmpDir,
        {
          shakeMenu: true,
          preview: true,
          allowModifyUrl: true,
          allowModifyAppId: true,
          autoSplashscreen: true,
          encryption: true,
        },
        'web',
      ),
      [],
    );

    // Enable shakeMenu only on iOS
    const wroteIos = configureDependencies(
      tmpDir,
      {
        shakeMenu: true,
        preview: false,
        allowModifyUrl: false,
        allowModifyAppId: false,
        autoSplashscreen: false,
        encryption: false,
      },
      'ios',
    );
    assert.deepEqual(wroteIos, ['Package.swift', 'CapgoCapacitorUpdater.podspec']);

    const pkgShakeOnly = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
    assert.match(pkgShakeOnly, /"PreviewSession\.swift"/);
    assert.doesNotMatch(pkgShakeOnly, /"ShakeMenu\.swift"/);
    assert.match(pkgShakeOnly, /"AES\.swift"/);
    assert.match(pkgShakeOnly, /"WKWebView\+CapgoObjcBridge\.swift"/);
    assert.match(pkgShakeOnly, /\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/);
    assert.doesNotMatch(pkgShakeOnly, /CAPGO_UPDATER_PREVIEW/);
    assert.doesNotMatch(pkgShakeOnly, /CAPGO_UPDATER_AUTO_SPLASHSCREEN/);
    assert.doesNotMatch(pkgShakeOnly, /CAPGO_UPDATER_ENCRYPTION/);

    const gradleUnchanged = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
    assert.match(gradleUnchanged, /capgoUpdater\.shakeMenu\.include=false/);

    // Enable all features across all platforms
    const allFlags = {
      shakeMenu: true,
      preview: true,
      allowModifyUrl: true,
      allowModifyAppId: true,
      autoSplashscreen: true,
      encryption: true,
    };
    const wroteAll = configureDependencies(tmpDir, allFlags);
    assert.deepEqual(wroteAll, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);

    const pkgAll = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
    assert.match(pkgAll, /exclude: \[\s*"Info\.plist"\s*\],/);
    assert.match(pkgAll, /resources: \[\s*\.copy\("PrivacyInfo\.xcprivacy"\)\s*\],/);
    assert.doesNotMatch(pkgAll, /"AES\.swift"/);
    assert.doesNotMatch(pkgAll, /"CapgoRawRsa\.swift"/);
    assert.doesNotMatch(pkgAll, /"PreviewSession\.swift"/);
    assert.doesNotMatch(pkgAll, /"RSA\.swift"/);
    assert.doesNotMatch(pkgAll, /"ShakeMenu\.swift"/);
    assert.doesNotMatch(pkgAll, /"WKWebView\+CapgoObjcBridge\.swift"/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_PREVIEW"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_ALLOW_MODIFY_URL"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_ALLOW_MODIFY_APP_ID"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_AUTO_SPLASHSCREEN"\)/);
    assert.match(pkgAll, /\.define\("CAPGO_UPDATER_ENCRYPTION"\)/);

    const podspecAll = fs.readFileSync(path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
    assert.match(podspecAll, /s\.exclude_files = \[\]/);
    assert.match(
      podspecAll,
      /SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '\$\(inherited\) CAPGO_UPDATER_SHAKE_MENU CAPGO_UPDATER_PREVIEW CAPGO_UPDATER_ALLOW_MODIFY_URL CAPGO_UPDATER_ALLOW_MODIFY_APP_ID CAPGO_UPDATER_AUTO_SPLASHSCREEN CAPGO_UPDATER_ENCRYPTION'/,
    );

    const gradleAll = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
    assert.match(gradleAll, /capgoUpdater\.shakeMenu\.include=true/);

    // Re-running with same flags is idempotent
    assert.deepEqual(configureDependencies(tmpDir, allFlags), []);

    // Reset back to defaults
    const wroteReset = configureDependencies(tmpDir, stripped);
    assert.deepEqual(wroteReset, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

testReadFeatureFlags();
testReadPluginMajor();
testCheckedInDefaults();
testGestureConfig();
testHardlinkIsolation();
testConfigureRoundTrip();
console.log('configure-dependencies tests OK.');
