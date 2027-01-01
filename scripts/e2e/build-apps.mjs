#!/usr/bin/env bun
// Builds the example app once per app scenario for the driverless E2E runner.
//
//   bun scripts/e2e/build-apps.mjs android <out-dir> <app-scenario...>  -> <out-dir>/<app>.apk
//   bun scripts/e2e/build-apps.mjs ios <out-dir> <app-scenario...>      -> <out-dir>/<app>/App.app
//
// Scenarios differ in web assets and capacitor.config.json (and, on iOS, compile-time feature
// flags), so each one is a separate incremental build of the same native project.
import os from 'node:os';
import { cp, mkdir, rm } from 'node:fs/promises';
import path from 'node:path';
import process from 'node:process';
import { runCommand } from '../maestro/command.mjs';
import { exampleApkPath, exampleAppDir, repoRoot } from '../maestro/scenarios.mjs';

const [platform, outDirArg, ...apps] = process.argv.slice(2);
if (!['android', 'ios'].includes(platform) || !outDirArg || apps.length === 0) {
  throw new Error('Usage: bun scripts/e2e/build-apps.mjs <android|ios> <out-dir> <app-scenario...>');
}

const outDir = path.resolve(outDirArg);
const derivedData = process.env.CAPGO_E2E_IOS_DERIVED_DATA ?? path.join(repoRoot, '.e2e-ios-derived');
await mkdir(outDir, { recursive: true });

for (const app of apps) {
  const started = Date.now();
  await runCommand('bun', [path.join(repoRoot, `scripts/maestro/prepare-${platform}-scenario.mjs`), app], {
    cwd: repoRoot,
  });
  if (platform === 'android') {
    await cp(exampleApkPath, path.join(outDir, `${app}.apk`));
  } else {
    await runCommand(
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
      { cwd: exampleAppDir },
    );
    const target = path.join(outDir, app, 'App.app');
    await rm(target, { recursive: true, force: true });
    await mkdir(path.dirname(target), { recursive: true });
    await runCommand('ditto', [path.join(derivedData, 'Build/Products/Debug-iphonesimulator/App.app'), target]);
  }
  console.log(`[e2e] built ${platform} app ${app} in ${((Date.now() - started) / 1000).toFixed(1)}s`);
}
