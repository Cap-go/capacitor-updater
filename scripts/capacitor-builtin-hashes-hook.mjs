#!/usr/bin/env node
/**
 * Capacitor plugin hook: runs on capacitor:copy:after (covers standalone copy and sync, which invokes copy).
 * Writes ota-builtin-hashes.json into the native web public folder for the active platform.
 */
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';
import {
  BUILTIN_HASHES_FILE_NAME,
  collectWebBundleHashes,
  resolveNativePublicDir,
  writeBuiltinHashesManifest,
} from './builtin-hashes-lib.mjs';

const BOOTSTRAP_PUBLIC_FILE_NAME = 'capgo-webview-stats-bootstrap.js';
const BOOTSTRAP_SCRIPT_TAG = `<script src="/${BOOTSTRAP_PUBLIC_FILE_NAME}" data-capgo-bootstrap="true"></script>`;
const BOOTSTRAP_ASSET_MARKER = '/* @capgo/capacitor-updater:generated-webview-stats-bootstrap */\n';
const EXECUTABLE_SCRIPT_TYPES = new Set([
  'module',
  'text/javascript',
  'application/javascript',
  'text/ecmascript',
  'application/ecmascript',
  'text/jscript',
  'application/x-javascript',
  'text/x-javascript',
]);

const RAW_TEXT_ELEMENTS = new Set(['style', 'textarea', 'title', 'noscript', 'xmp', 'iframe', 'noembed', 'noframes']);

function isHtmlWhitespace(ch) {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f';
}

function isAsciiLetter(ch) {
  if (!ch) {
    return false;
  }
  const code = ch.charCodeAt(0);
  return (code >= 65 && code <= 90) || (code >= 97 && code <= 122);
}

function isTagBoundary(ch) {
  return !ch || isHtmlWhitespace(ch) || ch === '/' || ch === '>';
}

function isTagStartAt(html, lt) {
  const next = html[lt + 1];
  if (isAsciiLetter(next)) {
    return true;
  }
  return next === '/' && isAsciiLetter(html[lt + 2]);
}

function isTagNameChar(ch) {
  if (!ch) {
    return false;
  }
  const code = ch.charCodeAt(0);
  return (
    (code >= 48 && code <= 57) ||
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122) ||
    ch === '-' ||
    ch === '_' ||
    ch === ':'
  );
}

function findTagEnd(html, start) {
  let quote = '';
  for (let i = start + 1; i < html.length; i += 1) {
    const ch = html[i];
    if (quote) {
      if (ch === quote) {
        quote = '';
      }
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '>') {
      return i;
    }
  }
  return -1;
}

function readTagName(html, nameStart) {
  let end = nameStart;
  while (end < html.length && isTagNameChar(html[end])) {
    end += 1;
  }
  return { name: html.slice(nameStart, end).toLowerCase(), end };
}

function findClosingTagEnd(html, searchFrom, tagName) {
  let i = searchFrom;
  while (i < html.length) {
    const lt = html.indexOf('<', i);
    if (lt === -1) {
      return html.length;
    }
    if (html[lt + 1] === '/') {
      const { name, end } = readTagName(html, lt + 2);
      if (name === tagName && isTagBoundary(html[end])) {
        const gt = html.indexOf('>', end);
        return gt === -1 ? html.length : gt + 1;
      }
    }
    i = lt + 1;
  }
  return html.length;
}

function advanceSpecialMarkup(html, lt) {
  if (html.startsWith('<!--', lt)) {
    const endComment = html.indexOf('-->', lt + 4);
    return endComment === -1 ? html.length : endComment + 3;
  }
  if (html[lt + 1] === '!' || html[lt + 1] === '?') {
    const gt = html.indexOf('>', lt + 2);
    return gt === -1 ? html.length : gt + 1;
  }
  return -1;
}

function parseTagAt(html, lt) {
  const isClosing = html[lt + 1] === '/';
  const { name, end } = readTagName(html, lt + (isClosing ? 2 : 1));
  const gt = findTagEnd(html, lt);
  return { isClosing, name, end, gt };
}

function nextTemplateDepth(depth, tag) {
  if (tag.name !== 'template') {
    return depth;
  }
  if (tag.isClosing) {
    return depth > 0 ? depth - 1 : 0;
  }
  return depth + 1;
}

function nextIndexAfterTag(html, tag, gt) {
  if (!tag.isClosing && (tag.name === 'script' || RAW_TEXT_ELEMENTS.has(tag.name))) {
    return findClosingTagEnd(html, gt + 1, tag.name);
  }
  return gt + 1;
}

function scanActiveOpenTags(html, visitor) {
  let templateDepth = 0;
  let i = 0;
  while (i < html.length) {
    const lt = html.indexOf('<', i);
    if (lt === -1) {
      return;
    }
    const specialEnd = advanceSpecialMarkup(html, lt);
    if (specialEnd !== -1) {
      i = specialEnd;
      continue;
    }
    if (!isTagStartAt(html, lt)) {
      i = lt + 1;
      continue;
    }
    const tag = parseTagAt(html, lt);
    if (tag.gt === -1) {
      return;
    }
    templateDepth = nextTemplateDepth(templateDepth, tag);
    if (!tag.isClosing && templateDepth === 0 && isTagBoundary(html[tag.end]) && visitor(tag)) {
      return;
    }
    i = nextIndexAfterTag(html, tag, tag.gt);
  }
}

