#!/usr/bin/env node
/**
 * App Store Guideline 2.5.2 static source guard for iOS plugin sources.
 *
 * Ensures no dynamic runtime lookup, swizzling, Swift reflection, WKUserScript
 * injection, evaluateJavaScript, or KVC calls remain in ios/Sources, and that
 * `cap sync` excludes optional WebView / encryption / dev-only files from
 * Package.swift and CapgoCapacitorUpdater.podspec for an app with a default config.
 * (v8 keeps them in the checked-in files so builds that skip the sync hook, such as
 * Capacitor 5, never lose a feature; scripts/test-configure-dependencies.mjs covers that.)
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

import { readFeatureFlags, renderPackageSwift, renderPodspec } from './configure-dependencies.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const IOS_SOURCES = path.join(ROOT, 'ios', 'Sources');

const GESTURE_ENABLED_EXCLUDED_FILES = [
  'AES.swift',
  'CapgoRawRsa.swift',
  'PreviewSession.swift',
  'RSA.swift',
  'WKWebView+CapgoObjcBridge.swift',
];

const DEFAULT_EXCLUDED_FILES = [...GESTURE_ENABLED_EXCLUDED_FILES, 'ShakeMenu.swift'].sort((a, b) => a.localeCompare(b));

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
  { id: 'Mirror', pattern: /\bMirror(?:\s*\.\s*init)?\s*\(/g },
  { id: 'WKUserScript', pattern: /\bWKUserScript\b/g },
  { id: 'evaluateJavaScript', pattern: /\bevaluateJavaScript\s*\(/g },
];

const CALL_ASYNC_JS = /\b__callAsyncJavaScript\s*\(/g;
const OBJC_BRIDGE_FILE = 'WKWebView+CapgoObjcBridge.swift';
const DELIMITER_CHARS = new Set(' \t\r\n([{},;=+-*%<>^~?:&|!');
const OPEN_DELIMITERS = new Set('([{,;:');
const PREFIX_KEYWORDS = new Set([
  'return',
  'throw',
  'try',
  'await',
  'if',
  'else',
  'guard',
  'while',
  'switch',
  'case',
  'where',
  'in',
  'do',
  'repeat',
  'as',
  'is',
  'for',
  'catch',
  'defer',
  'default',
]);
const TRY_PREFIX_RE = /(?:^|[\s([{},;=+\-*%<>^~?:&|!])try[!?]$/;

function endsWithPrefixKeyword(text) {
  let end = text.length;
  let start = end;
  while (start > 0 && text[start - 1] >= 'a' && text[start - 1] <= 'z') {
    start -= 1;
  }
  if (start === end) {
    return false;
  }
  const word = text.slice(start, end);
  if (!PREFIX_KEYWORDS.has(word)) {
    return false;
  }
  return start === 0 || DELIMITER_CHARS.has(text[start - 1]);
}

function isEscaped(source, index) {
  let backslashes = 0;
  let pos = index - 1;
  while (pos >= 0 && source[pos] === '\\') {
    backslashes += 1;
    pos -= 1;
  }
  return backslashes % 2 === 1;
}

function findUnescapedDelimiter(source, start, delimiter) {
  let pos = start;
  while (pos < source.length) {
    if (source.startsWith(delimiter, pos) && !isEscaped(source, pos)) {
      return pos;
    }
    pos += 1;
  }
  return -1;
}

function isValidBareRegexEnd(source, pos, depth) {
  if (depth !== 0) {
    return false;
  }
  const prevCh = source[pos - 1];
  return !((prevCh === ' ' || prevCh === '\t') && !isEscaped(source, pos - 1));
}

function updateBareRegexTokenState(state, ch, source, pos) {
  if (state.inClass) {
    state.inClass = ch !== ']';
    return 'continue';
  }
  if (ch === '[') {
    state.inClass = true;
    return 'continue';
  }
  if (ch === '(') {
    state.depth += 1;
    return 'continue';
  }
  if (ch === ')') {
    state.depth -= 1;
    return state.depth < 0 ? 'invalid' : 'continue';
  }
  if (ch === '/') {
    return isValidBareRegexEnd(source, pos, state.depth) ? 'close' : 'invalid';
  }
  return 'continue';
}

function findBareRegexClose(source, start) {
  const state = { depth: 0, inClass: false };
  let pos = start;
  while (pos < source.length) {
    const ch = source[pos];
    if (ch === '\n' || ch === '\r') {
      return -1;
    }
    if (ch === '\\') {
      if (pos + 1 >= source.length || source[pos + 1] === '\n' || source[pos + 1] === '\r') {
        return -1;
      }
      pos += 2;
      continue;
    }
    const status = updateBareRegexTokenState(state, ch, source, pos);
    if (status === 'close') {
      return pos;
    }
    if (status === 'invalid') {
      return -1;
    }
    pos += 1;
  }
  return -1;
}

function isBeforePostfixBangsDelimiter(source, slashIndex) {
  let idx = slashIndex - 1;
  while (idx >= 0 && source[idx] === '!') {
    idx -= 1;
  }
  if (idx < 0) {
    return true;
  }
  if (idx >= 1 && source[idx - 1] === '*' && source[idx] === '/') {
    return true;
  }
  return DELIMITER_CHARS.has(source[idx]) && source[idx] !== '!';
}

function canStartBareRegex(emittedOut, precededBySpaceOrComment, source, slashIndex) {
  if (precededBySpaceOrComment || emittedOut.length === 0) {
    return true;
  }
  const prev = emittedOut.at(-1);
  if (OPEN_DELIMITERS.has(prev)) {
    return true;
  }
  if (prev === '!' || prev === '?') {
    if (TRY_PREFIX_RE.test(emittedOut)) {
      return true;
    }
    return prev === '!' && isBeforePostfixBangsDelimiter(source, slashIndex);
  }
  return endsWithPrefixKeyword(emittedOut);
}

function countHashes(source, start) {
  let count = 0;
  while (source[start + count] === '#') {
    count += 1;
  }
  return count;
}

function readBlockCommentMasked(source, start) {
  let i = start + 2;
  let depth = 1;
  let out = '  ';
  while (i < source.length && depth > 0) {
    const pair = source.slice(i, i + 2);
    if (pair === '/*') {
      depth += 1;
      out += '  ';
      i += 2;
    } else if (pair === '*/') {
      depth -= 1;
      out += '  ';
      i += 2;
    } else {
      out += source[i] === '\n' ? '\n' : ' ';
      i += 1;
    }
  }
  return { out, next: i };
}

