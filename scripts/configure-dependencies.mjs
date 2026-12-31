#!/usr/bin/env node
/**
 * Capacitor `cap sync` hook (`capacitor:sync:before`).
 *
 * Reads `plugins.CapacitorUpdater` from `CAPACITOR_CONFIG` and excludes optional
 * internal/dev-only native features from compilation unless explicitly enabled
 * in `capacitor.config`:
 * - Gesture support requires shakeMenu, allowShakeChannelSelector, allowPreview, keepShakeMenu or stripShakeMenu: false.
 *   -> iOS `ShakeMenu.swift` + `CAPGO_UPDATER_SHAKE_MENU`, Android `ShakeMenu`/`ShakeDetector`/`ThreeFingerPinchDetector`
 * - `allowPreview` -> iOS `PreviewSession.swift` + `CAPGO_UPDATER_PREVIEW`
 * - `allowModifyUrl` -> iOS `CAPGO_UPDATER_ALLOW_MODIFY_URL`
 * - `allowModifyAppId` -> iOS `CAPGO_UPDATER_ALLOW_MODIFY_APP_ID`
 * - `autoSplashscreen` -> iOS `WKWebView+CapgoObjcBridge.swift` + `CAPGO_UPDATER_AUTO_SPLASHSCREEN`
 * - `publicKey` (non-empty) -> iOS `AES.swift`, `RSA.swift`, `CapgoRawRsa.swift` + `CAPGO_UPDATER_ENCRYPTION`
 *
 * The checked-in Package.swift / podspec / gradle.properties match DEFAULT_FEATURE_FLAGS: the state used when
 * this hook never runs (Capacitor 5 CLI, or a build without `cap sync`). It keeps every feature an existing app
 * may rely on (gestures, encryption, autoSplashscreen) so skipping the hook never removes one.
 * On Capacitor 5 the CLI never runs plugin hooks; the LTS release cascade runs this script instead, so for a
 * plugin major <= 5 gestures, encryption and autoSplashscreen always stay compiled.
 *
 * Capacitor runs this hook with cwd set to the plugin root.
 */

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const IOS_SOURCE_DIR = 'ios/Sources/CapacitorUpdaterPlugin';
const PACKAGE_FEATURES_PATTERN =
  /^([ \t]*)\/\/ capgo-updater-features:begin\r?\n[\s\S]*?^[ \t]*\/\/ capgo-updater-features:end/m;
const PACKAGE_TEST_FEATURES_PATTERN =
  /^([ \t]*)\/\/ capgo-updater-test-features:begin\r?\n[\s\S]*?^[ \t]*\/\/ capgo-updater-test-features:end/m;
const PODSPEC_FEATURES_PATTERN =
  /^([ \t]*)# capgo-updater-features:begin\r?\n[\s\S]*?^[ \t]*# capgo-updater-features:end/m;
const GRADLE_BLOCK_PATTERN = /^# capgo-updater-features:begin\r?\n[\s\S]*?^# capgo-updater-features:end\r?\n?/m;

const BOOLEAN_KEYS = [
  'stripShakeMenu',
  'keepShakeMenu',
  'shakeMenu',
  'allowShakeChannelSelector',
  'allowPreview',
  'allowModifyUrl',
  'allowModifyAppId',
  'autoSplashscreen',
];

export const DEFAULT_FEATURE_FLAGS = Object.freeze({
  shakeMenu: true,
  preview: false,
  allowModifyUrl: false,
  allowModifyAppId: false,
  autoSplashscreen: true,
  encryption: true,
});

// Capacitor 5's CLI never runs plugin hooks, so those apps cannot opt in at sync time.
const LAST_MAJOR_WITHOUT_PLUGIN_HOOKS = 5;

export function readFeatureFlags(configJson, pluginMajor = Number.POSITIVE_INFINITY) {
  if (!configJson) {
    // A hook invoked without config still strips gestures but preserves the other fallback features.
    return { ...DEFAULT_FEATURE_FLAGS, shakeMenu: pluginMajor <= LAST_MAJOR_WITHOUT_PLUGIN_HOOKS };
  }

  let config;
  try {
    config = JSON.parse(configJson);
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    throw new Error(`CAPACITOR_CONFIG is not valid JSON: ${message}`);
  }

  const pluginConfig = config?.plugins?.CapacitorUpdater ?? {};
  for (const key of BOOLEAN_KEYS) {
    const value = pluginConfig[key];
    if (value !== undefined && typeof value !== 'boolean') {
      throw new Error(`CapacitorUpdater.${key} must be a boolean.`);
    }
  }

  if (pluginConfig.publicKey !== undefined && typeof pluginConfig.publicKey !== 'string') {
    throw new Error('CapacitorUpdater.publicKey must be a string.');
  }

  const preview = pluginConfig.allowPreview === true;
  const noPluginHooks = pluginMajor <= LAST_MAJOR_WITHOUT_PLUGIN_HOOKS;
  const shakeMenu =
    noPluginHooks ||
    pluginConfig.stripShakeMenu === false ||
    pluginConfig.keepShakeMenu === true ||
    pluginConfig.shakeMenu === true ||
    pluginConfig.allowShakeChannelSelector === true ||
    preview;
  const allowModifyUrl = pluginConfig.allowModifyUrl === true;
  const allowModifyAppId = pluginConfig.allowModifyAppId === true;
  const autoSplashscreen = noPluginHooks || pluginConfig.autoSplashscreen === true;
  // Native treats any non-empty string as a key, so compile decryption in for whitespace-only keys too.
  const encryption = noPluginHooks || (typeof pluginConfig.publicKey === 'string' && pluginConfig.publicKey.length > 0);

  return {
    shakeMenu,
    preview,
    allowModifyUrl,
    allowModifyAppId,
    autoSplashscreen,
    encryption,
  };
}

