// Splits the iOS E2E app builds so the macOS runner only compiles.
//
//   bun scripts/e2e/ios-stage.mjs stage <app-scenario...>   (any OS, needs bun) -> .e2e-ios-stage/
//     Runs the normal scenario prep (web build + `cap sync ios`, which only writes files for an SPM
//     project) and archives what each app needs: its synced web assets, capacitor.config.json,
//     CapApp-SPM manifest and the plugin manifest with its compile-time flags. The native package
//     sources every app shares go into one more archive.
//
//   node scripts/e2e/ios-stage.mjs build <app-scenario...>   (macOS) -> .e2e-ios-apps/<app>/App.app
//     Extracts the shared sources once, then each app's files, and runs xcodebuild. No Bun, no
//     dependency install: restoring node_modules on a macOS runner took minutes.
import { execFileSync } from 'node:child_process';
import { existsSync, lstatSync, mkdirSync, readFileSync, realpathSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const exampleAppDir = path.join(repoRoot, 'example-app');
const spmManifest = path.join(exampleAppDir, 'ios/App/CapApp-SPM/Package.swift');
const derivedData = path.join(repoRoot, '.e2e-ios-derived');
const stageDir = path.join(repoRoot, '.e2e-ios-stage');
const outDir = path.join(repoRoot, '.e2e-ios-apps');

function run(command, args, cwd = repoRoot) {
  execFileSync(command, args, { cwd, stdio: 'inherit' });
}

function rel(absolutePath) {
  return path.relative(repoRoot, absolutePath);
}

// Local package paths from the generated CapApp-SPM manifest, plus the real directory behind each
// symlink, so the archive restores the same layout the manifest points at.
function nativePackagePaths() {
  const manifest = readFileSync(spmManifest, 'utf8');
  const paths = new Set();
  for (const [, relative] of manifest.matchAll(/path:\s*"([^"]+)"/g)) {
    const absolute = path.resolve(path.dirname(spmManifest), relative);
    paths.add(rel(absolute));
    if (lstatSync(absolute).isSymbolicLink()) {
      paths.add(rel(realpathSync(absolute)));
    }
  }
  return [...paths];
}

function pluginManifest() {
  const pluginPath = nativePackagePaths()
    .map((entry) => path.join(repoRoot, entry))
    .find((entry) => existsSync(path.join(entry, 'package.json')) && readFileSync(path.join(entry, 'package.json'), 'utf8').includes('"@capgo/capacitor-updater"'));
  if (!pluginPath) {
    throw new Error('The CapApp-SPM manifest does not reference @capgo/capacitor-updater');
  }
  return rel(path.join(pluginPath, 'Package.swift'));
}

function appFiles() {
  const files = [
    'example-app/ios/App/App/public',
    'example-app/ios/App/App/capacitor.config.json',
    'example-app/ios/App/CapApp-SPM/Package.swift',
    pluginManifest(),
  ];
  if (existsSync(path.join(exampleAppDir, 'ios/App/App/config.xml'))) {
    files.push('example-app/ios/App/App/config.xml');
  }
  return files;
}

function stage(apps) {
  mkdirSync(stageDir, { recursive: true });
  for (const app of apps) {
    run('bun', [path.join(repoRoot, 'scripts/maestro/prepare-ios-scenario.mjs'), app]);
    run('tar', ['-cf', path.join(stageDir, `${app}.tar`), '-C', repoRoot, ...appFiles()]);
  }
  run('tar', ['-cf', path.join(stageDir, 'native-packages.tar'), '-C', repoRoot, ...nativePackagePaths()]);
}

function build(apps) {
  run('tar', ['-xf', path.join(stageDir, 'native-packages.tar'), '-C', repoRoot]);
  mkdirSync(outDir, { recursive: true });
  for (const app of apps) {
    const started = Date.now();
    rmSync(path.join(exampleAppDir, 'ios/App/App/public'), { recursive: true, force: true });
    run('tar', ['-xf', path.join(stageDir, `${app}.tar`), '-C', repoRoot]);
    run(
      'xcodebuild',
      [
        '-quiet',
        '-project',
        'ios/App/App.xcodeproj',
        '-scheme',
        'App',
        '-configuration',
        'Debug',
        '-destination',
        'generic/platform=iOS Simulator',
        '-derivedDataPath',
        derivedData,
        'COMPILER_INDEX_STORE_ENABLE=NO',
        // The generic destination builds every simulator architecture; only the host's is ever run.
        `ARCHS=${os.arch() === 'arm64' ? 'arm64' : 'x86_64'}`,
        'ONLY_ACTIVE_ARCH=YES',
        // Content-addressed compile cache (Xcode 26), kept in the DerivedData folder CI restores.
        'COMPILATION_CACHE_ENABLE_CACHING=YES',
        'DEBUG_INFORMATION_FORMAT=dwarf',
        'build',
      ],
      exampleAppDir,
    );
    const target = path.join(outDir, app, 'App.app');
    rmSync(target, { recursive: true, force: true });
    mkdirSync(path.dirname(target), { recursive: true });
    run('ditto', [path.join(derivedData, 'Build/Products/Debug-iphonesimulator/App.app'), target]);
    console.log(`[e2e] built ios app ${app} in ${((Date.now() - started) / 1000).toFixed(1)}s`);
  }
}

const [command, ...apps] = process.argv.slice(2);
if (apps.some((app) => !/^[a-z0-9-]+$/.test(app))) {
  console.error('App scenario ids are lowercase letters, digits and dashes.');
  process.exit(2);
}
if (command === 'stage' && apps.length > 0) {
  stage(apps);
} else if (command === 'build' && apps.length > 0) {
  build(apps);
} else {
  console.error('Usage: ios-stage.mjs <stage|build> <app-scenario...>');
  process.exit(2);
}
