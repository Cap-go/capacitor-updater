#!/usr/bin/env node
/**
 * Verifies whether optional internal/dev-only iOS feature symbols are absent or
 * present in the compiled CapacitorUpdaterPlugin object files inside DerivedData.
 *
 * Usage:
 *   node scripts/check-ios-binary-features.mjs <derived-data-dir> <absent|present>
 */

import assert from 'node:assert/strict';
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

function pluginHandler(name, absentNeedle = name) {
  return {
    label: absentNeedle,
    absentNeedle,
    presentPattern: new RegExp(String.raw`\s[Tt]\s+[^\n]*${name.length}${name}yy`),
    surface: 'defined',
  };
}

function definedSymbol(name) {
  return { label: name, absentNeedle: name, presentNeedle: name, surface: 'defined' };
}

function importedSymbol(name) {
  return {
    label: name,
    absentNeedle: name,
    presentPattern: new RegExp(String.raw`(?:^|\s)_?${name}(?:$|\s)`),
    surface: 'undefined',
  };
}

function importedCall(name) {
  return { label: name, absentNeedle: name, presentNeedle: name, surface: 'importCall' };
}

// Stripped builds retain warning-only bridge methods for existing OTA bundles.
const REQUIRED_SETTERS = [pluginHandler('setShakeMenu'), pluginHandler('setShakeChannelSelector')];

