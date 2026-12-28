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
const BOOTSTRAP_SCRIPT_TAG = `<script src="/${BOOTSTRAP_PUBLIC_FILE_NAME}"></script>`;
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

function isHtmlWhitespace(ch) {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f';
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
      if (name === tagName) {
        const gt = findTagEnd(html, end - 1);
        return gt === -1 ? html.length : gt + 1;
      }
    }
    i = lt + 1;
  }
  return html.length;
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

function isExecutableBootstrapAttrMap(attrMap) {
  const rawSrc = attrMap.get('src');
  if (!rawSrc) {
    return false;
  }
  const cleanSrc = rawSrc.trim().split(/[?#]/, 1)[0];
  if (cleanSrc !== BOOTSTRAP_PUBLIC_FILE_NAME && !cleanSrc.endsWith(`/${BOOTSTRAP_PUBLIC_FILE_NAME}`)) {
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
  let templateDepth = 0;
  let i = 0;
  while (i < html.length) {
    const lt = html.indexOf('<', i);
    if (lt === -1) {
      return -1;
    }
    if (html.startsWith('<!--', lt)) {
      const endComment = html.indexOf('-->', lt + 4);
      i = endComment === -1 ? html.length : endComment + 3;
      continue;
    }
    if (html[lt + 1] === '/') {
      const { name } = readTagName(html, lt + 2);
      const gt = findTagEnd(html, lt);
      if (gt === -1) {
        return -1;
      }
      if (name === 'template' && templateDepth > 0) {
        templateDepth -= 1;
      }
      i = gt + 1;
      continue;
    }
    const { name, end } = readTagName(html, lt + 1);
    const gt = findTagEnd(html, lt);
    if (gt === -1) {
      return -1;
    }
    if (name === 'template') {
      templateDepth += 1;
      i = gt + 1;
      continue;
    }
    if (templateDepth === 0 && name === 'head') {
      const nextCh = html[end];
      if (!nextCh || isHtmlWhitespace(nextCh) || nextCh === '/' || nextCh === '>') {
        return gt + 1;
      }
    }
    if (name === 'script' || name === 'style') {
      i = findClosingTagEnd(html, gt + 1, name);
      continue;
    }
    i = gt + 1;
  }
  return -1;
}

function hasExecutableBootstrapScriptTag(html) {
  let templateDepth = 0;
  let i = 0;
  while (i < html.length) {
    const lt = html.indexOf('<', i);
    if (lt === -1) {
      return false;
    }
    if (html.startsWith('<!--', lt)) {
      const endComment = html.indexOf('-->', lt + 4);
      i = endComment === -1 ? html.length : endComment + 3;
      continue;
    }
    if (html[lt + 1] === '/') {
      const { name } = readTagName(html, lt + 2);
      const gt = findTagEnd(html, lt);
      if (gt === -1) {
        return false;
      }
      if (name === 'template' && templateDepth > 0) {
        templateDepth -= 1;
      }
      i = gt + 1;
      continue;
    }
    const { name, end } = readTagName(html, lt + 1);
    const gt = findTagEnd(html, lt);
    if (gt === -1) {
      return false;
    }
    if (name === 'template') {
      templateDepth += 1;
      i = gt + 1;
      continue;
    }
    if (name === 'script') {
      const nextCh = html[end];
      if (templateDepth === 0 && (!nextCh || isHtmlWhitespace(nextCh) || nextCh === '/' || nextCh === '>')) {
        const attrMap = parseHtmlAttributes(html.slice(end, gt));
        if (isExecutableBootstrapAttrMap(attrMap)) {
          return true;
        }
      }
      i = findClosingTagEnd(html, gt + 1, 'script');
      continue;
    }
    if (name === 'style') {
      i = findClosingTagEnd(html, gt + 1, 'style');
      continue;
    }
    i = gt + 1;
  }
  return false;
}

function stripBootstrapScriptTag(html) {
  return html
    .replaceAll(`\r\n    ${BOOTSTRAP_SCRIPT_TAG}`, '')
    .replaceAll(`\n    ${BOOTSTRAP_SCRIPT_TAG}`, '')
    .replaceAll(BOOTSTRAP_SCRIPT_TAG, '');
}

function installIosWebViewStatsBootstrap(nativePublicDir, extConfig) {
  const destPath = path.join(nativePublicDir, BOOTSTRAP_PUBLIC_FILE_NAME);
  const indexPath = path.join(nativePublicDir, 'index.html');
  const updaterConfig = extConfig?.plugins?.CapacitorUpdater ?? {};
  const statsUrl = updaterConfig.statsUrl;
  const allowModifyUrl = updaterConfig.allowModifyUrl === true;
  if (statsUrl === '' && !allowModifyUrl) {
    fs.rmSync(destPath, { force: true });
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

  fs.copyFileSync(bootstrapSrc, destPath);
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
