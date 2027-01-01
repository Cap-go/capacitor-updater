#!/usr/bin/env node
/**
 * Capacitor plugin wiring/name checker.
 *
 * Enforces that runtime plugin name matches across:
 * - JS: registerPlugin('Name')
 * - Android: @CapacitorPlugin(name = "Name")
 * - iOS: CAPBridgedPlugin jsName = "Name"
 *
 * And (when iOS is declared in package.json capacitor config):
 * - CocoaPods podspec s.name matches SwiftPM Package(name: ...) and .library(name: ...)
 *
 * Usage:
 *   node tools/check-capacitor-plugin-wiring.mjs            # checks current working dir
 *   node tools/check-capacitor-plugin-wiring.mjs --dir path # checks given plugin dir
 */

import fs from "node:fs";
import path from "node:path";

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
]);

function readText(p) {
  try {
    return fs.readFileSync(p, "utf8");
  } catch {
    return "";
  }
}

function exists(p) {
  try {
    fs.accessSync(p);
    return true;
  } catch {
    return false;
  }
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

function uniq(arr) {
  const out = [];
  for (const x of arr) {
    if (!x) continue;
    if (!out.includes(x)) out.push(x);
  }
  return out;
}

function parseArgs(argv) {
  const out = { dir: process.cwd() };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--dir" || a === "--pluginDir") {
      out.dir = path.resolve(argv[++i] || ".");
      continue;
    }
  }
  return out;
}

const args = parseArgs(process.argv);
const pluginDir = args.dir;
const pkgPath = path.join(pluginDir, "package.json");

if (!exists(pkgPath)) {
  console.error(`[wiring] ERROR: missing package.json in ${pluginDir}`);
  process.exit(2);
}

let pkg;
try {
  pkg = JSON.parse(readText(pkgPath));
} catch (e) {
  console.error(`[wiring] ERROR: invalid package.json (${pkgPath}): ${e?.message || e}`);
  process.exit(2);
}

const cap = typeof pkg.capacitor === "object" && pkg.capacitor ? pkg.capacitor : {};
const supportsAndroid = typeof cap.android === "object" && cap.android;
const supportsIos = typeof cap.ios === "object" && cap.ios;

// Not a Capacitor plugin package (e.g. meta/workspace package).
// We only enforce wiring rules for actual plugin packages declaring a `capacitor` config.
if (!supportsAndroid && !supportsIos) {
  process.exit(0);
}

// ---------------- JS (registerPlugin) ----------------
const jsSrcDir = path.join(pluginDir, "src");
let jsName = "";
if (exists(jsSrcDir)) {
  const jsFiles = walkFiles(jsSrcDir, [".ts", ".js"]);
  const reRegister = /registerPlugin(?:<[^>]*>)?\(\s*['"]([^'"]+)['"]/;
  for (const f of jsFiles) {
    const m = reRegister.exec(readText(f));
    if (m) {
      jsName = m[1];
      break;
    }
  }
}

// ---------------- Android (@CapacitorPlugin) ----------------
let androidNames = [];
if (supportsAndroid) {
  const androidMain = path.join(pluginDir, "android", "src", "main");
  const files = walkFiles(androidMain, [".java", ".kt"]);
  const foundAnnotations = [];
  for (const f of files) {
    const txt = readText(f);
    if (!txt.includes("@CapacitorPlugin")) continue;
    foundAnnotations.push(f);
    const m =
      /@CapacitorPlugin\(\s*name\s*=\s*"([^"]+)"/.exec(txt) ||
      /@CapacitorPlugin\(\s*name\s*=\s*([A-Za-z0-9_]+)\b/.exec(txt);
    if (m) androidNames.push(m[1]);
  }
  androidNames = uniq(androidNames);

  // Enforce explicit name attribute to prevent silent class-name drift.
  if (foundAnnotations.length && !androidNames.length) {
    console.error(
      `[wiring] ERROR: Android has @CapacitorPlugin but none specify name = \"...\". Add an explicit name to the plugin class.`
    );
    process.exit(1);
  }
}

// ---------------- iOS (jsName) ----------------
let iosJsNames = [];
if (supportsIos) {
  const iosDir = path.join(pluginDir, "ios");
  const scanRoot = exists(path.join(iosDir, "Sources")) ? path.join(iosDir, "Sources") : iosDir;
  const swiftFiles = walkFiles(scanRoot, [".swift"]);
  const reJsName = /\bjsName\s*=\s*"([^"]+)"/g;
  for (const f of swiftFiles) {
    const txt = readText(f);
    if (!txt.includes("jsName")) continue;
    let m;
    while ((m = reJsName.exec(txt))) iosJsNames.push(m[1]);
  }
  iosJsNames = uniq(iosJsNames);
}

