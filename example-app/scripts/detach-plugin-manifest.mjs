// Runs as this app's postinstall, so it must not depend on files outside the app:
// CI copies the app elsewhere to verify the packed plugin.
//
// Capacitor rewrites the installed plugin's Package.swift during `cap sync ios`. With the
// plugin installed from `file:..`, Bun can hardlink that file to the repository manifest,
// so give the installed copy its own inode before any sync writes to it.
import { copyFileSync, mkdtempSync, renameSync, rmSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const appDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

export function detachLocalPluginManifest(
  manifestPath = path.join(appDir, 'node_modules/@capgo/capacitor-updater/Package.swift'),
) {
  const tempDir = mkdtempSync(path.join(path.dirname(manifestPath), '.capgo-manifest-'));
  try {
    const detachedManifest = path.join(tempDir, 'Package.swift');
    copyFileSync(manifestPath, detachedManifest);
    renameSync(detachedManifest, manifestPath);
  } finally {
    rmSync(tempDir, { recursive: true, force: true });
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    detachLocalPluginManifest();
  } catch (error) {
    if (error?.code !== 'ENOENT') throw error;
    console.log('No installed @capgo/capacitor-updater Package.swift to detach.');
  }
}
