/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

#if CAPGO_UPDATER_PREVIEW
import Foundation
import Capacitor

/// Optional preview session plugin methods, enabled when `allowPreview: true` in capacitor.config.
/// All preview state and logic execute inside the shared Rust updater engine.
/// Note: `resetPreview` stays in `CapacitorUpdaterPlugin+Methods.swift` so older OTA bundles awaiting it
/// at startup remain compatible when preview is excluded.
extension CapacitorUpdaterPlugin {
    @objc func startPreviewSession(_ call: CAPPluginCall) { forward(call) }
    @objc func listPreviews(_ call: CAPPluginCall) { forward(call) }
    @objc func setPreview(_ call: CAPPluginCall) { forward(call) }
    @objc func deletePreview(_ call: CAPPluginCall) { forward(call) }
    @objc func checkPreviewUpdate(_ call: CAPPluginCall) { forward(call) }
    @objc func updatePreview(_ call: CAPPluginCall) { forward(call) }

    func handleOpenURLForPreviewSession(_ url: URL) {
        engineOp("openUrl", ["url": url.absoluteString])
    }
}
#endif
