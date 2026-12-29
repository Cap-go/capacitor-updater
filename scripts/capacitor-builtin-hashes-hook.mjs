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
  const headMatch = /<head(?:\s[^>]*)?>/i.exec(html);
  if (!headMatch) {
    return;
  }

  fs.copyFileSync(bootstrapSrc, destPath);
  if (!html.includes(BOOTSTRAP_PUBLIC_FILE_NAME)) {
    const insertAt = headMatch.index + headMatch[0].length;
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