function activeSwiftDefines(flags) {
  const defines = [];
  if (flags.shakeMenu) {
    defines.push('CAPGO_UPDATER_SHAKE_MENU');
  }
  if (flags.preview) {
    defines.push('CAPGO_UPDATER_PREVIEW');
  }
  if (flags.allowModifyUrl) {
    defines.push('CAPGO_UPDATER_ALLOW_MODIFY_URL');
  }
  if (flags.allowModifyAppId) {
    defines.push('CAPGO_UPDATER_ALLOW_MODIFY_APP_ID');
  }
  if (flags.autoSplashscreen) {
    defines.push('CAPGO_UPDATER_AUTO_SPLASHSCREEN');
  }
  if (flags.encryption) {
    defines.push('CAPGO_UPDATER_ENCRYPTION');
  }
  return defines;
}

function excludedIosFiles(flags) {
  const files = [];
  if (!flags.encryption) {
    files.push('AES.swift', 'CapgoRawRsa.swift', 'RSA.swift');
  }
  if (!flags.preview) {
    files.push('PreviewSession.swift');
  }
  if (!flags.shakeMenu) {
    files.push('ShakeMenu.swift');
  }
  if (!flags.autoSplashscreen) {
    files.push('WKWebView+CapgoObjcBridge.swift');
  }
  return files;
}

function summaryComment(flags) {
  return `shakeMenu=${flags.shakeMenu}, preview=${flags.preview}, allowModifyUrl=${flags.allowModifyUrl}, allowModifyAppId=${flags.allowModifyAppId}, autoSplashscreen=${flags.autoSplashscreen}, encryption=${flags.encryption}`;
}

export function renderPackageSwift(content, flags) {
  const mainMatch = PACKAGE_FEATURES_PATTERN.exec(content);
  if (!mainMatch) {
    throw new Error('Missing capgo-updater-features markers in Package.swift.');
  }

  const testMatch = PACKAGE_TEST_FEATURES_PATTERN.exec(content);
  if (!testMatch) {
    throw new Error('Missing capgo-updater-test-features markers in Package.swift.');
  }

  const excludes = ['Info.plist', ...excludedIosFiles(flags)];
  const defines = activeSwiftDefines(flags);
  const mainIndent = mainMatch[1];
  const innerIndent = `${mainIndent}    `;

  const mainLines = [
    `${mainIndent}// capgo-updater-features:begin`,
    `${mainIndent}// capgo-updater-features: ${summaryComment(flags)}`,
  ];

  mainLines.push(
    `${mainIndent}exclude: [`,
    excludes.map((file) => `${innerIndent}"${file}"`).join(',\n'),
    `${mainIndent}],`,
    `${mainIndent}resources: [`,
    `${innerIndent}.copy("PrivacyInfo.xcprivacy")`,
    `${mainIndent}],`,
  );

  if (defines.length > 0) {
    mainLines.push(
      `${mainIndent}swiftSettings: [`,
      defines.map((flag) => `${innerIndent}.define("${flag}")`).join(',\n'),
      `${mainIndent}]`,
    );
  } else {
    mainLines.push(`${mainIndent}swiftSettings: []`);
  }
  mainLines.push(`${mainIndent}// capgo-updater-features:end`);

  const testIndent = testMatch[1];
  const testInnerIndent = `${testIndent}    `;
  const testLines = [
    `${testIndent}// capgo-updater-test-features:begin`,
    `${testIndent}// capgo-updater-test-features: ${summaryComment(flags)}`,
  ];
  if (defines.length > 0) {
    testLines.push(
      `${testIndent}swiftSettings: [`,
      defines.map((flag) => `${testInnerIndent}.define("${flag}")`).join(',\n'),
      `${testIndent}]`,
    );
  } else {
    testLines.push(`${testIndent}swiftSettings: []`);
  }
  testLines.push(`${testIndent}// capgo-updater-test-features:end`);

  return content
    .replace(PACKAGE_FEATURES_PATTERN, mainLines.join('\n'))
    .replace(PACKAGE_TEST_FEATURES_PATTERN, testLines.join('\n'));
}

