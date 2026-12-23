#!/usr/bin/env node
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  DEFAULT_FEATURE_FLAGS,
  configureDependencies,
  detachPathBeforeWrite,
  readFeatureFlags,
} from './configure-dependencies.mjs';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function copyFixtureFileAsLf(sourcePath, destinationPath) {
  const normalized = fs.readFileSync(sourcePath, 'utf8').replace(/\r\n/g, '\n');
  fs.writeFileSync(destinationPath, normalized, 'utf8');
}

function makeTempFixture() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-updater-configure-'));
  fs.mkdirSync(path.join(tmpDir, 'android'), { recursive: true });
  copyFixtureFileAsLf(path.join(repoRoot, 'Package.swift'), path.join(tmpDir, 'Package.swift'));
  copyFixtureFileAsLf(
    path.join(repoRoot, 'CapgoCapacitorUpdater.podspec'),
    path.join(tmpDir, 'CapgoCapacitorUpdater.podspec'),
  );
  copyFixtureFileAsLf(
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
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { shakeMenu: false, allowShakeChannelSelector: false } } })),
    { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
  );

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

  const v8DefaultShake = {
    shakeMenu: true,
    preview: false,
    allowModifyUrl: false,
    allowModifyAppId: false,
  };
  const stripped = {
    shakeMenu: false,
    preview: false,
    allowModifyUrl: false,
    allowModifyAppId: false,
  };
  assert.deepEqual(readFeatureFlags('{}'), v8DefaultShake);
  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { stripShakeMenu: true } } })),
    stripped,
  );
  assert.deepEqual(
    readFeatureFlags(JSON.stringify({ plugins: { CapacitorUpdater: { stripShakeMenu: false } } })),
    v8DefaultShake,
  );
  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: { CapacitorUpdater: { stripShakeMenu: true, allowShakeChannelSelector: true } },
      }),
    ),
    { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
  );
  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: { CapacitorUpdater: { stripShakeMenu: true, shakeMenu: true } },
      }),
    ),
    { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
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
  assert.deepEqual(
    readFeatureFlags(
      JSON.stringify({
        plugins: { CapacitorUpdater: { allowPreview: true, stripShakeMenu: true } },
      }),
    ),
    { shakeMenu: true, preview: true, allowModifyUrl: false, allowModifyAppId: false },
  );
}