// ---------------- Podspec/SPM ----------------
function parsePodspecName(podspecPath) {
  const txt = readText(podspecPath);
  const m = /\bs\.name\s*=\s*'([^']+)'/.exec(txt);
  return m ? m[1] : "";
}

function advanceSwiftBlockComment(src, start) {
  let i = start + 2;
  let depth = 1;
  let newlines = "";
  while (i < src.length && depth > 0) {
    if (src[i] === "/" && src[i + 1] === "*") {
      depth += 1;
      i += 2;
    } else if (src[i] === "*" && src[i + 1] === "/") {
      depth -= 1;
      i += 2;
    } else {
      if (src[i] === "\n") newlines += "\n";
      i += 1;
    }
  }
  return { nextIndex: i, text: newlines };
}

function tryAdvanceSwiftExtendedRegex(src, start) {
  let hashCount = 0;
  while (src[start + hashCount] === "#") hashCount += 1;
  if (hashCount === 0 || src[start + hashCount] !== "/") return null;
  const closeDelim = "/" + "#".repeat(hashCount);
  let i = start + hashCount + 1;
  let newlines = "";
  while (i < src.length) {
    if (src.startsWith(closeDelim, i)) {
      i += closeDelim.length;
      break;
    }
    if (src[i] === "\n") newlines += "\n";
    i += 1;
  }
  return { nextIndex: i, text: newlines || " " };
}

function advanceSwiftInterpolation(src, openParenIndex) {
  let i = openParenIndex + 1;
  let depth = 1;
  let prevNonWs = "(";
  while (i < src.length && depth > 0) {
    const ch = src[i];
    const next = src[i + 1];
    if (ch === "#") {
      const regex = tryAdvanceSwiftExtendedRegex(src, i);
      if (regex) {
        prevNonWs = "/";
        i = regex.nextIndex;
        continue;
      }
    }
    if (ch === '"' || ch === "#") {
      const lit = tryAdvanceSwiftString(src, i);
      if (lit) {
        prevNonWs = '"';
        i = lit.nextIndex;
        continue;
      }
    }
    if (ch === "/" && next === "/") {
      const nl = src.indexOf("\n", i + 2);
      i = nl === -1 ? src.length : nl + 1;
      continue;
    }
    if (ch === "/" && next === "*") {
      i = advanceSwiftBlockComment(src, i).nextIndex;
      continue;
    }
    if (ch === "/") {
      const bareRegex = tryAdvanceSwiftBareRegex(src, i, prevNonWs);
      if (bareRegex) {
        prevNonWs = "/";
        i = bareRegex.nextIndex;
        continue;
      }
    }
    if (ch === "(") depth += 1;
    else if (ch === ")") depth -= 1;
    if (ch !== " " && ch !== "\t" && ch !== "\n" && ch !== "\r") {
      prevNonWs = ch;
    }
    i += 1;
  }
  return i;
}

function advanceSwiftMultilineString(src, start, hashCount) {
  const closeDelim = '"""' + "#".repeat(hashCount);
  const escapePrefix = "\\" + "#".repeat(hashCount);
  let i = start + hashCount + 3;
  while (i < src.length) {
    if (src.startsWith(escapePrefix, i) && i + escapePrefix.length < src.length) {
      if (src[i + escapePrefix.length] === "(") {
        i = advanceSwiftInterpolation(src, i + escapePrefix.length);
      } else {
        i += escapePrefix.length + 1;
      }
      continue;
    }
    if (src.startsWith(closeDelim, i)) {
      i += closeDelim.length;
      break;
    }
    i += 1;
  }
  return { nextIndex: i, value: null };
}

