#!/usr/bin/env node
/**
 * Gradle 10 readiness guard for android/build.gradle.
 *
 * Usage: node scripts/check-android-gradle10.mjs
 */

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const repoRoot = join(dirname(fileURLToPath(import.meta.url)), '..');
const gradlePath = join(repoRoot, 'android', 'build.gradle');
const src = readFileSync(gradlePath, 'utf8');

const violations = [];

if (/\bproject\.hasProperty\s*\(/.test(src)) {
  violations.push('android/build.gradle must use rootProject.hasProperty(), not project.hasProperty()');
}

for (const line of src.split(/\r?\n/)) {
  if (/^\s*exceptionFormat\s+"/.test(line) && !/^\s*exceptionFormat\s*=/.test(line)) {
    violations.push(`android/build.gradle: use exceptionFormat = "..." assignment syntax (${line.trim()})`);
  }
}

if (violations.length) {
  console.error('[check-android-gradle10] FAIL');
  for (const v of violations) {
    console.error(`- ${v}`);
  }
  process.exit(1);
}

console.log('[check-android-gradle10] OK');
assert.ok(true);