function testCheckedInDefaults() {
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
    // v8 checked-in manifests already match DEFAULT_FEATURE_FLAGS (shake on, preview off)
    assert.deepEqual(configureDependencies(tmpDir, DEFAULT_FEATURE_FLAGS), []);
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

    const tmpIosOnly = makeTempFixture();
    try {
      const strippedFlags = {
        shakeMenu: false,
        preview: false,
        allowModifyUrl: false,
        allowModifyAppId: false,
      };
      const wroteStripAll = configureDependencies(tmpIosOnly, strippedFlags);
      assert.deepEqual(wroteStripAll.sort(), [
        'CapgoCapacitorUpdater.podspec',
        'Package.swift',
        'android/gradle.properties',
      ]);

      const pkgStripped = fs.readFileSync(path.join(tmpIosOnly, 'Package.swift'), 'utf8');
      assert.match(pkgStripped, /shakeMenu=false/);
      assert.match(pkgStripped, /exclude: \[\s*"PreviewSession\.swift",\s*"ShakeMenu\.swift",/);
      assert.doesNotMatch(pkgStripped, /CAPGO_UPDATER_SHAKE_MENU/);
      const gradleStripped = fs.readFileSync(
        path.join(tmpIosOnly, 'android', 'gradle.properties'),
        'utf8',
      );
      assert.match(gradleStripped, /capgoUpdater\.shakeMenu\.include=false/);

      const wroteIos = configureDependencies(
        tmpIosOnly,
        { shakeMenu: true, preview: false, allowModifyUrl: false, allowModifyAppId: false },
        'ios',
      );
      assert.deepEqual(wroteIos.sort(), ['CapgoCapacitorUpdater.podspec', 'Package.swift']);

      const pkgShakeOnly = fs.readFileSync(path.join(tmpIosOnly, 'Package.swift'), 'utf8');
      assert.match(pkgShakeOnly, /shakeMenu=true/);
      assert.match(pkgShakeOnly, /exclude: \[\s*"PreviewSession\.swift",\s*\],/);
      assert.doesNotMatch(pkgShakeOnly, /exclude:[\s\S]*ShakeMenu\.swift/);
      assert.match(pkgShakeOnly, /\.define\("CAPGO_UPDATER_SHAKE_MENU"\)/);
      assert.doesNotMatch(pkgShakeOnly, /CAPGO_UPDATER_PREVIEW/);

      const gradleUnchanged = fs.readFileSync(
        path.join(tmpIosOnly, 'android', 'gradle.properties'),
        'utf8',
      );
      assert.match(gradleUnchanged, /capgoUpdater\.shakeMenu\.include=false/);
    } finally {
      fs.rmSync(tmpIosOnly, { recursive: true, force: true });
    }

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

function testDetachPathBeforeWrite() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-updater-detach-'));
  const source = path.join(tmpDir, 'source.txt');
  const linked = path.join(tmpDir, 'linked.txt');
  fs.writeFileSync(source, 'before', 'utf8');
  fs.linkSync(source, linked);
  detachPathBeforeWrite(linked);
  fs.writeFileSync(linked, 'after', 'utf8');
  assert.equal(fs.readFileSync(source, 'utf8'), 'before');
  assert.equal(fs.readFileSync(linked, 'utf8'), 'after');
  fs.rmSync(tmpDir, { recursive: true, force: true });
}

function testConfigureDoesNotMutateHardlinkedSources() {
  const sourceDir = makeTempFixture();
  const sourcePkg = path.join(sourceDir, 'Package.swift');
  const sourcePod = path.join(sourceDir, 'CapgoCapacitorUpdater.podspec');
  const sourceGradle = path.join(sourceDir, 'android', 'gradle.properties');
  const beforePkg = fs.readFileSync(sourcePkg, 'utf8');
  const beforePod = fs.readFileSync(sourcePod, 'utf8');
  const beforeGradle = fs.readFileSync(sourceGradle, 'utf8');

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-updater-configure-work-'));
  fs.mkdirSync(path.join(tmpDir, 'android'), { recursive: true });
  const workPkg = path.join(tmpDir, 'Package.swift');
  const workPod = path.join(tmpDir, 'CapgoCapacitorUpdater.podspec');
  const workGradle = path.join(tmpDir, 'android', 'gradle.properties');
  fs.linkSync(sourcePkg, workPkg);
  fs.linkSync(sourcePod, workPod);
  fs.linkSync(sourceGradle, workGradle);

  try {
    const wrote = configureDependencies(tmpDir, {
      shakeMenu: false,
      preview: false,
      allowModifyUrl: false,
      allowModifyAppId: false,
    });
    assert.deepEqual(wrote, ['Package.swift', 'CapgoCapacitorUpdater.podspec', 'android/gradle.properties']);
    assert.equal(fs.readFileSync(sourcePkg, 'utf8'), beforePkg);
    assert.equal(fs.readFileSync(sourcePod, 'utf8'), beforePod);
    assert.equal(fs.readFileSync(sourceGradle, 'utf8'), beforeGradle);
    assert.notEqual(fs.readFileSync(workPkg, 'utf8'), beforePkg);
    assert.notEqual(fs.readFileSync(workPod, 'utf8'), beforePod);
    assert.notEqual(fs.readFileSync(workGradle, 'utf8'), beforeGradle);
    for (const dir of [tmpDir, path.dirname(workGradle)]) {
      assert.deepEqual(fs.readdirSync(dir).filter((name) => name.startsWith('.capgo-')), []);
    }
  } finally {
    fs.rmSync(sourceDir, { recursive: true, force: true });
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

testReadFeatureFlags();
testCheckedInDefaults();
testConfigureRoundTrip();
testDetachPathBeforeWrite();
testConfigureDoesNotMutateHardlinkedSources();
console.log('configure-dependencies tests OK.');
