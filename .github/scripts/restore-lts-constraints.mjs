#!/usr/bin/env node
/**
 * Restore Capacitor-major pins after merging main into an LTS branch.
 * Config: .github/lts-backport.json
 *
 * Usage:
 *   node restore-lts-constraints.mjs --target v7 [--current-version 7.54.2]
 *   node restore-lts-constraints.mjs --self-test
 */
import { copyFileSync, existsSync, mkdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = join(SCRIPT_DIR, '..', '..');

export function resolveConfigPath(scriptDir = SCRIPT_DIR) {
  const candidates = [join(scriptDir, 'lts-backport.json'), join(scriptDir, '..', 'lts-backport.json')];
  const found = candidates.find((path) => existsSync(path));
  if (!found) {
    throw new Error(`lts-backport.json not found. Looked in: ${candidates.join(', ')}`);
  }
  return found;
}

const CAPACITOR_DEP_PREFIX = '@capacitor/';
const NATIVE_PLUGIN_VERSION_FILES = [
  'android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
  'ios/Sources/CapacitorUpdaterPlugin/CapacitorUpdaterPlugin.swift',
];

export function loadConfig(configPath = resolveConfigPath()) {
  return JSON.parse(readFileSync(configPath, 'utf8'));
}

function parseVersion(version) {
  const parts = String(version).split('.');
  if (parts.length !== 3 || parts.some((part) => !/^\d+$/.test(part))) {
    throw new Error(`Unexpected version "${version}"`);
  }
  return parts.map(Number);
}

function compareVersions(a, b) {
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) {
      return a[i] - b[i];
    }
  }
  return 0;
}

/**
 * LTS releases mirror main's minor and patch under the LTS major (main 8.54.2 -> 7.54.2).
 * When main starts a new major its minor resets (9.0.0 -> 7.0.0), and that version already
 * exists on the LTS line. Then the LTS release takes the next patch after the current LTS
 * version instead, so every backport still publishes a new, higher version.
 */
export function ltsVersionFromMain(mainVersion, targetMajor, currentLtsVersion = null) {
  const main = parseVersion(mainVersion);
  const mirrored = [Number(targetMajor), main[1], main[2]];
  if (currentLtsVersion) {
    const current = parseVersion(currentLtsVersion);
    if (current[0] === Number(targetMajor) && compareVersions(mirrored, current) <= 0) {
      return `${current[0]}.${current[1]}.${current[2] + 1}`;
    }
  }
  return mirrored.join('.');
}

function pinCapacitorDeps(deps, range, extra = {}) {
  if (!deps) {
    return deps;
  }
  const next = { ...deps };
  for (const key of Object.keys(next)) {
    if (key === '@capacitor/docgen') {
      if (extra.docgen) {
        next[key] = extra.docgen;
      }
      continue;
    }
    if (key.startsWith(CAPACITOR_DEP_PREFIX)) {
      next[key] = range;
    }
  }
  return next;
}

export function rewritePackageJson(pkg, target, nextVersion) {
  const extra = target.docgen ? { docgen: target.docgen } : {};
  return {
    ...pkg,
    version: nextVersion,
    devDependencies: pinCapacitorDeps(pkg.devDependencies, target.capacitorRange, extra),
    dependencies: pinCapacitorDeps(pkg.dependencies, target.capacitorRange, extra),
    peerDependencies: pinCapacitorDeps(pkg.peerDependencies, target.capacitorRange, extra),
  };
}

export function rewriteExamplePackageJson(pkg, target) {
  const extra = {};
  const range = target.exampleCapacitorRange || target.capacitorRange;
  return {
    ...pkg,
    dependencies: pinCapacitorDeps(pkg.dependencies, range, extra),
    devDependencies: pinCapacitorDeps(pkg.devDependencies, range, extra),
  };
}

const HAS_PROPERTY_RECEIVER = '(?:rootProject|project)';

