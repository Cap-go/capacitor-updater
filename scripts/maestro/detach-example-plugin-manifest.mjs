// Runs as the example app's postinstall: give the installed plugin its own Package.swift
// before any `cap sync ios`, so Capacitor's in-place rewrite never reaches the repository
// manifest that Bun may have hardlinked into node_modules.
import { detachLocalPluginManifest } from './purge-local-plugin-copy.mjs';

try {
  detachLocalPluginManifest();
} catch (error) {
  if (error?.code !== 'ENOENT') throw error;
  console.log('No installed @capgo/capacitor-updater Package.swift to detach.');
}
