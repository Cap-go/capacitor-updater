/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

#if CAPGO_UPDATER_PREVIEW
import Foundation
import Capacitor
import UIKit

extension CapacitorUpdaterPlugin {
    enum DefaultChannelPreviewSnapshot: Equatable {
        case missing
        case invalidated
        case snapshot(String?)
        case unreadable
    }

    func defaultChannelPreviewSnapshotFile() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelPreviewSnapshotFilename)
    }

    func defaultChannelPreviewSnapshot(file: URL) -> DefaultChannelPreviewSnapshot {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.defaultChannelPreviewSnapshotWithoutLock(file: file)
    }

    private func defaultChannelPreviewSnapshotWithoutLock(file: URL) -> DefaultChannelPreviewSnapshot {
        guard FileManager.default.fileExists(atPath: file.path) else {
            return .missing
        }
        do {
            let data = try Data(contentsOf: file)
            guard let kind = data.first else {
                return .unreadable
            }
            switch kind {
            case 0 where data.count == 1:
                return .invalidated
            case 1 where data.count == 1:
                return .snapshot(nil)
            case 2:
                guard let channel = String(data: Data(data.dropFirst()), encoding: .utf8) else {
                    return .unreadable
                }
                return .snapshot(channel)
            default:
                return .unreadable
            }
        } catch {
            logger.warn("Cannot read default channel preview snapshot: \(error.localizedDescription)")
            return .unreadable
        }
    }

    func persistDefaultChannelPreviewSnapshot(channel: String?, file: URL) throws {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        try self.persistDefaultChannelPreviewSnapshotWithoutLock(
            channel: channel,
            isValid: true,
            file: file
        )
    }

    func invalidateDefaultChannelPreviewSnapshot(file: URL) throws {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        try self.persistDefaultChannelPreviewSnapshotWithoutLock(
            channel: nil,
            isValid: false,
            file: file
        )
    }

    func persistDefaultChannelPreviewSnapshotWithoutLock(
        channel: String?,
        isValid: Bool,
        file: URL
    ) throws {
        var data = Data()
        if !isValid {
            data.append(0)
        } else if let channel = channel {
            data.append(2)
            data.append(contentsOf: channel.utf8)
        } else {
            data.append(1)
        }
        try self.persistBackupExcludedFile(file: file, data: data, overwrite: true)
    }

    func persistDefaultChannelPreviewSnapshot(channel: String?) -> Bool {
        guard let file = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        do {
            try self.persistDefaultChannelPreviewSnapshot(channel: channel, file: file)
            return true
        } catch {
            logger.warn("Cannot persist default channel preview snapshot: \(error.localizedDescription)")
            return false
        }
    }

    func hasPendingDefaultChannelPreviewSnapshot() -> Bool {
        guard let file = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        switch self.defaultChannelPreviewSnapshot(file: file) {
        case .snapshot, .unreadable:
            return true
        case .missing, .invalidated:
            return false
        }
    }

    private struct PreviewPayload: Decodable {
        let version: String?
        let url: String?
        let checksum: String?
        let sessionKey: String?
        let manifest: [ManifestEntry]?
        let manifestChecksum: String?
        let message: String?
        let error: String?
    }

    private func normalizedPreviewMetadataValue(_ rawValue: String?) -> String? {
        guard let rawValue else {
            return nil
        }

        let value = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else {
            return nil
        }

        let lowercased = value.lowercased()
        guard lowercased != "undefined", lowercased != "null" else {
            return nil
        }

        return value
    }

    private func previewSessions() -> [String: [String: Any]] {
        guard let rawSessions = UserDefaults.standard.dictionary(forKey: self.previewSessionsDefaultsKey) else {
            return [:]
        }

        var sessions: [String: [String: Any]] = [:]
        for (id, rawValue) in rawSessions {
            if let session = rawValue as? [String: Any] {
                sessions[id] = session
            }
        }
        return sessions
    }

    private func savePreviewSessions(_ sessions: [String: [String: Any]]) {
        // Never hold `previewSessionsLock` across defaults.set: it synchronously delivers
        // UserDefaults.didChangeNotification callbacks on the calling thread.
        UserDefaults.standard.set(sessions, forKey: self.previewSessionsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func metadataString(_ metadata: [String: Any], _ key: String) -> String? {
        self.normalizedPreviewMetadataValue(metadata[key] as? String)
    }

    private func currentPreviewMetadataValue(forKey key: String) -> String? {
        self.normalizedPreviewMetadataValue(UserDefaults.standard.string(forKey: key))
    }

    private func isBundleAvailableForPreview(id: String, bundle: BundleInfo) -> Bool {
        if bundle.isDeleted() || bundle.isErrorStatus() {
            return false
        }
        return id == bundle.getId() && (bundle.isBuiltin() || self.implementation.hasListedBundleEntry(id: id))
    }

    private func previewInfo(
        id: String,
        metadata: [String: Any],
        currentBundleId: String
    ) -> [String: Any]? {
        let bundle = self.implementation.getBundleInfo(id: id)
        guard self.isBundleAvailableForPreview(id: id, bundle: bundle) else {
            return nil
        }

        var info: [String: Any] = [
            "id": id,
            "bundle": bundle.toJSON(),
            "createdAt": self.metadataString(metadata, "createdAt") ?? Date().iso8601withFractionalSeconds,
            "updatedAt": self.metadataString(metadata, "updatedAt") ?? Date().iso8601withFractionalSeconds,
            "lastUsedAt": self.metadataString(metadata, "lastUsedAt") ?? Date().iso8601withFractionalSeconds,
            "isActive": self.previewSessionEnabled && currentBundleId == id
        ]

        for key in ["name", "source", "appId", "payloadUrl"] {
            if let value = self.metadataString(metadata, key) {
                info[key] = value
            }
        }

        return info
    }

    func listPreviewInfos(cleanup: Bool = true) -> [[String: Any]] {
        self.listPreviewInfos(sessions: self.previewSessions(), cleanup: cleanup, refresh: true)
    }

    private func listPreviewInfos(sessions: [String: [String: Any]], cleanup: Bool, refresh: Bool) -> [[String: Any]] {
        guard !sessions.isEmpty else {
            return []
        }
        let currentBundleId = self.implementation.getCurrentBundleId()
        var previews: [[String: Any]] = []
        var staleIds = Set<String>()

        for (id, metadata) in sessions {
            if let info = self.previewInfo(
                id: id,
                metadata: metadata,
                currentBundleId: currentBundleId
            ) {
                previews.append(info)
            } else {
                staleIds.insert(id)
            }
        }

        // Pruning is best effort: never wait here, because the lock owner may be waiting for the main queue.
        if cleanup && !staleIds.isEmpty && self.previewSessionsPersistLock.try() {
            // A session may have changed during the targeted bundle lookups. Compare and prune atomically with
            // every other session mutation; bundle lookups stay outside the lock. Refresh once if it changed.
            self.previewSessionsLock.lock()
            let latest = self.previewSessions()
            let unchanged = NSDictionary(dictionary: sessions).isEqual(to: latest)
            let pruned = unchanged ? sessions.filter { !staleIds.contains($0.key) } : nil
            self.previewSessionsLock.unlock()
            if let pruned {
                self.savePreviewSessions(pruned)
            }
            self.previewSessionsPersistLock.unlock()
            if !unchanged && refresh {
                return self.listPreviewInfos(sessions: latest, cleanup: true, refresh: false)
            }
            // Otherwise leave cleanup for the next call if sessions keep changing.
        }

        return previews.sorted { first, second in
            let firstUsed = first["lastUsedAt"] as? String ?? ""
            let secondUsed = second["lastUsedAt"] as? String ?? ""
            return firstUsed > secondUsed
        }
    }

    func storedPreviewInfo(id: String) -> [String: Any]? {
        let sessions = self.previewSessions()
        guard let metadata = sessions[id] else {
            return nil
        }
        return self.previewInfo(
            id: id,
            metadata: metadata,
            currentBundleId: self.implementation.getCurrentBundleId()
        )
    }

    @discardableResult
    func recordPreviewBundle(_ bundle: BundleInfo, replacing oldId: String? = nil) -> [String: Any] {
        let now = Date().iso8601withFractionalSeconds
        self.previewSessionsPersistLock.lock()
        self.previewSessionsLock.lock()
        var sessions = self.previewSessions()
        let id = bundle.getId()
        let replacingPreview = oldId.map { $0 != id } ?? false
        var metadata = sessions[id] ?? (replacingPreview ? sessions[oldId ?? ""] ?? [:] : [:])

        if metadata["createdAt"] == nil {
            metadata["createdAt"] = now
        }
        metadata["updatedAt"] = now
        if metadata["lastUsedAt"] == nil || self.implementation.getCurrentBundleId() == id {
            metadata["lastUsedAt"] = now
        }
        metadata["version"] = bundle.getVersionName()

        if !replacingPreview {
            if let appId = self.currentPreviewMetadataValue(forKey: self.previewAppIdDefaultsKey) {
                metadata["appId"] = appId
            } else {
                metadata.removeValue(forKey: "appId")
            }

            if let payloadUrl = self.currentPreviewMetadataValue(forKey: self.previewPayloadUrlDefaultsKey) {
                metadata["payloadUrl"] = payloadUrl
            } else {
                metadata.removeValue(forKey: "payloadUrl")
            }

            if let name = self.currentPreviewMetadataValue(forKey: self.previewNameDefaultsKey) {
                metadata["name"] = name
            } else {
                metadata.removeValue(forKey: "name")
            }
        }
        if self.metadataString(metadata, "name") == nil {
            metadata["name"] = bundle.getVersionName()
        }

        if !replacingPreview {
            if let source = self.currentPreviewMetadataValue(forKey: self.previewSourceDefaultsKey) {
                metadata["source"] = source
            } else {
                metadata.removeValue(forKey: "source")
            }
        }

        if let oldId, oldId != id {
            sessions.removeValue(forKey: oldId)
        }
        sessions[id] = metadata
        self.previewSessionsLock.unlock()
        self.savePreviewSessions(sessions)
        self.previewSessionsPersistLock.unlock()

        return self.storedPreviewInfo(id: id) ?? [
            "id": id,
            "bundle": bundle.toJSON(),
            "createdAt": now,
            "updatedAt": now,
            "lastUsedAt": now,
            "isActive": self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id
        ]
    }

    private func updateCurrentPreviewSessionMetadata(from preview: [String: Any]) {
        if let appId = self.metadataString(preview, "appId") {
            self.implementation.appId = appId
            UserDefaults.standard.set(appId, forKey: self.previewAppIdDefaultsKey)
        } else {
            self.restorePreviewPreviousAppId()
            UserDefaults.standard.removeObject(forKey: self.previewAppIdDefaultsKey)
        }

        if let payloadUrl = self.metadataString(preview, "payloadUrl") {
            UserDefaults.standard.set(payloadUrl, forKey: self.previewPayloadUrlDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        }

        if let name = self.metadataString(preview, "name") {
            UserDefaults.standard.set(name, forKey: self.previewNameDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        }

        if let source = self.metadataString(preview, "source") {
            UserDefaults.standard.set(source, forKey: self.previewSourceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        }
        UserDefaults.standard.synchronize()
    }

    private func makePreviewError(_ message: String) -> NSError {
        NSError(domain: "CapacitorUpdaterPreview", code: 0, userInfo: [NSLocalizedDescriptionKey: message])
    }

    func isPreviewSessionStateActive() -> Bool {
        previewStateLock.lock()
        let localActive = self.backingPreviewSessionEnabled || self.backingIsLeavingPreviewForIncomingLink
        previewStateLock.unlock()
        return localActive || self.implementation.previewSession
    }

    func shouldBlockAutoUpdateForPreviewSession() -> Bool {
        guard self.isPreviewSessionStateActive() else {
            return false
        }

        logger.info("Preview session is active. Skipping normal auto-update work.")
        return true
    }

    func clearIncomingPreviewTransition() {
        previewStateLock.lock()
        self.backingIsLeavingPreviewForIncomingLink = false
        let keepPreview = self.backingPreviewSessionEnabled
        previewStateLock.unlock()
        if !keepPreview {
            self.implementation.previewSession = false
        }
        let clearWorkItem = { [weak self] in
            guard let self else { return }
            self.previewTransitionClearWorkItem?.cancel()
            self.previewTransitionClearWorkItem = nil
        }
        if Thread.isMainThread {
            clearWorkItem()
        } else {
            DispatchQueue.main.async(execute: clearWorkItem)
        }
    }

    private func scheduleIncomingPreviewTransitionFallbackClear() {
        let timeoutMs = self.appReadyTimeout
        let scheduleWorkItem = { [weak self] in
            guard let self else { return }
            self.previewTransitionClearWorkItem?.cancel()
            let workItem = DispatchWorkItem { [weak self] in
                self?.clearIncomingPreviewTransition()
            }
            self.previewTransitionClearWorkItem = workItem
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: workItem)
        }
        if Thread.isMainThread {
            scheduleWorkItem()
        } else {
            DispatchQueue.main.async(execute: scheduleWorkItem)
        }
    }

    func preparePreviewFallbackIfNeeded() -> Bool {
        if self.previewSessionEnabled {
            return true
        }

        let current = self.implementation.getCurrentBundle()
        guard self.implementation.setPreviewFallbackBundle(fallback: current.getId()) else {
            logger.error("Could not save current bundle as preview fallback")
            return false
        }

        let previousDefaultChannel = self.persistedDefaultChannel()
        guard self.persistDefaultChannelPreviewSnapshot(channel: previousDefaultChannel) else {
            logger.error("Could not durably save the default channel preview snapshot")
            return false
        }

        self.nextBundleLock.lock()
        if !self.previewSessionEnabled {
            let previousNextId = self.implementation.captureNextBundleId()
            if let previousNextId {
                UserDefaults.standard.set(previousNextId, forKey: self.previewPreviousNextBundleDefaultsKey)
            } else {
                UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
            }
        }
        self.nextBundleLock.unlock()
        UserDefaults.standard.set(self.implementation.appId, forKey: self.previewPreviousAppIdDefaultsKey)
        if let previousDefaultChannel = previousDefaultChannel {
            UserDefaults.standard.set(previousDefaultChannel, forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.set(true, forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.set(false, forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        }
        UserDefaults.standard.set(self.shakeMenuEnabled, forKey: self.previewPreviousShakeMenuDefaultsKey)
        UserDefaults.standard.set(self.shakeChannelSelectorEnabled, forKey: self.previewPreviousShakeChannelSelectorDefaultsKey)
        logger.info("Preview session started with fallback bundle: \(current.toString())")
        return true
    }

    func activatePreviewSessionState() {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        self.activatePreviewSessionStateLocked(recaptureNextBundle: true, stagedPreviousNextBundleId: nil)
    }

    private func activatePreviewSessionStateLocked(recaptureNextBundle: Bool, stagedPreviousNextBundleId: String?) {
        let wasActive = self.previewSessionEnabled
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "preview-session-started")
        if !wasActive {
            let previousNextId = recaptureNextBundle ? self.implementation.captureNextBundleId() : stagedPreviousNextBundleId
            if let previousNextId {
                UserDefaults.standard.set(previousNextId, forKey: self.previewPreviousNextBundleDefaultsKey)
            } else {
                UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
            }
        }
        self.previewSessionEnabled = true
        self.previewSessionAlertPending = true
        self.implementation.previewSession = true
        self.shakeMenuEnabled = true
        self.syncShakeMenuGestureRecognizer()
        UserDefaults.standard.set(true, forKey: self.previewSessionDefaultsKey)
        UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    @objc func startPreviewSession(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            self.hidePreviewTransitionLoader(reason: "preview-session-not-allowed")
            logger.error("startPreviewSession called without allowPreview")
            call.reject("startPreviewSession not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        let previewAppId = self.normalizedPreviewAppId(call.getString("appId"))
        let rawPayloadUrl = call.getString("payloadUrl")
        let previewPayloadUrl = self.normalizedPreviewPayloadUrl(rawPayloadUrl)
        if let rawPayloadUrl = rawPayloadUrl, !rawPayloadUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, previewPayloadUrl == nil {
            self.hidePreviewTransitionLoader(reason: "preview-session-invalid-payload")
            logger.error("startPreviewSession called with invalid payloadUrl")
            call.reject("Invalid preview payloadUrl")
            return
        }

        guard self.preparePreviewFallbackIfNeeded() else {
            self.hidePreviewTransitionLoader(reason: "preview-session-fallback-failed")
            call.reject("Could not save current bundle as preview fallback")
            return
        }

        if let previewAppId = previewAppId, !previewAppId.isEmpty {
            self.implementation.appId = previewAppId
            UserDefaults.standard.set(previewAppId, forKey: self.previewAppIdDefaultsKey)
            logger.info("Preview session using appId: \(previewAppId)")
        }

        if let previewPayloadUrl = previewPayloadUrl {
            UserDefaults.standard.set(previewPayloadUrl.absoluteString, forKey: self.previewPayloadUrlDefaultsKey)
            logger.info("Preview session using payload URL")
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        }

        if let previewName = self.normalizedPreviewMetadataValue(call.getString("name")) {
            UserDefaults.standard.set(previewName, forKey: self.previewNameDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        }

        if let previewSource = self.normalizedPreviewMetadataValue(call.getString("source")) {
            UserDefaults.standard.set(previewSource, forKey: self.previewSourceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        }

        self.activatePreviewSessionState()
        call.resolve()
    }

    @objc func listPreviews(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("listPreviews not allowed. Set allowPreview to true in your config to enable it.")
            return
        }

        let previews = self.listPreviewInfos()
        var result: [String: Any] = [
            "previews": previews,
            "currentBundle": self.implementation.getCurrentBundle().toJSON()
        ]
        if let currentPreview = previews.first(where: { ($0["isActive"] as? Bool) == true }) {
            result["current"] = currentPreview
        }
        if let liveBundle = self.implementation.getPreviewFallbackBundle() {
            result["liveBundle"] = liveBundle.toJSON()
        }
        call.resolve(result)
    }

    @objc func setPreview(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("setPreview not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let rawId = call.getString("id") else {
            call.reject("setPreview called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
            call.reject("setPreview called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id) else {
            call.reject("Preview \(id) is not available locally")
            return
        }

        self.saveCallForAsyncHandling(call)
        self.showPreviewTransitionLoader(reason: "set-preview")
        DispatchQueue.global(qos: .userInitiated).async {
            guard self.preparePreviewFallbackIfNeeded() else {
                self.hidePreviewTransitionLoader(reason: "set-preview-fallback-failed")
                self.rejectCall(call, message: "Could not save current bundle as preview fallback")
                return
            }

            self.nextBundleLock.lock()
            let previousState = self.implementation.captureResetState()
            let stagedWhilePreviewActive = self.previewSessionEnabled
            let stagedPreviousNextId = stagedWhilePreviewActive ? nil : self.implementation.captureNextBundleId()
            let previousBundleStatus = self.implementation.getBundleInfo(id: id).getStatus()
            guard self.implementation.set(id: id) else {
                self.nextBundleLock.unlock()
                self.hidePreviewTransitionLoader(reason: "set-preview-failed")
                self.rejectCall(call, message: "Preview \(id) cannot be applied")
                return
            }
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()

            let bundle = self.implementation.getBundleInfo(id: id)
            guard self.reloadWithoutWaitingForAppReady() else {
                self.nextBundleLock.lock()
                let shouldRestore = self.activeBundleGeneration == stagedActiveGeneration
                if shouldRestore {
                    self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                    self.restoreBundleStatusAfterFailedActivation(id: id, previousStatus: previousBundleStatus)
                }
                self.nextBundleLock.unlock()
                if shouldRestore {
                    self.restoreLiveBundleStateAfterFailedReload()
                }
                self.hidePreviewTransitionLoader(reason: "set-preview-reload-failed")
                self.rejectCall(call, message: "Reload failed after setting preview \(id)")
                return
            }

            self.nextBundleLock.lock()
            let isCurrentGeneration = self.activeBundleGeneration == stagedActiveGeneration
            if isCurrentGeneration {
                self.updateCurrentPreviewSessionMetadata(from: preview)
                self.activatePreviewSessionStateLocked(
                    recaptureNextBundle: stagedWhilePreviewActive,
                    stagedPreviousNextBundleId: stagedPreviousNextId
                )
                _ = self.recordPreviewBundle(bundle)
                self.notifyBundleSet(bundle)
            }
            self.nextBundleLock.unlock()
            if isCurrentGeneration {
                self.showPreviewSessionNoticeIfNeeded()
                self.resolveCall(call)
            } else {
                self.hidePreviewTransitionLoader(reason: "set-preview-superseded")
                self.rejectCall(call, message: "Preview activation was superseded by another activation")
            }
        }
    }

    func previewMenuPreviews() -> [[String: Any]] {
        self.listPreviewInfos()
    }

    func setPreviewFromShakeMenu(id: String) -> Bool {
        let trimmedId = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard self.allowPreview, !trimmedId.isEmpty, let preview = self.storedPreviewInfo(id: trimmedId) else {
            return false
        }

        self.showPreviewTransitionLoader(reason: "set-preview-menu")
        guard self.preparePreviewFallbackIfNeeded() else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-fallback-failed")
            return false
        }

        self.nextBundleLock.lock()
        let previousState = self.implementation.captureResetState()
        let stagedWhilePreviewActive = self.previewSessionEnabled
        let stagedPreviousNextId = stagedWhilePreviewActive ? nil : self.implementation.captureNextBundleId()
        let previousBundleStatus = self.implementation.getBundleInfo(id: trimmedId).getStatus()
        guard self.implementation.set(id: trimmedId) else {
            self.nextBundleLock.unlock()
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-failed")
            return false
        }
        self.activeBundleGeneration &+= 1
        let stagedActiveGeneration = self.activeBundleGeneration
        let stagedQueueGeneration = self.queuedBundleGeneration
        self.nextBundleLock.unlock()

        let bundle = self.implementation.getBundleInfo(id: trimmedId)
        guard self.reloadWithoutWaitingForAppReady() else {
            self.nextBundleLock.lock()
            let shouldRestore = self.activeBundleGeneration == stagedActiveGeneration
            if shouldRestore {
                self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                self.restoreBundleStatusAfterFailedActivation(id: trimmedId, previousStatus: previousBundleStatus)
            }
            self.nextBundleLock.unlock()
            if shouldRestore {
                self.restoreLiveBundleStateAfterFailedReload()
            }
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-reload-failed")
            return false
        }

        self.nextBundleLock.lock()
        let isCurrentGeneration = self.activeBundleGeneration == stagedActiveGeneration
        if isCurrentGeneration {
            self.updateCurrentPreviewSessionMetadata(from: preview)
            self.activatePreviewSessionStateLocked(
                recaptureNextBundle: stagedWhilePreviewActive,
                stagedPreviousNextBundleId: stagedPreviousNextId
            )
            _ = self.recordPreviewBundle(bundle)
            self.notifyBundleSet(bundle)
        }
        self.nextBundleLock.unlock()
        if isCurrentGeneration {
            self.showPreviewSessionNoticeIfNeeded()
        } else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-superseded")
        }
        return isCurrentGeneration
    }

    @objc func resetPreview(_ call: CAPPluginCall) {
        guard self.previewSessionEnabled else {
            call.resolve()
            return
        }
        DispatchQueue.global(qos: .userInitiated).async {
            if self.leavePreviewSessionFromShakeMenu() {
                call.resolve()
            } else {
                call.reject("Could not leave preview session")
            }
        }
    }

    @objc func deletePreview(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("deletePreview not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let rawId = call.getString("id") else {
            call.reject("deletePreview called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
            call.reject("deletePreview called without id")
            return
        }
        if self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id {
            call.reject("Cannot delete the active preview")
            return
        }

        self.previewSessionsPersistLock.lock()
        self.previewSessionsLock.lock()
        var sessions = self.previewSessions()
        let removed = sessions.removeValue(forKey: id) != nil
        self.previewSessionsLock.unlock()
        self.savePreviewSessions(sessions)
        self.previewSessionsPersistLock.unlock()

        var deleted = false
        let fallbackId = self.implementation.getPreviewFallbackBundle()?.getId()
        let nextId = self.implementation.getNextBundle()?.getId()
        if removed, id != fallbackId, id != nextId, id != BundleInfo.ID_BUILTIN {
            deleted = self.implementation.delete(id: id, removeInfo: false)
        }

        call.resolve(["removed": removed, "deleted": deleted])
    }

    @objc func checkPreviewUpdate(_ call: CAPPluginCall) {
        self.handlePreviewUpdate(call, shouldDownload: false)
    }

    @objc func updatePreview(_ call: CAPPluginCall) {
        self.handlePreviewUpdate(call, shouldDownload: true)
    }

    private func handlePreviewUpdate(_ call: CAPPluginCall, shouldDownload: Bool) {
        guard self.allowPreview else {
            call.reject("Preview updates not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let rawId = call.getString("id") else {
            call.reject("Preview update called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
            call.reject("Preview update called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id),
              let payloadUrlString = preview["payloadUrl"] as? String,
              let payloadUrl = self.normalizedPreviewPayloadUrl(payloadUrlString) else {
            call.reject("Preview \(id) has no payloadUrl to update from")
            return
        }

        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let payload = try self.fetchPreviewPayload(payloadUrl)
                guard let version = payload.version, !version.isEmpty else {
                    throw self.makePreviewError("Preview payload is missing a version")
                }

                let currentPreviewBundle = self.implementation.getBundleInfo(id: id)
                let upToDate = currentPreviewBundle.getVersionName() == version
                if upToDate || !shouldDownload {
                    self.resolveCall(call, data: [
                        "preview": preview,
                        "latestVersion": version,
                        "upToDate": upToDate,
                        "updated": false,
                        "bundle": currentPreviewBundle.toJSON()
                    ])
                    return
                }

                guard payload.url != nil || payload.manifest?.isEmpty == false else {
                    throw self.makePreviewError("Preview payload is missing download information")
                }

                try self.implementation.verifyManifest(payload.manifest, version: version, checksum: payload.manifestChecksum)
                let next = try self.downloadBundle(
                    // Fallback URL is only provided when payload.url is missing; when manifestEntries is present,
                    // downloadBundle routes through downloadManifest and ignores urlString.
                    urlString: payload.url ?? Self.manifestFallbackDownloadUrl.absoluteString,
                    version: version,
                    sessionKey: payload.sessionKey ?? "",
                    checksum: payload.checksum ?? "",
                    manifestEntries: payload.manifest?.isEmpty == false ? payload.manifest : nil
                )

                let wasActive = self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id
                var stagedActiveGeneration: UInt64?
                if wasActive {
                    self.nextBundleLock.lock()
                    let previousState = self.implementation.captureResetState()
                    let previousBundleStatus = self.implementation.getBundleInfo(id: next.getId()).getStatus()
                    guard self.implementation.set(id: next.getId()) else {
                        self.nextBundleLock.unlock()
                        throw self.makePreviewError("Downloaded preview bundle cannot be applied")
                    }
                    self.activeBundleGeneration &+= 1
                    let activeGen = self.activeBundleGeneration
                    let stagedQueueGeneration = self.queuedBundleGeneration
                    stagedActiveGeneration = activeGen
                    self.nextBundleLock.unlock()

                    guard self.reloadWithoutWaitingForAppReady() else {
                        self.nextBundleLock.lock()
                        let shouldRestore = self.activeBundleGeneration == activeGen
                        if shouldRestore {
                            self.restoreResetStateKeepingAppQueue(
                                previousState,
                                appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration
                            )
                            self.restoreBundleStatusAfterFailedActivation(id: next.getId(), previousStatus: previousBundleStatus)
                        }
                        self.nextBundleLock.unlock()
                        if shouldRestore {
                            self.restoreLiveBundleStateAfterFailedReload()
                        }
                        throw self.makePreviewError("Reload failed after updating preview")
                    }
                }

                let savedPreview: [String: Any]
                var shouldShowNotice = false
                if let activeGen = stagedActiveGeneration {
                    self.nextBundleLock.lock()
                    let isCurrentGeneration = self.activeBundleGeneration == activeGen
                    if isCurrentGeneration {
                        savedPreview = self.recordPreviewBundle(next, replacing: id)
                        self.notifyBundleSet(next)
                        shouldShowNotice = true
                    } else {
                        self.nextBundleLock.unlock()
                        self.rejectCall(call, message: "Preview update was superseded by another activation")
                        return
                    }
                    self.nextBundleLock.unlock()
                } else {
                    savedPreview = self.recordPreviewBundle(next, replacing: id)
                }
                if shouldShowNotice {
                    self.showPreviewSessionNoticeIfNeeded()
                }

                self.resolveCall(call, data: [
                    "preview": savedPreview,
                    "latestVersion": version,
                    "upToDate": false,
                    "updated": true,
                    "bundle": next.toJSON()
                ])
            } catch {
                self.logger.error("Could not update preview: \(error.localizedDescription)")
                self.rejectCall(call, message: "Could not update preview: \(error.localizedDescription)")
            }
        }
    }

    func leavePreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "leave-preview-session")
        let didReset = self.resetToPreviewFallbackBundle()
        guard didReset else {
            self.hidePreviewTransitionLoader(reason: "leave-preview-session-failed")
            return false
        }

        self.endPreviewSession(keepPreviewGuard: true)
        return true
    }

    private func claimIncomingPreviewLeaveIfNeeded() -> Bool {
        previewStateLock.lock()
        defer { previewStateLock.unlock() }
        guard self.backingPreviewSessionEnabled, !self.backingIsLeavingPreviewForIncomingLink else {
            return false
        }
        self.backingIsLeavingPreviewForIncomingLink = true
        return true
    }

    func leavePreviewSessionForLaunchURLIfNeeded() {
        guard let launchUrl = ApplicationDelegateProxy.shared.lastURL,
              self.isPreviewDeepLink(launchUrl),
              self.claimIncomingPreviewLeaveIfNeeded() else {
            return
        }

        self.showPreviewTransitionLoader(reason: "preview-launch-deeplink")
        logger.info("Preview deeplink launch detected while preview session is active; restoring fallback before initial load")
        if !self.leavePreviewSessionWithoutReload() {
            logger.error("Could not leave preview session before initial preview deeplink routing")
            self.isLeavingPreviewForIncomingLink = false
            self.hidePreviewTransitionLoader(reason: "preview-launch-deeplink-failed")
        }
    }

    private func leavePreviewSessionWithoutReload(keepPreviewGuard: Bool = false) -> Bool {
        // Launch-time routing: the startup version floor runs afterwards and reports a below-native fallback.
        guard let previewFallbackBundle = self.resolvePreviewFallbackBundle(
            reason: "preview deeplink launch",
            enforceVersionFloor: false
        ) else {
            return false
        }
        guard self.implementation.stagePreviewFallbackReload(bundle: previewFallbackBundle) else {
            logger.error("Could not stage preview fallback bundle")
            return false
        }

        self.endPreviewSession(keepPreviewGuard: keepPreviewGuard)
        return true
    }

    private func leavePreviewSessionForIncomingPreviewLink() -> Bool {
        self.showPreviewTransitionLoader(reason: "incoming-preview-deeplink")
        guard let previewFallbackBundle = self.resolvePreviewFallbackBundle(reason: "incoming preview deeplink") else {
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            return false
        }

        let previousState = self.implementation.captureResetState()
        guard self.implementation.stagePreviewFallbackReload(bundle: previewFallbackBundle) else {
            logger.error("Could not stage preview fallback bundle")
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            return false
        }

        let didReload = self.reloadWithoutWaitingForAppReady()
        if didReload {
            self.endPreviewSession(keepPreviewGuard: true)
            self.scheduleIncomingPreviewTransitionFallbackClear()
        } else {
            self.implementation.restoreResetState(previousState)
            self.restoreLiveBundleStateAfterFailedReload()
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-reload-failed")
        }
        return didReload
    }

    func reloadPreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "reload-preview-session")
        let didReload: Bool
        switch self.storedPreviewPayloadUrlState() {
        case let .valid(payloadUrl):
            didReload = self.refreshPreviewSessionFromPayloadUrl(payloadUrl)
        case let .invalid(reason):
            self.logger.error("Could not refresh preview session: \(reason)")
            didReload = false
        case .missing:
            didReload = self.reloadWithoutWaitingForAppReady()
        }

        if !didReload {
            self.hidePreviewTransitionLoader(reason: "reload-preview-session-failed")
        }
        return didReload
    }

    func hasActivePreviewSession() -> Bool {
        self.previewSessionEnabled
    }

    func resetToPreviewFallbackBundle() -> Bool {
        guard self.canPerformResetTransition() else { return false }
        guard let fallback = self.resolvePreviewFallbackBundle(reason: "leave preview") else {
            return false
        }

        let previousState = self.implementation.captureResetState()
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        logger.info("Resetting to preview fallback bundle: \(fallback.toString())")
        if self.implementation.stagePreviewFallbackReload(bundle: fallback) && self.reloadWithoutWaitingForAppReady() {
            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
            self.notifyBundleSet(fallback)
            return true
        }
        self.implementation.restoreResetState(previousState)
        self.restoreLiveBundleStateAfterFailedReload()
        return false
    }

    private func resolvePreviewFallbackBundle(reason: String, enforceVersionFloor: Bool = true) -> BundleInfo? {
        let fallback = self.implementation.getPreviewFallbackBundle()
        let usable = fallback.map { !$0.isErrorStatus() && self.implementation.canSet(bundle: $0) } ?? false
        // A native upgrade during preview can leave the fallback below the version floor; never reactivate it.
        if let fallback, usable, !enforceVersionFloor || self.fallbackMeetsVersionFloor(fallback) {
            return fallback
        }

        if let fallback {
            if fallback.isErrorStatus() {
                logger.warn("Preview fallback bundle is in error state for \(reason). Falling back to builtin bundle.")
            } else if usable {
                logger.warn("Preview fallback bundle is below the native version for \(reason). Falling back to builtin bundle.")
            } else {
                logger.warn("Preview fallback bundle is not installable for \(reason). Falling back to builtin bundle.")
            }
        } else {
            logger.warn("No preview fallback bundle available for \(reason). Falling back to builtin bundle.")
        }

        let builtin = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
        if !builtin.isErrorStatus(), self.implementation.canSet(bundle: builtin) {
            return builtin
        }

        logger.error("Builtin bundle is not available to leave preview for \(reason)")
        return nil
    }

    private func endPreviewSession(keepPreviewGuard: Bool = false) {
        let previousShakeMenuEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeMenuDefaultsKey) as? Bool
            ?? self.getBooleanConfig("shakeMenu", defaultValue: false)
        let previousShakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
            ?? self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.restorePreviewPreviousNextBundle()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }

        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        if keepPreviewGuard {
            self.implementation.previewSession = true
        } else {
            self.clearIncomingPreviewTransition()
        }
        self.shakeMenuEnabled = previousShakeMenuEnabled
        self.shakeChannelSelectorEnabled = previousShakeChannelSelectorEnabled
        self.syncShakeMenuGestureRecognizer()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        self.clearPreviewSessionPreferences()
        logger.info("Preview session ended")
    }

    func clearPreviewSessionBecauseDisabled() {
        logger.info("Preview session disabled by config; restoring preview fallback")
        if let bundleToRestore = self.resolvePreviewFallbackBundle(reason: "preview disabled") {
            _ = self.implementation.stagePreviewFallbackReload(bundle: bundleToRestore)
        } else {
            logger.warn("Could not restore preview fallback while disabling preview")
        }

        self.restorePreviewPreviousNextBundle()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.hidePreviewTransitionLoader(reason: "preview-session-disabled")
        self.shakeMenuEnabled = self.getBooleanConfig("shakeMenu", defaultValue: false)
        self.shakeChannelSelectorEnabled = self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.shakeMenuGesture = Self.normalizedShakeMenuGesture(self.getStringConfig("shakeMenuGesture", defaultValue: Self.shakeMenuGestureShake))
        self.syncShakeMenuGestureRecognizer()
        self.clearPreviewSessionPreferences()
    }

    private func clearPreviewSessionPreferences() {
        let keepDefaultChannelSnapshotFallback = self.hasPendingDefaultChannelPreviewSnapshot()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        UserDefaults.standard.removeObject(forKey: self.previewSessionDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousShakeMenuDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousAppIdDefaultsKey)
        if !keepDefaultChannelSnapshotFallback {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        }
        UserDefaults.standard.removeObject(forKey: self.previewAppIdDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func restorePreviewPreviousAppId() {
        guard let previousAppId = UserDefaults.standard.string(forKey: self.previewPreviousAppIdDefaultsKey),
              !previousAppId.isEmpty else {
            return
        }
        self.implementation.appId = previousAppId
        logger.info("Restored appId after preview: \(previousAppId)")
    }

    func restorePreviewPreviousDefaultChannel() -> Bool {
        guard !defaultChannelCleanupMustRetry else {
            logger.warn("Skipping default channel preview restore until cleanup retries")
            return false
        }
        guard let stateFile = self.defaultChannelStateFile(),
              let previewSnapshotFile = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }

        let previousDefaultChannel: String?
        switch self.defaultChannelPreviewSnapshot(file: previewSnapshotFile) {
        case .invalidated:
            return true
        case let .snapshot(channel):
            previousDefaultChannel = channel
        case .missing:
            let hadPreviousDefaultChannel = UserDefaults.standard.object(
                forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey
            ) as? Bool ?? false
            previousDefaultChannel = hadPreviousDefaultChannel
                ? UserDefaults.standard.string(forKey: self.previewPreviousDefaultChannelDefaultsKey)
                : nil
            do {
                try self.persistDefaultChannelPreviewSnapshot(
                    channel: previousDefaultChannel,
                    file: previewSnapshotFile
                )
            } catch {
                logger.warn("Cannot migrate default channel preview snapshot: \(error.localizedDescription)")
                return false
            }
        case .unreadable:
            logger.warn("Cannot restore default channel from an unreadable preview snapshot")
            return false
        }

        return self.persistRestoredDefaultChannelFromPreview(
            channel: previousDefaultChannel,
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        )
    }

    private func applyRestoredDefaultChannelFromPreview(_ channel: String?) {
        let configDefaultChannel = self.getStringConfig("defaultChannel", defaultValue: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedChannel = channel?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let channel = trimmedChannel, !channel.isEmpty {
            UserDefaults.standard.set(channel, forKey: self.defaultChannelDefaultsKey)
            self.implementation.defaultChannel = channel
            logger.info("Restored defaultChannel after preview")
        } else {
            UserDefaults.standard.removeObject(forKey: self.defaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: self.defaultChannelFromSetChannelDefaultsKey)
            self.implementation.defaultChannel = configDefaultChannel
            logger.info("Restored defaultChannel after preview to config value")
        }
    }

    private func persistRestoredDefaultChannelFromPreview(
        channel: String?,
        stateFile: URL,
        previewSnapshotFile: URL
    ) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        let trimmedChannel = channel?.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedChannel = (trimmedChannel?.isEmpty == false) ? trimmedChannel : nil
        let didPersist: Bool
        do {
            try self.persistDefaultChannelStateWithoutLock(channel: normalizedChannel, file: stateFile)
            try self.persistDefaultChannelPreviewSnapshotWithoutLock(
                channel: nil,
                isValid: false,
                file: previewSnapshotFile
            )
            didPersist = true
        } catch {
            let persistedState = self.defaultChannelStateWithoutLock(file: stateFile)
            let persistedSnapshot = self.defaultChannelPreviewSnapshotWithoutLock(file: previewSnapshotFile)
            if persistedState.exists,
               persistedState.isReadable,
               persistedState.channel == normalizedChannel,
               persistedSnapshot == .invalidated {
                logger.warn("Default channel preview restore committed before metadata update failed")
                didPersist = true
            } else {
                logger.warn("Cannot durably restore default channel after preview: \(error.localizedDescription)")
                didPersist = false
            }
        }
        self.applyRestoredDefaultChannelFromPreview(normalizedChannel)
        self.defaultChannelStateGeneration &+= 1
        self.latestCommittedDefaultChannelSnapshot = self.captureDefaultChannelStateSnapshotWithoutLock()
        return didPersist
    }

    func normalizedPreviewAppId(_ rawAppId: String?) -> String? {
        guard let rawAppId else {
            return nil
        }

        let appId = rawAppId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !appId.isEmpty else {
            return nil
        }

        let lowercasedAppId = appId.lowercased()
        if lowercasedAppId == "undefined" || lowercasedAppId == "null" {
            return nil
        }

        return appId
    }

    private func normalizedPreviewPayloadUrl(_ rawPayloadUrl: String?) -> URL? {
        guard let rawPayloadUrl else {
            return nil
        }
        if case let .valid(url) = self.validateNetworkEndpointUrl(rawPayloadUrl) {
            return url
        }
        return nil
    }

    private enum StoredPreviewPayloadUrlState {
        case missing
        case valid(URL)
        case invalid(String)
    }

    private func storedPreviewPayloadUrlState() -> StoredPreviewPayloadUrlState {
        guard let rawPayloadUrl = UserDefaults.standard.string(forKey: self.previewPayloadUrlDefaultsKey) else {
            return .missing
        }
        let trimmed = rawPayloadUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            return .missing
        }
        switch self.validateNetworkEndpointUrl(trimmed) {
        case let .valid(url):
            return .valid(url)
        case .invalid:
            return .invalid("Invalid preview payloadUrl")
        case let .insecure(message):
            return .invalid(message)
        }
    }

    private func previewPath(from url: URL) -> String {
        if url.scheme == self.previewDeepLinkScheme {
            var components: [String] = []
            if let host = url.host, !host.isEmpty {
                components.append(host)
            }
            components.append(contentsOf: url.path.split(separator: self.previewPathSeparator).map(String.init))
            return self.normalizedPreviewPath(components)
        }

        return url.path
    }

    private func normalizedPreviewPath(_ components: [String]) -> String {
        let separator = String(self.previewPathSeparator)
        return separator + components.filter { !$0.isEmpty }.joined(separator: separator)
    }

    private func previewDeepLinkPath(_ leafComponent: String) -> String {
        self.normalizedPreviewPath([self.previewDeepLinkRootComponent, leafComponent])
    }

    private func isPreviewDeepLink(_ url: URL) -> Bool {
        let path = self.previewPath(from: url)
        return path == self.previewDeepLinkPath(self.previewDeepLinkChannelComponent) ||
            path == self.previewDeepLinkPath(self.previewDeepLinkBundleComponent)
    }

    @objc func handleOpenURLForPreviewSession(notification: NSNotification) {
        let rawUrl = (notification.object as? [String: Any])?["url"]
        let url = rawUrl as? URL ?? (rawUrl as? NSURL).map { $0 as URL }
        guard let url,
              self.isPreviewDeepLink(url),
              self.claimIncomingPreviewLeaveIfNeeded() else {
            return
        }

        self.showPreviewTransitionLoader(reason: "incoming-preview-deeplink")
        logger.info("Preview deeplink received while preview session is active; restoring fallback before routing")
        DispatchQueue.global(qos: .userInitiated).async {
            let didLeave = self.leavePreviewSessionForIncomingPreviewLink()
            if !didLeave {
                self.logger.error("Could not leave preview session before routing incoming preview deeplink")
                self.isLeavingPreviewForIncomingLink = false
                self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            }
        }
    }

    private func fetchPreviewPayload(_ payloadUrl: URL) throws -> PreviewPayload {
        var request = URLRequest(url: payloadUrl)
        request.setValue("application/json", forHTTPHeaderField: "Accept")

        let semaphore = DispatchSemaphore(value: 0)
        var responseData: Data?
        var response: URLResponse?
        var responseError: Error?

        self.implementation.startRawDataTask(request) { data, urlResponse, error in
            responseData = data
            response = urlResponse
            responseError = error
            semaphore.signal()
        }

        if semaphore.wait(timeout: .now() + 60) == .timedOut {
            throw makePreviewError("Preview payload request timed out")
        }

        if let responseError = responseError {
            throw responseError
        }

        let data = responseData ?? Data()
        if let httpResponse = response as? HTTPURLResponse, !(200...299).contains(httpResponse.statusCode) {
            if let payload = try? JSONDecoder().decode(PreviewPayload.self, from: data) {
                throw makePreviewError(payload.message ?? payload.error ?? "Preview payload request failed with HTTP \(httpResponse.statusCode)")
            }
            let message = String(data: data, encoding: .utf8) ?? "Preview payload request failed with HTTP \(httpResponse.statusCode)"
            throw makePreviewError(message)
        }

        return try JSONDecoder().decode(PreviewPayload.self, from: data)
    }

    private func refreshPreviewSessionFromPayloadUrl(_ payloadUrl: URL) -> Bool {
        do {
            let payload = try self.fetchPreviewPayload(payloadUrl)
            guard let version = payload.version, !version.isEmpty else {
                throw makePreviewError("Preview payload is missing a version")
            }
            guard payload.url != nil || payload.manifest?.isEmpty == false else {
                throw makePreviewError("Preview payload is missing download information")
            }

            let current = self.implementation.getCurrentBundle()
            if current.getVersionName() == version {
                self.logger.info("Preview payload unchanged, reloading current bundle")
                return self.reloadWithoutWaitingForAppReady()
            }

            try self.implementation.verifyManifest(payload.manifest, version: version, checksum: payload.manifestChecksum)
            let next = try self.downloadBundle(
                // Fallback URL is only provided when payload.url is missing; when manifestEntries is present,
                // downloadBundle routes through downloadManifest and ignores urlString.
                urlString: payload.url ?? Self.manifestFallbackDownloadUrl.absoluteString,
                version: version,
                sessionKey: payload.sessionKey ?? "",
                checksum: payload.checksum ?? "",
                manifestEntries: payload.manifest?.isEmpty == false ? payload.manifest : nil
            )

            self.nextBundleLock.lock()
            let previousState = self.implementation.captureResetState()
            let previousBundleStatus = self.implementation.getBundleInfo(id: next.getId()).getStatus()
            guard self.implementation.set(id: next.getId()) else {
                self.nextBundleLock.unlock()
                throw makePreviewError("Downloaded preview bundle cannot be applied")
            }
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()

            guard self.reloadWithoutWaitingForAppReady() else {
                self.nextBundleLock.lock()
                let shouldRestore = self.activeBundleGeneration == stagedActiveGeneration
                if shouldRestore {
                    self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                    self.restoreBundleStatusAfterFailedActivation(id: next.getId(), previousStatus: previousBundleStatus)
                }
                self.nextBundleLock.unlock()
                if shouldRestore {
                    self.restoreLiveBundleStateAfterFailedReload()
                }
                return false
            }

            self.nextBundleLock.lock()
            let isCurrentGeneration = self.activeBundleGeneration == stagedActiveGeneration
            if isCurrentGeneration {
                _ = self.recordPreviewBundle(next, replacing: current.getId())
                self.notifyBundleSet(next)
            }
            self.nextBundleLock.unlock()
            return isCurrentGeneration
        } catch {
            self.logger.error("Could not refresh preview session: \(error.localizedDescription)")
            return false
        }
    }

    func clearPreviewSessionForNativeBuildChange() {
        guard self.previewSessionEnabled || self.implementation.getPreviewFallbackBundle() != nil || !self.previewSessions().isEmpty else {
            return
        }
        logger.info("Native build changed; clearing preview session state")
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.shakeMenuEnabled = self.getBooleanConfig("shakeMenu", defaultValue: false)
        self.shakeChannelSelectorEnabled = self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.shakeMenuGesture = Self.normalizedShakeMenuGesture(self.getStringConfig("shakeMenuGesture", defaultValue: Self.shakeMenuGestureShake))
        self.syncShakeMenuGestureRecognizer()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        _ = self.implementation.setNextBundle(next: Optional<String>.none)
        self.clearPreviewSessionPreferences()
        self.previewSessionsPersistLock.lock()
        UserDefaults.standard.removeObject(forKey: self.previewSessionsDefaultsKey)
        UserDefaults.standard.synchronize()
        self.previewSessionsPersistLock.unlock()
    }

    private func restorePreviewPreviousNextBundle() {
        let previousNextBundleId = UserDefaults.standard.string(forKey: self.previewPreviousNextBundleDefaultsKey)
        self.restoreNextBundleSnapshotWithGeneration(previousNextBundleId: previousNextBundleId)
    }

    func showPreviewSessionNoticeIfNeeded() {
        previewStateLock.lock()
        let shouldShow = self.backingPreviewSessionEnabled && self.backingPreviewSessionAlertPending
        if shouldShow {
            self.backingPreviewSessionAlertPending = false
        }
        previewStateLock.unlock()
        guard shouldShow else {
            return
        }
        UserDefaults.standard.set(false, forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()

        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(600)) { [weak self] in
            guard let self, self.previewSessionEnabled else {
                return
            }
            if let topVC = UIApplication.topViewController(self.bridge?.viewController),
               topVC.isKind(of: UIAlertController.self) {
                self.previewSessionAlertPending = true
                UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
                UserDefaults.standard.synchronize()
                return
            }

            let alert = UIAlertController(
                title: "Preview started",
                message: self.shakeMenuGesture == Self.shakeMenuGestureThreeFingerPinch ? "Three-finger pinch to open menu." : "Shake to open menu.",
                preferredStyle: .alert
            )
            alert.addAction(UIAlertAction(title: "Got it", style: .default))
            if let topVC = UIApplication.topViewController(self.bridge?.viewController) {
                topVC.present(alert, animated: true)
            } else {
                self.previewSessionAlertPending = true
                UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
                UserDefaults.standard.synchronize()
            }
        }
    }

    func showPreviewTransitionLoader(reason: String) {
        let showLoader = { [weak self] in
            guard let self else { return }
            self.previewTransitionLoaderRequested = true

            if let container = self.previewTransitionLoaderContainer {
                self.previewTransitionLoaderTimeoutWorkItem?.cancel()
                self.schedulePreviewTransitionLoaderTimeout()
                container.superview?.bringSubviewToFront(container)
                return
            }

            guard let rootView = self.bridge?.viewController?.view else {
                self.logger.warn("Preview transition loader unavailable: root view missing for \(reason)")
                self.previewTransitionLoaderRequested = false
                return
            }

            self.previewTransitionLoaderTimeoutWorkItem?.cancel()
            self.schedulePreviewTransitionLoaderTimeout()

            let overlay = self.createLoaderOverlay(
                backgroundColor: UIColor.black.withAlphaComponent(0.18),
                isUserInteractionEnabled: true,
                indicatorColor: UIColor.white
            )
            self.attachLoaderOverlay(overlay, to: rootView)
            self.previewTransitionLoaderContainer = overlay.container
            self.previewTransitionLoaderView = overlay.indicator
            self.logger.info("Preview transition loader shown: \(reason)")
        }

        if Thread.isMainThread {
            showLoader()
        } else {
            DispatchQueue.main.async(execute: showLoader)
        }
    }

    func hidePreviewTransitionLoader(reason: String) {
        let hideLoader = { [weak self] in
            guard let self else { return }
            guard self.previewTransitionLoaderRequested ||
                    self.previewTransitionLoaderContainer != nil ||
                    self.previewTransitionLoaderTimeoutWorkItem != nil else {
                return
            }
            self.previewTransitionLoaderRequested = false
            self.previewTransitionLoaderTimeoutWorkItem?.cancel()
            self.previewTransitionLoaderTimeoutWorkItem = nil
            guard self.previewTransitionLoaderContainer != nil else {
                return
            }
            self.previewTransitionLoaderView?.stopAnimating()
            self.previewTransitionLoaderContainer?.removeFromSuperview()
            self.previewTransitionLoaderView = nil
            self.previewTransitionLoaderContainer = nil
            self.logger.info("Preview transition loader hidden: \(reason)")
        }

        if Thread.isMainThread {
            hideLoader()
        } else {
            DispatchQueue.main.async(execute: hideLoader)
        }
    }

    private func schedulePreviewTransitionLoaderTimeout() {
        self.previewTransitionLoaderTimeoutWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.hidePreviewTransitionLoader(reason: "preview-transition-timeout")
        }
        self.previewTransitionLoaderTimeoutWorkItem = workItem
        DispatchQueue.main.asyncAfter(
            deadline: .now() + .milliseconds(Self.previewLoaderTimeoutMs),
            execute: workItem
        )
    }
}
#endif