function parseHtmlAttributes(attrs) {
  const attrsMap = new Map();
  let i = 0;
  while (i < attrs.length) {
    while (i < attrs.length && (isHtmlWhitespace(attrs[i]) || attrs[i] === '/')) {
      i += 1;
    }
    if (i >= attrs.length) {
      break;
    }
    const nameStart = i;
    while (i < attrs.length && !isHtmlWhitespace(attrs[i]) && attrs[i] !== '=' && attrs[i] !== '/') {
      i += 1;
    }
    const name = attrs.slice(nameStart, i).toLowerCase();
    while (i < attrs.length && isHtmlWhitespace(attrs[i])) {
      i += 1;
    }
    let value = '';
    if (i < attrs.length && attrs[i] === '=') {
      i += 1;
      while (i < attrs.length && isHtmlWhitespace(attrs[i])) {
        i += 1;
      }
      if (i < attrs.length && (attrs[i] === '"' || attrs[i] === "'")) {
        const quote = attrs[i];
        i += 1;
        const valStart = i;
        while (i < attrs.length && attrs[i] !== quote) {
          i += 1;
        }
        value = attrs.slice(valStart, i);
        if (i < attrs.length) {
          i += 1;
        }
      } else {
        const valStart = i;
        while (i < attrs.length && !isHtmlWhitespace(attrs[i])) {
          i += 1;
        }
        value = attrs.slice(valStart, i);
      }
    }
    if (name && !attrsMap.has(name)) {
      attrsMap.set(name, value);
    }
  }
  return attrsMap;
}

const PUBLIC_ROOT_ORIGIN = 'https://capgo.local';
const PUBLIC_ROOT_URL = `${PUBLIC_ROOT_ORIGIN}/`;

function resolveDocumentBaseHref(rawHref) {
  try {
    return new URL(rawHref.trim(), PUBLIC_ROOT_URL).href;
  } catch {
    return PUBLIC_ROOT_URL;
  }
}

function isRootBootstrapScriptSrc(rawSrc, baseUrl = PUBLIC_ROOT_URL) {
  const trimmed = rawSrc.trim();
  if (!trimmed) {
    return false;
  }
  try {
    const resolved = new URL(trimmed, baseUrl);
    return resolved.origin === PUBLIC_ROOT_ORIGIN && resolved.pathname === `/${BOOTSTRAP_PUBLIC_FILE_NAME}`;
  } catch {
    return false;
  }
}

function isExecutableBootstrapAttrMap(attrMap, baseUrl = PUBLIC_ROOT_URL) {
  const rawSrc = attrMap.get('src');
  if (!rawSrc || !isRootBootstrapScriptSrc(rawSrc, baseUrl)) {
    return false;
  }
  const rawType = attrMap.has('type') ? attrMap.get('type') : null;
  const normalizedType = rawType ? rawType.trim().toLowerCase().split(';', 1)[0].trim() : '';
  if (normalizedType !== '' && !EXECUTABLE_SCRIPT_TYPES.has(normalizedType)) {
    return false;
  }
  // Classic nomodule scripts do not execute in module-capable iOS WebKit.
  if (normalizedType !== 'module' && attrMap.has('nomodule')) {
    return false;
  }
  return true;
}

function findRealHeadEnd(html) {
  let headEnd = -1;
  scanActiveOpenTags(html, (tag) => {
    if (tag.name === 'head') {
      headEnd = tag.gt + 1;
      return true;
    }
    return false;
  });
  return headEnd;
}

function hasExecutableBootstrapScriptTag(html) {
  let found = false;
  let seenBaseHref = false;
  let baseUrl = PUBLIC_ROOT_URL;
  scanActiveOpenTags(html, (tag) => {
    if (tag.name === 'base' && !seenBaseHref) {
      const attrMap = parseHtmlAttributes(html.slice(tag.end, tag.gt));
      if (attrMap.has('href')) {
        seenBaseHref = true;
        baseUrl = resolveDocumentBaseHref(attrMap.get('href') ?? '');
      }
      return false;
    }
    if (tag.name === 'script') {
      const attrMap = parseHtmlAttributes(html.slice(tag.end, tag.gt));
      if (isExecutableBootstrapAttrMap(attrMap, baseUrl)) {
        found = true;
        return true;
      }
    }
    return false;
  });
  return found;
}

