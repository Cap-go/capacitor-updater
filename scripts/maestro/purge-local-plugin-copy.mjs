import { copyFileSync, mkdtempSync, readdirSync, renameSync, rmSync } from 'node:fs';
import path from 'node:path';
import { exampleAppDir, repoRoot } from './scenarios.mjs';

/**
 * Capacitor rewrites the installed manifest during iOS sync. Bun can hardlink it
 * to the repository manifest, so replace the installed copy before that write.
 */
export function detachLocalPluginManifest(
  manifestPath = path.join(exampleAppDir, 'node_modules/@capgo/capacitor-updater/Package.swift'),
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

/**
 * Bun's file:.. store can keep removed native sources across CI cache restores.
 * Drop cached plugin copies before reinstalling so deleted Swift files are gone.
 */
export function purgeLocalPluginCopy() {
  for (const root of [exampleAppDir, repoRoot]) {
    const bunDir = `${root}/node_modules/.bun`;
    let entries = [];
    try {
      entries = readdirSync(bunDir);
    } catch (error) {
      if (error?.code !== 'ENOENT') throw error;
    }
    for (const entry of entries) {
      if (entry.startsWith('@capgo+capacitor-updater@')) {
        rmSync(`${bunDir}/${entry}`, { recursive: true, force: true });
      }
    }

    // force:true ignores missing paths; other I/O errors still throw.
    rmSync(`${root}/node_modules/@capgo/capacitor-updater`, { recursive: true, force: true });
  }
}