export function patchAndroidBuildGradle(src, android) {
  let out = src;
  out = out.replace(
    new RegExp(
      `compileSdk(?:Version)?(?:\\s*=)?\\s*${HAS_PROPERTY_RECEIVER}\\.hasProperty\\('compileSdkVersion'\\) \\? rootProject\\.ext\\.compileSdkVersion : \\d+`,
    ),
    (match) => match.replace(/: \d+$/, `: ${android.compileSdk}`),
  );
  out = out.replace(
    new RegExp(
      `minSdkVersion(?:\\s*=)?\\s*${HAS_PROPERTY_RECEIVER}\\.hasProperty\\('minSdkVersion'\\) \\? rootProject\\.ext\\.minSdkVersion : \\d+`,
    ),
    (match) => match.replace(/: \d+$/, `: ${android.minSdk}`),
  );
  out = out.replace(
    new RegExp(
      `targetSdkVersion(?:\\s*=)?\\s*${HAS_PROPERTY_RECEIVER}\\.hasProperty\\('targetSdkVersion'\\) \\? rootProject\\.ext\\.targetSdkVersion : \\d+`,
    ),
    (match) => match.replace(/: \d+$/, `: ${android.targetSdk}`),
  );
  out = out.replace(/sourceCompatibility JavaVersion\.VERSION_\d+/, `sourceCompatibility JavaVersion.VERSION_${android.java}`);
  out = out.replace(/targetCompatibility JavaVersion\.VERSION_\d+/, `targetCompatibility JavaVersion.VERSION_${android.java}`);
  if (android.appcompat) {
    out = out.replace(
      new RegExp(
        `(androidxAppCompatVersion = ${HAS_PROPERTY_RECEIVER}\\.hasProperty\\('androidxAppCompatVersion'\\) \\? rootProject\\.ext\\.androidxAppCompatVersion : )'[^']+'`,
      ),
      `$1'${android.appcompat}'`,
    );
  }
  out = out.replace(
    /implementation 'com\.squareup\.okhttp3:okhttp:[^']+'/,
    `implementation 'com.squareup.okhttp3:okhttp:${android.okhttp}'`,
  );
  out = out.replace(
    /classpath 'com\.android\.tools\.build:gradle:[^']+'/,
    `classpath 'com.android.tools.build:gradle:${android.agp}'`,
  );
  return out;
}

export function patchExampleVariablesGradle(src, android) {
  let out = src;
  out = out.replace(/minSdkVersion = \d+/, `minSdkVersion = ${android.minSdk}`);
  out = out.replace(/compileSdkVersion = \d+/, `compileSdkVersion = ${android.compileSdk}`);
  out = out.replace(/targetSdkVersion = \d+/, `targetSdkVersion = ${android.targetSdk}`);
  return out;
}

export function iosPlatformExpr(value) {
  const raw = String(value);
  if (raw.startsWith('.')) {
    return raw;
  }
  return `"${raw}"`;
}

export function patchPackageSwift(src, target) {
  let out = src;
  // Capacitor 9 replaced capacitor-swift-pm with the capacitor repository itself. LTS majors still
  // resolve Capacitor and Cordova from capacitor-swift-pm, so turn a Capacitor 9+ manifest back.
  out = out.replace(
    /\.package\(url: "https:\/\/github\.com\/ionic-team\/capacitor\.git",\s*(?:from|exact):\s*"[^"]+"\)/,
    `.package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "${target.swiftPm}")`,
  );
  out = out.replace(
    /^([ \t]*)\.product\(name: "Capacitor", package: "capacitor"\)/m,
    '$1.product(name: "Capacitor", package: "capacitor-swift-pm"),\n$1.product(name: "Cordova", package: "capacitor-swift-pm")',
  );
  out = out.replace(/platforms:\s*\[\.iOS\([^)]+\)\]/, `platforms: [.iOS(${iosPlatformExpr(target.iosPlatform)})]`);
  out = out.replace(
    /ionic-team\/capacitor-swift-pm\.git",\s*(?:from|exact):\s*"[^"]+"/,
    `ionic-team/capacitor-swift-pm.git", from: "${target.swiftPm}"`,
  );
  return out;
}