export function renderPodspec(content, flags) {
  const match = PODSPEC_FEATURES_PATTERN.exec(content);
  if (!match) {
    throw new Error('Missing capgo-updater-features markers in CapgoCapacitorUpdater.podspec.');
  }

  const indent = match[1];
  const innerIndent = `${indent}  `;
  const excludes = excludedIosFiles(flags);
  const defines = activeSwiftDefines(flags);
  const conditions = ['$(inherited)', ...defines].join(' ');

  const lines = [
    `${indent}# capgo-updater-features:begin`,
    `${indent}# capgo-updater-features: ${summaryComment(flags)}`,
  ];

  if (excludes.length > 0) {
    lines.push(`${indent}s.exclude_files = [`);
    for (const file of excludes) {
      lines.push(`${innerIndent}'${IOS_SOURCE_DIR}/${file}',`);
    }
    lines.push(`${indent}]`);
  } else {
    lines.push(`${indent}s.exclude_files = []`);
  }

  lines.push(
    `${indent}s.pod_target_xcconfig = { 'SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '${conditions}' }`,
    `${indent}# capgo-updater-features:end`,
  );

  return content.replace(PODSPEC_FEATURES_PATTERN, lines.join('\n'));
}

export function renderGradleProperties(content, flags) {
  const block = [
    '# capgo-updater-features:begin',
    `# Auto-generated by scripts/configure-dependencies.mjs (${summaryComment(flags)})`,
    `capgoUpdater.shakeMenu.include=${flags.shakeMenu ? 'true' : 'false'}`,
    '# capgo-updater-features:end',
    '',
  ].join('\n');

  if (GRADLE_BLOCK_PATTERN.test(content)) {
    return content.replace(GRADLE_BLOCK_PATTERN, block);
  }

  const trimmed = content.trimEnd();
  return trimmed.length > 0 ? `${trimmed}\n\n${block}` : block;
}

function writeIfChanged(filePath, next) {
  const current = fs.existsSync(filePath) ? fs.readFileSync(filePath, 'utf8') : null;
  if (current === next) {
    return false;
  }
  // Bun can hardlink these files across installations. Replace only this directory entry.
  const tempDir = fs.mkdtempSync(path.join(path.dirname(filePath), '.capgo-features-'));
  try {
    const tempFile = path.join(tempDir, path.basename(filePath));
    fs.writeFileSync(tempFile, next, 'utf8');
    if (current !== null) fs.chmodSync(tempFile, fs.statSync(filePath).mode & 0o777);
    fs.renameSync(tempFile, filePath);
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
  return true;
}

export function configureDependencies(root, flags, platform = '') {
  if (platform === 'web') {
    return [];
  }

  const wrote = [];
  const updateIos = !platform || platform === 'ios';
  const updateAndroid = !platform || platform === 'android';

  if (updateIos) {
    const packagePath = path.join(root, 'Package.swift');
    const podspecPath = path.join(root, 'CapgoCapacitorUpdater.podspec');
    const nextPackage = renderPackageSwift(fs.readFileSync(packagePath, 'utf8'), flags);
    const nextPodspec = renderPodspec(fs.readFileSync(podspecPath, 'utf8'), flags);

    if (writeIfChanged(packagePath, nextPackage)) {
      wrote.push('Package.swift');
    }
    if (writeIfChanged(podspecPath, nextPodspec)) {
      wrote.push('CapgoCapacitorUpdater.podspec');
    }
  }

  if (updateAndroid) {
    const gradlePropsPath = path.join(root, 'android', 'gradle.properties');
    const currentGradle = fs.existsSync(gradlePropsPath) ? fs.readFileSync(gradlePropsPath, 'utf8') : '';
    const nextGradle = renderGradleProperties(currentGradle, flags);

    if (writeIfChanged(gradlePropsPath, nextGradle)) {
      wrote.push('android/gradle.properties');
    }
  }

  return wrote;
}

export function readPluginMajor(root) {
  const version = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8')).version;
  const major = Number.parseInt(String(version).split('.')[0], 10);
  return Number.isFinite(major) ? major : Number.POSITIVE_INFINITY;
}

function main() {
  const platform = (process.env.CAPACITOR_PLATFORM_NAME || '').trim();
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  const flags = readFeatureFlags(process.env.CAPACITOR_CONFIG, readPluginMajor(root));
  const wrote = configureDependencies(root, flags, platform);
  const scope = platform || 'all';
  const changeNote = wrote.length > 0 ? `updated ${wrote.join(', ')}` : 'no changes';
  console.log(`[CapacitorUpdater] Configured native features (${scope}): ${summaryComment(flags)} (${changeNote}).`);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main();
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    console.error(`[CapacitorUpdater] ${message}`);
    process.exitCode = 1;
  }
}