function isHookManagedBootstrapAsset(destPath) {
  let fd;
  try {
    const stat = fs.lstatSync(destPath);
    if (!stat.isFile()) {
      return false;
    }
    const markerBytes = Buffer.byteLength(BOOTSTRAP_ASSET_MARKER, 'utf8');
    if (stat.size < markerBytes) {
      return false;
    }
    const buf = Buffer.alloc(markerBytes);
    fd = fs.openSync(destPath, 'r');
    const bytesRead = fs.readSync(fd, buf, 0, markerBytes, 0);
    return bytesRead === markerBytes && buf.toString('utf8') === BOOTSTRAP_ASSET_MARKER;
  } catch {
    return false;
  } finally {
    if (fd !== undefined) {
      fs.closeSync(fd);
    }
  }
}

function writeManagedBootstrapAsset(destPath, bootstrapSrc) {
  if (fs.existsSync(destPath) && !isHookManagedBootstrapAsset(destPath)) {
    return false;
  }
  const content = fs.readFileSync(bootstrapSrc, 'utf8');
  const payload = content.startsWith(BOOTSTRAP_ASSET_MARKER) ? content : `${BOOTSTRAP_ASSET_MARKER}${content}`;
  fs.writeFileSync(destPath, payload, 'utf8');
  return true;
}

function stripBootstrapScriptTag(html) {
  const insertAt = findRealHeadEnd(html);
  if (insertAt === -1) {
    return html;
  }
  const tail = html.slice(insertAt);
  for (const candidate of [`\r\n    ${BOOTSTRAP_SCRIPT_TAG}`, `\n    ${BOOTSTRAP_SCRIPT_TAG}`]) {
    if (tail.startsWith(candidate)) {
      return `${html.slice(0, insertAt)}${tail.slice(candidate.length)}`;
    }
  }
  return html;
}

function installIosWebViewStatsBootstrap(nativePublicDir, extConfig) {
  const destPath = path.join(nativePublicDir, BOOTSTRAP_PUBLIC_FILE_NAME);
  const indexPath = path.join(nativePublicDir, 'index.html');
  const updaterConfig = extConfig?.plugins?.CapacitorUpdater ?? {};
  const statsUrl = updaterConfig.statsUrl;
  const allowModifyUrl = updaterConfig.allowModifyUrl === true;
  if (statsUrl === '' && !allowModifyUrl) {
    if (isHookManagedBootstrapAsset(destPath)) {
      fs.rmSync(destPath, { force: true });
    }
    if (fs.existsSync(indexPath)) {
      const html = fs.readFileSync(indexPath, 'utf8');
      const cleaned = stripBootstrapScriptTag(html);
      if (cleaned !== html) {
        fs.writeFileSync(indexPath, cleaned, 'utf8');
      }
    }
    return;
  }

  const defaultSrc = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    '..',
    'dist',
    'webview-stats-bootstrap.js',
  );
  const bootstrapSrc = process.env.CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH || defaultSrc;
  if (!fs.existsSync(bootstrapSrc)) {
    return;
  }

  if (!fs.existsSync(indexPath)) {
    return;
  }

  const html = fs.readFileSync(indexPath, 'utf8');
  const insertAt = findRealHeadEnd(html);
  if (insertAt === -1) {
    return;
  }

  if (!writeManagedBootstrapAsset(destPath, bootstrapSrc)) {
    console.warn(`[capgo] Skipping iOS webview stats bootstrap injection: ${BOOTSTRAP_PUBLIC_FILE_NAME} is app-supplied`);
    return;
  }
  if (!hasExecutableBootstrapScriptTag(html)) {
    const updatedHtml = `${html.slice(0, insertAt)}\n    ${BOOTSTRAP_SCRIPT_TAG}${html.slice(insertAt)}`;
    fs.writeFileSync(indexPath, updatedHtml, 'utf8');
  }
}

function readExtConfig() {
  const raw = process.env.CAPACITOR_CONFIG;
  if (!raw) {
    return {};
  }
  try {
    return JSON.parse(raw);
  } catch {
    return {};
  }
}

function main() {
  try {
    const platformName = process.env.CAPACITOR_PLATFORM_NAME;
    if (!platformName || platformName === 'web') {
      return;
    }

    const rootDir = process.env.CAPACITOR_ROOT_DIR;
    if (!rootDir) {
      return;
    }

    const extConfig = readExtConfig();
    const nativePublicDir = resolveNativePublicDir(rootDir, platformName, extConfig);
    if (!nativePublicDir) {
      return;
    }

    if (!fs.existsSync(nativePublicDir)) {
      return;
    }

    if (platformName === 'ios') {
      installIosWebViewStatsBootstrap(nativePublicDir, extConfig);
    }

    const outputFile = path.join(nativePublicDir, BUILTIN_HASHES_FILE_NAME);
    fs.rmSync(outputFile, { force: true });
    try {
      const files = collectWebBundleHashes(nativePublicDir, { outputFileAbs: outputFile });
      writeBuiltinHashesManifest(outputFile, files);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      console.warn(`[capgo] ${BUILTIN_HASHES_FILE_NAME} not generated: ${message}`);
    }
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.warn(`[capgo] ${BUILTIN_HASHES_FILE_NAME} hook failed: ${message}`);
  }
}

main();
