#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { checkIosTestShards } from './check-ios-test-shards.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const cap9Script = path.join(root, 'scripts/check-cap9-deprecated.mjs');
const wiringScript = path.join(root, 'scripts/check-capacitor-plugin-wiring.mjs');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-ci-guards-'));

function assert(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

function writeFile(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, content, 'utf8');
}

function runNode(scriptPath, args) {
  return spawnSync(process.execPath, [scriptPath, ...args], { encoding: 'utf8' });
}

function assertThrows(fn, expectedSubstring, label) {
  let threw = false;
  try {
    fn();
  } catch (err) {
    threw = true;
    const msg = String(err?.message || err);
    assert(msg.includes(expectedSubstring), `${label}: expected error containing "${expectedSubstring}", got "${msg}"`);
  }
  assert(threw, `${label}: expected function to throw`);
}

try {
  // ---------------- check-cap9-deprecated.mjs ----------------

  // 1. Single-plugin mode with neither android nor ios declared must fail
  const noPlatformsDir = path.join(tmp, 'cap9-no-platforms');
  writeFile(path.join(noPlatformsDir, 'package.json'), JSON.stringify({ name: 'test-plugin' }));
  const noPlatformsRes = runNode(cap9Script, ['--dir', noPlatformsDir]);
  assert(noPlatformsRes.status !== 0, 'cap9: must fail in single-plugin mode when no platforms declared');

  // 2. Declared Android platform with missing android/src/main must fail
  const missingAndroidDir = path.join(tmp, 'cap9-missing-android');
  writeFile(
    path.join(missingAndroidDir, 'package.json'),
    JSON.stringify({ name: 'test-plugin', capacitor: { android: { src: 'android' } } }),
  );
  const missingAndroidRes = runNode(cap9Script, ['--dir', missingAndroidDir]);
  assert(missingAndroidRes.status !== 0, 'cap9: must fail when declared android root is missing');

  // 3. Declared Android platform with 0 native source files must fail
  const emptyAndroidDir = path.join(tmp, 'cap9-empty-android');
  writeFile(
    path.join(emptyAndroidDir, 'package.json'),
    JSON.stringify({ name: 'test-plugin', capacitor: { android: { src: 'android' } } }),
  );
  fs.mkdirSync(path.join(emptyAndroidDir, 'android/src/main'), { recursive: true });
  const emptyAndroidRes = runNode(cap9Script, ['--dir', emptyAndroidDir]);
  assert(emptyAndroidRes.status !== 0, 'cap9: must fail when declared android root has 0 source files');

  // 4. Declared iOS platform with missing ios directory must fail
  const missingIosDir = path.join(tmp, 'cap9-missing-ios');
  writeFile(
    path.join(missingIosDir, 'package.json'),
    JSON.stringify({ name: 'test-plugin', capacitor: { ios: { src: 'ios' } } }),
  );
  const missingIosRes = runNode(cap9Script, ['--dir', missingIosDir]);
  assert(missingIosRes.status !== 0, 'cap9: must fail when declared ios root is missing');

  // 5. Declared iOS platform with 0 native .swift files (even with Package.swift present) must fail
  const onlyPackageSwiftDir = path.join(tmp, 'cap9-only-packageswift');
  writeFile(
    path.join(onlyPackageSwiftDir, 'package.json'),
    JSON.stringify({ name: 'test-plugin', capacitor: { ios: { src: 'ios' } } }),
  );
  fs.mkdirSync(path.join(onlyPackageSwiftDir, 'ios/Sources'), { recursive: true });
  writeFile(path.join(onlyPackageSwiftDir, 'Package.swift'), '// swift-tools-version: 5.9\n');
  writeFile(path.join(onlyPackageSwiftDir, 'ios/Sources/Package.swift'), '// swift-tools-version: 5.9\n');
  const onlyPackageSwiftRes = runNode(cap9Script, ['--dir', onlyPackageSwiftDir]);
  assert(
    onlyPackageSwiftRes.status !== 0,
    'cap9: must fail when declared ios root has 0 native .swift files (excluding Package.swift)',
  );

  // 6. Valid plugin with clean Android & iOS native sources must pass
  const validCap9Dir = path.join(tmp, 'cap9-valid');
  writeFile(
    path.join(validCap9Dir, 'package.json'),
    JSON.stringify({
      name: 'test-plugin',
      capacitor: { android: { src: 'android' }, ios: { src: 'ios' } },
    }),
  );
  writeFile(path.join(validCap9Dir, 'android/src/main/java/TestPlugin.java'), 'class TestPlugin {}\n');
  writeFile(path.join(validCap9Dir, 'ios/Sources/TestPlugin/TestPlugin.swift'), 'class TestPlugin {}\n');
  const validCap9Res = runNode(cap9Script, ['--dir', validCap9Dir]);
  assert(validCap9Res.status === 0, `cap9: valid plugin must pass, stderr=${validCap9Res.stderr}`);

  // 6b. Symlinked ios/Sources escaping plugin root must be rejected
  const symlinkCap9Dir = path.join(tmp, 'cap9-symlink-escape');
  const outsideIosDir = path.join(tmp, 'outside-ios-sources');
  writeFile(
    path.join(symlinkCap9Dir, 'package.json'),
    JSON.stringify({ name: 'test-plugin', capacitor: { ios: { src: 'ios' } } }),
  );
  writeFile(path.join(outsideIosDir, 'Outside.swift'), 'class Outside {}\n');
  fs.mkdirSync(path.join(symlinkCap9Dir, 'ios'), { recursive: true });
  fs.symlinkSync(outsideIosDir, path.join(symlinkCap9Dir, 'ios', 'Sources'), 'dir');
  const symlinkCap9Res = runNode(cap9Script, ['--dir', symlinkCap9Dir]);
  assert(symlinkCap9Res.status !== 0, 'cap9: must reject symlinked ios/Sources escaping plugin root');
  assert(
    symlinkCap9Res.stderr.includes('escapes plugin directory'),
    `cap9: expected escape error for symlinked ios/Sources, got: ${symlinkCap9Res.stderr}`,
  );

  // ---------------- check-capacitor-plugin-wiring.mjs ----------------

  // 7. Missing .library(name: "...") in Package.swift must fail (not vacuously pass)
  const missingLibDir = path.join(tmp, 'wiring-missing-lib');
  writeFile(
    path.join(missingLibDir, 'package.json'),
    JSON.stringify({
      name: 'test-plugin',
      capacitor: { ios: { src: 'ios' } },
    }),
  );
  writeFile(path.join(missingLibDir, 'src/index.ts'), "registerPlugin('TestPlugin');\n");
  writeFile(path.join(missingLibDir, 'ios/Sources/TestPlugin.swift'), 'public let jsName = "TestPlugin"\n');
  writeFile(path.join(missingLibDir, 'TestPlugin.podspec'), "Pod::Spec.new { |s| s.name = 'TestPlugin' }\n");
  writeFile(path.join(missingLibDir, 'Package.swift'), 'let package = Package(name: "TestPlugin", products: [])\n');
  const missingLibRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(missingLibRes.status !== 0, 'wiring: must fail when Package.swift has no .library product');
  assert(
    missingLibRes.stderr.includes('SPM: missing .library(name: "...") product in Package.swift'),
    `wiring: expected missing .library error, got: ${missingLibRes.stderr}`,
  );

  // 7b. Commented-out .library products must not satisfy validation
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let package = Package(',
      '  name: "TestPlugin",',
      '  products: [',
      '    // .library(name: "TestPlugin", targets: ["TestPlugin"])',
      '    /* .library(name: "TestPlugin", targets: ["TestPlugin"]) */',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const commentedLibRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(commentedLibRes.status !== 0, 'wiring: must fail when .library products are only in comments');
  assert(
    commentedLibRes.stderr.includes('SPM: missing .library(name: "...") product in Package.swift'),
    `wiring: expected missing .library error for commented products, got: ${commentedLibRes.stderr}`,
  );

  // 7c. String and regex literals containing ".library(" or fake .library(...) must not satisfy validation
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let note = #".library("#',
      'let regex = #/.library(/#',
      'let fake = ".library(name: \\"TestPlugin\\", targets: [\\"TestPlugin\\"])"',
      'let package = Package(name: "TestPlugin", products: [])',
      '',
    ].join('\n'),
  );
  const stringLibRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(stringLibRes.status !== 0, 'wiring: must fail when .library( only appears in string/regex literals');
  assert(
    stringLibRes.stderr.includes('SPM: missing .library(name: "...") product in Package.swift'),
    `wiring: expected missing .library error for string/regex-only .library, got: ${stringLibRes.stderr}`,
  );

  // 8. Adding matching .library(name: "TestPlugin") makes it pass (including regex, multiline strings, and interpolation)
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let pattern = #/"/#',
      'let barePattern = /"/',
      'let balancedParenRegex = /(foo|bar)\\//',
      'let charClassParenRegex = /[)]/',
      'let nestedCharClassRegex = /[[a])"]/',
      'let value = [2, 4].reduce(64, /); let slash = "/"',
      'let interpolatedBareRegex = "\\(/"/)"',
      'let escaped = "hello \\" /* not a comment"',
      'let interpolated = "\\("/*")"',
      'let rawInterpolated = #"prefix \\#("/*") suffix"#',
      'let note = """',
      '" /* not a comment \\("/*")',
      '"""',
      '/* outer /* nested */ comment */',
      'let package = Package(name: "TestPlugin", products: [.library(name: "TestPlugin", targets: ["TestPlugin"])])',
      '',
    ].join('\n'),
  );
  const validWiringRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(validWiringRes.status === 0, `wiring: valid plugin must pass, stderr=${validWiringRes.stderr}`);

  // 8a. Spaced .library (name: ...) calls are still resolved and checked for mismatch
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let package = Package (',
      '  name: "TestPlugin",',
      '  products: [',
      '    .library (name: "Other", targets: ["TestPlugin"]),',
      '    .library(name: "Wrong", targets: ["TestPlugin"])',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const spacedMismatchRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(spacedMismatchRes.status !== 0, 'wiring: spaced .library(name: ...) mismatch must fail');
  assert(
    spacedMismatchRes.stderr.includes(
      'SPM: Package(name)=TestPlugin not present in .library(name) list ["Other","Wrong"]',
    ),
    `wiring: expected SPM mismatch error for spaced .library calls, got: ${spacedMismatchRes.stderr}`,
  );

  // 8b. A .library product whose name uses a Swift constant or escaped literal must not be rejected as mismatched
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    'let productName = "TestPlugin"\nlet package = Package(name: "TestPlugin", products: [.library(name: productName, targets: ["TestPlugin"])])\n',
  );
  const constantLibWiringRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(
    constantLibWiringRes.status === 0,
    `wiring: .library with Swift constant name must pass, stderr=${constantLibWiringRes.stderr}`,
  );

  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let package = Package(',
      '  name: "TestPlugin",',
      '  products: [',
      '    .library(name: #"Test\\#u{50}lugin"#, targets: ["TestPlugin"]),',
      '    .library(name: "Other", targets: ["TestPlugin"])',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const escapedLibWiringRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(
    escapedLibWiringRes.status === 0,
    `wiring: .library with escaped Swift literal alongside another product must pass, stderr=${escapedLibWiringRes.stderr}`,
  );

  // 8c. Concatenated string expressions in Package(name:) and .library(name:) resolve cleanly and still detect mismatches
  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let package = Package(',
      '  name: "TestPlugin" + "",',
      '  products: [',
      '    .library (name: "Test" + "Plugin", targets: ["TestPlugin"])',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const concatLibWiringRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(
    concatLibWiringRes.status === 0,
    `wiring: concatenated Package(name:) and .library(name:) must pass, stderr=${concatLibWiringRes.stderr}`,
  );

  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let package = Package(',
      '  name: "Test" + "Wrong",',
      '  products: [',
      '    .library(name: "TestPlugin", targets: ["TestPlugin"])',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const concatMismatchRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(concatMismatchRes.status !== 0, 'wiring: mismatched concatenated Package(name:) must fail');
  assert(
    concatMismatchRes.stderr.includes('Podspec: s.name=TestPlugin != Package(name)=TestWrong'),
    `wiring: expected podspec/package mismatch for concatenated name, got: ${concatMismatchRes.stderr}`,
  );

  writeFile(
    path.join(missingLibDir, 'Package.swift'),
    [
      'let packageName = "TestPlugin"',
      'let package = Package(',
      '  name: packageName,',
      '  products: [',
      '    .library(name: "TestPlugin", targets: ["TestPlugin"])',
      '  ]',
      ')',
      '',
    ].join('\n'),
  );
  const unresolvedPkgWiringRes = runNode(wiringScript, ['--dir', missingLibDir]);
  assert(
    unresolvedPkgWiringRes.status === 0,
    `wiring: Package(name:) with Swift constant must not be reported as missing, stderr=${unresolvedPkgWiringRes.stderr}`,
  );

  // ---------------- check-ios-test-shards.mjs ----------------

  function createShardFixture(name, { workflow, files, shardOutput }) {
    const fixtureRoot = path.join(tmp, name);
    const testsDir = path.join(fixtureRoot, 'ios/Tests/CapacitorUpdaterPluginTests');
    const workflowPath = path.join(fixtureRoot, '.github/workflows/test.yml');
    const shardScriptPath = path.join(fixtureRoot, 'scripts/ci/ios-capacitor-updater-core-shard-args.sh');
    fs.mkdirSync(testsDir, { recursive: true });
    writeFile(workflowPath, workflow);
    writeFile(shardScriptPath, `#!/bin/sh\ncat <<'EOF'\n${shardOutput}\nEOF\n`);
    fs.chmodSync(shardScriptPath, 0o700);
    for (const [relPath, content] of Object.entries(files)) {
      writeFile(path.join(testsDir, relPath), content);
    }
    return { root: fixtureRoot, testsDir, workflowPath, shardScriptPath };
  }

  // 9. Missing test_ios job block must throw
  const missingJobFixture = createShardFixture('shards-missing-job', {
    workflow: 'jobs:\n  build_ios:\n    runs-on: macOS-latest\n',
    files: {
      'CapacitorUpdaterPluginTests.swift': 'final class CapacitorUpdaterTests: XCTestCase { func testOne() {} }\n',
    },
    shardOutput: '-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testOne',
  });
  assertThrows(
    () => checkIosTestShards(missingJobFixture),
    'Missing test_ios job block',
    'shards: missing test_ios block',
  );

  // 10. 0 core shards must throw
  const noCoreShardsFixture = createShardFixture('shards-no-core', {
    workflow: [
      'jobs:',
      '  test_ios:',
      '    strategy:',
      '      matrix:',
      '        include:',
      '          - shard: rest',
      '            select: -only-testing:CapacitorUpdaterPluginTests/OtherTests',
      '',
    ].join('\n'),
    files: {
      'CapacitorUpdaterPluginTests.swift': 'final class CapacitorUpdaterTests: XCTestCase { func testOne() {} }\n',
      'OtherTests.swift': 'final class OtherTests: XCTestCase {}\n',
    },
    shardOutput: '',
  });
  assertThrows(
    () => checkIosTestShards(noCoreShardsFixture),
    'No core iOS test shards discovered',
    'shards: zero core shards',
  );

  // 11. 0 XCTestCase classes must throw
  const noClassesFixture = createShardFixture('shards-no-classes', {
    workflow: [
      'jobs:',
      '  test_ios:',
      '    strategy:',
      '      matrix:',
      '        include:',
      '          - shard: core-a',
      '            select_cmd: scripts/ci/ios-capacitor-updater-core-shard-args.sh a',
    ].join('\n'),
    files: {
      'CapacitorUpdaterPluginTests.swift': 'func testOne() {}\n',
    },
    shardOutput: '-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testOne',
  });
  assertThrows(
    () => checkIosTestShards(noClassesFixture),
    'No XCTestCase classes discovered',
    'shards: zero XCTestCase classes',
  );

  // 12. test_ios at EOF + recursive subdirectory Swift file scanning
  const nestedUnlistedFixture = createShardFixture('shards-nested-unlisted', {
    workflow: [
      'jobs:',
      '  test_ios:',
      '    strategy:',
      '      matrix:',
      '        include:',
      '          - shard: core-a',
      '            select_cmd: scripts/ci/ios-capacitor-updater-core-shard-args.sh a',
    ].join('\n'),
    files: {
      'CapacitorUpdaterPluginTests.swift': 'final class CapacitorUpdaterTests: XCTestCase { func testOne() {} }\n',
      'Nested/SubTests.swift': 'final class SubTests: XCTestCase {}\n',
    },
    shardOutput: '-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testOne',
  });
  assertThrows(
    () => checkIosTestShards(nestedUnlistedFixture),
    'SubTests',
    'shards: recursive scan finds unlisted nested XCTestCase',
  );

  // 13. Hyphenated job name after test_ios stops testIosBlock boundary cleanly
  const hyphenJobFixture = createShardFixture('shards-hyphen-job', {
    workflow: [
      'jobs:',
      '  test_ios:',
      '    strategy:',
      '      matrix:',
      '        include:',
      '          - shard: core-a',
      '            select_cmd: scripts/ci/ios-capacitor-updater-core-shard-args.sh a',
      '  next-hyphen-job:',
      '    steps:',
      '      - run: echo -only-testing:CapacitorUpdaterPluginTests/SubTests',
    ].join('\n'),
    files: {
      'CapacitorUpdaterPluginTests.swift': 'final class CapacitorUpdaterTests: XCTestCase { func testOne() {} }\n',
      'Nested/SubTests.swift': 'final class SubTests: XCTestCase {}\n',
    },
    shardOutput: '-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testOne',
  });
  assertThrows(
    () => checkIosTestShards(hyphenJobFixture),
    'SubTests',
    'shards: hyphenated following job must terminate test_ios block',
  );

  // 14. test_ios at EOF (no trailing job, no trailing newline) with listed nested class succeeds
  const eofValidFixture = createShardFixture('shards-eof-valid', {
    workflow: [
      'jobs:',
      '  test_ios:',
      '    strategy:',
      '      matrix:',
      '        include:',
      '          - shard: core-a',
      '            select_cmd: scripts/ci/ios-capacitor-updater-core-shard-args.sh a',
      '          - shard: rest',
      '            select: -only-testing:CapacitorUpdaterPluginTests/SubTests',
    ].join('\n'),
    files: {
      'CapacitorUpdaterPluginTests.swift': 'final class CapacitorUpdaterTests: XCTestCase { func testOne() {} }\n',
      'Nested/SubTests.swift': 'final class SubTests: XCTestCase {}\n',
    },
    shardOutput: '-only-testing:CapacitorUpdaterPluginTests/CapacitorUpdaterTests/testOne',
  });
  const eofResult = checkIosTestShards(eofValidFixture);
  assert(eofResult.discoveredClasses === 2, 'shards: expected 2 discovered classes');

  // 15. Moving a suite to a new shard must also remove its old selector.
  fs.appendFileSync(
    eofValidFixture.workflowPath,
    '\n          - shard: rest-e\n            select: -only-testing:CapacitorUpdaterPluginTests/SubTests\n',
  );
  assertThrows(
    () => checkIosTestShards(eofValidFixture),
    'Duplicate iOS test class in CI shards: SubTests',
    'shards: duplicate class across shards',
  );

  console.log('ci-guards tests ok');
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}