function readHashToken(source, i, maskSlice, stack) {
  const hashes = countHashes(source, i);
  if (source.slice(i + hashes, i + hashes + 3) === '"""') {
    stack.push({ kind: 'string', hashes, multiline: true });
    return { out: maskSlice(source.slice(i, i + hashes + 3)), next: i + hashes + 3, spaceOrComment: false };
  }
  if (source[i + hashes] === '"') {
    stack.push({ kind: 'string', hashes, multiline: false });
    return { out: maskSlice(source.slice(i, i + hashes + 1)), next: i + hashes + 1, spaceOrComment: false };
  }
  if (source[i + hashes] === '/') {
    const closeDelim = `/${'#'.repeat(hashes)}`;
    const closeIdx = findUnescapedDelimiter(source, i + hashes + 1, closeDelim);
    const endIdx = closeIdx === -1 ? source.length : closeIdx + closeDelim.length;
    return { out: maskSlice(source.slice(i, endIdx)), next: endIdx, spaceOrComment: false };
  }
  return null;
}

function tryStepComment(source, i) {
  const ch = source[i];
  const next = source[i + 1];
  if (ch === '/' && next === '/') {
    let end = i;
    while (end < source.length && source[end] !== '\n') {
      end += 1;
    }
    return { out: ' '.repeat(end - i), next: end, spaceOrComment: true };
  }
  if (ch === '/' && next === '*') {
    const block = readBlockCommentMasked(source, i);
    return { out: block.out, next: block.next, spaceOrComment: true };
  }
  return null;
}

function tryStepBareRegex(state, source, i, maskSlice) {
  const next = source[i + 1];
  if (
    source[i] !== '/' ||
    next === undefined ||
    ['/', '*', ' ', '\t', '\n', '\r'].includes(next) ||
    !canStartBareRegex(state.out, state.spaceOrComment, source, i)
  ) {
    return null;
  }
  const closeIdx = findBareRegexClose(source, i + 1);
  if (closeIdx === -1) {
    return null;
  }
  return { out: maskSlice(source.slice(i, closeIdx + 1)), next: closeIdx + 1, spaceOrComment: false };
}