export function patchPodspec(src, target) {
  return src
    .replace(/s\.ios\.deployment_target = '[^']+'/, `s.ios.deployment_target = '${target.iosDeployment}'`)
    .replace(/s\.dependency 'Capacitor'(?:\s*,\s*'[^']*')?/, `s.dependency 'Capacitor', '~> ${target.major}.0'`);
}

export function patchPluginVersion(src, fromVersion, toVersion) {
  if (!toVersion) {
    return src;
  }
  const patterns = [
    /(\bprivate\s+let\s+pluginVersion:\s*String\s*=\s*")[^"]+(")/g,
    /(\bprivate\s+final\s+String\s+pluginVersion\s*=\s*")[^"]+(";)/g,
    /(\bstatic\s+final\s+String\s+PLUGIN_VERSION\s*=\s*")[^"]+(";)/g,
  ];
  let out = src;
  let matched = false;
  for (const pattern of patterns) {
    if (pattern.test(out)) {
      pattern.lastIndex = 0;
      out = out.replace(pattern, `$1${toVersion}$2`);
      matched = true;
    }
  }
  if (!matched && fromVersion && fromVersion !== toVersion) {
    return src.split(fromVersion).join(toVersion);
  }
  return out;
}

function writeJson(path, value) {
  writeFileSync(path, `${JSON.stringify(value, null, 2)}\n`);
}

function readText(path) {
  return readFileSync(path, 'utf8');
}

function writeText(path, value) {
  writeFileSync(path, value);
}

export function applyConstraints(repoRoot, target, currentLtsVersion = null) {
  const pkgPath = join(repoRoot, 'package.json');
  const pkg = JSON.parse(readText(pkgPath));
  const fromVersion = pkg.version;
  const toVersion = ltsVersionFromMain(fromVersion, target.major, currentLtsVersion);
  writeJson(pkgPath, rewritePackageJson(pkg, target, toVersion));

  const examplePkgPath = join(repoRoot, 'example-app/package.json');
  const pinExampleApp = target.pinExampleApp !== false;
  if (existsSync(examplePkgPath) && pinExampleApp) {
    writeJson(examplePkgPath, rewriteExamplePackageJson(JSON.parse(readText(examplePkgPath)), target));
  }

  const gradlePath = join(repoRoot, 'android/build.gradle');
  writeText(gradlePath, patchAndroidBuildGradle(readText(gradlePath), target.android));

  // The example app keeps main's SDK and AGP: its androidx dependencies need compileSdk 36 and AGP 8.9.1+,
  // and the LTS plugin library still builds inside it. Only pin it when a target sets exampleAndroid.
  if (target.exampleAndroid) {
    const exampleGradlePath = join(repoRoot, 'example-app/android/build.gradle');
    if (existsSync(exampleGradlePath)) {
      writeText(
        exampleGradlePath,
        readText(exampleGradlePath).replace(
          /classpath 'com\.android\.tools\.build:gradle:[^']+'/,
          `classpath 'com.android.tools.build:gradle:${target.exampleAndroid.agp}'`,
        ),
      );
    }

    const exampleVarsPath = join(repoRoot, 'example-app/android/variables.gradle');
    if (existsSync(exampleVarsPath)) {
      writeText(exampleVarsPath, patchExampleVariablesGradle(readText(exampleVarsPath), target.exampleAndroid));
    }
  }

  const swiftPath = join(repoRoot, 'Package.swift');
  writeText(swiftPath, patchPackageSwift(readText(swiftPath), target));

  const exampleSpmPath = join(repoRoot, 'example-app/ios/App/CapApp-SPM/Package.swift');
  if (existsSync(exampleSpmPath) && pinExampleApp) {
    writeText(exampleSpmPath, patchPackageSwift(readText(exampleSpmPath), target));
  }

  const podspecPath = join(repoRoot, 'CapgoCapacitorUpdater.podspec');
  writeText(podspecPath, patchPodspec(readText(podspecPath), target));

  for (const relative of NATIVE_PLUGIN_VERSION_FILES) {
    const nativePath = join(repoRoot, relative);
    if (existsSync(nativePath)) {
      writeText(nativePath, patchPluginVersion(readText(nativePath), fromVersion, toVersion));
    }
  }

  return { fromVersion, toVersion };
}

function selfTest() {
  const rewritten = rewritePackageJson(
    {
      version: '8.51.15',
      devDependencies: {
        '@capacitor/core': '^8.5.0',
        '@capacitor/docgen': '^0.3.0',
        typescript: '^5.9.2',
      },
      peerDependencies: { '@capacitor/core': '^8.0.0' },
    },
    { major: 7, capacitorRange: '^7.0.0', docgen: '^0.2.1' },
    '7.51.15',
  );
  assert.equal(rewritten.version, '7.51.15');
  assert.equal(rewritten.devDependencies['@capacitor/core'], '^7.0.0');
  assert.equal(rewritten.devDependencies['@capacitor/docgen'], '^0.2.1');
  assert.equal(rewritten.devDependencies.typescript, '^5.9.2');
  assert.equal(rewritten.peerDependencies['@capacitor/core'], '^7.0.0');
  assert.equal(ltsVersionFromMain('8.51.15', 5), '5.51.15');
  assert.equal(ltsVersionFromMain('8.54.3', 7, '7.54.2'), '7.54.3');
  // main moved to a new major: its minor reset, so continue after the current LTS version.
  assert.equal(ltsVersionFromMain('9.0.0', 8, '8.54.2'), '8.54.3');
  assert.equal(ltsVersionFromMain('9.0.1', 7, '7.54.3'), '7.54.4');
  assert.equal(ltsVersionFromMain('9.54.2', 8, '8.54.9'), '8.54.10');
  assert.equal(ltsVersionFromMain('9.55.0', 8, '8.54.10'), '8.55.0');
  // Branch still on another major (first backport onto a branch cut from main): mirror main.
  assert.equal(ltsVersionFromMain('9.0.0', 8, '9.0.0'), '8.0.0');
  assert.throws(() => ltsVersionFromMain('9.0.0-beta.1', 8, '8.54.2'));

  const gradle = patchAndroidBuildGradle(
    `
    compileSdk rootProject.hasProperty('compileSdkVersion') ? rootProject.ext.compileSdkVersion : 36
    minSdkVersion rootProject.hasProperty('minSdkVersion') ? rootProject.ext.minSdkVersion : 24
    targetSdkVersion rootProject.hasProperty('targetSdkVersion') ? rootProject.ext.targetSdkVersion : 36
    sourceCompatibility JavaVersion.VERSION_21
    targetCompatibility JavaVersion.VERSION_21
    classpath 'com.android.tools.build:gradle:8.13.0'
    implementation 'com.squareup.okhttp3:okhttp:5.4.0'
    `,
    { minSdk: 22, compileSdk: 34, targetSdk: 34, java: 17, okhttp: '4.12.0', agp: '8.7.2' },
  );
  assert.match(gradle, /: 34/);
  assert.match(gradle, /minSdkVersion[^\n]+: 22/);
  assert.match(gradle, /VERSION_17/);
  assert.match(gradle, /okhttp:4\.12\.0/);
  assert.match(gradle, /gradle:8\.7\.2/);

  const appcompatGradle = patchAndroidBuildGradle(
    `androidxAppCompatVersion = rootProject.hasProperty('androidxAppCompatVersion') ? rootProject.ext.androidxAppCompatVersion : '1.8.0'`,
    { appcompat: '1.7.1' },
  );
  assert.match(appcompatGradle, /: '1\.7\.1'$/);

  const legacyGradle = patchAndroidBuildGradle(
    `
    compileSdk project.hasProperty('compileSdkVersion') ? rootProject.ext.compileSdkVersion : 36
    minSdkVersion project.hasProperty('minSdkVersion') ? rootProject.ext.minSdkVersion : 24
    targetSdkVersion project.hasProperty('targetSdkVersion') ? rootProject.ext.targetSdkVersion : 36
    androidxAppCompatVersion = project.hasProperty('androidxAppCompatVersion') ? rootProject.ext.androidxAppCompatVersion : '1.8.0'
    `,
    { minSdk: 23, compileSdk: 35, targetSdk: 35, appcompat: '1.7.1' },
  );
  assert.match(legacyGradle, /compileSdk[^\n]+: 35/);
  assert.match(legacyGradle, /minSdkVersion[^\n]+: 23/);
  assert.match(legacyGradle, /targetSdkVersion[^\n]+: 35/);
  assert.match(legacyGradle, /: '1\.7\.1'$/m);

  const cap9Swift = patchPackageSwift(
    `platforms: [.iOS(.v16)],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0")
    ],
    targets: [
        .target(
            name: "CapacitorUpdaterPlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor")
            ],`,
    { iosPlatform: '15.0', swiftPm: '8.0.0' },
  );
  assert.match(cap9Swift, /\.iOS\("15\.0"\)/);
  assert.match(cap9Swift, /capacitor-swift-pm\.git", from: "8\.0\.0"\)/);
  assert.doesNotMatch(cap9Swift, /ionic-team\/capacitor\.git/);
  assert.match(
    cap9Swift,
    /\n {16}\.product\(name: "Capacitor", package: "capacitor-swift-pm"\),\n {16}\.product\(name: "Cordova", package: "capacitor-swift-pm"\)\n/,
  );

  const swift = patchPackageSwift(
    `platforms: [.iOS("15.0")],
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "8.0.0")`,
    { iosPlatform: '.v13', swiftPm: '6.0.0' },
  );
  assert.match(swift, /\.iOS\(\.v13\)/);
  assert.match(swift, /from: "6\.0\.0"/);

  const exampleSpm = patchPackageSwift(
    `platforms: [.iOS(.v15)],
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", exact: "8.5.0")`,
    { iosPlatform: '.v14', swiftPm: '7.0.0' },
  );
  assert.match(exampleSpm, /\.iOS\(\.v14\)/);
  assert.match(exampleSpm, /from: "7\.0\.0"/);

  const podspec = patchPodspec("s.ios.deployment_target = '15.0'", { iosDeployment: '14.0' });
  assert.equal(podspec, "s.ios.deployment_target = '14.0'");
  const cap9Podspec = "  s.ios.deployment_target = '16.0'\n  s.dependency 'Capacitor', '~> 9.0'\n";
  assert.equal(
    patchPodspec(cap9Podspec, { iosDeployment: '15.0', major: 8 }),
    "  s.ios.deployment_target = '15.0'\n  s.dependency 'Capacitor', '~> 8.0'\n",
  );
  assert.equal(
    patchPodspec("  s.dependency 'Capacitor'\n", { iosDeployment: '14.0', major: 7 }),
    "  s.dependency 'Capacitor', '~> 7.0'\n",
  );
  const podspecConfig = loadConfig();
  const realPodspec = patchPodspec(readText(join(REPO_ROOT, 'CapgoCapacitorUpdater.podspec')), podspecConfig.targets.v8);
  assert.match(realPodspec, /s\.dependency 'Capacitor', '~> 8\.0'/);
  assert.doesNotMatch(realPodspec, /~> 9/);
  // mainUntil is optional (removing it lets backports take all of main again); when set, it must be a full SHA.
  if (podspecConfig.mainUntil) {
    assert.match(podspecConfig.mainUntil, /^[0-9a-f]{40}$/, 'mainUntil must be a full commit SHA');
  }

  const swift134 = patchPackageSwift(
    `platforms: [.iOS("15.0")],
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "8.0.0")`,
    { iosPlatform: '13.4', swiftPm: '5.0.0' },
  );
  assert.match(swift134, /\.iOS\("13\.4"\)/);

  const examplePinned = rewriteExamplePackageJson(
    {
      dependencies: { '@capacitor/core': '^8.5.0', '@capacitor/ios': '^8.5.0' },
      devDependencies: { '@capacitor/cli': '^8.5.0', typescript: '^5.9.2' },
    },
    { capacitorRange: '^5.0.0', exampleCapacitorRange: '^8.0.0' },
  );
  assert.equal(examplePinned.dependencies['@capacitor/core'], '^8.0.0');
  assert.equal(examplePinned.devDependencies['@capacitor/cli'], '^8.0.0');
  assert.equal(examplePinned.devDependencies.typescript, '^5.9.2');

  const exampleRoot = join(tmpdir(), `lts-restore-example-${process.pid}`);
  const exampleVars = 'ext {\n    minSdkVersion = 24\n    compileSdkVersion = 36\n    targetSdkVersion = 36\n}\n';
  const exampleGradle = "classpath 'com.android.tools.build:gradle:8.13.0'\n";
  mkdirSync(join(exampleRoot, 'android'), { recursive: true });
  mkdirSync(join(exampleRoot, 'example-app/android'), { recursive: true });
  try {
    writeFileSync(join(exampleRoot, 'package.json'), JSON.stringify({ version: '8.52.1' }));
    writeFileSync(join(exampleRoot, 'android/build.gradle'), exampleGradle);
    writeFileSync(join(exampleRoot, 'Package.swift'), '');
    writeFileSync(join(exampleRoot, 'CapgoCapacitorUpdater.podspec'), '');
    writeFileSync(join(exampleRoot, 'example-app/android/build.gradle'), exampleGradle);
    writeFileSync(join(exampleRoot, 'example-app/android/variables.gradle'), exampleVars);
    applyConstraints(exampleRoot, loadConfig().targets.v5);
    assert.equal(readText(join(exampleRoot, 'example-app/android/variables.gradle')), exampleVars);
    assert.equal(readText(join(exampleRoot, 'example-app/android/build.gradle')), exampleGradle);
    assert.match(readText(join(exampleRoot, 'android/build.gradle')), /gradle:8\.7\.2/);
  } finally {
    rmSync(exampleRoot, { recursive: true, force: true });
  }

  const native = patchPluginVersion('private let pluginVersion: String = "8.51.15"', '8.51.15', '7.51.15');
  assert.equal(native, 'private let pluginVersion: String = "7.51.15"');
  assert.equal(
    patchPluginVersion('private let pluginVersion: String = "8.52.1"', '8.54.3', '7.54.4'),
    'private let pluginVersion: String = "7.54.4"',
  );
  assert.equal(
    patchPluginVersion(
      'private static final class VersionHolder {\n    private final String pluginVersion = "8.54.3";\n}\nstatic final String PLUGIN_VERSION = new VersionHolder().pluginVersion;',
      '8.54.3',
      '8.54.4',
    ),
    'private static final class VersionHolder {\n    private final String pluginVersion = "8.54.4";\n}\nstatic final String PLUGIN_VERSION = new VersionHolder().pluginVersion;',
  );
  assert.equal(
    patchPluginVersion(
      'static final String PLUGIN_VERSION = "8.52.1";\nprivate final String pluginVersion = PLUGIN_VERSION;',
      '8.54.4',
      '8.54.4',
    ),
    'static final String PLUGIN_VERSION = "8.54.4";\nprivate final String pluginVersion = PLUGIN_VERSION;',
  );

  const config = loadConfig();
  assert.ok(config.targets.v5 && config.targets.v6 && config.targets.v7 && config.targets.v8);
  assert.equal(config.targets.v8.capacitorRange, '^8.0.0');
  assert.equal(config.targets.v6.android.minSdk, 23);
  assert.equal(config.targets.v8.sourceBranch, 'main');
  assert.equal(config.targets.v7.sourceBranch, 'v8');
  assert.equal(config.targets.v6.sourceBranch, 'v8');
  assert.equal(config.targets.v5.sourceBranch, 'v8');
  assert.ok(config.v9Backport, 'v9Backport config must be defined');
  assert.match(config.v9Backport.startAfter, /^[0-9a-f]{40}$/, 'v9Backport.startAfter must be a full commit SHA');
  assert.ok(config.v9Backport.codexTimeoutMs <= 600000, 'codexTimeoutMs must respect 10m timeout cap');

  const stashDir = join(tmpdir(), `lts-restore-stash-${process.pid}`);
  mkdirSync(stashDir, { recursive: true });
  try {
    copyFileSync(resolveConfigPath(), join(stashDir, 'lts-backport.json'));
    assert.equal(resolveConfigPath(stashDir), join(stashDir, 'lts-backport.json'));
    assert.ok(loadConfig(resolveConfigPath(stashDir)).targets.v7);
  } finally {
    rmSync(stashDir, { recursive: true, force: true });
  }

  console.log('restore-lts-constraints self-test passed');
}

function parseArgs(argv) {
  const args = { target: null, selfTest: false, repoRoot: REPO_ROOT, config: null, currentVersion: null };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--self-test') {
      args.selfTest = true;
    } else if (arg === '--target') {
      args.target = argv[i + 1];
      i += 1;
    } else if (arg === '--repo-root') {
      args.repoRoot = argv[i + 1];
      i += 1;
    } else if (arg === '--current-version') {
      args.currentVersion = argv[i + 1];
      i += 1;
    } else if (arg === '--config') {
      args.config = argv[i + 1];
      i += 1;
    }
  }
  return args;
}

function isEntrypoint(metaUrl, argv1) {
  if (!argv1) {
    return false;
  }
  let candidateUrl;
  try {
    candidateUrl = pathToFileURL(realpathSync(resolve(argv1))).href;
  } catch {
    candidateUrl = pathToFileURL(resolve(argv1)).href;
  }
  return process.platform === 'win32'
    ? metaUrl.toLowerCase() === candidateUrl.toLowerCase()
    : metaUrl === candidateUrl;
}

const isDirectRun = isEntrypoint(import.meta.url, process.argv[1]);
if (isDirectRun) {
  const args = parseArgs(process.argv.slice(2));
  if (args.selfTest) {
    selfTest();
    process.exit(0);
  }
  if (!args.target) {
    console.error('Usage: restore-lts-constraints.mjs --target v5|v6|v7|v8 [--current-version x.y.z]');
    process.exit(1);
  }
  const config = loadConfig(args.config || resolveConfigPath());
  const target = config.targets[args.target];
  if (!target) {
    console.error(`Unknown target "${args.target}". Valid: ${Object.keys(config.targets).join(', ')}`);
    process.exit(1);
  }
  const result = applyConstraints(args.repoRoot, target, args.currentVersion);
  console.log(`Restored ${args.target} constraints: ${result.fromVersion} -> ${result.toVersion}`);
}
