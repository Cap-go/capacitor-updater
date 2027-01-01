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

function testReadFeatureFlags() {
  assert.deepEqual(readFeatureFlags(undefined), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(readFeatureFlags(''), DEFAULT_FEATURE_FLAGS);
  assert.deepEqual(readFeatureFlags('{}'), DEFAULT_FEATURE_FLAGS);

  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { shakeMenu: true } } })),
    {
      shakeMenu: true,
      preview: false,
      allowModifyUrl: false,
      allowModifyAppId: false,
      autoSplashscreen: false,
      encryption: false,
    },
  );

  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowShakeChannelSelector: true } } })),
    {
      shakeMenu: true,
      preview: false,
      allowModifyUrl: false,
      allowModifyAppId: false,
      autoSplashscreen: false,
      encryption: false,
    },
  );

  // allowPreview implies shakeMenu so testers can exit a preview session
  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { allowPreview: true } } })),
    {
      shakeMenu: true,
      preview: true,
      allowModifyUrl: false,
      allowModifyAppId: false,
      autoSplashscreen: false,
      encryption: false,
    },
  );

  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: { CapacitorUpdater: { allowModifyUrl: true, allowModifyAppId: true } },
      }),
    ),
    {
      shakeMenu: false,
      preview: false,
      allowModifyUrl: true,
      allowModifyAppId: true,
      autoSplashscreen: false,
      encryption: false,
    },
  );

  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: {
          CapacitorUpdater: {
            autoSplashscreen: true,
            publicKey: '-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----',
          },
        },
      }),
    ),
    {
      shakeMenu: false,
      preview: false,
      allowModifyUrl: false,
      allowModifyAppId: false,
      autoSplashscreen: true,
      encryption: true,
    },
  );

  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { publicKey: '   ' } } })),
    DEFAULT_FEATURE_FLAGS,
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
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { autoSplashscreen: 'true' } } })),
    /CapacitorUpdater\.autoSplashscreen must be a boolean/,
  );
  assert.throws(
    () => readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { publicKey: true } } })),
    /CapacitorUpdater\.publicKey must be a string/,
  );
}

function testShakeMenuSync() {
  const config = (options) => JSON.stringify({ plugins: { CapacitorUpdater: options } });
  for (const key of ['keepShakeMenu', 'stripShakeMenu']) {
    assert.throws(() => readFeatureFlags(config({ [key]: 'false' })), {
      message: `CapacitorUpdater.${key} must be a boolean.`,
    });
  }

  const tmpDir = makeTempFixture();
  try {
    function check(json, keep) {
      const flags = readFeatureFlags(json);
      assert.equal(flags.shakeMenu, keep, json);
      configureDependencies(tmpDir, flags);
      const pkg = fs.readFileSync(path.join(tmpDir, 'Package.swift'), 'utf8');
      const podspec = fs.readFileSync(path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
      const gradle = fs.readFileSync(path.join(tmpDir, 'android', 'gradle.properties'), 'utf8');
      assert.equal(pkg.includes('"ShakeMenu.swift"'), !keep, json);
      assert.equal(pkg.match(/\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/g)?.length ?? 0, keep ? 2 : 0, json);
      assert.equal(podspec.includes('/ShakeMenu.swift'), !keep, json);
      assert.equal(podspec.includes('CAPGO_UPDATER_SHAKE_MENU'), keep, json);
      assert.equal(gradle.match(/^capgoUpdater\.shakeMenu\.include=(.*)$/m)?.[1], String(keep), json);
    }

    for (const json of [undefined, '', '{}', '{"appId":"com.example.app"}', config({}), config({ keepShakeMenu: false })]) {
      check(config({ stripShakeMenu: false }), true);
      check(json, false);
    }
    check(config({ stripShakeMenu: true }), false);
    for (const key of ['shakeMenu', 'allowShakeChannelSelector', 'allowPreview', 'keepShakeMenu']) {
      check(config({ [key]: true }), true);
      check(config({ [key]: true, stripShakeMenu: true }), true);
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function testCheckedInDefaults() {
  const pkg = fs.readFileSync(path.join(repoRoot, 'Package.swift'), 'utf8');
  assert.match(pkg, /"Info\.plist"/);
  assert.match(pkg, /"AES\.swift"/);
  assert.match(pkg, /"CapgoRawRsa\.swift"/);
  assert.match(pkg, /"PreviewSession\.swift"/);
  assert.match(pkg, /"RSA\.swift"/);
  assert.match(pkg, /"ShakeMenu\.swift"/);
  assert.match(pkg, /"WKWebView\+CapgoObjcBridge\.swift"/);
  assert.match(pkg, /\.copy\("PrivacyInfo\.xcprivacy"\)/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_PREVIEW/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_URL/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ALLOW_MODIFY_APP_ID/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_AUTO_SPLASHSCREEN/);
  assert.doesNotMatch(pkg, /CAPGO_UPDATER_ENCRYPTION/);

  const podspec = fs.readFileSync(path.join(repoRoot, 'CapgoCapacitorUpdater.podspec'), 'utf8');
  assert.match(podspec, /AES\.swift/);
  assert.match(podspec, /CapgoRawRsa\.swift/);
  assert.match(podspec, /PreviewSession\.swift/);
  assert.match(podspec, /RSA\.swift/);
  assert.match(podspec, /ShakeMenu\.swift/);
  assert.match(podspec, /WKWebView\+CapgoObjcBridge\.swift/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_SHAKE_MENU/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_PREVIEW/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_AUTO_SPLASHSCREEN/);
  assert.doesNotMatch(podspec, /CAPGO_UPDATER_ENCRYPTION/);

  const gradleProps = fs.readFileSync(path.join(repoRoot, 'android', 'gradle.properties'), 'utf8');
  assert.match(gradleProps, /capgoUpdater\.shakeMenu\.include=false/);
}

function testConfigureRoundTrip() {
  const tmpDir = makeTempFixture();
  try {
    // Default run should be a no-op on checked-in defaults
    assert.deepEqual(configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS), []);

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
    assert.match(pkgAll, /exclude: \[\s*"Info\.plist",\s*\],/);
    assert.match(pkgAll, /\.copy\("PrivacyInfo\.xcprivacy"\)/);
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
    const wroteReset = configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS);
    assert.deepEqual(wroteReset, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

testReadFeatureFlags();
testShakeMenuSync();
testCheckedInDefaults();
testConfigureRoundTrip();
console.log('configure-dependencies tests OK.');
