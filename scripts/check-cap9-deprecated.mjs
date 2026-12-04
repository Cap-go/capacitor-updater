#!/usr/bin/env node
/**
 * Capacitor 9 deprecated native API guard.
 *
 * Fails when plugin native sources still use APIs removed in Capacitor 9.
 * Does not flag Cordova SwiftPM product dependencies (still required on Cap 8).
 *
 * Usage:
 *   node scripts/check-cap9-deprecated.mjs
 *   node scripts/check-cap9-deprecated.mjs --workspace
 *   node scripts/check-cap9-deprecated.mjs --dir path
 */

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const SKIP_DIRS = new Set([
  "node_modules",
  "dist",
  "build",
  ".build",
  ".gradle",
  "Pods",
  "DerivedData",
  ".swiftpm",
  ".git",
  "example-app",
]);

/** @type {{ id: string, pattern: RegExp, exts: string[], ignoreLine?: RegExp }[]} */
const RULES = [
  {
    id: "hasOption",
    pattern: /\bhasOption\s*\(/,
    exts: [".java", ".kt", ".swift"],
  },
  {
    id: "getConfigValue",
    pattern: /\bgetConfigValue\s*\(/,
    exts: [".java", ".kt", ".swift"],
  },
  {
    id: "@NativePlugin",
    pattern: /@NativePlugin\b/,
    exts: [".java", ".kt"],
  },
  {
    id: "saveCall",
    pattern: /\bsaveCall\s*\(/,
    exts: [".java", ".kt", ".swift"],
  },
  {
    id: "getSavedCall",
    pattern: /\bgetSavedCall\s*\(/,
    exts: [".java", ".kt", ".swift"],
  },
  {
    id: "freeSavedCall",
    pattern: /\bfreeSavedCall\s*\(/,
    exts: [".java", ".kt", ".swift"],
  },
  {
    id: "releaseCall",
    pattern: /\breleaseCall\s*\(/,
    exts: [".java", ".kt", ".swift"],
    ignoreLine: /\.releaseCall\s*\(\s*withID:/,
  },
  {
    id: "pluginRequestPermission",
    pattern: /\bpluginRequestPermissions?\s*\(/,
    exts: [".java", ".kt"],
  },
  {
    id: "pluginRequestAllPermissions",
    pattern: /\bpluginRequestAllPermissions\s*\(/,
    exts: [".java", ".kt"],
  },
  {
    id: "hasDefinedPermissions",
    pattern: /\bhasDefinedPermissions\s*\(/,
    exts: [".java", ".kt"],
  },
  {
    id: "CAPBridge",
    pattern: /\bCAPBridge\./,
    exts: [".swift"],
  },
  {
    id: "CAPNotifications",
    pattern: /\bCAPNotifications\b/,
    exts: [".swift"],
  },
  {
    id: "swiftWebKitCallAsyncJavaScriptOverlay",
    pattern: /\bcallAsyncJavaScript\s*\(/,
    exts: [".swift"],
    ignoreLine: /__callAsyncJavaScript\s*\(/,
  },
  {
    id: "swiftWebKitEvaluateJavaScriptContentWorldOverlay",
    pattern: /\bevaluateJavaScript\s*\([^)]*\bin\s*:/,
    exts: [".swift"],
  },
  {
    id: "swiftWebKitCreatePDFOverlay",
    pattern: /\bcreatePDF\s*\(/,
    exts: [".swift"],
  },
  {
    id: "swiftWebKitCreateWebArchiveDataOverlay",
    pattern: /\bcreateWebArchiveData\s*\(/,
    exts: [".swift"],
  },
];

const CORDova_SPM_LINE =
  /\.product\s*\(\s*name\s*:\s*"Cordova"\s*,\s*package\s*:\s*"capacitor-swift-pm"\s*\)/;

function readText(p) {
  return fs.readFileSync(p, "utf8");
}

function exists(p) {
  try {
    fs.accessSync(p);
    return true;
  } catch {
    return false;
  }
}

function isDirectory(p) {
  try {
    return fs.statSync(p).isDirectory();
  } catch {
    return false;
  }
}

function isFile(p) {
  try {
    return fs.statSync(p).isFile();
  } catch {
    return false;
  }
}

function canonicalizeExisting(p) {
  try {
    return fs.realpathSync(p);
  } catch {
    return null;
  }
}

function isWithinRoot(candidate, root) {
  const normalizedRoot = path.resolve(root);
  const normalizedCandidate = path.resolve(candidate);
  return normalizedCandidate === normalizedRoot || normalizedCandidate.startsWith(normalizedRoot + path.sep);
}

function resolveSubPath(baseDir, ...segments) {
  const target = path.resolve(baseDir, ...segments);
  if (!isWithinRoot(target, baseDir)) {
    return null;
  }
  const canonicalBase = canonicalizeExisting(baseDir);
  const canonicalTarget = canonicalizeExisting(target);
  if (canonicalBase && canonicalTarget && !isWithinRoot(canonicalTarget, canonicalBase)) {
    return null;
  }
  return target;
}

function resolveCliDir(rawDir, allowedRoots) {
  const candidate = path.resolve(rawDir || ".");
  for (const root of allowedRoots) {
    if (isWithinRoot(candidate, root)) {
      return candidate;
    }
  }
  throw new Error(`Refusing to scan directory outside allowed workspace/temp roots: ${candidate}`);
}

function parseArgs(argv, allowedRoots) {
  const out = { dir: process.cwd(), workspace: false };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--workspace") {
      out.workspace = true;
      continue;
    }
    if (a === "--dir" || a === "--pluginDir") {
      out.dir = resolveCliDir(argv[++i] || ".", allowedRoots);
      continue;
    }
  }
  return out;
}

function walkFiles(rootDir, exts) {
  const out = [];
  const canonicalRoot = canonicalizeExisting(rootDir) || path.resolve(rootDir);
  const stack = [canonicalRoot];
  while (stack.length) {
    const dir = stack.pop();
    if (!isWithinRoot(dir, canonicalRoot)) {
      continue;
    }
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const e of entries) {
      if (e.isSymbolicLink()) continue;
      const nextPath = resolveSubPath(dir, e.name);
      if (!nextPath) continue;
      if (e.isDirectory()) {
        if (SKIP_DIRS.has(e.name)) continue;
        stack.push(nextPath);
        continue;
      }
      if (!e.isFile()) continue;
      if (exts.some((ext) => e.name.endsWith(ext))) {
        out.push(nextPath);
      }
    }
  }
  out.sort((a, b) => a.localeCompare(b));
  return out;
}

function collectAndroidFiles(pluginDir, androidConfig) {
  const androidSrc = typeof androidConfig === "object" && androidConfig.src ? androidConfig.src : "android";
  const androidMain = resolveSubPath(pluginDir, androidSrc, "src", "main");
  if (!androidMain) {
    return { files: [], error: `Android: source path escapes plugin directory (${androidSrc})` };
  }
  if (!isDirectory(androidMain)) {
    return { files: [], error: `Android: missing source directory ${path.relative(pluginDir, androidMain)}` };
  }
  const androidFiles = walkFiles(androidMain, [".java", ".kt"]);
  if (!androidFiles.length) {
    return {
      files: [],
      error: `Android: 0 native source files (.java/.kt) found under ${path.relative(pluginDir, androidMain)}`,
    };
  }
  return { files: androidFiles, error: null };
}

function resolveIosRoot(pluginDir, iosSrc) {
  const iosSources = resolveSubPath(pluginDir, iosSrc, "Sources");
  const iosDir = resolveSubPath(pluginDir, iosSrc);
  if (!iosSources || !iosDir) {
    return { root: null, error: `iOS: source path escapes plugin directory (${iosSrc})` };
  }
  if (isDirectory(iosSources)) {
    return { root: iosSources, error: null };
  }
  if (isDirectory(iosDir)) {
    return { root: iosDir, error: null };
  }
  return {
    root: null,
    error: `iOS: missing source directory ${path.relative(pluginDir, iosSources)} (or ${path.relative(pluginDir, iosDir)})`,
  };
}

function collectIosFiles(pluginDir, iosConfig) {
  const iosSrc = typeof iosConfig === "object" && iosConfig.src ? iosConfig.src : "ios";
  const { root: iosRoot, error } = resolveIosRoot(pluginDir, iosSrc);
  if (error || !iosRoot) {
    return { files: [], error };
  }
  const iosFiles = walkFiles(iosRoot, [".swift"]).filter((f) => path.basename(f) !== "Package.swift");
  if (!iosFiles.length) {
    return {
      files: [],
      error: `iOS: 0 native source files (.swift excluding Package.swift) found under ${path.relative(pluginDir, iosRoot)}`,
    };
  }
  return { files: iosFiles, error: null };
}

function collectPlatformFiles(pluginDir, cap) {
  const files = [];
  const errors = [];

  if (cap.android) {
    const androidResult = collectAndroidFiles(pluginDir, cap.android);
    if (androidResult.error) errors.push(androidResult.error);
    else files.push(...androidResult.files);
  }

  if (cap.ios) {
    const iosResult = collectIosFiles(pluginDir, cap.ios);
    if (iosResult.error) errors.push(iosResult.error);
    else files.push(...iosResult.files);
  }

  const packageSwift = resolveSubPath(pluginDir, "Package.swift");
  if (packageSwift && isFile(packageSwift)) {
    files.push(packageSwift);
  }

  return { files, errors };
}

function scanFile(filePath, rule) {
  const ext = path.extname(filePath);
  if (!rule.exts.includes(ext)) return [];

  const txt = readText(filePath);
  const lines = txt.split(/\r?\n/);
  const hits = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const trimmed = line.trimStart();
    if (trimmed.startsWith("//") || trimmed.startsWith("*")) {
      continue;
    }
    if (filePath.endsWith("Package.swift") && CORDova_SPM_LINE.test(line)) {
      continue;
    }
    if (rule.ignoreLine?.test(line)) continue;
    if (rule.pattern.test(line)) {
      hits.push({ line: i + 1, text: line.trim() });
    }
  }
  return hits;
}

function listWorkspacePluginDirs(repoRoot) {
  const packagesRoot = path.join(repoRoot, "packages");
  if (!exists(packagesRoot)) return [];
  return fs
    .readdirSync(packagesRoot, { withFileTypes: true })
    .filter((e) => e.isDirectory())
    .map((e) => path.join(packagesRoot, e.name))
    .filter((dir) => {
      const pkgPath = path.join(dir, "package.json");
      if (!exists(pkgPath)) return false;
      try {
        const pkg = JSON.parse(readText(pkgPath));
        const cap = typeof pkg.capacitor === "object" && pkg.capacitor ? pkg.capacitor : {};
        return Boolean(cap.android || cap.ios);
      } catch {
        return false;
      }
    })
    .sort();
}

function collectViolations(pluginDir, files) {
  const violations = [];
  for (const file of files) {
    for (const rule of RULES) {
      for (const hit of scanFile(file, rule)) {
        violations.push({
          rule: rule.id,
          file: path.relative(pluginDir, file),
          line: hit.line,
          text: hit.text,
        });
      }
    }
  }
  return violations;
}

function reportPluginFailures(pluginDir, setupErrors, violations) {
  const relDir = path.relative(process.cwd(), pluginDir) || ".";
  console.error(`[cap9-deprecated] FAIL in ${relDir}`);
  for (const err of setupErrors) {
    console.error(`- ${err}`);
  }
  for (const v of violations) {
    console.error(`- ${v.rule}: ${v.file}:${v.line}: ${v.text}`);
  }
}

/**
 * @returns {boolean} true when the plugin passes
 */
function checkPluginDir(pluginDir, { requirePlatform = true } = {}) {
  const pkgPath = resolveSubPath(pluginDir, "package.json");

  if (!pkgPath || !exists(pkgPath)) {
    console.error(`[cap9-deprecated] ERROR: missing package.json in ${pluginDir}`);
    return false;
  }

  let pkg;
  try {
    pkg = JSON.parse(readText(pkgPath));
  } catch (e) {
    console.error(`[cap9-deprecated] ERROR: invalid package.json (${pkgPath}): ${e?.message || e}`);
    return false;
  }

  const cap = typeof pkg.capacitor === "object" && pkg.capacitor ? pkg.capacitor : {};
  if (!cap.android && !cap.ios) {
    if (!requirePlatform) {
      return true;
    }
    const relDir = path.relative(process.cwd(), pluginDir) || ".";
    console.error(
      `[cap9-deprecated] ERROR: no Capacitor native platforms (capacitor.android or capacitor.ios) declared in ${relDir}/package.json`,
    );
    return false;
  }

  const { files, errors: setupErrors } = collectPlatformFiles(pluginDir, cap);
  const violations = collectViolations(pluginDir, files);

  if (setupErrors.length || violations.length) {
    reportPluginFailures(pluginDir, setupErrors, violations);
    return false;
  }

  return true;
}

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const allowedCliRoots = [process.cwd(), repoRoot, os.tmpdir()];
try {
  allowedCliRoots.push(fs.realpathSync(os.tmpdir()));
} catch {
  // Ignore if tmpdir realpath is unavailable.
}
const args = parseArgs(process.argv, allowedCliRoots);

if (args.workspace) {
  const pluginDirs = listWorkspacePluginDirs(repoRoot);
  if (!pluginDirs.length) {
    console.error("[cap9-deprecated] ERROR: no Capacitor plugin packages found under packages/*");
    process.exit(2);
  }
  let failed = false;
  for (const dir of pluginDirs) {
    if (!checkPluginDir(dir, { requirePlatform: false })) failed = true;
  }
  if (failed) process.exit(1);
  console.log(`[cap9-deprecated] OK (${pluginDirs.length} plugin package(s) scanned)`);
  process.exit(0);
}

const ok = checkPluginDir(args.dir, { requirePlatform: true });
process.exit(ok ? 0 : 1);