function advanceSwiftSingleLineString(src, start, hashCount) {
  const closeDelim = '"' + "#".repeat(hashCount);
  const escapePrefix = "\\" + "#".repeat(hashCount);
  const contentStart = start + hashCount + 1;
  let i = contentStart;
  let hasInterpolation = false;
  let hasEscape = false;
  let closed = false;
  while (i < src.length) {
    if (src.startsWith(escapePrefix, i) && i + escapePrefix.length < src.length) {
      if (src[i + escapePrefix.length] === "(") {
        hasInterpolation = true;
        i = advanceSwiftInterpolation(src, i + escapePrefix.length);
      } else {
        hasEscape = true;
        i += escapePrefix.length + 1;
      }
      continue;
    }
    if (src.startsWith(closeDelim, i)) {
      const value = hasInterpolation || hasEscape ? null : src.slice(contentStart, i);
      i += closeDelim.length;
      closed = true;
      return { nextIndex: i, value };
    }
    i += 1;
  }
  return { nextIndex: i, value: closed ? "" : null };
}

function tryAdvanceSwiftString(src, start) {
  let hashCount = 0;
  while (src[start + hashCount] === "#") hashCount += 1;
  const quoteStart = start + hashCount;
  if (src[quoteStart] !== '"') return null;
  if (src.startsWith('"""', quoteStart)) {
    return advanceSwiftMultilineString(src, start, hashCount);
  }
  return advanceSwiftSingleLineString(src, start, hashCount);
}

