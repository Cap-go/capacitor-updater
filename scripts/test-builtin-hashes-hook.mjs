#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  BUILTIN_HASHES_FILE_NAME,
  collectWebBundleHashes,
  resolveNativePublicDir,
  sha256File,
  writeBuiltinHashesManifest,
} from './builtin-hashes-lib.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const hookScript = path.join(root, 'scripts/capacitor-builtin-hashes-hook.mjs');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'capgo-builtin-hook-'));

function assert(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

function runHook(envExtra) {
  const result = spawnSync(process.execPath, [hookScript], {
    env: { ...process.env, ...envExtra },
    encoding: 'utf8',
  });
  return result;
}

function assertManifestKeysUnderNode(manifestPath, expectedEntries = null) {
  const parsed = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  assert(parsed.files && typeof parsed.files === 'object', 'manifest must have files object');
  for (const [rel, entry] of Object.entries(parsed.files)) {
    assert(entry && typeof entry === 'object', `entry for ${rel} must be an object`);
    assert(typeof entry.sha256 === 'string' && entry.sha256.length === 64, `sha256 for ${rel}`);
    assert(typeof entry.size === 'number' && entry.size >= 0, `size for ${rel}`);
  }
  if (expectedEntries) {
    for (const [rel, expected] of Object.entries(expectedEntries)) {
      assert(parsed.files[rel], `manifest must index ${rel}`);
      assert(parsed.files[rel].sha256 === expected.sha256, `sha256 mismatch for ${rel}`);
      assert(parsed.files[rel].size === expected.size, `size mismatch for ${rel}`);
    }
  }
}

try {
  const webDir = path.join(tmp, 'www');
  const androidPublic = path.join(tmp, 'android', 'app', 'src', 'main', 'assets', 'public');
  fs.mkdirSync(webDir, { recursive: true });
  fs.mkdirSync(androidPublic, { recursive: true });

  const indexPath = path.join(webDir, 'index.html');
  fs.writeFileSync(indexPath, '<html></html>\n', 'utf8');
  const nestedDir = path.join(webDir, 'assets');
  fs.mkdirSync(nestedDir, { recursive: true });
  const jsPath = path.join(nestedDir, 'app.js');
  fs.writeFileSync(jsPath, 'console.log("ok");\n', 'utf8');

  const outputFile = path.join(androidPublic, BUILTIN_HASHES_FILE_NAME);
  const files = collectWebBundleHashes(webDir, { outputFileAbs: outputFile });
  assert(Object.keys(files).length === 2, 'expected two hashed web files');
  assert(files['index.html'].sha256 === sha256File(indexPath), 'index.html hash mismatch');
  assert(files['index.html'].size === fs.statSync(indexPath).size, 'index.html size mismatch');
  assert(files['assets/app.js'].sha256 === sha256File(jsPath), 'assets/app.js hash mismatch');

  writeBuiltinHashesManifest(outputFile, files);
  assert(fs.existsSync(outputFile), 'manifest file must be written');
  const parsed = JSON.parse(fs.readFileSync(outputFile, 'utf8'));
  assert(
    parsed.files['index.html'].sha256 === files['index.html'].sha256,
    'written manifest must match collected hashes',
  );
  assert(parsed.files['index.html'].size === files['index.html'].size, 'written manifest size must match');

  fs.writeFileSync(path.join(webDir, BUILTIN_HASHES_FILE_NAME), '{"files":{}}\n', 'utf8');
  const withoutSelf = collectWebBundleHashes(webDir, { outputFileAbs: outputFile });
  assert(!Object.hasOwn(withoutSelf, BUILTIN_HASHES_FILE_NAME), 'must skip manifest in web dir');

  const linkTarget = path.join(tmp, 'outside.js');
  fs.writeFileSync(linkTarget, 'linked\n', 'utf8');
  if (process.platform === 'win32') {
    try {
      fs.symlinkSync(linkTarget, path.join(webDir, 'link.js'), 'file');
    } catch {
      // Symlinks may require elevation on Windows; skip symlink assertion when unavailable.
    }
  } else {
    fs.symlinkSync(linkTarget, path.join(webDir, 'link.js'));
  }
  const withLink = collectWebBundleHashes(webDir, { outputFileAbs: outputFile });
  if (process.platform !== 'win32') {
    assert(!Object.hasOwn(withLink, 'link.js'), 'must not follow symlinks');
  }

  const resolvedAndroid = resolveNativePublicDir(tmp, 'android', {});
  assert(resolvedAndroid === androidPublic, 'android public dir resolution');

  const absAndroidRoot = path.join(tmp, 'external-android');
  const absAndroidPublic = path.join(absAndroidRoot, 'app', 'src', 'main', 'assets', 'public');
  fs.mkdirSync(absAndroidPublic, { recursive: true });
  const resolvedAbsAndroid = resolveNativePublicDir(tmp, 'android', {
    android: { path: absAndroidRoot },
  });
  assert(resolvedAbsAndroid === absAndroidPublic, 'absolute android.path public dir resolution');

  const hookAndroidRoot = path.join(tmp, 'hook-android-root');
  const hookAndroidPublic = path.join(hookAndroidRoot, 'android', 'app', 'src', 'main', 'assets', 'public');
  fs.mkdirSync(hookAndroidPublic, { recursive: true });
  fs.writeFileSync(path.join(hookAndroidPublic, 'index.html'), '<html>hook</html>\n', 'utf8');
  const androidHook = runHook({
    CAPACITOR_PLATFORM_NAME: 'android',
    CAPACITOR_ROOT_DIR: hookAndroidRoot,
    CAPACITOR_CONFIG: JSON.stringify({ android: { path: 'android' } }),
  });
  assert(androidHook.status === 0, `android hook must exit 0, got ${androidHook.status} stderr=${androidHook.stderr}`);
  const androidManifest = path.join(hookAndroidPublic, BUILTIN_HASHES_FILE_NAME);
  assert(fs.existsSync(androidManifest), 'android hook must write manifest');
  const androidIndexPath = path.join(hookAndroidPublic, 'index.html');
  const androidIndexHash = sha256File(androidIndexPath);
  const androidIndexSize = fs.statSync(androidIndexPath).size;
  assertManifestKeysUnderNode(androidManifest, {
    'index.html': { sha256: androidIndexHash, size: androidIndexSize },
  });

  const hookIosRoot = path.join(tmp, 'hook-ios-root');
  const iosPublic = path.join(hookIosRoot, 'ios', 'App', 'public');
  const pbxprojDir = path.join(hookIosRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(iosPublic, { recursive: true });
  fs.mkdirSync(pbxprojDir, { recursive: true });
  fs.writeFileSync(
    path.join(pbxprojDir, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  fs.writeFileSync(path.join(iosPublic, 'index.html'), '<html>ios hook</html>\n', 'utf8');
  const iosHook = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: hookIosRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
  });
  assert(iosHook.status === 0, `ios hook must exit 0, got ${iosHook.status} stderr=${iosHook.stderr}`);
  const iosManifest = path.join(iosPublic, BUILTIN_HASHES_FILE_NAME);
  assert(fs.existsSync(iosManifest), 'ios hook must write manifest');
  const iosIndexPath = path.join(iosPublic, 'index.html');
  const iosIndexHash = sha256File(iosIndexPath);
  const iosIndexSize = fs.statSync(iosIndexPath).size;
  assertManifestKeysUnderNode(iosManifest, {
    'index.html': { sha256: iosIndexHash, size: iosIndexSize },
  });

  const badRoot = path.join(tmp, 'hook-fail-root');
  fs.mkdirSync(badRoot, { recursive: true });
  const failHook = runHook({
    CAPACITOR_PLATFORM_NAME: 'android',
    CAPACITOR_ROOT_DIR: badRoot,
    CAPACITOR_CONFIG: '{}',
  });
  assert(failHook.status === 0, 'hook must exit 0 even when native public dir is missing');

  // iOS startup error bootstrap auto-wiring
  const bootstrapFixture = path.join(tmp, 'webview-stats-bootstrap.js');
  fs.writeFileSync(bootstrapFixture, '/* capgo bootstrap fixture */\n', 'utf8');
  const bootIosRoot = path.join(tmp, 'boot-ios-root');
  const bootIosPublic = path.join(bootIosRoot, 'ios', 'App', 'public');
  const bootIosPbx = path.join(bootIosRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootIosPublic, { recursive: true });
  fs.mkdirSync(bootIosPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootIosPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const sampleHtml =
    '<!doctype html><html><head><title>App</title></head><body><script type="module" src="/src/main.js"></script></body></html>\n';
  const bootIosIndex = path.join(bootIosPublic, 'index.html');
  fs.writeFileSync(bootIosIndex, sampleHtml, 'utf8');

  const bootIosRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootIosRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootIosRun.status === 0, `ios bootstrap hook must exit 0, stderr=${bootIosRun.stderr}`);
  const bootIosFile = path.join(bootIosPublic, 'capgo-webview-stats-bootstrap.js');
  assert(fs.existsSync(bootIosFile), 'ios hook must copy capgo-webview-stats-bootstrap.js');
  const updatedHtml = fs.readFileSync(bootIosIndex, 'utf8');
  const scriptIdx = updatedHtml.indexOf('<script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>');
  const entryIdx = updatedHtml.indexOf('<script type="module" src="/src/main.js"></script>');
  assert(
    scriptIdx > updatedHtml.indexOf('<head>') && scriptIdx < entryIdx,
    'bootstrap tag must be in <head> before entry script',
  );
  const bootIosManifest = path.join(bootIosPublic, BUILTIN_HASHES_FILE_NAME);
  assertManifestKeysUnderNode(bootIosManifest, {
    'index.html': { sha256: sha256File(bootIosIndex), size: fs.statSync(bootIosIndex).size },
    'capgo-webview-stats-bootstrap.js': { sha256: sha256File(bootIosFile), size: fs.statSync(bootIosFile).size },
  });

  // Idempotent on second run
  const bootIosRun2 = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootIosRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootIosRun2.status === 0, 'second ios bootstrap hook run must exit 0');
  const updatedHtml2 = fs.readFileSync(bootIosIndex, 'utf8');
  assert(
    updatedHtml2.split('capgo-webview-stats-bootstrap.js').length === 2,
    'bootstrap tag must be inserted only once',
  );

  // Transitioning from enabled to disabled on the same public directory removes both the asset and the script tag.
  const bootIosDisableRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootIosRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' }, plugins: { CapacitorUpdater: { statsUrl: '' } } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootIosDisableRun.status === 0, 'disabling ios bootstrap on existing public dir must exit 0');
  assert(!fs.existsSync(bootIosFile), 'disabling stats must delete capgo-webview-stats-bootstrap.js');
  assert(
    fs.readFileSync(bootIosIndex, 'utf8') === sampleHtml,
    'disabling stats must remove the hook-inserted bootstrap script tag from index.html',
  );
  const disabledManifest = JSON.parse(fs.readFileSync(bootIosManifest, 'utf8'));
  assert(
    !Object.hasOwn(disabledManifest.files, 'capgo-webview-stats-bootstrap.js'),
    'manifest must omit capgo-webview-stats-bootstrap.js after disabling stats',
  );
  assertManifestKeysUnderNode(bootIosManifest, {
    'index.html': { sha256: sha256File(bootIosIndex), size: fs.statSync(bootIosIndex).size },
  });

  // Disabled when statsUrl === ""
  const bootDisabledRoot = path.join(tmp, 'boot-ios-disabled-root');
  const bootDisabledPublic = path.join(bootDisabledRoot, 'ios', 'App', 'public');
  const bootDisabledPbx = path.join(bootDisabledRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootDisabledPublic, { recursive: true });
  fs.mkdirSync(bootDisabledPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootDisabledPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const bootDisabledIndex = path.join(bootDisabledPublic, 'index.html');
  fs.writeFileSync(bootDisabledIndex, sampleHtml, 'utf8');
  const bootDisabledRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootDisabledRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' }, plugins: { CapacitorUpdater: { statsUrl: '' } } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootDisabledRun.status === 0, 'disabled ios bootstrap hook must exit 0');
  assert(
    !fs.existsSync(path.join(bootDisabledPublic, 'capgo-webview-stats-bootstrap.js')),
    'bootstrap must not be copied when statsUrl is empty',
  );
  assert(
    fs.readFileSync(bootDisabledIndex, 'utf8') === sampleHtml,
    'index.html must not change when statsUrl is empty',
  );

  // Keep bootstrap installed when statsUrl is "" but allowModifyUrl lets runtime setStatsUrl enable stats.
  const bootAllowModifyRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootDisabledRoot,
    CAPACITOR_CONFIG: JSON.stringify({
      ios: { path: 'ios' },
      plugins: { CapacitorUpdater: { statsUrl: '', allowModifyUrl: true } },
    }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootAllowModifyRun.status === 0, 'allowModifyUrl ios bootstrap hook must exit 0');
  assert(
    fs.existsSync(path.join(bootDisabledPublic, 'capgo-webview-stats-bootstrap.js')),
    'bootstrap must stay installed when statsUrl is empty but allowModifyUrl is true',
  );
  assert(
    fs.readFileSync(bootDisabledIndex, 'utf8').includes('capgo-webview-stats-bootstrap.js'),
    'index.html must include bootstrap script when statsUrl is empty but allowModifyUrl is true',
  );

  // Android untouched
  const bootAndroidRoot = path.join(tmp, 'boot-android-root');
  const bootAndroidPublic = path.join(bootAndroidRoot, 'android', 'app', 'src', 'main', 'assets', 'public');
  fs.mkdirSync(bootAndroidPublic, { recursive: true });
  const bootAndroidIndex = path.join(bootAndroidPublic, 'index.html');
  fs.writeFileSync(bootAndroidIndex, sampleHtml, 'utf8');
  const bootAndroidRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'android',
    CAPACITOR_ROOT_DIR: bootAndroidRoot,
    CAPACITOR_CONFIG: JSON.stringify({ android: { path: 'android' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootAndroidRun.status === 0, 'android hook with bootstrap path must exit 0');
  assert(
    !fs.existsSync(path.join(bootAndroidPublic, 'capgo-webview-stats-bootstrap.js')),
    'bootstrap must not be copied on android',
  );
  assert(fs.readFileSync(bootAndroidIndex, 'utf8') === sampleHtml, 'android index.html must remain unchanged');

  // Non-executable references (preload link, HTML comment, JSON script, data-src, quoted attr) must not suppress script insertion.
  const bootNonExecRoot = path.join(tmp, 'boot-ios-nonexec-root');
  const bootNonExecPublic = path.join(bootNonExecRoot, 'ios', 'App', 'public');
  const bootNonExecPbx = path.join(bootNonExecRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootNonExecPublic, { recursive: true });
  fs.mkdirSync(bootNonExecPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootNonExecPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const nonExecHtml =
    '<!doctype html><html><head><!-- capgo-webview-stats-bootstrap.js --><link rel="preload" as="script" href="/capgo-webview-stats-bootstrap.js"><script type="application/json" src="/capgo-webview-stats-bootstrap.js"></script><script data-src="/capgo-webview-stats-bootstrap.js"></script><script data-x="src=\'/capgo-webview-stats-bootstrap.js\'"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n';
  const bootNonExecIndex = path.join(bootNonExecPublic, 'index.html');
  fs.writeFileSync(bootNonExecIndex, nonExecHtml, 'utf8');
  const bootNonExecRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootNonExecRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootNonExecRun.status === 0, 'non-exec reference hook run must exit 0');
  const nonExecUpdated = fs.readFileSync(bootNonExecIndex, 'utf8');
  assert(
    nonExecUpdated.includes('<script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>'),
    'preload/comment/json/data-src/quoted-attr references must not suppress executable bootstrap script tag insertion',
  );

  // Existing executable bootstrap script tag (with defer and query string) must not be duplicated.
  const bootExecRoot = path.join(tmp, 'boot-ios-exec-root');
  const bootExecPublic = path.join(bootExecRoot, 'ios', 'App', 'public');
  const bootExecPbx = path.join(bootExecRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootExecPublic, { recursive: true });
  fs.mkdirSync(bootExecPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootExecPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const existingExecHtml =
    '<!doctype html><html><head><script defer src="/capgo-webview-stats-bootstrap.js?v=1"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n';
  const bootExecIndex = path.join(bootExecPublic, 'index.html');
  fs.writeFileSync(bootExecIndex, existingExecHtml, 'utf8');
  const bootExecRun = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootExecRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootExecRun.status === 0, 'existing executable script hook run must exit 0');
  assert(
    fs.readFileSync(bootExecIndex, 'utf8') === existingExecHtml,
    'existing executable bootstrap script tag must not be duplicated',
  );

  // Commented <head> tag must be ignored in favor of the real <head>, and reruns must stay idempotent.
  const bootCommentHeadRoot = path.join(tmp, 'boot-ios-comment-head-root');
  const bootCommentHeadPublic = path.join(bootCommentHeadRoot, 'ios', 'App', 'public');
  const bootCommentHeadPbx = path.join(bootCommentHeadRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootCommentHeadPublic, { recursive: true });
  fs.mkdirSync(bootCommentHeadPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootCommentHeadPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const commentHeadHtml =
    '<!-- <head> --><html><head><title>App</title></head><body><script type="module" src="/src/main.js"></script></body></html>\n';
  const bootCommentHeadIndex = path.join(bootCommentHeadPublic, 'index.html');
  fs.writeFileSync(bootCommentHeadIndex, commentHeadHtml, 'utf8');
  const bootCommentHeadRun1 = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootCommentHeadRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootCommentHeadRun1.status === 0, 'commented head hook run 1 must exit 0');
  const commentHeadAfter1 = fs.readFileSync(bootCommentHeadIndex, 'utf8');
  assert(commentHeadAfter1.startsWith('<!-- <head> -->'), 'commented <head> must remain untouched');
  const realHeadIdx = commentHeadAfter1.indexOf('<html><head>');
  const insertedIdx = commentHeadAfter1.indexOf(
    '<script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>',
  );
  assert(insertedIdx > realHeadIdx, 'bootstrap script must be inserted inside the real <head>');
  const bootCommentHeadRun2 = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootCommentHeadRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootCommentHeadRun2.status === 0, 'commented head hook run 2 must exit 0');
  assert(
    fs.readFileSync(bootCommentHeadIndex, 'utf8') === commentHeadAfter1,
    'commented head rerun must be idempotent',
  );

  // Quoted '>' inside <head> attributes must not split the opening tag.
  const bootQuotedGtRoot = path.join(tmp, 'boot-ios-quoted-gt-root');
  const bootQuotedGtPublic = path.join(bootQuotedGtRoot, 'ios', 'App', 'public');
  const bootQuotedGtPbx = path.join(bootQuotedGtRoot, 'ios', 'App', 'App.xcodeproj');
  fs.mkdirSync(bootQuotedGtPublic, { recursive: true });
  fs.mkdirSync(bootQuotedGtPbx, { recursive: true });
  fs.writeFileSync(
    path.join(bootQuotedGtPbx, 'project.pbxproj'),
    '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
    'utf8',
  );
  const quotedGtHtml =
    '<!doctype html><html><head data-title="A > B"><title>App</title></head><body><script type="module" src="/src/main.js"></script></body></html>\n';
  const bootQuotedGtIndex = path.join(bootQuotedGtPublic, 'index.html');
  fs.writeFileSync(bootQuotedGtIndex, quotedGtHtml, 'utf8');
  const bootQuotedGtRun1 = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootQuotedGtRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootQuotedGtRun1.status === 0, 'quoted gt hook run 1 must exit 0');
  const quotedGtAfter1 = fs.readFileSync(bootQuotedGtIndex, 'utf8');
  assert(
    quotedGtAfter1.includes(
      '<head data-title="A > B">\n    <script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>',
    ),
    'opening <head data-title="A > B"> must remain intact with bootstrap inserted after it',
  );
  const bootQuotedGtRun2 = runHook({
    CAPACITOR_PLATFORM_NAME: 'ios',
    CAPACITOR_ROOT_DIR: bootQuotedGtRoot,
    CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
    CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
  });
  assert(bootQuotedGtRun2.status === 0, 'quoted gt hook run 2 must exit 0');
  assert(fs.readFileSync(bootQuotedGtIndex, 'utf8') === quotedGtAfter1, 'quoted gt rerun must be idempotent');

  // Inert <template>, classic nomodule, raw-text (<textarea>, <noscript>), and comment bootstrap references
  // must not suppress active bootstrap injection, and disabling stats must restore the original HTML byte-for-byte.
  for (const [label, htmlFixture, entryMarker] of [
    [
      'template',
      '<!doctype html><html><head><template><script src="/capgo-webview-stats-bootstrap.js"></script></template></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      '<script type="module" src="/src/main.js">',
    ],
    [
      'nomodule',
      '<!doctype html><html><head><script nomodule src="/capgo-webview-stats-bootstrap.js"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      '<script type="module" src="/src/main.js">',
    ],
    [
      'textarea',
      '<!doctype html><html><head></head><body><textarea><script src="/capgo-webview-stats-bootstrap.js"></script></textarea><script src="/main.js"></script></body></html>\n',
      '<script src="/main.js">',
    ],
    [
      'noscript',
      '<!doctype html><html><head></head><body><noscript><script src="/capgo-webview-stats-bootstrap.js"></script></noscript><script src="/main.js"></script></body></html>\n',
      '<script src="/main.js">',
    ],
    [
      'comment',
      '<!doctype html><html><head><!-- <script src="/capgo-webview-stats-bootstrap.js"></script> --><title>App</title></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      '<script type="module" src="/src/main.js">',
    ],
  ]) {
    const inertRoot = path.join(tmp, `boot-ios-inert-${label}-root`);
    const inertPublic = path.join(inertRoot, 'ios', 'App', 'public');
    const inertPbx = path.join(inertRoot, 'ios', 'App', 'App.xcodeproj');
    fs.mkdirSync(inertPublic, { recursive: true });
    fs.mkdirSync(inertPbx, { recursive: true });
    fs.writeFileSync(
      path.join(inertPbx, 'project.pbxproj'),
      '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
      'utf8',
    );
    const inertIndex = path.join(inertPublic, 'index.html');
    const inertAsset = path.join(inertPublic, 'capgo-webview-stats-bootstrap.js');
    fs.writeFileSync(inertIndex, htmlFixture, 'utf8');
    const run1 = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: inertRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(run1.status === 0, `${label} hook run 1 must exit 0`);
    const after1 = fs.readFileSync(inertIndex, 'utf8');
    const activeTag = '<head>\n    <script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>';
    assert(
      after1.includes(activeTag) && after1.indexOf(activeTag) < after1.indexOf(entryMarker),
      `${label} script must not suppress active bootstrap injection before entry script`,
    );
    const run2 = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: inertRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(run2.status === 0, `${label} hook run 2 must exit 0`);
    assert(fs.readFileSync(inertIndex, 'utf8') === after1, `${label} rerun must be idempotent`);

    const runDisable = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: inertRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' }, plugins: { CapacitorUpdater: { statsUrl: '' } } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(runDisable.status === 0, `${label} disable run must exit 0`);
    assert(!fs.existsSync(inertAsset), `${label} disable run must remove capgo-webview-stats-bootstrap.js`);
    assert(
      fs.readFileSync(inertIndex, 'utf8') === htmlFixture,
      `${label} disable run must restore the original HTML byte-for-byte`,
    );
  }

  // App-supplied bootstrap tags and assets must remain untouched across enable and disable runs.
  const customAssetContent = '/* app-supplied bootstrap */\n';
  for (const [label, htmlFixture, assetContent, expectWarning] of [
    [
      'app-plain-tag',
      '<!doctype html><html><head><script src="/capgo-webview-stats-bootstrap.js"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      customAssetContent,
      true,
    ],
    [
      'app-deferred-tag',
      '<!doctype html><html><head>\n  <script defer src="/capgo-webview-stats-bootstrap.js?v=1"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      customAssetContent,
      true,
    ],
    [
      'app-asset-only',
      '<!doctype html><html><head><title>App</title></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      customAssetContent,
      true,
    ],
    [
      'app-nomodule-owned',
      '<!doctype html><html><head><script nomodule src="/capgo-webview-stats-bootstrap.js"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
      'window.appInit();\n',
      true,
    ],
  ]) {
    const appRoot = path.join(tmp, `boot-ios-${label}-root`);
    const appPublic = path.join(appRoot, 'ios', 'App', 'public');
    const appPbx = path.join(appRoot, 'ios', 'App', 'App.xcodeproj');
    fs.mkdirSync(appPublic, { recursive: true });
    fs.mkdirSync(appPbx, { recursive: true });
    fs.writeFileSync(
      path.join(appPbx, 'project.pbxproj'),
      '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
      'utf8',
    );
    const appIndex = path.join(appPublic, 'index.html');
    const appAsset = path.join(appPublic, 'capgo-webview-stats-bootstrap.js');
    fs.writeFileSync(appIndex, htmlFixture, 'utf8');
    fs.writeFileSync(appAsset, assetContent, 'utf8');

    const enableRun = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: appRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(enableRun.status === 0, `${label} enable run must exit 0`);
    assert(
      fs.readFileSync(appAsset, 'utf8') === assetContent,
      `${label} enable run must not overwrite app-supplied bootstrap asset`,
    );
    assert(
      fs.readFileSync(appIndex, 'utf8') === htmlFixture,
      `${label} enable run must not inject a script tag pointing at an app-supplied asset`,
    );
    if (expectWarning) {
      assert(
        enableRun.stderr.includes('app-supplied'),
        `${label} enable run must warn when skipping injection for an app-supplied asset`,
      );
    }

    const disableRun = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: appRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' }, plugins: { CapacitorUpdater: { statsUrl: '' } } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(disableRun.status === 0, `${label} disable run must exit 0`);
    assert(
      fs.readFileSync(appAsset, 'utf8') === assetContent,
      `${label} disable run must preserve app-supplied bootstrap asset byte-for-byte`,
    );
    assert(
      fs.readFileSync(appIndex, 'utf8') === htmlFixture,
      `${label} disable run must restore original HTML byte-for-byte`,
    );
  }

  // Distinct directory with the same basename (explicit /assets/ or via <base href="/assets/">)
  // must not suppress root bootstrap injection.
  for (const [label, subdirHtml] of [
    [
      'subdir-same-basename',
      '<!doctype html><html><head><script src="/assets/capgo-webview-stats-bootstrap.js"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
    ],
    [
      'base-href-nested',
      '<!doctype html><html><head><base href="/assets/"><script src="capgo-webview-stats-bootstrap.js"></script></head><body><script type="module" src="/src/main.js"></script></body></html>\n',
    ],
  ]) {
    const subdirRoot = path.join(tmp, `boot-ios-${label}-root`);
    const subdirPublic = path.join(subdirRoot, 'ios', 'App', 'public');
    const subdirAssets = path.join(subdirPublic, 'assets');
    const subdirPbx = path.join(subdirRoot, 'ios', 'App', 'App.xcodeproj');
    fs.mkdirSync(subdirAssets, { recursive: true });
    fs.mkdirSync(subdirPbx, { recursive: true });
    fs.writeFileSync(
      path.join(subdirPbx, 'project.pbxproj'),
      '/* fixture */ path = public; sourceTree = SOURCE_ROOT;\n',
      'utf8',
    );
    const subdirIndex = path.join(subdirPublic, 'index.html');
    const subdirAsset = path.join(subdirAssets, 'capgo-webview-stats-bootstrap.js');
    const subdirRootAsset = path.join(subdirPublic, 'capgo-webview-stats-bootstrap.js');
    fs.writeFileSync(subdirIndex, subdirHtml, 'utf8');
    fs.writeFileSync(subdirAsset, '/* nested app asset */\n', 'utf8');

    const subdirRun1 = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: subdirRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(subdirRun1.status === 0, `${label} enable run 1 must exit 0`);
    const subdirAfter1 = fs.readFileSync(subdirIndex, 'utf8');
    assert(
      subdirAfter1.includes(
        '<head>\n    <script src="/capgo-webview-stats-bootstrap.js" data-capgo-bootstrap="true"></script>',
      ),
      `${label} must not suppress root bootstrap injection`,
    );
    assert(fs.existsSync(subdirRootAsset), `${label} root managed bootstrap asset must be written`);

    const subdirRun2 = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: subdirRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(subdirRun2.status === 0, `${label} enable run 2 must exit 0`);
    assert(fs.readFileSync(subdirIndex, 'utf8') === subdirAfter1, `${label} rerun must be idempotent`);

    const subdirDisable = runHook({
      CAPACITOR_PLATFORM_NAME: 'ios',
      CAPACITOR_ROOT_DIR: subdirRoot,
      CAPACITOR_CONFIG: JSON.stringify({ ios: { path: 'ios' }, plugins: { CapacitorUpdater: { statsUrl: '' } } }),
      CAPGO_WEBVIEW_STATS_BOOTSTRAP_PATH: bootstrapFixture,
    });
    assert(subdirDisable.status === 0, `${label} disable run must exit 0`);
    assert(!fs.existsSync(subdirRootAsset), `${label} disable must delete managed root bootstrap asset`);
    assert(
      fs.readFileSync(subdirAsset, 'utf8') === '/* nested app asset */\n',
      `${label} disable must preserve nested same-basename asset byte-for-byte`,
    );
    assert(
      fs.readFileSync(subdirIndex, 'utf8') === subdirHtml,
      `${label} disable must restore original HTML byte-for-byte`,
    );
  }

  console.log('builtin-hashes hook ok');
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}
