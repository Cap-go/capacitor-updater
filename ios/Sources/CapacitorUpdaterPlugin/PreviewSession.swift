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
    private struct PreviewPayload: Decodable {
        let version: String?
        let url: String?
        let checksum: String?
        let sessionKey: String?
        let manifest: [ManifestEntry]?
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
        UserDefaults.standard.set(sessions, forKey: self.previewSessionsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func metadataString(_ metadata: [String: Any], _ key: String) -> String? {
        self.normalizedPreviewMetadataValue(metadata[key] as? String)
    }

    private func currentPreviewMetadataValue(forKey key: String) -> String? {
        self.normalizedPreviewMetadataValue(UserDefaults.standard.string(forKey: key))
    }

    private func previewInfo(
        id: String,
        metadata: [String: Any],
        availableBundleIds: Set<String>,
        currentBundleId: String
    ) -> [String: Any]? {
        let bundle = self.implementation.getBundleInfo(id: id)
        if !bundle.isBuiltin() && !availableBundleIds.contains(id) {
            return nil
        }
        if bundle.isDeleted() || bundle.isErrorStatus() {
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

    private func listPreviewInfos(cleanup: Bool = true) -> [[String: Any]] {
        let availableBundleIds = Set(self.implementation.list().map { $0.getId() })
        let currentBundleId = self.implementation.getCurrentBundleId()
        var sessions = self.previewSessions()
        var previews: [[String: Any]] = []
        var staleIds: [String] = []

        for (id, metadata) in sessions {
            if let info = self.previewInfo(
                id: id,
                metadata: metadata,
                availableBundleIds: availableBundleIds,
                currentBundleId: currentBundleId
            ) {
                previews.append(info)
            } else {
                staleIds.append(id)
            }
        }

        if cleanup && !staleIds.isEmpty {
            for id in staleIds {
                sessions.removeValue(forKey: id)
            }
            self.savePreviewSessions(sessions)
        }

        return previews.sorted { first, second in
            let firstUsed = first["lastUsedAt"] as? String ?? ""
            let secondUsed = second["lastUsedAt"] as? String ?? ""
            return firstUsed > secondUsed
        }
    }

    private func storedPreviewInfo(id: String) -> [String: Any]? {
        let sessions = self.previewSessions()
        guard let metadata = sessions[id] else {
            return nil
        }
        let availableBundleIds = Set(self.implementation.list().map { $0.getId() })
        return self.previewInfo(
            id: id,
            metadata: metadata,
            availableBundleIds: availableBundleIds,
            currentBundleId: self.implementation.getCurrentBundleId()
        )
    }

    @discardableResult
    func recordPreviewBundle(_ bundle: BundleInfo, replacing oldId: String? = nil) -> [String: Any] {
        let now = Date().iso8601withFractionalSeconds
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
        self.savePreviewSessions(sessions)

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
            self.replaceAppIdentity(appId)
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
        self.previewSessionEnabled || self.isLeavingPreviewForIncomingLink || self.implementation.previewSession
    }

    func endActivePreviewSessionForStartupFloorRejectionForTesting() {
        self.endActivePreviewSessionForStartupFloorRejection()
    }

    func endActivePreviewSessionForStartupFloorRejection() {
        guard self.isPreviewSessionStateActive() else {
            self.finishPreviewChannelTransition()
            return
        }
        logger.warn("Ending active preview session after startup version floor rejection")
        let previousShakeMenuEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeMenuDefaultsKey) as? Bool
            ?? self.getBooleanConfig("shakeMenu", defaultValue: false)
        let previousShakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
            ?? self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        self.restorePreviewPreviousNextBundle(deferVersionBelowNativeStat: true)
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.shakeMenuEnabled = previousShakeMenuEnabled
        self.shakeChannelSelectorEnabled = previousShakeChannelSelectorEnabled
        self.syncShakeMenuGestureRecognizer()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        self.clearPreviewSessionPreferences()
    }

    func shouldBlockAutoUpdateForPreviewSession() -> Bool {
        guard self.isPreviewSessionStateActive() else {
            return false
        }

        logger.info("Preview session is active. Skipping normal auto-update work.")
        return true
    }

    func clearIncomingPreviewTransition() {
        self.previewTransitionClearWorkItem?.cancel()
        self.previewTransitionClearWorkItem = nil
        defaultChannelStateLock.lock()
        self.isLeavingPreviewForIncomingLink = false
        let shouldFlush = !self.previewSessionEnabled
        if shouldFlush {
            self.implementation.previewSession = false
        }
        defaultChannelStateLock.unlock()
        if shouldFlush {
            self.implementation.flushPendingVersionBelowNativeStat()
        }
    }

    private func scheduleIncomingPreviewTransitionFallbackClear() {
        self.previewTransitionClearWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.clearIncomingPreviewTransition()
        }
        self.previewTransitionClearWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.appReadyTimeout), execute: workItem)
    }

    private func resolvePendingDurableDefaultChannelRestoreBeforePreviewEntry() -> Bool {
        guard self.pendingDurableDefaultChannelRestore else {
            return true
        }
        if UserDefaults.standard.object(forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey) == nil {
            self.pendingDurableDefaultChannelRestore = false
            self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
            return true
        }
        guard let stateFile = self.defaultChannelStateFile(),
              let previewSnapshotFile = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        switch self.defaultChannelPreviewSnapshot(file: previewSnapshotFile) {
        case .unreadable:
            return false
        case let .snapshot(authoritativeChannel):
            guard self.persistRestoredDefaultChannelFromPreview(
                channel: authoritativeChannel,
                stateFile: stateFile,
                previewSnapshotFile: previewSnapshotFile
            ) else {
                return false
            }
        case .missing, .invalidated:
            let hadPreviousDefaultChannel = UserDefaults.standard.object(
                forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey
            ) as? Bool ?? false
            let recoveredLiveChannel = hadPreviousDefaultChannel
                ? UserDefaults.standard.string(forKey: self.previewPreviousDefaultChannelDefaultsKey)
                : nil
            guard self.persistRestoredDefaultChannelFromPreview(
                channel: recoveredLiveChannel,
                stateFile: stateFile,
                previewSnapshotFile: previewSnapshotFile
            ) else {
                return false
            }
        }
        self.pendingDurableDefaultChannelRestore = false
        self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
        return true
    }

    private func reconcileDefaultChannelRecoverySnapshotBeforePreviewEntry() -> Bool {
        guard let snapshotFile = self.defaultChannelPreviewSnapshotFile(),
              let stateFile = self.defaultChannelStateFile() else {
            return false
        }
        switch self.defaultChannelPreviewSnapshot(file: snapshotFile) {
        case .invalidated, .missing:
            return true
        case .unreadable:
            logger.error("Cannot reconcile unreadable default channel preview snapshot before preview entry")
            return false
        case let .snapshot(authoritativeChannel):
            let state = self.defaultChannelState(file: stateFile)
            if state.exists, state.isReadable, state.channel == authoritativeChannel {
                return true
            }
            do {
                try self.persistDefaultChannelState(channel: authoritativeChannel, file: stateFile)
            } catch {
                logger.error("Cannot reconcile recovery snapshot channel before preview entry")
                return false
            }
            self.reconcileDefaultChannelDefaults(with: authoritativeChannel)
            let configDefaultChannel = self.getStringConfig("defaultChannel", defaultValue: "")
            self.implementation.defaultChannel = authoritativeChannel ?? configDefaultChannel
            self.pendingDurableDefaultChannelRestore = false
            self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
            return true
        }
    }

    func preparePreviewFallbackIfNeeded() -> Bool {
        guard beginPreviewChannelTransition() else { return false }
        guard savePreviewFallbackIfNeeded() else {
            finishPreviewChannelTransition()
            return false
        }
        return true
    }

    private func savePreviewFallbackIfNeeded() -> Bool {
        if self.previewSessionEnabled {
            return true
        }

        let current = self.implementation.getCurrentBundle()
        guard self.implementation.setPreviewFallbackBundle(fallback: current.getId()) else {
            logger.error("Could not save current bundle as preview fallback")
            return false
        }

        if let previousNext = self.implementation.getNextBundle(),
           !previousNext.isDeleted(),
           !previousNext.isErrorStatus() {
            UserDefaults.standard.set(previousNext.getId(), forKey: self.previewPreviousNextBundleDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
        }

        guard self.resolvePendingDurableDefaultChannelRestoreBeforePreviewEntry() else {
            _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
            logger.error("Cannot enter preview until durable default channel restore succeeds")
            return false
        }

        guard self.reconcileDefaultChannelRecoverySnapshotBeforePreviewEntry() else {
            _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
            logger.error("Cannot reconcile recovery snapshot before preview entry")
            return false
        }

        let previousDefaultChannel = self.persistedDefaultChannel()
        guard self.persistDefaultChannelPreviewSnapshot(channel: previousDefaultChannel) else {
            _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
            logger.error("Could not durably save the default channel preview snapshot")
            return false
        }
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

    final class StagedPreviewSelection {
        fileprivate var abandonedRollback: PreviewSelectionRollbackState?
    }

    // Protected by nextBundleLock. A selection that displaces an exit may finish
    // either before the exit returns (give ownership back) or after (undo both).
    final class StagedPreviewExit {
        let generation: UInt64
        var abandoned: ResetRollback?

        init(generation: UInt64) {
            self.generation = generation
        }
    }

    fileprivate struct PreviewSelectionRollbackState {
        var displacedExit: StagedPreviewExit?
        let previewSessionWasActive: Bool
        let resetState: CapgoUpdater.ResetState
        let stagedQueueGeneration: UInt64
        let previousActiveGeneration: UInt64
        var stagedActiveGeneration: UInt64
        let previewTargetBundleId: String?
        let previewTargetBundlePreviousStatus: String?
        var appId: String
        let previewAppId: String?
        let previewPayloadUrl: String?
        let previewName: String?
        let previewSource: String?
        let shakeMenuEnabled: Bool
        let shakeMenuSettingGeneration: UInt64
        let activePreviewDefaultChannel: String?
        let previewSessionAlertPending: Bool
        var stagedAppIdentityGeneration: UInt64

        mutating func recordPostSelectionAppIdentityGeneration(_ generation: UInt64) {
            stagedAppIdentityGeneration = generation
        }

        mutating func recordPreSelectionAppId(_ previousAppId: String) {
            appId = previousAppId
        }
    }

    private func stagePreviewSelectionIdentity(
        from preview: [String: Any],
        rollback: inout PreviewSelectionRollbackState
    ) {
        let staged = self.stagePreviewIdentityCapturingPreviousAppId(from: preview)
        self.activatePreviewSessionState()
        rollback.recordPreSelectionAppId(staged.previousAppId)
        rollback.recordPostSelectionAppIdentityGeneration(staged.stagedAppIdentityGeneration)
    }

    /// Captures the previous app ID, stages the preview identity, and captures the resulting identity generation
    /// within one defaultChannelStateLock section (innermost in downloadLock -> nextBundleLock -> defaultChannelStateLock).
    func stagePreviewIdentityCapturingPreviousAppId(
        from preview: [String: Any]
    ) -> (previousAppId: String, stagedAppIdentityGeneration: UInt64) {
        self.defaultChannelStateLock.lock()
        defer { self.defaultChannelStateLock.unlock() }
        let previousAppId = self.implementation.appId
        self.updateCurrentPreviewSessionMetadata(from: preview)
        let stagedAppIdentityGeneration = self.captureAppIdentityGenerationForPreviewRollback()
        return (previousAppId, stagedAppIdentityGeneration)
    }

    private func capturePreviewSelectionRollbackStateUnderNextBundleLock(
        previewTargetBundleId: String? = nil,
        previewTargetBundlePreviousStatus: String? = nil
    ) -> PreviewSelectionRollbackState {
        let generations = self.captureBundleGenerationsForPreviewRollbackUnderNextBundleLock()
        let previewWasActive = self.previewSessionEnabled
        return PreviewSelectionRollbackState(
            previewSessionWasActive: previewWasActive,
            resetState: self.implementation.captureResetState(),
            stagedQueueGeneration: generations.queued,
            previousActiveGeneration: generations.active,
            stagedActiveGeneration: generations.active,
            previewTargetBundleId: previewTargetBundleId,
            previewTargetBundlePreviousStatus: previewTargetBundlePreviousStatus,
            appId: self.implementation.appId,
            previewAppId: UserDefaults.standard.string(forKey: self.previewAppIdDefaultsKey),
            previewPayloadUrl: UserDefaults.standard.string(forKey: self.previewPayloadUrlDefaultsKey),
            previewName: UserDefaults.standard.string(forKey: self.previewNameDefaultsKey),
            previewSource: UserDefaults.standard.string(forKey: self.previewSourceDefaultsKey),
            shakeMenuEnabled: self.shakeMenuEnabled,
            shakeMenuSettingGeneration: self.shakeMenuSettingGeneration,
            activePreviewDefaultChannel: previewWasActive ? self.implementation.defaultChannel : nil,
            previewSessionAlertPending: self.previewSessionAlertPending,
            stagedAppIdentityGeneration: self.captureAppIdentityGenerationForPreviewRollback()
        )
    }

    private func captureRollbackAndStagePreviewActivation(
        id: String, preview: [String: Any]?
    ) -> (rollback: PreviewSelectionRollbackState, previousBundleName: String)? {
        // Lock order: nextBundleLock -> defaultChannelStateLock.
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let targetStatus = self.implementation.getBundleInfo(id: id).getStatus()
        var rollback = self.capturePreviewSelectionRollbackStateUnderNextBundleLock(
            previewTargetBundleId: id,
            previewTargetBundlePreviousStatus: targetStatus
        )
        if let exit = self.stagedPreviewExit, exit.generation == rollback.previousActiveGeneration {
            rollback.displacedExit = exit
        }
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        guard self.implementation.stageBundleActivation(id: id) else {
            return nil
        }
        self.activeBundleGeneration &+= 1
        rollback.stagedActiveGeneration = self.activeBundleGeneration
        // A reset must see both the staged bundle and its session, or neither.
        if let preview {
            self.stagePreviewSelectionIdentity(from: preview, rollback: &rollback)
            self.stagedPreviewSelection = StagedPreviewSelection()
        }
        return (rollback, previousBundleName)
    }

    internal func captureRollbackTargetStatusAndStageForTesting(id: String) -> String? {
        self.captureRollbackAndStagePreviewActivation(id: id, preview: nil)?.rollback.previewTargetBundlePreviousStatus
    }

    internal func revertFailedPreviewSelectionForTesting(
        previewSessionWasActive: Bool,
        resetState: CapgoUpdater.ResetState,
        appId: String,
        stagedAppIdentityGeneration: UInt64 = 0
    ) {
        let rollback = PreviewSelectionRollbackState(
            previewSessionWasActive: previewSessionWasActive,
            resetState: resetState,
            stagedQueueGeneration: 0,
            previousActiveGeneration: 0,
            stagedActiveGeneration: 0,
            previewTargetBundleId: nil,
            previewTargetBundlePreviousStatus: nil,
            appId: appId,
            previewAppId: nil,
            previewPayloadUrl: nil,
            previewName: nil,
            previewSource: nil,
            shakeMenuEnabled: false,
            shakeMenuSettingGeneration: self.shakeMenuSettingGeneration,
            activePreviewDefaultChannel: nil,
            previewSessionAlertPending: false,
            stagedAppIdentityGeneration: stagedAppIdentityGeneration
        )
        self.revertFailedPreviewSelection(rollback)
    }

    private func revertFailedPreviewSelection(_ rollback: PreviewSelectionRollbackState) {
        // Global lock order: downloadLock -> nextBundleLock -> defaultChannelStateLock.
        self.nextBundleLock.lock()
        let selection = self.stagedPreviewSelection
        self.stagedPreviewSelection = nil
        self.defaultChannelStateLock.lock()
        if rollback.previewSessionWasActive,
           !(self.previewSessionEnabled && UserDefaults.standard.bool(forKey: self.previewSessionDefaultsKey)) {
            self.previewSessionEnabled = false
            self.previewSessionAlertPending = false
            self.implementation.previewSession = false
            self.finishPreviewChannelTransition()
            self.defaultChannelStateLock.unlock()
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            return
        }
        // If an exit displaced us, it must undo both stages if its reload also fails.
        guard self.activeBundleGeneration == rollback.stagedActiveGeneration else {
            selection?.abandonedRollback = rollback
            self.finishPreviewChannelTransition()
            self.defaultChannelStateLock.unlock()
            self.nextBundleLock.unlock()
            return
        }
        self.restorePreviewSelectionLocked(rollback)
        self.defaultChannelStateLock.unlock()
        self.nextBundleLock.unlock()
        self.syncShakeMenuGestureRecognizer()
        self.restoreLiveBundleStateAfterFailedReload()
    }

    // Requires nextBundleLock and defaultChannelStateLock, in that order.
    private func restorePreviewSelectionLocked(_ rollback: PreviewSelectionRollbackState) {
        if let targetId = rollback.previewTargetBundleId,
           let previousStatus = rollback.previewTargetBundlePreviousStatus {
            self.restoreBundleStatusIfActivationUnchangedUnderLock(
                id: targetId,
                status: previousStatus,
                stagedActiveGeneration: rollback.stagedActiveGeneration
            )
        }
        let exit = rollback.displacedExit?.abandoned
        self.restoreResetStateKeepingAppQueueUnderLock(
            exit?.state ?? rollback.resetState,
            stagedQueueGeneration: exit?.queued ?? rollback.stagedQueueGeneration,
            stagedActiveGeneration: rollback.stagedActiveGeneration
        )
        self.activeBundleGeneration = exit?.active ?? rollback.previousActiveGeneration
        self.restorePreviewMetadataDefaults(
            appId: rollback.previewAppId,
            payloadUrl: rollback.previewPayloadUrl,
            name: rollback.previewName,
            source: rollback.previewSource
        )
        // Selection only forces the menu on. It never writes the selector or gesture.
        if self.shakeMenuSettingGeneration == rollback.shakeMenuSettingGeneration {
            self.shakeMenuEnabled = rollback.shakeMenuEnabled
        }
        if rollback.previewSessionWasActive {
            if let channel = rollback.activePreviewDefaultChannel, !channel.isEmpty {
                self.applyRestoredDefaultChannelFromPreview(channel)
            }
            self.previewSessionEnabled = true
            self.implementation.previewSession = true
            self.previewSessionAlertPending = rollback.previewSessionAlertPending
            UserDefaults.standard.set(
                rollback.previewSessionAlertPending,
                forKey: self.previewSessionAlertPendingDefaultsKey
            )
        } else {
            if !self.restorePreviewPreviousDefaultChannel() {
                logger.warn("Default channel preview restore will retry after failed preview selection")
            }
            self.previewSessionEnabled = false
            self.previewSessionAlertPending = false
            self.implementation.previewSession = false
            self.cancelPreviewEntry(clearFallback: true, releasePreviewChannelTransition: false)
        }
        self.commitFailedPreviewSelectionChannelRollback(
            appId: rollback.appId,
            stagedAppIdentityGeneration: rollback.stagedAppIdentityGeneration
        )
    }

    private func restorePreviewMetadataDefaults(
        appId: String?,
        payloadUrl: String?,
        name: String?,
        source: String?
    ) {
        if let appId, !appId.isEmpty {
            UserDefaults.standard.set(appId, forKey: self.previewAppIdDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewAppIdDefaultsKey)
        }
        if let payloadUrl, !payloadUrl.isEmpty {
            UserDefaults.standard.set(payloadUrl, forKey: self.previewPayloadUrlDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        }
        if let name, !name.isEmpty {
            UserDefaults.standard.set(name, forKey: self.previewNameDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        }
        if let source, !source.isEmpty {
            UserDefaults.standard.set(source, forKey: self.previewSourceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        }
        UserDefaults.standard.synchronize()
    }

    func cancelPreviewEntry(clearFallback: Bool = true, releasePreviewChannelTransition: Bool = true) {
        defer {
            if releasePreviewChannelTransition {
                self.finishPreviewChannelTransition()
            }
        }
        // Switching between saved previews reuses the active session's live fallback.
        guard !previewSessionEnabled else { return }
        let retireChannelSnapshot = !self.pendingDurableDefaultChannelRestore
        if retireChannelSnapshot, let file = self.defaultChannelPreviewSnapshotFile() {
            do {
                try self.invalidateDefaultChannelPreviewSnapshot(file: file)
            } catch {
                logger.warn("Could not retire cancelled preview snapshot: \(error.localizedDescription)")
            }
        }
        self.clearPreviewSessionPreferences(clearPreviewFallback: clearFallback)
    }

    private func activatePreviewSessionState() {
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "preview-session-started")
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
        defer { self.finishPreviewChannelTransition() }

        if let previewAppId = previewAppId, !previewAppId.isEmpty {
            self.replaceAppIdentity(previewAppId)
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

    private func finalizePreviewIfCurrent(
        _ bundle: BundleInfo, _ previousBundleName: String, _ rollback: PreviewSelectionRollbackState
    ) -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let selection = self.stagedPreviewSelection
        self.stagedPreviewSelection = nil
        guard self.activeBundleGeneration == rollback.stagedActiveGeneration else {
            selection?.abandonedRollback = rollback
            self.finishPreviewChannelTransition()
            return false
        }
        self.implementation.finalizeBundleActivation(bundle: bundle, previousBundleName: previousBundleName)
        _ = self.recordPreviewBundle(bundle)
        self.finishPreviewChannelTransition()
        self.notifyBundleSet(bundle)
        return true
    }

    @objc func setPreview(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("setPreview not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("setPreview called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id) else {
            call.reject("Preview \(id) is not available locally")
            return
        }

        self.showPreviewTransitionLoader(reason: "set-preview")
        DispatchQueue.global(qos: .userInitiated).async {
            guard self.beginPreviewSelectionIfIdle() else {
                self.hidePreviewTransitionLoader(reason: "set-preview-overlap")
                call.reject("Another preview selection is already in progress")
                return
            }
            defer { self.endPreviewSelection() }
            let candidate = self.implementation.getBundleInfo(id: id)
            if candidate.isErrorStatus() {
                self.hidePreviewTransitionLoader(reason: "set-preview-invalid")
                call.reject("Preview \(id) cannot be applied")
                return
            }
            do {
                try self.implementation.requireVersionNotBelowBuiltin(candidate.getVersionName())
            } catch {
                self.hidePreviewTransitionLoader(reason: "set-preview-below-native")
                call.reject(error.localizedDescription, "VERSION_BELOW_NATIVE", error)
                return
            }
            guard self.preparePreviewFallbackIfNeeded() else {
                self.hidePreviewTransitionLoader(reason: "set-preview-fallback-failed")
                call.reject("Could not save current bundle as preview fallback")
                return
            }

            guard let staged = self.captureRollbackAndStagePreviewActivation(id: id, preview: preview) else {
                self.cancelPreviewEntry()
                self.hidePreviewTransitionLoader(reason: "set-preview-failed")
                call.reject("Preview \(id) cannot be applied")
                return
            }
            let rollback = staged.rollback
            let previousBundleName = staged.previousBundleName

            let bundle = self.implementation.getBundleInfo(id: id)
            guard self.reloadWithoutWaitingForAppReady() else {
                self.revertFailedPreviewSelection(rollback)
                self.hidePreviewTransitionLoader(reason: "set-preview-reload-failed")
                call.reject("Reload failed after setting preview \(id)")
                return
            }
            guard self.finalizePreviewIfCurrent(bundle, previousBundleName, rollback) else {
                call.reject("Preview selection was superseded")
                return
            }
            self.showPreviewSessionNoticeIfNeeded()
            call.resolve()
        }
    }

    func previewMenuPreviews() -> [[String: Any]] {
        self.listPreviewInfos()
    }

    func setPreviewFromShakeMenu(id: String) -> Bool {
        guard self.allowPreview, let preview = self.storedPreviewInfo(id: id) else {
            return false
        }
        guard self.beginPreviewSelectionIfIdle() else {
            return false
        }
        defer { self.endPreviewSelection() }

        self.showPreviewTransitionLoader(reason: "set-preview-menu")
        let candidate = self.implementation.getBundleInfo(id: id)
        if candidate.isErrorStatus() {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-invalid")
            return false
        }
        do {
            try self.implementation.requireVersionNotBelowBuiltin(candidate.getVersionName())
        } catch {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-below-native")
            return false
        }
        guard self.preparePreviewFallbackIfNeeded() else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-fallback-failed")
            return false
        }

        guard let staged = self.captureRollbackAndStagePreviewActivation(id: id, preview: preview) else {
            self.cancelPreviewEntry()
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-failed")
            return false
        }
        let rollback = staged.rollback
        let previousBundleName = staged.previousBundleName

        let bundle = self.implementation.getBundleInfo(id: id)
        guard self.reloadWithoutWaitingForAppReady() else {
            self.revertFailedPreviewSelection(rollback)
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-reload-failed")
            return false
        }
        guard self.finalizePreviewIfCurrent(bundle, previousBundleName, rollback) else {
            return false
        }
        self.showPreviewSessionNoticeIfNeeded()
        return true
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
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("deletePreview called without id")
            return
        }
        if self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id {
            call.reject("Cannot delete the active preview")
            return
        }

        var sessions = self.previewSessions()
        let removed = sessions.removeValue(forKey: id) != nil
        self.savePreviewSessions(sessions)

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
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("Preview update called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id),
              let payloadUrlString = preview["payloadUrl"] as? String,
              let payloadUrl = self.normalizedPreviewPayloadUrl(payloadUrlString) else {
            call.reject("Preview \(id) has no payloadUrl to update from")
            return
        }

        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let payload = try self.fetchPreviewPayload(payloadUrl)
                guard let version = payload.version, !version.isEmpty else {
                    throw self.makePreviewError("Preview payload is missing a version")
                }

                let currentPreviewBundle = self.implementation.getBundleInfo(id: id)
                let upToDate = currentPreviewBundle.getVersionName() == version
                if upToDate || !shouldDownload {
                    call.resolve([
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

                let next = try self.downloadBundle(
                    urlString: payload.url,
                    version: version,
                    sessionKey: payload.sessionKey ?? "",
                    checksum: payload.checksum ?? "",
                    manifestEntries: payload.manifest
                )

                guard self.implementation.canSet(bundle: next) else {
                    throw self.makePreviewError("Downloaded preview bundle is missing its entry page")
                }
                let wasActive = self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id
                if wasActive {
                    guard self.trackManualActivation({ self.implementation.set(id: next.getId()) }) else {
                        throw self.makePreviewError("Downloaded preview bundle cannot be applied")
                    }
                }

                let savedPreview = self.recordPreviewBundle(next, replacing: id)
                if wasActive {
                    guard self.reloadWithoutWaitingForAppReady() else {
                        throw self.makePreviewError("Reload failed after updating preview")
                    }
                    self.notifyBundleSet(next)
                    self.showPreviewSessionNoticeIfNeeded()
                }

                call.resolve([
                    "preview": savedPreview,
                    "latestVersion": version,
                    "upToDate": false,
                    "updated": true,
                    "bundle": next.toJSON()
                ])
            } catch {
                self.logger.error("Could not update preview: \(error.localizedDescription)")
                call.reject("Could not update preview: \(error.localizedDescription)")
            }
        }
    }

    func leavePreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "leave-preview-session")
        let didReset = self.resetToPreviewFallbackBundle(endSession: true)
        guard didReset else {
            self.hidePreviewTransitionLoader(reason: "leave-preview-session-failed")
            return false
        }

        return true
    }

    func leavePreviewSessionForLaunchURLIfNeeded() {
        guard self.previewSessionEnabled,
              !self.isLeavingPreviewForIncomingLink,
              let launchUrl = ApplicationDelegateProxy.shared.lastURL,
              self.isPreviewDeepLink(launchUrl) else {
            return
        }

        self.isLeavingPreviewForIncomingLink = true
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
        guard self.stagePreviewFallbackReloadUnderNextBundleLock(bundle: previewFallbackBundle) else {
            logger.error("Could not stage preview fallback bundle")
            return false
        }

        self.endPreviewSession(keepPreviewGuard: keepPreviewGuard)
        return true
    }

    func leavePreviewSessionForIncomingPreviewLink() -> Bool {
        self.showPreviewTransitionLoader(reason: "incoming-preview-deeplink")
        return self.reloadPreviewFallback(incoming: true, endSession: true)
    }

    func reloadPreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "reload-preview-session")
        let didReload: Bool
        if let payloadUrl = self.storedPreviewPayloadUrl() {
            didReload = self.refreshPreviewSessionFromPayloadUrl(payloadUrl)
        } else {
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

    func resetToPreviewFallbackBundle(endSession: Bool = false) -> Bool {
        guard self.canPerformResetTransition() else { return false }
        return self.reloadPreviewFallback(incoming: false, endSession: endSession)
    }

    private func reloadPreviewFallback(incoming: Bool, endSession: Bool) -> Bool {
        defer { self.implementation.flushPendingVersionBelowNativeStat() }
        self.nextBundleLock.lock()
        guard let fallback = self.resolvePreviewFallbackBundle(
            reason: incoming ? "incoming preview deeplink" : "leave preview",
            deferVersionBelowNativeStat: true
        ) else {
            self.nextBundleLock.unlock()
            if incoming { self.clearIncomingPreviewTransition() }
            return false
        }
        let rollback = ResetRollback(self)
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        guard self.stagePreviewFallbackLocked(fallback) else {
            self.nextBundleLock.unlock()
            if incoming { self.clearIncomingPreviewTransition() }
            return false
        }
        let exit = StagedPreviewExit(generation: self.activeBundleGeneration)
        self.stagedPreviewExit = exit
        self.nextBundleLock.unlock()

        let reloaded = self.reloadWithoutWaitingForAppReady()
        self.nextBundleLock.lock()
        guard self.finishPreviewExitLocked(exit, rollback: rollback) else {
            self.nextBundleLock.unlock()
            return false
        }
        if !reloaded {
            self.restoreFailedResetLocked(rollback)
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            if incoming { self.clearIncomingPreviewTransition() }
            return false
        }
        if !incoming {
            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
        }
        if endSession {
            let current = self.captureBundleGenerationsForPreviewRollbackUnderNextBundleLock()
            self.endPreviewSession(keepPreviewGuard: true, restoreQueue: current.queued == rollback.queued)
        }
        self.nextBundleLock.unlock()
        if incoming {
            self.scheduleIncomingPreviewTransitionFallbackClear()
        } else {
            self.notifyBundleSet(fallback)
        }
        return true
    }

    private func finishPreviewExitLocked(_ exit: StagedPreviewExit, rollback: ResetRollback) -> Bool {
        if self.stagedPreviewExit === exit { self.stagedPreviewExit = nil }
        guard self.activeBundleGeneration == exit.generation else {
            exit.abandoned = rollback
            return false
        }
        return true
    }

    // Called under nextBundleLock after returning ownership to the displaced generation.
    // A switch still running will finish its own rollback or finalization.
    func restoreAbandonedPreviewSelectionLocked(_ displaced: StagedPreviewSelection?) {
        guard let rollback = displaced?.abandonedRollback,
              rollback.stagedActiveGeneration == self.activeBundleGeneration else {
            return
        }
        self.defaultChannelStateLock.lock()
        self.restorePreviewSelectionLocked(rollback)
        self.defaultChannelStateLock.unlock()
        self.syncShakeMenuGestureRecognizer()
    }

    private func resolvePreviewFallbackBundle(
        reason: String,
        enforceVersionFloor: Bool = true,
        deferVersionBelowNativeStat: Bool = false
    ) -> BundleInfo? {
        let fallback = self.implementation.getPreviewFallbackBundle()
        let usable = fallback.map { !$0.isErrorStatus() && self.implementation.canSet(bundle: $0) } ?? false
        // A native upgrade during preview can leave the fallback below the version floor; never reactivate it.
        if let fallback, usable,
           !enforceVersionFloor || self.fallbackMeetsVersionFloor(fallback, deferVersionBelowNativeStat: deferVersionBelowNativeStat) {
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

    private func endPreviewSession(keepPreviewGuard: Bool = false, restoreQueue: Bool = true) {
        let previousShakeMenuEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeMenuDefaultsKey) as? Bool
            ?? self.getBooleanConfig("shakeMenu", defaultValue: false)
        let previousShakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
            ?? self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        if restoreQueue {
            self.restorePreviewPreviousNextBundle(deferVersionBelowNativeStat: true)
        }
        defaultChannelStateLock.lock()
        self.restorePreviewPreviousAppId(defaults: .standard)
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
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        self.clearPreviewSessionPreferences()
        defaultChannelStateLock.unlock()
        self.implementation.flushPendingVersionBelowNativeStat()
        self.syncShakeMenuGestureRecognizer()
        logger.info("Preview session ended")
    }

    func clearPreviewSessionBecauseDisabled() {
        logger.info("Preview session disabled by config; restoring preview fallback")
        if let bundleToRestore = self.resolvePreviewFallbackBundle(
            reason: "preview disabled",
            deferVersionBelowNativeStat: true
        ) {
            _ = self.stagePreviewFallbackReloadUnderNextBundleLock(bundle: bundleToRestore)
        } else {
            logger.warn("Could not restore preview fallback while disabling preview")
        }

        self.restorePreviewPreviousNextBundle(deferVersionBelowNativeStat: true)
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

    private func getBooleanConfig(_ key: String, defaultValue: Bool) -> Bool {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getBoolean(key, defaultValue)
    }

    private func getStringConfig(_ key: String, defaultValue: String) -> String {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getString(key, defaultValue) ?? defaultValue
    }

    private func clearPreviewSessionPreferences(clearPreviewFallback: Bool = true) {
        let keepDefaultChannelSnapshotFallback = self.hasPendingDefaultChannelPreviewSnapshot()
        if clearPreviewFallback {
            _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        }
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
        self.restorePreviewPreviousAppId(defaults: .standard)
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
                self.applyRestoredDefaultChannelFromPreview(previousDefaultChannel)
                self.pendingDurableDefaultChannelRestore = true
                self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
                return false
            }
        case .unreadable:
            logger.warn("Cannot read default channel preview snapshot; using configured channel for this launch")
            let configDefaultChannel = self.getStringConfig("defaultChannel", defaultValue: "")
            self.implementation.defaultChannel = configDefaultChannel
            self.pendingDurableDefaultChannelRestore = true
            self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = true
            return true
        }

        return self.persistRestoredDefaultChannelFromPreview(
            channel: previousDefaultChannel,
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        )
    }

    private func applyRestoredDefaultChannelFromPreview(_ channel: String?) {
        let configDefaultChannel = self.getStringConfig("defaultChannel", defaultValue: "")
        if let channel = channel {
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
        let didPersist: Bool
        do {
            try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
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
               persistedState.channel == channel,
               persistedSnapshot == .invalidated {
                logger.warn("Default channel preview restore committed before metadata update failed")
                didPersist = true
            } else {
                logger.warn("Cannot durably restore default channel after preview: \(error.localizedDescription)")
                didPersist = false
            }
        }
        self.applyRestoredDefaultChannelFromPreview(channel)
        if !didPersist {
            self.pendingDurableDefaultChannelRestore = true
            self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
        }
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

        let payloadUrl = rawPayloadUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !payloadUrl.isEmpty,
              let url = URL(string: payloadUrl),
              url.scheme == "https" || url.scheme == "http" else {
            return nil
        }

        return url
    }

    private func storedPreviewPayloadUrl() -> URL? {
        normalizedPreviewPayloadUrl(UserDefaults.standard.string(forKey: self.previewPayloadUrlDefaultsKey))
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
        guard self.previewSessionEnabled,
              !self.isLeavingPreviewForIncomingLink,
              let url,
              self.isPreviewDeepLink(url) else {
            return
        }

        self.isLeavingPreviewForIncomingLink = true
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

            let next = try self.downloadBundle(
                urlString: payload.url,
                version: version,
                sessionKey: payload.sessionKey ?? "",
                checksum: payload.checksum ?? "",
                manifestEntries: payload.manifest
            )

            guard self.trackManualActivation({ self.implementation.set(id: next.getId()) }) else {
                throw makePreviewError("Downloaded preview bundle cannot be applied")
            }

            _ = self.recordPreviewBundle(next, replacing: current.getId())
            self.notifyBundleSet(next)
            return self.reloadWithoutWaitingForAppReady()
        } catch {
            self.logger.error("Could not refresh preview session: \(error.localizedDescription)")
            return false
        }
    }

    func clearPreviewSessionForNativeBuildChange(resetOnUpdate: Bool) {
        guard self.previewSessionEnabled || self.implementation.getPreviewFallbackBundle() != nil else {
            return
        }
        logger.info("Native build changed; clearing preview session state")
        defaultChannelStateLock.lock()
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        defaultChannelStateLock.unlock()
        self.shakeMenuEnabled = self.getBooleanConfig("shakeMenu", defaultValue: false)
        self.shakeChannelSelectorEnabled = self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.shakeMenuGesture = Self.normalizedShakeMenuGesture(self.getStringConfig("shakeMenuGesture", defaultValue: Self.shakeMenuGestureShake))
        self.syncShakeMenuGestureRecognizer()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        if resetOnUpdate {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            UserDefaults.standard.removeObject(forKey: self.previewSessionsDefaultsKey)
        } else {
            self.restorePreviewPreviousNextBundle()
        }
        self.clearPreviewSessionPreferences()
        UserDefaults.standard.synchronize()
    }

    func restorePreviewPreviousNextBundleForTesting() {
        self.restorePreviewPreviousNextBundle()
    }

    func showPreviewSessionNoticeIfNeeded() {
        guard self.previewSessionEnabled && self.previewSessionAlertPending else {
            return
        }
        self.previewSessionAlertPending = false
        UserDefaults.standard.set(false, forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()

        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(600)) {
            guard self.previewSessionEnabled else {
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
        self.previewTransitionLoaderRequested = true
        let showLoader = {
            guard self.previewTransitionLoaderRequested else {
                return
            }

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

            let indicatorColor: UIColor?
            if #available(iOS 13.0, *) {
                indicatorColor = UIColor.white
            } else {
                indicatorColor = nil
            }
            let overlay = self.createLoaderOverlay(
                backgroundColor: UIColor.black.withAlphaComponent(0.18),
                isUserInteractionEnabled: true,
                indicatorColor: indicatorColor
            )
            self.attachLoaderOverlay(overlay, to: rootView)
            self.previewTransitionLoaderContainer = overlay.container
            self.previewTransitionLoaderView = overlay.indicator
            self.logger.info("Preview transition loader shown: \(reason)")
        }

        if Thread.isMainThread {
            showLoader()
        } else {
            DispatchQueue.main.async {
                showLoader()
            }
        }
    }

    func hidePreviewTransitionLoader(reason: String) {
        if !self.previewTransitionLoaderRequested &&
            self.previewTransitionLoaderContainer == nil &&
            self.previewTransitionLoaderTimeoutWorkItem == nil {
            return
        }

        let hideLoader = {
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
            DispatchQueue.main.async {
                hideLoader()
            }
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
