#!/usr/bin/env node
/**
 * Verifies whether optional internal/dev-only iOS feature symbols are absent or
 * present in the compiled CapacitorUpdaterPlugin object files inside DerivedData.
 *
 * Usage:
 *   node scripts/check-ios-binary-features.mjs <derived-data-dir> <absent|present>
 */

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

import { readFeatureFlags, readPluginMajor } from './configure-dependencies.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

const ALWAYS_FORBIDDEN_SYMBOLS = [
  'dlopen',
  'dlsym',
  'NSSelectorFromString',
  'NSClassFromString',
  'method_exchangeImplementations',
  'objc_allocateClassPair',
  'object_setClass',
  'swift_reflectionMirror',
  'WKUserScript',
  'addUserScript',
  'evaluateJavaScript',
];

// Swift emits NSObjectProtocol's performSelector* method names into __objc_methname
// (with imp 0x0) for classes conforming to URLSessionTaskDelegate, etc. Check actual
// symbol tables, selector refs, and disassembly instead of raw strings for these.
const ALWAYS_FORBIDDEN_CALL_SELECTORS = ['performSelector'];

const OPTIONAL_FEATURE_GROUPS = {
  shakeMenu: [
    'ThreeFingerPinchGestureRecognizer',
    'handleShakeMenuPinch',
    'setShakeMenu',
    'setShakeChannelSelector',
  ],
  preview: [
    'startPreviewSession',
    'handleOpenURLForPreviewSession',
    'listPreviews',
    'checkPreviewUpdate',
    'setPreview:',
    'deletePreview:',
    'updatePreview:',
  ],
  allowModifyUrl: ['setUpdateUrl:', 'setStatsUrl:', 'setChannelUrl:'],
  allowModifyAppId: ['setAppId:'],
  autoSplashscreen: ['capgo_callAsyncJavaScriptInPage', 'callAsyncJavaScript'],
  encryption: [
    'CCCrypt',
    'CCCryptorCreate',
    'CapgoRawRsa',
    'RSAPublicKey',
    'AES128Key',
    'SecKeyCreateEncryptedData',
  ],
};

const OPTIONAL_FEATURE_SYMBOLS = Object.values(OPTIONAL_FEATURE_GROUPS).flat();

const NM_BIN = '/usr/bin/nm';
const OTOOL_BIN = '/usr/bin/otool';
const STRINGS_BIN = '/usr/bin/strings';

function readDirSafe(dirPath) {
  try {
    return fs.readdirSync(dirPath, { withFileTypes: true });
  } catch {
    return [];
  }
}

function isLinkedProduct(entry, fullPath) {
  return entry.isFile() && entry.name === 'CapacitorUpdaterPlugin.o' && fullPath.includes('/Build/Products/');
}

function isIntermediatePluginObject(entry, fullPath) {
  return (
    entry.isFile() &&
    entry.name.endsWith('.o') &&
    /CapacitorUpdaterPlugin[^/]*\.build\//.test(fullPath) &&
    !fullPath.includes('CapacitorUpdaterPluginTests')
  );
}

function findPluginObjects(rootDir) {
  const linkedProducts = [];
  const intermediates = [];
  const stack = [rootDir];

  while (stack.length > 0) {
    const current = stack.pop();
    for (const entry of readDirSafe(current)) {
      const fullPath = path.join(current, entry.name);
      if (entry.isDirectory()) {
        if (!entry.name.includes('CapacitorUpdaterPluginTests')) {
          stack.push(fullPath);
        }
      } else if (isLinkedProduct(entry, fullPath)) {
        linkedProducts.push(fullPath);
      } else if (isIntermediatePluginObject(entry, fullPath)) {
        intermediates.push(fullPath);
      }
    }
  }

  const results = linkedProducts.length > 0 ? linkedProducts : intermediates;
  return results.sort((a, b) => a.localeCompare(b));
}