const OPTIONAL_FEATURE_GROUPS = {
  shakeMenu: [
    definedSymbol('ThreeFingerPinchGestureRecognizer'),
    definedSymbol('handleShakeMenuPinch'),
    definedSymbol('syncShakeMenuGestureRecognizer'),
    definedSymbol('motionEnded'),
  ],
  preview: [
    pluginHandler('startPreviewSession'),
    definedSymbol('handleOpenURLForPreviewSession'),
    pluginHandler('listPreviews'),
    pluginHandler('checkPreviewUpdate'),
    pluginHandler('setPreview', 'setPreview:'),
    pluginHandler('deletePreview', 'deletePreview:'),
    pluginHandler('updatePreview', 'updatePreview:'),
  ],
  allowModifyUrl: [
    pluginHandler('setUpdateUrl', 'setUpdateUrl:'),
    pluginHandler('setStatsUrl', 'setStatsUrl:'),
    pluginHandler('setChannelUrl', 'setChannelUrl:'),
  ],
  allowModifyAppId: [pluginHandler('setAppId', 'setAppId:')],
  autoSplashscreen: [definedSymbol('capgo_callAsyncJavaScriptInPage'), importedCall('callAsyncJavaScript')],
  encryption: [
    importedSymbol('CCCrypt'),
    importedSymbol('CCCryptorCreate'),
    definedSymbol('CapgoRawRsa'),
    definedSymbol('RSAPublicKey'),
    definedSymbol('AES128Key'),
    importedSymbol('SecKeyCreateEncryptedData'),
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

function matchesPresentSpec(spec, surfaces) {
  const surfaceText = surfaces[spec.surface];
  if (spec.presentPattern) {
    return spec.presentPattern.test(surfaceText);
  }
  return surfaceText.includes(spec.presentNeedle);
}

export function evaluateBinaryFeatureSurfaces({
  definedSymbols,
  undefinedSymbols,
  stringsDump,
  dataSelrefs,
  dataConstSelrefs,
  expectedMode,
  strippedFlags,
  objectCount = 0,
}) {
  const symbolsOnly = `${definedSymbols}\n${undefinedSymbols}`;
  const combined = `${symbolsOnly}\n${stringsDump}`;
  const callCheckSurface = `${symbolsOnly}\n${dataSelrefs}\n${dataConstSelrefs}`;
  const importCallSurface = `${undefinedSymbols}\n${dataSelrefs}\n${dataConstSelrefs}`;
  const presentSurfaces = {
    defined: definedSymbols,
    undefined: undefinedSymbols,
    importCall: importCallSurface,
  };

  const alwaysForbiddenFound = [
    ...ALWAYS_FORBIDDEN_SYMBOLS.filter((needle) => matchesNeedle(combined, needle)),
    ...ALWAYS_FORBIDDEN_CALL_SELECTORS.filter((needle) => matchesNeedle(callCheckSurface, needle)),
  ];
  if (alwaysForbiddenFound.length > 0) {
    return {
      ok: false,
      forbiddenFound: alwaysForbiddenFound,
      errorMessage: `[check-ios-binary-features] FAIL: forbidden App Store 2.5.2 symbols present in iOS build: ${alwaysForbiddenFound.join(', ')}`,
    };
  }

  const missingSetters = REQUIRED_SETTERS.filter((spec) => !matchesPresentSpec(spec, presentSurfaces));
  if (missingSetters.length > 0) {
    const missing = missingSetters.map((spec) => spec.label);
    return {
      ok: false,
      missing,
      errorMessage: `[check-ios-binary-features] FAIL: missing gesture setters: ${missing.join(', ')}`,
    };
  }

  if (expectedMode === 'absent') {
    const expectedAbsent = Object.entries(OPTIONAL_FEATURE_GROUPS)
      .filter(([key]) => !strippedFlags[key])
      .flatMap(([, specs]) => specs);
    const expectedPresent = Object.entries(OPTIONAL_FEATURE_GROUPS)
      .filter(([key]) => strippedFlags[key])
      .flatMap(([, specs]) => specs);
    const unexpectedFound = expectedAbsent
      .filter((spec) => matchesNeedle(combined, spec.absentNeedle))
      .map((spec) => spec.label);
    const missingRetained = expectedPresent
      .filter((spec) => !matchesPresentSpec(spec, presentSurfaces))
      .map((spec) => spec.label);
    if (unexpectedFound.length > 0) {
      return {
        ok: false,
        unexpectedFound,
        errorMessage: `[check-ios-binary-features] FAIL: expected optional symbols to be absent from stripped iOS build, found: ${unexpectedFound.join(', ')}`,
      };
    }
    if (missingRetained.length > 0) {
      return {
        ok: false,
        missingRetained,
        errorMessage: `[check-ios-binary-features] FAIL: expected hook-exempt optional symbols to remain present on this major, missing: ${missingRetained.join(', ')}`,
      };
    }
    const retainedSummary =
      expectedPresent.length > 0 ? ` and ${expectedPresent.length} hook-exempt optional symbols are retained` : '';
    return {
      ok: true,
      okMessage: `[check-ios-binary-features] OK: verified ${ALWAYS_FORBIDDEN_SYMBOLS.length + ALWAYS_FORBIDDEN_CALL_SELECTORS.length} forbidden and ${expectedAbsent.length} optional symbols are absent${retainedSummary} across ${objectCount} object files.`,
    };
  }

  const missing = OPTIONAL_FEATURE_SYMBOLS.filter((spec) => !matchesPresentSpec(spec, presentSurfaces)).map(
    (spec) => spec.label,
  );
  if (missing.length > 0) {
    return {
      ok: false,
      missing,
      errorMessage: `[check-ios-binary-features] FAIL: expected optional symbols to be present when enabled, missing: ${missing.join(', ')}`,
    };
  }
  return {
    ok: true,
    okMessage: `[check-ios-binary-features] OK: verified ${ALWAYS_FORBIDDEN_SYMBOLS.length + ALWAYS_FORBIDDEN_CALL_SELECTORS.length} forbidden symbols are absent and all ${OPTIONAL_FEATURE_SYMBOLS.length} optional symbols are present across ${objectCount} object files.`,
  };
}

function runSelfTest() {
  const fullDefined = [
    '0000 T _$s22CapacitorUpdaterPluginAAC29syncShakeMenuGestureRecognizeryyF',
    '0000 T _$s22CapacitorUpdaterPluginAAC11motionEndedyyF',
    '0001 t _$s22CapacitorUpdaterPlugin33ThreeFingerPinchGestureRecognizerC',
    '0002 T _$s22CapacitorUpdaterPluginAAC20handleShakeMenuPinch',
    '0003 T _$s22CapacitorUpdaterPluginAAC12setShakeMenuyySo13CAPPluginCallCF',
    '0004 T _$s22CapacitorUpdaterPluginAAC23setShakeChannelSelectoryySo13CAPPluginCallCF',
    '0005 T _$s22CapacitorUpdaterPluginAAC19startPreviewSessionyySo13CAPPluginCallCF',
    '0006 T _$s22CapacitorUpdaterPluginAAC30handleOpenURLForPreviewSession',
    '0007 T _$s22CapacitorUpdaterPluginAAC12listPreviewsyySo13CAPPluginCallCF',
    '0008 T _$s22CapacitorUpdaterPluginAAC18checkPreviewUpdateyySo13CAPPluginCallCF',
    '0009 T _$s22CapacitorUpdaterPluginAAC10setPreviewyySo13CAPPluginCallCF',
    '0010 T _$s22CapacitorUpdaterPluginAAC13deletePreviewyySo13CAPPluginCallCF',
    '0011 T _$s22CapacitorUpdaterPluginAAC13updatePreviewyySo13CAPPluginCallCF',
    '0012 T _$s22CapacitorUpdaterPluginAAC12setUpdateUrlyySo13CAPPluginCallCF',
    '0013 T _$s22CapacitorUpdaterPluginAAC11setStatsUrlyySo13CAPPluginCallCF',
    '0014 T _$s22CapacitorUpdaterPluginAAC13setChannelUrlyySo13CAPPluginCallCF',
    '0015 T _$s22CapacitorUpdaterPluginAAC8setAppIdyySo13CAPPluginCallCF',
    '0016 T _$sSo9WKWebViewC22CapacitorUpdaterPluginE31capgo_callAsyncJavaScriptInPage',
    '0017 T _$s22CapacitorUpdaterPlugin11CapgoRawRsaO',
    '0018 t _$s22CapacitorUpdaterPlugin12RSAPublicKeyV',
    '0019 t _$s22CapacitorUpdaterPlugin12CryptoCipherV9AES128Key',
  ].join('\n');
  const fullUndefined = [
    '_CCCrypt',
    '_CCCryptorCreate',
    '_SecKeyCreateEncryptedData',
    '_objc_msgSend$callAsyncJavaScript:arguments:inFrame:inContentWorld:completionHandler:',
  ].join('\n');
  const allOff = {
    shakeMenu: false,
    preview: false,
    allowModifyUrl: false,
    allowModifyAppId: false,
    autoSplashscreen: false,
    encryption: false,
  };

  assert.equal(
    evaluateBinaryFeatureSurfaces({
      definedSymbols: fullDefined,
      undefinedSymbols: fullUndefined,
      stringsDump: '',
      dataSelrefs: '',
      dataConstSelrefs: '',
      expectedMode: 'present',
      strippedFlags: allOff,
      objectCount: 1,
    }).ok,
    true,
    'present mode must pass when handlers are defined and imported APIs are undefined symbols',
  );

  const missingShakeHandler = evaluateBinaryFeatureSurfaces({
    definedSymbols: fullDefined
      .split('\n')
      .filter((line) => !line.includes('12setShakeMenuyy'))
      .join('\n'),
    undefinedSymbols: fullUndefined,
    stringsDump: 'setShakeMenu',
    dataSelrefs: '',
    dataConstSelrefs: '',
    expectedMode: 'present',
    strippedFlags: allOff,
    objectCount: 1,
  });
  assert.equal(missingShakeHandler.ok, false, 'registration string alone must not satisfy setShakeMenu');
  assert.deepEqual(missingShakeHandler.missing, ['setShakeMenu']);

  const missingCcCryptImport = evaluateBinaryFeatureSurfaces({
    definedSymbols: fullDefined,
    undefinedSymbols: fullUndefined.replace('_CCCrypt\n', ''),
    stringsDump: 'CCCrypt',
    dataSelrefs: '',
    dataConstSelrefs: '',
    expectedMode: 'present',
    strippedFlags: allOff,
    objectCount: 1,
  });
  assert.equal(missingCcCryptImport.ok, false, 'string literal alone must not satisfy imported CCCrypt');
  assert.deepEqual(missingCcCryptImport.missing, ['CCCrypt']);

  const stripped = {
    definedSymbols: fullDefined.split('\n').filter((line) => line.includes('setShake')).join('\n'),
    undefinedSymbols: '',
    stringsDump: 'setShakeMenu setShakeChannelSelector',
    dataSelrefs: '',
    dataConstSelrefs: '',
    expectedMode: 'absent',
    strippedFlags: allOff,
    objectCount: 1,
  };
  assert.equal(evaluateBinaryFeatureSurfaces(stripped).ok, true);
  assert.deepEqual(evaluateBinaryFeatureSurfaces({ ...stripped, definedSymbols: '' }).missing, [
    'setShakeMenu',
    'setShakeChannelSelector',
  ]);
  const absentLeak = evaluateBinaryFeatureSurfaces({ ...stripped, stringsDump: 'handleShakeMenuPinch' });
  assert.equal(absentLeak.ok, false, 'absent mode must still fail if optional symbol leaks into strings');
  assert.deepEqual(absentLeak.unexpectedFound, ['handleShakeMenuPinch']);

  console.log('[check-ios-binary-features] Self-test passed.');
}

function main() {
  if (process.argv.includes('--self-test')) {
    runSelfTest();
    return;
  }

  const [derivedDataDir, expectedMode] = process.argv.slice(2);
  if (!derivedDataDir || (expectedMode !== 'absent' && expectedMode !== 'present')) {
    console.error('Usage: node scripts/check-ios-binary-features.mjs <derived-data-dir> <absent|present>');
    console.error('       node scripts/check-ios-binary-features.mjs --self-test');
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
  const dataSelrefs = execFileSync(OTOOL_BIN, ['-v', '-s', '__DATA', '__objc_selrefs', ...objects], {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  const dataConstSelrefs = execFileSync(OTOOL_BIN, ['-v', '-s', '__DATA_CONST', '__objc_selrefs', ...objects], {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  const strippedFlags = readFeatureFlags(
    JSON.stringify({ plugins: { CapacitorUpdater: { stripShakeMenu: true } } }),
    readPluginMajor(ROOT),
  );
  const result = evaluateBinaryFeatureSurfaces({
    definedSymbols,
    undefinedSymbols,
    stringsDump,
    dataSelrefs,
    dataConstSelrefs,
    expectedMode,
    strippedFlags,
    objectCount: objects.length,
  });
  if (!result.ok) {
    console.error(result.errorMessage);
    process.exit(1);
  }
  console.log(result.okMessage);
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url))) {
  main();
}
