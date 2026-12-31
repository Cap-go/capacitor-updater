#!/usr/bin/env node
/**
 * Ensures every iOS XCTestCase class in CapacitorUpdaterPluginTests is listed in
 * a CI shard (-only-testing), except excluded benches. Shards are declared in
 * .github/workflows/test.yml; the core shard script can add whole classes too.
 */

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { execFileSync } from "node:child_process";

const defaultRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

/** Timing-only; scripts/test-ios.sh skips it in CI via -skip-testing. */
const EXCLUDED = new Set(["InstallPerfTests"]);

export function walkSwiftFiles(dir) {
  const out = [];
  const stack = [dir];
  while (stack.length > 0) {
    const current = stack.pop();
    for (const entry of fs.readdirSync(current, { withFileTypes: true })) {
      const fullPath = path.join(current, entry.name);
      if (entry.isDirectory()) {
        stack.push(fullPath);
      } else if (entry.isFile() && entry.name.endsWith(".swift")) {
        out.push(fullPath);
      }
    }
  }
  out.sort((a, b) => a.localeCompare(b));
  return out;
}

function verifyCoreShardCoverage(testsDir, coreShards, shardScriptPath) {
  const source = fs.readFileSync(path.join(testsDir, "CapacitorUpdaterPluginTests.swift"), "utf8");
  const prefix = "-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/";
  const expected = new Set([...source.matchAll(/func\s+(test\w+)/g)].map((match) => prefix + match[1]));
  if (expected.size === 0) {
    throw new Error("No CapacitorUpdaterTests methods discovered in CapacitorUpdaterPluginTests.swift");
  }
  const counts = new Map();
  const classes = new Map();
  for (const shard of coreShards) {
    const output = execFileSync(shardScriptPath, [shard], {
      encoding: "utf8",
    });
    for (const test of output.trim().split("\n").filter(Boolean)) {
      const className = test.match(/^-only-testing:CapacitorUpdaterPluginTests\/(\w+)$/)?.[1];
      const target = className ? classes : counts;
      const key = className ?? test;
      target.set(key, (target.get(key) ?? 0) + 1);
    }
  }
  if (counts.size !== expected.size || [...expected].some((test) => counts.get(test) !== 1)) {
    throw new Error("Core CI shards must select every CapacitorUpdaterTests method exactly once.");
  }
  const repeated = [...classes].filter(([, count]) => count !== 1).map(([name]) => name);
  if (repeated.length > 0) {
    throw new Error(`Core CI shards select these classes more than once: ${repeated.join(", ")}`);
  }
  console.log(`Core shard coverage OK (${expected.size} tests across ${coreShards.length} shards).`);
  return [...classes.keys()];
}

function collectTestClassCoverage(testsDir, listed, hasCoreShards) {
  const classRe = /(?:final\s+)?class\s+(\w+)\s*:\s*XCTestCase/g;
  const missing = [];
  let discoveredClasses = 0;

  for (const filePath of walkSwiftFiles(testsDir)) {
    const text = fs.readFileSync(filePath, "utf8");
    for (const match of text.matchAll(classRe)) {
      discoveredClasses += 1;
      const name = match[1];
      if (EXCLUDED.has(name) || (name === "CapacitorUpdaterTests" && hasCoreShards)) {
        continue;
      }
      if (!listed.has(name)) {
        missing.push(name);
      }
    }
  }

  return { discoveredClasses, missing };
}

export function checkIosTestShards({
  root = defaultRoot,
  testsDir = path.join(root, "ios/Tests/CapacitorUpdaterPluginTests"),
  workflowPath = path.join(root, ".github/workflows/test.yml"),
  shardScriptPath = path.join(root, "scripts/ci/ios-capacitor-updater-core-shard-args.sh"),
} = {}) {
  const workflow = fs.readFileSync(workflowPath, "utf8").replaceAll("\r\n", "\n");
  const testIosBlock =
    workflow.match(/^ {2}test_ios:[\s\S]*?(?=^ {2}[a-zA-Z0-9_-]+:|$(?!\n))/m)?.[0] ?? "";
  if (!testIosBlock) {
    throw new Error(`Missing test_ios job block in ${workflowPath}`);
  }

  const activeTestIosLines = testIosBlock
    .split("\n")
    .filter((line) => {
      const trimmed = line.trim();
      return trimmed.length > 0 && !trimmed.startsWith("#");
    })
    .join("\n");
  const listed = new Set(
    [...activeTestIosLines.matchAll(/-only-testing:CapacitorUpdaterPluginTests\/(\w+)/g)].map((m) => m[1])
  );
  const coreShards = [
    ...activeTestIosLines.matchAll(
      /select_cmd:\s*scripts\/ci\/ios-capacitor-updater-core-shard-args\.sh (\S+)/g
    ),
  ].map((match) => match[1]);

  if (coreShards.length === 0) {
    throw new Error(`No core iOS test shards discovered in test_ios job in ${workflowPath}`);
  }

  for (const name of verifyCoreShardCoverage(testsDir, coreShards, shardScriptPath)) {
    if (listed.has(name)) {
      throw new Error(`${name} runs in both test.yml and a core shard.`);
    }
    listed.add(name);
  }

  const { discoveredClasses, missing } = collectTestClassCoverage(testsDir, listed, coreShards.length > 0);

  if (discoveredClasses === 0) {
    throw new Error(`No XCTestCase classes discovered under ${testsDir}`);
  }

  if (missing.length > 0) {
    throw new Error(
      "iOS test classes missing from test.yml CI shards (add -only-testing or EXCLUDED if intentional):\n" +
        missing.map((c) => `  - ${c}`).join("\n")
    );
  }

  console.log(`iOS test shard coverage OK (${listed.size} -only-testing entries, ${EXCLUDED.size} excluded).`);
  return { listed, coreShards, discoveredClasses };
}

function isMainModule() {
  if (!process.argv[1]) return false;
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
  }
}

if (isMainModule()) {
  try {
    checkIosTestShards();
  } catch (err) {
    console.error(err?.message || err);
    process.exit(1);
  }
}