function matchesNeedle(text, needle) {
  if (!needle.endsWith(':')) {
    return text.includes(needle);
  }
  const escaped = needle.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`);
  return new RegExp(`(?<![A-Za-z0-9_])${escaped}`).test(text);
}

function main() {
  const [derivedDataDir, expectedMode] = process.argv.slice(2);
  if (!derivedDataDir || (expectedMode !== 'absent' && expectedMode !== 'present')) {
    console.error('Usage: node scripts/check-ios-binary-features.mjs <derived-data-dir> <absent|present>');
    process.exit(1);
  }

  const objects = findPluginObjects(derivedDataDir);
  if (objects.length === 0) {
    console.error(`[check-ios-binary-features] No CapacitorUpdaterPlugin object files found under ${derivedDataDir}`);
    process.exit(1);
  }

  const definedSymbols = execFileSync(NM_BIN, ['-U', ...objects], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const undefinedSymbols = execFileSync(NM_BIN, ['-u', ...objects], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const stringsDump = execFileSync(STRINGS_BIN, ['-', ...objects], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const symbolsOnly = `${definedSymbols}\n${undefinedSymbols}`;
  const combined = `${symbolsOnly}\n${stringsDump}`;

  const dataSelrefs = execFileSync(OTOOL_BIN, ['-v', '-s', '__DATA', '__objc_selrefs', ...objects], {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  const dataConstSelrefs = execFileSync(OTOOL_BIN, ['-v', '-s', '__DATA_CONST', '__objc_selrefs', ...objects], {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  const callCheckSurface = `${symbolsOnly}\n${dataSelrefs}\n${dataConstSelrefs}`;

  const alwaysForbiddenFound = [
    ...ALWAYS_FORBIDDEN_SYMBOLS.filter((needle) => matchesNeedle(combined, needle)),
    ...ALWAYS_FORBIDDEN_CALL_SELECTORS.filter((needle) => matchesNeedle(callCheckSurface, needle)),
  ];
  if (alwaysForbiddenFound.length > 0) {
    console.error(
      `[check-ios-binary-features] FAIL: forbidden App Store 2.5.2 symbols present in iOS build: ${alwaysForbiddenFound.join(', ')}`,
    );
    process.exit(1);
  }

  if (expectedMode === 'absent') {
    const strippedFlags = readFeatureFlags(
      JSON.stringify({ plugins: { CapacitorUpdater: { stripShakeMenu: true } } }),
      readPluginMajor(ROOT),
    );
    const expectedAbsent = Object.entries(OPTIONAL_FEATURE_GROUPS)
      .filter(([key]) => !strippedFlags[key])
      .flatMap(([, syms]) => syms);
    const expectedPresent = Object.entries(OPTIONAL_FEATURE_GROUPS)
      .filter(([key]) => strippedFlags[key])
      .flatMap(([, syms]) => syms);
    const unexpectedFound = expectedAbsent.filter((needle) => matchesNeedle(combined, needle));
    const missingRetained = expectedPresent.filter((needle) => !matchesNeedle(combined, needle));
    if (unexpectedFound.length > 0) {
      console.error(
        `[check-ios-binary-features] FAIL: expected optional symbols to be absent from stripped iOS build, found: ${unexpectedFound.join(', ')}`,
      );
      process.exit(1);
    }
    if (missingRetained.length > 0) {
      console.error(
        `[check-ios-binary-features] FAIL: expected hook-exempt optional symbols to remain present on this major, missing: ${missingRetained.join(', ')}`,
      );
      process.exit(1);
    }
    const retainedSummary =
      expectedPresent.length > 0 ? ` and ${expectedPresent.length} hook-exempt optional symbols are retained` : '';
    console.log(
      `[check-ios-binary-features] OK: verified ${ALWAYS_FORBIDDEN_SYMBOLS.length + ALWAYS_FORBIDDEN_CALL_SELECTORS.length} forbidden and ${expectedAbsent.length} optional symbols are absent${retainedSummary} across ${objects.length} object files.`,
    );
    return;
  }

  const missing = OPTIONAL_FEATURE_SYMBOLS.filter((needle) => !matchesNeedle(combined, needle));

  if (missing.length > 0) {
    console.error(
      `[check-ios-binary-features] FAIL: expected optional symbols to be present when enabled, missing: ${missing.join(', ')}`,
    );
    process.exit(1);
  }
  console.log(
    `[check-ios-binary-features] OK: verified ${ALWAYS_FORBIDDEN_SYMBOLS.length + ALWAYS_FORBIDDEN_CALL_SELECTORS.length} forbidden symbols are absent and all ${OPTIONAL_FEATURE_SYMBOLS.length} optional symbols are present across ${objects.length} object files.`,
  );
}

main();
