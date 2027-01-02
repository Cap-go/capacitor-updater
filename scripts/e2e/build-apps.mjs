#!/usr/bin/env bun
// Builds the example app once per app scenario for the driverless E2E runner.
//
//   bun scripts/e2e/build-apps.mjs android <out-dir> <app-scenario...>  -> <out-dir>/<app>.apk
//
// iOS apps are staged on Linux and compiled on macOS by scripts/e2e/ios-stage.mjs.
//
// Scenarios differ in web assets and capacitor.config.json, so each one is a separate incremental
// build of the same native project.
import { cp, mkdir } from 'node:fs/promises';
import path from 'node:path';
import process from 'node:process';
import { runCommand } from '../maestro/command.mjs';
import { exampleApkPath, repoRoot } from '../maestro/scenarios.mjs';

const [platform, outDirArg, ...apps] = process.argv.slice(2);
if (platform !== 'android' || !outDirArg || apps.length === 0) {
  throw new Error('Usage: bun scripts/e2e/build-apps.mjs android <out-dir> <app-scenario...>');
}

const outDir = path.resolve(outDirArg);
await mkdir(outDir, { recursive: true });

for (const app of apps) {
  const started = Date.now();
  await runCommand('bun', [path.join(repoRoot, 'scripts/maestro/prepare-android-scenario.mjs'), app], {
    cwd: repoRoot,
  });
  await cp(exampleApkPath, path.join(outDir, `${app}.apk`));
  console.log(`[e2e] built android app ${app} in ${((Date.now() - started) / 1000).toFixed(1)}s`);
}
