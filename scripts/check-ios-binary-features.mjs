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

const FORBIDDEN_SYMBOLS = [
  'ThreeFingerPinchGestureRecognizer',
  'handleShakeMenuPinch',
  'startPreviewSession',
  'handleOpenURLForPreviewSession',
  'setShakeMenu',
  'setShakeChannelSelector',
  'listPreviews',
  'checkPreviewUpdate',
];

const NM_BIN = '/usr/bin/nm';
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

function parseDefinedSymbolText(symbolDump) {
  const defined = new Set();
  for (const line of symbolDump.split('\n')) {
    const match = /^[0-9a-fA-F]+ ([A-Za-z]) (.+)$/.exec(line);
    if (!match) {
      continue;
    }
    defined.add(match[2].trim());
  }
  return defined;
}

function definedSymbolsInclude(defined, needle) {
  for (const symbol of defined) {
    if (symbol.includes(needle)) {
      return true;
    }
  }
  return false;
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

  const symbolDump = execFileSync(NM_BIN, ['-U', ...objects], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });

  if (expectedMode === 'absent') {
    const stringsDump = execFileSync(STRINGS_BIN, ['-', ...objects], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
    const combined = `${symbolDump}\n${stringsDump}`;
    const found = FORBIDDEN_SYMBOLS.filter((needle) => combined.includes(needle));
    if (found.length > 0) {
      console.error(
        `[check-ios-binary-features] FAIL: expected optional symbols to be absent from default iOS build, found: ${found.join(', ')}`,
      );
      process.exit(1);
    }
    console.log(
      `[check-ios-binary-features] OK: verified ${FORBIDDEN_SYMBOLS.length} optional symbols are absent across ${objects.length} object files.`,
    );
    return;
  }

  const definedSymbols = parseDefinedSymbolText(symbolDump);
  const missing = FORBIDDEN_SYMBOLS.filter((needle) => !definedSymbolsInclude(definedSymbols, needle));
  if (missing.length > 0) {
    console.error(
      `[check-ios-binary-features] FAIL: expected optional symbols to be present when enabled, missing: ${missing.join(', ')}`,
    );
    process.exit(1);
  }
  console.log(
    `[check-ios-binary-features] OK: verified all ${FORBIDDEN_SYMBOLS.length} optional symbols are present across ${objects.length} object files.`,
  );
}

main();