function tryStepLiteral(state, source, i, maskSlice) {
  const ch = source[i];
  if (ch === '#') {
    const hashTok = readHashToken(source, i, maskSlice, state.stack);
    if (hashTok) {
      return hashTok;
    }
  }
  const regexTok = tryStepBareRegex(state, source, i, maskSlice);
  if (regexTok) {
    return regexTok;
  }
  if (source.slice(i, i + 3) === '"""') {
    state.stack.push({ kind: 'string', hashes: 0, multiline: true });
    return { out: maskSlice('"""'), next: i + 3, spaceOrComment: false };
  }
  if (ch === '"') {
    state.stack.push({ kind: 'string', hashes: 0, multiline: false });
    return { out: maskSlice('"'), next: i + 1, spaceOrComment: false };
  }
  return null;
}

function updateInterpolationParenDepth(stack, ch) {
  if (stack.length <= 1) {
    return;
  }
  const top = stack.at(-1);
  if (ch === '(') {
    top.parenDepth += 1;
  } else if (ch === ')') {
    top.parenDepth -= 1;
    if (top.parenDepth === 0) {
      stack.pop();
    }
  }
}

function stepCodeState(state, source, i, maskSlice) {
  const commentTok = tryStepComment(source, i);
  if (commentTok) {
    return commentTok;
  }
  const literalTok = tryStepLiteral(state, source, i, maskSlice);
  if (literalTok) {
    return literalTok;
  }
  const ch = source[i];
  updateInterpolationParenDepth(state.stack, ch);
  return { out: ch, next: i + 1, spaceOrComment: /\s/.test(ch) };
}

function stepStringState(state, source, i, maskSlice) {
  const top = state.stack.at(-1);
  const escPrefix = `\\${'#'.repeat(top.hashes)}`;
  if (source.startsWith(escPrefix, i)) {
    const afterEsc = i + escPrefix.length;
    if (source[afterEsc] === '(') {
      state.stack.push({ kind: 'code', parenDepth: 1 });
      return { out: `${maskSlice(escPrefix)}(`, next: afterEsc + 1, spaceOrComment: false };
    }
    if (afterEsc < source.length) {
      return { out: maskSlice(source.slice(i, afterEsc + 1)), next: afterEsc + 1, spaceOrComment: false };
    }
  }
  const closeDelim = `${top.multiline ? '"""' : '"'}${'#'.repeat(top.hashes)}`;
  if (source.startsWith(closeDelim, i)) {
    state.stack.pop();
    return { out: maskSlice(closeDelim), next: i + closeDelim.length, spaceOrComment: false };
  }
  return { out: maskSlice(source[i]), next: i + 1, spaceOrComment: false };
}

function maskSwift(source, maskStrings) {
  const state = { out: '', spaceOrComment: true, stack: [{ kind: 'code', parenDepth: 0 }] };
  const maskSlice = (slice) => (maskStrings ? slice.replace(/[^\n]/g, ' ') : slice);
  let i = 0;

  while (i < source.length) {
    const top = state.stack.at(-1);
    const step =
      top.kind === 'code' ? stepCodeState(state, source, i, maskSlice) : stepStringState(state, source, i, maskSlice);
    state.out += step.out;
    state.spaceOrComment = step.spaceOrComment;
    i = step.next;
  }

  return state.out;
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

function findBalancedParenEnd(text, openIndex) {
  let depth = 0;
  for (let i = openIndex; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '(') {
      depth += 1;
    } else if (ch === ')') {
      depth -= 1;
      if (depth === 0) {
        return i;
      }
    }
  }
  return -1;
}

function parseCompoundMethodRefLabels(argsText) {
  const trimmed = argsText.trim();
  if (!trimmed.endsWith(':')) {
    return null;
  }
  const parts = trimmed.slice(0, -1).split(':');
  const labels = [];
  for (const part of parts) {
    const token = part.trim();
    if (!/^[A-Za-z_]\w*$/.test(token)) {
      return null;
    }
    labels.push(token);
  }
  return labels;
}

