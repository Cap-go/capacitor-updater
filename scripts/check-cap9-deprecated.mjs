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

function parseArgs(argv) {
  const out = { dir: process.cwd(), workspace: false };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--workspace") {
      out.workspace = true;
      continue;
    }
    if (a === "--dir" || a === "--pluginDir") {
      out.dir = path.resolve(argv[++i] || ".");
      continue;
    }
  }
  return out;
}

function walkFiles(rootDir, exts) {
  const out = [];
  const stack = [rootDir];
  while (stack.length) {
    const dir = stack.pop();
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const e of entries) {
      if (e.isDirectory()) {
        if (SKIP_DIRS.has(e.name)) continue;
        stack.push(path.join(dir, e.name));
        continue;
      }
      if (!e.isFile()) continue;
      for (const ext of exts) {
        if (e.name.endsWith(ext)) {
          out.push(path.join(dir, e.name));
          break;
        }
      }
    }
  }
  out.sort();
  return out;
}

function collectPlatformFiles(pluginDir, cap) {
  const files = [];
  const errors = [];

  if (cap.android) {
    const androidSrc = typeof cap.android === "object" && cap.android.src ? cap.android.src : "android";
    const androidMain = path.join(pluginDir, androidSrc, "src", "main");
    if (!isDirectory(androidMain)) {
      errors.push(`Android: missing source directory ${path.relative(pluginDir, androidMain)}`);
    } else {
      const androidFiles = walkFiles(androidMain, [".java", ".kt"]);
      if (!androidFiles.length) {
        errors.push(`Android: 0 native source files (.java/.kt) found under ${path.relative(pluginDir, androidMain)}`);
      } else {
        files.push(...androidFiles);
      }
    }
  }

  if (cap.ios) {
    const iosSrc = typeof cap.ios === "object" && cap.ios.src ? cap.ios.src : "ios";
    const iosSources = path.join(pluginDir, iosSrc, "Sources");
    const iosDir = path.join(pluginDir, iosSrc);
    const iosRoot = isDirectory(iosSources) ? iosSources : isDirectory(iosDir) ? iosDir : null;
    if (!iosRoot) {
      errors.push(
        `iOS: missing source directory ${path.relative(pluginDir, iosSources)} (or ${path.relative(pluginDir, iosDir)})`,
      );
    } else {
      const iosFiles = walkFiles(iosRoot, [".swift"]).filter((f) => path.basename(f) !== "Package.swift");
      if (!iosFiles.length) {
        errors.push(
          `iOS: 0 native source files (.swift excluding Package.swift) found under ${path.relative(pluginDir, iosRoot)}`,
        );
      } else {
        files.push(...iosFiles);
      }
    }
  }

  const packageSwift = path.join(pluginDir, "Package.swift");
  if (isFile(packageSwift)) {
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

/**
 * @returns {boolean} true when the plugin passes
 */
function checkPluginDir(pluginDir, { requirePlatform = true } = {}) {
  const pkgPath = path.join(pluginDir, "package.json");

  if (!exists(pkgPath)) {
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
    if (requirePlatform) {
      const relDir = path.relative(process.cwd(), pluginDir) || ".";
      console.error(
        `[cap9-deprecated] ERROR: no Capacitor native platforms (capacitor.android or capacitor.ios) declared in ${relDir}/package.json`,
      );
      return false;
    }
    return true;
  }

  const { files, errors: setupErrors } = collectPlatformFiles(pluginDir, cap);

  const violations = [];
  for (const file of files) {
    for (const rule of RULES) {
      const hits = scanFile(file, rule);
      for (const hit of hits) {
        violations.push({
          rule: rule.id,
          file: path.relative(pluginDir, file),
          line: hit.line,
          text: hit.text,
        });
      }
    }
  }

  if (setupErrors.length || violations.length) {
    const relDir = path.relative(process.cwd(), pluginDir) || ".";
    console.error(`[cap9-deprecated] FAIL in ${relDir}`);
    for (const err of setupErrors) {
      console.error(`- ${err}`);
    }
    for (const v of violations) {
      console.error(`- ${v.rule}: ${v.file}:${v.line}: ${v.text}`);
    }
    return false;
  }

  return true;
}

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const args = parseArgs(process.argv);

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