function tryAdvanceSwiftBareRegex(src, start, prevNonWs) {
  const next = src[start + 1];
  if (!next || next === "/" || next === "*" || next === " " || next === "\t" || next === "\n" || next === "\r") {
    return null;
  }
  if (prevNonWs && !/[=([{:;,!?&|^+\-*~<>]/.test(prevNonWs)) {
    return null;
  }
  let i = start + 1;
  let charClassDepth = 0;
  let parenDepth = 0;
  while (i < src.length) {
    const ch = src[i];
    if (ch === "\n" || ch === "\r") return null;
    if (ch === "\\" && i + 1 < src.length) {
      i += 2;
      continue;
    }
    if (charClassDepth > 0) {
      if (ch === "[") charClassDepth += 1;
      else if (ch === "]") charClassDepth -= 1;
    } else if (ch === "[") {
      charClassDepth = 1;
    } else if (ch === "(") {
      parenDepth += 1;
    } else if (ch === ")") {
      if (parenDepth === 0) return null;
      parenDepth -= 1;
    } else if (ch === "/") {
      if (src[i - 1] === " " || src[i - 1] === "\t") return null;
      if (parenDepth !== 0) return null;
      return { nextIndex: i + 1, text: " " };
    }
    i += 1;
  }
  return null;
}

function tokenizeSwiftManifest(src) {
  let out = "";
  const strings = [];
  let prevNonWs = "";
  let i = 0;
  while (i < src.length) {
    const ch = src[i];
    const next = src[i + 1];
    if (ch === "#") {
      const regex = tryAdvanceSwiftExtendedRegex(src, i);
      if (regex) {
        out += regex.text;
        prevNonWs = "/";
        i = regex.nextIndex;
        continue;
      }
    }
    if (ch === '"' || ch === "#") {
      const lit = tryAdvanceSwiftString(src, i);
      if (lit) {
        const idx = strings.length;
        strings.push(lit.value);
        out += `"\0${idx}\0"`;
        prevNonWs = '"';
        i = lit.nextIndex;
        continue;
      }
    }
    if (ch === "/" && next === "/") {
      const nl = src.indexOf("\n", i + 2);
      i = nl === -1 ? src.length : nl;
    } else if (ch === "/" && next === "*") {
      const comment = advanceSwiftBlockComment(src, i);
      out += comment.text;
      i = comment.nextIndex;
    } else if (ch === "/") {
      const bareRegex = tryAdvanceSwiftBareRegex(src, i, prevNonWs);
      if (bareRegex) {
        out += bareRegex.text;
        prevNonWs = "/";
        i = bareRegex.nextIndex;
        continue;
      }
      out += ch;
      prevNonWs = ch;
      i += 1;
    } else {
      out += ch;
      if (ch !== " " && ch !== "\t" && ch !== "\n" && ch !== "\r") {
        prevNonWs = ch;
      }
      i += 1;
    }
  }
  return { code: out, strings };
}

function resolveSwiftStringExpr(expr, strings) {
  const parts = expr.split("+").map((p) => p.trim());
  if (!parts.length) return null;
  let out = "";
  for (const part of parts) {
    const match = /^"\0(\d+)\0"$/.exec(part);
    if (!match) return null;
    const val = strings[Number(match[1])];
    if (typeof val !== "string") return null;
    out += val;
  }
  return out;
}

function parseSpmNames(packageSwiftPath) {
  const { code, strings } = tokenizeSwiftManifest(readText(packageSwiftPath));
  const hasPackageDecl = /\bPackage\s*\(\s*name\s*:/.test(code);
  const pkgExprMatch = /\bPackage\s*\(\s*name\s*:\s*([^,)]+)\s*(?=[,)])/.exec(code);
  const resolvedPkg = pkgExprMatch ? resolveSwiftStringExpr(pkgExprMatch[1].trim(), strings) : null;
  const pkg = resolvedPkg ?? "";
  const hasUnresolvedPkgName = hasPackageDecl && resolvedPkg === null;
  const totalLibraryProducts = (code.match(/\.library\s*\(/g) || []).length;
  const hasLibraryProduct = totalLibraryProducts > 0;
  const libs = [];
  let resolvedLibraryProducts = 0;
  const reLib = /\.library\s*\(\s*name\s*:\s*([^,)]+)\s*(?=[,)])/g;
  let m;
  while ((m = reLib.exec(code))) {
    const value = resolveSwiftStringExpr(m[1].trim(), strings);
    if (value !== null) {
      resolvedLibraryProducts += 1;
      libs.push(value);
    }
  }
  const hasUnresolvedLibraryName = resolvedLibraryProducts < totalLibraryProducts;
  return {
    pkgName: pkg,
    hasPackageDecl,
    hasUnresolvedPkgName,
    libNames: uniq(libs),
    hasLibraryProduct,
    hasUnresolvedLibraryName,
  };
}

// ---------------- Validate ----------------
const errors = [];

if (!jsName) {
  errors.push("JS: no registerPlugin('...') found under src/");
}

if (supportsAndroid) {
  if (!androidNames.length) errors.push("Android: missing @CapacitorPlugin(name = \"...\")");
  if (jsName && androidNames.length && androidNames.some((n) => n !== jsName)) {
    errors.push(`Android: @CapacitorPlugin(name)=${JSON.stringify(androidNames)} != JS registerPlugin=${jsName}`);
  }
}

if (supportsIos) {
  if (!iosJsNames.length) errors.push('iOS: missing jsName = "..." in Swift sources');
  if (jsName && iosJsNames.length && iosJsNames.some((n) => n !== jsName)) {
    errors.push(`iOS: jsName=${JSON.stringify(iosJsNames)} != JS registerPlugin=${jsName}`);
  }

  const podspecs = fs
    .readdirSync(pluginDir, { withFileTypes: true })
    .filter((e) => e.isFile() && e.name.endsWith(".podspec"))
    .map((e) => path.join(pluginDir, e.name))
    .sort();
  if (!podspecs.length) errors.push("iOS: missing *.podspec at plugin root");
  if (podspecs.length > 1) errors.push(`iOS: multiple podspecs at plugin root: ${podspecs.map((p) => path.basename(p))}`);

  const pkgSwift = path.join(pluginDir, "Package.swift");
  if (!exists(pkgSwift)) {
    errors.push("iOS: missing Package.swift at plugin root");
  } else if (podspecs.length) {
    const podName = parsePodspecName(podspecs[0]);
    const {
      pkgName,
      hasPackageDecl,
      hasUnresolvedPkgName,
      libNames,
      hasLibraryProduct,
      hasUnresolvedLibraryName,
    } = parseSpmNames(pkgSwift);
    if (!podName) errors.push("Podspec: missing s.name = '...'");
    if (!hasPackageDecl || (!hasUnresolvedPkgName && !pkgName)) {
      errors.push('SPM: missing Package(name: "...")');
    }
    if (podName && pkgName && podName !== pkgName) {
      errors.push(`Podspec: s.name=${podName} != Package(name)=${pkgName}`);
    }
    if (!hasLibraryProduct) {
      errors.push('SPM: missing .library(name: "...") product in Package.swift');
    } else if (!hasUnresolvedLibraryName && pkgName && libNames.length && !libNames.includes(pkgName)) {
      errors.push(`SPM: Package(name)=${pkgName} not present in .library(name) list ${JSON.stringify(libNames)}`);
    }
  }
}

if (errors.length) {
  const relDir = path.relative(process.cwd(), pluginDir) || ".";
  console.error(`[wiring] FAIL in ${relDir}`);
  for (const e of errors) console.error(`- ${e}`);
  process.exit(1);
}

process.exit(0);