function extractTopLevelArgLabels(argsText) {
  const compound = parseCompoundMethodRefLabels(argsText);
  if (compound) {
    return compound;
  }
  const labels = [];
  let paren = 0;
  let bracket = 0;
  let brace = 0;
  let start = 0;

  const pushArg = (end) => {
    const arg = argsText.slice(start, end).trim();
    const labelMatch = /^([A-Za-z_]\w*)\s*:/.exec(arg);
    if (labelMatch) {
      labels.push(labelMatch[1]);
    }
  };

  for (let i = 0; i < argsText.length; i += 1) {
    const ch = argsText[i];
    if (ch === '(') paren += 1;
    else if (ch === ')') paren -= 1;
    else if (ch === '[') bracket += 1;
    else if (ch === ']') bracket -= 1;
    else if (ch === '{') brace += 1;
    else if (ch === '}') brace -= 1;
    else if (ch === ',' && paren === 0 && bracket === 0 && brace === 0) {
      pushArg(i);
      start = i + 1;
    }
  }
  pushArg(argsText.length);
  return labels;
}

function findKvcViolations(codeOnly, lines, fileName) {
  const violations = [];
  const callRe = /\b(setValue|value)\s*\(/g;
  for (const match of codeOnly.matchAll(callRe)) {
    const methodName = match[1];
    const openIdx = match.index + match[0].length - 1;
    const closeIdx = findBalancedParenEnd(codeOnly, openIdx);
    if (closeIdx === -1) {
      continue;
    }
    const labels = extractTopLevelArgLabels(codeOnly.slice(openIdx + 1, closeIdx));
    const hasKvcLabel = labels.includes('forKey') || labels.includes('forKeyPath');
    if (!hasKvcLabel) {
      continue;
    }
    const lineNumber = lineNumberAt(codeOnly, match.index ?? 0);
    violations.push({
      file: fileName,
      line: lineNumber,
      rule: methodName === 'setValue' ? 'kvcSetValueForKey' : 'kvcValueForKey',
      text: (lines[lineNumber - 1] ?? '').trim(),
    });
  }
  return violations;
}

function normalizeEscapedSwiftIdentifiers(codeOnly) {
  return codeOnly.replace(/`([A-Za-z_]\w*)`/g, ' $1 ');
}

export function scanSwiftSource(source, fileName) {
  const codeOnly = normalizeEscapedSwiftIdentifiers(maskSwift(source, true));
  const lines = source.split(/\r?\n/);
  const violations = [];

  for (const rule of FORBIDDEN_RULES) {
    const regex = new RegExp(rule.pattern.source, rule.pattern.flags);
    for (const match of codeOnly.matchAll(regex)) {
      const lineNumber = lineNumberAt(codeOnly, match.index ?? 0);
      violations.push({
        file: fileName,
        line: lineNumber,
        rule: rule.id,
        text: (lines[lineNumber - 1] ?? '').trim(),
      });
    }
  }

  violations.push(...findKvcViolations(codeOnly, lines, fileName));

  if (path.basename(fileName) !== OBJC_BRIDGE_FILE) {
    const regex = new RegExp(CALL_ASYNC_JS.source, CALL_ASYNC_JS.flags);
    for (const match of codeOnly.matchAll(regex)) {
      const lineNumber = lineNumberAt(codeOnly, match.index ?? 0);
      violations.push({
        file: fileName,
        line: lineNumber,
        rule: '__callAsyncJavaScript-outside-bridge',
        text: (lines[lineNumber - 1] ?? '').trim(),
      });
    }
  }

  return violations.sort((a, b) => a.line - b.line);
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

function readRubyQuotedString(source, start) {
  const quote = source[start];
  let i = start + 1;
  while (i < source.length) {
    const ch = source[i];
    if (ch === '\\' && i + 1 < source.length) {
      i += 2;
      continue;
    }
    i += 1;
    if (ch === quote) {
      break;
    }
  }
  return { out: source.slice(start, i), next: i };
}

function skipRubyLineComment(source, start) {
  let i = start;
  while (i < source.length && source[i] !== '\n') {
    i += 1;
  }
  if (i < source.length) {
    return { out: '\n', next: i + 1 };
  }
  return { out: '', next: i };
}

function stripRubyComments(source) {
  let out = '';
  let i = 0;
  while (i < source.length) {
    const ch = source[i];
    if (ch === '"' || ch === "'") {
      const str = readRubyQuotedString(source, i);
      out += str.out;
      i = str.next;
    } else if (ch === '#') {
      const comment = skipRubyLineComment(source, i);
      out += comment.out;
      i = comment.next;
    } else {
      out += ch;
      i += 1;
    }
  }
  return out;
}

function extractArrayStrings(blockText, fieldPattern) {
  const match = fieldPattern.exec(blockText);
  if (!match) {
    return null;
  }
  const entries = new Set();
  for (const strMatch of match[1].matchAll(/['"]([^'"]+)['"]/g)) {
    entries.add(strMatch[1]);
  }
  return entries;
}

function extractPackagePluginTarget(pkgNoComments) {
  const targetMatch =
    /\.target\s*\(\s*name:\s*"CapacitorUpdaterPlugin"([\s\S]*?)(?:\.testTarget\s*\(|swiftLanguageVersions:)/m.exec(
      pkgNoComments,
    );
  return targetMatch ? targetMatch[1] : null;
}

export function verifyDefaultExclusionsContent(pkgContent, podspecContent, expectedFiles = DEFAULT_EXCLUDED_FILES) {
  const errors = [];
  const pkgNoComments = maskSwift(pkgContent, false);
  const pluginTarget = extractPackagePluginTarget(pkgNoComments);
  const pkgExcludes = pluginTarget ? extractArrayStrings(pluginTarget, /\bexclude\s*:\s*\[([\s\S]*?)\]/) : null;
  if (!pkgExcludes) {
    errors.push('Package.swift must declare exclude: [...] on the CapacitorUpdaterPlugin target');
  } else {
    for (const file of expectedFiles) {
      if (!pkgExcludes.has(file)) {
        errors.push(`Package.swift must exclude ${file} by default`);
      }
    }
  }

  const podNoComments = stripRubyComments(podspecContent);
  const podExcludes = extractArrayStrings(podNoComments, /\bs\.exclude_files\s*=\s*\[([\s\S]*?)\]/);
  if (!podExcludes) {
    errors.push('CapgoCapacitorUpdater.podspec must declare s.exclude_files = [...]');
  } else {
    for (const file of expectedFiles) {
      if (!podExcludes.has(`ios/Sources/CapacitorUpdaterPlugin/${file}`)) {
        errors.push(`CapgoCapacitorUpdater.podspec must exclude ${file} by default`);
      }
    }
  }

  return errors;
}

function verifyDefaultExclusions(rootDir) {
  // What `cap sync` writes for an app that enables no optional feature.
  const pkgSrc = fs.readFileSync(path.join(rootDir, 'Package.swift'), 'utf8');
  const podSrc = fs.readFileSync(path.join(rootDir, 'CapgoCapacitorUpdater.podspec'), 'utf8');
  const defaultFlags = readFeatureFlags('{}');
  const gestureFlags = readFeatureFlags('{"plugins":{"CapacitorUpdater":{"keepShakeMenu":true}}}');
  const strippedFlags = readFeatureFlags('{"plugins":{"CapacitorUpdater":{"stripShakeMenu":true}}}');
  return [
    ...verifyDefaultExclusionsContent(
      renderPackageSwift(pkgSrc, defaultFlags),
      renderPodspec(podSrc, defaultFlags),
      DEFAULT_EXCLUDED_FILES,
    ),
    ...verifyDefaultExclusionsContent(
      renderPackageSwift(pkgSrc, gestureFlags),
      renderPodspec(podSrc, gestureFlags),
      GESTURE_ENABLED_EXCLUDED_FILES,
    ),
    ...verifyDefaultExclusionsContent(
      renderPackageSwift(pkgSrc, strippedFlags),
      renderPodspec(podSrc, strippedFlags),
      DEFAULT_EXCLUDED_FILES,
    ),
  ];
}

function runSelfTest() {
  const clean = `
    // dlopen("x")
    /* NSClassFromString("Y")
       /* nested Mirror(reflecting: self) */ */
    let doc = "dlopen(nil, 0) Mirror(reflecting: self) obj.setValue(x, forKey: y)"
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    slider.setValue(defaults.float(forKey: "volume"), animated: true)
    let x = 1
  `;
  assert.deepEqual(scanSwiftSource(clean, 'Clean.swift'), []);

  const flagged = String.raw`
    let a = dlopen(nil, 0)
    let b = Mirror(reflecting: self)
    let c = WKUserScript(source: "", injectionTime: .atDocumentStart, forMainFrameOnly: true)
    webView.evaluateJavaScript("1")
    obj.setValue("v", forKey: "k")
    obj.setValue(String(1), forKey: "count")
    obj.setValue(v, forKeyPath: "a.b")
    let d = obj.value(forKey: "k")
    let e = obj.value(forKeyPath: "a.b")
    let interp = "x \(NSClassFromString("Y"))"
    webView.__callAsyncJavaScript("1", arguments: [:], inFrame: nil, in: .page, completionHandler: nil)
  `;
  const rules = scanSwiftSource(flagged, 'Bad.swift').map((v) => v.rule);
  assert.deepEqual(rules, [
    'dlopen',
    'Mirror',
    'WKUserScript',
    'evaluateJavaScript',
    'kvcSetValueForKey',
    'kvcSetValueForKey',
    'kvcSetValueForKey',
    'kvcValueForKey',
    'kvcValueForKey',
    'NSClassFromString',
    '__callAsyncJavaScript-outside-bridge',
  ]);

  const divisionWithOperator = 'let n = [8, 2].reduce(1, /) + Mirror(reflecting: 1).children.count/2';
  assert.deepEqual(
    scanSwiftSource(divisionWithOperator, 'Div.swift').map((v) => v.rule),
    ['Mirror'],
  );

  const validRegexes = `
    let ok1 = /(a)/
    let ok2 = /[)]/
    let ok3 = /[/]/
  `;
  assert.deepEqual(scanSwiftSource(validRegexes, 'Regex.swift'), []);

  const bridgeAllowed = `webView.__callAsyncJavaScript("1", arguments: [:], inFrame: nil, in: .page, completionHandler: nil)`;
  assert.deepEqual(scanSwiftSource(bridgeAllowed, OBJC_BRIDGE_FILE), []);

  const mirrorAndEscaped = [
    'let a = Mirror(reflecting: self)',
    'let b = Mirror.init(reflecting: self)',
    'let c = `Mirror`.init(reflecting: self)',
    'obj.`setValue`("v", forKey: "k")',
    'let v = obj.`value`(`forKey`: "k")',
    'let f = `NSSelectorFromString`("foo")',
  ].join('\n');
  assert.deepEqual(
    scanSwiftSource(mirrorAndEscaped, 'Escaped.swift').map((v) => ({ line: v.line, rule: v.rule })),
    [
      { line: 1, rule: 'Mirror' },
      { line: 2, rule: 'Mirror' },
      { line: 3, rule: 'Mirror' },
      { line: 4, rule: 'kvcSetValueForKey' },
      { line: 5, rule: 'kvcValueForKey' },
      { line: 6, rule: 'NSSelectorFromString' },
    ],
  );

  const methodRefs = [
    'let s1 = obj.setValue(_:forKey:)',
    'let s2 = obj.setValue(_:forKeyPath:)',
    'let g1 = obj.value(forKey:)',
  ].join('\n');
  assert.deepEqual(
    scanSwiftSource(methodRefs, 'MethodRefs.swift').map((v) => ({ line: v.line, rule: v.rule })),
    [
      { line: 1, rule: 'kvcSetValueForKey' },
      { line: 2, rule: 'kvcSetValueForKey' },
      { line: 3, rule: 'kvcValueForKey' },
    ],
  );

  const bogusPkg = `
    // "AES.swift" "CapgoRawRsa.swift" "PreviewSession.swift" "RSA.swift" "ShakeMenu.swift" "WKWebView+CapgoObjcBridge.swift"
    .target(name: "CapacitorUpdaterPlugin", exclude: ["Info.plist"])
    .testTarget(name: "CapacitorUpdaterPluginTests")
  `;
  const bogusPod = `
    # 'ios/Sources/CapacitorUpdaterPlugin/AES.swift'
    s.exclude_files = ['ios/Sources/CapacitorUpdaterPlugin/RSA.swift']
  `;
  const bogusErrors = verifyDefaultExclusionsContent(bogusPkg, bogusPod);
  assert.ok(bogusErrors.some((err) => err.includes('Package.swift must exclude AES.swift')));
  assert.ok(bogusErrors.some((err) => err.includes('CapgoCapacitorUpdater.podspec must exclude AES.swift')));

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
    `[appstore-2.5.2] OK: scanned ${files.length} Swift file(s) and verified ${DEFAULT_EXCLUDED_FILES.length} default (${GESTURE_ENABLED_EXCLUDED_FILES.length} gesture-enabled) exclusions.`,
  );
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}
