#!/usr/bin/env node
/**
 * Capacitor `cap sync` hook (`capacitor:sync:before`).
 *
 * Reads `plugins.CapacitorUpdater` from `CAPACITOR_CONFIG` and excludes optional
 * internal/dev-only native features from compilation unless explicitly enabled
 * in `capacitor.config`:
 * - `shakeMenu` / `allowShakeChannelSelector` / runtime `setShakeChannelSelector` / `setShakeMenu` (also enabled when
 *   `allowPreview` is true). On plugin major v8, native shake/gesture code is included by default unless
 *   `stripShakeMenu: true`. On newer majors, it is omitted unless one of those flags is true.
 *   -> iOS `ShakeMenu.swift` + `CAPGO_UPDATER_SHAKE_MENU`, Android `ShakeMenu`/`ShakeDetector`/`ThreeFingerPinchDetector`
 * - `allowPreview` -> iOS `PreviewSession.swift` + `CAPGO_UPDATER_PREVIEW`
 * - `allowModifyUrl` -> iOS `CAPGO_UPDATER_ALLOW_MODIFY_URL`
 * - `allowModifyAppId` -> iOS `CAPGO_UPDATER_ALLOW_MODIFY_APP_ID`
 *
 * Capacitor runs this hook with cwd set to the plugin root.
 */

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

/** Break Bun hardlinks to the source tree before rewriting generated native config files. */
export function detachPathBeforeWrite(filePath) {
  if (!fs.existsSync(filePath)) {
    return;
  }
  const tempDir = fs.mkdtempSync(path.join(path.dirname(filePath), '.capgo-detach-'));
  try {
    const detached = path.join(tempDir, path.basename(filePath));
    fs.copyFileSync(filePath, detached);
    fs.renameSync(detached, filePath);
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

const IOS_SOURCE_DIR = 'ios/Sources/CapacitorUpdaterPlugin';
const PACKAGE_FEATURES_PATTERN =
  /^([ \t]*)\/\/ capgo-updater-features:begin\r?\n[\s\S]*?^[ \t]*\/\/ capgo-updater-features:end/m;
const PACKAGE_TEST_FEATURES_PATTERN =
  /^([ \t]*)\/\/ capgo-updater-test-features:begin\r?\n[\s\S]*?^[ \t]*\/\/ capgo-updater-test-features:end/m;
const PODSPEC_FEATURES_PATTERN =
  /^([ \t]*)# capgo-updater-features:begin\r?\n[\s\S]*?^[ \t]*# capgo-updater-features:end/m;
const GRADLE_BLOCK_PATTERN =
  /^# capgo-updater-features:begin\r?\n[\s\S]*?^# capgo-updater-features:end\r?\n?/m;

const BOOLEAN_KEYS = [
  'stripShakeMenu',
  'shakeMenu',
  'allowShakeChannelSelector',
  'allowPreview',
  'allowModifyUrl',
  'allowModifyAppId',
];

function pluginMajorVersion() {
  const pkgPath = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'package.json');
  let version;
  try {
    version = JSON.parse(fs.readFileSync(pkgPath, 'utf8')).version;
  } catch (error) {
    throw new Error(`Failed to read package.json for plugin major version: ${error}`);
  }
  const major = Number.parseInt(String(version).split('.')[0], 10);
  return Number.isFinite(major) ? major : 0;
}

const PLUGIN_MAJOR_VERSION = pluginMajorVersion();

export const DEFAULT_FEATURE_FLAGS = Object.freeze({
  shakeMenu: PLUGIN_MAJOR_VERSION === 8,
  preview: false,
  allowModifyUrl: false,
  allowModifyAppId: false,
});

export function readFeatureFlags(configJson) {
  if (!configJson) {
    return { ...DEFAULT_FEATURE_FLAGS };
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

  const preview = pluginConfig.allowPreview === true;
  const stripShakeMenu = pluginConfig.stripShakeMenu === true;
  const runtimeShakeMenuEnabled =
    pluginConfig.shakeMenu === true || pluginConfig.allowShakeChannelSelector === true || preview;
  const v8EnableOverridesStrip = PLUGIN_MAJOR_VERSION === 8 && stripShakeMenu && runtimeShakeMenuEnabled;
  if (PLUGIN_MAJOR_VERSION !== 8) {
    if (preview && stripShakeMenu) {
      throw new Error(
        'CapacitorUpdater.allowPreview cannot be combined with stripShakeMenu: true. Preview requires shake menu native code.',
      );
    }
    if (stripShakeMenu && pluginConfig.allowShakeChannelSelector === true) {
      throw new Error(
        'CapacitorUpdater.allowShakeChannelSelector cannot be combined with stripShakeMenu: true. Channel selector requires shake menu native code.',
      );
    }
    if (stripShakeMenu && pluginConfig.shakeMenu === true) {
      throw new Error(
        'CapacitorUpdater.shakeMenu cannot be combined with stripShakeMenu: true. Stripping removes native shake menu code that shakeMenu requires.',
      );
    }
  }
  const v8DefaultShakeMenu = PLUGIN_MAJOR_VERSION === 8 && !stripShakeMenu;
  const shakeMenu = v8EnableOverridesStrip
    ? true
    : stripShakeMenu
      ? false
      : runtimeShakeMenuEnabled || v8DefaultShakeMenu;
  const allowModifyUrl = pluginConfig.allowModifyUrl === true;
  const allowModifyAppId = pluginConfig.allowModifyAppId === true;

  return {
    shakeMenu,
    preview,
    allowModifyUrl,
    allowModifyAppId,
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
  return defines;
}

function excludedIosFiles(flags) {
  const files = [];
  if (!flags.preview) {
    files.push('PreviewSession.swift');
  }
  if (!flags.shakeMenu) {
    files.push('ShakeMenu.swift');
  }
  return files;
}

function summaryComment(flags) {
  return `shakeMenu=${flags.shakeMenu}, preview=${flags.preview}, allowModifyUrl=${flags.allowModifyUrl}, allowModifyAppId=${flags.allowModifyAppId}`;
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

  const excludes = excludedIosFiles(flags);
  const defines = activeSwiftDefines(flags);
  const mainIndent = mainMatch[1];
  const innerIndent = `${mainIndent}    `;

  const mainLines = [
    `${mainIndent}// capgo-updater-features:begin`,
    `${mainIndent}// capgo-updater-features: ${summaryComment(flags)}`,
  ];

  if (excludes.length > 0) {
    mainLines.push(`${mainIndent}exclude: [`);
    for (const file of excludes) {
      mainLines.push(`${innerIndent}"${file}",`);
    }
    mainLines.push(`${mainIndent}],`);
  } else {
    mainLines.push(`${mainIndent}exclude: [],`);
  }

  if (defines.length > 0) {
    mainLines.push(`${mainIndent}swiftSettings: [`);
    for (const flag of defines) {
      mainLines.push(`${innerIndent}.define("${flag}"),`);
    }
    mainLines.push(`${mainIndent}]`);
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
    testLines.push(`${testIndent}swiftSettings: [`);
    for (const flag of defines) {
      testLines.push(`${testInnerIndent}.define("${flag}"),`);
    }
    testLines.push(`${testIndent}]`);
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

function main() {
  const platform = (process.env.CAPACITOR_PLATFORM_NAME || '').trim();
  const flags = readFeatureFlags(process.env.CAPACITOR_CONFIG);
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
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
