#!/usr/bin/env node
/**
 * App Store Guideline 2.5.2 static source guard for iOS plugin sources.
 *
 * Ensures no dynamic runtime lookup, swizzling, Swift reflection, WKUserScript
 * injection, evaluateJavaScript, or KVC calls remain in ios/Sources, and that
 * optional WebView / encryption / dev-only files are excluded by default in
 * Package.swift and CapgoCapacitorUpdater.podspec.
 *
 * Usage:
 *   node scripts/check-ios-app-store-2-5-2.mjs
 *   node scripts/check-ios-app-store-2-5-2.mjs --self-test
 */

import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const IOS_SOURCES = path.join(ROOT, 'ios', 'Sources');

const DEFAULT_EXCLUDED_FILES = [
  'AES.swift',
  'CapgoRawRsa.swift',
  'PreviewSession.swift',
  'RSA.swift',
  'ShakeMenu.swift',
  'WKWebView+CapgoObjcBridge.swift',
];

const FORBIDDEN_RULES = [
  { id: 'dlopen', pattern: /\bdlopen\s*\(/g },
  { id: 'dlsym', pattern: /\bdlsym\s*\(/g },
  { id: 'NSSelectorFromString', pattern: /\bNSSelectorFromString\s*\(/g },
  { id: 'NSClassFromString', pattern: /\bNSClassFromString\s*\(/g },
  { id: 'performSelector', pattern: /\bperformSelector\b/g },
  { id: 'method_exchangeImplementations', pattern: /\bmethod_exchangeImplementations\s*\(/g },
  { id: 'class_replaceMethod', pattern: /\bclass_replaceMethod\s*\(/g },
  { id: 'class_addMethod', pattern: /\bclass_addMethod\s*\(/g },
  { id: 'objc_allocateClassPair', pattern: /\bobjc_allocateClassPair\s*\(/g },
  { id: 'objc_registerClassPair', pattern: /\bobjc_registerClassPair\s*\(/g },
  { id: 'object_setClass', pattern: /\bobject_setClass\s*\(/g },
  { id: 'imp_implementationWithBlock', pattern: /\bimp_implementationWithBlock\s*\(/g },
  { id: 'objc_msgSend', pattern: /\bobjc_msgSend\b/g },
  { id: 'Mirror', pattern: /\bMirror\s*\(/g },
  { id: 'WKUserScript', pattern: /\bWKUserScript\b/g },
  { id: 'evaluateJavaScript', pattern: /\bevaluateJavaScript\s*\(/g },
  { id: 'kvcSetValueForKey', pattern: /\bsetValue\s*\([^)]*,\s*forKey\s*:/g },
  { id: 'kvcValueForKey', pattern: /\bvalue\s*\(\s*forKey\s*:/g },
];

const CALL_ASYNC_JS = /\b__callAsyncJavaScript\s*\(/g;
const OBJC_BRIDGE_FILE = 'WKWebView+CapgoObjcBridge.swift';

function readLineComment(source, start) {
  let i = start;
  let text = '';
  while (i < source.length && source[i] !== '\n') {
    text += ' ';
    i += 1;
  }
  return { text, nextIndex: i };
}

function readBlockComment(source, start) {
  let i = start + 2;
  let depth = 1;
  let text = '  ';
  while (i < source.length && depth > 0) {
    const pair = source.slice(i, i + 2);
    if (pair === '/*') {
      depth += 1;
      text += '  ';
      i += 2;
    } else if (pair === '*/') {
      depth -= 1;
      text += '  ';
      i += 2;
    } else {
      text += source[i] === '\n' ? '\n' : ' ';
      i += 1;
    }
  }
  return { text, nextIndex: i };
}

function readMultilineString(source, start) {
  let i = start + 3;
  let text = '"""';
  while (i < source.length) {
    if (source[i] === '\\' && i + 1 < source.length) {
      text += source.slice(i, i + 2);
      i += 2;
    } else if (source.slice(i, i + 3) === '"""') {
      text += '"""';
      return { text, nextIndex: i + 3 };
    } else {
      text += source[i];
      i += 1;
    }
  }
  return { text, nextIndex: i };
}

function readQuotedString(source, start) {
  let i = start + 1;
  let text = '"';
  while (i < source.length) {
    if (source[i] === '\\' && i + 1 < source.length) {
      text += source.slice(i, i + 2);
      i += 2;
    } else {
      text += source[i];
      i += 1;
      if (source[i - 1] === '"') {
        return { text, nextIndex: i };
      }
    }
  }
  return { text, nextIndex: i };
}

function stripSwiftComments(source) {
  let result = '';
  let i = 0;

  while (i < source.length) {
    const pair = source.slice(i, i + 2);
    let token;
    if (pair === '//') {
      token = readLineComment(source, i);
    } else if (pair === '/*') {
      token = readBlockComment(source, i);
    } else if (source.slice(i, i + 3) === '"""') {
      token = readMultilineString(source, i);
    } else if (source[i] === '"') {
      token = readQuotedString(source, i);
    } else {
      result += source[i];
      i += 1;
      continue;
    }
    result += token.text;
    i = token.nextIndex;
  }

  return result;
}

function lineNumberAt(text, index) {
  let line = 1;
  for (let i = 0; i < index; i += 1) {
    if (text[i] === '\n') {
      line += 1;
    }
  }
  return line;
}

export function scanSwiftSource(source, fileName) {
  const cleaned = stripSwiftComments(source);
  const lines = source.split(/\r?\n/);
  const violations = [];

  for (const rule of FORBIDDEN_RULES) {
    const regex = new RegExp(rule.pattern.source, rule.pattern.flags);
    for (const match of cleaned.matchAll(regex)) {
      const lineNumber = lineNumberAt(cleaned, match.index ?? 0);
      violations.push({
        file: fileName,
        line: lineNumber,
        rule: rule.id,
        text: (lines[lineNumber - 1] ?? '').trim(),
      });
    }
  }

  if (path.basename(fileName) !== OBJC_BRIDGE_FILE) {
    const regex = new RegExp(CALL_ASYNC_JS.source, CALL_ASYNC_JS.flags);
    for (const match of cleaned.matchAll(regex)) {
      const lineNumber = lineNumberAt(cleaned, match.index ?? 0);
      violations.push({
        file: fileName,
        line: lineNumber,
        rule: '__callAsyncJavaScript-outside-bridge',
        text: (lines[lineNumber - 1] ?? '').trim(),
      });
    }
  }

  return violations;
}

function walkSwiftFiles(dir) {
  const out = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...walkSwiftFiles(fullPath));
    } else if (entry.isFile() && entry.name.endsWith('.swift')) {
      out.push(fullPath);
    }
  }
  return out.sort((a, b) => a.localeCompare(b));
}

function verifyDefaultExclusions(rootDir) {
  const pkg = fs.readFileSync(path.join(rootDir, 'Package.swift'), 'utf8');
  const podspec = fs.readFileSync(path.join(rootDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
  const errors = [];

  for (const file of DEFAULT_EXCLUDED_FILES) {
    if (!pkg.includes(`"${file}"`)) {
      errors.push(`Package.swift must exclude ${file} by default`);
    }
    if (!podspec.includes(`ios/Sources/CapacitorUpdaterPlugin/${file}`)) {
      errors.push(`CapgoCapacitorUpdater.podspec must exclude ${file} by default`);
    }
  }

  return errors;
}

function runSelfTest() {
  const clean = `
    // dlopen("x")
    /* NSClassFromString("Y")
       /* nested Mirror(reflecting: self) */ */
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    let x = 1
  `;
  assert.deepEqual(scanSwiftSource(clean, 'Clean.swift'), []);

  const flagged = `
    let a = dlopen(nil, 0)
    let b = Mirror(reflecting: self)
    let c = WKUserScript(source: "", injectionTime: .atDocumentStart, forMainFrameOnly: true)
    webView.evaluateJavaScript("1")
    obj.setValue("v", forKey: "k")
    let d = obj.value(forKey: "k")
    webView.__callAsyncJavaScript("1", arguments: [:], inFrame: nil, in: .page, completionHandler: nil)
  `;
  const rules = scanSwiftSource(flagged, 'Bad.swift').map((v) => v.rule);
  assert.deepEqual(rules, [
    'dlopen',
    'Mirror',
    'WKUserScript',
    'evaluateJavaScript',
    'kvcSetValueForKey',
    'kvcValueForKey',
    '__callAsyncJavaScript-outside-bridge',
  ]);

  const bridgeAllowed = `webView.__callAsyncJavaScript("1", arguments: [:], inFrame: nil, in: .page, completionHandler: nil)`;
  assert.deepEqual(scanSwiftSource(bridgeAllowed, OBJC_BRIDGE_FILE), []);

  console.log('[appstore-2.5.2] Self-test passed.');
}

function main() {
  if (process.argv.includes('--self-test')) {
    runSelfTest();
    return;
  }

  const files = walkSwiftFiles(IOS_SOURCES);
  const violations = [];
  for (const file of files) {
    const source = fs.readFileSync(file, 'utf8');
    const rel = path.relative(ROOT, file);
    violations.push(...scanSwiftSource(source, rel));
  }

  const exclusionErrors = verifyDefaultExclusions(ROOT);

  if (violations.length > 0 || exclusionErrors.length > 0) {
    for (const v of violations) {
      console.error(`[appstore-2.5.2] FAIL ${v.file}:${v.line} (${v.rule}): ${v.text}`);
    }
    for (const err of exclusionErrors) {
      console.error(`[appstore-2.5.2] FAIL ${err}`);
    }
    process.exit(1);
  }

  console.log(
    `[appstore-2.5.2] OK: scanned ${files.length} Swift file(s) and verified ${DEFAULT_EXCLUDED_FILES.length} default exclusions.`,
  );
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}
